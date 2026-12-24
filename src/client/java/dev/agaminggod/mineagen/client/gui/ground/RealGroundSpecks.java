package dev.agaminggod.mineagen.client.gui.ground;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import dev.agaminggod.mineagen.client.compat.McClientCompat;
import dev.agaminggod.mineagen.client.mixin.ParticleEngineAccessor;
import dev.agaminggod.mineagen.client.mixin.ParticleGroupAccessor;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.particle.CampfireSmokeParticle;
import net.minecraft.client.particle.Particle;
import net.minecraft.client.particle.SingleQuadParticle;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.state.level.QuadParticleRenderState;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.server.level.ParticleStatus;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.AbstractFurnaceBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CampfireBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Every speck the game shows, in the window: smoke, flames, ash, drips, splashes, the dust round an enderman, the crumbs of
 * a broken block. All of them are the game's own particles. Those of blocks and biomes the game makes only round the
 * player, so here its own code makes them round the bot once more, for the window alone: they never come into the player's
 * world and nobody hears them. Client thread, and only while a window is on the screen.
 */
public final class RealGroundSpecks {
	private static final Logger LOGGER = LoggerFactory.getLogger(RealGroundSpecks.class);
	/** The game's own limit for one layer of particles. */
	private static final int MOST = 16_384;
	/** Every tick the game looks at this many places up to 16 blocks away, and as many up to 32. */
	private static final int TRIES = 667;
	/** The game shows no particle that starts farther from the player than this. */
	private static final double FURTHEST = 32 * 32;
	/** How far above or below the eyes the game looks for rain that lands. */
	private static final int RAIN_HIGH = 10;
	/** Ticks after which the air is as full as it stays: a window that opens makes up for them at once. */
	private static final int FULL = 100;
	/** So long may one picture spend on that; the next goes on with it. */
	private static final long SPEND_NANOS = 3_000_000L;
	/** How far the bot goes between two pictures before its old air means nothing. */
	private static final double JUMP = 16 * 16;
	private static final long CLOSED_NANOS = 1_000_000_000L;

	/** The window on the screen, null while there is none. */
	private static RealGroundSpecks open;
	/** Whether the game's code runs for the window now, so that what it makes is the window's alone. */
	private static boolean ours;
	/** Whether the game is making its own round the player: the window makes those round the bot itself. */
	private static boolean roundPlayer;
	/** Those, as long as the player's world has them, since some give off others later. */
	private static final Set<Particle> ROUND_PLAYER = Collections.newSetFromMap(new WeakHashMap<>());

	/**
	 * Where one started. {@code block} is the one at {@code source} that gave it off, null for what a mob, a blow or the like
	 * made; with {@code drifts} it is only in the air and tells nothing.
	 */
	record Birth(double x, double y, double z, BlockPos source, Block block, boolean drifts) {
		/** Whether the bot saw it start, where that would tell something: a mob round the corner, or that a furnace with its back to the bot burns. */
		boolean seen(GroundCells cells) {
			if (drifts || block != null && !(block instanceof AbstractFurnaceBlock)) return true;
			double fromX = x - cells.x, fromY = y - cells.y, fromZ = z - cells.z;
			int cellX = Mth.floor(fromX), cellY = Mth.floor(fromY), cellZ = Mth.floor(fromZ);
			if (cells.open(cellX, cellY, cellZ)) return cells.eyesSee(fromX, fromY, fromZ);
			// The crumbs of a block that the picture still has: what shows of it does so from the side.
			for (Direction side : Direction.values()) if (cells.eyesSee(cellX + .5 + side.getStepX(), cellY + .5 + side.getStepY(), cellZ + .5 + side.getStepZ())) return true;
			return false;
		}

		/** Whether it shows at this place: in the open, and with it the block it comes from. */
		boolean shows(RealGroundBlocks blocks, double nowX, double nowY, double nowZ) {
			GroundCells cells = blocks.cells;
			if (!cells.open(Mth.floor(nowX) - cells.x, Mth.floor(nowY) - cells.y, Mth.floor(nowZ) - cells.z)) return false;
			return drifts || block == null || blocks.state(source.getX() - cells.x, source.getY() - cells.y, source.getZ() - cells.z).is(block);
		}
	}

	private static final class Speck {
		private final Particle particle;
		/** The window's own: nobody else moves it on. */
		private final boolean own;
		private Birth birth;
		private boolean seen;
		/** The view of the land in which that was last looked at. */
		private GroundCells asked;

