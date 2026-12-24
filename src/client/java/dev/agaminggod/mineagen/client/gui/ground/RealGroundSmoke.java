package dev.agaminggod.mineagen.client.gui.ground;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.data.AtlasIds;
import net.minecraft.resources.Identifier;
import net.minecraft.util.ARGB;
import net.minecraft.world.level.block.BaseFireBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CampfireBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3f;

/**
 * The smoke, flames and sparks over the torches, fires, furnaces and lava that show in the window. Nothing is kept from
 * frame to frame or added to the world: where each one is follows from the clock and its block's place alone, by the
 * numbers of the game's own particles.
 */
public final class RealGroundSmoke {
	/** At most this many are drawn, the ones nearest the bot first. */
	static final int MOST = 500;
	/** Sources past this many are left out, the farthest first. */
	private static final int SOURCES = 128;
	/** The game's air resistance for smoke, and the speed smoke rises with in the end, in blocks a tick. */
	private static final double DRAG = .96;
	private static final double RISE = .1;

	enum Kind {
		SMOKE("generic_", 8, 40, .15F), LARGE_SMOKE("generic_", 8, 100, .375F), FLAME("flame", 0, 44, .2F), SOUL_FLAME("soul_fire_flame", 0, 44, .2F),
		COPPER_FLAME("copper_fire_flame", 0, 44, .2F), SPARK("lava", 0, 80, .44F), CAMPFIRE("big_smoke_", 12, 130, .6F), SIGNAL("big_smoke_", 12, 330, .6F),
		WHITE_ASH("generic_0", 0, 100, .15F, 0xBAB1C2), ASH("generic_0", 0, 100, .15F), CRIMSON_SPORE("generic_0", 0, 80, .24F, 0xE66680), WARPED_SPORE("generic_0", 0, 80, .24F, 0x1A1A4D),
		UNDERWATER("generic_0", 0, 80, .16F, 0x6666B3), SPLASH("splash_", 4, 40, .2F);

		private final Identifier[] pictures;
		/** The most ticks one lasts. */
		final int longest;
		/** Half the side of the largest. */
		final float largest;
		private final int colour;

		Kind(String picture, int count, int longest, float largest) {
			this(picture, count, longest, largest, 0xFFFFFF);
		}

		Kind(String picture, int count, int longest, float largest, int colour) {
			pictures = new Identifier[Math.max(1, count)];
			for (int i = 0; i < pictures.length; i++) pictures[i] = Identifier.withDefaultNamespace(count == 0 ? picture : picture + i);
			this.longest = longest;
			this.largest = largest;
			this.colour = colour;
		}

		boolean seeThrough() {
			return this == CAMPFIRE || this == SIGNAL;
		}
	}

	/** One starts every {@code every} ticks somewhere in the box, whose places count from the picture's origin. */
	record Source(Kind kind, double x, double y, double z, double wide, double high, double deep, double every, long seed) {
	}

	/** {@code size} is half the side, {@code picture} the number among the kind's own, {@code shade} how light it is from 0 to 1. */
	record Puff(Kind kind, float x, float y, float z, float size, int picture, float shade, float alpha) {
	}

	private RealGroundSmoke() {
	}

