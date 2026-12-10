import test from 'node:test';
import assert from 'node:assert/strict';
import os from 'node:os';
import path from 'node:path';
import { mkdtemp, writeFile, rm } from 'node:fs/promises';
import { gameCounters, jsonPrefix, heldItems, countersSummary, poolCounters } from '../../scripts/quality/lib/game-counters.mjs';
import { scoreStageRun } from '../../scripts/quality/stage-score.mjs';

const t0 = 1_000_000, min = (m) => t0 + m * 60_000;
const OVER = 'minecraft:overworld', NETHER = 'minecraft:the_nether';
const inventory = (items) => `[${Object.entries(items).map(([id, n], i) => `{Slot: ${i}b, id: "minecraft:${id}", count: ${n}}`).join(', ')}]`;
const BOUNDARY = '\nNewer coordinator events for this turn (treat them exactly like the turn input):\n';
const finish = (c, extra = {}) => c.finish({ startedAt: t0, endAt: min(60), inWindow: (at) => at >= t0 && at <= min(60), ...extra });
// One model call: a decision row with its tool call, then its tool result.
function call(c, { id, m, name = 'do_step', args = { verb: 'obtain', target: { item: 'bread' }, why: 'eat' }, result, success = true, endM = m + 0.1, revision = 1, still = null }) {
	c.decisionRow({ type: 'decision', time: min(m), goalRevision: revision, toolCalls: [{ callId: id, name, arguments: JSON.stringify(args), at: min(m) }],
		inputs: still === null ? [] : [{ kind: 'tool_result', callId: id, text: JSON.stringify({ state: 'RUNNING', stoodStillMs: still }) }] });
	c.decisionRow({ type: 'tool_result', time: min(endM), callId: id, success, result });
}

test('the JSON at the start of a result string is read past the newer events after it, and top-level held items skip container contents', () => {
	assert.deepEqual(jsonPrefix(`{"a":"}{","b":[1,{"c":2}]}${BOUNDARY}{"other":1}`), { a: '}{', b: [1, { c: 2 }] });
	assert.equal(jsonPrefix('plain text'), null);
	const held = heldItems('[{Slot: 0b, id: "minecraft:shulker_box", count: 1, components: {"minecraft:container": [{slot: 0, item: {id: "minecraft:blaze_rod", count: 5}}]}}, {Slot: 1b, id: "minecraft:blaze_rod", count: 2}]');
	assert.deepEqual(Object.fromEntries(held), { 'minecraft:shulker_box': 1, 'minecraft:blaze_rod': 2 });
});

