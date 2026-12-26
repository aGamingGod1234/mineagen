// A removed bot leaves nothing of what it saw in the coordinator's memory, and its plan stays on disk.
import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtemp, readdir, readFile, rm, writeFile } from 'node:fs/promises';
import { join } from 'node:path';
import { tmpdir } from 'node:os';
import { setFlagsFromString } from 'node:v8';
import { runInNewContext } from 'node:vm';
import { fileTurn } from '../src/file-turns.mjs';
import { LiveTaskViews } from '../src/live-task-view.mjs';
import { DeathRecorder } from '../src/death-record.mjs';
import { fixture, record, until, flush } from './fixtures/runtime-inbox-fixture.mjs';
import { observation, within } from './fixtures/rough-saves.mjs';

setFlagsFromString('--expose-gc');
const collect = runInNewContext('gc');

async function folder(t) {
	const directory = await mkdtemp(join(tmpdir(), 'removed-bot-'));
	t.after(() => rm(directory, { recursive: true, force: true }));
	return directory;
}

/** Watches every look handed to a task view without keeping it alive, by its inventory: the view wraps the look itself anew. */
function watchLooks(t) {
	const looks = [], observe = LiveTaskViews.prototype.observe;
	LiveTaskViews.prototype.observe = function (agent, seen, ...rest) { looks.push(new WeakRef(seen.inventory)); return observe.call(this, agent, seen, ...rest); };
	t.after(() => { LiveTaskViews.prototype.observe = observe; });
	return { looks, async held() {
		for (let i = 0; i < 5; i++) { await new Promise((resolve) => setTimeout(resolve, 5)); collect(); }
		return looks.filter((look) => look.deref() !== undefined).length;
	} };
}

/** Counts the bots a death trail is kept for, through the recorder's own calls. */
function watchTrails(t) {
	const kept = new Set(), { observe, forget } = DeathRecorder.prototype;
	DeathRecorder.prototype.observe = function (agentId, ...rest) { kept.add(agentId); return observe.call(this, agentId, ...rest); };
	DeathRecorder.prototype.forget = function (agentId) { kept.delete(agentId); return forget.call(this, agentId); };
	t.after(() => Object.assign(DeathRecorder.prototype, { observe, forget }));
	return kept;
}

test('no look of a removed bot stays in memory', async (t) => {
	const watch = watchLooks(t), trails = watchTrails(t), f = await fixture({ memoryDirectory: await folder(t) });
	t.after(() => f.coordinator.stop());
	for (let n = 1; n <= 20; n++) await f.bridge.deliver('observation', observation(n));
	assert.equal(watch.looks.length, 20);
	assert.ok(await watch.held() > 0, 'a playing bot keeps its last looks');
	await f.bridge.deliver('agent_removed', { goalRevision: 0 });
	assert.equal(await watch.held(), 0);
	assert.deepEqual([...trails], []);
	assert.deepEqual(f.errors, []);
});

for (const during of [false, true]) test(`no look of a bot stays when the link drops ${during ? 'during' : 'before'} its removal`, async (t) => {
	const watch = watchLooks(t), trails = watchTrails(t), f = await fixture({ memoryDirectory: await folder(t) });
	t.after(() => f.coordinator.stop());
	for (let n = 1; n <= 20; n++) await f.bridge.deliver('observation', observation(n));
	const removal = during ? f.bridge.deliver('agent_removed', { goalRevision: 0 }) : null;
	f.bridge.emit('disconnected', { connectionEpoch: 1 });
	await removal; await flush();
	f.bridge.emit('ready', { serverInstanceId: 'r17-server', connectionEpoch: 2, registry: [] });
	await until(() => f.bridge.sent.some((m) => m.type === 'coordinator_status' && m.connectionEpoch === 2 && m.payload.reconciled), 'second reconciliation');
	assert.equal(f.registry.get('agent-a'), null);
	assert.equal(await watch.held(), 0);
	assert.deepEqual([...trails], []);
});

test('a bot still there after a dropped link keeps its looks', async (t) => {
	const watch = watchLooks(t), f = await fixture({ memoryDirectory: await folder(t) });
	t.after(() => f.coordinator.stop());
	for (let n = 1; n <= 3; n++) await f.bridge.deliver('observation', observation(n));
	const before = await watch.held();
	assert.ok(before > 0);
	f.bridge.emit('disconnected', { connectionEpoch: 1 }); await flush();
	f.bridge.emit('ready', { serverInstanceId: 'r17-server', connectionEpoch: 2, registry: [record()] });
	await until(() => f.bridge.sent.some((m) => m.type === 'agent_ready' && m.connectionEpoch === 2), 'bot ready again');
	assert.ok(await watch.held() > 0);
});

const bot = { agentId: 'agent-a', currentGoal: 'Defeat the dragon', goalRevision: 1, provider: 'codex', model: 'gpt-6-astra', reasoningEffort: 'high' };
const evidence = { itemIds: ['minecraft:diamond'], count: 1, dimension: null, x: null, y: null, z: null, blockId: null };
const plan = (label) => ({ steps: [{ id: 'one', label, kind: 'inventory', status: 'active', dependsOn: [], detail: '', evidence }] });
const look = (at) => ({ ready: true, observedAtEpochMs: at, player: { dead: false }, world: { worldId: 'world-a', dimension: 'minecraft:overworld' }, inventory: { items: [] }, blocks: [] });