		private Speck(Particle particle, boolean own, Birth birth) {
			this.particle = particle;
			this.own = own;
			this.birth = birth;
		}
	}

	/** One as the game would draw it, counted from the camera. */
	record Quad(float x, float y, float z, float turnX, float turnY, float turnZ, float turnW, float size, float u0, float u1, float v0, float v1, int colour, int light) {
	}

	/** Takes down what the game's particles hand in for drawing. */
	private static final class Sheet extends QuadParticleRenderState {
		private final Map<SingleQuadParticle.Layer, List<Quad>> quads = new LinkedHashMap<>();

		@Override
		public void add(SingleQuadParticle.Layer layer, float x, float y, float z, float turnX, float turnY, float turnZ, float turnW, float size, float u0, float u1, float v0, float v1, int colour, int light) {
			quads.computeIfAbsent(layer, any -> new ArrayList<>()).add(new Quad(x, y, z, turnX, turnY, turnZ, turnW, size, u0, u1, v0, v1, colour, light));
		}
	}

	/** The window's camera, for the particles that turn to it. */
	private static final class Eye extends Camera {
		private Quaternionf orientation = new Quaternionf();

		private void look(Vec3 from, float yaw, Quaternionf orientation) {
			setPosition(from);
			setRotation(yaw, 30F);
			this.orientation = orientation;
		}

		@Override
		public Quaternionf rotation() {
			return orientation;
		}
	}

	private final List<Speck> specks = new ArrayList<>();
	/** Those made since the last tick. */
	private final List<Speck> born = new ArrayList<>();
	private final RandomSource random = RandomSource.create();
	private Eye eye;
	private ClientLevel level;
	private Vec3 eyes = Vec3.ZERO;
	private long time;
	private long due;
	private long drawnAt;
	private boolean warned;

	/** Where the game takes the viewer to be when it makes a particle. */
	public static Vec3 viewer(Vec3 player) {
		return ours ? open.eyes : player;
	}

	/** The game makes one here, {@code anyway} however far it is; the window has it too when only the player is too far from it. */
	public static void make(boolean anyway, double x, double y, double z, Runnable game) {
		if (ours || roundPlayer || anyway || !watching() || open.eyes.distanceToSqr(x, y, z) > FURTHEST
				|| McClientCompat.mainCamera(Minecraft.getInstance()).position().distanceToSqr(x, y, z) <= FURTHEST) {
			game.run();
			return;
		}
		ours = true;
		try {
			game.run();
		} catch (RuntimeException error) {
			// Without the window the game would not have made it, so the player must not lose the game to it.
			open.leftOut(error);
		} finally {
			ours = false;
		}
	}

	/** The game does something round the player that the window does round the bot. */
	public static void roundPlayer(Runnable game) {
		boolean before = roundPlayer;
		roundPlayer = true;
		try {
			game.run();
		} finally {
			roundPlayer = before;
		}
	}

	public static boolean isRoundPlayer(Particle particle) {
		return !ROUND_PLAYER.isEmpty() && ROUND_PLAYER.contains(particle);
	}

	public static boolean silent() {
		return ours;
	}

	/** The game has a new particle. True when it is the window's alone and must not come into the player's world. */
	public static boolean takes(Particle particle) {
		if (ours) open.add(particle, true);
		return ours;
	}

	/** The player's world gets this one; the window shows it too when it is near the bot. */
	public static void shares(Particle particle) {
		if (!watching()) return;
		if (roundPlayer) ROUND_PLAYER.add(particle);
		else open.add(particle, false);
	}

	/** The player's world loses all of its particles, or ends. */
	public static void gone() {
		ROUND_PLAYER.clear();
		if (open == null) return;
		open.specks.removeIf(speck -> !speck.own);
		open.born.removeIf(speck -> !speck.own);
		open = null;
	}

	private static boolean watching() {
		if (open != null && System.nanoTime() - open.drawnAt > CLOSED_NANOS) {
			open = null;
			ROUND_PLAYER.clear();
		}
		return open != null;
	}

