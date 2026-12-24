package dev.agaminggod.mineagen.client.gui;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;

/** Text in the game's own font with its own shadow, at its own size. */
public final class ConsoleText {
	private ConsoleText() {
	}

	public static Component component(String message) {
		return Component.literal(message);
	}

	public static int width(Font font, String message) {
		return font.width(message);
	}

	/** Shortened with "..." to fit; empty when not even one letter does. */
	public static String fit(Font font, String value, int available) {
		if (font.width(value) <= available) return value;
		String kept = atWord(value, font.plainSubstrByWidth(value, Math.max(0, available - font.width("..."))).length());
		return kept.isEmpty() ? "" : kept + "...";
	}

	/** The first {@code length} letters of {@code value} up to the last whole word; a word that takes up more than half of it is cut inside. */
	static String atWord(String value, int length) {
		String kept = value.substring(0, length);
		int space = kept.lastIndexOf(' ');
		if (length < value.length() && value.charAt(length) != ' ' && space * 2 >= length) kept = kept.substring(0, space);
		return kept.replaceFirst("[ ,;:]+$", "");
	}

	public static void text(GuiGraphicsExtractor graphics, Font font, Component message, int x, int y, int color) {
		graphics.text(font, message, x, y, color, true);
	}

	public static void text(GuiGraphicsExtractor graphics, Font font, String message, int x, int y, int color) {
		graphics.text(font, message, x, y, color, true);
	}

	public static void centered(GuiGraphicsExtractor graphics, Font font, String message, int centerX, int y, int color) {
		graphics.text(font, message, centerX - font.width(message) / 2, y, color, true);
	}
}
