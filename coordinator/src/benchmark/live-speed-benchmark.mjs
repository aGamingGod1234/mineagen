import { TOKEN_PRICES_PER_MILLION, estimateTokenCostUsd } from '../call-cost.mjs';

export const SPEED_TOKEN_PRICES_PER_MILLION = TOKEN_PRICES_PER_MILLION;

export function deriveRunMetrics({ traceRows = [], protocolRows = [], goalStartedAtMs = null, goalCompletedAtMs = null, goalVerifiedAtMs = null, goalObjectiveAtMs = null, tickSamples = [], profile, zombieSpawnAtMs = null, zombieResolutionAtMs = null, zombieResolution = null } = {}) {
	const exactProfile = normalizeProfile(profile);
	const inGoal = (row) => row && Number.isSafeInteger(row.goalRevision) && row.goalRevision >= 1
		&& (row.provider === undefined || row.provider === exactProfile.provider)
		&& (row.model === undefined || row.model === exactProfile.model);
	const scopedTrace = traceRows.filter((row) => inGoal(row) && row.agentId !== undefined);
	const agentId = scopedTrace.find((row) => typeof row.agentId === 'string')?.agentId ?? null;
	const rows = scopedTrace.filter((row) => agentId === null || row.agentId === agentId);
	const callRows = rows.filter((row) => row.event === 'native_model_call');
	const correctedCalls = new Map(callRows.filter(row => row.modelCallId).map(row => [row.modelCallId, row]));
	const modelCalls = callRows.filter(row => !row.modelCallId || correctedCalls.get(row.modelCallId) === row);
	const segments = rows.filter(row => row.event === 'native_decision_timing' && row.outcome === 'completed' && Number.isFinite(row.segmentDurationMs));
	const decisionRounds = segments.map(row => row.segmentDurationMs);
	const tokenCounts = (modelCalls.length > 0 ? tokensFromModelCalls(modelCalls) : null) ?? tokensFromUsageRows(rows);
	const dispatches = uniqueBy(rows.filter((row) => row.event === 'native_tool_dispatch_started' && typeof row.actionId === 'string'), (row) => row.actionId);
	const completions = uniqueBy(rows.filter((row) => row.event === 'native_tool_action_completed' && typeof row.actionId === 'string'), (row) => row.actionId);
	const actions = dispatches.length;
	const actionTimes = new Map(dispatches.map((row) => [row.actionId, eventTime(row)]));
	const completionByAction = new Map(completions.map((row) => [row.actionId, eventTime(row)]));
	const goalEndAtMs = goalVerifiedAtMs ?? goalCompletedAtMs;
	const bodyIdle = bodyIdleTime(dispatches, actionTimes, completionByAction, goalStartedAtMs, goalEndAtMs);
	const wallTimeMs = Number.isFinite(goalStartedAtMs) && Number.isFinite(goalEndAtMs)
		? Math.max(0, goalEndAtMs - goalStartedAtMs)
		: null;
	const wallTimeToVerifiedMs = Number.isFinite(goalStartedAtMs) && Number.isFinite(goalVerifiedAtMs)
		? Math.max(0, goalVerifiedAtMs - goalStartedAtMs) : null;
	const wallTimeToObjectiveMs = Number.isFinite(goalStartedAtMs) && Number.isFinite(goalObjectiveAtMs) ? Math.max(0, goalObjectiveAtMs - goalStartedAtMs) : null;
	const firstCombatActionMs = Number.isFinite(zombieSpawnAtMs) ? firstCombatTime([...rows, ...protocolRows], agentId, zombieSpawnAtMs) : null;
	const tick = summarizeTickSamples(tickSamples.map((sample) => typeof sample === 'number' ? sample : sample?.mspt));
	const costEstimateUsd = tokenCounts === null ? null : estimateTokenCost(tokenCounts, exactProfile);
	return Object.freeze({
		wallTimeMs,
		wallTimeToVerifiedMs,
		wallTimeToObjectiveMs,
		modelRounds: modelCalls.length || rows.filter(row => row.event === 'native_decision_timing').length,
		decisionSegments: decisionRounds.length,
		modelRoundTimingBasis: 'completed provider decision segments; excludes tool execution and queue wait',
		providerUsageTimingMs: { count: modelCalls.filter(row => Number.isFinite(row.totalMs)).length, median: percentile(modelCalls.filter(row => Number.isFinite(row.totalMs)).map(row => row.totalMs), 0.5) },
		tokens: tokenCounts,
		costEstimateUsd,
		costEstimateBasis: 'shared token-cost proxy; Codex fast tier modeled at 2x, Claude proxy fitted to reported CLI costs; subscription usage is not a per-run invoice',
		medianModelRoundMs: percentile(decisionRounds, 0.5),
		p90ModelRoundMs: percentile(decisionRounds, 0.9),
		bodyIdleTimeMs: bodyIdle,
		bodyIdleShare: bodyIdle !== null && wallTimeMs > 0 ? bodyIdle / wallTimeMs : null,
		bodyIdleBasis: 'coordinator dispatch-to-completion timestamps of body actions (chat excluded), merged and clipped to the goal window; a proxy for physical occupancy',
		actions,
		actionsPerMinute: wallTimeMs > 0 ? actions * 60_000 / wallTimeMs : null,
		tickTime: Object.freeze({ source: 'RCON tick-query samples, approximately one sample per second', ...tick }),
		...(Number.isFinite(zombieSpawnAtMs) ? {
			zombie: Object.freeze({
				timeToFirstCombatActionMs: Number.isFinite(firstCombatActionMs) ? Math.max(0, firstCombatActionMs - zombieSpawnAtMs) : null,
				timeToKillOrEscapeMs: Number.isFinite(zombieResolutionAtMs) ? Math.max(0, zombieResolutionAtMs - zombieSpawnAtMs) : null,
				resolution: typeof zombieResolution === 'string' ? zombieResolution : null,
			}),
		} : {}),
	});
}

