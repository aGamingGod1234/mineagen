/**
 * Makes the disk of a running bot fail at the n-th write, sends it a player message and lets it act, gives the disk
 * back, does the same again, then restarts. Reports in which phase the bot still thinks, acts and settles its action,
 * and which player messages it never heard.
 *
 *   node test/fixtures/rough-disk.mjs --cases 300 --seed 1 --shard 0/3
 */
import fsPromises from 'node:fs/promises';
import { join } from 'node:path';
import { tmpdir } from 'node:os';
import { pathToFileURL } from 'node:url';
import { MODES, diskName, disks, installDiskFaults } from './disk-faults.mjs';

const { cp, mkdtemp, rm } = fsPromises;
installDiskFaults();
const { healthySaves, observation, seededRandom, within, AGENT } = await import('./rough-saves.mjs');
const { fixture, event } = await import('./runtime-inbox-fixture.mjs');
const PENDING = 4;

async function playOn(directory, { waitMs, commands }) {
	let turn = 0;
	const results = [];
	const run = await within(fixture({ memoryDirectory: directory, start: async (call, _calls, request) => {
		const id = `${++turn}-${Date.now()}`;
		try {
			call.result = await request.executeTool({ agentId: request.agentId, goalRevision: request.goalRevision, turnId: `turn-${id}`, callId: `call-${id}`,
				tool: { kind: 'action', actionType: 'wait', arguments: { durationMs: 1 } } });
		} catch (error) { call.result = { state: 'THREW', reasonCode: error.code ?? error.message }; }
		results.push(call.result);
	} }), 30_000, 'start');
	let sequence = 0;
	const send = run.bridge.send.bind(run.bridge);
	run.bridge.send = async (type, agentId, payload, options) => {
		await send(type, agentId, payload, options);
		if (type !== 'action_command') return;
		commands.push(payload.actionId);
		setTimeout(() => run.bridge.emit('action_result', { agentId, connectionEpoch: 1, waitUntil: (p) => p.catch(() => {}),
			payload: { goalRevision: payload.goalRevision, actionId: payload.actionId, actionType: payload.actionType, state: 'SUCCEEDED', reasonCode: 'WAITED', eventSequence: ++sequence } }), 5);
	};
	await within(run.bridge.deliver('goal_control', { operation: 'start', goalRevision: 1, updatedAtEpochMs: 100, goal: 'Collect logs.' }), 10_000, 'goal').catch((error) => run.errors.push({ code: `goal: ${error.code ?? error.message}` }));
	const phase = async (message, wait = waitMs) => {
		const outcome = { heard: false, acted: false, refused: null, results: [] };
		sequence = 1000 * message;
		results.length = 0;
		const deliver = (type, payload) => run.bridge.deliver(type, payload).catch((error) => { outcome.refused ??= error.code ?? error.message; });
		void deliver('observation', observation(sequence, { goalRevision: 1 })).then(() => deliver('conversation_event', event(message, true, 1)));
		const heard = () => run.calls.some((made) => made.accepted && made.conversation.entries.some((entry) => entry.sequence === message));
		const acted = () => results.some(({ state }) => state === 'SUCCEEDED');
		const end = Date.now() + wait;
		while (Date.now() < end && !(heard() && acted())) await new Promise((resolve) => setTimeout(resolve, 10));
		Object.assign(outcome, { heard: heard(), acted: acted(), results: [...new Set(results.map(({ state, reasonCode }) => `${state} ${reasonCode ?? ''}`))] });
		return outcome;
	};
	return { run, phase, heard: () => run.calls.filter((call) => call.accepted).flatMap((call) => call.conversation.entries.map((entry) => entry.sequence)) };
}

export async function diskCase(healthy, { mode, armedAt, waitMs = 4_000 }) {
	const directory = await mkdtemp(join(tmpdir(), 'rough-disk-')), name = diskName(directory), commands = [];
	const row = { mode, armedAt, during: null, after: null, restarted: null, delivered: [], errors: [], hits: 0 };
	const collect = ({ run, heard }) => { row.delivered.push(...heard()); row.errors.push(...run.errors.map(({ code, message }) => code ?? message)); };
	try {
		await cp(healthy, directory, { recursive: true });
		// armedAt -1: the disk already fails when the program starts. Otherwise it breaks during the first message.
		const disk = { mode: armedAt < 0 ? mode : null, armedAt, writes: 0, hits: 0 };
		disks.set(name, disk);
		let game = await playOn(directory, { waitMs, commands });
		Object.assign(disk, { mode, writes: 0 });
		// Nothing can come through a disk that gives nothing back, so that wait stays short.
		row.during = await game.phase(PENDING + 1, mode === 'gone' ? 4_000 : waitMs);
		row.hits = disk.hits;
		disk.mode = null;
		row.after = await game.phase(PENDING + 2);
		collect(game);
		await within(game.run.coordinator.stop(), 30_000, 'stop').catch((error) => row.errors.push(`stop: ${error.code ?? error.message}`));
		game = await playOn(directory, { waitMs, commands });
		row.restarted = await game.phase(PENDING + 3);
		collect(game);
		await within(game.run.coordinator.stop(), 30_000, 'stop').catch((error) => row.errors.push(`stop: ${error.code ?? error.message}`));
	} catch (error) { row.errors.push(`broke: ${error.code ?? error.message}`); }
	finally { disks.delete(name); await rm(directory, { recursive: true, force: true, maxRetries: 10 }); }
	row.lost = [1, 2, 3, 4, 5, 6, 7].filter((n) => !row.delivered.includes(n));
	// The messages from before the goal are heard again when it starts in the very moment they are marked read, on any disk.
	row.twice = [...new Set(row.delivered.filter((n, at) => n > PENDING && row.delivered.indexOf(n) !== at))];
	row.repeatedCommand = commands.length !== new Set(commands).size;
	row.errors = [...new Set(row.errors)];
	return row;
}

export async function runDiskCases({ cases, seed, shard = 0, shards = 1, parallel = 8, waitMs, onCase = () => {} }) {
	const healthy = await mkdtemp(join(tmpdir(), 'rough-healthy-')), modes = Object.keys(MODES), results = [];
	try {
		await healthySaves(healthy);
		const plan = [{ index: -1, mode: null, armedAt: 0 }];
		for (let index = 0; index < cases; index++) {
			const round = Math.floor(index / modes.length);
			plan.push({ index, mode: modes[index % modes.length], armedAt: round < 16 ? round - 1 : Math.floor(seededRandom(seed * 1_000_003 + index)() * 16) });
		}
		const mine = plan.filter(({ index }) => index === -1 || index % shards === shard);
		await Promise.all(Array.from({ length: parallel }, async () => {
			for (let next = mine.shift(); next; next = mine.shift()) { const row = { index: next.index, ...await diskCase(healthy, { ...next, waitMs }) }; results.push(row); onCase(row); }
		}));
		return results;
	} finally { await rm(healthy, { recursive: true, force: true, maxRetries: 10 }); }
}

if (import.meta.url === pathToFileURL(process.argv[1] ?? '').href) {
	const option = (name, fallback) => { const at = process.argv.indexOf(`--${name}`); return at === -1 ? fallback : process.argv[at + 1]; };
	const [shard, shards] = option('shard', '0/1').split('/').map(Number);
	await runDiskCases({ cases: Number(option('cases', '50')), seed: Number(option('seed', '1')), shard, shards, parallel: Number(option('parallel', '8')), waitMs: Number(option('wait', '4000')), onCase: (row) => console.log(JSON.stringify(row)) });
	process.exit(0);
}
