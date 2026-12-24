package dev.agaminggod.mineagen.server.runtime.controller;

import com.google.gson.JsonObject;
import dev.agaminggod.mineagen.agent.AgentDomainException;
import dev.agaminggod.mineagen.client.navigation.GridPosition;
import dev.agaminggod.mineagen.server.perception.ThreatDamage;
import dev.agaminggod.mineagen.server.perception.ThreatPerception;
import dev.agaminggod.mineagen.server.runtime.AdvancedInteractionService;
import dev.agaminggod.mineagen.server.runtime.reflex.Instincts;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.ProjectileWeaponItem;
import net.minecraft.world.level.block.state.BlockState;

/**
 * A walk or a dig that deals with what interrupts it and then goes on with the same order, as {@link CarryOnRules} says.
 * The order keeps its own clock and block budget, and what cannot be dealt with ends it just as before.
 */
public final class CarryOnController implements ServerController {
	/** The body's hands for what comes between: rest's crafting, placing and clearing, a fight, and the way back to a dig. */
	public interface Hands {
		ServerRestController.Environment environment();
		ServerController fight(Mob mob, float fleeAtHealth, long timeoutMs);
		/** Walks to the middle of the cell, so a tunnel goes on in its own row. */
		ServerController back(BlockPos cell, long timeoutMs);
		boolean mayDrop(ServerPlayer player);
	}

	private enum Between { PICKAXE, FIGHT, CREEPER, BACK }

	private static final long FIGHT_MS = 30_000L;
	private static final long BACK_MS = 30_000L;
	static final int LOW_FOOD = ThreatPerception.TRAVEL_LOW_FOOD;
	private static final double LONE_NEAR = ThreatPerception.ORDER_LONE_NEAR;
	/** It is fought where the work is: a step or two, never a walk after it. */
	private static final double LONE_LEASH = 3.0D;
	/** As far as a walk itself looks for mobs after the body. */
	private static final double STRANGER_RANGE = ThreatPerception.ORDER_STRANGER_RANGE;

	private final Function<JsonObject, ServerController> maker;
	private final Hands hands;
	private final boolean dig;
	private final boolean tools;
	private final boolean mobs;
	/** With body.loneMob: only one weak mob that has come within reach is fought. */
	private final boolean lone;
	/** The order's own limit; {@link #deadline(long)} is when it ends. */
	private final long limitAt;
	private final TimeBack timeBack = new TimeBack(TimeBack.enabled());
	private final float minHealth;
	private JsonObject order;
	private ServerController inner;
	/** What the body does between two parts of the order, or null while the order itself runs. */
	private ServerController between;
	private Between doing;
	private Mob facing;
	/** The order's own stop: where it was, and what it had dug by then. */
	private TickResult stopped;
	private BlockPos stoppedAt;
	private CarryOnRules.Dug dug;
	private final Set<UUID> outOfReach = new HashSet<>();
	private final List<String> log = new ArrayList<>();
	private int toolsMade;
	private int fights;
	private int passes;
	private int minedBefore;
	private int startFood = -1;
	private float startHealth;
	/** Hostiles in view when the order began that a restart may not hide: the order knew them from the start. */
	private final Set<UUID> knownFromStart = new HashSet<>();
	/** Health at the last look on the way back to a dig. */
	private float healthSeen;
	private long healthSeenAt;
	/** With body.loneMob, where the dig last had the body on its feet, and whether the defence left it somewhere else. */
	private BlockPos digging;
	private boolean movedOff;
	/** The time at the last tick. */
	private long seenAt;
	private BlockPos leftTable;
	/** Why the last mob was not dealt with, for the model. */
	private String leftToModel;

	/** {@code order}: the arguments with every aim already fixed (no yaw and distance), since they are read again from elsewhere. */
	public CarryOnController(JsonObject order, boolean dig, long timeoutMs, float minHealth, long now, boolean tools, boolean mobs, boolean lone,
			Function<JsonObject, ServerController> maker, Hands hands) {
		this.order = order;
		this.dig = dig;
		this.limitAt = now + timeoutMs;
		this.minHealth = minHealth;
		this.tools = tools;
		this.mobs = mobs;
		this.lone = lone;
		this.maker = maker;
		this.hands = hands;
		this.inner = made(order);
	}

