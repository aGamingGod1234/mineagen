package dev.agaminggod.mineagen.world;

import static dev.agaminggod.mineagen.verification.Verify.assertEquals;
import static dev.agaminggod.mineagen.verification.Verify.assertTrue;

import dev.agaminggod.mineagen.compat.TestChunkCacheBase;
import dev.agaminggod.mineagen.compat.TestServerLevelBase;
import java.lang.reflect.Field;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;

/**
 * {@link LevelReads} over the game's own chunks and sections against a plain list of what was placed, across section
 * and chunk borders, negative coordinates, the ends of the build height, a missing chunk and a chunk swapped for another.
 */
public final class LevelReadsVerification {
	private static final int CHUNKS = 2, LOW = -32, HIGH = 32, READS = 300_000, RAYS = 60_000;
	private static sun.misc.Unsafe unsafe;

	private LevelReadsVerification() { }

	public static int verify() {
		try {
			Field field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
			field.setAccessible(true);
			unsafe = (sun.misc.Unsafe) field.get(null);
			return run();
		} catch (ReflectiveOperationException failure) {
			throw new AssertionError("block reader fixture failed", failure);
		}
	}

	private static int run() throws ReflectiveOperationException {
		Random random = new Random(24);
		BlockState[] kinds = {Blocks.STONE.defaultBlockState(), Blocks.OAK_SLAB.defaultBlockState(), Blocks.GLASS.defaultBlockState(),
				Blocks.WATER.defaultBlockState(), Blocks.LAVA.defaultBlockState(), Blocks.OAK_STAIRS.defaultBlockState()};
		PlacedLevel level = (PlacedLevel) unsafe.allocateInstance(PlacedLevel.class);
		level.placed = new HashMap<>();
		level.chunks = (Chunks) unsafe.allocateInstance(Chunks.class);
		level.chunks.loaded = new HashMap<>();
		for (int x = -CHUNKS; x < CHUNKS; x++) for (int z = -CHUNKS; z < CHUNKS; z++) level.chunks.loaded.put(ChunkPos.pack(x, z), chunk());
		// The top section stays empty: it is the one the reader answers without asking.
		for (int i = 0; i < 9_000; i++) level.place(random.nextInt(-32, 32), random.nextInt(LOW, 16), random.nextInt(-32, 32), kinds[random.nextInt(kinds.length)]);

		LevelReads reads = new LevelReads(level);
		BlockPos.MutableBlockPos at = new BlockPos.MutableBlockPos();
		int wrong = 0, solid = 0;
		level.asked = 0;
		for (int i = 0; i < READS; i++) {
			if (i % 400 == 0) { reads.start(); at.set(random.nextInt(-32, 32), random.nextInt(LOW, HIGH), random.nextInt(-32, 32)); }
			at.set(Math.clamp(at.getX() + random.nextInt(-3, 4), -32, 31), Math.clamp(at.getY() + random.nextInt(-3, 4), LOW, HIGH - 1),
					Math.clamp(at.getZ() + random.nextInt(-3, 4), -32, 31));
			BlockState expected = level.placed.getOrDefault(at.immutable(), Blocks.AIR.defaultBlockState());
			if (!expected.isAir()) solid++;
			if (reads.getBlockState(at) != expected || !reads.getFluidState(at).equals(expected.getFluidState())) wrong++;
		}
		assertEquals(0, wrong, "every block read from its section is the one placed there");
		assertTrue(solid > 10_000, "the reads met placed blocks, " + solid);
		assertEquals(0, level.asked, "the level itself was never asked inside its loaded chunks");

		at.set(5, HIGH, 5);
		assertTrue(reads.getBlockState(at).isAir() && level.asked == 1, "above the build height the level answers");
		at.set(40, 0, 5);
		level.placed.put(at.immutable(), Blocks.STONE.defaultBlockState());
		assertTrue(reads.getBlockState(at).is(Blocks.STONE) && level.asked == 2, "in a chunk that is not there the level answers");
		at.set(5, 0, 5);
		level.place(5, 0, 5, Blocks.STONE.defaultBlockState());
		assertTrue(reads.start().getBlockState(at).is(Blocks.STONE), "a loaded cell");
		level.place(5, 0, 5, Blocks.GLASS.defaultBlockState());
		assertTrue(reads.getBlockState(at).is(Blocks.GLASS), "a change in the kept section is read at once");
		LevelChunk before = level.chunks.loaded.put(ChunkPos.pack(0, 0), chunk());
		assertTrue(reads.start().getBlockState(at).isAir(), "a chunk swapped for another is not read from the old one in the next check");
		level.chunks.loaded.put(ChunkPos.pack(0, 0), before);

		int hits = 0;
		wrong = 0;
		for (int i = 0; i < RAYS; i++) {
			Vec3 from = point(random), to = i % 3 == 0 ? point(random) : from.add(random.nextGaussian() * 6, random.nextGaussian() * 6, random.nextGaussian() * 6);
			to = new Vec3(Math.clamp(to.x, -31.9D, 31.9D), Math.clamp(to.y, -31.9D, 31.9D), Math.clamp(to.z, -31.9D, 31.9D));
			ClipContext ray = new ClipContext(from, to, i % 2 == 0 ? ClipContext.Block.VISUAL : ClipContext.Block.COLLIDER,
					i % 5 == 0 ? ClipContext.Fluid.ANY : ClipContext.Fluid.NONE, CollisionContext.empty());
			BlockHitResult expected = level.clip(ray), actual = reads.start().clip(ray);
			if (expected.getType() != BlockHitResult.Type.MISS) hits++;
			if (expected.getType() != actual.getType() || !expected.getBlockPos().equals(actual.getBlockPos())
					|| !expected.getLocation().equals(actual.getLocation()) || expected.getDirection() != actual.getDirection()) wrong++;
		}
		assertEquals(0, wrong, "every ray ends where the game's own ray ends");
		assertTrue(hits > 10_000 && hits < RAYS - 5_000, "the rays both hit and missed, " + hits);
		return 10 + readyChunksKept(random);
	}

