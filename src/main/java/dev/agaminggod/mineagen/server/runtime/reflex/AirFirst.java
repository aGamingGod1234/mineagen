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
public final class AirFirst {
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

	/** {@code airRule}: the coordinator's own default-air is among the rules, so somebody takes the body up. */
	static Call call(ServerPlayer player, ActionType active, ReflexSensors.Memory memory, boolean airRule) {
		if (!on(player)) return Call.NONE;
		boolean low = airRule && player.isUnderWater() && player.getAirSupply() < AIR_LEFT
				&& (player.getLastHurtByMob() != null && player.tickCount - player.getLastHurtByMobTimestamp() <= ATTACKED_TICKS
						|| memory.drewWithin(player, ATTACKED_TICKS) != null)
				// With no way to air known, pressing up against a roof only gives the mob free hits: default-air's own 3 bubbles stand.
				&& (ReflexActions.airRoute(player) != null || dev.agaminggod.mineagen.server.perception.WaterAirFacts.wayBack(player) != null);
		return judge(low, walks(active) && !player.onGround(), () -> inReach(player));
	}

	static Call judge(boolean lowWithAWay, boolean swimmingWalk, java.util.function.BooleanSupplier mobInReach) {
		return new Call(lowWithAWay || swimmingWalk && !mobInReach.getAsBoolean(), lowWithAWay);
	}

	/** {@code active} is null between orders, which an immutable set refuses to look up. */
	static boolean walks(ActionType active) {
		return active != null && WALKS.contains(active);
	}

	/** Whether a walk swims on through a mob's hit: the defence stands aside for it, so nobody else takes the hit for the walk's. */
	public static boolean swimsOn(ServerPlayer player) {
		return on(player) && !player.onGround() && !inReach(player);
	}

	private static boolean on(ServerPlayer player) {
		return dev.agaminggod.mineagen.server.Switches.get("reflex.airFirst") && player.isInWater();
	}

	private static boolean inReach(ServerPlayer player) {
		var range = player.getAttackRangeWith(player.getMainHandItem());
		for (Mob mob : ReflexActions.watchers(player)) if (range.isInRange(player, mob.getBoundingBox(), 0.0D)) return true;
		return false;
	}
}
