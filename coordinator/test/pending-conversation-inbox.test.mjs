import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtemp, readdir, readFile, rm, writeFile, unlink } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { createHash } from 'node:crypto';
import { join } from 'node:path';
import { PendingConversationInbox } from '../src/pending-conversation-inbox.mjs';
import { AtomicAgentStore } from '../src/observed-memory-store.mjs';
import { MAX_IDENTIFIER_LENGTH } from '../src/constants.mjs';

import { entry, fixture, drain, DISK_BOUND } from './fixtures/pending-inbox-fixture.mjs';
import { bulkTempRoot } from './fixtures/bulk-temp-root.mjs';

test('pending inbox: exact retained wake survives consumption, later input and restart', async t => {
	const { inbox, create } = await fixture(t);
	const wake = { transactionId: 'w'.repeat(MAX_IDENTIFIER_LENGTH), fingerprint: JSON.stringify({ event: entry(1), control: { operation: 'start', goalRevision: 1 } }) };
	await inbox.append('one', entry(1), wake); await drain(inbox);
	await inbox.append('one', entry(2)); await drain(inbox); await inbox.close();
	const reload = create(); await reload.open('one');
	assert.equal(await reload.checkWake('one', entry(1), wake), true);
	assert.equal(await reload.append('one', entry(1), wake), false);
	assert.equal(await reload.needsDelivery(1), false);
	assert.deepEqual(await drain(reload), []);
	await assert.rejects(reload.append('one', { ...entry(1), text: 'changed' }, wake), { code: 'CONVERSATION_COLLISION' });
	await assert.rejects(reload.checkWake('one', entry(1), { ...wake, fingerprint: 'changed control' }), { code: 'TRANSACTION_COLLISION' });
	await assert.rejects(reload.append('one', entry(1), { ...wake, transactionId: 'different-wake' }), { code: 'TRANSACTION_COLLISION' });
	await assert.rejects(reload.append('one', entry(1)), { code: 'CONVERSATION_OUT_OF_ORDER' });
	assert.equal(await reload.checkWake('two', entry(1), wake), false, 'wake identity is server scoped');
	assert.equal(await reload.append('two', entry(1), wake), true);
	assert.deepEqual(await drain(reload), [entry(1)]);
	// Only the server's latest per-agent wake is replayable, regardless of backlog.
	const next = { transactionId: 'wake-two', fingerprint: 'second exact wake' };
	await reload.append('two', entry(2), next); await drain(reload);
	await assert.rejects(reload.append('two', entry(1), wake), { code: 'CONVERSATION_OUT_OF_ORDER' });
	await reload.close();
});

test('pending inbox: removal queued behind I/O cannot delete a replacement session mailbox', async t => {
	let release, entered, armed = false;
	const gate = new Promise(resolve => { release = resolve; });
	const writing = new Promise(resolve => { entered = resolve; });
	const { inbox } = await fixture(t, options => {
		const disk = new AtomicAgentStore(options);
		return { recover: (key, check) => disk.recover(key, check), readAll: () => disk.readAll(), write: async (key, value) => {
			if (armed && key === 'index' && value.staged) { armed = false; entered(); await gate; }
			return disk.write(key, value);
		} };
	});
	let current = true, admission, removal;
	try {
		await inbox.open('one'); armed = true;
		admission = inbox.append('one', entry(1)); await writing;
		removal = inbox.remove(() => current);
		current = false; inbox.fence(); release();
		await admission; await removal;
		await inbox.open('one');
		assert.deepEqual(await drain(inbox), [entry(1)], 'obsolete queued deletion has no mailbox authority');
	} finally { release(); await admission; await removal; await inbox.close(); }
});

