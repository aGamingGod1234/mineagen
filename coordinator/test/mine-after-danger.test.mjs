import assert from 'node:assert/strict';
import test from 'node:test';
import { AgentRegistry } from '../src/agent-registry.mjs';
import { normalizeMinecraftToolCall } from '../src/native-minecraft-tools.mjs';
import { FakePlanner, RecordingGoalSupervisor, eventually, factToWireObservation, start } from './fixtures/dynamic-main-fixture.mjs';

const agentId = 'agent-a';
const ore = { x: 4, y: 81, z: 0, blockId: 'minecraft:iron_ore' };
const mine = { verb: 'mine', target: { x: 4, y: 81, z: 0, maxBlocks: 2 }, why: 'Collect raw iron', until: 'has:minecraft:raw_iron*2' };
const creeper = { type: 'minecraft:creeper', uuid: '22222222-2222-2222-2222-222222222222',
	distance: 2.6, bearing: 55, targeting: true, lineOfSight: true, visible: true, swelling: true, signals: ['creeper_close', 'imminent', 'swelling'] };

async function game(t, { goal = 'Collect three raw iron.', choose = false, dependent = false } = {}) {
	const registry = new AgentRegistry(), planner = new FakePlanner(registry);
	const inputs = [], calls = [], events = [];
	planner.requestNativeTurn = async request => {
		const [heading, text] = request.input.split('\n');
		const body = JSON.parse(text);
		inputs.push({ heading, ...body });
		const n = inputs.length;
		if (n === 1 || (choose && body.orderRecovery?.outcomes.some(o => o.reconsider))) {
			const tool = normalizeMinecraftToolCall('do_step', mine);
			calls.push(await request.executeTool({ agentId, goalRevision: 1, turnId: 'turn-' + n, callId: 'call-' + n, tool }));
			return { toolCalls: 1 };
		}
		if (dependent && body.orderRecovery?.outcomes.some(o => o.reconsider)) {
			const tool = normalizeMinecraftToolCall('do_step', { verb: 'travel_to', target: { x: 10, z: 0 }, why: 'Continue the trip', after: calls[0].actionId });
			calls.push(await request.executeTool({ agentId, goalRevision: 1, turnId: 'late', callId: 'walk', tool }));
			return { toolCalls: 1 };
		}
		return { toolCalls: 0 };
	};
	const { coordinator, bridge } = await start({ registry, planner, orderRecovery: true, goalSupervisor: new RecordingGoalSupervisor(),
		traceWriter: { write(event, fields) { events.push({ event, ...fields }); } },
		config: { bridge: { port: 25570, secret: 's'.repeat(32) }, codex: { controlProtocol: 'native_tools' } } });
	t.after(() => coordinator.stop());
	const commands = () => bridge.sent.filter(row => row.type === 'action_command');
	let sequence = 0, lastResult;
	const observe = async ({ threat = false, fleeing = false, visible = true, held = 0, revision = 1 } = {}) => {
		const before = events.filter(e => e.event === 'native_turn_completed').length;
		const items = [{ itemId: 'minecraft:stone_pickaxe', count: 1, slot: 0 }];
		if (held) items.push({ itemId: 'minecraft:raw_iron', count: held, slot: 1 });
		const payload = factToWireObservation({ player: { x: 1, y: 80, z: 0 }, inventory: { items },
			blocks: visible ? [ore] : [], world: { worldId: 'world', dimension: 'minecraft:overworld', gameTime: sequence + 1, dayTime: 1000, raining: false, thundering: false } },
			revision, ++sequence, true, 1000 + sequence * 100, threat ? ['threats.' + creeper.uuid + '.targeting'] : ['blocks']);
		payload.reflexes = { revision: 1, rules: [], events: [], firing: fleeing ? { id: 'default-creeper', ms: 250 } : null };
		if (threat) Object.assign(payload, { trigger: 'threat', threats: { entries: [creeper] } });
		if (calls.length && !lastResult && revision === 1) payload.currentAction = { active: true, actionId: calls[0].actionId, actionType: 'mine_vein' };
		if (lastResult && revision === 1) payload.lastResult = lastResult;
		bridge.emit('observation', { agentId, payload });
		await eventually(() => events.filter(e => e.event === 'native_turn_completed').length > before);
		return inputs.at(-1);
	};
	const end = async (reasonCode = 'HOSTILE_NEAR') => {
		lastResult = { present: true, actionId: calls[0].actionId, state: 'FAILED', actionType: 'mine_vein', reasonCode, message: 'Mining stopped' };
		bridge.emit('action_result', { agentId, payload: { ...lastResult, goalRevision: 1, eventSequence: ++sequence, observedAtEpochMs: 1000 + sequence * 100,
			executionStarted: true, physicalAttempted: true } });
		await eventually(() => events.some(e => e.event === 'order_recovery_ended'));
	};
	bridge.emit('goal_control', { agentId, payload: { operation: 'start', goalRevision: 1, goal } });
	await observe();
	assert.equal(calls[0].state, 'RUNNING');
	assert.equal(commands().length, 1);
	return { observe, end, commands, inputs, calls, bridge };
}

