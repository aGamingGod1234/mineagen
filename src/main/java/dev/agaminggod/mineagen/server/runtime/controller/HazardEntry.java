package dev.agaminggod.mineagen.server.runtime.controller;

import net.minecraft.server.level.ServerPlayer;

/**
 * The one hazard stop rule for every model action: stop when the body newly enters damaging lava or touches fire
 * ({@link HazardExits#contact}). Burning alone never stops anything; contact present at the start only sets the
 * baseline. A fire-immune body touches nothing, so lava that turns damaging again stops it like a new entry.
 */
public final class HazardEntry {
	public static final String IN_LAVA = "IN_LAVA";
	public static final String ON_FIRE = "ON_FIRE";

	private boolean started;
	private boolean lava;
	private boolean fire;

	/** One tick for this body; IN_LAVA or ON_FIRE on the tick it newly enters damaging lava or fire, otherwise null. */
	public String observe(ServerPlayer player) {
		return observe(HazardExits.fireResistant(player) ? null : HazardExits.contact(player));
	}

	/** One tick, given the damaging contact (null when none or the body is immune). */
	String observe(HazardExits.Contact contact) {
		boolean inLava = contact == HazardExits.Contact.LAVA;
		boolean inFire = contact == HazardExits.Contact.FIRE;
		String code = null;
		if (started) {
			if (inLava && !lava) code = IN_LAVA;
			else if (inFire && !fire) code = ON_FIRE;
		}
		started = true;
		lava = inLava;
		fire = inFire;
		return code;
	}
}
