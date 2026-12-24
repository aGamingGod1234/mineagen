package dev.agaminggod.mineagen.client.gui.widget;

import com.mojang.blaze3d.platform.InputConstants;
import dev.agaminggod.mineagen.client.gui.ConsoleDraw;
import dev.agaminggod.mineagen.client.gui.ConsoleFocusTarget;
import dev.agaminggod.mineagen.client.gui.ConsoleText;
import dev.agaminggod.mineagen.client.gui.ConsoleTheme;
import dev.agaminggod.mineagen.client.gui.PixelMark;
import java.util.Objects;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.narration.NarratedElementType;
import net.minecraft.client.gui.narration.NarrationElementOutput;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

/** A tab standing on the frame: a bot's face with its state, or a sign for something else. The chosen one joins the panel. */
public final class BoardTab extends AbstractWidget implements ConsoleFocusTarget {
	/** How far the chosen tab, and the others, stand above the frame's edge. */
	public static final int TALL = 27;
	public static final int SHORT = 24;
	private static final int HEAD = 16;
	private static final int SKIN = 64;

	private final Font font;
	private final Identifier skin;
	private final ConsoleDraw.StateMark mark;
	private final String label;
	private final boolean selected;
	private final String identity;
	private final Runnable onPress;
	private final Runnable onDouble;

	/** {@code skin} null draws {@code mark} (or the label) alone; {@code narration} is what the tooltip and the narrator say. */
	public BoardTab(Font font, int x, int frameTop, int width, Identifier skin, ConsoleDraw.StateMark mark, String label,
			boolean selected, String narration, String identity, Runnable onPress, Runnable onDouble) {
		super(x, frameTop - (selected ? TALL : SHORT), width, selected ? TALL : SHORT, Component.literal(narration));
		this.font = Objects.requireNonNull(font, "font must not be null");
		this.skin = skin;
		this.mark = mark;
		this.label = Objects.requireNonNull(label, "label must not be null");
		this.selected = selected;
		this.identity = Objects.requireNonNull(identity, "identity must not be null");
		this.onPress = Objects.requireNonNull(onPress, "onPress must not be null");
		this.onDouble = onDouble;
		setTooltip(Tooltip.create(Component.literal(narration)));
	}

	@Override
	protected void extractWidgetRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
		int x = getX(), y = getY(), right = getRight(), frameTop = getBottom();
		boolean lit = active && (isHovered() || isFocused());
		int fill = selected ? ConsoleTheme.PANEL : lit ? ConsoleTheme.BUTTON_INACTIVE : ConsoleTheme.NAVIGATION;
		int edge = selected ? ConsoleTheme.EDGE_LIGHT : ConsoleTheme.BUTTON;
		// The chosen tab covers the frame's own edge, so tab and panel are one piece.
		int bottom = selected ? frameTop + 3 : frameTop;
		graphics.fill(x + 1, y, right - 1, y + 1, ConsoleTheme.EDGE_DARK);
		graphics.fill(x, y + 1, x + 1, selected ? frameTop + 1 : bottom, ConsoleTheme.EDGE_DARK);
		graphics.fill(right - 1, y + 1, right, selected ? frameTop + 1 : bottom, ConsoleTheme.EDGE_DARK);
		graphics.fill(x + 1, y + 1, right - 1, bottom, fill);
		graphics.fill(x + 1, y + 1, right - 1, y + 2, edge);
		graphics.fill(x + 1, y + 2, x + 2, selected ? frameTop + 2 : bottom, edge);
		int ink = !active ? ConsoleTheme.SUBTLE : selected || lit ? ConsoleTheme.TEXT : ConsoleTheme.MUTED;
		int top = y + (selected ? 5 : 4);
		if (skin == null) {
			if (mark != null) mark.shape().draw(graphics, x + (getWidth() - mark.shape().width()) / 2, top + 5, ink);
			else ConsoleText.centered(graphics, font, label, (x + right) / 2 + 1, top + 5, ink);
		} else {
			boolean named = !label.isEmpty();
			int headX = named ? x + 6 : x + (getWidth() - HEAD) / 2 - 1;
			graphics.blit(RenderPipelines.GUI_TEXTURED, skin, headX, top, 8F, 8F, HEAD, HEAD, 8, 8, SKIN, SKIN);
			if (mark != null) mark.shape().drawRimmed(graphics, headX + 12, top + 11, mark.color());
			if (named) ConsoleText.text(graphics, font, ConsoleText.fit(font, label, right - 4 - (x + 28)), x + 28, top + 5, ink);
		}
		if (isFocused()) ConsoleDraw.ring(graphics, x + 2, y + 2, getWidth() - 4, getHeight() - 3, ConsoleTheme.FOCUS);
	}

	public static ConsoleDraw.StateMark plus() {
		return new ConsoleDraw.StateMark(PixelMark.PLUS, ConsoleTheme.TEXT);
	}

	@Override
	public void onClick(MouseButtonEvent event, boolean doubled) {
		if (!active) return;
		if (doubled && onDouble != null) onDouble.run();
		else onPress.run();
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
		String hint = ConsoleButton.selectionNarrationKey(selected);
		if (!hint.isEmpty()) output.add(NarratedElementType.HINT, Component.translatable(hint));
	}

	@Override
	public String consoleFocusIdentity() {
		return "tab:" + identity;
	}
}