	/** When the order's time is up: its own limit, and body.timeBack's minute at most. */
	private long deadline(long now) {
		return limitAt + timeBack.given(now);
	}

	/** The end of what comes between: the order's time stands still for it while there is any left to give back. */
	private long latest() {
		return limitAt + timeBack.most();
	}

	private ServerController made(JsonObject arguments) {
		ServerController made = maker.apply(arguments);
		// The dig lets a lone mob come only while somebody here will fight it.
		if (lone && made instanceof ServerDigController digging) digging.meetsLoneMobs(() -> CarryOnRules.meetsMob(fights, deadline(seenAt) - seenAt, DigOvertime.enabled()));
		return made;
	}

	/** The controller moving the body now: the executor's hazard and report rules look at that one. */
	public static ServerController acting(ServerController controller) {
		if (controller instanceof LeaveSpot leave) return acting(leave.now());
		return !(controller instanceof CarryOnController carry) ? controller : carry.between != null ? carry.between : carry.inner;
	}

	@Override
	public TickResult tick(ServerPlayer player, long now) {
		seenAt = now;
		if (startFood < 0) {
			startFood = player.getFoodData().getFoodLevel();
			startHealth = player.getHealth();
			for (Mob mob : strangers(player)) knownFromStart.add(mob.getUUID());
		}
		if (between != null) return betweenTick(player, now);
		if (movedOff) {
			movedOff = false;
			boolean walksBack = deadline(now) - now >= CarryOnRules.MIN_LEFT_MS;
			TickResult off = !walksBack && !DigOvertime.enabled() || !(inner instanceof ServerDigController own) ? null : own.movedOff(player, walksBack);
			if (off != null && !walksBack) {
				// A dig in its extra time would go on from a place it never looked at.
				inner.cancel(player);
				stopped = off;
				return timedOut(player);
			}
			CarryOnRules.Dug sofar = off == null ? null : CarryOnRules.dug(off.message());
			if (sofar != null) {
				inner.cancel(player);
				stopped = off;
				stoppedAt = digging;
				dug = sofar;
				return back(player, now);
			}
		}
		TickResult result = inner.tick(player, now);
		if (lone && dig && player.onGround()) digging = player.blockPosition();
		if (result.state() != State.FAILED || !player.isAlive() || deadline(now) - now < CarryOnRules.MIN_LEFT_MS) return report(result);
		CarryOnRules.Dug done = dig ? CarryOnRules.dug(result.message()) : null;
		if (dig && done == null) return report(result);
		if (mobs && !dig && farOff(player, result)) {
			inner.cancel(player);
			stopped = result;
			passes++;
			return goOn(player, now);
		}
		ServerController next = answer(player, result, now);
		if (next == null) return report(result);
		inner.cancel(player);
		stopped = result;
		stoppedAt = player.blockPosition();
		dug = done;
		between = next;
		timeBack.stops(now);
		return TickResult.running(result.progress());
	}

	/** A walker still far away: a walk begun again knows it, so it stops only for that mob up close or for its hit. */
	private boolean farOff(ServerPlayer player, TickResult result) {
		UUID named = result.reasonCode().equals("HOSTILE_NEAR") ? CarryOnRules.mob(result.message()) : null;
		return named != null && player.level().getEntity(named) instanceof Mob mob
				&& CarryOnRules.walksOn(type(mob), shoots(mob), player.distanceTo(mob), passes, player.getHealth(), minHealth);
	}

	private static boolean shoots(Mob mob) {
		return mob.getMainHandItem().getItem() instanceof ProjectileWeaponItem || mob.getMainHandItem().is(Items.TRIDENT);
	}

	/** Hostiles after the body that are the model's call: a walk begun again would take them as known and pass them. */
	private List<Mob> strangers(ServerPlayer player) {
		return player.level().getEntitiesOfClass(Mob.class, player.getBoundingBox().inflate(STRANGER_RANGE), mob -> mob.isAlive() && mob.getTarget() == player
				&& (!CarryOnRules.walker(type(mob)) || lone && !mobs && (ThreatPerception.isRanged(mob) || mob instanceof Creeper && player.distanceTo(mob) <= CarryOnRules.PACK_RANGE))
				&& ThreatPerception.isHostileTo(mob, player) && ThreatPerception.isSensedThreat(player, mob));
	}

