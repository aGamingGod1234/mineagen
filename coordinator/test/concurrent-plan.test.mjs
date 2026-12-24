import assert from 'node:assert/strict';
import test from 'node:test';
import { ConcurrentPlans } from '../src/concurrent-plan.mjs';
import { AgentRegistry } from '../src/agent-registry.mjs';
import { normalizeMinecraftToolCall } from '../src/native-minecraft-tools.mjs';
import { NativeToolRuntime } from '../src/native-tool-runtime.mjs';
import { FakePlanner, eventually, start } from './fixtures/dynamic-main-fixture.mjs';

const agentId = 'agent-a', goalRevision = 1;
const dig = { verb: 'dig_to', target: { y: 16 }, why: 'reach iron level' };
const walk = { verb: 'travel_to', target: { x: 0, z: 300 }, why: 'reach the tunnel end' };
const call = (args, callId, turnId = 'turn-1') => ({ agentId, goalRevision, turnId, callId, tool: normalizeMinecraftToolCall('do_step', args) });
const observation = { player: { x: 0, y: 64, z: 0, health: 20 }, entities: [], blocks: [], inventory: { items: [] } };
const tick = () => new Promise(resolve => setImmediate(resolve));

function enable(t, enabled) {
	const old = process.env.MINEAGEN_CONCURRENT_PLAN;
	if (enabled) delete process.env.MINEAGEN_CONCURRENT_PLAN;
	else process.env.MINEAGEN_CONCURRENT_PLAN = 'off';
	t.after(() => {
		if (old === undefined) delete process.env.MINEAGEN_CONCURRENT_PLAN;
		else process.env.MINEAGEN_CONCURRENT_PLAN = old;
	});
}

async function harness(t, notebook = null) {
	enable(t, true);
	const sent = [], record = { agentId, goalRevision, currentGoal: 'Get iron.', provider: 'codex', model: 'test-model', reasoningEffort: 'low' };
	const runtime = new NativeToolRuntime({ notebook, bridge: { send: async (type, id, payload) => sent.push({ type, payload }) } });
	t.after(() => runtime.dispose(agentId));
	const sample = notebook ? { ...observation, world: { worldId: 'world-a' } } : observation;
	runtime.updateObservation(record, sample, { eventSequence: 1 });
	const first = await runtime.execute(call(dig, 'a'), record);
	assert.match(first.step.next, /Plan one/);
	const next = (id = 'b') => runtime.execute(call(walk, id), record);
	const end = (state = 'SUCCEEDED', actionObservation) => {
		runtime.onActionResult(record, { actionId: first.actionId, goalRevision, state, actionObservation, reasonCode: state === 'SUCCEEDED' ? 'DIG_DONE' : 'PATH_BLOCKED' });
		runtime.updateObservation(record, sample, { eventSequence: 4 });
	};
	return { runtime, first, next, end, sent, record };
}

test('a same-turn step reserves one slot without touching the digging body or its intent', async t => {
	const { runtime, next, end, sent, record, first } = await harness(t);
	const pending = next();
	assert.equal((await next('duplicate')).state, 'NOT_STARTED');
	assert.equal(runtime.runningStep(record), 'dig_to');
	assert.deepEqual(sent.map(x => x.type), ['action_command']);
	end();
	const result = await pending;
	assert.equal(result.predecessor.actionId, first.actionId);
	assert.equal(result.state, 'RUNNING');
	assert.match(result.step.next, /End your turn/);
	assert.equal((await next('late')).state, 'NOT_STARTED');
	assert.deepEqual(sent.map(x => x.payload.actionType), ['dig_to', 'travel_to']);
});

test('danger while recording the next dispatch still prevents the bridge send', async t => {
	const writing = Promise.withResolvers(), release = Promise.withResolvers();
	let writes = 0;
	const { runtime, next, end, sent } = await harness(t, {
		writeNote: async () => {}, query: async () => ({}), recordReceipt: async () => {},
		recordDispatch: async () => {
			if (++writes === 2) { writing.resolve(); await release.promise; }
		},
	});
	const pending = next();
	end();
	await writing.promise;
	runtime.interruptBlockingTool(agentId);
	release.resolve();
	await assert.rejects(pending, { code: 'STALE_PLAN' });
	assert.deepEqual(sent.map(x => x.type), ['action_command']);
});

test('a late explicit answer can use the last confirmed receipt only once', async t => {
	const { runtime, first, record, end, sent } = await harness(t);
	end();
	const answer = call({ ...walk, after: first.actionId }, 'b');
	assert.equal((await runtime.execute(answer, record)).state, 'RUNNING');
	assert.equal((await runtime.execute(answer, record)).state, 'NOT_STARTED');
	assert.deepEqual(sent.map(x => x.payload.actionType), ['dig_to', 'travel_to']);
});

for (const scenario of ['failure', 'danger', 'damage', 'goal', 'dimension', 'late danger', 'unsafe receipt']) {
	test('no successor after ' + scenario, async t => {
		const { runtime, next, end, sent, record } = await harness(t);
		if (scenario === 'late danger') runtime.interruptBlockingTool(agentId);
		const pending = next();
		if (scenario === 'danger') runtime.interruptBlockingTool(agentId);
		if (scenario === 'goal') record.goalRevision++;
		if (scenario === 'damage' || scenario === 'dimension') {
			runtime.updateObservation(record, { ...observation, ...(scenario === 'damage' ? { player: { ...observation.player, health: 19 } } : { world: { dimension: 'minecraft:the_nether' } }) }, { eventSequence: 2 });
			runtime.updateObservation(record, observation, { eventSequence: 3 });
		}
		if (scenario === 'goal') runtime.updateObservation(record, observation, { eventSequence: 2 });
		record.goalRevision = goalRevision;
		end(scenario === 'failure' ? 'FAILED' : 'SUCCEEDED', scenario === 'unsafe receipt' ? { player: { health: 20, inLava: true } } : undefined);
		assert.equal((await pending).state, 'NOT_STARTED');
		assert.deepEqual(sent.map(x => x.type), ['action_command']);
	});
}

