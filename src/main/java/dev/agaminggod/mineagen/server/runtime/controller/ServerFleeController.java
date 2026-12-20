package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.client.navigation.GridPosition;
import dev.agaminggod.mineagen.client.navigation.WalkabilityView;
import dev.agaminggod.mineagen.server.perception.ThreatPerception;
import dev.agaminggod.mineagen.server.runtime.ElapsedTimeAccumulator;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputState;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputStates;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.Guardian;
import net.minecraft.world.entity.monster.zombie.Drowned;
import net.minecraft.world.phys.Vec3;

/**
 * Model-chosen flee_from: sprints away from the named entity and other hostiles over seen terrain until it is at the
 * requested distance and not closing; never while a creeper is within 7 blocks. With no heading left it becomes a
 * {@link CorneredStand} instead of idling beside its chasers.
 */
public final class ServerFleeController implements ServerController {
	private final Entity target;
	private final String targetType;
	private final double distance;
	private final long timeoutMs;
	private final ElapsedTimeAccumulator elapsedTime;
	private final CombatPlanning.FleeProgress progress;
	private final CombatPlanning.ClosingTracker closing = new CombatPlanning.ClosingTracker();
	private final CombatInputLease input = new CombatInputLease();
	private AgentInputStates.MotorState motor;
	private Float heading;
	/** Within this of the open heading the flee is already looking that way: still refused means truly refused. */
	static final float LOOK_ALIGNED_DEGREES = 10.0F;
	/** Set when drive() refused every heading: true if only the knockback margin refused them. */
	private boolean marginBoxed;
	private final CombatStallDetector stallDetector = new CombatStallDetector();
	/** Set by drive() when pressing away has covered no ground for the stall window. */
	private CombatStallDetector.Stall stall;
	private float stallYaw;
	private float blockedYaw;
	private Vec3 startPosition;
	private long elapsedMs;
	private final List<Float> stalledHeadings = new ArrayList<>();
	private Vec3 detourOrigin;
	/**
	 * Unknown headings already looked along that stayed unknown (behind leaves): each look again restarts the stall clock.
	 */
	private final List<Float> lookedHeadings = new ArrayList<>();
	private Vec3 lookOrigin;
	private double bestSeparation = Double.NaN;
	private double lastSeparation = Double.NaN;
	private final HazardEntry hazard = new HazardEntry();
	private CombatPlanning.Margin margin = CombatPlanning.Margin.NONE;
	private ServerFightUntilController.Roofing roofing;
	private CorneredStand stand;
	private boolean retreatOnly;
	private String blockedText;
	/** When the nearest threat came within {@link #CONTACT} blocks and stayed there, and the health at that moment. */
	private long contactSince = -1L;
	private float contactHealth;
	static final double CONTACT = 3.0D;
	/** In contact this long while losing this much health, the flee is not getting away: it stands and fights. */
	static final long PINNED_MS = 1_500L;
	static final float PINNED_HEALTH = 2.0F;
	/** Low and outnumbered, a flee that has not gained this much separation in {@link #OUTRUN_MS} is not outrunning them. */
	static final long OUTRUN_MS = 1_000L;
	static final double OUTRUN_GAIN = 1.0D;
	static final double OUTRUN_CLOSING = 1.0D;
	static final float OUTRUN_HURT = 1.0F;
	static final double OUTRUN_MOVED = 1.0D;
	private long fleeStartMs = -1L;
	private double startNearest = Double.NaN;
	private float startHealth = Float.NaN;
	/** Losing this much health with under {@link #STUCK_MOVE} blocks covered after {@link #STUCK_MS}: not getting away. */
	static final float STUCK_HEALTH = 4.0F;
	static final double STUCK_MOVE = 3.0D;
	static final long STUCK_MS = 3_000L;
	/** A melee chaser this near makes a dead end matter (see {@link #deadEnd}). */
	static final double DEAD_END_CHASER = 6.0D;
	static final long RUN_ROOM_EVERY_MS = 250L;
	private long nextRunRoomMs = Long.MIN_VALUE;

