package dev.agaminggod.mineagen.server.perception;

import static dev.agaminggod.mineagen.verification.Verify.assertEquals;
import static dev.agaminggod.mineagen.verification.Verify.assertFalse;
import static dev.agaminggod.mineagen.verification.Verify.assertTrue;

import dev.agaminggod.mineagen.compat.TestChunkCacheBase;
import dev.agaminggod.mineagen.world.ReadyChunks;
import dev.agaminggod.mineagen.compat.TestServerLevelBase;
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
import net.minecraft.world.phys.HitResult;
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
		EmptyChunk resident = (EmptyChunk) unsafe.allocateInstance(EmptyChunk.class);
		resident.level = level;
		level.chunks.resident = resident;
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

		// The chunk border is at x 16; the crosshair reaches 5 blocks.
		level.pendingChunkZ = null;
		look(player, new Vec3(15.9D, 64.0D, 0.5D), -90.0F);
		level.pendingFromChunkX = 1;
		assertEquals("miss", ServerObservationCollector.crosshair(player).get("type").getAsString(), "the crosshair stops at unfinished ground");
		level.pendingFromChunkX = Integer.MAX_VALUE;
		assertEquals("block", ServerObservationCollector.crosshair(player).get("type").getAsString(), "and rests on the block once the ground is ready");

		look(player, new Vec3(0.5D, 64.0D, 0.5D), -90.0F);
		GroundPlayer mob = (GroundPlayer) unsafe.allocateInstance(GroundPlayer.class);
		mob.setId(1032);
		mob.level = level;
		look(mob, new Vec3(18.5D, 64.0D, 0.5D), 90.0F);
		level.pendingFromChunkX = 1;
		assertEquals(null, ThreatPerception.shotLine(player, mob), "a shot across unfinished ground is neither clear nor blocked");
		level.pendingFromChunkX = Integer.MAX_VALUE;
		assertEquals("clear", ThreatPerception.shotLine(player, mob), "and is clear once the ground is ready");

		// The edge check asks the game what a shoved body would touch, one block around it included: never across the border.
		level.pendingFromChunkX = 1;
		assertTrue(ReadyChunks.ready(level, body(14.5D)), "a body two blocks from unfinished ground can be asked about");
		assertFalse(ReadyChunks.ready(level, body(14.8D)), "one block from it, the game would read across the border");
		look(player, new Vec3(14.5D, 64.0D, 0.5D), -90.0F);
		assertEquals(null, dev.agaminggod.mineagen.server.runtime.controller.BrinkGuard.facts(player), "no edge is claimed on ground still being made");
		assertTrue(level.collisions > 0, "the finished side is still checked");

		// Two lava sources in stone on the border, with one open cell across it.
		BlockPos lava = new BlockPos(15, 64, 5);
		level.pocket = java.util.Map.of(lava, Blocks.LAVA.defaultBlockState(), lava.west(), Blocks.LAVA.defaultBlockState(),
				lava.east(), Blocks.AIR.defaultBlockState());
		level.pendingFromChunkX = 1;
		var at = new BlockPos.MutableBlockPos();
		assertFalse(LavaSpread.spreadable(level.chunks, level.chunks.resident, 15, 64, 5, at), "lava is not held to run into unfinished ground");
		assertTrue(CastLava.usable(level, lava, 10), "a pool that runs into unfinished ground is not called small");
		level.pendingFromChunkX = Integer.MAX_VALUE;
		assertTrue(LavaSpread.spreadable(level.chunks, level.chunks.resident, 15, 64, 5, at), "lava runs into the open cell once the ground is ready");
		assertFalse(CastLava.usable(level, lava, 10), "and the pool is small once all of it is read");

		// The way out of a hole: no wall and no footing is claimed on unfinished ground.
		level.pendingFromChunkX = 1;
		assertEquals(false, escape("solid", level, lava.east().above()), "no wall is claimed on ground still being made");
		assertEquals(false, escape("standable", level, lava.east()), "and no place to stand");
		level.pendingFromChunkX = Integer.MAX_VALUE;
		assertEquals(true, escape("solid", level, lava.east().above()), "and the wall is there once it is ready");

		// A line's end: unchanged over finished ground, pulled in to the border of unfinished ground.
		level.pocket = null;
		java.util.Random random = new java.util.Random(24);
		int moved = 0;
		for (int i = 0; i < 2_000; i++) {
			Vec3 from = new Vec3(random.nextDouble() * 64 - 32, 65.0D, random.nextDouble() * 64 - 32);
			Vec3 along = Vec3.directionFromRotation(random.nextFloat() * 180 - 90, random.nextFloat() * 360);
			ObservationVisibility.ReadyLine line = ObservationVisibility.readyLine(level, from, along, 96.0D);
			if (!line.whole() || line.pending() || !line.end().equals(from.add(along.scale(96.0D)))) moved++;
		}
		assertEquals(0, moved, "over finished ground a line ends where it always did");
		level.pendingFromChunkX = 1;
		ObservationVisibility.ReadyLine cutShort = ObservationVisibility.readyLine(level, new Vec3(0.5D, 65.0D, 0.5D), new Vec3(1, 0, 0), 96.0D);
		assertTrue(cutShort.pending() && !cutShort.whole() && cutShort.end().x < 16.0D && cutShort.end().x > 15.9D, "a line ends at the border of unfinished ground");
		assertTrue(ObservationVisibility.readyLine(level, new Vec3(20.5D, 65.0D, 0.5D), new Vec3(1, 0, 0), 96.0D).end() == null, "and has no end when it starts there");

		// A dig's look round a cave: the level throws if any of its lines is read across the border.
		look(player, new Vec3(0.5D, 64.0D, 0.5D), -90.0F);
		assertTrue(caveCut(unsafe, player), "a look round a cave stops at unfinished ground and knows it");
		level.pendingFromChunkX = Integer.MAX_VALUE;
		assertFalse(caveCut(unsafe, player), "and misses nothing once the ground is ready");

		// What a break order's hand reaches: the level throws if its ray is read across the border.
		look(player, new Vec3(15.9D, 64.0D, 0.5D), -90.0F);
		level.pendingFromChunkX = 1;
		assertEquals(HitResult.Type.MISS, reached(player).getType(), "the hand reaches nothing across unfinished ground");
		look(player, new Vec3(16.5D, 64.0D, 0.5D), -90.0F);
		assertEquals(HitResult.Type.MISS, reached(player).getType(), "nor from inside it");
		look(player, new Vec3(15.9D, 64.0D, 0.5D), -90.0F);
		level.pendingFromChunkX = Integer.MAX_VALUE;
		assertEquals(HitResult.Type.BLOCK, reached(player).getType(), "and reaches the block once the ground is ready");
		return 42;
	}

	private static Object escape(String question, ServerLevel level, BlockPos at) throws ReflectiveOperationException {
		var method = dev.agaminggod.mineagen.server.runtime.controller.ServerEscapeController.class.getDeclaredMethod(question,
				net.minecraft.world.level.Level.class, BlockPos.class);
		method.setAccessible(true);
		return method.invoke(null, level, at);
	}

	private static HitResult reached(ServerPlayer player) throws ReflectiveOperationException {
		var ray = dev.agaminggod.mineagen.server.runtime.ServerActionExecutor.class.getDeclaredMethod("breakRayTarget", ServerPlayer.class);
		ray.setAccessible(true);
		return (HitResult) ray.invoke(null, player);
	}

	private static boolean caveCut(sun.misc.Unsafe unsafe, ServerPlayer player) throws ReflectiveOperationException {
		Class<?> type = dev.agaminggod.mineagen.server.runtime.controller.ServerDigController.class;
		Object dig = unsafe.allocateInstance(type);
		var scan = type.getDeclaredMethod("scanCave", ServerPlayer.class);
		scan.setAccessible(true);
		scan.invoke(dig, player);
		Field cut = type.getDeclaredField("caveCut");
		cut.setAccessible(true);
		return cut.getBoolean(dig);
	}

	private static net.minecraft.world.phys.AABB body(double x) {
		return new net.minecraft.world.phys.AABB(x - 0.3D, 64.0D, 0.2D, x + 0.3D, 65.8D, 0.8D);
	}

	private static void look(GroundPlayer player, Vec3 feet, float yaw) throws ReflectiveOperationException {
		set(player, "position", feet);
		set(player, "blockPosition", BlockPos.containing(feet));
		set(player, "bb", new net.minecraft.world.phys.AABB(feet.x - 0.3D, feet.y, feet.z - 0.3D, feet.x + 0.3D, feet.y + 1.8D, feet.z + 0.3D));
		set(player, "eyeHeight", 1.62F);
		set(player, "yRot", yaw);
		player.xo = feet.x; player.yo = feet.y; player.zo = feet.z;
		player.yRotO = player.yHeadRot = player.yHeadRotO = yaw;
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
		@Override public boolean onGround() { return true; }
		@Override public boolean isAlive() { return true; }
		@Override public boolean isSpectator() { return false; }
		@Override public boolean isPassenger() { return false; }
		@Override public boolean isFallFlying() { return false; }
		@Override public boolean isInWater() { return false; }
		@Override public boolean isInLava() { return false; }
		@Override public boolean onClimbable() { return false; }
		@Override public boolean hasEffect(net.minecraft.core.Holder<net.minecraft.world.effect.MobEffect> effect) { return true; }
		@Override public ItemStack getItemBySlot(net.minecraft.world.entity.EquipmentSlot slot) { return ItemStack.EMPTY; }
		@Override public float maxUpStep() { return 0.6F; }
		@Override public net.minecraft.world.entity.player.Abilities getAbilities() { return new net.minecraft.world.entity.player.Abilities(); }
		@Override public double blockInteractionRange() { return 5.0D; }
		@Override public double entityInteractionRange() { return 3.0D; }
	}

	private static final class GroundLevel extends TestServerLevelBase {
		// 26.3 entities take their ID from the level, and ServerLevel asks its (absent) chunk source.
		private int fixtureEntityIds = 100_000;
		public int getNextEntityId() { return ++fixtureEntityIds; }
		GroundChunks chunks;
		boolean ticketed;
		int pendingFromChunkX;
		/** Only this row of chunks is unfinished; null for all. */
		Integer pendingChunkZ;
		/** When set, these cells stand in solid stone. */
		java.util.Map<BlockPos, BlockState> pocket;
		int collisions;
		/** As the game's collision check: it reads one block around the box. Every body here is held in by walls. */
		@Override public boolean noCollision(Entity entity, net.minecraft.world.phys.AABB box) {
			for (int x = net.minecraft.util.Mth.floor(box.minX) - 1; x <= net.minecraft.util.Mth.floor(box.maxX) + 1; x++) {
				if (unfinished(x >> 4, 0)) throw new AssertionError("an edge check waited for unfinished ground at " + box);
			}
			collisions++;
			return false;
		}
		boolean unfinished(int x, int z) { return x >= pendingFromChunkX && (pendingChunkZ == null || pendingChunkZ == z); }
		private GroundLevel() { super(null, null, null, null, null, null, false, 0L, List.of(), false); }
		@Override public ServerChunkCache getChunkSource() { return chunks; }
		@Override public boolean hasChunk(int x, int z) { return ticketed; }
		@Override public boolean hasChunkAt(BlockPos position) { return ticketed; }
		@Override public long getGameTime() { return 0L; }
		@Override public net.minecraft.core.RegistryAccess registryAccess() {
			return new net.minecraft.core.RegistryAccess.ImmutableRegistryAccess(List.of(new net.minecraft.core.MappedRegistry<>(
					net.minecraft.core.registries.Registries.ENCHANTMENT, com.mojang.serialization.Lifecycle.stable()).freeze()));
		}
		@Override public int getHeight() { return 384; }
		@Override public int getMinY() { return -64; }
		@Override public int getMaxY() { return 319; }
		@Override public List<Entity> getEntities(Entity except, net.minecraft.world.phys.AABB box, java.util.function.Predicate<? super Entity> filter) { return List.of(); }
		@Override public BlockEntity getBlockEntity(BlockPos position) { return null; }
		@Override public BlockState getBlockState(BlockPos position) {
			if (unfinished(position.getX() >> 4, position.getZ() >> 4)) throw new AssertionError("a look waited for unfinished ground at " + position);
			if (pocket != null) return pocket.getOrDefault(position.immutable(), Blocks.STONE.defaultBlockState());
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
		GroundLevel level;
		@Override public BlockState getBlockState(BlockPos position) { return level.getBlockState(position); }
		@Override public LevelChunkSection[] getSections() { return new LevelChunkSection[0]; }
	}
}
