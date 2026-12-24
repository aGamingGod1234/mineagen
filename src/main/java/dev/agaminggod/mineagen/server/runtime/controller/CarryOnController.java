package dev.agaminggod.mineagen.server.runtime.controller;

import com.google.gson.JsonObject;
import dev.agaminggod.mineagen.agent.AgentDomainException;
import dev.agaminggod.mineagen.server.perception.ThreatDamage;
import dev.agaminggod.mineagen.server.perception.ThreatPerception;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

/**
 * A walk or a dig that deals with what interrupts it and then goes on with the same order, as {@link CarryOnRules} says.
 * The order keeps its own clock and block budget, and what cannot be dealt with ends it just as before.
 */
public final class CarryOnController implements ServerController {
	/** The body's hands for what comes between: rest's crafting, placing, clearing and walking, and a fight. */
	public interface Hands {
		ServerRestController.Environment environment();
		ServerController fight(Mob mob, float fleeAtHealth, long timeoutMs);
		boolean mayDrop(ServerPlayer player);
	}

	private static final String CREEPER = "minecraft:creeper";
	private static final long FIGHT_MS = 30_000L;
	private static final long BACK_MS = 30_000L;
	/** A dig goes on from where it stopped, so a fight that moved the body further than this walks back first. */
	private static final double BACK_TO_DIG = 0.8D;

	private final Function<JsonObject, ServerController> maker;
	private final Hands hands;
	private final boolean dig;
	private final boolean tools;
	private final boolean mobs;
	private final long deadline;
	private final float minHealth;
	private JsonObject order;
	private ServerController inner;
	/** What the body does between two parts of the order, or null while the order itself runs. */
	private ServerController between;
	private CarryOnRules.Kind betweenKind;
	private UUID fighting;
	private boolean walkingBack;
	private TickResult stopped;
	private Vec3 stoppedAt;
	private final Set<UUID> outOfReach = new HashSet<>();
	private final List<String> log = new ArrayList<>();
	private int toolsMade;
	private int fights;
	private int minedBefore;

	/** {@code order}: the arguments with every aim already fixed (no yaw and distance), since they are read again from elsewhere. */
	public CarryOnController(JsonObject order, boolean dig, long timeoutMs, float minHealth, long now, boolean tools, boolean mobs,
			Function<JsonObject, ServerController> maker, Hands hands) {
		this.order = order;
		this.dig = dig;
		this.deadline = now + timeoutMs;
		this.minHealth = minHealth;
		this.tools = tools;
		this.mobs = mobs;
		this.maker = maker;
		this.hands = hands;
		this.inner = maker.apply(order);
	}

	/** The controller moving the body now: the executor's hazard and report rules look at that one. */
	public static ServerController acting(ServerController controller) {
		return !(controller instanceof CarryOnController carry) ? controller : carry.between != null ? carry.between : carry.inner;
	}

	@Override
	public TickResult tick(ServerPlayer player, long now) {
		if (between != null) return betweenTick(player, now);
		TickResult result = inner.tick(player, now);
		if (result.state() != State.FAILED || !player.isAlive() || deadline - now < CarryOnRules.MIN_LEFT_MS) return report(result);
		ServerController next = answer(player, result, now);
		if (next == null) return report(result);
		inner.cancel(player);
		stopped = result;
		stoppedAt = player.position();
		between = next;
		return TickResult.running(result.progress());
	}

	/** What deals with this stop, or null to hand it back. */
	private ServerController answer(ServerPlayer player, TickResult result, long now) {
		betweenKind = CarryOnRules.kind(result.reasonCode());
		return switch (betweenKind) {
			case TOOL -> {
				if (!tools || toolsMade >= CarryOnRules.MAX_TOOLS) yield null;
				String id = CarryOnRules.block(result.message());
				BlockState block = id == null ? null : BuiltInRegistries.BLOCK.getValue(Identifier.parse(id)).defaultBlockState();
				yield block == null ? null : PickaxeKit.forBlock(player, block, hands.environment(), hands::mayDrop);
			}
			case MOB -> mobs ? fight(player, result, now) : null;
			case ASK -> null;
		};
	}

	private static boolean armed(ServerPlayer player) {
		for (int slot = 0; slot < 9; slot++) {
			String id = BuiltInRegistries.ITEM.getKey(player.getInventory().getItem(slot).getItem()).getPath();
			if (id.endsWith("_sword") || id.endsWith("_axe")) return true;
		}
		return false;
	}

	/** Every hostile near enough to join in, by type, and what they hit for together. */
	private record Pack(List<String> types, double hits) {
		static Pack around(ServerPlayer player, Mob mob) {
			List<String> types = new ArrayList<>();
			double hits = 0.0D;
			for (Mob near : player.level().getEntitiesOfClass(Mob.class, player.getBoundingBox().inflate(CarryOnRules.PACK_RANGE),
					near -> near.isAlive() && player.distanceTo(near) <= CarryOnRules.PACK_RANGE
							&& (near == mob || ThreatPerception.isHostileTo(near, player) && ThreatPerception.isSensedThreat(player, near)))) {
				types.add(BuiltInRegistries.ENTITY_TYPE.getKey(near.getType()).toString());
				hits += ThreatDamage.expectedHit(near, player).damage();
			}
			return new Pack(types, hits);
		}
	}

