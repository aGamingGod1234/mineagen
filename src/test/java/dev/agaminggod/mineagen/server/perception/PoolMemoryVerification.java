package dev.agaminggod.mineagen.server.perception;

import static dev.agaminggod.mineagen.verification.Verify.check;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LiquidBlock;

public final class PoolMemoryVerification {
	private PoolMemoryVerification() {
	}

	public static void main(String[] arguments) {
		net.minecraft.SharedConstants.tryDetectVersion();
		net.minecraft.server.Bootstrap.bootStrap();
		System.out.println("PASS: " + verify() + " pool memory assertions");
	}

	public static int verify() {
		var lava = Blocks.LAVA.defaultBlockState();
		check(PoolMemory.lavaSource(lava) && !PoolMemory.lavaSource(lava.setValue(LiquidBlock.LEVEL, 1)) && !PoolMemory.lavaSource(lava.setValue(LiquidBlock.LEVEL, 8))
				&& !PoolMemory.lavaSource(Blocks.WATER.defaultBlockState()) && !PoolMemory.lavaSource(null), "only a lava source counts as lava to take");

		PoolMemory memory = new PoolMemory();
		BlockPos body = new BlockPos(0, 0, 0), near = new BlockPos(5, -1, 0), far = new BlockPos(30, -1, 0), deep = new BlockPos(5, -12, 0);
		memory.add(Level.OVERWORLD, List.of(near, far, deep), 100L);
		check(memory.within(Level.OVERWORLD, body, PoolMemory.CAST_RANGE, 6, 4, 200L, at -> null).equals(List.of(near)), "cast_obsidian's reach: the near source only");
		check(memory.within(Level.OVERWORLD, body, PoolMemory.BUILD_RANGE, 16, 8, 200L, at -> null).size() == 3, "build's reach: all three from the same memory");
		check(memory.within(Level.NETHER, body, PoolMemory.BUILD_RANGE, 16, 8, 200L, at -> null).isEmpty(), "another dimension remembers its own pools");

		check(memory.within(Level.OVERWORLD, body, PoolMemory.CAST_RANGE, 6, 4, 200L, at -> lava).equals(List.of(near)), "seen as lava: kept");
		check(memory.within(Level.OVERWORLD, body, PoolMemory.CAST_RANGE, 6, 4, 200L, at -> Blocks.OBSIDIAN.defaultBlockState()).isEmpty()
				&& memory.within(Level.OVERWORLD, body, PoolMemory.CAST_RANGE, 6, 4, 200L, at -> null).isEmpty(), "seen as something else: gone for good");
		memory.drop(Level.OVERWORLD, far);
		check(memory.within(Level.OVERWORLD, body, PoolMemory.BUILD_RANGE, 16, 8, 200L, at -> null).equals(List.of(deep)), "a source taken is dropped");

		memory.add(Level.OVERWORLD, List.of(near), 5_000L);
		check(memory.within(Level.OVERWORLD, body, PoolMemory.BUILD_RANGE, 16, 8, 100L + PoolMemory.REMEMBER_TICKS, at -> null).size() == 2, "kept for the whole hour");
		check(memory.within(Level.OVERWORLD, body, PoolMemory.BUILD_RANGE, 16, 8, 101L + PoolMemory.REMEMBER_TICKS, at -> null).equals(List.of(near)), "past the hour only the one seen later is left");

		PoolMemory full = new PoolMemory();
		List<BlockPos> row = new ArrayList<>();
		for (int x = 0; x < 4096; x++) row.add(new BlockPos(x, 0, 0));
		full.add(Level.OVERWORLD, List.of(near), 1L);
		full.add(Level.OVERWORLD, row, 2L);
		var kept = full.within(Level.OVERWORLD, body, 5_000, 6, 4, 3L, at -> null);
		check(kept.size() == 4096 && !kept.contains(near), "a full memory lets the oldest sighting go");

		// A lake larger than the memory, seen again each scan: the newest cells stay, and a scan costs no search per cell.
		List<BlockPos> lake = new ArrayList<>();
		for (int x = 0; x < 6_000; x++) lake.add(new BlockPos(x, 0, 0));
		PoolMemory crowded = new PoolMemory();
		crowded.add(Level.OVERWORLD, List.of(near), 1L);
		crowded.add(Level.OVERWORLD, row.subList(0, 4095), 2L);
		crowded.add(Level.OVERWORLD, List.of(near), 3L);
		crowded.add(Level.OVERWORLD, List.of(far), 4L);
		var again = crowded.within(Level.OVERWORLD, body, 5_000, 6, 4, 5L, at -> null);
		check(again.size() == 4096 && again.contains(near) && !again.contains(row.get(0)), "a source seen again is no longer the oldest");
		for (int scan = 0; scan < 200; scan++) crowded.add(Level.OVERWORLD, lake, 10L + scan);
		var newest = crowded.within(Level.OVERWORLD, body, 10_000, 6, 4, 300L, at -> null);
		check(newest.size() == 4096 && newest.contains(lake.get(5_999)) && !newest.contains(near), "a lake past the limit keeps the cells seen last");
		return 12;
	}
}
