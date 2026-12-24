package dev.agaminggod.mineagen.client.gui.ground;

import java.util.HashMap;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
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
		sunkenFeet();
		roofsAndFloors();
		sidesBetween();
		standIns();
		mobsAndItems();
		chests();
		frames();
		secondCamera();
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
		for (Block block : new Block[] {Blocks.LAVA, Blocks.OAK_LEAVES, Blocks.POWDER_SNOW}) {
			dug.put(new BlockPos(0, 0, -4), block.defaultBlockState());
			dug.put(new BlockPos(0, 1, -4), block.defaultBlockState());
			check(!shown(dug, 0, 1, -9).is(Blocks.IRON_ORE), block + " hides what lies behind it");
		}
		// The passage runs north; the bot stands in the doorway, the shut door on either side of its block.
		for (Direction facing : new Direction[] {Direction.SOUTH, Direction.NORTH}) {
			BlockState shut = door.setValue(BlockStateProperties.HORIZONTAL_FACING, facing);
			dug.put(new BlockPos(0, 0, -4), shut);
			dug.put(new BlockPos(0, 1, -4), shut);
			boolean ahead = facing == Direction.SOUTH;
			GroundCells inDoor = look(dug, 0, null, new Vec3(.5, 1.62, -3.5));
			check(inDoor.open(0, 1, -8) != ahead && inDoor.open(0, 2, 2) == ahead, "a shut door hides one side from a bot in its doorway, door facing " + facing);
		}
		// A ladder shaft under a hatch.
		Map<BlockPos, BlockState> shaft = new HashMap<>();
		dig(shaft, 0, 0, 0, 0, 8, 0);
		BlockState hatch = Blocks.IRON_TRAPDOOR.defaultBlockState().setValue(BlockStateProperties.HALF, net.minecraft.world.level.block.state.properties.Half.TOP);
		shaft.put(new BlockPos(0, 1, 0), hatch);
		check(!look(shaft, 0, null, EYE).open(0, 7, 0), "a closed hatch hides the shaft above a bot whose head is in its block");
		shaft.put(new BlockPos(0, 1, 0), hatch.setValue(BlockStateProperties.OPEN, true));
		check(look(shaft, 0, null, EYE).open(0, 7, 0), "an open one shows it");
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

	/** Feet sink into soul sand, so the block they are in is the sand itself. */
	private static void sunkenFeet() {
		for (Block block : new Block[] {Blocks.SOUL_SAND, Blocks.MUD, Blocks.DIRT_PATH}) {
			Map<BlockPos, BlockState> dug = new HashMap<>();
			dig(dug, -5, 1, -5, 5, 4, 5);
			for (BlockPos at : BlockPos.betweenClosed(-5, 0, -5, 5, 0, 5)) dug.put(at.immutable(), block.defaultBlockState());
			dug.put(new BlockPos(0, 2, 6), Blocks.NETHER_GOLD_ORE.defaultBlockState());
			Vec3 eye = new Vec3(.5, .875 + 1.62, .5);
			GroundCells cells = look(dug, 0, null, eye);
			check(cells.open(4, 1, 4) && cells.open(0, 1, 0) && cells.open(-5, 4, 5), "a bot on " + block + " sees the room it stands in");
			check(shown(dug, 0, 2, 6, eye).is(Blocks.NETHER_GOLD_ORE), "and the ore in its wall");
		}
	}

	private static void roofsAndFloors() {
		BlockState slab = Blocks.OAK_SLAB.defaultBlockState(), hatch = Blocks.OAK_TRAPDOOR.defaultBlockState();
		BlockState high = slab.setValue(BlockStateProperties.SLAB_TYPE, net.minecraft.world.level.block.state.properties.SlabType.TOP);
		for (BlockState roof : new BlockState[] {slab, high, Blocks.OAK_STAIRS.defaultBlockState(), hatch, Blocks.LAVA.defaultBlockState(), Blocks.POWDER_SNOW.defaultBlockState()}) {
			Map<BlockPos, BlockState> dug = new HashMap<>();
			dig(dug, -26, 0, -26, 26, 10, 26);
			// A house without windows, 8 blocks wide, and a shaft under one lid of the same stuff.
			for (int x = 6; x <= 13; x++) for (int z = -4; z <= 3; z++) for (int y = 0; y <= 4; y++) {
				boolean wall = x == 6 || x == 13 || z == -4 || z == 3;
				if (y == 4) dug.put(new BlockPos(x, y, z), roof);
				else if (wall) dug.remove(new BlockPos(x, y, z));
			}
			dig(dug, -8, -7, 0, -8, -2, 0);
			dug.put(new BlockPos(-8, -1, 0), roof);
			GroundCells cells = look(dug, 15, null, EYE);
			check(!cells.open(9, 0, 0) && !cells.open(9, 3, 0), "the inside of a house stays hidden under a roof of " + roof);
			check(!cells.open(-8, -2, 0) && !cells.open(-8, -6, 0), "a shaft stays hidden under a lid of " + roof);
			check(cells.open(9, 5, 0) && cells.open(-8, 0, 0), "the air above it is open");
			if (roof == high) check(shown(dug, 9, 4, 0, EYE, 15) == high, "a roof of high slabs is drawn as slabs");
		}
		// A cellar under a slab floor, with a stairwell the bot can't see down from where it stands, and an ore under snow.
		Map<BlockPos, BlockState> dug = new HashMap<>();
		dig(dug, -6, 0, -6, 6, 3, 6);
		dig(dug, -6, -5, -6, 6, -2, 6);
		for (BlockPos at : BlockPos.betweenClosed(-6, -1, -6, 6, -1, 6)) dug.put(at.immutable(), slab);
		dug.put(new BlockPos(6, -1, 6), Blocks.AIR.defaultBlockState());
		GroundCells cells = look(dug, 0, null, EYE);
		check(cells.open(0, -1, 0) && !cells.open(-3, -3, -3), "a slab floor hides the cellar below it");
		Map<BlockPos, BlockState> hill = cave();
		hill.put(new BlockPos(1, -1, 1), Blocks.COAL_ORE.defaultBlockState());
		check(shown(hill, 1, -1, 1).is(Blocks.COAL_ORE), "an ore in the floor shows");
		hill.put(new BlockPos(1, 0, 1), Blocks.SNOW.defaultBlockState());
		check(!shown(hill, 1, -1, 1).is(Blocks.COAL_ORE), "an ore under a layer of snow is drawn as rock");
		// Head in powder snow beside a hollow with an ore in its far wall.
		Map<BlockPos, BlockState> buried = new HashMap<>();
		dig(buried, 1, 0, 0, 6, 1, 0);
		buried.put(new BlockPos(7, 1, 0), Blocks.IRON_ORE.defaultBlockState());
		for (Block block : new Block[] {Blocks.POWDER_SNOW, Blocks.OAK_LEAVES, Blocks.AIR}) {
			buried.put(new BlockPos(0, 0, 0), block.defaultBlockState());
			buried.put(new BlockPos(0, 1, 0), block.defaultBlockState());
			check(shown(buried, 7, 1, 0).is(Blocks.IRON_ORE) == (block == Blocks.AIR), "an ore in a hollow beside a bot whose head is in " + block);
		}
		hill.put(new BlockPos(0, -4, 0), Blocks.SUSPICIOUS_SAND.defaultBlockState());
		check(!shown(hill, 0, -4, 0).is(Blocks.SUSPICIOUS_SAND), "sand worth brushing is not given away under the ground");
	}

	/** Which sides between two blocks of one kind are left out of the picture. */
	private static void sidesBetween() {
		BlockState slab = Blocks.OAK_SLAB.defaultBlockState(), high = slab.setValue(BlockStateProperties.SLAB_TYPE, net.minecraft.world.level.block.state.properties.SlabType.TOP);
		BlockState leaves = Blocks.OAK_LEAVES.defaultBlockState(), pane = Blocks.GLASS_PANE.defaultBlockState();
		check(GroundBuilder.joined(slab, slab) && !GroundBuilder.joined(slab, high), "a low slab beside a high one keeps its side");
		check(!GroundBuilder.joined(slab, Blocks.BIRCH_SLAB.defaultBlockState()), "so do slabs of two woods");
		check(GroundBuilder.joined(leaves, leaves.setValue(BlockStateProperties.DISTANCE, 3)) && GroundBuilder.joined(pane, pane.setValue(BlockStateProperties.EAST, true)),
				"leaves and panes stay without inner sides");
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

	/** Mobs, players and items show by the same line as ore, and only while it is clear. */
	private static void mobsAndItems() {
		Map<BlockPos, BlockState> dug = cave();
		check(sees(dug, 2.5, 0, 2.5, 1.95), "a zombie in the bot's room shows");
		check(sees(dug, 7.5, 0, .5, .25), "an item on the tunnel's floor ahead shows");
		check(!sees(dug, 8.5, 0, 6.5, 1.95), "a zombie round the tunnel's corner does not");
		check(!sees(dug, 8.5, 0, 3.5, 1.95), "not even where the tunnel itself still shows");
		check(!sees(dug, -7.5, 0, .5, 1.95), "a zombie in a sealed cave does not");
		check(!sees(dug, 30.5, 0, .5, 1.95), "a mob beyond the copied blocks does not");
		dig(dug, 0, 0, -8, 0, 1, -3);
		check(sees(dug, .5, 0, -6.5, 1.95), "a zombie down a passage shows");
		BlockState door = Blocks.IRON_DOOR.defaultBlockState();
		for (BlockState shut : new BlockState[] {door, Blocks.OAK_LEAVES.defaultBlockState(), Blocks.LAVA.defaultBlockState(), Blocks.POWDER_SNOW.defaultBlockState(),
				Blocks.STONE.defaultBlockState()}) {
			dug.put(new BlockPos(0, 0, -4), shut);
			dug.put(new BlockPos(0, 1, -4), shut);
			check(!sees(dug, .5, 0, -6.5, 1.95), "a zombie behind " + shut + " does not");
			check(!sees(dug, .5, 0, -3.5, 1.95), "a zombie inside " + shut + " does not");
		}
		for (BlockState clear : new BlockState[] {door.setValue(BlockStateProperties.OPEN, true), Blocks.GLASS.defaultBlockState(), Blocks.WATER.defaultBlockState(),
				Blocks.OAK_FENCE.defaultBlockState()}) {
			dug.put(new BlockPos(0, 0, -4), clear);
			dug.put(new BlockPos(0, 1, -4), clear);
			check(sees(dug, .5, 0, -6.5, 1.95), "a zombie behind " + clear + " shows");
		}
		// One block of wall at its feet, then one at its head: the other half is still in plain view.
		dug.put(new BlockPos(0, 0, -4), Blocks.STONE.defaultBlockState());
		dug.put(new BlockPos(0, 1, -4), Blocks.AIR.defaultBlockState());
		check(sees(dug, .5, 0, -5.5, 1.95), "a zombie behind a low wall shows by its head");
		check(!sees(dug, .5, 0, -4.9, .25), "an item behind that wall does not");
		// Under the open sky the ground behind a hill shows, but not who stands there.
		Map<BlockPos, BlockState> hill = new HashMap<>();
		dig(hill, -26, 0, -26, 26, 10, 26);
		for (int x = 5; x <= 8; x++) for (int z = -26; z <= 26; z++) for (int y = 0; y <= 5; y++) hill.remove(new BlockPos(x, y, z));
		GroundCells outside = look(hill, 15, null, EYE);
		check(outside.open(12, 0, 0) && !GroundSight.sees(outside, EYE, box(12.5, 0, .5, 1.95)), "a creeper behind a hill does not show, though the air there does");
		check(GroundSight.sees(outside, EYE, box(4.5, 0, 8.5, 1.7)), "one before the hill does");
		// A cellar below the floor.
		Map<BlockPos, BlockState> house = cave();
		dig(house, -2, -4, -2, 2, -2, 2);
		check(!sees(house, .5, -4, .5, 1.95), "a zombie in a cellar under the bot's feet does not");
	}

	/** A frame or painting shows from its front alone, and nothing beyond the haze. */
	private static void frames() {
		for (GroundCamera camera : GroundCamera.values()) {
			int fronts = 0;
			for (Direction front : Direction.Plane.HORIZONTAL) {
				boolean shows = RealGroundLife.shows(camera, 3, -4, front);
				if (shows) fronts++;
				check(shows != RealGroundLife.shows(camera, 3, -4, front.getOpposite()), "a frame shows from one side only");
			}
			check(fronts == 2, "two of four walls face the window");
			check(RealGroundLife.shows(camera, 3, -4, Direction.UP) && RealGroundLife.shows(camera, -16, 16, null), "a frame on the floor shows, and a mob near the edge");
			check(!RealGroundLife.shows(camera, 20, 20, null), "a mob beyond the haze does not");
		}
	}

	/** Chests and their like show where a block of stone would, no further and no less. */
	private static void chests() {
		for (BlockState thing : new BlockState[] {Blocks.CHEST.defaultBlockState(), Blocks.ENDER_CHEST.defaultBlockState(), Blocks.OAK_SIGN.defaultBlockState(),
				Blocks.SKELETON_SKULL.defaultBlockState(), Blocks.SPAWNER.defaultBlockState(), Blocks.END_PORTAL.defaultBlockState()}) {
			Map<BlockPos, BlockState> dug = cave();
			for (BlockPos at : new BlockPos[] {new BlockPos(2, 0, 2), new BlockPos(-7, 0, 0), new BlockPos(0, -4, 0), new BlockPos(0, 0, -9)}) dug.put(at, thing);
			check(thing(dug, 2, 0, 2), thing + " in the bot's room shows");
			check(!thing(dug, -7, 0, 0), "one in a sealed cave does not");
			check(!thing(dug, 0, -4, 0), "nor one buried under its feet");
			check(!thing(dug, 0, 0, -9), "nor one buried behind a wall");
			dig(dug, 0, 0, -8, 0, 1, -3);
			check(thing(dug, 0, 0, -9), "one at the end of an open passage shows");
			dug.put(new BlockPos(0, 0, -4), Blocks.STONE.defaultBlockState());
			dug.put(new BlockPos(0, 1, -4), Blocks.STONE.defaultBlockState());
			check(!thing(dug, 0, 0, -9), "not once the passage is shut");
		}
		check(!thing(cave(), 0, 0, 0), "air is no chest");
	}

	/** The game's own renderer is handed the same blocks, light and chests whatever lies where the bot has not looked. */
	private static void secondCamera() {
		BlockState[] secrets = {Blocks.LAVA.defaultBlockState(), Blocks.CHEST.defaultBlockState(), Blocks.TORCH.defaultBlockState(), Blocks.SPAWNER.defaultBlockState(), Blocks.WATER.defaultBlockState()};
		Map<BlockPos, BlockState> plain = cave(), whole = cave(), loud = cave();
		for (BlockPos at : BlockPos.betweenClosed(-9, 0, -2, -6, 2, 2)) {
			whole.remove(at);
			loud.put(at.immutable(), secrets[Math.floorMod(at.getX() + at.getY() + at.getZ(), secrets.length)]);
		}
		for (BlockPos at : new BlockPos[] {new BlockPos(-10, 1, 0), new BlockPos(-4, 1, 1), new BlockPos(1, -3, 2), new BlockPos(5, 0, -4)}) loud.put(at, Blocks.DIAMOND_ORE.defaultBlockState());
		Map<BlockPos, BlockState> open = cave();
		open.put(new BlockPos(1, 0, -1), Blocks.LAVA.defaultBlockState());
		for (int sky : new int[] {0, 12}) for (GroundCamera camera : GroundCamera.values()) {
			RealGroundBlocks rock = blocks(whole, sky, camera);
			check(same(rock, blocks(plain, sky, camera)), "a sealed cave is rock to the second camera, from " + camera);
			check(same(rock, blocks(loud, sky, camera)), "and lava, a chest, a torch, water or an ore out of sight changes nothing, from " + camera);
			check(!same(rock, blocks(open, sky, camera)), "while lava in the bot's own room does, from " + camera);
			check(rock.sky(1, 1, 1) == sky && rock.sky(-7, 1, 0) < Math.max(sky, 7), "the room keeps its light, and the sealed cave's own never comes out");
		}
	}

	private static RealGroundBlocks blocks(Map<BlockPos, BlockState> dug, int sky, GroundCamera camera) {
		GroundCells cells = new GroundCells(at -> dug.getOrDefault(at, Blocks.STONE.defaultBlockState()), sky);
		GroundBuilder builder = new GroundBuilder();
		builder.findWhatIsSeen(cells, null, EYE);
		builder.cut(camera);
		return new RealGroundBlocks(builder, cells, camera);
	}

	private static boolean same(RealGroundBlocks one, RealGroundBlocks two) {
		for (int y = RealGroundBlocks.LOW; y <= RealGroundBlocks.HIGH; y++) for (int z = -RealGroundBlocks.REACH; z <= RealGroundBlocks.REACH; z++) for (int x = -RealGroundBlocks.REACH; x <= RealGroundBlocks.REACH; x++) {
			if (one.state(x, y, z) != two.state(x, y, z) || one.sky(x, y, z) != two.sky(x, y, z) || one.block(x, y, z) != two.block(x, y, z)) return false;
		}
		return one.things.equals(two.things);
	}

	private static boolean thing(Map<BlockPos, BlockState> dug, int x, int y, int z) {
		return GroundSight.thing(look(dug, 0, null, EYE), x, y, z);
	}

	private static boolean sees(Map<BlockPos, BlockState> dug, double x, double y, double z, double height) {
		return GroundSight.sees(look(dug, 0, null, EYE), EYE, box(x, y, z, height));
	}

	private static net.minecraft.world.phys.AABB box(double x, double y, double z, double height) {
		return new net.minecraft.world.phys.AABB(x - .3, y, z - .3, x + .3, y + height, z + .3);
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
		return shown(dug, x, y, z, EYE);
	}

	private static BlockState shown(Map<BlockPos, BlockState> dug, int x, int y, int z, Vec3 eye) {
		return shown(dug, x, y, z, eye, 0);
	}

	private static BlockState shown(Map<BlockPos, BlockState> dug, int x, int y, int z, Vec3 eye, int sky) {
		GroundCells cells = new GroundCells(at -> dug.getOrDefault(at, Blocks.STONE.defaultBlockState()), sky);
		GroundBuilder builder = new GroundBuilder();
		builder.findWhatIsSeen(cells, null, eye);
		return builder.shown(cells.state(x, y, z), x, y, z);
	}

	private static void check(boolean condition, String rule) {
		if (!condition) throw new AssertionError(rule);
		checks++;
	}
}
