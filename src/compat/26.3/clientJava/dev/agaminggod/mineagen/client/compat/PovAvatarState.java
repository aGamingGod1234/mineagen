package dev.agaminggod.mineagen.client.compat;

import java.util.function.Function;
import java.util.function.Supplier;
import net.minecraft.client.renderer.entity.state.AvatarRenderState;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.world.entity.Entity;

/**
 * Picks the body the first-person view draws from during an agent view on 26.3. Vanilla throws unless that body is an
 * {@link AvatarRenderState}, so anything else falls back to the operator's own body.
 */
public final class PovAvatarState {
	private PovAvatarState() {
	}

	/**
	 * @param agent the agent being watched, or null when no agent body is available
	 * @param extractAgent extracts the agent's body straight from the entity render dispatcher, past the level extractor
	 *        that culling mods hook (EntityCulling hands back a plain state there for entities it thinks are hidden)
	 * @param localBody vanilla's own extraction of the local player, which EntityCulling never culls
	 */
	public static EntityRenderState agentOrLocal(Entity agent, Function<Entity, EntityRenderState> extractAgent,
			Supplier<EntityRenderState> localBody) {
		if (agent == null) return localBody.get();
		EntityRenderState state = extractAgent.apply(agent);
		return state instanceof AvatarRenderState ? state : localBody.get();
	}
}
