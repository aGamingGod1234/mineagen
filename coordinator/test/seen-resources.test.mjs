import test from 'node:test';
import assert from 'node:assert/strict';
import { forgetResourceResult, observedResources, rememberResources, knownResources, newResourceMemory, RESOURCE_TTL_MS } from '../src/seen-resources.mjs';

const at = (x, y, z, extra = {}) => ({ player: { x, y, z }, world: { dimension: 'minecraft:overworld' }, ...extra });

test('placed blocks, containers and built mobs from one observation; terrain is left out', () => {
	const o = at(311.5, 77, -241.5, {
		blocks: [{ blockId: 'minecraft:grass_block', x: 311, y: 76, z: -241 }, { blockId: 'minecraft:oak_log', x: 299, y: 78, z: -229 }],
		sighted: { resources: [{ blockId: 'minecraft:cobblestone', x: 305, y: 77, z: -236, count: 14 }, { blockId: 'minecraft:chest', x: 300, y: 77, z: -230, count: 1, opened: false },
			{ blockId: 'minecraft:hay_block', x: 320, y: 77, z: -250, count: 5 }] },
		entities: [{ type: 'minecraft:iron_golem', x: 302.9, y: 77, z: -224.1, stableId: 'g1' }, { type: 'minecraft:item', x: 1, y: 2, z: 3 }],
	});
	const rows = observedResources(o, { now: 1 });
	const by = (id) => rows.find((row) => row.id === id);
	assert.equal(by('minecraft:grass_block'), undefined, 'terrain is no row');
	assert.equal(by('minecraft:cobblestone').kind, 'block');
	assert.equal(by('minecraft:cobblestone').placed, true);
	assert.equal(by('minecraft:cobblestone').count, 14);
	assert.equal(by('minecraft:chest').kind, 'container');
	assert.equal(by('minecraft:chest').opened, false);
	assert.equal(by('minecraft:iron_golem').kind, 'mob');
	assert.equal(by('minecraft:iron_golem').placed, true, 'a golem is a built mob');
	assert.equal(by('minecraft:iron_golem').stableId, 'g1');
	assert.equal(by('minecraft:item'), undefined);
});

test('remembered across observations, nearest first, merged per neighbourhood, dropped when mined or stale', () => {
	const memory = newResourceMemory();
	rememberResources(memory, at(311.5, 77, -241.5, { sighted: { resources: [{ blockId: 'minecraft:cobblestone', x: 305, y: 77, z: -236, count: 14 }] } }), { now: 1000 });
	let rows = knownResources(memory, at(320.5, 77, -241.5), { ids: ['cobblestone'] });
	assert.equal(rows.length, 1);
	assert.ok(rows[0].distance > 15 && rows[0].distance < 20, String(rows[0].distance));
	// A nearer member of the same well refreshes the row rather than adding one.
	rememberResources(memory, at(306.5, 77, -237.5, { sighted: { resources: [{ blockId: 'minecraft:cobblestone', x: 306, y: 77, z: -237, count: 10 }] } }), { now: 2000 });
	assert.equal(knownResources(memory, at(306.5, 77, -237.5), { ids: ['minecraft:cobblestone'] }).length, 1);
	rememberResources(memory, at(306.5, 77, -237.5, { blocks: [{ blockId: 'minecraft:air', x: 306, y: 77, z: -237 }] }), { now: 3000 });
	assert.equal(knownResources(memory, at(306.5, 77, -237.5), { ids: ['cobblestone'] }).length, 0);
	rememberResources(memory, at(0.5, 64, 0.5, { sighted: { resources: [{ blockId: 'minecraft:oak_planks', x: 4, y: 64, z: 4, count: 20 }] } }), { now: 0 });
	rememberResources(memory, at(0.5, 64, 0.5), { now: RESOURCE_TTL_MS + 1 });
	assert.equal(knownResources(memory, at(0.5, 64, 0.5), { ids: ['oak_planks'] }).length, 0);
});

