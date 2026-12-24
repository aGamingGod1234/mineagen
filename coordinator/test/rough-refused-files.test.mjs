import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { mkdtemp, readFile, readdir, rm, writeFile } from 'node:fs/promises';
import { join } from 'node:path';
import { tmpdir } from 'node:os';
import test from 'node:test';
import { ModelNotebook } from '../src/model-notebook.mjs';
import { AtomicAgentStore } from '../src/observed-memory-store.mjs';
import { PendingConversationInbox } from '../src/pending-conversation-inbox.mjs';
import { TaskMemoryStore } from '../src/task-memory-store.mjs';
import { diskName, disks, installDiskFaults } from './fixtures/disk-faults.mjs';
import { drain, entry } from './fixtures/pending-inbox-fixture.mjs';

installDiskFaults();
const hash = (value) => createHash('sha256').update(value).digest('hex');
const scope = (agentId, dimension = 'minecraft:overworld') => ({ agentId, worldId: 'world-one', dimension, goalRevision: 0 });
const place = (key) => ({ kind: 'place', key, label: key, summary: key, position: { x: 1, y: 64, z: 2 } });
const keys = async (store, where) => (await store.query(where, { kind: 'place', limit: 64 })).entries.map(({ key }) => key).sort();
async function folder(t) {
	const directory = await mkdtemp(join(tmpdir(), 'rough-disk-'));
	t.after(async () => { disks.delete(diskName(directory)); await rm(directory, { recursive: true, force: true, maxRetries: 10 }); });
	/** The disk refuses the files that match `only`. */
	return { directory, refuse: (mode, only) => disks.set(diskName(directory), { mode, only, armedAt: 0, writes: 0, hits: 0, every: true }), work: () => disks.delete(diskName(directory)) };
}
async function partOf(directory, agentId) {
	for (const name of await readdir(directory)) {
		if (name.startsWith('task-world-') && name.endsWith('.json') && JSON.parse(await readFile(join(directory, name), 'utf8')).agentId === agentId) return name;
	}
	return null;
}

test('a world file the disk will not read keeps no bot out of another world, and is still there when its bot returns', async (t) => {
	const { directory, refuse, work } = await folder(t), first = new TaskMemoryStore({ directory }), reports = [];
	await first.remember(scope('a'), place('kept')); await first.flush();
	const name = await partOf(directory, 'a');
	refuse('gone', new RegExp(name));
	const second = new TaskMemoryStore({ directory, onDamaged: (damage) => reports.push(damage) });
	await second.remember(scope('b', 'minecraft:the_nether'), place('fortress')); await second.flush();
	assert.deepEqual(await keys(second, scope('b', 'minecraft:the_nether')), ['fortress']);
	assert.deepEqual(reports.map(({ file }) => file), [name], 'the refused file is told of');
	await assert.rejects(second.remember(scope('a'), place('later')), { code: 'EIO' }, 'its own bot does not write over what it cannot read');
	work();
	await second.remember(scope('a'), place('later')); await second.flush();
	assert.deepEqual(await keys(new TaskMemoryStore({ directory }), scope('a')), ['kept', 'later']);
});

test('a bot whose file was refused while the list of its world was rebuilt finds it again', async (t) => {
	const { directory, refuse, work } = await folder(t), first = new TaskMemoryStore({ directory });
	for (const agentId of ['a', 'b']) await first.remember(scope(agentId), place(`of-${agentId}`));
	await first.flush();
	const part = await partOf(directory, 'a');
	for (const name of await readdir(directory)) {
		if (name.startsWith('task-world-') && Array.isArray(JSON.parse(await readFile(join(directory, name), 'utf8')).owners)) await writeFile(join(directory, name), 'x');
	}
	refuse('gone', new RegExp(part));
	const second = new TaskMemoryStore({ directory });
	assert.deepEqual(await keys(second, scope('b')), ['of-b']);
	await second.flush();
	work();
	const third = new TaskMemoryStore({ directory });
	await third.remember(scope('b'), place('b-later'));
	await Promise.all([third.remember(scope('a'), place('a-later')), third.remember(scope('a'), place('a-last'))]);
	await third.flush();
	const again = new TaskMemoryStore({ directory });
	assert.deepEqual([await keys(again, scope('a')), await keys(again, scope('b'))], [['a-last', 'a-later', 'of-a'], ['b-later', 'of-b']]);
});

