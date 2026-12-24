import assert from 'node:assert/strict';
import { spawn, spawnSync } from 'node:child_process';
import { EventEmitter } from 'node:events';
import { mkdtempSync, rmSync } from 'node:fs';
import http from 'node:http';
import { tmpdir } from 'node:os';
import path from 'node:path';
import test from 'node:test';

import { DEFAULT_NATIVE_TURN_BUDGET_MS } from '../src/agent-planner.mjs';
import { buildCodexArgs, CODE_MODE_EXEC_YIELD_MS, codexExecYieldArgs, CodexStdioTransport, resolveCodexLaunch } from '../src/codex-app-server.mjs';
import { MAX_DURATION_MS } from '../src/constants.mjs';
import { createDynamicCoordinator } from '../src/dynamic-main.mjs';
import { MAX_FIND_TIMEOUT_MS } from '../src/find-search.mjs';
import { OBTAIN_MAX_TIMEOUT_MS } from '../src/obtain-runner.mjs';
import { createProviderChildEnvironment } from '../src/provider-environment.mjs';

// Runs the installed Codex against a fake model server, so it costs no model calls. Not on Windows: there Codex is a
// shell shim, the quoted -c values would need cmd quoting and killing the shell would leave Codex running.
const liveCodex = process.platform === 'win32' ? 'the live Codex tests run on Linux and macOS only'
	: spawnSync('codex', ['--version'], { encoding: 'utf8', timeout: 10_000 }).status === 0 ? false : 'codex is not installed';
const STEP_MS = 2_500;
const TURN_LIMIT_MS = 30_000;

// The fake model answers the first request with an exec script that calls do_step, and every later
// request with an empty reply that ends the turn. It records the last input item of each request.
function startFakeModel() {
	const requests = [];
	const server = http.createServer((req, res) => {
		let body = '';
		req.on('data', (chunk) => { body += chunk; });
		req.on('end', () => {
			if (!req.url.includes('/responses')) { res.writeHead(404); res.end(); return; }
			const input = JSON.parse(body).input ?? [];
			requests.push(input.at(-1));
			const n = requests.length;
			const item = n === 1
				? { type: 'custom_tool_call', id: 'ctc_1', call_id: 'call_1', name: 'exec', status: 'completed',
					input: 'const r = await tools.do_step({verb:"obtain",target:{item:"stone_pickaxe"}});\ntext(r);' }
				: { type: 'message', id: `msg_${n}`, role: 'assistant', status: 'completed', content: [{ type: 'output_text', text: '', annotations: [] }] };
			const send = (type, data) => res.write(`event: ${type}\ndata: ${JSON.stringify({ type, ...data })}\n\n`);
			res.writeHead(200, { 'content-type': 'text/event-stream' });
			send('response.created', { response: { id: `resp_${n}` } });
			send('response.output_item.added', { output_index: 0, item });
			send('response.output_item.done', { output_index: 0, item });
			send('response.completed', { response: { id: `resp_${n}`, usage: { input_tokens: 100, input_tokens_details: { cached_tokens: 0 }, output_tokens: 5, output_tokens_details: { reasoning_tokens: 0 }, total_tokens: 105 } } });
			res.end();
		});
	});
	return new Promise((resolve) => server.listen(0, '127.0.0.1', () => resolve({ server, requests, port: server.address().port })));
}

