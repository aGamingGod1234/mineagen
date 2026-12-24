package dev.agaminggod.mineagen.client.gui;

/**
 * The control center's first page, from the top: bot tabs standing on the frame, the window on the bot, who it is with its
 * hearts, hotbar and buttons, then what it plans and did, and the task box along the bottom.
 */
public record MissionBoardLayout(
		AgentControlLayout shell,
		AgentControlLayout.Bounds frame,
		AgentControlLayout.Bounds window,
		AgentControlLayout.Bounds who,
		AgentControlLayout.Bounds lower,
		AgentControlLayout.Bounds drawer,
		AgentControlLayout.Bounds taskRow
) {
	/** From the top of the panel to the frame's edge, with the tabs in between. */
	public static final int TABS = 28;
	public static final int PAD = 8;
	public static final int ROW = 20;
	/** Name over state, beside hearts over the hotbar, and a row for what the state says when it is long. */
	public static final int WHO = 44;
	private static final int WHO_GAP = 6;
	private static final int LOWER_GAP = 9;
	/** What the lower part keeps before the window gets its height. */
	static final int LOWER_MINIMUM = 94;
	/** Or this, on a screen where the window would be lost over a few pixels. */
	static final int LOWER_LEAST = 84;
	/** A lower window than this shows nothing worth looking at, so there is none. */
	static final int WINDOW_MINIMUM = 40;
	public static final int DRAWER_MINIMUM = 196;
	public static final int DRAWER_MAXIMUM = 236;

	public static MissionBoardLayout calculate(int width, int height) {
		return calculate(width, height, 0);
	}

	/** Never throws: below the design minimum every region shrinks but stays ordered and inside the frame. */
	public static MissionBoardLayout calculate(int width, int height, int bannerInset) {
		AgentControlLayout shell = AgentControlLayout.calculateBoard(width, height, 0);
		int frameTop = Math.min(shell.panelBottom(), shell.panelTop() + TABS);
		AgentControlLayout.Bounds frame = new AgentControlLayout.Bounds(shell.panelLeft(), frameTop, shell.panelRight(), shell.panelBottom());
		int left = Math.min(shell.panelRight(), shell.panelLeft() + PAD);
		int right = Math.max(left, shell.panelRight() - PAD);
		int top = Math.min(shell.panelBottom(), frameTop + PAD);
		int taskTop = Math.max(top, shell.panelBottom() - PAD + 3 - ROW);
		AgentControlLayout.Bounds task = new AgentControlLayout.Bounds(left, taskTop, right,
				Math.max(taskTop, Math.min(shell.panelBottom(), taskTop + ROW)));
		int bottom = Math.max(top, taskTop - 4);
		int content = bottom - top;
		int windowHeight = Math.clamp(content - WHO_GAP - WHO - LOWER_GAP - LOWER_MINIMUM, 0, content / 2);
		if (windowHeight < WINDOW_MINIMUM) windowHeight = windowHeight >= WINDOW_MINIMUM - (LOWER_MINIMUM - LOWER_LEAST) ? WINDOW_MINIMUM : 0;
		// With a window the message lies over its top; without one it pushes the rest down.
		int start = windowHeight > 0 ? top : Math.min(bottom, top + Math.max(0, bannerInset));
		AgentControlLayout.Bounds window = new AgentControlLayout.Bounds(left, start, right, start + windowHeight);
		int whoTop = Math.min(bottom, window.bottom() + (windowHeight > 0 ? WHO_GAP : 0));
		AgentControlLayout.Bounds who = new AgentControlLayout.Bounds(left, whoTop, right, Math.min(bottom, whoTop + WHO));
		int lowerTop = Math.min(bottom, who.bottom() + LOWER_GAP);
		AgentControlLayout.Bounds lower = new AgentControlLayout.Bounds(left, lowerTop, right, bottom);
		int drawerWidth = Math.min(right - left, Math.clamp((right - left) * 36 / 100, DRAWER_MINIMUM, DRAWER_MAXIMUM));
		int drawerTop = Math.min(bottom, frameTop + 4);
		AgentControlLayout.Bounds drawer = new AgentControlLayout.Bounds(right - drawerWidth, drawerTop, right, bottom);
		return new MissionBoardLayout(shell, frame, window, who, lower, drawer, task);
	}

	/** Where a message lies: over the window's top, or in the space kept above the rest when there is no window. */
	AgentControlLayout.Bounds message(int lines) {
		int top = window.height() > 0 ? window.top() + 1 : frame.top() + PAD;
		int inset = window.height() > 0 ? 1 : 0;
		return new AgentControlLayout.Bounds(window.left() + inset, top, Math.max(window.left() + inset, window.right() - inset),
				top + lines * AgentControlScreen.BANNER_LINE + AgentControlScreen.BANNER_PAD * 2);
	}
}