// A scripted planner spends the same 400 ms deciding to walk in each arm.
// Record the logical gap and the wall time from receipt emission to the bridge send.
// Only the logical gap is asserted so a busy test machine cannot change the verdict.
for (const enabled of [false, true]) {
	test('coordinator idle gap with concurrent planning ' + (enabled ? 'on' : 'off'), async t => {
		enable(t, enabled);
		const registry = new AgentRegistry(), planner = new FakePlanner(registry);
		let endAt, sentAt, now = 0, decisions = 0, nextResult, prepared = false;
		planner.getExecutionSettings = () => ({ provider: 'codex', model: 'gpt-6.1-sol', reasoningEffort: 'low' });
		planner.requestNativeTurn = async request => {
			planner.requests.push(request);
			const n = planner.requests.length;
			if (n === 1) {
				const first = await request.executeTool(call(dig, 'a'));
				if (!first.step.next.includes('Plan one')) return { toolCalls: 1 };
			}
			if (!decisions) {
				decisions++;
				await new Promise(resolve => setTimeout(resolve, 400));
				now += 400;
				prepared = true;
				nextResult = await request.executeTool(call(walk, 'b', 'turn-' + n));
			}
			return { toolCalls: n === 1 ? 2 : 1 };
		};
		const run = await start({ registry, planner, config: { bridge: { port: 25570, secret: 's'.repeat(32) }, codex: { controlProtocol: 'native_tools' } } });
		t.after(() => run.coordinator.stop());
		const send = run.bridge.send.bind(run.bridge);
		run.bridge.send = (type, id, payload, options) => {
			if (type === 'action_command' && payload.actionType === 'travel_to') sentAt = { now, wall: performance.now() };
			return send(type, id, payload, options);
		};
		const observe = eventSequence => run.bridge.emit('observation', { agentId, payload: { goalRevision, eventSequence, attention: true, changedFacts: ['blocks'], observation } });
		run.bridge.emit('goal_control', { agentId, payload: { operation: 'start', goalRevision, goal: 'Get iron.' } });
		observe(1);
		const commands = () => run.bridge.sent.filter(x => x.type === 'action_command');
		await eventually(() => commands().length === 1 && (!enabled || prepared));
		for (let i = 0; i < 8; i++) await tick();
		assert.equal(prepared, enabled);
		assert.equal(commands().length, 1);
		now = 2000;
		endAt = performance.now();
		run.bridge.emit('action_result', { agentId, payload: { goalRevision, actionId: commands()[0].payload.actionId, actionType: 'dig_to', state: 'SUCCEEDED', reasonCode: 'DIG_DONE', eventSequence: 2 } });
		observe(3);
		await eventually(() => nextResult !== undefined);
		for (let i = 0; i < 8; i++) await tick();
		assert.equal(nextResult.state, 'RUNNING');
		assert.deepEqual(commands().map(x => x.payload.actionType), ['dig_to', 'travel_to']);
		assert.equal(planner.requests.length, enabled ? 1 : 2);
		assert.equal(decisions, 1);
		assert.equal(sentAt.now - 2000, enabled ? 0 : 400);
		t.diagnostic(JSON.stringify({ enabled, idleMs: sentAt.now - 2000, wallMs: Math.round(sentAt.wall - endAt), turns: planner.requests.length, decisions, starts: commands().length }));
	});
}

for (const scenario of ['short', 'met', 'unknown', 'late sample', 'old sample', 'threat', 'no sample', 'forced only', 'count fell before dispatch']) {
	test('a queued step waits for a fresh, safe and satisfied count after arrival: ' + scenario, async t => {
		enable(t, true);
		const record = { agentId, goalRevision, currentGoal: 'Get rods.', provider: 'codex', model: 'test-model', reasoningEffort: 'low' };
		const sent = [];
		const runtime = new NativeToolRuntime({ bridge: { send: async (type, id, payload) => sent.push(payload) } });
		t.after(() => runtime.disposeAll());
		const sample = (sequence, held, extra = {}) => runtime.updateObservation(record, {
			...observation, observedAtEpochMs: sequence * 100, inventory: { items: [{ slot: 0, count: held, itemId: 'minecraft:blaze_rod' }] }, ...extra,
		}, { eventSequence: sequence });
		sample(1, 7);
		const first = await runtime.execute(call({ ...walk, until: 'has:minecraft:blaze_rod*7' }, 'a'), record);
		assert.match(first.step.next, /Plan one/);
		const queued = runtime.execute(call(dig, 'b'), record);
		runtime.onActionResult(record, { actionId: first.actionId, goalRevision, eventSequence: 3, observedAtEpochMs: 300, state: 'SUCCEEDED', reasonCode: 'ARRIVED' });
		await tick();
		assert.equal(sent.length, 1, 'arrival alone does not prove a pickup');
		if (scenario === 'forced only' || scenario === 'count fell before dispatch') {
			if (scenario === 'count fell before dispatch') sample(4, 7);
			runtime.updateObservation(record, { ...observation, observedAtEpochMs: 500,
				inventory: { items: [{ slot: 0, count: scenario === 'forced only' ? 7 : 3, itemId: 'minecraft:blaze_rod' }] },
			}, { eventSequence: 5, force: true });
		} else if (scenario === 'old sample') sample(2, 7);
		else if (scenario !== 'no sample') sample(4, scenario === 'short' ? 3 : 7, {
			...(scenario === 'unknown' ? { partial: true } : {}),
			...(scenario === 'late sample' ? { observedAtEpochMs: 200 } : {}),
			...(scenario === 'threat' ? { player: { ...observation.player, threats: [{ signals: ['imminent'] }] } } : {}),
		});
		assert.equal((await queued).state, scenario === 'met' ? 'RUNNING' : 'NOT_STARTED');
		assert.equal(sent.length, scenario === 'met' ? 2 : 1);
	});
}

const ore = { x: 10, y: 64, z: 0, blockId: 'minecraft:iron_ore' };
const pick = { itemId: 'minecraft:stone_pickaxe', count: 1, slot: 0, usesLeft: 10 };
const approach = { verb: 'travel_to', target: { x: 10, y: 64, z: 0, tolerance: 3 }, why: 'Approach iron.' };

function dependentCall(step, after, api, turnId) {
	const request = call({ ...step, after }, 'next', turnId);
	if (api !== 'do_step') {
		const { actionType, arguments: target } = request.tool;
		request.tool = normalizeMinecraftToolCall(api, { actionType, arguments: target, after });
	}
	return request;
}

function queueHarness(t, api) {
	const sent = [], ids = [], record = { agentId, goalRevision, currentGoal: 'Gather supplies.', provider: 'codex', model: 'fixture', reasoningEffort: 'low' };
	const runtime = new NativeToolRuntime({ environment: {}, bridge: { send: async (type, id, payload) => {
		if (type !== 'action_command') return;
		sent.push(payload.actionType);
		ids.push(payload.actionId);
		if (api === 'act' && sent.length === 2) setImmediate(() => runtime.onActionResult(record, {
			goalRevision, actionId: payload.actionId, actionType: payload.actionType, state: 'SUCCEEDED', reasonCode: 'DONE',
		}));
	} } });
	t.after(() => runtime.disposeAll());
	return { sent, ids, record, runtime };
}

for (const api of ['do_step', 'startAction', 'act']) for (const turn of ['turn-1', 'turn-2']) {
	for (const scenario of ['met', 'short', 'partial bag', 'failed', 'goal changed', 'world changed', 'death', 'mine', 'changed ore']) {
		test(`explicit after a walk via ${api} in ${turn} - ${scenario}`, async t => {
			const { sent, record, runtime } = queueHarness(t, api);
			const mining = scenario === 'mine' || scenario === 'changed ore';
			const sample = (seq, count) => runtime.updateObservation(record, {
				...observation, observedAtEpochMs: seq * 100, player: { ...observation.player, x: seq === 1 ? 0 : 8, onGround: true },
				world: { worldId: seq > 3 && scenario === 'world changed' ? 'other' : 'world', dimension: 'minecraft:overworld' },
				blocks: mining ? [seq > 3 && scenario === 'changed ore' ? { ...ore, blockId: 'minecraft:coal_ore' } : ore] : [],
				inventory: { items: mining ? [pick] : [{ itemId: 'minecraft:blaze_rod', slot: 0, count }], partial: seq > 3 && scenario === 'partial bag' },
				...(seq > 3 && scenario === 'death' ? { status: 'PLAYER_DEAD' } : {}),
			}, { eventSequence: seq });
			sample(1, 4);
			const first = await runtime.execute(call(mining ? approach : { ...approach, why: 'Collect rods.', until: 'has:minecraft:blaze_rod*7' }, 'walk'), record);
			assert.match(first.step.next, /Plan one/);
			const next = dependentCall(mining ? first.step.suggestedStep : walk, first.actionId, api, turn);
			const pending = runtime.execute(next, record);
			const receipt = { goalRevision, actionId: first.actionId, actionType: 'travel_to', eventSequence: 3, observedAtEpochMs: 300,
				state: 'SUCCEEDED', reasonCode: 'ARRIVED', executionStarted: true };
			assert.equal(runtime.onActionResult(record, { ...receipt, actionType: 'dig_to' }), false);
			sample(2, 7);
			await tick();
			assert.deepEqual(sent, ['travel_to']);
			if (scenario === 'failed') Object.assign(receipt, { state: 'FAILED', reasonCode: 'NO_ROUTE' });
			assert.equal(runtime.onActionResult(record, receipt), true);
			assert.equal(runtime.onActionResult(record, receipt), false);
			await tick();
			const beforePush = sent.length;
			if (scenario === 'goal changed') record.currentGoal = 'Return home.';
			sample(4, scenario === 'short' ? 4 : 7);
			const result = await pending;
			assert.equal(beforePush, 1, 'the walk result alone cannot release the next action');
			const allowed = scenario === 'met' || scenario === 'mine';
			assert.equal(result.state, allowed ? (api === 'act' ? 'SUCCEEDED' : 'RUNNING') : 'NOT_STARTED');
			assert.deepEqual(sent, allowed ? ['travel_to', next.tool.actionType] : ['travel_to']);
			if (scenario === 'failed') assert.equal(result.reasonCode, 'PREDECESSOR_NOT_SUCCEEDED');
		});
	}
}

