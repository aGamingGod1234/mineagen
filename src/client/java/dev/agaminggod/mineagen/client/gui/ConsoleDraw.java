package dev.agaminggod.mineagen.client.gui;

import dev.agaminggod.mineagen.control.AgentControlPresentation;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;

/** Drawing primitives for the control center, in whole interface pixels. */
public final class ConsoleDraw {
	private ConsoleDraw() {
	}

	public static int guiScale() {
		Minecraft minecraft = Minecraft.getInstance();
		return minecraft == null ? 2 : Math.max(1, minecraft.getWindow().getGuiScale());
	}

	/** One interface pixel is the smallest thing drawn: no thinner lines, no rounded corners. */
	public static void surface(GuiGraphicsExtractor graphics, int x, int y, int width, int height, int color) {
		if (width <= 0 || height <= 0 || (color >>> 24) == 0) return;
		graphics.fill(x, y, x + width, y + height, color);
	}

	/** One interface pixel thick, just inside the bounds; keyboard focus and hollow marks. */
	public static void ring(GuiGraphicsExtractor graphics, int x, int y, int width, int height, int color) {
		if (width <= 0 || height <= 0 || (color >>> 24) == 0) return;
		graphics.fill(x, y, x + width, y + 1, color);
		graphics.fill(x, y + height - 1, x + width, y + height, color);
		graphics.fill(x, y + 1, x + 1, y + height - 1, color);
		graphics.fill(x + width - 1, y + 1, x + width, y + height - 1, color);
	}

	/** Stands out like the game's own buttons: dark around it, light on top and left, darker under its lower edge. */
	public static void button(GuiGraphicsExtractor graphics, int x, int y, int width, int height, int fill, int light, int under) {
		if (width < 4 || height < 6) return;
		graphics.fill(x, y, x + width, y + height, ConsoleTheme.EDGE_DARK);
		graphics.fill(x + 1, y + 1, x + width - 1, y + height - 3, fill);
		graphics.fill(x + 1, y + height - 3, x + width - 1, y + height - 1, under);
		graphics.fill(x + 1, y + 1, x + width - 1, y + 2, light);
		graphics.fill(x + 1, y + 2, x + 2, y + height - 3, light);
	}

	/** Sunk in like a slot or a text box: dark on top and left, light below and right. */
	public static void well(GuiGraphicsExtractor graphics, int x, int y, int width, int height, int fill) {
		if (width < 3 || height < 3) return;
		graphics.fill(x, y, x + width - 1, y + height - 1, ConsoleTheme.EDGE_DARK);
		graphics.fill(x + 1, y + height - 1, x + width, y + height, ConsoleTheme.EDGE_LIGHT);
		graphics.fill(x + width - 1, y + 1, x + width, y + height - 1, ConsoleTheme.EDGE_LIGHT);
		graphics.fill(x + 1, y + 1, x + width - 1, y + height - 1, fill);
	}

	/** The one frame around a screen. */
	public static void frame(GuiGraphicsExtractor graphics, int x, int y, int width, int height) {
		if (width < 8 || height < 8) return;
		int right = x + width, bottom = y + height;
		graphics.fill(x + 1, y, right - 1, bottom, ConsoleTheme.EDGE_DARK);
		graphics.fill(x, y + 1, x + 1, bottom - 1, ConsoleTheme.EDGE_DARK);
		graphics.fill(right - 1, y + 1, right, bottom - 1, ConsoleTheme.EDGE_DARK);
		graphics.fill(x + 1, y + 1, right - 3, y + 2, ConsoleTheme.EDGE_LIGHT);
		graphics.fill(x + 1, y + 2, x + 2, bottom - 3, ConsoleTheme.EDGE_LIGHT);
		graphics.fill(x + 2, y + 2, right - 3, bottom - 3, ConsoleTheme.PANEL);
		graphics.fill(right - 3, y + 1, right - 1, bottom - 1, FRAME_SHADE);
		graphics.fill(x + 1, bottom - 3, right - 3, bottom - 1, FRAME_SHADE);
	}

	private static final int FRAME_SHADE = 0xFF18171B;

	public static void hairline(GuiGraphicsExtractor graphics, int x1, int x2, int y, int color) {
		if (x2 > x1) graphics.fill(x1, y, x2, y + 1, color);
	}

	public static void vhairline(GuiGraphicsExtractor graphics, int x, int y1, int y2, int color) {
		if (y2 > y1) graphics.fill(x, y1, x + 1, y2, color);
	}

	/** The square a state mark is centred in. */
	public static final int STATE_MARK_SIZE = 9;

	/** What the bot is doing, told by shape and colour together. */
	public record StateMark(PixelMark shape, int color) {
	}

	public static StateMark stateMark(AgentControlPresentation.StateCue cue) {
		return switch (cue) {
			case STARTING -> new StateMark(PixelMark.TURNING, ConsoleTheme.MUTED);
			case THINKING -> new StateMark(PixelMark.SPARK, ConsoleTheme.THOUGHT);
			case WORKING -> new StateMark(PixelMark.ARROW, ConsoleTheme.ACCENT);
			case PAUSED -> new StateMark(PixelMark.BARS, ConsoleTheme.MUTED);
			case DONE -> new StateMark(PixelMark.TICK, ConsoleTheme.ACCENT);
			case DEAD -> new StateMark(PixelMark.SKULL, ConsoleTheme.ERROR);
			case READY -> new StateMark(PixelMark.DOT, ConsoleTheme.ACCENT);
			case NEEDS_ATTENTION -> new StateMark(PixelMark.BANG, ConsoleTheme.ERROR);
			case DISCONNECTED, UNKNOWN -> new StateMark(PixelMark.RING, ConsoleTheme.MUTED);
		};
	}

	/** {@code lifecycleState} is an AgentLifecycleState name. */
	public static StateMark stateMark(String lifecycleState) {
		return stateMark(AgentControlPresentation.stateCue(lifecycleState));
	}

	public static void scaledText(GuiGraphicsExtractor graphics, Font font, Component text, float x, float y, float size, int color) {
		graphics.pose().pushMatrix();
		graphics.pose().translate(x, y);
		graphics.pose().scale(size, size);
		graphics.text(font, text, 0, 0, color, true);
		graphics.pose().popMatrix();
	}

	/** The game's font is drawn at 1x and 2x only; any size between breaks its pixels. */
	public static final int TITLE_SIZE = 2;

	public static void title(GuiGraphicsExtractor graphics, Font font, String text, int x, int y, int color) {
		scaledText(graphics, font, ConsoleText.component(text), x, y, TITLE_SIZE, color);
	}

	/** {@code amount} 0 gives {@code from}, 1 gives {@code to}. */
	public static int mix(int from, int to, float amount) {
		float t = Math.clamp(amount, 0F, 1F);
		int a = Math.round(((from >>> 24) & 0xFF) + (((to >>> 24) & 0xFF) - ((from >>> 24) & 0xFF)) * t);
		int r = Math.round(((from >> 16) & 0xFF) + (((to >> 16) & 0xFF) - ((from >> 16) & 0xFF)) * t);
		int g = Math.round(((from >> 8) & 0xFF) + (((to >> 8) & 0xFF) - ((from >> 8) & 0xFF)) * t);
		int b = Math.round((from & 0xFF) + ((to & 0xFF) - (from & 0xFF)) * t);
		return a << 24 | r << 16 | g << 8 | b;
	}

	public static int withAlpha(int color, float alpha) {
		int a = Math.round(((color >>> 24) & 0xFF) * Math.clamp(alpha, 0F, 1F));
		return a << 24 | (color & 0xFFFFFF);
	}
}
