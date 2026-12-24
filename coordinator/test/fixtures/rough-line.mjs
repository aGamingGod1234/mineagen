/**
 * Cuts, stalls and garbles the line between a game and the AI side of a playing bot at a chosen byte, then reports
 * whether the bot came back: it hears a new player message, acts, every order it gave ran once and was settled, and
 * which player messages it never heard. The line is real loopback TCP; the game is a stand-in that keeps the promises
 * MultiplexedServerBridge.java keeps (results kept until acknowledged, goal revision + 1 when the link drops).
 *
 *   node test/fixtures/rough-line.mjs --cases 300 --seed 1 --shard 0/3 [--kill 0] [--first 'game crashed']
 */
import { fork } from 'node:child_process';
import { randomBytes } from 'node:crypto';
import { mkdtemp, rm } from 'node:fs/promises';
import net from 'node:net';
import { join } from 'node:path';
import { tmpdir } from 'node:os';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { AgentRegistry } from '../../src/agent-registry.mjs';
import { createDynamicCoordinator } from '../../src/dynamic-main.mjs';
import { decodeModelFacts, encodeNativeEventInput } from '../../src/model-fact-encoding.mjs';
import { createActionResultReplayProof, createBridgeAuthenticationProof } from '../../src/protocol-v2.mjs';
import { observation, seededRandom, within } from './rough-saves.mjs';

const AGENT = 'agent-a', SECRET = 's'.repeat(32), HERE = fileURLToPath(import.meta.url);
const pause = (ms) => new Promise((resolve) => setTimeout(resolve, ms));
const ACTIVE = new Set(['STARTING', 'PLANNING', 'ACTING']), OWN = new Set(['killed', 'game crashed']);

/** What can happen to the line. `to` is the side that stops getting whole lines: the bot's program or the game. */
export const FAULTS = Object.freeze({
	'cut to-bot': { to: 'bot', kind: 'cut' }, 'cut to-game': { to: 'game', kind: 'cut' },
	'stall to-bot': { to: 'bot', kind: 'stall' }, 'stall to-game': { to: 'game', kind: 'stall' },
	'garbled byte': { to: 'bot', kind: 'garble' }, 'missing bytes': { to: 'bot', kind: 'skip' },
	'doubled line': { to: 'bot', kind: 'double' }, 'rubbish line': { to: 'bot', kind: 'rubbish' },
	'unknown bot': { to: 'bot', kind: 'stranger' },
	// From here on one finished order's result holds something the AI side cannot read, each time it is sent.
	'unreadable extra': { to: 'bot', kind: 'extra' }, 'unreadable reason': { to: 'bot', kind: 'reason' }, 'killed': { to: 'game', kind: 'kill' },
	// The game dies and starts again from its last save, which is older than its own list of results and the bot's notes.
	'game crashed': { to: 'game', kind: 'crash' },
});

