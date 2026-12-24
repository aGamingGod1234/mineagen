// A Codex judge (codex exec --ignore-user-config) goes through the relay named in the operator's Codex config, or is
// refused before anything launches or spends; --direct-sign-in judges on Codex's own sign-in on purpose.
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { chmod, mkdtemp, readFile, rm, writeFile } from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import test from 'node:test';
import { codexExecRoute, codexRoute, judgeCodexRoute, RELAY_KEY_VARIABLE } from '../src/decision-eval/codex-route.mjs';
import { createJudge, invokeJudgeCli } from '../src/decision-eval/judge.mjs';
import { invokeJudgeCli as invokeGeneralityJudgeCli, JudgeAttemptError } from '../src/benchmark/generality-judge.mjs';
import { gatedSuiteRun, parseSuiteArgs, runSuite } from '../../scripts/quality/run-generality.mjs';
import { parseArgs as parseCompareArgs } from '../../scripts/decision-eval/compare.mjs';
import { scoreChoices } from '../../scripts/decision-eval/choices.mjs';

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..', '..');
const TOKEN = 'relay-secret-token-7f3a';
const HEADER = 'relay-header-value-91c2';
const RELAY_CONFIG = `model = "gpt-6.1-sol"
model_provider = "pool"

[model_providers.pool]
name = "pool"
base_url = "http://127.0.0.1:9/v1"
wire_api = "responses"
experimental_bearer_token = "${TOKEN}"
request_max_retries = 1

[model_providers.pool.http_headers]
X-Probe = "${HEADER}"
`;
const routeFrom = (text) => codexRoute({ env: { CODEX_HOME: '/codex-home' }, readFile: () => text });
const relayRoute = () => judgeCodexRoute({ read: () => routeFrom(RELAY_CONFIG) });
const noRelay = () => ({ kind: 'none', reason: 'no Codex config at /codex-home/config.toml' });

// Runs fn with CODEX_HOME pointing at a folder holding text as config.toml (or nothing), so the default reader sees it.
async function withCodexHome(text, fn) {
	const home = await mkdtemp(path.join(os.tmpdir(), 'judge-relay-home-'));
	const previous = process.env.CODEX_HOME;
	try {
		if (text !== null) await writeFile(path.join(home, 'config.toml'), text);
		process.env.CODEX_HOME = home;
		return await fn();
	} finally {
		if (previous === undefined) delete process.env.CODEX_HOME; else process.env.CODEX_HOME = previous;
		await rm(home, { recursive: true, force: true });
	}
}

// A stand-in codex that records its command line and the relay variables it was given, then answers one verdict.
async function fakeCodex(root) {
	const executable = path.join(root, 'fake-codex');
	const record = path.join(root, 'record.json');
	await writeFile(executable, `#!/usr/bin/env node
const fs = require('node:fs');
const args = process.argv.slice(2);
// Like codex exec 0.177 and the 0.179 app-server: a -c key it does not know stops it before any call.
if (args.includes('model_supports_reasoning_summaries=true')) process.exit(5);
const env = Object.fromEntries(Object.entries(process.env).filter(([key]) => key.startsWith('MINEAGEN_CODEX_RELAY_')));
fs.writeFileSync(${JSON.stringify(record)}, JSON.stringify({ args, env }));
let input = '';
process.stdin.on('data', chunk => input += chunk).on('end', () => {
 const out = args.indexOf('--output-last-message');
 if (out >= 0) fs.writeFileSync(args[out + 1], JSON.stringify({ verdicts: [{ id: 'A1', verdict: 'good', rationale: 'ok' }] }));
 console.log(JSON.stringify({ type: 'turn.completed', usage: { input_tokens: 10, cached_input_tokens: 0, output_tokens: 2 } }));
});
`);
	await chmod(executable, 0o755);
	return { executable, record };
}
const readRecord = async (file) => JSON.parse(await readFile(file, 'utf8'));
const exists = (file) => readFile(file).then(() => true, () => false);
const pairs = (args) => args.flatMap((arg, i) => (args[i - 1] === '-c' ? [arg] : []));

