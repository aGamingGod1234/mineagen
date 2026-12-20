package dev.agaminggod.mineagen.server.runtime.controller;

import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.function.Supplier;
import net.minecraft.core.BlockPos;

/**
 * The action call a hand passage counts against. One call can tick several travel controllers (retrace legs, escape
 * and rest walks), and all of them share its single hand-dug column. Outside a call, each controller keeps its own.
 */
public final class HandPassageCall {
	private static final ThreadLocal<Object> CURRENT = new ThreadLocal<>();
	private static final Map<Object, BlockPos> COLUMNS = Collections.synchronizedMap(new WeakHashMap<>());

	private HandPassageCall() {
	}

	/** Runs one tick of {@code call}'s controller with that call in scope. */
	public static <T> T tick(Object call, Supplier<T> tick) {
		Object previous = CURRENT.get();
		CURRENT.set(call);
		try {
			return tick.get();
		} finally {
			if (previous == null) CURRENT.remove();
			else CURRENT.set(previous);
		}
	}

	/** The call in scope, or null when a controller is ticked directly. */
	static Object current() {
		return CURRENT.get();
	}

	/** The column {@code call} has dug by hand, or null. */
	static BlockPos column(Object call) {
		return COLUMNS.get(call);
	}

	/** Records {@code base} as {@code call}'s column unless it already has one. */
	static void claim(Object call, BlockPos base) {
		COLUMNS.putIfAbsent(call, base);
	}
}
