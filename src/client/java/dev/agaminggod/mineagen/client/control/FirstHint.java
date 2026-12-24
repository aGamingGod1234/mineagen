package dev.agaminggod.mineagen.client.control;

import dev.agaminggod.mineagen.client.compat.McClientCompat;

/** The one line a player gets on joining a world without agents: nothing else in the game names the key. */
final class FirstHint {
	private FirstHint() {
	}

	/** Empty when the world has agents, and for a guest who may only look. */
	static String text(boolean anyAgents, boolean canControl, boolean ownWorld, boolean hardcore, String key) {
		if (anyAgents) return "";
		if (canControl) return "Mineagen: press " + key + " to bring an AI player into this world.";
		return ownWorld ? "Mineagen: an AI player needs cheats on in this world. " + McClientCompat.allowCheats(hardcore) + " Then press " + key + "." : "";
	}
}