test('the relay becomes -c overrides; the token and header values go in variables, never on the command line', () => {
	const route = relayRoute();
	assert.equal(route.kind, 'relay');
	const overrides = pairs(route.args);
	assert.ok(!overrides.some((pair) => pair.startsWith('model=')), 'the judge names its own model');
	assert.ok(overrides.includes('model_provider="pool"'));
	assert.ok(overrides.includes('model_providers.pool.base_url="http://127.0.0.1:9/v1"'));
	assert.ok(overrides.includes('model_providers.pool.wire_api="responses"'));
	assert.ok(overrides.includes('model_providers.pool.request_max_retries=1'));
	assert.ok(overrides.includes(`model_providers.pool.env_key="${RELAY_KEY_VARIABLE}"`));
	assert.ok(overrides.includes('model_providers.pool.env_http_headers.X-Probe="MINEAGEN_CODEX_RELAY_HEADER_0"'));
	assert.equal(route.environment[RELAY_KEY_VARIABLE], TOKEN);
	assert.equal(route.environment.MINEAGEN_CODEX_RELAY_HEADER_0, HEADER);
	const visible = JSON.stringify(route.args) + route.line;
	assert.ok(!visible.includes(TOKEN) && !visible.includes(HEADER), 'no secret on the command line or the printed line');
	assert.match(route.line, /^Codex judge route: .*127\.0\.0\.1/);
});

test('a judge with no relay is refused, naming the opt-in; direct sign-in is only on request', () => {
	const refused = judgeCodexRoute({ read: noRelay });
	assert.equal(refused.kind, 'none');
	assert.match(refused.refusal, /^Codex judge refused: no relay setting .*--direct-sign-in/);
	assert.match(judgeCodexRoute({ read: noRelay, flag: '--judge-direct-sign-in yes' }).refusal, /--judge-direct-sign-in yes/);
	let reads = 0;
	const direct = judgeCodexRoute({ direct: true, read: () => { reads++; return noRelay(); } });
	assert.deepEqual([direct.kind, direct.args, direct.environment, reads], ['direct', [], {}, 0]);
	assert.match(direct.line, /direct sign-in/);
});

