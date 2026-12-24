package dev.agaminggod.mineagen.server.runtime.reflex;

import dev.agaminggod.mineagen.protocol.ActionType;
import java.util.EnumSet;
import java.util.Set;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Mob;

/**
 * reflex.airFirst: in water, air and the way out come before the stand against a mob. A stand holds the body where it is, and
 * a sword does not reach a drowned that throws its trident.
 */
final class AirFirst {
	/** Under attack the body goes up for air with this much left (10 s), not at default-air's 3 bubbles. */
	static final int AIR_LEFT = 200;
	private static final int ATTACKED_TICKS = 80;
	private static final Set<ActionType> WALKS = Set.copyOf(EnumSet.of(ActionType.TRAVEL_TO, ActionType.MOVE_TO, ActionType.NAVIGATE_TO));

	private AirFirst() {
	}

	/** What the switch changes this tick: {@code aside}: defend and the arrow dodge leave the body alone; {@code up}: default-air takes it. */
	record Call(boolean aside, boolean up) {
		static final Call NONE = new Call(false, false);
	}

	static Call call(ServerPlayer player, ActionType active, ReflexSensors.Memory memory) {
		if (!dev.agaminggod.mineagen.server.Switches.get("reflex.airFirst") || !player.isInWater()) return Call.NONE;
		boolean attacked = player.getLastHurtByMob() != null && player.tickCount - player.getLastHurtByMobTimestamp() <= ATTACKED_TICKS
				|| memory.drewWithin(player, ATTACKED_TICKS) != null;
		return judge(player.isUnderWater(), player.getAirSupply(), attacked, WALKS.contains(active) && !player.onGround(), inReach(player));
	}

	static Call judge(boolean under, int air, boolean attacked, boolean swimmingWalk, boolean mobInReach) {
		boolean up = under && air < AIR_LEFT;
		return new Call(up || swimmingWalk && !mobInReach, up && attacked);
	}

	private static boolean inReach(ServerPlayer player) {
		var range = player.getAttackRangeWith(player.getMainHandItem());
		for (Mob mob : ReflexActions.watchers(player)) if (range.isInRange(player, mob.getBoundingBox(), 0.0D)) return true;
		return false;
	}
}
