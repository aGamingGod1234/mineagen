import assert from 'node:assert/strict';
import test from 'node:test';
import { AgentRegistry } from '../src/agent-registry.mjs';
import { normalizeMinecraftToolCall } from '../src/native-minecraft-tools.mjs';
import { ANSWER_S, BODY_RISE_S, dipCallAir, keepOre, orderDip, withOreSeen } from '../src/order-stops.mjs';
import { classifyObservationTrigger } from '../src/observation-facts.mjs';
import { FakePlanner, eventually, factToWireObservation, immutableGoalSpec, start } from './fixtures/dynamic-main-fixture.mjs';

// The two stops an obtain no longer takes while it works toward the AI's own item (order-stops.mjs): useful ore in
// reach, and a dip with breath to spare. Both switches are off by default.

const ORE = 'MINEAGEN_SKILLS_ORDER_KEEPS_ORE', DIP = 'MINEAGEN_SKILLS_ORDER_KEEPS_DIP';
async function withSwitch(name, body) {
	const before = process.env[name];
	process.env[name] = 'on';
	try { return await body(); } finally { if (before === undefined) delete process.env[name]; else process.env[name] = before; }
}
const settle = async () => { for (let index = 0; index < 8; index += 1) await new Promise((resolve) => setImmediate(resolve)); };
const CONFIG = { bridge: { port: 25570, secret: 's'.repeat(32) },
	codex: { controlProtocol: 'native_tools', launchProfile: { agentId: 'coordinator', model: 'gpt-5.6-sol', reasoningEffort: 'high', serviceTier: 'fast' } } };
const SWIM = { x: 0.5, y: 66.75, z: 0.5, distance: 1, kind: 'surface', direction: 'up', seconds: 0.5 };
const IRON = { x: 9, y: 64, z: 0, distance: 9, bearing: 0, blockId: 'minecraft:iron_ore', visible: 2 };
const LOGS = [{ blockId: 'minecraft:oak_log', x: 7, y: 64, z: 7 }, { blockId: 'minecraft:oak_log', x: 7, y: 65, z: 7 }];
const ZOMBIE = '11111111-1111-1111-1111-111111111111';

// --- The rule on its own.

const order = () => ({ ownOrder: true });
const dip = (airSecondsLeft, extra = {}) => ({ underWater: true, air: Math.round(airSecondsLeft * 20), airSecondsLeft, breathable: SWIM, ...extra });
const raised = (facts = ['player.air']) => ({ attention: true, changedFacts: facts });
const quiet = { attention: false, changedFacts: [], sampleOnly: true };

test('the call point leaves the AI its answer and the swim before the body rises by itself', () => {
	assert.equal(dipCallAir(dip(15)), BODY_RISE_S + ANSWER_S + 0.5);
	assert.equal(dipCallAir(dip(15, { breathable: { ...SWIM, seconds: 4 } })), 15, 'air 8 blocks off: a full breath is no surplus');
	assert.equal(dipCallAir(dip(15, { breathable: null })), 13, 'no air seen: the swim is reckoned at 2 s');
});

test('off, for the kit trip and for a call that is no order, the sample is left as it came', async () => {
	const payload = raised();
	assert.equal(orderDip(payload, dip(14.9), order()).payload, payload, 'off by default');
	await withSwitch(DIP, () => {
		assert.equal(orderDip(payload, dip(14.9), { ownOrder: false }).payload, payload, 'the kit trip');
		assert.equal(orderDip(payload, dip(14.9), undefined).payload, payload, 'no order runs');
		const { airSecondsLeft: _air, ...unknown } = dip(14.9);
		assert.equal(orderDip(payload, unknown, order()).payload, payload, 'air not known');
	});
});