test('a timed out dependency stays spent across turns while an independent later choice can start', async t => {
	const { sent, record, runtime } = queueHarness(t);
	runtime.updateObservation(record, observation, { eventSequence: 1 });
	const first = await runtime.execute(call(approach, 'walk'), record);
	runtime.onActionResult(record, { goalRevision, actionId: first.actionId, actionType: 'travel_to', eventSequence: 2, state: 'SUCCEEDED', reasonCode: 'ARRIVED' });
	const late = await runtime.execute(dependentCall(dig, first.actionId, 'startAction', 'turn-2'), record);
	assert.equal(late.reasonCode, 'PLAN_INVALIDATED');
	runtime.updateObservation(record, observation, { eventSequence: 3 });
	assert.equal((await runtime.execute(dependentCall(dig, first.actionId, 'do_step', 'turn-3'), record)).state, 'NOT_STARTED');
	assert.equal((await runtime.execute(call(dig, 'fresh', 'turn-3'), record)).state, 'RUNNING');
	assert.deepEqual(sent, ['travel_to', 'dig_to']);
});

test('a retained arrival receipt cannot authorize a trip after its count evidence expires', async t => {
	const { sent, record, runtime } = queueHarness(t);
	runtime.updateObservation(record, observation, { eventSequence: 1 });
	const first = await runtime.execute(call({ ...walk, until: 'has:minecraft:blaze_rod*7' }, 'walk'), record);
	runtime.onActionResult(record, { goalRevision, actionId: first.actionId, actionType: 'travel_to', eventSequence: 2, state: 'SUCCEEDED', reasonCode: 'ARRIVED' });
	await runtime.dispose(agentId, 'disposed');
	runtime.updateObservation(record, observation, { eventSequence: 3 });
	const answer = await runtime.execute(dependentCall(dig, first.actionId, 'startAction', 'turn-2'), record);
	assert.equal(answer.state, 'NOT_STARTED');
	assert.deepEqual(sent, ['travel_to']);
});

for (const mode of ['chained', 'chained late', 'hurt', 'healed']) for (const held of [4, 7]) {
	test(`an uninvited walk still needs its pickup - ${mode}, ${held} rods`, async t => {
		const { sent, record, runtime } = queueHarness(t);
		const sample = (eventSequence, count, health) => runtime.updateObservation(record, {
			...observation, player: { ...observation.player, health },
			inventory: { items: [{ itemId: 'minecraft:blaze_rod', slot: 0, count }] },
		}, { eventSequence });
		const arrived = (actionId, eventSequence) => runtime.onActionResult(record, {
			actionId, goalRevision, eventSequence, state: 'SUCCEEDED', actionType: 'travel_to', reasonCode: 'ARRIVED',
		});
		const chained = mode.startsWith('chained');
		sample(1, 4, chained ? 20 : 8);
		const collect = { ...walk, until: 'has:minecraft:blaze_rod*7' };
		const first = chained ? await runtime.execute(call(approach, 'approach'), record) : null;
		const collecting = runtime.execute(call(first ? { ...collect, after: first.actionId } : collect, 'collect'), record);
		if (first) {
			arrived(first.actionId, 2);
			sample(3, 4, 20);
		}
		const trip = await collecting;
		assert.doesNotMatch(trip.step.next, /Plan one/);
		if (mode === 'healed') sample(4, 4, 12);
		const next = () => runtime.execute(dependentCall(dig, trip.actionId, 'do_step', 'turn-2'), record);
		const pending = mode === 'chained late' ? null : next();
		arrived(trip.actionId, 5);
		await tick();
		const early = sent.includes('dig_to');
		sample(6, held, mode === 'hurt' ? 8 : 20);
		const allowed = held === 7 && mode !== 'hurt';
		assert.equal((await (pending ?? next())).state, allowed ? 'RUNNING' : 'NOT_STARTED');
		assert.equal(early, false);
		assert.equal(sent.includes('dig_to'), allowed);
		if (held < 7 && chained) assert.equal((await runtime.execute(call(dig, 'independent', 'turn-3'), record)).state, 'RUNNING');
	});
}

for (const [target, reasonCode, allowed] of [
	[{ y: 16 }, 'DIG_GOAL_REACHED', true],
	[{ y: 16 }, 'DIG_LIMIT_REACHED', false],
	[{ pattern: 'tunnel', x: 20 }, 'DIG_LIMIT_REACHED', false],
	[{ pattern: 'tunnel', heading: 'east' }, 'DIG_LIMIT_REACHED', true],
]) {
	test(`queued work after ${reasonCode} for ${JSON.stringify(target)}`, async t => {
		const { sent, runtime, record } = queueHarness(t);
		runtime.updateObservation(record, observation, { eventSequence: 1 });
		const first = await runtime.execute(call({ ...dig, target }, 'dig'), record);
		const pending = runtime.execute(dependentCall(walk, first.actionId, 'do_step', 'turn-2'), record);
		runtime.onActionResult(record, { goalRevision, actionId: first.actionId, actionType: 'dig_to', eventSequence: 2, state: 'SUCCEEDED', reasonCode });
		runtime.updateObservation(record, { ...observation, player: { ...observation.player, y: reasonCode === 'DIG_GOAL_REACHED' ? 16 : 20 } }, { eventSequence: 3 });
		assert.equal((await pending).state, allowed ? 'RUNNING' : 'NOT_STARTED');
		assert.deepEqual(sent, allowed ? ['dig_to', 'travel_to'] : ['dig_to']);
	});
}