function normalizeProfile(profile) {
	if (!profile || typeof profile !== 'object' || Array.isArray(profile)) throw new TypeError('profile must be an object');
	for (const field of ['provider', 'model', 'reasoningEffort', 'serviceTier']) if (typeof profile[field] !== 'string' || profile[field].trim() === '') throw new TypeError(`profile.${field} must be nonblank`);
	if (!['codex', 'claude'].includes(profile.provider)) throw new TypeError('profile.provider must be codex or claude');
	return Object.freeze({ provider: profile.provider, model: profile.model, reasoningEffort: profile.reasoningEffort, serviceTier: profile.serviceTier });
}

function tokensFromModelCalls(rows) {
	const totals = { input: 0, cacheRead: 0, cacheWrite: 0, output: 0 };
	let observedUsage = false;
	for (const row of rows) {
		observedUsage ||= ['inputTokens', 'uncachedInputTokens', 'cachedInputTokens', 'cacheWriteInputTokens', 'outputTokens'].some((key) => Number.isFinite(row[key]));
		const cacheRead = tokenValue(row.cachedInputTokens);
		const cacheWrite = tokenValue(row.cacheWriteInputTokens);
		const totalInput = tokenValue(row.inputTokens, tokenValue(row.uncachedInputTokens) + cacheRead + cacheWrite);
		totals.input += Math.max(0, totalInput - cacheRead - cacheWrite);
		totals.cacheRead += cacheRead;
		totals.cacheWrite += cacheWrite;
		totals.output += tokenValue(row.outputTokens);
	}
	return observedUsage ? Object.freeze(totals) : null;
}

function tokensFromUsageRows(rows) {
	const latest = new Map();
	for (const row of rows) if (row.event === 'native_token_usage' && row.scope === 'thread_total') latest.set(`${row.agentId}|${row.goalRevision}|${row.sessionKey ?? 'default'}`, row);
	if (latest.size === 0) return null;
	const result = { input: 0, cacheRead: 0, cacheWrite: 0, output: 0 };
	for (const row of latest.values()) {
		const cacheRead = tokenValue(row.cachedInputTokens);
		const cacheWrite = tokenValue(row.cacheWriteInputTokens);
		result.input += Math.max(0, tokenValue(row.inputTokens) - cacheRead - cacheWrite);
		result.cacheRead += cacheRead;
		result.cacheWrite += cacheWrite;
		result.output += tokenValue(row.outputTokens);
	}
	return Object.freeze(result);
}

function estimateTokenCost(tokens, profile) {
	const cost = estimateTokenCostUsd(tokens, profile);
	return cost === null ? null : round(cost, 6);
}

/**
 * Goal-window time with no body action in progress. Body occupancy is the union of each body action's dispatch to its
 * completion, clipped to the goal window; null when the window or any body action's start or completion is missing.
 */