test('reads filter by kind, distance and opened containers', () => {
	const memory = newResourceMemory();
	rememberResources(memory, at(0.5, 64, 0.5, { sighted: { resources: [
		{ blockId: 'minecraft:chest', x: 3, y: 64, z: 0, count: 1, opened: true }, { blockId: 'minecraft:barrel', x: 40, y: 64, z: 0, count: 1, opened: false }] } }), { now: 1 });
	assert.deepEqual(knownResources(memory, at(0.5, 64, 0.5), { kinds: ['container'] }).map((row) => row.id), ['minecraft:chest', 'minecraft:barrel']);
	assert.deepEqual(knownResources(memory, at(0.5, 64, 0.5), { kinds: ['container'], includeOpened: false }).map((row) => row.id), ['minecraft:barrel']);
	assert.deepEqual(knownResources(memory, at(0.5, 64, 0.5), { maxDistance: 10 }).map((row) => row.id), ['minecraft:chest']);
});

test('an ore a dig sighted through rock is a row with enclosed: true until seen along a sight line', async () => {
	const { rememberKnownBlocks } = await import('../src/seen-resources.mjs');
	const memory = newResourceMemory();
	rememberKnownBlocks(memory, at(0.5, 40, 0.5), [{ blockId: 'minecraft:iron_ore', x: 5, y: 38, z: 2 }], { now: 1 });
	let row = knownResources(memory, at(0.5, 40, 0.5), { ids: ['iron_ore'] })[0];
	assert.equal(row.enclosed, true);
	assert.equal(row.source, 'vein');
	rememberResources(memory, at(0.5, 40, 0.5, { blocks: [{ blockId: 'minecraft:iron_ore', x: 5, y: 38, z: 2 }] }), { now: 2 });
	row = knownResources(memory, at(0.5, 40, 0.5), { ids: ['iron_ore'] })[0];
	assert.equal(row.enclosed, false);
});

test('each door is its own row, named with the village it stands in', () => {
	const memory = newResourceMemory();
	rememberResources(memory, at(311.5, 77, -241.5, { sighted: {
		structures: [{ structure: 'village', size: 10, x: 311, y: 78, z: -239 }],
		resources: [{ blockId: 'minecraft:oak_door', x: 300, y: 77, z: -230, count: 1 }, { blockId: 'minecraft:oak_door', x: 322, y: 77, z: -250, count: 1 },
			{ blockId: 'minecraft:oak_door', x: 400, y: 70, z: -241, count: 1 }] } }), { now: 1 });
	const doors = knownResources(memory, at(311.5, 77, -241.5), { ids: ['oak_door'] });
	assert.equal(doors.length, 3, 'one row per door');
	assert.deepEqual(doors.slice(0, 2).map((row) => row.structure), ['village', 'village']);
	assert.equal(doors[2].structure, undefined, 'a door far from any sighted structure names none');
});

test('remembering stays cheap on a busy scene: 600 local rows and 24 resource rows a sample, 200 samples, memory bounded', () => {
	const ids = ['oak_leaves', 'poppy', 'oak_log', 'torch', 'oak_planks', 'cobblestone', 'hay_block', 'white_bed', 'oak_door', 'iron_ore'];
	// A game pays the typical sample every observation, so the bound is on the median, best of three runs to drop machine noise.
	const run = () => {
		const memory = newResourceMemory();
		const samples = [];
		for (let step = 0; step < 200; step++) {
			const px = step * 3;
			const blocks = Array.from({ length: 600 }, (_, i) => ({ blockId: `minecraft:${ids[i % ids.length]}`, x: px + ((i * 7) % 41) - 20, y: 64 + (i % 5), z: ((i * 13) % 41) - 20 }));
			const resources = Array.from({ length: 24 }, (_, i) => ({ blockId: `minecraft:${ids[(i * 3) % ids.length]}`, x: px + i * 2, y: 64, z: i, count: 3 }));
			const o = at(px, 64, 0, { blocks, sighted: { resources } });
			const started = performance.now();
			rememberResources(memory, o, { now: step });
			knownResources(memory, o);
			samples.push(performance.now() - started);
		}
		samples.sort((a, b) => a - b);
		return { rows: memory.rows.size, median: samples[samples.length >> 1] };
	};
	const runs = [run(), run(), run()];
	for (const { rows } of runs) assert.ok(rows < 3000, `memory stays bounded: ${rows} rows`);
	const median = Math.min(...runs.map((r) => r.median));
	assert.ok(median < 10, `the median sample took ${median.toFixed(1)} ms (best of 3 runs; about 3 ms on a desktop machine)`);
});

