package dev.agaminggod.mineagen.server.runtime.reflex;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.agaminggod.mineagen.agent.AgentId;
import dev.agaminggod.mineagen.agent.AgentRecord;
import dev.agaminggod.mineagen.server.AgentSavedData;
import dev.agaminggod.mineagen.server.AgentManager;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.dedicated.DedicatedPlayerList;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerPlayer;

/**
 * Issues 326 and 338. A coordinator outage keeps the coordinator's default survival rules armed and drops only the model's
 * rules; a removed agent's rules are evicted quietly instead of failing every tick, and never break disconnect cleanup for
 * the other agents.
 */
public final class ReflexOutageVerification {
	private static int assertions;

	private ReflexOutageVerification() {
	}

	public static void main(String[] args) throws Exception {
		net.minecraft.SharedConstants.tryDetectVersion();
		net.minecraft.server.Bootstrap.bootStrap();
		System.out.println("PASS: " + verify() + " reflex outage assertions");
	}

	public static int verify() throws Exception {
		assertions = 0;
		List<ReflexSpec.Rule> defaults = defaults();
		check(defaults.size() == 16, "the fixture carries the 16 coordinator defaults");
		schedulerKeepsDefaultsAndRefiresLava(defaults);
		schedulerDropsModelFiringAndOwedYields(defaults);
		schedulerKeepsDefaultsPastTheirLifetimeThroughALongOutage(defaults);
		engineKeepsDefaultsThroughDisconnect();
		engineEvictsRemovedAgentQuietly();
		return assertions;
	}

	private static void schedulerKeepsDefaultsAndRefiresLava(List<ReflexSpec.Rule> defaults) {
		ReflexScheduler scheduler = new ReflexScheduler();
		List<ReflexSpec.Rule> all = new ArrayList<>(defaults);
		all.add(modelRule());
		scheduler.replace(all, 0);
		Map<String, ReflexScheduler.Sense> inLava = Map.of("default-lava", new ReflexScheduler.Sense(true, false));
		check("default-lava".equals(scheduler.step(1, inLava, ReflexScheduler.ActionStatus.RUNNING, "", false).started()),
				"the lava escape fires in lava");
		ReflexScheduler.Decision gone = scheduler.keepDefaults(5);
		check(gone.ended() != null && "default-lava".equals(gone.ended().ruleId()), "the outage ends the running firing");
		check(scheduler.current() == null, "no firing runs past the outage");
		check(scheduler.rules().size() == 16, "all 16 defaults stay armed: " + scheduler.rules().size());
		check(scheduler.rules().stream().allMatch(ReflexSpec.Rule::coordinatorDefault), "only defaults stay");
		check(scheduler.rule("model-dig") == null, "the model's rule goes with its planner");
		// Still in lava: the escape starts again on the next step, without waiting out a cooldown the outage gave it.
		check("default-lava".equals(scheduler.step(6, inLava, ReflexScheduler.ActionStatus.RUNNING, "", false).started()),
				"the kept lava escape fires again at once while the body is still in lava");
		// The coordinator comes back and resends the same defaults: the running escape is not restarted.
		ReflexScheduler.Decision resend = scheduler.replace(defaults, 7);
		check(resend.ended() == null && scheduler.current() != null && "default-lava".equals(scheduler.current().ruleId()),
				"an unchanged resend keeps the running default firing");
	}

	private static void schedulerDropsModelFiringAndOwedYields(List<ReflexSpec.Rule> defaults) {
		ReflexScheduler scheduler = new ReflexScheduler();
		List<ReflexSpec.Rule> all = new ArrayList<>(defaults);
		all.add(modelRule());
		scheduler.replace(all, 0);
		check("model-dig".equals(scheduler.step(1, Map.of("model-dig", new ReflexScheduler.Sense(true, false)),
				ReflexScheduler.ActionStatus.RUNNING, "", false).started()), "the model's rule fires");
		ReflexScheduler.Decision gone = scheduler.keepDefaults(3);
		check(gone.ended() != null && "model-dig".equals(gone.ended().ruleId()), "a model firing ends with the coordinator");
		check(scheduler.rule("model-dig") == null && scheduler.rules().size() == 16, "the model rule is dropped, defaults kept");
		check(!scheduler.anySuppressed(), "no rule stays put down for a model command that the outage cancelled");
	}

