package dev.agaminggod.mineagen.client.gui.ground;

import dev.agaminggod.mineagen.client.gui.ground.RealGroundSmoke.Kind;
import dev.agaminggod.mineagen.client.gui.ground.RealGroundSmoke.Puff;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.particles.ParticleType;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.server.level.ParticleStatus;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.attribute.AmbientParticle;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CampfireBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.material.FlowingFluid;
import net.minecraft.world.level.material.FluidState;

/**
 * What drifts in the air round the bot as the game has it round the player: the ash and spores of the Nether, the specks
 * in water, and the splashes of rain. They start and move by the game's own numbers, tick by tick; nothing is added to
 * the world. Client thread, and only while a window is on the screen.
 */
final class RealGroundAir {
	/** The game's own limit for one layer of particles. */
	static final int MOST = 16_384;
	/** Every tick the game looks at this many places up to 16 blocks away, and as many up to 32. */
	private static final int TRIES = 667;
	/** The game shows no particle that starts farther away than this. */
	private static final int FURTHEST = 32;
	/** No biome of the game's lets more than 0.118 of the places it looks at give a speck, so the others need no look at the world. */
	private static final float LIKELIEST = .125F;
	/** Ticks after which everything has gone: a window that opens finds the air as full as it stays. */
	static final int FULL = 100;
	/** How far the bot goes between two pictures before its old air means nothing. */
	private static final int JUMP = 16;

	/** What the air's makers ask of the world. */
	interface Place {
		/** What the biome lets drift here; nothing inside a full block. */
		List<AmbientParticle> ambient(BlockPos at);

		/** Water that stands or falls, in which the game shows specks. */
		boolean specks(BlockPos at);

		/** The height a raindrop lands at in this column, or not a number where none does; {@code across} and {@code along} are its place in the block. */
		double lands(int x, int z, double across, double along);

		/** Whether rain turns to smoke on what lies under this height. */
		boolean hot(int x, double y, int z);
	}

	private static final class Mote {
		private final Kind kind;
		private double x, y, z, oldX, oldY, oldZ, goX, goY, goZ;
		private float size;
		private int life;
		private int age;
		private int picture;
		private float shade = 1F;
		/** What a splash jumped from, and comes to rest on. */
		private final double floor;

		private Mote(Kind kind, double x, double y, double z) {
			this.kind = kind;
			oldX = this.x = x;
			floor = oldY = this.y = y;
			oldZ = this.z = z;
		}
	}

	private final List<Mote> motes = new ArrayList<>();
	private final RandomSource random;
	private ClientLevel level;
	private BlockPos eyes = BlockPos.ZERO;
	private long time;

	RealGroundAir(RandomSource random) {
		this.random = random;
	}

	/** Brings the air up to the game's time now, for eyes at this place. */
	void follow(ClientLevel level, BlockPos eyes) {
		long now = level.getGameTime(), ticks = now - time;
		if (level != this.level || ticks > FULL || !eyes.closerThan(this.eyes, JUMP)) {
			motes.clear();
			ticks = FULL;
		}
		this.level = level;
		this.eyes = eyes;
		time = now;
		if (ticks <= 0) return;
		Minecraft minecraft = Minecraft.getInstance();
		ParticleStatus wanted = minecraft.options.particles().get();
		float rain = level.getRainLevel(1F);
		int reach = minecraft.options.weatherRadius().get(), drops = (int) (.225F * (2 * reach + 1) * (2 * reach + 1) * rain * rain) / (wanted == ParticleStatus.DECREASED ? 2 : 1);
		Place place = place(level, eyes);
		for (long tick = 0; tick < ticks; tick++) tick(place, eyes, reach, drops, switch (wanted) {
			case ALL -> 1F;
			case DECREASED -> 2 / 3F;
			case MINIMAL -> 0F;
		});
	}

