package dev.agaminggod.mineagen.client.gui;

/**
 * Holds widget rebuilds requested during input dispatch: vanilla focuses the clicked widget after the handler returns,
 * so a rebuild inside it would leave focus on a discarded widget. Wrap input in {@link #enter()}/{@link #exit()}.
 */
final class DeferredRebuild {
	private int depth;
	private boolean pending;

	void enter() {
		depth++;
	}

	/** False when the rebuild was queued until the current input finishes. */
	boolean request() {
		if (depth > 0) {
			pending = true;
			return false;
		}
		return true;
	}

	/** True when a rebuild queued during the input should run now. */
	boolean exit() {
		depth = Math.max(0, depth - 1);
		if (depth == 0 && pending) {
			pending = false;
			return true;
		}
		return false;
	}
}