test('an imminent creeper leaves the iron on the map without calling it ready to mine', async t => {
	const { observe, commands } = await game(t);
	const warning = await observe({ threat: true });
	assert.match(warning.heading, /flee_from/);
	assert.match(warning.now.known, /iron_ore/);
	assert.match(warning.now.intent, /mine/);
	assert.doesNotMatch(warning.now.options ?? '', /ready: .*do_step mine/);
	assert.equal(commands().length, 1);
});

test('a lost sighting while still fleeing leaves the mining shortage owed to the next quiet turn', async t => {
	const { observe, end, commands, calls } = await game(t);
	await observe({ threat: true });
	await end();
	const escaping = await observe({ fleeing: true, visible: false });
	const quiet = await observe({ visible: false });
	assert.equal(escaping.observation.lastResult.reasonCode, 'HOSTILE_NEAR');
	assert.doesNotMatch(escaping.heading, /Make progress now/);
	assert.match(escaping.heading, /reflex/i);
	assert.equal(escaping.orderRecovery?.outcomes.some(row => row.reconsider) ?? false, false);
	const [row] = quiet.orderRecovery.outcomes;
	assert.equal(row.actionId, calls[0].actionId);
	assert.deepEqual(row.inventory, { status: 'short', item: 'minecraft:raw_iron', held: 0, asked: 2 });
	assert.equal(row.reconsider, true);
	assert.equal(row.suggestedStep, undefined);
	assert.equal(commands().length, 1);
});

test('remembered ore behind the player after a retreat requires a fresh sighting for immediate mining advice', async t => {
	const { observe, end, commands, inputs } = await game(t, { goal: 'Beat Minecraft and kill the Ender Dragon.' });
	assert.match(inputs[0].now.options, /ready: do_step mine/);
	await observe({ threat: true });
	await end('NOTHING_MINED');
	const quiet = await observe({ visible: false });
	assert.match(quiet.now.known, /iron_ore/);
	assert.doesNotMatch(quiet.now.options ?? '', /ready: do_step mine/);
	const visible = await observe();
	assert.match(visible.now.options, /ready: do_step mine/);
	assert.equal(commands().length, 1);
});

test('a fresh, explicit planner decision after the retreat can send a new mining action', async t => {
	const { observe, end, calls, commands } = await game(t, { choose: true });
	await observe({ threat: true });
	await end();
	await observe({ threat: true });
	assert.equal(commands().length, 1);
	await observe();
	assert.equal(commands().length, 2);
	assert.equal(calls[1].state, 'RUNNING');
	assert.notEqual(calls[0].actionId, calls[1].actionId);
	assert.equal(commands()[1].payload.provenance.issuer, 'model');
});

test('a walk conditional on the failed mining command stays unstarted after the retreat', async t => {
	const { observe, end, calls, commands } = await game(t, { dependent: true });
	await observe({ threat: true });
	await end();
	await observe();
	assert.equal(calls[1].state, 'NOT_STARTED');
	assert.equal(commands().length, 1);
});

test('a satisfied bag or a different task retires the old mining shortage', async t => {
	for (const replace of [true, false]) {
		const { observe, end, commands, bridge } = await game(t);
		await observe({ threat: true });
		await end();
		if (replace) bridge.emit('goal_control', { agentId, payload: { operation: 'replace', goalRevision: 2, goal: 'Stay here.' } });
		const quiet = await observe(replace ? { revision: 2 } : { held: 2 });
		assert.equal(quiet.orderRecovery?.outcomes.some(row => row.reconsider) ?? false, false);
		assert.equal(commands().length, 1);
	}
});
