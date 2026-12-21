// The route a decision-eval Codex run takes to the model. The runner starts Codex in an isolated home whose config.toml
// it writes itself, so the operator's own provider setting (a relay pooling sign-ins, say) would be dropped and every
// call would go straight to the provider on the copied sign-in. codexRoute() reads that setting so the runner can copy
// it into the isolated home, and says when there is none, so a run can refuse instead of quietly going direct.
import { readFileSync } from 'node:fs';
import { homedir } from 'node:os';
import path from 'node:path';

/**
 * Splits TOML text into statements: { type: 'header', path, array, raw } for [a.b] and [[a.b]], and
 * { type: 'pair', path, value, raw } for key = value, where raw is the exact source text (a multi-line string or array
 * included, a trailing comment left out) and value is the decoded string for a one-line string value, else undefined.
 * Throws a SyntaxError on text it cannot follow, so a caller fails closed rather than copying half a table.
 */
export function tomlStatements(text) {
	const statements = [];
	const n = text.length;
	let i = 0;
	const fail = (why) => { throw new SyntaxError(`${why} at character ${i}`); };
	const spaces = () => { while (text[i] === ' ' || text[i] === '\t') i += 1; };
	const comment = () => { if (text[i] === '#') while (i < n && text[i] !== '\n') i += 1; };
	// Spaces, comments and line breaks: what may sit between statements, and between items of an array.
	const fill = () => {
		for (;;) {
			const start = i;
			spaces(); comment();
			if (text[i] === '\r' && text[i + 1] === '\n') i += 1;
			if (text[i] === '\n') i += 1;
			if (i === start) return;
		}
	};
	const endOfLine = () => {
		spaces(); comment();
		if (text[i] === '\r' && text[i + 1] === '\n') i += 1;
		if (i < n && text[i] !== '\n') fail('expected the end of the line');
		i += 1;
	};
	const string = () => {
		const quote = text[i];
		if (text.startsWith(quote.repeat(3), i)) {
			let j = i + 3;
			for (;;) {
				if (j >= n) fail('a multi-line string never closes');
				if (quote === '"' && text[j] === '\\') { j += 2; continue; }
				if (text.startsWith(quote.repeat(3), j)) break;
				j += 1;
			}
			// Up to two more quotes right before the closing three belong to the string.
			let end = j + 3;
			while (end < j + 5 && text[end] === quote) end += 1;
			i = end;
			return undefined;
		}
		let j = i + 1;
		while (j < n && text[j] !== quote && text[j] !== '\n') j += quote === '"' && text[j] === '\\' ? 2 : 1;
		if (text[j] !== quote) fail('a string never closes');
		const raw = text.slice(i, j + 1);
		i = j + 1;
		if (quote === "'") return raw.slice(1, -1);
		try { return JSON.parse(raw); } catch { return undefined; }
	};
	const keyPath = () => {
		const parts = [];
		for (;;) {
			spaces();
			if (text[i] === '"' || text[i] === "'") {
				if (text.startsWith(text[i].repeat(3), i)) fail('a key cannot be a multi-line string');
				const part = string();
				if (typeof part !== 'string') fail('a quoted key this reader cannot decode');
				parts.push(part);
			} else {
				const bare = /^[A-Za-z0-9_-]+/.exec(text.slice(i, i + 256));
				if (bare === null) fail('expected a key');
				parts.push(bare[0]);
				i += bare[0].length;
			}
			spaces();
			if (text[i] !== '.') return parts;
			i += 1;
		}
	};
	const value = () => {
		const first = text[i];
		if (first === '"' || first === "'") return string();
		if (first === '[' || first === '{') {
			const close = first === '[' ? ']' : '}';
			i += 1;
			for (;;) {
				fill();
				if (text[i] === close) { i += 1; return undefined; }
				if (close === '}') {
					keyPath();
					if (text[i] !== '=') fail('expected = in an inline table');
					i += 1; spaces();
				}
				value();
				fill();
				if (text[i] === ',') { i += 1; continue; }
				if (text[i] === close) { i += 1; return undefined; }
				fail(`expected , or ${close}`);
			}
		}
		// A number, a boolean or a date: up to the end of the line, a comment, or the end of its array or table.
		const start = i;
		while (i < n && !',]}#\r\n'.includes(text[i])) i += 1;
		while (i > start && (text[i - 1] === ' ' || text[i - 1] === '\t')) i -= 1;
		if (i === start) fail('expected a value');
		return undefined;
	};
	for (;;) {
		fill();
		if (i >= n) return statements;
		const start = i;
		if (text[i] === '[') {
			const array = text[i + 1] === '[';
			i += array ? 2 : 1;
			const headerPath = keyPath();
			if (text[i] !== ']' || (array && text[i + 1] !== ']')) fail('a table header never closes');
			i += array ? 2 : 1;
			statements.push({ type: 'header', path: headerPath, array, raw: text.slice(start, i) });
		} else {
			const pairPath = keyPath();
			if (text[i] !== '=') fail('expected =');
			i += 1; spaces();
			const valueStart = i;
			const decoded = value();
			statements.push({ type: 'pair', path: pairPath, value: decoded, raw: text.slice(start, i), valueRaw: text.slice(valueStart, i) });
		}
		endOfLine();
	}
}