/** The AI side with a stand-in model: every turn gives one to three short orders. `report` gets what the model saw. */
export async function startBot({ port, directory, report }) {
	const registry = new AgentRegistry(), active = new Map();
	let turn = 0;
	const heard = (request, input) => {
		const lines = JSON.parse(input.split('\n')[1]).conversation?.entries ?? [];
		if (decodeModelFacts(JSON.parse(encodeNativeEventInput(input).split('\n')[1])) === null) throw new Error('unreadable turn');
		return lines.map(({ text }) => Number(/\d+/.exec(text)[0]));
	};
	const planner = {
		beginReconcile(records, options) {
			const result = registry.reconcile(records, options);
			return { registry: result, complete: Promise.resolve({ registry: result, providers: { valid: result.records, invalid: [], catalog: { refreshedAtEpochMs: 1, models: [] } } }) };
		},
		async requestNativeTurn(request) {
			const id = `${process.pid}-${port}-${++turn}`, mine = { stopped: false };
			active.set(request.agentId, mine);
			const sequences = heard(request, request.input);
			await pause(5);
			if (mine.stopped) throw Object.assign(new Error('turn interrupted'), { code: 'TURN_INTERRUPTED' });
			report('heard', { sequences });
			try {
				for (let step = 0; step < 1 + turn % 3 && !mine.stopped; step++) {
					const callId = `call-${id}-${step}`;
					report('ordered', { callId });
					let result;
					try {
						result = await request.executeTool({ agentId: request.agentId, goalRevision: request.goalRevision, turnId: `turn-${id}`, callId,
							tool: { kind: 'action', actionType: 'wait', arguments: { durationMs: 1 } } });
					} catch (error) { result = { state: 'THREW', reasonCode: error.code ?? error.message }; }
					report('settled', { callId, state: result?.state ?? null, reasonCode: result?.reasonCode ?? null });
				}
			} finally { if (active.get(request.agentId) === mine) active.delete(request.agentId); }
			return { toolCalls: 1 };
		},
		async steerNativeTurn(request) {
			if (!active.has(request.agentId)) throw Object.assign(new Error('native turn ended'), { code: 'TURN_NOT_ACTIVE' });
			const sequences = heard(request, typeof request.input === 'function' ? await request.input() : request.input);
			if (!active.has(request.agentId)) throw Object.assign(new Error('native turn ended'), { code: 'TURN_NOT_ACTIVE' });
			report('heard', { sequences });
			return {};
		},
		async interrupt(agentId) { const mine = active.get(agentId); if (mine) mine.stopped = true; },
		async remove(id) { return registry.remove(id); },
	};
	const provider = { catalog: { stale: false, refresh: async () => ({ refreshedAtEpochMs: 1, models: [] }), assertSupported() {} }, async start() {}, async stop() {} };
	const coordinator = createDynamicCoordinator({
		bridge: { port, secret: SECRET, handshakeTimeoutMs: 600, heartbeatIntervalMs: 150, heartbeatTimeoutMs: 600, reconnectDelayMs: 20, maxReconnectDelayMs: 100 },
		codex: { controlProtocol: 'native_tools' },
	}, { registry, planner, codexService: provider, memoryDirectory: directory, env: { CODEX_HOME: directory, MINEAGEN_MESSAGES_SAVED_TOGETHER: process.env.MINEAGEN_MESSAGES_SAVED_TOGETHER }, setStatusInterval: () => null, clearStatusInterval: () => {} });
	coordinator.on('runtimeError', (error) => report('error', { code: error.code ?? error.message, message: error.message }));
	await coordinator.start();
	return coordinator;
}

/** The game's end of the line. */
class Game {
	record = { schemaVersion: 1, agentId: AGENT, provider: 'codex', model: 'gpt-6-astra', reasoningEffort: 'high', serviceTier: 'priority', skinVariant: 'default',
		state: 'IDLE', goalRevision: 0, queue: [], createdAtEpochMs: 1, updatedAtEpochMs: 1 };
	saved = null; instance = 'rough-line-game-1'; starts = 1;
	faults = []; fired = []; unreadable = null; sent = new Set(); ran = new Map(); unacknowledged = new Map(); told = new Map(); drops = []; bytes = { bot: 0, game: 0 }; broken = []; links = 0; repeated = []; refused = 0;
	onKill = () => {};
	#sequence = 0; #spoken = 0; #ids = 0; #session = null; #server;

