import test from 'node:test';
import assert from 'node:assert/strict';
import { aim, aimsAtSeen, askedAgain, bagCommands, compareLines, comparePlaces, drawPlaces, groundOf, mcnemar, nextOrder, ordersByType, pickaxeOf, placedOrder, quarterOf, recordedRuns, sameTarget, signFlip, playable, rankSeen, tunnelBox, tunnelCells, tunnelCommands, turned, turnedHeading, turnedYaw } from '../../scripts/quality/lib/random-places.mjs';

const start = { at: [100.5, 64, -20.5], dim: 'minecraft:overworld', sky: true, water: false, hp: 20, food: 20, bag: [], sel: 0 };
const order = (args, more = {}) => ({ game: 'g', id: 'a', type: 'travel_to', state: 'FAILED', code: 'NO_ROUTE', args, start: { ...start, ...more } });

test('one batch name always draws the same places, and another name shares no world', () => {
	const pool = [order({ x: 110, z: -20 }), order({ yaw: 0, distance: 20 }), order({ x: 100, y: 12, z: -20 }, { at: [100.5, 20, -20.5], sky: false })];
	const [one, again, other] = ['a', 'a', 'b'].map(batch => drawPlaces({ pool, batch, places: 20 }));
	assert.deepEqual(one, again);
	assert.equal(one.length, 3);
	assert.equal(one.flatMap(world => world.places).length, 20);
	assert.equal(new Set([...one, ...other].map(world => world.seed)).size, 6);
	for (const world of one) for (const [i, a] of world.places.entries()) for (const b of world.places.slice(i + 1)) assert.ok(Math.hypot(a.center[0] - b.center[0], a.center[1] - b.center[1]) > 600);
});

test('orders that need the old game are left out', () => {
	assert.equal(playable(order({ x: 1, z: 1 })), true);
	assert.equal(playable(order({ x: 1, z: 1, retrace: true })), false);
	assert.equal(playable(order({ x: 1, z: 1, dimension: 'minecraft:the_nether' })), false);
	assert.equal(playable(order({ x: 1, z: 1 }, { hp: 0 })), false);
});

test('a turned order keeps its distance, and yaw, heading and offset turn the same way', () => {
	// Yaw 0 is south (+z); one quarter turn is west (-x), yaw 90.
	assert.deepEqual(turned([0, 10], 1).map(v => v + 0), [-10, 0]);
	assert.equal(turnedYaw(0, 1), 90);
	assert.equal(turnedYaw(90, 3), 0);
	assert.equal(turnedHeading('south', 1), 'west');
	assert.equal(turnedHeading('east', 1), 'south');
	assert.equal(turnedHeading('auto', 1), 'auto');
	const place = { turn: 1, from: order({ x: 100.5, y: 60, z: -10.5, boundaryX: 100, boundaryZ: -21, boundaryRadius: 30 }) };
	const out = placedOrder(place, [0.5, 80, 0.5]);
	assert.deepEqual([out.x, out.y, out.z], [-9.5, 76, 0.5]);
	assert.equal(out.boundaryRadius, 30);
	const dig = placedOrder({ turn: 0, from: { ...order({ x: 95, z: -18 }), type: 'dig_to' } }, [0.5, 80, 0.5]);
	assert.deepEqual([dig.x, dig.z], [-5, 3]);
});

test('a tunnel start gets an open way to where the recorded walk aimed, or the stair it came down', () => {
	const way = (args, more = {}) => ({ from: order(args), turn: 0, stairs: 0, openWay: true, ...more });
	const { cells, end } = tunnelCells(way({ x: 104.5, y: 62, z: -23.5 }), [0.5, 20, 0.5]);
	assert.deepEqual(end, [4, 18, -3]);
	assert.equal(cells.length, 8);
	for (const [i, cell] of cells.slice(1).entries()) {
		assert.equal(Math.abs(cell[0] - cells[i][0]) + Math.abs(cell[2] - cells[i][2]), 1);
		assert.ok(Math.abs(cell[1] - cells[i][1]) <= 1);
	}
	for (const place of [way({ x: 104.5, y: 62, z: -23.5 }, { openWay: false }), way({ x: 101.5, y: 74, z: -20.5 }), way({ yaw: 0, distance: 40 })]) {
		const stair = tunnelCells(place, [0.5, 20, 0.5]);
		assert.equal(stair.end, null);
		assert.deepEqual(stair.cells.at(-1), [0, 28, 8]);
	}
	assert.equal(tunnelCommands(cells).length, 16);
	assert.deepEqual(tunnelBox(cells), [-2, 16, -5, 6, 24, 2]);
});

