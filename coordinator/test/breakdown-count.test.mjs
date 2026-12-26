import assert from 'node:assert/strict';
import { readFile, readdir } from 'node:fs/promises';
import test from 'node:test';
import { MOVE_CODES, classifyMove, classifyOrder, jobVerdict, laterFinished, movePlaces, stuckStretches } from '../../scripts/quality/lib/breakdowns.mjs';
import { countGame, lostRows, summarize } from '../../scripts/quality/breakdown-count.mjs';

const walk = (state, reasonCode, message = '', more = {}) => ({ actionType: 'travel_to', state, reasonCode, message, ...more });
const dig = (state, reasonCode, message = '', more = {}) => ({ ...walk(state, reasonCode, message, more), actionType: 'dig_to' });
const at = (x, y, z, left, yaw, above = null) => `; at ${x},${y},${z}; ${left} blocks left to the target (yaw ${yaw})${above === null ? '' : `, ${above} above`}; covered 3 blocks`;

test('a move is done only at its own end', () => {
	assert.equal(classifyMove(walk('SUCCEEDED', 'ARRIVED')), 'done');
	assert.equal(classifyMove(dig('SUCCEEDED', 'DIG_GOAL_REACHED')), 'done');
	assert.equal(classifyMove(dig('SUCCEEDED', 'TARGET_SEEN')), 'done');
	assert.equal(classifyMove(walk('FAILED', 'HOSTILE_NEAR')), 'sensible-stop');
	assert.equal(classifyMove(dig('FAILED', 'INVENTORY_FULL')), 'broke');
	assert.equal(classifyMove(walk('TIMED_OUT', 'TRAVEL_TIMEOUT')), 'broke');
});

test('successes short of the asked place are not done', () => {
	const limit = args => classifyMove(dig('SUCCEEDED', 'DIG_LIMIT_REACHED', '', { args }));
	assert.equal(limit(null), 'sensible-stop');
	assert.equal(limit({ pattern: 'tunnel', x: 4, z: 90, maxBlocks: 32 }), 'sensible-stop');
	assert.equal(limit({ pattern: 'stairs_down', y: 16 }), 'sensible-stop');
	assert.equal(limit({ pattern: 'tunnel', heading: 'west', maxBlocks: 32 }), 'done');
	assert.equal(classifyMove(dig('SUCCEEDED', 'OPEN_SKY_REACHED')), 'sensible-stop');
});

test('an unlisted code, state or action is unknown, never done', () => {
	assert.equal(classifyMove(walk('SUCCEEDED', 'BRAND_NEW')), 'unknown');
	assert.equal(classifyMove(walk('SUCCEEDED', 'toString')), 'unknown');
	assert.equal(classifyMove(walk('FAILED', 'ARRIVED')), 'unknown');
	assert.equal(classifyMove(walk('SUCCEEDED', 'NO_ROUTE')), 'unknown');
	assert.equal(classifyMove({ actionType: 'look_at', state: 'SUCCEEDED', reasonCode: 'ARRIVED' }), 'unknown');
	assert.equal(classifyMove(), 'unknown');
	assert.equal(classifyOrder({ reasonCode: 'BRAND_NEW', held: 9, asked: 1 }), 'unknown');
	assert.equal(jobVerdict('unknown', false), 'unknown');
});

test('a called-off move is superseded, a move ended by death broke', () => {
	assert.equal(classifyMove(walk('CANCELLED', 'ACTION_CANCELLED', 'Cancelled by explicit model decision')), 'superseded');
	assert.equal(classifyMove(walk('CANCELLED', 'ACTION_CANCELLED', 'Lifecycle changed to DEAD; fell 16 blocks')), 'broke');
});

