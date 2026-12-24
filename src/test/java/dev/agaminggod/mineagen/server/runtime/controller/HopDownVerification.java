package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.client.navigation.GridPosition;
import dev.agaminggod.mineagen.client.navigation.WalkabilityView;
import java.util.List;
import java.util.Set;

/** A trip at the top of a drop that costs half a heart or a heart, over drawn side views: which it takes, and what it looks at first. */
public final class HopDownVerification {
	private static int assertions;

	private HopDownVerification() {
	}

	public static void main(String[] args) {
		System.out.println("HopDownVerification: " + verify() + " assertions passed");
	}

	public static int verify() {
		assertions = 0;
		takesTheDropOnlyWhenAllowed();
		leavesBadLandings();
		knowsAPit();
		looksOverTheEdgeItCannotSeePast();
		spendsHealthOnce();
		return assertions;
	}

	private static void takesTheDropOnlyWhenAllowed() {
		for (int drop = 1; drop <= 6; drop++) {
			TravelCheckpoints.Checkpoint today = pick(new Side(drop, 3, true, false, 30));
			TravelCheckpoints.Checkpoint hop = pick(new Side(drop, HopDown.MAX_DROP, true, false, 30));
			check((today != null) == (drop <= 3), "today a drop of " + drop + (drop <= 3 ? " is taken" : " ends the way") + ": " + today);
			check((hop != null) == (drop <= 5), "hopping, a drop of " + drop + (drop <= 5 ? " is taken" : " ends the way") + ": " + hop);
			if (drop <= 3) check(today.equals(hop), "a harmless drop is taken as before");
		}
	}

	private static void leavesBadLandings() {
		check(pick(new Side(4, 5, false, false, 30)) == null, "a landing that hurts or gives way is left");
		check(pick(new Side(4, 5, true, true, 30)) == null, "a bottom never seen is no landing");
	}

	private static void knowsAPit() {
		Side pit = new Side(5, 5, true, false, 4), field = new Side(5, 5, true, false, 30);
		check(!HopDown.leadsOn(pit, new TravelCheckpoints.Checkpoint(new GridPosition(3, 59, 0), 5.0D, false)), "a hole of a few cells does not lead on");
		check(HopDown.leadsOn(pit, new TravelCheckpoints.Checkpoint(new GridPosition(3, 59, 0), 0.5D, true)), "unless the target is in it");
		check(HopDown.leadsOn(field, new TravelCheckpoints.Checkpoint(new GridPosition(3, 59, 0), 5.0D, false)), "open ground does");
	}

	private static void looksOverTheEdgeItCannotSeePast() {
		GridPosition feet = new GridPosition(0, 64, 0);
		HopDown.Edge edge = HopDown.pickEdge(new Side(4, 3, true, true, 30), feet, 20.5D, Double.NaN, 0.5D, e -> false);
		check(edge != null && edge.dx() == 1 && edge.from().equals(new GridPosition(1, 64, 0)), "the edge toward the target is looked over: " + edge);
		check(HopDown.pickEdge(new Side(4, 3, true, false, 30), feet, 20.5D, Double.NaN, 0.5D, e -> false) == null, "not one whose bottom is seen");
		check(HopDown.pickEdge(new Side(4, 3, true, true, 30), feet, -20.5D, Double.NaN, 0.5D, e -> false) == null, "nor one that leads away");
		check(HopDown.pickEdge(new Side(4, 3, true, true, 30), feet, -3.5D, 55.0D, 0.5D, e -> false) != null, "unless the target is far below");
		HopDown hop = new HopDown();
		Side side = new Side(4, 3, true, true, 30);
		Set<HopDown.Edge> seen = new java.util.HashSet<>();
		for (HopDown.Edge next; (next = hop.nextEdge(side, feet, 20.5D, Double.NaN, 0.5D)) != null; ) check(seen.add(next), "no edge is looked over twice");
		check(!seen.isEmpty() && seen.size() <= HopDown.MAX_PEEKS, "and only so many: " + seen.size());
	}

	private static void spendsHealthOnce() {
		HopDown hop = new HopDown();
		check(!hop.takes("fall", false, 1.0F), "a fall without a hop is an accident");
		check(hop.mayStart(14.0F, 30.0D) && !hop.mayStart(13.0F, 30.0D), "12 health stay");
		hop.hops();
		check(!hop.takes("mob_attack", true, 1.0F) && !hop.takes("fall", false, 5.0F), "a hit or a deeper fall is not the hop's");
		check(!hop.fell() && hop.takes("fall", false, 2.0F), "the hop's own fall is");
		check(hop.fell() && !hop.fell(), "it ends the leg, once");
		check(!hop.takes("fall", false, 1.0F), "a second fall in the same leg is an accident");
		hop.hops();
		hop.landed();
		check(!hop.takes("fall", false, 1.0F), "and only during the hop");
		for (int i = 0; i < 2; i++) { hop.hops(); check(hop.takes("fall", false, 2.0F), "hop " + i); }
		check(!hop.mayStart(20.0F, 30.0D), "three hearts are all a trip spends");
		HopDown other = new HopDown();
		other.spent(30.0D);
		check(!other.mayStart(20.0F, 29.0D) && other.mayStart(20.0F, 27.0D), "asked again only when the trip is closer");
	}

	private static TravelCheckpoints.Checkpoint pick(Side world) {
		return TravelCheckpoints.walkingPick(world, 0.5D, 64.0D, 0.5D, 20.5D, Double.NaN, 0.5D, 48.0D, cell -> false, List.of());
	}

	private static void check(boolean holds, String what) {
		assertions++;
		if (!holds) throw new AssertionError(what);
	}

	/** Ground at feet height 64 up to x 1, then {@code drop} lower for {@code length} blocks; seven wide, walled in all round. */
	private record Side(int drop, int maxDropBlocks, boolean firm, boolean bottomHidden, int length) implements WalkabilityView {
		@Override public Cell cellAt(GridPosition at) {
			int reach = length < 10 ? 0 : 3;
			if (at.x() < -3 || at.x() > 1 + length || Math.abs(at.z()) > reach) return Cell.SAFE_SUPPORT;
			int floor = at.x() <= 1 ? 64 : 64 - drop;
			if (bottomHidden && at.x() > 1 && at.y() < 62) return Cell.UNLOADED;
			return at.y() >= floor ? Cell.CLEAR : Cell.SAFE_SUPPORT;
		}

		@Override public boolean firmLanding(int x, int y, int z) { return firm; }
	}
}
