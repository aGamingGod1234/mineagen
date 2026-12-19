import assert from 'node:assert/strict';
import { once, EventEmitter } from 'node:events';
import test from 'node:test';
import { adaptObservation } from '../src/observation-adapter.mjs';
import { buildNativeEventInput } from '../src/wake-input.mjs';
import { NativeToolRuntime } from '../src/native-tool-runtime.mjs';
import { minecraftCapabilities, normalizeMinecraftToolCall, offeredMinecraftTools, PROGRAM_TOOL_NAMES, toolResultContent } from '../src/native-minecraft-tools.mjs';
import { validateProtocolV2Payload } from '../src/protocol-v2.mjs';

const record = { agentId: 'player', provider: 'codex', model: 'test', reasoningEffort: 'low', goalRevision: 1 };
const walk = 'await walkTo({x:2,y:64,z:0}, {tolerance:0.5, sprint:false});';
const look = 'await lookAt({x:1,y:65,z:0});';

function enable(t) {
	const previous = process.env;
	process.env = { ...previous, MINEAGEN_PROGRAM_JAVASCRIPT: 'on', MINEAGEN_PLAN_GOAL_ONLY: 'on' };
	t.after(() => { process.env = previous; });
}

function setup(t, overrides = {}, only = false) {
	enable(t);
	if (only) {
		process.env.MINEAGEN_PROGRAM_JAVASCRIPT = 'off';
		process.env.MINEAGEN_PROGRAM_JAVASCRIPT_ONLY = 'on';
	}
	const events = new EventEmitter();
	const sent = [];
	const samples = [];
	const observation = {
		ready: true, world: { worldId: 'test', dimension: 'minecraft:the_nether', gameTime: 1, dayTime: 1, raining: false, thundering: false },
		position: { x: 0, y: 64, z: 0 }, view: { yaw: 0, pitch: 0 },
		player: { health: 20, foodLevel: 16, air: 300 }, inventory: { items: [], selectedSlot: 0 },
		entities: [], blocks: [], heard: [],
	};
	const runtime = new NativeToolRuntime({
		bridge: { send: async (type, agentId, payload) => {
			if (!['action_command', 'action_cancel'].includes(type)) return;
			const command = validateProtocolV2Payload(type, payload);
			sent.push(command);
			events.emit(type, command);
		} },
		requestObservation: async (_record, { afterEventSequence }) => {
			samples.push(afterEventSequence);
			return { observation: adaptObservation(observation), eventSequence: afterEventSequence + 1 };
		},
		...overrides,
	});
	t.after(() => runtime.disposeAll());
	runtime.updateObservation(record, adaptObservation(observation), { eventSequence: 1 });
	let callId = 0;
	const call = (name, args = {}) => runtime.execute({ agentId: record.agentId, goalRevision: 1, turnId: 'turn', callId: String(++callId),
		tool: normalizeMinecraftToolCall(name, args) }, record);
	const next = async (type = 'action_command') => (await once(events, type, { signal: AbortSignal.timeout(5000) }))[0];
	const finish = (command, state = 'SUCCEEDED', reasonCode = state) => runtime.onActionResult(record, { actionId: command.actionId, goalRevision: 1, state, reasonCode });
	return { runtime, observation, samples, sent, call, next, finish };
}