for (const verb of ['move_to', 'navigate_to']) for (const mode of ['visible', 'lost sight', 'retired']) {
	test(`explicit mine after ${verb} - ${mode}`, async t => {
		const { sent, runtime, record } = queueHarness(t);
		const sample = (eventSequence, x, blocks) => runtime.updateObservation(record, {
			...observation, player: { ...observation.player, x, onGround: true }, inventory: { items: [pick] }, blocks,
		}, { eventSequence });
		sample(1, 0, []);
		const tool = normalizeMinecraftToolCall('startAction', { actionType: verb, arguments: { x: 8, y: 64, z: 0, tolerance: 1 } });
		const first = await runtime.execute({ agentId, goalRevision, turnId: 'turn-1', callId: 'move', tool }, record);
		runtime.onActionResult(record, { goalRevision, actionId: first.actionId, actionType: verb, eventSequence: 2, state: 'SUCCEEDED', reasonCode: 'ARRIVED' });
		sample(3, 8, [ore]);
		if (mode === 'retired') await runtime.dispose(agentId, 'disposed');
		sample(4, 8, mode === 'lost sight' ? [] : [ore]);
		const mine = { verb: 'mine', target: { x: 10, y: 64, z: 0 }, why: 'Mine nearby iron.' };
		const result = await runtime.execute(dependentCall(mine, first.actionId, 'startAction', 'turn-2'), record);
		assert.equal(result.state, mode === 'visible' ? 'RUNNING' : 'NOT_STARTED');
		assert.deepEqual(sent, mode === 'visible' ? [verb, 'mine_vein'] : [verb]);
	});
}

for (const mode of ['visible', 'lost sight', 'changed block', 'no pick', 'too far', 'other world']) {
	test('an explicit mine after a replacement walk uses the new view - ' + mode, async t => {
		const { sent, record, runtime } = queueHarness(t);
		const sample = (eventSequence, x, blocks, items = [pick], worldId = 'world') => runtime.updateObservation(record, {
			...observation, blocks, player: { ...observation.player, x, onGround: true }, inventory: { items }, world: { worldId },
		}, { eventSequence });
		const end = (actionId, eventSequence) => runtime.onActionResult(record, {
			goalRevision, actionId, actionType: 'travel_to', state: 'SUCCEEDED', reasonCode: 'ARRIVED', eventSequence,
		});
		sample(1, 0, []);
		const first = await runtime.execute(call(walk, 'first'), record);
		end(first.actionId, 2);
		sample(3, 5, []);
		const tool = normalizeMinecraftToolCall('replaceAction', { actionId: first.actionId, goalRevision,
			actionType: 'travel_to', arguments: { x: 8, y: 64, z: 0, tolerance: 1 } });
		const replacement = await runtime.execute({ agentId, goalRevision, turnId: 'turn-2', callId: 'replace', tool }, record);
		end(replacement.actionId, 4);
		sample(5, 8, [ore]);
		const block = mode === 'changed block' ? { ...ore, blockId: 'minecraft:oak_log' } : ore;
		sample(6, mode === 'too far' ? 2 : 8, mode === 'lost sight' ? [] : [block], mode === 'no pick' ? [] : [pick], mode === 'other world' ? 'other' : 'world');
		const mine = { verb: 'mine', target: { x: 10, y: 64, z: 0 }, why: 'Mine nearby iron.' };
		const result = await runtime.execute(dependentCall(mine, replacement.actionId, 'do_step', 'turn-3'), record);
		assert.equal(result.state, mode === 'visible' ? 'RUNNING' : 'NOT_STARTED');
		assert.deepEqual(sent, mode === 'visible' ? ['travel_to', 'travel_to', 'mine_vein'] : ['travel_to', 'travel_to']);
	});
}

test('a queued announcement waits for evidence and can use the chat channel once confirmed', async t => {
	const { sent, record, runtime } = queueHarness(t, 'act');
	runtime.updateObservation(record, observation, { eventSequence: 1 });
	const first = await runtime.execute(call(approach, 'walk'), record);
	const tool = normalizeMinecraftToolCall('act', { actionType: 'chat', arguments: { message: 'Arrived.' }, after: first.actionId });
	const pending = runtime.execute({ agentId, goalRevision, turnId: 'turn-2', callId: 'report', tool }, record);
	runtime.onActionResult(record, { goalRevision, actionId: first.actionId, actionType: 'travel_to', eventSequence: 2, state: 'SUCCEEDED', reasonCode: 'ARRIVED' });
	await tick();
	assert.deepEqual(sent, ['travel_to']);
	runtime.updateObservation(record, observation, { eventSequence: 3 });
	assert.equal((await pending).state, 'SUCCEEDED');
	assert.deepEqual(sent, ['travel_to', 'chat']);
});

for (const verb of ['dig_to', 'travel_to']) for (const api of ['do_step', 'startAction']) {
	for (const mode of ['old', 'visible', 'lost pick', 'no sighting']) {
		test(`mine after ${api} ${verb} with stopWhenSeen - ${mode}`, async t => {
			const { sent, runtime, record } = queueHarness(t);
			const sample = (eventSequence, x, blocks, items) => runtime.updateObservation(record, {
				...observation, blocks, player: { ...observation.player, x, onGround: true }, inventory: { items },
			}, { eventSequence });
			sample(1, 0, [], [pick]);
			const target = { ...(verb === 'dig_to' ? { pattern: 'tunnel', heading: 'east', maxBlocks: 16 } : { x: 16, y: 64, z: 0, tolerance: 1 }), stopWhenSeen: ore.blockId };
			const tool = normalizeMinecraftToolCall(api, api === 'do_step' ? { verb, target, why: 'Find iron.' } : { actionType: verb, arguments: target });
			const first = await runtime.execute({ agentId, goalRevision, turnId: 'turn-1', callId: 'search', tool }, record);
			const mine = { verb: 'mine', target: { x: mode === 'old' ? 1 : 10, y: 64, z: 0 }, why: 'Collect iron.' };
			const pending = runtime.execute(dependentCall(mine, first.actionId, 'do_step', 'turn-2'), record);
			runtime.onActionResult(record, { goalRevision, actionId: first.actionId, actionType: verb, eventSequence: 2, state: 'SUCCEEDED',
				reasonCode: mode === 'no sighting' ? (verb === 'dig_to' ? 'DIG_LIMIT_REACHED' : 'ARRIVED') : 'TARGET_SEEN' });
			await tick();
			const beforePush = sent.length;
			sample(3, 8, [ore], mode === 'lost pick' ? [] : [pick]);
			assert.equal((await pending).state, mode === 'visible' ? 'RUNNING' : 'NOT_STARTED');
			assert.equal(beforePush, 1);
			assert.deepEqual(sent, mode === 'visible' ? [verb, 'mine_vein'] : [verb]);
		});
	}
}

for (const api of ['do_step', 'startAction', 'act']) {
	for (const scenario of ['visible', 'old cell', 'late visible', 'late old cell', 'wrong ore', 'too far', 'lost tool', 'lost sight', 'limit reached', 'hurt']) {
		test(`mine after a sighting dig via ${api} - ${scenario}`, async t => {
			const { sent, record, runtime } = queueHarness(t, api);
			const old = { ...ore, x: 1 };
			const sample = (seq, blocks, x, health = 20) => runtime.updateObservation(record, {
				...observation, blocks, player: { ...observation.player, x, health, onGround: true },
				inventory: { items: seq > 3 && scenario === 'lost tool' ? [] : [pick] },
			}, { eventSequence: seq });
			sample(1, [old], 0);
			const tunnel = { pattern: 'tunnel', heading: 'east', maxBlocks: 16 };
			const sight = api === 'startAction' ? { target: { ...tunnel, stopWhenSeen: 'minecraft:iron_ore' } } : { target: tunnel, until: 'seen:iron_ore' };
			const first = await runtime.execute(call({ ...dig, ...sight }, 'dig'), record);
			assert.doesNotMatch(first.step.next, /Plan one/);
			const { x, y, z } = scenario.endsWith('old cell') ? old : ore;
			const next = dependentCall({ verb: 'mine', target: { x, y, z }, why: 'Mine iron.' }, first.actionId, api, 'turn-2');
			const pending = scenario.startsWith('late') ? null : runtime.execute(next, record);
			if (scenario === 'hurt') sample(2, [], 6, 12);
			runtime.onActionResult(record, { goalRevision, actionId: first.actionId, actionType: 'dig_to', eventSequence: 3,
				state: 'SUCCEEDED', reasonCode: scenario === 'limit reached' ? 'DIG_LIMIT_REACHED' : 'TARGET_SEEN' });
			await tick();
			const beforePush = sent.length;
			sample(4, [scenario === 'wrong ore' ? { ...ore, blockId: 'minecraft:coal_ore' } : ore], scenario === 'too far' ? 2 : 8);
			if (scenario === 'lost sight') sample(5, [], 8);
			const result = await (pending ?? runtime.execute(next, record));
			assert.equal(beforePush, 1, 'a sighting alone cannot release the mine');
			// The step names the dig it follows: a hit on the way does not undo that choice.
			const allowed = scenario.endsWith('visible') || scenario === 'hurt';
			assert.equal(result.state, allowed ? (api === 'act' ? 'SUCCEEDED' : 'RUNNING') : 'NOT_STARTED');
			assert.deepEqual(sent, allowed ? ['dig_to', 'mine_vein'] : ['dig_to']);
		});
	}
}

