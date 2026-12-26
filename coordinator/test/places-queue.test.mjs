import test from 'node:test';
import assert from 'node:assert/strict';
import { execFileSync, spawn } from 'node:child_process';
import { mkdir, mkdtemp, rm, writeFile } from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import { setTimeout as pause } from 'node:timers/promises';
import { fileURLToPath } from 'node:url';
import { answer, answerLines, deathsLogged, dueLook, firstTries, heldToLog, nextRequest, nextTurn, oneAtATime, outOfSight, placeGains, playedFor, requestProblem, switchesOf, trueChanges, unproven } from '../../scripts/quality/lib/places-queue.mjs';
import { switchesIn } from '../../scripts/quality/lib/places-side.mjs';

const good = { name: 'fights-1', lane: 'fights', switch: 'body.closeIn', ref: 'a'.repeat(40), jar: '/x/a.jar', places: '/x/places.json' };

test('a request names one lane, one commit, its switch and its places', () => {
	assert.equal(requestProblem(good), null);
	assert.deepEqual(switchesOf({ switch: ['a.b', 'c.d'] }), { 'a.b': 'on', 'c.d': 'on' });
	for (const [change, wrong] of [[{ ref: '3be67465c' }, /full commit/], [{ switch: undefined }, /switch must/], [{ switch: { a: 1 } }, /switch must/], [{ plays: 9 }, /plays/], [{ ids: ['a', 'a'] }, /different/], [{ jar: 'a.jar' }, /full path/], [{ swich: 'x' }, /swich/], [{ name: '../x' }, /name/]]) assert.match(requestProblem({ ...good, ...change }), wrong);
});

test('a free machine goes to the lane with the fewest machines, then the one served longest ago, then the oldest request', () => {
	const open = [{ lane: 'a', at: 1 }, { lane: 'a', at: 2 }, { lane: 'b', at: 3 }, { lane: 'c', at: 4 }];
	assert.equal(nextRequest(open).at, 1);
	assert.equal(nextRequest(open, { busy: { a: 1 } }).at, 3);
	assert.equal(nextRequest(open, { busy: { a: 1, b: 1, c: 1 }, served: { a: 30, b: 20, c: 10 } }).at, 4);
	assert.equal(nextRequest([]), null);
});

test('a small request goes before a large one until the large one has waited half an hour', () => {
	const now = 100 * 60_000, large = { lane: 'a', at: now - 20 * 60_000, places: Array(151) }, small = { lane: 'b', at: now, places: Array(40) };
	assert.equal(nextRequest([large, small], { now }), small);
	assert.equal(nextRequest([{ ...large, at: now - 31 * 60_000 }, small], { now }).lane, 'a');
	assert.equal(nextRequest([{ ...large, at: 0 }, small], { now, busy: { a: 1 } }), small);
	assert.equal(nextRequest([{ ...large, at: 0 }, small], { now, served: { a: now - 60_000 } }), small);
	const named = [{ ...small, name: 's' }, { ...large, name: 'l' }, { ...large, name: 'm' }];
	assert.equal(nextRequest(named, { now, first: ['m', 'l'], busy: { a: 2 } }).name, 'm');
	assert.equal(nextRequest(named, { now, first: ['m'], left: request => request.name === 'l' ? 1 : 60, busy: { a: 2 } }).name, 'l');
});

test('a change that breaks its games is invalid even when every play came home at a later try', () => {
	const side = (count, broken = []) => Object.fromEntries(Array.from({ length: count }, (_, i) => [`p${i}#1`, { name: `p${i}#1`, world: `w${i >> 2}`, brokenFirst: broken.includes(i) ? 1 : 0 }]));
	assert.deepEqual(firstTries(side(40), side(40)), { lost: [0, 0], invalid: null });
	assert.equal(firstTries(side(40), side(40, [3, 9])).invalid, null);
	assert.match(firstTries(side(40), side(40, [3, 9, 20])).invalid, /3 of 40 plays with yours/);
	assert.equal(firstTries(side(40, [1, 2, 3, 4, 5]), side(40)).invalid, null);
	assert.match(firstTries(side(400, []), side(400, [0, 4, 8, 12, 16, 20])).invalid, /servers at the first try/);
});