const under = (pathParts, prefix) => prefix.every((part, index) => pathParts[index] === part);

/**
 * { kind: 'relay', provider, baseUrl, config } when the operator's Codex config routes calls away from the provider's
 * own address, else { kind: 'none', reason, dropped }: dropped is true when the config names a route this reader
 * cannot carry (as opposed to naming none). The two routes Codex honours from its config:
 * - a model_provider (top level, or from the profile `profile` picks) with its [model_providers.<name>] table, copied
 *   exactly as written with every sub-table ([model_providers.<name>.http_headers] and the like);
 * - a top-level openai_base_url for the built-in provider (provider is then null).
 * The OPENAI_BASE_URL variable is not a route: Codex 0.177 ignores it. config is { top, tables }: TOML text for the
 * start and the end of the isolated config.toml. It may hold a bearer token: write it owner-only and never print it.
 */
export function codexRoute({ env = process.env, readFile = readFileSync, home = homedir() } = {}) {
	const codexHome = typeof env.CODEX_HOME === 'string' && env.CODEX_HOME.trim() !== '' ? path.resolve(env.CODEX_HOME) : path.join(home, '.codex');
	const file = path.join(codexHome, 'config.toml');
	let text;
	try { text = readFile(file, 'utf8'); } catch { return { kind: 'none', reason: `no Codex config at ${file}` }; }
	// A byte-order mark is no TOML, but editors write one; it is not a relay setting either way.
	if (text.startsWith('\uFEFF')) text = text.slice(1);
	let statements;
	try { statements = tomlStatements(text); } catch (error) { return { kind: 'none', dropped: true, reason: `the Codex config is not TOML this reader can follow (${error.message})` }; }

	const top = new Map();
	const profileProviders = new Map();
	let table = { path: [], array: false };
	for (const statement of statements) {
		if (statement.type === 'header') { table = statement; continue; }
		const full = [...table.path, ...statement.path];
		if (table.path.length === 0 && statement.path.length === 1) top.set(statement.path[0], statement.value);
		if (!table.array && full.length === 3 && full[0] === 'profiles' && full[2] === 'model_provider') profileProviders.set(full[1], statement.value);
	}
	const profile = top.get('profile');
	const fromProfile = typeof profile === 'string' && profileProviders.has(profile);
	const provider = fromProfile ? profileProviders.get(profile) : top.get('model_provider');
	// A provider this reader cannot decode (a \U escape, a non-string) is refused, not read as absent.
	if ((fromProfile || top.has('model_provider')) && typeof provider !== 'string') {
		return { kind: 'none', dropped: true, reason: 'the Codex config sets a model_provider this reader cannot decode' };
	}
	const usableUrl = (value) => { try { return typeof value === 'string' && /^https?:$/.test(new URL(value.trim()).protocol); } catch { return false; } };

	if (typeof provider === 'string' && provider !== 'openai') {
		const prefix = ['model_providers', provider];
		const lines = [];
		let inProvider = false, hasTable = false, elsewhere = false, baseUrl = null;
		let envKey, envKeyLine = -1, hasToken = false, envHeaders = false;
		table = { path: [], array: false };
		for (const statement of statements) {
			if (statement.type === 'header') {
				table = statement;
				inProvider = statement.path.length >= 2 && under(statement.path, prefix);
				if (inProvider) { lines.push(statement.raw); hasTable ||= statement.path.length === 2 && !statement.array; envHeaders ||= statement.path[2] === 'env_http_headers'; }
				continue;
			}
			if (inProvider) {
				const full = [...table.path, ...statement.path];
				if (full.length === 3 && full[2] === 'env_key') { envKey = statement.value; envKeyLine = lines.length; }
				hasToken ||= full.length === 3 && full[2] === 'experimental_bearer_token';
				envHeaders ||= full[2] === 'env_http_headers';
				lines.push(statement.raw);
				if (table.path.length === 2 && statement.path.length === 1 && statement.path[0] === 'base_url' && typeof statement.value === 'string') baseUrl = statement.value;
				continue;
			}
			// The provider written as dotted keys or an inline table, at the top or under [model_providers].
			if (under([...table.path, ...statement.path], prefix)) elsewhere = true;
		}
		if (!hasTable) {
			return { kind: 'none', dropped: true, reason: elsewhere
				? `the Codex config defines model_provider "${provider}" with dotted keys or an inline table; write it as a [model_providers.${provider}] table`
				: `the Codex config names model_provider "${provider}" but has no [model_providers.${provider}] table` };
		}
		// A provider table without a base_url sends calls to the provider's own address: that is no relay.
		if (!usableUrl(baseUrl)) {
			return { kind: 'none', dropped: true, reason: `the [model_providers.${provider}] table names no base_url this reader can use, so its calls would go to the provider's own address` };
		}
		// Codex starts with an allowlisted environment, so a key the table names through env_key would never reach it. The
		// key is written into the owner-only private config instead, as the bearer token Codex would have sent.
		if (envHeaders) {
			return { kind: 'none', dropped: true, reason: `the [model_providers.${provider}] table takes header values from the environment (env_http_headers), which the private Codex config cannot carry; write them in http_headers` };
		}
		if (envKeyLine >= 0) {
			const key = typeof envKey === 'string' ? env[envKey] : undefined;
			if (hasToken) lines.splice(envKeyLine, 1);
			else if (typeof key !== 'string' || key.trim() === '') {
				return { kind: 'none', dropped: true, reason: `the [model_providers.${provider}] table takes its key from env_key ${typeof envKey !== 'string' ? '(unreadable)' : /^[A-Za-z_][A-Za-z0-9_]*$/.test(envKey) ? envKey : '(not a variable name)'}, which is not set` };
			} else lines[envKeyLine] = `experimental_bearer_token = ${JSON.stringify(key.trim())}`;
		}
		return { kind: 'relay', provider, baseUrl,
			config: { top: `model_provider = ${JSON.stringify(provider)}\n`, tables: `\n${lines.join('\n')}\n` } };
	}
	const openaiBaseUrl = top.get('openai_base_url');
	if (top.has('openai_base_url') && !usableUrl(openaiBaseUrl)) return { kind: 'none', dropped: true, reason: 'the Codex config sets an openai_base_url this reader cannot use' };
	if (usableUrl(openaiBaseUrl)) {
		return { kind: 'relay', provider: null, baseUrl: openaiBaseUrl.trim(), config: { top: `openai_base_url = ${JSON.stringify(openaiBaseUrl.trim())}\n`, tables: '' } };
	}
	return { kind: 'none', reason: 'the Codex config names no model_provider and no openai_base_url' };
}

