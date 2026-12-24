package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.server.perception.ObservationVisibility;
import dev.agaminggod.mineagen.server.runtime.ElapsedTimeAccumulator;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputState;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.waypoints.WaypointTransmitter;

/**
 * follow_entity and give_item: walks to a named player, keeps beside them while they move, and for give_item throws them
 * the items once it stands in front of them. It goes by what a player has: the sight of them, where they were last seen,
 * and past that only the direction the locator bar shows, never the distance.
 */
public final class ServerFollowController implements ServerController {
	/** What the controller needs from the action executor. */
	public interface Hands {
		/** A walk of the ordinary kind (its own stops, fights and carry-ons) that places and digs nothing; y NaN for any height. */
		ServerController walk(double x, double y, double z, double tolerance, long timeoutMs);

		/** The same that may lay blocks and dig stairs: the way out of a hole or a cave, far from the player. */
		ServerController wayOut(double x, double y, double z, double tolerance, long timeoutMs);

		/** The ordinary Q-drop of one stack; null when thrown, else why not. */
		String drop(ServerPlayer player, int slot, int count);
	}

	/** What to hand over; count 0 means all of it held. */
	public record Gift(String itemId, int count) {
	}

	/** No gift: only come within throwing reach and face them, for an order that throws several things itself. */
	public static final Gift COME = new Gift("", 0);

	/** Ends of a walk that the AI must hear about at once: the body's own danger stops. */
	static final Set<String> DANGER = Set.of("TRAVEL_DAMAGED", "HOSTILE_NEAR", "LOW_HEALTH_BAILOUT", "NAVIGATION_DAMAGED", "ON_FIRE",
			"IN_LAVA", "AGENT_DEAD", "ACTION_DIMENSION_CHANGED");
	/** Close enough to throw: a Q-drop flies about two and a half blocks. */
	static final double GIVE_REACH = 2.8D;
	/** Beside the player, it sets off again only once they are this much past the asked distance, so it does not fidget. */
	static final double SLACK = 1.5D;
	/** A player who digs or builds needs room: the body never stands nearer than this, and steps back when they come closer. */
	static final double ROOM = 2.0D;
	/** Up to here a seen player is walked to straight; further away the ordinary travel finds the way. */
	static final double STRAIGHT_LENGTH = 24.0D;
	static final double STRAIGHT_HEIGHT = 6.0D;
	/** In earshot and in clear line the player is known without facing them. */
	static final double BESIDE = 16.0D;
	static final double BAR_LEG = 32.0D;
	/** Further from the player than this the body may dig and lay blocks once its feet alone found no way, and it stops that much short of them: never at their house. */
	static final double WAY_OUT = 8.0D;
	static final int WAY_OUT_AFTER = 2;
	static final long REAIM_MS = 600L;
	static final long LEG_MS = 60_000L;
	static final long RETRY_MS = 1_000L;
	static final int MAX_FAILURES = 3;
	/** A follower shut out waits this long for the player to come where it can walk. */
	static final long SHUT_OUT_MS = 30_000L;
	/** A player who crouches is off the bar for as long as they do: out of sight as well, the body waits this long before it says it lost them. */
	static final long OFF_BAR_MS = 20_000L;
	static final long TAKE_MS = 6_000L;
	static final int THROW_EVERY = 5;
	/** A drop nearer than this would come back into the thrower's own bag. */
	static final double OWN_PICKUP = 1.9D;

	private final UUID mateId;
	private final String mateName;
	private final double distance;
	private final Gift gift;
	private final long timeoutMs;
	private final Hands hands;
	private final ElapsedTimeAccumulator elapsedTime;
	private final CombatInputLease input = new CombatInputLease(100);

	private ServerController leg;
	private Vec3 legGoal;
	private long legStart;
	private boolean legByBar;
	private boolean legNear;
	private boolean legOut;
	/** The straight walk to a seen player failed: the ordinary travel takes over until the player has moved on. */
	private boolean straightFailed;
	private Vec3 lastSeen;
	private Vec3 lastGround;
	private boolean lastSeenReached;
	private int failures;
	private String lastFailure = "";
	private Vec3 failedGoal;
	private double failedDistance;
	private long retryAt;
	private long shutOutSince = -1L;
	private long offBarSince = -1L;
	private long besideMs;
	private long lastElapsed;

