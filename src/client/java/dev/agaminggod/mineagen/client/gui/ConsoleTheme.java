package dev.agaminggod.mineagen.client.gui;

import java.util.Locale;

/** Shared visual language for every Mineagen screen and HUD. */
public final class ConsoleTheme {
	// Deepslate surfaces with one-pixel edges, as the game's own slots and buttons have. Colour always means something:
	// emerald moves or works, amethyst thinks, lantern is the current step, redstone is trouble, water is the machine.
	// Text colours are audited for contrast in ConsoleThemeVerification.
	public static final int BACKDROP = 0x50000000;
	public static final int PANEL = 0xFF26252B;
	public static final int BUTTON = 0xFF3A3941;
	public static final int BUTTON_HOVER = 0xFF4A4852;
	public static final int BUTTON_INACTIVE = 0xFF2C2B31;
	public static final int NAVIGATION = 0xFF1D1C21;
	public static final int TRACK = 0xFF17161A;
	public static final int SURFACE = 0xFF2B2A30;
	public static final int SURFACE_HOVER = 0xFF3A3941;
	public static final int SURFACE_RAISED = 0xFF3A3941;
	public static final int SURFACE_SELECTED = 0xFF26382B;
	public static final int POPUP = 0xFF26252B;
	public static final int BORDER = 0xFF55535E;
	public static final int HAIRLINE = 0xFF3A3941;
	/** The bevel: light on top and left of what stands out, dark around it; swapped for what is sunk in. */
	public static final int EDGE_LIGHT = 0xFF55535E;
	public static final int EDGE_DARK = 0xFF0E0D10;
	/** Under the lower edge of a button. */
	public static final int BUTTON_UNDER = 0xFF26252B;
	public static final int FOCUS = 0xFFF4F1EA;
	public static final int TEXT = 0xFFF4F1EA;
	public static final int MUTED = 0xFFB4B0B8;
	public static final int SUBTLE = 0xFF8E8A95;
	public static final int ACCENT = 0xFF5FE08C;
	/** Thinking. */
	public static final int THOUGHT = 0xFFCDA8FF;
	public static final int ACCENT_HOVER = 0xFF8BEBAC;
	public static final int ACCENT_INK = 0xFF0C1A11;
	/** The one filled action per page (Send, Create agent). */
	public static final int PRIMARY = 0xFF2F7D3C;
	public static final int PRIMARY_HOVER = 0xFF348542;
	public static final int PRIMARY_LIGHT = 0xFF6CC27A;
	public static final int PRIMARY_UNDER = 0xFF1E5328;
	public static final int PRIMARY_INK = 0xFFFFFFFF;
	public static final int ROSTER_FOCUS = 0xFFCDD0D4;
	public static final int ROSTER_UNAVAILABLE_SURFACE = 0xFF1D1C21;

	public static int stateColor(dev.agaminggod.mineagen.control.AgentControlPresentation.StateTone tone) {
		return switch (tone) {
			case POSITIVE -> SUCCESS;
			case ACTIVE -> ACCENT;
			case PROBLEM -> ERROR;
			case NEUTRAL -> MUTED;
		};
	}
	public static final int SUCCESS = ACCENT;
	public static final int WARNING = 0xFFFFC95E;
	public static final int ERROR = 0xFFFF7A6B;
	public static final int DANGER_SURFACE = 0xFF472A2B;
	public static final int DANGER_HOVER = 0xFF5A3233;
	public static final int DANGER_LIGHT = 0xFF7D4744;
	public static final int DANGER_UNDER = 0xFF2E1B1C;
	public static final int CODEX = 0xFF42D39B;
	public static final int CLAUDE = 0xFFD97757;
	/** Boat is where agents run, not a model: its pill, machine block and sign-in row share this blue. */
	public static final int BOAT = 0xFF7FC4FF;

	private ConsoleTheme() {
	}

	public static int controlOutline(boolean selected, boolean focused, boolean hovered) {
		if (focused) return FOCUS;
		if (selected) return ACCENT;
		return BORDER;
	}

	public static int providerColor(String provider) {
		if (provider == null) return TEXT;
		return switch (provider.toLowerCase(Locale.ROOT)) {
			case "codex" -> CODEX;
			case "claude" -> CLAUDE;
			default -> TEXT;
		};
	}

	public static double contrastRatio(int foreground, int background) {
		double light = luminance(foreground);
		double dark = luminance(background);
		if (light < dark) {
			double swap = light;
			light = dark;
			dark = swap;
		}
		return (light + 0.05D) / (dark + 0.05D);
	}

	private static double luminance(int color) {
		double red = linear((color >> 16) & 0xFF);
		double green = linear((color >> 8) & 0xFF);
		double blue = linear(color & 0xFF);
		return 0.2126D * red + 0.7152D * green + 0.0722D * blue;
	}

	private static double linear(int channel) {
		double value = channel / 255.0D;
		return value <= 0.04045D ? value / 12.92D : Math.pow((value + 0.055D) / 1.055D, 2.4D);
	}
}