for (const scenario of ['ready', 'jump', 'drop', 'airborne', 'wrong block', 'gone', 'too far', 'broken pick', 'late loss', 'no pick', 'old sighting', 'log']) {
	test('planning a mine while approaching a block: ' + scenario, async t => {
		enable(t, true);
		const sent = [], record = { agentId, goalRevision, currentGoal: 'Gather supplies.', provider: 'codex', model: 'test-model', reasoningEffort: 'low' };
		const runtime = new NativeToolRuntime({ bridge: { send: async (type, id, payload) => sent.push(payload.actionType) } });
		t.after(() => runtime.disposeAll());
		const block = scenario === 'log' ? { ...ore, blockId: 'minecraft:oak_log' } : ore;
		const sample = { ...observation, blocks: [block], inventory: { items: ['no pick', 'log'].includes(scenario) ? [] : [pick] } };
		if (scenario === 'old sighting') sample.continuity = { rememberedSections: ['blocks'] };
		runtime.updateObservation(record, sample, { eventSequence: 1 });
		const first = await runtime.execute(call(approach, 'a'), record);
		assert.deepEqual(sent, ['travel_to']);
		if (['no pick', 'old sighting'].includes(scenario)) return assert.equal(first.step.suggestedStep, undefined);
		assert.equal(first.step.suggestedStep?.verb, 'mine');
		assert.deepEqual(first.step.suggestedStep.target, { x: 10, y: 64, z: 0 });
		if (['jump', 'drop'].includes(scenario)) runtime.updateObservation(record, {
			...sample, player: { ...sample.player, onGround: false, fallDistance: scenario === 'jump' ? 0.75 : 4 },
		}, { eventSequence: 2 });
		const pending = runtime.execute(call(first.step.suggestedStep, 'b'), record);
		await tick();
		assert.deepEqual(sent, ['travel_to']);
		runtime.onActionResult(record, { actionId: first.actionId, goalRevision, eventSequence: 3, state: 'SUCCEEDED', reasonCode: 'ARRIVED' });
		const arrived = { ...sample, player: { ...sample.player, x: scenario === 'too far' ? 3 : 8, onGround: scenario !== 'airborne' } };
		if (scenario === 'gone') arrived.blocks = [];
		if (scenario === 'wrong block') arrived.blocks = [{ ...ore, blockId: 'minecraft:coal_ore' }];
		if (scenario === 'broken pick') arrived.inventory = { items: [{ ...pick, usesLeft: 0 }] };
		runtime.updateObservation(record, arrived, { eventSequence: 4 });
		if (scenario === 'late loss') runtime.updateObservation(record, { ...arrived, blocks: [] }, { eventSequence: 5 });
		const ok = ['ready', 'jump', 'log'].includes(scenario);
		assert.equal((await pending).state, ok ? 'RUNNING' : 'NOT_STARTED');
		assert.deepEqual(sent, ok ? ['travel_to', 'mine_vein'] : ['travel_to']);
	});
}

test('a mine suggestion belongs to the originally sighted block, walk and unspent turn', () => {
	const plans = new ConcurrentPlans(), request = call(approach, 'a');
	const latest = { goalRevision, observation: { ...observation, blocks: [ore], inventory: { items: [pick] } } };
	for (const original of [null, 'minecraft:coal_ore', ore.blockId]) {
		plans.offer(request, { actionId: 'walk' }, latest, 0, original);
		assert.equal(plans.suggestedStep(agentId, 'other'), null);
		const suggested = plans.suggestedStep(agentId, 'walk');
		if (original !== ore.blockId) assert.equal(suggested, null);
		else {
			assert.equal(suggested.verb, 'mine');
			assert.equal(plans.claim(call(suggested, 'b'), 'walk').after, 'walk');
			assert.equal(plans.suggestedStep(agentId, 'walk'), null);
			assert.match(plans.claim(call(suggested, 'c'), 'walk').refused, /already waits/);
		}
	}
});

test('a body receipt that explicitly says execution never started cannot release a prepared move', async t => {
	const { runtime, first, record, next, sent } = await harness(t);
	const pending = next();
	runtime.onActionResult(record, { actionId: first.actionId, goalRevision, state: 'SUCCEEDED', reasonCode: 'DIG_DONE',
		executionStarted: false, physicalAttempted: false, eventSequence: 2 });
	runtime.updateObservation(record, observation, { eventSequence: 3 });
	assert.equal((await pending).state, 'NOT_STARTED');
	assert.deepEqual(sent.map(x => x.payload.actionType), ['dig_to']);
});

for (const variant of ['unseen', 'different cell', 'missing tool', 'partial bag', 'spent pick', 'missing footing', 'remembered player']) {
	test('a manually queued mine still needs a verified destination and usable tool - ' + variant, async t => {
		enable(t, true);
		const sent = [], record = { agentId, goalRevision, currentGoal: 'Collect iron.', provider: 'codex', model: 'test-model', reasoningEffort: 'low' };
		const runtime = new NativeToolRuntime({ bridge: { send: async (type, id, payload) => { if (type === 'action_command') sent.push(payload.actionType); } } });
		t.after(() => runtime.disposeAll());
		const sample = { ...observation, player: { ...observation.player, onGround: true }, blocks: variant === 'unseen' ? [] : [ore],
			inventory: { items: variant === 'missing tool' ? [] : [pick] } };
		runtime.updateObservation(record, sample, { eventSequence: 1 });
		const first = await runtime.execute(call(approach, 'a'), record);
		const target = { x: variant === 'different cell' ? 11 : 10, y: 64, z: 0 };
		const pending = runtime.execute(call({ verb: 'mine', target, why: 'Gather iron.' }, 'b'), record);
		await tick();
		runtime.onActionResult(record, { actionId: first.actionId, actionType: 'travel_to', goalRevision, eventSequence: 2, state: 'SUCCEEDED', reasonCode: 'ARRIVED', executionStarted: true });
		const arrived = { ...sample, player: { ...sample.player, x: 8 }, blocks: [ore] };
		if (variant === 'partial bag') arrived.inventory = { items: [pick], partial: true };
		if (variant === 'spent pick') arrived.inventory = { items: [{ ...pick, usesLeft: 2, damage: 129, maxDamage: 131 }] };
		if (variant === 'missing footing') delete arrived.player.onGround;
		if (variant === 'remembered player') arrived.continuity = { rememberedSections: ['player'] };
		runtime.updateObservation(record, arrived, { eventSequence: 3 });
		assert.equal((await pending).state, 'NOT_STARTED');
		assert.deepEqual(sent, ['travel_to']);
	});
}

