// Model health of one game, and whether the game measured the bot or a slow or failing model sign-in (rule v1 frozen
// before it scored any game, v2 added for usage caps; scripts/quality/README.md#model-health-rule says how each was fit).
// A game played while the model answered slowly or kept failing its turns plays a different game: the bot stands still
// while it waits, and skills run on without the model. Such a game is invalid, never a pass or a miss.
// Inputs are two journals every run writes: native_model_call rows (quality-usage.jsonl, which does not rotate away,
// unlike coordinator.jsonl) and one row per model turn (quality-provider-usage.jsonl).
import path from 'node:path';
import { readJsonl, resolveJsonlPath, rotatedJsonlFiles } from '../../../coordinator/src/benchmark/jsonl-stream.mjs';

// The rule a caller gets unless it names one. Each version keeps its meaning; an older one is still judged on request.
export const HEALTH_RULE = 'model-health-v2';
export const WINDOW_MS = 10 * 60_000;
// Codex answers (input to first tool request): healthy games had whole-game medians of 2.4 to 3.6 s and no 10-minute
// window above 5 s, games on a slow sign-in 8.6 to 12.9 s (6 Dec batch, 24 games, low and medium effort).
export const SLOW_ANSWER_MS = 6000;
const MIN_ANSWERS = 5, MIN_WINDOW_ANSWERS = 3;
// Failed turns: healthy games had none; slow ones 17 or more, at least 21% of their turns. STALE_PLAN is a plan replaced
// by a newer one, not a failure: healthy games have up to 11.
export const FAILED_TURN_CODES = ['PLANNING_TIMEOUT', 'PROVIDER_CIRCUIT_OPEN'];
// v2: a sign-in that hit its usage cap refuses turns (RATE_LIMITED, usage_limit_reached) and the model then goes quiet,
// which v1 read as long actions running. On 10 Dec six 90-min games lost their model at minute 18 to 30 this way and v1
// called them valid; healthy games of the same round never went 30 min without a model turn or answer.
export const RULES = {
	'model-health-v1': { failedCodes: FAILED_TURN_CODES, silentMs: null },
	'model-health-v2': { failedCodes: [...FAILED_TURN_CODES, 'RATE_LIMITED', 'USAGE_LIMIT_REACHED'], silentMs: 30 * 60_000 },
};
const MIN_FAILED = 3, FAILED_SHARE = 0.1;
// Policy, not fit: no measured game turned slow partway through.
const SLOW_WINDOW_SHARE = 0.25;
// The latency cut was fit on Codex at these efforts only. Claude times request to end of call, another scale.
const FITTED = { codex: ['low', 'medium'] };

const finite = Number.isFinite;
const quantile = (sorted, q) => sorted.length ? sorted[Math.min(sorted.length - 1, Math.max(0, Math.ceil(q * sorted.length) - 1))] : null;
const minute = ms => Math.round(ms / 6000) / 10;

/**
 * answers: { at, ms } (at = when the model answered); turns: { at, code } (code = error code or null).
 * Returns the health block: answer median and p90, failed turns, 10-minute windows from the goal start, and a verdict
 * (valid, invalid with reasons, or unknown when there is nothing to judge).
 */
