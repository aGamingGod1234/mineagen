// The game's Minecraft agent workspace, built with the model route. Its private Codex config would drop the operator's own
// provider setting, so the route is read here: a relay passes through for every game, and our runners
// (MINEAGEN_CODEX_ROUTE=required) refuse a Codex agent with none. The refusal is the Codex provider's alone: it throws
// before Codex starts, so no call goes out on the wrong route, and a coordinator that only runs Claude still starts.
import { codexRoutePlan } from './decision-eval/codex-route.mjs';
import { MinecraftAgentWorkspace } from './minecraft-agent-workspace.mjs';

const codexRefusals = new WeakMap();

/**
 * environment is the coordinator's own (unfiltered) environment: the mode, the Codex config's home and any key the relay
 * table names through env_key are read from it. log gets one line when there is something to say (a relay, a direct
 * launch, a relay setting that cannot be carried, or a refusal), with the host only, never a token; a player whose
 * config names no relay sees nothing new.
 */
export function createMinecraftAgentWorkspace({ root, templateRoot, environment = process.env, log = (line) => console.error(line) }) {
	const plan = codexRoutePlan({ env: environment, mode: environment.MINEAGEN_CODEX_ROUTE });
	if (plan.line !== null) try { log(`[coordinator] ${plan.line}`); } catch { /* the route line is best effort */ }
	const workspace = new MinecraftAgentWorkspace({ root, templateRoot, codexConfig: plan.codexConfig });
	if (plan.refusal) codexRefusals.set(workspace, plan.refusal);
	return workspace;
}

/**
 * The workspace the Codex provider launches on. When the route plan refused Codex, every Codex launch and agent is
 * refused at its workspace setup, which comes before Codex starts; other providers use the workspace itself. The refusal's
 * code, CODEX_ROUTE_REFUSED, is terminal: the setting is read once at start, so a retry could only fail the same way.
 */
export function codexWorkspace(workspace) {
	const refusal = codexRefusals.get(workspace);
	return refusal === undefined ? workspace : { prepare: async () => { throw Object.assign(new Error(refusal), { code: 'CODEX_ROUTE_REFUSED' }); } };
}
