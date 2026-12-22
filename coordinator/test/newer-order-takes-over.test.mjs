import assert from 'node:assert/strict';
import test from 'node:test';
import { randomUUID } from 'node:crypto';
import { setImmediate as tick } from 'node:timers/promises';
import { NativeToolRuntime } from '../src/native-tool-runtime.mjs';
import { normalizeMinecraftToolCall as tool } from '../src/native-minecraft-tools.mjs';

const SWITCH = 'MINEAGEN_ORDERS_NEWER_TAKES_OVER';
process.env[SWITCH] = 'on';

const record = { agentId: 'miner', goalRevision: 1, provider: 'local', model: 'test', reasoningEffort: 'medium' };
const act = (actionType, args) => tool('act', { actionType, arguments: args });
const start = (actionType, args) => tool('startAction', { actionType, arguments: args });
const mob = randomUUID();
const flee = { targetId: mob, distance: 20, timeoutMs: 12_000 }, walk = { x: 40, y: 64, z: 0 };
const shield = { durationMs: 2_000 };

function setup(t, more = {}) {
	let time = 1_000, sequence = 0;
	const commands = [], cancels = [];
	const sample = { ready: true, player: { x: 0, y: 64, z: 0, onGround: true, health: 4, foodLevel: 20, threats: [] }, world: { worldId: 'w', dimension: 'minecraft:overworld' },
		inventory: { items: [] }, blocks: [], ...more };
	const rt = new NativeToolRuntime({ clock: { now: () => time, sleep: ms => new Promise(done => setTimeout(done, ms)), setTimeout, clearTimeout }, registry: { get: () => record },
		requestObservation: async () => ({ observation: sample, eventSequence: ++sequence }),
		bridge: { send(type, _, p) { (type === 'action_command' ? commands : type === 'action_cancel' ? cancels : []).push(p); } } });
	t.after(() => rt.dispose(record.agentId));
	rt.updateObservation(record, sample, { eventSequence: ++sequence });
	const call = (order, more = {}) => rt.execute({ ...record, turnId: 'turn', callId: randomUUID(), tool: order, ...more }, record);
	return { rt, commands, cancels, call, pass: ms => { time += ms; }, finish: (p, state = 'CANCELLED', reasonCode = 'ACTION_CANCELLED') => rt.onActionResult(record, { ...p, state, reasonCode }) };
}
// The AI is called back while it runs from a mob, and told the run goes on.
async function calledBack(h) {
	const running = h.call(act('flee_from', flee));
	await tick();
	h.rt.interruptBlockingTool(record.agentId);
	assert.equal((await running).state, 'RUNNING');
	return h.commands[0];
}

test('at 4 health, a shield order given after the run was reported takes over from it', async t => {
	const h = setup(t), run = await calledBack(h);
	h.pass(3_800);
	const pending = h.call(act('block_with_shield', shield));
	await tick();
	assert.deepEqual(h.cancels.map(p => p.actionId), [run.actionId]);
	assert.equal(h.commands.length, 1, 'the shield waits until Minecraft confirms the run stopped');
	h.finish(run);
	await tick();
	assert.equal(h.commands[1].actionType, 'block_with_shield');
	h.finish(h.commands[1], 'SUCCEEDED', 'OK');
	assert.equal((await pending).replacedAction.actionId, run.actionId);
});

test('a background walk gives way to a step the AI picks later', async t => {
	const h = setup(t);
	const first = await h.call(start('travel_to', walk));
	h.pass(8_000);
	const pending = h.call(tool('do_step', { verb: 'dig_to', target: { y: 30, pattern: 'stairs_down' }, why: 'iron lies below' }));
	await tick();
	h.finish(h.commands[0]);
	const next = await pending;
	assert.equal(h.commands[1].actionType, 'dig_to');
	assert.equal(next.replacedAction.actionId, first.actionId);
});

for (const [name, wait, order] of [
	['a second order written together with the first', 5, start('move_to', { ...walk, tolerance: 1 })],
	['the same order again', 8_000, start('travel_to', walk)],
	['a wait', 8_000, act('wait', { durationMs: 500 })],
	['the same order with its fields in another order', 8_000, start('travel_to', { z: 0, y: 64, x: 40, timeoutMs: 90_000 })],
	['a look and a wait as one sequence', 8_000, tool('sequence', { actions: [{ actionType: 'look_at', arguments: { x: 1, y: 64, z: 1 } }, { actionType: 'wait', arguments: { durationMs: 500 } }] })],
	['a change of tool', 8_000, act('select_tool', { sourceSlot: 9, hotbarSlot: 0, expectedItemId: 'minecraft:stone_pickaxe', minRemainingDurability: 1 })],
]) test(name + ' leaves the running walk alone', async t => {
	const h = setup(t);
	await h.call(start('travel_to', walk));
	h.pass(wait);
	await assert.rejects(h.call(order), { code: 'NATIVE_ACTION_IN_PROGRESS' });
	assert.equal(h.cancels.length, 0);
});

