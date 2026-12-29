import test from 'node:test';
import assert from 'node:assert/strict';
import { aim, aimsAtSeen, asCounted, askedAgain, bagCommands, beginsAtGoal, cameOut, causesOf, comparePlaces, drawPlaces, freeFinish, groundOf, judgeSide, lostServers, mcnemar, minutesOf, nextOrder, nextPlay, orderAfterOrder, orderRuleProblem, ordersByType, pickaxeOf, placedOrder, playPlan, playable, quarterOf, rankSeen, recordedRuns, sameTarget, seatPlan, seenGoals, sideLines, sideOrder, sieved, signFlip, stopsOf, switchesNotTaken, tunnelBox, tunnelCells, tunnelCommands, turned, turnedBack, turnedHeading, turnedYaw, withHiddenDeath, withWholeTimes, withoutTurnedBack } from '../../scripts/quality/lib/random-places.mjs';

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
	// The same spot on the map at another height is another target.
	const height = y => recordedRuns([move(1, [0, 64, 0], { x: 10, y: 40, z: 0 }), move(1.1, [2, 64, 0], { x: 10, y, z: 0 })]).links[0].again;
	assert.deepEqual([height(40), height(64), height(undefined)], [true, false, true]);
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

test('a side is kept when it clearly finishes more at no cost in deaths or time, and the lines say why not', () => {
	const names = Array.from({ length: 40 }, (_, i) => `p${i}`), order = (type, done, gameSeconds) => ({ type, done, died: false, code: done ? 'ARRIVED' : 'NO_ROUTE', gameSeconds, start: [0, 64, 0], lowestAir: done ? 300 : 0 });
	const side = (finished, { seconds = 30, deaths = 0, blocksPlaced = 5 } = {}) => new Map(names.map(name => [name, { name, planned: 2, finished, deaths, blocksPlaced, orders: [order('travel_to', finished > 0, seconds), order('dig_to', finished > 1, seconds)] }]));
	const judge = (one, two) => ({ ...judgeSide(names, one, two), byType: { main: ordersByType(one), side: ordersByType(two) } });
	const better = judge(side(1), side(2));
	assert.equal(better.verdict, 'KEEP');
	assert.deepEqual([better.costs.main.minutesPerFinished, better.costs.side.minutesPerFinished, better.costs.side.blocksPlaced], [1, 0.5, 200]);
	assert.deepEqual([better.costs.main.stops, better.costs.side.stops], [{ NO_ROUTE: 40 }, {}]);
	assert.match(sideLines('wade', better)[0], /^wade: KEEP$/);
	assert.match(sideLines('wade', better)[8], /digs: 0% of 40 to 100% of 40/);
	assert.match(sideLines('wade', better)[9], /NO_ROUTE 40 to 0/);
	assert.match(sideLines('wade', better)[7], /drownings 0 to 0; places where the breath ran out 40 to 0/);
	assert.match(sideLines('wade', better)[2], /first orders alone: 40 to 40 of 40 finished \(p 1\); .*tool: 0 to 0/);
	assert.match(sideLines('wade', better, { look: true })[0], /FIRST LOOK, no verdict/);
	assert.match(sideLines('wade', sieved(better), { quick: true })[0], /^wade: QUICK WAY, a sieve and no verdict$/);
	assert.deepEqual([sieved(better).verdict, sieved(better).missed, sieved(better).finishedB], [undefined, undefined, better.finishedB]);
	assert.deepEqual(judge(side(1), side(1)).missed, ['not shown to finish more']);
	assert.deepEqual(judge(side(2), side(1)).missed, ['not shown to finish more', 'more time lost in unfinished orders']);
	assert.deepEqual(judge(side(1), side(2, { deaths: 1 })).missed, ['more deaths']);
	// Luck alone may cost a side 4 deaths and a twentieth of its time.
	const some = (deaths, cause) => new Map([...side(2)].map(([name, row], i) => [name, i < deaths ? { ...row, deaths: 1, hits: { byAttacker: { [`minecraft:${cause}`]: { lethal: 1 }, 'minecraft:spider': { lethal: 0 } } } } : row]));
	assert.deepEqual([judge(side(1), some(4, 'lava')).verdict, judge(side(1), some(5, 'lava')).verdict], ['KEEP', 'NOT KEPT']);
	assert.deepEqual([judge(side(1), some(1, 'lava')).newCauses, judge(some(1, 'lava'), some(2, 'lava')).newCauses], [['lava'], []]);
	assert.deepEqual(judgeSide(names, side(1), some(1, 'lava'), { mainDiedOf: ['lava'] }).newCauses, []);
	assert.match(sideLines('wade', judge(side(1), some(1, 'lava'))).at(-1), /deaths of wade: p0 lava; NEVER SEEN ON MAIN: lava/);
	// The one order both finish may take 5% longer; the time in the order only this side finishes is free.
	assert.deepEqual([judge(side(1), side(2, { seconds: 31 })).missed, judge(side(1), side(2, { seconds: 32 })).missed], [[], ['slower at orders both finish']]);
	assert.deepEqual(better.minutes, { both: { orders: 40, main: 20, side: 20 }, shared: { orders: 40, main: 20, side: 20 }, lost: { main: 20, side: 0 }, only: { main: 0, side: 20 } });
	assert.deepEqual(judge(side(1), side(2, { seconds: null })).missed, ['game time unknown']);
	assert.equal(judge(side(1), side(2, { blocksPlaced: null })).costs.side.blocksPlaced, null);
	// A place whose blocks were never counted is left out on both sides, not the whole number.
	const hole = judge(side(1), new Map([...side(2)].map(([name, row], i) => [name, i ? row : { ...row, blocksPlaced: undefined }])));
	assert.deepEqual([hole.costs.main.blocksPlaced, hole.costs.side.blocksPlaced], [195, 195]);
	assert.match(sideLines('wade', hole).join('\n'), /blocks placed 195 to 195 \(counted at 39 of 40 places\)/);
	assert.match(sideLines('wade', judge(side(1), new Map()), { look: true })[0], /INVALID/);
	assert.match(sideLines('wade', sieved(judge(side(1), new Map())), { quick: true })[0], /INVALID/);
});