test('the switch preserves the default and legacy menus, and offers JavaScript alongside all ordinary actions', t => {
	for (const env of [{}, { MINEAGEN_PLAN_GOAL_ONLY: 'on' }, { MINEAGEN_PROGRAM_TOOLS: 'on' }]) {
		assert.equal(JSON.stringify(offeredMinecraftTools(env)), JSON.stringify(offeredMinecraftTools({ ...env, MINEAGEN_PROGRAM_JAVASCRIPT: 'off' })));
	}
	assert.match(offeredMinecraftTools({ MINEAGEN_PROGRAM_TOOLS: 'on' }).find(t => t.name === 'runProgram').description, /ArenaScript/);
	enable(t);
	const tools = offeredMinecraftTools();
	assert.deepEqual(tools.filter(t => !PROGRAM_TOOL_NAMES.includes(t.name) && t.name !== 'capabilities'),
		offeredMinecraftTools({ MINEAGEN_PLAN_GOAL_ONLY: 'on' }).filter(t => t.name !== 'capabilities'));
	assert.doesNotMatch(JSON.stringify(tools), /ArenaScript|standing_order|queueProgram|respondProgram/);
	const program = tools.find(t => t.name === 'runProgram');
	assert.deepEqual(program.inputSchema.required, ['source']);
	assert.equal(program.description, minecraftCapabilities({ section: 'program' }).reference);
	for (const name of ['walkTo', 'dig', 'place', 'lookAt', 'findBlocks', 'attack', 'eat', 'equip']) assert.ok(program.description.includes(name + '('));
	for (const args of [{ noteKey: 'a' }, { standing: { id: 'a' } }, { source: walk, reflexes: [] }]) assert.throws(() => normalizeMinecraftToolCall('runProgram', args));
	for (const tool of ['queueProgram', 'cancelQueuedProgram', 'respondProgram']) assert.throws(() => normalizeMinecraftToolCall(tool, {}), /Unavailable/);
});

test('the player loops over fresh positions, branches on a failed move, and returns its own result', async t => {
	const game = setup(t);
	const pending = game.call('runProgram', { source: `
		let attempts = 0;
		while (position.x < 2 && ++attempts <= 2) {
			const step = ${walk}
			if (step.reasonCode === "BLOCKED") { ${look} }
		}
		return [attempts, bot.position.x];` });
	for (const [index, type] of ['navigate_to', 'look_at', 'navigate_to'].entries()) {
		const command = await game.next();
		assert.equal(command.actionType, type);
		assert.equal(command.provenance.issuer, 'program');
		assert.equal(command.provenance.eventSequence, index + 1);
		if (type === 'navigate_to') assert.equal(command.arguments.tolerance, 0.5);
		if (index === 2) game.observation.position.x = 2;
		if (index === 0) game.finish(command, 'FAILED', 'BLOCKED');
		else game.finish(command);
	}
	const result = await pending;
	assert.equal(result.reasonCode, 'PROGRAM_EXHAUSTED');
	assert.deepEqual(JSON.parse(result.returnJson), [2, 2]);
	assert.deepEqual(game.samples, [1, 2, 3]);
	assert.deepEqual(result.receipts.map(r => r.bodyActionId), game.sent.map(command => command.actionId));
	assert.equal(result.actionsSucceeded, 2);
	assert.equal(result.actionsFailed, 1);
	assert.equal(result.callsFailed, 1);
});

test('a targeted inspection can feed a verified two-step dig, each action counts', async t => {
	const block = { blockId: 'minecraft:nether_gold_ore', x: 1, y: 64, z: 1 };
	const queries = [];
	const game = setup(t, { inspectObservation: async (_record, query) => {
		queries.push(query);
		if (query.section === 'block') return { block };
		return query.section === 'blocks' ? { entries: [block], coverage: { hasMore: false } } : { survey: { blocks: [block] } };
	} });
	// This cell is visible only to focused inspections.
	const pending = game.call('runProgram', { source: `
		const hits = await findBlocks('nether_gold_ore');
		if (coverage.surveyed && hits.length === 1) return await dig(hits[0]);` });
	const lookAt = await game.next();
	assert.equal(lookAt.actionType, 'look_at');
	game.finish(lookAt);
	const dig = await game.next();
	assert.equal(dig.actionType, 'break_block');
	assert.equal(dig.arguments.expectedBlockId, block.blockId);
	game.finish(dig);
	const result = await pending;
	assert.equal(JSON.parse(result.returnJson).state, 'SUCCEEDED');
	assert.deepEqual(queries.map(q => q.section), ['blocks', 'survey', 'block', 'block']);
	assert.equal(result.actions, 2);
	assert.equal(result.calls, 2);
});

