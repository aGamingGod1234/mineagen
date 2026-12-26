package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.client.navigation.GridPosition;
import dev.agaminggod.mineagen.client.navigation.WalkabilityView;
import dev.agaminggod.mineagen.server.WorldMemory;
import dev.agaminggod.mineagen.server.perception.VoidColumn;
import dev.agaminggod.mineagen.world.ReadyChunks;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

public final class BrinkGuard {
	/** Ticks after the body's own jump during which motion is the jump's (a planned gap jump), not a stumble. */
	static final int OWN_JUMP_TICKS = 12;
	/** A still body this close to a lethal column (horizontal shift of its box, blocks) is braced. */
	static final double BRACE_REACH = 1.4D;
	/** Horizontal speed (blocks per tick) below which a body with no keys held has come to rest. */
	static final double SETTLED_SPEED = 0.02D;
	static final double DRIFT = 0.12D;
	/** Displacement beyond which the anchor is given up (the body was moved somewhere else entirely). */
	static final double LOST_ANCHOR = 6.0D;
	/** Ticks between re-checks of whether the body is within reach of a lethal brink. */
	static final int RECHECK_TICKS = 4;
	/** Horizontal input acceleration per tick at most (sprinting on the ground), for the look-ahead. */
	private static final double INPUT_ACCELERATION = 0.13D;
	static final double[] BRACE_STEPS = {0.35D, 0.7D, 1.05D, BRACE_REACH};
	private static final double[] LEVEL_BRACE_STEPS = {0.35D, 0.7D, 1.05D, BRACE_REACH, 2.0D, 2.7D};

	private static final Map<ServerPlayer, Memory> MEMORY = WorldMemory.perLife();

	private BrinkGuard() { }

	public record Keys(float forward, float strafe, boolean sneak, boolean braced, boolean jumpRefused, boolean lowerShield, boolean sprint) {
		public Keys(float forward, float strafe, boolean sneak, boolean braced) { this(forward, strafe, sneak, braced, false, false); }

		public Keys(float forward, float strafe, boolean sneak, boolean braced, boolean jumpRefused, boolean lowerShield) {
			this(forward, strafe, sneak, braced, jumpRefused, lowerShield, false);
		}
	}

	/** Absence of a winner differs from an authored frame, including an interaction. */
	public enum InputPresence { NONE, CONTROL, ACTION }

	/** Remembers applied crouch only across a continuous, genuinely idle coast, without taking an anchor. */
	static final class IdleHandoff {
		private boolean crouched;
		private Object level;
		private int tick = Integer.MIN_VALUE;

		boolean hold(InputPresence input, Object level, int tick, boolean grounded, boolean idle, double vx, double vz) {
			boolean continuous = this.level == level && tick - this.tick == 1;
			this.level = level;
			this.tick = tick;
			// SETTLED_SPEED is an anchor heuristic, not rest: even a sub-threshold slide can cross a lip.
			// Wait for vanilla to zero both horizontal components, rather than releasing at a chosen speed.
			crouched &= input == InputPresence.NONE && continuous && grounded && idle
					&& Double.isFinite(vx) && Double.isFinite(vz) && (vx != 0.0D || vz != 0.0D);
			return crouched;
		}

		void applied(InputPresence input, boolean grounded, boolean sneak) {
			if (input != InputPresence.NONE) crouched = grounded && sneak;
		}

		void clear() {
			crouched = false;
			level = null;
			tick = Integer.MIN_VALUE;
		}
	}

	private static final class Memory {
		private final IdleHandoff handoff = new IdleHandoff();
		private Vec3 anchor;
		private Vec3 bracePoint;
		private boolean near;
		private boolean needsFooting;
		private int recheck;
		private int ownJump;
		private boolean sprintKey;
		private boolean sneakSet;
		private Vec3 destination;
		private int destinationTick;
		/** The route's active waypoint and steering target this tick (see plannedStep): where a planned drop lands. */
		private Vec3 plannedTarget;
		private Vec3 plannedSteer;
		private int plannedTick = -1000;
		/** Where the body last stood on supported ground (its take-off point once it is airborne). */
		private Vec3 footing;
		private boolean wasOnGround;
		private int lastHurtTime;
		/** An airborne body that left the ground without its own jump and with upward motion: a hit's knockback hop. */
		private boolean shoved;
		/** The rule body.landHop holds the keys of this flight (see steeredHop). */
		private boolean steering;
		/** The last thing the guard did for the model's view (player.brink.saved): what, where (feet) and when (game time). */
		private String savedWhat;
		private Vec3 savedAt;
		private String savedBelow;
		private long savedTime;
		/** Last tick a model-commanded action other than raw control keys drove the body (see commandedAction). */
		private int actionTick = -1000;
		/** Last tick a brace reflex rule held (see braceArmed); the walk-back after a shove then runs in any stance. */
		private int braceTick = -1000;
		private final java.util.Set<Object> levelHolders = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
		private final java.util.Set<Object> bracingHolders = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
		/** The lava cell the guard last refused a step into, and when (see lavaRefusal). */
		private BlockPos lavaCell;
		private int lavaTick = -1000;
		/** The body's position on the last guard tick: a jump far past any move is a teleport (see TELEPORT_BLOCKS). */
		private Vec3 lastPosition;
	}

	/** Horizontal distance in one tick past any walk, sprint or shove: the body was teleported (a pearl, a command). */
	static final double TELEPORT_BLOCKS = 2.0D;

	/** The lava cell this body's keys were last refused a step into, within {@link LavaStep#REFUSAL_TICKS}. */
	public static synchronized BlockPos lavaRefusal(ServerPlayer player) {
		Memory memory = MEMORY.get(player);
		return memory == null || memory.lavaCell == null || player.tickCount - memory.lavaTick > LavaStep.REFUSAL_TICKS ? null : memory.lavaCell;
	}

	/** The tick of this body's last lava refusal (see lavaRefusal), or -1000 when there was none. */
	public static synchronized int lavaRefusalTick(ServerPlayer player) {
		Memory memory = MEMORY.get(player);
		return memory == null ? -1000 : memory.lavaTick;
	}

	/** Every grounded take-off is checked: a held jump refreshes the own-jump window, so that window cannot gate this. */
	static boolean checksJumpLanding(boolean jump, boolean brace, boolean onGround, boolean fireResistant) {
		return jump && !brace && onGround && !fireResistant;
	}

	/** The lava cell a jump taken now would touch at take-off height, simulated tick by tick to past its last landing. */
	static BlockPos jumpLava(LavaStep.Read read, AABB box, double motionX, double motionZ, double[] heading, boolean sprint) {
		double[] launch = jumpLaunch(motionX, motionZ, heading, sprint);
		return LavaStep.jumpPath(read, box, launch[0], launch[1], heading, jumpAirControl(sprint), JUMP_AIR_TICKS + 2);
	}

	/** On every grounded moving tick, except a take-off whose whole path the jump check passed. */
	static boolean stepCheckRuns(boolean moving, boolean onGround, boolean fireResistant, boolean takeOffChecked) {
		return moving && onGround && !fireResistant && !takeOffChecked;
	}

	/** Forget a refusal once its walker sealed the cell or planned round it. */
	public static synchronized void clearLavaRefusal(ServerPlayer player) {
		Memory memory = MEMORY.get(player);
		if (memory != null) memory.lavaCell = null;
	}

