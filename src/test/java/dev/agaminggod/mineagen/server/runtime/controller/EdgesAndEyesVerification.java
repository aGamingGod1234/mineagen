package dev.agaminggod.mineagen.server.runtime.controller;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.agaminggod.mineagen.server.perception.EdgeExposure;
import dev.agaminggod.mineagen.server.perception.SeenTerrain;
import dev.agaminggod.mineagen.server.perception.SeenTerrainLessons;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.monster.Monster;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * What the AI is told of drops and lava beside the body, and which way the view may turn past endermen, each against a
 * plainer count over random ground and random mobs. On {@link EndermanHuntTickVerification}'s level and body.
 */
public final class EdgesAndEyesVerification {
	private static final int REACH = 6;
	private static final String[] AROUND = {"S", "SW", "W", "NW", "N", "NE", "E", "SE"};
	private static int assertions;
	private static String KINDS = "";
	private static final List<String> WRONG = new ArrayList<>();
	/** A view so near the edge of meeting an enderman's eyes that rounding decides. */
	private static boolean tooClose;

	private EdgesAndEyesVerification() {
	}

	public static int verify() throws Exception {
		assertions = 0;
		net.minecraft.SharedConstants.tryDetectVersion();
		net.minecraft.server.Bootstrap.bootStrap();
		Map<ServerPlayer, Object> seenPlayers = EndermanHuntTickVerification.seenTerrainPlayers();
		Field sweptAt = SeenTerrain.class.getDeclaredField("sweptAt");
		sweptAt.setAccessible(true);
		Map<ServerPlayer, Object> savedPlayers = new IdentityHashMap<>(seenPlayers);
		long savedSweptAt = sweptAt.getLong(null);
		seenPlayers.clear();
		var bare = SpawnerHoldTickVerification.bindBareItems();
		try (var fixture = EndermanHuntTickVerification.Fixture.create()) {
			fixture.player.setId(30_001);
			long t0 = System.nanoTime();
			verifyDrops(fixture);
			long t1 = System.nanoTime();
			verifyViewsPastEndermen(fixture);
			WRONG.add(0, KINDS + "ms " + (t1 - t0) / 1_000_000L + " " + (System.nanoTime() - t1) / 1_000_000L);
			if (!WRONG.isEmpty()) throw new AssertionError(WRONG.size() + " wrong: " + String.join(" ## ", WRONG.stream().limit(14).toList()));
		} finally {
			SpawnerHoldTickVerification.unbind(bare);
			seenPlayers.clear();
			seenPlayers.putAll(savedPlayers);
			sweptAt.setLong(null, savedSweptAt);
		}
		return assertions;
	}

	/** The fall into one column: how deep, whether that is only a least, and what is at the bottom. */
	private record Fall(int depth, boolean atLeast, String into) {
		boolean told() {
			return depth >= 4 || atLeast && depth >= 1;
		}

		JsonObject facts() {
			JsonObject facts = new JsonObject();
			facts.addProperty("drop", depth);
			if (atLeast) facts.addProperty("atLeast", true);
			if (into != null) facts.addProperty("into", into);
			return facts;
		}
	}

	private static void verifyDrops(EndermanHuntTickVerification.Fixture fixture) throws Exception {
		Random random = new Random(22L);
		int beside = 0, within = 0, none = 0, toVoid = 0, atLeast = 0, lavaTold = 0, wide = 0;
		for (int scene = 0; scene < 220; scene++) {
			// Low: the world's bottom is 23 under the floor. Middle and high: the forest floor at 63 is what lies far below.
			int floor = scene % 4 == 0 ? -41 : scene % 4 == 1 ? 159 : 99;
			Ground ground = new Ground(fixture, random, floor);
			String where = "ground " + scene + ", body " + ground.body;
			JsonObject told = EdgeExposure.facts(fixture.player);
			List<JsonObject> right = ground.nearestDrops();
			check(told == null ? right.isEmpty() : right.stream().anyMatch(fact -> same(fact, told)), where + ": told " + told + ", counted " + right);
			if (told == null) none++;
			else if (told.has("distance")) within++;
			else beside++;
			if (told != null && told.has("into") && told.get("into").getAsString().equals("void")) toVoid++;
			if (told != null && told.has("atLeast")) atLeast++;
			JsonObject sides = EdgeExposure.sides(fixture.player);
			ground.compareSides(sides, where);
			if (sides != null && sides.has("lava")) lavaTold++;
			if (sides != null && sides.has("width")) wide++;
		}
		KINDS += beside + " beside, " + within + " within, " + none + " none, " + toVoid + " void, " + atLeast + " least, " + lavaTold + " lava, " + wide + " wide; ";
		check(beside > 30 && within > 30 && none > 10 && toVoid > 5 && atLeast > 5 && lavaTold > 30 && wide > 10, "every kind of ground came up: " + beside + " beside, " + within
				+ " within a push, " + none + " none, " + toVoid + " void, " + atLeast + " at least, " + lavaTold + " lava, " + wide + " bridges");
		((EndermanHuntTickVerification.ForestBody) fixture.player).airborne(true);
		check(EdgeExposure.facts(fixture.player) == null && EdgeExposure.sides(fixture.player) == null, "no footing is told of in the air");
		((EndermanHuntTickVerification.ForestBody) fixture.player).airborne(false);
	}