test('an order asked again still aims at its first end point', () => {
	assert.deepEqual(askedAgain({ yaw: 90, distance: 80, build: false }, [0.5, 64, 10.5]), { x: -79.5, z: 10.5, tolerance: 3, build: false });
	const absolute = { x: 1, z: 2 };
	assert.equal(askedAgain(absolute, [0, 0, 0]), absolute);
});

test('a near target becomes the seen block most like it, a far one keeps its offset', () => {
	const place = { turn: 0, from: order({ x: 110.5, y: 65, z: -20.5 }) }, want = aim(place);
	assert.equal(aimsAtSeen(want), true);
	assert.equal(aimsAtSeen({ dx: 90, dz: 0, dy: 0 }), false);
	assert.equal(aimsAtSeen({ dx: 9, dz: 0, dy: null }), false);
	const seen = [{ x: 2, y: 70, z: 0, blockId: 'stone' }, { x: 0, y: 70, z: 10, blockId: 'dirt' }, { x: 0, y: 70, z: 10, blockId: 'dirt' }, { x: 0, y: 69, z: 10, blockId: 'minecraft:lava' }];
	const ranked = rankSeen(seen, [0.5, 70, 0.5], want);
	assert.deepEqual(ranked.map(row => row.blockId), ['dirt', 'stone']);
	assert.deepEqual(placedOrder(place, [0.5, 70, 0.5], { ...ranked[0], y: 71 }), { x: 0.5, y: 71, z: 10.5 });
});

test('the bag goes back slot by slot with its wear', () => {
	assert.deepEqual(bagCommands('Probe', { sel: 6, bag: [['mainhand', 'stone_pickaxe', 1, 40], [0, 'dirt', 12, 0], [9, 'coal', 3, 0], ['offhand', 'shield', 1, 0], ['chest', 'iron_chestplate', 1, 5]] }), [
		'item replace entity Probe hotbar.6 with minecraft:stone_pickaxe[minecraft:damage=40] 1', 'item replace entity Probe hotbar.0 with minecraft:dirt 12',
		'item replace entity Probe inventory.0 with minecraft:coal 3', 'item replace entity Probe weapon.offhand with minecraft:shield 1',
		'item replace entity Probe armor.chest with minecraft:iron_chestplate[minecraft:damage=5] 1']);
});

test('the paired test matches exact values', () => {
	assert.equal(mcnemar(0, 0), 1);
	assert.equal(mcnemar(5, 5), 1);
	assert.ok(Math.abs(mcnemar(0, 6) - 0.03125) < 1e-12);
	assert.ok(Math.abs(mcnemar(3, 12) - 0.03515625) < 1e-12);
	assert.ok(mcnemar(20, 60) < 1e-4);
});

const move = (min, at, args, more = {}) => ({ ...order(args, { at }), id: String(min), min, ms: 1000, msg: '', endAt: at, ...more });

test('a first ask is one given where nothing had failed close by, and each order knows the one before it', () => {
	const pool = [
		move(1, [0, 64, 0], { x: 30, z: 0 }), move(1.1, [2, 64, 0], { x: 31, z: 1, build: true }), move(1.2, [3, 64, 0], { x: 0, z: 40 }, { state: 'SUCCEEDED', code: 'ARRIVED', endAt: [0, 64, 40] }),
		move(2, [0, 64, 40], { x: 5, z: 40 }, { state: 'CANCELLED', code: 'ACTION_CANCELLED' }), move(3, [0, 64, 41], { x: 9, z: 60 }), move(4, [400, 64, 0], { x: 420, z: 0 })
	];
	const { first, links } = recordedRuns(pool);
	assert.deepEqual(first.map(row => row.min), [1, 3, 4]);
	assert.deepEqual(links.map(link => [link.next.id, link.again, link.after.done]), [['1.1', true, false], ['1.2', false, false], ['3', false, true]]);
	assert.equal(links[0].pauseS, 5);
});