	private int toGive = -1;
	private int thrown;
	private int mateHeldBefore;
	private int throwTicks;
	private long thrownAt = -1L;
	private final List<UUID> drops = new ArrayList<>();

	/** Whether this order itself asks about mobs and hits; not where the order around it does (guard). */
	private boolean watches = true;
	private float lastHealth = -1.0F;
	private float shrugged;
	private int looks;
	private Set<UUID> knownMobs;
	private final Map<UUID, Double> mobDistances = new HashMap<>();

	public ServerFollowController(UUID mateId, String mateName, double distance, Gift gift, long timeoutMs, long startedAt, Hands hands) {
		this.mateId = Objects.requireNonNull(mateId, "mateId must not be null");
		this.mateName = Objects.requireNonNull(mateName, "mateName must not be null");
		if (!Double.isFinite(distance) || distance < 1.0D || timeoutMs <= 0L) throw new IllegalArgumentException("invalid follow distance or timeout");
		this.distance = gift == null ? Math.max(distance, ROOM + 0.5D) : GIVE_REACH;
		this.gift = gift;
		this.timeoutMs = timeoutMs;
		this.hands = Objects.requireNonNull(hands, "hands must not be null");
		this.elapsedTime = new ElapsedTimeAccumulator(startedAt);
	}

	/** For an order that meets the mobs itself. */
	public ServerFollowController mobsLeftToCaller() {
		watches = false;
		return this;
	}

	@Override
	public TickResult tick(ServerPlayer player, long nowEpochMs) {
		long elapsed = elapsedTime.advance(nowEpochMs);
		long tickMs = Math.max(0L, elapsed - lastElapsed);
		lastElapsed = elapsed;
		if (!player.isAlive()) return end(player, TickResult.failed("AGENT_DEAD", "Agent player died", 0.0D));
		if (gift != null && gift != COME && toGive < 0) {
			int held = held(player, gift.itemId());
			toGive = gift.count() == 0 ? held : gift.count();
			if (held == 0 || held < toGive) {
				return end(player, TickResult.failed("NOT_ENOUGH_HELD", "You hold " + held + " " + gift.itemId() + " outside your armour and off hand"
						+ (gift.count() == 0 ? "" : ", not " + gift.count()) + "; nothing was given", 0.0D));
			}
		}
		TickResult trouble = trouble(player, elapsed);
		if (thrown > 0 && thrown >= toGive) return afterThrow(player, elapsed, trouble != null);
		if (trouble != null) return end(player, partly(trouble));
		ServerPlayer mate = ((ServerLevel) player.level()).getServer().getPlayerList().getPlayer(mateId);
		if (mate == null) return end(player, partly(TickResult.failed("PLAYER_LEFT", mateName + " is not on the server any more", progress(elapsed))));
		if (elapsed >= timeoutMs) return end(player, timeUp(player, mate));
		if (mate.level() != player.level()) {
			return end(player, partly(TickResult.failed("PLAYER_ELSEWHERE", mateName + " is not in this dimension" + lastSeenText()
					+ "; go through the portal they took, or ask where they are", progress(elapsed))));
		}
		boolean seen = mate.isAlive() && known(player, mate);
		if (seen) {
			lastSeen = mate.position();
			lastSeenReached = false;
			offBarSince = -1L;
			if (lastGround == null || mate.onGround() || mate.isInWater() || mate.onClimbable()) lastGround = mate.position();
		}
		double away = player.position().distanceTo(mate.position());
		if (seen && (leg == null || settled(player)) && away <= (leg == null && gift == null ? distance + SLACK : distance) && player.hasLineOfSight(mate)) {
			return beside(player, mate, elapsed, tickMs);
		}
		if (leg != null) {
			TickResult stopped = walkOn(player, mate, seen, away, nowEpochMs, elapsed);
			if (stopped != null || leg != null) return stopped != null ? stopped : TickResult.running(progress(elapsed));
		}
		return setOff(player, mate, seen, away, nowEpochMs, elapsed);
	}

	/** In the air a walk keeps its keys: let go in the middle of a jump, the hop falls short. */
	static boolean settled(ServerPlayer player) {
		return player.onGround() || player.isInWater() || player.isInLava() || player.onClimbable() || player.isPassenger();
	}

