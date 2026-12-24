import assert from 'node:assert/strict';
import test from 'node:test';
import { ReflexBook } from '../src/reflexes.mjs';
import { NativeToolRuntime } from '../src/native-tool-runtime.mjs';
import { normalizeMinecraftToolCall } from '../src/native-minecraft-tools.mjs';
import { Habits } from '../src/system1/habits.mjs';

const record = { agentId: 'a', goalRevision: 1 };
const zombie = { type: 'minecraft:zombie', uuid: 'z', distance: 4, targeting: true, bearing: 0 };
const fight = { kind: 'action', actionType: 'fight_target', arguments: { targetId: 'z' } };
const walk = z => ({ kind: 'action', actionType: 'travel_to', arguments: { x: 0, y: 70, z } });
function scene() {
	let now = 0, latest;
	const book = new ReflexBook({ now: () => now, instincts: true });
	const noop = () => {};
	const habits = new Habits({ body: {
		latest: () => latest, now: () => now, instincts: id => book.stance(id) != null && book.isDefault(id, 'default-retreat'),
		acting: noop, blocking: noop, reflexFiring: noop, epoch: noop, observe: noop, inspect: noop,
		executeAction: noop, withBlockingToolRun: noop, searchBody: noop, chestBody: noop, knownSources: noop, trace: noop,
	} });
	function sample(ms, health, threats = [zombie], extra = {}) {
		now = ms;
		const observation = { ready: true, world: { dimension: 'minecraft:overworld', worldId: 'w' },
			player: { health, threats, foodLevel: 19, x: 0, y: 70, z: 0, yaw: 0 },
			currentAction: { active: true, actionType: 'fight_target' }, ...extra };
		latest = { goalRevision: 1, observation };
		habits.onSample('a', { dead: health === 0, ...latest });
		book.observeContext('a', observation);
	}
	sample(0, 20);
	sample(100, 9);
	return { book, habits, sample, rule: id => book.rules('a').find(rule => rule.id === id),
		protect: (tool = fight, r = record) => habits.protectRetreat({ tool }, r) };
}

test('a pursuer at nine HP immediately raises the retreat line even inside a fight', () => {
	const { book, rule, sample } = scene();
	assert.equal(book.stance('a'), 'cautious');
	assert.equal(rule('default-retreat').when[0].value, 10);
	sample(4000, 9, []);
	assert.equal(book.stance('a'), 'cautious');
	assert.equal(rule('default-eat').when[0].value, 20);
	sample(5000, 12, []);
	sample(8100, 12, []);
	assert.equal(book.stance('a'), 'fight');
	assert.equal(rule('default-eat').when[0].value, 18);
});

test('a chase or return into the attacker cannot take the body from an escape', () => {
	const { protect, sample } = scene();
	assert.equal(protect().reasonCode, 'RETREAT_RECOVERY');
	for (const tool of [walk(4), { ...fight, kind: 'replace_action' }, { kind: 'sequence', actions: [fight] }])
		assert.equal(protect(tool).state, 'INTERRUPTED');
	for (const tool of [walk(-6), ...['flee_from', 'escape', 'block_with_shield', 'attack', 'use_item'].map(actionType => ({ kind: 'action', actionType }))])
		assert.equal(protect(tool), null);
	sample(900, 8, []);
	assert.equal(protect().reasonCode, 'RETREAT_RECOVERY');
	sample(1600, 10, []);
	assert.equal(protect(), null);
});

test('continuing pressure cannot refresh the deadline or a remembered sample restart it', () => {
	const { protect, sample } = scene();
	sample(7000, 8);
	assert.equal(protect().state, 'INTERRUPTED');
	sample(8200, 8);
	assert.equal(protect(), null);
	sample(9200, 8, [], { continuity: { rememberedSections: ['player'] } });
	sample(9300, 8);
	assert.equal(protect(), null);
	sample(9500, 12, []);
	sample(10000, 9, [{ ...zombie, type: 'minecraft:skeleton', signals: ['ranged_aiming'], distance: 11 }]);
	assert.equal(protect().state, 'INTERRUPTED');
});