test('a held dip raises its air fact from the call point until the order is stopped, on samples that carry none', () => withSwitch(DIP, () => {
	const run = order();
	const held = orderDip(raised(), dip(14.9), run);
	assert.deepEqual(held, { payload: { attention: false, changedFacts: [] }, held: true });
	assert.equal(orderDip(quiet, dip(12), run).payload, quiet);
	const called = orderDip(quiet, dip(11.4), run);
	assert.deepEqual(called, { payload: { attention: true, changedFacts: ['player.air'] }, held: false });
	assert.equal(classifyObservationTrigger(called.payload, { player: dip(11.4) }).trigger, 'drowning');
	assert.deepEqual(orderDip(quiet, dip(11), run).payload.changedFacts, ['player.air'], 'owed until the order is really stopped');
	const mob = { attention: true, changedFacts: ['threats.x.targeting'] };
	assert.deepEqual(orderDip(mob, dip(10.5), run).payload.changedFacts, ['threats.x.targeting', 'player.air']);
	const warning = raised();
	assert.equal(orderDip(warning, dip(7.5), run).payload, warning, "the server's own later warnings pass");
	assert.equal(orderDip(warning, dip(3), run).payload, warning);
	run.interruptedBy = 'danger';
	assert.equal(orderDip(quiet, dip(2.5), run).payload, quiet, 'stopped: nothing is owed');
}));

test('a held dip still under water in the kit trip is called at once; a sample without the player changes nothing', () => withSwitch(DIP, () => {
	const run = order();
	orderDip(raised(), dip(14.9), run);
	assert.equal(orderDip(quiet, undefined, run).payload, quiet);
	assert.equal(run.dipHeld, true, 'the call is still owed');
	run.ownOrder = false;
	assert.deepEqual(orderDip(quiet, dip(13), run).payload.changedFacts, ['player.air']);
	orderDip(quiet, { underWater: false, air: 300 }, run);
	assert.equal(orderDip(quiet, dip(13), run).payload, quiet, 'out and under again: the server raises that dip itself');
}));

test('a breath ends the held dip: the next one is judged afresh', () => withSwitch(DIP, () => {
	const run = order();
	orderDip(raised(), dip(14.9), run);
	orderDip(quiet, { underWater: false, air: 300 }, run);
	assert.equal(orderDip(quiet, dip(11), run).payload, quiet, 'nothing owed from the first dip');
	const short = raised();
	assert.equal(orderDip(short, dip(9), run).payload, short, 'back under with 9 s of air ends the order at once');
}));

test('another danger in the sample of a held dip keeps its own wake', () => withSwitch(DIP, () => {
	for (const [fact, player, trigger] of [['threats.x.targeting', {}, 'threat'], ['player.health', {}, 'damage'], ['player.inLava', { inLava: true }, 'lava'],
		['player.onFire', { onFire: true }, 'fire'], ['player.fallDistance', {}, 'fall'], ['player.suffocating', {}, 'suffocation'], ['player.clouds', {}, 'cloud'],
		['survival.low_health_no_food', {}, 'low_health']]) {
		const player_ = dip(14.9, player);
		const { payload, held } = orderDip(raised(['player.air', fact]), player_, order());
		assert.equal(held, true);
		assert.deepEqual(classifyObservationTrigger(payload, { player: player_ }), { attention: true, priority: 'urgent', trigger }, fact);
	}
}));

