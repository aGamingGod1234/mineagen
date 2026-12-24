import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { mkdtemp, readdir, rm, unlink } from 'node:fs/promises';
import { join } from 'node:path';
import { tmpdir } from 'node:os';
import test from 'node:test';
import { ModelNotebook } from '../src/model-notebook.mjs';
import { PendingConversationInbox } from '../src/pending-conversation-inbox.mjs';
import { diskName, disks, installDiskFaults } from './fixtures/disk-faults.mjs';
import { drain, entry } from './fixtures/pending-inbox-fixture.mjs';
import { runDiskCases } from './fixtures/rough-disk.mjs';

installDiskFaults();
async function folder(t) {
	const directory = await mkdtemp(join(tmpdir(), 'rough-disk-')), name = diskName(directory);
	t.after(async () => { disks.delete(name); await rm(directory, { recursive: true, force: true, maxRetries: 10 }); });
	return { directory, refuse: (mode, armedAt = 0, only) => disks.set(name, { mode, armedAt, only, writes: 0, hits: 0 }), work: () => disks.delete(name) };
}
const action = (n) => ({ worldId: 'world-one', actionId: `action-${n}`, actionType: 'wait', goalRevision: 0, arguments: { durationMs: 1 } });
const note = (key) => ({ worldId: 'world-one', key, text: key });
const MODES = ['full', 'half', 'gone', 'locked', 'readonly'];

for (const mode of MODES) test(`mailbox: messages that arrive while the disk refuses (${mode}) are read once and saved when it works again`, async (t) => {
	const { directory, refuse, work } = await folder(t), told = [];
	const create = () => new PendingConversationInbox({ directory, agentId: 'a', onHeld: (error) => told.push(error?.code ?? null) });
	for (let armedAt = 0; armedAt < 12; armedAt++) {
		const inbox = create(), scope = `session-${armedAt}`;
		await inbox.append(scope, entry(1));
		refuse(mode, armedAt);
		for (const n of [2, 3]) assert.equal(await inbox.append(scope, entry(n)), true);
		const first = await inbox.reserve(); inbox.trim(first.token, 2); await inbox.commit(first.token);
		await inbox.append(scope, entry(4));
		assert.deepEqual([first.conversation.entries.length, await inbox.hasUnreadWake()], [3, true]);
		work();
		await inbox.close();
		const again = create(); await again.open(scope);
		assert.deepEqual((await drain(again)).map(({ sequence }) => sequence), [3, 4], `refused after ${armedAt} writes`);
		await again.close();
	}
	assert.ok(told.length > 0 && told.length % 2 === 0 && told.every((code, at) => (code === null) === (at % 2 === 1)), 'every hold is told of once, and its end');
});

test('mailbox: held messages are saved by themselves once the disk works again', { timeout: 20_000 }, async (t) => {
	const { directory, refuse, work } = await folder(t), saved = Promise.withResolvers();
	const inbox = new PendingConversationInbox({ directory, agentId: 'a', onHeld: (error) => { if (error === null) saved.resolve(); } });
	await inbox.append('one', entry(1)); refuse('full'); await inbox.append('one', entry(2)); work();
	const alive = setInterval(() => {}, 1_000);
	await saved.promise; clearInterval(alive);
	const killed = new PendingConversationInbox({ directory, agentId: 'a' }); await killed.open('one');
	assert.deepEqual(await drain(killed), [entry(1), entry(2)], 'the first program never closed its mailbox');
	await Promise.all([killed.close(), inbox.close()]);
});

for (const mode of ['full', 'locked', 'readonly']) test(`mailbox: one rebuilt while the disk refuses (${mode}) leaves no old page behind that would be heard again`, async (t) => {
	const { directory, refuse, work } = await folder(t), create = () => new PendingConversationInbox({ directory, agentId: 'a' });
	const loseIndex = async () => { const name = `pending-${createHash('sha256').update('index').digest('hex')}.json`; await unlink(join(directory, (await readdir(directory))[0], name)); };
	const first = create();
	await first.append('one', entry(1)); await first.append('one', entry(2)); await first.close();
	await loseIndex(); refuse(mode, -1);
	const second = create(); await second.open('one'); work();
	assert.deepEqual(await drain(second), [entry(1), entry(2)]);
	await second.close();
	await loseIndex();
	const third = create(); await third.open('one');
	assert.deepEqual(await drain(third), [], 'both were read already');
	await third.close();
});

test('notebook: a result that only looks saved after a restart is not taken before the disk has it', async (t) => {
	const { directory, refuse, work } = await folder(t), receipt = { ...action(1), state: 'SUCCEEDED', reasonCode: 'WAITED' };
	const first = new ModelNotebook({ directory });
	await first.recordDispatch('bot', action(1)); await first.recordReceipt('bot', receipt); await first.close();
	refuse('readonly', -1);
	const second = new ModelNotebook({ directory });
	assert.equal((await second.findReceipt('bot', { actionId: 'action-1' })).state, 'SUCCEEDED');
	for (let n = 0; n < 2; n++) await assert.rejects(second.recordReceipt('bot', receipt), { code: 'EROFS' });
	work();
	assert.equal((await second.recordReceipt('bot', receipt)).state, 'SUCCEEDED');
	await second.close();
});

