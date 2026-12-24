import assert from 'node:assert/strict';
import test from 'node:test';
import { mkdtemp, readdir, readFile, rm, utimes, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { LiveTaskViews } from '../src/live-task-view.mjs';
import { replaceFile } from '../src/file-turns.mjs';
import { closePlan, removeOldPlans } from '../src/plan-files.mjs';

const DAY = 24 * 60 * 60 * 1000, NOW = Date.UTC(2026, 0, 100);
const plan = (n) => `${String(n).padStart(64, '0')}.json`;

async function folder(t, days, content = () => ({ version: 1, closed: true })) {
	const directory = await mkdtemp(path.join(tmpdir(), 'plan-files-'));
	t.after(() => rm(directory, { recursive: true, force: true }));
	for (const [n, age] of days.entries()) {
		await writeFile(path.join(directory, plan(n)), JSON.stringify(content(n)));
		await utimes(path.join(directory, plan(n)), new Date(NOW - age * DAY), new Date(NOW - age * DAY));
	}
	return directory;
}
const order = (agentId, goalRevision, currentGoal) => ({ agentId, goalRevision, currentGoal });
const standing = { ready: true, observedAtEpochMs: 1000, player: { dead: false }, world: { worldId: 'w', dimension: 'minecraft:overworld' }, inventory: { items: [] }, blocks: [] };

test('only plans that are replaced, old and beyond the newest ones go', async (t) => {
	const directory = await folder(t, [90, 1, 29, 60, 40, 31]);
	await writeFile(path.join(directory, 'notes.json'), '{"closed":true}');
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

test('a plan without the mark or unreadable never goes', async (t) => {
	const directory = await folder(t, [400, 400, 400], (n) => [{ version: 1 }, { version: 1, closed: 'yes' }, null][n]);
	await writeFile(path.join(directory, plan(3)), '{"closed":true');
	await utimes(path.join(directory, plan(3)), new Date(0), new Date(0));
	assert.equal(await removeOldPlans(directory, { now: NOW, keepNewest: 0 }), 0);
	assert.equal((await readdir(directory)).length, 4);
});

test('a bot saved in the middle of its order finds its plan after two months; the order it replaced is gone', async (t) => {
	const directory = await folder(t, []);
	const steps = (label) => ({ operation: 'replace', plan: { steps: [{ id: 's', label, kind: 'milestone', status: 'active', dependsOn: [], detail: '', evidence: null, check: null }] } });
	const first = order('a', 1, 'mine iron'), open = order('a', 2, 'build a house');
	const before = new LiveTaskViews({ directory });
	for (const record of [first, open]) {
		before.begin(record, { fresh: true });
		await before.observe(record, standing);
		await before.operate(record, steps(record.currentGoal));
	}
	await before.flush();
	const twoMonthsAgo = new Date(Date.now() - 61 * DAY);
	for (const name of await readdir(directory)) await utimes(path.join(directory, name), twoMonthsAgo, twoMonthsAgo);
	assert.equal((await readdir(directory)).length, 2);
	assert.equal(await removeOldPlans(directory, { keepNewest: 0 }), 1, 'only the replaced order');
	const after = new LiveTaskViews({ directory });
	await after.observe(open, standing);
	assert.equal(after.snapshot(open).plan.steps[0].label, 'build a house');
	await after.flush();
});

test('an order given again is open again', async (t) => {
	const directory = await folder(t, []);
	const views = new LiveTaskViews({ directory });
	for (const record of [order('a', 1, 'mine iron'), order('a', 2, 'build a house'), order('a', 3, 'mine iron')]) {
		views.begin(record, { fresh: true });
		await views.observe(record, standing);
	}
	await views.flush();
	assert.equal(await removeOldPlans(directory, { now: Date.now() + 61 * DAY, keepNewest: 0 }), 1);
	assert.equal((await readdir(directory)).length, 1);
	const again = new LiveTaskViews({ directory });
	await again.observe(order('a', 3, 'mine iron'), standing);
	await again.flush();
	assert.equal((await readdir(directory)).length, 1, 'the plan left is the one of the open order');
});

test('a save made while an older plan is being closed is never lost', async (t) => {
	const directory = await folder(t, [1], () => ({ version: 1, revision: 1 }));
	const file = path.join(directory, plan(0));
	await Promise.all([closePlan(file), replaceFile(file, '{"version":1,"revision":2}', 'utf8')]);
	assert.deepEqual(JSON.parse(await readFile(file, 'utf8')), { version: 1, revision: 2 });
});

test('a bot that saves its plan tidies the folder', async (t) => {
	const age = (Date.now() - NOW) / DAY, days = Array.from({ length: 512 }, () => -age);
	const directory = await folder(t, [...days, 400]);
	const views = new LiveTaskViews({ directory });
	const record = order('a', 1, 'mine iron');
	views.begin(record, { fresh: true });
	await views.observe(record, standing);
	await views.flush();
	const left = await readdir(directory);
	assert.equal(left.includes(plan(512)), false);
	assert.equal(left.length, 513, 'the 512 recent ones and the new one');
});