	public ServerFleeController(Entity target, double distance, long timeoutMs, long startedAt) {
		this.target = Objects.requireNonNull(target, "target must not be null");
		this.targetType = typeOf(target);
		this.distance = distance;
		this.timeoutMs = timeoutMs;
		this.elapsedTime = new ElapsedTimeAccumulator(startedAt);
		this.progress = new CombatPlanning.FleeProgress(distance);
	}

	/** How a cornered body walls itself in (carried block, build_shelter gates); without it a cornered body only fights. */
	public ServerFleeController cornered(ServerFightUntilController.Roofing roofing) {
		this.roofing = roofing;
		return this;
	}

	/** Combat bailout may run away, but must not turn back into another fight or build. */
	ServerFleeController retreatOnly() {
		retreatOnly = true;
		return this;
	}

	private record Other(LivingEntity mob, CombatPlanning.FleeThreat threat) {
	}

	@Override
	public TickResult tick(ServerPlayer player, long nowEpochMs) {
		long elapsed = elapsedTime.advance(nowEpochMs);
		elapsedMs = elapsed;
		if (!player.isAlive()) return finish(TickResult.failed("AGENT_DEAD", "Agent player died while fleeing", 0.0D));
		if (startPosition == null) startPosition = player.position();
		if (stand != null) {
			// The stand runs inside the model's flee and keeps its deadline: timeoutMs bounds the whole action.
			if (elapsed >= timeoutMs) {
				String facts = stand.facts(player);
				stand.cancel(player);
				return finish(TickResult.timedOut("FLEE_TIMED_OUT", "timeoutMs ran out while standing its ground" + facts
						+ "; why it could not run: " + blockedText, 0.99D));
			}
			return standTick(player, nowEpochMs);
		}
		String hazardCode = hazard.observe(player);
		if (hazardCode != null) {
			return finish(TickResult.failed(hazardCode, CombatMoveText.hazardStop(hazardCode, player, "flee_from") + covered(player),
					0.0D));
		}
		List<Other> others = otherThreats(player);
		List<CombatPlanning.FleeThreat> otherThreats = others.stream().map(Other::threat).toList();
		TickResult pinned = pinned(player, others, nowEpochMs);
		if (pinned != null) return cornered(player, pinned);
		TickResult deadEnd = deadEnd(player, others, nowEpochMs);
		if (deadEnd != null) return cornered(player, deadEnd, true);
		int blocker = CombatPlanning.escapeBlocker(otherThreats, distance);
		boolean targetPresent = target.isAlive() && !target.isRemoved() && target.level() == player.level();
		if (!targetPresent) {
			if (blocker < 0) {
				return finish(TickResult.failed("TARGET_GONE", targetType + " is gone; disappearance does not establish escape; last observed separation "
						+ separation(lastSeparation) + clearOf(others) + swimming(player) + covered(player), 0.0D));
			}
			// The named chaser is gone but others still close in: keep fleeing from them.
			if (!drive(player, nowEpochMs, others, false)) return cornered(player, blocked(player, others, -1.0D));
			return running(player, elapsed, others, blocker, 0.0D);
		}
		double current = player.distanceTo(target);
		lastSeparation = current;
		bestSeparation = Double.isNaN(bestSeparation) ? current : Math.max(bestSeparation, current);
		double fraction = Math.min(0.99D, current / distance);
		boolean hunting = target instanceof Mob mob
				? mob.getTarget() == player || mob.hasLineOfSight(player)
				: target instanceof LivingEntity living && living.hasLineOfSight(player);
		CombatPlanning.FleeProgress.Outcome outcome = progress.observe(current, hunting);
		// A creeper as the named target is held to the same blast margin as any other creeper.
		boolean creeperTooClose = target instanceof Creeper && current < CombatPlanning.CREEPER_SAFE_DISTANCE;
		if (blocker < 0 && !creeperTooClose) {
			switch (outcome) {
				case ESCAPED -> {
					return finish(TickResult.succeeded("ESCAPED", String.format(Locale.ROOT,
							"%.1f blocks from %s and it is not closing in", current, targetType) + clearOf(others) + swimming(player)
							+ covered(player)));
				}
				case LOST -> {
					return finish(TickResult.succeeded("TARGET_LOST", String.format(Locale.ROOT,
							"%s lost track of the agent at %.1f blocks", targetType, current) + clearOf(others) + swimming(player)
							+ covered(player)));
				}
				case RUNNING -> { }
			}
		}
		if (elapsed >= timeoutMs) {
			return finish(TickResult.timedOut("FLEE_TIMED_OUT", String.format(Locale.ROOT,
					"Still %.1f of %.1f blocks from %s when the flee timed out", current, distance, targetType)
					+ blockerText(others, blocker) + waterText(player) + covered(player), fraction));
		}
		if (!drive(player, nowEpochMs, others, true)) return cornered(player, blocked(player, others, current));
		return TickResult.running(fraction);
	}

