package dev.agaminggod.mineagen.client.gui.widget;

import dev.agaminggod.mineagen.client.gui.ConsoleDraw;
import dev.agaminggod.mineagen.client.gui.ConsoleFocusTarget;
import dev.agaminggod.mineagen.client.gui.ConsoleText;
import dev.agaminggod.mineagen.client.gui.ConsoleTheme;
import dev.agaminggod.mineagen.client.gui.PixelMark;
import com.mojang.blaze3d.platform.InputConstants;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.narration.NarrationElementOutput;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;

/** Where agents run, as quiet text beside the tabs; it reads its text every frame so the cost ticks without a rebuild. */
public final class ComputePill extends AbstractWidget implements ConsoleFocusTarget {
	/** {@code brief} is shown where the full text has no room. */
	public record Look(String text, String brief, int color, boolean attention) {
	}

	private final Font font;
	private final Supplier<Look> look;
	private final BooleanSupplier open;
	private final Runnable onPress;

	public ComputePill(Font font, int right, int y, int height, int room, Supplier<Look> look, BooleanSupplier open, Runnable onPress) {
		super(right, y, 0, height, Component.translatable("screen.mineagen.board.compute"));
		this.font = Objects.requireNonNull(font, "font must not be null");
		this.look = Objects.requireNonNull(look, "look must not be null");
		this.open = Objects.requireNonNull(open, "open must not be null");
		this.onPress = Objects.requireNonNull(onPress, "onPress must not be null");
		Look now = look.get();
		int full = width(font, now.text(), now.attention()), brief = width(font, now.brief(), now.attention());
		setWidth(full <= room ? full : brief <= room ? brief : width(font, "", now.attention()));
		setX(right - getWidth());
	}

	private static int width(Font font, String text, boolean attention) {
		return PAD + SQUARE + 3 + ConsoleText.width(font, text) + (attention ? 6 : 0) + PAD;
	}

	private static final int PAD = 4;
	private static final int SQUARE = 5;

	@Override
	protected void extractWidgetRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
		Look current = look.get();
		boolean lit = active && (isHovered() || isFocused() || open.getAsBoolean());
		int x = getX(), y = getY(), textY = y + (getHeight() - 8) / 2;
		graphics.fill(x + PAD + 1, textY + 2, x + PAD + 1 + SQUARE, textY + 2 + SQUARE, ConsoleTheme.EDGE_DARK);
		ConsoleDraw.surface(graphics, x + PAD, textY + 1, SQUARE, SQUARE, current.color());
		int left = x + PAD + SQUARE + 3;
		int room = getRight() - PAD - (current.attention() ? 6 : 0) - left;
		String text = ConsoleText.width(font, current.text()) <= room ? current.text() : ConsoleText.fit(font, current.brief(), room);
		ConsoleText.text(graphics, font, text, left, textY, lit ? ConsoleTheme.TEXT : ConsoleTheme.MUTED);
		if (current.attention()) PixelMark.BANG.draw(graphics, getRight() - PAD - 3, textY, ConsoleTheme.WARNING);
		if (isFocused()) ConsoleDraw.ring(graphics, x, y, getWidth(), getHeight(), ConsoleTheme.FOCUS);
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
	}

	@Override
	public String consoleFocusIdentity() {
		return "compute-pill";
	}
}
