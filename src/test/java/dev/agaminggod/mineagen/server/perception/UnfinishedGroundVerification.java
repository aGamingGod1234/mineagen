package dev.agaminggod.mineagen.server.perception;

import static dev.agaminggod.mineagen.verification.Verify.assertEquals;
import static dev.agaminggod.mineagen.verification.Verify.assertFalse;
import static dev.agaminggod.mineagen.verification.Verify.assertTrue;

import dev.agaminggod.mineagen.compat.TestChunkCacheBase;
import dev.agaminggod.mineagen.world.ReadyChunks;
import java.lang.reflect.Field;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;

/**
 * Just after a bot arrives, the ground ahead has a ticket but is still being made. Minecraft answers a block read there
 * by stopping the server thread until it is done, so this level throws on such a read: every look must stop short of it,
 * and must see it as soon as it is ready.
 */
public final class UnfinishedGroundVerification {
	private static final BlockPos STONE = new BlockPos(20, 65, 0);
	/** From x 12.2, z 12.5 the straight line to {@link #CORNER} runs past {@link #COVER} in chunk 0,1; only the line to its far edge crosses chunk 1,0. */
	private static final BlockPos CORNER = new BlockPos(19, 65, 19), COVER = new BlockPos(15, 65, 16);

	private UnfinishedGroundVerification() {
	}

	public static int verify() {
		net.minecraft.SharedConstants.tryDetectVersion();
		net.minecraft.server.Bootstrap.bootStrap();
		try {
			Field field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
			field.setAccessible(true);
			return verify((sun.misc.Unsafe) field.get(null));
		} catch (ReflectiveOperationException failure) {
			throw new AssertionError("unfinished ground fixture failed", failure);
		}
	}

	private static int verify(sun.misc.Unsafe unsafe) throws ReflectiveOperationException {
		GroundLevel level = (GroundLevel) unsafe.allocateInstance(GroundLevel.class);
		level.chunks = (GroundChunks) unsafe.allocateInstance(GroundChunks.class);
		level.chunks.level = level;
		level.chunks.resident = (EmptyChunk) unsafe.allocateInstance(EmptyChunk.class);
		BlockPos here = new BlockPos(0, 64, 0);

		level.ticketed = true;
		level.pendingFromChunkX = 1;
		assertTrue(level.hasChunkAt(STONE), "a ticket alone makes the game call the chunk present");
		assertFalse(ReadyChunks.ready(level, STONE), "ground still being made cannot be read");
		assertTrue(ReadyChunks.pending(level, STONE), "ground still being made is on its way");
		assertTrue(ReadyChunks.ready(level, here) && !ReadyChunks.pending(level, here), "finished ground reads at once");
		level.ticketed = false;
		assertFalse(ReadyChunks.ready(level, STONE) || ReadyChunks.pending(level, STONE), "ground nobody asked for is not on its way");
		level.ticketed = true;

		GroundPlayer player = (GroundPlayer) unsafe.allocateInstance(GroundPlayer.class);
		player.setId(1031); // 26.3 assigns entity IDs in the constructor, which Unsafe allocation skips.
		player.level = level;
		set(player, "position", new Vec3(0.5D, 64.0D, 0.5D));
		set(player, "blockPosition", here);
		set(player, "eyeHeight", 1.62F);
		set(player, "yRot", -90.0F);
		player.yRotO = player.yHeadRot = player.yHeadRotO = -90.0F;

		assertFalse(ObservationVisibility.canSeeBlock(level, player, STONE), "a look stops at the unfinished ground");
		assertTrue(sightRays(level, player).pending(), "sight lines cut short by unfinished ground are not kept");

		Vec3 eye = player.getEyePosition();
		Vec3 point = Vec3.atCenterOf(STONE);
		FarSight.SightCache cache = new FarSight.SightCache();
		FarSight.Sight cut = far(level, eye, cache, 32);
		assertEquals(null, cut.lineEnd(point), "far sight stops at the unfinished ground");
		assertTrue(cut.pending, "and its rows are not kept");
		assertEquals(null, far(level, eye, cache, 32).lineEnd(point), "and keeps stopping while it is unfinished");

		// Nothing in the world changed and the bot did not move: only the ground became ready.
		level.pendingFromChunkX = Integer.MAX_VALUE;
		assertTrue(ObservationVisibility.canSeeBlock(level, player, STONE), "the finished ground is seen");
		assertFalse(sightRays(level, player).pending(), "sight lines over finished ground may be kept");
		FarSight.Sight whole = far(level, eye, cache, 32);
		assertEquals(STONE, whole.lineEnd(point), "far sight draws the line again once the ground is ready");
		assertFalse(whole.pending, "rows over finished ground may be kept");
		assertEquals(STONE, far(level, eye, cache, 0).lineEnd(point), "and keeps that line without drawing it twice");

		set(player, "position", new Vec3(12.2D, 64.0D, 12.5D));
		set(player, "blockPosition", new BlockPos(12, 64, 12));
		set(player, "yRot", -45.0F);
		player.yRotO = player.yHeadRot = player.yHeadRotO = -45.0F;
		level.pendingFromChunkX = 1;
		level.pendingChunkZ = 0;
		assertFalse(ObservationVisibility.frame(level, player).seesCell(CORNER), "a line to the edge of a block stops at unfinished ground its centre line misses");
		level.pendingFromChunkX = Integer.MAX_VALUE;
		assertTrue(ObservationVisibility.frame(level, player).seesCell(CORNER), "and sees the block by that edge once the ground is ready");
		return 17;
	}