/** True when an isolated config.toml carries the route: its line first, its tables whole. */
export const configCarriesRoute = (text, config) => text.startsWith(config.top) && text.includes(config.tables);

/** One line naming the route, its host only (no path, no token): safe to print and to keep in a run file. */
export function describeCodexRoute(route) {
	const host = (url) => { try { return new URL(url).host; } catch { return 'an unreadable address'; } };
	if (route?.kind === 'relay') {
		const where = route.baseUrl ? host(route.baseUrl) : 'the provider default address';
		return route.provider === null ? `relay at ${where} (openai_base_url)` : `relay "${route.provider}" at ${where}`;
	}
	if (route?.kind === 'direct') return 'direct sign-in (--direct-sign-in): calls go straight to the provider on the copied sign-in, not through any relay';
	return `none: ${route?.reason ?? 'unknown'}`;
}

/**
 * The route plan of a game coordinator, from MINEAGEN_CODEX_ROUTE: unset (a player: the relay passes through when the
 * Codex config names one, else Codex's own sign-in, never refused), "required" (our runners: a game with no relay setting
 * is refused) or "direct" (a launch that copies a chosen sign-in on purpose: allowed to go without
 * a relay; a relay that is set still passes through). { route, codexConfig, refusal, line }: codexConfig goes into the
 * private Codex config; refusal, when set, stops the coordinator before any provider starts; line is safe to log.
 */
