package dev.agaminggod.mineagen.client.compat;

import net.minecraft.util.ARGB;
import net.minecraft.world.attribute.EnvironmentAttribute;
import net.minecraft.world.attribute.EnvironmentAttributeReader;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3f;

/** The colours of a place in the world, such as its sky; this game version keeps them as one number. */
public final class EnvironmentColours {
	private EnvironmentColours() {
	}

	public static Vector3f read(EnvironmentAttributeReader world, EnvironmentAttribute<Integer> colour, Vec3 place) {
		int rgb = world.getValue(colour, place);
		return new Vector3f(ARGB.red(rgb) / 255F, ARGB.green(rgb) / 255F, ARGB.blue(rgb) / 255F);
	}
}