	private TickResult running(ServerPlayer player, long elapsed, List<Other> others, int blocker, double fraction) {
		if (elapsed >= timeoutMs) {
			return finish(TickResult.timedOut("FLEE_TIMED_OUT", targetType + " is gone but the flee timed out"
					+ blockerText(others, blocker) + covered(player), fraction));
		}
		return TickResult.running(fraction);
	}

	/**
	 * In melee contact for {@link #PINNED_MS} while losing {@link #PINNED_HEALTH}: not getting away whatever headings look
	 * open, so it stands.
	 */
	private TickResult pinned(ServerPlayer player, List<Other> others, long now) {
		double nearest = target.isAlive() && target.level() == player.level() ? player.distanceTo(target) : Double.POSITIVE_INFINITY;
		for (Other other : others) nearest = Math.min(nearest, other.threat().distance());
		if (fleeStartMs < 0L) {
			fleeStartMs = now;
			startNearest = nearest;
			startHealth = player.getHealth();
		}
		double moved = startPosition == null ? 0.0D : CombatMoveText.horizontal(startPosition, player.getX(), player.getZ());
		if (now - fleeStartMs >= STUCK_MS && startHealth - player.getHealth() >= STUCK_HEALTH && moved < STUCK_MOVE) {
			// Shot from range in a dead end: no attacker in contact, yet the flee covers no ground while health drains.
			return finish(TickResult.failed("FLEE_BLOCKED", String.format(Locale.ROOT,
					"Not getting away: %.1f health lost and %.1f blocks covered in %.1f s", startHealth - player.getHealth(), moved,
					(now - fleeStartMs) / 1000.0D) + CombatMoveText.supportFacts(player) + covered(player), 0.0D));
		}
		long outnumbered = others.stream().filter(other -> other.threat().distance() <= CorneredStand.NEAR).count()
				+ (target.isAlive() && player.distanceTo(target) <= CorneredStand.NEAR ? 1 : 0);
		long crowd = others.size() + (target.isAlive() && target.level() == player.level() ? 1 : 0);
		String outrun = notOutrunning(player.getHealth(), outnumbered, crowd, now - fleeStartMs, startNearest, nearest,
				startHealth - player.getHealth(), moved);
		if (outrun != null) return finish(TickResult.failed("FLEE_BLOCKED", outrun + CombatMoveText.supportFacts(player) + covered(player), 0.0D));
		if (nearest > CONTACT) {
			contactSince = -1L;
			return null;
		}
		if (contactSince < 0L) {
			contactSince = now;
			contactHealth = player.getHealth();
			return null;
		}
		float lost = contactHealth - player.getHealth();
		if (now - contactSince < PINNED_MS || lost < PINNED_HEALTH) return null;
		return finish(TickResult.failed("FLEE_BLOCKED", String.format(Locale.ROOT,
				"Pinned: a threat stayed within %.0f blocks for %.1f s and %.1f health was lost while fleeing", CONTACT,
				(now - contactSince) / 1000.0D, lost) + CombatMoveText.supportFacts(player) + covered(player), 0.0D));
	}