for (const trigger of ['danger', 'damage', 'urgent', 'death', 'cancel', 'deadline', 'new goal']) {
	test('a pending program cannot dispatch a second action after ' + trigger, async t => {
		const game = setup(t);
		const handle = await game.call('runProgram', { source: walk + look, background: true });
		const command = await game.next();
		const cancellation = game.next('action_cancel');
		const controls = { goalRevision: 1, programId: handle.programId };
		let stopped;
		switch (trigger) {
			case 'danger': assert.equal(game.runtime.interruptBlockingTool(record.agentId), true); break;
			case 'cancel': stopped = game.call('cancelProgram', controls); break;
			case 'deadline': stopped = game.runtime.expireProgram(record, handle.programId); break;
			case 'new goal': game.runtime.updateObservation({ ...record, goalRevision: 2 }, adaptObservation(game.observation), { eventSequence: 2 }); break;
			default:
				if (trigger === 'damage') game.observation.player.health--;
				if (trigger === 'death') game.observation.ready = false;
				game.runtime.updateObservation(record, adaptObservation(game.observation), { eventSequence: 2, ...(trigger === 'urgent' ? { attention: true, priority: 'urgent' } : {}) });
		}
		assert.equal((await cancellation).actionId, command.actionId);
		assert.equal(game.runtime.bodyBusy(record.agentId), true);
		game.finish(command, 'CANCELLED');
		await new Promise(resolve => setImmediate(resolve));
		const result = await (stopped ?? game.call('programStatus'));
		assert.equal(result.reasonCode, ({ death: 'PLAYER_UNAVAILABLE', cancel: 'MODEL_CANCELLED', deadline: 'PROGRAM_DEADLINE', 'new goal': 'STALE_PLAN' })[trigger] ?? 'DANGER');
		if (trigger === 'damage') assert.equal(result.observation.player.health, 19);
		assert.equal(game.sent.length, 2);
		assert.equal(game.runtime.bodyBusy(record.agentId), false);
	});
}

for (const state of ['CANCELLED', 'SUCCEEDED']) {
	test('danger handback keeps one terminal receipt when a pending action returns ' + state, async t => {
		const game = setup(t);
		const pending = game.call('runProgram', { source: walk + look });
		const command = await game.next();
		const cancellation = game.next('action_cancel');
		game.observation.player.health--;
		game.runtime.updateObservation(record, adaptObservation(game.observation), { eventSequence: 2 });
		await cancellation;
		game.finish(command, state);
		const result = await pending;
		assert.equal(result.reasonCode, 'DANGER');
		assert.equal(result.actionsSucceeded, Number(state === 'SUCCEEDED'));
		assert.equal(result.actionsFailed, Number(state === 'CANCELLED'));
		assert.deepEqual(result.receipts.map(r => [r.bodyActionId, r.state]), [[command.actionId, state]]);
		assert.equal(game.sent.length, 2);
	});
}

test('unavailable fresh samples fail closed', async t => {
	const game = setup(t, { requestObservation: null });
	const result = game.call('runProgram', { source: look + walk });
	game.finish(await game.next());
	assert.equal((await result).reasonCode, 'FRESH_OBSERVATION_REQUIRED');
	assert.equal(game.sent.length, 1);
});

test('an expired read cannot authorize movement after control returns', async t => {
	const read = Promise.withResolvers();
	const started = Promise.withResolvers();
	const game = setup(t, { inspectObservation: () => { started.resolve(); return read.promise; } });
	const pending = game.call('runProgram', { source: "await findBlocks('gold_block');" + walk });
	await started.promise;
	game.runtime.interruptBlockingTool(record.agentId);
	assert.equal((await pending).reasonCode, 'DANGER');
	read.resolve({ entries: [], coverage: { hasMore: false } });
	await new Promise(resolve => setImmediate(resolve));
	assert.equal(game.sent.length, 0);
});

test('the action cap interrupts before the next dispatch', async t => {
	const game = setup(t);
	const pending = game.call('runProgram', { source: look + walk, maxActions: 1 });
	game.finish(await game.next());
	assert.equal((await pending).reasonCode, 'PROGRAM_ACTION_LIMIT');
	assert.equal(game.sent.length, 1);
});


