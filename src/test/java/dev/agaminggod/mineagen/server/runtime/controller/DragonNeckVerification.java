package dev.agaminggod.mineagen.server.runtime.controller;

import static dev.agaminggod.mineagen.verification.Verify.check;
import dev.agaminggod.mineagen.client.navigation.GridPosition;
import dev.agaminggod.mineagen.client.navigation.PathNode;
import dev.agaminggod.mineagen.client.navigation.TraversalType;
import dev.agaminggod.mineagen.client.navigation.WalkabilityView;
import java.util.List;
import java.util.Set;
import net.minecraft.world.phys.AABB;

/** end.neckStrike: where a body stands, crouches and walks round a landed dragon (boxes as vanilla places them, facing east). */
public final class DragonNeckVerification {
	private DragonNeckVerification() {
	}

	public static void main(String[] arguments) {
		System.out.println("PASS: " + verify() + " dragon neck strike assertions");
	}

	/** Head floor at {@code y}: head 6.5, neck 5.5 and wings 4.5 to each side of a dragon at 0,0. */
	private static List<AABB> dragon(double y) {
		double side = 1.0D + DragonPerchSafety.LOW_SIDE_MARGIN;
		return List.of(new AABB(6.0D, y, -0.5D, 7.0D, y + 1.0D, 0.5D).inflate(side, 1.0D, side),
				new AABB(4.0D, y, -1.5D, 7.0D, y + 3.0D, 1.5D).inflate(side, 1.0D, side),
				new AABB(-2.0D, y + 3.0D, 2.5D, 2.0D, y + 5.0D, 6.5D).inflate(4.0D, 2.0D, 4.0D).move(0.0D, -2.0D, 0.0D),
				new AABB(-2.0D, y + 3.0D, -6.5D, 2.0D, y + 5.0D, -2.5D).inflate(4.0D, 2.0D, 4.0D).move(0.0D, -2.0D, 0.0D));
	}