test('pending inbox: fence during reclamation cannot invent unread backlog', async (t) => {
	let release, entered, armed = false;
	const gate = new Promise(resolve => { release = resolve; });
	const writingHead = new Promise(resolve => { entered = resolve; });
	const { inbox } = await fixture(t, options => {
		const disk = new AtomicAgentStore(options);
		return { recover: (key, check) => disk.recover(key, check), readAll: () => disk.readAll(), write: async (key, value) => {
			if (armed && key === 'index' && value.head === 1) {
				armed = false;
				entered();
				await gate;
			}
			return disk.write(key, value);
		} };
	});
	let commit;
	try {
		await inbox.append('one', entry(1));
		const first = await inbox.reserve();
		armed = true;
		commit = inbox.commit(first.token);
		await writingHead;
		// A new goal can fence accepted delivery while its durable head advances.
		inbox.fence();
		release();
		assert.equal(await commit, true);
		const empty = await inbox.reserve();
		assert.deepEqual(empty.conversation.entries, []);
		assert.equal(empty.more, false, 'consumed input must not trigger another turn');
		await inbox.commit(empty.token);
		await inbox.append('one', entry(2));
		assert.deepEqual(await drain(inbox), [entry(2)], 'new input remains deliverable');
	} finally {
		release();
		await commit;
		await inbox.close();
	}
});

test('pending inbox: later steering commit cannot consume a rejected earlier reservation', DISK_BOUND, async (t) => {
	const { inbox } = await fixture(t, null, bulkTempRoot);
	await inbox.append('one', entry(1));
	const start = await inbox.reserve();
	for (let n = 2; n <= 60; n++) await inbox.append('one', entry(n));
	const steer = await inbox.reserve();
	await assert.rejects(inbox.reserve(), { code: 'INBOX_RESERVATION_BUSY' });
	await inbox.commit(steer.token);
	inbox.rollback(start.token);
	assert.equal(await inbox.commit(start.token), false, 'late callback has no authority');
	const remaining = await drain(inbox);
	assert.deepEqual(remaining.map(e => e.sequence), [1, ...Array.from({ length: 27 }, (_, i) => i + 34)]);
	await inbox.close();
});

test('pending inbox: actual serialized prefix only; scope/removal fencing and duplicate collisions', DISK_BOUND, async (t) => {
	const { inbox } = await fixture(t, null, bulkTempRoot);
	for (let n = 1; n <= 10; n++) await inbox.append('one', entry(n));
	assert.equal(await inbox.append('one', entry(3)), false);
	await assert.rejects(inbox.append('one', { ...entry(3), text: 'changed' }), { code: 'CONVERSATION_COLLISION' });
	const reserved = await inbox.reserve(); inbox.trim(reserved.token, 2); await inbox.commit(reserved.token);
	const old = await inbox.reserve();
	inbox.fence();
	assert.equal(await inbox.commit(old.token), false);
	assert.deepEqual((await drain(inbox)).map(e => e.sequence), [3, 4, 5, 6, 7, 8, 9, 10]);
	await inbox.append('one', entry(11));
	const late = await inbox.reserve();
	await inbox.append('two', entry(1));
	assert.equal(await inbox.commit(late.token), false);
	assert.deepEqual((await drain(inbox)).map(e => e.sequence), [1]);
	await inbox.append('two', entry(2)); await inbox.remove(); await inbox.append('two', entry(1));
	assert.deepEqual((await drain(inbox)).map(e => e.sequence), [1]);
	await inbox.close();
});

