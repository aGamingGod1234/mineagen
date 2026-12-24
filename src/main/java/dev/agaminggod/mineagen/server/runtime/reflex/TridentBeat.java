package dev.agaminggod.mineagen.server.runtime.reflex;

import dev.agaminggod.mineagen.server.WorldMemory;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.monster.zombie.Drowned;
import net.minecraft.world.item.Items;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * body.tridentBeat: the shield goes up before a drowned throws, as it does for a drawn bow. A drowned after a target lifts its
 * trident at once, throws it 41 ticks later and then every 40, from any distance in sight. Its arm stays up between throws, so
 * the beat is the only warning; the trident alone is seen too late to raise a shield and turn it.
 */
final class TridentBeat {
	private static final Logger LOGGER = LoggerFactory.getLogger(TridentBeat.class);
	/** Vanilla's ticks between two throws (Drowned's RangedAttackGoal). */
	static final int BEAT = 40;
	/** The shield rises this long before the throw: 5 ticks until it blocks, about 5 to turn. The flight comes on top. */
	static final int RAISE_BEFORE = 12;
	/** Held this long past the beat: the first throw comes one tick late, and each throw missed for want of sight adds one. From then on the trident in flight holds the shield. */
	static final int HOLD_AFTER = 4;
	private static final long LOG_EVERY = 200L;
	private static final Map<UUID, Long> LOGGED = WorldMemory.perWorld(new ConcurrentHashMap<>());

	private TridentBeat() {
	}

	/** Whether {@code mob} is about to throw its trident at a body that has a shield in hand. */
	static boolean throwing(Mob mob, ServerPlayer player) {
		if (!(mob instanceof Drowned) || !mob.isUsingItem() || !mob.getUseItem().is(Items.TRIDENT) || mob.getTarget() != player
				|| !due(mob.getTicksUsingItem()) || !dev.agaminggod.mineagen.server.Switches.get("body.tridentBeat")) return false;
		return player.getOffhandItem().is(Items.SHIELD) || player.getMainHandItem().is(Items.SHIELD);
	}

	static boolean due(int ticksLifted) {
		if (ticksLifted < BEAT - RAISE_BEFORE) return false;
		int beat = ticksLifted % BEAT;
		return beat >= BEAT - RAISE_BEFORE || beat <= HOLD_AFTER;
	}

	/** Once the drowned is the shooter the shield faces. */
	static void log(ServerPlayer player, Mob mob) {
		long now = player.level().getGameTime();
		Long last = LOGGED.get(player.getUUID());
		if (last != null && now >= last && now - last < LOG_EVERY) return;
		LOGGED.put(player.getUUID(), now);
		LOGGER.info("TRIDENT_BEAT {} shield up for a drowned {} blocks off, {} ticks into its beat", player.getScoreboardName(),
				Math.round(player.distanceTo(mob)), mob.getTicksUsingItem() % BEAT);
	}
}
