package dev.agaminggod.mineagen.client.compat;

import java.util.function.Function;
import java.util.function.Supplier;
import net.minecraft.client.renderer.entity.state.AvatarRenderState;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.world.entity.Entity;

/** The body the first-person view draws during an agent view; vanilla throws unless it is an {@link AvatarRenderState}. */
public final class PovAvatarState {
	private PovAvatarState() {
	}

	/**
	 * @param extractAgent bypasses the level extractor that culling mods hook (EntityCulling returns a plain state there)
	 * @param localBody vanilla's own extraction of the local player, which EntityCulling never culls
	 */
	public static EntityRenderState agentOrLocal(Entity agent, Function<Entity, EntityRenderState> extractAgent,
			Supplier<EntityRenderState> localBody) {
		if (agent == null) return localBody.get();
		EntityRenderState state = extractAgent.apply(agent);
		return state instanceof AvatarRenderState ? state : localBody.get();
	}
}
