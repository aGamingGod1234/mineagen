package dev.agaminggod.mineagen.client.compat;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/** Base of our screens: they draw with the mouse as arguments, which vanilla itself passed until 26.4. */
public abstract class McScreen extends Screen {
	protected McScreen(Component title) {
		super(title);
	}

	protected McScreen(Minecraft client, Font font, Component title) {
		super(client, font, title);
	}
}