	/** Keep a commanded fight/stance on its deck, including survivable drops; released by that action on exit. */
	public static synchronized void keepLevel(ServerPlayer player, Object owner, boolean hold) {
		keepLevel(player, owner, hold, true);
	}

	public static synchronized void keepLevel(ServerPlayer player, Object owner, boolean hold, boolean brace) {
		Memory memory = MEMORY.computeIfAbsent(player, ignored -> new Memory());
		if (hold) memory.levelHolders.add(owner);
		else memory.levelHolders.remove(owner);
		if (hold && brace) memory.bracingHolders.add(owner);
		else memory.bracingHolders.remove(owner);
	}

	/** A braced level stance needs a glance at the floor before it can lean inward onto known footing. */
	public static synchronized boolean needsFooting(ServerPlayer player) {
		Memory memory = MEMORY.get(player);
		return memory != null && !memory.levelHolders.isEmpty() && memory.needsFooting;
	}

	/** The destination of the movement action driving the body this tick; raw control keys carry none. */
	public static synchronized void commandedDestination(ServerPlayer player, Vec3 destination) {
		Memory memory = MEMORY.computeIfAbsent(player, ignored -> new Memory());
		memory.destination = destination;
		memory.destinationTick = player.tickCount;
	}

	/** The route cells a navigation steps to this tick: in the Nether an unseen-bottom drop is taken only onto one. */
	public static synchronized void plannedStep(ServerPlayer player, Vec3 target, Vec3 steer) {
		Memory memory = MEMORY.computeIfAbsent(player, ignored -> new Memory());
		memory.plannedTarget = target;
		memory.plannedSteer = steer;
		memory.plannedTick = player.tickCount;
	}

	/** A commanded action other than raw keys drives the body this tick; the shove walk-back runs only then. */
	public static synchronized void commandedAction(ServerPlayer player) {
		MEMORY.computeIfAbsent(player, ignored -> new Memory()).actionTick = player.tickCount;
	}

	/** Ticks a brace rule keeps the walk-back on after its condition (an edge near) last held: a shove's whole hop. */
	static final int BRACE_HOLD_TICKS = 40;

	public static synchronized void braceArmed(ServerPlayer player) {
		MEMORY.computeIfAbsent(player, ignored -> new Memory()).braceTick = player.tickCount;
	}

	private static boolean commandedMove(ServerPlayer player, Memory memory) {
		return memory.destination != null && player.tickCount - memory.destinationTick <= 2;
	}

	/** A commanded action, a level-keeping stance or an item in use; raw keys, a program's keys and idling are not. */
	private static boolean inStance(ServerPlayer player, Memory memory) {
		return !memory.levelHolders.isEmpty() || player.isUsingItem() || player.tickCount - memory.actionTick <= 2
				|| commandedMove(player, memory) || player.tickCount - memory.braceTick <= BRACE_HOLD_TICKS;
	}

	/** What the guard did for this body since game time {@code since}, so the action's result can say why. */
	public static synchronized String savedSince(ServerPlayer player, long since) {
		Memory memory = MEMORY.get(player);
		if (memory == null || memory.savedWhat == null || memory.savedTime < since) return null;
		return "at a brink the body " + ("jump refused".equals(memory.savedWhat) ? "refused a jump" : memory.savedWhat)
				+ " at " + Mth.floor(memory.savedAt.x) + "," + Mth.floor(memory.savedAt.y + 1.0E-4D) + "," + Mth.floor(memory.savedAt.z)
				+ " (below: " + memory.savedBelow + ")";
	}

	/** The lethal or unseen drop a body takes when the only block under it breaks; null for a seen survivable fall or water. */
	public static Fall dropThroughFloor(ServerPlayer player, BlockPos removed) {
		// Scan from the bottom of the removed block. Moving down a whole block would skip the cell
		// immediately below a bottom slab, including a possible landing or lava.
		AABB box = player.getBoundingBox();
		double height = box.minY - removed.getY();
		int blocks = Mth.ceil(height - 1.0E-7D);
		Fall lower = fall(ObservedTerrain.of(player), box.move(0.0D, -height, 0.0D), player.level().getMinY(),
				(x, y, z) -> VoidColumn.below(player.level(), x, y, z), player.fallDistance + blocks,
				player.getHealth() + player.getAbsorptionAmount(), true);
		return lower == null || lower.unknown() ? lower : new Fall(lower.below(), lower.drop() + blocks);
	}

	private static boolean destinationBelow(ServerPlayer player, Memory memory) {
		return memory.destination != null && player.tickCount - memory.destinationTick <= 2
				&& Mth.floor(memory.destination.y) < Mth.floor(player.getY() + 1.0E-4D);
	}

	/** Horizontal reach (blocks) from the feet within which a lower point is the landing of the step being taken. */
	static final double LANDING_REACH = 1.5D;

	/**
	 * Outside the Nether any destination below the feet allows stepping off an unseen edge (a walk into a cave). In the
	 * Nether an unseen bottom is mostly lava sea, so only a planned landing within {@link #LANDING_REACH} allows it.
	 */
	static boolean unseenDropAllowed(boolean nether, Vec3 feet, Vec3... planned) {
		int feetY = Mth.floor(feet.y + 1.0E-4D);
		for (Vec3 point : planned) {
			if (point == null) continue;
			int below = feetY - Mth.floor(point.y + 1.0E-4D);
			if (below <= 0) continue;
			if (!nether) return true;
			if (below <= dev.agaminggod.mineagen.client.navigation.LocalPathfinder.MAX_DROP_BLOCKS
					&& Math.hypot(point.x - feet.x, point.z - feet.z) <= LANDING_REACH) return true;
		}
		return false;
	}

	private static boolean unseenDropAllowed(ServerPlayer player, Memory memory) {
		if (!commandedMove(player, memory)) return false;
		if (player.level().dimension() != net.minecraft.world.level.Level.NETHER)
			return unseenDropAllowed(false, player.position(), memory.destination);
		boolean stepping = player.tickCount - memory.plannedTick <= 2;
		return unseenDropAllowed(true, player.position(), memory.destination,
				stepping ? memory.plannedTarget : null, stepping ? memory.plannedSteer : null);
	}

	/** Whether the guard holds this body's sneak now (so an interaction that wants no secondary use can lift it). */
	public static synchronized boolean holdsSneak(ServerPlayer player) {
		Memory memory = MEMORY.get(player);
		return memory != null && memory.sneakSet;
	}

	/**
	 * One tick before the body moves: returns the keys to move with (see {@link #applySneak} for the sneak).
	 * {@code sprintKey} is the sprint the body takes this tick, so a sprint jump from a standstill is judged as one.
	 */
	public static synchronized Keys tick(ServerPlayer player, float forward, float strafe, boolean sneak, boolean jump,
			boolean clickUse, InputPresence input, boolean sprintKey) {
		Memory memory = MEMORY.computeIfAbsent(player, ignored -> new Memory());
		memory.sprintKey = sprintKey;
		boolean grounded = eligible(player) && player.onGround() && !player.onClimbable() && memory.ownJump == 0;
		boolean idle = forward == 0.0F && strafe == 0.0F && !jump && !clickUse && !player.isUsingItem();
		Vec3 motion = player.getDeltaMovement();
		boolean handoff = memory.handoff.hold(input, player.level(), player.tickCount, grounded, idle, motion.x, motion.z);
		if (handoff) {
			memory.anchor = null;
			memory.bracePoint = null;
		}
		// Keep the normal guard running: a rising shove still needs its take-off-point walk-back.
		Keys guarded = tick(player, memory, forward, strafe, sneak, jump, clickUse);
		Keys keys = handoffKeys(guarded, handoff);
		if (handoff) {
			memory.anchor = null;
			memory.bracePoint = null;
			if (keys != guarded) memory.sneakSet = !sneak;
		}
		memory.handoff.applied(input, grounded && !jump && !clickUse && !player.isUsingItem(), keys.sneak());
		return keys;
	}