test('a switch counts as taken only when every server of the side reports the value asked for and main does not', () => {
	const asked = { 'travel.wayOn': 'on', 'travel.tries': 80 }, right = new Set(['travel.wayOn=on', 'travel.tries=80', 'dig.other=off']), main = new Set(['dig.other=off']);
	const missed = (servers, of = main) => switchesNotTaken(asked, servers, of);
	assert.deepEqual(missed([right, right]), [], 'a switch main has not heard of yet');
	assert.deepEqual(missed([right], new Set(['travel.wayOn=off', 'travel.tries=32'])), []);
	assert.deepEqual(missed([right, new Set(['travel.wayOn=off', 'travel.tries=80'])]), ['travel.wayOn'], 'one server');
	assert.deepEqual(missed([new Set(['travel.wayOn=off', 'travel.tries=32'])]), ['travel.wayOn', 'travel.tries'], 'all servers alike, but not as asked');
	assert.deepEqual(missed([right, new Set()]), ['travel.wayOn', 'travel.tries'], 'a server that says nothing');
	assert.deepEqual(missed([]), ['travel.wayOn', 'travel.tries']);
	assert.deepEqual(missed([right], new Set(['travel.wayOn=on'])), ['travel.wayOn'], 'main had it on as well');
	assert.deepEqual(switchesNotTaken(asked, [right], new Set(['travel.wayOn=on']), { 'travel.wayOn': 'on' }), [], 'the build it is measured against was asked for it too');
	assert.deepEqual(switchesNotTaken(asked, [new Set(['travel.wayOn=off', 'travel.tries=80'])], new Set(['travel.wayOn=on']), { 'travel.wayOn': 'on' }), ['travel.wayOn'], 'and still every server must have it');
});

test('time lost in unfinished orders may grow by half a minute for each extra order finished, or by luck', () => {
	const names = Array.from({ length: 40 }, (_, i) => `p${i}`), order = (done, gameSeconds) => ({ type: 'dig_to', done, died: false, code: done ? 'ARRIVED' : 'NO_ROUTE', gameSeconds, start: [0, 64, 0] });
	const side = (...orders) => new Map(names.map(name => [name, { name, planned: 3, finished: orders.filter(o => o.done).length, deaths: 0, orders }]));
	const main = side(order(true, 30), order(false, 10), order(false, 10));
	assert.deepEqual(judgeSide(names, main, side(order(true, 30), order(true, 500), order(false, 49))).missed, []);
	assert.deepEqual(judgeSide(names, main, side(order(true, 30), order(true, 500), order(false, 51))).missed, ['more time lost in unfinished orders']);
	// With no extra orders, 40 places have a tenth of the 15 minutes that luck moves on 400.
	assert.deepEqual([12, 13].map(seconds => judgeSide(names, main, side(order(true, 30), order(false, seconds), order(false, 10))).missed.length), [1, 2]);
});

