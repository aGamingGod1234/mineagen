// The mod keeps its own copy for `/mineagen summon` with no model (AgentCommands.DEFAULT_MODEL); a test keeps the two equal.
export const DEFAULT_CODEX_MODEL = 'gpt-6.2-sol';
export const DEFAULT_CLAUDE_MODEL = 'claude-opus-5-5';
export const DEFAULT_MODELS = Object.freeze({ codex: DEFAULT_CODEX_MODEL, claude: DEFAULT_CLAUDE_MODEL });

// Judges stay on the models every earlier judge score used, so judge scores stay comparable.
export const DEFAULT_JUDGE_MODELS = Object.freeze({ codex: 'gpt-6.1-sol', claude: DEFAULT_CLAUDE_MODEL });
// The model the provider-free live fixtures summon by name (`mineagen summon gpt-6.1-sol low ...`) with their own catalog.
const FIXTURE_CODEX_MODEL = 'gpt-6.1-sol';

const MODEL_ENV = Object.freeze({ codex: 'ARENA_CODEX_MODEL', claude: 'ARENA_CLAUDE_MODEL' });
const MODEL_ID = /^[a-z0-9][a-z0-9._-]*$/i;

/** ARENA_CODEX_MODEL or ARENA_CLAUDE_MODEL overrides it for a whole session, so every script of one arm runs the same model. */
export function defaultModel(provider, env = process.env) {
	if (!(provider in DEFAULT_MODELS)) throw new TypeError(`No default model for provider ${provider}`);
	const override = env?.[MODEL_ENV[provider]];
	if (override === undefined || override === '') return DEFAULT_MODELS[provider];
	if (!MODEL_ID.test(override)) throw new TypeError(`${MODEL_ENV[provider]} must be a model id, got ${JSON.stringify(override)}`);
	return override;
}

/** It ignores the session override, so judge scores stay comparable across arms and sessions. */
export function defaultJudgeModel(provider) {
	if (!(provider in DEFAULT_JUDGE_MODELS)) throw new TypeError(`No default model for provider ${provider}`);
	return DEFAULT_JUDGE_MODELS[provider];
}

/** Lists the session's play model too, so a runner that summons defaultModel('codex') passes the bridge's profile check. */
export function fixtureCatalogCodexModels(env = process.env) {
	return [...new Set([FIXTURE_CODEX_MODEL, DEFAULT_MODELS.codex, defaultModel('codex', env)])];
}