const places = (world, count) => Array.from({ length: count }, (_, i) => ({ id: `${world}-${i}` })), worlds = ['w0', 'w1', 'w2'].map(world => ({ world, seed: 1, places: places(world, 4) }));

test('a turn holds both sides of a world, leaves out plays already had, and ends near its limit', () => {
	const all = nextTurn({ worlds, sides: ['base', 'with'], plays: 1, missing: () => true, limit: 16 });
	assert.deepEqual(all.plays, [{ world: 'w0n1a', side: 'base' }, { world: 'w0n1a', side: 'with' }, { world: 'w1n1a', side: 'with' }, { world: 'w1n1a', side: 'base' }]);
	assert.equal(all.takes.length, 16);
	const shared = nextTurn({ worlds, sides: ['base', 'with'], plays: 1, missing: (side, place) => side === 'with' || place.id === 'w1-2' });
	assert.equal(shared.takes.filter(take => take.side === 'base').length, 1);
	assert.deepEqual(shared.worlds.map(world => [world.world, world.places.length]), [['w0n1a', 4], ['w1n1a', 4], ['w1n1b', 1], ['w2n1a', 4]]);
	assert.equal(nextTurn({ worlds, sides: ['base', 'with'], plays: 2, missing: (side, place, nth) => nth === 2 }).takes.length, 24);
	assert.equal(nextTurn({ worlds, sides: ['base'], plays: 1, missing: () => false }).takes.length, 0);
});

const order = done => ({ type: 'travel_to', order: { x: 1 }, start: [0, 64, 0], state: done ? 'SUCCEEDED' : 'FAILED', code: done ? 'ARRIVED' : 'NO_ROUTE', message: '', outcome: done ? 'done' : 'stopped', done, gameSeconds: 10, rates: { gameTicks: 200 }, lowestAir: 300, end: [1, 64, 1] });
const row = (name, finished) => ({ name, planned: 4, finished, deaths: 0, blocksPlaced: 0, dim: 'minecraft:overworld', orders: Array.from({ length: 4 }, (_, i) => order(i < finished)) });

test('the place is the unit however often it was played, a broken play counts as lost, and the answer says it is no verdict', () => {
	const ids = Array.from({ length: 12 }, (_, i) => `p${i}`), rows = finished => Object.fromEntries(ids.flatMap(id => [1, 2].map(nth => [`${id}#${nth}`, row(`${id}#${nth}`, finished)])));
	const result = answer(ids, 2, rows(1), rows(2));
	assert.equal(result.orders, 96);
	assert.equal(result.costs.side.finished - result.costs.main.finished, 24);
	assert.equal(result.placesWon, 12);
	assert.equal(result.p, Number((2 / 2 ** 12).toPrecision(3)));
	const broken = answer(ids, 2, rows(1), { ...rows(2), 'p0#1': { name: 'p0#1', error: 'lost' } });
	assert.deepEqual([broken.lostA, broken.lostB], [0, 1]);
	const lines = answerLines({ name: 'fights-1', switches: { 'body.closeIn': 'on' }, places: 12, plays: 2 }, result).join('\n');
	assert.match(lines, /A SIEVE, NOT A VERDICT/);
	assert.match(lines, /orders finished: 24 to 48 of 96/);
	assert.match(lines, /deaths: 0 to 0/);
	assert.doesNotMatch(lines, /first orders alone.*p /);
	assert.match(answerLines({ name: 'x', switches: { a: 'on' }, places: 12, plays: 2 }, result, { onBase: false })[0], /ANOTHER BUILD/);
});

test('every way to die in a server log is a death, and what else it says of the bot is not', () => {
	assert.equal(deathsLogged("[1] System chat: Probe was slain by Zombie\n[2] System chat: [Probe] Health is dangerously low.\n[3] System chat: Probe has made the advancement [X]\n[4] System chat: Probe tried to swim in lava\n[5] System chat: Probe was speared by Zombie\n[6] System chat: Probe joined the game"), 3);
});