	static Keys handoffKeys(Keys guarded, boolean handoff) {
		if (!handoff || guarded.sneak() || guarded.forward() != 0.0F || guarded.strafe() != 0.0F
				|| guarded.lowerShield() || guarded.jumpRefused()) return guarded;
		return new Keys(guarded.forward(), guarded.strafe(), true, guarded.braced(), false, false);
	}

	/** A new physical winner supersedes any pending coast, even if it is released again before the next guard tick. */
	public static synchronized void inputChanged(ServerPlayer player) {
		Memory memory = MEMORY.get(player);
		if (memory != null) memory.handoff.clear();
	}

	private static Keys tick(ServerPlayer player, Memory memory, float forward, float strafe, boolean sneak, boolean jump, boolean clickUse) {
		if (!eligible(player)) {
			memory.anchor = null;
			memory.ownJump = 0;
			return release(player, memory, forward, strafe, sneak);
		}
		// A teleported body keeps no spot from before it: walking back there can cross an open lip.
		Vec3 position = player.position();
		if (memory.lastPosition != null && horizontal(position, memory.lastPosition) > TELEPORT_BLOCKS) {
			memory.anchor = null;
			memory.bracePoint = null;
			memory.footing = null;
			memory.shoved = false;
		}
		memory.lastPosition = position;
		boolean keepLevel = !memory.levelHolders.isEmpty();
		boolean brace = !memory.bracingHolders.isEmpty();
		memory.needsFooting = false;
		if (!brace) memory.bracePoint = null;
		WalkabilityView world = null;
		// Commanded moves may jump to a destination below the lip; every other jump is judged by refusedForEverySource.
		Fall refusedFall = null;
		if (jump && !brace && player.onGround()) {
			Fall landing = jumpLandsLethal(player, worldHeading(player.getYRot(), forward, strafe), jumpSprints(player, memory, forward));
			if (commandedMove(player, memory)) refusedFall = landing != null && landing.unknown() && unseenDropAllowed(player, memory) ? null : landing;
			else if (refusedForEverySource(landing, player.level().dimension() == net.minecraft.world.level.Level.NETHER,
					HazardExits.fireResistant(player))) refusedFall = landing;
		}
		if (LandHop.ON && refusedFall == null && jump && !brace && player.onGround()) {
			double[] heading = worldHeading(player.getYRot(), forward, strafe);
			Vec3 now = player.getDeltaMovement();
			refusedFall = LandHop.doomed(LandHop.scene(player, position, unseenDropAllowed(player, memory)), player.getBoundingBox(),
					jumpLaunch(now.x, now.z, heading, jumpSprints(player, memory, forward)), heading, LandHop.air(player, sneak),
					LandHop.headings(player.getYRot()), LandHop.STEER_AIR);
			if (refusedFall != null && (!"jump refused".equals(memory.savedWhat) || player.level().getGameTime() - memory.savedTime > SAVED_FACT_TICKS))
				LandHop.log(player, "refused", refusedFall);
		}
		boolean refuseJump = refusedFall != null;
		// A jump that would come down in lava at take-off height is refused like one over a lethal drop.
		boolean takeOffChecked = false;
		if (!refuseJump && checksJumpLanding(jump, brace, player.onGround(), HazardExits.fireResistant(player))) {
			double[] heading = worldHeading(player.getYRot(), forward, strafe);
			Vec3 now = player.getDeltaMovement();
			BlockPos lava = jumpLava((x, y, z) -> player.level().getBlockState(new BlockPos(x, y, z)), player.getBoundingBox(),
					now.x, now.z, heading, jumpSprints(player, memory, forward));
			takeOffChecked = lava == null;
			if (lava != null) {
				refuseJump = true;
				memory.lavaCell = lava;
				memory.lavaTick = player.tickCount;
				saved(player, memory, "refused a jump into lava at " + lava.getX() + "," + lava.getY() + "," + lava.getZ(), new Fall("lava", 0));
			}
		}
		if (refuseJump) {
			jump = false;
			if (refusedFall != null) saved(player, memory, "jump refused", refusedFall);
		}
		memory.ownJump = brace || refuseJump ? 0 : jump ? OWN_JUMP_TICKS : Math.max(0, memory.ownJump - 1);
		// A shove: the body leaves the ground going up without its own jump (vanilla knockback lifts a grounded body 0.4).
		// Seen on the take-off tick (the hit set the motion after the last move) or the first airborne one.
		boolean onGround = player.onGround();
		Vec3 lift = player.getDeltaMovement();
		boolean hurtNow = player.hurtTime > memory.lastHurtTime;
		memory.lastHurtTime = player.hurtTime;
		if (memory.footing != null && (hurtNow && !onGround || memory.ownJump == 0 && lift.y > SHOVE_LIFT && (onGround || memory.wasOnGround))) memory.shoved = true;
		else if (onGround) memory.shoved = false;
		if (onGround && !memory.shoved && !unsupported(player, 0.0D, 0.0D)) memory.footing = player.position();
		memory.wasOnGround = onGround;
		if (memory.shoved && inStance(player, memory) && !destinationBelow(player, memory)) {
			Vec3 to = memory.footing;
			double dx = to.x - player.getX(), dz = to.z - player.getZ();
			if (dx * dx + dz * dz <= DRIFT * DRIFT) {
				dx = -lift.x;
				dz = -lift.z;
			}
			if (dx * dx + dz * dz > 1.0E-4D) {
				world = ObservedTerrain.of(player);
				Fall landing = shoveLanding(player, world, to.y);
				boolean shield = shieldRaised(player);
				ShoveBack.Back back = ShoveBack.ON ? ShoveBack.back(player, to, unseenDropAllowed(player, memory), landing, forward, strafe, sneak, shield) : null;
				if (back != null) landing = back.from();
				if (landing != null) {
					float[] keys = back != null ? new float[] {back.forward(), back.strafe()} : keysToward(player.getYRot(), dx, dz);
					boolean sprint = back != null && back.sprint();
					if (back != null && onGround) ShoveBack.log(player, back);
					if (!"walked back after a hit".equals(memory.savedWhat) || player.level().getGameTime() - memory.savedTime > SAVED_FACT_TICKS)
						saved(player, memory, "walked back after a hit", landing);
					memory.sneakSet = false;
					return new Keys(keys[0], keys[1], false, true, false, shield, sprint);
				}
			}
		}
		Keys steered = LandHop.ON ? steeredHop(player, memory, forward, strafe, sneak) : null;
		if (steered != null) return steered;
		boolean idle = forward == 0.0F && strafe == 0.0F && !jump;
		if (!idle && !keepLevel) memory.anchor = null;
		else if (memory.anchor != null && horizontal(player.position(), memory.anchor) > LOST_ANCHOR && player.onGround()) memory.anchor = null;
		// Anchor where the body came to rest, not where the keys were released: mid-slide can be in the fire it just left.
		Vec3 motion = player.getDeltaMovement();
		boolean settled = motion.x * motion.x + motion.z * motion.z < SETTLED_SPEED * SETTLED_SPEED;
		if ((idle && settled || keepLevel) && memory.anchor == null && player.onGround()) {
			memory.anchor = player.position();
			memory.recheck = 0;
		}
		// Releasing an action clears its crouch. Keep a stationary body on magma safe during the model's next turn.
		boolean hold = idle && !clickUse && onMagma(player), braced = false, lowerShield = false;
		float keysForward = forward, keysStrafe = strafe;
		// Still: keep the commanded spot while a lethal brink is within reach of the body.
		if ((idle || keepLevel) && memory.anchor != null && memory.ownJump == 0) {
			if (memory.recheck-- <= 0 || keepLevel) {
				world = ObservedTerrain.of(player);
				memory.near = nearLethal(player, world, keepLevel, brace);
				memory.recheck = RECHECK_TICKS;
			}
			if (memory.near) {
				braced = true;
				// A raised shield cannot undo a whole knockback hop at a lip: gain room on seen footing before the hit.
				Vec3 inward = null;
				if (brace && idle && player.onGround()) {
					if (memory.bracePoint != null && (horizontal(player.position(), memory.bracePoint) < 0.2D
							|| !supportedGoal(world, player, memory.bracePoint))) memory.bracePoint = null;
					if (memory.bracePoint == null) memory.bracePoint = bracePoint(world, player.getX(), player.getY(), player.getZ());
					inward = memory.bracePoint;
				}
				if (inward != null) {
					float[] keys = keysToward(player.getYRot(), inward.x - player.getX(), inward.z - player.getZ());
					keysForward = keys[0];
					keysStrafe = keys[1];
					memory.anchor = inward;
					return release(player, memory, keysForward, keysStrafe, sneak, true);
				}
				memory.needsFooting = brace && player.onGround()
						&& world instanceof ObservedTerrain observed && observed.unknownReads() > 0;
				double dx = memory.anchor.x - player.getX(), dz = memory.anchor.z - player.getZ();
				if (dx * dx + dz * dz > DRIFT * DRIFT && (idle || !player.onGround())) {
					// Walking back, away from the brink, upright: crouching would cut the step to 0.3 (and a raised
					// shield already cuts it to 0.2), too slow to undo one hit's shove before the next.
					float[] keys = keysToward(player.getYRot(), dx, dz);
					keysForward = keys[0];
					keysStrafe = keys[1];
					// In the air the shield comes down so the walk-back runs at full speed.
					lowerShield = !player.onGround() && shieldRaised(player);
				} else {
					// Settled: crouched, so a slide over the lip is clipped. A click on a block while crouched is vanilla's
					// secondary use (no chest opens): that tick stays upright.
					hold = (!keepLevel || idle) && !clickUse;
					if (ShoveBack.ON && hold && idle && !refuseJump && ShoveBack.standsUpright(player, settled)) {
						memory.sneakSet = false;
						return new Keys(forward, strafe, sneak, true);
					}
				}
			} else if (keepLevel && player.onGround()) {
				// The last supported interior point survives an incoming hit even while movement keys are held.
				memory.anchor = player.position();
			}
		}
		// Moving: the whole body would be over a lethal column within two ticks.
		boolean moving = keysForward != 0.0F || keysStrafe != 0.0F || !settled;
		// The guard's own walk-back stops at any drop that hurts, not only one that kills.
		boolean guardKeys = keysForward != forward || keysStrafe != strafe;
		if (!hold && moving && (memory.ownJump == 0 || LandHop.ON && !jump) && player.onGround()) {
			double[] heading = worldHeading(player.getYRot(), keysForward, keysStrafe);
			double dx = (motion.x + heading[0] * INPUT_ACCELERATION) * 2.0D, dz = (motion.z + heading[1] * INPUT_ACCELERATION) * 2.0D;
			if (unsupported(player, dx, dz)) {
				if (world == null) world = ObservedTerrain.of(player);
				AABB over = player.getBoundingBox().move(dx, 0.0D, dz);
				Fall drop = fall(player, world, over);
				if (drop == null && guardKeys) drop = hurtingFall(player, world, over);
				boolean refused = drop != null && (!drop.unknown() || !unseenDropAllowed(player, memory));
				hold = keepLevel || refused;
				// The move learns why its keys stopped (savedSince is appended to the action's result).
				if (refused && !guardKeys) saved(player, memory, "stopped at an edge", drop);
			}
		}
		// A supported step whose box would touch lava before its coast ends (LavaStep.refused) is not taken, whoever sent the
		// keys: the fall check above sees lava only below an unsupported box.
		if (stepCheckRuns(moving, player.onGround(), HazardExits.fireResistant(player), takeOffChecked)) {
			double[] heading = worldHeading(player.getYRot(), keysForward, keysStrafe);
			BlockPos lava = LavaStep.refused((x, y, z) -> player.level().getBlockState(new BlockPos(x, y, z)), player.getBoundingBox(),
					motion.x, motion.z, heading, INPUT_ACCELERATION);
			if (lava != null) {
				memory.lavaCell = lava;
				memory.lavaTick = player.tickCount;
				saved(player, memory, "refused a step into lava at " + lava.getX() + "," + lava.getY() + "," + lava.getZ(), new Fall("lava", 0));
				memory.sneakSet = !sneak;
				return new Keys(0.0F, 0.0F, true, braced, refuseJump, false);
			}
		}
		// A refused jump also holds sneak: forward and sprint would walk the body off the same lip.
		if (refuseJump) hold = true;
		if (!hold) {
			Keys keys = release(player, memory, keysForward, keysStrafe, sneak, braced);
			return lowerShield ? new Keys(keys.forward(), keys.strafe(), keys.sneak(), keys.braced(), false, true) : keys;
		}
		memory.sneakSet = !sneak;
		return new Keys(keysForward, keysStrafe, true, braced, refuseJump, false);
	}