for (const [name, wake] of [
	['comes up while the old order stops', (h, step) => step === 'stopping' && h.rt.interruptBlockingTool(record.agentId)],
	['was waiting for the next call', (h, step) => step === 'before' && h.rt.interruptBlockingTool(record.agentId, { armNext: true })],
]) test('the new order is still given when danger ' + name, async t => {
	const h = setup(t), run = await calledBack(h);
	h.pass(3_800);
	wake(h, 'before');
	const pending = h.call(act('block_with_shield', shield));
	await tick();
	wake(h, 'stopping');
	await tick();
	h.finish(run);
	await tick();
	assert.equal(h.commands[1]?.actionType, 'block_with_shield');
	const told = await Promise.race([pending, new Promise(done => setTimeout(done, 100, null))]);
	assert.equal(told?.state, 'RUNNING', 'the AI hears of the danger while its shield is still up');
	assert.equal(told.replacedAction.actionId, run.actionId);
	h.finish(h.commands[1], 'SUCCEEDED', 'OK');
});

const LOGS = [{ itemId: 'minecraft:oak_log', count: 8, slot: 3 }], ORE = [{ blockId: 'minecraft:iron_ore', x: 3, y: 64, z: 0, distance: 3, visible: true }];
for (const [name, order] of [
	['gather logs that are in the bag', tool('gather', { itemId: 'minecraft:oak_log', count: 4 })],
	['get logs that are in the bag', tool('do_step', { verb: 'obtain', target: { item: 'oak_log', count: 4 }, why: 'wood for tools' })],
	['find an ore that is in view', tool('do_step', { verb: 'find', target: { block: 'iron_ore', timeoutMs: 60_000 }, why: 'need iron' })],
]) test('an order that needs no movement leaves the running walk alone: ' + name, async t => {
	const h = setup(t, { player: { x: 0, y: 64, z: 0, onGround: true, health: 20, foodLevel: 20, threats: [] }, inventory: { items: LOGS }, blocks: ORE });
	await h.call(start('travel_to', walk));
	h.pass(8_000);
	assert.equal((await h.call(order)).state, 'SUCCEEDED');
	assert.equal(h.cancels.length, 0);
});

test('danger the AI heard of while the orders swap does not cut the order after', async t => {
	const h = setup(t);
	await h.call(start('travel_to', walk));
	h.pass(8_000);
	const pending = h.call(start('move_to', { ...walk, tolerance: 1 }));
	await tick();
	h.rt.interruptBlockingTool(record.agentId, { armNext: true });
	h.rt.disarmBlockingInterrupt(record.agentId);
	h.finish(h.commands[0]);
	await pending;
	h.finish(h.commands[1], 'SUCCEEDED', 'ARRIVED');
	const next = h.call(act('block_with_shield', shield));
	const early = await Promise.race([next, new Promise(done => setTimeout(done, 50, null))]);
	assert.equal(early, null, 'the shield is not cut short');
	h.finish(h.commands[2], 'SUCCEEDED', 'OK');
	assert.equal((await next).state, 'SUCCEEDED');
});

test('danger during the swap lets a sequence make its first move, then calls the AI back', async t => {
	const order = tool('sequence', { actions: [{ actionType: 'look_at', arguments: { x: 1, y: 64, z: 1 } }, { actionType: 'move_to', arguments: { x: 5, y: 64, z: 0, tolerance: 1 } }] });
	const h = setup(t, { player: { x: 0, y: 64, z: 0, onGround: true, health: 20, foodLevel: 20, threats: [] }, blocks: [{ blockId: 'minecraft:oak_log', x: 6, y: 64, z: 0, distance: 6, visible: true }] });
	await h.call(start('travel_to', walk));
	h.pass(8_000);
	const pending = h.call(order);
	await tick();
	h.rt.interruptBlockingTool(record.agentId);
	h.finish(h.commands[0]);
	let ended = null;
	void pending.then(value => { ended = value; }, error => { ended = error; });
	for (let seen = 1, spins = 0; ended === null && spins < 200; spins++) {
		await new Promise(done => setTimeout(done, 5));
		// Camera turns end at once; the first move goes on.
		for (; seen < h.commands.length; seen++) if (['control', 'look_at', 'select_tool'].includes(h.commands[seen].actionType)) h.finish(h.commands[seen], 'SUCCEEDED', 'OK');
	}
	const moves = h.commands.slice(1).filter(p => !['control', 'look_at', 'select_tool'].includes(p.actionType));
	assert.equal(moves.length, 1, JSON.stringify([ended, h.commands.map(p => p.actionType)]));
	assert.ok(ended !== null && !(ended instanceof Error), String(ended));
});