	/** The yaw may be a rounding apart; everything else is the same. */
	private static boolean same(JsonObject counted, JsonObject told) {
		if (!told.has("yaw")) return false;
		JsonObject left = counted.deepCopy(), right = told.deepCopy();
		double yaw = left.remove("yaw").getAsDouble() - right.remove("yaw").getAsDouble();
		return left.equals(right) && Math.abs(yaw - 360.0D * Math.rint(yaw / 360.0D)) <= 0.51D;
	}

	/** Random ground round a body: level floor, steps, pits, walls, lava and water, part of it never seen. */
	private static final class Ground {
		final EndermanHuntTickVerification.Fixture fixture;
		final Vec3 body;
		final int floor;
		final SeenTerrain.Reader<BlockState> seen;

		Ground(EndermanHuntTickVerification.Fixture fixture, Random random, int floor) throws Exception {
			this.fixture = fixture;
			this.floor = floor;
			var blocks = fixture.level.blocks;
			blocks.clear();
			int cx = random.nextInt(60) - 30, cz = random.nextInt(60) - 30;
			boolean slab = random.nextInt(6) == 0;
			double holes = random.nextDouble() * 0.35D, walls = random.nextDouble() * 0.15D, lava = random.nextInt(2) * 0.04D;
			// Some grounds are a bridge: open on both sides of a strip.
			int strip = random.nextInt(4) == 0 ? 1 + random.nextInt(2) : 99;
			boolean alongX = random.nextBoolean();
			List<BlockPos> known = new ArrayList<>();
			for (int dx = -REACH; dx <= REACH; dx++) for (int dz = -REACH; dz <= REACH; dz++) {
				int x = cx + dx, z = cz + dz;
				boolean here = dx == 0 && dz == 0, off = Math.abs(alongX ? dz : dx) >= strip;
				int down = here || !(off || random.nextDouble() < holes) ? 0 : 1 + random.nextInt(random.nextBoolean() ? 6 : 22);
				boolean bottomless = down > 0 && random.nextInt(3) == 0;
				if (floor < 0) for (int y = -64; y <= floor + 4; y++) blocks.put(new BlockPos(x, y, z), Blocks.AIR.defaultBlockState());
				if (!bottomless) {
					BlockState top = down == 0 && slab ? Blocks.OAK_SLAB.defaultBlockState() : down > 0 && random.nextInt(4) == 0
							? (random.nextBoolean() ? Blocks.LAVA : Blocks.WATER).defaultBlockState() : Blocks.STONE.defaultBlockState();
					blocks.put(new BlockPos(x, floor - down, z), top);
				}
				if (!here && random.nextDouble() < walls) for (int up = 1; up <= 2; up++) blocks.put(new BlockPos(x, floor + up, z), Blocks.STONE.defaultBlockState());
				if (!here && random.nextDouble() < lava) blocks.put(new BlockPos(x, floor + random.nextInt(4) - 1, z), Blocks.LAVA.defaultBlockState());
				// Seen down to somewhere, and now and then not at all.
				int seenDown = random.nextInt(8) == 0 ? -3 : random.nextInt(3) == 0 ? random.nextInt(8) : 18;
				for (int y = floor + 2; y >= Math.max(-64, floor - seenDown); y--) known.add(new BlockPos(x, y, z));
			}
			body = new Vec3(cx + random.nextInt(17) / 16.0D * 0.98D + 0.01D, floor + (slab ? 0.5D : 1.0D), cz + random.nextInt(17) / 16.0D * 0.98D + 0.01D);
			fixture.level.time += 5L;
			fixture.move(body);
			fixture.player.setYRot(random.nextFloat() * 360.0F - 180.0F);
			fixture.player.setXRot(random.nextFloat() * 60.0F);
			SeenTerrain.forget(fixture.player);
			SeenTerrain.of(fixture.player);
			Object state = EndermanHuntTickVerification.seenTerrainPlayers().get(fixture.player);
			Field memory = state.getClass().getDeclaredField("memory");
			memory.setAccessible(true);
			SeenTerrainLessons.teach(memory.get(state), known, fixture.level::getBlockState, fixture.level.time);
			fixture.level.time++;
			seen = SeenTerrain.of(fixture.player);
		}

