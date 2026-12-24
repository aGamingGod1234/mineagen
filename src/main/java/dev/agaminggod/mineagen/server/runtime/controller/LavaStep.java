package dev.agaminggod.mineagen.server.runtime.controller;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;

/**
 * The same-level lava step. The brink guard refuses a step over lava below; this refuses a supported step whose box
 * would overlap lava at the feet or head (a flow across the floor, a pool level with the walk, lava pouring in).
 */
public final class LavaStep {
	/** Ticks a refusal stays readable by the walker that caused it (for its seal). */
	public static final int REFUSAL_TICKS = 10;
	/** Reach (squared distance from the eye to the support face) within which a walker seals the lava cell. */
	public static final double SEAL_REACH_SQUARED = 4.5D * 4.5D;
	/** Seals at most this many lava cells per walk before handing back. */
	public static final int MAX_SEALS = 4;

	private LavaStep() {
	}

	/** One block state at a cell, or null when unknown. */
	@FunctionalInterface
	public interface Read {
		BlockState at(int x, int y, int z);
	}

	static boolean lava(BlockState state) {
		return state != null && state.getFluidState().getType().isSame(net.minecraft.world.level.material.Fluids.LAVA);
	}

	/**
	 * The first lava cell the box enters from feet to head, or null: vanilla's contact is the box against the fluid's
	 * height, and lava with lava over it is full height.
	 */
	public static BlockPos touched(Read read, AABB box) {
		AABB body = box.deflate(1.0E-3D);
		for (int y = Mth.floor(body.minY); y <= Mth.floor(body.maxY); y++) {
			for (int x = Mth.floor(body.minX); x <= Mth.floor(body.maxX); x++) {
				for (int z = Mth.floor(body.minZ); z <= Mth.floor(body.maxZ); z++) {
					BlockState state = read.at(x, y, z);
					if (!lava(state)) continue;
					double surface = lava(read.at(x, y + 1, z)) ? 1.0D : Math.max(state.getFluidState().getOwnHeight(), 0.1D);
					if (body.minY < y + surface) return new BlockPos(x, y, z);
				}
			}
		}
		return null;
	}

	/**
	 * A lava cell the move would newly touch, or null: one more tick of keys, then coasting under friction. A body already
	 * in lava is never held (the hazard floor gets it out).
	 */
	public static BlockPos refused(Read read, AABB box, double motionX, double motionZ, double[] heading, double acceleration) {
		if (touched(read, box) != null) return null;
		BlockPos cell = coast(read, box, motionX + heading[0] * acceleration, motionZ + heading[1] * acceleration);
		if (cell == null) return null;
		// Braking keys stay when the body would coast into the lava anyway: zeroing them only lengthens the slide.
		if (heading[0] * motionX + heading[1] * motionZ < 0.0D && coast(read, box, motionX, motionZ) != null) return null;
		return cell;
	}

	/** The first lava cell the box touches moving at (vx, vz) and then losing speed to ground friction, or null. */
	private static BlockPos coast(Read read, AABB box, double vx, double vz) {
		double x = 0.0D, z = 0.0D;
		for (int tick = 0; tick < COAST_TICKS && (tick == 0 || vx * vx + vz * vz > 1.0E-6D); tick++) {
			// A wall stops only its own axis, as vanilla's collide (larger axis first): the other may carry the body into lava.
			boolean zFirst = Math.abs(vx) < Math.abs(vz);
			for (int axis = 0; axis < 2; axis++) {
				if ((axis == 0) != zFirst) {
					if (vx == 0.0D) continue;
					double moved = clip(read, box, x, 0.0D, z, 0, vx);
					if (moved != vx) vx = 0.0D;
					x += moved;
				} else {
					if (vz == 0.0D) continue;
					double moved = clip(read, box, x, 0.0D, z, 2, vz);
					if (moved != vz) vz = 0.0D;
					z += moved;
				}
			}
			BlockPos cell = touched(read, box.move(x, 0.0D, z));
			if (cell != null) return cell;
			if (vx == 0.0D && vz == 0.0D) return null;
			vx *= GROUND_DRAG;
			vz *= GROUND_DRAG;
		}
		return null;
	}

	/** Whether the box overlaps a shape part it cannot step onto; a fence post the box only clips is no wall. */
	static boolean blocked(Read read, AABB box) {
		return blocked(read, box, STEP_HEIGHT);
	}