	/** What deals with this stop, or null to hand it back. */
	private ServerController answer(ServerPlayer player, TickResult result, long now) {
		// Breath comes before a fight or a workbench.
		if (player.isUnderWater()) {
			leftToModel = "the body is under water";
			return null;
		}
		return switch (CarryOnRules.kind(result.reasonCode())) {
			case TOOL -> {
				if (!tools || toolsMade >= CarryOnRules.MAX_TOOLS) yield null;
				// A mob on the body comes before crafting; the order then stops for its pickaxe again.
				Mob hunter = hunter(player);
				if (hunter != null) yield mobs || comesAlone(player, hunter) ? fight(player, near(player, hunter), now) : null;
				String id = CarryOnRules.block(result.message());
				BlockState block = id == null ? null : BuiltInRegistries.BLOCK.getValue(Identifier.parse(id)).defaultBlockState();
				doing = Between.PICKAXE;
				yield block == null ? null : PickaxeKit.forBlock(player, block, hands.environment(), hands::mayDrop, KillDropCollector.kept(order), leftTable);
			}
			case MOB -> mobs || comesAlone(player, blamed(player, result)) ? fight(player, result, now) : null;
			case ASK -> null;
		};
	}

	private static boolean weapon(ServerPlayer player, int slot) {
		String id = BuiltInRegistries.ITEM.getKey(player.getInventory().getItem(slot).getItem()).getPath();
		return id.endsWith("_sword") || id.endsWith("_axe");
	}

	/** Where a sword or axe is: on the hotbar, else in the backpack, else -1. */
	static int weaponSlot(ServerPlayer player) {
		for (int slot = 0; slot < 36; slot++) if (weapon(player, slot)) return slot;
		return -1;
	}

	/** A weapon on the hotbar, or one in the backpack that the defence and the fight take out (fight.bagSword) and a slot it may take. */
	static boolean canDraw(ServerPlayer player) {
		int from = weaponSlot(player);
		return from >= 0 && (from < 9 || dev.agaminggod.mineagen.server.Switches.get("fight.bagSword") && HotbarWeapons.room(player) >= 0);
	}

	/** Takes a backpack weapon onto the hotbar. */
	private static boolean draw(ServerPlayer player) {
		int from = weaponSlot(player);
		if (from < 9) return from >= 0;
		int to = HotbarWeapons.room(player);
		return to >= 0 && AdvancedInteractionService.swapIntoHotbar(player, from, to) == null;
	}

	/** One the body could not get at is left alone until it stands in reach. */
	private boolean passed(ServerPlayer player, Mob mob) {
		return outOfReach.contains(mob.getUUID()) && player.distanceTo(mob) > CarryOnRules.IN_REACH;
	}

	private static String type(Mob mob) {
		return BuiltInRegistries.ENTITY_TYPE.getKey(mob.getType()).toString();
	}

	/** Every hostile the body senses near enough to join in, but for one with no way here (body.passMob); {@code named} counts sensed or not, while it lives. */
	static List<Mob> pack(ServerPlayer player, Mob named) {
		return player.level().getEntitiesOfClass(Mob.class, player.getBoundingBox().inflate(CarryOnRules.PACK_RANGE),
				near -> near.isAlive() && player.distanceTo(near) <= CarryOnRules.PACK_RANGE
						&& (near == named || ThreatPerception.isHostileTo(near, player) && ThreatPerception.isSensedThreat(player, near)
						&& !TravelStops.passes(player, near, false, false)));
	}

	private static List<String> types(List<Mob> pack) {
		return pack.stream().map(CarryOnController::type).toList();
	}

	/** A sensed hostile that comes before crafting: hunting the body, or close. */
	private Mob hunter(ServerPlayer player) {
		return pack(player, null).stream().filter(mob -> !passed(player, mob))
				.filter(mob -> mob.getTarget() == player || player.distanceTo(mob) <= CarryOnRules.CRAFT_CLOSE)
				.min(Comparator.comparingDouble(player::distanceTo)).orElse(null);
	}

	/** The mob a stop is about. A hit names none in its message: the one that dealt it, or nobody (a fall, a fire), which is the model's call. */
	private static Mob blamed(ServerPlayer player, TickResult result) {
		UUID named = CarryOnRules.mob(result.message());
		return named != null ? player.level().getEntity(named) instanceof Mob seen ? seen : null
				: player.getLastHurtByMob() instanceof Mob hitter && player.tickCount - player.getLastHurtByMobTimestamp() < 20 ? hitter : null;
	}