test('ore is kept for an order of the AI only, once per vein, and told if it is still there and needed', async () => {
	const far = { ...IRON, x: 40 }, coal = { ...IRON, blockId: 'minecraft:coal_ore' }, needs = () => ['iron'];
	const lead = (row) => ({ row, resource: row === coal ? 'coal' : 'iron' });
	assert.equal(keepOre(order(), lead(IRON), needs), false, 'off by default');
	const run = order();
	await withSwitch(ORE, () => {
		assert.equal(keepOre({ ownOrder: false }, lead(IRON), needs), false, 'the kit trip');
		assert.equal(keepOre(undefined, lead(IRON), needs), false);
		assert.equal(keepOre(run, undefined, needs), false);
		for (const row of [far, IRON, { ...IRON, x: 10 }, coal]) assert.equal(keepOre(run, lead(row), needs), true);
	});
	assert.equal(run.oreSeen.length, 3, 'iron at 9 and 10 is one vein');
	const known = [{ id: 'minecraft:iron_ore', x: 9, y: 64, z: 0, distance: 4 }, { id: 'minecraft:coal_ore', x: 9, y: 64, z: 0, distance: 4 }];
	const items = [{ itemId: 'minecraft:stone_pickaxe', count: 1 }];
	const result = withOreSeen({ state: 'SUCCEEDED', message: 'Obtained x' }, run, { known, items, needed: (blockId) => blockId.includes('iron') });
	assert.equal(result.message, 'Obtained x. Useful ore passed on the way and left there: iron_ore x2 @9,64,0, 4 from you, iron still needed, '
		+ 'your pickaxe mines it (travel_to @x,y,z then do_step mine @x,y,z)', 'the far vein is gone (mined or forgotten), coal is not needed now');
	const plain = { state: 'SUCCEEDED', message: 'Obtained x' };
	assert.equal(withOreSeen(plain, run, { known: [], needed: () => true }), plain);
	const broke = withOreSeen(plain, run, { known, items: [{ itemId: 'minecraft:wooden_pickaxe', count: 1 }], needed: (blockId) => blockId.includes('iron') }).message;
	assert.match(broke, /iron still needed, no pickaxe you carry mines it$/, 'the stone pickaxe broke since');
	// Two veins within 8 blocks of one remembered block: that spot is told once.
	const pair = { oreSeen: [lead(IRON), lead({ ...IRON, x: 18 })] };
	assert.equal(withOreSeen(plain, pair, { known: [{ id: 'minecraft:iron_ore', x: 13, y: 64, z: 0, distance: 4 }], items }).message.match(/@13,64,0/g).length, 1);
});

test('ore this order could not reach is not told as left there; ore missed for another reason still is', () => {
	const plain = { state: 'SUCCEEDED', message: 'Obtained x' };
	const run = (oreMissed) => ({ oreSeen: [{ row: IRON, resource: 'iron' }], oreMissed });
	const vein = [{ id: 'minecraft:iron_ore', x: 9, y: 64, z: 0, distance: 4 }, { id: 'minecraft:iron_ore', x: 10, y: 65, z: 0, distance: 5 }];
	const at = { x: 10, y: 65, z: 0 };
	assert.equal(withOreSeen(plain, run([{ ...at, why: 'unreachable' }]), { known: vein }), plain, 'a cell joined to the one that could not be reached');
	assert.equal(withOreSeen(plain, run([]), { known: vein, floods: [{ source: { ...at, blockId: 'minecraft:iron_ore' } }] }), plain, 'its tunnel flooded');
	assert.match(withOreSeen(plain, run([{ ...at, why: 'NOT_FOUND' }]), { known: vein }).message, /@9,64,0/, 'missed for another reason');
	assert.match(withOreSeen(plain, run([{ ...at, blockId: 'minecraft:gravel', why: 'unreachable' }]), { known: vein }).message, /@9,64,0/, 'the gravel beside it was missed');
	const second = { id: 'minecraft:iron_ore', x: 16, y: 64, z: 0, distance: 9 };
	assert.match(withOreSeen(plain, run([{ ...at, why: 'unreachable' }]), { known: [...vein, second] }).message, /left there: iron_ore x2 @16,64,0/, 'another vein nearby');
});

// --- Through the coordinator: an obtain runs inside the AI's open call.