	/** The ready chunks kept against a plain model of the game: chunks come, go in a tick, and come back as another object. */
	private static int readyChunksKept(Random random) throws ReflectiveOperationException {
		ReadyChunks.Known known = new ReadyChunks.Known();
		assertTrue(known.get(0, 0) == null, "an empty slot is no chunk, also for chunk 0 0");
		LevelChunk one = chunk(), other = chunk();
		known.put(-3, 5, one, 1);
		assertTrue(known.get(-3, 5) == one && known.get(-3 + 64, 5) == null, "a chunk is not taken for the one sharing its slot");
		known.forget(ChunkPos.pack(-3 + 64, 5), 1);
		assertTrue(known.get(-3, 5) == one, "a drop of the chunk sharing its slot leaves it");
		known.forget(ChunkPos.pack(-3, 5), 2);
		known.put(-3, 5, one, 2);
		assertTrue(known.get(-3, 5) == null, "a dropped chunk is not kept again in the tick it drops");
		known.put(-3, 5, other, 3);
		assertTrue(known.get(-3, 5) == other, "it is kept again from the next tick");

		Map<Long, LevelChunk> ready = new HashMap<>();
		int wrong = 0, kept = 0;
		for (int tick = 4; tick < 4_004; tick++) {
			for (int i = 0; i < 30; i++) {
				// Few enough columns to come back often, 64 apart so that many share a slot.
				int x = random.nextInt(-2, 2) * 64 + random.nextInt(3), z = random.nextInt(-2, 2) * 64 - random.nextInt(3);
				long key = ChunkPos.pack(x, z);
				if (random.nextInt(8) == 0) {
					known.forget(key, tick);
					LevelChunk old = ready.remove(key);
					// Code running inside the drop still gets the old chunk from the game.
					if (old != null) known.put(x, z, old, tick);
				} else if (random.nextInt(4) == 0) {
					if (ready.putIfAbsent(key, random.nextBoolean() ? one : other) == null) continue;
				}
				LevelChunk now = ready.get(key), answer = known.get(x, z);
				if (answer != null) { kept++; if (answer != now) wrong++; }
				else if (now != null) known.put(x, z, now, tick);
			}
		}
		assertEquals(0, wrong, "a kept chunk is always the one the game has");
		assertTrue(kept > 5_000, "chunks were kept, " + kept);
		assertTrue(ReadyChunks.gameChunkSystem("fabric-api"::equals), "chunks are kept beside mods that leave the game's chunk system alone");
		for (String mod : List.of("moonrise", "c2me")) assertTrue(!ReadyChunks.gameChunkSystem(mod::equals), "no chunk is kept beside " + mod + ", which reports no drop");
		return 10;
	}

	private static Vec3 point(Random random) {
		return new Vec3(random.nextDouble(-31.9D, 31.9D), random.nextDouble(-31.9D, 31.9D), random.nextDouble(-31.9D, 31.9D));
	}

	/** The game's own chunk class, built without its constructor, holding four real sections. */
	private static LevelChunk chunk() throws ReflectiveOperationException {
		LevelChunkSection[] sections = new LevelChunkSection[(HIGH - LOW) >> 4];
		for (int i = 0; i < sections.length; i++) {
			sections[i] = new LevelChunkSection(new PalettedContainer<>(Blocks.AIR.defaultBlockState(), Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY)), null);
		}
		LevelChunk chunk = (LevelChunk) unsafe.allocateInstance(LevelChunk.class);
		unsafe.putObject(chunk, unsafe.objectFieldOffset(ChunkAccess.class.getDeclaredField("sections")), sections);
		return chunk;
	}

	private static final class PlacedLevel extends TestServerLevelBase {
		Map<BlockPos, BlockState> placed;
		Chunks chunks;
		int asked;
		private PlacedLevel() { super(null, null, null, null, null, null, false, 0L, List.of(), false); }

		void place(int x, int y, int z, BlockState state) {
			placed.put(new BlockPos(x, y, z), state);
			chunks.loaded.get(ChunkPos.pack(x >> 4, z >> 4)).getSections()[(y - LOW) >> 4].setBlockState(x & 15, y & 15, z & 15, state, false);
		}

		@Override public ServerChunkCache getChunkSource() { return chunks; }
		@Override public int getHeight() { return HIGH - LOW; }
		@Override public int getMinY() { return LOW; }
		@Override public int getMaxY() { return HIGH - 1; }
		@Override public BlockState getBlockState(BlockPos position) { asked++; return placed.getOrDefault(position.immutable(), Blocks.AIR.defaultBlockState()); }
		@Override public FluidState getFluidState(BlockPos position) { return getBlockState(position).getFluidState(); }
	}

	private static final class Chunks extends TestChunkCacheBase {
		Map<Long, LevelChunk> loaded;
		private Chunks() { super(); }
		@Override public LevelChunk getChunkNow(int x, int z) { return loaded.get(ChunkPos.pack(x, z)); }
	}
}