	/** What rises from this block, as the game makes it; the caller has made sure that the block shows. */
	static void sources(List<Source> sources, GroundCells cells, BlockState state, int dx, int dy, int dz) {
		Block block = state.getBlock();
		boolean lit = state.hasProperty(BlockStateProperties.LIT) && state.getValue(BlockStateProperties.LIT);
		double x = dx + .5, z = dz + .5, often = often(dx, dy, dz);
		if (often <= 0) return;
		int from = sources.size();
		Kind flame = state.is(Blocks.TORCH) || state.is(Blocks.WALL_TORCH) || state.is(Blocks.FURNACE) ? Kind.FLAME
				: state.is(Blocks.SOUL_TORCH) || state.is(Blocks.SOUL_WALL_TORCH) ? Kind.SOUL_FLAME
				: state.is(Blocks.COPPER_TORCH) || state.is(Blocks.COPPER_WALL_TORCH) ? Kind.COPPER_FLAME : null;
		if (state.is(Blocks.FURNACE) || state.is(Blocks.BLAST_FURNACE)) {
			Direction front = state.getValue(BlockStateProperties.HORIZONTAL_FACING);
			// The mouth is on the front: seen from behind, the smoke would tell that it burns. The air before it can be open without the bot seeing it.
			if (!lit || !cells.open(dx + front.getStepX(), dy, dz + front.getStepZ()) || !cells.eyesSee(x + front.getStepX() * .52, dy + .5, z + front.getStepZ() * .52)) return;
			boolean alongX = front.getAxis() == Direction.Axis.Z;
			for (Kind kind : flame == null ? new Kind[] {Kind.SMOKE} : new Kind[] {Kind.SMOKE, flame}) {
				sources.add(new Source(kind, x + front.getStepX() * .52 - (alongX ? .3 : 0), dy, z + front.getStepZ() * .52 - (alongX ? 0 : .3),
						alongX ? .6 : 0, flame == null ? .5625 : .375, alongX ? 0 : .6, 1 / often, 0));
			}
		} else if (state.is(Blocks.SMOKER)) {
			if (lit && cells.open(dx, dy + 1, dz)) sources.add(new Source(Kind.SMOKE, x, dy + 1.1, z, 0, 0, 0, 1 / often, 0));
		} else if (state.is(Blocks.LAVA)) {
			BlockState above = cells.state(dx, dy + 1, dz);
			if (above != null && above.isAir() && cells.open(dx, dy + 1, dz)) sources.add(new Source(Kind.SPARK, dx, dy + 1, dz, 1, 0, 1, 100 / often, 0));
		} else if (!cells.open(dx, dy, dz)) {
			return;
		} else if (flame != null) {
			Direction wall = state.hasProperty(BlockStateProperties.HORIZONTAL_FACING) ? state.getValue(BlockStateProperties.HORIZONTAL_FACING) : null;
			double up = wall == null ? .7 : .92, out = wall == null ? 0 : -.27;
			for (Kind kind : new Kind[] {Kind.SMOKE, flame}) {
				sources.add(new Source(kind, wall == null ? x : x + out * wall.getStepX(), dy + up, wall == null ? z : z + out * wall.getStepZ(), 0, 0, 0, 1 / often, 0));
			}
		} else if (block instanceof BaseFireBlock) {
			sources.add(new Source(Kind.LARGE_SMOKE, dx, dy + .5, dz, 1, .5, 1, 1 / (3 * often), 0));
		} else if (block instanceof CampfireBlock && lit) {
			// The game sends these up by the block's own clock, however far the player is.
			sources.add(new Source(state.getValue(BlockStateProperties.SIGNAL_FIRE) ? Kind.SIGNAL : Kind.CAMPFIRE, x - 1 / 3D, dy + .5, z - 1 / 3D, 2 / 3D, 1, 2 / 3D, 3.64, 0));
			if (state.is(Blocks.CAMPFIRE)) sources.add(new Source(Kind.SPARK, x, dy + .5, z, 0, 0, 0, 5 / often, 0));
		}
		long at = BlockPos.asLong(cells.x + dx, cells.y + dy, cells.z + dz);
		for (int i = from; i < sources.size(); i++) {
			Source made = sources.get(i);
			sources.set(i, new Source(made.kind, made.x, made.y, made.z, made.wide, made.high, made.deep, made.every, mix(at * 31 + made.kind.ordinal())));
		}
	}

	/** How many times a tick the game picks a block this far from the player to smoke: 667 tries, half as many the farther out. */
	private static double often(int dx, int dy, int dz) {
		return 667 * (within(16, dx, dy, dz) + within(32, dx, dy, dz));
	}

	private static double within(double reach, int dx, int dy, int dz) {
		return Math.max(0, 1 - Math.abs(dx) / reach) * Math.max(0, 1 - Math.abs(dy) / reach) * Math.max(0, 1 - Math.abs(dz) / reach) / (reach * reach * reach);
	}

	/** The sources a picture keeps: the nearest. */
	static List<Source> nearest(List<Source> sources) {
		sources.sort(Comparator.comparingDouble(source -> source.x * source.x + source.y * source.y + source.z * source.z));
		return List.copyOf(sources.subList(0, Math.min(SOURCES, sources.size())));
	}

