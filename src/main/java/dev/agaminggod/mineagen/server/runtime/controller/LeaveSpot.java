package dev.agaminggod.mineagen.server.runtime.controller;

import com.google.gson.JsonObject;
import dev.agaminggod.mineagen.client.navigation.GridPosition;
import dev.agaminggod.mineagen.server.Switches;
import dev.agaminggod.mineagen.server.WorldMemory;
import dev.agaminggod.mineagen.server.perception.ThreatPerception;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.ToDoubleFunction;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

/**
 * A walk or a dig that begins where the one before it ended badly (water or lava, a mob, a pocket with no way on) first
 * goes back to the last good ground the body itself stood on, and is then done as asked. The way back counts on its clock.
 */
public final class LeaveSpot implements ServerController {
	/** Goes back to a place the body stood on: over its own footsteps, or at a run when a mob is after it. */
	public interface Back { ServerController to(BlockPos place, boolean run, long timeoutMs); }

	enum Cause { FLUID, MOB, POCKET }

	/** A place the body stood on, dry; {@code room}: with ground to step to on three sides or more. */
	record Spot(BlockPos at, boolean room) { }

	/** {@code bare}: the bag held nothing to build with. */
	private record End(String dimension, Vec3 at, String code, Cause cause, UUID mob, int tick, boolean bare) { }

	private static final class Body {
		private final Deque<Spot> good = new ArrayDeque<>();
		private String dimension;
		private End end;
		/** Where the way back was last taken from: once from one spot is enough. */
		private Vec3 left;
	}

	private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger(LeaveSpot.class);
	private static final Map<ServerPlayer, Body> BODIES = WorldMemory.perBody();
	static final long BACK_MS = 20_000L;
	/** The body is still at the bad spot, and the order's own aim is right there, within these many blocks. */
	static final double SAME_SPOT = 4.0D, AIM_HERE = 6.0D;
	/** Good ground nearer than this meets the same water again; farther than this is not worth the way. */
	static final double WAY_MIN = 6.0D, WAY_MAX = 24.0D;
	private static final int KEPT = 64, LOOK_EVERY_TICKS = 5;
	/** An older end says little about the ground now. */
	private static final int END_KEPT_TICKS = 1200;

	private JsonObject order;
	private final boolean dig;
	private final float minHealth;
	private final Function<JsonObject, ServerController> maker;
	private final Back way;
	private final long deadline;
	private ServerController inner, back;
	private boolean looked;
	private String note = "";
	private String leaving;
	private long backAt;
	private int ticks;
	private float lastHealth;
	private int foodBefore, floor;
	private float shrugged;
	private final Map<UUID, Double> firstSeen = new HashMap<>(), distances = new HashMap<>();

	public LeaveSpot(JsonObject order, boolean dig, float minHealth, long timeoutMs, long now, Function<JsonObject, ServerController> maker, Back way) {
		this.order = order;
		this.dig = dig;
		this.minHealth = minHealth;
		this.maker = maker;
		this.way = way;
		this.deadline = now + timeoutMs;
		this.inner = maker.apply(order);
	}

	public static boolean enabled() { return Switches.get("body.leaveSpot"); }

	/** The controller moving the body now. */
	ServerController now() { return back != null ? back : inner; }

	/** What a stop says about the spot it ended at, or null when the spot is not to blame. */
	static Cause cause(String code) {
		return switch (code) {
			case "WATER_AHEAD", "TUNNEL_FLOODED", "LAVA_AHEAD", "LAVA_STEP", "LAVA_INCOMING", "FALLING_BLOCKS" -> Cause.FLUID;
			case "HOSTILE_NEAR", "TRAVEL_DAMAGED", "DAMAGE_TAKEN", "NAVIGATION_DAMAGED" -> Cause.MOB;
			case "NO_ROUTE", "STALLED_IN_PLACE", "BUILD_FAILED", "DIG_STUCK" -> Cause.POCKET;
			default -> null;
		};
	}

	/** A stop on the way back that the order begun after it would not notice: it ends the order. A walk takes mobs in view when it begins as known, a dig looks for them itself. */
	static boolean dangerous(String code, boolean dig) {
		return code.equals("HOSTILE_NEAR") ? !dig : cause(code) == Cause.MOB || code.startsWith("LOW_") || code.equals("LAVA_AHEAD") || code.equals("LAVA_INCOMING");
	}

	/** Whether a mob ends the way back: one that was there catches up with the body (it comes after it, so nearer alone says nothing), a new one as on any walk. {@code first} and {@code previous}: its distance when the way back began and at the last look, or null. */
	static boolean closesIn(double distance, Double first, Double previous, boolean targeting, String type) {
		return first != null ? distance <= (type.equals("minecraft:creeper") ? ThreatPerception.PASS_CREEPER_WALK : ThreatPerception.PASS_MOB_CLOSE) && distance < first - 1.0D : TravelStops.stopsFor(false, distance, previous, targeting, type);
	}

