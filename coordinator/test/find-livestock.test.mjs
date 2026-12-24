import test from 'node:test';
import assert from 'node:assert/strict';
import { NativeToolRuntime } from '../src/native-tool-runtime.mjs';
import { normalizeMinecraftToolCall } from '../src/native-minecraft-tools.mjs';

const animal = (type = 'cow', extra = {}) => ({
	type: 'minecraft:' + type, stableId: 'near', x: 3.5, y: 65, z: 0.5,
	alive: true, perceivedBy: 'sight', distance: 3, ...extra,
});

// Use real tool admission, four view controls and correlated observations. The bridge scripts
// the animal in the second direction, then a different animal in the fourth direction.
async function search({ mob = 'cow', order, row = animal(mob), change = () => {}, confirm = () => {} } = {}) {
	const record = { agentId: 'livestock', provider: 'codex', model: 'gpt-6.1-sol', reasoningEffort: 'low', goalRevision: 1 };
	let runtime, sequence = 0, turns = 0, checks = 0, held = false;
	const actions = [];
	const sample = () => ({
		ready: true, observedAtEpochMs: 1000 + 100 * sequence, world: { worldId: 'w', dimension: 'minecraft:overworld', dayTime: 4500 },
		player: { x: 0.5, y: 65, z: 0.5, yaw: turns * 90, health: 20, foodLevel: 20, onGround: true, skyOpen: true },
		position: { x: 0.5, y: 65, z: 0.5 }, blocks: turns === 4 ? [{ blockId: 'minecraft:oak_log', x: 1, y: 65, z: 3 }] : [], items: [],
		entities: turns === 2 ? [structuredClone(row)] : turns === 4 ? [animal(mob, { x: -4.5, stableId: 'other', distance: 5 })] : [],
		inventory: { selectedSlot: 0, items: [{ itemId: 'minecraft:stone_sword', slot: 0, count: 1 },
			...(held ? [{ itemId: 'minecraft:beef', slot: 1, count: 2 }] : [])] },
	});
	runtime = new NativeToolRuntime({ registry: { get: () => record },
		requestObservation: async () => {
			const o = sample();
			if (turns === 2) { checks++; confirm(o, () => runtime.interruptBlockingTool(record.agentId), checks); }
			return { observation: o, eventSequence: ++sequence };
		},
		inspectObservation: async () => ({ survey: {} }),
		bridge: { send: async (type, _agent, p) => {
			if (type !== 'action_command') return;
			actions.push([p.actionType, p.arguments]);
			if (p.actionType === 'control') turns++;
			if (p.actionType === 'fight_until') held = true;
			queueMicrotask(() => {
				assert.ok(actions.length <= 5, 'no further travel or search');
				assert.ok(runtime.onActionResult(record, { actionId: p.actionId, goalRevision: 1, state: 'SUCCEEDED',
					reasonCode: held ? 'UNTIL_COUNT_REACHED' : 'CONTROL_SEGMENT_COMPLETED', executionStarted: true, physicalAttempted: true }));
				const o = sample();
				if (turns === 2 && !held) change(o);
				runtime.updateObservation(record, o, { eventSequence: ++sequence });
			});
		} } });
	try {
		runtime.updateObservation(record, sample(), { eventSequence: ++sequence });
		const tool = order ?? normalizeMinecraftToolCall('do_step', { verb: 'find', target: { mob }, why: 'look for livestock' });
		const result = await runtime.execute({ agentId: record.agentId, goalRevision: 1, callId: 'meal', turnId: 't', tool }, record);
		return { actions, turns, result, checks };
	} finally { await runtime.dispose(record.agentId, 'test_complete'); }
}

for (const mob of ['cow', 'chicken', 'sheep', 'pig']) test('stay facing a nearby ' + mob + ' and use its confirmed position', async () => {
	const { turns, result } = await search({ mob, confirm: o => { o.entities[0].x = 2.5; } });
	assert.equal(result.reasonCode, 'FIND_SEEN');
	assert.equal(turns, 2);
	assert.equal(result.find.seen.x, 2);
	assert.equal(result.find.seen.id, 'minecraft:' + mob);
	assert.equal(result.find.covered.legs, 0);
});

test('obtain hunts locally with the requested drop and count before walking', async () => {
	const order = normalizeMinecraftToolCall('do_step', { verb: 'obtain', target: { item: 'beef', count: 2 }, why: 'food for mining' });
	const { actions, result } = await search({ order });
	assert.deepEqual(actions.map(([type]) => type), ['control', 'control', 'fight_until']);
	const hunt = actions.at(-1)[1];
	assert.deepEqual([hunt.mob, hunt.untilItem, hunt.untilCount], ['minecraft:cow', 'minecraft:beef', 2]);
	assert.equal(result.reasonCode, 'OBTAINED');
});