test('relay settings the command line cannot carry are refused, not dropped', () => {
	const arrays = routeFrom('model_provider = "pool"\n[model_providers.pool]\nbase_url = "http://h/v1"\n[[model_providers.pool.extra]]\na = 1\n');
	assert.match(codexExecRoute(arrays).refusal, /array of tables/);
	const inlineHeaders = routeFrom('model_provider = "pool"\n[model_providers.pool]\nbase_url = "http://h/v1"\nhttp_headers = { X-A = "b" }\n');
	assert.match(codexExecRoute(inlineHeaders).refusal, /http_headers\] table of strings/);
	assert.match(judgeCodexRoute({ read: () => inlineHeaders }).refusal, /^Codex judge refused: the relay setting cannot be carried \(write the relay's headers.*Change the relay setting/);
});

for (const [name, invoke] of [['decision-test judge', invokeJudgeCli], ['generality judge', invokeGeneralityJudgeCli]]) {
	test(`${name}: codex exec gets the relay overrides and the token only in its environment`, { skip: process.platform === 'win32' }, async () => {
		const root = await mkdtemp(path.join(os.tmpdir(), 'judge-relay-'));
		try {
			const { executable, record } = await fakeCodex(root);
			const route = relayRoute();
			await invoke({ provider: 'codex', model: 'gpt-6.1-sol', effort: 'medium', executable, timeoutMs: 5_000, prompt: 'grade', route });
			const seen = await readRecord(record);
			assert.ok(seen.args.includes('--ignore-user-config'));
			const exec = seen.args.indexOf('exec');
			for (const override of pairs(route.args)) assert.ok(seen.args.indexOf(override) > exec, `codex exec got ${override}`);
			assert.ok(!JSON.stringify(seen.args).includes(TOKEN) && !JSON.stringify(seen.args).includes(HEADER));
			assert.deepEqual(seen.env, { [RELAY_KEY_VARIABLE]: TOKEN, MINEAGEN_CODEX_RELAY_HEADER_0: HEADER });
		} finally { await rm(root, { recursive: true, force: true }); }
	});

	test(`${name}: with no relay and no route given, nothing launches and nothing is charged`, { skip: process.platform === 'win32' }, async () => {
		const root = await mkdtemp(path.join(os.tmpdir(), 'judge-relay-'));
		try {
			const { executable, record } = await fakeCodex(root);
			await withCodexHome(null, async () => {
				await assert.rejects(invoke({ provider: 'codex', model: 'gpt-6.1-sol', effort: 'medium', executable, timeoutMs: 5_000, prompt: 'grade' }),
					(error) => /^Codex judge refused/.test(error.message) && error.costUsd === 0);
			});
			assert.equal(await exists(record), false, 'the judge never launched');
		} finally { await rm(root, { recursive: true, force: true }); }
	});
}

test('createJudge refuses a real Codex judge with no relay when it is built, and hands the route to every call', async () => {
	await withCodexHome(null, async () => {
		assert.throws(() => createJudge({ playerProvider: 'claude' }), /^Error: Codex judge refused/);
		assert.equal(createJudge({ playerProvider: 'claude', directSignIn: true }).route.kind, 'direct');
		assert.equal(createJudge({ playerProvider: 'codex' }).route, null, 'a Claude judge needs no Codex route');
		assert.equal(createJudge({ playerProvider: 'claude', invoke: async () => ({}) }).route, null, 'an injected judge reads no Codex config');
	});
	await withCodexHome(RELAY_CONFIG, async () => {
		const seen = [];
		const route = relayRoute();
		const judge = createJudge({ playerProvider: 'claude', codexRoute: route, invoke: async (args) => { seen.push(args); return { text: JSON.stringify({ verdicts: [{ id: 'A1', verdict: 'good', rationale: 'ok' }] }), costUsd: 0.01 }; } });
		assert.equal(createJudge({ playerProvider: 'claude' }).route.kind, 'relay');
		await judge({ id: 'c1', family: 'f', state: {}, expect: { judge: { rubric: 'move away' } } }, [{ caseId: 'c1', sample: 0, calls: [{ name: 'moveTo', args: {} }] }]).catch(() => {});
		assert.ok(seen.length > 0, 'the judge was called');
		for (const args of seen) assert.equal(args.route, route);
	});
});

test('run-generality refuses a Codex judge with no relay before the game plays', async () => {
	assert.equal(parseSuiteArgs(['--arms', 'a', '--out', 'o', '--judge-direct-sign-in', 'yes']).judgeDirectSignIn, true);
	assert.throws(() => parseSuiteArgs(['--arms', 'a', '--out', 'o', '--judge-direct-sign-in', 'no']), /takes yes/);
	const job = { reserveUsd: 5, codexObserverCap: true, scenario: { id: 'T01', goal: 'g', objective: { type: 'health', minimum: 10 } }, repetition: 1, arm: 'B',
		judge: { armProvider: 'claude', effort: 'medium' }, options: { provider: 'claude', effort: 'low', out: '.' } };
	let played = 0, gateways = 0;
	const deps = { execute: async () => { played++; throw new Error('played'); }, gatewayFactory: async () => { gateways++; return { close: async () => {} }; } };
	await withCodexHome(null, async () => {
		await assert.rejects(gatedSuiteRun(job, deps), /^Error: Codex judge refused: .*--judge-direct-sign-in yes/);
		assert.deepEqual([played, gateways], [0, 0]);
		await assert.rejects(gatedSuiteRun({ ...job, judge: { ...job.judge, directSignIn: true } }, deps), /played/);
		assert.equal(played, 1, 'direct sign-in on request lets the game play');
		// The suite checks once at its start, before any fixture loads or worker launches.
		await assert.rejects(runSuite({ provider: 'claude', codexObserverCap: true }), /^Error: Codex judge refused/);
		await assert.rejects(runSuite({ provider: 'claude', codexObserverCap: true, judgeDirectSignIn: true }), /--port-base/);
	});
});

test('tier1 builds its judge before the play model answers', async () => {
	const source = await readFile(path.join(ROOT, 'scripts/decision-eval/tier1.mjs'), 'utf8');
	const judgeAt = source.indexOf('const judge = createJudge(');
	assert.ok(judgeAt > 0 && judgeAt < source.indexOf('spawn(process.execPath, runArgs'));
	assert.match(source.slice(judgeAt, source.indexOf('});', judgeAt)), /directSignIn: args\['direct-sign-in'\]/);
});

test('compare and choices take --direct-sign-in, and choices refuses a Codex classifier before any classifier runs', async () => {
	assert.equal(parseCompareArgs(['--cases', 'c', '--candidate', 'r', '--direct-sign-in'])['direct-sign-in'], true);
	const classifiers = [{ provider: 'claude', model: 'claude-opus-5-5', effort: 'medium' }, { provider: 'codex', model: 'gpt-6.1-sol', effort: 'medium' }];
	await withCodexHome(null, async () => {
		await assert.rejects(scoreChoices({ cases: [], runs: { a: [], b: [] }, classifiers }), /Codex judge refused/);
		const lines = [];
		await scoreChoices({ cases: [], runs: { a: [], b: [] }, classifiers, directSignIn: true, log: (line) => lines.push(line) });
		assert.deepEqual(lines.map((line) => /direct sign-in/.test(line)), [true]);
	});
});

test('eval.mjs refuses a Codex judge with no relay before either arm plays, and hands --direct-sign-in to compare', async () => {
	const source = await readFile(path.join(ROOT, 'scripts/decision-eval/eval.mjs'), 'utf8');
	assert.match(source, /'--judge', args\.judge, \.\.\.\(args\['direct-sign-in'\] \? \['--direct-sign-in'\] : \[\]\)/);
	const home = await mkdtemp(path.join(os.tmpdir(), 'judge-relay-home-'));
	const out = await mkdtemp(path.join(os.tmpdir(), 'judge-relay-eval-'));
	try {
		const evalCli = path.join(ROOT, 'scripts/decision-eval/eval.mjs');
		const result = spawnSync(process.execPath, [evalCli, '--baseline', 'HEAD', '--cases', fileURLToPath(import.meta.url), '--out', out], {
			cwd: ROOT, encoding: 'utf8', timeout: 60_000, env: { ...process.env, CODEX_HOME: home } });
		assert.equal(result.status, 2, result.stderr);
		assert.match(result.stderr, /^eval: Codex judge refused: .*--direct-sign-in.*--judge off/m);
		assert.equal(await exists(path.join(out, 'eval.log')), false, 'refused before the run started');
	} finally { await rm(home, { recursive: true, force: true }); await rm(out, { recursive: true, force: true }); }
});

test('the judges start codex exec from the CLI alone, whatever app-server settings the launch added', async () => {
	const { buildCodexArgs, buildCodexExecConfigArgs, codexCommandPrefix, resolveCodexLaunch } = await import('../src/codex-app-server.mjs');
	const config = { model: 'gpt-6.1-sol', reasoningEffort: 'low', serviceTier: 'default' };
	// With an API key in the environment the launch adds an app-server-only setting after buildCodexArgs.
	const keyed = resolveCodexLaunch(config, { platform: 'linux', env: { PATH: '', OPENAI_API_KEY: 'stand-in' } });
	assert.ok(keyed.args.length > buildCodexArgs(config).length);
	assert.deepEqual(codexCommandPrefix(keyed.args), []);
	assert.deepEqual(codexCommandPrefix(['codex.js', ...buildCodexArgs(config)]), ['codex.js']);
	// Codex 0.179 refuses to start on this key, in the app-server too.
	assert.ok(!keyed.args.includes('model_supports_reasoning_summaries=true'));
	assert.ok(!buildCodexExecConfigArgs(config).includes('model_supports_reasoning_summaries=true'));
	assert.ok(!buildCodexExecConfigArgs(config).includes('app-server'));
});

test('relay values the command line cannot carry safely are refused: non-string token or header, odd keys, secrets in URLs', () => {
	const base = 'model_provider = "pool"\n[model_providers.pool]\nbase_url = "http://h/v1"\n';
	const refusal = (text) => judgeCodexRoute({ read: () => routeFrom(text) }).refusal ?? '';
	assert.equal(routeFrom(base).kind, 'relay');
	assert.equal(refusal(base), '');
	assert.match(refusal(`${base}experimental_bearer_token = 5\n`), /relay token is not a string/);
	assert.match(refusal(`${base}[model_providers.pool.http_headers]\nX-A = 5\n`), /http_headers\] table of strings/);
	assert.match(refusal(`${base}"x.y" = "1"\n`), /key the Codex command line cannot carry/);
	assert.match(refusal(`${base}[model_providers.pool.query_params]\nkey = "${TOKEN}"\n`), /query_params would put a secret on the command line/);
	assert.match(refusal(`${base}query_params = { key = "${TOKEN}" }\n`), /query_params would put a secret/);
	assert.match(refusal('model_provider = "pool"\n[model_providers.pool]\nbase_url = "http://user:pw@h/v1"\n'), /base_url holds a user, password or query/);
	assert.match(refusal('model_provider = "pool"\n[model_providers.pool]\nbase_url = "http://:pw@h/v1"\n'), /base_url holds a user, password or query/);
	assert.match(refusal(`model_provider = "pool"\n[model_providers.pool]\nbase_url = "http://${TOKEN}@h/v1"\n`), /base_url holds a user, password or query/);
	assert.ok(!refusal(`model_provider = "pool"\n[model_providers.pool]\nbase_url = "http://${TOKEN}@h/v1"\n`).includes(TOKEN));
	assert.match(refusal('model_provider = "pool"\n[model_providers.pool]\nbase_url = "http://h/v1?key=abc"\n'), /base_url holds a user, password or query/);
	assert.match(refusal('openai_base_url = "http://h/v1?key=abc"\n'), /openai_base_url holds a user, password or query/);
	for (const text of [`${base}query_params = { key = "${TOKEN}" }\n`, 'openai_base_url = "http://h/v1?key=abc"\n']) assert.ok(!refusal(text).includes('abc') && !refusal(text).includes(TOKEN));
});