	/**
	 * A melee chaser near and the way away ending within {@link CombatPlanning#DEAD_END_GAIN}: a player turns and fights
	 * while there is room. Never with a creeper near (the gain is the blast margin).
	 */
	private TickResult deadEnd(ServerPlayer player, List<Other> others, long now) {
		if (retreatOnly || !player.onGround() || player.isInWater() || now < nextRunRoomMs) return null;
		nextRunRoomMs = now + RUN_ROOM_EVERY_MS;
		List<LivingEntity> threats = new ArrayList<>(others.size() + 1);
		if (target instanceof LivingEntity living && living.isAlive() && target.level() == player.level()) threats.add(living);
		for (Other other : others) threats.add(other.mob());
		LivingEntity melee = null;
		double meleeAt = DEAD_END_CHASER;
		for (LivingEntity threat : threats) {
			double away = player.distanceTo(threat);
			if (threat instanceof Creeper && away < 2.0D * CombatPlanning.CREEPER_SAFE_DISTANCE) return null;
			if (threat instanceof Mob mob && ThreatPerception.isRanged(mob)) continue;
			if (away <= meleeAt) {
				meleeAt = away;
				melee = threat;
			}
		}
		if (melee == null) return null;
		List<double[]> at = new ArrayList<>(threats.size());
		for (LivingEntity threat : threats) at.add(new double[] {threat.getX(), threat.getZ()});
		GridPosition feet = new GridPosition(Mth.floor(player.getX()), Mth.floor(player.getY() + 0.2D), Mth.floor(player.getZ()));
		CombatPlanning.RunRoom room = CombatPlanning.runRoom(ObservedTerrain.of(player), feet, at);
		// The gain still needed is from the nearest chaser: a named target already far off leaves a closer mob to outrun.
		double nearest = target.isAlive() ? Math.min(player.distanceTo(target), meleeAt) : meleeAt;
		if (!room.deadEnd(distance - nearest)) return null;
		return finish(TickResult.failed("FLEE_BLOCKED", String.format(Locale.ROOT,
				"Dead end: over seen ground the way away gains only %.1f blocks from %s (%.1f blocks off), with nothing unseen to try",
				room.gain(), typeOf(melee), meleeAt) + CombatMoveText.supportFacts(player) + covered(player), 0.0D));
	}

	/**
	 * Low and outnumbered counts as not outrunning only with evidence: closing threats, a hurt, or under
	 * {@link #OUTRUN_MOVED} blocks moved.
	 */
	static String notOutrunning(float health, long outnumbered, long crowd, long elapsedMs, double startNearest, double nearest, float lost, double moved) {
		if (health > CorneredStand.lowFor(crowd) || outnumbered < CorneredStand.OUTNUMBERED || elapsedMs < OUTRUN_MS) return null;
		if (!(nearest < startNearest + OUTRUN_GAIN)) return null;
		String evidence = nearest <= startNearest - OUTRUN_CLOSING ? String.format(Locale.ROOT, "they closed from %.1f to %.1f blocks", startNearest, nearest)
				: lost >= OUTRUN_HURT ? String.format(Locale.ROOT, "%.1f health lost", lost)
				: moved < OUTRUN_MOVED ? String.format(Locale.ROOT, "the body moved only %.1f blocks", moved) : null;
		if (evidence == null) return null;
		return String.format(Locale.ROOT, "Not outrunning them: at %.1f health with %d threats within %.0f blocks, %s in %.1f s",
				health, outnumbered, CorneredStand.NEAR, evidence, elapsedMs / 1000.0D);
	}

	/** No heading leads away: keep the FLEE_BLOCKED facts and stand instead of idling beside the chasers. */
	private TickResult cornered(ServerPlayer player, TickResult blocked) {
		return cornered(player, blocked, false);
	}

	/** {@code hold}: a dead end met before contact, so the stand lets a coming melee mob walk into reach (see CorneredStand). */
	private TickResult cornered(ServerPlayer player, TickResult blocked, boolean hold) {
		if (retreatOnly) return blocked;
		blockedText = blocked.message().replaceFirst("^body idle; no further retreat performed; ", "");
		stand = new CorneredStand(target, roofing, player, dev.agaminggod.mineagen.server.runtime.GameClock.nowMs());
		if (hold) stand.holdGround();
		return standTick(player, dev.agaminggod.mineagen.server.runtime.GameClock.nowMs());
	}