	/** Upward motion past which a grounded body without its own jump was lifted by a hit (vanilla knockback: 0.4). */
	static final double SHOVE_LIFT = 0.2D;
	/** A jump now gets sprint's boost when the body sprints or holds sprint with forward. */
	private static boolean jumpSprints(ServerPlayer player, Memory memory, float forward) {
		return player.isSprinting() || memory.sprintKey && forward > 0.0F;
	}

	/**
	 * A self-keyed jump is refused for lava, fire, the void or a killing fall, and in the Nether for an unseen bottom. Fire
	 * resistance allows lava or fire, never a killing fall or the void.
	 */
	static boolean refusedForEverySource(Fall landing, boolean nether, boolean fireResistant) {
		if (landing == null) return false;
		if (fireResistant && ("lava".equals(landing.below()) || "fire".equals(landing.below()))) return false;
		return !landing.unknown() || nether;
	}

	/** Ticks the guard's last save stays in the model's view (player.brink.saved). */
	static final int SAVED_FACT_TICKS = 100;

	/** Keys that bring an airborne body down on floor when its own would not, from the last tick on which waiting is safe; else null. */
	private static Keys steeredHop(ServerPlayer player, Memory memory, float forward, float strafe, boolean sneak) {
		LandHop.Flight flight = player.onGround() ? null : LandHop.flight(player);
		boolean steering = memory.steering;
		memory.steering = false;
		if (steering && player.onGround()) LandHop.log(player, "landed", null);
		if (flight == null) return null;
		LandHop.Scene scene = LandHop.scene(player, memory.footing, unseenDropAllowed(player, memory));
		double[] own = worldHeading(player.getYRot(), forward, strafe);
		double ownAir = LandHop.air(player, sneak);
		Fall end = LandHop.end(scene, flight, own, ownAir);
		if (end == null) return null;
		double[][] headings = LandHop.headings(player.getYRot());
		if (!steering && LandHop.canWait(scene, flight, own, ownAir, headings, LandHop.STEER_AIR)) return null;
		double[] to = LandHop.landing(scene, flight, headings, LandHop.STEER_AIR);
		if (to == null) return null;
		if (!steering) {
			saved(player, memory, "steered a hop back onto floor", end);
			LandHop.log(player, "steered", end);
		}
		memory.steering = true;
		memory.sneakSet = false;
		float[] keys = to[0] == 0.0D && to[1] == 0.0D ? new float[] {0.0F, 0.0F} : keysToward(player.getYRot(), to[0], to[1]);
		return new Keys(keys[0], keys[1], false, true, false, shieldRaised(player));
	}

