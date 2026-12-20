package dev.agaminggod.mineagen.compat;

import dev.agaminggod.mineagen.client.compat.PovAvatarState;
import java.lang.reflect.Field;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.client.renderer.entity.state.AvatarRenderState;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.world.entity.Entity;

/**
 * 26.3 vanilla requires the first-person body to be an avatar: use the agent's body when it is one, and fall back to
 * the operator's own for a plain state (EntityCulling's hidden entity) or a missing agent instead of crashing.
 */
public final class PovAvatarCompatVerification {
	private static int checks;

	private PovAvatarCompatVerification() {
	}

	public static int verify() {
		checks = 0;
		sun.misc.Unsafe unsafe = unsafe();
		Entity agent = allocate(unsafe, net.minecraft.client.player.RemotePlayer.class);
		EntityRenderState agentBody = allocate(unsafe, AvatarRenderState.class);
		EntityRenderState localBody = allocate(unsafe, AvatarRenderState.class);
		AtomicInteger agentReads = new AtomicInteger();
		AtomicInteger localReads = new AtomicInteger();

		EntityRenderState none = PovAvatarState.agentOrLocal(null, body -> {
			agentReads.incrementAndGet();
			return agentBody;
		}, () -> {
			localReads.incrementAndGet();
			return localBody;
		});
		check(none == localBody && agentReads.get() == 0 && localReads.get() == 1, "with no agent the view draws the operator's own body");

		EntityRenderState watched = PovAvatarState.agentOrLocal(agent, body -> {
			check(body == agent, "the agent's own body is extracted");
			agentReads.incrementAndGet();
			return agentBody;
		}, () -> {
			localReads.incrementAndGet();
			return localBody;
		});
		check(watched == agentBody && agentReads.get() == 1 && localReads.get() == 1, "a watched agent's avatar is drawn as the first-person body");

		EntityRenderState culled = PovAvatarState.agentOrLocal(agent, body -> new EntityRenderState(), () -> localBody);
		check(culled == localBody, "a plain state for the agent (a culling mod's stub) falls back to the operator's avatar");
		check(PovAvatarState.agentOrLocal(agent, body -> null, () -> localBody) == localBody, "no state at all also falls back");
		return checks;
	}

	@SuppressWarnings("unchecked")
	private static <T> T allocate(sun.misc.Unsafe unsafe, Class<?> type) {
		try {
			return (T) unsafe.allocateInstance(type);
		} catch (InstantiationException error) {
			throw new AssertionError("could not allocate " + type.getName(), error);
		}
	}

	private static sun.misc.Unsafe unsafe() {
		try {
			Field field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
			field.setAccessible(true);
			return (sun.misc.Unsafe) field.get(null);
		} catch (ReflectiveOperationException error) {
			throw new AssertionError(error);
		}
	}

	private static void check(boolean condition, String label) {
		if (!condition) throw new AssertionError(label);
		checks++;
	}
}