	/** What the ordinary travel asks on its way, asked beside the player and on the straight walk to them too: a hit, or a mob that comes for the body. */
	private TickResult trouble(ServerPlayer player, long elapsed) {
		float health = player.getHealth(), before = lastHealth < 0.0F ? health : lastHealth;
		lastHealth = health;
		if (!watches || leg != null && !legNear) return null;
		if (health < before - 1.0E-3F) {
			float lost = before - health;
			var source = player.getLastDamageSource();
			String cause = source == null ? "unknown" : source.getMsgId() + (source.getEntity() == null ? "" : " from " + BuiltInRegistries.ENTITY_TYPE.getKey(source.getEntity().getType()));
			if (!TravelStops.shrugsOff(source == null ? null : source.getMsgId(), source != null && source.getEntity() != null, lost, shrugged, health, ServerTravelController.DEFAULT_MIN_HEALTH)) {
				return TickResult.failed("TRAVEL_DAMAGED", String.format(Locale.ROOT, "With %s: took %.1f damage (%s); health %.1f", mateName, lost, cause, health), progress(elapsed));
			}
			shrugged += lost;
		}
		if (looks++ % 5 != 0) return null;
		List<Mob> hostiles = ServerTravelController.hostiles(player);
		if (knownMobs == null) {
			knownMobs = new HashSet<>();
			for (Mob mob : hostiles) knownMobs.add(mob.getUUID());
		}
		for (Mob mob : hostiles) {
			double away = mob.distanceTo(player);
			Double previous = mobDistances.put(mob.getUUID(), away);
			String type = BuiltInRegistries.ENTITY_TYPE.getKey(mob.getType()).toString();
			if (!TravelStops.stopsFor(knownMobs.contains(mob.getUUID()), away, previous, mob.getTarget() == player, type)
					|| TravelStops.cannotReach(player, mob) || TravelStops.passes(player, mob, leg != null, false)) continue;
			return TickResult.failed("HOSTILE_NEAR", String.format(Locale.ROOT, "With %s: %s %s %.1f blocks away at %.1f,%.1f,%.1f%s", mateName, type, mob.getUUID(), away,
					mob.getX(), mob.getY(), mob.getZ(), mob.getTarget() == player ? ", targeting you" : ""), progress(elapsed));
		}
		return null;
	}

	/** Beside the player: stand, face them, and hand over what was asked. */
	private TickResult beside(ServerPlayer player, ServerPlayer mate, long elapsed, long tickMs) {
		if (leg != null) dropLeg(player);
		failures = 0;
		straightFailed = false;
		shutOutSince = -1L;
		besideMs += tickMs;
		double flat = Math.hypot(mate.getX() - player.getX(), mate.getZ() - player.getZ());
		stand(player, gift == null && flat < ROOM && Math.abs(mate.getY() - player.getY()) < 2.0D);
		// Level at arm's length; at their feet from closer, so it lands by them and not beyond.
		boolean facing = ServerLookController.turnToward(player, gift != null && flat < 2.0D ? mate.position() : mate.getEyePosition());
		if (gift == null || !facing) return TickResult.running(progress(elapsed));
		if (gift == COME) return end(player, TickResult.succeeded("BESIDE", "Beside " + mateName));
		if (thrown == 0 && throwTicks == 0) mateHeldBefore = held(mate, gift.itemId());
		if (throwTicks++ % THROW_EVERY != 0) return TickResult.running(progress(elapsed));
		int slot = slotOf(player, gift.itemId());
		if (slot < 0) {
			return end(player, partly(TickResult.failed("NOT_ENOUGH_HELD", "No more " + gift.itemId() + " in your bag", progress(elapsed))));
		}
		int count = Math.min(toGive - thrown, player.getInventory().getItem(slot).getCount());
		String refused = hands.drop(player, slot, count);
		if (refused != null) return end(player, partly(TickResult.failed("GIVE_REFUSED", refused, progress(elapsed))));
		thrown += count;
		thrownAt = elapsed;
		for (ItemEntity drop : player.level().getEntitiesOfClass(ItemEntity.class, player.getBoundingBox().inflate(3.0D),
				one -> one.getOwner() == player && one.getAge() <= 1)) {
			if (!drops.contains(drop.getUUID())) drops.add(drop.getUUID());
		}
		return TickResult.running(progress(elapsed));
	}

