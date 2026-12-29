package dev.agaminggod.mineagen.client.gui;

import com.mojang.blaze3d.vertex.VertexConsumer;
import dev.agaminggod.mineagen.client.compat.PlainQuads;
import dev.agaminggod.mineagen.client.mixin.GuiGraphicsExtractorAccessor;
import java.util.stream.IntStream;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import org.joml.Matrix3x2f;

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

	private final int width;
	private final int height;
	/** Left edge, right edge and row of every unbroken run of pixels, one run after the other. */
	private final int[] runs;

	PixelMark(String... rows) {
		this.width = rows[0].length();
		this.height = rows.length;
		IntStream.Builder found = IntStream.builder();
		for (int row = 0; row < height; row++) {
			String line = rows[row];
			if (line.length() != width) throw new IllegalStateException(name() + " has uneven rows");
			for (int from = line.indexOf('#'); from >= 0; ) {
				int to = line.indexOf('.', from);
				if (to < 0) to = width;
				found.add(from).add(to).add(row);
				from = line.indexOf('#', to);
			}
		}
		this.runs = found.build().toArray();
	}

	public int width() {
		return width;
	}

	public int height() {
		return height;
	}

	/** With the shadow the game puts under its letters. */
	public void draw(GuiGraphicsExtractor graphics, int x, int y, int color) {
		if ((color >>> 24) == 0) return;
		int shadow = (color & 0xFF000000) | (color & 0xFCFCFC) >> 2;
		piece(graphics, x, y, 0, (buffer, pose) -> {
			pixels(buffer, pose, x + 1, y + 1, shadow);
			pixels(buffer, pose, x, y, color);
		});
	}

	/** In the middle of a {@code size} square. */
	public void drawIn(GuiGraphicsExtractor graphics, int x, int y, int size, int color) {
		draw(graphics, x + (size - width) / 2, y + (size - height) / 2, color);
	}

	/** With a dark rim all round, to stay readable on a picture. */
	public void drawRimmed(GuiGraphicsExtractor graphics, int x, int y, int color) {
		piece(graphics, x, y, 1, (buffer, pose) -> {
			for (int dx = -1; dx <= 1; dx++) for (int dy = -1; dy <= 1; dy++) {
				if (dx != 0 || dy != 0) pixels(buffer, pose, x + dx, y + dy, ConsoleTheme.EDGE_DARK);
			}
			pixels(buffer, pose, x, y, color);
		});
	}

	private interface Quads {
		void write(VertexConsumer buffer, Matrix3x2f pose);
	}

	/**
	 * Hands the whole sign to the game at once. The game compares every piece with all those before it to find what lies on top of what,
	 * so a sign given run by run (60 to 80 of them) made a page of bots slow. {@code before} is how far it reaches left and up of its place; right and down it is always one.
	 */
	private void piece(GuiGraphicsExtractor graphics, int x, int y, int before, Quads quads) {
		Matrix3x2f pose = new Matrix3x2f(graphics.pose());
		ScreenRectangle limit = graphics.scissorStack.peek();
		ScreenRectangle bounds = new ScreenRectangle(x - before, y - before, width + before + 1, height + before + 1).transformMaxBounds(pose);
		if (limit != null) bounds = limit.intersection(bounds);
		if (bounds == null) return;
		((GuiGraphicsExtractorAccessor) (Object) graphics).mineagen$guiRenderState()
				.addGuiElement(new PlainQuads(limit, bounds, buffer -> quads.write(buffer, pose)));
	}

	/** The corners in the order of the game's own fill. */
	private void pixels(VertexConsumer buffer, Matrix3x2f pose, int x, int y, int color) {
		if ((color >>> 24) == 0) return;
		for (int run = 0; run < runs.length; run += 3) {
			int left = x + runs[run], right = x + runs[run + 1], top = y + runs[run + 2], bottom = top + 1;
			buffer.addVertexWith2DPose(pose, right, bottom).setColor(color);
			buffer.addVertexWith2DPose(pose, right, top).setColor(color);
			buffer.addVertexWith2DPose(pose, left, top).setColor(color);
			buffer.addVertexWith2DPose(pose, left, bottom).setColor(color);
		}
	}
}