test('removal, death and a changed goal do not inherit a retreat', () => {
	const { book, sample, protect } = scene();
	assert.equal(protect(fight, { ...record, goalRevision: 2 }), null);
	book.apply('a', [{ id: 'default-retreat', remove: true }]);
	assert.equal(protect(), null);
	sample(200, 0);
	sample(300, 8, []);
	assert.equal(protect(), null);
});

test('a successful predecessor cannot send its queued fight through a live retreat, a later order can resume', async t => {
	const sent = [];
	const r = { ...record, provider: 'codex', model: 'gpt-6.1-sol', reasoningEffort: 'low', currentGoal: 'survive' };
	const runtime = new NativeToolRuntime({ reflexBook: new ReflexBook({ instincts: true }),
		bridge: { send: async (type, id, payload) => sent.push({ type, payload }) } });
	t.after(() => runtime.dispose('a', 'test_complete'));
	const run = (callId, tool) => runtime.execute({ ...record, turnId: 'turn', callId, tool }, r);
	const observe = (eventSequence, danger) => runtime.updateObservation(r, {
		ready: true, world: { dimension: 'minecraft:overworld', worldId: 'w' },
		player: { x: 0, y: 70, z: 0, health: danger ? 9 : 14, foodLevel: 20, threats: danger ? [zombie] : [] },
		reflexes: { revision: eventSequence, firing: danger ? { id: 'default-retreat', ms: 100 } : null, rules: [], events: [] },
	}, { eventSequence });
	observe(1, false);
	const { actionId } = await run('first', { kind: 'start_action', actionType: 'wait', arguments: { durationMs: 100 } });
	const queued = run('queued', { ...fight, kind: 'start_action', after: actionId });
	observe(2, true);
	runtime.onActionResult(r, { actionId, goalRevision: 1, state: 'SUCCEEDED', reasonCode: 'DONE', executionStarted: true });
	const stopped = await queued;
	assert.equal(stopped.reasonCode, 'RETREAT_RECOVERY');
	assert.equal(stopped.predecessor.state, 'SUCCEEDED');
	assert.equal(sent.some(entry => entry.payload.yield || entry.payload.actionType === 'fight_target'), false);
	observe(3, false);
	await run('next', { ...fight, kind: 'start_action' });
	assert.equal(sent.at(-1).payload.actionType, 'fight_target');
});

test('one point of regeneration cannot end a live escape, and emergency movement remains available', () => {
	const { protect, sample } = scene();
	sample(500, 10, [zombie], { reflexes: { firing: { id: 'default-retreat' } } });
	assert.equal(protect({ kind: 'obtain' }).state, 'INTERRUPTED');
	assert.equal(protect().state, 'INTERRUPTED');
	assert.equal(protect({ kind: 'sequence', actions: [{ actionType: 'flee_from' }, fight] }), null);
	sample(800, 10, []);
	assert.equal(protect(), null);
});

test('no meal or regeneration means no wait after escape, and obsolete threats cannot start it', () => {
	const { protect, sample } = scene();
	sample(500, 8, [], { player: { health: 8, threats: [], foodLevel: 10 } });
	assert.equal(protect(), null);
	sample(1000, 8, [zombie], { continuity: { rememberedSections: ['player'] } });
	assert.equal(protect(), null);
	const other = scene();
	other.sample(200, 20, []);
	other.sample(300, 9, [{ ...zombie, targeting: false }]);
	assert.equal(other.protect(), null);
});

test('absolute heading and coordinates protect the same approach from every view', () => {
	const { protect, sample } = scene();
	for (const yaw of [0, 90, -90, 180]) {
		const heading = angle => ({ ...walk(), arguments: { yaw: angle, distance: 4 } });
		sample(200, 9, [], { player: { x: 3, y: 70, z: 8, health: 9, yaw: yaw - 45, foodLevel: 19,
			threats: [{ ...zombie, bearing: 45 }] } });
		const r = yaw * Math.PI / 180;
		const coordinates = { ...walk(), arguments: { x: 3 - Math.sin(r) * 4, z: 8 + Math.cos(r) * 4 } };
		for (const approach of [heading(yaw), coordinates]) assert.equal(protect(approach)?.reasonCode, 'RETREAT_RECOVERY');
		for (const safe of [heading(yaw + 90), heading(yaw - 90), heading(yaw + 180),
			{ ...coordinates, arguments: { ...coordinates.arguments, y: 74 } }]) assert.equal(protect(safe), null);
	}
});