test('refused and replaced calls stay on separate lines, and unasked kit minutes inside a gate call count once', () => {
	const c = gameCounters();
	// A descent gate turned the call into a 6-minute food errand whose kit habit added 2 minutes past the item.
	call(c, { id: 'g1', m: 1, endM: 7, result: JSON.stringify({ state: 'SUCCEEDED', held: 2, asked: 4, steps: [], kit: ['wore iron_helmet'], seconds: 240, stockedFirst: 'Stock food first on the surface: 2 of 4' }) + BOUNDARY + '{"newer":true}' });
	call(c, { id: 'g2', m: 8, result: { format: 'minecraft-facts-v1', data: { state: 'FAILED', reasonCode: 'NETHER_KIT_REQUIRED', stockedFirst: 'needs the kit before the portal' } }, success: false });
	call(c, { id: 'g3', m: 9, endM: 10, result: { state: 'SUCCEEDED', stockedFirst: 'Nether kit first: obtain shield' } });
	call(c, { id: 'r1', m: 11, result: 'Asked to dig down, so rest ran first: NIGHT_DEEP' });
	call(c, { id: 'n1', m: 12, endM: 14, result: { state: 'INTERRUPTED', reasonCode: 'NIGHT', held: 0, asked: 1, steps: [] } });
	call(c, { id: 'n2', m: 15, endM: 15.5, result: { state: 'INTERRUPTED', reasonCode: 'FIND_NIGHT', find: {} } });
	call(c, { id: 'w1', m: 16, result: { state: 'FAILED', reasonCode: 'INVALID_MINECRAFT_TOOL_ARGUMENTS' }, success: false });
	// A kit habit outside any gate: 3 minutes of call, 60 s of it the asked item.
	call(c, { id: 'k1', m: 20, endM: 23, result: { state: 'SUCCEEDED', reasonCode: 'OBTAINED', held: 1, asked: 1, kit: ['crafted iron_chestplate'], seconds: 60 } });
	// kit.tripOverrule: an obtain that skipped the iron trip is one overrule.
	call(c, { id: 'k2', m: 24, endM: 24.5, result: { state: 'SUCCEEDED', reasonCode: 'OBTAINED', held: 1, asked: 1, kit: ['iron trip skipped (ironTrip:false)'], seconds: 30 } });
	// A call outside the window and a result with no call never count.
	call(c, { id: 'late', m: 70, result: { stockedFirst: 'Nether kit first' } });
	c.decisionRow({ type: 'tool_result', time: min(30), callId: 'orphan', result: { stockedFirst: 'Nether kit first' } });
	const out = finish(c);
	assert.deepEqual(out.log, { fromMinute: 1, toMinute: 30, minutes: 29 });
	const r = out.refused;
	assert.equal(r.modelCalls, 9);
	assert.deepEqual({ ...r.stockGates, minutes: undefined }, { replaced: 2, refused: 1, byGate: { descent: 1, netherKit: 1, portalStock: 0, other: 1 }, minutes: undefined });
	assert.equal(r.stockGates.minutes, 7.1);
	assert.equal(r.restFirst.calls, 1);
	assert.deepEqual(r.nightStops, { obtainCalls: 1, obtainMinutes: 2, findCalls: 1, findMinutes: 0.5 });
	assert.deepEqual(r.wordingRefusals, { calls: 1, share: 0.111 });
	assert.equal(r.perHour.replacedOrRefused, round(4 * 60 / 29));
	const u = out.unasked;
	assert.deepEqual(u.kitHabit, { calls: 3, minutes: 4 }, 'gate call: 6 min less 240 s; habit call: 3 min less 60 s; the skip call took only its own 30 s');
	assert.deepEqual(u.overrules, { ironTripSkipped: 1 });
	assert.deepEqual(u.kitInsideGates, { calls: 1, minutes: 2 });
	assert.equal(u.totalMinutes, 9.1, '7.1 gate minutes plus the 2 kit minutes outside a gate');
});
const round = (n) => Math.round(n * 10) / 10;