async function launch(goal = 'Get iron.', call = { verb: 'obtain', target: { item: 'oak_planks', count: 4 }, why: 'planks' }, first = {}) {
	const registry = new AgentRegistry();
	const planner = new FakePlanner(registry);
	planner.steers = [];
	// The real planner cuts the running tool as it hands a danger steer over.
	planner.steerNativeTurn = async (request) => { planner.steers.push(request); request.onInterrupt?.(); return { turnId: 'deciding' }; };
	const turns = [], traces = [];
	const state = { result: null };
	planner.requestNativeTurn = (request) => {
		planner.requests.push(request);
		if (planner.requests.length === 1) {
			request.executeTool({ agentId: request.agentId, goalRevision: request.goalRevision, turnId: 'turn-1', callId: 'call-1', tool: normalizeMinecraftToolCall(call.name ?? 'do_step', call.name ? call.arguments : call) })
				.then((value) => { state.result = value; }, (error) => { state.result = { error }; });
		}
		return new Promise((resolve) => turns.push(resolve));
	};
	planner.interrupt = async () => {};
	const run = await start({ registry, planner, config: CONFIG, traceWriter: { write(event, details) { traces.push({ event, ...details }); } } });
	const sampleInspection = run.bridge.sampleInspection.bind(run.bridge);
	run.bridge.sampleInspection = (request) => {
		if (request.payload.query.section !== 'blocks') return sampleInspection(request);
		run.bridge.replyInspection(request, { entries: run.bridge.latestObservations.get(request.agentId)?.blocks ?? [], coverage: { hasMore: false } });
	};
	// Ahead of the bridge's own sample replies, which number on from the last sample.
	let sequence = 0;
	const observe = ({ player = {}, facts = null, items = [], veins, threats, blocks = LOGS, health = 20, pickaxe = true } = {}) => {
		const wire = factToWireObservation({ player: { x: 0, y: 64, z: 0, health }, inventory: { selectedSlot: 0, items: [...(pickaxe ? [{ itemId: 'minecraft:stone_pickaxe', count: 1, slot: 0 }] : []), ...items] },
			blocks: [...blocks, { blockId: 'minecraft:grass_block', x: 0, y: 63, z: 0 }],
			...(veins ? { sighted: { veins } } : {}) }, 1, sequence += 50, facts !== null, sequence, facts ?? undefined);
		Object.assign(wire.player, player);
		run.bridge.emit('observation', { agentId: 'agent-a', payload: { ...wire, ...(threats ? { threats: { entries: threats } } : {}) } });
	};
	run.bridge.emit('goal_control', { agentId: 'agent-a', payload: { operation: 'start', goalRevision: 1, goal, goalSpec: immutableGoalSpec(goal) } });
	observe({ facts: ['blocks'], ...first });
	const sent = (type) => run.bridge.sent.filter((row) => row.type === 'action_command' && (type === undefined || row.payload.actionType === type));
	await eventually(() => sent().length > 0);
	return { planner, traces, run, state, observe, sent, stop: async () => { for (const resolve of turns) resolve({ status: 'completed', toolCalls: 0 }); await run.coordinator.stop(); } };
}
const heldRow = (traces, trigger) => traces.filter((row) => row.event === 'native_wake_filtered' && row.trigger === trigger && /^obtain runs on/.test(row.reason ?? ''));

test('off: a dip with full breath steers the AI and ends the order, as before', async () => {
	const world = await launch();
	try {
		world.observe({ player: dip(14.9), facts: ['player.air'] });
		await eventually(() => world.planner.steers.length > 0 && world.state.result !== null);
		assert.equal(world.state.result.state, 'INTERRUPTED', JSON.stringify(world.state.result).slice(0, 300));
		assert.equal(world.state.result.reasonCode, 'DANGER');
	} finally { await world.stop(); }
});

test('on: a dip with full breath and out again neither steers nor ends the order', () => withSwitch(DIP, async () => {
	const world = await launch();
	try {
		world.observe({ player: dip(14.9), facts: ['player.air'] });
		world.observe({ player: dip(14.4) });
		world.observe();
		await settle();
		assert.equal(world.state.result, null);
		assert.equal(world.planner.steers.length, 0);
		assert.equal(heldRow(world.traces, 'drowning').length, 1);
	} finally { await world.stop(); }
}));

test('on: air really running low calls the AI and ends the order with its answer still ahead of the body\'s own rise', () => withSwitch(DIP, async () => {
	const world = await launch();
	try {
		// The server's own samples: the air fact as the head goes under, then one plain sample each half second.
		let calledAt = null;
		for (let air = 14.9; air > 0 && calledAt === null; air = Math.round((air - 0.5) * 10) / 10) {
			world.observe({ player: dip(air), facts: air === 14.9 ? ['player.air'] : null });
			await settle();
			if (world.planner.steers.length > 0) calledAt = air;
		}
		await eventually(() => world.state.result !== null);
		assert.equal(calledAt, 11.4);
		assert.ok(calledAt - ANSWER_S - SWIM.seconds >= 4.5, 'the median answer and the swim fit before the air reflex rises at 4.5 s');
		assert.equal(world.state.result.reasonCode, 'DANGER');
		await eventually(() => world.traces.some((row) => row.event === 'native_turn_steered' && row.trigger === 'drowning'));
	} finally { await world.stop(); }
}));

