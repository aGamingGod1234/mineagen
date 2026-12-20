package dev.agaminggod.mineagen.server.runtime.controller;

import net.minecraft.core.BlockPos;

/** One hand-dug column per action call, shared by every travel controller the call ticks, nested or not. */
public final class HandPassageCallVerification {
	private static int assertions;

	private HandPassageCallVerification() {
	}

	public static void main(String[] arguments) {
		System.out.println("PASS: " + verify() + " hand passage call assertions");
	}

	public static int verify() {
		assertions = 0;
		Object first = new Object(), second = new Object();
		BlockPos wall = new BlockPos(4, 64, 0), later = new BlockPos(9, 64, 0);
		check(HandPassageCall.current() == null, "no call is in scope outside a tick");
		HandPassageCall.tick(first, () -> {
			check(HandPassageCall.current() == first, "the ticking call is in scope");
			check(HandPassageCall.column(first) == null, "a new call has no column");
			HandPassageCall.claim(first, wall);
			// A nested leg's tick runs inside its parent's: it sees the same call and its column.
			HandPassageCall.tick(first, () -> {
				check(wall.equals(HandPassageCall.column(HandPassageCall.current())), "a nested leg sees the call's column");
				HandPassageCall.claim(HandPassageCall.current(), later);
				return null;
			});
			check(wall.equals(HandPassageCall.column(first)), "a second column does not replace the first");
			return null;
		});
		check(HandPassageCall.current() == null, "the scope ends with the tick");
		check(wall.equals(HandPassageCall.column(first)), "the column lasts across ticks of the same call");
		check(HandPassageCall.column(second) == null, "another call starts with no column");
		try {
			HandPassageCall.tick(second, () -> { throw new IllegalStateException("tick failed"); });
		} catch (IllegalStateException expected) {
			check(HandPassageCall.current() == null, "a failed tick still ends the scope");
		}
		return assertions;
	}

	private static void check(boolean condition, String message) {
		assertions++;
		if (!condition) throw new AssertionError("HandPassageCallVerification: " + message);
	}
}