for (const mode of ['mineOnArrival', 'suggested', 'ordinary open turn', 'danger']) {
	test('stall time follows the walk when the next choice is already waiting - ' + mode, async t => {
		const { routeStepWake } = await import('../src/step-wake-routing.mjs');
		const { WakeFilter } = await import('../src/wake-filter.mjs');
		const filter = new WakeFilter(), sent = [];
		const record = { agentId, goalRevision, currentGoal: 'Find iron.', provider: 'codex', model: 'fixture', reasoningEffort: 'low' };
		const runtime = new NativeToolRuntime({ bridge: { send: async (type, id, payload) => { if (type === 'action_command') sent.push(payload); } } });
		t.after(() => runtime.disposeAll());
		const sample = sec => ({ ...observation, ready: true, observedAtEpochMs: sec * 1000 + 1,
			player: { ...observation.player, onGround: true }, world: { gameTime: sec * 20, dimension: 'minecraft:overworld', worldId: 'w' },
			blocks: [ore], inventory: { items: [pick] } });
		runtime.updateObservation(record, sample(0), { eventSequence: 1 });
		const first = runtime.execute(call({ ...approach, mineOnArrival: mode === 'mineOnArrival' }, 'walk'), record);
		const queued = mode === 'suggested' || mode === 'danger' ? runtime.execute(call((await first).step.suggestedStep, 'mine'), record) : first;
		await tick();
		let wake;
		for (let sec = 0; sec <= 180; sec += 30) {
			const o = sample(sec);
			if (mode === 'danger' && sec === 60) o.player.inLava = true;
			runtime.updateObservation(record, o, { eventSequence: sec + 2 });
			const answer = routeStepWake({ record, attention: { trigger: o.player.inLava ? 'lava' : 'movement_loop', priority: 'ordinary' },
				observation: o, modelCallOpen: true, runtime, wakeFilter: filter, neededResources: () => [], trace: () => {} });
			if (o.player.inLava) {
				assert.equal(answer, null);
				runtime.interruptBlockingTool(agentId);
				break;
			}
			if (answer?.wake) wake = { sec, trigger: answer.wake };
		}
		const stalled = !['danger', 'ordinary open turn'].includes(mode);
		assert.deepEqual(wake, stalled ? { sec: 180, trigger: 'step_stalled' } : undefined);
		await tick();
		const answer = await queued;
		if (stalled) {
			assert.equal(answer.state, 'NOT_STARTED');
			assert.equal(answer.reasonCode, 'SEARCH_STALLED');
			assert.equal(answer.predecessor.actionId, sent[0].actionId);
			assert.equal(answer.predecessor.state, 'RUNNING');
		} else if (mode === 'danger') assert.equal(answer.interruptedBy, 'danger');
		else assert.equal(answer.state, 'RUNNING');
		runtime.onActionResult(record, { actionId: sent[0].actionId, goalRevision, eventSequence: 200, state: 'SUCCEEDED', reasonCode: 'ARRIVED', executionStarted: true });
		runtime.updateObservation(record, { ...sample(182), player: { ...sample(182).player, x: 8 } }, { eventSequence: 201 });
		await tick();
		assert.deepEqual(sent.map(row => row.actionType), ['travel_to']);
	});
}

test('once the body is free again a further step in the same turn is an ordinary order', async t => {
	const { runtime, next, end, sent, record } = await harness(t);
	const pending = next();
	end();
	const second = await pending;
	assert.equal(second.state, 'RUNNING');
	runtime.onActionResult(record, { actionId: second.actionId, goalRevision, state: 'SUCCEEDED', reasonCode: 'ARRIVED' });
	runtime.updateObservation(record, observation, { eventSequence: 6 });
	assert.equal((await runtime.execute(call({ ...walk, target: { x: 40, z: 300 } }, 'c'), record)).state, 'RUNNING');
	assert.deepEqual(sent.map(x => x.payload.actionType), ['dig_to', 'travel_to', 'travel_to']);
});

test('a follow-up written for a step that failed is told once, and the next order runs', async t => {
	const { runtime, next, end, sent, record } = await harness(t);
	end('FAILED');
	const late = await next();
	assert.equal(late.reasonCode, 'PLAN_SLOT_CLOSED');
	assert.match(late.message, /Not started: the step before it ended PATH_BLOCKED/);
	assert.equal((await runtime.execute(call(walk, 'c'), record)).state, 'RUNNING');
	assert.deepEqual(sent.map(x => x.payload.actionType), ['dig_to', 'travel_to']);
});

for (const spent of [false, true]) test(`a fight is never held back after a ${spent ? 'finished chain' : 'failed step'} in the same turn`, async t => {
	const { runtime, next, end, sent, record } = await harness(t);
	const pending = spent ? next() : null;
	end(spent ? 'SUCCEEDED' : 'FAILED');
	if (spent) runtime.onActionResult(record, { actionId: (await pending).actionId, goalRevision, state: 'FAILED', reasonCode: 'NO_ROUTE' });
	const zombie = { stableId: 'z', type: 'minecraft:zombie', x: 3, y: 64, z: 0, distance: 3, targeting: true, alive: true };
	runtime.updateObservation(record, { ...observation, entities: [zombie] }, { eventSequence: 8 });
	const fight = call({ verb: 'fight_until', target: { mob: 'minecraft:zombie', untilItem: 'minecraft:rotten_flesh', untilCount: 1 }, why: 'It is on me.' }, 'f');
	const answer = await runtime.execute(fight, record);
	assert.notEqual(answer.reasonCode, 'PLAN_SLOT_CLOSED', JSON.stringify(answer));
	assert.equal(sent.at(-1).payload.actionType, 'fight_until');
});

for (const mode of ['keepGoing', 'reflexes', 'half a heart lost']) test(`an explicit after still chains with ${mode}`, async t => {
	const { sent, record, runtime } = queueHarness(t);
	const sample = (seq, health = 20) => runtime.updateObservation(record, { ...observation, player: { ...observation.player, health } }, { eventSequence: seq });
	sample(1);
	const first = await runtime.execute(call(dig, 'dig'), record);
	const step = mode === 'keepGoing' ? { verb: 'travel_to', target: { yaw: 90, distance: 40 }, why: 'Head west.', keepGoing: true, after: first.actionId } : { ...walk, after: first.actionId };
	const request = call(step, 'next', 'turn-2');
	if (mode === 'reflexes') request.tool = normalizeMinecraftToolCall('do_step', { ...step, reflexes: [{ id: 'default-arrow', remove: true }] });
	const pending = runtime.execute(request, record);
	if (mode === 'half a heart lost') sample(2, 19);
	runtime.onActionResult(record, { goalRevision, actionId: first.actionId, actionType: 'dig_to', eventSequence: 3, state: 'SUCCEEDED', reasonCode: 'DIG_GOAL_REACHED' });
	sample(4, mode === 'half a heart lost' ? 19 : 20);
	assert.equal((await pending).state, 'RUNNING');
	assert.deepEqual(sent, ['dig_to', 'travel_to']);
});

