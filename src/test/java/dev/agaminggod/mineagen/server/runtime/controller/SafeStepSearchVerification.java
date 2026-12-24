package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.client.navigation.GridPosition;
import dev.agaminggod.mineagen.client.navigation.WalkabilityView;
import dev.agaminggod.mineagen.client.navigation.WalkabilityView.Cell;
import dev.agaminggod.mineagen.server.perception.SeenTerrain;
import dev.agaminggod.mineagen.server.perception.SeenTerrainLessons;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.Supplier;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

/**
 * Where a body backs away to: the cells it can step to, the way to the one farthest from a threat, the cell it stands in,
 * and whether it saw the ground beside them. Each against a plainer count over random ground.
 */
public final class SafeStepSearchVerification {
	private static final int REACH = 5;
	private static final int[][] SIDES = {{0, -1}, {-1, 0}, {0, 1}, {1, 0}};
	private static int assertions;

	private SafeStepSearchVerification() {
	}

	public static int verify() throws Exception {
		assertions = 0;
		verifyCompass();
		verifySearch();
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
			fixture.player.setId(30_003);
			verifyBody(fixture);
		} finally {
			SpawnerHoldTickVerification.unbind(bare);
			seenPlayers.clear();
			seenPlayers.putAll(savedPlayers);
			sweptAt.setLong(null, savedSweptAt);
		}
		return assertions;
	}

	/** The compass word for where a view points: a yaw of 0 looks along +z, south, and 90 along -x, west. */
	private static void verifyCompass() {
		double half = Math.cos(Math.toRadians(67.5D));
		for (int yaw = -540; yaw <= 540; yaw += 5) {
			double x = -Math.sin(Math.toRadians(yaw)), z = Math.cos(Math.toRadians(yaw));
			String word = (z > half ? "S" : z < -half ? "N" : "") + (x > half ? "E" : x < -half ? "W" : "");
			check(SafeStep.compass(yaw).equals(word), "yaw " + yaw + " is " + word);
		}
	}

	private static void verifySearch() {
		Random random = new Random(24L);
		int found = 0, stay = 0, exact = 0, cut = 0, up = 0, down = 0, landed = 0;
		for (int scene = 0; scene < 260; scene++) {
			Ground ground = new Ground(random);
			GridPosition feet = ground.feet;
			int maxSteps = 1 + random.nextInt(9), maxDrop = random.nextInt(3) == 0 ? 1 + random.nextInt(2) : Integer.MAX_VALUE;
			String where = "ground " + scene + ", feet " + feet + ", " + maxSteps + " steps, drops to " + maxDrop;
			Map<GridPosition, Integer> counted = ground.stepsTo(feet, maxSteps, maxDrop);
			Map<GridPosition, GridPosition> told = maxDrop == Integer.MAX_VALUE && random.nextBoolean()
					? SafeStep.reachable(ground, feet, maxSteps, 10_000) : SafeStep.reachable(ground, feet, maxSteps, 10_000, maxDrop);
			check(told.keySet().equals(counted.keySet()), () -> where + ": reaches " + told.keySet() + ", counted " + counted.keySet());
			for (var entry : told.entrySet()) {
				GridPosition cell = entry.getKey(), parent = entry.getValue();
				if (cell.equals(feet)) {
					check(parent == null, () -> where + ": the feet come from nowhere");
					continue;
				}
				check(counted.get(parent) == counted.get(cell) - 1 && ground.stepsFrom(parent, maxDrop).contains(cell), () -> where + ": " + parent + " leads to " + cell);
				if (cell.y() > parent.y()) up++;
				if (cell.y() < parent.y()) down++;
			}
			int maxCells = 1 + random.nextInt(12);
			Map<GridPosition, GridPosition> few = SafeStep.reachable(ground, feet, maxSteps, maxCells, maxDrop);
			int far = few.keySet().stream().mapToInt(counted::get).max().orElseThrow();
			check(few.size() >= Math.min(maxCells, counted.size()) && few.size() <= maxCells + 3 && counted.keySet().containsAll(few.keySet())
					&& counted.entrySet().stream().allMatch(entry -> entry.getValue() >= far || few.containsKey(entry.getKey())),
					() -> where + ": the nearest " + maxCells + " cells, told " + few.keySet());
			if (few.size() < counted.size()) cut++;

			for (int threat = 0; threat < 4; threat++) {
				// Half of the threats stand mid-cell, so that a gain can be exactly the one asked for.
				boolean middle = random.nextBoolean();
				double x = feet.x() + (middle ? random.nextInt(9) - 4 + 0.5D : random.nextDouble() * 9.0D - 4.0D);
				double z = feet.z() + (middle ? random.nextInt(3) == 0 ? random.nextInt(9) - 4 + 0.5D : 0.5D : random.nextDouble() * 9.0D - 4.0D);
				double minGain = new double[] {0.5D, 1.0D, 2.0D, 3.0D}[random.nextInt(4)];
				Set<GridPosition> refused = new HashSet<>();
				for (GridPosition cell : counted.keySet()) if (random.nextInt(9) == 0) refused.add(cell);
				List<GridPosition> path = maxDrop == Integer.MAX_VALUE && random.nextBoolean()
						? SafeStep.awayPath(ground, feet, x, z, maxSteps, 10_000, minGain, refused::contains)
						: SafeStep.awayPath(ground, feet, x, z, maxSteps, 10_000, minGain, refused::contains, maxDrop);
				Away away = Away.count(told, told.keySet(), feet, x, z, minGain, refused::contains);
				String asked = where + ", threat " + x + " " + z + ", at least " + minGain + " farther, not " + refused;
				check(away.allows(path), () -> asked + ": goes " + path + ", counted " + away);
				if (path == null) stay++;
				else found++;
				if (path != null && Math.abs(away.gain - minGain) < 1.0E-9D) exact++;
			}

			for (int probe = 0; probe < 12; probe++) {
				GridPosition cell = new GridPosition(feet.x() + random.nextInt(7) - 3, 1 + random.nextInt(6), feet.z() + random.nextInt(7) - 3);
				GridPosition footing = ground.landing(cell);
				check(SafeStep.standing(ground, cell, true).equals(cell), () -> where + ": a supported body stands where it is, " + cell);
				check(SafeStep.standing(ground, cell, false).equals(footing), () -> where + ": an airborne body at " + cell + " lands in "
						+ SafeStep.standing(ground, cell, false) + ", counted " + footing);
				if (!footing.equals(cell)) landed++;
			}
		}
		check(found > 200 && stay > 200 && exact > 15 && cut > 100 && up > 200 && down > 200 && landed > 200, "every kind of ground came up: " + found + " ways, "
				+ stay + " none, " + exact + " just far enough, " + cut + " cut short, " + up + " up, " + down + " down, " + landed + " landings");
	}

	/** Every cell a body may back away to, and the farthest of them. */
	private record Away(List<List<GridPosition>> paths, double gain) {
		static Away count(Map<GridPosition, GridPosition> parents, Set<GridPosition> candidates, GridPosition feet, double x, double z, double minGain,
				Predicate<GridPosition> refused) {
			double from = apart(feet, x, z), most = minGain;
			List<List<GridPosition>> paths = new ArrayList<>();
			for (GridPosition cell : parents.keySet()) {
				if (!candidates.contains(cell) || cell.equals(feet)) continue;
				List<GridPosition> path = new ArrayList<>();
				for (GridPosition at = cell; !at.equals(feet); at = parents.get(at)) path.addFirst(at);
				double gain = apart(cell, x, z) - from;
				if (gain < most - 1.0E-9D || path.stream().anyMatch(at -> refused.test(at) || apart(at, x, z) < from - 0.5D)) continue;
				if (gain > most + 1.0E-9D) paths.clear();
				most = Math.max(most, gain);
				paths.add(path);
			}
			return new Away(paths, most);
		}

		/** No way when there is none, else a shortest way to one of the farthest cells. */
		boolean allows(List<GridPosition> path) {
			if (path == null || paths.isEmpty()) return path == null && paths.isEmpty();
			return paths.contains(path) && paths.stream().allMatch(other -> other.size() >= path.size());
		}

		private static double apart(GridPosition cell, double x, double z) {
			double dx = cell.x() + 0.5D - x, dz = cell.z() + 0.5D - z;
			return Math.sqrt(dx * dx + dz * dz);
		}
	}

	/** A small random ground: floors at different heights, walls, low ceilings, water, ladders, lava, and cells never seen. */
	private static final class Ground implements WalkabilityView {
		private final Map<GridPosition, Cell> cells = new HashMap<>();
		private final Set<GridPosition> flows = new HashSet<>(), noJump = new HashSet<>();
		final GridPosition feet;

		Ground(Random random) {
			int base = 2 + random.nextInt(3), rough = random.nextInt(4), bad = random.nextInt(3);
			for (int x = -REACH; x <= REACH; x++) for (int z = -REACH; z <= REACH; z++) {
				boolean here = x == 0 && z == 0;
				int floor = here || random.nextInt(4) >= rough ? base : Math.max(0, base + random.nextInt(7) - 4);
				for (int y = 0; y <= 9; y++) cells.put(new GridPosition(x, y, z), y < floor ? Cell.BLOCKED : y == floor ? Cell.SAFE_SUPPORT : Cell.CLEAR);
				if (random.nextInt(12) == 0) for (int y = 0; y <= 9; y++) noJump.add(new GridPosition(x, y, z));
				if (here) continue;
				if (random.nextInt(30) < bad) cells.put(new GridPosition(x, floor, z), Cell.HAZARD);
				if (random.nextInt(12) == 0) for (int deep = random.nextInt(3); deep >= 0; deep--) cells.put(new GridPosition(x, Math.max(0, floor - deep), z), Cell.WATER);
				if (random.nextInt(20) == 0) for (int y = floor + 1; y <= floor + 2; y++) cells.put(new GridPosition(x, y, z), Cell.CLIMBABLE);
				if (random.nextInt(12) == 0) cells.put(new GridPosition(x, floor + 1 + random.nextInt(3), z), Cell.BLOCKED);
				if (random.nextInt(25) < bad) cells.remove(new GridPosition(x, floor + random.nextInt(3), z));
				if (random.nextInt(15) < bad) for (int y = floor; y <= floor + 2; y++) flows.add(new GridPosition(x, y, z));
			}
			feet = new GridPosition(0, base + 1, 0);
			if (random.nextInt(8) == 0) cells.put(feet.above(2), Cell.BLOCKED);
			if (random.nextInt(4) == 0) flows.add(feet);
		}

		@Override public Cell cellAt(GridPosition position) { return cells.getOrDefault(position, Cell.UNLOADED); }
		@Override public boolean lavaFlowsInto(GridPosition position) { return flows.contains(position); }
		@Override public boolean canJumpFrom(GridPosition position) { return !noJump.contains(position); }

		private boolean fits(GridPosition cell) {
			Cell kind = cellAt(cell);
			return kind == Cell.CLEAR || kind == Cell.CLIMBABLE;
		}

		/** A body part fits: air, a ladder or water. */
		boolean passes(GridPosition cell) {
			return fits(cell) || cellAt(cell) == Cell.WATER;
		}

		/** On solid ground, on a ladder with room for the head, or in water. */
		boolean stands(GridPosition cell) {
			boolean head = fits(cell.above());
			return switch (cellAt(cell)) {
				case WATER -> passes(cell.above());
				case CLIMBABLE -> head;
				case CLEAR -> head && cellAt(cell.below()) == Cell.SAFE_SUPPORT;
				default -> false;
			};
		}

		/** Where a body in the air here comes down, up to two cells below, else the cell it is in. */
		GridPosition landing(GridPosition cell) {
			if (stands(cell) || !passes(cell.below())) return cell;
			if (stands(cell.below())) return cell.below();
			return stands(cell.below(2)) ? cell.below(2) : cell;
		}

		/** The cells one step away: level, else one up with room to jump, else down at most three through open air. */
		List<GridPosition> stepsFrom(GridPosition from, int maxDrop) {
			List<GridPosition> steps = new ArrayList<>();
			for (int[] side : SIDES) {
				GridPosition level = from.offset(side[0], 0, side[1]), to = null;
				if (stands(level)) to = level;
				else if (stands(level.above()) && passes(from.above(2)) && !noJump.contains(from)) to = level.above();
				else if (passes(level) && passes(level.above())) {
					int fall = 1;
					while (fall < 3 && !stands(level.below(fall)) && passes(level.below(fall))) fall++;
					if (stands(level.below(fall))) to = level.below(fall);
				}
				if (to != null && from.y() - to.y() <= maxDrop && (flows.contains(from) || !flows.contains(to))) steps.add(to);
			}
			return steps;
		}

		/** The fewest steps to every cell in reach, one more step each round. */
		Map<GridPosition, Integer> stepsTo(GridPosition start, int maxSteps, int maxDrop) {
			Map<GridPosition, Integer> steps = new HashMap<>(Map.of(start, 0));
			for (int round = 1; round <= maxSteps; round++) {
				for (GridPosition from : List.copyOf(steps.keySet())) for (GridPosition to : stepsFrom(from, maxDrop)) steps.putIfAbsent(to, round);
			}
			return steps;
		}
	}

	/** The same questions asked for a body, over what it has seen of a stone floor with holes in its memory. */
	private static void verifyBody(EndermanHuntTickVerification.Fixture fixture) throws Exception {
		Random random = new Random(25L);
		int unseen = 0, seenAll = 0, wayIn = 0, other = 0, none = 0;
		for (int scene = 0; scene < 60; scene++) {
			var blocks = fixture.level.blocks;
			blocks.clear();
			int cx = random.nextInt(60) - 30, cz = random.nextInt(60) - 30, floor = 99, blind = random.nextInt(4);
			List<BlockPos> known = new ArrayList<>();
			for (int x = cx - REACH; x <= cx + REACH; x++) for (int z = cz - REACH; z <= cz + REACH; z++) {
				boolean near = Math.abs(x - cx) + Math.abs(z - cz) <= 1;
				blocks.put(new BlockPos(x, floor, z), Blocks.STONE.defaultBlockState());
				if (!near && random.nextInt(8) == 0) blocks.put(new BlockPos(x, floor + 1, z), Blocks.STONE.defaultBlockState());
				for (int y = floor - 1; y <= floor + 4; y++) if (near || random.nextInt(40) >= blind) known.add(new BlockPos(x, y, z));
			}
			fixture.level.time += 5L;
			fixture.move(new Vec3(cx + 0.5D, floor + 1.0D, cz + 0.5D));
			SeenTerrain.forget(fixture.player);
			SeenTerrain.of(fixture.player);
			Object state = EndermanHuntTickVerification.seenTerrainPlayers().get(fixture.player);
			Field memory = state.getClass().getDeclaredField("memory");
			memory.setAccessible(true);
			SeenTerrainLessons.teach(memory.get(state), known, fixture.level::getBlockState, fixture.level.time);
			fixture.level.time++;
			var seen = SeenTerrain.of(fixture.player);
			GridPosition feet = new GridPosition(cx, floor + 1, cz);
			String where = "seen floor " + scene + ", feet " + feet;

			for (int asked = 0; asked < 8; asked++) {
				List<GridPosition> cells = new ArrayList<>();
				for (int count = random.nextInt(3); count >= 0; count--) {
					GridPosition cell = feet.offset(random.nextInt(7) - 3, 0, random.nextInt(7) - 3);
					cells.add(cell);
				}
				boolean missing = cells.stream().anyMatch(cell -> java.util.Arrays.stream(SIDES).anyMatch(side ->
						seen.known(cell.x() + side[0], cell.y(), cell.z() + side[1]) == null || seen.known(cell.x() + side[0], cell.y() - 1, cell.z() + side[1]) == null));
				check(SafeStep.unseenBeside(fixture.player, cells) == missing, () -> where + ": ground beside " + cells + (missing ? " was not all seen" : " was all seen"));
				if (missing) unseen++;
				else seenAll++;
			}

			// The way in is chosen over a farther cell off it.
			WalkabilityView world = SafeStep.knownTerrain(fixture.player);
			Map<GridPosition, GridPosition> parents = SafeStep.reachable(world, feet, 6, 10_000);
			check(SafeStep.reachable(fixture.player, 6, 10_000).equals(parents), () -> where + ": a body's cells are those of what it has seen");
			double x = cx + random.nextDouble() * 9.0D - 4.0D, z = cz + random.nextDouble() * 9.0D - 4.0D;
			List<GridPosition> walked = new ArrayList<>();
			for (GridPosition cell : parents.keySet()) if (random.nextInt(8) == 0) walked.add(cell);
			walked.add(feet.offset(40, 0, 0));
			Set<GridPosition> refused = new HashSet<>();
			for (GridPosition cell : parents.keySet()) if (random.nextInt(6) == 0) refused.add(cell);
			Away along = Away.count(parents, new HashSet<>(walked), feet, x, z, 2.0D, refused::contains);
			Away any = Away.count(parents, parents.keySet(), feet, x, z, 2.0D, refused::contains);
			List<GridPosition> path = SafeStep.awayPath(fixture.player, x, z, 6, 10_000, 2.0D, refused::contains, 3, walked);
			check((along.paths.isEmpty() ? any : along).allows(path), () -> where + ", threat " + x + " " + z + ", came by " + walked + ", not " + refused + ": goes " + path);
			check(any.allows(SafeStep.awayPath(fixture.player, x, z, 6, 10_000, 2.0D, refused::contains, 3)), () -> where + ": with no way in the farthest cell is taken");
			if (path == null) none++;
			else if (along.paths.isEmpty()) other++;
			else wayIn++;

			// Knocked up, the body counts as standing where it lands; on the lip of a block it stands where its feet are.
			int height = 1 + random.nextInt(4);
			var body = (EndermanHuntTickVerification.ForestBody) fixture.player;
			fixture.move(new Vec3(cx + 0.5D, floor + 1.0D + height, cz + 0.5D));
			body.airborne(true);
			check(SafeStep.standing(fixture.player).equals(height <= 2 ? feet : feet.above(height)), () -> where + ": " + height + " up, stands in " + SafeStep.standing(fixture.player));
			body.airborne(false);
			check(SafeStep.standing(fixture.player).equals(feet.above(height)), () -> where + ": a held body stands where it is, not in " + SafeStep.standing(fixture.player));
		}
		check(unseen > 80 && seenAll > 80 && wayIn > 12 && other > 5 && none > 1, "every kind of floor came up: " + unseen + " with unseen ground beside, " + seenAll
				+ " without, " + wayIn + " ways back by the way in, " + other + " others, " + none + " none");
	}

	private static void check(boolean condition, String what) {
		check(condition, () -> what);
	}

	/** The text is made only for a failure: these are asked tens of thousands of times. */
	private static void check(boolean condition, Supplier<String> what) {
		assertions++;
		if (!condition) throw new AssertionError(what.get());
	}
}
