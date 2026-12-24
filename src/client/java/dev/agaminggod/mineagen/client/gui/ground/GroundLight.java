package dev.agaminggod.mineagen.client.gui.ground;

import dev.agaminggod.mineagen.client.compat.EnvironmentColours;
import dev.agaminggod.mineagen.client.compat.McClientCompat;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.world.attribute.EnvironmentAttributeSystem;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.attribute.GaussianSampler;
import net.minecraft.world.attribute.SpatialAttributeInterpolator;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3f;

/**
 * The light where the bot is, at one moment: what the game's own light table would hold if the player stood there, and
 * the colours of the sky and the far haze. The game's table itself follows the player, and it is off in the interface.
 */
public final class GroundLight {
	/** How strongly the game lets lamps shine; its flicker is left out, or every flicker would need a new picture. */
	private static final float LAMPS = 1.4F;
	private static final int LEVELS = 16;

	private final float[] table = new float[LEVELS * LEVELS * 3];
	final Vector3f sky;
	final Vector3f haze;
	final float hazeStart;
	final float hazeEnd;
	/** Where the land the client has ends, in blocks; the game hides that end in haze too. */
	final float land;
	/** Whether the bot's eyes are in water, whose haze is then all round it, roof or no roof. */
	final boolean inWater;
	/** Two moments with the same number look the same. */
	final int look;

	private GroundLight(Vector3f lampColour, Vector3f skyLight, Vector3f ambient, float skyFactor, float gamma, Vector3f sky, Vector3f haze, float hazeStart, float hazeEnd, float land, boolean inWater) {
		this.inWater = inWater;
		this.sky = sky;
		this.haze = haze;
		this.hazeStart = hazeStart;
		this.hazeEnd = hazeEnd;
		this.land = land;
		for (int up = 0, at = 0; up < LEVELS; up++) for (int lamp = 0; lamp < LEVELS; lamp++, at += 3) {
			float sun = brightness(up / 15F) * skyFactor, glow = brightness(lamp / 15F) * LAMPS;
			float white = .9F * (2 * lamp / 15F - 1) * (2 * lamp / 15F - 1);
			float r = clamp(ambient.x + skyLight.x * sun + (lampColour.x + (1 - lampColour.x) * white) * glow);
			float g = clamp(ambient.y + skyLight.y * sun + (lampColour.y + (1 - lampColour.y) * white) * glow);
			float b = clamp(ambient.z + skyLight.z * sun + (lampColour.z + (1 - lampColour.z) * white) * glow);
			float most = Math.max(r, Math.max(g, b)), dark = 1 - most;
			float lift = most <= 0 ? 1 : 1 - gamma + gamma * (1 - dark * dark * dark * dark) / most;
			table[at] = r * lift;
			table[at + 1] = g * lift;
			table[at + 2] = b * lift;
		}
		int day = (LEVELS - 1) * LEVELS * 3;
		int seen = 17;
		for (float part : new float[] {table[day], table[day + 2], table[LEVELS * 3 - 1], table[0], sky.x, sky.z, haze.x, haze.z}) seen = seen * 31 + Math.round(part * 48);
		look = seen;
	}

	/** Whether these eyes are in water, by the rule for the game's camera. */
	static boolean inWater(ClientLevel level, Vec3 eyes) {
		BlockPos head = BlockPos.containing(eyes);
		FluidState fluid = level.getFluidState(head);
		return fluid.is(FluidTags.WATER) && eyes.y < head.getY() + fluid.getHeight(level, head);
	}

	/** How well a player sees in water after this many ticks in it, 0 to 1. */
	static float waterVision(long ticks) {
		return ticks >= 600 ? 1F : clamp(ticks / 100F) * .6F + clamp((ticks - 100) / 500F) * .4F;
	}

	/** What is left of the haze's colour this many blocks above the bottom of the world: the game darkens it where the void is near. */
	static float voidDark(float above, float range) {
		float light = 1 - clamp((range - above) / range);
		return light * light;
	}

