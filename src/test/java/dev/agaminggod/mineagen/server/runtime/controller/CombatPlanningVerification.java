package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.client.navigation.GridPosition;
import dev.agaminggod.mineagen.client.navigation.WalkabilityView;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public final class CombatPlanningVerification {
	private static int assertions;

	private CombatPlanningVerification() {
	}

	public static int verify() {
		assertions = 0;
		verifyWeaponChoice();
		verifyBrokenWeaponReselection();
		verifyFightPacing();
		verifyFleeProgress();
		verifyFleeSteering();
		verifyRunRoom();
		verifyDiagonalCornerHazards();
		verifyFollowThrough();
		verifyAnswerHit();
		verifyMultiThreatFlee();
		verifyWater();
		return assertions;
	}

	private static void verifyWeaponChoice() {
		List<CombatPlanning.WeaponCandidate> hotbar = List.of(
				new CombatPlanning.WeaponCandidate(0, 1, 250),
				new CombatPlanning.WeaponCandidate(1, 2, 1561),
				new CombatPlanning.WeaponCandidate(2, 3, 59),
				new CombatPlanning.WeaponCandidate(3, 3, 250),
				new CombatPlanning.WeaponCandidate(4, 0, 0));
		check(CombatPlanning.bestWeaponSlot(hotbar, 0) == 3, "a sword beats an axe, and the more durable sword wins");
		check(CombatPlanning.bestWeaponSlot(List.of(
				new CombatPlanning.WeaponCandidate(0, 2, 250),
				new CombatPlanning.WeaponCandidate(5, 2, 250)), 5) == 5, "an equal weapon keeps the current slot (no visible swap)");
		check(CombatPlanning.bestWeaponSlot(List.of(new CombatPlanning.WeaponCandidate(0, 0, 0)), 6) == 6,
				"with no weapon the current slot is kept");
		check(CombatPlanning.weaponRank(true, false, false) == 3 && CombatPlanning.weaponRank(false, true, false) == 2
				&& CombatPlanning.weaponRank(false, false, true) == 1 && CombatPlanning.weaponRank(false, false, false) == 0,
				"weapon ranks are sword > axe/spear > other tool > none");
	}

	private static void verifyFightPacing() {
		CombatPlanning.FightStep far = CombatPlanning.fightStep(input(8.0D, false, false, 1.0F, true, 0));
		check(far.forward() == 1.0F && far.sprint() && !far.attack(), "a distant target is approached at a sprint");
		CombatPlanning.FightStep charging = CombatPlanning.fightStep(input(2.4D, true, true, 0.5F, true, 0));
		check(!charging.attack() && charging.forward() == 0.0F, "no spam click: hold position until attack strength recharges");
		CombatPlanning.FightStep swing = CombatPlanning.fightStep(input(2.4D, true, true, 0.95F, true, 0));
		check(swing.attack() && swing.backoffTicks() == CombatPlanning.BACKOFF_TICKS, "a full charge in reach and aimed swings once");
		CombatPlanning.FightStep back = CombatPlanning.fightStep(input(2.4D, true, true, 1.0F, true, swing.backoffTicks()));
		check(!back.attack() && back.forward() < 0.0F && back.backoffTicks() == CombatPlanning.BACKOFF_TICKS - 1,
				"after a hit the agent steps back instead of swinging again");
		check(!CombatPlanning.fightStep(input(2.4D, true, false, 1.0F, true, 0)).attack(), "an unaimed view never swings");
		check(!CombatPlanning.fightStep(input(2.4D, true, true, 1.0F, false, 0)).attack(),
				"the swing waits until the selected slot is the chosen weapon");
		check(CombatPlanning.fightStep(input(0.8D, true, true, 0.2F, true, 0)).forward() < 0.0F,
				"too close while recharging backs off to the edge of reach");
		check(CombatPlanning.shouldBailOut(6.0F, 6.0F) && !CombatPlanning.shouldBailOut(6.5F, 6.0F)
				&& !CombatPlanning.shouldBailOut(1.0F, null), "only a model-chosen fleeAtHealth ends a fight early");
	}

	private static CombatPlanning.FightInput input(double distance, boolean inReach, boolean aimed, float strength,
			boolean weaponReady, int backoff) {
		return new CombatPlanning.FightInput(distance, CombatPlanning.DEFAULT_FIGHT_RANGE, inReach, aimed, true,
				strength, weaponReady, backoff);
	}

	private static void verifyFleeProgress() {
		CombatPlanning.FleeProgress closing = new CombatPlanning.FleeProgress(8.0D);
		CombatPlanning.FleeProgress.Outcome outcome = CombatPlanning.FleeProgress.Outcome.RUNNING;
		for (int tick = 0; tick < 30; tick++) outcome = closing.observe(12.0D - tick * 0.1D, true);
		check(outcome == CombatPlanning.FleeProgress.Outcome.RUNNING,
				"beyond the distance but a chaser still gaining keeps the flee running (no run-then-stop)");
		CombatPlanning.FleeProgress escaping = new CombatPlanning.FleeProgress(8.0D);
		outcome = CombatPlanning.FleeProgress.Outcome.RUNNING;
		int ticks = 0;
		for (double distance = 3.0D; outcome == CombatPlanning.FleeProgress.Outcome.RUNNING && ticks < 200; distance += 0.25D, ticks++) {
			outcome = escaping.observe(distance, true);
		}
		check(outcome == CombatPlanning.FleeProgress.Outcome.ESCAPED, "opening distance past the request escapes");
		CombatPlanning.FleeProgress lost = new CombatPlanning.FleeProgress(10.0D);
		outcome = CombatPlanning.FleeProgress.Outcome.RUNNING;
		for (int tick = 0; tick < CombatPlanning.LOST_TICKS; tick++) outcome = lost.observe(6.0D, false);
		check(outcome == CombatPlanning.FleeProgress.Outcome.LOST, "a chaser without target or sight for a second has lost the agent");
		CombatPlanning.FleeProgress nearby = new CombatPlanning.FleeProgress(10.0D);
		for (int tick = 0; tick < 40; tick++) outcome = nearby.observe(3.0D, false);
		check(outcome == CombatPlanning.FleeProgress.Outcome.RUNNING, "an unaware mob right beside the agent does not end the flee");
	}

	/** A diagonal step sweeps the body through both corner columns, so fire there is not "clear". */
	private static void verifyDiagonalCornerHazards() {
		GridPosition feet = new GridPosition(0, 64, 0);
		for (int[] fire : new int[][] {{1, 0}, {0, 1}}) {
			WalkabilityView corner = position -> {
				if (position.y() == 64 && position.x() == fire[0] && position.z() == fire[1]) return WalkabilityView.Cell.HAZARD;
				return position.y() == 63 ? WalkabilityView.Cell.SAFE_SUPPORT : WalkabilityView.Cell.CLEAR;
			};
			check(!CombatPlanning.canStep(corner, feet, -45.0F),
					"a -45 degree step past fire at " + fire[0] + "," + fire[1] + " is not certified clear");
			CombatPlanning.Refusal refusal = CombatPlanning.refusal(corner, feet, -45.0F);
			check(refusal != null && refusal.kind() == CombatPlanning.RefusalKind.HAZARD
					&& refusal.at().x() == fire[0] && refusal.at().z() == fire[1], "the refusal names the corner hazard");
			check(CombatPlanning.canStep(corner, feet, 0.0F) || fire[1] == 1, "a straight step beside the corner stays usable");
		}
		WalkabilityView open = position -> position.y() == 63 ? WalkabilityView.Cell.SAFE_SUPPORT : WalkabilityView.Cell.CLEAR;
		check(CombatPlanning.canStep(open, feet, -45.0F) && CombatPlanning.canStep(open, feet, 45.0F), "clear diagonals stay usable");
	}

	private static void verifyRunRoom() {
		GridPosition feet = new GridPosition(0, 64, 0);
		List<double[]> zombie = List.<double[]>of(new double[] {6.5D, 0.5D});
		// A 3-wide bridge (z -1..1) over lava that ends 4 blocks behind the body (x -4), the chaser 6 ahead.
		WalkabilityView bridge = position -> {
			boolean deck = position.x() >= -4 && position.x() <= 22 && Math.abs(position.z()) <= 1;
			if (position.y() == 63) return deck ? WalkabilityView.Cell.SAFE_SUPPORT : WalkabilityView.Cell.CLEAR;
			if (position.y() < 58) return WalkabilityView.Cell.HAZARD;
			return WalkabilityView.Cell.CLEAR;
		};
		CombatPlanning.RunRoom end = CombatPlanning.runRoom(bridge, feet, zombie);
		check(!end.unseen() && end.gain() < CombatPlanning.DEAD_END_GAIN && end.deadEnd(14.0D),
				"a bridge ending 4 blocks behind the body is a dead end (gain " + end.gain() + ")");
		// A 2-wide corridor in rock with its back wall 3 blocks behind.
		WalkabilityView corridor = position -> {
			boolean column = position.x() >= -3 && position.x() <= 22 && position.z() >= 0 && position.z() <= 1;
			if (column && position.y() == 63) return WalkabilityView.Cell.SAFE_SUPPORT;
			return column && position.y() >= 64 && position.y() <= 66 ? WalkabilityView.Cell.CLEAR : WalkabilityView.Cell.BLOCKED;
		};
		// A reflex run along that bridge: its end 5 cells west is past 4 cells of floor; 5 cells reach it; east runs on.
		check(!CombatPlanning.edgeAhead(bridge, feet, 90.0F, 4) && CombatPlanning.edgeAhead(bridge, feet, 90.0F, 5)
				&& !CombatPlanning.edgeAhead(bridge, feet, -90.0F, 6), "a run sees the bridge's end over lava only within its cells");
		check(CombatPlanning.edgeAhead(bridge, feet, 45.0F, 4), "a diagonal run off a 3-wide bridge meets its side within 4 cells");
		check(!CombatPlanning.edgeAhead(corridor, feet, 90.0F, 6), "a back wall is no edge: the run stops at it, not over it");
		// The same bridge seen only at deck level: past its end the eye never saw down to the lava.
		WalkabilityView darkDrop = position -> {
			if (position.y() > 63) return WalkabilityView.Cell.CLEAR;
			boolean deck = position.y() == 63 && position.x() >= -4 && Math.abs(position.z()) <= 1;
			return deck ? WalkabilityView.Cell.SAFE_SUPPORT : WalkabilityView.Cell.UNLOADED;
		};
		check(CombatPlanning.edgeAhead(darkDrop, feet, 90.0F, 5) && !CombatPlanning.edgeAhead(darkDrop, feet, 90.0F, 4),
				"a drop whose bottom the eye has not seen is an edge, at the same cell as a seen one");
		// One block down onto seen floor (stairs) is floor, not an edge.
		WalkabilityView steps = position -> {
			int top = position.x() < -2 ? 62 : 63;
			if (position.y() == top) return WalkabilityView.Cell.SAFE_SUPPORT;
			return position.y() > top ? WalkabilityView.Cell.CLEAR : WalkabilityView.Cell.BLOCKED;
		};
		check(!CombatPlanning.edgeAhead(steps, feet, 90.0F, 6), "a seen step down onto floor is no edge");
		WalkabilityView behind = position -> position.x() < 0 ? WalkabilityView.Cell.UNLOADED
				: position.y() == 63 ? WalkabilityView.Cell.SAFE_SUPPORT : WalkabilityView.Cell.CLEAR;
		check(!CombatPlanning.edgeAhead(behind, feet, 90.0F, 4), "ground never seen at all (behind the body) is no edge yet");
		// A walk back west along the bridge to its end stops with 4 cells of floor ahead; one along the corridor to its wall does not.
		List<GridPosition> west = List.of(new GridPosition(-1, 64, 0), new GridPosition(-2, 64, 0), new GridPosition(-3, 64, 0), new GridPosition(-4, 64, 0));
		List<GridPosition> cut = CombatPlanning.shortOfEdge(bridge, feet, west, 4);
		check(cut == null, "a walk back that only nears the bridge's end is no walk at all: every cell has the end within 4 (" + cut + ")");
		check(CombatPlanning.shortOfEdge(bridge, new GridPosition(6, 64, 0), List.of(new GridPosition(4, 64, 0), new GridPosition(2, 64, 0),
				new GridPosition(0, 64, 0), new GridPosition(-2, 64, 0), new GridPosition(-4, 64, 0)), 4).getLast().x() == 0,
				"a walk back to the bridge's end stops at the last cell with 4 cells of floor ahead");
		check(CombatPlanning.shortOfEdge(corridor, feet, List.of(new GridPosition(-1, 64, 0), new GridPosition(-2, 64, 0), new GridPosition(-3, 64, 0)), 4).size() == 3,
				"a walk back to a wall keeps all its cells");
		CombatPlanning.RunRoom back = CombatPlanning.runRoom(corridor, feet, zombie);
		check(back.deadEnd(14.0D), "a corridor whose back wall stands 3 blocks behind is a dead end (gain " + back.gain() + ")");
		WalkabilityView open = position -> position.y() == 63 ? WalkabilityView.Cell.SAFE_SUPPORT : WalkabilityView.Cell.CLEAR;
		CombatPlanning.RunRoom field = CombatPlanning.runRoom(open, feet, zombie);
		check(!field.deadEnd(14.0D) && field.gain() >= CombatPlanning.DEAD_END_GAIN, "open ground is room to run (gain " + field.gain() + ")");
		// The same bridge, but the ground past x -2 never seen: it may lead on, so it is no dead end.
		WalkabilityView half = position -> position.x() < -2 ? WalkabilityView.Cell.UNLOADED : bridge.cellAt(position);
		CombatPlanning.RunRoom unknown = CombatPlanning.runRoom(half, feet, zombie);
		check(unknown.unseen() && !unknown.deadEnd(14.0D), "unseen ground behind is not called a dead end");
		check(!end.deadEnd(1.5D) || end.gain() < 1.5D, "a flee that needs less than the room left is no dead end");
		// The corridor with one feet cell 2 blocks toward the chaser never seen: the run may not go that way, so the back
		// wall still makes it a dead end.
		WalkabilityView ahead = position -> position.x() == 2 && position.z() == 0 && position.y() == 64 ? WalkabilityView.Cell.UNLOADED : corridor.cellAt(position);
		check(CombatPlanning.runRoom(ahead, feet, zombie).deadEnd(14.0D), "unseen ground toward the chaser does not open a dead end");
		// The corridor's feet cells past x -2 seen clear, its headroom there not yet seen: a way that may go on.
		WalkabilityView lowView = position -> position.x() < -2 && position.y() >= 65 ? WalkabilityView.Cell.UNLOADED
				: position.x() < -2 && position.y() == 64 && position.z() >= 0 && position.z() <= 1 ? WalkabilityView.Cell.CLEAR
				: position.x() < -2 && position.y() == 63 && position.z() >= 0 && position.z() <= 1 ? WalkabilityView.Cell.SAFE_SUPPORT
				: corridor.cellAt(position);
		check(!CombatPlanning.runRoom(lowView, feet, zombie).deadEnd(14.0D), "clear feet under unseen headroom is not called a dead end");
		// A one-wide diagonal bridge (deck at x == z) over lava running away from a chaser at (4.5, 4.5): room to run.
		WalkabilityView diagonal = position -> {
			if (position.y() == 63) return position.x() == position.z() && position.x() >= -20 && position.x() <= 6 ? WalkabilityView.Cell.SAFE_SUPPORT : WalkabilityView.Cell.CLEAR;
			if (position.y() < 58) return WalkabilityView.Cell.HAZARD;
			return WalkabilityView.Cell.CLEAR;
		};
		check(!CombatPlanning.runRoom(diagonal, feet, List.<double[]>of(new double[] {4.5D, 4.5D})).deadEnd(14.0D), "a diagonal bridge running on is room to run");
		// The bridge with nothing below its deck ever seen: a drop into the unseen is no way on, so still a dead end.
		WalkabilityView unseenSides = position -> position.y() < 63 || position.y() == 63 && bridge.cellAt(position) != WalkabilityView.Cell.SAFE_SUPPORT
				? WalkabilityView.Cell.UNLOADED : bridge.cellAt(position);
		check(CombatPlanning.runRoom(unseenSides, feet, zombie).deadEnd(14.0D), "a bridge whose sides drop into unseen ground is still a dead end");
		// A long bridge back the other way is room enough.
		WalkabilityView long_ = position -> {
			boolean deck = position.x() >= -30 && position.x() <= 22 && Math.abs(position.z()) <= 1;
			if (position.y() == 63) return deck ? WalkabilityView.Cell.SAFE_SUPPORT : WalkabilityView.Cell.CLEAR;
			if (position.y() < 58) return WalkabilityView.Cell.HAZARD;
			return WalkabilityView.Cell.CLEAR;
		};
		check(!CombatPlanning.runRoom(long_, feet, zombie).deadEnd(14.0D), "a long bridge behind is room to run");
	}

	private static void verifyFleeSteering() {
		// Flat floor at y=63 with a wall straight south (+z) of the agent: fleeing south must detour.
		Set<GridPosition> walls = new HashSet<>();
		for (int y = 64; y <= 66; y++) for (int x = -1; x <= 1; x++) walls.add(new GridPosition(x, y, 1));
		WalkabilityView world = position -> {
			if (walls.contains(position)) return WalkabilityView.Cell.BLOCKED;
			return position.y() == 63 ? WalkabilityView.Cell.SAFE_SUPPORT : WalkabilityView.Cell.CLEAR;
		};
		GridPosition feet = new GridPosition(0, 64, 0);
		float south = 0.0F;
		CombatPlanning.Heading detour = CombatPlanning.fleeHeading(world, feet, south, null);
		check(detour.clear() && Math.abs(detour.yaw()) >= 60.0F, "a wall straight ahead is steered around");
		WalkabilityView open = position -> position.y() == 63 ? WalkabilityView.Cell.SAFE_SUPPORT : WalkabilityView.Cell.CLEAR;
		check(CombatPlanning.fleeHeading(open, feet, south, null).yaw() == 0.0F, "open ground flees straight away");
		// Steering follows the checked cells' centres, so an off-centre body drifts back onto the column line instead of
		// running into a trunk in the next column.
		float steer = CombatPlanning.fleeSteerYaw(0.9D, 0.5D, feet, south);
		check(steer > 0.0F && steer < 30.0F, "an off-centre body steers back toward the column it checked (yaw " + steer + ")");
		check(Math.abs(CombatPlanning.fleeSteerYaw(0.5D, 0.5D, feet, south)) < 1.0E-3F, "a centred body runs the heading itself");
		float diagonal = CombatPlanning.fleeSteerYaw(0.5D, 0.5D, feet, -45.0F);
		check(Math.abs(diagonal + 45.0F) < 1.0E-3F, "a centred diagonal heading is unchanged (yaw " + diagonal + ")");
		check(CombatPlanning.fleeHeading(open, feet, south, 30.0F).yaw() == 30.0F,
				"a still-valid previous heading within 45 degrees is kept (no dithering)");
		WalkabilityView step = position -> {
			if (position.z() >= 1 && position.y() == 64) return WalkabilityView.Cell.SAFE_SUPPORT;
			return position.y() == 63 ? WalkabilityView.Cell.SAFE_SUPPORT : WalkabilityView.Cell.CLEAR;
		};
		CombatPlanning.Heading up = CombatPlanning.fleeHeading(step, feet, south, null);
		check(up.yaw() == 0.0F && up.jump(), "a one-block step on the flee line is jumped, not avoided");
		WalkabilityView lava = position -> {
			if (position.y() == 63 && position.z() >= 1 && Math.abs(position.x()) <= 1) return WalkabilityView.Cell.HAZARD;
			return position.y() == 63 ? WalkabilityView.Cell.SAFE_SUPPORT : WalkabilityView.Cell.CLEAR;
		};
		check(CombatPlanning.fleeHeading(lava, feet, south, null).yaw() != 0.0F, "the flee never runs onto hazardous ground");
		// A one-block pillar over lava: every heading is a hazard, so the flee reports blocked instead of jumping.
		WalkabilityView pillar = position -> {
			if (position.x() == 0 && position.z() == 0 && position.y() == 63) return WalkabilityView.Cell.SAFE_SUPPORT;
			return position.y() <= 63 ? WalkabilityView.Cell.HAZARD : WalkabilityView.Cell.CLEAR;
		};
		CombatPlanning.Heading boxed = CombatPlanning.fleeHeading(pillar, feet, south, null);
		check(!boxed.clear() && !boxed.jump(), "boxed in on a pillar the flee neither moves nor jumps off");
		check(!CombatPlanning.canStep(pillar, feet, south) && !CombatPlanning.canStep(pillar, feet, 180.0F),
				"a fight on the pillar cannot approach or step back into the hazard");
		// A deep ravine directly behind: stepping back is refused, stepping forward on solid ground is fine.
		WalkabilityView ravine = position -> {
			if (position.z() < 0) return WalkabilityView.Cell.CLEAR;
			return position.y() == 63 ? WalkabilityView.Cell.SAFE_SUPPORT : WalkabilityView.Cell.CLEAR;
		};
		check(CombatPlanning.canStep(ravine, feet, south) && !CombatPlanning.canStep(ravine, feet, 180.0F),
				"a step back toward a deep drop is refused while the approach stays allowed");
		// A crouch-only gap is not walkable for flee/fight, which never crouch.
		WalkabilityView crouch = new WalkabilityView() {
			@Override public Cell cellAt(GridPosition position) {
				return position.y() == 63 ? Cell.SAFE_SUPPORT : Cell.CLEAR;
			}
			@Override public dev.agaminggod.mineagen.client.navigation.TraversalType traversalAt(GridPosition position) {
				return position.z() >= 1 ? dev.agaminggod.mineagen.client.navigation.TraversalType.CROUCH
						: WalkabilityView.super.traversalAt(position);
			}
		};
		check(!CombatPlanning.canStep(crouch, feet, south), "a crouch-only passage is not a flee route");
		check(CombatPlanning.alignedForward(1.0F, 0.0F) == 1.0F && CombatPlanning.alignedForward(1.0F, 120.0F) == 0.0F
				&& Math.abs(CombatPlanning.alignedForward(1.0F, 60.0F) - 0.5F) < 1.0E-4F,
				"movement waits for the turn: none while facing 90+ degrees away from the target");
		check(Math.abs(CombatPlanning.yawToward(0.0D, 0.0D, 0.0D, 5.0D)) < 1.0E-4F
				&& Math.abs(CombatPlanning.yawToward(0.0D, 0.0D, -5.0D, 0.0D) - 90.0F) < 1.0E-4F,
				"yaw uses the Minecraft convention (+z is 0, -x is 90)");
	}

	private static void verifyFollowThrough() {
		// Zombie 1 died while zombie 2 was already hitting the agent and a creeper stood nearby.
		List<CombatPlanning.AttackerCandidate> afterKill = List.of(
				new CombatPlanning.AttackerCandidate(5.0D, false, false, false),
				new CombatPlanning.AttackerCandidate(2.0D, true, false, true),
				new CombatPlanning.AttackerCandidate(3.5D, false, true, false),
				new CombatPlanning.AttackerCandidate(2.8D, true, false, false));
		check(CombatPlanning.nextAttacker(afterKill) == 3, "follow-through picks the nearest mob already attacking the agent");
		check(CombatPlanning.nextAttacker(List.of(new CombatPlanning.AttackerCandidate(3.5D, false, true, false))) == 0,
				"the mob that just hurt the agent counts as attacking even before it re-targets");
		check(CombatPlanning.nextAttacker(List.of(new CombatPlanning.AttackerCandidate(4.0D, false, false, false))) < 0,
				"a hostile that is not attacking is never engaged (follow-through starts no new fight)");
		check(CombatPlanning.nextAttacker(List.of(new CombatPlanning.AttackerCandidate(2.0D, true, true, true))) < 0,
				"a creeper is reported back to the model, never chased into melee");
		check(CombatPlanning.nextAttacker(List.of(new CombatPlanning.AttackerCandidate(CombatPlanning.THREAT_RANGE + 1.0D, true, false, false))) < 0,
				"an attacker beyond the threat range is left for the model");
		check(CombatPlanning.nextAttacker(List.of()) < 0, "with no attackers left the fight ends");
	}

	private static void verifyAnswerHit() {
		check(CombatPlanning.answerHit(true, true, true, false, false, false), "a fresh hit from sword reach while the target is out of reach turns the fight");
		check(CombatPlanning.answerHit(true, true, true, false, true, false), "a fresh hit from reach while the target in reach is not hitting turns the fight");
		check(!CombatPlanning.answerHit(true, true, true, false, true, true), "the target in reach and still hitting keeps the fight on it");
		check(!CombatPlanning.answerHit(false, true, true, false, false, false), "an old hit does not turn the fight");
		check(!CombatPlanning.answerHit(true, false, true, false, false, false), "an attacker out of reach is never chased (a shooter, a mob across a drop)");
		check(!CombatPlanning.answerHit(true, true, false, false, false, false), "an attacker out of view is not swung at");
		check(!CombatPlanning.answerHit(true, true, true, true, false, false), "a creeper or a player is left to the model or a back-off");
	}

	private static void verifyMultiThreatFlee() {
		CombatPlanning.FleeThreat zombie = new CombatPlanning.FleeThreat(0.0D, 3.0D, 3.0D, false, false, true);
		CombatPlanning.FleeThreat creeper = new CombatPlanning.FleeThreat(6.0D, 0.0D, 6.0D, true, false, true);
		Float alone = CombatPlanning.fleeAwayYaw(List.of(zombie));
		check(alone != null && Math.abs(Math.abs(alone) - 180.0F) < 1.0E-3F, "one threat: straight away (unchanged single-target flee)");
		Float both = CombatPlanning.fleeAwayYaw(List.of(zombie, creeper));
		check(both != null && both > 90.0F && both < 180.0F, "two threats: the flee heads away from both at once");
		CombatPlanning.FleeThreat swelling = new CombatPlanning.FleeThreat(6.0D, 0.0D, 6.0D, true, true, true);
		Float fromSwelling = CombatPlanning.fleeAwayYaw(List.of(zombie, swelling));
		check(fromSwelling != null && both != null && fromSwelling < both, "a swelling creeper pulls the heading further away from it");
		check(CombatPlanning.fleeWeight(swelling) > CombatPlanning.fleeWeight(creeper)
				&& CombatPlanning.fleeWeight(creeper) > CombatPlanning.fleeWeight(new CombatPlanning.FleeThreat(6.0D, 0.0D, 6.0D, false, false, true)),
				"swelling creeper > creeper > zombie at the same distance");
		Float surrounded = CombatPlanning.fleeAwayYaw(List.of(
				new CombatPlanning.FleeThreat(0.0D, 3.0D, 3.0D, false, false, true),
				new CombatPlanning.FleeThreat(0.0D, -3.0D, 3.0D, false, false, true)));
		check(surrounded != null, "evenly surrounded still yields a heading (away from the heaviest threat)");
		check(CombatPlanning.fleeAwayYaw(List.of(new CombatPlanning.FleeThreat(0.0D, 0.0D, 2.0D, false, false, true))) == null,
				"a threat directly overhead gives no horizontal away direction");

		// Escape: the zombie is 16 blocks away and not closing, but the creeper the agent ran into is 5 blocks away.
		check(CombatPlanning.escapeBlocker(List.of(new CombatPlanning.FleeThreat(5.0D, 0.0D, 5.0D, true, false, false)), 10.0D) == 0,
				"never escaped while a creeper is within blast range, even a creeper that is not approaching");
		check(CombatPlanning.escapeBlocker(List.of(new CombatPlanning.FleeThreat(8.0D, 0.0D, 8.0D, true, false, false)), 10.0D) < 0,
				"a creeper beyond 7 blocks that is not closing does not block the escape");
		check(CombatPlanning.escapeBlocker(List.of(new CombatPlanning.FleeThreat(8.0D, 0.0D, 8.0D, false, false, true)), 10.0D) == 0,
				"another hostile inside the requested distance that is still closing blocks the escape");
		check(CombatPlanning.escapeBlocker(List.of(new CombatPlanning.FleeThreat(12.0D, 0.0D, 12.0D, false, false, true)), 10.0D) < 0,
				"a closing hostile already beyond the requested distance does not block");
		check(CombatPlanning.escapeBlocker(List.of(
				new CombatPlanning.FleeThreat(9.0D, 0.0D, 9.0D, false, false, true),
				new CombatPlanning.FleeThreat(6.0D, 0.0D, 6.0D, true, true, true)), 10.0D) == 1,
				"the nearest blocking threat is reported");

		CombatPlanning.ClosingTracker tracker = new CombatPlanning.ClosingTracker();
		boolean closing = false;
		for (int tick = 0; tick <= CombatPlanning.NOT_CLOSING_WINDOW_TICKS; tick++) closing = tracker.observe("zombie", 8.0D);
		check(closing, "a threat is treated as closing until it has been watched for a full window");
		closing = tracker.observe("zombie", 8.0D);
		check(!closing, "a threat holding its distance for half a second is not closing");
		for (int tick = 0; tick <= CombatPlanning.NOT_CLOSING_WINDOW_TICKS; tick++) closing = tracker.observe("zombie", 8.0D - tick * 0.2D);
		check(closing, "a threat gaining ground is closing");
		tracker.retain(Set.of());
		check(tracker.observe("zombie", 8.0D), "a threat that left and returned is watched afresh");
	}

	private static void verifyWater() {
		GridPosition feet = new GridPosition(0, 64, 0);
		float south = 0.0F;
		WalkabilityView lake = position -> {
			boolean inLake = position.z() >= 1 && Math.abs(position.x()) <= 1;
			if (inLake && (position.y() == 63 || position.y() == 62)) return WalkabilityView.Cell.WATER;
			if (position.y() <= 63) return WalkabilityView.Cell.SAFE_SUPPORT;
			return WalkabilityView.Cell.CLEAR;
		};
		check(CombatPlanning.headingCrossesWater(lake, feet, south), "the heading straight into the lake is a swim");
		CombatPlanning.Heading land = CombatPlanning.fleeHeading(lake, feet, south, null);
		check(land.clear() && !CombatPlanning.headingCrossesWater(lake, feet, land.yaw()) && Math.abs(land.yaw()) <= 90.0F,
				"with land within 90 degrees of away the flee stays on land instead of walking into the water");
		check(!CombatPlanning.headingCrossesWater(lake, feet, CombatPlanning.fleeHeading(lake, feet, south, 0.0F).yaw()),
				"a previous heading into the water is dropped for a land heading");
		// Water on every side except straight back: costed, not blocked, so the flee still swims away.
		WalkabilityView shore = position -> {
			boolean water = position.z() >= 0 && !(position.x() == 0 && position.z() == 0);
			if (water && (position.y() == 63 || position.y() == 62)) return WalkabilityView.Cell.WATER;
			if (position.y() <= 63) return WalkabilityView.Cell.SAFE_SUPPORT;
			return WalkabilityView.Cell.CLEAR;
		};
		CombatPlanning.Heading swim = CombatPlanning.fleeHeading(shore, feet, south, null);
		check(swim.clear() && swim.yaw() == 0.0F, "deep water straight away beats running back toward the threat");
		CombatPlanning.Heading wary = CombatPlanning.fleeHeading(shore, feet, south, null,
				SwimPlanning.AQUATIC_THREAT_WATER_PENALTY_DEGREES);
		check(wary.clear() && !CombatPlanning.headingCrossesWater(shore, feet, wary.yaw()),
				"with a drowned among the threats any land heading beats the water");
		// Submerged: every cell around is water. Swimming is passable (no FLEE_BLOCKED, fight can approach).
		WalkabilityView deep = position -> position.y() <= 70 && position.y() > 55
				? WalkabilityView.Cell.WATER : position.y() <= 55 ? WalkabilityView.Cell.SAFE_SUPPORT : WalkabilityView.Cell.CLEAR;
		GridPosition submerged = new GridPosition(0, 60, 0);
		check(CombatPlanning.fleeHeading(deep, submerged, south, null).clear(), "a submerged agent can still flee by swimming");
		check(CombatPlanning.canStep(deep, submerged, south) && CombatPlanning.canStep(deep, submerged, 180.0F),
				"a submerged fight can approach and back off by swimming");
		WalkabilityView lavaLake = position -> position.y() == 63 && position.z() >= 1
				? WalkabilityView.Cell.HAZARD : position.y() <= 63 ? WalkabilityView.Cell.SAFE_SUPPORT : WalkabilityView.Cell.CLEAR;
		check(CombatPlanning.fleeHeading(lavaLake, feet, south, null).yaw() != 0.0F, "water rules never make lava passable");

		// Executed swimming (the model chose the movement; this only makes it work in water).
		check(SwimPlanning.swimSprint(true, true, 1.0F, 20) && !SwimPlanning.swimSprint(true, false, 1.0F, 20)
				&& !SwimPlanning.swimSprint(true, true, 0.0F, 20) && !SwimPlanning.swimSprint(true, true, 1.0F, 6),
				"sprint-swim only while submerged, moving forward and fed");
		check(SwimPlanning.swimPitch(true, true, 0.0F) < 0.0F && SwimPlanning.swimPitch(true, false, 7.0F) == 7.0F,
				"a submerged agent looks up to surface; at the surface the requested pitch stays");
		check(SwimPlanning.fightJump(true, 0.0D) && SwimPlanning.fightJump(true, 2.0D) && !SwimPlanning.fightJump(true, -3.0D)
				&& !SwimPlanning.fightJump(false, 2.0D), "a water fight stays afloat unless the target is clearly below");
		check(SwimPlanning.unreachableTicks(true, ServerFightController.UNREACHABLE_TICKS) > ServerFightController.UNREACHABLE_TICKS
				&& SwimPlanning.unreachableTicks(false, ServerFightController.UNREACHABLE_TICKS) == ServerFightController.UNREACHABLE_TICKS,
				"TARGET_UNREACHABLE after a fair swim attempt only when the agent itself swims; otherwise 5 s");
		check(SwimPlanning.floatJump(true, false, false) && SwimPlanning.floatJump(true, true, true)
				&& !SwimPlanning.floatJump(true, true, false) && !SwimPlanning.floatJump(false, false, false),
				"jump is held to rise or float, never while standing in one-deep or waterlogged blocks (no hopping)");

		SwimPlanning.ColumnView lakeAbove = (x, y, z) -> y >= 64 ? SwimPlanning.Cell.OPEN : SwimPlanning.Cell.WATER;
		SwimPlanning.Surface straightUp = SwimPlanning.nearestSurface(lakeAbove, 0, 60, 0);
		check(straightUp != null && straightUp.x() == 0 && straightUp.z() == 0 && straightUp.openY() == 64,
				"open water above: rise straight up");
		SwimPlanning.ColumnView iceSheet = (x, y, z) -> y >= 65 ? SwimPlanning.Cell.OPEN
				: y == 64 && Math.abs(x) <= 3 ? SwimPlanning.Cell.SOLID : y == 64 ? SwimPlanning.Cell.OPEN : SwimPlanning.Cell.WATER;
		SwimPlanning.Surface hole = SwimPlanning.nearestSurface(iceSheet, 0, 60, 0);
		check(hole != null && Math.abs(hole.x()) == 4, "under an ice sheet or overhang it heads for the nearest open column");
		SwimPlanning.ColumnView sealed = (x, y, z) -> y >= 62 ? SwimPlanning.Cell.SOLID : SwimPlanning.Cell.WATER;
		check(SwimPlanning.nearestSurface(sealed, 0, 60, 0) == null, "a sealed tunnel has no surface to rise to");

		WalkabilityView bay = position -> {
			if ((position.x() >= 5 || position.x() <= -6) && position.y() <= 63) return WalkabilityView.Cell.SAFE_SUPPORT;
			if (position.y() == 63 || position.y() == 62) return WalkabilityView.Cell.WATER;
			return position.y() < 62 ? WalkabilityView.Cell.SAFE_SUPPORT : WalkabilityView.Cell.CLEAR;
		};
		java.util.List<GridPosition> banks = CombatPlanning.shoreCandidates(bay, new GridPosition(0, 63, 0), 12, 3);
		check(!banks.isEmpty() && banks.get(0).x() == 5 && banks.get(0).z() == 0, "the nearest seen land comes first");
		check(banks.stream().anyMatch(bank -> bank.x() == -6), "a second bank in another direction is listed too, for the model to choose");
		for (int first = 0; first < banks.size(); first++) {
			for (int second = first + 1; second < banks.size(); second++) {
				int dx = banks.get(first).x() - banks.get(second).x();
				int dz = banks.get(first).z() - banks.get(second).z();
				check(dx * dx + dz * dz >= 16, "listed landings are at least 4 blocks apart, not one bank cell by cell");
			}
		}
		check(CombatPlanning.shoreCandidates(deep, submerged, 6, 3).isEmpty(), "open water with no bank in reach lists no land");
		check(SwimPlanning.airSecondsLeft(150) == 7.5D && SwimPlanning.airSecondsLeft(-20) == 0.0D,
				"air seconds count down from 15 s and never go negative");
	}

	private static void verifyBrokenWeaponReselection() {
		int sword = CombatPlanning.weaponRank(true, false, false);
		check(!HotbarWeapons.needsReselection(2, sword), "a fight keeps its chosen slot while the weapon is intact");
		check(HotbarWeapons.needsReselection(2, HotbarWeapons.rank(net.minecraft.world.item.ItemStack.EMPTY)),
				"a fight re-chooses its weapon once the chosen one breaks and leaves the slot empty");
		check(HotbarWeapons.needsReselection(-1, 0), "an unchosen weapon is chosen");
		var keep = HotbarWeapons.Room.KEEP;
		var blocks = HotbarWeapons.Room.BLOCKS;
		check(HotbarWeapons.room(java.util.List.of(keep, HotbarWeapons.Room.EMPTY, blocks, HotbarWeapons.Room.MATERIAL)) == 1, "a sword from the bag takes an empty slot first");
		check(HotbarWeapons.room(java.util.List.of(blocks, HotbarWeapons.Room.MATERIAL, blocks)) == 1, "then plain material, before blocks");
		check(HotbarWeapons.room(java.util.List.of(keep, blocks, blocks, keep)) == 2, "then a spare stack of blocks");
		check(HotbarWeapons.room(java.util.List.of(keep, blocks, keep)) == -1, "the only stack of blocks stays for a wall");
		check(WeakHits.only(null, 100L) && WeakHits.only(99L, 100L), "after a weak mob's blows alone the dig goes on");
		check(!WeakHits.only(100L, 100L) && !WeakHits.only(140L, 100L), "after lava or an arrow it stops");
		check(HotbarWeapons.room(java.util.List.of(keep, keep)) == -1, "food, tools and buckets stay");
	}

	private static void check(boolean condition, String message) {
		if (!condition) throw new AssertionError(message);
		assertions++;
	}
}