for (const [first, player] of [[dig, { onGround: false, fallDistance: 0.6 }], [dig, { onGround: false, fallDistance: 2.4 }],
	[{ verb: 'mine', target: { x: 10, y: 64, z: 0 }, why: 'Mine the ore.' }, { onGround: false, fallDistance: 0.6 }], [approach, { onGround: false, fallDistance: 0 }]]) {
	for (const named of [true, false]) test(`a hop during ${first.verb} (${player.fallDistance} blocks) keeps the ${named ? 'named' : 'same-turn'} next step`, async t => {
		const { sent, record, runtime } = queueHarness(t);
		const sample = (seq, body = {}) => runtime.updateObservation(record, { ...observation, blocks: [ore], inventory: { items: [pick] }, player: { ...observation.player, x: 8, onGround: true, ...body } }, { eventSequence: seq });
		sample(1);
		const running = await runtime.execute(call(first, 'first'), record);
		const pending = runtime.execute(call({ ...walk, ...(named ? { after: running.actionId } : {}) }, 'next', named ? 'turn-2' : 'turn-1'), record);
		sample(2, player);
		runtime.onActionResult(record, { goalRevision, actionId: running.actionId, eventSequence: 3, state: 'SUCCEEDED', reasonCode: first.verb === 'mine' ? 'VEIN_MINED' : first.verb === 'dig_to' ? 'DIG_GOAL_REACHED' : 'ARRIVED' });
		sample(4);
		assert.equal((await pending).state, 'RUNNING');
		assert.equal(sent.length, 2);
	});
}

test('an old hit during a long walk does not undo a named next step, one still fresh at its end does', async t => {
	for (const fresh of [false, true]) {
		const { sent, record, runtime } = queueHarness(t);
		const sample = (seq, body = {}) => runtime.updateObservation(record, { ...observation, player: { ...observation.player, onGround: true, ...body } }, { eventSequence: seq });
		sample(1);
		const first = await runtime.execute(call(walk, 'walk'), record);
		const pending = runtime.execute(call({ ...dig, after: first.actionId }, 'dig', 'turn-2'), record);
		const hit = { health: 17, recentDamage: { source: 'minecraft:arrow' } };
		sample(2, hit);
		for (let seq = 3; seq < 20; seq++) sample(seq);
		runtime.onActionResult(record, { goalRevision, actionId: first.actionId, eventSequence: 20, state: 'SUCCEEDED', reasonCode: 'ARRIVED' });
		sample(21, fresh ? hit : {});
		assert.equal((await pending).state, fresh ? 'NOT_STARTED' : 'RUNNING');
		assert.deepEqual(sent, fresh ? ['travel_to'] : ['travel_to', 'dig_to']);
	}
});

const help = {
	fight_until: { verb: 'fight_until', target: { mob: 'minecraft:blaze', untilItem: 'minecraft:blaze_rod', untilCount: 7 }, why: 'Get the rods.' },
	rest: { verb: 'rest', target: {}, why: 'Heal under cover.' },
	build_shelter: { verb: 'build_shelter', target: { x: 0, y: 64, z: 0, opening: 'north', itemId: 'minecraft:cobblestone' }, why: 'Get under cover.' },
};
for (const [verb, step] of Object.entries(help)) for (const state of ['hit', 'low health', 'mob about to strike']) {
	test(`${verb} named after a walk starts despite: ${state}`, async t => {
		const { sent, record, runtime } = queueHarness(t);
		const sample = (seq, body = {}) => runtime.updateObservation(record, { ...observation, player: { ...observation.player, onGround: true, ...body } }, { eventSequence: seq });
		sample(1);
		const first = await runtime.execute(call(walk, 'walk'), record);
		const pending = runtime.execute(call({ ...step, after: first.actionId }, 'next', 'turn-2'), record);
		const body = state === 'hit' ? { recentDamage: { source: 'minecraft:arrow' } } : state === 'low health' ? { health: 7 }
			: { threats: [{ type: 'minecraft:blaze', distance: 2, targeting: true, signals: ['imminent'] }] };
		sample(2, body);
		runtime.onActionResult(record, { goalRevision, actionId: first.actionId, eventSequence: 3, state: 'SUCCEEDED', reasonCode: 'ARRIVED' });
		sample(4, body);
		const answer = await pending;
		assert.notEqual(answer.state, 'NOT_STARTED', JSON.stringify(answer));
		assert.deepEqual(sent, ['travel_to', verb]);
	});
}

test('a fight sent while a walk runs is answered at once, never queued behind it', async t => {
	const { sent, record, runtime } = queueHarness(t);
	runtime.updateObservation(record, { ...observation, player: { ...observation.player, onGround: true } }, { eventSequence: 1 });
	const first = await runtime.execute(call(walk, 'walk'), record);
	assert.match(first.step.next, /Plan one/);
	await assert.rejects(runtime.execute(call(help.fight_until, 'fight'), record), { code: 'NATIVE_ACTION_IN_PROGRESS' });
	assert.deepEqual(sent, ['travel_to']);
});

test('a repeating walk named after a dig goes on past its first leg', async t => {
	const { sent, ids, record, runtime } = queueHarness(t);
	const sample = (seq, x) => runtime.updateObservation(record, { ...observation, ready: true, observedAtEpochMs: seq, position: { x, y: 64, z: 0 },
		world: { worldId: 'world', dimension: 'minecraft:overworld' },
		player: { ...observation.player, x, onGround: true } }, { eventSequence: seq });
	const end = (type, seq, x) => {
		runtime.onActionResult(record, { goalRevision, actionId: ids.at(-1), actionType: type, eventSequence: seq, observedAtEpochMs: seq, state: 'SUCCEEDED', reasonCode: 'ARRIVED',
			executionStarted: true, physicalAttempted: true });
		sample(seq + 1, x);
	};
	sample(1, 0);
	const first = await runtime.execute(call(dig, 'dig'), record);
	const pending = runtime.execute(call({ verb: 'travel_to', target: { yaw: -90, distance: 20 }, why: 'Head east.', keepGoing: true, after: first.actionId }, 'walk', 'turn-2'), record);
	end('dig_to', 2, 0);
	assert.equal((await pending).state, 'RUNNING');
	for (let leg = 1; leg <= 3; leg++) {
		end('travel_to', leg * 10, leg * 20);
		for (let i = 0; i < 20; i++) await tick();
	}
	assert.deepEqual(sent, ['dig_to', 'travel_to', 'travel_to', 'travel_to', 'travel_to']);
});