test('a failed call repeated with the same arguments counts; a new reason, a success, another goal or ten minutes later do not', () => {
	const c = gameCounters();
	const travel = { verb: 'travel_to', target: { x: 10, y: 64, z: 10 }, why: 'go' };
	// A background step that ends FAILED: its outcome is the action result under the same call and action.
	call(c, { id: 'a', m: 1, args: travel, result: { state: 'RUNNING', actionId: 'act-a' } });
	c.decisionRow({ type: 'action_result', time: min(2), callId: 'a', actionId: 'act-a', result: { actionId: 'act-a', state: 'FAILED', reasonCode: 'NO_ROUTE', actionType: 'travel_to' } });
	call(c, { id: 'b', m: 3, args: { ...travel, why: 'try again' }, result: { state: 'FAILED', reasonCode: 'NO_ROUTE' } });
	call(c, { id: 'c', m: 4, args: travel, result: { state: 'SUCCEEDED' } });
	call(c, { id: 'd', m: 5, args: travel, result: { state: 'SUCCEEDED' } });
	// Interrupted for danger is not a failure; another goal revision and 10 minutes later are not repeats.
	const obtain = { verb: 'obtain', target: { item: 'iron_ingot', count: 3 }, why: 'iron' };
	call(c, { id: 'e', m: 6, args: obtain, result: { state: 'INTERRUPTED', reasonCode: 'DANGER', held: 0, asked: 3, steps: [] } });
	call(c, { id: 'f', m: 7, args: obtain, result: { state: 'TIMED_OUT', reasonCode: 'OBTAIN_STUCK' } });
	call(c, { id: 'g', m: 8, args: obtain, revision: 2, result: { state: 'FAILED', reasonCode: 'OBTAIN_STUCK' } });
	call(c, { id: 'h', m: 19, args: obtain, revision: 2, result: { state: 'SUCCEEDED' } });
	// A repeated failure, then the same failure 19 minutes later repeated again: two chains, not one.
	const mine = { verb: 'mine', target: { block: 'stone' }, why: 'stone' };
	for (const [id, m] of [['i', 20], ['j', 21], ['k', 40], ['l', 41]]) call(c, { id, m, args: mine, revision: 3, result: { state: 'FAILED', reasonCode: 'NOTHING_MINED' } });
	// Blind: nothing else succeeded in between. A body step that worked excuses j; a read-only look does not excuse l.
	call(c, { id: 'x', m: 20.5, args: { verb: 'dig_to', target: { y: 40 }, why: 'open a spot' }, revision: 3, result: { state: 'SUCCEEDED' } });
	call(c, { id: 'y', m: 40.5, name: 'inspect', args: { what: 'block' }, revision: 3, result: { state: 'SUCCEEDED' } });
	// Retrying while the body was busy is a repeat but not blind.
	const craft = { verb: 'craft', target: { item: 'stick' }, why: 'sticks' };
	call(c, { id: 'n', m: 50, args: craft, revision: 4, result: { state: 'FAILED', reasonCode: 'NATIVE_ACTION_IN_PROGRESS' } });
	call(c, { id: 'o', m: 50.2, args: craft, revision: 4, result: { state: 'SUCCEEDED' } });
	const out = finish(c).card.repeatedFailedCalls;
	assert.deepEqual({ repeats: out.repeats, blindRepeats: out.blindRepeats, chains: out.chains, failedCalls: out.failedCalls, byReason: out.byReason },
		{ repeats: 5, blindRepeats: 3, chains: 4, failedCalls: 9, byReason: { NO_ROUTE: 2, NOTHING_MINED: 2, NATIVE_ACTION_IN_PROGRESS: 1 } });
	assert.deepEqual(out.examples[0], { minute: 3, tool: 'do_step', reasonCode: 'NO_ROUTE', minutesAfterFailure: 1, blind: true });
	assert.deepEqual(out.examples.map((e) => e.blind), [true, true, false, true, false]);
});

test('idle counts stoodStillMs once per model call in the window', () => {
	const c = gameCounters();
	call(c, { id: 'a', m: 1, still: 4_000, result: { state: 'RUNNING' } });
	call(c, { id: 'b', m: 2, still: 26_000, result: { state: 'RUNNING' } });
	call(c, { id: 'late', m: 61, still: 60_000, result: { state: 'RUNNING' } });
	const idle = finish(c).card.idleStoodStill;
	assert.deepEqual({ calls: idle.calls, minutes: idle.minutes, long: idle.stopsOver10s, longMin: idle.minutesOver10s }, { calls: 2, minutes: 0.5, long: 1, longMin: 0.4 });
});

// Samples every 10 s from `from` to `to` minutes at the position the function gives.
function walk(c, from, to, at, extra = {}) {
	for (let m = from; m <= to + 1e-9; m += 1 / 6) c.sample({ at: min(m), health: 20, deathCounter: 0, dimension: OVER, inventoryNbt: '[]', equipmentNbt: '[]', ...extra, position: at(m) });
}
const portalSeen = (c, m, x = 0) => c.observation(min(m), { dimension: OVER, blocks: [{ blockId: 'minecraft:nether_portal', x, y: 64, z: 0 }, { blockId: 'minecraft:nether_portal', x, y: 65, z: 0 }] });