test('the item in hand decides an order', () => {
	assert.equal(classifyOrder({ reasonCode: 'NEEDED_ORE_IN_REACH', held: 1, asked: 1 }), 'done');
	assert.equal(classifyOrder({ reasonCode: 'DANGER', held: 0, asked: 1 }), 'sensible-stop');
	assert.equal(classifyOrder({ reasonCode: 'NEEDED_ORE_IN_REACH', held: 0, asked: 1 }), 'broke');
	assert.equal(classifyOrder({ reasonCode: 'OBTAINED', held: 0, asked: 1 }), 'unknown');
});

test('a stop\'s place comes from its arguments, else its distance and bearing, never from a waypoint', () => {
	// Yaw 90 looks west.
	const places = movePlaces({ message: `minecraft:zombie 4.0 blocks away${at(10, 64, 5, 20, 90, 3)}` });
	assert.ok(Math.abs(places.target.x + 10) < 0.01 && Math.abs(places.target.z - 5) < 0.01);
	assert.equal(places.target.y, 67);
	const retrace = `Retrace 1/139 toward Point[dimension=minecraft:overworld, x=-249, y=-50, z=712]: No way${at(-247.5, -51, 712.5, 1, 91)}`;
	assert.equal(movePlaces({ message: retrace }).target, null);
	assert.deepEqual(movePlaces({ message: retrace, args: { x: -251, y: 62, z: 524 } }).target, { x: -251, y: 62, z: 524 });
});

test('a stop is finished later only by a done move ending at the same place in time', () => {
	const stop = walk('FAILED', 'HOSTILE_NEAR', `zombie${at(0, 64, 0, 30, 0)}`, { at: 0, args: { x: 0, z: 30 } });
	const there = `Arrived within 3.0 blocks of the target${at(0, 64, 28, 2, 0)}`;
	assert.equal(laterFinished(stop, [walk('SUCCEEDED', 'ARRIVED', there, { at: 60_000 })]), true);
	assert.equal(laterFinished(stop, [walk('SUCCEEDED', 'ARRIVED', there, { at: 700_000 })]), false);
	assert.equal(laterFinished(stop, [walk('FAILED', 'NO_ROUTE', there, { at: 60_000 })]), false);
	assert.equal(laterFinished(stop, [walk('SUCCEEDED', 'ARRIVED', `Arrived${at(40, 64, 0, 2, 0)}`, { at: 60_000 })]), false);
	const short = (y, state = 'SUCCEEDED') => ({ actionType: 'move_to', state, reasonCode: 'DESTINATION_REACHED', message: `Destination reached at a verified standing position; replans 0; walked 2.0, left 0.5; stopped at 0.50,${y}.00,29.50; closest 0.5 at 0,64,29`, at: 60_000 });
	assert.equal(laterFinished(stop, [short(64)]), true);
	assert.equal(laterFinished(stop, [short(64, 'FAILED')]), false);
	const high = { ...stop, args: { x: 0, y: 61, z: 30, tolerance: 1 } };
	assert.equal(laterFinished(high, [short(64)]), false);
	assert.equal(laterFinished(high, [short(62)]), true);
	assert.equal(laterFinished(dig('FAILED', 'LAVA_AHEAD', 'Stopped: Lava. At 1,40,1, tunnel heading west; 3 blocks'), []), null);
	const down = dig('FAILED', 'WATER_AHEAD', 'Stopped: Water. At 1,40,1, stairs_down heading west; 3 blocks', { at: 0, args: { y: 16 } });
	const reached = y => [dig('SUCCEEDED', 'DIG_GOAL_REACHED', `Reached y${y}. At 9,${y},1, stairs_down heading west; 3 blocks`, { at: 1 })];
	assert.equal(laterFinished(down, reached(12)), true);
	assert.equal(laterFinished(down, reached(30)), false);
});

test('stuck needs both the time and the failed jobs', () => {
	const minute = 60_000, job = (m, cls) => ({ at: m * minute, cls });
	const window = { from: 0, to: 30 * minute };
	assert.equal(stuckStretches([job(1, 'done'), job(3, 'broke'), job(6, 'sensible-stop'), job(9, 'broke'), job(14, 'done'), job(29, 'done')], window).length, 1);
	assert.equal(stuckStretches([job(1, 'done'), job(9, 'broke'), job(29, 'done')], window).length, 0);
});