	private boolean comesAlone(ServerPlayer player, Mob mob) {
		return lone && mob != null && mob.isAlive() && player.distanceTo(mob) <= LONE_NEAR && TravelStops.lone(player, mob, minHealth);
	}

	private ServerController fight(ServerPlayer player, TickResult result, long now) {
		leftToModel = fights + " mobs dealt with already";
		if (fights >= CarryOnRules.MAX_FIGHTS) return null;
		leftToModel = null;
		Mob mob = blamed(player, result);
		// Too far to come: a mob is met where the work is, never chased.
		if (mob == null || !mob.isAlive() || passed(player, mob) || player.distanceTo(mob) > CarryOnRules.PACK_RANGE) return null;
		List<Mob> pack = pack(player, mob);
		if (mob instanceof Creeper creeper) {
			if (!CarryOnRules.waitsForCreeper(types(pack), creeper.isPowered(), dig, Instincts.enabled(), !player.isInWater() && roomFrom(player, creeper),
					player.getHealth(), minHealth)) {
				leftToModel = dig ? "a creeper at a dig" : "no safe way to let the creeper come";
				return null;
			}
			doing = Between.CREEPER;
			facing = mob;
			return new CreeperWait(creeper, player.getHealth(), Math.min(now + CreeperWait.WAIT_MS, latest()));
		}
		double hits = pack.stream().mapToDouble(near -> ThreatDamage.expectedHit(near, player).damage()).sum();
		leftToModel = CarryOnRules.refuses(types(pack), hits, weaponSlot(player) >= 0, player.getHealth() + player.getAbsorptionAmount(), minHealth);
		if (leftToModel != null || !draw(player)) return null;
		doing = Between.FIGHT;
		facing = mob;
		try {
			return hands.fight(mob, Math.max(minHealth, CarryOnRules.FLEE_HEALTH), Math.min(FIGHT_MS, latest() - now));
		} catch (AgentDomainException refused) {
			return null;
		}
	}

	/** Seen ground to run over, away from the creeper. */
	private static boolean roomFrom(ServerPlayer player, Mob mob) {
		GridPosition feet = new GridPosition(Mth.floor(player.getX()), Mth.floor(player.getY() + 0.2D),
				Mth.floor(player.getZ()));
		return CombatPlanning.runRoom(ObservedTerrain.of(player), feet, List.<double[]>of(new double[] {mob.getX(), mob.getZ()})).gain() >= CarryOnRules.CREEPER_ROOM;
	}

	/** A danger that came up between two parts of the order, in the words of the dig's own stop. */
	private static TickResult near(ServerPlayer player, Mob mob) {
		return TickResult.failed("HOSTILE_NEAR", String.format(Locale.ROOT, "Stopped: %s %s at %s, %.1f blocks away", type(mob), mob.getUUID(),
				mob.blockPosition().toShortString().replace(" ", ""), player.distanceTo(mob)), 0.0D);
	}

	/** What came up while the body was busy between two parts, or null: the stop it began with no longer tells the story. */
	private TickResult newDanger(ServerPlayer player) {
		if (doing == Between.BACK) {
			float before = healthSeen;
			healthSeen = player.getHealth();
			healthSeenAt = player.level().getGameTime();
			if (healthSeen < before - 0.01F) return TickResult.failed("DAMAGE_TAKEN", String.format(Locale.ROOT, "Took %.1f damage on the way back to the dig; health %.1f",
					before - healthSeen, healthSeen), 0.0D);
		}
		// Running from a lost fight: nothing cuts that short.
		if (player.tickCount % 5 != 0 || bailingOut()) return null;
		return switch (doing) {
			case PICKAXE, BACK -> {
				Mob hunter = hunter(player);
				// On the way back, as at the dig itself, a lone weak mob is let come.
				if (hunter != null && doing == Between.BACK && lone && !mobs && player.distanceTo(hunter) > LONE_NEAR && fights < CarryOnRules.MAX_FIGHTS
						&& TravelStops.lone(player, hunter, minHealth)) hunter = null;
				yield hunter == null ? null : near(player, hunter);
			}
			case FIGHT, CREEPER -> {
				List<Mob> pack = pack(player, facing);
				if (doing == Between.FIGHT && mobs ? CarryOnRules.stillFights(types(pack)) : pack.size() <= 1) yield null;
				Mob worst = pack.stream().filter(mob -> mob != facing).min(Comparator.<Mob>comparingInt(mob -> CarryOnRules.FIGHTABLE.contains(type(mob)) ? 1 : 0)
						.thenComparingDouble(player::distanceTo)).orElse(facing);
				yield near(player, worst);
			}
		};
	}