test('on: the air call that shares its sample with a mob the search handles itself comes with the next sample', () => withSwitch(DIP, async () => {
	const world = await launch(undefined, undefined, { blocks: [] });
	const zombie = [{ uuid: ZOMBIE, type: 'minecraft:zombie', distance: 6, bearing: 0, targeting: true, swelling: false, lineOfSight: true, signals: ['targeting'], risk: 40 }];
	const items = [{ itemId: 'minecraft:stone_sword', count: 1, slot: 1 }];
	try {
		world.observe({ blocks: [], items, player: dip(14.9), facts: ['player.air'] });
		world.observe({ blocks: [], items, player: dip(11.9) });
		await settle();
		world.observe({ blocks: [], items, player: dip(11.4), facts: [`threats.${ZOMBIE}.targeting`], threats: zombie });
		await settle();
		assert.ok(world.traces.some((row) => /^search handles/.test(row.reason ?? '')), 'the search holds the zombie wake, the air fact with it');
		assert.equal(world.planner.steers.length, 0);
		world.observe({ blocks: [], items, player: dip(10.9), threats: zombie });
		await eventually(() => world.state.result !== null && world.planner.steers.length > 0);
		assert.equal(world.state.result.reasonCode, 'DANGER');
		assert.ok(world.traces.some((row) => row.event === 'native_turn_steered' && row.trigger === 'drowning'));
	} finally { await world.stop(); }
}));

test('on: back under water with 9 s of air ends the order at once', () => withSwitch(DIP, async () => {
	const world = await launch();
	try {
		world.observe({ player: dip(9), facts: ['player.air'] });
		await eventually(() => world.state.result !== null && world.planner.steers.length > 0);
		assert.equal(world.state.result.reasonCode, 'DANGER');
	} finally { await world.stop(); }
}));

test('on: a zombie after the body in the same sample as a dip still ends the order', () => withSwitch(DIP, async () => {
	const world = await launch();
	try {
		world.observe({ player: dip(14.9), facts: ['player.air', `threats.${ZOMBIE}.targeting`],
			threats: [{ uuid: ZOMBIE, type: 'minecraft:zombie', distance: 4, bearing: 0, targeting: true, swelling: false, lineOfSight: true, signals: ['targeting', 'imminent'], risk: 40 }] });
		await eventually(() => world.state.result !== null && world.planner.steers.length > 0);
		assert.equal(world.state.result.reasonCode, 'DANGER');
	} finally { await world.stop(); }
}));

test('on: the AI\'s own walk is still steered for a dip', () => withSwitch(DIP, async () => {
	const world = await launch('Get iron.', { name: 'moveTo', arguments: { x: 0.5, y: 64, z: 60.5 } });
	try {
		world.observe({ player: dip(14.9), facts: ['player.air'] });
		await eventually(() => world.planner.steers.length > 0);
		assert.equal(heldRow(world.traces, 'drowning').length, 0);
	} finally { await world.stop(); }
}));

test('off: needed ore in reach ends the order with its line, as before', async () => {
	const world = await launch();
	try {
		world.observe({ veins: [IRON] });
		await eventually(() => world.state.result !== null);
		assert.equal(world.state.result.reasonCode, 'NEEDED_ORE_IN_REACH');
	} finally { await world.stop(); }
});

test('on: needed ore in reach leaves the order running, and its result names the ore', () => withSwitch(ORE, async () => {
	const world = await launch();
	try {
		world.observe({ veins: [IRON] });
		await eventually(() => heldRow(world.traces, 'observation').length > 0);
		await settle();
		assert.equal(world.state.result, null);
		// Danger ends it: the line comes with that result too.
		world.observe({ facts: ['threats.x.targeting'], threats: [{ uuid: ZOMBIE, type: 'minecraft:zombie', distance: 4, bearing: 0, targeting: true, swelling: false, lineOfSight: true, signals: ['targeting', 'imminent'], risk: 40 }] });
		await eventually(() => world.state.result !== null);
		assert.equal(world.state.result.reasonCode, 'DANGER');
		assert.match(world.state.result.message, /Useful ore passed on the way and left there: iron_ore x2 @9,64,0, \d+ from you, iron still needed/);
	} finally { await world.stop(); }
}));

