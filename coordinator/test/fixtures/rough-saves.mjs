/**
 * Damages one saved file of a bot at a time, restarts the coordinator on it and reports whether the bot still thinks
 * (a model turn is accepted for a new player message), can still act (a dispatch can be journaled) and can still look around
 * (the seen blocks load).
 *
 *   node test/fixtures/rough-saves.mjs --cases 2000 --seed 1 --shard 0/8
 */
import { cp, mkdir, mkdtemp, readFile, readdir, rm, unlink, writeFile } from 'node:fs/promises';
import { createHash } from 'node:crypto';
import { join } from 'node:path';
import { tmpdir } from 'node:os';
import { pathToFileURL } from 'node:url';
import { ModelNotebook } from '../../src/model-notebook.mjs';
import { AtomicAgentStore, ObservedMemoryStore } from '../../src/observed-memory-store.mjs';
import { fixture, gate, event, record, until } from './runtime-inbox-fixture.mjs';
import { factToWireObservation } from './runtime-coordinator-fixture.mjs';

export const AGENT = 'agent-a', WORLD = 'rough-world', PENDING = 4;
const hash = (value) => createHash('sha256').update(value).digest('hex');

export function seededRandom(seed) {
	let state = seed >>> 0;
	return () => {
		state = (state + 0x6d2b79f5) >>> 0;
		let t = Math.imul(state ^ (state >>> 15), 1 | state);
		t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t;
		return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
	};
}

export function observation(sequence, extra = {}) {
	const wire = factToWireObservation({
		player: { x: 3, y: 64, z: 5 }, inventory: { items: [{ itemId: 'minecraft:oak_log', count: 3 }] },
		blocks: [{ x: 4, y: 64, z: 5, blockId: 'minecraft:crafting_table' }, { x: 5, y: 63, z: 5, blockId: 'minecraft:iron_ore' }],
	}, 0, sequence, false, 1_000 + sequence);
	return { ...wire, ...extra, world: { ...wire.world, worldId: WORLD, gameTime: 100 + sequence } };
}

export const within = (promise, ms, label) => {
	let timer;
	return Promise.race([promise, new Promise((_, reject) => { timer = setTimeout(() => reject(new Error(`no ${label} in ${ms} ms`)), ms); })])
		.finally(() => clearTimeout(timer));
};

/** One healthy folder with every kind of saved file in it: four player messages wait, notes and receipts are written. */
export async function healthySaves(directory) {
	const held = gate();
	const first = await fixture({ memoryDirectory: directory, start: () => held.promise });
	await first.bridge.deliver('observation', observation(1));
	for (let n = 1; n <= PENDING; n++) await first.bridge.deliver('conversation_event', event(n));
	await until(() => first.calls.length >= 1, 'held turn');
	await first.bridge.deliver('observation', observation(2));
	await first.coordinator.stop();
	held.resolve();
	const notebook = new ModelNotebook({ directory });
	for (let n = 0; n < 131; n++) await notebook.writeNote(AGENT, { worldId: WORLD, key: `k${n % 7}`, text: `note ${n}` });
	for (let n = 0; n < 4; n++) {
		const receipt = { worldId: WORLD, actionId: `old-${n}`, actionType: 'move_to', goalRevision: 0, arguments: { x: n, y: 64, z: 0, tolerance: 1 } };
		await notebook.recordDispatch(AGENT, receipt);
		if (n < 3) await notebook.recordReceipt(AGENT, { ...receipt, state: 'SUCCEEDED', reasonCode: 'ARRIVED' });
	}
	await new AtomicAgentStore({ directory, namespace: 'plan-owed' }).write(AGENT, []);
}

/** Every saved file with the kind of store it belongs to. */
export async function savedFiles(directory) {
	const found = [];
	for (const file of (await readdir(directory, { recursive: true, withFileTypes: true })).filter((entry) => entry.isFile())) {
		const path = join(file.parentPath, file.name);
		const value = file.name.endsWith('.json') ? JSON.parse(await readFile(path, 'utf8')) : null;
		const kind = file.name.startsWith('observed-changes-') ? 'seen-changes'
			: file.name.startsWith('observed-') ? 'seen-blocks'
			: file.name.startsWith('task-world-') ? (value.version === 2 ? 'task-list' : 'task-part')
			: file.name.startsWith('task-lifecycle-') ? 'lives'
			: file.name.startsWith('notebook-actions-') ? 'notebook-log'
			: file.name.startsWith('notebook-') ? 'notebook'
			: file.name.startsWith('plan-owed-') ? 'plan-owed'
			: file.name === `pending-${hash('index')}.json` ? 'mailbox-index'
			: file.name.startsWith('pending-') ? (value.entry ? 'mailbox-page' : 'mailbox-receipt')
			: 'plan';
		found.push({ kind, relative: path.slice(directory.length + 1) });
	}
	return found.sort((a, b) => a.kind.localeCompare(b.kind) || a.relative.localeCompare(b.relative));
}