test('leaving a lit portal: a walk past 32 blocks held a minute counts; a short chase, a respawn far away and time in the Nether do not', () => {
	const c = gameCounters();
	walk(c, 0, 2, () => ({ x: 2, y: 64, z: 0 }));
	portalSeen(c, 1);
	walk(c, 2.1, 2.5, () => ({ x: 40, y: 64, z: 0 })); // 30 s chase: back within the minute
	walk(c, 2.6, 4, () => ({ x: 2, y: 64, z: 0 }));
	walk(c, 4.1, 9, () => ({ x: 100, y: 64, z: 0 })); // walks off for 5 minutes
	walk(c, 9.1, 10, () => ({ x: 1, y: 64, z: 0 }));
	c.sample({ at: min(10.1), health: 0, deathCounter: 1, dimension: OVER, position: { x: 1, y: 64, z: 0 } });
	walk(c, 10.2, 14, () => ({ x: 500, y: 64, z: 0 }), { deathCounter: 1 }); // respawn far away: not walked
	walk(c, 14.1, 15, () => ({ x: 0, y: 64, z: 0 }), { deathCounter: 1 });
	walk(c, 15.1, 20, () => ({ x: 0, y: 64, z: 0 }), { deathCounter: 1, dimension: NETHER });
	walk(c, 20.1, 25, () => ({ x: 300, y: 64, z: 0 }), { deathCounter: 1 }); // after the Nether entry: not counted
	const p = finish(c).card.portalWalkAway;
	assert.deepEqual({ lit: p.lit, litMinute: p.litMinute, departures: p.departures, first: p.firstDepartureMinute, toNether: p.litToNetherMin }, { lit: true, litMinute: 1, departures: 1, first: 4.1, toNether: 14.1 });
	assert.ok(p.minutesAway >= 8.5 && p.minutesAway <= 9.5, `5 min walked away plus about 4 min respawned far: ${p.minutesAway}`);
	const none = gameCounters();
	walk(none, 0, 5, () => ({ x: 0, y: 64, z: 0 }));
	none.observation(min(1), { dimension: OVER, blocks: [{ blockId: 'minecraft:obsidian', x: 0, y: 64, z: 0 }] });
	assert.deepEqual({ ...finish(none).card.portalWalkAway, perHour: undefined, basis: undefined }, { lit: false, departures: 0, minutesAway: 0, litToNetherMin: null, perHour: undefined, basis: undefined });
});

test('after a death that dropped kit: fetched, rebuilt, died again or the window ended, by what came first', () => {
	const c = gameCounters();
	const kit = inventory({ iron_pickaxe: 1, water_bucket: 1, cobblestone: 20 });
	const deaths = [];
	const die = (m, at, deathCounter, inv = kit) => {
		c.sample({ at: min(m - 0.1), health: 20, deathCounter: deathCounter - 1, dimension: OVER, position: at, inventoryNbt: inv });
		c.sample({ at: min(m), health: 0, deathCounter, dimension: OVER, position: at, inventoryNbt: '[]' });
		deaths.push({ at: min(m), dimension: OVER, position: at });
	};
	const live = (m, at, deathCounter, inv = '[]') => c.sample({ at: min(m), health: 20, deathCounter, dimension: OVER, position: at, inventoryNbt: inv });
	die(5, { x: 100, y: 20, z: 0 }, 1);
	live(5.5, { x: 0, y: 64, z: 0 }, 1); live(8, { x: 90, y: 25, z: 0 }, 1); // walked back to the pile: fetched
	die(10, { x: 200, y: 20, z: 0 }, 2);
	live(10.5, { x: 0, y: 64, z: 0 }, 2); live(14, { x: 5, y: 64, z: 0 }, 2, inventory({ bucket: 1 })); // a new bucket, same family: rebuilt
	die(20, { x: 300, y: 20, z: 0 }, 3);
	live(20.5, { x: 0, y: 64, z: 0 }, 3, inventory({ stone_pickaxe: 1 }));
	die(22, { x: 0, y: 64, z: 5 }, 4, inventory({ stone_pickaxe: 1 })); // no kit held: not a kit death; the one before died again
	live(22.5, { x: 0, y: 64, z: 0 }, 4, kit);
	die(50, { x: 400, y: 20, z: 0 }, 5);
	live(50.5, { x: 0, y: 64, z: 0 }, 5);
	const r = finish(c, { deaths }).card.deathRecovery;
	assert.deepEqual(r.deaths.map((d) => d.outcome), ['fetched', 'rebuilt', 'diedAgain', 'windowEnded']);
	assert.deepEqual(r.deaths[0].lost, ['minecraft:iron_pickaxe', 'minecraft:bucket']);
	assert.deepEqual({ kitDeaths: r.kitDeaths, fetched: r.fetched, rebuilt: r.rebuilt, diedAgain: r.diedAgain, windowEnded: r.windowEnded }, { kitDeaths: 4, fetched: 1, rebuilt: 1, diedAgain: 1, windowEnded: 1 });
});

