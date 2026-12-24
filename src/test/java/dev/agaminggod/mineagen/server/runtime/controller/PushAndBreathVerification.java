package dev.agaminggod.mineagen.server.runtime.controller;

import static dev.agaminggod.mineagen.verification.Verify.check;

import dev.agaminggod.mineagen.client.navigation.GridPosition;
import dev.agaminggod.mineagen.client.navigation.WalkabilityView;
import dev.agaminggod.mineagen.client.navigation.WalkabilityView.Cell;
import dev.agaminggod.mineagen.server.perception.WaterAirFacts;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;

/** Would a push from here kill, where is firm ground, and does the swim to air get there: every ground, every direction. */
public final class PushAndBreathVerification {
	private static final int FEET = 64;
	private static int assertions;

	private PushAndBreathVerification() {
	}

	public static int verify() {
		assertions = 0;
		verifyLethalPush();
		verifyFooting();
		verifyInland();
		verifyEdgeClearance();
		verifyBreathingSwim();
		return assertions;
	}

	/**
	 * One column of ground, {@code up} blocks over the feet's cell: '.' floor, '#' wall, 'h' something at head height, 'L' lava
	 * at the feet, '?' never seen, a digit a pit that deep, 'v' no bottom, 'l' lava at the bottom of a pit, 'w' water far
	 * below, 'u' a pit seen two blocks down, 'U' one seen seven blocks down.
	 */
	private static Cell cell(char ground, int up) {
		return switch (ground) {
			case '.' -> up < 0 ? Cell.SAFE_SUPPORT : Cell.CLEAR;
			case '#' -> up < 0 ? Cell.SAFE_SUPPORT : up < 2 ? Cell.BLOCKED : Cell.CLEAR;
			case 'h' -> up < 0 ? Cell.SAFE_SUPPORT : up == 1 ? Cell.BLOCKED : Cell.CLEAR;
			case 'L' -> up < 0 ? Cell.SAFE_SUPPORT : up == 0 ? Cell.HAZARD : Cell.CLEAR;
			case '?' -> Cell.UNLOADED;
			case 'v' -> Cell.CLEAR;
			case 'l' -> up < -3 ? Cell.SAFE_SUPPORT : up == -3 ? Cell.HAZARD : Cell.CLEAR;
			case 'w' -> up < -7 ? Cell.SAFE_SUPPORT : up == -7 ? Cell.WATER : Cell.CLEAR;
			case 'u' -> up < -2 ? Cell.UNLOADED : Cell.CLEAR;
			case 'U' -> up < -7 ? Cell.UNLOADED : Cell.CLEAR;
			default -> up < -(ground - '0') ? Cell.SAFE_SUPPORT : Cell.CLEAR;
		};
	}

	private static final int[] DX = {0, -1, 0, 1}, DZ = {1, 0, -1, 0};

	/** Ground that changes only along one direction: {@code lane} from the first cell beside the body, floor everywhere else. */
	private static WalkabilityView lane(int turn, String lane) {
		return position -> {
			int along = position.x() * DX[turn] + position.z() * DZ[turn];
			return cell(along >= 1 && along <= lane.length() ? lane.charAt(along - 1) : '.', position.y() - FEET);
		};
	}

	private static void push(String lane, boolean lethal) {
		for (int turn = 0; turn < 4; turn++) {
			for (int faced = 0; faced < 4; faced++) {
				boolean told = FightingPosition.lethalPush(lane(turn, lane), 0.5D, 0.5D, FEET, faced * 90.0F);
				check(told == (lethal && faced == turn), "a push toward " + faced * 90 + " with \"" + lane + "\" at " + turn * 90 + " kills: " + told);
				assertions++;
			}
		}
	}

	private static void verifyLethalPush() {
		push("...", false);
		for (String ground : new String[] {"v", "5", "9", "L", "l", "U"}) {
			push(ground, true);
			push(".." + ground, true);
			// A knock carries 3.3 blocks: the fourth cell is out of its reach.
			push("..." + ground, false);
		}
		for (String ground : new String[] {"4", "1", "w", "u", "#", "h", "?"}) push(ground, false);
		// A wall or unseen ground ends the push; a shallow pit does not.
		push("#v", false);
		push("hv", false);
		push("?v", false);
		push("4v", true);
		push("wv", true);
	}