test('on: ore passed with a pickaxe that is gone by the end is not told as one it can mine', () => withSwitch(ORE, async () => {
	const world = await launch();
	try {
		world.observe({ veins: [IRON] });
		await eventually(() => heldRow(world.traces, 'observation').length > 0);
		world.observe({ pickaxe: false, facts: ['player.inLava'], player: { inLava: true } });
		await eventually(() => world.state.result !== null);
		assert.match(world.state.result.message, /iron_ore x2 @9,64,0, \d+ from you, iron still needed, no pickaxe you carry mines it/);
	} finally { await world.stop(); }
}));

test('on: the AI\'s own walk still ends with the ore line', () => withSwitch(ORE, async () => {
	const world = await launch('Get iron.', { name: 'moveTo', arguments: { x: 0.5, y: 64, z: 60.5 } });
	try {
		world.observe({ veins: [IRON] });
		await eventually(() => world.state.result !== null);
		assert.equal(world.state.result.reasonCode, 'NEEDED_ORE_IN_REACH');
	} finally { await world.stop(); }
}));

for (const flood of [false, true]) test(`on: iron passed by an order after iron is its next source once the vein it was going for cannot be had${flood ? '; flooded too, it is not told' : ''}`, () => withSwitch(ORE, async () => {
	const far = { blocks: [{ blockId: 'minecraft:iron_ore', x: 0, y: 64, z: 40 }] };
	const world = await launch('Get iron.', { verb: 'obtain', target: { item: 'raw_iron', count: 1 }, why: 'iron' }, far);
	try {
		await eventually(() => world.sent('travel_to').length > 0);
		const walk = world.sent('travel_to')[0].payload;
		assert.equal(walk.arguments.z, 40.5, JSON.stringify(walk.arguments));
		world.observe({ ...far, veins: [IRON] });
		await eventually(() => heldRow(world.traces, 'observation').length > 0);
		assert.equal(world.state.result, null);
		// Neither the walk nor the tunnel gets to the far vein.
		const answered = new Set();
		const targets = () => world.sent().map((row) => row.payload.arguments).filter((args) => [args.x, args.z].every(Number.isFinite)).map((args) => [Math.floor(args.x), Math.floor(args.z)]);
		await eventually(() => {
			for (const { payload } of world.sent()) {
				if (answered.has(payload.actionId) || Math.floor(payload.arguments.x) === IRON.x) continue;
				answered.add(payload.actionId);
				world.run.bridge.emit('action_result', { agentId: 'agent-a', payload: { goalRevision: 1, actionId: payload.actionId, state: 'FAILED', reasonCode: 'NO_PATH', actionType: payload.actionType, eventSequence: 5_000 + answered.size } });
			}
			return targets().some(([x, z]) => x === IRON.x && z === IRON.z);
		});
		assert.equal(world.state.result, null, 'the same order goes on to it');
		// That one cannot be had either: the result does not send the AI back to it.
		await eventually(() => {
			for (const { payload } of world.sent()) {
				if (answered.has(payload.actionId)) continue;
				answered.add(payload.actionId);
				const dig = flood && payload.actionType === 'dig_to';
				world.run.bridge.emit('action_result', { agentId: 'agent-a', payload: { goalRevision: 1, actionId: payload.actionId, state: 'FAILED', reasonCode: dig ? 'TUNNEL_FLOODED' : 'NO_PATH',
					...(dig ? { executionStarted: true, physicalAttempted: true } : {}), actionType: payload.actionType, eventSequence: 6_000 + answered.size } });
			}
			return world.state.result !== null;
		});
		assert.match(JSON.stringify(world.state.result), flood ? /ore approach flooded/ : /could not reach the iron_ore at 9,64,0/);
		assert.doesNotMatch(world.state.result.message, /Useful ore passed/);
	} finally { await world.stop(); }
}));