	private TickResult standTick(ServerPlayer player, long nowEpochMs) {
		TickResult result = stand.tick(player, nowEpochMs);
		if (result.state() == State.RUNNING) return TickResult.running(Math.min(0.99D, result.progress()));
		return new TickResult(result.state(), result.reasonCode(), "Could not get away, so it stood its ground: " + result.message()
				+ "; why it could not run: " + blockedText, result.progress());
	}

	private TickResult blocked(ServerPlayer player, List<Other> others, double current) {
		String from = current < 0.0D ? "the remaining threats" : String.format(Locale.ROOT, "%s (%.1f blocks)", targetType, current);
		return finish(TickResult.failed("FLEE_BLOCKED", "No safe direction away from " + from
				+ (marginBoxed ? "; every open heading passes lava or a damaging drop edge with a mob within 3 blocks (knockback)"
						: stalledHeadings.isEmpty() ? "; no tested heading is safe in seen terrain" : "; alternatives exhausted after physical stalls")
				+ CombatMoveText.supportFacts(player) + blockedFacts(player) + blockerText(others, CombatPlanning.escapeBlocker(
						others.stream().map(Other::threat).toList(), distance)) + covered(player),
				current < 0.0D ? 0.0D : Math.min(0.99D, current / distance)));
	}

	private String blockedFacts(ServerPlayer player) {
		ObservedTerrain world = ObservedTerrain.of(player);
		GridPosition feet = CombatMoveText.feet(player);
		StringBuilder text = new StringBuilder();
		for (BlockedHeading probe : blockedHeadings(world, feet, blockedYaw, margin)) {
			text.append(String.format(Locale.ROOT, "; yaw %.0f: ", probe.yaw()))
					.append(probe.refusal() == null ? "open footing" : CombatMoveText.refusal(player, probe.refusal()));
		}
		return text.append("; headroom ").append(CombatMoveText.headroom(player, feet)).toString();
	}

	record BlockedHeading(float yaw, CombatPlanning.Refusal refusal) { }

	static List<BlockedHeading> blockedHeadings(WalkabilityView world, GridPosition feet, float awayYaw,
			CombatPlanning.Margin margin) {
		List<BlockedHeading> probes = new ArrayList<>(3);
		for (int offset : CombatPlanning.FLEE_OFFSETS) {
			float yaw = AgentInputStates.shortestAngleDelta(0.0F, awayYaw + offset);
			probes.add(new BlockedHeading(yaw, CombatPlanning.refusal(world, feet, yaw, margin)));
		}
		return probes;
	}

	private String covered(ServerPlayer player) {
		double moved = startPosition == null ? 0.0D : CombatMoveText.horizontal(startPosition, player.getX(), player.getZ());
		return String.format(Locale.ROOT, "; moved %.1f m in %.1f s; best observed separation %s; stalled headings tried %d", moved, elapsedMs / 1000.0D, separation(bestSeparation), stalledHeadings.size());
	}

	private static String separation(double value) {
		return Double.isNaN(value) ? "unknown" : String.format(Locale.ROOT, "%.1f blocks", value);
	}

	/** Land in sight when the flee ends afloat, for the model's own choice of where to swim. */
	private String swimming(ServerPlayer player) {
		String water = waterText(player);
		if (water.isEmpty()) return "";
		GridPosition feet = CombatMoveText.feet(player);
		List<GridPosition> shores = CombatPlanning.shoreCandidates(ObservedTerrain.of(player), feet,
				SwimPlanning.SURFACE_SEARCH_RADIUS + 4, 3);
		if (shores.isEmpty()) return water + "; no land seen within " + (SwimPlanning.SURFACE_SEARCH_RADIUS + 4) + " blocks";
		StringBuilder text = new StringBuilder(water).append("; land seen at ");
		for (int index = 0; index < shores.size(); index++) {
			GridPosition shore = shores.get(index);
			if (index > 0) text.append(", ");
			text.append(shore.x()).append(',').append(shore.y()).append(',').append(shore.z()).append(String.format(Locale.ROOT,
					" (%.1f m)", CombatMoveText.horizontal(player.position(), shore.x() + 0.5D, shore.z() + 0.5D)));
		}
		return text.toString();
	}

