/**
 * Messages, a wake and two turns that hear them, with the power cut at every single call to the disk in turn, and what the
 * next program then finds. One test file for each way of reading it back: the two take longest and can run side by side.
 */
import assert from 'node:assert/strict';
import { cp, mkdtemp, readdir, rm, truncate } from 'node:fs/promises';
import { join, relative } from 'node:path';
import test from 'node:test';
import { bulkTempRoot } from './bulk-temp-root.mjs';
import { disks, installDiskFaults } from './disk-faults.mjs';
import { DISK_BOUND, drain, entry } from './pending-inbox-fixture.mjs';

installDiskFaults();
const { PendingConversationInbox } = await import('../../src/pending-conversation-inbox.mjs');
const numbers = (entries) => entries.map(({ sequence }) => sequence);

async function mailbox(t, from = null) {
	const directory = await mkdtemp(join(bulkTempRoot, 'rough-disk-'));
	if (from !== null) await cp(from, directory, { recursive: true });
	t.after(() => rm(directory, { recursive: true, force: true, maxRetries: 10 }));
	return { directory, create: (together = true) => new PendingConversationInbox({ directory, agentId: 'fixture-agent', together }) };
}

/** Messages, a wake and two turns that hear them: which were called saved, which a turn was shown, which it cleared away after that. */
async function play(inbox, seen) {
	const say = (n, wake) => inbox.append('one', entry(n), wake).then(() => { seen.saved.push(n); });
	const hear = async (keep) => {
		const { token } = await inbox.reserve();
		if (keep) inbox.trim(token, Math.min(keep, token.entries.length));
		const heard = numbers(token.entries);
		seen.shown.push(...heard);
		if (await inbox.commit(token)) seen.cleared.push(...heard);
	};
	await say(1);
	const rest = [2, 3, 4, 5].map((n) => say(n)), first = hear(3);
	await say(6, { transactionId: 'wake-6', fingerprint: 'wake-6' });
	await Promise.all([...rest, first, ...[7, 8, 9].map((n) => say(n))]);
	await Promise.all([hear(), say(10), say(11)]);
}

/** afterwards: the next program saves waiting messages together (the new way) or one at a time (the old way). */
export const testPowerCuts = (afterwards) => test(`the power goes at every single call to the disk: nothing called saved is lost unheard, nothing cleared comes twice (then read ${afterwards ? 'the new' : 'the old'} way)`, DISK_BOUND, async (t) => {
	let calls = Infinity, turn = 0, torn = 0;
	const cutAt = async (at) => {
		const { directory, create } = await mailbox(t), disk = { mode: 'cut', armedAt: at, writes: 0, hits: 0, every: true, unsynced: new Set() };
		disks.set(directory.split(/[\\/]/).at(-1), disk);
		const seen = { saved: [], shown: [], cleared: [] }, end = play(create(), seen).then(() => 'played');
		let last = -1, quiet = 0;
		// Cut: no call ends any more. Two looks without a new call and with none still running, and all that could still happen has happened.
		while (await Promise.race([end, new Promise((resolve) => setTimeout(resolve, 5))]) !== 'played') {
			if (disk.hits === 0) continue;
			quiet = disk.writes === last && !disk.running ? quiet + 1 : 0;
			last = disk.writes;
			if (quiet >= 2) break;
		}
		if (disk.hits === 0) calls = Math.min(calls, at);
		const { saved, shown, cleared } = structuredClone(seen);
		disk.armedAt = Infinity;
		// What the disk holds, found by the next program. The old one's calls hang on.
		const next = await mailbox(t, directory);
		// Bytes that were never forced out are gone with the power.
		for (const file of disk.unsynced) await truncate(join(next.directory, relative(directory, file))).then(() => { torn++; }, (error) => { if (error.code !== 'ENOENT') throw error; });
		const after = next.create(afterwards);
		await after.open('one');
		const found = numbers(await drain(after)), where = `cut at call ${at}: ${JSON.stringify({ saved, shown, cleared, found })}`;
		assert.deepEqual(saved.filter((n) => !shown.includes(n) && !found.includes(n)), [], `lost, ${where}`);
		assert.deepEqual(found.filter((n) => cleared.includes(n)), [], `twice, ${where}`);
		assert.deepEqual(found, [...new Set(found)].sort((a, b) => a - b), `order, ${where}`);
		// The game sends on: what comes next is taken and read.
		assert.equal(await after.append('one', entry(20)), true, where);
		assert.deepEqual(numbers(await drain(after)), [20], where);
		await after.close();
		const [folder] = await readdir(next.directory), left = await readdir(join(next.directory, folder));
		assert.equal(left.filter((name) => name.endsWith('.json')).length, 1, `everything is read, so only the index stays, ${where}: ${left}`);
	};
	// Ten at a time: each has its own folder.
	await Promise.all(Array.from({ length: 10 }, async () => { while (turn < calls) await cutAt(turn++); }));
	assert.ok(calls > 60, `only ${calls} calls were cut`);
	assert.ok(torn > 0, 'no file was left empty');
	t.diagnostic(`${calls} places cut, ${torn} files left empty`);
});
