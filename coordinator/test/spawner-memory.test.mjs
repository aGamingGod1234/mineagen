import assert from 'node:assert/strict';
import test from 'node:test';
import { blazeCages, forgetBrokenSpawners, forgetMinedSpawner, rememberSpawner, visibleCages } from '../src/spawner-evidence.mjs';

// What the bot remembers of the mob spawners it saw: where they are, which mob, and which are broken. A few thousand
// random sightings and breaks are followed by a plain list kept beside it, on few enough cells that they meet often.
const SPAWNER = 'minecraft:spawner', NETHER = 'minecraft:the_nether', OVERWORLD = 'minecraft:overworld';
const SPOTS = [[5, 64, 5], [5, 64, 6], [5, 65, 5], [6, 64, 5], [-5, 64, 5]];

function dice(seed) {
	let state = seed;
	return (sides) => { state = (Math.imul(state, 1103515245) + 12345) >>> 0; return Math.floor(state / 4294967296 * sides); };
}
const place = ([x, y, z]) => ({ x, y, z });
const mined = (at, rest = {}) => ({ actionType: 'break_block', state: 'SUCCEEDED', reasonCode: 'BLOCK_BROKEN', arguments: place(at), ...rest });

/** Things that are no spawner, on the spawners' own cells: nothing here may touch them. */
const others = () => SPOTS.flatMap((at) => [NETHER, OVERWORLD].map((dimension) => ({ id: 'minecraft:chest', dimension, ...place(at) })));

test('random sightings and breaks leave what a plain list says', () => {
	const roll = dice(24), counts = { new: 0, told: 0, back: 0, broken: 0, mined: 0, nothing: 0 };
	for (let round = 0; round < 60; round += 1) {
		const known = { structuresSeen: others() }, list = [];
		for (let step = 0; step < 50; step += 1) {
			const at = SPOTS[roll(SPOTS.length)], dimension = roll(2) ? NETHER : OVERWORLD, mob = [undefined, 'minecraft:blaze', 'minecraft:zombie'][roll(3)];
			const row = list.find((r) => r.dimension === dimension && r.at === at);
			const kind = roll(4), where = `round ${round}, step ${step}`;
			let changed, expected;
			if (kind < 2) {
				const seen = { ...place(at), ...(mob && (roll(2) ? { mob } : { appearance: { mob } })) };
				changed = rememberSpawner(known, dimension, seen);
				expected = !row || row.gone || mob !== undefined && mob !== row.mob;
				counts[!row ? 'new' : row.gone ? 'back' : expected ? 'told' : 'nothing'] += 1;
				if (!row) list.push({ dimension, at, mob, gone: false });
				else { row.gone = false; row.mob = mob ?? row.mob; }
			} else {
				expected = row !== undefined && !row.gone;
				changed = kind === 2 ? forgetMinedSpawner(known, dimension, mined(at))
					: forgetBrokenSpawners(known, { ready: true, world: { dimension }, blocks: [{ blockId: 'minecraft:netherrack', ...place(at) }] });
				counts[!expected ? 'nothing' : kind === 2 ? 'mined' : 'broken'] += 1;
				if (row) row.gone = true;
			}
			assert.equal(changed, expected, where);
			assert.deepEqual(known.structuresSeen, [...others(), ...list.map((r) => ({ id: SPAWNER, dimension: r.dimension, ...place(r.at),
				...(r.mob ? { mob: r.mob } : {}), ...(r.gone ? { gone: true } : {}) }))], where);
		}
	}
	for (const [kind, count] of Object.entries(counts)) assert.ok(count > 100, `${kind} happened often enough: ${count}`);
});

test('the seventeenth spawner of a dimension pushes out its oldest, and only that one', () => {
	const known = { structuresSeen: others() }, elsewhere = [];
	for (let i = 0; i < 3; i += 1) rememberSpawner(known, OVERWORLD, { x: i, y: 30, z: 0 });
	elsewhere.push(...known.structuresSeen);
	for (let i = 0; i < 20; i += 1) assert.equal(rememberSpawner(known, NETHER, { x: i, y: 70, z: 9 }), true);
	assert.deepEqual(known.structuresSeen.slice(0, elsewhere.length), elsewhere);
	assert.deepEqual(known.structuresSeen.slice(elsewhere.length).map((r) => r.x), Array.from({ length: 16 }, (_, i) => i + 4));
});

test('only a finished break of that very cell counts as mined', () => {
	const at = SPOTS[0], cage = () => ({ structuresSeen: [{ id: SPAWNER, dimension: NETHER, ...place(at) }] });
	const no = [undefined, mined(at, { actionType: 'dig_to' }), mined(at, { state: 'FAILED' }), mined(at, { reasonCode: 'BLOCK_CHANGED' }),
		mined(at, { arguments: undefined }), ...['x', 'y', 'z'].flatMap((axis) => [1, -1, 0.5].map((by) => mined(at, { arguments: { ...place(at), [axis]: place(at)[axis] + by } })))];
	for (const receipt of no) {
		const known = cage();
		assert.equal(forgetMinedSpawner(known, NETHER, receipt), false, JSON.stringify(receipt));
		assert.deepEqual(known, cage());
	}
	assert.equal(forgetMinedSpawner(cage(), OVERWORLD, mined(at)), false);
	assert.equal(forgetMinedSpawner(cage(), NETHER, mined(at)), true);
	for (const axis of ['x', 'y', 'z']) assert.equal(rememberSpawner({ structuresSeen: [] }, NETHER, { ...place(at), [axis]: 0.5 }), false, `${axis} is no block`);
});