test('pending inbox: append/index failure is not admitted, partial commit retries only uncommitted bodies', DISK_BOUND, async (t) => {
	let fail = () => false;
	const storeFactory = options => {
		const disk = new AtomicAgentStore(options);
		return { recover: (key, check) => disk.recover(key, check), readAll: () => disk.readAll(), write: async (key, value) => {
			if (fail(key, value)) throw Object.assign(new Error('injected disk failure'), { code: 'EIO' });
			return disk.write(key, value);
		} };
	};
	const { create } = await fixture(t, storeFactory, bulkTempRoot);
	const inbox = create({ together: false });
	await inbox.open('one');
	fail = (key, value) => key === 'index' && value.tail === 1;
	await assert.rejects(inbox.append('one', entry(1)), { code: 'CONVERSATION_STORAGE_FAILED' });
	assert.deepEqual(await drain(inbox), []);
	fail = () => false;
	await inbox.close();
	const reload = create({ together: false });
	assert.equal(await reload.append('one', entry(1)), true);
	for (let n = 2; n <= 5; n++) await reload.append('one', entry(n));
	const reserved = await reload.reserve();
	fail = (_key, value) => value.delivered === true && value.entry.sequence === 3;
	await assert.rejects(reload.commit(reserved.token), { code: 'CONVERSATION_STORAGE_FAILED' });
	fail = () => false;
	await reload.close();
	const recovered = create(); await recovered.open('one');
	assert.deepEqual((await drain(recovered)).map(e => e.sequence), [3, 4, 5]);
	await recovered.close();
});

test('pending inbox: failure after page receipt but before head update preserves delivery receipt', async (t) => {
	let fail = false;
	const { create } = await fixture(t, options => {
		const disk = new AtomicAgentStore(options);
		return { recover: (key, check) => disk.recover(key, check), readAll: () => disk.readAll(), write: (key, value) => {
			if (fail && key === 'index' && value.head > 0) return Promise.reject(Object.assign(new Error('fault'), { code: 'EIO' }));
			return disk.write(key, value);
		} };
	});
	const inbox = create({ together: false });
	await inbox.append('one', entry(1)); const reserved = await inbox.reserve();
	fail = true; await assert.rejects(inbox.commit(reserved.token), { code: 'CONVERSATION_STORAGE_FAILED' });
	fail = false;
	// Read from disk without closing the first object, so its cleanup cannot hide the fault.
	const reload = create(); await reload.open('one');
	assert.deepEqual(await drain(reload), []); await reload.close(); inbox.fence();
});


test('pending inbox: ambiguous final metadata write remains replayable without a duplicate body', async (t) => {
	let fail = true;
	const { inbox } = await fixture(t, options => {
		const disk = new AtomicAgentStore(options);
		return { recover: (key, check) => disk.recover(key, check), readAll: () => disk.readAll(), write: async (key, value) => {
			await disk.write(key, value);
			if (fail && key === 'index' && value.tail === 1) throw Object.assign(new Error('after rename'), { code: 'EIO' });
		} };
	});
	await assert.rejects(inbox.append('one', entry(1)), { code: 'CONVERSATION_STORAGE_FAILED' });
	fail = false;
	assert.equal(await inbox.append('one', entry(1)), false);
	assert.equal(await inbox.needsDelivery(1), true);
	const reserved = await inbox.reserve();
	assert.equal(await inbox.needsDelivery(1), false, 'a duplicate cannot overlap an existing reservation');
	await inbox.commit(reserved.token);
	assert.equal(await inbox.needsDelivery(1), false);
	assert.deepEqual(await drain(inbox), []);
	await inbox.close();
});


test('pending inbox: interrupted reclamation resumes after unlink without replaying delivered text', async (t) => {
	let fail = false;
	const { create } = await fixture(t, options => {
		const disk = new AtomicAgentStore(options);
		return { recover: (key, check) => disk.recover(key, check), readAll: () => disk.readAll(), write: (key, value) => {
			if (fail && key === 'index' && value.garbage?.head === 1 && value.garbage?.tail === 1) {
				return Promise.reject(Object.assign(new Error('cleanup cursor fault'), { code: 'EIO' }));
			}
			return disk.write(key, value);
		} };
	});
	const inbox = create({ together: false });
	await inbox.append('one', entry(1)); const reserved = await inbox.reserve();
	fail = true; await assert.rejects(inbox.commit(reserved.token), { code: 'CONVERSATION_STORAGE_FAILED' });
	fail = false; inbox.fence();
	const recovered = create(); await recovered.open('one');
	assert.deepEqual(await drain(recovered), []);
	await recovered.append('one', entry(2));
	assert.deepEqual((await drain(recovered)).map(e => e.sequence), [2]);
	await recovered.close();
});

