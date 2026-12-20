package dev.agaminggod.mineagen.client.pov;

import java.util.List;

/**
 * Which lines the lasting agent-view label in the top-left corner shows. Not the action bar: the server rewrites it
 * with the agent's status every 2.5 s. Free of Minecraft types so it is verified without a client.
 */
public final class PovCornerLabel {
	/** Takes the bound key's name as its argument. */
	public static final String LEAVE_KEY = "hud.mineagen.pov.leave";
	/** For an unbound exit key; its argument is the command's mode word. */
	public static final String LEAVE_COMMAND = "hud.mineagen.pov.leave_command";
	/** Spectate only; takes the sneak key's name as its argument. */
	public static final String LOOK_AROUND = "hud.mineagen.pov.look_around";

	private PovCornerLabel() {
	}

	/** Translation keys, top to bottom; empty without an agent view or while the F3 screen fills the corner. */
	public static List<String> lines(boolean active, boolean takeover, boolean exitKeyUnbound, boolean debugScreenShown) {
		if (!active || debugScreenShown) return List.of();
		String leave = exitKeyUnbound ? LEAVE_COMMAND : LEAVE_KEY;
		// Takeover never free-looks: there the mouse drives the body.
		return takeover ? List.of(leave) : List.of(leave, LOOK_AROUND);
	}

	/** Vanilla draws boss bars 182 GUI px wide, centred at the top. */
	static final int BOSS_BAR_HALF_WIDTH = 91;

	/** Line 0 (the way out) always draws; a further line is dropped where it would cover a boss bar (the dragon's health). */
	public static boolean keep(int index, int right, int screenWidth) {
		return index == 0 || right + 2 <= screenWidth / 2 - BOSS_BAR_HALF_WIDTH;
	}

	/** As in /mineagen spectate exit or /mineagen takeover exit. */
	public static String commandMode(boolean takeover) {
		return takeover ? "takeover" : "spectate";
	}
}