test('surface build trips: Overworld travel at y 60 or above that tunnelled, bridged or pillared', () => {
	const c = gameCounters();
	const travel = (id, m, built, y) => c.decisionRow({ type: 'action_result', time: min(m), callId: `c-${id}`, actionId: id, result: { actionId: id, actionType: 'travel_to', state: 'SUCCEEDED',
		message: `Arrived; covered 60 blocks toward it in 90 s (40 blocks/min, 30 walked); 3 legs, bridged ${built[0]}, pillared ${built[1]}, tunnelled ${built[2]}; at 1.5,${y},2.5; facing north` } });
	walk(c, 0, 5, () => ({ x: 0, y: 70, z: 0 }));
	walk(c, 5.1, 8, () => ({ x: 0, y: 70, z: 0 }), { dimension: NETHER });
	travel('t1', 1, [0, 0, 12], 70);
	travel('t1', 1.2, [0, 0, 99], 70); // the same action again: once
	travel('t2', 2, [4, 1, 0], 64);
	travel('t3', 3, [0, 0, 0], 70); // walked only
	travel('t4', 4, [0, 0, 30], 20); // underground
	travel('t5', 6, [0, 0, 30], 80); // in the Nether
	const s = finish(c).card.surfaceBuildTrips;
	assert.deepEqual({ trips: s.trips, minutes: s.minutes, tunnelled: s.tunnelled, bridgedOrPillared: s.bridgedOrPillared, tripsThatTunnelled: s.tripsThatTunnelled }, { trips: 2, minutes: 3, tunnelled: 12, bridgedOrPillared: 5, tripsThatTunnelled: 1 });
});

test('drops left: the kill\'s own item must rise within a minute; a death in that minute is unknown', () => {
	const c = gameCounters();
	const held = (m, items, extra = {}) => c.sample({ at: min(m), health: 20, deathCounter: 0, dimension: NETHER, position: { x: 0, y: 70, z: 0 }, inventoryNbt: inventory(items), ...extra });
	const kill = (m, entityType, drops = 1) => c.danger({ type: 'kill', schema: 2, atMs: min(m), entityType, seen: true, dropsSeen: drops, dropsUnseen: 0 });
	held(1, { blaze_rod: 1 }); kill(1.05, 'minecraft:blaze'); held(1.5, { blaze_rod: 1 }); held(2.1, { blaze_rod: 2 }); // picked up after 63 s: left
	kill(3, 'minecraft:blaze'); held(3.2, { blaze_rod: 3 }); // picked up
	kill(4, 'minecraft:blaze', 0); // dropped nothing
	held(5, { cooked_beef: 2 }); kill(5.1, 'minecraft:cow'); held(5.3, { cooked_beef: 3 }); // fire-cooked meat counts
	kill(6, 'minecraft:zombie'); // no item watched
	held(7, { ender_pearl: 0 }); kill(7.1, 'minecraft:enderman'); held(7.3, {}, { health: 0, deathCounter: 1 });
	const d = finish(c).card.dropsLeft;
	assert.deepEqual({ progression: d.progression, food: d.food }, { progression: { kills: 3, left: 1, pickedUp: 1, unknown: 1 }, food: { kills: 1, left: 0, pickedUp: 1, unknown: 0 } });
});

test('items the records cannot support are null and name the record they need', async () => {
	const out = finish(gameCounters());
	for (const key of ['refused', 'unasked']) assert.equal(out[key], null);
	for (const key of Object.keys(out.card)) assert.equal(out.card[key], null, key);
	assert.deepEqual(Object.keys(out.unmeasured).sort(), ['deathRecovery', 'dropsLeft', 'idleStoodStill', 'portalWalkAway', 'refused', 'repeatedFailedCalls', 'surfaceBuildTrips', 'unasked']);
	// Danger rows from before kill rows existed (schema 1): drops are not measured, not zero.
	const old = gameCounters();
	old.danger({ type: 'damage', schema: 1, atMs: min(1) });
	walk(old, 0, 1, () => ({ x: 0, y: 64, z: 0 }));
	assert.equal(finish(old).card.dropsLeft, null);
	assert.match(finish(old).unmeasured.dropsLeft, /schema 2 kill rows/);
});