	/** A dig begun from {@code spotY} still goes the way it was asked: a tunnel on its own level, stairs from the same side of their goal. */
	static boolean digsAlike(JsonObject order, int bodyY, int spotY) {
		if (!order.has("y") || order.has("pattern") && order.get("pattern").getAsString().equals("tunnel")) return spotY == bodyY;
		int goal = Mth.floor(order.get("y").getAsDouble());
		return Integer.signum(goal - bodyY) == Integer.signum(goal - spotY);
	}

	/** The way to {@code to} does not lead past the mob. */
	static boolean awayFrom(Vec3 body, Vec3 mob, Vec3 to) {
		return (to.x - body.x) * (mob.x - body.x) + (to.z - body.z) * (mob.z - body.z) <= 0.0D;
	}

	/** The newest good place worth going back to, or null. {@code left}: how far the order's aim is from a place, 0 without one. */
	static Spot choose(Iterable<Spot> newestFirst, Cause cause, Vec3 body, Vec3 mob, ToDoubleFunction<Vec3> left) {
		double leftHere = left.applyAsDouble(body);
		for (Spot spot : newestFirst) {
			Vec3 at = Vec3.atBottomCenterOf(spot.at());
			double off = at.distanceTo(body);
			if (off < WAY_MIN || off > WAY_MAX) continue;
			if (cause == Cause.POCKET && !spot.room()) continue;
			if (cause == Cause.MOB && (mob == null || at.distanceTo(mob) < body.distanceTo(mob) + ThreatPerception.LEFT_BEHIND_GAIN || !awayFrom(body, mob, at))) continue;
			if (left.applyAsDouble(at) > leftHere + WAY_MIN * 2.0D) continue;
			return spot;
		}
		return null;
	}

	/** How far the order's aim is, or 0 when it names no place. */
	static double left(JsonObject order, Vec3 from) {
		double dx = order.has("x") ? order.get("x").getAsDouble() - from.x : 0.0D, dz = order.has("z") ? order.get("z").getAsDouble() - from.z : 0.0D;
		return order.has("x") || order.has("z") ? Math.hypot(dx, dz) : 0.0D;
	}

	static boolean aimIsHere(JsonObject order, Vec3 body) {
		boolean named = order.has("x") || order.has("z"), high = order.has("y");
		return (named || high) && left(order, body) <= AIM_HERE && (!high || Math.abs(order.get("y").getAsDouble() - body.y) <= AIM_HERE);
	}

	private static String dimension(ServerPlayer player) { return player.level().dimension().identifier().toString(); }

	private static Body of(ServerPlayer player) {
		Body body = BODIES.computeIfAbsent(player, key -> new Body());
		if (!dimension(player).equals(body.dimension)) {
			body.dimension = dimension(player);
			body.good.clear();
			body.end = null;
			body.left = null;
		}
		return body;
	}

	/** Notes the ground under the body when it is dry, seen and clear of water and lava. */
	private static void stands(ServerPlayer player, Body body) {
		if (!player.onGround() || player.isInWater() || player.isOnFire() || player.onClimbable()) return;
		BlockPos at = player.blockPosition();
		Spot last = body.good.peekFirst();
		if (last != null && last.at().distSqr(at) < 4.0D) return;
		MinecraftNavigationWorld world = new MinecraftNavigationWorld(player.level(), player);
		GridPosition feet = new GridPosition(at.getX(), Mth.floor(player.getY() + 0.2D), at.getZ());
		if (!world.isStandable(feet) || world.exposureCost(feet) > 0) return;
		for (BlockPos near : BlockPos.betweenClosed(at.offset(-2, -1, -2), at.offset(2, 2, 2))) {
			BlockState state = world.stateAt(near);
			if (state != null && !state.getFluidState().isEmpty()) return;
		}
		int sides = 0;
		for (int dx = -1; dx <= 1; dx++) for (int dz = -1; dz <= 1; dz++) if ((dx != 0 || dz != 0) && world.isStandable(feet.offset(dx, 0, dz))) sides++;
		body.good.addFirst(new Spot(new BlockPos(feet.x(), feet.y(), feet.z()), sides >= 3));
		if (body.good.size() > KEPT) body.good.removeLast();
	}

	/** The mob a stop names, or the one that just hit the body. */
	private static UUID mob(ServerPlayer player, String message) {
		UUID named = CarryOnRules.mob(message);
		return named != null ? named : player.getLastHurtByMob() instanceof Mob hitter && player.tickCount - player.getLastHurtByMobTimestamp() < 20 ? hitter.getUUID() : null;
	}