		private BlockState at(int x, int y, int z) {
			return fixture.level.getBlockState(new BlockPos(x, y, z));
		}

		/** Where a body coming down on this block stops: its top, or a fluid's surface; NaN when it falls through. */
		private static double top(BlockState state) {
			if (state.is(Blocks.LAVA) || state.is(Blocks.WATER)) return 8.0F / 9.0F;
			return state.isAir() ? Double.NaN : state.is(Blocks.OAK_SLAB) ? 0.5D : 1.0D;
		}

		private static String fluid(BlockState state) {
			return state.is(Blocks.LAVA) ? "lava" : state.is(Blocks.WATER) ? "water" : null;
		}

		private int below(double surface) {
			return Math.max(0, (int) Math.ceil(body.y - surface - 0.001D));
		}

		/** The fall into this column, or null when nobody can step there or it was never seen. */
		Fall fall(int x, int z) {
			BlockState beside = seen.known(x, floor + 1, z);
			if (beside == null || !Double.isNaN(top(beside)) && fluid(beside) == null) return null;
			int open = floor + 1;
			for (int y = floor; y >= floor - 16; y--) {
				BlockState state = seen.known(x, y, z);
				if (state == null) break;
				if (!Double.isNaN(top(state))) return landing(y, state);
				open = y;
			}
			// Open as far as it is known. From there on a look over the edge tells the rest.
			for (int y = open - 1; y >= -64; y--) {
				BlockState state = at(x, y, z);
				if (Double.isNaN(top(state))) continue;
				int sure = open > floor ? 0 : below(open);
				return sure < 1 || open - 1 - y >= 64 ? new Fall(sure, true, null) : landing(y, state);
			}
			return new Fall(Math.max(4, below(-64.0D)), false, "void");
		}

		private Fall landing(int y, BlockState state) {
			int depth = below(y + top(state));
			return new Fall(depth, false, depth >= 4 ? fluid(state) : null);
		}

		private JsonObject told(Fall fall, int x, int z, double distance) {
			JsonObject facts = fall.facts();
			// South is 0 and west 90.
			Vec3 way = new Vec3(x + 0.5D - body.x, 0.0D, z + 0.5D - body.z).normalize();
			facts.addProperty("yaw", Math.toDegrees(Math.acos(Math.clamp(way.z, -1.0D, 1.0D))) * (way.x > 0.0D ? -1.0D : 1.0D));
			if (distance > 0.0D) facts.addProperty("distance", Math.round(distance * 10.0D) / 10.0D);
			return facts;
		}

