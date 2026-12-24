package dev.agaminggod.mineagen.client.gui.ground;

import java.util.HashMap;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.phys.Vec3;

/** The control center's window shows only what the bot could have seen, on made-up ground round the origin. */
public final class GroundSightVerification {
	private static final Vec3 EYE = new Vec3(.5, 1.62, .5);
	private static int checks;

	private GroundSightVerification() {
	}

	public static int verify() {
		net.minecraft.SharedConstants.tryDetectVersion();
		net.minecraft.server.Bootstrap.bootStrap();
		checks = 0;
		caves();
		doorsAndOres();
		underTheSky();
		standIns();
		return checks;
	}

	/** A room of 5 by 5, a tunnel east that turns south at x = 8, and a sealed cave to the west. */
	private static Map<BlockPos, BlockState> cave() {
		Map<BlockPos, BlockState> dug = new HashMap<>();
		dig(dug, -2, 0, -2, 2, 2, 2);
		dig(dug, 3, 0, 0, 8, 1, 0);
		dig(dug, 8, 0, 1, 8, 1, 12);
		dig(dug, -9, 0, -2, -6, 2, 2);
		return dug;
	}

	private static void caves() {
		GroundCells here = look(cave(), 0, null, EYE);
		check(here.open(1, 1, 1) && here.open(6, 0, 0), "the room and the tunnel ahead are open");
		check(here.open(8, 1, 2), "a few steps round a corner still show");
		check(!here.open(8, 1, 6) && !here.open(8, 0, 12), "the rest of the tunnel round the corner stays rock");
		check(!here.open(-7, 1, 0), "a sealed cave stays rock");
		GroundCells corner = look(cave(), 0, here, new Vec3(8.5, 1.62, .5));
		check(corner.open(8, 1, 12), "it opens once the bot looks down it");
		check(look(cave(), 0, corner, EYE).open(8, 1, 12), "and what was seen stays open");
	}

	private static void doorsAndOres() {
		Map<BlockPos, BlockState> dug = cave();
		BlockState iron = Blocks.IRON_ORE.defaultBlockState(), door = Blocks.IRON_DOOR.defaultBlockState();
		dug.put(new BlockPos(0, 1, 3), iron);
		dug.put(new BlockPos(0, 1, 5), iron);
		dug.put(new BlockPos(-10, 1, 0), iron);
		dig(dug, 0, 0, -8, 0, 1, -3);
		dug.put(new BlockPos(0, 1, -9), iron);
		dug.put(new BlockPos(0, 0, -4), door);
		dug.put(new BlockPos(0, 1, -4), door);
		check(shown(dug, 0, 1, 3).is(Blocks.IRON_ORE), "an ore in the room's wall shows");
		check(!shown(dug, 0, 1, 5).is(Blocks.IRON_ORE), "an ore inside rock is drawn as rock");
		check(!shown(dug, -10, 1, 0).is(Blocks.IRON_ORE), "an ore in a sealed cave is drawn as rock");
		check(!shown(dug, 0, 1, -9).is(Blocks.IRON_ORE), "an ore behind a closed door is drawn as rock");
		check(!look(dug, 0, null, EYE).open(0, 1, -7), "a closed door hides the passage behind it");
		dug.put(new BlockPos(0, 0, -4), door.setValue(BlockStateProperties.OPEN, true));
		dug.put(new BlockPos(0, 1, -4), door.setValue(BlockStateProperties.OPEN, true));
		check(shown(dug, 0, 1, -9).is(Blocks.IRON_ORE), "the ore shows through the open door");
		for (Block block : new Block[] {Blocks.LAVA, Blocks.OAK_LEAVES}) {
			dug.put(new BlockPos(0, 0, -4), block.defaultBlockState());
			dug.put(new BlockPos(0, 1, -4), block.defaultBlockState());
			check(!shown(dug, 0, 1, -9).is(Blocks.IRON_ORE), "lava and leaves hide what lies behind them");
		}
	}

	/** Flat ground with a hill in the east whose cave opens on its far side. */
	private static void underTheSky() {
		Map<BlockPos, BlockState> dug = new HashMap<>();
		dig(dug, -26, 0, -26, 26, 10, 26);
		for (int x = 5; x <= 15; x++) for (int z = -26; z <= 26; z++) for (int y = 0; y <= 5; y++) dug.remove(new BlockPos(x, y, z));
		dig(dug, 7, 0, 0, 15, 1, 0);
		GroundCells outside = look(dug, 15, null, EYE);
		check(!outside.indoors && outside.open(20, 0, 10), "air under the sky is open, even behind the hill");
		check(outside.open(14, 1, 0) && !outside.open(8, 0, 0) && !outside.open(11, 1, 0), "beyond its mouth, the cave in the hill's far side stays rock");
	}

	private static void standIns() {
		for (Block block : BuiltInRegistries.BLOCK) {
			if (!(block instanceof EntityBlock)) continue;
			String name = BuiltInRegistries.BLOCK.getKey(block).getPath(), stuff = GroundBuilder.standIn(name);
			check(BuiltInRegistries.BLOCK.containsKey(net.minecraft.resources.Identifier.withDefaultNamespace(stuff)), name + " has a real stand-in, not " + stuff);
		}
		check(GroundBuilder.standIn("red_wall_banner").equals("red_wool") && GroundBuilder.standIn("oak_wall_hanging_sign").equals("oak_planks"),
				"a stand-in is made of the same stuff");
	}

	private static void dig(Map<BlockPos, BlockState> dug, int x0, int y0, int z0, int x1, int y1, int z1) {
		for (BlockPos at : BlockPos.betweenClosed(x0, y0, z0, x1, y1, z1)) dug.put(at.immutable(), Blocks.AIR.defaultBlockState());
	}

	private static GroundCells look(Map<BlockPos, BlockState> dug, int sky, GroundCells before, Vec3 eye) {
		GroundCells cells = new GroundCells(at -> dug.getOrDefault(at, Blocks.STONE.defaultBlockState()), sky);
		new GroundBuilder().findWhatIsSeen(cells, before, eye);
		return cells;
	}

	private static BlockState shown(Map<BlockPos, BlockState> dug, int x, int y, int z) {
		GroundCells cells = new GroundCells(at -> dug.getOrDefault(at, Blocks.STONE.defaultBlockState()), 0);
		GroundBuilder builder = new GroundBuilder();
		builder.findWhatIsSeen(cells, null, EYE);
		return builder.shown(cells.state(x, y, z), x, y, z);
	}

	private static void check(boolean condition, String rule) {
		if (!condition) throw new AssertionError(rule);
		checks++;
	}
}
