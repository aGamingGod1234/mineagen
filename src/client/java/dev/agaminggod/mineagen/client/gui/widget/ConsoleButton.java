package dev.agaminggod.mineagen.client.gui.widget;

import dev.agaminggod.mineagen.client.gui.ConsoleDraw;
import dev.agaminggod.mineagen.client.gui.ConsoleMotion;
import dev.agaminggod.mineagen.client.gui.ConsoleTheme;
import dev.agaminggod.mineagen.client.gui.PixelMark;
import dev.agaminggod.mineagen.client.gui.ConsoleFocusTarget;
import dev.agaminggod.mineagen.client.gui.ConsoleText;
import java.util.Objects;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.narration.NarratedElementType;
import net.minecraft.client.gui.narration.NarrationElementOutput;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;
import com.mojang.blaze3d.platform.InputConstants;

/** Control-center button: tone sets its weight, an optional icon leads the label. */
public final class ConsoleButton extends AbstractWidget implements ConsoleFocusTarget {
	public enum Tone {
		SECONDARY,
		PRIMARY,
		DANGER,
		/** Text-only action that gains a surface on hover. */
		GHOST
	}
	private final Font font;
	private final ConsoleMotion hover = new ConsoleMotion();
	private PixelMark icon;
	private final Runnable onPress;
	private final int accent;
	private final boolean selected;
	private final Tone tone;

	public ConsoleButton(
			Font font,
			int x,
			int y,
			int width,
			int height,
			Component message,
			boolean selected,
			int accent,
			Runnable onPress
	) {
		this(font, x, y, width, height, message, selected, accent, Tone.SECONDARY, onPress);
	}

	public ConsoleButton(
			Font font,
			int x,
			int y,
			int width,
			int height,
			Component message,
			boolean selected,
			int accent,
			Tone tone,
			Runnable onPress
	) {
		super(x, y, width, height, Objects.requireNonNull(message, "message must not be null"));
		this.font = Objects.requireNonNull(font, "font must not be null");
		this.onPress = Objects.requireNonNull(onPress, "onPress must not be null");
		this.selected = selected;
		this.accent = accent;
		this.tone = Objects.requireNonNull(tone, "tone must not be null");
	}

	public ConsoleButton withIcon(PixelMark icon) {
		this.icon = icon;
		return this;
	}

	/** Even padding, so text-only actions line up with content edges. */
	public static int fittedWidth(Font font, String label, boolean icon) {
		return ConsoleText.width(font, label) + (icon ? ICON_SPACE : 0) + 16;
	}

	private static final int ICON_SPACE = 12;

	@Override
	protected void extractWidgetRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
		float lift = ConsoleMotion.smooth(hover.toward(active && (isHovered() || isFocused()) ? 1F : 0F, 120));
		Presentation rest = presentation(tone, active, selected, false, false, accent);
		Presentation lit = presentation(tone, active, selected, isFocused(), true, accent);
		int fill = ConsoleDraw.mix(rest.fill(), lit.fill(), lift);
		int text = ConsoleDraw.mix(rest.text(), lit.text(), lift);
		if (tone == Tone.GHOST) ConsoleDraw.surface(graphics, getX(), getY(), getWidth(), getHeight(), fill);
		else ConsoleDraw.button(graphics, getX(), getY(), getWidth(), getHeight(), fill, rest.light(), rest.under());
		if (isFocused() && active) ConsoleDraw.ring(graphics, getX(), getY(), getWidth(), getHeight(), lit.border());
		String full = getMessage().getString();
		String label = ConsoleText.fit(font, full, Math.max(8, getWidth() - 6 - (icon == null ? 0 : ICON_SPACE)));
		int iconSpace = icon == null ? 0 : label.isEmpty() ? icon.width() : ICON_SPACE;
		int textWidth = Math.max(0, ConsoleText.width(font, label) - 1);
		// Ghost actions read as text, so they start at their padding on the content edge.
		int startX = tone == Tone.GHOST ? getX() + 8 : getX() + (getWidth() - textWidth - iconSpace + 1) / 2;
		if (icon != null) icon.draw(graphics, startX, getY() + (getHeight() - icon.height()) / 2, text);
		ConsoleText.text(graphics, font, label, startX + iconSpace, getY() + (getHeight() - 8) / 2, text);
	}

	/** {@code border} is the focus ring (transparent when none); {@code light} and {@code under} are the edges. */
	public static Presentation presentation(
			Tone tone,
			boolean active,
			boolean selected,
			boolean focused,
			boolean hovered,
			int accent
	) {
		Objects.requireNonNull(tone, "tone must not be null");
		if (!active) {
			return new Presentation(0, tone == Tone.GHOST ? 0 : ConsoleTheme.BUTTON_INACTIVE, ConsoleTheme.SUBTLE,
					ConsoleTheme.BUTTON, ConsoleTheme.NAVIGATION);
		}
		boolean lit = hovered || focused;
		int border = focused ? ConsoleTheme.FOCUS : 0;
		return switch (tone) {
			case PRIMARY -> new Presentation(border, lit ? ConsoleTheme.PRIMARY_HOVER : ConsoleTheme.PRIMARY, ConsoleTheme.PRIMARY_INK,
					ConsoleTheme.PRIMARY_LIGHT, ConsoleTheme.PRIMARY_UNDER);
			case DANGER -> new Presentation(border, lit ? ConsoleTheme.DANGER_HOVER : ConsoleTheme.DANGER_SURFACE, ConsoleTheme.ERROR,
					ConsoleTheme.DANGER_LIGHT, ConsoleTheme.DANGER_UNDER);
			case GHOST -> new Presentation(border, lit ? 0x14FFFFFF : 0x00FFFFFF, lit ? ConsoleTheme.TEXT : ConsoleTheme.MUTED, 0, 0);
			case SECONDARY -> new Presentation(border, selected ? ConsoleTheme.SURFACE_SELECTED : lit ? ConsoleTheme.BUTTON_HOVER : ConsoleTheme.BUTTON,
					selected ? ConsoleTheme.ACCENT : ConsoleTheme.TEXT, ConsoleTheme.EDGE_LIGHT, ConsoleTheme.BUTTON_UNDER);
		};
	}

	public static String selectionNarrationKey(boolean selected) {
		return selected ? "screen.mineagen.control.selected" : "";
	}

	@Override
	public void onClick(MouseButtonEvent event, boolean doubled) {
		if (active) onPress.run();
	}

	@Override
	public boolean keyPressed(KeyEvent event) {
		if (active && (event.key() == InputConstants.KEY_RETURN || event.key() == InputConstants.KEY_SPACE)) {
			onPress.run();
			return true;
		}
		return super.keyPressed(event);
	}

	@Override
	protected void updateWidgetNarration(NarrationElementOutput output) {
		defaultButtonNarrationText(output);
		String hint = selectionNarrationKey(selected);
		if (!hint.isEmpty()) output.add(NarratedElementType.HINT, Component.translatable(hint));
	}

	@Override
	public String consoleFocusIdentity() {
		return "button:" + getMessage().getString();
	}

	public record Presentation(int border, int fill, int text, int light, int under) {
	}
}
