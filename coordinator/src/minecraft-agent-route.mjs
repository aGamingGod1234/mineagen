// The game's Minecraft agent workspace, built with the model route. Its private Codex config would drop the operator's own
// provider setting, so the route is read here: a relay passes through for every game, and our runners
// (MINEAGEN_CODEX_ROUTE=required) refuse a Codex game with none. A refusal throws before any provider starts, so no call
// goes out on the wrong route.
import { codexRoutePlan } from './decision-eval/codex-route.mjs';
import { MinecraftAgentWorkspace } from './minecraft-agent-workspace.mjs';

/**
 * environment is the coordinator's own (unfiltered) environment: the mode, the Codex config's home and any key the relay
 * table names through env_key are read from it. log gets one line when there is something to say (a relay, a direct
 * launch or a refusal), with the host only, never a token; a player with no relay sees nothing new.
 */
export function createMinecraftAgentWorkspace({ root, templateRoot, environment = process.env, log = (line) => console.error(line) }) {
	const plan = codexRoutePlan({ env: environment, mode: environment.MINEAGEN_CODEX_ROUTE });
	if (plan.line !== null) try { log(`[coordinator] ${plan.line}`); } catch { /* the route line is best effort */ }
	if (plan.refusal) throw new Error(plan.refusal);
	return new MinecraftAgentWorkspace({ root, templateRoot, codexConfig: plan.codexConfig });
}