	/** Watches the throw: over once it is off the ground or the wait is up, and backs off a drop it would take back itself. */
	private TickResult afterThrow(ServerPlayer player, long elapsed, boolean hurried) {
		if (!player.isAlive()) return end(player, TickResult.failed("AGENT_DEAD", "Agent player died", 1.0D));
		ServerLevel level = (ServerLevel) player.level();
		int lying = 0;
		boolean tooNear = false;
		Vec3 at = null;
		for (UUID id : drops) {
			Entity entity = level.getEntity(id);
			if (!(entity instanceof ItemEntity drop) || !drop.isAlive()) continue;
			lying += drop.getItem().getCount();
			at = drop.position();
			if (Math.hypot(at.x - player.getX(), at.z - player.getZ()) < OWN_PICKUP && Math.abs(at.y - player.getY()) < 2.0D) tooNear = true;
		}
		if (lying > 0 && !hurried && elapsed - thrownAt < TAKE_MS && elapsed < timeoutMs) {
			stand(player, tooNear);
			return TickResult.running(0.95D);
		}
		ServerPlayer mate = level.getServer().getPlayerList().getPlayer(mateId);
		int took = mate == null ? 0 : Mth.clamp(held(mate, gift.itemId()) - mateHeldBefore, 0, thrown);
		String what = thrown + "x " + gift.itemId();
		if (lying == 0 && took >= thrown) return end(player, TickResult.succeeded("GIVEN", mateName + " took " + what));
		return end(player, TickResult.succeeded("GIVEN_NOT_TAKEN", "Threw " + what + " to " + mateName + "; they took " + took
				+ (at == null || lying == 0 ? ", the rest is gone from the ground" : String.format(Locale.ROOT, ", %d still lie at %.0f,%.0f,%.0f", lying, at.x, at.y, at.z))));
	}

	/** Goes on with the walk, turning to where the player is now; null while it walks or once it ended without news for the AI. */
	private TickResult walkOn(ServerPlayer player, ServerPlayer mate, boolean seen, double away, long nowEpochMs, long elapsed) {
		if (elapsed - legStart >= REAIM_MS && settled(player)) {
			if (seen) {
				boolean outOfReach = legNear && !nearWalk(player, away);
				if (legByBar || outOfReach || lastGround.distanceTo(legGoal) > Math.max(1.5D, 0.3D * away)) {
					if (legOut) failures = 0;
					dropLeg(player);
					return null;
				}
			} else if (legByBar && player.position().distanceTo(legGoal) < BAR_LEG / 2.0D) {
				dropLeg(player);
				return null;
			}
		}
		TickResult result = leg.tick(player, nowEpochMs);
		if (result.state() == State.RUNNING) return null;
		boolean near = legNear;
		boolean byBar = legByBar;
		boolean out = legOut;
		Vec3 goal = legGoal;
		dropLeg(player);
		if (DANGER.contains(result.reasonCode())) {
			return end(player, partly(TickResult.failed(result.reasonCode(), "On the way to " + mateName + ": " + result.message(), progress(elapsed))));
		}
		if (result.state() == State.SUCCEEDED) {
			// Out of the hole: on foot again from here.
			if (out) {
				failures = 0;
				return null;
			}
			if (!seen && !byBar) lastSeenReached = true;
			// Arrived and still not beside them (a wall, a ledge above): the same walk again would end the same.
			if (seen && lastGround.distanceTo(goal) <= 0.5D) return failed(player, goal, away, "arrived below, above or behind a wall from them", elapsed);
			return null;
		}
		if (near) {
			straightFailed = true;
			return null;
		}
		return failed(player, goal, away, result.reasonCode() + " " + result.message(), elapsed);
	}