	private static boolean shieldRaised(ServerPlayer player) {
		return player.isUsingItem() && player.getUseItem().is(net.minecraft.world.item.Items.SHIELD);
	}

	private static void saved(ServerPlayer player, Memory memory, String what, Fall fall) {
		memory.savedWhat = what;
		memory.savedAt = player.position();
		memory.savedBelow = fall.unknown() ? "unseen" : fall.below();
		memory.savedTime = player.level().getGameTime();
	}

	/**
	 * The lethal or unseen drop a keyless hop comes down over at take-off height {@code floorY} (vanilla air drag 0.91,
	 * gravity 0.08 with 0.98 drag), or null.
	 */
	static Fall shoveLanding(ServerPlayer player, WalkabilityView world, double floorY) {
		Vec3 v = player.getDeltaMovement();
		double[] shift = shoveDisplacement(v.x, v.y, v.z, player.getY() - floorY);
		AABB landing = player.getBoundingBox().move(shift[0], floorY - player.getY(), shift[1]);
		if (!unsupportedAt(player, landing)) return null;
		Fall deadly = fall(player, world, landing);
		return deadly != null || !ShoveBack.ON ? deadly : ShoveBack.costly(hurtingFall(player, world, landing), player.fallDistance,
				player.getHealth() + player.getAbsorptionAmount());
	}

	/** Horizontal (x, z) a keyless hop still covers from motion (vx, vy, vz) at {@code above} blocks over its floor. */
	static double[] shoveDisplacement(double vx, double vy, double vz, double above) {
		double x = 0.0D, z = 0.0D, y = above;
		for (int tick = 0; tick < 40; tick++) {
			x += vx;
			z += vz;
			y += vy;
			vx *= 0.91D;
			vz *= 0.91D;
			vy = (vy - 0.08D) * 0.98D;
			if (vy < 0.0D && y <= 1.0E-3D) break;
		}
		return new double[] {x, z};
	}

	/** Ticks a jump from level ground stays airborne before it lands at its take-off height (vanilla: 0.42 up, 0.08 gravity). */
	static final int JUMP_AIR_TICKS = 12;

	/**
	 * First airborne tick at which a jump can come down on footing at its take-off height: the feet are 1.25 above it at
	 * ticks 5 to 7 and still 1.0 above at tick 8, so a landing judged there is footing the body flies over.
	 */
	static final int JUMP_FIRST_LANDING_TICK = 10;

	/** Horizontal (x, z) of a jump after {@code ticks} airborne: take-off push, sprint boost, air control and drag. */
	static double[] jumpDisplacement(double motionX, double motionZ, double[] heading, boolean sprint, int ticks) {
		double[] launch = jumpLaunch(motionX, motionZ, heading, sprint);
		double vx = launch[0], vz = launch[1];
		double air = jumpAirControl(sprint), x = 0.0D, z = 0.0D;
		for (int tick = 0; tick < ticks; tick++) {
			x += vx;
			z += vz;
			vx = vx * 0.91D + heading[0] * air;
			vz = vz * 0.91D + heading[1] * air;
		}
		return new double[] {x, z};
	}

	/** A jump's horizontal velocity as it leaves the ground: the motion now plus the take-off tick's push and sprint boost. */
	static double[] jumpLaunch(double motionX, double motionZ, double[] heading, boolean sprint) {
		return new double[] {motionX + heading[0] * (INPUT_ACCELERATION + (sprint ? 0.2D : 0.0D)),
				motionZ + heading[1] * (INPUT_ACCELERATION + (sprint ? 0.2D : 0.0D))};
	}

	/** Vanilla air control a tick along the keys' heading (0.02, 0.026 sprinting). */
	static double jumpAirControl(boolean sprint) {
		return sprint ? 0.026D : 0.02D;
	}

	/**
	 * Whether a jump now lands the whole body over a known lethal drop or unseen bottom: any safe landing tick (10 to 14)
	 * allows it, and a wall on the way stops it short.
	 */
	static Fall jumpLandsLethal(ServerPlayer player, double[] heading, boolean sprint) {
		Vec3 motion = player.getDeltaMovement();
		AABB box = player.getBoundingBox();
		WalkabilityView world = null;
		Fall last = null;
		for (int ticks = JUMP_FIRST_LANDING_TICK; ticks <= JUMP_AIR_TICKS + 2; ticks++) {
			double[] shift = jumpDisplacement(motion.x, motion.z, heading, sprint, ticks);
			double length = Math.hypot(shift[0], shift[1]);
			if (length < 1.0E-6D) return null;
			AABB landing = box;
			boolean walled = false;
			for (double d = 0.25D; d <= length + 1.0E-6D; d += 0.25D) {
				AABB next = box.move(shift[0] * d / length, 0.0D, shift[1] * d / length);
				if (!player.level().noCollision(player, next.move(0.0D, 1.0D, 0.0D).deflate(1.0E-3D))) { walled = true; break; }
				if (!player.level().noCollision(player, next.deflate(1.0E-3D))) return null;
				landing = next;
			}
			if (walled && landing == box) return null;
			if (!walled) landing = box.move(shift[0], 0.0D, shift[1]);
			if (!unsupportedAt(player, landing)) return null;
			if (world == null) world = ObservedTerrain.of(player);
			Fall here = fall(player, world, landing);
			if (here == null) return null;
			last = worse(last, here);
		}
		return last;
	}

	/** A known lethal landing outweighs an unseen bottom further on, so a seen pool is not hidden by the dark past it. */
	static Fall worse(Fall so, Fall next) {
		if (so == null) return next;
		return so.unknown() && !next.unknown() ? next : so;
	}