	/** One tick: what is there moves on, then new ones start. Of those only this {@code share} is wanted by the player's settings. */
	void tick(Place place, BlockPos eyes, int reach, int drops, float share) {
		motes.removeIf(mote -> !moves(mote));
		BlockPos.MutableBlockPos at = new BlockPos.MutableBlockPos();
		for (int i = 0; i < 2 * TRIES; i++) {
			float luck = random.nextFloat();
			if (luck >= LIKELIEST) continue;
			int far = i < TRIES ? 16 : 32;
			at.set(eyes.getX() + random.nextInt(far) - random.nextInt(far), eyes.getY() + random.nextInt(far) - random.nextInt(far), eyes.getZ() + random.nextInt(far) - random.nextInt(far));
			for (AmbientParticle speck : place.ambient(at)) if (luck <= speck.probability()) start(kind(speck.particle().getType()), at, eyes, share);
			if (luck < .1F && place.specks(at)) start(Kind.UNDERWATER, at, eyes, share);
		}
		for (int i = 0; i < drops; i++) {
			int x = eyes.getX() + random.nextInt(2 * reach + 1) - reach, z = eyes.getZ() + random.nextInt(2 * reach + 1) - reach;
			double across = random.nextDouble(), along = random.nextDouble(), y = place.lands(x, z, across, along);
			if (Math.abs(y - eyes.getY()) <= 10) start(place.hot(x, y, z) ? Kind.SMOKE : Kind.SPLASH, x + across, y, z + along, share);
		}
	}

	private static Kind kind(ParticleType<?> type) {
		return type == ParticleTypes.WHITE_ASH ? Kind.WHITE_ASH : type == ParticleTypes.ASH ? Kind.ASH
				: type == ParticleTypes.CRIMSON_SPORE ? Kind.CRIMSON_SPORE : type == ParticleTypes.WARPED_SPORE ? Kind.WARPED_SPORE : null;
	}

	private void start(Kind kind, BlockPos in, BlockPos eyes, float share) {
		if (kind == null || in.distSqr(eyes) > FURTHEST * FURTHEST) return;
		start(kind, in.getX() + random.nextDouble(), in.getY() + random.nextDouble(), in.getZ() + random.nextDouble(), share);
	}

	private void start(Kind kind, double x, double y, double z, float share) {
		if (motes.size() >= MOST || random.nextFloat() >= share) return;
		Mote mote = new Mote(kind, x, y, z);
		mote.size = .1F + .1F * random.nextFloat();
		float quick = random.nextFloat() * .8F + .2F;
		switch (kind) {
			case WHITE_ASH -> {
				push(mote, 0, 0, 0);
				ash(mote, quick);
				mote.goX += random.nextFloat() * -1.9 * random.nextFloat() * .1;
				mote.goY += random.nextFloat() * -.5 * random.nextFloat() * .5;
				mote.goZ += random.nextFloat() * -1.9 * random.nextFloat() * .1;
			}
			case ASH -> {
				push(mote, 0, 0, 0);
				ash(mote, quick);
				mote.shade = random.nextFloat() * .5F;
			}
			case CRIMSON_SPORE, WARPED_SPORE -> {
				push(mote, 0, kind == Kind.WARPED_SPORE ? random.nextFloat() * -1.9 * random.nextFloat() * .1 : 0, 0);
				hanging(mote, quick, .6F);
			}
			case UNDERWATER -> hanging(mote, quick, .2F);
			case SPLASH -> {
				push(mote, 0, 0, 0);
				mote.goX *= .3;
				mote.goY = random.nextFloat() * .2 + .1;
				mote.goZ *= .3;
				mote.life = (int) (8 / quick);
				mote.picture = random.nextInt(4);
			}
			case SMOKE -> {
				push(mote, 0, 0, 0);
				mote.goX *= .1;
				mote.goY *= .1;
				mote.goZ *= .1;
				mote.size *= .75F;
				mote.life = (int) (8 / quick);
				mote.shade = random.nextFloat() * .3F;
			}
			default -> throw new IllegalArgumentException("Nothing in the air: " + kind);
		}
		motes.add(mote);
	}

	/** The game's own push for a new particle: any way at all, and a little up. */
	private void push(Mote mote, double x, double y, double z) {
		x += (random.nextFloat() * 2 - 1) * .4;
		y += (random.nextFloat() * 2 - 1) * .4;
		z += (random.nextFloat() * 2 - 1) * .4;
		double speed = (random.nextFloat() + random.nextFloat() + 1) * .06 / Math.sqrt(x * x + y * y + z * z);
		mote.goX = x * speed;
		mote.goY = y * speed + .1;
		mote.goZ = z * speed;
	}

