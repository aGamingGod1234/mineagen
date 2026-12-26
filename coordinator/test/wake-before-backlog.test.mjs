import assert from 'node:assert/strict';
import { cp, mkdtemp, readdir, rm, truncate } from 'node:fs/promises';
import { join, relative } from 'node:path';
import test from 'node:test';
import { bulkTempRoot } from './fixtures/bulk-temp-root.mjs';
import { disks, installDiskFaults } from './fixtures/disk-faults.mjs';
import { DISK_BOUND, drain, entry } from './fixtures/pending-inbox-fixture.mjs';

installDiskFaults();
const { PendingConversationInbox } = await import('../src/pending-conversation-inbox.mjs');
const { AtomicAgentStore } = await import('../src/observed-memory-store.mjs');
const { ContextCarryOver, keepRecent } = await import('../src/context-carry-over.mjs');
const { fixture, event, until, flush } = await import('./fixtures/runtime-inbox-fixture.mjs');
const numbers = (entries) => entries.map(({ sequence }) => sequence);
const upTo = (n, from = 1) => Array.from({ length: n - from + 1 }, (_, at) => from + at);
const overheard = (n) => ({ ...entry(n), scope: 'public', text: `Chat ${n}` });
const overLimit = (n) => ({ ...entry(n), wakes: false });
const wakes = ({ scope, wakes: may }) => scope === 'direct' && may !== false;

async function folder(t) {
	const directory = await mkdtemp(join(bulkTempRoot, 'rough-disk-'));
	t.after(() => rm(directory, { recursive: true, force: true, maxRetries: 10 }));
	return directory;
}
/** reads: the page files looked at. Without `sync` the messages laid down first cost no disk sync each. */
function open(directory, { together = true, reads = [], sync = false } = {}) {
	return new PendingConversationInbox({ directory, agentId: 'fixture-agent', together, storeFactory: (options) => {
		const disk = new AtomicAgentStore({ ...options, sync }), recover = disk.recover.bind(disk);
		disk.recover = (key, check) => { if (/^[^:]+:\d+$/.test(key)) reads.push(key); return recover(key, check); };
		return disk;
	} });
}
const say = async (inbox, messages) => { for (const message of messages) assert.equal(await inbox.append('one', message), true); };
const turn = async (inbox) => { const { token, conversation, more } = await inbox.reserve(); await inbox.commit(token); return { read: numbers(conversation.entries), more }; };

for (const together of [true, false]) test(`a message to the bot behind a long pile of overheard chat is read in the first turn, the pile after it (${together ? 'saved together' : 'one by one'})`, DISK_BOUND, async (t) => {
	const directory = await folder(t);
	let inbox = open(directory, { together });
	await say(inbox, [...upTo(100).map(overheard), entry(101)]);
	assert.deepEqual(await turn(inbox), { read: upTo(101, 70), more: true });
	assert.equal(await inbox.hasUnreadWake(), false, 'what is left starts no turn');
	assert.deepEqual((await turn(inbox)).read, upTo(32));
	await inbox.close();
	inbox = open(directory, { together });
	await say(inbox, [overheard(102)]);
	assert.deepEqual(numbers(await drain(inbox)), [...upTo(69, 33), 102]);
	await inbox.close();
	const [name] = await readdir(directory);
	assert.equal((await readdir(join(directory, name))).length, 1, 'all is read, so only the index stays');
});

test('looking for a wake reads each page once, however many turns ask', DISK_BOUND, async (t) => {
	const directory = await folder(t), reads = [];
	let inbox = open(directory, { reads });
	await say(inbox, upTo(300).map(overheard));
	for (let n = 0; n < 20; n++) assert.equal(await inbox.hasUnreadWake(), false);
	assert.equal(reads.length, 0, 'known from when they came');
	await inbox.close();
	reads.length = 0;
	inbox = open(directory, { reads });
	await inbox.open('one');
	for (let n = 0; n < 20; n++) assert.equal(await inbox.hasUnreadWake(), false);
	assert.equal(reads.length, 300, 'after a start each one once');
	await say(inbox, [entry(301)]);
	reads.length = 0;
	for (let n = 0; n < 20; n++) assert.equal(await inbox.hasUnreadWake(), true);
	assert.equal(reads.length, 20, 'only the message itself');
	reads.length = 0;
	assert.ok((await turn(inbox)).read.includes(301));
	assert.ok(reads.length <= 34, `${reads.length} pages read for a turn of 32`);
	await inbox.close();
});

