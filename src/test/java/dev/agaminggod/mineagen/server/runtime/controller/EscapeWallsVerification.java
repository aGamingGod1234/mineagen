package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.server.runtime.controller.ServerShelterController.Seen;
import java.util.function.Function;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;

/** body.escapeWalls and body.escapeHonest without a server: off means the very same escape; which answers they check, which side closes last, and what a spot takes to close. */
public final class EscapeWallsVerification {
	private static int assertions;

	private EscapeWallsVerification() {
	}

	public static int verify() {
		assertions = 0;
		check(!EscapeWalls.builds() && !EscapeWalls.honest(), "both off by default");
		ServerController ordinary = (player, now) -> ServerController.TickResult.running(0.5D);
		check(EscapeWalls.around(60_000L, 0L, () -> { throw new AssertionError("off asks for no hands"); }, ordinary) == ordinary, "off is the ordinary escape itself");
		check(EscapeWalls.checks("ESCAPED") && EscapeWalls.checks("ESCAPE_EXPOSED") && EscapeWalls.checks("ESCAPE_TIMEOUT"), "all answers about danger are checked");
		for (String own : new String[] {"ESCAPE_NO_WAY", "ESCAPE_BURNING", "HOSTILE_NEAR", "AGENT_DEAD"}) check(!EscapeWalls.checks(own), own + " stays as it is");
		check(EscapeWalls.awayFrom(3.0D, 1.0D) == Direction.EAST && EscapeWalls.awayFrom(-3.0D, 1.0D) == Direction.WEST, "a mob to the west leaves the east side for last");
		check(EscapeWalls.awayFrom(1.0D, 3.0D) == Direction.SOUTH && EscapeWalls.awayFrom(1.0D, -3.0D) == Direction.NORTH, "the same north and south");
		var cells = ServerShelterController.plan(new net.minecraft.core.BlockPos(0, 64, 0), EscapeWalls.awayFrom(3.0D, 0.0D), true, true);
		check(cells.getFirst().at().equals(new net.minecraft.core.BlockPos(-1, 64, 0)), "the side the mob comes from goes up first");
		BlockPos spot = new BlockPos(0, 64, 0);
		check(EscapeWalls.blocks(spot, at -> at.getY() < 64 ? Seen.SOLID : Seen.OPEN) == cells.size() + 1, "a field takes every side, the window, the roof and the block it hangs on");
		check(EscapeWalls.blocks(spot, at -> at.getY() < 64 || at.getX() == 1 || at.getY() > 65 ? Seen.SOLID : Seen.OPEN) == 6, "rock already standing is not built again");
		// A deck three wide (z -1 to 1) over a deep drop: its middle closes, its edge has a side with nothing under it.
		Function<BlockPos, Seen> deck = at -> at.getY() == 63 && Math.abs(at.getZ()) <= 1 ? Seen.SOLID : Seen.OPEN;
		check(EscapeWalls.blocks(spot, deck) == 10 && EscapeWalls.blocks(spot.south(), deck) == -1, "the middle of a narrow bridge, never its edge");
		check(EscapeWalls.blocks(spot, at -> at.getY() < (at.getX() == 1 ? 62 : 64) ? Seen.SOLID : Seen.OPEN) == 12, "a drop of two is footed up");
		check(EscapeWalls.blocks(spot, at -> at.getY() < 64 ? at.getX() == 1 ? Seen.UNKNOWN : Seen.SOLID : Seen.OPEN) == -1, "ground nobody looked at is not built on");
		check(EscapeWalls.least(spot, at -> at.getY() < 64 ? Seen.UNKNOWN : Seen.OPEN) == 10, "too few blocks is known before looking down");
		check(EscapeWalls.least(spot, at -> at.getY() < 64 && at.getY() > 60 && at.getX() == 0 && at.getZ() == 0 ? Seen.SOLID : Seen.OPEN) == -1, "a lone pillar is no spot, looked at or not");
		check(EscapeWalls.acting(ordinary) == ordinary && EscapeWalls.acting(new EscapeWalls(ordinary, null, 0L, false, true)) == ordinary, "the fire rule looks at the escape itself");
		return assertions;
	}

	private static void check(boolean condition, String message) {
		assertions++;
		if (!condition) throw new AssertionError("EscapeWallsVerification: " + message);
	}
}