	private ServerController leaves(ServerPlayer player, Body body, long now) {
		End end = body.end;
		body.end = null;
		if (end == null || !player.isAlive() || player.tickCount < end.tick() || player.tickCount - end.tick() > END_KEPT_TICKS || !end.dimension().equals(body.dimension)) return null;
		Vec3 here = player.position();
		// The order itself comes out of the water first; a walk back swims on.
		if (player.isUnderWater() || player.isInWater() && !player.onGround()) return stays(end, here, "in the water");
		if (end.cause() == Cause.POCKET && end.bare() && !bare(player)) return stays(end, here, "there is something to build with now");
		if (end.at().distanceTo(here) > SAME_SPOT || body.left != null && body.left.distanceTo(here) <= SAME_SPOT || aimIsHere(order, here)) return stays(end, here, aimIsHere(order, here) ? "the aim is right here" : body.left != null && body.left.distanceTo(here) <= SAME_SPOT ? "left from here before" : "moved on already");
		Vec3 mob = null;
		if (end.cause() == Cause.MOB) {
			if (!(end.mob() != null && player.level().getEntity(end.mob()) instanceof Mob seen && seen.isAlive() && seen.distanceTo(player) <= ThreatPerception.LEFT_BEHIND_RANGE)) return stays(end, here, "the mob is gone or far");
			mob = seen.position();
		}
		List<Mob> hostiles = ServerTravelController.hostiles(player);
		floor = player.blockPosition().getY();
		List<Spot> fit = body.good.stream().filter(good -> !dig || digsAlike(order, floor, good.at().getY()))
				.filter(good -> hostiles.stream().allMatch(near -> near.distanceTo(player) > ThreatPerception.LEFT_BEHIND_RANGE || awayFrom(here, near.position(), Vec3.atBottomCenterOf(good.at())))).toList();
		Spot spot = choose(fit, end.cause(), here, mob, from -> left(order, from));
		if (spot == null) return stays(end, here, "no place: " + body.good.size() + " remembered, " + fit.size() + " fit, "
				+ fit.stream().filter(good -> Vec3.atBottomCenterOf(good.at()).distanceTo(here) >= WAY_MIN && Vec3.atBottomCenterOf(good.at()).distanceTo(here) <= WAY_MAX).count() + " of these at the right distance");
		long limit = Math.min(BACK_MS, (deadline - now) / 3L);
		if (limit < CarryOnRules.MIN_LEFT_MS) return stays(end, here, "no time");
		body.left = here;
		lastHealth = player.getHealth();
		foodBefore = player.getFoodData().getFoodLevel();
		for (Mob near : hostiles) firstSeen.put(near.getUUID(), (double) near.distanceTo(player));
		if (mob != null) firstSeen.put(end.mob(), mob.distanceTo(here));
		// A dig told no way digs the way the body looks, which the way back turns.
		if (dig) order = CarryOnRules.left(order, deadline - now, new CarryOnRules.Dug(player.getDirection().getName(), 0));
		backAt = now;
		leaving = end.code() + " at " + BlockPos.containing(here).toShortString().replace(" ", "") + " for " + spot.at().toShortString().replace(" ", "");
		LOGGER.info("LEAVE_SPOT GOES {}", leaving);
		return way.to(spot.at(), end.cause() == Cause.MOB, limit);
	}

	private static boolean bare(ServerPlayer player) {
		var bag = player.getInventory();
		for (int slot = 0; slot < bag.getContainerSize(); slot++) if (TravelBuilder.buildingBlock(bag.getItem(slot))) return false;
		return true;
	}

	private static ServerController stays(End end, Vec3 here, String why) {
		LOGGER.info("LEAVE_SPOT STAYS {} at {}: {}", end.code(), BlockPos.containing(here).toShortString().replace(" ", ""), why);
		return null;
	}

	@Override
	public TickResult tick(ServerPlayer player, long now) {
		Body body = of(player);
		if (!looked) {
			looked = true;
			back = leaves(player, body, now);
		}
		if (ticks++ % LOOK_EVERY_TICKS == 0) stands(player, body);
		if (back != null) {
			TickResult result = worse(player);
			if (result == null) result = back.tick(player, now);
			if (result.state() == State.RUNNING) return TickResult.running(0.0D);
			back.cancel(player);
			back = null;
			boolean over = !player.isAlive() || dangerous(result.reasonCode(), dig) && !fightsOn(player, result) || seen(result);
			if (!over && dig && !digsAlike(order, floor, player.blockPosition().getY())) {
				over = true;
				result = TickResult.failed("NO_ROUTE", "The ground reached is on another level than this dig was asked from, y " + player.blockPosition().getY() + " for " + floor, 0.0D);
			}
			note = String.format(Locale.ROOT, "; first %s the spot where the last order ended (%s): %s, %.0f s%s", result.state() == State.SUCCEEDED ? "left" : "tried to leave", leaving,
					result.reasonCode(), (now - backAt) / 1000.0D, over ? "; the order itself was not begun" : "");
			LOGGER.info("LEAVE_SPOT{} | {}", note, result.message());
			if (over) return ends(player, body, result);
			inner.cancel(player);
			inner = maker.apply(CarryOnRules.left(order, Math.max(CarryOnRules.MIN_LEFT_MS, deadline - now), null));
			return TickResult.running(0.0D);
		}
		TickResult result = inner.tick(player, now);
		return result.state() == State.RUNNING ? result : ends(player, body, result);
	}