export function codexRoutePlan({ env = process.env, mode = env.MINEAGEN_CODEX_ROUTE, read = codexRoute } = {}) {
	const asked = typeof mode === 'string' ? mode.trim().toLowerCase() : '';
	if (!['', 'required', 'direct'].includes(asked)) {
		const refusal = `Codex launch refused: MINEAGEN_CODEX_ROUTE must be unset, "required" or "direct", not ${JSON.stringify(mode)}`;
		return { route: null, codexConfig: null, refusal, line: refusal };
	}
	const route = read({ env });
	if (route.kind === 'none' && asked === 'required') {
		const refusal = `Codex launch refused: no relay setting (${route.reason}). Name a model_provider or openai_base_url in the Codex config; a launch that copies a chosen sign-in sets MINEAGEN_CODEX_ROUTE=direct.`;
		return { route, codexConfig: null, refusal, line: refusal };
	}
	// A player whose config names no route plays as before and gets no line. A route the config names but this reader
	// cannot carry is never dropped silently: one warning line says so. Every other case says which route it takes.
	const why = route.dropped === true ? `the relay setting cannot be carried (${route.reason})` : 'no relay setting';
	const line = route.kind === 'relay' ? `codex route: ${describeCodexRoute(route)}`
		: asked === 'direct' ? `codex route: direct sign-in (MINEAGEN_CODEX_ROUTE=direct): ${why}, calls go straight to the provider`
			: route.dropped === true ? `codex route: warning: ${why}; Codex plays on its own sign-in, straight to the provider` : null;
	return { route, codexConfig: route.kind === 'relay' ? route.config : null, refusal: null, line };
}

const BARE_KEY = /^[A-Za-z0-9_-]+$/;
// A URL with a user, a password or a query can carry a secret, and Codex has no environment form for either.
const urlCarriesSecret = (value) => { try { const url = new URL(value); return url.username !== '' || url.password !== '' || url.search !== ''; } catch { return false; } };
const SECRET_ON_ARGV = 'would put a secret on the command line, which other users of the machine can read';
export const RELAY_KEY_VARIABLE = 'MINEAGEN_CODEX_RELAY_KEY';

/**
 * A relay route as `codex exec -c` overrides, for a launch that skips the user config (--ignore-user-config) and keeps
 * the operator's own Codex home for its sign-in. { args, environment } or { refusal }. Secret values never go on the
 * command line, which other users of the machine can read: the bearer token becomes env_key and each header value becomes
 * env_http_headers, both naming variables in environment, which the launch adds to the child's environment.
 */
