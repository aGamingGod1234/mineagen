import assert from 'node:assert/strict';
import { mkdtemp, open, readdir, readFile, rm, truncate } from 'node:fs/promises';
import { join } from 'node:path';
import test from 'node:test';
import { bulkTempRoot } from './fixtures/bulk-temp-root.mjs';
import { diskName, disks, installDiskFaults } from './fixtures/disk-faults.mjs';
import { DISK_BOUND, drain, entry } from './fixtures/pending-inbox-fixture.mjs';

installDiskFaults();
const { PendingConversationInbox } = await import('../src/pending-conversation-inbox.mjs');
const { AtomicAgentStore } = await import('../src/observed-memory-store.mjs');
const numbers = (entries) => entries.map(({ sequence }) => sequence);
const upTo = (n, from = 1) => Array.from({ length: n - from + 1 }, (_, at) => from + at);

async function mailbox(t, onWrite = null) {
	const directory = await mkdtemp(join(bulkTempRoot, 'rough-disk-'));
	t.after(() => rm(directory, { recursive: true, force: true, maxRetries: 10 }));
	const storeFactory = (options) => {
		const disk = new AtomicAgentStore(options), write = disk.write.bind(disk);
		if (onWrite) disk.write = async (key, value) => { await onWrite(key, value); return write(key, value); };
		return disk;
	};
	return { directory, create: (together = true) => new PendingConversationInbox({ directory, agentId: 'fixture-agent', together, storeFactory }) };
}

test('the simulated power cut tracks flushes only on its own disk', async t => {
	const cut = await mailbox(t), other = await mailbox(t);
	const disk = { mode: 'cut', armedAt: Infinity, writes: 0, hits: 0, every: true, unsynced: new Set() };
	disks.set(diskName(cut.directory), disk);
	t.after(() => disks.delete(diskName(cut.directory)));
	const probe = await open(join(other.directory, 'probe'), 'w');
	await probe.close();
	const sync = t.mock.method(Object.getPrototypeOf(probe), 'sync');
	for (const { directory } of [cut, other]) {
		const path = join(directory, 'write');
		const file = await open(path, 'wx');
		try {
			await file.writeFile('message');
			assert.equal(disk.unsynced.has(path), directory === cut.directory);
			await file.sync();
			assert.equal(disk.unsynced.has(path), false);
			assert.equal(sync.mock.callCount(), directory === cut.directory ? 0 : 1);
		} finally { await file.close(); }
		await assert.rejects(file.sync(), { code: 'EBADF' });
		sync.mock.resetCalls();
	}
});

test('messages that wait for the disk are saved in one go, whatever their number', DISK_BOUND, async (t) => {
	const count = async (together) => {
		let index = 0;
		const { create } = await mailbox(t, (key) => { if (key === 'index') index++; }), inbox = create(together);
		await inbox.open('one');
		const before = index;
		await Promise.all(upTo(20).map((n) => inbox.append('one', entry(n))));
		const saving = index - before, { token } = await inbox.reserve();
		assert.deepEqual(numbers(token.entries), upTo(20));
		await inbox.commit(token);
		const clearing = index - before - saving;
		await inbox.close();
		return { saving, clearing };
	};
	assert.deepEqual(await count(true), { saving: 2, clearing: 1 });
	const alone = await count(false);
	assert.ok(alone.saving >= 40 && alone.clearing >= 40, JSON.stringify(alone));
});

test('a batch the disk could not count in is refused whole, leaves nothing behind and can be sent again', DISK_BOUND, async (t) => {
	let refuse = false;
	const { create } = await mailbox(t, (key, value) => { if (refuse && key === 'index' && value.tail === 5) throw Object.assign(new Error('refused'), { code: 'INVALID_PENDING_TEST' }); });
	const inbox = create();
	await inbox.append('one', entry(1));
	refuse = true;
	const tries = await Promise.allSettled(upTo(5, 2).map((n) => inbox.append('one', entry(n))));
	assert.deepEqual(tries.map(({ reason }) => reason?.code), Array(4).fill('CONVERSATION_STORAGE_FAILED'));
	refuse = false;
	assert.deepEqual(await Promise.all(upTo(5, 2).map((n) => inbox.append('one', entry(n)))), Array(4).fill(true));
	assert.deepEqual(numbers(await drain(inbox)), upTo(5));
	await inbox.close();
});