test('a supply trip that takes the place of a named dig runs as far as it does without the switch', async t => {
	const steps = [];
	for (const enabled of [false, true]) {
		enable(t, enabled);
		const sent = [], record = { agentId, goalRevision, currentGoal: 'Get iron.', provider: 'codex', model: 'fixture', reasoningEffort: 'low' };
		let seq = 1, first;
		const o = { ...observation, ready: true, observedAtEpochMs: Date.now(), world: { worldId: 'w', dimension: 'minecraft:overworld' }, position: { x: 0.5, y: 64, z: 0.5 },
			player: { x: 0.5, y: 64, z: 0.5, health: 20, foodLevel: 20, skyOpen: true, onGround: true },
			inventory: { selectedSlot: 0, items: [{ itemId: 'minecraft:stone_pickaxe', slot: 0, count: 1 }] } };
		const runtime = new NativeToolRuntime({ registry: { get: () => record },
			descentStock: () => ({ line: 'usual next step: obtain cooked_beef count 26 before going down (food 0/320 points)', item: 'cooked_beef', count: 26, y: 64, worldId: 'w', deaths: 0 }),
			bridge: { send: async (type, id, payload) => {
				if (type !== 'action_command') return;
				sent.push(payload.actionType);
				if (sent.length > 1) setTimeout(() => runtime.onActionResult(record, { actionId: payload.actionId, goalRevision, state: 'FAILED', reasonCode: 'NO_ROUTE', executionStarted: true, physicalAttempted: true }), 1);
			} },
			requestObservation: async () => ({ observation: { ...o, observedAtEpochMs: Date.now() }, eventSequence: ++seq }) });
		t.after(() => runtime.disposeAll());
		runtime.updateObservation(record, o, { eventSequence: seq });
		first = await runtime.execute(call({ verb: 'travel_to', target: { x: 20, y: 64, z: 0 }, why: 'Reach the hill.' }, 'walk'), record);
		const pending = runtime.execute(call({ verb: 'dig_to', target: { y: -55, heading: 'east' }, why: 'Go down.', after: first.actionId }, 'dig', 'turn-2'), record);
		runtime.onActionResult(record, { actionId: first.actionId, goalRevision, eventSequence: ++seq, state: 'SUCCEEDED', reasonCode: 'ARRIVED' });
		runtime.updateObservation(record, { ...o, observedAtEpochMs: Date.now() }, { eventSequence: ++seq });
		const answer = await pending;
		assert.match(answer.stockedFirst ?? '', /Stock food first/, JSON.stringify(answer).slice(0, 400));
		steps.push(sent);
	}
	assert.ok(steps[0].length > 2, JSON.stringify(steps));
	assert.deepEqual(steps[1], steps[0]);
});

test('waiting for the step before it does not use up the time of the queued call', async t => {
	t.mock.timers.enable({ apis: ['setInterval'] });
	const { sent, record, runtime } = queueHarness(t);
	const sample = seq => runtime.updateObservation(record, { ...observation, player: { ...observation.player, onGround: true } }, { eventSequence: seq });
	sample(1);
	const first = await runtime.execute(call(dig, 'dig'), record);
	let renewed = 0;
	const pending = runtime.execute({ ...call(walk, 'walk'), renewLease: () => { renewed++; } }, record);
	for (let s = 0; s < 60; s += 5) t.mock.timers.tick(5_000);
	assert.equal(renewed, 12);
	runtime.onActionResult(record, { goalRevision, actionId: first.actionId, eventSequence: 2, state: 'SUCCEEDED', reasonCode: 'DIG_GOAL_REACHED' });
	sample(3);
	assert.equal((await pending).state, 'RUNNING');
	assert.equal(renewed, 13, 'its own time starts when the first step ends');
	t.mock.timers.tick(60_000);
	assert.equal(renewed, 13);
	assert.deepEqual(sent, ['dig_to', 'travel_to']);
});

for (const [verb, step] of Object.entries({ ...help, dig_to: { ...dig } })) for (const stop of ['danger', 'stall']) {
	test(`${verb} can be named again after ${stop} cut its wait short, and starts when the walk ends`, async t => {
		const { sent, record, runtime } = queueHarness(t);
		const sample = (seq, body = {}) => runtime.updateObservation(record, { ...observation, player: { ...observation.player, onGround: true, ...body } }, { eventSequence: seq });
		sample(1);
		const first = await runtime.execute(call(walk, 'walk'), record);
		const cut = runtime.execute(call({ ...step, after: first.actionId }, 'cut', 'turn-2'), record);
		await tick();
		if (stop === 'danger') sample(2, { health: 17, recentDamage: { source: 'minecraft:arrow' } });
		runtime.interruptBlockingTool(agentId, stop === 'danger' ? {} : { forkStop: { reasonCode: 'SEARCH_STALLED', message: 'The running step stalled.' } });
		assert.equal((await cut).state, 'NOT_STARTED');
		sample(3);
		const again = runtime.execute(call({ ...step, after: first.actionId }, 'again', 'turn-2'), record);
		await tick();
		runtime.onActionResult(record, { goalRevision, actionId: first.actionId, eventSequence: 4, state: 'SUCCEEDED', reasonCode: 'ARRIVED' });
		sample(5);
		assert.equal((await again).state, 'RUNNING');
		assert.deepEqual(sent, ['travel_to', verb]);
	});
}

test('danger early in a walk only drops what was queued unseen: a step named later waits and starts', async t => {
	const { sent, record, runtime } = queueHarness(t);
	const sample = (seq, body = {}) => runtime.updateObservation(record, { ...observation, player: { ...observation.player, onGround: true, ...body } }, { eventSequence: seq });
	sample(1);
	const first = await runtime.execute(call(walk, 'walk'), record);
	const unseen = runtime.execute(call(dig, 'unseen'), record);
	await tick();
	sample(2, { health: 17, recentDamage: { source: 'minecraft:arrow' } });
	runtime.interruptBlockingTool(agentId);
	assert.equal((await unseen).state, 'NOT_STARTED');
	for (let seq = 3; seq < 10; seq++) sample(seq);
	const refused = await runtime.execute(call(dig, 'unseen-2'), record);
	assert.match(refused.message, new RegExp(`after:${first.actionId}`));
	const named = runtime.execute(call({ ...dig, after: first.actionId }, 'named'), record);
	await tick();
	runtime.onActionResult(record, { goalRevision, actionId: first.actionId, eventSequence: 10, state: 'SUCCEEDED', reasonCode: 'ARRIVED' });
	sample(11);
	assert.equal((await named).state, 'RUNNING');
	assert.deepEqual(sent, ['travel_to', 'dig_to']);
});

test('a hop in the first view after the walk waits for the next view, and a copy of the running dig is refused', async t => {
	const { sent, record, runtime } = queueHarness(t);
	const sample = (seq, body = {}) => runtime.updateObservation(record, { ...observation, player: { ...observation.player, onGround: true, ...body } }, { eventSequence: seq });
	sample(1);
	const first = await runtime.execute(call(walk, 'walk'), record);
	const next = runtime.execute(call({ ...dig, after: first.actionId }, 'dig', 'turn-2'), record);
	await tick();
	runtime.onActionResult(record, { goalRevision, actionId: first.actionId, eventSequence: 2, state: 'SUCCEEDED', reasonCode: 'ARRIVED' });
	sample(3, { onGround: false, fallDistance: 0.4 });
	sample(4);
	assert.equal((await next).state, 'RUNNING');
	assert.match((await runtime.execute(call(dig, 'copy', 'turn-2'), record)).message ?? '', /already runs/);
	assert.deepEqual(sent, ['travel_to', 'dig_to']);
});

test('a fight named on the running walk takes the place of a dig that waits for it', async t => {
	const { sent, record, runtime } = queueHarness(t);
	const sample = seq => runtime.updateObservation(record, { ...observation, player: { ...observation.player, onGround: true } }, { eventSequence: seq });
	sample(1);
	const first = await runtime.execute(call(walk, 'walk'), record);
	const waiting = runtime.execute(call({ ...dig, after: first.actionId }, 'dig', 'turn-2'), record);
	await tick();
	const fight = runtime.execute(call({ ...help.fight_until, after: first.actionId }, 'fight', 'turn-2'), record);
	await tick();
	runtime.onActionResult(record, { goalRevision, actionId: first.actionId, eventSequence: 2, state: 'SUCCEEDED', reasonCode: 'ARRIVED' });
	sample(3);
	assert.equal((await fight).state, 'RUNNING');
	assert.equal((await waiting).state, 'NOT_STARTED');
	assert.deepEqual(sent, ['travel_to', 'fight_until']);
});
