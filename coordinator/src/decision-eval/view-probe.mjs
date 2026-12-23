// What a build shows the model, probed without a model, at the wire. view-diff.mjs compares it between two builds.
//
// Each recorded moment is played through the build's real provider service (the decision-eval runner's own Claude or
// Codex adapter) with a scripted stand-in for the model: it makes the calls models really made at that moment (from the
// decision-eval sample cache) and the calls that reach each canned step reply. Everything the stand-in receives is
// hashed: the instructions and tools, the wake message as written to the provider, every tool result as the provider
// returns it, and what the runner recorded of each call (its normalised form or rejection, and the canned reply it got).
// Every distinct call recorded at a moment is also passed through the build's normaliser on its own.
//
// It runs inside each build (run.mjs --dry-run, which the harness copies into the base worktree), so the runner it
// drives imports that build's own provider services. A moment with no recorded calls, or with a canned reply no call
// reaches, is reported as not compared; a sample that fails makes the whole probe fail.

import { EventEmitter } from 'node:events';
import { createHash } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { mkdtemp, rm } from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';

const sha256 = (text) => createHash('sha256').update(text).digest('hex');
// View ids are fixed by the runner; canonicalised again for builds that name them per session.
const canonical = (text) => String(text).replace(/observation-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}-/g, 'observation-session-');
export const VIEW_PROBE_VERSION = 4;
/** Recorded call sequences replayed at the wire per moment (the most frequent first); every recorded call is normalised. */
export const WIRE_SCRIPTS_PER_CASE = 6;
/** Canned-reply histories walked per moment; a moment with more is reported as not compared. */
export const MAX_CANNED_HISTORIES = 64;
const STOPPED_MARK = 'DECISION_EVAL_STOPPED';

/** The production normaliser and rejection path of this build; null and a reason when it lacks one. */
export async function loadProduction(importModule = (name) => import(new URL(`../${name}`, import.meta.url))) {
	try {
		const tools = await importModule('native-minecraft-tools.mjs');
		const failures = await importModule('failure-schema.mjs');
		const diagnostics = await importModule('arena-script/errors.mjs').catch(() => ({}));
		const codex = await importModule('codex-app-server.mjs').catch(() => ({}));
		const production = {
			normalizeMinecraftToolCall: tools.normalizeMinecraftToolCall, toolResultContent: tools.toolResultContent,
			toolAdjustments: tools.toolAdjustments ?? (() => undefined), toolNames: (tools.MINECRAFT_DYNAMIC_TOOLS ?? []).map((tool) => tool.name),
			toolErrorResult: failures.toolErrorResult, arenaScriptDiagnosticFields: diagnostics.arenaScriptDiagnosticFields ?? (() => ({})),
			buildCodexArgs: codex.buildCodexArgs, resolveCodexLaunch: codex.resolveCodexLaunch ?? null,
		};
		const missing = Object.entries(production).filter(([, value]) => value === undefined || (Array.isArray(value) && value.length === 0)).map(([name]) => name);
		return missing.length ? { production: null, error: `this build lacks ${missing.join(', ')}` } : { production, error: null };
	} catch (error) {
		return { production: null, error: `cannot load the tool-call path: ${String(error?.message ?? error).slice(0, 300)}` };
	}
}

/**
 * A call that reaches one canned choice: its recorded command as an act call, else the tool or first body action its
 * `when` predicate names. Null when it names neither.
 */
export function cannedCall(choice) {
	if (choice?.recorded?.command?.actionType) return { name: 'act', args: { actionType: choice.recorded.command.actionType, arguments: structuredClone(choice.recorded.command.arguments ?? {}) } };
	const when = choice?.when ?? choice;
	const found = [];
	const tools = [];
	const visit = (node) => {
		if (node === null || typeof node !== 'object') return;
		if (Array.isArray(node)) { node.forEach(visit); return; }
		if (node.firstAction !== undefined || node.action !== undefined) found.push(node);
		const tool = typeof node.tool === 'string' ? node.tool : node.tool?.eq ?? (Array.isArray(node.tool?.in) ? node.tool.in[0] : undefined);
		if (typeof tool === 'string') tools.push(tool);
		for (const key of ['all', 'any']) if (node[key] !== undefined) visit(node[key]);
	};
	visit(when);
	const node = found[0];
	if (node === undefined) return tools.length ? { name: tools[0], args: {} } : null;
	const type = [node.firstAction ?? node.action].flat()[0];
	if (typeof type !== 'string') return null;
	const args = {};
	for (const [key, matcher] of Object.entries(node.firstActionArgs ?? node.actionArgs ?? {})) {
		if (key.includes('.') || matcher === null || typeof matcher !== 'object') continue;
		const value = matcher.eq ?? matcher.gte ?? matcher.gt ?? (Array.isArray(matcher.in) ? matcher.in[0] : undefined);
		if (value !== undefined) args[key] = value;
	}
	return { name: 'act', args: { actionType: type, arguments: args } };
}