	private static void verifyFooting() {
		for (int turn = 0; turn < 4; turn++) {
			for (String ground : new String[] {".", "#v", "h", "1", "3", "..v"})
				footing(turn, ground, true);
			for (String ground : new String[] {"v", ".v", "4", "L", ".L", "?", ".?"})
				footing(turn, ground, false);
		}
		for (int x = -1; x <= 1; x += 2) for (int z = -1; z <= 1; z += 2) {
			int holeX = x, holeZ = z;
			check(!FightingPosition.footingAround(position -> cell(position.x() == holeX && position.z() == holeZ ? 'v' : '.', position.y() - FEET),
					0.5D, 0.5D, FEET, 2.0D), "a hole at the corner " + x + "," + z + " is no footing");
			assertions++;
		}
	}

	private static void footing(int turn, String lane, boolean firm) {
		check(FightingPosition.footingAround(lane(turn, lane), 0.5D, 0.5D, FEET, 2.0D) == firm, "footing two blocks around, \"" + lane + "\" at " + turn * 90);
		check(FightingPosition.footingAhead(lane(turn, lane), 0.5D + DX[turn] * 0.1D, 0.5D + DZ[turn] * 0.1D, FEET, turn * 90.0F) == firm,
				"footing a step ahead, \"" + lane + "\" at " + turn * 90);
		assertions += 2;
	}

	private static void verifyInland() {
		for (int turn = 0; turn < 4; turn++) {
			int t = turn, side = (turn + 1) % 4;
			inland(position -> cell(position.x() * DX[t] + position.z() * DZ[t] >= 1 ? 'v' : '.', position.y() - FEET), -DX[t], -DZ[t]);
			inland(position -> cell(position.x() * DX[t] + position.z() * DZ[t] >= 1 || position.x() * DX[side] + position.z() * DZ[side] >= 1 ? 'v' : '.',
					position.y() - FEET), -(DX[t] + DX[side]) * Math.sqrt(0.5D), -(DZ[t] + DZ[side]) * Math.sqrt(0.5D));
		}
		check(FightingPosition.inlandFrom(position -> cell(position.x() == 0 && position.z() == 0 ? '.' : 'v', position.y() - FEET), 0.5D, 0.5D, FEET, 1.0D) == null,
				"on a pillar no side is inland");
		check(FightingPosition.inlandFrom(position -> cell('.', position.y() - FEET), 0.5D, 0.5D, FEET, 1.0D) == null, "on open floor there is nothing to leave");
		assertions += 2;
	}

	private static void inland(WalkabilityView world, double x, double z) {
		double[] told = FightingPosition.inlandFrom(world, 0.5D, 0.5D, FEET, 1.0D);
		check(told != null && Math.abs(told[0] - x) < 1.0E-6D && Math.abs(told[1] - z) < 1.0E-6D,
				"straight away from the rim is " + x + "," + z + ", not " + java.util.Arrays.toString(told));
		assertions++;
	}

	private static double clearance(int turn, int from, char ground) {
		return FightingPosition.edgeClearance(position -> cell(position.x() * DX[turn] + position.z() * DZ[turn] >= from ? ground : '.', position.y() - FEET),
				new GridPosition(0, FEET, 0), 8.0D);
	}

	private static void verifyEdgeClearance() {
		for (int turn = 0; turn < 4; turn++) {
			for (char ground : new char[] {'v', '5', 'L', 'l', '?', 'u'}) {
				for (int from : new int[] {1, 3, 7}) {
					double told = clearance(turn, from, ground);
					check(told >= from - 0.5D && told <= from, "'" + ground + "' " + from + " cells away is " + told + " blocks away");
					assertions++;
				}
				check(clearance(turn, 10, ground) == 8.0D, "an edge past the asked distance does not count");
			}
			for (char ground : new char[] {'4', 'w', '#', 'h', '.'}) check(clearance(turn, 2, ground) == 8.0D, "'" + ground + "' is no edge");
			assertions += 11;
		}
		// Between the main directions too.
		for (int x : new int[] {-5, 5}) {
			check(FightingPosition.edgeClearance(position -> cell(position.x() == x && Math.abs(position.z()) == 2 ? 'v' : '.', position.y() - FEET),
					new GridPosition(0, FEET, 0), 8.0D) < 6.5D, "a hole at " + x + ",2 is seen");
			assertions++;
		}
	}