	public static int verify() {
		int n = 0;
		check(!DragonNeck.on(), "end.neckStrike is off unless asked for");
		n++;
		var none = List.<DragonPerchSafety.Circle>of();
		// The head's floor 2.7 above the feet: 1.7 clear, too low to stand (1.8), room to crouch (1.5).
		var low = new DragonPerchSafety.Zones(dragon(62.7D), none, true, none);
		check(low.crouch(6.5D, 60.0D, 0.0D, 0.0D) && !low.unsafe(6.5D, 60.0D, 0.0D), "under the head a body with no room to stand crouches");
		n++;
		check(low.unsafe(6.5D, 61.0D, 0.0D) && !low.crouch(6.5D, 61.0D, 0.0D, 0.0D), "a block higher there is no room to crouch either");
		n++;
		check(!low.crouch(9.0D, 60.0D, 0.0D, 0.0D) && !low.unsafe(9.0D, 60.0D, 0.0D), "in front of the head a body stands");
		n++;
		check(new DragonPerchSafety.Zones(dragon(62.7D), none).unsafe(6.5D, 60.0D, 0.0D), "with the switch off the same ground stays closed");
		n++;
		var high = new DragonPerchSafety.Zones(dragon(63.2D), none, true, none);
		check(!high.crouch(6.5D, 60.0D, 0.0D, 0.0D) && !high.unsafe(6.5D, 60.0D, 0.0D), "with 2.2 blocks clear it stands under the head");
		n++;
		// Breath: 2.5 beyond the head's middle, radius 5. Beside the neck is clear of it, in front of the head is not.
		var circle = new DragonPerchSafety.Circle(9.0D, 60.0D, 0.0D, 5.0D);
		var breath = new DragonPerchSafety.Zones(dragon(63.2D), List.of(circle), true, none);
		check(breath.unsafe(8.5D, 60.0D, 0.0D) && !breath.unsafe(4.5D, 60.0D, 3.5D), "the breath leaves the ground beside the neck");
		n++;
		AABB neck = new AABB(4.0D, 63.2D, -1.5D, 7.0D, 66.2D, 1.5D), head = new AABB(6.0D, 63.2D, -0.5D, 7.0D, 64.2D, 0.5D);
		GridPosition beside = new GridPosition(4, 60, 3);
		check(!breath.unsafeCell(beside), "a whole cell beside the neck is clear of breath and body");
		n++;
		check(MeleeReach.clearHit(beside, neck, 0.0D, 3.0D, (eye, hit) -> true) && !MeleeReach.clearHit(beside, head, 0.0D, 3.0D, (eye, hit) -> true),
				"from there a sword reaches the neck and not the head");
		n++;
		// The roar announces the breath: that ground is open until it comes, and known.
		var roar = new DragonPerchSafety.Zones(dragon(63.2D), none, true, List.of(circle));
		check(!roar.unsafe(8.5D, 60.0D, 0.0D) && roar.coming(8.5D, 60.0D, 0.0D, 0.0D) && !roar.coming(4.5D, 60.0D, 3.5D, 0.0D), "a roar marks where the breath will lie");
		n++;
		check(DragonNeck.clear(5.3D, 5.0D) && !DragonNeck.clear(5.1D, 5.0D), "clear of a cloud is past its edge");
		n++;
		check(DragonNeck.crosses(way(12, 11, 10, 9, 5), breath::unsafeCell), "a way through the breath is no way");
		n++;
		check(!DragonNeck.crosses(way(20, 18, 16, 15), breath::unsafeCell), "a way round it is");
		n++;
		check(!DragonNeck.crosses(way(13, 14, 15, 16), breath::unsafeCell), "a way out of it is");
		n++;
		// Nothing to hit from in sight: seen ground nearer the neck is worth walking to, ground no nearer is not.
		WalkabilityView flat = cell -> cell.x() <= 12 ? WalkabilityView.Cell.UNLOADED : cell.y() < 60 ? WalkabilityView.Cell.SAFE_SUPPORT : WalkabilityView.Cell.CLEAR;
		Set<GridPosition> goals = DragonNeck.approach(flat, 5.5D, 63, 0.0D, 18.0D, breath::unsafeCell);
		check(!goals.isEmpty() && goals.stream().allMatch(cell -> cell.y() == 60 && cell.x() > 12 && !breath.unsafeCell(cell)), "it walks up to the nearest seen safe ground");
		n++;
		check(DragonNeck.approach(flat, 5.5D, 63, 0.0D, 9.0D, breath::unsafeCell).isEmpty(), "it does not walk for nothing");
		n++;
		int[] reads = {0};
		WalkabilityView open = cell -> { reads[0]++; return cell.y() < 60 ? WalkabilityView.Cell.SAFE_SUPPORT : WalkabilityView.Cell.CLEAR; };
		check(!DragonNeck.approach(open, 5.5D, 63, 0.0D, 30.0D, cell -> false).isEmpty() && reads[0] < 600, "it reads the nearest columns only, not the whole ground round the dragon (" + reads[0] + ")");
		n++;
		// Steps: 2.7 clear under the head at 60 (it crouches), a block lower it stands.
		check(DragonNeck.blockedStep(step(6, 60, 6, 59, TraversalType.DROP_DOWN), low), "a crouched body does not step down a block");
		n++;
		check(!DragonNeck.blockedStep(step(12, 60, 11, 59, TraversalType.DROP_DOWN), low), "clear of the dragon it does");
		n++;
		check(DragonNeck.blockedStep(step(8, 59, 7, 60, TraversalType.JUMP_UP), low), "nor does it jump up under the head");
		n++;
		check(!DragonNeck.blockedStep(step(13, 59, 12, 60, TraversalType.JUMP_UP), low), "clear of the dragon it does");
		n++;
		check(!DragonNeck.blockedStep(way(9, 8, 7, 6), low), "level ground under the head is walked, crouched");
		n++;
		check(high.rises(6.5D, 60.0D, 0.0D, 0.0D) && !high.unsafe(6.5D, 60.0D, 0.0D), "where it stands under the head it does not jump");
		n++;
		check(new DragonPerchSafety.Zones(dragon(65.1D), none, true, none).rises(6.5D, 61.2D, 0.0D, 0.0D) && !new DragonPerchSafety.Zones(dragon(65.1D), none, true, none).rises(6.5D, 60.0D, 0.0D, 0.0D),
				"a jump is judged at a standing body's height");
		n++;
		check(DragonNeck.breathBeside(List.of(circle), 5.5D, 0.0D) && !DragonNeck.breathBeside(List.of(new DragonPerchSafety.Circle(25.0D, 60.0D, 0.0D, 5.0D)), 5.5D, 0.0D),
				"only breath beside the neck is waited out");
		n++;
		return n;
	}

	private static List<PathNode> step(int x, int y, int toX, int toY, TraversalType how) {
		return List.of(new PathNode(new GridPosition(x, y, 0), TraversalType.START), new PathNode(new GridPosition(toX, toY, 0), how));
	}

	private static List<PathNode> way(int... xs) {
		return java.util.Arrays.stream(xs).mapToObj(x -> new PathNode(new GridPosition(x, 60, 0), TraversalType.WALK)).toList();
	}
}