test('a block the agent broke or a vein it mined is forgotten, though no sample ever lists the air left behind', () => {
	const memory = newResourceMemory();
	const cobble = (x, count) => ({ blockId: 'minecraft:cobblestone', x, y: 64, z: 0, count });
	rememberResources(memory, at(0.5, 64, 0.5, { sighted: { resources: [cobble(6, 3)] } }), { now: 1000 });
	forgetResourceResult(memory, at(0.5, 64, 0.5), { actionType: 'break_block', arguments: { x: 6, y: 64, z: 0 }, state: 'SUCCEEDED', reasonCode: 'BLOCK_BROKEN' });
	assert.equal(knownResources(memory, at(0.5, 64, 0.5), { ids: ['cobblestone'] }).length, 0, 'the broken representative goes');
	rememberResources(memory, at(0.5, 64, 0.5, { sighted: { resources: [cobble(7, 2)] } }), { now: 2000 });
	assert.deepEqual(knownResources(memory, at(0.5, 64, 0.5), { ids: ['cobblestone'] }).map((row) => row.x), [7], 'what is left comes back at its own cell');
	// A failed break, another action or another dimension keeps the row.
	for (const result of [{ actionType: 'break_block', arguments: { x: 7, y: 64, z: 0 }, state: 'FAILED', reasonCode: 'BLOCK_UNBREAKABLE' },
		{ actionType: 'look_at', arguments: { x: 7, y: 64, z: 0 }, state: 'SUCCEEDED', reasonCode: 'LOOKED' }]) forgetResourceResult(memory, at(0.5, 64, 0.5), result);
	forgetResourceResult(memory, { player: { x: 0, y: 64, z: 0 }, world: { dimension: 'minecraft:the_nether' } }, { actionType: 'break_block', arguments: { x: 7, y: 64, z: 0 }, state: 'SUCCEEDED', reasonCode: 'BLOCK_BROKEN' });
	assert.equal(knownResources(memory, at(0.5, 64, 0.5), { ids: ['cobblestone'] }).length, 1);
	// A mined vein: its start cell, and the same ore within 2 when the receipt says none of it is left in view.
	const ore = (x, y, blockId = 'minecraft:iron_ore') => ({ blockId, x, y, z: 0 });
	rememberResources(memory, at(0.5, 12, 0.5, { sighted: { veins: [ore(20, 12), ore(40, 12), ore(20, 30, 'minecraft:deepslate_iron_ore')] } }), { now: 3000 });
	forgetResourceResult(memory, at(0.5, 12, 0.5), { actionType: 'mine_vein', arguments: { x: 21, y: 13, z: 0 }, state: 'SUCCEEDED', reasonCode: 'VEIN_MINED',
		message: 'mined: 4 minecraft:iron_ore; no seen block of it is left' });
	assert.deepEqual(knownResources(memory, at(0.5, 12, 0.5), { ids: ['iron_ore', 'deepslate_iron_ore'] }).map((row) => row.x).sort((a, b) => a - b), [20, 40],
		'the vein beside the start is gone; a vein 20 blocks off and the deepslate one 18 above stay');
});