test('a request ends early only when a clear gain is out of sight', () => {
	const places = (n, wins, losses) => Array.from({ length: n }, (_, i) => i < wins ? 1 : i < wins + losses ? -1 : 0);
	assert.equal(outOfSight(places(40, 8, 8), 151, 0.2), false);
	assert.equal(outOfSight(places(40, 3, 20), 151, 0.2), true);
	assert.equal(outOfSight(places(120, 20, 20), 151, 0.2), true);
	assert.equal(outOfSight(places(120, 40, 15), 151, 0.2), false);
	assert.equal(outOfSight(places(151, 20, 20), 151, 0.2), false);
	assert.equal(outOfSight([], 151, 0.2), false);
	assert.match(requestProblem({ ...good, whole: 'yes' }), /whole/);
	assert.match(answerLines({ name: 'x', switches: { a: 'on' }, places: 40, plays: 1 }, answer(['a'], 1, { 'a#1': { finished: 1, planned: 4, orders: [], deaths: 0 } }, { 'a#1': { finished: 1, planned: 4, orders: [], deaths: 0 } }), { stopped: { planned: 151 } })[2], /STOPPED EARLY after 40 of 151 places: no clear gain in sight/);
});

test('a tunnel dug the wrong way counts for no gain, in the early look as in the answer', () => {
	const tunnel = endX => ({ type: 'dig_to', order: { heading: 'east', maxBlocks: 8 }, code: 'DIG_LIMIT_REACHED', done: true, start: [0.5, 40, 0.5], end: [endX, 40, 0.5] });
	const row = endX => ({ planned: 4, finished: 4, deaths: 0, orders: Array.from({ length: 4 }, () => tunnel(endX)) });
	const ids = Array.from({ length: 40 }, (_, i) => `p${i}`), side = endX => Object.fromEntries(ids.map(id => [`${id}#1`, row(endX)]));
	const gains = placeGains(ids, 1, side(-6.5), side(8.5));
	assert.deepEqual(gains[0], { gain: 4, whole: true });
	assert.equal(outOfSight(gains.map(place => place.gain), 120, 0.2), false);
	assert.equal(answer(ids, 1, side(-6.5), side(8.5)).placesWon, 40);
	assert.deepEqual(placeGains(['p0'], 2, side(8.5), side(8.5)), [{ gain: 0, whole: false }]);
	assert.deepEqual(placeGains(['p0'], 1, side(8.5), { 'p0#1': { error: 'lost' } }), [{ gain: 0, whole: false }]);
});

test('a switch the base has at that value already is no change', async () => {
	const list = await switchesIn('HEAD'), base = { ...Object.fromEntries(Object.entries(list).map(([name, { value }]) => [name, value])), 'a.on': 'on', 'a.size': '4' };
	assert.deepEqual([list['travel.shallowShore'].side, list['find.dryStart'].side], ['server', 'coordinator']);
	assert.equal(base['travel.shallowShore'], 'on');
	assert.deepEqual(trueChanges({ 'travel.shallowShore': 'on', 'a.on': 'on', 'a.size': '4.0' }, base), []);
	assert.deepEqual(trueChanges({ 'travel.shallowShore': 'off', 'a.on': 'off', 'a.size': '5', 'a.new': 'on' }, base), ['travel.shallowShore', 'a.on', 'a.size', 'a.new']);
});

test('saves of one file wait for each other, a failed one holds back none, and other files go on', async () => {
	const inTurn = oneAtATime(), said = [];
	const work = (word, ms) => async () => { said.push(`${word} begins`); await pause(ms); said.push(`${word} ends`); };
	const failed = inTurn('a', async () => { await pause(5); throw new Error('no'); });
	await Promise.all([assert.rejects(failed, /no/), inTurn('a', work('one', 20)), inTurn('a', work('two', 1)), inTurn('b', work('other', 1))]);
	assert.deepEqual(said, ['other begins', 'other ends', 'one begins', 'one ends', 'two begins', 'two ends']);
});

