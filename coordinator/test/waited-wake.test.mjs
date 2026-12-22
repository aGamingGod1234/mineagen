import assert from 'node:assert/strict';
import test from 'node:test';
import { AgentRegistry } from '../src/agent-registry.mjs';
import { waitedWakeEvents, withWaitedSightings } from '../src/native-wake-events.mjs';
import { FakePlanner, eventually, factToWireObservation, start } from './fixtures/dynamic-main-fixture.mjs';

const result = (actionId, state, reasonCode) => ({ present: true, actionId, actionType: 'travel_to', state, reasonCode, message: `${reasonCode} for ${actionId}` });

/** Turn one is still running when `wake` arrives and cannot be steered; the bot then reaches `now`. Returns turn two's facts. */
async function toldAfterWaiting(t, wake, now) {
	const planner = new FakePlanner(new AgentRegistry());
	let finishTurn;
	const turnGate = new Promise((resolve) => { finishTurn = resolve; });
	planner.requestNativeTurn = async (request) => { planner.requests.push(request); if (planner.requests.length === 1) await turnGate; return { toolCalls: 1 }; };
	planner.steerNativeTurn = async () => { throw Object.assign(new Error('no steer now'), { code: 'TURN_NOT_ACTIVE' }); };
	const run = await start({ registry: planner.registry, planner, config: { bridge: { port: 25570, secret: 's'.repeat(32) }, codex: { controlProtocol: 'native_tools' } } });
	t.after(async () => { finishTurn(); await run.coordinator.stop(); });
	const observe = (eventSequence, { x, yaw = 0, health = 20, lastResult = { present: false }, facts = ['inventory'], ...rest }, kind) => run.bridge.emit('observation', { agentId: 'agent-a', payload: {
		...factToWireObservation({ player: { x, yaw, health } }, 1, eventSequence, kind === 'news', 1_000 * eventSequence, facts), lastResult, ...rest, ...(kind === 'sample' ? { sampleOnly: true } : {}),
	} });
	run.bridge.emit('goal_control', { agentId: 'agent-a', payload: { operation: 'start', goalRevision: 1, goal: 'Survive.' } });
	observe(1, { x: 0 }, 'routine');
	await eventually(() => planner.requests.length === 1);
	const settle = async () => { for (let index = 0; index < 20; index += 1) await new Promise((resolve) => setImmediate(resolve)); };
	observe(2, wake, 'news');
	await settle();
	observe(3, now, 'sample');
	await settle();
	finishTurn();
	await eventually(() => planner.requests.length === 2);
	const { input } = planner.requests[1];
	return JSON.parse(input.slice(input.indexOf('\n') + 1).split('\nYour previous turn')[0]);
}

test('a wake that waited behind a long turn tells where the bot is now', async (t) => {
	const told = await toldAfterWaiting(t, { x: 0 }, { x: 90 });
	assert.equal(told.observation.player.x, 90);
	assert.equal(told.eventSequence, 3);
});

for (const [state, reason] of [['FAILED', 'NO_PATH'], ['SUCCEEDED', 'ARRIVED']]) {
	test(`an order that ${state} before the wake waited is still told once the bot has moved on`, async (t) => {
		const told = await toldAfterWaiting(t, { x: 0, lastResult: result('first', state, reason) }, { x: 90, lastResult: result('second', 'SUCCEEDED', 'ARRIVED') });
		assert.equal(told.observation.player.x, 90);
		const earlier = told.mergedEvents?.filter((event) => JSON.stringify(event.observation?.lastResult ?? '').includes(reason));
		assert.equal(earlier?.length, 1, JSON.stringify(told.mergedEvents));
		assert.doesNotMatch(JSON.stringify(told.mergedEvents), /"x":0/, 'the old place is not told');
	});
}

test('a hit taken before the wake waited keeps its own facts beside the place of now', async (t) => {
	const told = await toldAfterWaiting(t, { x: 0, health: 9 }, { x: 90, health: 9 });
	assert.equal(told.observation.player.x, 90);
	assert.ok(told.mergedEvents.some((event) => event.trigger === 'damage' && JSON.stringify(event).includes('"health":')), JSON.stringify(told.mergedEvents));
});

test('a result the newest observation still carries is not told twice', () => {
	const last = result('same', 'SUCCEEDED', 'ARRIVED');
	const request = { trigger: 'observation', nativeEvent: { event: 'observation', observation: { lastResult: last } } };
	assert.deepEqual(waitedWakeEvents(request, last), []);
	assert.equal(waitedWakeEvents(request, undefined).length, 1);
});

test('a structure seen before the wake waited is still named, with its distance and bearing from now', async (t) => {
	const structures = [{ structure: 'fortress', size: 2, x: 40, y: 64, z: 0, distance: 40, bearing: -90, new: true }];
	const told = await toldAfterWaiting(t, { x: 0, facts: ['sighted'], sighted: { structures } }, { x: 90, sighted: {} });
	assert.equal(told.trigger, 'structure_sighted');
	const [row] = told.observation.sighted.structures;
	assert.equal(row.structure, 'fortress');
	assert.ok(Math.abs(row.distance - 50) <= 1 && Math.abs(row.bearing - 90) <= 2, JSON.stringify(row));
});

test('a structure still in view is not listed twice', () => {
	const row = (x) => ({ structure: 'village', x, y: 64, z: 0 });
	const newest = { player: { x: 0, y: 64, z: 0, yaw: 0 }, sighted: { structures: [row(20)] } };
	assert.equal(withWaitedSightings(newest, { trigger: 'structure_sighted', observation: { sighted: { structures: [row(28)] } } }), newest);
	assert.equal(withWaitedSightings(newest, { trigger: 'structure_sighted', observation: { sighted: { structures: [row(400)] } } }).sighted.structures.length, 2);
	assert.equal(withWaitedSightings({ ...newest, world: { dimension: 'minecraft:the_nether' } },
		{ trigger: 'structure_sighted', observation: { world: { dimension: 'minecraft:overworld' }, sighted: { structures: [row(400)] } } }).sighted.structures.length, 1);
});

test('a tool that broke is told once, with an order result only if the bot has moved on', () => {
	const toolBroke = { itemId: 'minecraft:iron_pickaxe', spares: 0 };
	for (const state of ['SUCCEEDED', 'FAILED']) {
		const last = result('same', state, 'DONE'), old = { player: { x: 0 }, toolBroke, lastResult: last };
		const request = { trigger: 'tool_broke', nativeEvent: { event: 'observation', trigger: 'tool_broke', observation: old } };
		assert.deepEqual(waitedWakeEvents(request, last).map((event) => event.observation), [{ toolBroke }]);
		assert.deepEqual(waitedWakeEvents(request, undefined).map((event) => event.observation), [{ lastResult: last, toolBroke }]);
	}
});

test('a finished program or job is told by the wake alone, not again as history', () => {
	const last = result('same', 'FAILED', 'NO_PATH');
	for (const event of ['program_ended', 'skill_job_ended']) {
		const request = { trigger: event, nativeEvent: { event, result: { state: 'FAILED' }, observation: { player: { x: 0 }, lastResult: last } } };
		assert.deepEqual(waitedWakeEvents(request, last), []);
		const [entry, ...more] = waitedWakeEvents(request, undefined);
		assert.deepEqual([entry.event, entry.observation, more], ['observation', { lastResult: last }, []]);
	}
});