function bodyIdleTime(dispatches, startByAction, endByAction, windowStart, windowEnd) {
	if (!Number.isFinite(windowStart) || !Number.isFinite(windowEnd) || windowEnd < windowStart) return null;
	const body = dispatches.filter((row) => row.actionType !== 'chat');
	if (body.length === 0) return null;
	const intervals = [];
	for (const row of body) {
		const start = startByAction.get(row.actionId);
		const end = endByAction.get(row.actionId);
		// A dispatch without a timed completion is missing evidence, not proof that the body stayed busy.
		if (!Number.isFinite(start) || !Number.isFinite(end)) return null;
		const clippedEnd = Math.min(end, windowEnd);
		const clippedStart = Math.max(start, windowStart);
		if (clippedEnd > clippedStart) intervals.push([clippedStart, clippedEnd]);
	}
	intervals.sort((left, right) => left[0] - right[0]);
	let busy = 0;
	let currentStart = null;
	let currentEnd = null;
	for (const [start, end] of intervals) {
		if (currentEnd !== null && start <= currentEnd) { currentEnd = Math.max(currentEnd, end); continue; }
		if (currentEnd !== null) busy += currentEnd - currentStart;
		[currentStart, currentEnd] = [start, end];
	}
	if (currentEnd !== null) busy += currentEnd - currentStart;
	return Math.max(0, windowEnd - windowStart - busy);
}

// The first combat REQUEST after the threat appeared: a coordinator dispatch or an outbound action_command. Completions,
// rejections and progress of a request made before the spawn cannot start the reaction clock.
function firstCombatTime(rows, agentId, spawnAtMs) {
	const events = [];
	for (const wrapped of rows) {
		const row = wrapped?.envelope ? { ...wrapped.envelope, direction: wrapped.direction ?? wrapped.envelope.direction, observedAtMs: wrapped.observedAtMs ?? wrapped.envelope.observedAtMs, harnessObservedAtMs: wrapped.harnessObservedAtMs } : wrapped;
		const request = row.event === 'native_tool_dispatch_started'
			|| (row.type === 'action_command' && (row.direction === undefined || row.direction === 'coordinator_to_server'));
		if (!request) continue;
		if (agentId !== null && row.agentId !== undefined && row.agentId !== agentId) continue;
		if (Number.isSafeInteger(row.goalRevision) && row.goalRevision < 1) continue;
		if (Number.isSafeInteger(row.payload?.goalRevision) && row.payload.goalRevision < 1) continue;
		const type = String(row.actionType ?? row.payload?.actionType ?? '');
		const command = row.type === 'action_command' ? row.payload : row;
		const isCombat = /attack|fight_target|melee/i.test(type) || hasAttackInput(command);
		const at = eventTime(row);
		if (isCombat && Number.isFinite(at) && at >= spawnAtMs) events.push(at);
	}
	return events.length ? Math.min(...events) : null;
}

function hasAttackInput(value, depth = 0) {
	if (!value || typeof value !== 'object' || depth > 4) return false;
	if (value.attack === true) return true;
	return Object.values(value).some((child) => hasAttackInput(child, depth + 1));
}

function eventTime(row) { return Number.isFinite(row.observedAtMs) ? row.observedAtMs : Number.isFinite(row.harnessObservedAtMs) ? row.harnessObservedAtMs : null; }
function uniqueBy(rows, key) { const seen = new Set(); return rows.filter((row) => { const value = key(row); if (seen.has(value)) return false; seen.add(value); return true; }); }
function percentile(values, fraction) {
	const clean = values.filter(Number.isFinite).sort((a, b) => a - b);
	if (!clean.length) return null;
	if (fraction === 0.5 && clean.length % 2 === 0) return round((clean[clean.length / 2 - 1] + clean[clean.length / 2]) / 2, 3);
	return round(clean[Math.ceil(clean.length * fraction) - 1], 3);
}
function summarizeTickSamples(values) {
	const clean = values.filter(Number.isFinite);
	return Object.freeze({ count: clean.length, meanMs: clean.length ? round(clean.reduce((sum, value) => sum + value, 0) / clean.length, 3) : null,
		p95Ms: percentile(clean, 0.95), maxMs: clean.length ? round(Math.max(...clean), 3) : null });
}
function tokenValue(value, fallback = 0) { return Number.isFinite(value) && value >= 0 ? value : fallback; }
function round(value, places = 3) { const factor = 10 ** places; return Math.round(value * factor) / factor; }