/** Every history through a case's canned steps (one choice per step), each as the calls that reach it; null over the cap. */
export function cannedHistories(steps = [], cap = MAX_CANNED_HISTORIES) {
	let histories = [[]];
	for (const step of steps) {
		const next = [];
		for (const history of histories) for (const choice of step.canned) next.push([...history, choice]);
		if (next.length > cap) return null;
		histories = next;
	}
	return steps.length === 0 ? [] : histories.map((history) => history.map(cannedCall));
}

// Bad calls whose rejection the model reads, normalised directly. Every tool with no or an unknown argument, plus act
// shapes that models get wrong. The wire replays below carry the same rejections through the provider's wrapper.
function rejectionCorpus(toolNames) {
	const calls = [{ name: 'no_such_tool', args: {} }];
	for (const name of toolNames) calls.push({ name, args: {} }, { name, args: { unexpectedArgument: 1 } });
	calls.push({ name: 'act', args: { actionType: 'no_such_action' } }, { name: 'act', args: { actions: [] } }, { name: 'act', args: { actionType: 'navigate_to', arguments: { x: 'north' } } });
	return calls;
}

/** The production view of one call: the normalised call when accepted, else the rejection the model reads. */
function presentCall(production, call) {
	let tool;
	try { tool = production.normalizeMinecraftToolCall(call.name, structuredClone(call.args ?? {})); }
	catch (error) { return canonical(JSON.stringify(production.toolResultContent(production.toolErrorResult(error, production.arenaScriptDiagnosticFields(error)), false))); }
	return JSON.stringify({ accepted: tool, adjusted: production.toolAdjustments(tool) ?? null });
}

/**
 * What the model's own process is started with, as the build asks for it: the CLI arguments (the tools switched on, the
 * system prompt, permissions), the environment the build adds and the working folder. The tool server's address and
 * bearer token change every run, so only their shape is kept; a file named in the arguments is read in.
 */
function claudeLaunchView(command, args, options = {}, mcpConfig) {
	const shape = (value) => value && typeof value === 'object' ? Object.fromEntries(Object.entries(value).map(([key, inner]) => [key, ['url', 'headers'].includes(key) ? Object.keys(inner && typeof inner === 'object' ? inner : {}).sort() : shape(inner)])) : value;
	const shown = args.map((arg, index) => {
		if (args[index - 1] === '--mcp-config') return `mcp-config ${JSON.stringify(shape(mcpConfig))}`;
		if (args[index - 1] === '--system-prompt-file' || args[index - 1] === '--append-system-prompt-file') { try { return `file ${sha256(readFileSync(arg, 'utf8'))}`; } catch { return 'file (unreadable)'; } }
		return arg;
	});
	const { PATH, Path, ...env } = options.env ?? {};
	return canonical(JSON.stringify({ command: path.basename(String(command)), args: shown, cwd: options.cwd ?? null, env: Object.fromEntries(Object.entries(env).sort(([a], [b]) => a.localeCompare(b))) }));
}

