package dev.agaminggod.mineagen.client.gui.ground;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.particles.ParticleOptions;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.util.RandomSource;
import net.minecraft.world.attribute.AmbientParticle;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector4f;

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
		lowGround();
		farGround();
		farBelow();
		underTheRoof();
		holes();
		shading();
		sidesBetween();
		standIns();
		mobsAndItems();
		chests();
		frames();
		secondCamera();
		botInSight();
		deepHollows();
		sky();
		nearHaze();
		smokeAndFlames();
		inTheAir();
		rain();
		underWater();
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

	/** The bot stands on a ledge over a gorge 9 deep, with a tunnel from its floor back under the ledge. */
	private static void lowGround() {
		Map<BlockPos, BlockState> dug = new HashMap<>();
		dig(dug, -26, 0, -26, 26, 10, 26);
		dig(dug, 3, -9, -26, 26, -1, 26);
		dig(dug, -20, -9, 0, 2, -8, 0);
		dig(dug, -9, -8, 8, -4, -5, 12);
		dug.put(new BlockPos(2, -8, 5), Blocks.DIAMOND_ORE.defaultBlockState());
		dug.put(new BlockPos(20, -10, 3), Blocks.DIAMOND_ORE.defaultBlockState());
		for (Vec3 eye : new Vec3[] {EYE, new Vec3(1.5, 1.62, .5)}) {
			GroundCells cells = look(dug, 15, null, eye);
			check(cells.open(20, -9, 5) && cells.open(3, -9, 5), "the gorge under the open sky shows down to its floor");
			check(!cells.open(-2, -9, 0) && !cells.open(-15, -8, 0), "the tunnel from its floor stays rock past its mouth");
			check(!cells.open(-6, -7, 10), "a sealed cave far below stays rock");
			check(!shown(dug, 2, -8, 5, eye, 15).is(Blocks.DIAMOND_ORE), "an ore in the wall under the bot, which it can't see, is drawn as rock");
			check(shown(dug, 20, -10, 3, eye, 15).is(Blocks.DIAMOND_ORE), "an ore in the floor far below shows, in plain view");
		}
		Map<BlockPos, BlockState> deep = cave();
		dig(deep, -4, -9, -4, 4, -6, 4);
		deep.put(new BlockPos(0, -10, 0), Blocks.DIAMOND_ORE.defaultBlockState());
		GroundCells above = look(deep, 0, null, EYE);
		for (BlockPos at : BlockPos.betweenClosed(-4, -9, -4, 4, -6, 4)) check(!above.open(at.getX(), at.getY(), at.getZ()), "a cave far under the room stays rock");
		check(!shown(deep, 0, -10, 0).is(Blocks.DIAMOND_ORE), "and so does the ore in its floor");
	}

	private static float furthest(GroundFar far, GroundCamera camera) {
		float most = 0;
		for (long at : far.blocks.keySet()) {
			int x = BlockPos.getX(at), z = BlockPos.getZ(at);
			most = Math.max(most, -(x * (camera.ax + camera.bx) + z * (camera.az + camera.bz)) * .70711F);
		}
		return most;
	}

	/** The land past the copied box is drawn from its surface alone, whatever lies behind it. */
	private static void farGround() {
		Map<BlockPos, BlockState> land = new HashMap<>();
		BlockState ore = Blocks.DIAMOND_ORE.defaultBlockState(), chest = Blocks.CHEST.defaultBlockState(), sand = Blocks.SUSPICIOUS_SAND.defaultBlockState();
		// A plain 30 below with a cliff whose face hides a cave mouth, an ore, a chest and buried treasure.
		java.util.function.ToIntFunction<BlockPos> height = at -> Math.floorMod(at.getX() + at.getZ(), 12) < 6 ? -30 : -36;
		GroundFar.Land plain = far(height, land);
		for (GroundCamera camera : GroundCamera.values()) {
			land.clear();
			GroundFar whole = GroundFar.of(null, BlockPos.ZERO, camera, plain, GroundFar.FURTHEST);
			check(whole != null && !whole.blocks.isEmpty(), "land far below shows, from " + camera);
			check(GroundFar.of(null, BlockPos.ZERO, camera, far(height, land, 0), GroundFar.FURTHEST).key != whole.key, "land whose light comes late is looked at again, from " + camera);
			float high = GroundFar.heightAt(plain, camera, 80), deep = GroundFar.heightAt(far(at -> -90, land), camera, 80);
			check(high <= -29 && high >= -35, "the sky begins over the land as high as it lies, from " + camera);
			check(deep == -89 && GroundFar.of(null, BlockPos.ZERO, camera, far(at -> -400, land), GroundFar.FURTHEST) == null, "also from so high that no land shows");
			check(Float.isNaN(GroundFar.heightAt(far(at -> GroundFar.NONE, land), camera, 80)), "and nowhere over the void");
			GroundFar.Land lower = far(at -> -47, land);
			check(furthest(GroundFar.of(null, BlockPos.ZERO, camera, lower, GroundFar.FURTHEST), camera) > 81, "land further down shows further away, from " + camera);
			check(furthest(GroundFar.of(null, BlockPos.ZERO, camera, lower, 80), camera) < 81, "but none past where the game's own view ends, from " + camera);
			int faces = 0;
			for (long at : whole.blocks.keySet()) {
				BlockPos pos = BlockPos.of(at);
				int a = pos.getX() * camera.ax + pos.getZ() * camera.az, b = pos.getX() * camera.bx + pos.getZ() * camera.bz;
				check(!GroundBuilder.inBox(a, b, pos.getY()), "the copied box keeps its own rules at " + pos);
				if (pos.getY() < height.applyAsInt(pos)) {
					faces++;
					land.put(pos, switch (faces % 4) {
						case 0 -> ore;
						case 1 -> chest;
						case 2 -> sand;
						default -> Blocks.AIR.defaultBlockState();
					});
				}
			}
			check(faces > 20, "the far cliffs have faces, from " + camera);
			GroundFar hiding = GroundFar.of(null, BlockPos.ZERO, camera, plain, GroundFar.FURTHEST);
			check(hiding.blocks.equals(whole.blocks), "a cave mouth, an ore, a chest and buried treasure in a far cliff are drawn as rock, from " + camera);
			for (long at : hiding.blocks.keySet()) for (Direction side : Direction.values()) {
				BlockPos pos = BlockPos.of(at).relative(side);
				check(hiding.getBlockState(pos) == whole.getBlockState(pos), "and the shading of the land gives none of it away at " + pos);
			}
			// Lava, torches and glowstone, first in every far face and then on the ground: those the bot has a free line to, and no others.
			BlockState[] lamps = {Blocks.LAVA.defaultBlockState(), Blocks.TORCH.defaultBlockState(), Blocks.GLOWSTONE.defaultBlockState()};
			for (boolean face : new boolean[] {true, false}) {
				land.clear();
				int next = 0, glowing = 0, dark = 0;
				for (long at : whole.blocks.keySet()) if (BlockPos.of(at).getY() < height.applyAsInt(BlockPos.of(at)) == face) land.put(BlockPos.of(at), lamps[next++ % lamps.length]);
				GroundFar.Land lamplit = over(plain, land);
				// A bot in the air sees much; one in the middle of a wide plateau nothing of what lies past its edge.
				for (boolean plateau : new boolean[] {false, true}) {
					if (plateau) for (BlockPos at : BlockPos.betweenClosed(-40, -1, -40, 40, -1, 40)) land.put(at.immutable(), Blocks.STONE.defaultBlockState());
					GroundFar lit = GroundFar.of(null, BlockPos.ZERO, camera, lamplit, GroundFar.FURTHEST);
					int shows = 0;
					for (var shown : lit.blocks.long2ObjectEntrySet()) {
						BlockPos pos = BlockPos.of(shown.getLongKey());
						boolean glows = shown.getValue().getLightEmission() > 0;
						if (glows) shows++;
						else if (land.containsKey(pos)) dark++;
						// Lava shows by its surface.
						boolean surface = shown.getValue().is(Blocks.LAVA) && lamplit.state(pos.getX(), pos.getY() + 1, pos.getZ()).isAir() && free(pos.above(), lamplit);
						if (glows && !surface && !free(pos, lamplit)) check(false, "a lamp behind the land shows at " + pos + " from " + camera);
						if (lit.getBrightness(net.minecraft.world.level.LightLayer.BLOCK, pos.above()) > 0 && !free(pos.above(), lamplit)) check(false, "its glow shows at " + pos.above() + " from " + camera);
						if (plateau) check(!glows && lit.getBrightness(net.minecraft.world.level.LightLayer.BLOCK, pos.above()) == 0, "nothing past the plateau's edge glows, at " + pos + " from " + camera);
					}
					if (!plateau) glowing = shows;
				}
				check(dark > 20, "lamps out of sight are rock, from " + camera);
				check(face || glowing > 20, "and those on open ground in plain view are there, " + glowing + " from " + camera);
			}
			// Behind the faces nothing is even asked for.
			land.clear();
			for (BlockPos at : BlockPos.betweenClosed(-60, -44, -60, 60, -37, 60)) land.put(at.immutable(), Blocks.LAVA.defaultBlockState());
			check(GroundFar.of(null, BlockPos.ZERO, camera, plain, GroundFar.FURTHEST).key == whole.key, "a lava cave under the plain changes nothing, from " + camera);
		}
		land.clear();
		check(GroundFar.of(null, BlockPos.ZERO, GroundCamera.values()[0], far(at -> -1, land), GroundFar.FURTHEST) == null, "flat land needs nothing past the box");
	}

	/** From above the land's end the sky goes from the haze to its own colour, without a gap or a jump. */
	private static void sky() {
		Vector4f haze = new Vector4f(.75F, .85F, 1, 1), blue = new Vector4f(.47F, .65F, 1, 1);
		check(RealGroundSky.strips(haze, blue, 400, 300, 400).isEmpty(), "land up to the picture's edge leaves no sky");
		check(RealGroundSky.strips(haze, haze, 100, 300, 400).isEmpty(), "a sky in the haze's own colour needs nothing");
		for (float low : new float[] {-500, -120.4F, 0, 250.7F, 399.4F}) {
			int next = Math.max(0, Math.round(low));
			float last = haze.x;
			for (RealGroundSky.Strip strip : RealGroundSky.strips(haze, blue, low, 300, 400)) {
				check(strip.y() == next && strip.height() > 0, "the strips of the sky lie one on the other from " + low);
				check(strip.colour().x < last && (strip.y() == 0 || last - strip.colour().x < .005F), "each a little bluer than the one below");
				next += strip.height();
				last = strip.colour().x;
			}
			check(next == 400, "up to the top");
			if (low <= 100) check(last == blue.x, "where the sky has its own colour");
		}
	}

	/** The same land with these blocks in it, also above its surface. */
	private static GroundFar.Land over(GroundFar.Land plain, Map<BlockPos, BlockState> blocks) {
		return new GroundFar.Land() {
			@Override
			public int ground(int dx, int dz) {
				return plain.ground(dx, dz);
			}

			@Override
			public int top(int dx, int dz) {
				return plain.top(dx, dz);
			}

			@Override
			public int light(int dx, int dy, int dz) {
				return plain.light(dx, dy, dz);
			}

			@Override
			public int lamp(int dx, int dy, int dz) {
				return plain.lamp(dx, dy, dz);
			}

			@Override
			public BlockState state(int dx, int dy, int dz) {
				BlockState state = blocks.get(new BlockPos(dx, dy, dz));
				return state == null ? plain.state(dx, dy, dz) : state;
			}
		};
	}

	/** Step by step from the bot's eyes; a line that only grazes a block's edge counts as free. */
	private static boolean free(BlockPos at, GroundFar.Land land) {
		double x = at.getX(), y = at.getY() + .5 - 1.62, z = at.getZ(), far = Math.sqrt(x * x + y * y + z * z);
		for (double t = 0; t < 1; t += .1 / far) {
			double px = .5 + x * t, py = 1.62 + y * t, pz = .5 + z * t;
			BlockPos cell = BlockPos.containing(px, py, pz);
			if (cell.equals(at)) return true;
			double edge = Math.min(Math.min(Math.min(px - cell.getX(), cell.getX() + 1 - px), Math.min(py - cell.getY(), cell.getY() + 1 - py)), Math.min(pz - cell.getZ(), cell.getZ() + 1 - pz));
			if (edge > .02 && land.state(cell.getX(), cell.getY(), cell.getZ()).isSolidRender()) return false;
		}
		return true;
	}

	private static void nearHaze() {
		check(GroundLight.wet(0, 15, true) == 0 && GroundLight.hazeStart(0, 0, false) == 0 && GroundLight.hazeEnd(1024, 0, false) == 1024, "dry weather keeps its haze");
		check(GroundLight.wet(1, 15, true) == 1 && GroundLight.hazeStart(0, 1, false) == -160 && GroundLight.hazeEnd(1024, 1, false) == 768, "rain lays a grey haze on what is near");
		check(GroundLight.wet(1, 8, true) == 0 && GroundLight.wet(1, 15, false) == .5F, "none under a roof, half in a desert");
		check(GroundLight.hazeEnd(96, 1, false) == 96 && GroundLight.hazeEnd(200, 1, false) == 96, "and never closer than the game's");
		check(GroundLight.hazeStart(0, 0, true) == 0 && GroundLight.hazeStart(200, 0, true) == 10 && GroundLight.hazeEnd(1024, 0, true) == 96, "the dragon's fight draws it in to 96 blocks");
	}

	/** Who stands on the land far below shows by the same clear line as a mob beside the bot. */
	private static void farBelow() {
		Map<BlockPos, BlockState> none = new HashMap<>();
		for (GroundCamera camera : GroundCamera.values()) {
			BlockPos crystal = new BlockPos(camera.x(-38, -36), -29, camera.z(-38, -36)), half = new BlockPos(crystal.getX() / 2, 0, crystal.getZ() / 2), rim = new BlockPos(camera.x(-1, -1), -29, camera.z(-1, -1));
			// The bot stands on a pillar one block wide, 30 above a plain.
			java.util.function.ToIntFunction<BlockPos> height = at -> at.getX() == 0 && at.getZ() == 0 ? -1 : -30;
			GroundFar.Land plain = far(height, none);
			GroundFar drawn = GroundFar.of(null, BlockPos.ZERO, camera, plain, GroundFar.FURTHEST);
			check(drawn.holds(crystal.getX() + .5, -29, crystal.getZ() + .5), "a crystal far below stands on land that is drawn, from " + camera);
			check(!drawn.holds(crystal.getX() + .5, -33, crystal.getZ() + .5), "one in a cave under it does not");
			check(!drawn.holds(camera.x(2, 2), 0, camera.z(2, 2)), "nor does what stands beside the bot, which the copied box answers for");
			check(!drawn.holds(camera.x(-58, 0), -29, camera.z(-58, 0)), "nor what lies past the picture's side");
			check(GroundSight.sees(GroundFar.sightline(plain), EYE, box(crystal.getX() + .5, -29, crystal.getZ() + .5, 2)), "it shows");
			check(!GroundSight.sees(GroundFar.sightline(plain), EYE, box(rim.getX() + .5, -29, rim.getZ() + .5, 2)), "a mob at the pillar's foot does not");
			GroundFar.Land wall = far(at -> Math.abs(at.getX() - half.getX()) <= 2 && Math.abs(at.getZ() - half.getZ()) <= 2 ? 0 : height.applyAsInt(at), none);
			check(!GroundSight.sees(GroundFar.sightline(wall), EYE, box(crystal.getX() + .5, -29, crystal.getZ() + .5, 2)), "nor does one behind the next pillar");
			GroundFar.Land unknown = far(at -> Math.abs(at.getX() - half.getX()) <= 2 && Math.abs(at.getZ() - half.getZ()) <= 2 ? Integer.MIN_VALUE : height.applyAsInt(at), none);
			check(!GroundSight.sees(GroundFar.sightline(unknown), EYE, box(crystal.getX() + .5, -29, crystal.getZ() + .5, 2)), "nor across land the client does not have");
			// The dragon by its wing alone, 40 blocks off and 15 above the bot, its middle behind the tall pillar next to it.
			BlockPos away = new BlockPos(camera.x(-28, -28), 0, camera.z(-28, -28)), aside = new BlockPos(camera.x(-36, -20), 0, camera.z(-36, -20)), before = new BlockPos(away.getX() * 3 / 4, 0, away.getZ() * 3 / 4);
			GroundFar.Land tall = far(at -> Math.abs(at.getX() - before.getX()) <= 1 && Math.abs(at.getZ() - before.getZ()) <= 1 ? 40 : height.applyAsInt(at), none);
			AABB middle = box(away.getX() + .5, 15, away.getZ() + .5, 3), wing = box(aside.getX() + .5, 15, aside.getZ() + .5, 2);
			check(!GroundSight.sees(GroundFar.sightline(tall), EYE, List.of(middle)), "the dragon high up behind a pillar does not show");
			check(GroundSight.sees(GroundFar.sightline(tall), EYE, List.of(middle, wing)), "it does once a wing comes out beside it, from " + camera);
		}
	}

	/** The Nether: a ledge over a sea of lava, with a roof 40 blocks up over it all. */
	private static void underTheRoof() {
		for (GroundCamera camera : GroundCamera.values()) {
			java.util.function.Function<BlockPos, BlockState> sea = at -> {
				int row = at.getX() * camera.ax + at.getZ() * camera.az + at.getX() * camera.bx + at.getZ() * camera.bz, side = at.getX() * camera.ax + at.getZ() * camera.az - at.getX() * camera.bx - at.getZ() * camera.bz;
				// The bot's ledge, the shore under it, and a pillar in the sea with an ore on the far side.
				if (at.getY() < 0 && row >= -1 || at.getY() > 40) return Blocks.NETHERRACK.defaultBlockState();
				if (row >= -60 && row <= -56 && Math.abs(side) <= 4 && at.getY() < 5) return row == -60 ? Blocks.NETHER_GOLD_ORE.defaultBlockState() : Blocks.BLACKSTONE.defaultBlockState();
				return at.getY() < -30 ? Blocks.LAVA.defaultBlockState() : Blocks.AIR.defaultBlockState();
			};
			GroundFar drawn = GroundFar.under(null, BlockPos.ZERO, camera, roofed(sea), 96);
			check(drawn != null && drawn.key == GroundFar.under(null, BlockPos.ZERO, camera, roofed(sea), 96).key, "the land below a ledge shows, and looks the same the next time, from " + camera);
			int lava = 0, dark = 0;
			for (var block : drawn.blocks.long2ObjectEntrySet()) {
				BlockPos at = BlockPos.of(block.getLongKey());
				BlockState real = sea.apply(at);
				if (block.getValue().is(Blocks.LAVA)) lava++;
				if (block.getValue() == RealGroundBlocks.MOUTH) dark++;
				check(block.getValue() == real || block.getValue() == RealGroundBlocks.MOUTH, "every block is the world's own, or darkness: " + block.getValue());
				check(!real.is(Blocks.LAVA) || at.getY() == -31, "only the sea's surface");
				check(!block.getValue().is(Blocks.NETHER_GOLD_ORE), "the ore behind the pillar does not show, from " + camera);
			}
			check(lava > 400, "the sea of lava shows: " + lava + ", from " + camera);
			check(dark > 0 && dark < lava, "what the pillar hides from the bot is dark: " + dark + ", from " + camera);
			check(drawn.state(0, 9, 0).isAir() && drawn.state(camera.x(3, 3), 41, camera.z(3, 3)).isAir(), "the roof is not in the picture");
			check(drawn.getBrightness(net.minecraft.world.level.LightLayer.BLOCK, new BlockPos(camera.x(-37, -37), -30, camera.z(-37, -37))) == 7, "the lava's own glow lies on it");
			check(drawn.holds(camera.x(-31, -43) + .5, -30, camera.z(-31, -43) + .5), "a strider on the sea stands on land that is drawn");
			// Walls all round the bot's room: whatever caves there are beyond, nothing of them shows.
			java.util.function.Function<BlockPos, BlockState> shut = at -> Math.max(Math.abs(at.getX()), Math.abs(at.getZ())) <= 4 && (at.getY() < 0 || at.getY() > 3) || Math.max(Math.abs(at.getX()), Math.abs(at.getZ())) == 4 ? Blocks.NETHERRACK.defaultBlockState() : sea.apply(at);
			check(GroundFar.under(null, BlockPos.ZERO, camera, roofed(shut), 96) == null, "from a closed room nothing beyond shows, from " + camera);
		}
	}

	private static GroundFar.Land roofed(java.util.function.Function<BlockPos, BlockState> blocks) {
		return new GroundFar.Land() {
			@Override
			public int ground(int dx, int dz) {
				return 60;
			}

			@Override
			public int top(int dx, int dz) {
				return 60;
			}

			@Override
			public int light(int dx, int dy, int dz) {
				return 7;
			}

			@Override
			public int lamp(int dx, int dy, int dz) {
				return 7;
			}

			@Override
			public BlockState state(int dx, int dy, int dz) {
				return blocks.apply(new BlockPos(dx, dy, dz));
			}
		};
	}

	private static GroundFar.Land far(java.util.function.ToIntFunction<BlockPos> height, Map<BlockPos, BlockState> land) {
		return far(height, land, 15);
	}

	private static GroundFar.Land far(java.util.function.ToIntFunction<BlockPos> height, Map<BlockPos, BlockState> land, int light) {
		return new GroundFar.Land() {
			@Override
			public int ground(int dx, int dz) {
				return height.applyAsInt(new BlockPos(dx, 0, dz));
			}

			@Override
			public int top(int dx, int dz) {
				return ground(dx, dz);
			}

			@Override
			public int light(int dx, int dy, int dz) {
				return light;
			}

			@Override
			public int lamp(int dx, int dy, int dz) {
				return 7;
			}

			@Override
			public BlockState state(int dx, int dy, int dz) {
				return dy > ground(dx, dz) ? Blocks.AIR.defaultBlockState() : land.getOrDefault(new BlockPos(dx, dy, dz), Blocks.STONE.defaultBlockState());
			}
		};
	}

	/** A mouth the bot has not looked into is one flat dark, whatever is inside; a hollow that opens onto nothing known is rock. */
	private static void holes() {
		Map<BlockPos, BlockState> dug = new HashMap<>();
		dig(dug, -3, 0, -3, 3, 3, 3);
		// A passage that turns out of sight, and a sealed one beside it.
		dig(dug, 4, 0, 3, 12, 1, 3);
		dig(dug, 12, 0, -8, 12, 1, 3);
		dig(dug, -12, 0, 0, -6, 1, 0);
		Vec3 corner = new Vec3(-2.5, 1.62, -2.5);
		GroundBuilder bare = seen(dug, corner), full;
		int mouths = 0;
		for (BlockPos at : BlockPos.betweenClosed(-14, -2, -10, 14, 4, 6)) {
			boolean hole = bare.hole(at.getX(), at.getY(), at.getZ());
			if (hole) mouths++;
			check(!hole || at.getX() > 3, "only the passage from the room is a dark hole, not " + at);
		}
		check(mouths > 0, "the passage out of sight is a dark hole");
		dug.put(new BlockPos(12, 0, -8), Blocks.CHEST.defaultBlockState());
		dug.put(new BlockPos(12, 0, -7), Blocks.LAVA.defaultBlockState());
		dug.put(new BlockPos(13, 1, -6), Blocks.DIAMOND_ORE.defaultBlockState());
		full = seen(dug, corner);
		for (BlockPos at : BlockPos.betweenClosed(-14, -2, -10, 14, 4, 6)) {
			check(bare.hole(at.getX(), at.getY(), at.getZ()) == full.hole(at.getX(), at.getY(), at.getZ()), "what lies in the passage does not change its mouth at " + at);
		}
	}

	private static GroundBuilder seen(Map<BlockPos, BlockState> dug, Vec3 eye) {
		GroundBuilder builder = new GroundBuilder();
		builder.findWhatIsSeen(new GroundCells(at -> dug.getOrDefault(at, Blocks.STONE.defaultBlockState()), 0), null, eye);
		return builder;
	}

	/** The game's shading and water code asks about hidden blocks too; what it is told must not depend on a hidden hollow. */
	private static void shading() {
		Map<BlockPos, BlockState> dug = cave(), whole = cave();
		for (BlockPos at : BlockPos.betweenClosed(-9, 0, -2, -6, 2, 2)) whole.remove(at);
		dug.put(new BlockPos(-7, 0, 0), Blocks.WATER.defaultBlockState());
		dug.put(new BlockPos(-8, 0, 0), Blocks.LAVA.defaultBlockState());
		dug.put(new BlockPos(-10, 1, 0), Blocks.IRON_ORE.defaultBlockState());
		GroundView hollow = view(dug), solid = view(whole);
		for (BlockPos at : BlockPos.betweenClosed(-11, -1, -3, -4, 3, 3)) {
			check(hollow.getBlockState(at) == solid.getBlockState(at) && hollow.getFluidState(at).isEmpty(), "shading sees rock at a hidden hollow, " + at);
			check(hollow.getBrightness(net.minecraft.world.level.LightLayer.SKY, at) == 0 && hollow.getBrightness(net.minecraft.world.level.LightLayer.BLOCK, at) == 0, "and no light in it");
		}
		check(hollow.getBlockState(new BlockPos(1, 1, 1)).isAir() && hollow.getBrightness(net.minecraft.world.level.LightLayer.SKY, new BlockPos(1, 1, 1)) == 4, "the open room keeps its air and its light");
	}

	private static GroundView view(Map<BlockPos, BlockState> dug) {
		GroundCells cells = new GroundCells(at -> dug.getOrDefault(at, Blocks.STONE.defaultBlockState()), 4);
		GroundBuilder builder = new GroundBuilder();
		builder.findWhatIsSeen(cells, null, EYE);
		return GroundView.of(builder, cells);
	}

	/** Which sides between two blocks of one kind are left out of the picture. */
	private static void sidesBetween() {
		BlockState slab = Blocks.OAK_SLAB.defaultBlockState(), high = slab.setValue(BlockStateProperties.SLAB_TYPE, net.minecraft.world.level.block.state.properties.SlabType.TOP);
		BlockState leaves = Blocks.OAK_LEAVES.defaultBlockState(), pane = Blocks.GLASS_PANE.defaultBlockState();
		check(GroundBuilder.joined(slab, slab) && !GroundBuilder.joined(slab, high), "a low slab beside a high one keeps its side");
		check(!GroundBuilder.joined(slab, Blocks.BIRCH_SLAB.defaultBlockState()), "so do slabs of two woods");
		check(GroundBuilder.joined(pane, pane.setValue(BlockStateProperties.EAST, true)), "panes stay without inner sides");
		check(!GroundBuilder.joined(leaves, leaves) && !GroundBuilder.joined(leaves, leaves.setValue(BlockStateProperties.DISTANCE, 3)), "leaves show through each other, as in the game");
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
		GroundCells.Sightline room = look(dug, 0, null, EYE)::passable;
		AABB hidden = box(-7.5, 0, .5, 1.95), corner = box(8.5, 0, 6.5, 1.95), wing = box(7.5, 0, .5, 1);
		check(GroundSight.sees(room, EYE, List.of(hidden, corner, wing)), "the dragon shows when one part of it is in plain view");
		check(!GroundSight.sees(room, EYE, List.of(hidden, corner)) && !GroundSight.sees(room, EYE, List.of()), "and not when no part is");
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
			check(RealGroundLife.shows(camera, -8, 24, null) && RealGroundLife.shows(camera, 20, 20, null), "a crystal on the next pillar shows, as its fire does");
			check(!RealGroundLife.shows(camera, 25, 0, null) && !RealGroundLife.shows(camera, 0, -25, null), "a mob past the last drawn block does not");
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
			check(brightest(blocks(loud, sky, camera)) == 0, "the lava and torches out of sight light nothing, from " + camera);
			check(brightest(blocks(open, sky, camera)) == 15, "while the lava in the bot's own room glows, from " + camera);
		}
	}

	private static int brightest(RealGroundBlocks shown) {
		int brightest = 0;
		for (BlockPos at : BlockPos.betweenClosed(-12, -4, -12, 12, 8, 12)) brightest = Math.max(brightest, shown.block(at.getX(), at.getY(), at.getZ()));
		return brightest;
	}

	/** Nothing but water stands between the viewer and the bot, and what is taken away for that shows nothing the bot has not seen. */
	private static void botInSight() {
		BlockState leaf = Blocks.OAK_LEAVES.defaultBlockState(), log = Blocks.OAK_LOG.defaultBlockState(), air = Blocks.AIR.defaultBlockState();
		for (GroundCamera camera : GroundCamera.values()) {
			// A narrow shaft in rock, a wood so thick that only the bot's own place is free, tree trunks all round it, and water over its head.
			Map<BlockPos, BlockState> shaft = new HashMap<>(), wood = new HashMap<>(), trunks = new HashMap<>(), lake = new HashMap<>();
			dig(shaft, 0, 0, 0, 0, 1, 0);
			for (BlockPos at : BlockPos.betweenClosed(-26, 0, -26, 26, 10, 26)) {
				boolean own = at.getX() == 0 && at.getZ() == 0 && at.getY() < 2;
				wood.put(at.immutable(), own ? air : leaf);
				trunks.put(at.immutable(), own ? air : Math.floorMod(at.getX() + 2 * at.getZ(), 3) == 1 ? log : air);
				lake.put(at.immutable(), at.getY() < 5 ? Blocks.WATER.defaultBlockState() : air);
			}
			for (Map<BlockPos, BlockState> world : List.of(shaft, wood, trunks)) for (int sky : new int[] {0, 12}) {
				RealGroundBlocks shown = blocks(world, sky, camera);
				for (float a = .1F; a < 1; a += .2F) for (float b = .1F; b < 1; b += .2F) for (float y = .1F; y < 2; y += .2F) for (float t = 0; t < 12; t += .05F) {
					int inA = (int) Math.floor(a + t), inB = (int) Math.floor(b + t), inY = (int) Math.floor(y + t * GroundBuilder.CLIMB);
					if (inY > GroundBuilder.TOP) break;
					if (!shown.state(camera.x(inA, inB), inY, camera.z(inA, inB)).isAir()) check(false, "the bot's head and body are in plain sight, but not past " + inA + " " + inB + " " + inY + " from " + camera);
				}
				check(true, "the bot's head and body are in plain sight, from " + camera);
			}
			check(blocks(lake, 12, camera).state(camera.x(1, 1), 0, camera.z(1, 1)).is(Blocks.WATER), "water it stands in stays, from " + camera);
			RealGroundBlocks woods = blocks(wood, 12, camera);
			check(woods.state(camera.x(-1, -1), 1, camera.z(-1, -1)).is(Blocks.OAK_LEAVES) && woods.state(camera.x(0, -1), 2, camera.z(0, -1)).is(Blocks.OAK_LEAVES), "and what stands behind it does too, from " + camera);

			// Right behind the rock that goes lie a chest, lava, a lamp, an ore and a hollow.
			Map<BlockPos, BlockState> loud = new HashMap<>(shaft);
			BlockState[] secrets = {Blocks.CHEST.defaultBlockState(), Blocks.LAVA.defaultBlockState(), Blocks.GLOWSTONE.defaultBlockState(), Blocks.DIAMOND_ORE.defaultBlockState(), air};
			int hidden = 0;
			for (int a = -1; a <= 5; a++) for (int b = -1; b <= 5; b++) for (int y = -1; y <= 6; y++) {
				// What touches the bot's own place it does see.
				if (Math.abs(a) + Math.abs(b) + Math.max(0, Math.max(-y, y - 1)) > 1) loud.put(new BlockPos(camera.x(a, b), y, camera.z(a, b)), secrets[hidden++ % secrets.length]);
			}
			for (int sky : new int[] {0, 12}) check(same(blocks(shaft, sky, camera), blocks(loud, sky, camera)), "taking away what hides the bot shows nothing it has not seen, from " + camera);
		}
		for (int a = -3; a <= 9; a++) for (int b = -3; b <= 9; b++) for (int y = -3; y <= 8; y++)
			if (a + b < 0 || Math.abs(a - b) > 1 || y < 0) check(!GroundBuilder.hidesBot(a, b, y), "what is beside, behind or under the bot does not hide it: " + a + " " + b + " " + y);
	}

	/** A hollow under a roof that goes deeper than the picture ends in the dark, whatever lies down there. */
	private static void deepHollows() {
		int low = GroundBuilder.BOTTOM;
		for (GroundCamera camera : GroundCamera.values()) {
			int x = camera.x(-12, -12), z = camera.z(-12, -12);
			Map<BlockPos, BlockState> hall = new HashMap<>();
			dig(hall, Math.min(x, 0) - 1, 0, Math.min(z, 0) - 1, Math.max(x, 0) + 1, 3, Math.max(z, 0) + 1);
			Map<BlockPos, BlockState> pit = new HashMap<>(hall), lake = new HashMap<>(hall);
			int nearX = camera.x(-1, -1), nearZ = camera.z(-1, -1);
			// Wide enough to look down into from the edge.
			dig(pit, Math.min(x, nearX), low, Math.min(z, nearZ), Math.max(x, nearX), 0, Math.max(z, nearZ));
			lake.putAll(pit);
			for (BlockPos at : BlockPos.betweenClosed(x - 1, low, z - 1, x + 1, low, z + 1)) lake.put(at.immutable(), Blocks.WATER.defaultBlockState());
			RealGroundBlocks dark = blocks(pit, 12, camera), shut = blocks(hall, 12, camera);
			check(dark.cells.open(x, low, z) && !dark.state(x, low - 1, z).isAir() && dark.state(x, low - 1, z).isSolidRender(), "a hollow deeper than the picture ends in the dark, from " + camera);
			check(dark.state(x, low - 2, z).isAir() && dark.sections().size() >= shut.sections().size(), "with nothing under it");
			check(shut.state(x, low - 1, z).isAir() && dark.state(0, low - 1, 0).isAir(), "solid ground gets no dark floor");
			check(blocks(pit, 0, camera).state(x, low - 1, z).isAir(), "nor does a cave, whose picture is dark behind");
			check(blocks(lake, 12, camera).state(x, low - 1, z).isAir(), "nor water, whose floor the far land gives");
			// One that runs on past the picture's side: a hall down to the last block kept there.
			int side = GroundBuilder.SPAN, endX = camera.x(-side, -4), endZ = camera.z(-side, -4), pastX = camera.x(-side - 1, -4), pastZ = camera.z(-side - 1, -4);
			Map<BlockPos, BlockState> run = new HashMap<>(hall);
			dig(run, Math.min(pastX, nearX), low, Math.min(pastZ, nearZ), Math.max(pastX, nearX), 0, Math.max(pastZ, nearZ));
			RealGroundBlocks closed = blocks(run, 12, camera);
			check(closed.cells.open(endX, low + 2, endZ) && closed.state(pastX, low + 2, pastZ).isSolidRender(), "one that runs on past its side ends in the dark there, from " + camera);
			check(shut.state(pastX, low + 2, pastZ).isAir(), "and solid ground gets no dark wall");
			GroundFar open = GroundFar.of(null, BlockPos.ZERO, camera, far(at -> -30, Map.of()), GroundFar.FURTHEST);
			check(blocks(run, 12, camera, open).state(pastX, low + 2, pastZ).isAir(), "nor does a hollow that opens onto the land below");
			GroundFar corner = GroundFar.of(null, BlockPos.ZERO, camera, far(at -> low + 1, Map.of()), GroundFar.FURTHEST);
			check(corner != null && !corner.state(camera.x(-side - 3, 1 - side / 4), low + 1, camera.z(-side - 3, 1 - side / 4)).isAir(), "the land past the box's corners is drawn, from " + camera);
		}
	}

	/** Smoke, flames and sparks rise only where the window shows what burns, and never leave the air the bot has seen. */
	private static void smokeAndFlames() {
		BlockState furnace = Blocks.FURNACE.defaultBlockState().setValue(BlockStateProperties.LIT, true);
		BlockState[] burning = {Blocks.TORCH.defaultBlockState(), Blocks.SOUL_TORCH.defaultBlockState(), Blocks.WALL_TORCH.defaultBlockState(), Blocks.FIRE.defaultBlockState(), Blocks.LAVA.defaultBlockState(),
				Blocks.CAMPFIRE.defaultBlockState(), Blocks.CAMPFIRE.defaultBlockState().setValue(BlockStateProperties.SIGNAL_FIRE, true), Blocks.SMOKER.defaultBlockState().setValue(BlockStateProperties.LIT, true)};
		for (int sky : new int[] {0, 12}) for (GroundCamera camera : GroundCamera.values()) {
			for (BlockState state : burning) {
				Map<BlockPos, BlockState> dug = cave();
				for (BlockPos hidden : new BlockPos[] {new BlockPos(-7, 0, 0), new BlockPos(8, 0, 9), new BlockPos(0, -4, 0), new BlockPos(1, 1, -4)}) dug.put(hidden, state);
				check(blocks(dug, sky, camera).smoke.isEmpty(), state + " in a sealed cave, round a corner, buried or behind a wall gives no smoke, from " + camera);
				// Behind the bot: what stands before it is cut away, and its smoke with it.
				BlockPos at = new BlockPos(camera.x(-1, -1), 0, camera.z(-1, -1));
				dug.put(at, state);
				RealGroundBlocks here = blocks(dug, sky, camera);
				check(!here.smoke.isEmpty() && here.smoke.stream().allMatch(source -> Math.abs(source.x() - at.getX() - .5) <= .5 && Math.abs(source.z() - at.getZ() - .5) <= .5), state + " in the bot's room does, and only there, from " + camera + ": " + here.smoke);
				int most = 0;
				for (double time = 24_000; time < 26_000; time += 3.3) {
					var puffs = RealGroundSmoke.puffs(here.smoke, here.cells, time);
					most = Math.max(most, puffs.size());
					for (RealGroundSmoke.Puff puff : puffs) {
						check(here.cells.open((int) Math.floor(puff.x()), (int) Math.floor(puff.y()), (int) Math.floor(puff.z())), "it stays in the air the bot has seen");
						check(puff.size() >= 0 && puff.size() <= puff.kind().largest && puff.alpha() <= 1 && puff.shade() <= 1, "and no larger than the game's: " + puff);
						check(puff.picture() >= 0 && puff.picture() < 12 && (puff.picture() < 8 || puff.kind().seeThrough()), "with a picture the game has: " + puff);
					}
				}
				check(most > 0, state + " really smokes");
				check(RealGroundSmoke.puffs(here.smoke, here.cells, 24_001.5).equals(RealGroundSmoke.puffs(here.smoke, here.cells, 24_001.5)), "the same moment looks the same");
			}
			// Under the open sky, but with a roof over the campfire.
			if (sky >= 12) {
				Map<BlockPos, BlockState> roofed = cave();
				BlockPos fire = new BlockPos(camera.x(-1, -1), 0, camera.z(-1, -1));
				roofed.put(fire, Blocks.CAMPFIRE.defaultBlockState().setValue(BlockStateProperties.SIGNAL_FIRE, true));
				dig(roofed, fire.getX(), 4, fire.getZ(), fire.getX(), GroundCells.HIGH, fire.getZ());
				RealGroundBlocks under = blocks(roofed, sky, camera);
				check(under.cells.open(fire.getX(), 5, fire.getZ()) && RealGroundSmoke.puffs(under.smoke, under.cells, 24_000).stream().allMatch(puff -> puff.y() < 3), "a campfire's smoke stops at the roof, from " + camera);
				roofed.put(fire.above(3), Blocks.AIR.defaultBlockState());
				under = blocks(roofed, sky, camera);
				check(RealGroundSmoke.puffs(under.smoke, under.cells, 24_000).stream().anyMatch(puff -> puff.y() > 4), "and goes on through a hole in it");
			}
			// In the room's south wall, its mouth to the room and then away from it.
			Map<BlockPos, BlockState> dug = cave();
			int side = camera.a(0, 1) + camera.b(0, 1) > 0 ? -3 : 3;
			Direction in = side < 0 ? Direction.SOUTH : Direction.NORTH;
			dug.put(new BlockPos(0, 0, side), furnace.setValue(BlockStateProperties.HORIZONTAL_FACING, in));
			check(blocks(dug, sky, camera).smoke.size() == 2, "a lit furnace smokes and burns at its mouth, from " + camera);
			dug.put(new BlockPos(0, 0, side), furnace.setValue(BlockStateProperties.HORIZONTAL_FACING, in.getOpposite()));
			check(blocks(dug, sky, camera).smoke.isEmpty(), "but not where its mouth is out of sight");
			dug.put(new BlockPos(0, 0, side), furnace.setValue(BlockStateProperties.LIT, false).setValue(BlockStateProperties.HORIZONTAL_FACING, in));
			check(blocks(dug, sky, camera).smoke.isEmpty(), "nor while it is out");
			// Free in the room, with air on every side: its back to the bot, then its mouth.
			Map<BlockPos, BlockState> free = cave();
			BlockPos stands = new BlockPos(0, 0, side < 0 ? -1 : 1);
			free.put(stands, furnace.setValue(BlockStateProperties.HORIZONTAL_FACING, in.getOpposite()));
			RealGroundBlocks turned = blocks(free, sky, camera);
			check(turned.cells.open(0, 0, stands.getZ() * 2) && turned.smoke.isEmpty(), "a furnace that turns its back to the bot does not tell that it burns, from " + camera);
			free.put(stands, furnace.setValue(BlockStateProperties.HORIZONTAL_FACING, in));
			check(blocks(free, sky, camera).smoke.size() == 2, "it does once it faces the bot, from " + camera);
			// A burning floor: never more than the most, and the nearest first.
			for (int x = -2; x <= 2; x++) for (int z = -2; z <= 2; z++) for (int y = 0; y < 2; y++) dug.put(new BlockPos(x, y, z), Blocks.FIRE.defaultBlockState());
			RealGroundBlocks blaze = blocks(dug, sky, camera);
			check(RealGroundSmoke.puffs(blaze.smoke, blaze.cells, 24_000).size() <= RealGroundSmoke.MOST, "a blaze has an end");
		}
	}

	/** Ash, spores, specks in water and splashes: as many as the game's own numbers give, and only where the bot has seen. */
	private static void inTheAir() {
		Map<BlockPos, BlockState> dug = cave();
		GroundCells cells = look(dug, 0, null, EYE);
		BlockPos eyes = BlockPos.containing(EYE);
		record Biome(ParticleOptions speck, float chance, RealGroundSmoke.Kind kind, int least, int most) {
		}
		for (Biome biome : new Biome[] {new Biome(ParticleTypes.WHITE_ASH, .118093334F, RealGroundSmoke.Kind.WHITE_ASH, 4_500, 8_500), new Biome(ParticleTypes.ASH, .00625F, RealGroundSmoke.Kind.ASH, 200, 500),
				new Biome(ParticleTypes.CRIMSON_SPORE, .025F, RealGroundSmoke.Kind.CRIMSON_SPORE, 600, 1_400), new Biome(ParticleTypes.WARPED_SPORE, .01428F, RealGroundSmoke.Kind.WARPED_SPORE, 330, 850), new Biome(null, .1F, RealGroundSmoke.Kind.UNDERWATER, 2_800, 5_200)}) {
			RealGroundAir air = new RealGroundAir(RandomSource.create(7));
			RealGroundAir.Place place = place(biome.speck == null ? List.of() : List.of(new AmbientParticle(biome.speck, biome.chance)), biome.speck == null, Double.NaN, false);
			for (int tick = 0; tick < RealGroundAir.FULL; tick++) air.tick(place, eyes, 10, 99, 1F);
			int full = air.count();
			check(full >= biome.least && full <= biome.most, "the air holds as much as the game's: " + biome + ", " + full);
			for (int tick = 0; tick < RealGroundAir.FULL; tick++) air.tick(place, eyes, 10, 99, 1F);
			check(Math.abs(air.count() - full) < full / 3F, "and stays so: " + biome + ", " + full + " then " + air.count());
			int seen = 0;
			for (int tick = 0; tick < 100; tick++) {
				air.tick(place, eyes, 10, 99, 1F);
				for (RealGroundSmoke.Puff puff : air.puffs(cells, .5F)) {
					seen++;
					check(puff.kind() == biome.kind, "nothing but what this biome has");
					fits(puff, cells);
				}
			}
			check(seen > 0 && seen < 100 * full / 20, "a few of them drift in the bot's room, none of those in the rock round it show: " + biome + ", " + seen);
			for (int tick = 0; tick < 2 * RealGroundAir.FULL; tick++) air.tick(place(List.of(), false, Double.NaN, false), eyes, 10, 0, 1F);
			check(air.count() == 0, "all gone once the bot has left the biome: " + biome);
			for (int tick = 0; tick < RealGroundAir.FULL; tick++) air.tick(place, eyes, 10, 99, 0F);
			check(air.count() == 0, "none for a player who turned particles down to the fewest");
		}
		for (boolean hot : new boolean[] {false, true}) {
			RealGroundAir air = new RealGroundAir(RandomSource.create(7));
			int seen = 0;
			for (int tick = 0; tick < 200; tick++) {
				air.tick(place(List.of(), false, 0, hot), eyes, 10, 99, 1F);
				for (RealGroundSmoke.Puff puff : air.puffs(cells, .5F)) {
					seen++;
					check(puff.kind() == (hot ? RealGroundSmoke.Kind.SMOKE : RealGroundSmoke.Kind.SPLASH), "rain splashes, and smokes on what is hot");
					check(puff.y() >= 0, "never through the floor");
					fits(puff, cells);
				}
			}
			check(seen > 0, "where rain comes down it shows, hot " + hot);
			for (int tick = 0; tick < 50; tick++) air.tick(place(List.of(), false, 40, hot), eyes, 10, 99, 1F);
			check(air.count() == 0, "not where it lands far above or below the bot");
		}
	}

	private static void rain() {
		GroundCells room = look(cave(), 0, null, EYE);
		check(RealGroundRain.top(room, 1, 1, 0, 20) == 3, "rain in the bot's room ends at its roof");
		check(RealGroundRain.top(room, -7, 0, 0, 20) == 0 && RealGroundRain.top(room, 8, 6, 0, 20) == 0, "none shows in a cave the bot has not seen");
		Map<BlockPos, BlockState> plain = new HashMap<>();
		dig(plain, -26, 0, -26, 26, 10, 26);
		check(RealGroundRain.top(look(plain, 15, null, EYE), 4, 4, 0, 20) == 20, "under the sky it fills the window to its edge");
	}

	private static void fits(RealGroundSmoke.Puff puff, GroundCells cells) {
		check(cells.open((int) Math.floor(puff.x()), (int) Math.floor(puff.y()), (int) Math.floor(puff.z())), "only in the air the bot has seen: " + puff);
		check(puff.size() >= 0 && puff.size() <= puff.kind().largest && puff.shade() >= 0 && puff.shade() <= 1 && puff.alpha() == 1, "no larger than the game's: " + puff);
		check(puff.picture() >= 0 && puff.picture() < (puff.kind() == RealGroundSmoke.Kind.SPLASH ? 4 : puff.kind() == RealGroundSmoke.Kind.SMOKE ? 8 : 1), "with a picture the game has: " + puff);
	}

	private static RealGroundAir.Place place(List<AmbientParticle> ambient, boolean water, double lands, boolean hot) {
		return new RealGroundAir.Place() {
			@Override
			public List<AmbientParticle> ambient(BlockPos at) {
				return ambient;
			}

			@Override
			public boolean specks(BlockPos at) {
				return water;
			}

			@Override
			public double lands(int x, int z, double across, double along) {
				return lands;
			}

			@Override
			public boolean hot(int x, double y, int z) {
				return hot;
			}
		};
	}

	private static void underWater() {
		check(GroundLight.waterVision(0) == 0 && Math.abs(GroundLight.waterVision(100) - .6F) < .001F && GroundLight.waterVision(600) == 1 && GroundLight.waterVision(9_000) == 1, "eyes get used to water as the game's do");
		for (int ticks = 1; ticks < 700; ticks++) check(GroundLight.waterVision(ticks) >= GroundLight.waterVision(ticks - 1), "never the other way");
		check(GroundLight.voidDark(320, 32) == 1 && GroundLight.voidDark(0, 32) == 0, "the haze is black only at the bottom of the world");
	}

	private static RealGroundBlocks blocks(Map<BlockPos, BlockState> dug, int sky, GroundCamera camera) {
		return blocks(dug, sky, camera, null);
	}

	private static RealGroundBlocks blocks(Map<BlockPos, BlockState> dug, int sky, GroundCamera camera, GroundFar far) {
		GroundCells cells = new GroundCells(at -> dug.getOrDefault(at, Blocks.STONE.defaultBlockState()), sky);
		GroundBuilder builder = new GroundBuilder();
		builder.findWhatIsSeen(cells, null, EYE);
		builder.cut(camera);
		return new RealGroundBlocks(builder, cells, camera, far);
	}

	private static boolean same(RealGroundBlocks one, RealGroundBlocks two) {
		for (int y = RealGroundBlocks.LOW; y <= RealGroundBlocks.HIGH; y++) for (int z = -RealGroundBlocks.REACH; z <= RealGroundBlocks.REACH; z++) for (int x = -RealGroundBlocks.REACH; x <= RealGroundBlocks.REACH; x++) {
			if (one.state(x, y, z) != two.state(x, y, z) || one.sky(x, y, z) != two.sky(x, y, z) || one.block(x, y, z) != two.block(x, y, z)) return false;
		}
		return one.things.equals(two.things) && one.smoke.equals(two.smoke);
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
