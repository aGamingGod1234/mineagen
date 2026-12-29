package dev.agaminggod.mineagen.client.gui.widget;

import dev.agaminggod.mineagen.client.compat.McEditBox;
import dev.agaminggod.mineagen.client.gui.ConsoleFocusTarget;
import dev.agaminggod.mineagen.client.gui.ConsoleDraw;
import dev.agaminggod.mineagen.client.gui.ConsoleTheme;
import dev.agaminggod.mineagen.client.gui.ConsoleText;
import java.util.Objects;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;

/** Single-line editor in the control center's colours. */
public final class ConsoleEditBox extends McEditBox implements ConsoleFocusTarget {
	private static final int HORIZONTAL_PADDING = 8;
	private final Font font;
	private boolean secret;
	/** The end of the selection that is not the cursor; the game keeps it to itself. */
	private int selectionEnd;
	private final int outerX;
	private final int outerY;
	private final int outerWidth;
	private final int outerHeight;
	private final Component placeholder;
	private final String focusIdentity;

	public ConsoleEditBox(
			Font font,
			int x,
			int y,
			int width,
			int height,
			Component narration,
			Component placeholder,
			String focusIdentity
	) {
		super(
				Objects.requireNonNull(font, "font must not be null"),
				x + HORIZONTAL_PADDING,
				y + Math.max(0, (height - 8) / 2),
				Math.max(8, width - HORIZONTAL_PADDING * 2),
				8,
				Objects.requireNonNull(narration, "narration must not be null")
		);
		if (width < 24 || height < 16) throw new IllegalArgumentException("console edit box is too small");
		this.font = font;
		this.outerX = x;
		this.outerY = y;
		this.outerWidth = width;
		this.outerHeight = height;
		this.placeholder = Objects.requireNonNull(placeholder, "placeholder must not be null");
		this.focusIdentity = Objects.requireNonNull(focusIdentity, "focusIdentity must not be null");
		setBordered(false);
		setTextShadow(true);
		setTextColor(ConsoleTheme.TEXT);
		setTextColorUneditable(ConsoleTheme.MUTED);
	}

	public static String maskedText(String value) { return "*".repeat(value.length()); }
	public static String secretNarration() { return "API key, hidden"; }

	@Override
	public void setHighlightPos(int position) {
		super.setHighlightPos(position);
		selectionEnd = Math.clamp(position, 0, getValue().length());
	}

	/** Takes over where the player was in {@code before}, the same box before the screen was built again. */
	public void continueFrom(ConsoleEditBox before) {
		setCursorPosition(before.getCursorPosition());
		setHighlightPos(before.selectionEnd);
	}

	public void maskSecret() {
		secret = true;
		addFormatter((text, offset) -> Component.literal(maskedText(text)).getVisualOrderText());
	}

	@Override
	protected net.minecraft.network.chat.MutableComponent createNarrationMessage() {
		return secret ? Component.literal(secretNarration()) : super.createNarrationMessage();
	}

	@Override
	public boolean keyPressed(net.minecraft.client.input.KeyEvent event) {
		if (secret && (event.isCopy() || event.isCut())) return true;
		return super.keyPressed(event);
	}

	@Override
	public boolean preeditUpdated(net.minecraft.client.input.PreeditEvent event) {
		return secret || super.preeditUpdated(event);
	}

	@Override
	public String toString() { return secret ? "ConsoleEditBox[hidden]" : super.toString(); }

	@Override
	public void extractWidgetRenderState(
			GuiGraphicsExtractor graphics,
			int mouseX,
			int mouseY,
			float partialTick
	) {
		ConsoleDraw.well(graphics, outerX, outerY, outerWidth, outerHeight, ConsoleTheme.TRACK);
		if (isFocused()) ConsoleDraw.ring(graphics, outerX, outerY, outerWidth, outerHeight, ConsoleTheme.FOCUS);
		if (getValue().isEmpty() && !isFocused()) {
			ConsoleText.text(graphics, font, placeholder, outerX + HORIZONTAL_PADDING,
					outerY + (outerHeight - 8) / 2, ConsoleTheme.MUTED);
		}
		super.extractWidgetRenderState(graphics, mouseX, mouseY, partialTick);
	}

	@Override
	public boolean isMouseOver(double mouseX, double mouseY) {
		return visible && mouseX >= outerX && mouseX < outerX + outerWidth
				&& mouseY >= outerY && mouseY < outerY + outerHeight;
	}

	@Override
	public String consoleFocusIdentity() {
		return "input:" + focusIdentity;
	}
}