// A damaged index never costs a message: the pages themselves still hold every unread one.
for (const damage of ['missing', 'null', 'missing-scope', 'missing-last', 'invalid-staged', 'invalid-garbage', 'other-generation', 'other-scope']) {
 test(`pending inbox: damaged index ${damage} is rebuilt from the pages, once, with every unread message`, async (t) => {
  const { directory, inbox, create } = await fixture(t);
  for (const n of [1, 2, 3]) await inbox.append('one', entry(n));
  const { token } = await inbox.reserve(); inbox.trim(token, 1); await inbox.commit(token); await inbox.close();
  const [folder] = await readdir(directory);
  const disk = join(directory, folder);
  const path = join(disk, `pending-${createHash('sha256').update('index').digest('hex')}.json`);
  const saved = JSON.parse(await readFile(path, 'utf8'));
  if (damage === 'missing') await unlink(path);
  else if (damage === 'null') await writeFile(path, 'null');
  else {
   if (damage === 'missing-scope') delete saved.scope;
   if (damage === 'missing-last') delete saved.last;
   if (damage === 'invalid-staged') saved.staged = { position: 0, sequence: 1 };
   if (damage === 'other-generation') saved.generation = `${saved.generation}0`;
   if (damage === 'other-scope') saved.scope = 'onf';
   if (damage === 'invalid-garbage') saved.garbage = { generation: saved.generation, head: 0, tail: 1 };
   await writeFile(path, JSON.stringify(saved));
  }
  const untouched = create(); await untouched.close();
  const recovered = create(); await recovered.open('one');
  assert.equal(await recovered.append('one', entry(3)), false, 'a pending message is not taken twice');
  assert.deepEqual(await drain(recovered), [entry(2), entry(3)]);
  assert.equal(await recovered.append('one', entry(4)), true);
  await recovered.close();
  const again = create(); await again.open('one');
  assert.deepEqual(await drain(again), [entry(4)]);
  await again.close();
 });
}
for (const damage of ['missing', 'null']) {
 test(`pending inbox: ${damage} pending receipt: the page still answers, and a consumed duplicate stays suppressed`, async (t) => {
  const { directory, inbox, create } = await fixture(t);
  await inbox.append('one', entry(1)); await inbox.close();
  const [folder] = await readdir(directory);
  const keyPath = key => join(directory, folder, `pending-${createHash('sha256').update(key).digest('hex')}.json`);
  const saved = JSON.parse(await readFile(keyPath('index'), 'utf8'));
  const receipt = keyPath(`${saved.generation}:sequence:1`);
  if (damage === 'missing') await unlink(receipt); else await writeFile(receipt, 'null');
  const recovered = create(); await recovered.open('one');
  assert.equal(await recovered.append('one', entry(1)), false);
  assert.equal(await recovered.needsDelivery(1), true);
  assert.deepEqual(await drain(recovered), [entry(1)], 'pending body remains recoverable');
  assert.equal(await recovered.append('one', entry(1)), false);
  assert.equal(await recovered.needsDelivery(1), false, 'consumed duplicate requires no receipt');
  await recovered.close();
  const consumed = create(); await consumed.open('one');
  assert.equal(await consumed.append('one', entry(1)), false);
  assert.equal(await consumed.needsDelivery(1), false);
  await consumed.close();
 });
}

test('pending inbox: an unreadable page costs its own message only, and a resend brings it back', async (t) => {
 const { directory, inbox, create } = await fixture(t);
 for (const n of [1, 2, 3]) await inbox.append('one', entry(n));
 await inbox.close();
 const [folder] = await readdir(directory);
 const keyPath = key => join(directory, folder, `pending-${createHash('sha256').update(key).digest('hex')}.json`);
 const { generation } = JSON.parse(await readFile(keyPath('index'), 'utf8'));
 await writeFile(keyPath(`${generation}:1`), '');
 const recovered = create(); await recovered.open('one');
 const { conversation, token } = await recovered.reserve();
 assert.deepEqual(conversation.entries, [entry(1), entry(3)]);
 recovered.rollback(token);
 assert.equal(await recovered.append('one', entry(2)), true);
 assert.deepEqual(await drain(recovered), [entry(1), entry(2), entry(3)]);
 await recovered.close();
});