test('a wake owed to a start that did not wait goes to the next order that does', async t => {
	const h = setup(t);
	await h.call(start('travel_to', walk));
	h.pass(8_000);
	const pending = h.call(start('move_to', { ...walk, tolerance: 1 }));
	await tick();
	h.rt.interruptBlockingTool(record.agentId, { armNext: true });
	h.finish(h.commands[0]);
	assert.equal((await pending).state, 'RUNNING');
	h.finish(h.commands[1], 'SUCCEEDED', 'ARRIVED');
	const next = h.call(act('block_with_shield', shield));
	await tick();
	assert.equal((await next).state, 'RUNNING');
});

test('an order held up by a slow read in the same message is not a newer one', async t => {
	const h = setup(t), written = performance.now();
	await h.call(start('travel_to', walk));
	await new Promise(done => setTimeout(done, 30));
	h.pass(1_020);
	await assert.rejects(h.call(start('move_to', { ...walk, tolerance: 1 }), { requestArrivedAt: written - 1_000 }), { code: 'NATIVE_ACTION_IN_PROGRESS' });
	assert.equal(h.cancels.length, 0);
});

test('a blaze fight counting rods for us is not restarted when the AI repeats it', async t => {
	const h = setup(t), fight = { targetId: mob, desiredRange: 2.5, fleeAtHealth: 8, timeoutMs: 30_000, single: true };
	await h.call(start('fight_target', fight));
	h.pass(8_000);
	await assert.rejects(h.call(start('fight_target', fight)), { code: 'NATIVE_ACTION_IN_PROGRESS' });
	assert.equal(h.cancels.length, 0);
});

const steps = (...actions) => tool('sequence', { actions: actions.map(([actionType, args]) => ({ actionType, arguments: args })) });
const RUN = ['travel_to', walk], BLOCK = ['block_with_shield', shield], AWAY = ['move_to', { ...walk, tolerance: 1 }];
for (const [name, order, takesOver] of [
	['the same list again', steps(RUN, BLOCK), false],
	['the same list with another time limit', steps(['travel_to', { ...walk, timeoutMs: 90_000 }], BLOCK), false],
	['the step that runs, alone', act(...RUN), false],
	['its later step, alone', act(...BLOCK), true],
	['a list with another later step', steps(RUN, AWAY), true],
]) test(`while the first step of a list runs, ${name} ${takesOver ? 'takes over' : 'leaves it alone'}`, async t => {
	const h = setup(t), first = h.call(steps(RUN, BLOCK));
	await tick();
	h.rt.interruptBlockingTool(record.agentId);
	const told = await first;
	assert.equal(told.state, 'RUNNING');
	h.pass(3_800);
	const next = h.call(order);
	if (!takesOver) {
		await assert.rejects(next, { code: 'NATIVE_ACTION_IN_PROGRESS' });
		assert.equal(h.cancels.length, 0);
		return;
	}
	next.catch(() => {});
	await tick();
	assert.deepEqual(h.cancels.map(p => p.actionId), [told.actionId]);
	h.finish(h.commands[0]);
	await tick();
	assert.equal(h.commands[1].actionType, order.kind === 'sequence' ? 'travel_to' : 'block_with_shield');
});

test('with the switch off the new order is thrown back and the walk goes on', async t => {
	process.env[SWITCH] = 'off';
	t.after(() => { process.env[SWITCH] = 'on'; });
	const h = setup(t);
	await h.call(start('travel_to', walk));
	h.pass(8_000);
	await assert.rejects(h.call(tool('do_step', { verb: 'dig_to', target: { y: 30, pattern: 'stairs_down' }, why: 'iron lies below' })), { code: 'NATIVE_ACTION_IN_PROGRESS' });
	assert.equal(h.cancels.length, 0);
	assert.equal(h.commands.length, 1);
});