// One native turn in which do_step takes stepMs (Infinity: it never answers). Returns the last input item of each model
// request. Fails, instead of hanging, when Codex exits or errors first or the turn runs past TURN_LIMIT_MS.
async function runTurn(args, stepMs = STEP_MS) {
	const { server, requests, port } = await startFakeModel();
	const home = mkdtempSync(path.join(tmpdir(), 'codex-exec-yield-'));
	let child = null;
	let timer = null;
	try {
		child = spawn('codex', [...args,
			'-c', 'model_provider="fake"',
			'-c', `model_providers.fake={name="fake",base_url="http://127.0.0.1:${port}/v1",wire_api="responses",env_key="FAKE_MODEL_KEY"}`,
		], { env: { ...process.env, CODEX_HOME: home, FAKE_MODEL_KEY: 'fake' }, stdio: ['pipe', 'pipe', 'pipe'] });
		let stderr = '';
		child.stderr.setEncoding('utf8').on('data', (chunk) => { stderr = (stderr + chunk).slice(-2_000); });
		const failed = new Promise((resolve, reject) => {
			child.once('error', reject);
			// 'close', not 'exit': by then the reason it printed has arrived.
			child.once('close', (code, signal) => reject(new Error(`codex exited early (code ${code}, signal ${signal}): ${stderr.trim()}`)));
			child.stdin.on('error', reject);
			timer = setTimeout(() => reject(new Error(`the turn did not finish within ${TURN_LIMIT_MS} ms`)), TURN_LIMIT_MS);
		});
		failed.catch(() => {});
		const guard = (promise) => Promise.race([promise, failed]);
		let nextId = 0;
		const pending = new Map();
		const send = (message) => child.stdin.write(`${JSON.stringify({ jsonrpc: '2.0', ...message })}\n`);
		const call = (method, params) => guard(new Promise((resolve) => { nextId += 1; pending.set(nextId, resolve); send({ id: nextId, method, params }); }));
		let turnDone;
		const completed = new Promise((resolve) => { turnDone = resolve; });
		let buffer = '';
		child.stdout.on('data', (chunk) => {
			buffer += chunk;
			for (let at = buffer.indexOf('\n'); at >= 0; at = buffer.indexOf('\n')) {
				const line = buffer.slice(0, at);
				buffer = buffer.slice(at + 1);
				if (!line.trim()) continue;
				const message = JSON.parse(line);
				if (message.id !== undefined && message.method === undefined) { pending.get(message.id)?.(message.result); continue; }
				if (message.method === 'item/tool/call') {
					if (stepMs !== Infinity) setTimeout(() => send({ id: message.id, result: { success: true, contentItems: [{ type: 'inputText', text: '{"state":"SUCCEEDED"}' }] } }), stepMs);
				} else if (message.method === 'turn/completed') turnDone();
			}
		});
		await call('initialize', { clientInfo: { name: 'exec-yield-test', version: '0' }, capabilities: { experimentalApi: true, requestAttestation: false } });
		send({ method: 'initialized', params: {} });
		const started = await call('thread/start', { ephemeral: true, approvalPolicy: 'never', sandbox: 'read-only', baseInstructions: 'Test.',
			dynamicTools: [{ name: 'do_step', description: 'Runs one step.', inputSchema: { type: 'object', properties: { verb: { type: 'string' } } } }] });
		await call('turn/start', { threadId: started.thread.id, input: [{ type: 'text', text: 'wake' }] });
		await guard(completed);
		return requests;
	} finally {
		clearTimeout(timer);
		if (child !== null && child.exitCode === null && child.signalCode === null) {
			const exited = new Promise((resolve) => child.once('exit', resolve));
			child.kill();
			const stopped = await Promise.race([exited.then(() => true), new Promise((resolve) => setTimeout(resolve, 5_000, false))]);
			if (!stopped) child.kill('SIGKILL');
		}
		server.close();
		rmSync(home, { recursive: true, force: true });
	}
}

// A child process that reports itself started and records nothing else, so a transport can launch without Codex.
function fakeChild() {
	const child = new EventEmitter();
	child.stdout = new EventEmitter(); child.stderr = new EventEmitter(); child.stdin = new EventEmitter();
	child.stdin.write = () => true; child.stdin.end = () => {};
	child.pid = 4242; child.exitCode = null; child.signalCode = null;
	child.kill = () => { child.exitCode = 0; child.emit('exit', 0, null); return true; };
	return child;
}

const outputText = (item) => JSON.stringify(item?.output ?? '');
const sol = { model: 'gpt-6.2-sol', reasoningEffort: 'low', serviceTier: 'default' };
const SWITCH_ON = { MINEAGEN_CODEX_LONG_EXEC_YIELD: 'on' };
const yieldArg = (ms) => ['-c', `features.code_mode.default_exec_yield_time_ms=${ms}`];
const hasYield = (args) => args.some((arg) => arg.includes('default_exec_yield_time_ms'));