/** A stand-in Claude Code process: connects to the real tool server, makes the script's calls, records what it reads. */
class ScriptedClaudeCode extends EventEmitter {
	constructor(command, args, options, script, wire) {
		super();
		this.pid = 4_242;
		this.exitCode = null;
		this.signalCode = null;
		this.stdout = new EventEmitter();
		this.stdout.setEncoding = () => {};
		this.stderr = new EventEmitter();
		this.stdin = new EventEmitter();
		this.stdin.destroyed = false;
		this.stdin.write = (text) => { for (const line of String(text).split('\n').filter(Boolean)) this.#onLine(JSON.parse(line)); return true; };
		this.stdin.end = () => {};
		this.script = script;
		this.wire = wire;
		this.args = args;
		this.interrupted = false;
		const configIndex = args.indexOf('--mcp-config');
		const mcpConfig = JSON.parse(readFileSync(args[configIndex + 1], 'utf8'));
		this.mcp = mcpConfig.mcpServers.minecraft;
		this.wire.read.push(`launch\0${claudeLaunchView(command, args, options, mcpConfig)}`);
		queueMicrotask(() => { this.connected = this.#connect().catch((error) => { this.wire.failure ??= `tool server: ${error.message}`; }); });
	}

	async rpc(method, params = {}) {
		const response = await fetch(this.mcp.url, { method: 'POST', headers: { 'content-type': 'application/json', ...this.mcp.headers }, body: JSON.stringify({ jsonrpc: '2.0', id: 1, method, params }) });
		return response.json();
	}

	emitLine(value) { this.stdout.emit('data', `${JSON.stringify(value)}\n`); }
	exit(code = 0) { this.exitCode = code; this.emit('close', code, null); }

	async #connect() {
		// The initialize reply reaches the model too: its server instructions go into Claude Code's system prompt.
		const initialized = await this.rpc('initialize', { protocolVersion: '2025-11-25', capabilities: {}, clientInfo: { name: 'claude-code' } });
		this.wire.read.push(`initialize\0${canonical(JSON.stringify(initialized.result ?? initialized.error ?? null))}`);
		this.wire.read.push(`tools\0${JSON.stringify((await this.rpc('tools/list')).result)}`);
		this.emitLine({ type: 'system', subtype: 'init', session_id: 'wire-session', model: this.args[this.args.indexOf('--model') + 1] });
	}

	async #play() {
		for (const [index, call] of this.script.entries()) {
			if (this.interrupted) break;
			const response = await this.rpc('tools/call', { name: call.name, arguments: call.args ?? {}, _meta: { 'claudecode/toolUseId': `toolu_wire_${index}` } });
			const text = JSON.stringify(response.result ?? response.error ?? null);
			this.wire.read.push(`result ${index}\0${canonical(text)}`);
			if (text.includes(STOPPED_MARK)) break;
		}
		await new Promise((resolve) => setImmediate(resolve));
		if (!this.interrupted) this.emitLine({ type: 'result', subtype: 'success', is_error: false, result: 'done', session_id: 'wire-session' });
	}

	#onLine(message) {
		if (message.type === 'user') {
			this.wire.read.push(`user\0${canonical(JSON.stringify(message.message))}`);
			void Promise.resolve(this.connected).then(() => this.#play()).catch((error) => { this.wire.failure ??= `scripted model: ${error.message}`; });
		}
		if (message.type === 'control_request' && message.request?.subtype === 'interrupt') {
			this.interrupted = true;
			this.emitLine({ type: 'control_response', response: { subtype: 'success', request_id: message.request_id } });
			this.emitLine({ type: 'result', subtype: 'error_during_execution', is_error: true, session_id: 'wire-session' });
		}
	}
}

/** A stand-in Codex app-server: answers the service's requests, makes the script's tool calls, records what it reads. */
class ScriptedCodexServer extends EventEmitter {
	constructor({ model, effort }) {
		super();
		this.model = model;
		this.effort = effort;
		this.threads = 0;
		this.turns = 0;
		this.pending = new Map();
		this.requestIds = 0;
		this.script = [];
		this.wire = null;
	}

	async start() {}
	async stop() {}
	notify() {}
	respond(id, result) {
		const resolve = this.pending.get(id);
		this.pending.delete(id);
		resolve?.(result);
	}