	/**
	 * A coordinator outage longer than the defaults' hour-long lifetime: the kept fire, fall and creeper reflexes still fire
	 * after the hour, and a coordinator that comes back gives them a fresh hour from its resend.
	 */
	private static void schedulerKeepsDefaultsPastTheirLifetimeThroughALongOutage(List<ReflexSpec.Rule> defaults) {
		long hour = 3_600_000L / 50L;
		ReflexScheduler scheduler = new ReflexScheduler();
		scheduler.replace(defaults, 0);
		// The coordinator goes down 5 minutes before the defaults' hour is up.
		scheduler.keepDefaults(hour - 6_000);
		long tick = hour + 1;
		for (String rule : List.of("default-fire", "default-creeper", "default-air", "default-edge")) {
			ReflexScheduler.Decision decision = scheduler.step(tick, Map.of(rule, new ReflexScheduler.Sense(true, false)),
					ReflexScheduler.ActionStatus.RUNNING, "", false);
			check(rule.equals(decision.started()), rule + " fires " + (tick / 20 / 60) + " minutes in, past its hour, while the coordinator is down");
			scheduler.keepDefaults(tick);
			tick += 72_000;
		}
		check(scheduler.rules().size() == 16, "all 16 defaults outlive a 5-hour outage: " + scheduler.rules().size());
		check(scheduler.statuses(tick).stream().allMatch(row -> row.expiresInTicks() > hour * 1000),
				"a kept default reports no end while the coordinator is down");
		// The coordinator is back and resends the same defaults: they expire an hour after the resend, not at the old hour.
		scheduler.replace(defaults, tick);
		scheduler.step(tick + hour - 1, Map.of(), ReflexScheduler.ActionStatus.RUNNING, "", false);
		check(scheduler.rules().size() == 16, "the resent defaults run their full new hour");
		scheduler.step(tick + hour, Map.of(), ReflexScheduler.ActionStatus.RUNNING, "", false);
		check(scheduler.rules().isEmpty(), "with the coordinator back, the defaults expire on their hour again (the coordinator re-arms them)");
	}

	private static void engineKeepsDefaultsThroughDisconnect() throws Exception {
		Fixture fixture = fixture();
		AgentId agent = fixture.create("Keeper");
		fixture.engine.update(agent, 7, withModelRule(), false);
		check(rules(fixture.engine.status(agent)) == 17, "16 defaults and 1 model rule before the outage");
		fixture.engine.coordinatorGone();
		JsonObject status = fixture.engine.status(agent);
		check(status != null, "the agent keeps its reflexes through a coordinator outage");
		check(rules(status) == 16, "the 16 defaults stay armed: " + rules(status));
		check(!ruleIds(status).contains("model-dig"), "the model rule is dropped");
		check(status.get("revision").getAsLong() == 0L, "revision 0: the next coordinator resends rather than reads rules as expired");
		check(!status.has("firing"), "no firing runs after the outage");
		for (int tick = 0; tick < 20; tick++) fixture.engine.tick();
		check(rules(fixture.engine.status(agent)) == 16, "the defaults stay armed while the coordinator is away");
		// Reconnect: the coordinator's full set replaces the kept one.
		fixture.engine.update(agent, 1, withModelRule(), false);
		check(rules(fixture.engine.status(agent)) == 17 && fixture.engine.status(agent).get("revision").getAsLong() == 1L,
				"a reconnecting coordinator's set replaces the kept defaults");
	}