	/** Counts a walk that did not get there; three without coming closer or the player moving end a give and make a follow wait. */
	private TickResult failed(ServerPlayer player, Vec3 goal, double away, String why, long elapsed) {
		if (failedGoal != null && (failedGoal.distanceTo(goal) > 4.0D || away < failedDistance - 4.0D)) {
			failures = 0;
			shutOutSince = -1L;
		}
		failedGoal = goal;
		failedDistance = away;
		lastFailure = why;
		retryAt = elapsed + RETRY_MS;
		if (++failures < MAX_FAILURES) return null;
		if (gift == null) {
			if (shutOutSince < 0L) shutOutSince = elapsed;
			if (elapsed - shutOutSince < SHUT_OUT_MS) {
				failures = MAX_FAILURES - 1;
				retryAt = elapsed + 5L * RETRY_MS;
				return null;
			}
		}
		return end(player, partly(TickResult.failed("NO_WAY_TO_PLAYER", "No way on foot to " + mateName + ", who is "
				+ (lastSeen == null ? "out of sight" : String.format(Locale.ROOT, "last seen at %.0f,%.0f,%.0f", lastSeen.x, lastSeen.y, lastSeen.z))
				+ ": " + lastFailure, progress(elapsed))));
	}

	/** Chooses the next walk: to the player in sight, to where they were last seen, or along the locator bar. */
	private TickResult setOff(ServerPlayer player, ServerPlayer mate, boolean seen, double away, long nowEpochMs, long elapsed) {
		if (elapsed < retryAt || !mate.isAlive()) {
			stand(player, false);
			return TickResult.running(progress(elapsed));
		}
		if (seen || lastSeen != null && !lastSeenReached) {
			Vec3 goal = seen ? lastGround : lastSeen;
			double left = player.position().distanceTo(goal);
			if (!seen && left <= 2.5D) {
				lastSeenReached = true;
			} else {
				if (straightFailed && legGoal != null && legGoal.distanceTo(goal) > 4.0D) straightFailed = false;
				boolean near = seen && nearWalk(player, away) && !straightFailed;
				double stop = Math.max(ROOM, (gift == null ? distance : 2.5D) - 0.5D);
				begin(near ? new ServerNavigationController(goal, Math.min(stop, 8.0D), left > distance + 3.0D, nowEpochMs, 20_000L, true)
								.keepsKnockbackMargin(new KnockbackHolds())
						: out(left) ? hands.wayOut(goal.x, goal.y, goal.z, WAY_OUT - 2.0D, LEG_MS)
						: hands.walk(goal.x, goal.y, goal.z, seen ? stop : 1.5D, LEG_MS), goal, near, false, elapsed);
				legOut = !near && out(left);
				return TickResult.running(progress(elapsed));
			}
		}
		if (onBar(player, mate)) {
			offBarSince = -1L;
		} else {
			if (offBarSince < 0L) offBarSince = elapsed;
			if (elapsed - offBarSince < OFF_BAR_MS) {
				stand(player, false);
				return TickResult.running(progress(elapsed));
			}
			return end(player, partly(TickResult.failed("PLAYER_NOT_SEEN", mateName + " is out of sight and not on your locator bar" + lastSeenText()
					+ "; ask where they are, or travel_to a place they named and try again", progress(elapsed))));
		}
		double dx = mate.getX() - player.getX(), dz = mate.getZ() - player.getZ(), flat = Math.hypot(dx, dz);
		if (flat < 4.0D) {
			// The marker swings round overhead or underfoot: the bar has no more to say than up or down.
			TickResult stopped = failed(player, player.position(), away, "the locator bar shows them right " + (mate.getY() > player.getY() ? "above" : "below") + " you", elapsed);
			stand(player, false);
			return stopped != null ? stopped : TickResult.running(progress(elapsed));
		}
		Vec3 goal = new Vec3(player.getX() + dx / flat * BAR_LEG, player.getY(), player.getZ() + dz / flat * BAR_LEG);
		begin(out(flat) ? hands.wayOut(goal.x, Double.NaN, goal.z, 3.0D, LEG_MS) : hands.walk(goal.x, Double.NaN, goal.z, 3.0D, LEG_MS), goal, false, true, elapsed);
		legOut = out(flat);
		return TickResult.running(progress(elapsed));
	}

	private boolean out(double left) {
		return failures >= WAY_OUT_AFTER && left > WAY_OUT;
	}

	private boolean nearWalk(ServerPlayer player, double away) {
		return away <= STRAIGHT_LENGTH && Math.abs(lastGround.y - player.getY()) <= STRAIGHT_HEIGHT;
	}

	private void begin(ServerController next, Vec3 goal, boolean near, boolean byBar, long elapsed) {
		input.release();
		leg = next;
		legGoal = goal;
		legNear = near;
		legByBar = byBar;
		legOut = false;
		legStart = elapsed;
	}

