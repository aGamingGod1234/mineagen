package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.client.navigation.GridPosition;
import dev.agaminggod.mineagen.server.Switches;
import java.util.HashSet;
import java.util.Set;
import net.minecraft.core.Direction;

/** The building moves a walk could not do, so it tries another one from there instead of giving up building for good. */
final class OtherMove {
	private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger(OtherMove.class);

	private record Move(GridPosition from, Direction way, TravelBuilder.Kind kind) { }

	/** Failed moves, and moves round the spot where one failed, a whole trip takes before it ends as it did before. */
	static final int MAX_FAILED = 6;
	/** Legs that each arrive but get the trip no closer for this long are pacing: time to dig or build on. */
	static final long PACES_MS = 25_000L;
	private final Set<Move> failed = new HashSet<>();
	private int count;
	private final Set<String> said = new HashSet<>();

	/** Says once per cell in the server log that this piece changes what the walk does here. */
	void acts(GridPosition at, String what) {
		if (said.add(what + at)) LOGGER.info("OTHER_MOVE at={},{},{} {}", at.x(), at.y(), at.z(), what);
	}

	static boolean enabled() { return Switches.get("travel.otherMove"); }

	void failed(GridPosition from, Direction way, TravelBuilder.Kind kind) {
		failed.add(new Move(from, way, kind));
		count++;
	}

	/** A move away from the target counts like a failed one, or the walk could step back and forth. */
	void goesRound(Direction way, Direction[] toward) { if (way != toward[0] && way != toward[1]) count++; }

	boolean spent(GridPosition from, Direction way, TravelBuilder.Kind kind) {
		return failed.contains(new Move(from, way, kind));
	}

	/** Whether building goes on after this refusal: only after a move that failed, and only so many times. */
	boolean goesOn(String refusalCode) { return "BUILD_FAILED".equals(refusalCode) && count < MAX_FAILED; }

	static boolean paces(long sinceCloserMs) { return sinceCloserMs >= PACES_MS; }

	/** The two ways toward the target, and once one of them failed here also the two ways round it. */
	Direction[] ways(GridPosition from, Direction[] toward) {
		boolean stuck = count < MAX_FAILED && failed.stream().anyMatch(move -> move.from().equals(from));
		return stuck ? new Direction[] {toward[0], toward[1], toward[1].getOpposite(), toward[0].getOpposite()} : toward;
	}
}