	private boolean bailingOut() {
		return between instanceof ServerFightController fight && fight.bailingOut();
	}

	/** The time is up: said as the order itself says it. */
	private TickResult timedOut(ServerPlayer player) {
		if (between != null) between.cancel(player);
		between = null;
		return report(TickResult.timedOut(dig ? "ACTION_TIMED_OUT" : "TRAVEL_TIMEOUT", "Out of time after a stop was dealt with: " + stopped.message(), stopped.progress()));
	}

	/** A walk names its damage so the body's own rules take over at once. */
	private TickResult asOrder(TickResult result) {
		return dig || !result.reasonCode().equals("DAMAGE_TAKEN") ? result : new TickResult(result.state(), "TRAVEL_DAMAGED", result.message(), result.progress(), result.nextWaypoint());
	}

	private TickResult betweenTick(ServerPlayer player, long now) {
		if (now >= deadline(now) && !bailingOut()) return timedOut(player);
		TickResult danger = newDanger(player);
		if (danger != null) return meanwhile(player, danger, now);
		TickResult result;
		try {
			result = between.tick(player, now);
		} catch (AgentDomainException refused) {
			result = TickResult.failed(refused.code(), String.valueOf(refused.getMessage()), 0.0D);
		}
		if (result.state() == State.RUNNING && doing == Between.FIGHT && !bailingOut() && !player.blockPosition().closerThan(stoppedAt, mobs ? CarryOnRules.LEASH : LONE_LEASH)
				// A blow can throw the body that far: a mob still in reach is fought, not walked away from.
				&& (mobs || player.distanceTo(facing) > CarryOnRules.IN_REACH))
			result = TickResult.failed("APPROACH_BLOCKED", "it would not come", 0.0D);
		if (result.state() == State.RUNNING) return TickResult.running(stopped.progress());
		if (!player.isAlive()) return report(result);
		String code = result.reasonCode();
		boolean done = result.state() == State.SUCCEEDED;
		switch (doing) {
			case BACK -> {
				if (done) {
					between = null;
					return goOn(player, now);
				}
				return CarryOnRules.kind(code) == CarryOnRules.Kind.MOB || code.startsWith("LAVA_") ? meanwhile(player, result, now)
						: handBack(player, stopped, "could not walk back to the dig: " + code);
			}
			case PICKAXE -> {
				if (!done && CarryOnRules.kind(code) == CarryOnRules.Kind.MOB) return meanwhile(player, result, now);
				if (!done) return handBack(player, stopped, "no new pickaxe: " + result.message());
				toolsMade++;
				log.add(CarryOnRules.note(result.message(), stopped.reasonCode()));
			}
			case FIGHT, CREEPER -> {
				fights++;
				log.add((doing == Between.FIGHT ? "fought " : "let come ") + type(facing) + ": " + code);
				if (CarryOnRules.OUT_OF_REACH.contains(code)) outOfReach.add(facing.getUUID());
				else if (!done && !CarryOnRules.FIGHT_OVER.contains(code)) return report(asOrder(ended(player, result)));
			}
		}
		return back(player, now);
	}

	private TickResult ended(ServerPlayer player, TickResult result) {
		between.cancel(player);
		between = null;
		return result;
	}

	/** Another danger broke in: dealt with by the same rules, or handed to the model in its own words. */
	private TickResult meanwhile(ServerPlayer player, TickResult danger, long now) {
		if (between != null) between.cancel(player);
		PickaxeKit kit = doing == Between.PICKAXE && between instanceof PickaxeKit making ? making : null;
		between = null;
		if (kit != null) leftTable = kit.table();
		if (kit != null && kit.made()) {
			toolsMade++;
			log.add(CarryOnRules.note(kit.soFar(player), stopped.reasonCode()));
		} else if (kit != null) log.add(kit.soFar(player));
		else if (doing != Between.BACK) {
			fights++;
			log.add("fight with " + type(facing) + " broken off");
		}
		between = answer(player, danger, now);
		return between != null ? TickResult.running(stopped.progress()) : report(asOrder(danger));
	}