	private void dropLeg(ServerPlayer player) {
		if (leg != null) leg.cancel(player);
		leg = null;
	}

	/** Stands still; {@code back} steps backwards crouched, which cannot walk off an edge. */
	private void stand(ServerPlayer player, boolean back) {
		input.apply(player, new AgentInputState(back ? -1.0F : 0.0F, 0.0F, false, back, false, false, false,
				player.getYRot(), Mth.clamp(player.getXRot(), -90.0F, 90.0F), player.getInventory().getSelectedSlot(), InteractionHand.MAIN_HAND));
	}

	private static boolean known(ServerPlayer player, ServerPlayer mate) {
		if (mate.isSpectator() || mate.isInvisibleTo(player)) return false;
		return ObservationVisibility.canSeeEntity(player, mate)
				|| player.distanceToSqr(mate) <= BESIDE * BESIDE && player.hasLineOfSight(mate);
	}

	/** The game's own rule for the locator bar: not sneaking or hidden, in range, and the bar switched on in this world. */
	static boolean onBar(ServerPlayer player, ServerPlayer mate) {
		return mate.isAlive() && ((ServerLevel) player.level()).getGameRules().get(GameRules.LOCATOR_BAR)
				&& mate.isTransmittingWaypoint() && !WaypointTransmitter.doesSourceIgnoreReceiver(mate, player);
	}

	private static boolean is(ItemStack stack, String itemId) {
		return !stack.isEmpty() && BuiltInRegistries.ITEM.getKey(stack.getItem()).toString().equals(itemId);
	}

	/** Backpack and hotbar only: what is worn or in the off hand is not given away by a count. */
	static int held(ServerPlayer player, String itemId) {
		int count = 0;
		for (int slot = 0; slot < 36; slot++) {
			ItemStack stack = player.getInventory().getItem(slot);
			if (is(stack, itemId)) count += stack.getCount();
		}
		return count;
	}

	/** Backpack before hotbar, the held slot last. */
	static int slotOf(ServerPlayer player, String itemId) {
		int selected = player.getInventory().getSelectedSlot(), hotbar = -1;
		for (int slot = 35; slot >= 0; slot--) {
			if (!is(player.getInventory().getItem(slot), itemId)) continue;
			if (slot >= 9) return slot;
			if (hotbar < 0 || hotbar == selected) hotbar = slot;
		}
		return hotbar;
	}

	private TickResult timeUp(ServerPlayer player, ServerPlayer mate) {
		if (gift != null) return partly(TickResult.timedOut("GIVE_TIMED_OUT", "timeoutMs ran out before " + mateName + " was reached" + lastSeenText(), 0.9D));
		boolean seen = mate.level() == player.level() && mate.isAlive() && known(player, mate);
		String text = String.format(Locale.ROOT, "Followed %s for %d s, %d s of it beside them; %s", mateName, timeoutMs / 1000L, besideMs / 1000L,
				seen ? String.format(Locale.ROOT, "they are %.0f blocks away", player.position().distanceTo(mate.position())) : "they are out of sight" + lastSeenText());
		return seen ? TickResult.succeeded("FOLLOWED", text) : TickResult.timedOut("FOLLOW_LOST", text, 0.9D);
	}

	private TickResult partly(TickResult result) {
		if (thrown == 0) return result;
		return new TickResult(result.state(), result.reasonCode(), result.message() + "; " + thrown + " of " + toGive + " " + gift.itemId() + " were thrown before that",
				result.progress(), result.nextWaypoint());
	}

	private String lastSeenText() {
		return lastSeen == null ? "" : String.format(Locale.ROOT, " (last seen at %.0f,%.0f,%.0f)", lastSeen.x, lastSeen.y, lastSeen.z);
	}

	private double progress(long elapsed) {
		return Mth.clamp((double) elapsed / timeoutMs, 0.0D, 0.99D);
	}

	private TickResult end(ServerPlayer player, TickResult result) {
		cancel(player);
		return result;
	}

	@Override
	public void cancel(ServerPlayer player) {
		dropLeg(player);
		input.release();
	}

	@Override
	public void resumed(ServerPlayer player) {
		if (leg != null) leg.resumed(player);
	}
}