test('messages to the bot keep their order, and one over its sender\'s limit is not left in the pile', DISK_BOUND, async (t) => {
	const inbox = open(await folder(t));
	await say(inbox, [overheard(1), overLimit(2), ...upTo(60, 3).map(overheard), entry(61), overheard(62), entry(63), ...upTo(140, 64).map(overheard), entry(141)]);
	const first = (await turn(inbox)).read;
	assert.deepEqual(first, [2, ...upTo(63, 33)]);
	assert.equal(await inbox.hasUnreadWake(), true);
	assert.deepEqual((await turn(inbox)).read, upTo(141, 110));
	assert.equal(await inbox.hasUnreadWake(), false);
	assert.deepEqual(numbers(await drain(inbox)), [1, ...upTo(32, 3), ...upTo(109, 64)]);
	await inbox.close();
});

test('a turn that fails gives back the wake that went first, and a second turn meanwhile takes other lines', DISK_BOUND, async (t) => {
	const inbox = open(await folder(t));
	await say(inbox, [...upTo(80).map(overheard), entry(81)]);
	const first = await inbox.reserve();
	assert.deepEqual(numbers(first.token.entries), upTo(81, 50));
	assert.equal(await inbox.hasUnreadWake(), false, 'the running turn holds it');
	const second = await inbox.reserve();
	assert.deepEqual(numbers(second.token.entries), upTo(32));
	inbox.rollback(first.token);
	await inbox.commit(second.token);
	assert.equal(await inbox.hasUnreadWake(), true);
	const again = await inbox.reserve();
	assert.deepEqual(numbers(again.token.entries), upTo(81, 50));
	inbox.keep(again.token, [80, 81]);
	await inbox.commit(again.token);
	assert.deepEqual(numbers(await drain(inbox)), upTo(79, 33), 'lines the turn had no room for stay unread');
	await inbox.close();
});

test('new wakes cannot displace older messages to the bot, including those between wakes', DISK_BOUND, async (t) => {
	const inbox = open(await folder(t));
	await say(inbox, [...upTo(100).map(overheard), ...upTo(131, 101).map(overLimit), entry(132), overLimit(133), entry(134)]);
	assert.deepEqual(await turn(inbox), { read: upTo(132, 101), more: true });
	assert.equal(await inbox.hasUnreadWake(), true);
	await say(inbox, upTo(165, 135).map(entry));
	assert.deepEqual(await turn(inbox), { read: upTo(164, 133), more: true });
	assert.equal(await inbox.hasUnreadWake(), true);
	assert.deepEqual((await turn(inbox)).read, [...upTo(100, 70), 165]);
	assert.equal(await inbox.hasUnreadWake(), false);
	assert.deepEqual(numbers(await drain(inbox)), upTo(69));
	await inbox.close();
});

test('a full page of cached DMs lost after admission cannot block the next wake', DISK_BOUND, async (t) => {
	let disk, lost = 0;
	const inbox = new PendingConversationInbox({
		directory: await folder(t), agentId: 'fixture-agent', onUnread: (count) => { lost += count; },
		storeFactory: (options) => (disk = new AtomicAgentStore({ ...options, sync: false })),
	});
	await say(inbox, [...upTo(100).map(overheard), ...upTo(132, 101).map(overLimit), entry(133)]);
	for (const file of await disk.readAll()) {
		if (file.value?.entry?.wakes === false) await disk.setRecordAside(file, new Error('lost page'));
	}
	assert.deepEqual(await turn(inbox), { read: [...upTo(100, 70), 133], more: true });
	assert.equal(await inbox.hasUnreadWake(), false);
	assert.deepEqual(numbers(await drain(inbox)), upTo(69));
	assert.equal(lost, 32, 'each missing message counted once');
	await inbox.close();
});

test('read pages between unread ones hold up no later line', DISK_BOUND, async (t) => {
	const inbox = open(await folder(t));
	await say(inbox, upTo(40).map(overheard));
	for (let n = 41; n <= 46; n++) { await say(inbox, [entry(n)]); assert.ok((await turn(inbox)).read.includes(n)); }
	await say(inbox, [...upTo(200, 47).map(overheard), entry(201)]);
	assert.deepEqual((await turn(inbox)).read, upTo(201, 170));
	assert.deepEqual(numbers(await drain(inbox)), upTo(169, 47));
	await inbox.close();
});

