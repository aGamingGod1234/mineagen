package dev.agaminggod.mineagen.client.compat;

import net.minecraft.world.attribute.EnvironmentAttribute;
import net.minecraft.world.attribute.EnvironmentAttributeReader;
import net.minecraft.world.attribute.SpatialAttributeInterpolator;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3f;
import org.joml.Vector3fc;

/** The colours of a place in the world, blended from the biomes round it, such as its sky; this game version keeps them as three parts from 0 to 1. */
public final class EnvironmentColours {
	private EnvironmentColours() {
	}

	public static Vector3f read(EnvironmentAttributeReader world, EnvironmentAttribute<Vector3fc> colour, Vec3 place, SpatialAttributeInterpolator biomes) {
		return new Vector3f(world.getValue(colour, place, biomes));
	}
}