	/** Compare actual supported steps; an averaged inward direction can point into a hole in the deck. */
	static Vec3 bracePoint(WalkabilityView world, double x, double y, double z) {
		double best = braceRoom(world, x, y, z) + 0.5D;
		Vec3 point = null;
		for (double d : new double[]{0.5D, 1.0D, 1.5D}) {
			for (int heading = 0; heading < 8; heading++) {
				double angle = heading * Math.PI / 4.0D;
				double nx = Mth.floor(x + Math.cos(angle) * d) + 0.5D, nz = Mth.floor(z + Math.sin(angle) * d) + 0.5D;
				double distance = Math.hypot(nx - x, nz - z);
				if (distance < 0.25D || distance > 1.75D) continue;
				if (!levelFooting(world, x, y, z, new double[]{(nx - x) / distance, (nz - z) / distance}, distance)) continue;
				double score = braceRoom(world, nx, y, nz);
				if (score > best) { best = score; point = new Vec3(nx, y, nz); }
			}
		}
		return point;
	}

	private static boolean supportedGoal(WalkabilityView world, ServerPlayer player, Vec3 goal) {
		double dx = goal.x - player.getX(), dz = goal.z - player.getZ(), distance = Math.hypot(dx, dz);
		return distance > 0 && levelFooting(world, player.getX(), player.getY(), player.getZ(), new double[]{dx / distance, dz / distance}, distance);
	}

	private static double braceRoom(WalkabilityView world, double x, double y, double z) {
		double room = 0;
		for (int heading = 0; heading < 8; heading++) {
			double angle = heading * Math.PI / 4.0D;
			for (double d = 0.5D; d <= 2.0D; d += 0.5D) {
				GridPosition at = new GridPosition(Mth.floor(x + Math.cos(angle) * d), Mth.floor(y), Mth.floor(z + Math.sin(angle) * d));
				WalkabilityView.Cell feet = world.cellAt(at), head = world.cellAt(at.above());
				if (feet == WalkabilityView.Cell.UNLOADED || head == WalkabilityView.Cell.UNLOADED) break;
				if (!CombatPlanning.open(world, at) || !CombatPlanning.open(world, at.above())) {
					if (feet != WalkabilityView.Cell.HAZARD && head != WalkabilityView.Cell.HAZARD) room += 2.5D - d;
					break;
				}
				if (!world.isStandable(at)) break;
				room += 0.5D;
			}
		}
		return room;
	}

	static boolean levelFooting(WalkabilityView world, double x, double y, double z, double[] direction) {
		return levelFooting(world, x, y, z, direction, 1.5D);
	}

	private static boolean levelFooting(WalkabilityView world, double x, double y, double z, double[] direction, double distance) {
		for (double d = 0.25D; d <= distance; d += 0.25D) {
			if (!world.isStandable(new GridPosition(Mth.floor(x + direction[0] * d), Mth.floor(y), Mth.floor(z + direction[1] * d)))) return false;
		}
		return true;
	}

	/** The keys unchanged (a body the guard does not drive), lifting a sneak the guard had set. */
	public static synchronized Keys passThrough(ServerPlayer player, float forward, float strafe, boolean sneak) {
		Memory memory = MEMORY.get(player);
		if (memory == null) return new Keys(forward, strafe, sneak || player.isShiftKeyDown(), false);
		memory.anchor = null;
		memory.bracePoint = null;
		memory.handoff.clear();
		return release(player, memory, forward, strafe, sneak);
	}

	/** Applies the guard's sneak: sets the shift key when it differs, and lifts sprint while the guard crouches the body. */
	public static void applySneak(ServerPlayer player, Keys keys) {
		if (player.isShiftKeyDown() != keys.sneak()) player.setShiftKeyDown(keys.sneak());
		if (keys.sneak() && player.isSprinting()) player.setSprinting(false);
	}

	private static Keys release(ServerPlayer player, Memory memory, float forward, float strafe, boolean sneak) {
		return release(player, memory, forward, strafe, sneak, false);
	}

	private static Keys release(ServerPlayer player, Memory memory, float forward, float strafe, boolean sneak, boolean braced) {
		boolean was = memory.sneakSet;
		memory.sneakSet = false;
		// Only a sneak the guard set is lifted; otherwise the shift key stays as the input (or an action) left it.
		return new Keys(forward, strafe, was ? sneak : sneak || player.isShiftKeyDown(), braced);
	}

	/** Include the trailing edge of the feet when leaving a hot block, not only the centre support. */
	static boolean onMagma(ServerPlayer player) {
		if (!player.onGround()) return false;
		AABB box = player.getBoundingBox();
		int y = (int) Math.floor(box.minY - 0.01D);
		for (int x = (int) Math.floor(box.minX + 1.0E-5D); x <= (int) Math.floor(box.maxX - 1.0E-5D); x++)
			for (int z = (int) Math.floor(box.minZ + 1.0E-5D); z <= (int) Math.floor(box.maxZ - 1.0E-5D); z++)
				if (player.level().getBlockState(new BlockPos(x, y, z)).is(Blocks.MAGMA_BLOCK)) return true;
		return false;
	}

	private static boolean eligible(ServerPlayer player) {
		return player.isAlive() && !player.isSpectator() && !player.getAbilities().flying && !player.isPassenger()
				&& !player.isFallFlying() && !player.isInWater() && !player.isInLava() && (!player.onClimbable() || player.onGround());
	}

	/** Vanilla's Player.canFallAtLeast for the body's box shifted by (dx, dz): nothing under it within a step. */
	public static boolean unsupported(ServerPlayer player, double dx, double dz) {
		return unsupportedAt(player, player.getBoundingBox().move(dx, 0.0D, dz));
	}

	/** A small shove any way could drop the body to a lethal or unseen bottom; with {@code keepLevel}, any drop off its deck counts. */
	private static boolean nearLethal(ServerPlayer player, WalkabilityView world, boolean keepLevel, boolean brace) {
		AABB box = player.getBoundingBox();
		Memory memory = MEMORY.get(player);
		if (keepLevel && memory != null && memory.anchor != null) box = box.move(0.0D, memory.anchor.y - player.getY(), 0.0D);
		// An unseen bottom counts too: a shoved body has not looked behind it, and walking back to where it stood is safe.
		// A level-keeping stance counts every drop off its deck.
		java.util.function.Function<AABB, Fall> drops = keepLevel ? shifted -> OFF_DECK : shifted -> fall(player, world, shifted);
		return brinkWithin(box, brace ? LEVEL_BRACE_STEPS : BRACE_STEPS, blocked(player), shifted -> unsupportedAt(player, shifted), drops) != null;
	}

	/** Any drop off a level-keeping stance's deck, survivable or not. */
	private static final Fall OFF_DECK = new Fall("drop", 0);

	private static java.util.function.Predicate<AABB> blocked(ServerPlayer player) {
		return shifted -> !player.level().noCollision(player, shifted.deflate(1.0E-3D));
	}

	/**
	 * The first drop {@code drops} names under {@code box} shoved up to the last of {@code reaches} any of eight ways; a
	 * wall or step up that way ends the reach.
	 */
	static Fall brinkWithin(AABB box, double[] reaches, java.util.function.Predicate<AABB> blocked,
			java.util.function.Predicate<AABB> unsupported, java.util.function.Function<AABB, Fall> drops) {
		for (int index = 0; index < 8; index++) {
			double angle = Math.PI / 4.0D * index, cos = Math.cos(angle), sin = Math.sin(angle);
			for (double reach : reaches) {
				AABB shifted = box.move(cos * reach, 0.0D, sin * reach);
				if (blocked.test(shifted)) break;
				if (!unsupported.test(shifted)) continue;
				Fall drop = drops.apply(shifted);
				if (drop != null) return drop;
				break;
			}
		}
		return null;
	}