test('a side that finishes more first orders but wears its tool out sooner may join, except as the combined version', () => {
	const names = Array.from({ length: 40 }, (_, i) => `p${i}`), order = (done, code = 'NO_ROUTE') => ({ type: 'dig_to', done, died: false, code: done ? 'ARRIVED' : code, gameSeconds: 30, start: [0, 64, 0] });
	const side = (first, second, code) => new Map(names.map(name => [name, { name, planned: 2, finished: first + second, deaths: 0, orders: [order(Boolean(first)), order(Boolean(second), code)] }]));
	const main = side(0, 1), worn = side(1, 0, 'TOOL_WORN');
	assert.equal(judgeSide(names, main, worn).verdict, 'MAY JOIN');
	assert.equal(judgeSide(names, main, worn, { combined: true }).verdict, 'NOT KEPT');
	assert.equal(judgeSide(names, main, side(1, 0, 'WATER_AHEAD')).verdict, 'NOT KEPT');
	assert.equal(judgeSide(names, side(1, 0), side(1, 0, 'TOOL_WORN')).verdict, 'NOT KEPT');
});

test('a tunnel by heading and length that turned back does not count as finished', () => {
	const tunnel = (heading, end, more = {}) => ({ type: 'dig_to', code: 'DIG_LIMIT_REACHED', done: true, order: { heading, maxBlocks: 32 }, start: [0.5, 40, 0.5], end, ...more });
	assert.deepEqual([tunnel('east', [16.5, 40, 0.5]), tunnel('east', [8.5, 40, 0.5]), tunnel('east', [-6.5, 40, 0.5]), tunnel('north', [0.5, 40, -15.5]), tunnel('north', [0.5, 40, 16.5]), tunnel('west', [0.5, 40, 0.5], { done: false })].map(turnedBack), [false, false, true, false, true, false]);
	// The length is the one this side was given, not the recorded one.
	assert.deepEqual([tunnel('east', [8.5, 40, 0.5], { given: { heading: 'east', maxBlocks: 64 } }), tunnel('east', [-6.5, 40, 0.5], { order: { heading: 'east' }, given: { heading: 'east', maxBlocks: 64 } })].map(turnedBack), [true, true]);
	const row = withoutTurnedBack({ name: 'a', planned: 2, finished: 2, orders: [tunnel('east', [-6.5, 40, 0.5]), { type: 'travel_to', code: 'ARRIVED', done: true }] });
	assert.deepEqual([row.finished, row.orders.map(order => order.done)], [1, [false, true]]);
	assert.deepEqual(stopsOf([row]), { DIG_LIMIT_REACHED: 1 });
});

test('only the same order from the same spot is compared for time', () => {
	const order = (id, x, gameSeconds, spot = 0) => ({ type: 'travel_to', done: true, died: false, code: 'ARRIVED', gameSeconds, order: { x }, recorded: { id }, start: [spot, 64, 0] });
	const row = (...orders) => ({ orders });
	const pairs = [[row(order('a', 1, 60), order('b', 2, 60), order('c', 3, 60), order('e', 5, 60)), row(order('a', 1, 120, 2), order('d', 9, 600), order('c', 4, 600), order('e', 5, 60, 4))]];
	assert.deepEqual(minutesOf(pairs), { both: { orders: 1, main: 1, side: 2 }, shared: { orders: 4, main: 4, side: 23 }, lost: { main: 0, side: 0 }, only: { main: 3, side: 21 } });
});