	/** The water's own colour, brighter the better the eyes see in it. */
	static Vector3f waterHaze(Vector3f colour, float vision) {
		float most = Math.max(colour.x, Math.max(colour.y, colour.z));
		return colour.x == 0 || colour.y == 0 || colour.z == 0 ? colour : colour.mul(1 + vision * (1 / most - 1));
	}

	/** Client thread: the light at the bot's eyes now, which have been in water for {@code wetTicks}, or are not when that is below 0. */
	static GroundLight at(ClientLevel level, Vec3 eyes, long wetTicks) {
		EnvironmentAttributeSystem here = level.environmentAttributes();
		// Each value blended from the biomes round the eyes, as the game's own camera does it, so that no border jumps.
		SpatialAttributeInterpolator biomes = new SpatialAttributeInterpolator();
		GaussianSampler.sample(eyes.scale(.25), level.getBiomeManager()::getNoiseBiomeAtQuart, (weight, biome) -> biomes.accumulate(weight, biome.value().getAttributes()));
		float dark = voidDark((float) eyes.y - level.getMinY(), level.getLevelData().voidDarknessOnsetRange());
		float rain = level.getRainLevel(1F), thunder = level.getThunderLevel(1F);
		Vector3f sky = EnvironmentColours.read(here, EnvironmentAttributes.SKY_COLOR, eyes, biomes);
		Vector3f wetSky = new Vector3f(sky).mul(1 - rain * .5F, 1 - rain * .5F, 1 - rain * .4F).mul(1 - thunder * .5F);
		// The game mixes a little sky into the haze, less the further the player can see.
		float clear = Math.clamp(Math.min(here.getValue(EnvironmentAttributes.SKY_FOG_END_DISTANCE, eyes, biomes) / 16F, Minecraft.getInstance().options.getEffectiveRenderDistance()) / 32F, 0F, 1F);
		Vector3f haze = EnvironmentColours.read(here, EnvironmentAttributes.FOG_COLOR, eyes, biomes).lerp(wetSky, 1 - (float) Math.pow(.25F + .75F * clear, .25));
		BlockPos head = BlockPos.containing(eyes);
		float wet = wet(rain, level.getBrightness(LightLayer.SKY, head), level.getBiome(head).value().hasPrecipitation());
		boolean boss = McClientCompat.bossHaze(Minecraft.getInstance());
		float hazeStart = here.getValue(EnvironmentAttributes.FOG_START_DISTANCE, eyes, biomes), hazeEnd = here.getValue(EnvironmentAttributes.FOG_END_DISTANCE, eyes, biomes);
		haze.mul(dark);
		hazeStart = hazeStart(hazeStart, wet, boss);
		hazeEnd = hazeEnd(hazeEnd, wet, boss);
		if (wetTicks >= 0) {
			float vision = waterVision(wetTicks);
			sky = haze = waterHaze(EnvironmentColours.read(here, EnvironmentAttributes.WATER_FOG_COLOR, eyes, biomes).mul(dark), vision);
			hazeStart = here.getValue(EnvironmentAttributes.WATER_FOG_START_DISTANCE, eyes, biomes);
			hazeEnd = here.getValue(EnvironmentAttributes.WATER_FOG_END_DISTANCE, eyes, biomes) * Math.max(.25F, vision);
		}
		return new GroundLight(EnvironmentColours.read(here, EnvironmentAttributes.BLOCK_LIGHT_TINT, eyes, biomes), EnvironmentColours.read(here, EnvironmentAttributes.SKY_LIGHT_COLOR, eyes, biomes),
				EnvironmentColours.read(here, EnvironmentAttributes.AMBIENT_LIGHT_COLOR, eyes, biomes), here.getValue(EnvironmentAttributes.SKY_LIGHT_FACTOR, eyes, biomes),
				Minecraft.getInstance().options.gamma().get().floatValue(), sky, haze,
				hazeStart, hazeEnd, Minecraft.getInstance().options.getEffectiveRenderDistance() * 16F, wetTicks >= 0);
	}