	/** Swims after the target it is given at a swimmer's pace until the swim ends itself. */
	private static ServerController.TickResult swim(SwimPlanning.ColumnView water, Vec3 start, double blocksPerTick) {
		var surface = SwimPlanning.nearestSurface(water, Mth.floor(start.x), Mth.floor(start.y), Mth.floor(start.z));
		check(surface != null, "the pool has air");
		var lookup = new WaterAirFacts.SurfaceLookup(surface, false);
		var breathing = new NavigationBreathing("AIR_RESERVE_REACHED", 60, 9, false, 0L);
		Vec3 eye = start;
		for (int tick = 0; tick < 400; tick++) {
			boolean under = water.at(Mth.floor(eye.x), Mth.floor(eye.y), Mth.floor(eye.z)) == SwimPlanning.Cell.WATER;
			var step = breathing.tick(under, 60, eye, lookup, tick * 50L, 0.0D);
			if (step.result() != null) return step.result();
			check(step.eyeTarget() != null, "a swim under way always has somewhere to go");
			Vec3 way = step.eyeTarget().subtract(eye);
			Vec3 next = way.length() <= blocksPerTick ? step.eyeTarget() : eye.add(way.normalize().scale(blocksPerTick));
			check(water.at(Mth.floor(next.x), Mth.floor(next.y), Mth.floor(next.z)) != SwimPlanning.Cell.SOLID, "the swim never heads into rock: " + next);
			eye = next;
		}
		throw new AssertionError("the swim never ended, at " + eye);
	}

	private static void verifyBreathingSwim() {
		// Rock overhead except a shaft some cells away: along under it, then up.
		for (int turn = 0; turn < 4; turn++) {
			int t = turn;
			SwimPlanning.ColumnView cave = (x, y, z) -> {
				int along = x * DX[t] + z * DZ[t], across = x * DZ[t] - z * DX[t];
				boolean tunnel = across == 0 && along >= 0 && along <= 3 && (y == 59 || y == 60), shaft = across == 0 && along == 3 && y > 60;
				return !tunnel && !shaft ? SwimPlanning.Cell.SOLID : y >= 64 ? SwimPlanning.Cell.OPEN : SwimPlanning.Cell.WATER;
			};
			var out = swim(cave, new Vec3(0.5D, 60.25D, 0.5D), 0.1D);
			check(out.message().contains("Reached breathable air"), "a swimmer gets out through the shaft at " + turn * 90 + ": " + out.message());
			check(swim(cave, new Vec3(0.5D, 60.25D, 0.5D), 0.0D).message().contains("blocked"), "a body that cannot move is told so");
			// 0.3 blocks a second is slow, not stuck: that swim runs out of time instead.
			check(swim(cave, new Vec3(0.5D, 60.25D, 0.5D), 0.015D).message().contains("timed out"), "a slow swim is not called blocked");
			assertions += 3;
		}
		var open = new WaterAirFacts.SurfaceLookup(SwimPlanning.nearestSurface((x, y, z) -> y >= 64 ? SwimPlanning.Cell.OPEN : SwimPlanning.Cell.WATER, 0, 60, 0), false);
		var early = new NavigationBreathing("AIR_RESERVE_REACHED", 60, 9, false, 0L).tick(false, 60, new Vec3(0.5D, 60.25D, 0.5D), open, 50L, 0.0D);
		check(early.result() == null && early.eyeTarget() == null, "eyes out for one tick before any way up is known: wait, no swim");
		var swim = new NavigationBreathing("AIR_RESERVE_REACHED", 60, 9, false, 0L);
		var step = swim.tick(true, 60, new Vec3(0.3D, 60.25D, 0.7D), 1.62D, open, 50L, 0.0D);
		check(step.eyeTarget().x == 0.5D && step.eyeTarget().z == 0.5D, "up through the middle of the cell");
		// Eyes 1.62 over the feet: the target keeps the feet over the floor of the cell below.
		check(step.eyeTarget().y >= 61 - 1 + 1.62D && step.eyeTarget().y < 61 - 1 + 1.62D + 0.02D, "feet just clear of the lower cell's floor: " + step.eyeTarget().y);
		assertions += 3;
	}
}
