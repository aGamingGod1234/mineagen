package dev.agaminggod.mineagen.server.runtime.reflex;

import dev.agaminggod.mineagen.server.runtime.controller.SafeStep;
import java.util.Locale;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.item.Items;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * creeper.blockBlast: a run from a lit creeper that will not be out of its blast in time turns round and raises the shield
 * instead. A blocked blast does no harm; one taken in the back while running with the shield down does. The run still
 * comes first: the choice waits until the turn and the shield just fit into the rest of the fuse.
 */
final class BlastShield {
	private static final Logger LOGGER = LoggerFactory.getLogger(BlastShield.class);
	/** Vanilla's fuse: the creeper blows once it has swelled this many ticks. */
	static final int FUSE_TICKS = 30;
	/** {@link Creeper#getSwelling} counts the fuse over two ticks less. */
	private static final float SWELLING_SPAN = FUSE_TICKS - 2;
	/** A shield blocks from its fifth tick up; the turn runs meanwhile. One tick more for the key to arrive. */
	static final int RAISE_TICKS = 6;
	/** With this much fuse left the choice is made: the shield is up in time with three ticks to spare. */
	static final int CHOOSE_TICKS = 9;
	/** A sprinting body gains about this much a tick; a push or a fall gains more, for one tick only. */
	static final double MOST_GAIN = 0.29D;

	/** A blocked blast does no harm but still throws the body away from the creeper, about this many blocks. */
	private static final int THROWN_BLOCKS = 3;

	/** Whether being thrown along a yaw ends in lava or a damaging fall. Tests set it. */
	interface Behind { boolean unsafe(ServerPlayer player, float yaw); }
	Behind behind = (player, yaw) -> SafeStep.edgeWithin(player, yaw, THROWN_BLOCKS);

	private Creeper watched;
	private double lastDistance = Double.NaN;

	static boolean enabled() {
		return dev.agaminggod.mineagen.server.Switches.get("creeper.blockBlast");
	}

	/** Once a tick of the run: why the shield must come up now, or null to run on. */
	String due(ServerPlayer player, Creeper creeper) {
		double distance = player.position().distanceTo(creeper.position());
		double gain = creeper == watched && !Double.isNaN(lastDistance) ? distance - lastDistance : 0.0D;
		watched = creeper;
		lastDistance = distance;
		if (!creeper.isAlive() || creeper.getSwellDir() <= 0) return null;
		int left = ticksLeft(creeper.getSwelling(1.0F));
		if (!due(left, distance, gain, creeper.isPowered()) || !shieldReady(player)) return null;
		// Letting the keys go in the air would cut a hop over a gap short: the next tick on the ground decides.
		if (!player.onGround() && !player.isInWater()) return null;
		float away = (float) Math.toDegrees(Math.atan2(creeper.getX() - player.getX(), player.getZ() - creeper.getZ()));
		if (behind.unsafe(player, away)) return null;
		LOGGER.info("BLOCK_BLAST shield up at {} at health {}: the creeper is {} blocks away with {} ticks of fuse left",
				player.blockPosition().toShortString(), String.format(Locale.ROOT, "%.1f", player.getHealth()),
				String.format(Locale.ROOT, "%.1f", distance), left);
		return String.format(Locale.ROOT, "%.1f away with %d ticks of fuse left, the run would not clear the blast", distance, left);
	}

	static int ticksLeft(float swelling) {
		return Math.max(0, FUSE_TICKS - Math.round(swelling * SWELLING_SPAN));
	}

	/** Time is just enough for the shield, and running on at the last tick's pace ends inside the blast. */
	static boolean due(int ticksLeft, double distance, double gain, boolean powered) {
		if (ticksLeft > CHOOSE_TICKS || ticksLeft < RAISE_TICKS) return false;
		double clear = ReflexActions.SprintAway.BLAST_CLEAR * (powered ? 2.0D : 1.0D);
		return distance + Mth.clamp(gain, 0.0D, MOST_GAIN) * ticksLeft < clear;
	}

	private static boolean shieldReady(ServerPlayer player) {
		for (InteractionHand hand : InteractionHand.values()) {
			var item = player.getItemInHand(hand);
			if (item.is(Items.SHIELD)) return !player.getCooldowns().isOnCooldown(item);
		}
		return false;
	}
}