	/** How much of the rain's own haze the game shows, 0 to 1: none deep under a roof, half where it stays dry. */
	static float wet(float rain, int skyLight, boolean rainsHere) {
		return rain * clamp((skyLight - 8) / 7F) * (rainsHere ? 1F : .5F);
	}

	/** Where the haze begins, in blocks; rain draws it in until it lies on everything near, as in the game, and so does the dragon's fight. */
	static float hazeStart(float dry, float wet, boolean boss) {
		float start = dry - 160 * wet;
		return boss ? Math.min(start, 10) : start;
	}

	static float hazeEnd(float dry, float wet, boolean boss) {
		return boss ? Math.min(96, dry) : Math.max(Math.min(96, dry), dry - 256 * wet);
	}

	/** Plain white light everywhere, for checks without a world. */
	static GroundLight plain(float skyFactor) {
		return new GroundLight(new Vector3f(1, .85F, .6F), new Vector3f(1), new Vector3f(.04F), skyFactor, .5F, new Vector3f(.47F, .65F, 1), new Vector3f(.75F, .85F, 1), 0, 1024, 128, false);
	}

	private static float brightness(float level) {
		return level / (4 - 3 * level);
	}

	private static float clamp(float value) {
		return Math.clamp(value, 0F, 1F);
	}

	/** The light the game's {@code packed} light coordinates stand for, as red, green and blue; blends between levels as the game does. */
	void read(int packed, float[] into) {
		float lamp = Math.min(LightCoordsUtil.smoothBlock(packed) / 16F, LEVELS - 1), up = Math.min(LightCoordsUtil.smoothSky(packed) / 16F, LEVELS - 1);
		int lamp0 = (int) lamp, up0 = (int) up, lamp1 = Math.min(lamp0 + 1, LEVELS - 1), up1 = Math.min(up0 + 1, LEVELS - 1);
		lamp -= lamp0;
		up -= up0;
		for (int part = 0; part < 3; part++) {
			float low = table[(up0 * LEVELS + lamp0) * 3 + part] * (1 - lamp) + table[(up0 * LEVELS + lamp1) * 3 + part] * lamp;
			float high = table[(up1 * LEVELS + lamp0) * 3 + part] * (1 - lamp) + table[(up1 * LEVELS + lamp1) * 3 + part] * lamp;
			into[part] = low * (1 - up) + high * up;
		}
	}

	/** The same as one opaque colour, to light a thing drawn in the window: {@code packed} are the game's light coordinates. */
	public int colour(int packed) {
		float[] light = new float[3];
		read(packed, light);
		return pack(light[0], light[1], light[2]);
	}

	/** The lowest lamp level that gives at least this much light. */
	int lampFor(float light) {
		for (int lamp = 0; lamp < LEVELS; lamp++) if (table[lamp * 3] >= light) return lamp;
		return LEVELS - 1;
	}

	static int pack(float red, float green, float blue) {
		return 0xFF000000 | Math.round(clamp(red) * 255) << 16 | Math.round(clamp(green) * 255) << 8 | Math.round(clamp(blue) * 255);
	}

	/** Where the land in the window ends, in blocks. */
	float landEnd() {
		return Math.min(land, GroundFar.FURTHEST);
	}

	/** How far before its end the land begins to fade, as in the game. */
	float landEdge() {
		return Math.clamp(land / 10F, 4F, 64F);
	}

	/** How much of what lies this many blocks away is lost in the haze, 0 to 1. */
	float haze(float away) {
		float air = hazeEnd <= hazeStart ? 0F : clamp((away - hazeStart) / (hazeEnd - hazeStart)), edge = landEdge();
		return Math.max(air, clamp((away - land + edge) / edge));
	}
}
