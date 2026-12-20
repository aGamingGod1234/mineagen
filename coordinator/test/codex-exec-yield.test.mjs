import assert from 'node:assert/strict';
import { spawn, spawnSync } from 'node:child_process';
import { mkdtempSync, rmSync } from 'node:fs';
import http from 'node:http';
import { tmpdir } from 'node:os';
import path from 'node:path';
import test from 'node:test';

import { buildCodexArgs } from '../src/codex-app-server.mjs';

// Runs the installed Codex against a fake model server, so it costs no model calls.
const codexInstalled = spawnSync('codex', ['--version'], { encoding: 'utf8', shell: process.platform === 'win32' }).status === 0;
const STEP_MS = 2_500;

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

// One native turn in which do_step takes STEP_MS. Returns the input that ended each model request.
async function runTurn(args) {
	const { server, requests, port } = await startFakeModel();
	const home = mkdtempSync(path.join(tmpdir(), 'codex-exec-yield-'));
	const child = spawn('codex', [...args,
		'-c', 'model_provider="fake"',
		'-c', `model_providers.fake={name="fake",base_url="http://127.0.0.1:${port}/v1",wire_api="responses",env_key="FAKE_MODEL_KEY"}`,
	], { env: { ...process.env, CODEX_HOME: home, FAKE_MODEL_KEY: 'fake' }, stdio: ['pipe', 'pipe', 'ignore'], shell: process.platform === 'win32' });
	try {
		let nextId = 0;
		const pending = new Map();
		const send = (message) => child.stdin.write(`${JSON.stringify({ jsonrpc: '2.0', ...message })}\n`);
		const call = (method, params) => new Promise((resolve) => { nextId += 1; pending.set(nextId, resolve); send({ id: nextId, method, params }); });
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
					setTimeout(() => send({ id: message.id, result: { success: true, contentItems: [{ type: 'inputText', text: '{"state":"SUCCEEDED"}' }] } }), STEP_MS);
				} else if (message.method === 'turn/completed') turnDone();
			}
		});
		await call('initialize', { clientInfo: { name: 'exec-yield-test', version: '0' }, capabilities: { experimentalApi: true, requestAttestation: false } });
		send({ method: 'initialized', params: {} });
		const started = await call('thread/start', { ephemeral: true, approvalPolicy: 'never', sandbox: 'read-only', baseInstructions: 'Test.',
			dynamicTools: [{ name: 'do_step', description: 'Runs one step.', inputSchema: { type: 'object', properties: { verb: { type: 'string' } } } }] });
		await call('turn/start', { threadId: started.thread.id, input: [{ type: 'text', text: 'wake' }] });
		await completed;
		return requests;
	} finally {
		child.kill();
		server.close();
		rmSync(home, { recursive: true, force: true });
	}
}

const outputText = (item) => JSON.stringify(item?.output ?? '');
const sol = { model: 'gpt-6.2-sol', reasoningEffort: 'low', serviceTier: 'default' };

test('a step outlasting the exec yield costs the model an extra call', { skip: !codexInstalled && 'codex is not installed', timeout: 60_000 }, async () => {
	const args = buildCodexArgs(sol).map((arg) => arg.startsWith('features.code_mode.default_exec_yield_time_ms=') ? 'features.code_mode.default_exec_yield_time_ms=1000' : arg);
	const requests = await runTurn(args);
	assert.equal(requests[1]?.type, 'custom_tool_call_output');
	assert.match(outputText(requests[1]), /Script running/);
});

test('with the launch yield, the step result returns in the first exec reply', { skip: !codexInstalled && 'codex is not installed', timeout: 60_000 }, async () => {
	const requests = await runTurn(buildCodexArgs(sol));
	assert.equal(requests.length, 2);
	assert.equal(requests[1]?.type, 'custom_tool_call_output');
	assert.match(outputText(requests[1]), /Script completed/);
	assert.match(outputText(requests[1]), /SUCCEEDED/);
});