export function codexExecRoute(route) {
	if (route?.kind !== 'relay') return { refusal: 'no relay setting' };
	const args = [], environment = {};
	for (const statement of tomlStatements(route.config.top)) {
		if (statement.path.at(-1) === 'openai_base_url' && urlCarriesSecret(statement.value)) return { refusal: `the relay's openai_base_url holds a user, password or query, which ${SECRET_ON_ARGV}` };
		args.push('-c', `${statement.path.join('.')}=${statement.valueRaw}`);
	}
	let table = [];
	for (const statement of tomlStatements(route.config.tables)) {
		if (statement.type === 'header') {
			if (statement.array) return { refusal: `the relay table holds an array of tables (${statement.raw}), which the Codex command line cannot carry` };
			table = statement.path;
			continue;
		}
		const full = [...table, ...statement.path];
		const name = full.join('.');
		if (!full.every((part) => BARE_KEY.test(part))) return { refusal: `the relay setting ${JSON.stringify(full)} has a key the Codex command line cannot carry` };
		const [, provider, field] = full;
		if (field === 'query_params') return { refusal: `the relay's query_params ${SECRET_ON_ARGV}` };
		if (full.length === 3 && field === 'base_url' && urlCarriesSecret(statement.value)) return { refusal: `the relay's base_url holds a user, password or query, which ${SECRET_ON_ARGV}` };
		if (full.length === 3 && field === 'experimental_bearer_token') {
			if (typeof statement.value !== 'string') return { refusal: 'the relay token is not a string' };
			environment[RELAY_KEY_VARIABLE] = statement.value;
			args.push('-c', `model_providers.${provider}.env_key=${JSON.stringify(RELAY_KEY_VARIABLE)}`);
		} else if (field === 'http_headers') {
			if (full.length !== 4 || typeof statement.value !== 'string') return { refusal: `write the relay's headers as a [model_providers.${provider}.http_headers] table of strings` };
			const variable = `MINEAGEN_CODEX_RELAY_HEADER_${Object.keys(environment).filter((key) => key.startsWith('MINEAGEN_CODEX_RELAY_HEADER_')).length}`;
			environment[variable] = statement.value;
			args.push('-c', `model_providers.${provider}.env_http_headers.${full[3]}=${JSON.stringify(variable)}`);
		} else args.push('-c', `${name}=${statement.valueRaw}`);
	}
	// codex exec runs with --ignore-user-config, so no shell policy hides these from the shell commands the judge model
	// runs. Keep the relay's token and header values out of them.
	if (Object.keys(environment).length > 0) args.push('-c', `shell_environment_policy.exclude=${JSON.stringify(['MINEAGEN_CODEX_RELAY_*'])}`);
	return { args, environment };
}

/**
 * The route a Codex judge (`codex exec`) takes: through the operator's relay, or refused. direct says the run judges on
 * Codex's own sign-in on purpose (flag names the option that said so). { kind: 'relay' | 'direct', args, environment, line } or
 * { kind: 'none', refusal }. line is safe to print: the host only, never a token.
 */
export function judgeCodexRoute({ direct = false, env = process.env, read = codexRoute, flag = '--direct-sign-in', otherwise = '' } = {}) {
	if (direct) return { kind: 'direct', args: [], environment: {}, line: `Codex judge route: direct sign-in (${flag}): judge calls go straight to the provider` };
	const route = read({ env });
	const exec = codexExecRoute(route);
	if (exec.refusal) {
		// A relay the config names but this route cannot carry is said so; only a config with none is told to name one.
		const named = route.kind === 'relay' || route.dropped === true;
		const why = named ? `the relay setting cannot be carried (${route.kind === 'relay' ? exec.refusal : route.reason})` : `no relay setting (${route.reason})`;
		const fix = named ? 'Change the relay setting in the Codex config' : 'Name a model_provider or openai_base_url in the Codex config';
		return { kind: 'none', refusal: `Codex judge refused: ${why}. ${fix}, or pass ${flag} to judge on Codex's own sign-in.${otherwise ? ` ${otherwise}` : ''}` };
	}
	return { kind: 'relay', args: exec.args, environment: exec.environment, line: `Codex judge route: ${describeCodexRoute(route)}` };
}