test('a spawner is only known broken from a block seen there now', () => {
	const at = SPOTS[0], cage = () => ({ structuresSeen: [{ id: SPAWNER, dimension: NETHER, ...place(at) }] });
	const view = (block = {}, rest = {}) => ({ ready: true, world: { dimension: NETHER, gameTime: 500 }, blocks: [{ blockId: 'minecraft:netherrack', ...place(at), ...block }], ...rest });
	const no = [view({ blockId: SPAWNER }), view({ blockId: undefined }), view({ visible: false }), view({ remembered: true }), view({ dimension: OVERWORLD }), view({ lastSeenTick: 400 }),
		view({}, { continuity: { rememberedSections: ['blocks'] } }), view({}, { blocks: undefined }), view({}, { world: { dimension: OVERWORLD, gameTime: 500 } }), null,
		...['x', 'y', 'z'].map((axis) => view({ [axis]: place(at)[axis] + 1 }))];
	for (const o of no) {
		const known = cage();
		assert.equal(forgetBrokenSpawners(known, o), false, JSON.stringify(o));
		assert.deepEqual(known, cage());
	}
	assert.equal(forgetBrokenSpawners(cage(), view()), true);
	assert.equal(forgetBrokenSpawners(cage(), view({ dimension: NETHER, lastSeenTick: 500 })), true);
});

test('spawners in view come from each part of the view that is not carried over', () => {
	const cage = (x) => ({ blockId: SPAWNER, x, y: 64, z: 0 }), stone = { blockId: 'minecraft:stone', x: 9, y: 64, z: 0 };
	const view = (rest = {}, ...carried) => ({ ready: true, player: { health: 20 }, world: { dimension: NETHER }, sighted: { blocks: [cage(1), stone] }, landmarks: [cage(2), stone], blocks: [cage(3), stone],
		continuity: { rememberedSections: carried }, ...rest });
	const seen = (o) => visibleCages(o).map((r) => r.x);
	assert.deepEqual(seen(view()), [1, 2, 3]);
	assert.deepEqual(seen(view({}, 'sighted')), [2, 3]);
	assert.deepEqual(seen(view({}, 'landmarks')), [1, 3]);
	assert.deepEqual(seen(view({}, 'blocks')), [1, 2]);
	for (const o of [view({}, 'world'), view({ ready: false }), view({ ready: undefined }), view({ player: { health: 0 } }), null]) assert.deepEqual(visibleCages(o), []);
});

test('which remembered spawners are worth going to for blazes', () => {
	const at = SPOTS[0], fortress = { x: 0, y: 64, z: 0 };
	const row = (rest = {}) => ({ id: SPAWNER, dimension: NETHER, ...place(at), ...rest });
	const found = (o, r, near = fortress) => blazeCages(o, [r], near).length;
	const seen = (blockId, dimension = NETHER) => ({ ready: true, world: { dimension }, blocks: [{ blockId, ...place(at) }] });
	for (const good of [row(), row({ mob: 'minecraft:blaze' }), row({ dimension: undefined }), { kind: 'spawner', ...place(at) }]) assert.equal(found({}, good), 1, JSON.stringify(good));
	for (const bad of [row({ mob: 'minecraft:zombie' }), row({ gone: true }), row({ dimension: OVERWORLD }), row({ nether: false }), row({ x: 0.5 }), row({ id: 'minecraft:chest' }), row({ x: 65 })])
		assert.equal(found({}, bad), 0, JSON.stringify(bad));
	assert.equal(found({}, row(), null), 0, 'no fortress seen: an unknown spawner is no lead');
	assert.equal(found({}, row({ mob: 'minecraft:blaze' }), null), 1, 'a blaze spawner is one anywhere');
	assert.equal(found({}, row({ x: 200, y: 64, z: 0, mob: 'minecraft:blaze' })), 1);
	assert.equal(found({}, row({ x: 201, y: 64, z: 0, mob: 'minecraft:blaze' })), 0, 'too far to be this fortress');
	assert.equal(found(seen('minecraft:netherrack'), row()), 0, 'another block is there now');
	assert.equal(found(seen('minecraft:netherrack', OVERWORLD), row()), 1, 'that block is in another world');
	assert.ok(found(seen(SPAWNER), row({ gone: true })) > 0, 'seen there again');
	assert.equal(found(seen(SPAWNER, OVERWORLD), row({ gone: true })), 0);
});
