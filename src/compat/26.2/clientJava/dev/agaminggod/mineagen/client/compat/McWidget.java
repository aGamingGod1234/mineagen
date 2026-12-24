package dev.agaminggod.mineagen.client.compat;

import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.network.chat.Component;

/** Base of our widgets: they draw with the mouse as arguments, which vanilla itself passed until 26.4. */
public abstract class McWidget extends AbstractWidget {
	protected McWidget(int x, int y, int width, int height, Component message) {
		super(x, y, width, height, message);
	}
}