test('only the server\'s own line proves a switch the server reads', () => {
	const asked = { 'travel.shallowShore': 'off', 'retreat.finishFirst': 'on' }, only = name => name === 'retreat.finishFirst', coordinator = ['switches travel.shallowShore=off? retreat.finishFirst=on@env'];
	assert.deepEqual(unproven(asked, { coordinator, server: ['switches travel.shallowShore=off@property'] }, only), []);
	assert.deepEqual(unproven(asked, { coordinator, server: ['switches watch=on'] }, only), ['travel.shallowShore']);
	assert.deepEqual(unproven(asked, { coordinator, server: ['switches travel.shallowShore=on'] }, only), ['travel.shallowShore']);
	assert.equal(unproven({}, { coordinator, server: [] }, only).length, 1);
	assert.deepEqual(unproven(asked, { coordinator: [], server: ['switches travel.shallowShore=off retreat.finishFirst=on'] }, only), ['retreat.finishFirst']);
});

test('an early look goes by the first places of the lot, never by those that came home first', () => {
	const places = Array.from({ length: 151 }, (_, i) => `p${i}`), upTo = n => place => Number(place.slice(1)) < n;
	assert.equal(dueLook(places, place => place !== 'p0', 0), null);
	assert.equal(dueLook(places, upTo(39), 0), null);
	assert.equal(dueLook(places, upTo(45), 0), 40);
	assert.equal(dueLook(places, upTo(45), 40), null);
	assert.equal(dueLook(places, upTo(125), 40), 120);
	assert.equal(dueLook(places, upTo(151), 0), null);
	assert.equal(dueLook(places.slice(0, 40), upTo(40), 0), null);
});

test('a turn of a request changed since then says nothing about the new one', () => {
	const sides = (base, own) => ({ sides: { base: { key: base }, with: { key: own } } });
	assert.equal(playedFor(sides('a', 'b'), sides('a', 'b')), true);
	assert.equal(playedFor(sides('a', 'b'), sides('a', 'c')), false);
	assert.equal(playedFor(sides('a', 'b'), undefined), false);
});

test('plays whose server log tells of other deaths than they do, or of none at all, are lost and never safe', () => {
	const row = (name, deaths = 0) => ({ name, planned: 4, finished: 4 - deaths, deaths, orders: [] });
	const line = '[12:00:00] [Render thread/INFO]: System chat: Probe was slain by Zombie\n', rows = [row('a'), row('b', 1)];
	assert.equal(heldToLog(rows, line), rows);
	for (const wrong of [line + line, '', null]) assert.ok(heldToLog(rows, wrong).every(one => one.integrity.length === 1 && one.deathsUnsure));
	const hidden = heldToLog([row('a')], line)[0], result = answer(['a'], 1, { 'a#1': row('a') }, { 'a#1': hidden });
	assert.deepEqual([result.lostA, result.lostB, result.verdict], [0, 1, 'INVALID']);
	assert.deepEqual(placeGains(['a'], 1, { 'a#1': row('a') }, { 'a#1': hidden }), [{ gain: 0, whole: false }]);
});

test('a base played more often than the change is averaged, place by place', () => {
	const row = (finished, deaths = 0) => ({ planned: 4, finished, deaths, orders: Array.from({ length: 4 }, (_, i) => ({ type: 'travel_to', done: i < finished, code: i < finished ? 'ARRIVED' : 'NO_ROUTE', gameSeconds: 60, order: { x: i }, rates: { gameTicks: 1200 } })) });
	const base = { 'a#1': { ...row(4), name: 'a#1' }, 'a#2': { ...row(2, 1), name: 'a#2' }, 'a#3': { ...row(0), name: 'a#3' }, 'b#1': { ...row(2), name: 'b#1' } }, side = { 'a#1': row(2), 'b#1': row(3) };
	const result = answer(['a', 'b'], 1, base, side);
	assert.deepEqual([result.costs.main.finished, result.costs.side.finished, result.orders, result.extra, result.lostA, result.lostB, result.verdict], [4, 5, 8, 1, 0, 0, undefined]);
	assert.deepEqual([result.placesWon, result.placesLost, result.basePlays], [1, 0, { more: 1, plays: 4 }]);
	assert.ok(Math.abs(result.deathsA - 1 / 3) < 1e-5 && result.costs.main.causes.length === 1);
	assert.match(answerLines({ name: 'x', switches: { s: 'on' }, places: 2, plays: 1 }, result).join('\n'), /average of ALL its plays here: 4 plays of 2 places/);
	assert.deepEqual(placeGains(['a'], 1, base, { 'a#1': row(3) }), [{ gain: 1, whole: true }]);
	assert.deepEqual(placeGains(['a'], 1, { ...base, 'a#3': { error: 'lost' } }, { 'a#1': row(3) }), [{ gain: 0, whole: true }]);
	assert.equal(answer(['a'], 1, base, { 'a#1': { error: 'lost' } }).verdict, 'INVALID');
});