test('in a batch, a repeat, a changed repeat and a late one get the answer they get alone', DISK_BOUND, async (t) => {
	const { create } = await mailbox(t);
	for (const together of [true, false]) {
		const inbox = create(together), scope = `session-${together}`;
		const sent = [entry(1), entry(2), entry(2), { ...entry(2), text: 'something else' }, entry(5), entry(4), entry(6)];
		const answers = await Promise.allSettled(sent.map((message) => inbox.append(scope, message)));
		assert.deepEqual(answers.map(({ value, reason }) => value ?? reason.code), [true, true, false, 'CONVERSATION_COLLISION', true, 'CONVERSATION_OUT_OF_ORDER', true]);
		assert.deepEqual(numbers(await drain(inbox)), [1, 2, 5, 6]);
		await inbox.close();
	}
});

test('a new session tells how many messages nobody had read, a removed bot tells nothing', DISK_BOUND, async (t) => {
	const { directory } = await mailbox(t), unread = [], inbox = new PendingConversationInbox({ directory, agentId: 'fixture-agent', together: true, onUnread: (count) => unread.push(count) });
	await Promise.all(upTo(5).map((n) => inbox.append('one', entry(n))));
	const { token } = await inbox.reserve();
	inbox.trim(token, 2);
	await inbox.commit(token);
	await inbox.open('one');
	assert.deepEqual(unread, []);
	await inbox.append('two', entry(1));
	assert.deepEqual(unread, [3]);
	await inbox.remove();
	await inbox.open('three');
	assert.deepEqual(unread, [3]);
	await inbox.close();
});

test('of what a new session leaves behind, only messages to the bot that no turn was accepted with are told', DISK_BOUND, async (t) => {
	const { directory } = await mailbox(t), unread = [], inbox = new PendingConversationInbox({ directory, agentId: 'fixture-agent', together: true, onUnread: (count) => unread.push(count) });
	const said = [entry(1), entry(2), { ...entry(3), scope: 'public' }, { ...entry(4), wakes: false }, entry(5)];
	await Promise.all(said.map((message) => inbox.append('one', message)));
	const { token } = await inbox.reserve();
	inbox.trim(token, 2);
	inbox.fence();
	assert.equal(await inbox.commit(token), false, 'the link closed before the mark');
	await inbox.open('two');
	assert.deepEqual(unread, [2], 'not the two that were read, nor what was only overheard');
	await Promise.all([1, 2].map((n) => inbox.append('two', entry(n))));
	await inbox.commit(token);
	await inbox.open('three');
	assert.deepEqual(unread, [2, 2], 'a late mark of an old session says nothing about the same numbers in a new one');
	await inbox.close();
});

for (const again of [false, true]) test(`what the bot acts on when the game closes is not told as lost${again ? ', also by the next program' : ''}`, DISK_BOUND, async (t) => {
	const { directory } = await mailbox(t), unread = [], create = () => new PendingConversationInbox({ directory, agentId: 'fixture-agent', together: true, onUnread: (count) => unread.push(count) });
	let inbox = create();
	await Promise.all(upTo(3).map((n) => inbox.append('one', entry(n))));
	const { token } = await inbox.reserve();
	inbox.trim(token, 2);
	inbox.acted(token);
	inbox.acted(token);
	inbox.rollback(token);
	assert.deepEqual(numbers((await inbox.reserve()).token.entries), upTo(3), 'in the same session a failed turn gives them back');
	await inbox.append('one', entry(4), { transactionId: 'order-4', fingerprint: 'order-4' });
	if (again) { await inbox.close(); inbox = create(); }
	await inbox.open('two');
	assert.deepEqual(unread, [1], 'only the third: the game itself says the order again, or has made it the goal');
	await inbox.close();
});

test('a turn accepted just before the link or the mailbox closes is heard once', DISK_BOUND, async (t) => {
	const { create } = await mailbox(t);
	let inbox = create();
	const say = (from, to) => Promise.all(upTo(to, from).map((n) => inbox.append('one', entry(n))));
	await say(1, 4);
	const first = await inbox.reserve(), second = await inbox.reserve();
	assert.equal(second.token.positions.length, 0);
	inbox.trim(first.token, 2);
	inbox.acted(first.token);
	const heard = inbox.commit(first.token);
	inbox.fence();
	assert.equal(await heard, true);
	const { token } = await inbox.reserve();
	assert.deepEqual(numbers(token.entries), [3, 4]);
	inbox.acted(token);
	const last = inbox.commit(token), closed = inbox.close();
	assert.equal(await last, true);
	await closed;
	inbox = create();
	await say(5, 5);
	const old = (await inbox.reserve()).token, moved = inbox.open('two'), late = inbox.commit(old), next = inbox.append('two', entry(1));
	await moved;
	assert.deepEqual([await late, await next], [false, true], 'but it marks nothing in a session that began before it');
	assert.deepEqual(numbers(await drain(inbox)), [1]);
	await inbox.close();
});

