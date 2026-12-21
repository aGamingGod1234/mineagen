// The route a decision-eval Codex run takes to the model. The runner starts Codex in an isolated home whose config.toml
// it writes itself, so the operator's own provider setting (a relay pooling sign-ins, say) would be dropped and every
// call would go straight to the provider on the copied sign-in. codexRoute() reads that setting so the runner can copy
// it into the isolated home, and says when there is none, so a run can refuse instead of quietly going direct.
import { readFileSync } from 'node:fs';
import { homedir } from 'node:os';
import path from 'node:path';

const unquote = (raw) => {
	const value = raw.trim();
	if (value.startsWith('"') && value.endsWith('"')) { try { return JSON.parse(value); } catch { return null; } }
	if (value.startsWith("'") && value.endsWith("'")) return value.slice(1, -1);
	return null;
};
// One line `key = value` outside any string, the only shapes this reads: the provider name and a provider table's keys.
const keyLine = /^\s*([A-Za-z0-9_-]+)\s*=\s*(.+?)\s*$/;
const header = /^\s*\[\s*([^\]]+?)\s*\]\s*(?:#.*)?$/;

/**
 * { kind: 'relay', provider, baseUrl, config } when the operator's Codex config names a model_provider with a
 * [model_providers.<name>] table; { kind: 'base-url', baseUrl } when OPENAI_BASE_URL is set (Codex honours it and the
 * provider environment passes it through); else { kind: 'none', reason }. config is { top, tables }: TOML text for the
 * start and the end of the isolated config.toml. It may hold a bearer token: write it owner-only and never print it.
 */
export function codexRoute({ env = process.env, readFile = readFileSync, home = homedir() } = {}) {
	const codexHome = typeof env.CODEX_HOME === 'string' && env.CODEX_HOME.trim() !== '' ? path.resolve(env.CODEX_HOME) : path.join(home, '.codex');
	const file = path.join(codexHome, 'config.toml');
	let text = null;
	try { text = readFile(file, 'utf8'); } catch { text = null; }
	let provider = null, table = null, inTable = false, topLevel = true;
	for (const line of (text ?? '').split(/\r?\n/)) {
		const head = header.exec(line);
		if (head) {
			topLevel = false;
			inTable = provider !== null && head[1] === `model_providers.${provider}`;
			if (inTable) table = [];
			continue;
		}
		// The provider table is copied line for line (a value may span lines); comments and blank lines are left out.
		if (inTable) { if (line.trim() !== '' && !line.trim().startsWith('#')) table.push(line.trim()); continue; }
		const pair = keyLine.exec(line);
		if (pair && topLevel && pair[1] === 'model_provider') provider = unquote(pair[2]);
	}
	if (provider !== null && provider !== 'openai') {
		if (!/^[A-Za-z0-9_-]+$/.test(provider)) return { kind: 'none', reason: `the Codex config names a model_provider this reader cannot use (${JSON.stringify(provider)})` };
		if (table === null) return { kind: 'none', reason: `the Codex config names model_provider "${provider}" but has no [model_providers.${provider}] table` };
		const baseUrl = table.map((line) => keyLine.exec(line)).find((pair) => pair?.[1] === 'base_url');
		return { kind: 'relay', provider, baseUrl: baseUrl ? unquote(baseUrl[2]) : null,
			config: { top: `model_provider = ${JSON.stringify(provider)}\n`, tables: `\n[model_providers.${provider}]\n${table.join('\n')}\n` } };
	}
	if (typeof env.OPENAI_BASE_URL === 'string' && env.OPENAI_BASE_URL.trim() !== '') return { kind: 'base-url', baseUrl: env.OPENAI_BASE_URL.trim() };
	return { kind: 'none', reason: text === null ? `no Codex config at ${file}` : 'the Codex config names no model_provider and OPENAI_BASE_URL is unset' };
}

/** One line naming the route, its host only (no path, no token): safe to print and to keep in a run file. */
export function describeCodexRoute(route) {
	const host = (url) => { try { return new URL(url).host; } catch { return 'an unreadable address'; } };
	if (route?.kind === 'relay') return `relay "${route.provider}" at ${route.baseUrl ? host(route.baseUrl) : 'the provider default address'}`;
	if (route?.kind === 'base-url') return `OPENAI_BASE_URL at ${host(route.baseUrl)}`;
	if (route?.kind === 'direct') return 'direct sign-in (--direct-sign-in): calls go straight to the provider on the copied sign-in, not through any relay';
	return `none: ${route?.reason ?? 'unknown'}`;
}