/** A small generator, so a failure names its seed and comes back. */
function dice(seed) { let state = seed; return (n) => { state = (Math.imul(state, 1103515245) + 12345) >>> 0; return (state >>> 8) % n; }; }
for (const together of [true, false]) test(`random chat, turns, refusals and restarts: with up to 32 unread a turn gets all of them, wakes wait only for older DMs, nothing is lost or read twice (${together ? 'saved together' : 'one by one'})`, DISK_BOUND, async (t) => {
	let short = 0, long = 0, behind = 0;
	for (let seed = 1; seed <= 8; seed++) {
		const directory = await folder(t), roll = dice(seed * 7919), said = [], read = [], held = new Map();
		const crowd = seed % 2 === 0 ? 45 : 6;
		let inbox = open(directory, { together });
		await inbox.open('one');
		const free = () => said.filter(({ sequence }) => !read.includes(sequence) && ![...held.values()].flat().includes(sequence));
		const settle = async (token, accept) => {
			if (accept) { assert.equal(await inbox.commit(token), true); read.push(...held.get(token)); } else inbox.rollback(token);
			held.delete(token);
		};
		for (let step = 0; step < 40; step++) {
			const where = `seed ${seed}, step ${step}`, what = roll(10);
			if (what < 4) {
				const messages = upTo(said.length + 1 + roll(crowd), said.length + 1).map((n) => [overheard, overheard, overheard, overheard, overheard, overLimit, entry][roll(7) - (crowd > 6 && roll(4) ? 6 : 0)] ?? overheard).map((make, at) => make(said.length + 1 + at));
				await Promise.all(messages.map((message) => inbox.append('one', message)));
				said.push(...messages);
			} else if (what < 8 && held.size < 2) {
				const waiting = free(), unread = said.filter(({ sequence }) => !read.includes(sequence)), first = unread[0]?.sequence;
				const hole = read.some((sequence) => sequence > first), wake = waiting.find(wakes);
				const { token, conversation } = await inbox.reserve(), got = conversation.entries;
				if (unread.length <= 32 && !hole) { assert.deepEqual(got, waiting, where); short++; } else long++;
				assert.ok(got.length <= 32 && got.every((message) => waiting.some(({ sequence }) => sequence === message.sequence)), where);
				assert.deepEqual(numbers(got), numbers(got).toSorted((a, b) => a - b), where);
				if (wake !== undefined) {
					const direct = (message) => message.scope === 'direct';
					const heard = got.filter(direct);
					assert.deepEqual(heard, waiting.filter(direct).slice(0, heard.length), where);
					assert.ok(heard.some(wakes) || heard.length === 32, `${where}: ${wake.sequence} not in ${numbers(got)}`);
					if (waiting.indexOf(wake) >= 32) behind++;
				}
				if (roll(4) === 0) inbox.trim(token, roll(got.length + 1));
				held.set(token, numbers(token.entries));
				assert.equal(await inbox.hasUnreadWake(), free().some(wakes), where);
			} else if (what === 8 && held.size > 0) await settle([...held.keys()][roll(held.size)], roll(3) > 0);
			else if (what === 9) {
				held.clear();
				if (roll(2)) inbox.fence(); else { await inbox.close(); inbox = open(directory, { together }); await inbox.open('one'); }
			}
		}
		for (const token of [...held.keys()]) await settle(token, true);
		read.push(...numbers(await drain(inbox)));
		assert.deepEqual(read.toSorted((a, b) => a - b), numbers(said), `seed ${seed}`);
		await inbox.close();
	}
	t.diagnostic(`${short} short and ${long} long mailboxes, ${behind} wakes behind 32 lines or more`);
	assert.ok(short > 20 && long > 15 && behind > 3, `${short} ${long} ${behind}`);
});

