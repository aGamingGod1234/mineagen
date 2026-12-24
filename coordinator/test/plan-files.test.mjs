import assert from 'node:assert/strict';
import test from 'node:test';
import { mkdtemp, readdir, rm, utimes, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { LiveTaskViews } from '../src/live-task-view.mjs';
import { removeOldPlans } from '../src/plan-files.mjs';

const DAY = 24 * 60 * 60 * 1000, NOW = Date.UTC(2026, 0, 100);
const plan = (n) => `${String(n).padStart(64, '0')}.json`;

async function folder(t, days) {
	const directory = await mkdtemp(path.join(tmpdir(), 'plan-files-'));
	t.after(() => rm(directory, { recursive: true, force: true }));
	for (const [n, age] of days.entries()) {
		await writeFile(path.join(directory, plan(n)), '{}');
		await utimes(path.join(directory, plan(n)), new Date(NOW - age * DAY), new Date(NOW - age * DAY));
	}
	return directory;
}

test('only plans that are both old and beyond the newest ones go', async (t) => {
	const directory = await folder(t, [90, 1, 29, 60, 40, 31]);
	await writeFile(path.join(directory, 'notes.json'), '{}');
	await utimes(path.join(directory, 'notes.json'), new Date(0), new Date(0));
	assert.equal(await removeOldPlans(directory, { now: NOW, keepNewest: 3 }), 3);
	assert.deepEqual((await readdir(directory)).sort(), [plan(1), plan(2), plan(5), 'notes.json'].sort());
});

test('many recent plans and few old ones all stay', async (t) => {
	const recent = await folder(t, [1, 2, 3, 4]);
	assert.equal(await removeOldPlans(recent, { now: NOW, keepNewest: 1 }), 0);
	const few = await folder(t, [400, 500]);
	assert.equal(await removeOldPlans(few, { now: NOW, keepNewest: 2 }), 0);
	assert.equal((await readdir(recent)).length + (await readdir(few)).length, 6);
});

test('a bot that saves its plan tidies the folder', async (t) => {
	const age = (Date.now() - NOW) / DAY, days = Array.from({ length: 512 }, () => -age);
	const directory = await folder(t, [...days, 400]);
	const views = new LiveTaskViews({ directory });
	const record = { agentId: 'a', goalRevision: 1, currentGoal: 'mine iron' };
	views.begin(record, { fresh: true });
	await views.observe(record, { ready: true, world: { worldId: 'w', dimension: 'minecraft:overworld' }, position: { x: 0, y: 64, z: 0 }, player: { x: 0, y: 64, z: 0 }, inventory: [], blocks: [] });
	await views.flush();
	const left = await readdir(directory);
	assert.equal(left.includes(plan(512)), false);
	assert.equal(left.length, 513, 'the 512 recent ones and the new one');
});