	private static void ash(Mote mote, float quick) {
		mote.goX *= .1;
		mote.goY *= -.1;
		mote.goZ *= .1;
		mote.size *= .75F;
		mote.life = (int) (20 / quick);
	}

	private void hanging(Mote mote, float quick, float least) {
		mote.oldY = mote.y -= .125;
		mote.size *= random.nextFloat() * .6F + least;
		mote.life = (int) (16 / quick);
	}

	/** False once it is gone. */
	private boolean moves(Mote mote) {
		if (mote.age++ >= mote.life) return false;
		mote.oldX = mote.x;
		mote.oldY = mote.y;
		mote.oldZ = mote.z;
		mote.goY -= switch (mote.kind) {
			case WHITE_ASH -> .0005;
			case ASH -> .004;
			case SMOKE -> -.004;
			case SPLASH -> .06;
			default -> 0;
		};
		mote.x += mote.goX;
		mote.y += mote.goY;
		mote.z += mote.goZ;
		double keeps = switch (mote.kind) {
			case WHITE_ASH, ASH, SMOKE -> .96;
			case SPLASH -> .98;
			default -> 1;
		};
		mote.goX *= keeps;
		mote.goY *= keeps;
		mote.goZ *= keeps;
		if (mote.kind != Kind.SPLASH || mote.y > mote.floor) return true;
		mote.y = mote.floor;
		mote.goX *= .7;
		mote.goY = 0;
		mote.goZ *= .7;
		return random.nextFloat() >= .5F;
	}

	/** For the checks: how much there is, seen or not. */
	int count() {
		return motes.size();
	}

	/** Those in the open space the bot has seen, counted from the picture's middle. */
	List<Puff> puffs(GroundCells cells, float partial) {
		List<Puff> puffs = new ArrayList<>();
		for (Mote mote : motes) {
			float x = (float) (Mth.lerp(partial, mote.oldX, mote.x) - cells.x), y = (float) (Mth.lerp(partial, mote.oldY, mote.y) - cells.y), z = (float) (Mth.lerp(partial, mote.oldZ, mote.z) - cells.z);
			if (!cells.open(Mth.floor(x), Mth.floor(y), Mth.floor(z))) continue;
			boolean swells = mote.kind == Kind.WHITE_ASH || mote.kind == Kind.ASH || mote.kind == Kind.SMOKE;
			float size = swells ? mote.size * Math.min(1F, (mote.age + partial) / mote.life * 32F) : mote.size;
			puffs.add(new Puff(mote.kind, x, y, z, size, mote.kind == Kind.SMOKE ? 7 - Math.min(mote.age, mote.life) * 7 / mote.life : mote.picture, mote.shade, 1F));
		}
		return puffs;
	}

	private static Place place(ClientLevel level, BlockPos eyes) {
		return new Place() {
			@Override
			public List<AmbientParticle> ambient(BlockPos at) {
				List<AmbientParticle> here = level.environmentAttributes().getValue(EnvironmentAttributes.AMBIENT_PARTICLES, at);
				return here.isEmpty() || level.getBlockState(at).isCollisionShapeFullBlock(level, at) ? List.of() : here;
			}

			@Override
			public boolean specks(BlockPos at) {
				FluidState fluid = level.getFluidState(at);
				return fluid.is(FluidTags.WATER) && (fluid.isSource() || fluid.getValue(FlowingFluid.FALLING));
			}

			@Override
			public double lands(int x, int z, double across, double along) {
				BlockPos above = new BlockPos(x, level.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z), z), on = above.below();
				if (above.getY() <= level.getMinY() || level.getBiome(above).value().getPrecipitationAt(above, level.getSeaLevel()) != Biome.Precipitation.RAIN) return Double.NaN;
				double block = level.getBlockState(on).getCollisionShape(level, on).max(Direction.Axis.Y, across, along);
				return on.getY() + Math.max(block, level.getFluidState(on).getHeight(level, on));
			}

			@Override
			public boolean hot(int x, double y, int z) {
				BlockPos on = new BlockPos(x, level.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z) - 1, z);
				BlockState state = level.getBlockState(on);
				return state.getFluidState().is(FluidTags.LAVA) || state.is(Blocks.MAGMA_BLOCK) || CampfireBlock.isLitCampfire(state);
			}
		};
	}
}