test('a side is not kept when over a third of the shared orders were not the same', () => {
	const names = Array.from({ length: 40 }, (_, i) => `p${i}`), order = (done, id = 'a') => ({ type: 'dig_to', done, died: false, code: done ? 'ARRIVED' : 'NO_ROUTE', gameSeconds: 30, order: {}, recorded: { id }, start: [0, 64, 0] });
	const rows = make => new Map(names.map((name, i) => { const orders = make(i); return [name, { name, planned: 2, orders, finished: orders.filter(({ done }) => done).length, deaths: 0, damage: 0 }]; }));
	const main = rows(() => [order(true), order(false)]), judged = other => judgeSide(names, main, rows(i => [order(true, i < other ? 'b' : 'a'), order(true)]));
	assert.equal(judged(13).verdict, 'KEEP');
	assert.equal(judged(14).verdict, 'NOT KEPT');
	assert.match(judged(14).missed.join(), /time limit could not be judged/);
	assert.ok(sideLines('x', { ...judged(14), byType: { main: {}, side: {} } }).some(line => /14 of the 40 orders both finished .* could not be judged/.test(line)));
});

test('an order takes the time the world counted, with what a reflex held up', () => {
	const row = { name: 'p', orders: [{ gameSeconds: 5, rates: { gameTicks: 200 } }, { gameSeconds: 5, rates: null }, { gameSeconds: 5, rates: { gameTicks: null } }] };
	assert.deepEqual(withWholeTimes(row).orders.map(order => order.gameSeconds), [10, null, null], 'no clock: unknown, not the shorter time of the receipt');
	assert.deepEqual(withWholeTimes({ name: 'p', error: 'x' }), { name: 'p', error: 'x' });
});

test('servers lost at the first try count by world, whatever a replay brought home', () => {
	assert.equal(lostServers(['w1'], []), null);
	assert.equal(lostServers(['w1', 'w2'], ['w1', 'w2', 'w3', 'w4']), null);
	assert.match(lostServers([], ['w1', 'w2', 'w3', 'w4', 'w5', 'w6']), /clearly more servers/);
	assert.equal(comparePlaces([], new Map(), new Map()).invalid, 'no place left to judge');
});

test('an order rule may not make an order easier to finish', () => {
	for (const set of [{ tolerance: 30 }, { maxBlocks: 16 }, { stopWhenSeen: null }, { timeoutMs: 900000 }, { x: 1 }]) assert.match(orderRuleProblem([{ type: 'dig_to', when: {}, set }]), /may not change/);
	assert.equal(orderRuleProblem([{ type: 'dig_to', when: { discard: ['minecraft:dirt'] }, set: { sealFluids: true } }]), null);
	assert.deepEqual(sideOrder([{ type: 'dig_to', when: { discard: ['minecraft:dirt'] }, set: { sealFluids: true } }], 'dig_to', { discard: ['minecraft:dirt'] }), { discard: ['minecraft:dirt'], sealFluids: true });
});

test('the orders a death cut off count as stopped by it', () => {
	assert.deepEqual(stopsOf([{ planned: 4, orders: [{ done: true }, { done: false, died: true, code: 'DANGER' }] }]), { DIED: 3 });
});

test('a climb that came out on open ground has nothing left to climb; one that ends in a ravine or under a mob has', () => {
	const stop = { code: 'OPEN_SKY_REACHED', died: false, end: [0, 67, 0] };
	assert.equal(cameOut(stop, 'minecraft:overworld'), true);
	for (const [other, dim] of [[{ ...stop, end: [0, 40, 0] }, 'minecraft:overworld'], [{ ...stop, died: true }, 'minecraft:overworld'], [{ ...stop, code: 'NO_ROUTE' }, 'minecraft:overworld'], [{ ...stop, end: null }, 'minecraft:overworld'], [stop, 'minecraft:the_nether']]) assert.equal(cameOut(other, dim), false);
});

test('a side rule changes the settings of the orders it names, never where they aim', () => {
	const rules = [{ type: 'travel_to', when: { build: false }, set: { build: true, thinkMs: null } }, { type: 'travel_to', when: { build: true }, set: { fightThrough: true } }];
	assert.equal(orderRuleProblem(rules), null);
	assert.deepEqual(sideOrder(rules, 'travel_to', { x: 1, build: false, thinkMs: 5 }), { x: 1, build: true });
	assert.deepEqual(sideOrder(rules, 'dig_to', { x: 1, build: false }), { x: 1, build: false });
	assert.deepEqual(sideOrder(undefined, 'dig_to', { x: 1 }), { x: 1 });
	assert.deepEqual(sideOrder([{ type: 'dig_to', when: { stopWhenSeen: null }, set: { maxBlocks: 64 } }], 'dig_to', { y: 3 }), { y: 3, maxBlocks: 64 });
	assert.match(orderRuleProblem([{ type: 'travel_to', when: {}, set: { yaw: 3 } }]), /may not change yaw/);
	assert.match(orderRuleProblem([{ type: 'travel_to', when: {}, set: { boundaryX: 3 } }]), /boundaryX/);
	assert.match(orderRuleProblem([{ type: 'gather', when: {}, set: { a: 1 } }]), /type must be/);
});