const JUNK = [null, 0, -1, 1.5, '', 'x', [], {}, true, 'x'.repeat(400), [null], { a: 1 }];
/** Changes one random value anywhere inside parsed JSON. */
function mutateValue(root, random) {
	const spots = [];
	(function walk(node) {
		for (const key of Object.keys(node)) { spots.push([node, key]); if (node[key] !== null && typeof node[key] === 'object') walk(node[key]); }
	})(root);
	if (spots.length === 0) return 'nothing';
	const [node, key] = spots[Math.floor(random() * spots.length)];
	if (random() < 0.3 && !Array.isArray(node)) { delete node[key]; return `without ${key}`; }
	const junk = JUNK[Math.floor(random() * JUNK.length)];
	node[key] = structuredClone(junk);
	return `${key}=${JSON.stringify(junk).slice(0, 12)}`;
}

/** name -> (bytes, random) => new bytes, or null to delete the file. */
export const DAMAGES = {
	deleted: () => null,
	empty: () => Buffer.alloc(0),
	zeros: (bytes) => Buffer.alloc(bytes.length),
	'json-null': () => Buffer.from('null'),
	'json-object': () => Buffer.from('{}'),
	'json-list': () => Buffer.from('[]'),
	garbage: (bytes, random) => Buffer.from(Array.from({ length: Math.min(bytes.length, 4096) }, () => Math.floor(random() * 256))),
	cut: (bytes, random) => bytes.subarray(0, Math.floor(random() * bytes.length)),
	'cut-then-zeros': (bytes, random) => { const next = Buffer.from(bytes); next.fill(0, Math.floor(random() * bytes.length)); return next; },
	flip: (bytes, random) => { const next = Buffer.from(bytes); const at = Math.floor(random() * next.length); next[at] ^= 1 << Math.floor(random() * 8); return next; },
	twice: (bytes) => Buffer.concat([bytes, bytes]),
	value: (bytes, random, note) => {
		const text = bytes.toString('utf8');
		if (!text.startsWith('{') && !text.startsWith('[')) {
			// A log line that is valid in itself: its checksum is right, its content is not.
			const lines = text.split('\n').filter(Boolean), at = Math.floor(random() * lines.length);
			const body = JSON.parse(lines[at].slice(65));
			note(mutateValue(body, random));
			lines[at] = `${hash(JSON.stringify(body))} ${JSON.stringify(body)}`;
			return Buffer.from(`${lines.join('\n')}\n`);
		}
		const root = JSON.parse(text);
		note(mutateValue(root, random));
		return Buffer.from(JSON.stringify(root));
	},
};

/** Starts the coordinator on the folder, sends one new player message and reports what still works. */
export async function restartOn(directory, { waitMs = 10_000, message = PENDING + 1 } = {}) {
	const result = { thinks: false, acts: false, looks: false, delivered: [], errors: [], reports: [] };
	let run;
	try {
		run = await within(fixture({ memoryDirectory: directory }), 30_000, 'start');
		const attempt = (async () => {
			await run.bridge.deliver('observation', observation(10 * message));
			await run.bridge.deliver('conversation_event', event(message));
		})();
		attempt.catch((error) => result.errors.push(error.code ?? error.message));
		const heard = () => run.calls.filter((call) => call.accepted).flatMap((call) => call.conversation.entries.map((entry) => entry.sequence));
		const end = Date.now() + waitMs;
		while (Date.now() < end && !heard().includes(message)) await new Promise((resolve) => setTimeout(resolve, 10));
		result.delivered = heard();
		result.thinks = result.delivered.includes(message);
	} catch (error) { result.errors.push(error.code ?? error.message); }
	if (run) {
		result.reports = run.traces.filter((row) => row.event === 'saved_file_damaged').map(({ store, reason }) => `${store}: ${reason}`);
		result.errors.push(...run.errors.map(({ code, message }) => code ?? message), ...run.bridge.sent.filter(({ type }) => type === 'agent_error').map(({ payload }) => payload.code));
		await within(run.coordinator.stop(), 30_000, 'stop').catch((error) => result.errors.push(`stop: ${error.code ?? error.message}`));
	}
	const onDamaged = ({ store, reason }) => result.reports.push(`${store}: ${reason}`);
	try {
		const receipt = { worldId: WORLD, actionId: `new-${Date.now()}`, actionType: 'move_to', goalRevision: 0, arguments: { x: 1, y: 64, z: 0, tolerance: 1 } };
		await new ModelNotebook({ directory, onDamaged }).recordDispatch(AGENT, receipt);
		result.acts = true;
	} catch (error) { result.errors.push(`act: ${error.code ?? error.message}`); }
	try { await new ObservedMemoryStore({ directory, onDamaged }).load(AGENT); result.looks = true; }
	catch (error) { result.errors.push(`look: ${error.code ?? error.message}`); }
	result.errors = [...new Set(result.errors)];
	return result;
}