test('what still arrives for a removed bot is not kept and does not touch its saved plan', async (t) => {
	const directory = await folder(t), here = new Set([bot.agentId]);
	const views = new LiveTaskViews({ directory, known: (id) => here.has(id) });
	await views.observe(bot, look(1_000));
	await views.operate(bot, { operation: 'replace', plan: plan('Carry a diamond') });
	await views.flush();
	const saved = async () => Promise.all((await readdir(directory)).map((name) => readFile(join(directory, name), 'utf8')));
	const before = await saved();
	here.delete(bot.agentId); views.forgetAgent(bot.agentId);

	const late = [];
	await (async () => {
		const seen = look(2_000); late.push(new WeakRef(seen.inventory));
		await views.observe(bot, seen);
	})();
	await views.observe(bot, { ready: false, player: { dead: true } });
	await views.receipt(bot, { advancementId: 'minecraft:story/mine_diamond' });
	await views.actionReceipt(bot, { goalRevision: 1, worldId: 'world-a', actionType: 'break_block', state: 'SUCCEEDED', reasonCode: 'BLOCK_BROKEN' });
	await assert.rejects(views.operate(bot, { operation: 'replace', plan: plan('Too late') }), { code: 'STALE_NATIVE_TOOL' });
	views.event(bot, 'decision', 'late words'); views.progressWake(bot); views.doingLine(bot);
	views.suggest(bot.agentId, bot.currentGoal, plan('Late advice'));
	assert.equal(views.hasSuggestion(bot.agentId, bot.currentGoal), false);
	assert.deepEqual(views.snapshot(bot).events, [], 'nothing late was kept');
	for (let i = 0; i < 5; i++) { await new Promise((resolve) => setTimeout(resolve, 5)); collect(); }
	assert.equal(late[0].deref(), undefined);
	await views.flush();
	assert.deepEqual(await saved(), before);
});

test('advice waiting for a removed bot goes with it, and only its own', () => {
	const views = new LiveTaskViews();
	views.suggest('agent-a', 'Goal', plan('A')); views.suggest('agent-b', 'Goal', plan('B'));
	views.forgetAgent('agent-a');
	assert.equal(views.hasSuggestion('agent-a', 'Goal'), false);
	assert.equal(views.hasSuggestion('agent-b', 'Goal'), true);
});

test('a bot back under the same id finds its plan, also when its last save was still being written', async (t) => {
	const directory = await folder(t), views = new LiveTaskViews({ directory });
	await views.observe(bot, look(1_000));
	// Not awaited to disk: the bot is removed and back while its saves are still on the way.
	for (let n = 0; n < 20; n++) await views.operate(bot, { operation: 'replace', plan: plan(`Plan ${n}`) });
	views.forgetAgent(bot.agentId);
	await views.observe(bot, look(2_000));
	assert.equal(views.snapshot(bot).plan.steps[0].label, 'Plan 19');
	await views.flush();
});

test('one bot sees lava and can return while a removed bot is still saving its plan', async (t) => {
	const directory = await folder(t), views = new LiveTaskViews({ directory });
	const other = { ...bot, agentId: 'agent-b' };
	await views.observe(bot, look(1_000));
	await views.operate(bot, { operation: 'replace', plan: plan('Old plan') });
	await views.flush();
	const [file] = await readdir(directory);
	const disk = Promise.withResolvers(), held = fileTurn(join(directory, file), () => disk.promise);
	await views.operate(bot, { operation: 'replace', plan: plan('Next plan') });
	await views.operate(bot, { operation: 'replace', plan: plan('Last plan') });
	views.forgetAgent(bot.agentId);
	const returning = views.observe(bot, look(2_000));
	views.suggest(other.agentId, other.currentGoal, { steps: [
		{ id: 'lava', label: 'Find lava', kind: 'world', status: 'pending', dependsOn: [], detail: '', evidence: null, check: 'lava:1' },
	] });
	const lava = { blockId: 'minecraft:lava', state: { level: '0' }, x: 1, y: 64, z: 0 };
	let seeing = views.observe(other, { ...look(2_000), blocks: [lava] });
	try {
		await within(seeing, 10_000, 'second bot seeing lava');
		assert.equal(views.snapshot(other).plan.steps[0].status, 'complete');
		views.forgetAgent(other.agentId);
		seeing = views.observe(other, look(3_000));
		await within(seeing, 10_000, 'second bot loading its own save');
		assert.equal(views.snapshot(other).plan.steps[0].status, 'complete');
	} finally {
		disk.resolve();
		await Promise.all([held, returning, seeing]);
		await views.flush();
	}
	assert.equal(views.snapshot(bot).plan.steps[0].label, 'Last plan');
});

test('all callers waiting on a failed plan save learn about it', async t => {
	const directory = join(await folder(t), 'plans');
	await writeFile(directory, 'not a directory');
	const views = new LiveTaskViews({ directory });
	await views.observe(bot, look(1_000));
	await views.operate(bot, { operation: 'replace', plan: plan('First plan') });
	const results = await Promise.allSettled([views.flush(), views.flush()]);
	assert.deepEqual(results.map(result => result.status), ['rejected', 'rejected']);
	assert.equal(results[0].reason, results[1].reason);
	await rm(directory);
	await views.operate(bot, { operation: 'replace', plan: plan('Second plan') });
	await views.flush();
});
