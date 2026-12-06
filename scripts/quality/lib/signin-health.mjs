// Sign-in health for checkpoint-batch.mjs: before games start, each Codex sign-in gets a few one-word requests to the
// endpoint the games use. A sign-in whose model answers slowly or fails often would play its games with most model
// turns timed out, so its games go to a healthy sign-in, or wait. The probe only reads the sign-in's current access
// token and never refreshes it (a refresh rotates the token for every copy of the sign-in). It logs and keeps only the
// sign-in's number, the median first-token time and the failure count.
import { randomUUID } from 'node:crypto';
import { readFileSync } from 'node:fs';

export const PROBE_URL = 'https://chatgpt.com/backend-api/codex/responses';
export const PROBE_DEFAULTS = { requests: 4, slowMs: 3_000, maxFailures: 2, cacheMinutes: 15, timeoutMs: 20_000, maxPerSignIn: 13 };

/** The checked probe settings of a plan ("signInProbe": false, or an object of overrides), or null when it is off. */
export function probeSettings(plan, codexVersion = '0.174.0') {
	if (plan.signInProbe === false) return null;
	const given = plan.signInProbe && typeof plan.signInProbe === 'object' ? plan.signInProbe : {};
	return { url: PROBE_URL, model: plan.model ?? 'gpt-6.2-sol', codexVersion, ...PROBE_DEFAULTS, ...given };
}

/** The access token and account of an auth.json, or null when it holds none or the token has run out. */
export function readAccess(authFile, now = Date.now()) {
	let tokens;
	try { tokens = JSON.parse(readFileSync(authFile, 'utf8'))?.tokens; } catch { return null; }
	const token = tokens?.access_token;
	if (typeof token !== 'string' || !token) return null;
	try {
		const exp = JSON.parse(Buffer.from(token.split('.')[1] ?? '', 'base64url').toString('utf8'))?.exp;
		if (Number.isFinite(exp) && exp * 1000 <= now) return null;
	} catch { /* not a JWT: let the server judge it */ }
	return { token, account: typeof tokens.account_id === 'string' ? tokens.account_id : null };
}

/**
 * One streamed one-word request. Returns { ok, firstTokenMs, failure, auth }: failure names what went wrong (an HTTP
 * status, a failed response's error code, a timeout); auth is true when the server refused the token (401/403), which
 * says nothing about the sign-in's speed.
 */
export async function probeOnce(access, settings, signal) {
	const started = performance.now(), session = randomUUID();
	const body = { model: settings.model, instructions: 'You are a terse assistant.', input: [{ type: 'message', role: 'user', content: [{ type: 'input_text', text: 'Reply with the single word: ok' }] }],
		tools: [], tool_choice: 'auto', parallel_tool_calls: false, reasoning: { effort: 'low' }, store: false, stream: true, include: [], prompt_cache_key: session };
	// The headers Codex itself sends (as the 7 Dec live probe did), so the endpoint treats the probe as a game's request.
	const headers = { authorization: `Bearer ${access.token}`, 'content-type': 'application/json', accept: 'text/event-stream', originator: 'codex_cli_rs', 'openai-beta': 'responses=experimental',
		session_id: session, version: settings.codexVersion, 'user-agent': `codex_cli_rs/${settings.codexVersion}` };
	if (access.account) headers['chatgpt-account-id'] = access.account;
	const timeout = AbortSignal.timeout(settings.timeoutMs);
	try {
		const res = await fetch(settings.url, { method: 'POST', headers, body: JSON.stringify(body), signal: signal ? AbortSignal.any([signal, timeout]) : timeout });
		if (res.status === 401 || res.status === 403) { await res.body?.cancel().catch(() => {}); return { ok: false, auth: true, failure: `HTTP ${res.status}` }; }
		if (!res.ok) { await res.body?.cancel().catch(() => {}); return { ok: false, failure: `HTTP ${res.status}` }; }
		const decoder = new TextDecoder();
		let buffer = '', firstTokenMs = null;
		for await (const chunk of res.body) {
			buffer += decoder.decode(chunk, { stream: true });
			for (let n; (n = buffer.indexOf('\n')) >= 0;) {
				const line = buffer.slice(0, n).trim(); buffer = buffer.slice(n + 1);
				if (!line.startsWith('data:')) continue;
				let event; try { event = JSON.parse(line.slice(5)); } catch { continue; }
				if (event.type === 'response.output_text.delta' && firstTokenMs === null) firstTokenMs = performance.now() - started;
				// The overloaded sign-in answers HTTP 200 and then fails the response in the stream (server_is_overloaded).
				if (event.type === 'response.failed' || event.type === 'error') return { ok: false, failure: String(event.response?.error?.code ?? event.error?.code ?? event.code ?? event.type) };
				if (event.type === 'response.completed') return { ok: true, firstTokenMs: Math.round(firstTokenMs ?? performance.now() - started) };
			}
		}
		return { ok: false, failure: 'stream ended without a response' };
	} catch (error) {
		if (signal?.aborted) throw error;
		return { ok: false, failure: timeout.aborted ? 'timeout' : `${error.name}: ${String(error.message).slice(0, 80)}` };
	}
}

/**
 * Judges a sign-in from its probe results: "slow" when 2 or more requests failed (by default) or the median first token
 * came after 3 s, "unknown" when the token was refused or missing (that never blocks), else "healthy".
 */
export function judgeSignIn(results, settings = PROBE_DEFAULTS) {
	if (!results.length || results.some(r => r.auth)) return { health: 'unknown', medianMs: null, failures: 0, requests: results.length };
	const failures = results.filter(r => !r.ok).length;
	const times = results.filter(r => r.ok).map(r => r.firstTokenMs).sort((a, b) => a - b);
	const medianMs = times.length ? Math.round(times.length % 2 ? times[(times.length - 1) / 2] : (times[times.length / 2 - 1] + times[times.length / 2]) / 2) : null;
	const slow = failures >= settings.maxFailures || medianMs === null || medianMs > settings.slowMs;
	return { health: slow ? 'slow' : 'healthy', medianMs, failures, requests: results.length, reasons: [...new Set(results.filter(r => !r.ok).map(r => r.failure))] };
}

/** Probes one sign-in: `requests` requests one after another, judged together. No token: unknown, with no request sent. */
export async function probeSignIn(authFile, settings, signal) {
	const access = readAccess(authFile);
	if (!access) return { health: 'unknown', medianMs: null, failures: 0, requests: 0 };
	const results = [];
	for (let i = 0; i < settings.requests; i++) {
		const result = await probeOnce(access, settings, signal);
		results.push(result);
		if (result.auth) break;
	}
	return judgeSignIn(results, settings);
}

/** A reading as one log line, with no names: "sign-in 2 slow (first token 5.8 s, 2/4 failed: server_is_overloaded)". */
export function readingText(index, reading) {
	if (reading.health === 'unknown') return `sign-in ${index + 1} unknown (${reading.requests ? 'token refused' : 'no current access token'}; it is not held back)`;
	const first = reading.medianMs === null ? 'no answer' : `first token ${(reading.medianMs / 1000).toFixed(1)} s`;
	return `sign-in ${index + 1} ${reading.health} (${first}, ${reading.failures}/${reading.requests} failed${reading.reasons?.length ? `: ${reading.reasons.join(', ')}` : ''})`;
}