		/** Everything that may rightly be told: the deepest fall beside the body, else the nearest a push reaches. */
		List<JsonObject> nearestDrops() {
			int bx = (int) Math.floor(body.x), bz = (int) Math.floor(body.z);
			AABB feet = new AABB(body.x - 0.3D, 0.0D, body.z - 0.3D, body.x + 0.3D, 1.0D, body.z + 0.3D);
			List<JsonObject> right = new ArrayList<>();
			int deepest = 0;
			for (int x = bx - 1; x <= bx + 1; x++) for (int z = bz - 1; z <= bz + 1; z++) {
				if (x == bx && z == bz || feet.distanceToSqr(new Vec3(x + 0.5D, 0.5D, z + 0.5D)) > 1.0D) continue;
				Fall fall = fall(x, z);
				if (fall == null || !fall.told() || fall.depth() < deepest) continue;
				if (fall.depth() > deepest) right.clear();
				deepest = fall.depth();
				right.add(told(fall, x, z, 0.0D));
			}
			if (!right.isEmpty()) return right;
			// Pushed sixteen ways, a quarter block at a time.
			record Reached(Fall fall, int x, int z, double distance) { }
			List<Reached> reached = new ArrayList<>();
			for (int way = 0; way < 16; way++) {
				Vec3 push = new Vec3(0.25D, 0.0D, 0.0D).yRot((float) (-way * Math.PI / 8.0D));
				Set<List<Integer>> cells = new LinkedHashSet<>();
				for (int step = 1; step <= 15; step++) cells.add(List.of((int) Math.floor(body.x + push.x * step), (int) Math.floor(body.z + push.z * step)));
				cells.remove(List.of(bx, bz));
				for (List<Integer> cell : cells) {
					int x = cell.get(0), z = cell.get(1);
					double distance = Math.sqrt(new AABB(x, 0.0D, z, x + 1.0D, 1.0D, z + 1.0D).inflate(0.3D, 0.0D, 0.3D).distanceToSqr(new Vec3(body.x, 0.5D, body.z)));
					Fall fall = distance > 3.0D ? null : fall(x, z);
					if (fall == null) break;
					if (fall.depth() < 4) continue;
					reached.add(new Reached(fall, x, z, distance));
					break;
				}
			}
			double nearest = reached.stream().mapToDouble(Reached::distance).min().orElse(0.0D);
			reached.removeIf(cell -> cell.distance() > nearest + 1.0E-6D);
			int deep = reached.stream().mapToInt(cell -> cell.fall().depth()).max().orElse(0);
			for (Reached cell : reached) if (cell.fall().depth() == deep) right.add(told(cell.fall(), cell.x(), cell.z(), cell.distance()));
			return right;
		}

		/** East, south, west, north: floor cells before the first drop, the width of a bridge, the nearest lava. */
		void compareSides(JsonObject told, String where) {
			int bx = (int) Math.floor(body.x), bz = (int) Math.floor(body.z);
			int[] floorCells = {-1, -1, -1, -1};
			JsonArray drops = new JsonArray();
			for (int side = 0; side < 4; side++) for (int cells = 1; cells <= 3; cells++) {
				Fall fall = fall(bx + (side == 0 ? cells : side == 2 ? -cells : 0), bz + (side == 1 ? cells : side == 3 ? -cells : 0));
				if (fall == null) break;
				if (!fall.told()) continue;
				JsonObject drop = fall.facts();
				drop.addProperty("dir", "ESWN".substring(side, side + 1));
				drop.addProperty("at", cells - 1);
				drops.add(drop);
				floorCells[side] = cells - 1;
				break;
			}
			List<JsonObject> lava = nearestLava(bx, bz);
			if (drops.isEmpty() && lava.isEmpty()) {
				check(told == null, where + ": nothing beside it, told " + told);
				return;
			}
			check(told != null, where + ": told nothing of " + drops + " " + lava);
			check(drops.isEmpty() ? !told.has("drops") : drops.equals(told.get("drops")), where + ": drops " + drops + ", told " + told);
			check(lava.isEmpty() ? !told.has("lava") : lava.contains(told.getAsJsonObject("lava")), where + ": lava " + lava + ", told " + told);
			int width = 99;
			for (int side = 0; side < 2; side++) if (floorCells[side] >= 0 && floorCells[side + 2] >= 0) width = Math.min(width, floorCells[side] + 1 + floorCells[side + 2]);
			check(width == 99 ? !told.has("width") : told.has("width") && told.get("width").getAsInt() == width, where + ": width " + width + ", told " + told);
		}

