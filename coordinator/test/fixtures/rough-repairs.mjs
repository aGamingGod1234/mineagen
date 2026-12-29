/**
 * Damages one or two saved files of a world with two bots, opens the stores, interrupts the repair at its n-th disk call
 * (a crash, or a disk that refuses for a while), opens them again, writes on, sends the wake again as the server does
 * until it is answered, and compares notes, actions, places, blocks and unread messages with what was there before. Only what was in a damaged file may be missing, and then a report must say so.
 *
 *   node test/fixtures/rough-repairs.mjs --cases 3000 --seed 1 --shard 0/3
 */
import { cp, mkdtemp, readFile, rm, unlink, writeFile } from 'node:fs/promises';
import { join } from 'node:path';
import { tmpdir } from 'node:os';
import { pathToFileURL } from 'node:url';
import { ModelNotebook } from '../../src/model-notebook.mjs';
import { ObservedMemoryStore } from '../../src/observed-memory-store.mjs';
import { PendingConversationInbox } from '../../src/pending-conversation-inbox.mjs';
import { TaskMemoryStore } from '../../src/task-memory-store.mjs';
import { diskName, disks, installDiskFaults } from './disk-faults.mjs';
import { AGENT, DAMAGES, savedFiles, seededRandom } from './rough-saves.mjs';

const WORLD = 'rough-world', DIMENSION = 'minecraft:overworld', SESSION = 'r17-server', OTHER = 'agent-b';
const WAKE = { transactionId: 'wake-4', fingerprint: 'wake-4' };
const scope = (agentId) => ({ agentId, worldId: WORLD, dimension: DIMENSION, goalRevision: 0 });
const place = (key) => ({ kind: 'place', key, label: key, summary: `kept ${key}`, position: { x: 1, y: 64, z: 2 } });
const action = (n) => ({ worldId: WORLD, actionId: `action-${n}`, actionType: 'move_to', goalRevision: 0, arguments: { x: Number(n) || 0, y: 64, z: 0, tolerance: 1 } });
const message = (sequence) => ({ sequence, kind: 'player_message', sourceId: 'player-a', recipientId: AGENT, scope: 'direct', text: `message ${sequence}`, goalRevision: 0, observedAtEpochMs: sequence });

function openStores(directory, reports) {
	const onDamaged = (damage) => reports.push(damage);
	return { notebook: new ModelNotebook({ directory, onDamaged }), tasks: new TaskMemoryStore({ directory, onDamaged }),
		seen: new ObservedMemoryStore({ directory, onDamaged }), inbox: new PendingConversationInbox({ directory, agentId: AGENT, onDamaged }) };
}

export async function healthyWorld(directory) {
	const { notebook, tasks, seen, inbox } = openStores(directory, []);
	for (let n = 0; n < 3; n++) await notebook.writeNote(AGENT, { worldId: WORLD, key: `note-${n}`, text: `kept ${n}` });
	for (let n = 0; n < 6; n++) await notebook.recordDispatch(AGENT, action(n));
	for (let n = 0; n < 3; n++) await notebook.recordReceipt(AGENT, { ...action(n), state: 'SUCCEEDED', reasonCode: 'ARRIVED' });
	for (const agentId of [AGENT, OTHER]) for (let n = 0; n < 3; n++) await tasks.remember(scope(agentId), place(`${agentId}-${n}`));
	await tasks.flush();
	await seen.load(AGENT);
	seen.ingest(AGENT, { observedAtEpochMs: 1000, worldTick: 100, position: { x: 3, y: 64, z: 5 }, world: { worldId: WORLD, dimension: DIMENSION, gameTime: 100 },
		blocks: [{ x: 5, y: 63, z: 5, blockId: 'minecraft:iron_ore' }] });
	await seen.flush(AGENT);
	// The second save goes to the file of changes.
	seen.ingest(AGENT, { observedAtEpochMs: 2000, worldTick: 101, position: { x: 3, y: 64, z: 5 }, world: { worldId: WORLD, dimension: DIMENSION, gameTime: 101 },
		blocks: [{ x: 6, y: 63, z: 5, blockId: 'minecraft:gold_ore' }] });
	await seen.flush(AGENT);
	for (let n = 1; n <= 4; n++) await inbox.append(SESSION, message(n), n === 4 ? WAKE : null);
}

