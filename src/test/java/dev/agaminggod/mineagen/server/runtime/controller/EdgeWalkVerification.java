package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.server.perception.SeenTerrain;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputState;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

/**
 * {@link BrinkGuard} on a whole body: any keys at all are held on small decks high over lava, the void or a killing drop,
 * and the body never goes over the edge; over a low drop, and away from edges, the keys do what they say.
 */
public final class EdgeWalkVerification {
	private static final int FEET = 64;
	private static int assertions;

	private EdgeWalkVerification() {
	}

	private enum Below { LAVA, VOID, DEEP, LOW }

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
			fixture.player.setId(30_006);
			for (int mends : new int[] {0, 8, 10}) {
				BrinkGuard.mends = mends;
				LandHop.ON = (mends & 8) != 0;
				lines.add("MENDS " + mends);
				verifyKeys(fixture);
			}
			LandHop.ON = false;
			BrinkGuard.mends = 0;
			verifyHits(fixture);
			if (java.nio.file.Files.isDirectory(java.nio.file.Path.of("break-out/java")))
				java.nio.file.Files.write(java.nio.file.Path.of("break-out/java/edge-" + System.nanoTime() + ".txt"), lines);
			check(false, "TRIAL lines " + lines.size());
		} finally {
			SpawnerHoldTickVerification.unbind(bare);
			seenPlayers.clear();
			seenPlayers.putAll(savedPlayers);
			sweptAt.setLong(null, savedSweptAt);
		}
		return assertions;
	}

	private static final List<String> lines = new ArrayList<>();

	private static void verifyKeys(EndermanHuntTickVerification.Fixture fixture) throws Exception {
		Random random = new Random(28L);
		Map<String, Integer> seen = new TreeMap<>(), falls = new TreeMap<>();
		for (int scene = 0; scene < 240; scene++) try {
			Below below = Below.values()[scene % Below.values().length];
			BlockPos start = new BlockPos(random.nextInt(60) - 30, FEET, random.nextInt(60) - 30);
			Set<Long> deck = new HashSet<>();
			BlockPos grown = start;
			boolean ragged = scene / Below.values().length % 2 == 0;
			if (ragged) for (int cell = 10 + random.nextInt(60); cell > 0; cell--) {
				for (int side = 0; side < 4; side++) deck.add(column(grown.getX() + side % 2, grown.getZ() + side / 2));
				grown = grown.relative(net.minecraft.core.Direction.from2DDataValue(random.nextInt(4)));
			}
			int west = random.nextInt(8), east = random.nextInt(8), north = random.nextInt(8), south = random.nextInt(8);
			if (!ragged) for (int x = -west; x <= east; x++) for (int z = -north; z <= south; z++) deck.add(column(start.getX() + x, start.getZ() + z));
			SimulatedBody body = new SimulatedBody(fixture, start);
			BlockState floor = Blocks.WARPED_NYLIUM.defaultBlockState(), lava = Blocks.LAVA.defaultBlockState(), air = Blocks.AIR.defaultBlockState();
			fixture.level.terrain = cell -> cell.getY() == FEET - 1 && deck.contains(column(cell.getX(), cell.getZ())) ? floor
					: below == Below.LAVA && cell.getY() < 32 ? lava : below == Below.DEEP && cell.getY() < 34 || below == Below.LOW && cell.getY() < 61 ? floor : air;
			body.lookRound();
			AgentInputState keys = null;
			int left = 0;
			Vec3 took = body.at, tookSpeed = body.speed;
			boolean tookJump = false;
			List<String> trail = new ArrayList<>();
			for (int tick = 0; tick < 250; tick++) {
				body.pass(1);
				// A jump's keys stay as they were until the body is down again.
				if (left-- <= 0 && body.ground) {
					left = 3 + random.nextInt(20);
					keys = random.nextInt(6) == 0 ? null : new AgentInputState(random.nextInt(4) == 0 ? -1.0F : random.nextInt(4) == 0 ? 0.0F : 1.0F, random.nextInt(3) - 1.0F,
							random.nextInt(4) == 0, random.nextInt(6) == 0, random.nextInt(2) == 0, false, false, random.nextInt(360) - 180.0F, random.nextInt(90) - 10.0F, 0, InteractionHand.MAIN_HAND);
				}
				Vec3 from = body.at, moving = body.speed;
				if (body.ground) {
					took = from;
					tookSpeed = moving;
					tookJump = keys != null && keys.jump();
				}
				boolean stood = body.ground;
				body.live(keys);
				if (trail.size() > 25) trail.removeFirst();
				trail.add(String.format(java.util.Locale.ROOT, " | %d: %.2f %.2f %.2f %s, moved with f%s s%s%s%s", tick, body.at.x, body.at.y, body.at.z, keys == null ? "-" : "f" + keys.forward()
						+ " s" + keys.strafe() + (keys.jump() ? " jump" : "") + (keys.sneak() ? " sneak" : "") + (keys.sprint() ? " sprint" : "") + " yaw " + Math.round(keys.yaw()),
						body.guarded.forward(), body.guarded.strafe(), body.guarded.sneak() ? " sneak" : "", body.guarded.jumpRefused() ? " jump refused" : ""));
				boolean over = body.at.y < FEET - 0.01D;
				if (below == Below.LOW) {
					if (over) seen.merge("steps down", 1, Integer::sum);
					if (over) break;
				} else if (over) {
					String kind = (ragged ? "ragged " : "straight ") + (tookJump ? "jump" : keys == null ? "coast" : "step");
					falls.merge(kind, 1, Integer::sum);
					StringBuilder why = new StringBuilder();
					double[] heading = keys == null ? new double[2] : BrinkGuard.worldHeading(keys.yaw(), keys.forward(), keys.strafe());
					if (tookJump) for (int aloft = 8; aloft <= 15; aloft++) {
						double[] shift = BrinkGuard.jumpDisplacement(tookSpeed.x, tookSpeed.z, heading, keys != null && keys.sprint() && !keys.sneak() && keys.forward() > 0.0F, aloft);
						why.append(" ").append(aloft).append(footing(deck, took.x + shift[0], took.z + shift[1]) ? "=floor" : "=open");
					} else for (int part = 0; part <= 10; part++) {
						double x = took.x + (tookSpeed.x + heading[0] * 0.13D) * part / 5.0D, z = took.z + (tookSpeed.z + heading[1] * 0.13D) * part / 5.0D;
						why.append(footing(deck, x, z) ? '#' : '.');
					}
					throw new AssertionError(kind + " goes over the edge above " + below + " " + why + ":" + String.join("", trail));
				}
				if (keys != null && body.guarded.sneak() != keys.sneak()) seen.merge(below + " crouches at the edge", 1, Integer::sum);
				if (body.guarded.jumpRefused()) seen.merge(below + " jump refused", 1, Integer::sum);
				if (stood && !body.ground) seen.merge(below + " jumps", 1, Integer::sum);
				if (keys != null && stood && roomy(deck, from, keys.jump() ? 5 : 1)) {
					seen.merge("away from edges", 1, Integer::sum);
					check(body.guarded.forward() == keys.forward() && body.guarded.strafe() == keys.strafe() && body.guarded.sneak() == keys.sneak() && !body.guarded.jumpRefused(),
							"changes the keys with no edge near above " + below + ":" + String.join("", trail));
				}
			}
			assertions++;
		} catch (AssertionError | RuntimeException failure) {
			StringBuilder text = new StringBuilder("failure keys " + scene + " " + failure);
			if (!(failure instanceof AssertionError)) for (int depth = 0; depth < Math.min(9, failure.getStackTrace().length); depth++) text.append(" < ").append(failure.getStackTrace()[depth]);
			lines.add(text.toString());
		}
		lines.add("seen " + seen);
		lines.add("falls " + falls);
	}

	/** One hit toward a straight edge, at growing distances from it. */
	private static void verifyHits(EndermanHuntTickVerification.Fixture fixture) throws Exception {
		for (int mode = 0; mode < 4; mode++) {
			StringBuilder text = new StringBuilder("hit " + List.of("idle", "in an action", "keeping level", "keeping level braced").get(mode) + ":");
			for (double room = 0.0D; room < 3.6D; room += 0.25D) {
				SimulatedBody body = new SimulatedBody(fixture, new BlockPos(0, FEET, 0));
				BlockState floor = Blocks.WARPED_NYLIUM.defaultBlockState(), lava = Blocks.LAVA.defaultBlockState(), air = Blocks.AIR.defaultBlockState();
				fixture.level.terrain = cell -> cell.getY() == FEET - 1 && cell.getZ() <= 0 ? floor : cell.getY() < 32 ? lava : air;
				body.at = new Vec3(0.5D, FEET, 1.0D - room);
				body.lookRound();
				Object owner = new Object();
				if (mode >= 2) BrinkGuard.keepLevel(fixture.player, owner, true, mode == 3);
				double before = 0.0D;
				for (int tick = 0; tick < 90; tick++) {
					body.pass(1);
					if (mode >= 1) BrinkGuard.commandedAction(fixture.player);
					if (tick == 30) {
						before = body.at.z;
						body.hit(body.at.x, body.at.z - 2.0D);
					}
					body.live(null);
				}
				BrinkGuard.keepLevel(fixture.player, owner, false);
				text.append(String.format(java.util.Locale.ROOT, " %.2f from %.2f to %.2f %s;", room, 1.0D - before, 1.0D - body.at.z, body.at.y < FEET - 0.01D ? "FALLS" : "stays"));
			}
			lines.add(text.toString());
		}
	}

	/** Every column this many blocks round is deck. */
	private static boolean roomy(Set<Long> deck, Vec3 at, int blocks) {
		for (int x = -blocks; x <= blocks; x++) for (int z = -blocks; z <= blocks; z++)
			if (!deck.contains(column((int) Math.floor(at.x) + x, (int) Math.floor(at.z) + z))) return false;
		return true;
	}

	/** Any part of the body's feet is over deck. */
	private static boolean footing(Set<Long> deck, double x, double z) {
		for (int side = 0; side < 4; side++)
			if (deck.contains(column((int) Math.floor(x + (side % 2 == 0 ? -0.3D : 0.3D)), (int) Math.floor(z + (side / 2 == 0 ? -0.3D : 0.3D))))) return true;
		return false;
	}

	private static long column(int x, int z) {
		return BlockPos.asLong(x, 0, z);
	}

	private static void check(boolean condition, String what) {
		assertions++;
		if (!condition) throw new AssertionError(what);
	}
}