test('an adapted sighting retains its identity and fresh sound facts across a turn', async t => {
	const game = setup(t);
	const uuid = 'aaaaaaaa-1111-2222-3333-bbbbbbbbbbbb';
	game.observation.entities = [{ uuid, type: 'minecraft:blaze', position: { x: 1, y: 64, z: 1 },
		alive: true, perceivedBy: 'sight', distance: 2, health: 8 }];
	game.observation.heard = [{ sound: 'blaze', distance: 2, direction: 'left', elevation: 'level' }];
	const pending = game.call('runProgram', { source: look + `
		if (sounds[0].sound === 'blaze' && entities[0].position.x === 1 && !('health' in entities[0])) {
			return await attack(entities[0]);
		}` });
	game.finish(await game.next());
	const attack = await game.next();
	assert.equal(attack.arguments.targetId, uuid);
	game.finish(attack);
	assert.equal((await pending).actionsSucceeded, 2);
});

test('a blocked journal cannot delay handback or send a cancelled action after recovery', { timeout: 5000 }, async t => {
	const started = Promise.withResolvers();
	const journal = Promise.withResolvers();
	t.after(() => journal.resolve());
	const game = setup(t, { cancelAckTimeoutMs: 50, notebook: {
		writeNote() {}, query() {}, recordReceipt() {},
		recordDispatch() { started.resolve(); return journal.promise; },
		recordNotSent() { return journal.promise; },
	} });
	const pending = game.call('runProgram', { source: walk + look });
	await started.promise;
	game.runtime.interruptBlockingTool(record.agentId);
	const result = await pending;
	assert.equal(result.reasonCode, 'DANGER');
	assert.equal(result.receipts[0].reasonCode, 'CANCELLED_BEFORE_DISPATCH');
	assert.equal(game.runtime.bodyBusy(record.agentId), false);
	journal.resolve();
	await new Promise(resolve => setImmediate(resolve));
	assert.equal(game.sent.length, 0);
});

test('an external cancel with no acknowledgement cannot hang the program or silently free the body', async t => {
	const game = setup(t, { cancelAckTimeoutMs: 50 });
	const pending = game.call('runProgram', { source: walk + look });
	const command = await game.next();
	const keepAlive = setTimeout(() => {}, 3000);
	t.after(() => clearTimeout(keepAlive));
	await assert.rejects(game.call('cancelAction', { actionId: command.actionId, goalRevision: 1 }), { code: 'CANCEL_ACK_TIMEOUT' });
	const outcome = await pending;
	assert.equal(outcome.state, 'UNKNOWN');
	assert.equal(outcome.reasonCode, 'PROGRAM_CANCEL_ACK_TIMEOUT');
	assert.equal(game.runtime.bodyBusy(record.agentId), true);
	assert.equal(game.sent.length, 2);
	game.finish(command, 'CANCELLED');
});

test('danger on an inspection sample interrupts before the next move, even before the publication', async t => {
	const game = setup(t);
	game.observation.incomingProjectiles = [{ damaging: true, new: true }];
	const pending = game.call('runProgram', { source: look + walk });
	game.finish(await game.next());
	const result = await pending;
	assert.equal(result.reasonCode, 'DANGER');
	assert.equal(game.sent.length, 1);
});

test('an urgent publication of an already sampled sequence still cancels its pending action', async t => {
	const game = setup(t);
	const pending = game.call('runProgram', { source: look + walk });
	game.finish(await game.next());
	const move = await game.next();
	const cancellation = game.next('action_cancel');
	game.runtime.updateObservation(record, adaptObservation(game.observation), { eventSequence: 2, priority: 'urgent', attention: true });
	assert.equal((await cancellation).actionId, move.actionId);
	game.finish(move, 'CANCELLED');
	assert.equal((await pending).reasonCode, 'DANGER');
});