for (const together of [true, false]) for (const at of ['the wake that goes first', 'the last lines before read pages']) test(`the power goes at every call to the disk while a turn takes ${at}: it opens, nothing saved is lost, nothing cleared comes twice (${together ? 'saved together' : 'one by one'})`, DISK_BOUND, async (t) => {
	const base = await folder(t), pile = open(base, { together }), first = at === 'the wake that goes first';
	const hear = async (inbox, wanted, seen = null) => {
		const { token } = await inbox.reserve();
		inbox.keep(token, wanted);
		const heard = numbers(token.entries);
		assert.deepEqual(heard, wanted);
		seen?.shown.push(...heard);
		if (await inbox.commit(token)) seen?.cleared.push(...heard);
	};
	await say(pile, upTo(36).map(overheard));
	if (!first) { await say(pile, [entry(37)]); await hear(pile, upTo(37, 33)); await hear(pile, upTo(29)); }
	await pile.close();
	const saved = first ? upTo(36) : upTo(32, 30), added = first ? 37 : 38;
	let calls = Infinity, next = 0;
	const cutAt = async (at) => {
		const directory = await folder(t);
		await cp(base, directory, { recursive: true });
		const disk = { mode: 'cut', armedAt: at, writes: 0, hits: 0, every: true, unsynced: new Set() }, seen = { saved: [...saved], shown: [], cleared: [] };
		disks.set(directory.split(/[\\/]/).at(-1), disk);
		const inbox = open(directory, { together, sync: true });
		const end = (async () => {
			await inbox.append('one', entry(added)); seen.saved.push(added);
			await hear(inbox, first ? upTo(37, 34) : [...upTo(32, 30), 38], seen);
			return 'played';
		})();
		let last = -1, quiet = 0;
		while (await Promise.race([end, new Promise((resolve) => setTimeout(resolve, 5))]) !== 'played') {
			if (disk.hits === 0) continue;
			quiet = disk.writes === last && !disk.running ? quiet + 1 : 0;
			last = disk.writes;
			if (quiet >= 2) break;
		}
		if (disk.hits === 0) calls = Math.min(calls, at);
		const { saved: called, shown, cleared } = structuredClone(seen);
		// The next program finds the folder elsewhere: the first one's calls hang for good and still hold its files.
		disk.armedAt = Infinity;
		const after = `${directory}-after`;
		t.after(() => rm(after, { recursive: true, force: true, maxRetries: 10 }));
		await cp(directory, after, { recursive: true });
		// Bytes that were never forced out are gone with the power.
		for (const file of disk.unsynced) await truncate(join(after, relative(directory, file))).catch((error) => { if (error.code !== 'ENOENT') throw error; });
		const reopened = open(after, { together: first || !together });
		await reopened.open('one');
		const found = numbers(await drain(reopened)), where = `cut at call ${at}: ${JSON.stringify({ shown, cleared, found })}`;
		assert.deepEqual(called.filter((n) => !shown.includes(n) && !found.includes(n)), [], `lost, ${where}`);
		assert.deepEqual(found.filter((n) => cleared.includes(n)), [], `twice, ${where}`);
		assert.equal(new Set(found).size, found.length, where);
		assert.equal(await reopened.append('one', entry(50)), true, where);
		assert.deepEqual(numbers(await drain(reopened)), [50], where);
		await reopened.close();
		await rm(after, { recursive: true, force: true, maxRetries: 10 });
	};
	await Promise.all(Array.from({ length: 10 }, async () => { while (next < calls) await cutAt(next++); }));
	assert.ok(calls > 40, `only ${calls} calls were cut`);
	t.diagnostic(`${calls} places cut`);
});

for (const count of [31, 32, 100]) test(`a DM after ${count} long public lines fits the first turn even when chat must be trimmed`, { timeout: 120_000 }, async (t) => {
	const memoryDirectory = await folder(t);
	const inbox = new PendingConversationInbox({ directory: memoryDirectory, agentId: 'agent-a', storeFactory: (options) => new AtomicAgentStore({ ...options, sync: false }) });
	const chat = (n) => ({ ...event(n, false), scope: 'public', text: `${n}: ${'x'.repeat(490)}` });
	for (const n of upTo(count)) await inbox.append('r17-server', chat(n));
	await inbox.close();
	const f = await fixture({ memoryDirectory });
	try {
		await flush();
		assert.equal(f.calls.length, 0, 'overheard chat starts no turn');
		await f.bridge.deliver('conversation_event', event(count + 1, false));
		await until(() => f.calls.length > 0, 'a turn');
		const [{ conversation }] = f.calls, heard = numbers(conversation.entries);
		assert.deepEqual(heard, upTo(count + 1, count + 2 - heard.length), 'the message and the lines nearest to it');
		assert.ok(heard.length > 1 && heard.length < 32 && conversation.omittedEntries === 32 - heard.length, `${heard}, ${conversation.omittedEntries} left out`);
		await until(() => f.traces.filter((trace) => trace.event === 'native_turn_completed').length >= f.calls.length, 'turns done');
		const all = numbers(f.calls.flatMap((call) => call.conversation.entries));
		assert.equal(new Set(all).size, all.length, 'nothing twice');
		assert.deepEqual(f.errors, []);
	} finally { await f.coordinator.stop(); }
});

test('older lines that come after newer ones do not pass for the recent talk of a fresh context', () => {
	const line = (n, at = n) => ({ ...overheard(n), sourceName: 'P', observedAtEpochMs: at }), kept = (messages) => { const recent = []; for (const message of messages) keepRecent(recent, message, 6); return numbers(recent); };
	assert.deepEqual(kept(upTo(20).map((n) => line(n))), upTo(20, 15), 'in order as before');
	assert.deepEqual(kept([...upTo(101, 98).map((n) => line(n)), ...upTo(32).map((n) => line(n))]), [31, 32, 98, 99, 100, 101]);
	assert.deepEqual(kept([line(100, 100), line(1, 200), line(2, 201)]), [100, 1, 2], 'a new session counts from one again');
	const carry = new ContextCarryOver(), wake = (messages) => carry.noteEvent(`x\n${JSON.stringify({ conversation: { entries: messages } })}`);
	wake(upTo(101, 100).map((n) => line(n)));
	wake(upTo(8).map((n) => line(n)));
	assert.deepEqual(carry.text('New').match(/Chat \d+/g), [5, 6, 7, 8, 100, 101].map((n) => `Chat ${n}`));
});