/** What the bots remember, read through the stores: { notes, actions, places of each bot, blocks, messages }. */
async function remembered({ notebook, tasks, seen, inbox }) {
	const notes = await notebook.query(AGENT, { worldId: WORLD, kind: 'note', limit: 64 }), actions = await notebook.query(AGENT, { worldId: WORLD, kind: 'receipt', limit: 64 });
	const places = async (agentId) => (await tasks.query(scope(agentId), { kind: 'place', limit: 64 })).entries.map(({ key }) => key);
	const known = { notes: notes.entries.map(({ key }) => key), actions: actions.entries.map(({ actionId }) => actionId), finished: actions.entries.filter(({ state }) => state === 'SUCCEEDED').map(({ actionId }) => actionId), [AGENT]: await places(AGENT), [OTHER]: await places(OTHER) };
	await seen.load(AGENT);
	known.blocks = seen.query(AGENT, { worldId: WORLD, dimension: DIMENSION, nowTick: 100 }).blocks?.map(({ blockId }) => blockId) ?? [];
	await inbox.open(SESSION);
	const reservation = await inbox.reserve();
	known.messages = reservation?.conversation.entries.map(({ sequence }) => sequence) ?? [];
	if (reservation) inbox.rollback(reservation.token);
	return known;
}

/** What each kind of file may take with it when it is damaged. */
const OWN = { notebook: ['notes', 'actions', 'finished'], 'notebook-log': ['actions', 'finished'], 'seen-blocks': ['blocks'], 'seen-changes': ['blocks'], 'mailbox-page': ['messages'] };

export async function repairCase(healthy, before, { damaged, stop, armedAt }) {
	const directory = await mkdtemp(join(tmpdir(), 'rough-disk-')), reports = [], row = { files: damaged.map(({ file, damage }) => `${file.kind} ${damage}`), stop, armedAt, hits: 0, wrong: [] };
	const allowed = new Set();
	const disk = { mode: null, armedAt, writes: 0, hits: 0, every: true };
	disks.set(diskName(directory), disk);
	try {
		await cp(healthy, directory, { recursive: true });
		for (const { file, damage, random } of damaged) {
			const path = join(directory, file.relative), bytes = await readFile(path), next = DAMAGES[damage](bytes, random, () => {});
			if (next === null) await unlink(path); else await writeFile(path, next);
			for (const part of OWN[file.kind] ?? (file.kind === 'task-part' ? [JSON.parse(bytes).agentId] : [])) allowed.add(part);
		}
		let stores = openStores(directory, reports);
		if (stop !== null) {
			disk.mode = stop === 'crash' ? 'gone' : stop;
			// Each store is opened on its own, as the bot does: one that throws does not keep the others from trying.
			await remembered(stores).catch(() => {});
			await stores.inbox.open(SESSION).catch(() => {});
			await stores.seen.load(AGENT).catch(() => {});
			await stores.tasks.flush().catch(() => {});
			row.hits = disk.hits;
			if (stop === 'crash') {
				// A dead program tries nothing again: its stores stop while no disk call works any more.
				disk.armedAt = -1;
				await stores.notebook.close().catch(() => {});
				await stores.inbox.close().catch(() => {});
				stores = openStores(directory, reports);
			}
			disk.mode = null;
		}
		// Play on: every store writes once more, which must not write over anything still good.
		await stores.notebook.writeNote(AGENT, { worldId: WORLD, key: 'later', text: 'written after' });
		await stores.notebook.recordDispatch(AGENT, action('later'));
		await stores.tasks.remember(scope(AGENT), place('later'));
		await stores.tasks.flush();
		await stores.inbox.append(SESSION, message(5));
		await stores.inbox.checkWake(SESSION, message(4), WAKE);
		await stores.inbox.append(SESSION, message(4), WAKE);
		const after = await remembered(openStores(directory, reports));
		for (const [part, expected] of [...Object.entries(before), ['notes', ['later']], ['actions', ['action-later']], [AGENT, ['later']], ['messages', [5]]]) {
			const missing = expected.filter((value) => !after[part].includes(value));
			const own = expected === before[part] && allowed.has(part);
			// One damaged page is one message, one changed character or value in the log is one record.
			const lines = damaged.some(({ file, damage }) => file.kind === 'notebook' || (file.kind === 'notebook-log' && !['flip', 'value'].includes(damage))) ? Infinity : 1;
			if (missing.length > (!own ? 0 : part === 'messages' ? damaged.filter(({ file }) => file.kind === 'mailbox-page').length : ['actions', 'finished'].includes(part) ? lines : Infinity)) row.wrong.push(`lost ${part}: ${missing}`);
			// A deleted file and a log that ends early look like an ordinary start and an ordinary crash; one changed value can still read as a good one.
			const silent = damaged.some(({ file, damage }) => ['deleted', 'flip', 'value'].includes(damage) || (['notebook-log', 'seen-changes'].includes(file.kind) && ['empty', 'cut'].includes(damage)));
			if (own && missing.length > 0 && reports.length === 0 && !silent) row.wrong.push(`lost ${part} without a report`);
			// A log line whose checksum fits a changed number (no disk does that) can keep an action's older record beside the newer.
			const forged = damaged.some(({ file, damage }) => file.kind === 'notebook-log' && damage === 'value') && ['actions', 'finished'].includes(part);
			if (!forged && new Set(after[part]).size !== after[part].length) row.wrong.push(`twice in ${part}: ${after[part]}`);
		}
		const gone = before.messages.filter((n) => !after.messages.includes(n)).length;
		if (gone > 0 && !damaged.some(({ file, damage }) => damage === 'deleted' || (file.kind === 'mailbox-page' && ['flip', 'value'].includes(damage))) && !reports.some(({ store, file }) => store === 'pending' && file !== 'index' && !damaged.some((one) => one.file.kind === 'mailbox-index' && one.file.relative.endsWith(file)))) row.wrong.push('lost a message without a report');
	} catch (error) { row.wrong.push(`threw ${error.code ?? error.message}`); }
	finally { disks.delete(diskName(directory)); await rm(directory, { recursive: true, force: true, maxRetries: 10 }); }
	row.reports = reports.map(({ store, reason }) => `${store}: ${reason}`);
	return row;
}