test('a long receipt list preserves the program result and failed call count in the player view', () => {
	const program = { engine: 'JavaScript', programId: 'routine', state: 'YIELDED', reasonCode: 'PROGRAM_EXHAUSTED',
		returnJson: JSON.stringify({ found: 3 }), calls: 64, callsFailed: 1, lastFailure: { state: 'FAILED', reasonCode: 'TARGET_NOT_VISIBLE' },
		receipts: Array.from({ length: 64 }, () => ({ actionId: 'a'.repeat(120), bodyActionId: 'b'.repeat(120), actionType: 'look_at', state: 'SUCCEEDED' })) };
	const compact = JSON.parse(toolResultContent(program).contentItems[0].text);
	assert.ok(compact.omittedReceipts > 0);
	assert.deepEqual(compact.returnJson, program.returnJson);
	assert.equal(compact.callsFailed, 1);
	assert.equal(compact.lastFailure.reasonCode, program.lastFailure.reasonCode);
});

test('the model can return arbitrary JSON without it being processed as server facts', async t => {
	const game = setup(t);
	const expected = { player: { effects: [null] }, worldTick: 1 };
	const result = await game.call('runProgram', { source: 'return ' + JSON.stringify(expected) });
	for (const reply of [result, await game.call('programStatus')]) {
		const presented = JSON.parse(toolResultContent({ program: reply }).contentItems[0].text);
		assert.deepEqual(JSON.parse(presented.program.returnJson), expected);
	}
});

test('background handback reports a failed call without a body action and bounds returned JSON', async t => {
	const done = Promise.withResolvers();
	const game = setup(t, { onProgramEvent: (...args) => {
		const event = args.find(row => row?.event === 'program_ended');
		if (event) done.resolve(event);
	} });
	await game.call('runProgram', { source: "await eat('cooked_beef'); return {foundFood:false};", background: true });
	const event = await done.promise;
	const view = event => JSON.parse(buildNativeEventInput(record, event).split('\n').slice(1).join('\n')).program.result;
	const result = view(event);
	assert.equal(result.actions, 0);
	assert.equal(result.calls, 1);
	assert.equal(result.callsFailed, 1);
	assert.equal(result.lastFailure.state, 'FAILED');
	assert.deepEqual(JSON.parse(result.returnJson), { foundFood: false });
	assert.equal(view({ ...event, result: { ...event.result, returnJson: JSON.stringify('x'.repeat(1024)) } }).omittedReturnValue, true);
});

test('JavaScript alone owns movement, keeps reflexes available and hands the body back on damage', async t => {
	const game = setup(t, {}, true);
	assert.equal((await game.call('reflexes', { reflexes: [] })).state, 'REFLEXES');
	assert.equal((await game.call('capabilities')).runtime.reactivePrograms.engine, 'JavaScript');
	assert.throws(() => game.call('moveTo', { x: 2, y: 64, z: 0 }), /Unavailable/);
	const pending = game.call('runProgram', { source: look + walk + look });
	const camera = await game.next();
	assert.equal(camera.actionType, 'look_at');
	game.finish(camera);
	const move = await game.next();
	assert.equal(move.actionType, 'navigate_to');
	assert.equal(move.provenance.issuer, 'program');
	const cancelled = game.next('action_cancel');
	game.observation.player.health--;
	game.runtime.updateObservation(record, adaptObservation(game.observation), { eventSequence: 3 });
	assert.equal((await cancelled).actionId, move.actionId);
	game.finish(move, 'CANCELLED');
	const result = await pending;
	assert.equal(result.reasonCode, 'DANGER');
	assert.equal(result.observation.player.health, 19);
	assert.equal(game.sent.length, 3);
	assert.equal(game.runtime.bodyBusy(record.agentId), false);
});

test('a cached direct move cannot bypass the JavaScript-only menu through the runtime', async t => {
	const stale = normalizeMinecraftToolCall('moveTo', { x: 2, y: 64, z: 0 });
	const game = setup(t, {}, true);
	for (const tool of [stale, { kind: 'observe', step: { verb: 'find' } }, { kind: 'capabilities', section: 'howto', topic: 'shield' }]) {
		await assert.rejects(game.runtime.execute({ agentId: record.agentId, goalRevision: 1,
			turnId: 'turn', callId: 'stale', tool }, record), { code: 'INVALID_NATIVE_TOOL' });
	}
	assert.deepEqual(game.sent, []);
});