test('review: a vein run stopped part way forgets nothing; a known block ages by its game tick', async () => {
	const { forgetResourceResult, rememberKnownBlocks, newResourceMemory, RESOURCE_TTL_MS } = await import('../src/seen-resources.mjs');
	const o = { world: { dimension: 'minecraft:overworld' }, player: { x: 0.5, y: 20, z: 0.5 } };
	const memory = newResourceMemory();
	rememberKnownBlocks(memory, o, [{ blockId: 'minecraft:iron_ore', x: 3, y: 18, z: 0, tick: 100 }], { now: 1_000_000, tick: 100 });
	assert.equal(memory.rows.size, 1);
	forgetResourceResult(memory, o, { actionType: 'mine_vein', arguments: { x: 3, y: 18, z: 0 }, state: 'FAILED', reasonCode: 'LAVA_OPENED', message: 'Lava seen at 4,18,0; so far mined: 2 minecraft:iron_ore in 3.1 s' });
	assert.equal(memory.rows.size, 1, 'a stop part way says nothing about which block went: the aimed cell stays (review)');
	const kept = newResourceMemory();
	rememberKnownBlocks(kept, o, [{ blockId: 'minecraft:iron_ore', x: 3, y: 18, z: 0, tick: 100 }], { now: 1_000_000, tick: 100 });
	forgetResourceResult(kept, o, { actionType: 'mine_vein', arguments: { x: 3, y: 18, z: 0 }, state: 'FAILED', reasonCode: 'HOSTILE_NEAR', message: 'zombie 6 blocks away' });
	assert.equal(kept.rows.size, 1, 'a stop before any block keeps it');
	const old = newResourceMemory();
	rememberKnownBlocks(old, o, [{ blockId: 'minecraft:iron_ore', x: 3, y: 18, z: 0, tick: 100 }], { now: 10_000_000, tick: 100 + (RESOURCE_TTL_MS / 50) + 20 });
	assert.equal(old.rows.size, 0, 'last seen past the TTL in game time is not copied in as fresh');
});

test('a vein result that also reports its own drops still forgets the mined vein', () => {
	const memory = newResourceMemory();
	const ore = (x) => ({ blockId: 'minecraft:iron_ore', x, y: 200, z: 35 });
	rememberResources(memory, at(7.5, 200, 35.5, { sighted: { veins: [ore(10), ore(30)] } }), { now: 1000 });
	// mine_vein walks to the drops its breaks let fall before VEIN_MINED and appends what it took and left.
	forgetResourceResult(memory, at(7.5, 200, 35.5), { actionType: 'mine_vein', arguments: { x: 10, y: 200, z: 35 }, state: 'SUCCEEDED', reasonCode: 'VEIN_MINED',
		message: 'mined: 3 minecraft:iron_ore in 3.4 s; no seen block of it is left; drops: picked up 1x minecraft:raw_iron uuid=0-0-0-0-1; left 1x minecraft:raw_iron uuid=0-0-0-0-2: over lava 1 below: burns' });
	assert.deepEqual(knownResources(memory, at(7.5, 200, 35.5), { ids: ['iron_ore'] }).map((row) => row.x), [30]);
});

test('a direct replacement withdraws a remembered ore even on a simultaneous sighting or store copy', async () => {
	const { rememberKnownBlocks } = await import('../src/seen-resources.mjs');
	const ore = { blockId: 'minecraft:coal_ore', x: 3, y: 64, z: 0 };
	const stone = { ...ore, blockId: 'minecraft:stone' };
	const hit = { rayTarget: { type: 'block', ...stone } };
	const sample = (facts) => at(0.5, 64, 0.5, facts);
	for (const evidence of [{ interaction: hit }, { landmarks: [stone] }, { blocks: [stone] }]) {
		const memory = newResourceMemory();
		const read = () => knownResources(memory, sample(), { ids: ['coal_ore'] });
		rememberResources(memory, sample({ blocks: [ore] }));
		for (const other of [{ interaction: { rayTarget: { ...hit.rayTarget, x: 2 } } },
			{ interaction: hit, world: { dimension: 'minecraft:the_nether' } },
			{ interaction: hit, continuity: { rememberedSections: ['interaction'] } }]) {
			rememberResources(memory, sample(other));
			assert.equal(read().length, 1, 'only current evidence at this cell in this dimension counts');
		}
		const changed = sample({ ...evidence, sighted: { veins: [ore] } });
		rememberResources(memory, changed);
		rememberKnownBlocks(memory, changed, [ore]);
		assert.deepEqual(read(), [], JSON.stringify(evidence));
		rememberResources(memory, sample({ blocks: [ore] }));
		assert.equal(read().length, 1, 'a fresh sighting can restore the lead');
	}
});

