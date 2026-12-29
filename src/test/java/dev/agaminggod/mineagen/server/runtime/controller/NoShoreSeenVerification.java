package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.client.navigation.GridPosition;
import dev.agaminggod.mineagen.server.perception.SeenTerrain;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.Vec3;

/** A swimmer that found no shore: the same answers on the same ticks as searching every tick, for a fraction of the cells read. */
public final class NoShoreSeenVerification {
	static {
		net.minecraft.SharedConstants.tryDetectVersion();
		net.minecraft.server.Bootstrap.bootStrap();
	}
	private static final BlockState WATER = Blocks.WATER.defaultBlockState(), AIR = Blocks.AIR.defaultBlockState(), STONE = Blocks.STONE.defaultBlockState();
	private static int assertions;

	private NoShoreSeenVerification() { }

	public static void main(String[] args) {
		System.out.println("PASS: " + verify() + " no-shore assertions");
	}

	public static int verify() {
		assertions = 0;
		openWaterIsReadOnce();
		seenOnTheSameTick();
		int[] totals = new int[4];
		for (int seed = 1; seed <= 8; seed++) sameAsEveryTick(seed, totals);
		check(totals[0] > 40, "the random swims find shores: " + Arrays.toString(totals));
		check(totals[1] > 500, "and go long without one: " + Arrays.toString(totals));
		check(totals[3] < totals[2], "and read fewer cells: " + Arrays.toString(totals));
		return assertions;
	}

	/** Sea level 62, bed at 50, with whatever {@code states} adds. The eye sees 80 degrees to each side and not through {@code veiled}. */
	private static final class Sea implements BlockGetter {
		final Map<BlockPos, BlockState> states = new HashMap<>();
		final Set<BlockPos> veiled = new HashSet<>();
		long revision = 1L;

		void set(BlockPos at, BlockState state) {
			states.put(at, state);
			revision++;
		}
		@Override public BlockEntity getBlockEntity(BlockPos position) { return null; }
		@Override public BlockState getBlockState(BlockPos position) {
			BlockState state = states.get(position);
			return state != null ? state : position.getY() > 62 ? AIR : position.getY() > 50 ? WATER : STONE;
		}
		@Override public FluidState getFluidState(BlockPos position) { return getBlockState(position).getFluidState(); }
		@Override public int getHeight() { return 384; }
		@Override public int getMinY() { return -64; }
	}

	/** One bot's eyes and memory, with a count of the blocks it reads. */
	private static final class Swimmer {
		final Sea sea;
		SeenTerrain.Memory<BlockState> memory = new SeenTerrain.Memory<>();
		final NoShoreSeen noShore = new NoShoreSeen();
		final Set<GridPosition> refused = new HashSet<>();
		int reads;

		Swimmer(Sea sea) { this.sea = sea; }

		SeenTerrain.Reader<BlockState> look(double x, double y, double z, double yaw, long tick) {
			double fx = -Math.sin(Math.toRadians(yaw)), fz = Math.cos(Math.toRadians(yaw));
			return new SeenTerrain.Reader<>(memory, new SeenTerrain.Source<>() {
				@Override public BlockState live(int cx, int cy, int cz) {
					reads++;
					return sea.getBlockState(new BlockPos(cx, cy, cz));
				}
				@Override public boolean sees(int cx, int cy, int cz) {
					double dx = cx + 0.5D - x, dy = cy + 0.5D - y - 1.6D, dz = cz + 0.5D - z;
					return dx * fx + dz * fz > 0.17D * Math.sqrt(dx * dx + dy * dy + dz * dz) && !sea.veiled.contains(new BlockPos(cx, cy, cz));
				}
				@Override public boolean touches(int cx, int cy, int cz) {
					return cx == (int) Math.floor(x) && cz == (int) Math.floor(z) && (cy == (int) Math.floor(y) || cy == (int) Math.floor(y) + 1);
				}
			}, tick, null);
		}

		GridPosition shore(SeenTerrain.Reader<BlockState> now, GridPosition at, double crossFromLeft, boolean remembering) {
			MinecraftNavigationWorld world = new MinecraftNavigationWorld(sea, now);
			java.util.function.Supplier<GridPosition> search = () -> ServerTravelController.nearestShore(world, at, refused, crossFromLeft, NoShoreSeenVerification::left);
			return remembering ? noShore.orSearch(new NoShoreSeen.Asked(at, sea.revision, refused.size(), crossFromLeft, world.magmaProtected()), world, search) : search.get();
		}
	}

	private static double left(Vec3 at) { return Math.hypot(at.x - 400.0D, at.z - 60.0D); }

	private static GridPosition cell(double x, double y, double z) {
		return new GridPosition((int) Math.floor(x), (int) Math.floor(y), (int) Math.floor(z));
	}

	/** Counted work: afloat in open water, looked round once, then swimming on for 10 s. Searching every tick reads over 3,000 blocks a tick. */
	private static void openWaterIsReadOnce() {
		int[] reads = new int[2];
		for (int side = 0; side < 2; side++) {
			Swimmer swimmer = new Swimmer(new Sea());
			for (int tick = 0; tick < 240; tick++) {
				double x = 0.5D + Math.max(0, tick - 40) * 0.11D, y = 62.55D + 0.5D * Math.sin(tick * 0.9D);
				if (tick == 40) swimmer.reads = 0;
				var now = swimmer.look(x, y, 0.5D, tick < 40 ? tick * 9.0D - 90.0D : -90.0D, tick);
				check(swimmer.shore(now, cell(x, y, 0.5D), Double.NaN, side == 1) == null, "open sea has no shore");
			}
			reads[side] = swimmer.reads / 200;
		}
		check(reads[0] > 2_500, "a search every tick reads the whole box: " + reads[0]);
		check(reads[1] * 2 < reads[0], "a swimmer that found no shore reads it again only where it can have changed: " + reads[1] + " of " + reads[0] + " blocks a tick");
	}