test('each relay header gets its own variable with its own value, and the judge shell never sees them', () => {
	const two = judgeCodexRoute({ read: () => routeFrom('model_provider = "pool"\n[model_providers.pool]\nbase_url = "http://h/v1"\n[model_providers.pool.http_headers]\nX-A = "first"\nX-B = "second"\n') });
	const named = Object.fromEntries(two.args.filter((arg) => arg.includes('env_http_headers.')).map((arg) => arg.split('env_http_headers.')[1].split('=')).map(([header, variable]) => [header, JSON.parse(variable)]));
	assert.deepEqual(Object.keys(named), ['X-A', 'X-B']);
	assert.notEqual(named['X-A'], named['X-B']);
	assert.deepEqual([two.environment[named['X-A']], two.environment[named['X-B']]], ['first', 'second']);
	assert.ok(two.args.includes('shell_environment_policy.exclude=["MINEAGEN_CODEX_RELAY_*"]'));
	for (const variable of Object.keys(two.environment)) assert.match(variable, /^MINEAGEN_CODEX_RELAY_/);
	// A relay with no secret puts nothing in the environment and needs no shell setting.
	const plain = judgeCodexRoute({ read: () => routeFrom('openai_base_url = "http://h/v1"\n') });
	assert.deepEqual([plain.environment, plain.args.some((arg) => arg.startsWith('shell_environment_policy'))], [{}, false]);
});