const result = (time, id, callId, fields) => ({ type: 'action_result', time, callId, actionId: id, result: { elapsedMs: 1000, ...fields } });
const game = () => [
	{ type: 'decision', time: 0, toolCalls: [{ callId: 'a', arguments: { verb: 'travel_to', target: { x: 0, z: 30 } } }, { callId: 'b', arguments: { verb: 'obtain', target: { item: 'iron_ingot' } } }] },
	result(1000, '1', 'a', walk('FAILED', 'HOSTILE_NEAR', `zombie${at(0, 64, 0, 30, 0)}`)),
	result(2000, '2', 'a', walk('SUCCEEDED', 'ARRIVED', `Arrived${at(0, 64, 29, 1, 0)}`)),
	result(2000, '2', 'a', walk('SUCCEEDED', 'ARRIVED', `Arrived${at(0, 64, 29, 1, 0)}`)),
	result(3000, '3', 'b', walk('FAILED', 'NO_ROUTE', `No way${at(0, 64, 29, 50, 0)}`)),
	{ type: 'tool_result', time: 4000, callId: 'b', result: '{"state":"INTERRUPTED","reasonCode":"DANGER","held":0,"asked":1,"item":"iron_ingot"}\n{"news":1}' },
];

test('a short walk that finishes an open job ends a stuck stretch', () => {
	const minute = 60_000, stops = [1, 2, 3].map(m => result(m * minute, `stop${m}`, 'a', walk('FAILED', 'HOSTILE_NEAR', `zombie${at(0, 64, 0, 30, 0)}`)));
	const play = (finish) => countGame([{ type: 'decision', time: 0, toolCalls: [{ callId: 'a', arguments: { verb: 'travel_to', target: { x: 0, z: 30 } } }] }, ...stops, ...finish, { type: 'end', time: 15 * minute }], { name: 'g' }).stuck.count;
	assert.equal(play([]), 1);
	assert.equal(play([result(6 * minute, 'short', 'b', { actionType: 'move_to', state: 'SUCCEEDED', reasonCode: 'DESTINATION_REACHED', message: `Arrived${at(0, 64, 30, 0, 0)}` })]), 0);
});

test('a game counts the AI\'s own jobs once and keeps unknown deaths unknown', () => {
	const count = countGame(game(), { name: 'g' });
	assert.equal(count.duplicates, 1);
	assert.deepEqual([count.moves.ended, count.moves.finished, count.moves.breakdowns], [3, 2, 1]);
	assert.deepEqual([count.aiMoves.ended, count.aiMoves.stopsFinishedLater], [2, 1]);
	assert.equal(count.orders.breakdowns, 1);
	assert.equal(count.deaths, null);
	assert.equal(count.breakdowns, null);
	const score = { window: { startedAt: 0, observedThrough: 600_000 }, observedDeaths: 1, game: { deaths: [{}], counters: { card: { deathRecovery: { kitDeaths: 1, fetched: 0 } } } } };
	const scored = countGame(game(), { name: 'g', score });
	// The failed order, the death and the kit; the order's own failed walk is not counted again.
	assert.equal(scored.breakdowns, 3);
	assert.equal(scored.minutesPerBreakdown, 3.33);
	assert.equal(summarize([scored, scored]).breakdowns, 6);
	assert.equal(summarize([scored, count]).breakdowns, null);
	// A kit that may have been fetched is not a lost one.
	score.game.counters.card.deathRecovery = { kitDeaths: 2, fetched: 0, unknown: 1 };
	assert.deepEqual([countGame(game(), { score }).kitLost, countGame(game(), { score }).breakdowns], [null, null]);
});