for (const [why, options] of Object.entries({
	'other species': { row: animal('pig') }, 'heard only': { row: animal('cow', { perceivedBy: 'sound' }) },
	hidden: { row: animal('cow', { visible: false }) }, dead: { row: animal('cow', { alive: false }) },
	baby: { row: animal('cow', { appearance: { baby: true } }) }, stale: { row: animal('cow', { stale: true }) },
	'stale camera sample': { change: o => { o.observedAtEpochMs = 1000; } },
	'missing coordinates': { row: animal('cow', { y: null }) }, 'on fire': { change: o => { o.player.onFire = true; } },
	remembered: { row: animal('cow', { remembered: true }) }, 'remembered section': { change: o => { o.continuity = { rememberedSections: ['entities'] }; } },
	'distant herd': { row: animal('cow', { x: 27, distance: 26.5 }) }, 'across a drop': { row: animal('cow', { y: 59, distance: 6.7 }) },
	'wet footing': { change: o => { o.player.inWater = true; } }, 'low health': { change: o => { o.player.health = 6; } },
	'creeper nearby': { change: o => { o.entities.push(animal('creeper', { stableId: 'hazard', hostile: true })); } },
	'night': { change: o => { o.world.dayTime = 15000; } }, 'different world': { change: o => { o.world.worldId = 'replacement'; } },
	'hostile target': { mob: 'spider' }, 'fish in water': { mob: 'salmon' },
})) test(why + ' does not cost the final heading', async () => {
	const { turns, checks, result } = await search(options);
	assert.equal(turns, 4);
	assert.equal(checks, 0);
	assert.equal(result.reasonCode, 'FIND_SEEN');
	assert.equal(result.find.seen.x, -5);
});

for (const [why, confirm] of Object.entries({
	vanished: o => { o.entities = []; }, 'stale confirmation': o => { o.observedAtEpochMs = 1000; },
	'now heard only': o => { o.entities[0].perceivedBy = 'sound'; }, 'now behind a drop': o => { o.entities[0].y = 52; },
})) test(why + ' on the second look resumes the same sweep', async () => {
	const { turns, result } = await search({ confirm });
	assert.equal(turns, 4);
	assert.equal(result.reasonCode, 'FIND_SEEN');
	assert.equal(result.find.seen.x, -5);
});

test('an interruption while confirming wins over the sighting', async () => {
	const { result, turns } = await search({ confirm: (_o, interrupt) => assert.equal(interrupt(), true) });
	assert.equal(turns, 2);
	assert.equal(result.reasonCode, 'FIND_DANGER');
	assert.equal(result.find.seen, undefined);
});

test('a block search finishes looking around even with a cow in reach', async () => {
	const order = normalizeMinecraftToolCall('do_step', { verb: 'find', target: { block: 'oak_log' }, why: 'wood' });
	const { turns, checks, result } = await search({ order });
	assert.equal(turns, 4);
	assert.equal(checks, 0);
	assert.equal(result.find.seen.id, 'minecraft:oak_log');
});

test('ordinary lookAround still completes the requested panorama', async () => {
	const order = normalizeMinecraftToolCall('lookAround', { centerYaw: 0, pitch: 0, steps: 4, ticksPerStep: 2 });
	const { turns, result } = await search({ order });
	assert.equal(turns, 4);
	assert.equal(result.completed, 4);
});

test('a cow that leaves after confirmation does not cost an empty hunt', async () => {
	const order = normalizeMinecraftToolCall('do_step', { verb: 'obtain', target: { item: 'beef', count: 2 }, why: 'get food' });
	const { actions, result } = await search({ order, confirm(o, _interrupt, check) {
		if (check > 1) o.entities = [];
	} });
	// The next search finds the other cow. The first sighting gets no fight.
	assert.deepEqual(actions.map(([type]) => type), ['control', 'control', 'control', 'control', 'fight_until']);
	assert.equal(result.reasonCode, 'OBTAINED');
});

test('a creeper arriving after confirmation stops the hunt before dispatch', async () => {
	const order = normalizeMinecraftToolCall('do_step', { verb: 'obtain', target: { item: 'beef', count: 2 }, why: 'get food' });
	const { actions, result } = await search({ order, confirm(o, _interrupt, check) {
		if (check > 1) o.entities.push(animal('creeper', { stableId: 'risk', hostile: true }));
	} });
	assert.deepEqual(actions.map(([type]) => type), ['control', 'control']);
	assert.equal(result.state, 'INTERRUPTED');
});