export function modelHealth({ answers = [], turns = [], startedAt, endedAt = null, provider = 'codex', effort = null, rule = HEALTH_RULE }) {
	const settings = RULES[rule];
	if (!settings) throw new Error(`unknown model health rule ${rule} (known: ${Object.keys(RULES).join(', ')})`);
	// v1 matches its codes exactly, as frozen; v2 also takes a code in lower case (usage_limit_reached).
	const isFailed = code => code != null && (rule === 'model-health-v1' ? settings.failedCodes.includes(code) : settings.failedCodes.includes(String(code).toUpperCase()));
	const ms = answers.map(a => a.ms).sort((a, b) => a - b);
	const failed = turns.filter(t => isFailed(t.code));
	const codes = {};
	for (const t of turns) if (t.code) codes[t.code] = (codes[t.code] ?? 0) + 1;
	const latencyFitted = (FITTED[provider] ?? []).includes(effort ?? 'low');
	const windows = [];
	if (finite(startedAt)) {
		const last = Math.max(endedAt ?? startedAt, ...answers.map(a => a.at), ...turns.map(t => t.at));
		for (let from = startedAt; from <= last; from += WINDOW_MS) {
			const inside = x => x.at >= from && x.at < from + WINDOW_MS;
			const w = answers.filter(inside).map(a => a.ms).sort((a, b) => a - b), t = turns.filter(inside);
			const fails = t.filter(x => isFailed(x.code)).length, p50 = quantile(w, 0.5);
			const active = w.length > 0 || t.length > 0;
			const slow = fails > 0 || latencyFitted && w.length >= MIN_WINDOW_ANSWERS && p50 > SLOW_ANSWER_MS;
			windows.push({ fromMinute: minute(from - startedAt), answers: w.length, p50Ms: p50, turns: t.length, failedTurns: fails, active, slow });
		}
	}
	const active = windows.filter(w => w.active), slowWindows = windows.filter(w => w.slow);
	const p50 = quantile(ms, 0.5);
	const reasons = [];
	if (latencyFitted && ms.length >= MIN_ANSWERS && p50 > SLOW_ANSWER_MS) reasons.push(`slow model: median answer ${(p50 / 1000).toFixed(1)} s (over ${SLOW_ANSWER_MS / 1000} s)`);
	if (failed.length >= MIN_FAILED && failed.length >= FAILED_SHARE * turns.length) reasons.push(`failed turns: ${failed.length} of ${turns.length} timed out or hit an open circuit`);
	if (active.length && slowWindows.length >= SLOW_WINDOW_SHARE * active.length) reasons.push(`slow stretch: ${slowWindows.length} of ${active.length} ten-minute windows slow`);
	// Longest stretch of the game window with no model turn and no answer, the window's start and end included.
	let silence = null;
	if (finite(startedAt) && (ms.length || turns.length)) {
		const times = [...answers.map(a => a.at), ...turns.map(t => t.at)].filter(finite).sort((a, b) => a - b);
		const marks = [startedAt, ...times, Math.max(endedAt ?? startedAt, times.at(-1) ?? startedAt)];
		for (let i = 1; i < marks.length; i++) if (!silence || marks[i] - marks[i - 1] > silence.ms) silence = { ms: marks[i] - marks[i - 1], fromMinute: minute(marks[i - 1] - startedAt) };
	}
	if (settings.silentMs && silence && silence.ms >= settings.silentMs) reasons.push(`model silent: no model turn or answer for ${minute(silence.ms)} min from minute ${silence.fromMinute}`);
	const verdict = !ms.length && !turns.length ? 'unknown' : reasons.length ? 'invalid' : 'valid';
	return { rule, verdict, reasons: verdict === 'unknown' ? ['no model answers or turns recorded'] : reasons,
		answers: { count: ms.length, p50Ms: p50, p90Ms: quantile(ms, 0.9), maxMs: ms.at(-1) ?? null },
		turns: { count: turns.length, failed: failed.length, codes },
		latencyRuleApplies: latencyFitted,
		slowWindows: slowWindows.length, activeWindows: active.length,
		longestSilenceMinutes: silence ? minute(silence.ms) : null,
		// The game's slow stretches after its first 12 minutes, which the batch's start-stall stop never looks at.
		slowAfterMinute12: slowWindows.filter(w => w.fromMinute >= 12).map(w => w.fromMinute),
		windows };
}

/**
 * Reads a run's journals from its raw folder and judges it. agentId is the play agent (the goal-spec agent is left out
 * either way); startedAt and endedAt bound the game window. Rows filtered as stage-score's game.modelLatency: the play
 * agent, goalRevision 1 or later, inside the window, interrupted calls left out.
 */
export async function readModelHealth(raw, { agentId = null, startedAt, endedAt = null, provider = 'codex', effort = null, rule = HEALTH_RULE } = {}) {
	const answers = [], turns = [];
	const inWindow = at => finite(at) && (!finite(startedAt) || at >= startedAt) && (!finite(endedAt) || at <= endedAt);
	for (const file of await rotatedJsonlFiles(path.join(raw, 'quality-usage.jsonl')).catch(() => [])) await readJsonl(file, row => {
		if (row.event !== 'native_model_call' || !finite(row.totalMs) || row.interrupted || row.goalRevision === 0) return;
		if (agentId ? row.agentId !== agentId : String(row.agentId ?? '').startsWith('goal-spec-')) return;
		if (!inWindow(row.at)) return;
		// Placed by when the model answered: its usage row can be written later, after a tool ran.
		answers.push({ at: finite(row.endedAt) ? row.endedAt : row.at, ms: row.totalMs });
	});
	for (const file of await rotatedJsonlFiles(path.join(raw, 'quality-provider-usage.jsonl')).catch(() => [])) await readJsonl(file, row => {
		if (agentId ? row.agentId !== agentId : String(row.agentId ?? '').startsWith('goal-spec-')) return;
		const at = row.observedAtMs ?? row.timestamp;
		if (inWindow(at)) turns.push({ at, code: row.error?.code ?? null });
	});
	return modelHealth({ answers, turns, startedAt, endedAt, provider, effort, rule });
}

