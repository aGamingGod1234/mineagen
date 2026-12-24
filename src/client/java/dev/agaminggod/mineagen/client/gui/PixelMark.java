package dev.agaminggod.mineagen.client.gui;

import net.minecraft.client.gui.GuiGraphicsExtractor;

/** Small signs drawn pixel by pixel at the size of the game's own letters, so they stay sharp at every interface size. */
public enum PixelMark {
	ARROW("#....", "##...", "###..", "####.", "###..", "##...", "#...."),
	SPARK("...#...", "...#...", "..###..", "#######", "..###..", "...#...", "...#..."),
	BANG("##", "##", "##", "##", "..", "##", "##"),
	BARS("##.##", "##.##", "##.##", "##.##", "##.##", "##.##", "##.##"),
	TICK("......#", ".....##", "#...##.", "##.##..", ".###...", "..#...."),
	DOT(".###.", "#####", "#####", "#####", ".###."),
	RING(".###.", "#...#", "#...#", "#...#", ".###."),
	SKULL(".#####.", "#######", "#..#..#", "#..#..#", "#######", ".#####.", ".#.#.#."),
	TURNING("..###.#", ".#...##", "#...###", "#......", "#.....#", ".#...#.", "..###.."),
	PLUS("...#...", "...#...", "...#...", "#######", "...#...", "...#...", "...#..."),
	KEY(".###...", "#...#..", "#...###", "#...#.#", ".###..."),
	DOWN("#######", ".#####.", "..###..", "...#..."),
	LEFT("...#", "..##", ".###", "####", ".###", "..##", "...#"),
	RIGHT("#...", "##..", "###.", "####", "###.", "##..", "#..."),
	BIN("..###..", "#######", ".......", ".#.#.#.", ".#.#.#.", ".#.#.#.", ".#####."),
	PROMPT("#......", ".#.....", "..#....", ".#.....", "#..####"),
	MAP("###.###", "#.###.#", "#..#..#", "#..#..#", "#..#..#", "#.###.#", "###.###"),
	LIST("#.#####", ".......", "#.#####", ".......", "#.#####"),
	PERSON("..###..", "..###..", "..###..", ".......", ".#####.", "#######", "#######"),
	BACK("..#....", ".##....", "#######", ".##...#", "..#...#", "......#", "..####.");

	private final String[] rows;
	private final int width;

	PixelMark(String... rows) {
		this.rows = rows;
		this.width = rows[0].length();
		for (String row : rows) if (row.length() != width) throw new IllegalStateException(name() + " has uneven rows");
	}

	public int width() {
		return width;
	}

	public int height() {
		return rows.length;
	}

	/** With the shadow the game puts under its letters. */
	public void draw(GuiGraphicsExtractor graphics, int x, int y, int color) {
		pixels(graphics, x + 1, y + 1, (color & 0xFF000000) | (color & 0xFCFCFC) >> 2);
		pixels(graphics, x, y, color);
	}

	/** In the middle of a {@code size} square. */
	public void drawIn(GuiGraphicsExtractor graphics, int x, int y, int size, int color) {
		draw(graphics, x + (size - width) / 2, y + (size - rows.length) / 2, color);
	}

	/** With a dark rim all round, to stay readable on a picture. */
	public void drawRimmed(GuiGraphicsExtractor graphics, int x, int y, int color) {
		for (int dx = -1; dx <= 1; dx++) for (int dy = -1; dy <= 1; dy++) {
			if (dx != 0 || dy != 0) pixels(graphics, x + dx, y + dy, ConsoleTheme.EDGE_DARK);
		}
		pixels(graphics, x, y, color);
	}

	private void pixels(GuiGraphicsExtractor graphics, int x, int y, int color) {
		if ((color >>> 24) == 0) return;
		for (int row = 0; row < rows.length; row++) {
			String line = rows[row];
			int from = line.indexOf('#');
			while (from >= 0) {
				int to = line.indexOf('.', from);
				if (to < 0) to = width;
				graphics.fill(x + from, y + row, x + to, y + row + 1, color);
				from = line.indexOf('#', to);
			}
		}
	}
}
