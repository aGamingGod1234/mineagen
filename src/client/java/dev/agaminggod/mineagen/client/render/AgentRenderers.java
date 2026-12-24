package dev.agaminggod.mineagen.client.render;

import dev.agaminggod.mineagen.agent.AgentEntities;
import dev.agaminggod.mineagen.client.compat.McClientCompat;

public final class AgentRenderers {
	private AgentRenderers() {
	}

	public static void register() {
		McClientCompat.registerRenderer(AgentEntities.CODEX_AGENT, AgentRenderer::new);
	}
}