	/**
	 * Threats within 16 blocks that target, hit or see the agent, any creeper within 7, and players that hurt it within 30
	 * s.
	 */
	private List<Other> otherThreats(ServerPlayer player) {
		List<LivingEntity> mobs = player.level().getEntitiesOfClass(LivingEntity.class, player.getBoundingBox().inflate(CombatPlanning.THREAT_RANGE),
				mob -> mob != target && mob != player && ThreatPerception.isActiveThreat(player, mob));
		List<Other> others = new ArrayList<>(mobs.size());
		Set<String> present = new HashSet<>();
		for (LivingEntity mob : mobs) {
			double away = player.distanceTo(mob);
			boolean creeper = mob instanceof Creeper;
			boolean nearCreeper = creeper && away < CombatPlanning.CREEPER_SAFE_DISTANCE;
			if (!nearCreeper && !ThreatPerception.isSensedThreat(player, mob)) continue;
			String id = mob.getUUID().toString();
			present.add(id);
			boolean swelling = creeper && ((Creeper) mob).getSwellDir() > 0;
			others.add(new Other(mob, new CombatPlanning.FleeThreat(mob.getX() - player.getX(), mob.getZ() - player.getZ(),
					away, creeper, swelling, closing.observe(id, away))));
		}
		closing.retain(present);
		return others;
	}