test('old sections cannot refresh the age of a resource or restore one the body broke', () => {
	const memory = newResourceMemory();
	const ore = { blockId: 'minecraft:coal_ore', x: 3, y: 64, z: 0 };
	const seen = at(0.5, 64, 0.5, { blocks: [ore] });
	rememberResources(memory, seen, { now: 1 });
	rememberResources(memory, { ...seen, blocks: [{ ...ore, blockId: 'minecraft:stone', stale: true }] }, { now: 2 });
	assert.equal(knownResources(memory, seen).length, 1);
	rememberResources(memory, { ...seen, continuity: { rememberedSections: ['blocks'] } }, { now: RESOURCE_TTL_MS + 2 });
	assert.deepEqual(knownResources(memory, seen), []);
	rememberResources(memory, seen);
	forgetResourceResult(memory, seen, { actionType: 'break_block', arguments: ore, state: 'SUCCEEDED', reasonCode: 'BLOCK_BROKEN' });
	rememberResources(memory, { ...seen, player: { ...seen.player, dead: true }, sighted: { veins: [ore] } });
	assert.deepEqual(knownResources(memory, seen), []);
});

test('a rolled chest does not mark a replacement or another dimension opened', () => {
	const memory = newResourceMemory();
	const chest = { blockId: 'minecraft:chest', x: 3, y: 64, z: 0 };
	const atHome = at(0.5, 64, 0.5);
	const away = { ...atHome, world: { dimension: 'minecraft:the_nether' } };
	const show = (opened) => rememberResources(memory, { ...atHome, sighted: { resources: [{ ...chest, count: 1, opened }] } });
	const rows = (o = atHome) => knownResources(memory, o).map((row) => [row.id, row.opened]);
	show(true);
	rememberResources(memory, { ...away, blocks: [chest] });
	assert.deepEqual(rows(away), [['minecraft:chest', undefined]]);
	assert.deepEqual(rows(), [['minecraft:chest', true]]);
	show(false);
	assert.deepEqual(rows(), [['minecraft:chest', false]]);
	show(true);
	rememberResources(memory, { ...atHome, blocks: [{ ...chest, blockId: 'minecraft:stone' }] });
	assert.deepEqual(rows(), []);
	rememberResources(memory, { ...atHome, blocks: [chest] });
	assert.deepEqual(rows(), [['minecraft:chest', undefined]]);
	show(true);
	rememberResources(memory, { ...atHome, sighted: { blocks: [{ ...chest, blockId: 'minecraft:barrel' }] } });
	assert.deepEqual(rows(), [['minecraft:barrel', undefined]]);
	rememberResources(memory, { ...atHome, sighted: { resources: [{ ...chest, count: 1, opened: true }] } }, { now: 10 });
	rememberResources(memory, { ...atHome, blocks: [chest] }, { now: 11 + RESOURCE_TTL_MS });
	assert.deepEqual(rows(), [['minecraft:chest', undefined]], 'an expired container fact cannot be refreshed by identity alone');
});

const tunnelOre = { x: -3, y: 64, z: 1, blockId: 'minecraft:coal_ore' };
const afterTunnel = (overrides = {}) => ({
	ready: true, world: { worldId: 'mine', dimension: 'minecraft:overworld', gameTime: 42 },
	player: { x: -2.6, y: 64, z: 1.5, health: 20, gameMode: 'survival', onGround: true, pose: 'standing',
		passenger: false, horizontalCollision: false, verticalCollision: true, suffocating: false, ...overrides },
});
const beforeTunnel = () => ({ ...afterTunnel({ x: -6.5 }), world: { ...afterTunnel().world, gameTime: 40 }, blocks: [tunnelOre] });