/** One line for logs and summaries. */
export const healthText = h => !h ? 'model health unknown' : h.verdict === 'valid'
	? `model ok (median answer ${h.answers.p50Ms == null ? '?' : (h.answers.p50Ms / 1000).toFixed(1)} s, ${h.turns.failed} failed turns${h.slowAfterMinute12.length ? `, slow after minute 12 at ${h.slowAfterMinute12.join(', ')}` : ''})`
	: `model ${h.verdict}: ${h.reasons.join('; ')}`;

const JOURNALS = ['quality-usage.jsonl', 'quality-provider-usage.jsonl'];
/**
 * Health of a copied game folder (checkpoint-batch OUT/games/ID): report/long-run.json names the play agent, the window
 * and the profile; the two journals come from raw/ when unpacked, else from a temporary extraction of game.tgz.
 * Null when the folder has no report or no journals: unknown, never valid.
 */
export async function gameFolderHealth(dir, { provider = null, effort = null, rule = HEALTH_RULE } = {}) {
	const { copyFile, mkdtemp, readFile, readdir, rm } = await import('node:fs/promises');
	const { existsSync } = await import('node:fs');
	const { execFileSync } = await import('node:child_process');
	const report = JSON.parse(await readFile(path.join(dir, 'report', 'long-run.json'), 'utf8').catch(() => 'null'));
	const score = report?.stageScore ?? JSON.parse(await readFile(path.join(dir, 'report', 'stage-score.json'), 'utf8').catch(() => 'null'));
	const startedAt = score?.window?.startedAt ?? report?.timeline?.startedAt ?? null;
	if (!finite(startedAt)) return null;
	const raw = path.join(dir, 'raw');
	const journal = name => JOURNALS.some(base => {
		const suffix = name.slice(base.length);
		return name.startsWith(base) && /^(?:\.\d+)?(?:\.gz)?$/.test(suffix);
	});
	const local = (await readdir(raw).catch(error => {
		if (error.code === 'ENOENT') return [];
		throw error;
	})).filter(journal);
	let temp, input = raw;
	try {
		if (!JOURNALS.every(name => resolveJsonlPath(path.join(raw, name))) && existsSync(path.join(dir, 'game.tgz'))) {
			// Use a relative archive name so GNU tar does not interpret a drive letter as a remote host.
			const members = execFileSync('tar', ['-tzf', 'game.tgz'], { cwd: dir, encoding: 'utf8', maxBuffer: 1 << 28 })
				.split(/\r?\n/).filter(m => /^(?:\.\/)?raw\//.test(m) && journal(m.replace(/^(?:\.\/)?raw\//, '')));
			if (members.length) {
				const { tmpdir } = await import('node:os');
				temp = await mkdtemp(path.join(tmpdir(), 'model-health-'));
				execFileSync('tar', ['-xzf', 'game.tgz', '-C', temp, ...members], { cwd: dir, stdio: 'ignore' });
				input = path.join(temp, 'raw');
				// Preserve any loose rotations that were absent from the archive.
				for (const name of local) {
					const target = path.join(input, name);
					if (!resolveJsonlPath(target)) await copyFile(path.join(raw, name), target);
				}
			}
		}
		if (!temp && !local.length) return null;
		const profile = score?.identity?.profile ?? report?.profile ?? {};
		return await readModelHealth(input, { agentId: score?.identity?.agentId ?? null, startedAt, endedAt: score?.window?.observedThrough ?? report?.timeline?.endedAt ?? (finite(report?.timeline?.playedMs) ? startedAt + report.timeline.playedMs : null),
			provider: provider ?? profile.provider ?? 'codex', effort: effort ?? profile.reasoningEffort ?? null, rule });
	} finally {
		if (temp) await rm(temp, { recursive: true, force: true });
	}
}