const saved = (directory, key) => join(directory, `pending-${createHash('sha256').update(key).digest('hex')}.json`);
/** The folder of agent-a's mailbox and its index file. */
async function mailboxFiles(root) {
	const folder = join(root, (await readdir(root)).find((name) => name.startsWith('pending-'))), index = saved(folder, 'index');
	return { folder, index, read: async () => JSON.parse(await readFile(index, 'utf8')) };
}

test('pending inbox: a wake whose page is damaged is delivered when the server sends it again', async (t) => {
	const { inbox, create, directory } = await fixture(t);
	const wake = { transactionId: 'wake-one', fingerprint: 'control' };
	await inbox.append('one', entry(1), wake); await inbox.close();
	const { folder, read } = await mailboxFiles(directory);
	await writeFile(saved(folder, `${(await read()).generation}:0`), '{"entry":');
	const reload = create(); await reload.open('one');
	assert.equal(await reload.append('one', entry(1), wake), true);
	assert.equal(await reload.needsDelivery(1), true);
	assert.deepEqual(await drain(reload), [entry(1)]);
	assert.equal(await reload.append('one', entry(1), wake), false, 'once read it stays read');
	await reload.close();
});

test('pending inbox: a build that moves head and tail but keeps our sums leaves a healthy mailbox', async (t) => {
	const reports = [];
	const { inbox, create, directory } = await fixture(t);
	for (const n of [1, 2, 3]) await inbox.append('one', entry(n));
	const before = await (await mailboxFiles(directory)).read();
	const token = await inbox.reserve(); inbox.trim(token.token, 1); await inbox.commit(token.token); await inbox.close();
	const { index, read } = await mailboxFiles(directory), after = await read();
	// What the older build leaves: today's fields with the sum of an earlier save.
	await writeFile(index, JSON.stringify({ ...after, sum: before.sum }));
	const reload = create({ onDamaged: (damage) => reports.push(damage) }); await reload.open('one');
	assert.deepEqual(await drain(reload), [entry(2), entry(3)]);
	assert.deepEqual(reports, []);
	await reload.close();
});

test('pending inbox: an index whose head does not fit the pages is rebuilt, not believed', async (t) => {
	const reports = [];
	const { inbox, create, directory } = await fixture(t);
	for (const n of [1, 2, 3]) await inbox.append('one', entry(n));
	const { index, read } = await mailboxFiles(directory);
	await writeFile(index, JSON.stringify({ ...await read(), head: 2 }));
	const reload = create({ onDamaged: (damage) => reports.push(damage) }); await reload.open('one');
	assert.deepEqual(await drain(reload), [entry(1), entry(2), entry(3)]);
	assert.ok(reports.length > 0);
	await reload.close(); await inbox.close();
});

test('pending inbox: a rebuilt mailbox takes a wake the server still waits for, though a newer message is known', async (t) => {
 const { directory, inbox, create } = await fixture(t);
 for (const n of [1, 2]) await inbox.append('one', entry(n));
 await inbox.close();
 const [folder] = await readdir(directory);
 const keyPath = key => join(directory, folder, `pending-${createHash('sha256').update(key).digest('hex')}.json`);
 const { generation } = JSON.parse(await readFile(keyPath('index'), 'utf8'));
 await unlink(keyPath('index')); await writeFile(keyPath(`${generation}:0`), 'x');
 const recovered = create(); await recovered.open('one');
 await assert.rejects(recovered.append('one', entry(1)), { code: 'CONVERSATION_OUT_OF_ORDER' });
 assert.equal(await recovered.append('one', entry(1), { transactionId: 'wake-1', fingerprint: 'f' }), true);
 assert.deepEqual((await drain(recovered)).map(({ sequence }) => sequence).sort(), [1, 2]);
 await recovered.close();
});