test('live feet withdraw only the solid ore they occupy, keeping a fresh replacement', async () => {
	const { rememberKnownBlocks } = await import('../src/seen-resources.mjs');
	for (const pose of ['standing', 'crouching']) {
		const memory = newResourceMemory();
		const below = { ...tunnelOre, y: 63, blockId: 'minecraft:diamond_ore' };
		const beside = { ...tunnelOre, x: -2 };
		const prior = beforeTunnel();
		rememberResources(memory, prior);
		rememberKnownBlocks(memory, prior, [tunnelOre, below, beside]);
		const after = afterTunnel({ pose });
		rememberResources(memory, after);
		rememberKnownBlocks(memory, after, [tunnelOre, below, beside]);
		const where = () => knownResources(memory, after).map(({ x, y }) => [x, y]).sort();
		assert.deepEqual(where(), [[-2, 64], [-3, 63]]);
		rememberResources(memory, { ...afterTunnel({ x: -5.5 }), blocks: [tunnelOre] });
		assert.ok(where().some(([x, y]) => x === -3 && y === 64));
	}
});

test('live feet require current grounded survival coordinates and ordinary collision', () => {
	for (const after of [
		afterTunnel({ y: 65 }), afterTunnel({ y: 64.99999999 }), afterTunnel({ x: -3.01 }), afterTunnel({ z: 2 }), afterTunnel({ x: undefined }),
		afterTunnel({ onGround: false }), afterTunnel({ passenger: undefined }), afterTunnel({ passenger: true }), afterTunnel({ vehicle: { type: 'minecraft:boat' } }),
		afterTunnel({ horizontalCollision: true }), afterTunnel({ verticalCollision: false }), afterTunnel({ suffocating: true }),
		afterTunnel({ pose: 'swimming' }), afterTunnel({ gameMode: 'spectator' }), afterTunnel({ health: 0 }),
		{ ...afterTunnel(), ready: false }, { ...afterTunnel(), death: {} }, afterTunnel({ inWater: true }),
		{ ...afterTunnel(), position: { x: -2.6, y: 64, z: 2.5 } },
		{ ...afterTunnel(), continuity: { rememberedSections: ['world'] } },
		{ ...afterTunnel(), world: { ...afterTunnel().world, worldId: undefined } },
		{ ...afterTunnel(), continuity: { rememberedSections: ['player'] } },
		{ ...afterTunnel(), continuity: { rememberedSections: ['position'] } },
		{ ...afterTunnel(), world: { ...afterTunnel().world, dimension: 'minecraft:the_nether' } },
		{ ...afterTunnel(), blocks: [tunnelOre] },
	]) {
		const memory = newResourceMemory();
		rememberResources(memory, beforeTunnel());
		rememberResources(memory, after);
		assert.equal(knownResources(memory, beforeTunnel()).length, 1, JSON.stringify(after));
	}
});

test('live feet do not disprove a partial block, a container or an unknown ore shape', () => {
	for (const blockId of ['minecraft:oak_slab', 'minecraft:chest', 'example:thin_ore']) {
		const memory = newResourceMemory();
		rememberResources(memory, { ...beforeTunnel(), blocks: [], sighted: { resources: [{ ...tunnelOre, blockId }] } });
		rememberResources(memory, afterTunnel());
		assert.equal(knownResources(memory, afterTunnel())[0]?.id, blockId);
	}
});

test('live feet keep an old vein report or store copy from restoring a spent target', async () => {
	const { rememberKnownBlocks } = await import('../src/seen-resources.mjs');
	const memory = newResourceMemory();
	rememberResources(memory, beforeTunnel());
	rememberResources(memory, afterTunnel());
	const away = { ...afterTunnel({ x: -6.5 }), world: { ...afterTunnel().world, gameTime: 43 } };
	rememberResources(memory, { ...away, sighted: { veins: [{ ...tunnelOre, visible: 1 }] } });
	rememberKnownBlocks(memory, away, [{ ...tunnelOre, tick: 40 }], { tick: 43 });
	assert.deepEqual(knownResources(memory, away), []);
	rememberResources(memory, { ...away, blocks: [{ ...tunnelOre, lastSeenTick: 40 }] });
	assert.deepEqual(knownResources(memory, away), []);
	rememberResources(memory, { ...away, landmarks: [tunnelOre] });
	assert.equal(knownResources(memory, away).length, 1);
});