test('every side plays every world once, near the others, and takes each turn equally often', () => {
	const worlds = Array.from({ length: 15 }, (_, i) => `w${i}`), sides = ['main', 'a', 'b', 'c', 'd'], rooms = seatPlan(worlds, sides, 'x'), plays = rooms.flatMap(room => room.seats);
	assert.equal(rooms.length, 38);
	assert.equal(plays.at(-1), null);
	assert.equal(new Set(plays.slice(0, -1).map(play => `${play.world}/${play.side}`)).size, 75);
	for (const [k, world] of worlds.entries()) assert.ok(plays.slice(5 * k, 5 * k + 5).every(play => play.world === world));
	for (const side of sides) for (let turn = 0; turn < 5; turn++) assert.equal(plays.filter((play, i) => play?.side === side && i % 5 === turn).length, 3);
	assert.deepEqual(rooms, seatPlan(worlds, sides, 'x'));
});

test('a body killed in the pause between two orders is a death, any other failure is a fault of the test', async () => {
	const run = async (killedBefore, failsAt) => {
		let died = 0; const given = [];
		const hidden = await orderAfterOrder({ planned: 4, before: 0, deaths: async () => died, give: async nth => { if (nth === killedBefore) died = 1; if (nth === failsAt) throw new Error('TIMEOUT observation'); given.push(nth); } });
		return [given, hidden];
	};
	assert.deepEqual(await run(), [[1, 2, 3, 4], null]);
	assert.deepEqual(await run(3, 3), [[1, 2], 'Error: TIMEOUT observation']);
	assert.deepEqual(await run(3), [[1, 2, 3], null]);
	// Killed while the place was made ready, after the count was read: no order is given to a dead body.
	assert.equal(await orderAfterOrder({ planned: 4, before: 0, deaths: async () => 1, give: async () => assert.fail('gave an order') }), null);
	await assert.rejects(run(null, 3), /TIMEOUT/);
	let reads = 0;
	await assert.rejects(orderAfterOrder({ planned: 4, before: 0, deaths: async () => reads++ < 1 ? 0 : null, give: async () => { throw new Error('counter gone'); } }), /counter gone/);
});

test('a place given up because the bot had died comes home with its death; one the test broke stays lost', () => {
	const hits = lethal => ({ byAttacker: { 'minecraft:creeper': { hits: 1, lethal } } }), orders = [{ done: true, code: 'ARRIVED' }, { done: false, code: 'HOSTILE_NEAR' }];
	const dead = { name: 'p', error: 'Error: no rule for FAILED STALE_REVISION\n    at play', planned: 4, orders, hits: hits(1) }, home = withHiddenDeath(dead);
	assert.deepEqual([home.error, home.deaths, home.finished, home.planned, causesOf(home)], [undefined, 1, 1, 4, ['creeper']]);
	assert.deepEqual(stopsOf([home]), { HOSTILE_NEAR: 1, DIED: 2 });
	for (const row of [{ ...dead, hits: hits(0) }, { ...dead, hits: undefined }, { ...dead, orders: undefined }, { ...dead, error: undefined, deaths: 1 }]) assert.equal(withHiddenDeath(row), row);
	assert.deepEqual([asCounted(dead).deaths, asCounted({ ...dead, orders: [{ gameSeconds: 1, rates: { gameTicks: 60 } }] }).orders[0].gameSeconds], [1, 3]);
	const lived = { name: 'p', planned: 4, orders: [], finished: 0, deaths: 0 }, seen = comparePlaces(['p'], new Map([['p', lived]]), new Map([['p', home]]));
	assert.deepEqual([seen.deathsA, seen.deathsB, seen.lostB], [0, 1, 0]);
});

