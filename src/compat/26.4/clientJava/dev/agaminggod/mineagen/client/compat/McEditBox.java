package dev.agaminggod.mineagen.client.compat;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.network.chat.Component;

/** Base of our text field: it draws with the mouse as arguments, which vanilla itself passed until 26.4. */
public abstract class McEditBox extends EditBox {
	protected McEditBox(Font font, int x, int y, int width, int height, Component narration) {
		super(font, x, y, width, height, narration);
	}

	public void extractWidgetRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
		super.extractWidgetRenderState(graphics);
	}

	@Override
	public final void extractWidgetRenderState(GuiGraphicsExtractor graphics) {
		extractWidgetRenderState(graphics, graphics.mouseX(), graphics.mouseY(), graphics.partialTicks());
	}
}