	private void add(Particle particle, boolean own) {
		if (specks.size() + born.size() >= MOST || !own && !(particle instanceof SingleQuadParticle)) return;
		AABB box = particle.getBoundingBox();
		double x = (box.minX + box.maxX) / 2, y = box.minY, z = (box.minZ + box.maxZ) / 2;
		if (eyes.distanceToSqr(x, y, z) > 2 * FURTHEST) return;
		// Campfires send up their smoke by themselves, unlike the other blocks, and half of it starts above them.
		BlockPos fire = particle instanceof CampfireSmokeParticle ? campfire(BlockPos.containing(x, y, z)) : null;
		born.add(new Speck(particle, own, new Birth(x, y, z, fire, fire == null ? null : level.getBlockState(fire).getBlock(), false)));
	}

	private BlockPos campfire(BlockPos smoke) {
		for (BlockPos at : new BlockPos[] {smoke, smoke.below()}) if (level.getBlockState(at).getBlock() instanceof CampfireBlock) return at;
		return null;
	}

	private void leftOut(RuntimeException error) {
		if (!warned) LOGGER.warn("The control center's window leaves out some particles, which could not be made", error);
		warned = true;
	}

	/** Brings the air up to the game's time now, for eyes at this place. */
	void follow(ClientLevel level, Vec3 eyes) {
		long now = level.getGameTime(), passed = now - time;
		// A slow server sets the clock back a little every second.
		boolean anew = level != this.level || Math.abs(passed) > FULL || eyes.distanceToSqr(this.eyes) > JUMP;
		this.level = level;
		this.eyes = eyes;
		time = now;
		drawnAt = System.nanoTime();
		open = this;
		due = anew ? FULL : Math.min(FULL, due + Math.max(0, passed));
		if (anew) {
			specks.clear();
			born.clear();
			// Smoke over a campfire stands for longer than the window makes up for.
			((ParticleEngineAccessor) Minecraft.getInstance().particleEngine).mineagen$particles().values()
					.forEach(group -> ((ParticleGroupAccessor) group).mineagen$particles().forEach(particle -> {
						if (particle instanceof CampfireSmokeParticle) add(particle, false);
					}));
		}
		ours = true;
		try {
			for (; due > 0 && System.nanoTime() - drawnAt < SPEND_NANOS; due--) tick();
		} catch (RuntimeException error) {
			// Another mod's block, for example.
			leftOut(error);
		} finally {
			ours = false;
		}
		specks.addAll(born);
		born.clear();
	}

	/** One tick: what is there moves on, then the game's own code makes new ones. */
	private void tick() {
		specks.addAll(born);
		born.clear();
		specks.removeIf(speck -> {
			if (speck.own) speck.particle.tick();
			return !speck.particle.isAlive();
		});
		BlockPos middle = BlockPos.containing(eyes);
		BlockPos.MutableBlockPos at = new BlockPos.MutableBlockPos();
		for (int i = 0; i < 2 * TRIES; i++) {
			int before = born.size();
			level.doAnimateTick(middle.getX(), middle.getY(), middle.getZ(), i < TRIES ? 16 : 32, random, null, at);
			if (born.size() > before) from(before, level.getBlockState(at), at.immutable());
		}
		int before = born.size();
		rain(middle);
		from(before, Blocks.AIR.defaultBlockState(), null);
	}

	/** What was made since then comes from this block; from air or water it only drifts, and a drip under its block goes by where it hangs. */
	private void from(int before, BlockState state, BlockPos source) {
		boolean drifts = state.isAir() || state.is(Blocks.WATER) || state.is(Blocks.BUBBLE_COLUMN);
		for (Speck speck : born.subList(before, born.size())) if (drifts || speck.birth.y >= source.getY()) speck.birth = new Birth(speck.birth.x, speck.birth.y, speck.birth.z, source, state.getBlock(), drifts);
	}