	/** To where the order stopped, when it is a dig and the body has moved, then on with it. */
	private TickResult back(ServerPlayer player, long now) {
		if (between != null) between.cancel(player);
		between = null;
		TickResult hurt = low(player);
		if (hurt != null) return hurt;
		if (dig && !player.blockPosition().equals(stoppedAt)) {
			doing = Between.BACK;
			timeBack.stops(now);
			healthSeen = player.getHealth();
			healthSeenAt = player.level().getGameTime();
			between = hands.back(stoppedAt, Math.min(BACK_MS, latest() - now));
			return TickResult.running(stopped.progress());
		}
		return goOn(player, now);
	}

	/** Null, or the order's end when its health line was crossed on the way. */
	private TickResult low(ServerPlayer player) {
		return player.getHealth() > minHealth || startHealth <= minHealth ? null
				: report(TickResult.failed("LOW_HEALTH", String.format(Locale.ROOT, "Health is down to %.1f", player.getHealth()), stopped.progress()));
	}

	/** The same order from here, with the time and blocks it has left. */
	private TickResult goOn(ServerPlayer player, long now) {
		// Stops a fresh start would not notice, since they fire only when crossed during the order.
		TickResult hurt = low(player);
		if (hurt != null) return hurt;
		int food = player.getFoodData().getFoodLevel();
		if (food <= LOW_FOOD && startFood > LOW_FOOD) return report(TickResult.failed("LOW_FOOD", "Food fell to " + food + "; sprinting needs more than " + LOW_FOOD, stopped.progress()));
		timeBack.goesOn(now);
		if (deadline(now) - now < CarryOnRules.MIN_LEFT_MS) return timedOut(player);
		JsonObject left = CarryOnRules.left(order, deadline(now) - now, dug);
		if (left == null) return report(TickResult.succeeded("DIG_LIMIT_REACHED", "Mined the maxBlocks limit before the goal; call dig_to again to go on"));
		if (!dig) for (Mob mob : strangers(player)) if (!knownFromStart.contains(mob.getUUID())) return report(near(player, mob));
		ServerController before = inner;
		try {
			inner = made(left);
			inner.goesOnFrom(before);
		} catch (AgentDomainException refused) {
			return handBack(player, stopped, refused.code());
		}
		order = left;
		if (dug != null) minedBefore += dug.blocks();
		dug = null;
		return TickResult.running(stopped.progress());
	}

	private TickResult handBack(ServerPlayer player, TickResult result, String why) {
		if (between != null) between.cancel(player);
		between = null;
		log.add("stopped there: " + why);
		return report(result);
	}

	private TickResult report(TickResult result) {
		boolean mobStop = leftToModel != null && CarryOnRules.kind(result.reasonCode()) == CarryOnRules.Kind.MOB;
		if (result.state() == State.RUNNING || log.isEmpty() && passes == 0 && !mobStop) return result;
		// A new danger's words do not hold what the dig had broken by its own stop.
		int before = minedBefore + (dug != null && result != stopped ? dug.blocks() : 0);
		List<String> notes = new ArrayList<>(log);
		if (mobStop) notes.add("not dealt with: " + leftToModel);
		if (passes > 0) notes.add("went on past " + passes + " mob(s) far off");
		return new TickResult(result.state(), result.reasonCode(), result.message() + "; on the way: " + String.join(", ", notes)
				+ (before > 0 ? "; " + before + " blocks mined before that" : ""), result.progress(), result.nextWaypoint());
	}

	@Override
	public void cancel(ServerPlayer player) {
		if (between != null) between.cancel(player);
		inner.cancel(player);
	}

	@Override
	public void resumed(ServerPlayer player) {
		if (between != null) {
			between.resumed(player);
			// The defence fought on the way back: what a weak mob's blows cost was that fight's own.
			if (lone && !mobs && doing == Between.BACK && fights < CarryOnRules.MAX_FIGHTS && WeakHits.onlySince(player, healthSeenAt)) healthSeen = player.getHealth();
			return;
		}
		// Its step was checked from where it stood: from anywhere else the body goes back first.
		movedOff = lone && dig && digging != null && !player.blockPosition().closerThan(digging, 2.0D);
		inner.resumed(player);
	}
}
