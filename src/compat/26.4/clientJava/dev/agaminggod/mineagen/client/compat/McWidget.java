package dev.agaminggod.mineagen.client.compat;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.network.chat.Component;

/** Base of our widgets: they draw with the mouse as arguments, which vanilla itself passed until 26.4. */
public abstract class McWidget extends AbstractWidget {
	protected McWidget(int x, int y, int width, int height, Component message) {
		super(x, y, width, height, message);
	}

	protected abstract void extractWidgetRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick);

	@Override
	protected final void extractWidgetRenderState(GuiGraphicsExtractor graphics) {
		extractWidgetRenderState(graphics, graphics.mouseX(), graphics.mouseY(), graphics.partialTicks());
	}
}