	private ServerController fight(ServerPlayer player, TickResult result, long now) {
		if (fights >= CarryOnRules.MAX_FIGHTS) return null;
		UUID named = CarryOnRules.mob(result.message());
		// A hit names no mob in its message: the one that dealt it, or nobody (a fall, a fire), which is the model's call.
		Mob mob = named != null ? player.level().getEntity(named) instanceof Mob seen ? seen : null
				: player.getLastHurtByMob() instanceof Mob hitter && player.tickCount - player.getLastHurtByMobTimestamp() < 20 ? hitter : null;
		if (mob == null || !mob.isAlive() || outOfReach.contains(mob.getUUID())) return null;
		// Too far to come: a mob is met where the work is, never chased.
		if (player.distanceTo(mob) > CarryOnRules.PACK_RANGE) return null;
		Pack pack = Pack.around(player, mob);
		if (mob instanceof Creeper creeper) {
			if (!CarryOnRules.waitsForCreeper(pack.types(), creeper.isPowered(), player.getHealth(), minHealth)) return null;
			fighting = creeper.getUUID();
			return new CreeperWait(creeper, player.getHealth(), Math.min(now + CreeperWait.WAIT_MS, deadline));
		}
		if (!CarryOnRules.fights(pack.types(), pack.hits(), armed(player), player.getHealth() + player.getAbsorptionAmount(), minHealth)) return null;
		fighting = mob.getUUID();
		try {
			return hands.fight(mob, Math.max(minHealth, CarryOnRules.FLEE_HEALTH), Math.min(FIGHT_MS, deadline - now));
		} catch (AgentDomainException refused) {
			return null;
		}
	}

	private TickResult betweenTick(ServerPlayer player, long now) {
		if (now >= deadline) return handBack(player, stopped, "the order's time ran out first");
		TickResult result;
		try {
			result = between.tick(player, now);
		} catch (AgentDomainException refused) {
			result = TickResult.failed(refused.code(), String.valueOf(refused.getMessage()), 0.0D);
		}
		if (result.state() == State.RUNNING) {
			if (betweenKind == CarryOnRules.Kind.MOB && !walkingBack && player.tickCount % 5 == 0) {
				if (Pack.around(player, null).types().size() > CarryOnRules.MAX_PACK) return handBack(player, stopped, "more mobs came");
				if (player.position().distanceTo(stoppedAt) > CarryOnRules.LEASH) result = TickResult.failed("APPROACH_BLOCKED", "it would not come", 0.0D);
			}
			if (result.state() == State.RUNNING) return TickResult.running(stopped.progress());
		}
		between.cancel(player);
		between = null;
		if (!player.isAlive()) return report(result);
		String code = result.reasonCode();
		if (walkingBack) {
			walkingBack = false;
			return result.state() == State.SUCCEEDED ? goOn(player, now) : handBack(player, stopped, "could not walk back to the dig: " + code);
		}
		if (betweenKind == CarryOnRules.Kind.TOOL) {
			if (result.state() != State.SUCCEEDED) return handBack(player, stopped, "no new pickaxe: " + result.message());
			toolsMade++;
			log.add(CarryOnRules.note(result.message(), stopped.reasonCode()));
		} else {
			fights++;
			String type = CarryOnRules.block(stopped.message());
			log.add(CarryOnRules.note((CREEPER.equals(type) ? "let it come, " : "fought ") + (type == null ? "a mob" : type) + ": " + code, stopped.reasonCode()));
			if (CarryOnRules.OUT_OF_REACH.contains(code)) outOfReach.add(fighting);
			else if (result.state() != State.SUCCEEDED && !CarryOnRules.FIGHT_OVER.contains(code)) return report(result);
		}
		// Too hurt for the order's own health stop, which a fresh start would not notice.
		if (player.getHealth() <= minHealth) return handBack(player, stopped, "health is down to " + String.format(java.util.Locale.ROOT, "%.1f", player.getHealth()));
		if (dig && player.position().distanceTo(stoppedAt) > BACK_TO_DIG) {
			between = hands.environment().travel(player, BlockPos.containing(stoppedAt), Math.min(BACK_MS, deadline - now));
			walkingBack = between != null;
			if (walkingBack) return TickResult.running(stopped.progress());
		}
		return goOn(player, now);
	}

	/** The same order from here, with the time and blocks it has left. */
	private TickResult goOn(ServerPlayer player, long now) {
		if (deadline - now < CarryOnRules.MIN_LEFT_MS) return handBack(player, stopped, "the order's time ran out first");
		order = order.deepCopy();
		order.addProperty("timeoutMs", deadline - now);
		if (dig) {
			int mined = CarryOnRules.mined(stopped.message());
			minedBefore += mined;
			if (order.has("maxBlocks")) {
				int left = order.get("maxBlocks").getAsInt() - mined;
				if (left <= 0) return handBack(player, stopped, "its blocks are used up");
				order.addProperty("maxBlocks", left);
			}
		}
		try {
			inner = maker.apply(order);
		} catch (AgentDomainException refused) {
			return handBack(player, stopped, refused.code());
		}
		return TickResult.running(stopped.progress());
	}

	private TickResult handBack(ServerPlayer player, TickResult result, String why) {
		if (between != null) between.cancel(player);
		between = null;
		log.add("stopped there: " + why);
		return report(result);
	}

	private TickResult report(TickResult result) {
		if (result.state() == State.RUNNING || log.isEmpty()) return result;
		return new TickResult(result.state(), result.reasonCode(), result.message() + "; on the way: " + String.join(", ", log)
				+ (minedBefore > 0 ? "; " + minedBefore + " blocks mined before that" : ""), result.progress(), result.nextWaypoint());
	}

	@Override
	public void cancel(ServerPlayer player) {
		if (between != null) between.cancel(player);
		inner.cancel(player);
	}

	@Override
	public void resumed(ServerPlayer player) {
		if (between != null) between.resumed(player);
		else inner.resumed(player);
	}
}