	/** False when no safe heading is left. */
	private boolean drive(ServerPlayer player, long nowEpochMs, List<Other> others, boolean includeTarget) {
		if (detourOrigin != null && CombatMoveText.horizontal(detourOrigin, player.getX(), player.getZ()) >= 1.5D) {
			stalledHeadings.clear();
			detourOrigin = null;
		}
		if (lookOrigin != null && CombatMoveText.horizontal(lookOrigin, player.getX(), player.getZ()) >= 1.5D) {
			lookedHeadings.clear();
			lookOrigin = null;
		}
		if (motor == null) motor = AgentInputStates.MotorState.initial(player.getYRot(), player.getXRot());
		List<CombatPlanning.FleeThreat> threats = new ArrayList<>(others.size() + 1);
		if (includeTarget) {
			boolean creeper = target instanceof Creeper;
			threats.add(new CombatPlanning.FleeThreat(target.getX() - player.getX(), target.getZ() - player.getZ(),
					player.distanceTo(target), creeper, creeper && ((Creeper) target).getSwellDir() > 0, true));
		}
		for (Other other : others) threats.add(other.threat());
		// Directly above or below every threat there is no "away"; keep the current heading.
		Float away = CombatPlanning.fleeAwayYaw(threats);
		float awayYaw = away == null ? motor.yaw() : away;
		blockedYaw = awayYaw;
		GridPosition feet = new GridPosition(Mth.floor(player.getX()), Mth.floor(player.getY() + 0.2D), Mth.floor(player.getZ()));
		ObservedTerrain world = ObservedTerrain.of(player);
		margin = CombatMoveText.knockbackMargin(player);
		CombatPlanning.Heading chosen = CombatPlanning.fleeHeading(world, feet, awayYaw, heading, waterPenalty(includeTarget, others), margin, stalledHeadings);
		// A better way away may be out of sight behind the agent: turn to look first, as a player does. Unknown ground only
		// chooses where to look, never where to move; a known heading that does not close on the chasers is walked while the
		// view turns.
		List<Float> unlooked = new ArrayList<>(stalledHeadings);
		unlooked.addAll(lookedHeadings);
		CombatPlanning.Heading look = CombatPlanning.fleeHeading(assumingLevelGround(world, feet.y()), feet, awayYaw, heading,
				waterPenalty(includeTarget, others), margin, unlooked);
		if (look.clear() && (!chosen.clear() || look.yaw() != chosen.yaw())) {
			if (Math.abs(AgentInputStates.shortestAngleDelta(motor.yaw(), look.yaw())) > LOOK_ALIGNED_DEGREES) {
				boolean walk = chosen.clear() && Math.abs(AgentInputStates.shortestAngleDelta(awayYaw, chosen.yaw())) <= 90.0F;
				turnToLook(player, look.yaw(), walk ? chosen : null, nowEpochMs);
				return true;
			}
			// Facing it and still the better way only because it is unknown: the eye cannot see it from here.
			if (lookOrigin == null) lookOrigin = player.position();
			lookedHeadings.add(look.yaw());
		}
		if (!chosen.clear()) {
			// Passing a lava or drop edge under knockback is a risk only the model may choose (control, move_to).
			marginBoxed = margin.active()
					&& CombatPlanning.fleeHeading(world, feet, awayYaw, heading, waterPenalty(includeTarget, others), CombatPlanning.Margin.NONE, stalledHeadings).clear();
			if (player.onGround() || player.isInWater()) return false;

			// Mid-jump the feet cell is ambiguous; coast without input and judge again on landing.
			input.apply(player, new AgentInputState(0.0F, 0.0F, false, false, false, false, false,
					motor.yaw(), motor.pitch(), player.getInventory().getSelectedSlot(), InteractionHand.MAIN_HAND));
			return true;
		}
		heading = chosen.yaw();
		boolean inWater = player.isInWater();
		boolean eyesInWater = player.isUnderWater();
		int food = player.getFoodData().getFoodLevel();
		// In water a player holds space (rise, stay afloat, climb out at the shore) and sprint-swims while submerged.
		boolean jump = SwimPlanning.floatJump(inWater, player.onGround(), eyesInWater)
				|| (player.onGround() && (chosen.jump() || player.horizontalCollision));
		boolean sprint = inWater ? SwimPlanning.swimSprint(true, eyesInWater, 1.0F, food) : food > 6;
		// On land, steer along the cell centres the heading was checked through, as a player keeps to a path: running the
		// raw heading off-centre lets the 0.6-wide body clip a trunk or ledge in the next column and jump against it.
		float steerYaw = inWater ? chosen.yaw() : CombatPlanning.fleeSteerYaw(player.getX(), player.getZ(), feet, chosen.yaw());
		AgentInputStates.MotorStep step = AgentInputStates.stepMotor(motor,
				new AgentInputStates.MotorTarget(steerYaw, SwimPlanning.swimPitch(inWater, eyesInWater, 0.0F), true, jump, sprint),
				nowEpochMs);
		motor = step.state();
		Vec3 motion = player.getDeltaMovement();
		boolean burn = ServerNavigationController.fireAhead(cell -> world.stateAt(new GridPosition(cell.getX(), cell.getY(), cell.getZ())),
				player.getBoundingBox(), motion);
		float[] brake = burn ? ServerNavigationController.brakeInput(motion, step.yaw()) : null;
		input.apply(player, new AgentInputState(burn ? brake[0] : step.forward(), burn ? brake[1] : step.strafe(), step.jump(), false,
				step.sprint() && !burn, false, false, step.yaw(), step.pitch(), player.getInventory().getSelectedSlot(), InteractionHand.MAIN_HAND));
		stall = stallDetector.observe(player.getX(), player.getY(), player.getZ(),
				player.onGround() || inWater || player.onClimbable(), step.forward() > 0.0F,
				player.horizontalCollision && player.onGround(), player.verticalCollision && !player.onGround());
		stallYaw = chosen.yaw();
		if (stall != null) {
			if (detourOrigin == null) detourOrigin = player.position();
			stalledHeadings.add(stallYaw);
			stallDetector.reset();
			stall = null;
			heading = null;
			return drive(player, nowEpochMs, others, includeTarget);
		}
		return true;
	}

	/** Unknown cells read as level ground (support below the feet, open air from the feet up); known cells as known. */
	static WalkabilityView assumingLevelGround(WalkabilityView known, int feetY) {
		return new WalkabilityView() {
			@Override
			public Cell cellAt(GridPosition position) {
				Cell cell = known.cellAt(position);
				if (cell != Cell.UNLOADED) return cell;
				return position.y() < feetY ? Cell.SAFE_SUPPORT : Cell.CLEAR;
			}

			// Known lava flows count here too: a heading into one is not worth turning to look at.
			@Override
			public boolean lavaFlowsInto(GridPosition position) {
				return known.lavaFlowsInto(position);
			}
		};
	}

