package dev.agaminggod.mineagen.client.gui;

import java.util.ArrayList;
import java.util.List;

/**
 * Which bots get a tab, and how wide. Up to five keep their names while there is room; from six on only the chosen bot
 * does and the others are faces. Bots that still don't fit are counted on a last tab.
 */
public record BoardTabs(List<Tab> tabs, int hidden, int moreX, int plusX) {
	/** {@code index} is the bot's place in the roster. */
	public record Tab(int index, int x, int width, boolean named) {
	}

	/** Room beside a name for the face, its state mark and the edges. */
	public static final int NAME_EXTRA = 34;
	public static final int FACE = 26;
	public static final int PLUS = 24;
	public static final int MORE = 32;
	public static final int GAP = 2;
	private static final int NAMED_MAXIMUM = 5;

	static BoardTabs calculate(List<Integer> nameWidths, int selected, int left, int right) {
		int count = nameWidths.size();
		int room = Math.max(0, right - left - PLUS);
		int all = 0;
		for (int width : nameWidths) all += width + NAME_EXTRA + GAP;
		if (count <= NAMED_MAXIMUM && all <= room) {
			List<Tab> tabs = new ArrayList<>(count);
			int x = left;
			for (int index = 0; index < count; index++) {
				int width = nameWidths.get(index) + NAME_EXTRA;
				tabs.add(new Tab(index, x, width, true));
				x += width + GAP;
			}
			return new BoardTabs(List.copyOf(tabs), 0, x, x);
		}
		boolean chosen = selected >= 0 && selected < count;
		int named = chosen ? Math.min(nameWidths.get(selected) + NAME_EXTRA, Math.max(FACE, Math.min(room - (count > 1 ? MORE + 2 * GAP : 0), 160))) : 0;
		int faces = chosen ? count - 1 : count;
		int forFaces = room - (chosen ? named + GAP : 0);
		int fit = Math.max(0, forFaces / (FACE + GAP));
		if (fit < faces) fit = Math.max(0, (forFaces - MORE - GAP) / (FACE + GAP));
		int shown = Math.min(faces, fit) + (chosen ? 1 : 0);
		// The chosen bot's tab never leaves the row.
		int first = chosen ? Math.clamp(selected - shown + 1, 0, Math.max(0, count - shown)) : 0;
		List<Tab> tabs = new ArrayList<>(shown);
		int x = left;
		for (int index = first; index < first + shown; index++) {
			int width = index == selected ? named : FACE;
			tabs.add(new Tab(index, x, width, index == selected && named > FACE + 8));
			x += width + GAP;
		}
		int hidden = count - shown;
		return new BoardTabs(List.copyOf(tabs), hidden, x, x + (hidden > 0 ? MORE + GAP : 0));
	}
}
