package dev.agaminggod.mineagen.compat;

import net.minecraft.world.Container;
import net.minecraft.world.inventory.Slot;

/** A menu slot of a fixture, at no place on the screen and in no special section. */
public class TestSlot extends Slot {
	public TestSlot(Container container, int index) {
		super(container, index, 0, 0, Section.CONTAINER);
	}
}