test('a play that never came home tilts neither the totals nor the test alone', () => {
	const row = finished => ({ planned: 4, finished, deaths: 0, blocksPlaced: 2, orders: Array.from({ length: 4 }, (_, i) => ({ type: 'travel_to', done: i < finished, code: 'ARRIVED', gameSeconds: 60, order: { x: i }, rates: { gameTicks: 1200 } })) }), lost = { error: 'lost' };
	const ids = Array.from({ length: 80 }, (_, i) => `p${i}`), rows = first => Object.fromEntries(ids.flatMap((id, i) => [[`${id}#1`, i < 8 && first ? lost : row(i < 8 ? 2 : 0)], [`${id}#2`, i < 8 && !first ? lost : row(0)]]));
	const result = answer(ids, 2, rows(false), rows(true));
	assert.deepEqual([result.invalid, result.lostA, result.lostB, result.costs.main.finished, result.costs.side.finished, result.extra, result.placesLost], [null, 8, 8, 32, 0, -32, 8]);
	assert.ok(!result.basePlays);
	const twice = answer(['a'], 1, { 'a#1': row(4), 'a#2': row(4) }, { 'a#1': row(4) });
	assert.deepEqual([twice.places, twice.costs.side.blocksPlaced, twice.costs.side.blocksCounted, twice.costs.side.outOfAir, twice.finishedA, twice.basePlays], [1, 2, 1, null, 100, { more: 1, plays: 2 }]);
});

test('one side alone may be the base just as it is', () => {
	const { switch: own, ...bare } = good;
	assert.equal(requestProblem({ ...bare, alone: true }), null);
	assert.match(requestProblem(bare), /switch must be/);
	assert.match(requestProblem({ ...bare, alone: true, switch: [] }), /switch must be/);
});

test('a request that has its answer costs the waiting queue no read of its kept copy', { skip: process.platform === 'win32' && 'needs a named pipe' }, async () => {
	const dir = await mkdtemp(path.join(os.tmpdir(), 'places-queue-')), at = (...parts) => path.join(dir, ...parts), raw = '{"lane":"a"}';
	let run;
	try {
		for (const folder of ['queue/in', 'queue/out/old', 'store/accepted']) await mkdir(at(folder), { recursive: true });
		await writeFile(at('queue/in/old.json'), raw);
		await writeFile(at('queue/out/old/request.json'), raw);
		await writeFile(at('queue/out/old/result.txt'), 'answered\n');
		// Nobody writes to this pipe, so a queue that reads the kept copy never gets as far as saying it started.
		execFileSync('mkfifo', [at('store/accepted/old.json')]);
		run = spawn(process.execPath, [fileURLToPath(new URL('../../scripts/quality/places-queue.mjs', import.meta.url)), 'run', at('queue'), '--store', at('store')], { stdio: ['ignore', 'pipe', 'inherit'] });
		let said = '';
		const started = new Promise(done => { run.stdout.on('data', data => { said += data; if (/started: .* 0 requests open/.test(said)) done(true); }); run.on('exit', () => done(false)); });
		assert.ok(await Promise.race([started, pause(15_000, false, { ref: false })]), `the queue did not start: ${said}`);
	} finally {
		run?.kill('SIGKILL');
		await rm(dir, { recursive: true, force: true });
	}
});