test('a file saved again since it was found damaged is not moved away', async (t) => {
	const { directory } = await folder(t), reports = [];
	const store = new AtomicAgentStore({ directory, namespace: 'mine', onDamaged: (damage) => reports.push(damage) });
	await store.write('a', { good: 1 });
	const [name] = await readdir(directory);
	await writeFile(join(directory, name), 'x');
	const [record] = await store.readAll();
	await store.write('a', { good: 2 });
	await store.setRecordAside(record, new Error('UNREADABLE'));
	assert.deepEqual([await store.read('a'), reports], [{ good: 2 }, []]);
});

test('a damaged file the disk will not move is told of and stops nobody', async (t) => {
	const { directory, refuse } = await folder(t), first = new TaskMemoryStore({ directory }), reports = [];
	await first.remember(scope('a'), place('kept')); await first.flush();
	const name = await partOf(directory, 'a');
	await writeFile(join(directory, name), 'x');
	refuse('locked', new RegExp(name));
	const second = new TaskMemoryStore({ directory, onDamaged: (damage) => reports.push(damage) });
	await second.remember(scope('b', 'minecraft:the_nether'), place('fortress')); await second.flush();
	assert.deepEqual(reports, [{ store: 'task-world', file: name, reason: 'UNREADABLE_TASK_MEMORY, not moved: EPERM' }]);
});

test('a lost message is told of though the disk will not move its page', async (t) => {
	const { directory, refuse } = await folder(t), reports = [], first = new PendingConversationInbox({ directory, agentId: 'a' });
	for (const n of [1, 2]) await first.append('one', entry(n));
	await first.close();
	const mailbox = join(directory, (await readdir(directory))[0]), at = (key) => join(mailbox, `pending-${hash(key)}.json`);
	const { generation } = JSON.parse(await readFile(at('index'), 'utf8')), page = at(`${generation}:0`);
	await writeFile(at('index'), 'x'); await writeFile(page, 'x');
	refuse('locked', new RegExp(hash(`${generation}:0`)));
	const second = new PendingConversationInbox({ directory, agentId: 'a', onDamaged: (damage) => reports.push(damage) });
	await second.open('one');
	assert.deepEqual(await drain(second), [entry(2)]);
	assert.ok(reports.some(({ file, reason }) => page.endsWith(file) && reason === 'INVALID_PENDING_PAGE, not moved: EPERM'), JSON.stringify(reports));
	await second.close();
});

test('a notebook the disk will not replace is copied once, however often the bot starts', async (t) => {
	const { directory, refuse } = await folder(t), first = new ModelNotebook({ directory }), reports = [];
	for (const key of ['good', 'bad']) await first.writeNote('a', { worldId: 'world-one', key, text: key });
	const name = (await readdir(directory)).find((file) => /^notebook-[0-9a-f]+\.json$/.test(file)), saved = JSON.parse(await readFile(join(directory, name), 'utf8'));
	saved.notes.find(({ key }) => key === 'bad').text = 7;
	await writeFile(join(directory, name), JSON.stringify(saved));
	refuse('locked', new RegExp(`${name}$`));
	for (let start = 0; start < 5; start++) await new ModelNotebook({ directory, onDamaged: (damage) => reports.push(damage) }).findNote('a', { worldId: 'world-one', key: 'good' }).catch(() => {});
	assert.equal((await readdir(directory)).filter((file) => file.includes('.damaged')).length, 1);
	assert.ok(reports.length > 0);
});

test('a damaged log is told of though the disk will not move it at the first try', async (t) => {
	const { directory, refuse, work } = await folder(t), first = new ModelNotebook({ directory }), reports = [];
	const action = (n) => ({ worldId: 'world-one', actionId: `action-${n}`, actionType: 'wait', goalRevision: 0, arguments: { durationMs: 1 } });
	for (const n of [1, 2, 3]) await first.recordDispatch('a', action(n));
	const name = (await readdir(directory)).find((file) => file.startsWith('notebook-actions-')), lines = (await readFile(join(directory, name), 'utf8')).split('\n');
	lines[1] = `x${lines[1].slice(1)}`;
	await writeFile(join(directory, name), lines.join('\n'));
	refuse('locked', new RegExp(`${name}$`));
	const open = () => new ModelNotebook({ directory, onDamaged: (damage) => reports.push(damage) });
	await open().findReceipt('a', { actionId: 'action-1' }).catch(() => {});
	assert.ok(reports.some(({ store }) => store === 'notebook-actions'));
	work();
	const last = open();
	for (const [n, found] of [[1, true], [2, false], [3, true]]) assert.equal(await last.findReceipt('a', { actionId: `action-${n}` }) !== null, found);
});