	private static void engineEvictsRemovedAgentQuietly() throws Exception {
		Fixture fixture = fixture();
		AgentId removed = fixture.create("Removed");
		AgentId kept = fixture.create("Kept");
		fixture.engine.update(removed, 3, withModelRule(), false);
		fixture.engine.update(kept, 4, withModelRule(), false);
		fixture.manager.registry().remove(removed);
		// The disconnect cleanup does not throw on the orphan and still keeps the other agent's defaults.
		fixture.engine.coordinatorGone();
		check(fixture.engine.status(removed) == null, "disconnect cleanup drops a removed agent's rules");
		check(rules(fixture.engine.status(kept)) == 16, "the other agent keeps its defaults");
		// A rule set that lands after removal is dropped on the next tick, with no per-tick failure.
		fixture.engine.update(removed, 5, withModelRule(), false);
		for (int tick = 0; tick < 100; tick++) fixture.engine.tick();
		check(fixture.engine.status(removed) == null, "the tick drops a removed agent's rules instead of failing every tick");
		check(rules(fixture.engine.status(kept)) == 16, "the other agent's rules stay armed");
		fixture.engine.forget(kept);
		check(fixture.engine.status(kept) == null, "forget drops a registered agent's rules");
	}

	private static List<ReflexSpec.Rule> defaults() throws Exception {
		return ReflexSpec.parseRules(defaultsJson());
	}

	private static JsonArray defaultsJson() throws Exception {
		return JsonParser.parseString(Files.readString(Path.of("src/test/resources/default-reflex-rules.json"))).getAsJsonArray();
	}

	private static JsonArray withModelRule() throws Exception {
		JsonArray rules = defaultsJson();
		rules.add(JsonParser.parseString(MODEL_RULE));
		return rules;
	}

	private static final String MODEL_RULE = """
			{"id":"model-dig","kind":"trigger","priority":4,"when":[{"type":"suffocating"}],"do":{"type":"dig_out"}}
			""";

	private static ReflexSpec.Rule modelRule() {
		return ReflexSpec.parseRule(JsonParser.parseString(MODEL_RULE).getAsJsonObject(), "model");
	}

	private static int rules(JsonObject status) {
		return status == null ? -1 : status.getAsJsonArray("rules").size();
	}

	private static List<String> ruleIds(JsonObject status) {
		List<String> ids = new ArrayList<>();
		for (var row : status.getAsJsonArray("rules")) ids.add(row.getAsJsonObject().get("id").getAsString());
		return ids;
	}

	private static Fixture fixture() throws ReflectiveOperationException {
		java.lang.reflect.Field unsafeField = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
		unsafeField.setAccessible(true);
		sun.misc.Unsafe unsafe = (sun.misc.Unsafe) unsafeField.get(null);
		AgentManager manager = (AgentManager) unsafe.allocateInstance(AgentManager.class);
		MinecraftServer server = (MinecraftServer) unsafe.allocateInstance(DedicatedServer.class);
		NoPlayers players = (NoPlayers) unsafe.allocateInstance(NoPlayers.class);
		set(unsafe, server, MinecraftServer.class, "playerList", players);
		set(unsafe, manager, AgentManager.class, "server", server);
		set(unsafe, manager, AgentManager.class, "savedData", new AgentSavedData());
		return new Fixture(manager, new ReflexEngine(manager));
	}

	private static void set(sun.misc.Unsafe unsafe, Object target, Class<?> owner, String name, Object value)
			throws ReflectiveOperationException {
		unsafe.putObject(target, unsafe.objectFieldOffset(owner.getDeclaredField(name)), value);
	}

	private record Fixture(AgentManager manager, ReflexEngine engine) {
		AgentId create(String name) {
			AgentRecord record = manager.registry().create("gpt-5.6-sol", "high", Optional.of(name), 1_000L);
			return record.agentId();
		}
	}

	/** No bodies online: the engine's rules stay armed but nothing fires (the scheduler checks above cover firing). */
	private static final class NoPlayers extends DedicatedPlayerList {
		private NoPlayers() { super(null, null, null); }
		@Override public ServerPlayer getPlayer(UUID uuid) { return null; }
		@Override public ServerPlayer getPlayerByName(String name) { return null; }
	}

	private static void check(boolean condition, String label) {
		if (!condition) throw new AssertionError(label);
		assertions++;
	}
}