test('a turn accepted after its program let go of the mailbox does not write over what the next program saved', DISK_BOUND, async (t) => {
	const { directory } = await mailbox(t), unread = [], create = () => new PendingConversationInbox({ directory, agentId: 'fixture-agent', together: true, onUnread: (count) => unread.push(count) });
	const old = create();
	await old.append('one', entry(1));
	const { token } = await old.reserve(), other = structuredClone(token);
	await old.close();
	let inbox = create();
	await Promise.all([2, 3].map((n) => inbox.append('one', entry(n))));
	old.acted(other);
	assert.equal(await old.commit(token), false);
	await inbox.close();
	inbox = create();
	await inbox.open('one');
	assert.deepEqual([numbers(await drain(inbox)), unread], [upTo(3), []]);
	await inbox.close();
});

for (const repaired of [false, true]) test(`a damaged index does not hide what a new session leaves behind${repaired ? ' after its repair' : ''}, and an order said again is no loss`, DISK_BOUND, async (t) => {
	const { directory } = await mailbox(t), unread = [], create = () => new PendingConversationInbox({ directory, agentId: 'fixture-agent', together: true, onUnread: (count) => unread.push(count) });
	const damage = async (text) => {
		const [folder] = await readdir(directory);
		for (const name of await readdir(join(directory, folder))) if ((await readFile(join(directory, folder, name), 'utf8')).includes(text)) await truncate(join(directory, folder, name));
	};
	const order = [entry(4), { transactionId: 'order-4', fingerprint: 'order-4' }];
	let inbox = create();
	await Promise.all(upTo(3).map((n) => inbox.append('one', entry(n))));
	await inbox.append('one', ...order);
	await inbox.close();
	await damage('Instruction 4:');
	inbox = create();
	assert.equal(await inbox.append('one', ...order), true);
	assert.deepEqual(unread, []);
	await inbox.close();
	await damage('"head"');
	inbox = create();
	if (repaired) await inbox.open('one');
	await inbox.open('two');
	assert.deepEqual(unread, [3], 'the three messages, not the order');
	await inbox.close();
});

for (const session of ['one', 'two']) test(`a message whose text is damaged is told once, ${session === 'one' ? 'when a turn comes to it' : 'also when the session is new'}`, DISK_BOUND, async (t) => {
	const { directory } = await mailbox(t), unread = [], create = () => new PendingConversationInbox({ directory, agentId: 'fixture-agent', together: true, onUnread: (count) => unread.push(count) });
	const first = create();
	await Promise.all(upTo(3).map((n) => first.append('one', entry(n))));
	await first.close();
	const [folder] = await readdir(directory);
	for (const name of await readdir(join(directory, folder))) {
		const file = join(directory, folder, name);
		if ((await readFile(file, 'utf8')).includes('Instruction 2:')) await truncate(file);
	}
	const inbox = create();
	await inbox.open(session);
	const read = numbers(await drain(inbox));
	assert.deepEqual([read, unread], session === 'one' ? [[1, 3], [1]] : [[], [3]]);
	await inbox.open('three');
	assert.equal(unread.length, 1);
	await inbox.close();
});

test('a disk that refuses everything after the messages were read does not refuse the mark or the next ones', DISK_BOUND, async (t) => {
	const { directory, create } = await mailbox(t), first = create();
	await Promise.all(upTo(3).map((n) => first.append('one', entry(n))));
	await first.close();
	const inbox = create();
	await inbox.open('one');
	const { token } = await inbox.reserve(), disk = { mode: 'gone', armedAt: 0, writes: 0, hits: 0, every: true };
	disks.set(directory.split(/[\\/]/).at(-1), disk);
	assert.equal(await inbox.commit(token), true);
	assert.deepEqual(await Promise.all(upTo(6, 4).map((n) => inbox.append('one', entry(n)))), Array(3).fill(true));
	assert.ok(disk.hits > 0);
	disk.mode = null;
	assert.deepEqual(numbers(await drain(inbox)), [4, 5, 6]);
	await inbox.close();
});

test('a wake and a new session keep their place between waiting messages', DISK_BOUND, async (t) => {
	const { create } = await mailbox(t), inbox = create();
	await inbox.open('one');
	const wake = { transactionId: 'wake-1', fingerprint: 'wake-1' }, early = [1, 2].map((n) => inbox.append('one', entry(n))), woken = inbox.append('one', entry(3), wake);
	const late = [4, 5].map((n) => inbox.append('one', entry(n))), read = inbox.reserve(), next = [1, 2].map((n) => inbox.append('two', entry(n)));
	assert.deepEqual(await Promise.all([...early, woken, ...late, ...next]), Array(7).fill(true));
	assert.deepEqual(numbers((await read).token.entries), upTo(5));
	assert.deepEqual(numbers(await drain(inbox)), [1, 2]);
	await inbox.close();
});