test('the launch adds the long exec yield only when the launch profile carries the switch', () => {
	assert.deepEqual(codexExecYieldArgs(sol), []);
	assert.deepEqual(codexExecYieldArgs({ ...sol, longExecYield: true }), yieldArg(CODE_MODE_EXEC_YIELD_MS));
	assert.deepEqual(resolveCodexLaunch(sol, { platform: 'linux', env: {} }).args, buildCodexArgs(sol));
	assert.deepEqual(resolveCodexLaunch({ ...sol, longExecYield: true }, { platform: 'linux', env: {} }).args, [...buildCodexArgs(sol), ...yieldArg(CODE_MODE_EXEC_YIELD_MS)]);
});

test('codex.longExecYield reaches the Codex launch from the coordinator environment through the filtered game environment', async () => {
	const coordinatorEnvironment = { ...SWITCH_ON, PATH: process.env.PATH ?? '' };
	// The game launch hands Codex the filtered environment, which drops the switch variable itself.
	const filtered = createProviderChildEnvironment('codex', coordinatorEnvironment, null);
	assert.equal(filtered.MINEAGEN_CODEX_LONG_EXEC_YIELD, undefined);
	for (const switchOn of [false, true]) {
		const launched = [];
		let transport = null;
		createDynamicCoordinator({ codex: { launchProfile: { ...sol, cwd: process.cwd() } }, bridge: { port: 25570, secret: 's'.repeat(32) } }, {
			env: switchOn ? coordinatorEnvironment : { PATH: coordinatorEnvironment.PATH },
			memoryDirectory: null,
			codexTransportFactory: (profile) => {
				transport = new CodexStdioTransport(profile, { spawn: (command, args) => { launched.push(args); return fakeChild(); }, launch: { platform: 'linux' }, stopTimeoutMs: 1, usageMirror: null });
				return transport;
			},
		});
		assert.ok(transport !== null, 'the coordinator built its Codex transport through the factory');
		// What the game launch does before it starts Codex.
		transport.setEnvironment({ ...filtered, CODEX_HOME: path.join(tmpdir(), 'unused-codex-home') });
		await transport.start();
		await transport.stop();
		assert.equal(launched.length, 1);
		assert.equal(hasYield(launched[0]), switchOn, `switch ${switchOn ? 'on' : 'off'}`);
	}
});

test('the long exec yield outlasts every step time limit', () => {
	for (const limit of [OBTAIN_MAX_TIMEOUT_MS, DEFAULT_NATIVE_TURN_BUDGET_MS, MAX_DURATION_MS, MAX_FIND_TIMEOUT_MS]) {
		assert.ok(CODE_MODE_EXEC_YIELD_MS > limit, `${CODE_MODE_EXEC_YIELD_MS} <= ${limit}`);
	}
});

test('a step outlasting the exec yield costs the model an extra call', { skip: liveCodex, timeout: 60_000 }, async () => {
	const requests = await runTurn([...buildCodexArgs(sol), ...yieldArg(1_000)]);
	assert.equal(requests[1]?.type, 'custom_tool_call_output');
	assert.match(outputText(requests[1]), /Script running/);
});

test('a hung step still hands control back to the model at the yield', { skip: liveCodex, timeout: 60_000 }, async () => {
	const requests = await runTurn([...buildCodexArgs(sol), ...yieldArg(1_000)], Infinity);
	assert.match(outputText(requests[1]), /Script running/);
});

// The same 2.5 s step against a 1 s yield: the switch's flag, launched after it, must lift the yield past the step.
test('with the switch on, a step longer than the yield returns in the first exec reply', { skip: liveCodex, timeout: 60_000 }, async () => {
	const requests = await runTurn([...buildCodexArgs(sol), ...yieldArg(1_000), ...codexExecYieldArgs({ ...sol, longExecYield: true })]);
	assert.equal(requests.length, 2);
	assert.equal(requests[1]?.type, 'custom_tool_call_output');
	assert.match(outputText(requests[1]), /Script completed/);
	assert.match(outputText(requests[1]), /SUCCEEDED/);
});