test('a later escape cannot excuse charging first, and a safe first move is still available', () => {
	const { protect } = scene();
	const flee = { actionType: 'flee_from' };
	assert.equal(protect({ kind: 'sequence', actions: [fight, flee] })?.reasonCode, 'RETREAT_RECOVERY');
	assert.equal(protect({ kind: 'sequence', actions: [flee, fight] }), null);
});

test('going through a pursuer is unsafe even if the destination is far beyond it', () => {
	const { protect } = scene();
	for (const approach of [walk(12), { ...walk(), arguments: { yaw: 0, distance: 12 } }])
		assert.equal(protect(approach)?.reasonCode, 'RETREAT_RECOVERY');
	for (const safe of [walk(-12), { ...walk(), arguments: { x: 10, z: 12 } }, walk(0)])
		assert.equal(protect(safe), null);
});

const bowTarget = '22222222-2222-4222-8222-222222222222';
const bowArgs = { targetId: bowTarget, drawDurationMs: 1_000, timeoutMs: 15_000 };
const rodCount = { untilItem: 'minecraft:blaze_rod', untilCount: 7 };
const shortRods = [{ id: rodCount.untilItem, have: 0, need: 7, step: 'rods' }];
function fortressFight(t, { health = 9, firing = 'default-retreat', onYield, needs = shortRods } = {}) {
	const sent = [], r = { ...record, provider: 'codex', model: 'fixture', reasoningEffort: 'low', currentGoal: 'gather blaze rods' };
	let eventSequence = 0;
	const rt = new NativeToolRuntime({ reflexBook: new ReflexBook({ instincts: true }), planNeeds: () => needs,
		bridge: { send: async (type, agentId, p) => {
			if (type === 'action_command') sent.push(p);
			if (p.yield) { sent.push('yield'); onYield?.(observe); }
		} } });
	t.after(() => rt.disposeAll());
	const observe = (hp, id) => rt.updateObservation(r, {
		ready: true, world: { dimension: 'minecraft:the_nether', worldId: 'w' },
		player: { x: 0, y: 64, z: 0, yaw: 0, health: hp, foodLevel: 20,
			threats: [{ ...zombie, type: 'minecraft:wither_skeleton', distance: 5 }] },
		entities: [{ type: 'minecraft:wither_skeleton', distance: 5 }, { type: 'minecraft:blaze', uuid: bowTarget, distance: 9 }],
		reflexes: { revision: eventSequence + 1, firing: id ? { id, ms: 100 } : null, rules: [], events: [] },
	}, { eventSequence: ++eventSequence });
	observe(health, firing);
	const call = (tool) => rt.execute({ ...record, turnId: 'turn', callId: 'bow', tool }, r);
	return { sent, call, shoot: extra => call(normalizeMinecraftToolCall('startAction', {
		actionType: 'use_ranged', arguments: { ...bowArgs, ...extra },
	})) };
}

test('counted shots and inherited rod hunts leave the retreat in control, including before the sprint starts', async t => {
	for (const firing of ['default-retreat', null]) for (const extra of [rodCount, {}]) {
		const { sent, shoot } = fortressFight(t, { firing });
		assert.equal((await shoot(extra)).reasonCode, 'RETREAT_RECOVERY');
		assert.deepEqual(sent, []);
	}
});