	/** Splashes where the rain lands, by the game's own numbers. */
	private void rain(BlockPos middle) {
		float rain = level.getRainLevel(1F);
		if (rain <= 0F) return;
		Minecraft minecraft = Minecraft.getInstance();
		int reach = minecraft.options.weatherRadius().get(), wide = 2 * reach + 1;
		int drops = (int) (.225F * wide * wide * rain * rain) / (minecraft.options.particles().get() == ParticleStatus.DECREASED ? 2 : 1);
		for (int i = 0; i < drops; i++) {
			int x = middle.getX() + random.nextInt(wide) - reach, z = middle.getZ() + random.nextInt(wide) - reach;
			BlockPos above = new BlockPos(x, level.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z), z), on = above.below();
			if (above.getY() <= level.getMinY() || Math.abs(above.getY() - middle.getY()) > RAIN_HIGH
					|| level.getBiome(above).value().getPrecipitationAt(above, level.getSeaLevel()) != Biome.Precipitation.RAIN) continue;
			double across = random.nextDouble(), along = random.nextDouble();
			BlockState state = level.getBlockState(on);
			boolean hot = state.getFluidState().is(FluidTags.LAVA) || state.is(Blocks.MAGMA_BLOCK) || CampfireBlock.isLitCampfire(state);
			double top = Math.max(state.getCollisionShape(level, on).max(Direction.Axis.Y, across, along), state.getFluidState().getHeight(level, on));
			level.addParticle(hot ? ParticleTypes.SMOKE : ParticleTypes.RAIN, x + across, on.getY() + top, z + along, 0, 0, 0);
		}
	}

	/** Those that show, as the game draws them for this camera. */
	Map<SingleQuadParticle.Layer, List<Quad>> quads(RealGroundBlocks blocks, Vec3 camera, float yaw, Quaternionf orientation, float partial) {
		if (eye == null) eye = new Eye();
		eye.look(camera, yaw, orientation);
		Sheet sheet = new Sheet();
		specks.removeIf(speck -> {
			if (!(speck.particle instanceof SingleQuadParticle quad)) return false;
			AABB box = quad.getBoundingBox();
			if (!speck.birth.shows(blocks, (box.minX + box.maxX) / 2, box.minY, (box.minZ + box.maxZ) / 2)) return false;
			if (!speck.seen && speck.asked != blocks.cells) {
				speck.asked = blocks.cells;
				speck.seen = speck.birth.seen(blocks.cells);
			}
			if (!speck.seen) return false;
			try {
				quad.extract(sheet, eye, partial);
				return false;
			} catch (RuntimeException error) {
				if (!warned) LOGGER.warn("The control center's window leaves out {}, which could not be drawn", quad, error);
				return warned = true;
			}
		});
		return sheet.quads;
	}

	/**
	 * Client thread, for each picture of the window: first the solid ones, and once its water and glass are there the
	 * {@code clear} ones, as in the game. {@code pose} counts from the camera. False when there are none.
	 */
	public static boolean submit(RealGroundState state, PoseStack pose, SubmitNodeCollector to, boolean clear) {
		boolean any = false;
		Vector3f into = state.view().getNormalizedRotation(new Quaternionf()).conjugate().transform(new Vector3f(0, 0, 1));
		for (Map.Entry<SingleQuadParticle.Layer, List<Quad>> one : state.specks().entrySet()) {
			SingleQuadParticle.Layer layer = one.getKey();
			List<Quad> quads = one.getValue();
			if (layer.translucent() != clear) continue;
			any = true;
			// From the far end to the near one.
			if (clear) quads.sort(Comparator.comparingDouble(quad -> quad.x * into.x + quad.y * into.y + quad.z * into.z));
			to.submitCustomGeometry(pose, clear ? RenderTypes.entityTranslucent(layer.textureAtlasLocation()) : RenderTypes.entityCutout(layer.textureAtlasLocation()), (at, buffer) -> {
				Quaternionf turn = new Quaternionf();
				Vector3f corner = new Vector3f();
				for (Quad quad : quads) {
					turn.set(quad.turnX, quad.turnY, quad.turnZ, quad.turnW);
					corner(at, buffer, quad, turn, corner, 1, -1, quad.u1, quad.v1);
					corner(at, buffer, quad, turn, corner, 1, 1, quad.u1, quad.v0);
					corner(at, buffer, quad, turn, corner, -1, 1, quad.u0, quad.v0);
					corner(at, buffer, quad, turn, corner, -1, -1, quad.u0, quad.v1);
				}
			});
		}
		return any;
	}

	/** Turned to the game's lamp for the level, which gives its full light in every dimension: particles have no shaded side. */
	private static void corner(PoseStack.Pose at, VertexConsumer buffer, Quad quad, Quaternionf turn, Vector3f corner, int side, int high, float u, float v) {
		turn.transform(corner.set(side, high, 0)).mul(quad.size).add(quad.x, quad.y, quad.z);
		buffer.addVertex(at, corner.x, corner.y, corner.z).setColor(quad.colour).setUv(u, v).setOverlay(OverlayTexture.NO_OVERLAY).setLight(quad.light).setNormal(at, .1617F, .8085F, -.566F);
	}
}