test('a call written after its decision still gives its move the arguments', () => {
	const call = { callId: 'b', name: 'act', arguments: { verb: 'dig_to', target: { pattern: 'tunnel', heading: 'west', maxBlocks: 12 } } };
	const ended = result(50_000, '1', 'b', dig('SUCCEEDED', 'DIG_LIMIT_REACHED', 'Reached the limit of 12 blocks. At 1,40,1, tunnel heading west; 12 blocks'));
	const count = type => countGame([{ type: 'decision', time: 0, toolCalls: [] }, { type, time: 1, toolCalls: [call] }, ended]).moves;
	assert.deepEqual([count('decision').finished, count('decision_update').finished, count('other').finished], [1, 1, 0]);
});

test('a stopped leg is excused by its order\'s item only when it ran before the item was in hand', () => {
	const order = kit => [
		{ type: 'decision', time: 0, toolCalls: [{ callId: 'b', arguments: { verb: 'obtain', target: { item: 'shield' } } }] },
		result(50_000, '1', 'b', dig('FAILED', 'HOSTILE_NEAR', 'Stopped: zombie. At 1,40,1, tunnel heading west; 3 blocks')),
		{ type: 'tool_result', time: 60_000, callId: 'b', result: JSON.stringify({ state: 'INTERRUPTED', reasonCode: 'DANGER', held: 1, asked: 1, item: 'shield', message: `Obtained shield${kit}` }) },
	];
	assert.equal(countGame(order('')).moves.stopsFinishedLater, 1);
	assert.equal(countGame(order('; kit (5 s more): wore shield')).moves.stopsFinishedLater, 1);
	assert.equal(countGame(order('; kit (30 s more): mining iron')).moves.stopsFinishedLater, 0);
});

test('every code the walking and digging controllers end with is listed', async () => {
	const root = new URL('../../src/main/java/dev/agaminggod/mineagen/server/runtime/controller/', import.meta.url);
	const missing = new Set();
	const names = ['ServerTravelController', 'ServerDigController', 'ServerRetraceController'];
	const sources = await Promise.all((await readdir(root)).filter((file) => file.endsWith('.java')).map(async (file) => [file.slice(0, -5), await readFile(new URL(file, root), 'utf8')]));
	// A part of a controller that has a file of its own keeps the controller in a field: private final ServerDigController dig;
	const partOf = new RegExp(`^\\tprivate final (${names.join('|')}) \\w+;$`, 'm');
	const read = sources.filter(([name, source]) => names.includes(name) || partOf.test(source));
	assert.ok(names.every((name) => read.some(([file]) => file === name)));
	for (const [, source] of read) {
		for (const [, code] of source.matchAll(/\b(?:fail|failed|stop|timedOut|succeeded|finish|retreat|startPlace)\([^;]*?"([A-Z][A-Z_]{4,})"/g)) if (!Object.hasOwn(MOVE_CODES, code)) missing.add(code);
	}
	assert.deepEqual([...missing], []);
});

test('rows the log says it lost are counted once, from its gaps or from its closing line', () => {
	const row = (type, more, session = 's1') => ({ type, agentId: 'a', session, ...more });
	assert.equal(lostRows([row('coverage', { droppedRows: 0, failedWrites: 0, rotatedAwayRows: 0 }), row('session_start', {}), row('rotated', { droppedRows: 0 })]), 0);
	assert.equal(lostRows([row('gap', { droppedRows: 9, failedWrites: 0 })]), 9, 'a log cut off before its closing line');
	assert.equal(lostRows([row('gap', { droppedRows: 9, failedWrites: 1 }), row('coverage', { droppedRows: 9, failedWrites: 1, rotatedAwayRows: 0 })]), 10);
	assert.equal(lostRows([row('rotated', { droppedRows: 40 }), row('coverage', { droppedRows: 0, failedWrites: 0, rotatedAwayRows: 40 }), row('gap', { droppedRows: 2, failedWrites: 0 }, 's2')]), 42);
});
