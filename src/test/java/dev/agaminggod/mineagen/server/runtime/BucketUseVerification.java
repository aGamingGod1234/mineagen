package dev.agaminggod.mineagen.server.runtime;

import dev.agaminggod.mineagen.agent.AgentDomainException;
import dev.agaminggod.mineagen.server.perception.LavaSpread;
import dev.agaminggod.mineagen.server.perception.RegistryIds;
import java.util.HashMap;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/** use_item with a bucket aims where the bucket's own vanilla ray meets the requested source, as a player does. */
public final class BucketUseVerification {
	private static int assertions;
	private BucketUseVerification() { }

	public static int verify() {
		assertions = 0;
		// 26.4 gives a source and its flow the same Fluid object. Caching either name must leave the other intact.
		for (var block : java.util.List.of(Blocks.WATER, Blocks.LAVA)) {
			String name = block == Blocks.WATER ? "water" : "lava";
			FluidState still = block.defaultBlockState().getFluidState();
			FluidState stream = block.defaultBlockState().setValue(LiquidBlock.LEVEL, 2).getFluidState();
			check(RegistryIds.fluidId(stream).equals("minecraft:flowing_" + name), "a stream is named as flowing " + name);
			check(RegistryIds.fluidId(still).equals("minecraft:" + name), "a source keeps its own name for " + name);
			check(RegistryIds.fluidId(stream).equals("minecraft:flowing_" + name), "the cached stream stays distinct from its source");
		}
		Item empty = Items.BUCKET, water = Items.WATER_BUCKET;
		BlockPos source = new BlockPos(78, 40, 112), obsidian = new BlockPos(79, 40, 112);
		// Lava cast beside its water coolant: from the far side, the fresh obsidian hides the water's center.
		World cast = new World();
		cast.states.put(source, Blocks.WATER.defaultBlockState());
		cast.states.put(obsidian, Blocks.OBSIDIAN.defaultBlockState());
		for (int x = 76; x <= 82; x++) for (int z = 110; z <= 114; z++) cast.states.put(new BlockPos(x, 39, z), Blocks.STONE.defaultBlockState());
		Vec3 eye = new Vec3(80.43D, 41.62D, 112.51D), center = new Vec3(78.5D, 40.5D, 112.5D);
		BlockHitResult blocked = VanillaFluidRayFixture.hit(cast, eye, center, 4.5D, ClipContext.Fluid.SOURCE_ONLY);
		check(blocked.getType() == HitResult.Type.BLOCK && blocked.getBlockPos().equals(obsidian),
				"the bucket ray toward the hidden center meets the obsidian first: " + blocked.getBlockPos());
		Vec3 aim = BucketUse.aim(VanillaFluidRayFixture.player(cast, eye, 4.5D), empty, center);
		BlockHitResult filled = VanillaFluidRayFixture.hit(cast, eye, aim, 4.5D, ClipContext.Fluid.SOURCE_ONLY);
		check(!aim.equals(center) && filled.getType() == HitResult.Type.BLOCK && filled.getBlockPos().equals(source),
				"an empty bucket aims at the visible surface of the requested source: " + aim + " meets " + filled.getBlockPos());
		check(BucketUse.describe(cast, eye, blocked, 4.5D).startsWith("minecraft:obsidian at 79,40,112 face "),
				"the ray report names the block it met: " + BucketUse.describe(cast, eye, blocked, 4.5D));
		check(BucketUse.describe(cast, eye, filled, 4.5D).startsWith("minecraft:water source at 78,40,112 face up"),
				"the ray report names the source it met: " + BucketUse.describe(cast, eye, filled, 4.5D));

		Vec3 above = new Vec3(79.45D, 42.62D, 112.5D);
		check(BucketUse.aim(VanillaFluidRayFixture.player(cast, above, 4.5D), empty, center).equals(center),
				"a requested point the bucket ray already meets is kept");
		check(BucketUse.aim(VanillaFluidRayFixture.player(cast, eye, 4.5D), water, center).equals(center),
				"a filled bucket keeps the requested aim");
		World flowing = new World();
		flowing.states.put(source, Blocks.WATER.defaultBlockState().setValue(LiquidBlock.LEVEL, 2));
		try {
			BucketUse.aim(VanillaFluidRayFixture.player(flowing, eye, 4.5D), empty, center);
			check(false, "flowing water with no source has no bucket aim");
		} catch (AgentDomainException e) {
			check(e.code().equals("TARGET_OBSTRUCTED") && e.getMessage().contains("is minecraft:flowing_water (flowing)")
					&& e.getMessage().contains("no source feeds that flow"), "flowing water with no source is named: " + e.getMessage());
		}
		// A refill aimed at a flowing cell beside the source: the empty bucket's ray passes it to the end stone below, so the
		// aim moves to the source.
		World pour = new World();
		BlockPos poured = new BlockPos(3, 61, 11), flow = new BlockPos(5, 61, 11);
		pour.states.put(poured, Blocks.WATER.defaultBlockState());
		pour.states.put(poured.east(), Blocks.WATER.defaultBlockState().setValue(LiquidBlock.LEVEL, 1));
		pour.states.put(flow, Blocks.WATER.defaultBlockState().setValue(LiquidBlock.LEVEL, 2));
		for (int x = 0; x <= 9; x++) for (int z = 8; z <= 14; z++) pour.states.put(new BlockPos(x, 60, z), Blocks.END_STONE.defaultBlockState());
		Vec3 standing = new Vec3(6.5D, 62.62D, 11.5D), flowCenter = Vec3.atCenterOf(flow);
		BlockHitResult passes = VanillaFluidRayFixture.hit(pour, standing, flowCenter, 4.5D, ClipContext.Fluid.SOURCE_ONLY);
		check(passes.getType() == HitResult.Type.BLOCK && !passes.getBlockPos().equals(flow),
				"the empty bucket ray passes the flowing cell: " + passes.getBlockPos());
		Vec3 redirected = BucketUse.aim(VanillaFluidRayFixture.player(pour, standing, 4.5D), empty, flowCenter);
		BlockHitResult scoop = VanillaFluidRayFixture.hit(pour, standing, redirected, 4.5D, ClipContext.Fluid.SOURCE_ONLY);
		check(scoop.getType() == HitResult.Type.BLOCK && scoop.getBlockPos().equals(poured),
				"an aim into flowing water moves to the source it flows from: " + redirected + " meets " + scoop.getBlockPos());
		check(BucketUse.flowSources(pour, flow, pour.getFluidState(flow)).equals(java.util.List.of(poured)),
				"the flow is followed back to its one source");

		World sealed = new World();
		sealed.states.put(source, Blocks.WATER.defaultBlockState());
		for (var face : net.minecraft.core.Direction.values()) sealed.states.put(source.relative(face), Blocks.OBSIDIAN.defaultBlockState());
		try {
			BucketUse.aim(VanillaFluidRayFixture.player(sealed, eye, 4.5D), empty, center);
			check(false, "a sealed source has no bucket aim");
		} catch (AgentDomainException e) {
			check(e.code().equals("TARGET_OBSTRUCTED") && e.getMessage().contains("minecraft:water source at 78,40,112")
					&& e.getMessage().contains("minecraft:obsidian at 79,40,112"), "a sealed source reports what the ray meets: " + e.getMessage());
		}
		World open = new World();
		open.states.put(source, Blocks.WATER.defaultBlockState());
		Vec3 far = new Vec3(84.0D, 41.62D, 112.5D);
		try {
			BucketUse.aim(VanillaFluidRayFixture.player(open, far, 4.5D), empty, center);
			check(false, "a source beyond reach has no bucket aim");
		} catch (AgentDomainException e) {
			check(e.code().equals("TARGET_TOO_FAR") && e.getMessage().contains("a bucket reaches 4.5 m"), "out of reach is named: " + e.getMessage());
		}
		check(BucketUse.describe(open, far, VanillaFluidRayFixture.hit(open, far, center, 4.5D, ClipContext.Fluid.SOURCE_ONLY), 4.5D)
				.equals("nothing within 4.5 m"), "a miss names the reach");
		assertions += CoolingWaterRecoveryVerification.verify();
		verifyLavaPourAtBody();
		return assertions;
	}