for (const mode of MODES) test(`notebook: the bot acts while the disk refuses (${mode}); a server result is not taken before it is saved`, async (t) => {
	const { directory, refuse, work } = await folder(t);
	for (let armedAt = 0; armedAt < 3; armedAt++) {
		const agentId = `bot-${armedAt}`, notebook = new ModelNotebook({ directory });
		await notebook.recordDispatch(agentId, action(1));
		refuse(mode, armedAt);
		for (const n of [2, 3, 4]) {
			const sent = Promise.withResolvers();
			await notebook.recordDispatch(agentId, action(n), { onWritten: sent.resolve });
			await sent.promise;
		}
		await notebook.writeNote(agentId, note('held'));
		const receipt = { ...action(4), state: 'SUCCEEDED', reasonCode: 'WAITED' };
		const refused = await notebook.recordReceipt(agentId, receipt).then(() => false, () => true);
		assert.equal((await notebook.findReceipt(agentId, { actionId: 'action-4' })).state, refused ? 'DISPATCHED' : 'SUCCEEDED');
		work();
		await notebook.recordReceipt(agentId, receipt);
		const after = new ModelNotebook({ directory }), entries = (await after.query(agentId, { worldId: 'world-one', limit: 64 })).entries;
		assert.deepEqual(entries.map(({ key, actionId, state }) => key ?? `${actionId} ${state}`).sort(), ['action-1 DISPATCHED', 'action-2 DISPATCHED', 'action-3 DISPATCHED', 'action-4 SUCCEEDED', 'held']);
		await after.recordDispatch(agentId, action(5));
		assert.equal((await new ModelNotebook({ directory }).findReceipt(agentId, { actionId: 'action-5' })).state, 'DISPATCHED');
	}
});

for (const mode of ['full', 'half', 'readonly']) test(`notebook: a program that starts while the disk refuses (${mode}) knows its notes, acts and saves later`, async (t) => {
	const { directory, refuse, work } = await folder(t);
	await new ModelNotebook({ directory }).recordDispatch('bot', action(1));
	refuse(mode);
	const told = [], notebook = new ModelNotebook({ directory, onHeld: (error) => told.push(error?.code ?? null) });
	await notebook.recordDispatch('bot', action(2));
	assert.equal((await notebook.query('bot', { worldId: 'world-one' })).total, 2);
	work();
	await notebook.close();
	assert.deepEqual([told.length, told.at(-1)], [2, null]);
	assert.equal((await new ModelNotebook({ directory }).query('bot', { worldId: 'world-one' })).total, 2);
});

test('stopping: one file that still fails costs neither another bot its notes nor a mailbox its other messages', async (t) => {
	const { directory, refuse } = await folder(t);
	const notebook = new ModelNotebook({ directory });
	for (const bot of ['a', 'b']) await notebook.recordDispatch(bot, action(1));
	const [first] = (await readdir(directory)).filter((name) => name.includes(createHash('sha256').update('a').digest('hex')));
	refuse('readonly', -1);
	for (const bot of ['a', 'b']) await notebook.recordDispatch(bot, action(2));
	assert.ok(first, 'the file of the first bot');
	refuse('gone', -1, new RegExp(first));
	await assert.rejects(notebook.close(), { code: 'EIO' });
	refuse(null);
	assert.equal((await new ModelNotebook({ directory }).findReceipt('b', { actionId: 'action-2' }))?.state, 'DISPATCHED');

	const mail = join(directory, 'mail'), create = () => new PendingConversationInbox({ directory: mail, agentId: 'a' });
	const files = async () => (await readdir(mail, { recursive: true })).filter((name) => name.endsWith('.json'));
	const before = create();
	await before.open('one');
	const empty = new Set(await files());
	await before.append('one', entry(1)); await before.close();
	const pages = (await files()).filter((name) => !empty.has(name)), inbox = create();
	await inbox.open('one'); refuse('readonly', -1);
	await inbox.append('one', entry(2));
	refuse('gone', -1, new RegExp(pages.map((name) => name.split(/[\\/]/).at(-1)).join('|')));
	await assert.rejects(inbox.close(), { code: 'EIO' });
	refuse(null);
	const again = create(); await again.open('one');
	assert.deepEqual(await drain(again), [entry(1), entry(2)]);
	await again.close();
});

test('a bot whose disk refuses goes on hearing and acting, and loses and repeats nothing', { timeout: 300_000 }, async () => {
	const results = await runDiskCases({ cases: 60, seed: 1, waitMs: 40_000 });
	assert.ok(results.filter(({ hits }) => hits > 0).length >= 30, 'the disk really refuses');
	const missed = (phase) => !phase?.heard || !phase.acted;
	// A disk that gives nothing back at all (gone) hides the bot's own notes: it stands still, and must come back with the disk.
	const wrong = results.filter((row) => row.repeatedCommand || missed(row.after) || missed(row.restarted)
		|| (row.mode !== 'gone' && (row.lost.length > 0 || row.twice.length > 0 || missed(row.during))));
	assert.deepEqual(wrong, []);
});
