package dev.agaminggod.mineagen.server.runtime;

import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.item.ItemEntity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Who threw each stack a body dropped, and whether the body picked it up again. A long run's vanilla counters showed
 * 42,730 cobble-family drop units against 27,173 picked up, with no way to tell which path threw them or whether the
 * same blocks came back (issue #335). Every drop path names its cause; each throw and each pickup of a thrown stack is
 * one server log line ("Mineagen drop:" / "Mineagen drop picked up:"), so a run's log gives the counts per cause.
 */
public final class ItemDropLedger {
	private static final Logger LOGGER = LoggerFactory.getLogger(ItemDropLedger.class);

	/** The path that threw the stack. */
	public enum Cause {
		/** dig_to making room for a block's drop with a full inventory. */
		DIG,
		/** The kill-drop collector making room for loot. */
		KILL_DROP,
		/** A barter throwing gold to piglins or junk returns away. */
		BARTER,
		/** The drop_item action: the model's own drop, or a coordinator helper's (obtain make-room). */
		DROP_ITEM,
		/** A menu remainder or cursor stack with no inventory room. */
		MENU;

		String label() {
			return name().toLowerCase(Locale.ROOT);
		}
	}

	/** Thrown stacks remembered for the pickup match; older ones are forgotten first. */
	static final int REMEMBERED = 4096;

	/** {stacks thrown, units thrown, units picked up again} per cause, all bodies together. */
	private static final Map<Cause, long[]> TOTALS = new EnumMap<>(Cause.class);
	private static final LinkedHashMap<UUID, Cause> THROWN = new LinkedHashMap<>(16, 0.75F, false) {
		@Override
		protected boolean removeEldestEntry(Map.Entry<UUID, Cause> eldest) {
			return size() > REMEMBERED;
		}
	};

	private ItemDropLedger() {
	}

	/** Counts {@code dropped} (null when the world refused the drop) against {@code cause}. Returns {@code dropped}. */
	public static ItemEntity record(ServerPlayer player, Cause cause, ItemEntity dropped) {
		if (dropped == null || dropped.getItem().isEmpty()) return dropped;
		int count = dropped.getItem().getCount();
		synchronized (TOTALS) {
			long[] totals = TOTALS.computeIfAbsent(cause, ignored -> new long[3]);
			totals[0]++;
			totals[1] += count;
			THROWN.put(dropped.getUUID(), cause);
		}
		LOGGER.info("Mineagen drop: player={} cause={} item={} count={}", name(player), cause.label(),
				BuiltInRegistries.ITEM.getKey(dropped.getItem().getItem()), count);
		return dropped;
	}

	/** A body's pickup of {@code gained} items from the item entity {@code dropId}: counted when a body threw it. */
	public static void pickedUp(ServerPlayer player, UUID dropId, String itemId, int gained) {
		if (gained <= 0) return;
		Cause cause;
		synchronized (TOTALS) {
			cause = THROWN.get(dropId);
			if (cause == null) return;
			TOTALS.computeIfAbsent(cause, ignored -> new long[3])[2] += gained;
		}
		LOGGER.info("Mineagen drop picked up: player={} cause={} item={} count={}", name(player), cause.label(), itemId, gained);
	}

	/** {stacks thrown, units thrown, units picked up again} for {@code cause}. */
	public static long[] totals(Cause cause) {
		synchronized (TOTALS) {
			long[] totals = TOTALS.get(cause);
			return totals == null ? new long[3] : totals.clone();
		}
	}

	/** One line in cause order: "dig 3 stacks/150 units/40 back, ...", or "none". */
	public static String summary() {
		StringBuilder line = new StringBuilder();
		for (Cause cause : Cause.values()) {
			long[] totals = totals(cause);
			if (totals[0] == 0) continue;
			if (!line.isEmpty()) line.append(", ");
			line.append(cause.label()).append(' ').append(totals[0]).append(" stacks/").append(totals[1]).append(" units/").append(totals[2]).append(" back");
		}
		return line.isEmpty() ? "none" : line.toString();
	}

	private static String name(ServerPlayer player) {
		return player == null ? "?" : player.getGameProfile().name();
	}
}