		/** All lava that is as near as any, a cell or two across, and as near to the feet's height. */
		private List<JsonObject> nearestLava(int bx, int bz) {
			for (int at = 1; at <= 2; at++) for (int off = 0; off <= 2; off++) {
				List<JsonObject> found = new ArrayList<>();
				for (int up : off == 0 ? new int[] {0} : new int[] {off, -off}) {
					if (up > 1) continue;
					for (int dx = -at; dx <= at; dx++) for (int dz = -at; dz <= at; dz++) {
						if (Math.abs(dx) != at && Math.abs(dz) != at) continue;
						BlockState state = seen.known(bx + dx, floor + 1 + up, bz + dz);
						if (state == null || !state.is(Blocks.LAVA)) continue;
						JsonObject lava = new JsonObject();
						lava.addProperty("dir", (dz < 0 && -dz * 2 >= Math.abs(dx) ? "N" : dz > 0 && dz * 2 >= Math.abs(dx) ? "S" : "")
								+ (dx < 0 && -dx * 2 >= Math.abs(dz) ? "W" : dx > 0 && dx * 2 >= Math.abs(dz) ? "E" : ""));
						lava.addProperty("at", at);
						lava.addProperty("dy", up);
						found.add(lava);
					}
				}
				if (!found.isEmpty()) return found;
			}
			return List.of();
		}
	}

	/** Which endermen a view meets, by the angle to their eyes, and the first pitch in its order of trying that meets none. */
	private static void verifyViewsPastEndermen(EndermanHuntTickVerification.Fixture fixture) throws Exception {
		Random random = new Random(23L);
		ServerPlayer player = fixture.player;
		int met = 0, turned = 0, free = 0, close = 0;
		for (int scene = 0; scene < 400; scene++) {
			fixture.level.time++;
			fixture.level.blocks.clear();
			fixture.level.entities.removeIf(entity -> entity != player);
			fixture.move(new Vec3(random.nextInt(80) - 40 + 0.3D, 70.0D, random.nextInt(80) - 40 + 0.6D));
			Vec3 eye = player.getEyePosition();
			List<Monster> endermen = new ArrayList<>();
			double facing = random.nextDouble() * Math.PI * 2.0D;
			for (int i = 1 + random.nextInt(3); i > 0; i--) {
				double way = facing + random.nextGaussian() * 0.15D, far = random.nextInt(4) == 0 ? 60.0D + random.nextDouble() * 8.0D : 1.5D + random.nextDouble() * 30.0D;
				Vec3 at = player.position().add(-Math.sin(way) * far, (random.nextDouble() - 0.5D) * Math.min(far, 10.0D), Math.cos(way) * far);
				boolean after = random.nextInt(5) == 0;
				Monster enderman = fixture.enderman(at, after ? player : null);
				if (!after) endermen.add(enderman);
				// Now and then a wall right before its face.
				if (random.nextInt(4) == 0 && far > 6.0D) {
					Vec3 wall = enderman.getEyePosition().add(eye.subtract(enderman.getEyePosition()).normalize().scale(2.5D));
					for (BlockPos block : BlockPos.betweenClosed(BlockPos.containing(wall).offset(-1, -1, -1), BlockPos.containing(wall).offset(1, 1, 1)))
						fixture.level.blocks.put(block.immutable(), Blocks.STONE.defaultBlockState());
				}
			}
			Monster aimed = endermen.isEmpty() ? null : endermen.get(random.nextInt(endermen.size()));
			Vec3 to = aimed == null ? new Vec3(-Math.sin(facing), 0.0D, Math.cos(facing)) : aimed.getEyePosition().subtract(eye);
			float yaw = (float) (Math.toDegrees(Math.atan2(-to.x, to.z)) + random.nextGaussian() * 1.5D);
			float pitch = (float) Math.clamp(-Math.toDegrees(Math.atan2(to.y, Math.hypot(to.x, to.z))) + random.nextGaussian() * 2.0D, -89.0D, 89.0D);
			player.setXRot(Math.clamp(pitch + random.nextInt(80) - 40.0F, -90.0F, 90.0F));
			Vec3 onPurpose = aimed != null && random.nextInt(4) == 0 ? aimed.position().add(random.nextInt(2) * 0.5D, 1.0D, 0.0D) : null;
			String where = "endermen " + scene + ", view " + yaw + " " + pitch;
			tooClose = false;

			List<Monster> notOnPurpose = endermen.stream().filter(enderman -> onPurpose == null || !(Math.abs(onPurpose.x - enderman.getX()) < 0.6D
					&& Math.abs(onPurpose.z - enderman.getZ()) < 0.6D && onPurpose.y > enderman.getY() - 0.3D && onPurpose.y < enderman.getY() + 3.2D)).toList();
			Monster nearest = null;
			for (Monster enderman : notOnPurpose) if (meets(fixture, eye, yaw, pitch, enderman) && (nearest == null || enderman.distanceTo(player) < nearest.distanceTo(player))) nearest = enderman;
			float limit = dev.agaminggod.mineagen.server.runtime.input.AgentInputStates.MAX_TURN_STEP_DEGREES;
			float clear = firstClear(fixture, eye, yaw, pitch, endermen, 5.0F, 12, -60.0F, 60.0F);
			float step = firstClear(fixture, eye, yaw, pitch, endermen, 5.0F, 12, Math.max(-90.0F, player.getXRot() - limit), Math.min(90.0F, player.getXRot() + limit));
			float near = firstClear(fixture, eye, yaw, pitch, notOnPurpose, 1.0F, 20, -90.0F, 90.0F);
			if (tooClose) {
				close++;
				continue;
			}
			Monster told = EndermanGaze.staredAt(player, yaw, pitch, onPurpose);
			check(told == nearest, where + ": meets " + nearest(nearest, eye) + ", told " + nearest(told, eye));
			if (nearest != null) met++;
			else free++;
			if (clear != pitch) turned++;
			check(EndermanGaze.clearPitch(player, yaw, pitch) == clear, where + ": walks on looking " + clear + ", told " + EndermanGaze.clearPitch(player, yaw, pitch));
			check(EndermanGaze.clearStepPitch(player, yaw, pitch) == step, where + ": this tick looking " + step + ", told " + EndermanGaze.clearStepPitch(player, yaw, pitch));
			check(EndermanGaze.nearClearPitch(player, yaw, pitch, onPurpose) == near, where + ": just past them " + near + ", told " + EndermanGaze.nearClearPitch(player, yaw, pitch, onPurpose));
		}
		KINDS += met + " met, " + turned + " turned, " + free + " free, " + close + " close; ";
		check(met > 80 && turned > 80 && free > 60 && close < 40, "views met and missed: " + met + " met, " + turned + " turned, " + free + " free, " + close + " too close to call");
	}