test('a relay the config names but the judge cannot carry is called that, not "no relay setting"', () => {
	const envHeaders = judgeCodexRoute({ read: () => routeFrom('model_provider = "pool"\n[model_providers.pool]\nbase_url = "http://h/v1"\n[model_providers.pool.env_http_headers]\nX-A = "VAR"\n') });
	assert.match(envHeaders.refusal, /^Codex judge refused: the relay setting cannot be carried \(.*env_http_headers.*\)\. Change the relay setting in the Codex config, or pass --direct-sign-in/);
	assert.doesNotMatch(envHeaders.refusal, /no relay setting|Name a model_provider/);
	assert.match(judgeCodexRoute({ read: () => routeFrom('model = "m"\n') }).refusal, /^Codex judge refused: no relay setting \(.*\)\. Name a model_provider or openai_base_url/);
});

test('a generality worker hands its judge route to every judge call', async () => {
	const job = { reserveUsd: 5, codexObserverCap: true, scenario: { id: 'T01', goal: 'g', objective: { type: 'health', minimum: 10 } }, repetition: 1, arm: 'B',
		judge: { armProvider: 'claude', effort: 'medium', directSignIn: true }, options: { provider: 'claude', effort: 'low', out: '.' } };
	const route = { kind: 'direct', args: [], environment: {}, line: 'direct' };
	const seen = [];
	let asked = null;
	const run = await gatedSuiteRun(job, {
		execute: async () => ({ runs: [{ artifacts: null, metrics: { modelCalls: 1 }, setup: null, gate: {} }] }),
		judge: async ({ invoke }) => { await invoke({ round: 1, attempt: 1, prompt: 'p' }); return { costUsd: 0, unknownSpend: false }; },
		invokeJudge: async (args) => { seen.push(args); return { text: '{}', costUsd: 0 }; },
		readJudgeRoute: (options) => { asked = options; return route; },
		gatewayFactory: async () => ({ close: async () => {} }), readText: async () => '' });
	assert.equal(run.judge.costUsd, 0);
	assert.deepEqual(asked, { direct: true, flag: '--judge-direct-sign-in yes' });
	assert.equal(seen.length, 1);
	assert.equal(seen[0].route, route);
});