	/** The way back met what the order was to stop for. */
	private static boolean seen(TickResult result) {
		return result.state() == State.SUCCEEDED && !result.reasonCode().equals("ARRIVED") && !result.reasonCode().equals("DESTINATION_REACHED");
	}

	/** The order begun now deals with it itself: told to fight through, or a mob that has to come to it (a walk stops or fights it up close). One that shoots from afar it would take as known. */
	private boolean fightsOn(ServerPlayer player, TickResult result) {
		if (cause(result.reasonCode()) != Cause.MOB || player.getHealth() <= minHealth) return false;
		if (order.has("fightThrough") && order.get("fightThrough").getAsBoolean()) return true;
		UUID named = CarryOnRules.mob(result.message());
		return result.reasonCode().equals("HOSTILE_NEAR") && named != null && player.level().getEntity(named) instanceof Mob mob
				&& (mob.distanceTo(player) <= TravelStops.CLOSE || !TravelStops.RANGED.contains(BuiltInRegistries.ENTITY_TYPE.getKey(mob.getType()).toString()));
	}

	/** What ends the way back whichever way it is taken: a hit, low health, hunger or a mob that closes in, as on any walk. */
	private TickResult worse(ServerPlayer player) {
		float health = player.getHealth();
		if (health < lastHealth - 0.01F) {
			float lost = lastHealth - health;
			var source = player.getLastDamageSource();
			if (health <= minHealth) return TickResult.failed("LOW_HEALTH", String.format(Locale.ROOT, "Health is down to %.1f", health), 0.0D);
			if (!TravelStops.shrugsOff(source == null ? null : source.getMsgId(), source != null && source.getEntity() != null, lost, shrugged, health, minHealth))
				return TickResult.failed(dig ? "DAMAGE_TAKEN" : "TRAVEL_DAMAGED", String.format(Locale.ROOT, "Took %.1f damage (%s); health %.1f", lost, source == null ? "unknown" : source.getMsgId(), health), 0.0D);
			shrugged += lost;
		}
		lastHealth = health;
		int food = player.getFoodData().getFoodLevel();
		if (food <= CarryOnController.LOW_FOOD && foodBefore > CarryOnController.LOW_FOOD)
			return TickResult.failed("LOW_FOOD", "Food fell to " + food + "; sprinting needs more than " + CarryOnController.LOW_FOOD, 0.0D);
		if (ticks % LOOK_EVERY_TICKS != 0) return null;
		for (Mob mob : ServerTravelController.hostiles(player)) {
			double distance = mob.distanceTo(player);
			String type = BuiltInRegistries.ENTITY_TYPE.getKey(mob.getType()).toString();
			Double previous = distances.put(mob.getUUID(), distance);
			if (closesIn(distance, firstSeen.get(mob.getUUID()), previous, mob.getTarget() == player, type) && !TravelStops.cannotReach(player, mob)
					&& !TravelStops.passes(player, mob, true, false))
				return TickResult.failed("HOSTILE_NEAR", String.format(Locale.ROOT, "%s %s %.1f blocks away at %.1f,%.1f,%.1f%s", type, mob.getUUID(), distance, mob.getX(), mob.getY(), mob.getZ(),
						mob.getTarget() == player ? ", targeting you" : ""), 0.0D);
		}
		return null;
	}

	private TickResult ends(ServerPlayer player, Body body, TickResult result) {
		Cause cause = result.state() == State.SUCCEEDED ? null : cause(result.reasonCode());
		body.end = cause == null ? null : new End(body.dimension, player.position(), result.reasonCode(), cause, cause == Cause.MOB ? mob(player, result.message()) : null, player.tickCount, bare(player));
		return note.isEmpty() ? result : new TickResult(result.state(), result.reasonCode(), result.message() + note, result.progress(), result.nextWaypoint());
	}

	@Override
	public void cancel(ServerPlayer player) {
		if (back != null) back.cancel(player);
		inner.cancel(player);
	}

	@Override
	public void resumed(ServerPlayer player) {
		// What a reflex cost while the order stood still is its own business.
		lastHealth = player.getHealth();
		now().resumed(player);
	}
}