	/**
	 * The lethal or unseen drop a shove of at most {@link #BRACE_REACH} would put the body over standing at {@code feet}. A
	 * reflex about to stand still under fire asks this first.
	 */
	public static Fall brinkFrom(ServerPlayer player, Vec3 feet, Vec3 shooter) {
		return brinkFrom(player, feet, shooter, BRACE_STEPS);
	}

	/** As {@link #brinkFrom(ServerPlayer, Vec3, Vec3)} for a throw of {@code reach}: a hoglin's hit carries further. */
	public static Fall brinkFrom(ServerPlayer player, Vec3 feet, Vec3 from, double reach) {
		return brinkFrom(player, feet, from, steps(reach));
	}

	/** Inland of {@link #brinkFrom(ServerPlayer, Vec3, Vec3, double)}'s reach, as {@link #inlandStand(ServerPlayer, int, Vec3)}. */
	public static Vec3 inlandStand(ServerPlayer player, int within, Vec3 from, double reach) {
		double[] steps = steps(reach);
		return inlandStand(ObservedTerrain.of(player), player.getX(), player.getY(), player.getZ(), within, at -> brinkFrom(player, at, from, steps) == null);
	}

	/** The brace steps out to {@code reach}: every 0.35 of a block, as {@link #BRACE_STEPS} are. */
	static double[] steps(double reach) {
		int count = Math.max(1, (int) Math.ceil(reach / 0.35D));
		double[] steps = new double[count];
		for (int i = 0; i < count; i++) steps[i] = Math.min(reach, 0.35D * (i + 1));
		return steps;
	}

	private static Fall brinkFrom(ServerPlayer player, Vec3 feet, Vec3 shooter, double[] steps) {
		WalkabilityView world = ObservedTerrain.of(player);
		AABB box = player.getBoundingBox().move(feet.x - player.getX(), feet.y - player.getY(), feet.z - player.getZ());
		double awayX = shooter == null ? 0.0D : feet.x - shooter.x, awayZ = shooter == null ? 0.0D : feet.z - shooter.z;
		return brinkWithin(box, steps, blocked(player), shifted -> unsupportedAt(player, shifted), shifted -> {
			Fall drop = fall(player, world, shifted);
			return shooter == null ? drop : pushSide(drop, box, shifted, awayX, awayZ);
		});
	}

	/** A lethal or unseen drop lies within the longest braced reach: a stance standing still under fire keeps its level. */
	public static boolean exposedDeck(ServerPlayer player) {
		WalkabilityView world = ObservedTerrain.of(player);
		return brinkWithin(player.getBoundingBox(), LEVEL_BRACE_STEPS, blocked(player), shifted -> unsupportedAt(player, shifted),
				shifted -> fall(player, world, shifted)) != null;
	}

	/** A hit pushes away from the shooter: an unseen drop on its side is no brink; a known lethal drop counts either way. */
	static Fall pushSide(Fall drop, AABB box, AABB shifted, double awayX, double awayZ) {
		if (drop == null || !drop.unknown()) return drop;
		double dx = shifted.getCenter().x - box.getCenter().x, dz = shifted.getCenter().z - box.getCenter().z;
		return dx * awayX + dz * awayZ > 0.0D ? drop : null;
	}

	/**
	 * The nearest cell centre within {@code within} blocks on this level, reached straight over seen floor, with no brink
	 * ({@link #brinkFrom}); a player on a bridge edge under fire steps inland before building.
	 */
	public static Vec3 inlandStand(ServerPlayer player, int within, Vec3 shooter) {
		WalkabilityView world = ObservedTerrain.of(player);
		return inlandStand(world, player.getX(), player.getY(), player.getZ(), within, at -> brinkFrom(player, at, shooter) == null);
	}

	static Vec3 inlandStand(WalkabilityView world, double x, double y, double z, int within, java.util.function.Predicate<Vec3> standsClear) {
		// The feet cell as the wall-in takes it (soul sand and slabs put the feet a fraction below the cell's top).
		int feetY = Mth.floor(y + 0.2D);
		double floorY = feetY;
		Vec3 best = null;
		double bestDistance = Double.POSITIVE_INFINITY;
		for (int dx = -within; dx <= within; dx++) {
			for (int dz = -within; dz <= within; dz++) {
				double cx = Mth.floor(x) + dx + 0.5D, cz = Mth.floor(z) + dz + 0.5D, distance = Math.hypot(cx - x, cz - z);
				if (distance > within || distance >= bestDistance) continue;
				if (!world.isStandable(new GridPosition(Mth.floor(cx), feetY, Mth.floor(cz)))) continue;
				if (distance > 1.0E-3D && !levelFooting(world, x, floorY, z, new double[]{(cx - x) / distance, (cz - z) / distance}, distance)) continue;
				Vec3 at = new Vec3(cx, y, cz);
				if (!standsClear.test(at)) continue;
				best = at;
				bestDistance = distance;
			}
		}
		return best;
	}

	private static boolean unsupportedAt(ServerPlayer player, AABB box) {
		double step = player.maxUpStep();
		return player.level().noCollision(player, new AABB(box.minX + 1.0E-7D, box.minY - step - 1.0E-7D, box.minZ + 1.0E-7D,
				box.maxX - 1.0E-7D, box.minY, box.maxZ - 1.0E-7D));
	}

	/** What a body dropping from a brink meets: lava or fire, the void, or a fall whose damage reaches its health. */
	public record Fall(String below, int drop) {
		public boolean unknown() {
			return UNKNOWN.equals(below);
		}
	}

	/** {@link Fall#below} of a drop whose bottom nobody has seen (lethal for no one, but no place to be shoved). */
	static final String UNKNOWN = "unknown";

	/**
	 * What a body dropping straight from {@code box} dies of (lava or fire, the void, a killing fall); null if survivable,
	 * {@link #UNKNOWN} if no landing is known. A hot floor or cactus hurts but is no reason to refuse a step.
	 */
	static Fall fall(ServerPlayer player, WalkabilityView world, AABB box) {
		return fall(world, box, player.level().getMinY(), (x, y, z) -> VoidColumn.below(player.level(), x, y, z),
				player.fallDistance, player.getHealth() + player.getAbsorptionAmount());
	}

	/** As {@link #fall}, but any landing that does fall damage counts, whatever the body's health. */
	static Fall hurtingFall(ServerPlayer player, WalkabilityView world, AABB box) {
		return fall(world, box, player.level().getMinY(), (x, y, z) -> VoidColumn.below(player.level(), x, y, z),
				player.fallDistance, Double.MIN_VALUE);
	}

	@FunctionalInterface
	interface VoidProbe {
		boolean empty(int x, int y, int z);
	}

	/** As above over a view of the terrain, for a body that has fallen {@code fallen} blocks with {@code health} left. */
	static Fall fall(WalkabilityView world, AABB box, int minY, VoidProbe voidBelow, double fallen, double health) {
		return fall(world, box, minY, voidBelow, fallen, health, false);
	}