test('a wither skeleton raises the retreat threshold, including on the first observation', async t => {
	for (const health of [12, 14]) {
		const { sent, call } = fortressFight(t, { health, firing: null });
		const result = await call(normalizeMinecraftToolCall('do_step', { verb: 'fight_until',
			target: { mob: 'minecraft:blaze', ...rodCount, collect: true }, why: 'Get rods' }));
		if (health < 14) {
			assert.equal(result.reasonCode, 'RETREAT_RECOVERY');
			assert.match(result.message, /14\+ HP/);
			assert.deepEqual(sent, []);
		} else assert.equal(sent[0].actionType, 'fight_until');
	}
});

test('one defensive shot stays available and a healthy player can use the plan count', async t => {
	for (const [options, extra, count] of [[{}, { single: true }], [{ needs: [] }, {}], [{ health: 20, firing: null }, {}, 7]]) {
		const { sent, shoot } = fortressFight(t, options);
		assert.equal((await shoot(extra)).state, 'RUNNING');
		assert.equal(sent.at(-1).actionType, 'use_ranged');
		assert.equal(sent.at(-1).arguments.untilCount, count);
	}
});

test('a new sprint during the yield still prevents a counted bow attack at dispatch', async t => {
	const { sent, shoot } = fortressFight(t, { health: 20, firing: 'default-defend',
		onYield: observe => observe(12, 'default-retreat') });
	assert.equal((await shoot({})).reasonCode, 'RETREAT_RECOVERY');
	assert.deepEqual(sent, ['yield']);
});

for (const [first, hurtBefore, hurtAfter] of [['wait', false, true], ['flee_from', true, true], ['flee_from', true, false]]) {
	test(`check the attack again after ${first} when the player is ${hurtAfter ? 'still in danger' : 'safe'}`, async t => {
		const r = { ...record, provider: 'codex', model: 'fixture', reasoningEffort: 'low', currentGoal: 'survive' };
		const sent = [];
		let seq = 0;
		const sample = hurt => runtime.updateObservation(r, {
			ready: true, world: { dimension: 'minecraft:overworld', worldId: 'w' },
			player: { x: 0, y: 70, z: 0, yaw: 0, health: hurt ? 9 : 16, foodLevel: 20, threats: hurt ? [zombie] : [] },
			reflexes: { revision: seq + 1, firing: hurt ? { id: 'default-retreat', ms: 10 } : null, rules: [], events: [] },
		}, { eventSequence: ++seq });
		const runtime = new NativeToolRuntime({ reflexBook: new ReflexBook({ instincts: true }),
			bridge: { send: async (type, id, payload) => {
				if (type !== 'action_command') return;
				sent.push(payload.actionType);
				setImmediate(() => {
					if (payload.actionType === first) sample(hurtAfter);
					runtime.onActionResult(r, { actionId: payload.actionId, actionType: payload.actionType, goalRevision: 1,
						state: 'SUCCEEDED', reasonCode: 'DONE', executionStarted: true, physicalAttempted: true, eventSequence: ++seq });
				});
			} } });
		t.after(() => runtime.disposeAll());
		sample(hurtBefore);
		const tool = { kind: 'sequence', actions: [{ actionType: first, arguments: first === 'wait' ? { durationMs: 100 } : { targetId: 'z' } }, fight] };
		const reply = await runtime.execute({ ...record, turnId: 'turn', callId: 'route', tool }, r);
		assert.deepEqual(sent, hurtAfter ? [first] : [first, 'fight_target']);
		assert.equal(reply.completed, sent.length);
		assert.equal(reply.state, hurtAfter ? 'INTERRUPTED' : 'SUCCEEDED');
		assert.equal(reply.results[0].actionType, first);
		if (hurtAfter) assert.deepEqual(reply.notStarted, [{ actionType: 'fight_target', state: 'NOT_STARTED', reasonCode: 'RETREAT_RECOVERY' }]);
	});
}

