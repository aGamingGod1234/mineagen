package dev.agaminggod.mineagen.server.perception;

import java.lang.ref.WeakReference;
import net.minecraft.server.level.ServerPlayer;

/** A route outlives the body that walked it: it still knows when a new body took over, and holds no body that left. */
public final class RouteMemoryBodyVerification {
	private static int assertions;

	private RouteMemoryBodyVerification() { }

	public static int verify() throws Exception {
		assertions = 0;
		theAnswerIsTheOneAHeldBodyGave();
		aBodyThatLeftIsLetGo();
		return assertions;
	}

	/** Every pair of bodies: the answer of the field that held the body itself, also once a gone body is out of memory. */
	private static void theAnswerIsTheOneAHeldBodyGave() throws Exception {
		check(!RouteMemory.blank().otherBodyEnded(body(true)), "the first body follows nobody");
		for (boolean lastAlive : new boolean[] { true, false }) {
			for (boolean sameBody : new boolean[] { true, false }) {
				Body last = body(lastAlive);
				Body now = sameBody ? last : body(true);
				RouteMemory memory = RouteMemory.blank();
				memory.hold(last);
				boolean held = last != now && !last.isAlive();
				check(memory.otherBodyEnded(now) == held, "last body alive " + lastAlive + ", same body " + sameBody);
				memory.hold(now);
				check(!memory.otherBodyEnded(now), "the new body is the one remembered from then on");
			}
		}
	}

	private static void aBodyThatLeftIsLetGo() throws Exception {
		RouteMemory memory = RouteMemory.blank();
		WeakReference<Body> left = seenAndGone(memory);
		for (int i = 0; i < 100 && left.get() != null; i++) { System.gc(); Thread.sleep(10); }
		check(left.get() == null, "a route memory keeps the body of a player that left");
		check(memory.otherBodyEnded(body(true)), "whoever comes back does not walk on from where the old body stood");
	}

	private static WeakReference<Body> seenAndGone(RouteMemory memory) throws Exception {
		Body body = body(false);
		memory.hold(body);
		return new WeakReference<>(body);
	}

	private static Body body(boolean alive) throws Exception {
		var field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
		field.setAccessible(true);
		Body body = (Body) ((sun.misc.Unsafe) field.get(null)).allocateInstance(Body.class);
		body.alive = alive;
		return body;
	}

	/** Made without its constructor: a server and a world are not needed to be alive or not. */
	private static final class Body extends ServerPlayer {
		private boolean alive;

		private Body() { super(null, null, null, null); }

		@Override public boolean isAlive() { return alive; }
	}

	private static void check(boolean condition, String message) {
		if (!condition) throw new AssertionError("RouteMemoryBodyVerification: " + message);
		assertions++;
	}
}