	/** Everything in the air at this time, in ticks. Only in open cells with a free way from what burns: smoke under a roof ends there and does not go on above it. */
	static List<Puff> puffs(List<Source> sources, GroundCells cells, double time) {
		List<Puff> puffs = new ArrayList<>();
		for (Source source : sources) {
			double turn = time / source.every + (source.seed >>> 40) / (double) (1 << 24);
			for (long n = (long) Math.floor(turn); (turn - n) * source.every < source.kind.longest; n--) {
				Puff puff = puff(source, n, (turn - n) * source.every);
				if (puff == null || !cells.open((int) Math.floor(puff.x), (int) Math.floor(puff.y), (int) Math.floor(puff.z))
						|| !cells.inView(source.x + source.wide / 2, source.y, source.z + source.deep / 2, puff.x, puff.y, puff.z)) continue;
				puffs.add(puff);
				if (puffs.size() == MOST) return puffs;
			}
		}
		return puffs;
	}

	/** The source's {@code n}th, this many ticks old; null once it is gone. */
	private static Puff puff(Source source, long n, double age) {
		Dice dice = new Dice(mix(source.seed + n * 0x9E3779B97F4A7C15L));
		Kind kind = source.kind;
		float quick = dice.next() * .8F + .2F;
		int life = switch (kind) {
			case SMOKE -> (int) (8 / quick);
			case LARGE_SMOKE -> (int) (20 / quick);
			case FLAME, SOUL_FLAME, COPPER_FLAME -> (int) (8 / quick) + 4;
			case SPARK -> (int) (16 / quick);
			case CAMPFIRE -> 80 + (int) (dice.next() * 50);
			case SIGNAL -> 280 + (int) (dice.next() * 50);
			default -> 0;
		};
		if (age >= life) return null;
		double x = source.x + dice.next() * source.wide, y = source.y + dice.next() * source.high, z = source.z + dice.next() * source.deep;
		float size = .1F + .1F * dice.next(), done = (float) (age / life), shade = 1F, alpha = 1F;
		double angle = dice.next() * 2 * Math.PI, speed = (dice.next() + dice.next() + 1) * .06;
		int picture = 0;
		switch (kind) {
			case SMOKE, LARGE_SMOKE -> {
				double slowed = (1 - Math.pow(DRAG, age)) / (1 - DRAG);
				x += Math.cos(angle) * speed * .1 * slowed;
				z += Math.sin(angle) * speed * .1 * slowed;
				y += RISE * age + (.014 - RISE) * slowed;
				size *= .75F * (kind == Kind.SMOKE ? 1F : 2.5F) * Math.min(1F, done * 32F);
				picture = 7 - (int) age * 7 / life;
				shade = dice.next() * .3F;
			}
			case FLAME, SOUL_FLAME, COPPER_FLAME -> {
				x += (dice.next() - dice.next()) * .05;
				y += (dice.next() - dice.next()) * .05;
				z += (dice.next() - dice.next()) * .05;
				size *= 1F - done * done * .5F;
			}
			case SPARK -> {
				x += Math.cos(angle) * speed * .8 * age;
				z += Math.sin(angle) * speed * .8 * age;
				y += (dice.next() * .4 + .05) * age - .015 * age * (age + 1);
				size *= (dice.next() * 2F + .2F) * (1F - done * done);
			}
			case CAMPFIRE, SIGNAL -> {
				y += (.07 + dice.next() / 500) * age;
				size *= 3F;
				picture = (int) (dice.next() * 12);
				alpha = (kind == Kind.CAMPFIRE ? .9F : .95F) - .015F * (float) Math.max(0, age - (life - 60));
			}
			default -> throw new IllegalArgumentException("No block gives this off: " + kind);
		}
		return alpha <= 0F ? null : new Puff(kind, (float) x, (float) y, (float) z, size, picture, shade, alpha);
	}

	/** Client thread, once for each picture of the window. */
	public static void submit(RealGroundState state, CameraRenderState eye, PoseStack pose, SubmitNodeCollector to) {
		RealGroundBlocks blocks = state.mesh().blocks;
		if (blocks.smoke.isEmpty() && state.air().isEmpty()) return;
		List<Puff> solid = new ArrayList<>(state.air()), seeThrough = new ArrayList<>();
		for (Puff puff : puffs(blocks.smoke, blocks.cells, (double) state.time() + state.partial())) (puff.kind.seeThrough() ? seeThrough : solid).add(puff);
		Vector3f into = eye.orientation.transform(new Vector3f(0, 0, 1));
		// From the far end to the near one.
		seeThrough.sort(Comparator.comparingDouble(puff -> puff.x * into.x + puff.y * into.y + puff.z * into.z));
		draw(solid, RenderTypes.entityCutout(TextureAtlas.LOCATION_PARTICLES), blocks, state.camera(), eye, pose, to);
		draw(seeThrough, RenderTypes.entityTranslucent(TextureAtlas.LOCATION_PARTICLES), blocks, state.camera(), eye, pose, to);
	}