	async listen() {
		this.#server = net.createServer((socket) => this.#connect(socket));
		await new Promise((resolve) => this.#server.listen(0, '127.0.0.1', resolve));
		return this.#server.address().port;
	}
	close() { this.#session?.socket.destroy(); this.#server.close(); }
	get ready() { return this.#session?.known === true; }

	#connect(socket) {
		const session = { socket, buffer: Buffer.alloc(0), greeted: false, known: false, stalled: false };
		this.#session?.socket.destroy();
		this.#session = session;
		socket.setNoDelay(true);
		socket.on('error', () => {});
		socket.on('close', () => this.#closed(session));
		socket.on('data', (chunk) => {
			if (session.stalled || socket.destroyed) return;
			const cutAt = this.#fault('game', chunk.length);
			session.buffer = Buffer.concat([session.buffer, cutAt === null ? chunk : chunk.subarray(0, cutAt.at)]);
			for (let end = session.buffer.indexOf(10); end >= 0 && !socket.destroyed; end = session.buffer.indexOf(10)) {
				const line = session.buffer.subarray(0, end).toString('utf8');
				session.buffer = session.buffer.subarray(end + 1);
				this.#accept(session, JSON.parse(line));
			}
			if (cutAt !== null) this.#strike(session, cutAt);
		});
	}
	/** The next fault aimed at this direction, once its byte is reached: where inside this chunk it lands. */
	#fault(to, length) {
		const from = this.bytes[to];
		this.bytes[to] += length;
		const next = this.faults[0];
		if (next === undefined || next.to !== to || this.bytes[to] <= next.byte) return null;
		this.faults.shift();
		this.fired.push(next.name);
		// The next one counts from here, so a second cut can land inside the new handshake.
		if (this.faults[0]) this.faults[0].byte += this.bytes[this.faults[0].to];
		return { ...next, at: Math.max(0, next.byte - from) };
	}
	#strike(session, { kind }) {
		if (kind === 'stall') { session.stalled = true; return; }
		if (kind === 'kill' || kind === 'crash') this.onKill();
		if (kind === 'crash') { this.#startAgain(session); return; }
		session.socket.destroy();
	}
	/** What the game does at its next start: orders the crash cut short get a result, message numbers begin again. */
	#startAgain(session) {
		this.starts += 1;
		this.instance = `rough-line-game-${this.starts}`;
		for (const [actionId, order] of this.ran) if (order !== true) {
			this.ran.set(actionId, true);
			this.unacknowledged.set(actionId, { ...order, observedAtEpochMs: Date.now(), state: 'FAILED', reasonCode: 'SERVER_RESTARTED', executionStarted: true });
		}
		this.#session = null; session.socket.destroy(); this.#sequence = 0; this.#spoken = 0;
		this.drops.push(Date.now());
		// A crash before the first save with a goal: the player gives the goal again, which is not what is tried here.
		if (this.saved !== null) this.record = structuredClone(this.saved);
	}
	#closed(session) {
		if (this.#session !== session) return;
		this.#session = null;
		this.drops.push(Date.now());
		if (session.greeted && ACTIVE.has(this.record.state)) Object.assign(this.record, { state: 'DISCONNECTED', goalRevision: this.record.goalRevision + 1 });
	}
	#envelope(type, agentId, payload) { return { protocolVersion: 2, serverInstanceId: this.instance, agentId, type, messageId: `server-${++this.#ids}`, payload }; }
	#write(type, agentId, payload, session = this.#session) {
		if (session === null || session.stalled || session.socket.destroyed) return;
		const line = Buffer.from(`${JSON.stringify(this.#envelope(type, agentId, payload))}\n`);
		const fault = this.#fault('bot', line.length);
		if (fault === null) { session.socket.write(line); return; }
		const { at, kind } = fault;
		if (kind === 'extra' || kind === 'reason') { this.unreadable = { kind, actionId: null }; session.socket.write(line); }
		else if (kind === 'double') session.socket.write(Buffer.concat([line, line]));
		else if (kind === 'rubbish') session.socket.write(Buffer.concat([line, Buffer.from('#$%{"not":\n')]));
		else if (kind === 'stranger') session.socket.write(Buffer.concat([line, Buffer.from(`${JSON.stringify(this.#envelope('observation', 'nobody', observation(1, { goalRevision: 0 })))}\n`)]));
		else if (kind === 'skip') session.socket.write(Buffer.concat([line.subarray(0, at), line.subarray(Math.min(line.length, at + 7))]));
		else if (kind === 'garble') { const wrong = Buffer.from(line); wrong[at] = wrong[at] === 1 ? 2 : 1; session.socket.write(wrong); }
		else { session.socket.write(line.subarray(0, at), () => this.#strike(session, fault)); if (kind === 'stall') session.stalled = true; }
	}
	#accept(session, { type, agentId, messageId, payload }) {
		if (type === 'auth_challenge') {
			Object.assign(session, { clientNonce: payload.clientNonce, serverNonce: randomBytes(32).toString('base64url') });
			const { clientNonce, serverNonce } = session;
			this.#write('auth_response', 'server', { replyTo: messageId, clientNonce, serverNonce, proof: createBridgeAuthenticationProof(SECRET, 'server', { clientNonce, serverNonce, serverInstanceId: this.instance }) }, session);
		} else if (type === 'hello') {
			session.greeted = true;
			this.links += 1;
			this.#write('hello_ack', 'server', { replyTo: messageId, authenticated: true, registry: [this.record] }, session);
			for (const result of this.unacknowledged.values()) this.#sendResult(result, session);
		} else if (type === 'heartbeat') this.#write('heartbeat', 'server', {}, session);
		else if (type === 'agent_ready') {
			if (payload.goalRevision !== this.record.goalRevision) return;
			if (payload.reconciled === true && this.record.state === 'DISCONNECTED' && this.record.currentGoal !== undefined) this.record.state = 'STARTING';
			session.known = true;
			this.look(true);
		} else if (type === 'request_observation') this.look(true);
		else if (type === 'action_command') this.#act(payload, session);
		else if (type === 'action_result_ack') this.unacknowledged.delete(payload.actionId);
		else if (type === 'agent_error') this.broken.push(payload.code);
	}
	#act({ actionId, actionType, goalRevision, traceId }, session) {
		const answer = { actionId, actionType, goalRevision, traceId, message: 'ok', elapsedMs: 1, physicalAttempted: false };
		if (goalRevision !== this.record.goalRevision) {
			this.refused += 1;
			this.#sendResult({ ...answer, observedAtEpochMs: Date.now(), state: 'FAILED', reasonCode: 'STALE_GOAL_REVISION', executionStarted: false }, session);
			return;
		}
		if (this.ran.has(actionId)) { this.repeated.push(actionId); return; }
		this.ran.set(actionId, answer);
		if (this.record.state === 'STARTING') this.record.state = 'ACTING';
		// The body finishes its order whether or not the line still stands.
		const start = this.starts;
		// A real order takes seconds. These take milliseconds, so on a slow disk they wait (5 s at most) until the AI side
		// has written down the ones before; else its notes fall further behind with every order and nothing else is tried.
		const finish = (waited) => {
			if (start !== this.starts) return;
			if (this.unacknowledged.size > 1 && this.ready && waited < 5_000) { setTimeout(finish, 10, waited + 10); return; }
			this.ran.set(actionId, true);
			const result = { ...answer, observedAtEpochMs: Date.now(), state: 'SUCCEEDED', reasonCode: 'WAITED', executionStarted: true };
			this.unacknowledged.set(actionId, result);
			if (this.#session?.greeted) this.#sendResult(result, this.#session);
			this.look(true);
		};
		setTimeout(finish, 5 + this.ran.size % 4 * 15, 0);
	}
	#sendResult(result, session) {
		const { clientNonce, serverNonce } = session;
		// The next order to finish: a result reads the same every time it is sent, as it does from the game's own log.
		if (this.unreadable && !this.sent.has(result.actionId) && this.unacknowledged.has(result.actionId)) this.unreadable.actionId ??= result.actionId;
		this.sent.add(result.actionId);
		const odd = this.unreadable?.actionId !== result.actionId ? {} : this.unreadable.kind === 'extra' ? { actionObservation: { observedAtEpochMs: 1, mood: 'grim' } } : { reasonCode: ' ' };
		this.#write('action_result', AGENT, { ...result, ...odd, commandId: result.actionId, replayProof: createActionResultReplayProof(SECRET, { clientNonce, serverNonce, serverInstanceId: this.instance, agentId: AGENT, goalRevision: result.goalRevision, actionId: result.actionId }) }, session);
	}
	look(attention) { if (this.ready) this.#write('observation', AGENT, { ...observation(++this.#sequence, { goalRevision: this.record.goalRevision }), attention }); }
	async whenReady(ms) { const end = Date.now() + ms; while (!this.ready && Date.now() < end) await pause(5); return this.ready; }
	/** The game refuses a goal or a message with "offline" while the bot is not ready: the player says it again. */
	async goal(text, ms) {
		if (!await this.whenReady(ms)) return false;
		Object.assign(this.record, { state: 'STARTING', goalRevision: this.record.goalRevision + 1, currentGoal: text, updatedAtEpochMs: Date.now() });
		this.#write('goal_control', AGENT, { operation: 'start', goalRevision: this.record.goalRevision, updatedAtEpochMs: this.record.updatedAtEpochMs, goal: text });
		this.saved = structuredClone(this.record);
		this.look(true);
		return true;
	}
	async say(sequence, ms) {
		if (!await this.whenReady(ms)) return false;
		this.told.set(sequence, Date.now());
		this.#write('conversation_event', AGENT, { sequence: ++this.#spoken, kind: 'player_message', sourceId: 'player-a', recipientId: AGENT, scope: 'direct', text: `Message ${sequence}.`, goalRevision: this.record.goalRevision, observedAtEpochMs: Date.now() });
		this.look(true);
		return true;
	}
}

/** One bot, one row of faults. `faults`: [{ name, byte }], each counted in bytes after the one before. */
export async function lineCase({ faults, own = faults.some(({ name }) => OWN.has(name)), waitMs = 40_000 }) {
	const directory = await mkdtemp(join(tmpdir(), 'rough-line-'));
	const row = { faults, heard: [], errors: [], back: false, actedAfter: false, stuckOrders: 0 };
	const game = new Game(), open = new Set(), settled = [];
	const report = (kind, value) => {
		if (kind === 'heard') row.heard.push(...value.sequences);
		else if (kind === 'ordered') open.add(value.callId);
		else if (kind === 'settled') { open.delete(value.callId); settled.push(value); }
		else { row.errors.push(value.code); if (process.env.ROUGH_LINE_DEBUG) console.error(value.code, value.message); }
	};
	let bot = null, stopping = false;
	const launch = async (port) => {
		if (!own) { const coordinator = await startBot({ port, directory, report }); return { stop: () => coordinator.stop(), kill() {} }; }
		const child = fork(HERE, ['--bot', String(port), directory], { stdio: ['ignore', 'inherit', 'inherit', 'ipc'] });
		let dead = false;
		// What it still had to say about its orders when it was killed says nothing any more; what it heard, it heard.
		child.on('message', ([kind, value]) => { if (!dead || kind === 'heard') report(kind, value); });
		return { kill: () => { dead = true; child.kill('SIGKILL'); open.clear(); }, stop: () => new Promise((resolve) => { child.once('exit', resolve); child.send('stop'); }) };
	};
	try {
		game.faults = faults.map((fault) => ({ ...fault, ...FAULTS[fault.name] }));
		const port = await game.listen();
		// The game starts the program again when it dies.
		game.onKill = () => { bot.kill(); void launch(port).then((next) => { bot = next; if (stopping) next.kill(); }); };
		bot = await launch(port);
		const ready = waitMs;
		await game.goal('Collect logs.', ready);
		// Talk until every fault has struck; a fault whose byte never comes shows as `fired` being short.
		let sequence = 0;
		for (const end = Date.now() + 20_000; game.faults.length > 0 && Date.now() < end;) {
			await game.say(++sequence, ready);
			await pause(250);
			// The next one once this one is heard, or lost: a crowd talking at a slow disk is not what is tried here.
			for (const wait = Date.now() + 1_500; !row.heard.includes(sequence) && game.faults.length > 0 && Date.now() < wait;) await pause(10);
		}
		await pause(50);
		if (game.record.currentGoal !== undefined && game.record.goalRevision === 0) row.errors.push('no goal');
		const struck = Date.now(), before = sequence;
		// "Back": a message said after the last fault is heard, and an order given after it ends well.
		for (const end = Date.now() + ready; Date.now() < end && !(row.back && row.actedAfter);) {
			const ended = settled.length;
			await game.say(++sequence, Math.max(0, end - Date.now()));
			for (const wait = Date.now() + 1_500; Date.now() < wait && !(row.back && row.actedAfter); await pause(10)) {
				row.back ||= row.heard.some((heard) => heard > before);
				row.actedAfter ||= settled.slice(ended).some(({ state }) => state === 'SUCCEEDED');
			}
		}
		row.backMs = Date.now() - struck;
		// Every order and result still open now must end; the time for it is long, a busy computer is slow at this.
		await pause(400);
		const orders = [...open], results = [...game.unacknowledged.keys()];
		const left = () => [orders.filter((id) => open.has(id)).length, results.filter((id) => game.unacknowledged.has(id)).length];
		for (const end = Date.now() + ready; Date.now() < end && left().some((count) => count > 0);) await pause(20);
		[row.stuckOrders, row.unacknowledged] = left();
	} catch (error) { row.errors.push(`broke: ${error.code ?? error.message}`); }
	stopping = true;
	await within(Promise.resolve(bot?.stop()), 15_000, 'stop').catch((error) => row.errors.push(error.message));
	game.close();
	await rm(directory, { recursive: true, force: true, maxRetries: 10 });
	row.fired = game.fired; row.links = game.links; row.repeatedOrder = game.repeated.length; row.ordersRun = game.ran.size;
	// How long before the line broke the lost ones were said: one on its way then cannot be saved by the bot's side.
	row.lost = [...game.told].filter(([n]) => !row.heard.includes(n)).map(([n, at]) => [n, (game.drops.find((drop) => drop >= at) ?? Infinity) - at]);
	row.twice = [...new Set(row.heard.filter((n, at) => row.heard.indexOf(n) !== at))];
	row.told = game.told.size; row.bytes = game.bytes; row.agentErrors = [...new Set(game.broken)];
	row.outcomes = [...new Set(settled.map(({ state, reasonCode }) => `${state} ${reasonCode ?? ''}`))];
	row.errors = [...new Set(row.errors)]; delete row.heard;
	return row;
}

/** `first`: a fault every case starts with, the others follow it. */
export function planCases({ cases, seed, kill = true, first = null }) {
	const names = Object.keys(FAULTS).filter((name) => kill || !OWN.has(name));
	return Array.from({ length: cases }, (_, index) => {
		const random = seededRandom(seed * 1_000_003 + index);
		const count = 1 + index % 4 * (index % 3 === 0 ? 1 : 0);
		// A handshake is about 2,000 bytes each way: half of the faults land in it or just after it.
		return { index, faults: Array.from({ length: count }, (_, at) => ({ name: first !== null && at === 0 ? first : names[(index + at * 3) % names.length], byte: Math.floor(random() * (random() < 0.5 ? 2_500 : 30_000)) })) };
	});
}

export async function runLineCases({ cases, seed, shard = 0, shards = 1, parallel = 8, waitMs, kill, first, onCase = () => {} }) {
	const mine = [{ index: -1, faults: [] }, ...planCases({ cases, seed, kill, first })].filter(({ index }) => index === -1 || index % shards === shard), rows = [];
	await Promise.all(Array.from({ length: parallel }, async () => {
		for (let next = mine.shift(); next; next = mine.shift()) { const row = { index: next.index, ...await lineCase({ faults: next.faults, waitMs }) }; rows.push(row); onCase(row); }
	}));
	return rows;
}

if (import.meta.url === pathToFileURL(process.argv[1] ?? '').href) {
	if (process.argv[2] === '--bot') {
		const coordinator = await startBot({ port: Number(process.argv[3]), directory: process.argv[4], report: (kind, value) => { if (process.connected) process.send([kind, value]); } });
		process.on('disconnect', () => process.exit(1));
		process.on('message', () => { void coordinator.stop().finally(() => process.exit(0)); });
	} else {
		const option = (name, fallback) => { const at = process.argv.indexOf(`--${name}`); return at === -1 ? fallback : process.argv[at + 1]; };
		const [shard, shards] = option('shard', '0/1').split('/').map(Number);
		await runLineCases({ cases: Number(option('cases', '50')), seed: Number(option('seed', '1')), shard, shards, parallel: Number(option('parallel', '8')), waitMs: Number(option('wait', '40000')), kill: option('kill', '1') === '1', first: option('first', null), onCase: (row) => console.log(JSON.stringify(row)) });
		process.exit(0);
	}
}