test('stage-score writes game.counters from the play agent\'s decision log, samples, observations and kill rows', async () => {
	const dir = await mkdtemp(path.join(os.tmpdir(), 'stage-counters-'));
	try {
		await writeFile(path.join(dir, 'quality-samples.jsonl'), [0, 1, 2, 3].map((m) => JSON.stringify({ at: min(m), health: 20, deathCounter: 0, dimension: OVER, position: { x: 0, y: 64, z: 0 }, inventoryNbt: '[]' })).join('\n') + '\n');
		await writeFile(path.join(dir, 'quality-protocol.jsonl'), [
			{ observedAtMs: t0, envelope: { type: 'goal_control', agentId: 'a', payload: { operation: 'start', updatedAtEpochMs: t0 } } },
			{ observedAtMs: min(1), envelope: { type: 'observation', agentId: 'a', payload: { dimension: OVER, blocks: [{ blockId: 'minecraft:nether_portal', x: 1, y: 64, z: 0 }] } } },
		].map((r) => JSON.stringify(r)).join('\n') + '\n');
		const rows = (agent) => [
			{ type: 'decision', time: min(1), goalRevision: 1, toolCalls: [{ callId: `${agent}-1`, name: 'do_step', arguments: '{"verb":"obtain"}', at: min(1) }], inputs: [] },
			{ type: 'tool_result', time: min(2), callId: `${agent}-1`, success: true, result: { state: 'SUCCEEDED', stockedFirst: 'Stock food first on the surface' } },
		];
		// Rotated files of the play agent count; another agent's log never does.
		await writeFile(path.join(dir, 'decision-1--a-0.jsonl.1'), rows('a').map((r) => JSON.stringify(r)).join('\n') + '\n');
		await writeFile(path.join(dir, 'decision-1--a-0.jsonl'), '');
		await writeFile(path.join(dir, 'decision-1--b-0.jsonl'), rows('b').map((r) => JSON.stringify(r)).join('\n') + '\n');
		const { game } = await scoreStageRun(dir);
		assert.equal(game.counters.version, 'counters-v1');
		assert.equal(game.counters.refused.modelCalls, 1);
		assert.equal(game.counters.refused.stockGates.byGate.descent, 1);
		assert.deepEqual({ lit: game.counters.card.portalWalkAway.lit, departures: game.counters.card.portalWalkAway.departures }, { lit: true, departures: 0 });
		assert.equal(game.counters.card.dropsLeft, null, 'no Watcher rows: drops not measured');
	} finally { await rm(dir, { recursive: true, force: true }); }
});

test('a cohort pools counters per hour of decision log for log values and per hour played for body values', () => {
	const c = gameCounters();
	call(c, { id: 'g', m: 0, endM: 3, result: { state: 'SUCCEEDED', stockedFirst: 'Nether kit first' } });
	call(c, { id: 'x', m: 30, result: { state: 'SUCCEEDED' } });
	walk(c, 0, 60, () => ({ x: 0, y: 64, z: 0 }));
	const one = countersSummary(finish(c));
	assert.deepEqual({ log: one.logMin, played: one.playedMin, replaced: one.replacedOrRefused, unasked: one.unaskedMin, departures: one.portalDepartures }, { log: 30.1, played: 60, replaced: 1, unasked: 3, departures: null });
	const pooled = poolCounters([one, { ...one, logMin: 90, replacedOrRefused: 2 }, null]);
	assert.equal(pooled.games, 2);
	assert.deepEqual(pooled.replacedOrRefused, { games: 2, total: 3, perHour: 1.5 }, '3 calls over 120.1 log minutes');
	assert.deepEqual(pooled.portalDepartures, { games: 0, total: null, perHour: null }, 'no observations: not measured in either game');
	assert.equal(poolCounters([null]), null);
});