	private static String nearest(Monster enderman, Vec3 eye) {
		return enderman == null ? "none" : "one " + enderman.getEyePosition().distanceTo(eye) + " away";
	}

	/** This pitch, else the nearest lower then higher one, a step at a time, whose view meets no enderman; else this one. */
	private static float firstClear(EndermanHuntTickVerification.Fixture fixture, Vec3 eye, float yaw, float pitch, List<Monster> endermen, float step, int steps, float min, float max) {
		List<Float> tries = new ArrayList<>(List.of(pitch));
		for (int i = 1; i <= steps; i++) for (float turned : new float[] {pitch + step * i, pitch - step * i}) if (turned >= min && turned <= max) tries.add(turned);
		for (float turned : tries) if (endermen.stream().noneMatch(enderman -> meets(fixture, eye, yaw, turned, enderman))) return turned;
		return pitch;
	}

	/** Its eyes lie within a narrow angle of the view, 64 blocks at most, with nothing in between. */
	private static boolean meets(EndermanHuntTickVerification.Fixture fixture, Vec3 eye, float yaw, float pitch, Monster enderman) {
		double down = Math.toRadians(pitch), turn = Math.toRadians(yaw);
		Vec3 view = new Vec3(-Math.sin(turn) * Math.cos(down), -Math.sin(down), Math.cos(turn) * Math.cos(down));
		Vec3 to = enderman.getEyePosition().subtract(eye);
		if (to.length() > 64.0D) return false;
		double angle = Math.atan2(view.cross(to).length(), view.dot(to));
		double narrow = Math.acos(1.0D - 0.05D / to.length());
		tooClose |= Math.abs(angle - narrow) < 2.0E-4D;
		if (angle >= narrow) return false;
		for (double along = 0.0D; along < to.length(); along += 0.01D) {
			if (!fixture.level.getBlockState(BlockPos.containing(eye.add(to.normalize().scale(along)))).isAir()) return false;
		}
		return true;
	}

	private static void check(boolean condition, String label) {
		if (!condition) WRONG.add(label);
		assertions++;
	}
}