	/** The stall clock does not run while the view turns; the body walks a known heading meanwhile or holds still. */
	private void turnToLook(ServerPlayer player, float yaw, CombatPlanning.Heading known, long nowEpochMs) {
		boolean inWater = player.isInWater();
		boolean eyesInWater = player.isUnderWater();
		boolean walk = known != null;
		boolean jump = SwimPlanning.floatJump(inWater, player.onGround(), eyesInWater)
				|| (walk && player.onGround() && (known.jump() || player.horizontalCollision));
		boolean sprint = walk && (inWater ? SwimPlanning.swimSprint(true, eyesInWater, 1.0F, player.getFoodData().getFoodLevel())
				: player.getFoodData().getFoodLevel() > 6);
		AgentInputStates.MotorStep step = AgentInputStates.stepMotor(motor, new AgentInputStates.MotorTarget(yaw,
				SwimPlanning.swimPitch(inWater, eyesInWater, 0.0F), walk, jump, sprint, walk ? known.yaw() : Float.NaN), nowEpochMs);
		motor = step.state();
		input.apply(player, new AgentInputState(step.forward(), step.strafe(), step.jump(), false, step.sprint(), false, false,
				step.yaw(), step.pitch(), player.getInventory().getSelectedSlot(), InteractionHand.MAIN_HAND));
		stall = null;
		stallDetector.reset();
	}

	/** Drowned and guardians out-swim a player, so water is a last resort while one is among the threats. */
	private float waterPenalty(boolean includeTarget, List<Other> others) {
		boolean aquatic = includeTarget && aquatic(target);
		for (Other other : others) aquatic |= aquatic(other.mob());
		return aquatic ? SwimPlanning.AQUATIC_THREAT_WATER_PENALTY_DEGREES : SwimPlanning.WATER_PENALTY_DEGREES;
	}

	private static boolean aquatic(Entity entity) {
		return entity instanceof Drowned || entity instanceof Guardian;
	}

	/** A flee ending afloat holds no float input after its result, so the model must still surface or swim. */
	private static String waterText(ServerPlayer player) {
		if (!player.isInWater() || player.onGround()) return "";
		return (player.isUnderWater()
				? String.format(Locale.ROOT, "; still under water with %.1f s of air", SwimPlanning.airSecondsLeft(player.getAirSupply()))
				: "; still swimming in deep water") + "; swim input released";
	}


	private static String clearOf(List<Other> others) {
		if (others.isEmpty()) return "";
		Other nearest = others.get(0);
		for (Other other : others) if (other.threat().distance() < nearest.threat().distance()) nearest = other;
		return String.format(Locale.ROOT, "; also clear of %d other threat(s), nearest %s at %.1f blocks",
				others.size(), typeOf(nearest.mob()), nearest.threat().distance());
	}

	private static String blockerText(List<Other> others, int blocker) {
		if (blocker < 0) return "";
		Other other = others.get(blocker);
		CombatPlanning.FleeThreat threat = other.threat();
		String why = threat.creeper() && threat.distance() < CombatPlanning.CREEPER_SAFE_DISTANCE
				? (threat.swelling() ? "swelling creeper" : "creeper") + " within blast range" : "still closing in";
		return String.format(Locale.ROOT, "; %s %s at %.1f blocks (%s)", typeOf(other.mob()), other.mob().getUUID(),
				threat.distance(), why);
	}

	private static String typeOf(Entity entity) {
		return BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString();
	}

	private TickResult finish(TickResult result) {
		input.release();
		return new TickResult(result.state(), result.reasonCode(), "body idle; no further retreat performed; " + result.message(), result.progress());
	}

	@Override
	public void cancel(ServerPlayer player) {
		if (stand != null) stand.cancel(player);
		input.release();
	}
}