	/** A rock out of sight, one that appears, and one uncovered with no block changing: each found on its first tick. */
	private static void seenOnTheSameTick() {
		for (int kind = 0; kind < 3; kind++) {
			Sea sea = new Sea();
			BlockPos rock = new BlockPos(6, 62, 0);
			if (kind != 1) sea.set(rock, STONE);
			if (kind == 2) for (int y = 58; y <= 70; y++) sea.veiled.add(new BlockPos(6, y, 0));
			Swimmer swimmer = new Swimmer(sea);
			GridPosition at = new GridPosition(0, 62, 0);
			int phase = 0;
			while (!swimmer.look(0.5D, 62.2D, 0.5D, 90.0D, phase).rechecks()) phase++;
			for (int tick = phase + 1; tick < phase + 9; tick++)
				check(swimmer.shore(swimmer.look(0.5D, 62.2D, 0.5D, kind == 0 ? 90.0D : -90.0D, tick), at, Double.NaN, true) == null, "no shore seen yet");
			if (kind == 1) sea.set(rock, STONE);
			sea.veiled.clear();
			GridPosition found = swimmer.shore(swimmer.look(0.5D, 62.2D, 0.5D, -90.0D, phase + 9), at, Double.NaN, true);
			check(new GridPosition(6, 63, 0).equals(found), "the rock is a shore on the tick it comes into view: " + found);
			swimmer.refused.add(found);
			check(swimmer.shore(swimmer.look(0.5D, 62.2D, 0.5D, -90.0D, phase + 10), at, Double.NaN, true) == null, "a refused rock is no shore");
		}
	}

	/** A random swim past rocks, with blocks changing and things coming between: both ways side by side, each with its own memory. */
	private static void sameAsEveryTick(int seed, int[] totals) {
		Random random = new Random(seed);
		Sea sea = new Sea();
		for (int rock = 0; rock < 24; rock++) {
			BlockPos at = new BlockPos(random.nextInt(70) - 10, 60 + random.nextInt(5), random.nextInt(50) - 25);
			for (int x = 0; x <= random.nextInt(3); x++) for (int z = 0; z <= random.nextInt(3); z++) sea.set(at.offset(x, 0, z), random.nextInt(6) == 0 ? Blocks.MAGMA_BLOCK.defaultBlockState() : STONE);
		}
		Swimmer every = new Swimmer(sea), once = new Swimmer(sea);
		// Observers look again at what they remember on ticks of their own; compare two that share them.
		while (every.look(0, 62, 0, 0, 7L).rechecks() != true) every.memory = new SeenTerrain.Memory<>();
		while (once.look(0, 62, 0, 0, 7L).rechecks() != true) once.memory = new SeenTerrain.Memory<>();
		double x = 0.5D, z = 0.5D, yaw = -90.0D, cross = Double.NaN;
		for (int tick = 0; tick < 400; tick++) {
			if (random.nextInt(40) == 0) yaw += random.nextInt(180) - 90;
			if (tick < 40) yaw += 9.0D;
			else if (random.nextInt(5) != 0) { x -= Math.sin(Math.toRadians(yaw)) * 0.11D; z += Math.cos(Math.toRadians(yaw)) * 0.11D; }
			double y = 62.55D + 0.5D * Math.sin(tick * 0.9D);
			if (random.nextInt(25) == 0) sea.set(new BlockPos((int) x + random.nextInt(21) - 10, 60 + random.nextInt(6), (int) z + random.nextInt(21) - 10),
					random.nextInt(3) == 0 ? STONE : random.nextBoolean() ? AIR : WATER);
			if (random.nextInt(4) == 0) {
				sea.veiled.clear();
				for (int veil = 0; veil < 60; veil++) sea.veiled.add(new BlockPos((int) x + random.nextInt(21) - 10, 59 + random.nextInt(8), (int) z + random.nextInt(21) - 10));
			}
			if (random.nextInt(60) == 0) cross = Double.isNaN(cross) ? left(new Vec3(x, y, z)) : Double.NaN;
			var first = every.look(x, y, z, yaw, tick);
			var second = once.look(x, y, z, yaw, tick);
			GridPosition expected = every.shore(first, cell(x, y, z), cross, false);
			GridPosition found = once.shore(second, cell(x, y, z), cross, true);
			check(expected == null ? found == null : expected.equals(found), "seed " + seed + " tick " + tick + ": " + found + ", searching every tick " + expected);
			totals[expected == null ? 1 : 0]++;
			long[] known = first.rememberedPositions(), same = second.rememberedPositions();
			Arrays.sort(known);
			Arrays.sort(same);
			check(Arrays.equals(known, same), "seed " + seed + " tick " + tick + ": the same cells are remembered");
			for (long key : known) {
				int cx = BlockPos.getX(key), cy = BlockPos.getY(key), cz = BlockPos.getZ(key);
				if (first.recalled(cx, cy, cz) != second.recalled(cx, cy, cz) || first.rememberedUntil(cx, cy, cz) != second.rememberedUntil(cx, cy, cz))
					throw new AssertionError("seed " + seed + " tick " + tick + ": " + BlockPos.of(key) + " is remembered as it would be");
			}
			// The swim turns down a rock it cannot climb.
			if (expected != null && random.nextInt(4) == 0) {
				every.refused.add(expected);
				once.refused.add(expected);
			}
		}
		totals[2] += every.reads;
		totals[3] += once.reads;
	}

	private static void check(boolean condition, String message) {
		if (!condition) throw new AssertionError(message);
		assertions++;
	}
}