	/** As above; with {@code waterCatches}, water met before any other landing takes the fall's damage away, as in vanilla. */
	static Fall fall(WalkabilityView world, AABB box, int minY, VoidProbe voidBelow, double fallen, double health,
			boolean waterCatches) {
		int water = Integer.MAX_VALUE;
		int feetY = Mth.floor(box.minY + 1.0E-4D);
		int land = Integer.MAX_VALUE, burn = Integer.MAX_VALUE, voids = 0, columns = 0;
		String burnKind = null;
		for (int x = Mth.floor(box.minX + 1.0E-7D); x <= Mth.floor(box.maxX - 1.0E-7D); x++) {
			for (int z = Mth.floor(box.minZ + 1.0E-7D); z <= Mth.floor(box.maxZ - 1.0E-7D); z++) {
				columns++;
				for (int depth = 1; ; depth++) {
					int y = feetY - depth;
					if (y < minY) {
						voids++;
						break;
					}
					if (depth > SafeStep.MAX_COUNTED_DROP) {
						// Deeper than any counted drop: the void when the column is empty to the bottom, else unknown.
						if (voidBelow.empty(x, y, z)) voids++;
						break;
					}
					GridPosition at = new GridPosition(x, y, z);
					WalkabilityView.Cell cell = world.cellAt(at);
					// An End portal takes the body the moment it touches it: what lies under the pool is never reached.
					if (world.teleportsOnContact(at)) {
						land = Math.min(land, depth);
						break;
					}
					if (cell == WalkabilityView.Cell.HAZARD) {
						String kind = burning(world, at);
						if (kind == null) land = Math.min(land, depth);
						else if (depth < burn) {
							burn = depth;
							burnKind = kind;
						}
						break;
					}
					if (cell == WalkabilityView.Cell.UNLOADED) {
						if (voidBelow.empty(x, y, z)) voids++;
						break;
					}
					// A hanging vine is handhold, not a landing; releasing it still falls through this column.
					if (cell == WalkabilityView.Cell.CLEAR || cell == WalkabilityView.Cell.CLIMBABLE) continue;
					// Floor, wall or water ends the fall here.
					if (waterCatches && cell == WalkabilityView.Cell.WATER) water = Math.min(water, depth);
					else land = Math.min(land, depth);
					break;
				}
			}
		}
		if (burnKind != null && burn <= Math.min(land, water)) return new Fall(burnKind, burn - 1);
		if (water < land) return null;
		if (land == Integer.MAX_VALUE) {
			if (columns > 0 && voids == columns) return new Fall("void", SafeStep.MAX_COUNTED_DROP);
			// No landing known under any column: a drop whose bottom the player has not seen.
			return new Fall(UNKNOWN, 0);
		}
		// Landing on the top of the cell at this depth: a fall of depth - 1 blocks (plus any fall under way); vanilla's
		// damage is the distance minus 3.
		double damage = land - 1 + fallen - 3.0D;
		return damage > 0.0D && damage >= health ? new Fall("drop", land - 1) : null;
	}

	/** "lava" or "fire" for a known hazard cell that burns a body falling into it, else null (magma, cactus, berries). */
	private static String burning(WalkabilityView world, GridPosition at) {
		net.minecraft.world.level.block.state.BlockState state = world instanceof ObservedTerrain observed ? observed.stateAt(at) : null;
		if (state == null) return "lava";
		if (state.getFluidState().is(net.minecraft.tags.FluidTags.LAVA)) return "lava";
		if (state.is(net.minecraft.tags.BlockTags.FIRE)) return "fire";
		return null;
	}

	/** The nearest lethal brink a shove of at most {@link #BRACE_REACH} would reach, for the model's view; null if none. */
	public static com.google.gson.JsonObject facts(ServerPlayer player) {
		com.google.gson.JsonObject fact = brinkFact(player);
		Memory memory = MEMORY.get(player);
		if (memory == null || memory.savedWhat == null) return fact;
		long ago = player.level().getGameTime() - memory.savedTime;
		if (ago < 0 || ago > SAVED_FACT_TICKS) return fact;
		// What the guard just did, so the model knows why its move or jump did not happen as sent.
		com.google.gson.JsonObject saved = new com.google.gson.JsonObject();
		saved.addProperty("did", memory.savedWhat);
		com.google.gson.JsonArray at = new com.google.gson.JsonArray();
		at.add(Mth.floor(memory.savedAt.x));
		at.add(Mth.floor(memory.savedAt.y + 1.0E-4D));
		at.add(Mth.floor(memory.savedAt.z));
		saved.add("at", at);
		saved.addProperty("below", memory.savedBelow);
		saved.addProperty("agoS", Math.round(ago / 2.0D) / 10.0D);
		if (fact == null) fact = new com.google.gson.JsonObject();
		fact.add("saved", saved);
		return fact;
	}

	private static com.google.gson.JsonObject brinkFact(ServerPlayer player) {
		if (!player.onGround() || !eligible(player)) return null;
		WalkabilityView world = ObservedTerrain.of(player);
		AABB box = player.getBoundingBox();
		double best = Double.POSITIVE_INFINITY;
		Fall found = null;
		float yaw = 0.0F;
		for (int index = 0; index < 8; index++) {
			double angle = Math.PI / 4.0D * index, cos = Math.cos(angle), sin = Math.sin(angle);
			for (double reach : BRACE_STEPS) {
				if (reach >= best) break;
				AABB shifted = box.move(cos * reach, 0.0D, sin * reach);
				// Ground still being made is no edge yet; asking the game about it would stop the server until it is there.
				if (!ReadyChunks.ready(player.level(), shifted)) break;
				if (!player.level().noCollision(player, shifted.deflate(1.0E-3D))) break;
				if (!unsupportedAt(player, shifted)) continue;
				Fall fall = fall(player, world, shifted);
				if (fall != null && !fall.unknown()) {
					best = reach;
					found = fall;
					// The heading (x, z) = (cos, sin) as a Minecraft yaw: 0 faces +z (south), 90 faces -x (west).
					yaw = (float) Math.toDegrees(Math.atan2(-cos, sin));
				}
				break;
			}
		}
		if (found == null) return null;
		com.google.gson.JsonObject fact = new com.google.gson.JsonObject();
		fact.addProperty("dir", SafeStep.compass(yaw));
		fact.addProperty("at", best);
		fact.addProperty("below", found.below());
		if (!found.below().equals("void")) fact.addProperty("drop", found.drop());
		return fact;
	}

	/** The world heading (x, z) of movement keys under a yaw (vanilla: forward is -sin, +cos; strafe left is cos, sin). */
	static double[] worldHeading(float yaw, float forward, float strafe) {
		double radians = Math.toRadians(yaw), sin = Math.sin(radians), cos = Math.cos(radians);
		double x = -sin * forward + cos * strafe, z = cos * forward + sin * strafe;
		double length = Math.hypot(x, z);
		return length < 1.0E-6D ? new double[]{0.0D, 0.0D} : new double[]{x / length, z / length};
	}

	/** Keyboard keys (forward, strafe; each -1, 0 or 1) closest to the world heading (dx, dz) under a yaw. */
	public static float[] keysToward(float yaw, double dx, double dz) {
		double radians = Math.toRadians(yaw), sin = Math.sin(radians), cos = Math.cos(radians);
		double forward = -dx * sin + dz * cos, strafe = dx * cos + dz * sin;
		double snapped = Math.round(Math.atan2(strafe, forward) / (Math.PI / 4.0D)) * (Math.PI / 4.0D);
		return new float[]{(float) Math.round(Math.cos(snapped)), (float) Math.round(Math.sin(snapped))};
	}

	private static double horizontal(Vec3 a, Vec3 b) {
		return Math.hypot(a.x - b.x, a.z - b.z);
	}
}