test('a mob that comes and goes gets one eight-second hold, not a new one at every sighting', () => {
	const near = [zombie], shooter = [{ ...zombie, type: 'minecraft:skeleton', distance: 10, signals: ['ranged_aiming'] }];
	// [threats, health, food, ms in sight, ms out of sight]
	for (const [threats, health, foodLevel, shown, hidden] of [[near, 6, 10, 4000, 4000], [shooter, 6, 10, 4000, 4000],
		[shooter, 8, 19, 4500, 500], [near, 8, 19, 1000, 6000]]) {
		const { protect, sample } = scene();
		const refused = [];
		for (let ms = 200; ms <= 60_000; ms += 100) {
			const inSight = ms % (shown + hidden) < shown;
			sample(ms, health, undefined, { player: { health, threats: inSight ? threats : [], foodLevel, bestFood: { itemId: 'minecraft:bread', slot: 0, count: 1 }, x: 0, y: 70, z: 0, yaw: 0 } });
			if (protect()) refused.push(ms);
		}
		assert.ok(refused.length > 0 && refused.at(-1) <= 8_100, `${threats[0].type} at ${health} HP still refused at ${refused.at(-1)} ms`);
	}
});

test('after ten seconds with no pursuer a new attacker starts a new hold', () => {
	const { protect, sample } = scene();
	for (let ms = 200; ms <= 9000; ms += 100) sample(ms, 9);
	assert.equal(protect(), null);
	for (let ms = 9100; ms <= 19_100; ms += 100) sample(ms, 9, []);
	sample(19_200, 9);
	assert.equal(protect().reasonCode, 'RETREAT_RECOVERY');
});

test('a body that recovered beside its pursuer is protected again when it drops low again', () => {
	const { protect, sample } = scene();
	for (let ms = 200; ms <= 9000; ms += 100) sample(ms, 9);
	sample(9100, 20);
	assert.equal(protect(), null);
	sample(9200, 9);
	assert.equal(protect().reasonCode, 'RETREAT_RECOVERY');
	// One point gained at the line and lost again is still the same chase.
	const edge = scene();
	for (let ms = 200; ms <= 9000; ms += 100) edge.sample(ms, 13);
	edge.sample(9100, 14);
	edge.sample(9200, 13);
	assert.equal(edge.protect(), null);
});

test('a body that cannot heal keeps the low retreat line of the fight it is in', () => {
	const { book, sample, rule } = scene();
	const starved = (ms, health) => sample(ms, health, undefined, { player: { health, threats: [zombie], foodLevel: 10, armor: 12, x: 0, y: 70, z: 0, yaw: 0 } });
	starved(200, 9);
	starved(4000, 9);
	assert.equal(book.stance('a'), 'fight');
	assert.equal(rule('default-retreat').when[0].value, 4);
});

test('a blaze starts a hold only once the body is really sprinting away', () => {
	const blaze = [{ ...zombie, type: 'minecraft:blaze', distance: 10, lineOfSight: true }];
	const { protect, sample } = scene();
	sample(500, 20, []);
	sample(1000, 9, blaze);
	assert.equal(protect(), null);
	sample(1100, 9, blaze, { reflexes: { firing: { id: 'default-retreat' } } });
	assert.equal(protect().reasonCode, 'RETREAT_RECOVERY');
});

test('a starving body with a chaser on it may strike back: no order is held where nothing heals', () => {
	const { protect, sample } = scene();
	const starving = (foodLevel, more = {}) => ({ player: { health: 6, threats: [zombie], foodLevel, x: 0, y: 70, z: 0, yaw: 0, ...more } });
	sample(500, 6, [zombie], starving(4));
	assert.equal(protect(), null);
	sample(1000, 6, [zombie], starving(4, { bestFood: { itemId: 'minecraft:bread', slot: 0, count: 1, canEatNow: true } }));
	assert.equal(protect().reasonCode, 'RETREAT_RECOVERY', 'with a meal in hand the escape comes first');
});

test('with retreat.finishFirst off no order is held and the lines stay as before', (t) => {
	process.env.MINEAGEN_RETREAT_FINISH = 'off';
	t.after(() => { delete process.env.MINEAGEN_RETREAT_FINISH; });
	const { book, protect, rule } = scene();
	assert.equal(protect(), null);
	assert.equal(book.stance('a'), 'fight');
	assert.equal(rule('default-eat').when[0].value, 18);
});