test('the next order copies how the games went on, turned to lie the same way to the last order', () => {
	const link = (code, args, more = {}) => ({ after: { type: 'travel_to', code, done: code === 'ARRIVED', args: { yaw: 0, distance: 20 }, start: { at: [0, 64, 0] } }, ground: 'top', pickaxe: 0, again: false, pauseS: 1,
		next: { game: 'g', id: code, type: 'travel_to', args, start: { at: [0, 64, 0], dim: 'minecraft:overworld' } }, ...more });
	const links = [...Array(8).fill(link('NO_ROUTE', { yaw: 90, distance: 10 })), ...Array(8).fill(link('ARRIVED', { x: 0, z: 12 }))];
	const last = { type: 'travel_to', code: 'NO_ROUTE', done: false, order: { yaw: 90, distance: 40 }, start: [100, 64, 100] }, body = { at: [90, 64, 100], dim: 'minecraft:overworld', pickaxe: 0 };
	const next = nextOrder({ links, id: 'p', position: 2, last, body });
	assert.equal(next.from.id, 'NO_ROUTE');
	assert.equal(next.turn, 1);
	assert.equal(placedOrder(next, body.at).yaw, -180);
	assert.deepEqual(next, nextOrder({ links, id: 'p', position: 2, last, body }));
	assert.equal(nextOrder({ links, id: 'p', position: 2, last: { ...last, code: 'ARRIVED', done: true }, body }).from.id, 'ARRIVED');
	const repeat = links.map(one => ({ ...one, again: true }));
	assert.equal(nextOrder({ links: repeat, id: 'p', position: 2, last, body }).again, true);
	assert.equal(nextOrder({ links: repeat, id: 'p', position: 2, last: { ...last, code: 'ARRIVED', done: true, order: { x: 1, z: 2 } }, body }).again, false);
	const mining = Array(8).fill({ ...links[0], pickaxe: 2, next: { ...links[0].next, id: 'mine' } });
	assert.equal(nextOrder({ links: [...links, ...mining], id: 'p', position: 2, last, body: { ...body, pickaxe: 2 } }).from.id, 'mine');
	assert.equal(pickaxeOf({ bag: [[0, 'stone_pickaxe', 1, 0], [1, 'dirt', 9, 0]] }), 1);
	assert.equal(quarterOf({ x: 0, z: 9 }, [0, 0, 0]), 0);
	assert.equal(quarterOf({ y: 5 }, [0, 0, 0]), null);
	assert.equal(groundOf({ dim: 'minecraft:overworld', at: [0, 20, 0] }), 'under');
	assert.deepEqual(sameTarget({ x: 1, z: 2, build: true, timeoutMs: 9 }, last), { build: true, timeoutMs: 9, x: 60, z: 100, tolerance: 3 });
});

test('the paired test on places is exact', () => {
	assert.equal(signFlip([]), 1);
	assert.equal(signFlip([1, 1, 1]), 0.25);
	assert.equal(signFlip([2, -1, 0]), 1);
	assert.ok(Math.abs(signFlip([1, 1, 1, 1, 1, 1, 1, -1]) - mcnemar(7, 1)) < 1e-12);
});

test('a comparison leaves lost places out on both sides and refuses when one bot lost clearly more', () => {
	const names = Array.from({ length: 200 }, (_, i) => `p${i}`), side = (finished, lost = 0) => new Map(names.map((name, i) => [name, i < lost ? { name, error: 'gone' } : { name, planned: 4, finished, deaths: 0 }]));
	const fair = comparePlaces(names, side(3, 2), side(2, 3));
	assert.deepEqual([fair.invalid, fair.places, fair.lostA, fair.lostB, fair.finishedA, fair.finishedB, fair.gap], [null, 197, 2, 3, 75, 50, -25]);
	assert.match(comparePlaces(names, side(3), side(3, 8)).invalid, /one side/);
	assert.match(comparePlaces(names, side(3, 11), side(3, 11)).invalid, /more than 5%/);
	const missing = side(3); for (const name of names.slice(0, 11)) missing.delete(name);
	assert.equal(comparePlaces(names, side(3), missing).lostB, 11);
});

test('the comparison says in words which build finishes more, and only when the difference is clear', () => {
	const names = Array.from({ length: 40 }, (_, i) => `p${i}`);
	const side = finished => new Map(names.map(name => [name, { name, planned: 2, finished, deaths: 0, orders: [{ type: 'travel_to', done: finished > 0 }, { type: 'dig_to', done: finished > 1 }] }]));
	const lines = (one, two) => compareLines({ ...comparePlaces(names, side(one), side(two)), byType: { old: ordersByType(side(one)), new: ordersByType(side(two)) } });
	assert.match(lines(1, 2)[0], /^BETTER/);
	assert.match(lines(2, 1)[0], /^WORSE/);
	assert.match(lines(1, 1)[0], /^NOT SHOWN/);
	assert.match(lines(1, 2).at(-1), /digs: old 0% of 40, new 100% of 40/);
	assert.match(compareLines({ ...comparePlaces(names, side(1), new Map()), byType: { old: {}, new: {} } })[0], /^INVALID/);
});