export async function damageOne(healthy, file, damage, random) {
	const directory = await mkdtemp(join(tmpdir(), 'rough-case-'));
	await cp(healthy, directory, { recursive: true });
	const path = join(directory, file.relative);
	let detail = '';
	const next = DAMAGES[damage](await readFile(path), random, (text) => { detail = text; });
	if (next === null) await unlink(path); else await writeFile(path, next);
	return { directory, detail };
}

/** All cases of one shard. `cases` counts over all shards; the plain damages come first, then random ones. */
export async function runCases({ cases, seed, shard = 0, shards = 1, parallel = 16, again = false, waitMs = 10_000, onCase = () => {} }) {
	const healthy = await mkdtemp(join(tmpdir(), 'rough-healthy-'));
	const results = [];
	try {
		await healthySaves(healthy);
		const files = await savedFiles(healthy);
		const kinds = [...new Set(files.map(({ kind }) => kind))], damages = Object.keys(DAMAGES), random = ['cut', 'cut-then-zeros', 'flip', 'value', 'garbage'];
		const plan = [{ index: -1, control: true }];
		for (let index = 0; index < cases; index++) {
			const pick = seededRandom(seed * 1_000_003 + index), grid = kinds.length * damages.length;
			const kind = kinds[index % kinds.length];
			const damage = index < grid ? damages[Math.floor(index / kinds.length)] : random[Math.floor(pick() * random.length)];
			const choices = files.filter((file) => file.kind === kind);
			plan.push({ index, damage, file: choices[Math.floor(pick() * choices.length)], random: pick });
		}
		const mine = plan.filter(({ index }) => index === -1 || index % shards === shard);
		await Promise.all(Array.from({ length: parallel }, async () => {
			for (let next = mine.shift(); next; next = mine.shift()) {
				let made;
				if (next.control) { made = { directory: await mkdtemp(join(tmpdir(), 'rough-case-')), detail: '' }; await cp(healthy, made.directory, { recursive: true }); }
				else made = await damageOne(healthy, next.file, next.damage, next.random);
				try {
					const outcome = await restartOn(made.directory, { waitMs });
					if (again) outcome.again = await restartOn(made.directory, { waitMs, message: PENDING + 2 });
					const row = { index: next.index, kind: next.file?.kind ?? 'control', damage: next.damage ?? 'none', detail: made.detail, ...outcome };
					results.push(row); onCase(row);
				} finally { await rm(made.directory, { recursive: true, force: true, maxRetries: 10 }); }
			}
		}));
		return { files, results };
	} finally { await rm(healthy, { recursive: true, force: true, maxRetries: 10 }); }
}

if (import.meta.url === pathToFileURL(process.argv[1] ?? '').href) {
	const option = (name, fallback) => { const at = process.argv.indexOf(`--${name}`); return at === -1 ? fallback : process.argv[at + 1]; };
	const [shard, shards] = option('shard', '0/1').split('/').map(Number);
	const { files, results } = await runCases({ cases: Number(option('cases', '200')), seed: Number(option('seed', '1')), shard, shards, parallel: Number(option('parallel', '16')), again: process.argv.includes('--again'), waitMs: Number(option('wait', '10000')) });
	if (shard === 0) console.error(`saved files: ${JSON.stringify(Object.entries(Object.groupBy(files, ({ kind }) => kind)).map(([kind, list]) => [kind, list.length]))}`);
	for (const row of results) console.log(JSON.stringify(row));
	process.exit(0);
}