/** cases: every damaged file alone, then pairs; each repaired without a stop and with one at a random disk call. */
export async function runRepairs({ cases, seed, shard = 0, shards = 1, parallel = 8, onCase = () => {} }) {
	installDiskFaults();
	const healthy = await mkdtemp(join(tmpdir(), 'rough-healthy-')), results = [];
	try {
		await healthyWorld(healthy);
		const before = await remembered(openStores(healthy, []));
		const files = await savedFiles(healthy), kinds = [...new Set(files.map(({ kind }) => kind))], damages = Object.keys(DAMAGES), stops = [null, 'crash', 'full', 'locked', 'gone'];
		const plan = [{ index: -1, damaged: [], stop: null, armedAt: 0 }];
		for (let index = 0; index < cases; index++) {
			const random = seededRandom(seed * 1_000_003 + index), pick = (list) => list[Math.floor(random() * list.length)];
			const damaged = [kinds[index % kinds.length], ...(index >= kinds.length * damages.length && random() < 0.5 ? [pick(kinds)] : [])]
				.map((kind) => ({ file: pick(files.filter((file) => file.kind === kind)), random }))
				.filter(({ file }, at, all) => all.findIndex((other) => other.file === file) === at)
				.map((entry, at) => ({ ...entry, damage: at === 0 ? damages[Math.floor(index / kinds.length) % damages.length] : pick(damages) }));
			const stop = stops[index % stops.length];
			plan.push({ index, damaged, stop, armedAt: Math.floor(random() * (random() < 0.5 ? 24 : 120)) });
		}
		const mine = plan.filter(({ index }) => index === -1 || index % shards === shard);
		await Promise.all(Array.from({ length: parallel }, async () => {
			for (let next = mine.shift(); next; next = mine.shift()) { const row = { index: next.index, ...await repairCase(healthy, before, next) }; results.push(row); onCase(row); }
		}));
		return { before, kinds, results };
	} finally { await rm(healthy, { recursive: true, force: true, maxRetries: 10 }); }
}

if (import.meta.url === pathToFileURL(process.argv[1] ?? '').href) {
	const option = (name, fallback) => { const at = process.argv.indexOf(`--${name}`); return at === -1 ? fallback : process.argv[at + 1]; };
	const [shard, shards] = option('shard', '0/1').split('/').map(Number);
	const { before, results } = await runRepairs({ cases: Number(option('cases', '300')), seed: Number(option('seed', '1')), shard, shards, parallel: Number(option('parallel', '8')) });
	const wrong = results.filter((row) => row.wrong.length > 0);
	console.log(JSON.stringify({ before, cases: results.length, interrupted: results.filter(({ hits }) => hits > 0).length, reported: results.filter(({ reports }) => reports.length > 0).length, wrong: wrong.length }));
	for (const row of wrong.slice(0, Number(option('show', '12')))) console.log(JSON.stringify(row));
	process.exit(0);
}