	private static FarSight.Sight far(ServerLevel level, Vec3 eye, FarSight.SightCache cache, int clips) {
		return new FarSight.Sight(level, eye, new Vec3(1, 0, 0), 256.0D, CollisionContext.empty(), cache, clips);
	}

	private static ServerObservationCollector.SightSample sightRays(ServerLevel level, ServerPlayer player) throws ReflectiveOperationException {
		var method = ServerObservationCollector.class.getDeclaredMethod("sightRays", ServerLevel.class, ServerPlayer.class, BlockPos.class);
		method.setAccessible(true);
		return (ServerObservationCollector.SightSample) method.invoke(null, level, player, player.blockPosition());
	}

	private static void set(Object target, String name, Object value) throws ReflectiveOperationException {
		Field field = Entity.class.getDeclaredField(name);
		field.setAccessible(true);
		field.set(target, value);
	}

	private static final class GroundPlayer extends ServerPlayer {
		GroundLevel level;
		private GroundPlayer() { super(null, null, null, null); }
		@Override public ServerLevel level() { return level; }
		@Override public boolean isDescending() { return false; }
		@Override public ItemStack getMainHandItem() { return ItemStack.EMPTY; }
	}

	private static final class GroundLevel extends ServerLevel {
		// 26.3 entities take their ID from the level, and ServerLevel asks its (absent) chunk source.
		private int fixtureEntityIds = 100_000;
		public int getNextEntityId() { return ++fixtureEntityIds; }
		GroundChunks chunks;
		boolean ticketed;
		int pendingFromChunkX;
		/** Only this row of chunks is unfinished; null for all. */
		Integer pendingChunkZ;
		boolean unfinished(int x, int z) { return x >= pendingFromChunkX && (pendingChunkZ == null || pendingChunkZ == z); }
		private GroundLevel() { super(null, null, null, null, null, null, false, 0L, List.of(), false); }
		@Override public ServerChunkCache getChunkSource() { return chunks; }
		@Override public boolean hasChunk(int x, int z) { return ticketed; }
		@Override public boolean hasChunkAt(BlockPos position) { return ticketed; }
		@Override public long getGameTime() { return 0L; }
		@Override public int getHeight() { return 384; }
		@Override public int getMinY() { return -64; }
		@Override public int getMaxY() { return 319; }
		@Override public BlockEntity getBlockEntity(BlockPos position) { return null; }
		@Override public BlockState getBlockState(BlockPos position) {
			if (unfinished(position.getX() >> 4, position.getZ() >> 4)) throw new AssertionError("a look waited for unfinished ground at " + position);
			return position.equals(STONE) || position.equals(CORNER) || position.equals(COVER) ? Blocks.STONE.defaultBlockState() : Blocks.AIR.defaultBlockState();
		}
		@Override public FluidState getFluidState(BlockPos position) { return getBlockState(position).getFluidState(); }
	}

	private static final class GroundChunks extends TestChunkCacheBase {
		GroundLevel level;
		LevelChunk resident;
		private GroundChunks() { super(); }
		@Override public LevelChunk getChunkNow(int x, int z) { return level.unfinished(x, z) ? null : resident; }
		@Override public ChunkAccess getChunk(int x, int z, ChunkStatus status, boolean create) {
			throw new AssertionError("a look must not wait for a chunk");
		}
	}

	private static final class EmptyChunk extends LevelChunk {
		private EmptyChunk() { super(null, null); }
		@Override public LevelChunkSection[] getSections() { return new LevelChunkSection[0]; }
	}
}
