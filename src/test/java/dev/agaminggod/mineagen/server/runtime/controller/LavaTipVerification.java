package dev.agaminggod.mineagen.server.runtime.controller;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockState;

/** A lava stop names a pool to cast at only where a source was seen; running lava is named as running lava. */
public final class LavaTipVerification {
	private static final String BUCKET = "water bucket carried in hotbar/offhand";
	private static int assertions;

	private LavaTipVerification() {
	}

	public static void main(String[] arguments) {
		System.out.println("PASS: " + verify() + " lava tip assertions");
	}

	public static int verify() {
		assertions = 0;
		BlockPos seen = new BlockPos(12, -35, 7), before = new BlockPos(9, -36, 4);
		String cast = "; cast_obsidian {x:12,y:-35,z:7,count:4,timeoutMs:300000} casts at this seen pool (needs water bucket and empty bucket; move into reach if needed)";
		equal("; lava pool seen at 12,-35,7; " + BUCKET + cast, ServerDigController.lavaTip(seen, true, null, BUCKET), "a source in view is the pool to cast at");
		equal(ServerDigController.lavaTip(seen, true, null, BUCKET), ServerDigController.lavaTip(seen, true, before, BUCKET), "a source in view goes before one seen earlier");

		String running = ServerDigController.lavaTip(seen, false, null, BUCKET);
		equal("; running lava seen at 12,-35,7, not a pool: a bucket cannot take it, and no source to cast from is in view; " + BUCKET, running, "running lava is named as such");
		check(!running.contains("cast_obsidian") && !running.contains("lava pool"), "running lava comes with no advice to cast there");

		String earlier = "; lava pool last seen before plugging at 9,-36,4; " + BUCKET + "; cast_obsidian {x:9,y:-36,z:4,";
		check(ServerDigController.lavaTip(null, false, before, BUCKET).startsWith(earlier), "a source seen earlier in the call is still named");
		check(ServerDigController.lavaTip(seen, false, before, BUCKET).startsWith(earlier), "running lava in view does not hide a source seen earlier");
		equal("; " + BUCKET + "; pool coordinates not seen: the lava sound only gives direction/range; expose it safely before cast_obsidian",
				ServerDigController.lavaTip(null, false, null, BUCKET), "lava only heard has no pool");

		BlockState source = Blocks.LAVA.defaultBlockState(), flow = source.setValue(LiquidBlock.LEVEL, 4), rock = Blocks.STONE.defaultBlockState();
		check(ServerDigController.besidePlug(before, at -> rock) == null, "a lone source the dig plugged is a pool no more");
		check(ServerDigController.besidePlug(before, at -> null) == null && ServerDigController.besidePlug(before, at -> flow) == null, "unseen cells and flow beside a plug are no pool");
		equal(before.north().toString(), String.valueOf(ServerDigController.besidePlug(before, at -> at.equals(before.north()) ? source : rock)), "a source beside the plug is the rest of its pool");
		check(ServerDigController.besidePlug(null, at -> source) == null, "nothing plugged, nothing beside it");
		return assertions;
	}

	private static void equal(String expected, String actual, String message) {
		check(expected.equals(actual), message + ": " + actual);
	}

	private static void check(boolean condition, String message) {
		assertions++;
		if (!condition) throw new AssertionError("LavaTipVerification: " + message);
	}
}