	/** As above, for a body that steps up {@code lift} at most: none in the air. */
	static boolean blocked(Read read, AABB box, double lift) {
		AABB body = box.deflate(1.0E-3D);
		for (int y = Mth.floor(body.minY); y <= Mth.floor(body.maxY); y++) {
			for (int x = Mth.floor(body.minX); x <= Mth.floor(body.maxX); x++) {
				for (int z = Mth.floor(body.minZ); z <= Mth.floor(body.maxZ); z++) {
					BlockState state = read.at(x, y, z);
					if (state == null) continue;
					var shape = state.getCollisionShape(net.minecraft.world.level.EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
					if (shape.isEmpty()) continue;
					for (AABB part : shape.toAabbs()) {
						AABB placed = part.move(x, y, z);
						if (placed.intersects(body) && placed.maxY > body.minY + lift) return true;
					}
				}
			}
		}
		return false;
	}

	private static final double STEP_HEIGHT = 0.6D;

	/**
	 * A lava cell a jump would touch on its way, or null, simulating vanilla jump motion and collision tick by tick. The
	 * feet never go below take-off height (a drop is the brink guard's fall check).
	 */
	public static BlockPos jumpPath(Read read, AABB box, double vx, double vz, double[] heading, double air, int ticks) {
		if (touched(read, box) != null) return null;
		double x = 0.0D, y = 0.0D, z = 0.0D, vy = JUMP_VELOCITY;
		for (int tick = 0; tick < ticks; tick++) {
			if (vy > 0.0D) {
				double rise = clip(read, box, x, y, z, 1, vy);
				if (rise != vy) vy = 0.0D;
				y += rise;
			} else {
				y = Math.max(0.0D, y + vy);
			}
			boolean zFirst = Math.abs(vx) < Math.abs(vz);
			for (int axis = 0; axis < 2; axis++) {
				if ((axis == 0) != zFirst) {
					if (vx == 0.0D) continue;
					double moved = clip(read, box, x, y, z, 0, vx);
					if (moved != vx) vx = 0.0D;
					x += moved;
				} else {
					if (vz == 0.0D) continue;
					double moved = clip(read, box, x, y, z, 2, vz);
					if (moved != vz) vz = 0.0D;
					z += moved;
				}
			}
			BlockPos cell = touched(read, box.move(x, y, z));
			if (cell != null) return cell;
			vy = (vy - GRAVITY) * VERTICAL_DRAG;
			vx = vx * AIR_DRAG + heading[0] * air;
			vz = vz * AIR_DRAG + heading[1] * air;
		}
		return null;
	}

	/** Movement along {@code axis} (0 x, 1 y, 2 z) up to the block in the way, kept 0.001 short as vanilla rests. */
	private static double clip(Read read, AABB box, double x, double y, double z, int axis, double v) {
		return clip(read, box, x, y, z, axis, v, STEP_HEIGHT);
	}

	static double clip(Read read, AABB box, double x, double y, double z, int axis, double v, double lift) {
		if (!blocked(read, shifted(box, x, y, z, axis, v), lift)) return v;
		double clear = 0.0D, stop = 1.0D;
		for (int step = 0; step < 10; step++) {
			double mid = (clear + stop) / 2.0D;
			if (blocked(read, shifted(box, x, y, z, axis, v * mid), lift)) stop = mid; else clear = mid;
		}
		return Math.copySign(Math.max(0.0D, Math.abs(v) * clear - 1.0E-3D), v);
	}

	private static AABB shifted(AABB box, double x, double y, double z, int axis, double d) {
		return box.move(x + (axis == 0 ? d : 0.0D), y + (axis == 1 ? d : 0.0D), z + (axis == 2 ? d : 0.0D));
	}

	/** Vanilla jump: 0.42 up at take-off, then gravity 0.08 and vertical drag 0.98 a tick; horizontal air drag 0.91. */
	static final double JUMP_VELOCITY = 0.42D;
	static final double GRAVITY = 0.08D;
	static final double VERTICAL_DRAG = 0.98D;
	static final double AIR_DRAG = 0.91D;

	/** Why a seal or plug may not place into {@code target} against {@code support}: a normal placement's gates. */
	public static String placementDenied(java.util.function.Predicate<BlockPos> policy, java.util.function.Predicate<BlockPos> spawnProtected,
			java.util.function.Predicate<BlockPos> mayInteract, boolean supportInReach, BlockPos target, BlockPos support) {
		if (!policy.test(target) || !policy.test(support)) return "protection denies the lava cell or its support";
		if (spawnProtected.test(target) || spawnProtected.test(support)) return "spawn protection covers the lava cell or its support";
		if (!mayInteract.test(target) || !mayInteract.test(support)) return "the lava cell or its support may not be used";
		return supportInReach ? null : "the support is out of reach";
	}

	/** The placement gates above for this body, with the caller's block policy. */
	public static String placementDenied(net.minecraft.server.level.ServerPlayer player, BlockPos target, BlockPos support,
			java.util.function.BiPredicate<net.minecraft.server.level.ServerPlayer, BlockPos> policy) {
		var level = player.level();
		return placementDenied(at -> policy.test(player, at), at -> level.getServer().isUnderSpawnProtection(level, at, player),
				at -> level.mayInteract(player, at), player.isWithinBlockInteractionRange(support, 0.0D), target, support);
	}

	/** Vanilla horizontal drag per tick on ordinary ground: block slipperiness 0.6 times 0.91. */
	static final double GROUND_DRAG = 0.6D * 0.91D;
	/** Ticks of coasting followed (motion falls under a thousandth of a block a tick within about 8). */
	static final int COAST_TICKS = 10;

	/** The preferred seal face: a solid floor, then a side, then a ceiling; null when no neighbour holds a placement. */
	public static Direction sealFace(BlockPos lava, java.util.function.Predicate<BlockPos> solid) {
		java.util.List<Direction> faces = sealFaces(lava, solid);
		return faces.isEmpty() ? null : faces.get(0);
	}

	/** Every face a seal may go on, in that preference order; the caller takes the first it can reach and may use. */
	public static java.util.List<Direction> sealFaces(BlockPos lava, java.util.function.Predicate<BlockPos> solid) {
		java.util.List<Direction> faces = new java.util.ArrayList<>();
		if (solid.test(lava.below())) faces.add(Direction.UP);
		for (Direction side : Direction.Plane.HORIZONTAL) if (solid.test(lava.relative(side.getOpposite()))) faces.add(side);
		if (solid.test(lava.above())) faces.add(Direction.DOWN);
		return faces;
	}
}
