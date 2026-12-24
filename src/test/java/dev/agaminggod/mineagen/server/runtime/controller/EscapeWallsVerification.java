package dev.agaminggod.mineagen.server.runtime.controller;

import net.minecraft.core.Direction;

/** body.escapeWalls without a server: off means the very same escape, which answers it checks, and which side closes last. */
public final class EscapeWallsVerification {
	private static int assertions;

	private EscapeWallsVerification() {
	}

	public static int verify() {
		assertions = 0;
		check(!EscapeWalls.on(), "off by default");
		ServerController ordinary = (player, now) -> ServerController.TickResult.running(0.5D);
		check(EscapeWalls.around(60_000L, 0L, () -> { throw new AssertionError("off asks for no hands"); }, ordinary) == ordinary, "off is the ordinary escape itself");
		check(EscapeWalls.checks("ESCAPED") && EscapeWalls.checks("ESCAPE_EXPOSED"), "both answers about danger are checked");
		for (String own : new String[] {"ESCAPE_NO_WAY", "ESCAPE_BURNING", "ESCAPE_TIMEOUT", "HOSTILE_NEAR", "AGENT_DEAD"}) check(!EscapeWalls.checks(own), own + " stays as it is");
		check(EscapeWalls.awayFrom(3.0D, 1.0D) == Direction.EAST && EscapeWalls.awayFrom(-3.0D, 1.0D) == Direction.WEST, "a mob to the west leaves the east side for last");
		check(EscapeWalls.awayFrom(1.0D, 3.0D) == Direction.SOUTH && EscapeWalls.awayFrom(1.0D, -3.0D) == Direction.NORTH, "the same north and south");
		var cells = ServerShelterController.plan(new net.minecraft.core.BlockPos(0, 64, 0), EscapeWalls.awayFrom(3.0D, 0.0D), true, true);
		check(cells.getFirst().at().equals(new net.minecraft.core.BlockPos(-1, 64, 0)), "the side the mob comes from goes up first");
		check(cells.size() + 1 <= EscapeWalls.BLOCKS, "the blocks asked for close every side, the roof and the window");
		return assertions;
	}

	private static void check(boolean condition, String message) {
		assertions++;
		if (!condition) throw new AssertionError("EscapeWallsVerification: " + message);
	}
}