	async request(method, params) {
		const strip = ({ threadId, expectedTurnId, ...rest } = {}) => rest;
		if (method === 'initialize') return { userAgent: 'wire-probe' };
		if (method === 'account/login/start') return { type: 'apiKey' };
		if (method === 'model/list') return { data: [{ id: this.model, model: this.model, supportedReasoningEfforts: [{ reasoningEffort: this.effort }], serviceTiers: [] }], nextCursor: null };
		if (method === 'thread/start') {
			this.wire?.read.push(`thread\0${canonical(JSON.stringify(strip(params)))}`);
			// The service checks that the app-server confirmed its dedicated workspace and isolated instructions.
			return { thread: { id: `thread-${++this.threads}` }, cwd: params.cwd, runtimeWorkspaceRoots: params.runtimeWorkspaceRoots, instructionSources: [],
				...(params.permissions === undefined ? {} : { activePermissionProfile: { id: params.permissions } }) };
		}
		if (method === 'turn/start') {
			const turnId = `turn-${++this.turns}`;
			this.wire?.read.push(`turn\0${canonical(JSON.stringify(strip(params)))}`);
			const turn = { threadId: params.threadId, turnId, interrupted: false };
			this.turn = turn;
			queueMicrotask(() => void this.#play(turn).catch((error) => { if (this.wire) this.wire.failure ??= `scripted model: ${error.message}`; }));
			return { turn: { id: turnId } };
		}
		if (method === 'turn/interrupt') {
			// Codex sends no result for a call still running when its turn is interrupted: the model reads none.
			if (this.turn && this.turn.turnId === params.turnId && !this.turn.interrupted) {
				this.turn.interrupted = true;
				for (const [id, resolve] of this.pending) { this.pending.delete(id); resolve(undefined); }
				if (!this.turn.inFlight) queueMicrotask(() => this.#end(this.turn, 'interrupted'));
			}
			return {};
		}
		if (method === 'turn/steer') {
			this.wire?.read.push(`steer\0${canonical(JSON.stringify(strip(params)))}`);
			return { turnId: params.expectedTurnId };
		}
		throw new Error(`the wire probe does not answer ${method}`);
	}

	#end(turn, status) {
		if (turn.ended) return;
		turn.ended = true;
		if (status === 'completed') this.emit('notification', { method: 'item/completed', params: { threadId: turn.threadId, turnId: turn.turnId, item: { type: 'agentMessage', text: 'done' } } });
		this.emit('notification', { method: 'turn/completed', params: { threadId: turn.threadId, turnId: turn.turnId, turn: { id: turn.turnId, status } } });
	}

	async #play(turn) {
		for (const [index, call] of this.script.entries()) {
			if (turn.interrupted) break;
			const id = `wire-${++this.requestIds}`;
			const answered = new Promise((resolve) => this.pending.set(id, resolve));
			turn.inFlight = true;
			this.emit('serverRequest', { id, method: 'item/tool/call', params: { threadId: turn.threadId, turnId: turn.turnId, callId: `call_wire_${index}`, tool: call.name, arguments: call.args ?? {} } });
			const text = JSON.stringify(await answered) ?? 'no result: the turn was interrupted';
			turn.inFlight = false;
			this.wire.read.push(`result ${index}\0${canonical(text)}`);
			if (text.includes(STOPPED_MARK)) break;
		}
		await new Promise((resolve) => setImmediate(resolve));
		this.#end(turn, turn.interrupted ? 'interrupted' : 'completed');
	}
}

/** One adapter for the whole probe; `play(script)` arms the stand-in for the next sample and returns its transcript. */
async function wireAdapter({ provider, model, effort, runner, render, root, production }) {
	let current = null;
	if (provider === 'claude') {
		const adapter = runner.createClaudeAdapter({
			model, effort, root, planningTimeoutMs: 15_000, interruptTimeoutMs: 2_000, environment: { PATH: process.env.PATH ?? '' },
			spawn: (command, args, options) => new ScriptedClaudeCode(command, args, options, current.script, current.wire),
			terminate: async (child) => { if (child.exitCode === null) child.exit(0); },
		});
		await adapter.start();
		return { adapter, launch: null, arm: (script, wire) => { current = { script, wire }; } };
	}
	const transport = new ScriptedCodexServer({ model, effort });
	const minecraftWorkspace = await render.evalMinecraftWorkspace(path.join(root, 'minecraft-agent'));
	const adapter = runner.createCodexAdapter({ model, effort, root, planningTimeoutMs: 15_000, transport, minecraftWorkspace });
	await adapter.start();
	// The real app-server would be started with these arguments: the model's tools (shell, apps, plugins), project docs
	// and skills are switched on or off there. The stand-in transport never starts one, so they are read from the build's
	// own launch resolver, with the runner's launch profile, on a fixed platform and an empty environment.
	const profile = { model, reasoningEffort: effort, serviceTier: adapter.serviceTier ?? 'default', environment: {} };
	const resolved = production.resolveCodexLaunch === null ? null
		: production.resolveCodexLaunch(profile, { platform: 'linux', env: {}, execPath: 'node', existsSync: () => false });
	const launch = canonical(JSON.stringify(resolved === null ? production.buildCodexArgs(profile)
		: { command: path.basename(String(resolved.command)), args: resolved.args, env: Object.fromEntries(Object.entries(resolved.environment ?? {}).sort(([a], [b]) => a.localeCompare(b))) }));
	return { adapter, launch, arm: (script, wire) => { transport.script = script; transport.wire = wire; } };
}

/** What the runner recorded of a sample, without timings or ids. */
const recordedSample = (sample) => JSON.stringify({
	calls: sample.calls.map(({ name, args, normalized, normalizeError, canned }) => ({ name, args, normalized, normalizeError: normalizeError === null ? null : canonical(normalizeError), canned })),
	stop: sample.stop, instructions: sample.rendered?.sentInstructionsSha256 ?? null, sentMatches: sample.rendered?.sentMatches ?? null,
});

/** Plays one script on one case; the transcript of everything the stand-in read and the runner recorded. */
async function playScript(wire, { testCase, render, script, sampleId, runner }) {
	const record = { read: [], failure: null };
	wire.arm(script, record);
	const sample = await runner.runSample(wire.adapter, { testCase, rendered: render, sample: 0, sampleId });
	if (sample.error !== null) throw new Error(`${testCase.id}: the sample failed (${sample.error.code}: ${sample.error.message})`);
	if (record.failure !== null) throw new Error(`${testCase.id}: ${record.failure}`);
	const reached = sample.calls.filter((call) => call.canned).map((call) => `${call.canned.step}:${call.canned.choice}`);
	return { text: `${record.read.join('\n')}\n${recordedSample(sample)}`, results: record.read.filter((line) => line.startsWith('result ')).join('\n'), reached };
}

/**
 * Recorded call sequences per case from decision-eval sample cache rows ({ caseId, calls: [{ name, args }] }): each
 * distinct sequence with its count, most frequent first. Probe-mode rows are skipped (their replies were not
 * production's).
 */
export function recordedScripts(rows) {
	const byCase = new Map();
	for (const row of rows) {
		if (typeof row?.caseId !== 'string' || !Array.isArray(row.calls) || row.calls.length === 0 || row.calls.some((call) => call?.probe)) continue;
		const calls = row.calls.map((call) => ({ name: String(call.name), args: call.args ?? {} }));
		const key = JSON.stringify(calls);
		const scripts = byCase.get(row.caseId) ?? new Map();
		byCase.set(row.caseId, scripts);
		const entry = scripts.get(key) ?? { calls, count: 0 };
		entry.count += 1;
		scripts.set(key, entry);
	}
	return Object.fromEntries([...byCase].sort(([a], [b]) => a.localeCompare(b)).map(([id, scripts]) => [id,
		[...scripts.entries()].sort(([ak, a], [bk, b]) => b.count - a.count || ak.localeCompare(bk)).map(([, entry]) => entry)]));
}

/**
 * Probes one build. cases are the case definitions, renders maps case id to the render (input, recoverySummary, hashes),
 * recorded maps case id to its recorded call sequences (recordedScripts). Returns { version, error, cases: { id: sha },
 * notCompared: { id: reason }, rejections: sha, counts }.
 */
export async function probeViews(cases, renders, { provider = 'claude', model, effort = 'low', recorded = null, runner, render, root = null, load = loadProduction, perCase = WIRE_SCRIPTS_PER_CASE, transcripts = null } = {}) {
	if (recorded === null) return { version: VIEW_PROBE_VERSION, error: 'no recorded calls were given, so nothing the model reads after its wake was compared' };
	const { production, error } = await load();
	if (production === null) return { version: VIEW_PROBE_VERSION, error };
	// Paths under the work root reach the model (the workspace in the instructions and thread settings), so view-diff
	// gives both builds the same root, emptied first.
	if (root !== null) await rm(root, { recursive: true, force: true });
	const workRoot = root ?? await mkdtemp(path.join(os.tmpdir(), 'decision-eval-wire-'));
	let wire = null;
	try {
		wire = await wireAdapter({ provider, model, effort, runner, render, root: workRoot, production });
		const hashes = {}, notCompared = {};
		const counts = { samples: 0, recordedSequences: 0, normalisedCalls: 0, cannedHistories: 0 };
		for (const testCase of cases) {
			const rendered = renders.get(testCase.id);
			if (rendered === undefined) continue;
			const sequences = recorded[testCase.id] ?? [];
			if (!sequences.length) { notCompared[testCase.id] = 'no recorded calls at this moment'; continue; }
			const histories = cannedHistories(testCase.steps ?? []);
			if (histories === null) { notCompared[testCase.id] = `more than ${MAX_CANNED_HISTORIES} canned-reply histories`; continue; }
			if (histories.some((history) => history.includes(null))) { notCompared[testCase.id] = 'a canned reply names no call that reaches it'; continue; }
			const parts = wire.launch === null ? [] : [`launch\0${wire.launch}`];
			// Every recorded call through the normaliser; the most frequent sequences, and every canned history, at the wire.
			const distinct = new Map();
			for (const { calls } of sequences) for (const call of calls) distinct.set(JSON.stringify([call.name, call.args]), call);
			for (const [key, call] of [...distinct].sort(([a], [b]) => a.localeCompare(b))) parts.push(`normalise ${key}\0${presentCall(production, call)}`);
			counts.normalisedCalls += distinct.size;
			const scripts = [...sequences.slice(0, perCase).map(({ calls }) => calls), ...histories];
			const limit = (testCase.steps ?? []).length + 4;
			const reached = new Set();
			for (const [index, script] of scripts.entries()) {
				const played = await playScript(wire, { testCase, render: rendered, script: script.slice(0, limit), sampleId: `wire-${sha256(testCase.id).slice(0, 12)}-${index}`, runner });
				for (const choice of played.reached) reached.add(choice);
				parts.push(`script ${index}\0${JSON.stringify(script)}\0${played.text}`);
				counts.samples += 1;
			}
			// Each canned reply must have been shown at least once: a call built for it can still miss its predicate.
			const missed = (testCase.steps ?? []).flatMap((step, index) => step.canned.map((_, choice) => `${index}:${choice}`)).filter((choice) => !reached.has(choice));
			if (missed.length) { notCompared[testCase.id] = `a canned reply no replayed call reached (step:choice ${missed.join(', ')})`; continue; }
			counts.recordedSequences += Math.min(perCase, sequences.length);
			counts.cannedHistories += histories.length;
			hashes[testCase.id] = sha256(parts.join('\n'));
			transcripts?.set(testCase.id, parts);
		}
		// The rejection wording for calls no recorded moment made: normalised directly, and one through the wire.
		const corpus = rejectionCorpus(production.toolNames);
		const first = cases.find((testCase) => renders.has(testCase.id) && hashes[testCase.id] !== undefined);
		// Only the tool result goes in: the rest of that transcript is the first moment's own wake.
		const corpusWire = first === undefined ? '' : (await playScript(wire, { testCase: first, render: renders.get(first.id), script: [corpus[0]], sampleId: 'wire-rejection', runner })).results;
		const rejections = sha256(`${corpus.map((call) => `${call.name}\0${JSON.stringify(call.args)}\0${presentCall(production, call)}`).join('\n')}\n${corpusWire}`);
		return { version: VIEW_PROBE_VERSION, error: null, provider, model, effort, cases: hashes, notCompared, rejections, counts: { ...counts, rejectionCalls: corpus.length } };
	} catch (caught) {
		return { version: VIEW_PROBE_VERSION, error: `probe failed: ${String(caught?.message ?? caught).slice(0, 400)}` };
	} finally {
		await wire?.adapter.stop().catch(() => {});
		if (root === null) await rm(workRoot, { recursive: true, force: true }).catch(() => {});
	}
}