	/**
	 * A lava pour whose uncast flow reaches the body, by vanilla spread over known cells, is refused (LAVA_POUR_AT_BODY);
	 * pours the flow cannot reach or water casts are not.
	 */
	private static void verifyLavaPourAtBody() {
		Map<BlockPos, BlockState> known = new HashMap<>();
		LavaSpread.Read read = (x, y, z) -> known.get(new BlockPos(x, y, z));
		// The crouched hitbox reaches 0.003 into x 223, so lava landing at 223,-52,-207 is in its own cell.
		AABB crouched = body(224.29661766615394D, -52.0D, -206.57784349514188D, 1.5D);
		check(BucketUse.lavaReachSeconds(read, crouched, new BlockPos(223, -52, -207), 30) == 0.0D, "c1-1's pour into its own cell is refused at 0 s");
		// The ray meets cobblestone 231,-54,-112 face up, so the lava lands at 231,-53,-112, beside the head cell.
		AABB standing = body(231.15558132141015D, -54.0D, -110.50100313291557D, 1.8D);
		for (int x = 226; x <= 238; x++) for (int z = -116; z <= -106; z++) {
			known.put(new BlockPos(x, -55, z), Blocks.DEEPSLATE.defaultBlockState());
			for (int y = -54; y <= -51; y++) known.put(new BlockPos(x, y, z), Blocks.AIR.defaultBlockState());
		}
		known.put(new BlockPos(231, -54, -112), Blocks.COBBLESTONE.defaultBlockState());
		double head = BucketUse.lavaReachSeconds(read, standing, new BlockPos(231, -53, -112), 30);
		check(head == 1.5D, "base-3's last pour (beside the head) reaches the body in one 1.5 s step: " + head);
		double diagonal = BucketUse.lavaReachSeconds(read, standing, new BlockPos(232, -54, -112), 30);
		check(diagonal == 3.0D, "a diagonal source reaches the body in two steps: " + diagonal);
		// Open floor: lava reaches 3 cells (drop-off 2 of 8), so 2 and 3 cells away still reach the body; 4 do not.
		check(BucketUse.lavaReachSeconds(read, standing, new BlockPos(233, -54, -111), 30) == 3.0D, "2 cells away on open floor reaches in 3 s");
		check(BucketUse.lavaReachSeconds(read, standing, new BlockPos(234, -54, -111), 30) == 4.5D, "3 cells away on open floor reaches in 4.5 s");
		check(BucketUse.lavaReachSeconds(read, standing, new BlockPos(235, -54, -111), 30) < 0.0D, "4 cells away on open floor does not reach");
		check(BucketUse.lavaReachSeconds(read, standing, new BlockPos(234, -54, -111), 10) == 1.5D, "the Nether's fast lava reaches 3 cells in 1.5 s");
		check(BucketUse.lavaReachSeconds(read, standing, new BlockPos(232, -51, -111), 30) == 6.0D,
				"a source above the head beside the body falls and spreads onto it");
		check(BucketUse.lavaReachSeconds(read, standing, new BlockPos(232, -55, -111), 30) < 0.0D, "a source below the feet does not rise into the body");
		// A walled mould: the same 2-cell pour behind a known wall cannot reach the body and is left to the player.
		for (int z = -116; z <= -106; z++) for (int y = -54; y <= -52; y++) known.put(new BlockPos(232, y, z), Blocks.STONE.defaultBlockState());
		check(BucketUse.lavaReachSeconds(read, standing, new BlockPos(233, -54, -111), 30) < 0.0D, "a pour behind a known wall is not refused");
		// Unknown cells at the body's level count open: the same pour with the wall unknown is refused.
		for (int z = -116; z <= -106; z++) for (int y = -54; y <= -52; y++) known.remove(new BlockPos(232, y, z));
		check(BucketUse.lavaReachSeconds(read, standing, new BlockPos(233, -54, -111), 30) == 3.0D, "unknown cells beside the body do not hide the flow");
		for (int z = -116; z <= -106; z++) for (int y = -54; y <= -52; y++) known.put(new BlockPos(232, y, z), Blocks.AIR.defaultBlockState());
		for (int y = -57; y <= -55; y++) known.put(new BlockPos(234, y, -111), Blocks.AIR.defaultBlockState());
		check(BucketUse.lavaReachSeconds(read, standing, new BlockPos(233, -54, -111), 30) < 0.0D, "a pour beside a drain on the far side of the body is not refused");
		check(BucketUse.lavaReachSeconds(read, standing, new BlockPos(233, -54, -111), 10) < 0.0D, "nor in the Nether (slope search 4)");
		// A drain on the body's side does not divert it: the flow still heads toward the body and is refused.
		for (int y = -57; y <= -55; y++) known.put(new BlockPos(234, y, -111), Blocks.DEEPSLATE.defaultBlockState());
		for (int y = -57; y <= -55; y++) known.put(new BlockPos(230, y, -111), Blocks.AIR.defaultBlockState());
		check(BucketUse.lavaReachSeconds(read, standing, new BlockPos(233, -54, -111), 30) == 3.0D, "a drain behind the body does not make the pour safe");
		for (int y = -57; y <= -55; y++) known.put(new BlockPos(230, y, -111), Blocks.DEEPSLATE.defaultBlockState());
		known.put(new BlockPos(232, -55, -111), Blocks.AIR.defaultBlockState());
		check(BucketUse.lavaReachSeconds(read, standing, new BlockPos(232, -54, -111), 30) == 3.0D, "a pour over a hole beside the body reaches it after the hole fills");
		known.put(new BlockPos(232, -55, -111), Blocks.DEEPSLATE.defaultBlockState());
		for (int y = -57; y <= -55; y++) known.put(new BlockPos(233, y, -111), Blocks.AIR.defaultBlockState());
		known.remove(new BlockPos(231, -55, -111));
		known.remove(new BlockPos(230, -55, -111));
		check(BucketUse.lavaReachSeconds(read, standing, new BlockPos(232, -54, -111), 30) == 1.5D, "an unseen drop under the body draws the flow toward it");
		known.put(new BlockPos(231, -55, -111), Blocks.DEEPSLATE.defaultBlockState());
		known.put(new BlockPos(230, -55, -111), Blocks.DEEPSLATE.defaultBlockState());
		check(BucketUse.lavaReachSeconds(read, standing, new BlockPos(232, -54, -111), 30) < 0.0D, "with the support seen, the far drain takes the flow");
		for (int y = -57; y <= -55; y++) known.put(new BlockPos(233, y, -111), Blocks.DEEPSLATE.defaultBlockState());
		BlockPos water = BucketUse.waterCell(read, standing, new BlockPos(231, -53, -112));
		check(new BlockPos(231, -52, -112).equals(water), "the refusal names the open cell above the landing cell for water: " + water);
		String text = BucketUse.refusal(new BlockPos(231, -53, -112), "", head, water, false);
		check(text.contains("231,-53,-112") && text.contains("1.5 s") && text.contains("water at 231,-52,-112") && text.contains("back into a lava source") && !text.contains("2+ cells"),
				"the refusal names the landing cell, the time and where water casts it: " + text);
		String nether = BucketUse.refusal(new BlockPos(231, -53, -112), "", head, null, true);
		check(!nether.contains("let water touch") && nether.contains("evaporates") && nether.contains("flow misses your body") && nether.contains("acceptLavaRisk"),
				"a Nether refusal offers a landing cell whose flow misses the body, not water: " + nether);

		// Cooling is vanilla's: water above or beside the landing cell casts it; water only below, or only in the cell (the
		// lava replaces it), does not.
		BlockPos cell = new BlockPos(232, -54, -111);
		World pool = new World();
		pool.states.put(cell.east(), Blocks.WATER.defaultBlockState().setValue(LiquidBlock.LEVEL, 3));
		check(BucketUse.cooled(pool, cell), "flowing water beside the landing cell casts it");
		pool.states.clear();
		pool.states.put(cell.above(), Blocks.WATER.defaultBlockState());
		check(BucketUse.cooled(pool, cell), "a water source above the landing cell casts it");
		pool.states.clear();
		pool.states.put(cell.below(), Blocks.WATER.defaultBlockState());
		check(!BucketUse.cooled(pool, cell), "water below the landing cell does not cast it");
		pool.states.clear();
		pool.states.put(cell, Blocks.WATER.defaultBlockState());
		check(!BucketUse.cooled(pool, cell), "a lone water source in the landing cell is replaced, not a coolant");
		// A pour back into the pool replaces a lava source with a lava source: nothing changes, so it is never refused.
		pool.states.clear();
		pool.states.put(cell, Blocks.LAVA.defaultBlockState());
		check(BucketUse.lavaSourceIn(pool, cell), "a lava source in the landing cell is a pour back into the pool");
		pool.states.put(cell, Blocks.LAVA.defaultBlockState().setValue(LiquidBlock.LEVEL, 4));
		check(!BucketUse.lavaSourceIn(pool, cell), "flowing lava in the landing cell becomes a new source and is checked");
	}

	private static AABB body(double x, double y, double z, double height) {
		return new AABB(x - 0.3D, y, z - 0.3D, x + 0.3D, y + height, z + 0.3D);
	}

	private static void check(boolean condition, String message) {
		if (!condition) throw new AssertionError(message);
		assertions++;
	}

	private static final class World implements BlockGetter {
		final Map<BlockPos, BlockState> states = new HashMap<>();
		public BlockState getBlockState(BlockPos position) { return states.getOrDefault(position, Blocks.AIR.defaultBlockState()); }
		public FluidState getFluidState(BlockPos position) { return getBlockState(position).getFluidState(); }
		public net.minecraft.world.level.block.entity.BlockEntity getBlockEntity(BlockPos position) { return null; }
		public int getHeight() { return 384; }
		public int getMinY() { return -64; }
	}
}