test('pending inbox: wake inspection crosses pages without consuming or duplicating reservations', DISK_BOUND, async t => {
  const { inbox, create } = await fixture(t, null, bulkTempRoot);
  const context = sequence => ({ ...entry(sequence), scope: 'public', kind: 'agent_message' });
  for (let sequence = 1; sequence <= 65; sequence++) await inbox.append('one', context(sequence));
  assert.equal(await inbox.hasUnreadWake(), false);
  await inbox.append('one', entry(66));
  assert.equal(await inbox.hasUnreadWake(), true);
  const first = await inbox.reserve();
  assert.deepEqual(first.conversation.entries.map(e => e.sequence), Array.from({ length: 32 }, (_, i) => i + 35), 'the DM goes first, with the lines just before it');
  assert.equal(await inbox.hasUnreadWake(), false, 'reserved DM is already owned by a provider delivery');
  const second = await inbox.reserve(); await inbox.commit(second.token);
  assert.equal(second.conversation.entries[0].sequence, 1, 'inspection does not advance delivery');
  inbox.rollback(first.token);
  assert.equal(await inbox.hasUnreadWake(), true, 'rejected delivery remains a legitimate wake');
  await inbox.close();
  const reload = create(); await reload.open('one');
  assert.equal(await reload.hasUnreadWake(), true, 'restart recovers wake eligibility');
  const recovered = await reload.reserve(); await reload.commit(recovered.token);
  assert.equal(await reload.hasUnreadWake(), false);
  await reload.close();
});

test('pending inbox: a changed last message or wake in the index refuses no message and holds up no wake', async (t) => {
	const reports = [], wake = { transactionId: 'wake-4', fingerprint: 'f' };
	const { inbox, create, directory } = await fixture(t);
	for (const n of [1, 2, 3]) await inbox.append('one', entry(n));
	await inbox.append('one', entry(4), wake); await inbox.close();
	const { index, read } = await mailboxFiles(directory), healthy = await read();
	await writeFile(index, JSON.stringify({ ...healthy, last: { ...healthy.last, sequence: 6 } }));
	const raised = create(); await raised.open('one');
	for (const n of [5, 6, 7]) assert.equal(await raised.append('one', entry(n)), true);
	assert.deepEqual((await drain(raised)).map(({ sequence }) => sequence), [1, 2, 3, 4, 5, 6, 7]);
	await assert.rejects(raised.append('one', entry(5)), { code: 'CONVERSATION_OUT_OF_ORDER' }, 'an old message is refused again once the order is known');
	await raised.close();
	const other = await fixture(t);
	await other.inbox.append('one', entry(1), wake); await other.inbox.close();
	const files = await mailboxFiles(other.directory), saved = await files.read(), broken = saved.wake.digest.replace(/^./, (c) => (c === '0' ? '1' : '0'));
	await writeFile(files.index, JSON.stringify({ ...saved, wake: { ...saved.wake, digest: broken } }));
	const resent = other.create({ onDamaged: (damage) => reports.push(damage) }); await resent.open('one');
	await resent.checkWake('one', entry(1), wake);
	assert.equal(await resent.append('one', entry(1), wake), false, 'the unread message is still there, so the wake is known');
	assert.deepEqual(await drain(resent), [entry(1)]);
	await resent.append('one', entry(2));
	await resent.checkWake('one', entry(1), wake);
	assert.equal(await resent.append('one', entry(1), wake), true, 'read already, but the server waits for an answer: better twice than never');
	await resent.close();
});