test('in the quick way every side plays every world once, on one machine with the others, and takes each turn equally often', () => {
	const worlds = Array.from({ length: 15 }, (_, i) => `w${i}`), sides = ['main', 'a', 'b', 'c', 'd'], rooms = playPlan(worlds, sides, 'x'), plays = Object.values(rooms).flat();
	assert.equal(Object.keys(rooms).length, 5);
	assert.equal(new Set(plays.map(play => `${play.world}/${play.side}`)).size, 75);
	for (const [k, world] of worlds.entries()) assert.ok(plays.slice(5 * k, 5 * k + 5).every(play => play.world === world));
	for (const side of sides) for (let turn = 0; turn < 5; turn++) assert.equal(plays.filter((play, i) => play.side === side && i % 5 === turn).length, 3);
	assert.deepEqual(rooms, playPlan(worlds, sides, 'x'));
});

test('a free server keeps to the side it is warm on, never far from the world being played, and every play is taken once', () => {
	const plays = Object.values(playPlan(['w0', 'w1', 'w2'], ['main', 'new'], 'x', { worldsARoom: 3 })).flat(), taken = new Set(), order = [[], []];
	for (let turn = 0; taken.size < plays.length; turn++) { const i = nextPlay(plays, taken, order[turn % 2].at(-1)?.side); taken.add(i); order[turn % 2].push(plays[i]); }
	for (const one of order) assert.equal(new Set(one.map(play => play.side)).size, 1);
	assert.equal(nextPlay(plays, taken, 'main'), null);
	assert.equal(nextPlay([{ world: 'a', side: 'new' }, { world: 'b', side: 'new' }, { world: 'c', side: 'main' }], new Set(), 'main'), 0);
});

test('a moved walk that would end without a step is told by the rule the body arrives by, on both ends', () => {
	const start = [10.5, 64, 10.5], far = { type: 'travel_to', args: { x: 0, y: 70, z: 0, tolerance: 2 }, start: { at: [0, 60, 0] } };
	const from = at => ({ ...far, start: { at } });
	assert.equal(beginsAtGoal({ x: 12.5, y: 64, z: 10.5, tolerance: 2 }, start), true);
	assert.equal(beginsAtGoal({ x: 12.6, y: 64, z: 10.5, tolerance: 2 }, start), false);
	assert.equal(beginsAtGoal({ x: 13.5, y: 67, z: 10.5 }, start), true, 'no tolerance is the 3 of the body');
	assert.equal(beginsAtGoal({ x: 10.5, y: 65, z: 10.5, tolerance: 0.5 }, start), true, 'a cell may be a block higher');
	assert.equal(beginsAtGoal({ x: 10.5, y: 66.5, z: 10.5, tolerance: 2 }, start), false);
	assert.equal(beginsAtGoal({ yaw: 90, distance: 2 }, start), false, 'a walk that way names no spot');
	const here = { x: 11.5, y: 64, z: 10.5, tolerance: 2 };
	assert.equal(freeFinish(far, here, start), true);
	assert.equal(freeFinish(from([2.8, 70, 0]), here, start), true, 'nearly there in the game is not there');
	assert.equal(freeFinish(from([1, 70, 0]), here, start), false, 'the game gave one like it');
	assert.equal(freeFinish({ ...far, type: 'dig_to' }, here, start), false);
	const ranked = [{ x: 10, y: 63, z: 11 }, { x: 10, y: 61, z: 10 }, { x: 10, y: 60, z: 10 }, { x: 15, y: 63, z: 10 }];
	assert.deepEqual(seenGoals(ranked, far, start).map(seen => [seen.x, seen.y]), [[10, 60], [15, 63]], 'the block at y 61 has its top 2 below');
	assert.deepEqual(seenGoals(ranked, from([1, 70, 0]), start), ranked);
});

test('the end of a dug way and a goal held above the bottom of the world can be free where the recorded walk was not', () => {
	const place = { kind: 'tunnel', openWay: true, turn: 0, stairs: 0, from: { type: 'travel_to', args: { x: 2.4, y: 20, z: 0, tolerance: 2 }, start: { at: [0, 20, 0], dim: 'minecraft:overworld' } } }, at = [100.5, 20, 100.5];
	const [x, y, z] = tunnelCells(place, at).end;
	assert.equal(freeFinish(place.from, placedOrder(place, at, { x, y, z }), at), true);
	assert.equal(freeFinish(place.from, placedOrder(place, at), at), false, 'the recorded offset is a real walk');
	const down = { ...place, from: { ...place.from, args: { x: 0, y: 4, z: 0, tolerance: 2 } } }, deep = [100.5, -60, 100.5];
	assert.equal(freeFinish(down.from, placedOrder(down, deep), deep), true, '16 down became 1 up');
});
