import assert from 'node:assert/strict';
import { mkdtemp, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import test from 'node:test';
import { AgentRegistry } from '../src/agent-registry.mjs';
import { LiveTaskViews } from '../src/live-task-view.mjs';
import { DEATH, eventually, factToWireObservation, FakePlanner, record, resolveNativeSteerInput, start } from './fixtures/dynamic-main-fixture.mjs';

const step = (id) => ({ id, label: `Get ${id}`, kind: 'inventory', status: 'pending', dependsOn: [], detail: '', evidence: null, check: `has:minecraft:${id}*1` });
const OLD = { steps: [step('diamond'), step('obsidian')] }, NEW = { steps: [step('oak_log')] };
const playing = (extra = {}) => ({ ...record(), state: 'STARTING', currentGoal: 'Explore.', goalRevision: 1, ...extra });
const look = (worldId = 'w') => ({ ready: true, observedAtEpochMs: 1000, player: { health: 20 }, world: { worldId, dimension: 'minecraft:overworld' }, inventory: { items: [] } });
const replace = (plan) => ({ kind: 'task_plan', operation: 'replace', plan });
const ids = (plan) => plan?.steps.map(({ id }) => id) ?? null;

async function directory(t) {
	const path = await mkdtemp(join(tmpdir(), 'saved-plan-'));
	t.after(() => rm(path, { recursive: true, force: true }));
	return path;
}
/** What the coordinator before the restart left on disk. */
async function save(plans, plan = OLD) {
	const views = new LiveTaskViews({ directory: plans });
	await views.observe(playing(), look());
	await views.operate(playing(), replace(plan));
	await views.flush();
}
async function saved(plans) {
	const views = new LiveTaskViews({ directory: plans });
	await views.observe(playing(), look());
	await views.flush();
	return ids(views.snapshot(playing()).plan);
}

test('a plan read back after a restart is shown before it can be replaced', async (t) => {
	const plans = await directory(t);
	await save(plans);
	const views = new LiveTaskViews({ directory: plans });
	assert.match(views.continuity(playing()).plan, /^not read yet/);
	assert.match((await views.operate(playing(), { operation: 'read' })).note, /^not read yet/);
	await views.observe(playing(), look());
	const refused = await views.operate(playing(), replace(NEW));
	assert.deepEqual([refused.state, refused.reasonCode, ids(refused.plan)], ['FAILED', 'SAVED_PLAN_UNSEEN', ['diamond', 'obsidian']]);
	await views.flush();
	assert.deepEqual(await saved(plans), ['diamond', 'obsidian']);
	// It has now been shown, so the same order is the model's own choice.
	assert.deepEqual(ids((await views.operate(playing(), replace(NEW))).plan), ['oak_log']);
	await views.flush();
	assert.deepEqual(await saved(plans), ['oak_log']);
});

test('a saved plan can be replaced at once only by a turn that began with it', async (t) => {
	for (const how of ['read', 'delivered', 'built but not delivered']) {
		const plans = await directory(t);
		await save(plans);
		const views = new LiveTaskViews({ directory: plans });
		await views.observe(playing(), look());
		if (how === 'read') assert.equal((await views.operate(playing(), { operation: 'read' })).note, undefined);
		else {
			const token = views.planToShow(playing());
			assert.notEqual(token, null);
			if (how === 'delivered') views.planShown(token);
		}
		assert.deepEqual(ids((await views.operate(playing(), replace(NEW))).plan), how === 'delivered' ? ['oak_log'] : ['diamond', 'obsidian'], how);
		await views.flush();
	}
});

test('nothing is said or refused without a saved plan, for a new task, or once the look finds none', async (t) => {
	const plans = await directory(t);
	const none = new LiveTaskViews({ directory: plans });
	await none.observe(playing(), look());
	assert.equal(none.continuity(playing())?.plan, undefined);
	assert.deepEqual(ids((await none.operate(playing(), replace(OLD))).plan), ['diamond', 'obsidian']);
	await none.flush();
	const fresh = new LiveTaskViews({ directory: plans });
	fresh.begin(playing(), { fresh: true });
	assert.equal(fresh.continuity(playing())?.plan, undefined);
	await fresh.observe(playing(), look());
	assert.deepEqual(ids((await fresh.operate(playing(), replace(NEW))).plan), ['oak_log']);
	await fresh.flush();
	assert.equal(new LiveTaskViews().continuity(playing())?.plan, undefined);
});

test('a turn that began before the first look after a restart cannot write over the saved plan', async (t) => {
	for (const how of ['chat', 'steered', 'dead']) {
		const memoryDirectory = await directory(t), plans = join(memoryDirectory, 'plans');
		await save(plans);
		const registry = new AgentRegistry(), planner = new FakePlanner(registry), turn = Promise.withResolvers(), results = [];
		let input, steered = '';
		planner.steerNativeTurn = async (request) => { if (how !== 'steered') return false; steered += await resolveNativeSteerInput(request); return {}; };
		planner.requestNativeTurn = async (request) => {
			planner.requests.push(request);
			if (planner.requests.length > 1) return { status: 'completed', toolCalls: 0 };
			input = typeof request.input === 'function' ? await request.input() : request.input;
			await turn.promise;
			results.push(await request.executeTool({ agentId: request.agentId, goalRevision: request.goalRevision, turnId: 'turn-1', callId: 'call-1', tool: replace(NEW) }));
			return { status: 'completed', toolCalls: 1 };
		};
		const original = LiveTaskViews.prototype.observe;
		const looks = [];
		LiveTaskViews.prototype.observe = function (...args) { const done = original.apply(this, args); if (args[1].ready === true) looks.push(done); return done; };
		const run = await start({ registry, planner, memoryDirectory, initialRegistry: [playing(how === 'dead' ? { state: 'DEAD', death: DEATH } : {})] });
		try {
			if (how !== 'dead') run.bridge.emit('conversation_event', { agentId: 'agent-a', payload: { sequence: 1, kind: 'player_message', sourceId: 'player-a',
				recipientId: 'agent-a', scope: 'direct', text: 'Hello.', goalRevision: 1, observedAtEpochMs: Date.now() } });
			await eventually(() => input !== undefined);
			assert.match(input, /not read yet: any saved plan loads/, how);
			// The dead see no looks: a respawn ends this turn before the plan is read.
			if (how === 'dead') continue;
			run.bridge.emit('observation', { agentId: 'agent-a', payload: factToWireObservation({ world: { worldId: 'w', dimension: 'minecraft:overworld', gameTime: 1, dayTime: 1, raining: false, thundering: false } }, 1, 1, false, Date.now()) });
			await eventually(() => looks.length > 0);
			await Promise.all(looks);
			// The reply below was written before this update, which shows the saved plan, reached the running turn.
			if (how === 'steered') {
				run.bridge.emit('conversation_event', { agentId: 'agent-a', payload: { sequence: 2, kind: 'player_message', sourceId: 'player-a',
					recipientId: 'agent-a', scope: 'direct', text: 'Still there?', goalRevision: 1, observedAtEpochMs: Date.now() } });
				await eventually(() => /diamond/.test(steered));
				await new Promise((resolve) => setTimeout(resolve, 50));
			}
			turn.resolve();
			await eventually(() => results.length === 1);
			assert.equal(results[0].reasonCode, 'SAVED_PLAN_UNSEEN', how);
		} finally { LiveTaskViews.prototype.observe = original; turn.resolve(); await run.coordinator.stop(); }
		// Stopping waits for plan saves, so this is what the next start would read.
		assert.deepEqual(await saved(plans), ['diamond', 'obsidian'], how);
	}
});