test('pending inbox: a damaged wake is delivered when the server sends it again after other messages were read', async (t) => {
	const wake = { transactionId: 'wake-1', fingerprint: 'f' };
	const { inbox, create, directory } = await fixture(t);
	await inbox.append('one', entry(1), wake); await inbox.append('one', entry(2)); await inbox.close();
	const { folder, read } = await mailboxFiles(directory);
	await writeFile(saved(folder, `${(await read()).generation}:0`), '{"entry":');
	const reload = create(); await reload.open('one');
	assert.deepEqual(await drain(reload), [entry(2)]);
	assert.equal(await reload.append('one', entry(1), wake), true);
	assert.deepEqual(await drain(reload), [entry(1)]);
	assert.equal(await reload.append('one', entry(1), wake), false, 'once read it stays read');
	await reload.close();
});

for (const refused of ['page', 'receipt', 'index']) for (const restart of [false, true]) {
	test(`pending inbox: a lost wake is still delivered when the disk refuses its ${refused} once${restart ? ' and the program starts again' : ''}`, async (t) => {
		const wake = { transactionId: 'wake-1', fingerprint: 'f' };
		let refuse = false;
		const kind = (key, value) => (key === 'index' ? (value.staged ? 'staged' : 'index') : value.entry ? 'page' : 'receipt');
		const { create, directory } = await fixture(t, (options) => {
			const store = new AtomicAgentStore(options), write = store.write.bind(store);
			store.write = async (key, value) => {
				if (refuse && kind(key, value) === refused) { refuse = false; throw Object.assign(new Error('refused'), { code: 'EIO' }); }
				return write(key, value);
			};
			return store;
		});
		let inbox = create();
		await inbox.append('one', entry(1), wake); await inbox.append('one', entry(2)); await inbox.close();
		const { folder, read } = await mailboxFiles(directory);
		await writeFile(saved(folder, `${(await read()).generation}:0`), '{"entry":');
		const reports = [], onDamaged = (damage) => reports.push(damage);
		inbox = create({ onDamaged }); await inbox.open('one');
		assert.deepEqual(await drain(inbox), [entry(2)]);
		refuse = true;
		await assert.rejects(inbox.append('one', entry(1), wake), { code: 'CONVERSATION_STORAGE_FAILED' });
		if (restart) { inbox = create({ onDamaged }); await inbox.open('one'); }
		assert.equal(await inbox.append('one', entry(1), wake), true);
		assert.deepEqual(await drain(inbox), [entry(1)]);
		assert.equal(reports.length, 1, 'only the damaged page is told of');
		await inbox.close();
	});
}

for (const returned of ['cancelled', 'cut short']) test(`pending inbox: messages of a turn that is ${returned} while the next one is being read are offered again`, DISK_BOUND, async (t) => {
	let reading = null, entered;
	const storeFactory = (options) => {
		const disk = new AtomicAgentStore(options), recover = disk.recover.bind(disk);
		disk.recover = async (key, check) => { if (reading !== null) { entered(); await reading; } return recover(key, check); };
		return disk;
	};
	const { inbox } = await fixture(t, storeFactory), numbers = ({ token }) => token.entries.map(({ sequence }) => sequence);
	for (const n of [1, 2, 3]) await inbox.append('one', entry(n));
	const turn = await inbox.reserve();
	for (const n of [4, 5]) await inbox.append('one', entry(n));
	const looks = new Promise((resolve) => { entered = resolve; }), gate = Promise.withResolvers();
	reading = gate.promise;
	const next = inbox.reserve();
	await looks;
	if (returned === 'cancelled') inbox.rollback(turn.token); else inbox.trim(turn.token, 1);
	reading = null;
	gate.resolve();
	const reserved = await next;
	assert.deepEqual(numbers(reserved), [4, 5]);
	if (returned === 'cut short') await inbox.commit(turn.token);
	await inbox.commit(reserved.token);
	assert.deepEqual(numbers(await inbox.reserve()), returned === 'cancelled' ? [1, 2, 3] : [2, 3]);
});