	private static void draw(List<Puff> puffs, RenderType type, RealGroundBlocks blocks, Vec3 camera, CameraRenderState eye, PoseStack pose, SubmitNodeCollector to) {
		if (puffs.isEmpty()) return;
		TextureAtlas atlas = Minecraft.getInstance().getAtlasManager().getAtlasOrThrow(AtlasIds.PARTICLES);
		TextureAtlasSprite[][] sprites = new TextureAtlasSprite[Kind.values().length][];
		Vector3f right = eye.orientation.transform(new Vector3f(1, 0, 0)), up = eye.orientation.transform(new Vector3f(0, 1, 0));
		pose.pushPose();
		pose.translate(blocks.cells.x - camera.x, blocks.cells.y - camera.y, blocks.cells.z - camera.z);
		to.submitCustomGeometry(pose, type, (at, buffer) -> {
			for (Puff puff : puffs) {
				Identifier[] pictures = puff.kind.pictures;
				TextureAtlasSprite[] kind = sprites[puff.kind.ordinal()];
				if (kind == null) kind = sprites[puff.kind.ordinal()] = new TextureAtlasSprite[pictures.length];
				TextureAtlasSprite sprite = kind[puff.picture];
				if (sprite == null) sprite = kind[puff.picture] = atlas.getSprite(pictures[puff.picture]);
				int light = light(puff, blocks), own = puff.kind.colour;
				int colour = ARGB.color((int) (puff.alpha * 255), (int) (puff.shade * ARGB.red(own)), (int) (puff.shade * ARGB.green(own)), (int) (puff.shade * ARGB.blue(own)));
				corner(at, buffer, puff, right, up, 1, -1, sprite.getU1(), sprite.getV1(), colour, light);
				corner(at, buffer, puff, right, up, 1, 1, sprite.getU1(), sprite.getV0(), colour, light);
				corner(at, buffer, puff, right, up, -1, 1, sprite.getU0(), sprite.getV0(), colour, light);
				corner(at, buffer, puff, right, up, -1, -1, sprite.getU0(), sprite.getV1(), colour, light);
			}
		});
		pose.popPose();
	}

	private static int light(Puff puff, RealGroundBlocks blocks) {
		int x = (int) Math.floor(puff.x), y = (int) Math.floor(puff.y), z = (int) Math.floor(puff.z);
		boolean glows = puff.kind == Kind.SPARK || puff.kind == Kind.FLAME || puff.kind == Kind.SOUL_FLAME || puff.kind == Kind.COPPER_FLAME;
		return (glows ? 15 : blocks.block(x, y, z)) << 4 | blocks.sky(x, y, z) << 20;
	}

	/** Turned to the game's lamp for the level, which gives its full light in every dimension: particles have no shaded side. */
	private static void corner(PoseStack.Pose at, VertexConsumer buffer, Puff puff, Vector3f right, Vector3f up, int side, int high, float u, float v, int colour, int light) {
		float across = side * puff.size, along = high * puff.size;
		buffer.addVertex(at, puff.x + right.x * across + up.x * along, puff.y + right.y * across + up.y * along, puff.z + right.z * across + up.z * along)
				.setColor(colour).setUv(u, v).setOverlay(OverlayTexture.NO_OVERLAY).setLight(light).setNormal(at, .1617F, .8085F, -.566F);
	}

	private static long mix(long seed) {
		seed = (seed ^ seed >>> 30) * 0xBF58476D1CE4E5B9L;
		seed = (seed ^ seed >>> 27) * 0x94D049BB133111EBL;
		return seed ^ seed >>> 31;
	}

	/** The same numbers from 0 to 1 every time for one seed. */
	private static final class Dice {
		private long seed;

		Dice(long seed) {
			this.seed = seed;
		}

		float next() {
			seed += 0x9E3779B97F4A7C15L;
			return (mix(seed) >>> 40) / (float) (1 << 24);
		}
	}
}
