import test from 'node:test';
import assert from 'node:assert/strict';
import { mergePlannerRequest, buildNativeEventInput, nativeSteerInterruption } from '../src/dynamic-main.mjs';
import { DangerSteerCoalescer } from '../src/danger-steer-coalescer.mjs';
import { protectedNativeWake } from '../src/native-wake-events.mjs';
import { decodeModelFacts, encodeNativeEventInput } from '../src/model-fact-encoding.mjs';

const record = { goalRevision: 1, currentGoal: 'Gather wood.' };
const parse = input => JSON.parse(input.slice(input.indexOf('\n') + 1));
const wake = (trigger, sequence) => ({ goalRevision: 1, priority: 'urgent', trigger,
	nativeEvent: { event: 'observation', trigger, eventSequence: sequence,
		observation: { player: { health: 20 - sequence, lastAttacker: { type: `attacker-${sequence}` } }, world: { dimension: 'minecraft:overworld' } } } });
const ended = (sequence, state = 'SUCCEEDED') => ({ goalRevision: 1, priority: 'ordinary', trigger: 'program_ended',
	nativeEvent: { event: 'program_ended', programId: `program-${sequence}`, eventSequence: sequence,
		result: { state, reasonCode: `result-${sequence}`, receipts: [{ actionId: `action-${sequence}`, state, reasonCode: `receipt-${sequence}` }] }, observation: { player: { health: 20 } } } });

const protectedKinds = {
	danger: sequence => ({ ...wake('threat', sequence), nativeEvent: { ...wake('threat', sequence).nativeEvent,
		observation: { player: { health: 20, threats: [{ type: 'minecraft:skeleton', signals: ['ranged_aiming'] }] } } } }),
	failure: sequence => ended(sequence, 'FAILED'),
	operator: sequence => ({ ...wake('conversation', sequence), nativeEvent: { ...wake('conversation', sequence).nativeEvent, conversationOnly: true } }),
	decision: sequence => ({ goalRevision: 1, priority: 'urgent', trigger: 'attention', nativeEvent: {
		event: 'program_attention', eventSequence: sequence, programId: `p-${sequence}`,
		status: { engineState: 'PAUSED', decision: { decisionId: `decision-${sequence}`, trigger: 'attention' } } } }),
};
for (const [firstKind, first] of Object.entries(protectedKinds)) for (const [secondKind, second] of Object.entries(protectedKinds)) {
	test(`protected pair ${firstKind} then ${secondKind} retains both original envelopes`, () => {
		const a = first(1), b = second(2);
		const merged = mergePlannerRequest(a, b);
		assert.equal(protectedNativeWake(merged), true);
		assert.equal(merged.nativeEvent.mergedEvents.length, 2);
		for (const original of [a, b]) assert.deepEqual(merged.nativeEvent.mergedEvents.find(event => event.eventSequence === original.nativeEvent.eventSequence),
			{ ...original.nativeEvent, trigger: original.nativeEvent.trigger ?? original.nativeEvent.status?.decision?.trigger ?? original.trigger });
		if ([firstKind, secondKind].includes('danger')) {
			assert.equal(merged.priority, 'urgent');
			assert.equal(merged.trigger, 'threat');
			assert.equal(merged.nativeEvent.trigger, 'threat');
			assert.equal(nativeSteerInterruption(merged), 'danger');
		}
	});
}

for (const trigger of ['damage', 'threat', 'fire', 'lava', 'drowning', 'suffocation', 'fall', 'projectile']) {
	for (const dangerFirst of [true, false]) test(`${trigger} leads an equally urgent DM, danger first=${dangerFirst}`, () => {
		const danger = wake(trigger, 1), dm = protectedKinds.operator(2);
		const merged = mergePlannerRequest(...(dangerFirst ? [danger, dm] : [dm, danger]));
		assert.equal(merged.trigger, trigger);
		assert.equal(merged.nativeEvent.trigger, trigger);
		assert.deepEqual(merged.nativeEvent.mergedEvents.map(event => event.eventSequence), dangerFirst ? [1, 2] : [2, 1]);
	});
}

test('a carried program decision does not hide the leading observation danger from a later DM', () => {
	const merged = [protectedKinds.decision(1), protectedKinds.danger(2), protectedKinds.operator(3)].reduce(mergePlannerRequest, null);
	assert.equal(merged.nativeEvent.trigger, 'threat');
	assert.equal(merged.nativeEvent.mergedEvents.length, 3);
	assert.equal(nativeSteerInterruption(merged), 'danger');
});

for (const trigger of ['damage', 'threat', 'fire', 'lava', 'drowning', 'fall', 'projectile', 'action_failure']) {
	for (const dangerFirst of [true, false]) test(`${trigger} history survives program merge, danger first=${dangerFirst}`, () => {
		const danger = wake(trigger, 1), program = ended(2);
		const merged = mergePlannerRequest(...(dangerFirst ? [danger, program] : [program, danger]));
		const payload = parse(buildNativeEventInput(record, merged.nativeEvent));
		assert.equal(payload.trigger, trigger);
		assert.equal(payload.mergedEvents.length, 2);
		const historical = payload.mergedEvents.find(event => event.trigger === trigger);
		assert.equal(historical.hud.health, 19);
		assert.equal(historical.hud.lastAttacker.type, 'attacker-1');
		const encoded = decodeModelFacts(parse(encodeNativeEventInput(buildNativeEventInput(record, merged.nativeEvent))));
		const encodedHistory = encoded.mergedEvents.find(event => event.trigger === trigger);
		assert.equal(encodedHistory.hud.health, 19, 'historical health survives provider encoding');
		assert.equal(encodedHistory.hud.lastAttacker.type, 'attacker-1');
		assert.ok(payload.mergedEvents.some(event => event.program?.result.reasonCode === 'result-2'));
	});
}

test('distinct failures and paused decision handles survive arbitrary later merges and encoding', () => {
	const requests = [ended(1, 'FAILED'), ended(2, 'FAILED'), ended(3)];
	for (let index = 4; index <= 5; index++) requests.push({ goalRevision: 1, priority: 'ordinary', trigger: 'attention',
		nativeEvent: { event: 'program_attention', programId: `p-${index}`, status: { engineState: 'PAUSED', decision: { decisionId: `decision-${index}`, trigger: 'attention' } } } });
	const merged = requests.reduce(mergePlannerRequest, null);
	const payload = decodeModelFacts(parse(encodeNativeEventInput(buildNativeEventInput(record, merged.nativeEvent))));
	assert.equal(payload.mergedEvents.length, 5);
	for (const id of [1, 2]) assert.ok(payload.mergedEvents.some(event => event.program?.result.reasonCode === `result-${id}`));
	for (const id of [4, 5]) assert.ok(payload.mergedEvents.some(event => event.program?.decision?.decisionId === `decision-${id}`));
	assert.equal(mergePlannerRequest(merged, requests[0]).nativeEvent.mergedEvents.length, 5, 'retry does not duplicate an identical envelope');
});

test('protected history exceeds optional context budget without dropping a danger or unread DM', () => {
	let request = null;
	for (let index = 1; index <= 50; index++) request = mergePlannerRequest(request, wake('damage', index));
	const payload = parse(buildNativeEventInput(record, { ...request.nativeEvent, conversation: { mode: 'unread', entries: [
		{ sequence: 1, kind: 'player_message', text: 'First operator DM' }, { sequence: 2, kind: 'player_message', text: 'Second operator DM' },
	] } }));
	assert.equal(payload.mergedEvents.length, 50);
	assert.deepEqual(payload.mergedEvents.map(event => event.eventSequence), Array.from({ length: 50 }, (_, i) => i + 1));
	assert.equal(payload.conversation.entries.length, 2);
	assert.equal(mergePlannerRequest(request, { ...ended(51), goalRevision: 2 }).nativeEvent.mergedEvents, undefined);
});

test('repeat-danger folding carries every original edge on the next boundary flush', () => {
	const coalescer = new DangerSteerCoalescer();
	coalescer.noteDelivered(wake('damage', 1), 0);
	assert.equal(coalescer.offer(wake('damage', 2), 10).action, 'fold');
	assert.equal(coalescer.offer(wake('damage', 3), 20).action, 'fold');
	const request = coalescer.flush(30);
	assert.deepEqual(request.nativeEvent.mergedEvents.map(event => event.eventSequence), [2, 3]);
});

test('owed history remains protected under a later ordinary observation', () => {
	const failure = { ...wake('action_failure', 1), priority: 'ordinary' };
	const ordinary = { ...wake('observation', 2), priority: 'ordinary' };
	const merged = mergePlannerRequest(failure, ordinary);
	assert.equal(merged.nativeEvent.trigger, 'observation');
	assert.equal(protectedNativeWake(merged), true);
	assert.equal(merged.nativeEvent.mergedEvents[0].trigger, 'action_failure');
});

test('a leading urgent decision keeps its own program identity when another program ends', () => {
	const decision = { goalRevision: 1, priority: 'urgent', trigger: 'threat', nativeEvent: {
		event: 'program_attention', programId: 'paused-program', status: { engineState: 'PAUSED', decision: { decisionId: 'paused-decision', priority: 'urgent', trigger: 'threat' } },
	} };
	const payload = parse(buildNativeEventInput(record, mergePlannerRequest(decision, ended(2)).nativeEvent));
	assert.equal(payload.program.programId, 'paused-program');
	assert.equal(payload.program.decision.decisionId, 'paused-decision');
	assert.ok(payload.mergedEvents.some(event => event.program?.programId === 'program-2'));
});

test('an owed event keeps its own facts and failed receipts but not its copy of the world', () => {
	const blocks = Array.from({ length: 32 }, (_, x) => ({ x, y: 64, z: 0, blockId: 'minecraft:stone' }));
	const first = ended(1, 'FAILED'), next = ended(2);
	first.nativeEvent.observation.blocks = blocks;
	first.nativeEvent.observation.lastResult = { actionId: 'action-1', state: 'FAILED', reasonCode: 'NO_PATH' };
	next.nativeEvent.observation.blocks = blocks.slice(0, 8);
	first.nativeEvent.result.receipts = Array.from({ length: 20 }, (_, index) => ({ actionId: `a-${index}`, state: index === 0 ? 'FAILED' : 'SUCCEEDED', reasonCode: `r-${index}`, message: `receipt-${index}` }));
	const before = parse(buildNativeEventInput(record, first.nativeEvent));
	const payload = parse(buildNativeEventInput(record, mergePlannerRequest(first, next).nativeEvent));
	const history = payload.mergedEvents[0];
	assert.equal(history.observation.blocks, undefined, 'the owed event leaves its world rows out');
	assert.deepEqual(history.observation.player, before.observation.player);
	assert.deepEqual(history.observation.lastResult, before.observation.lastResult);
	assert.equal(payload.observation.blocks.length, 8, 'the wake itself carries the newest world');
	assert.equal(history.program.result.receipts.length, 9);
	assert.equal(history.program.result.receipts[0].message, 'receipt-0');
	assert.equal(history.program.result.omittedReceipts, 11);
});

test('an owed event keeps every fact of its own: death, recovery, failure, tool break, action, perception, dimension', () => {
	const older = wake('damage', 1), newer = wake('threat', 2);
	Object.assign(older.nativeEvent.observation, {
		eventSequence: 1, blocks: [{ x: 0, y: 64, z: 0, blockId: 'minecraft:stone' }],
		death: { cause: 'lava', at: { x: 1, y: 12, z: 3 } }, deathScreen: { open: true }, recovery: { state: 'RESPAWNED' }, failureClass: 'path',
		toolBroke: { itemId: 'minecraft:stone_pickaxe' }, currentAction: { actionId: 'act-1', actionType: 'travel_to', state: 'RUNNING' },
		perception: { daylight: false, events: [{ kind: 'sound', id: 'minecraft:block.lava.ambient', distance: 4 }] }, world: { dimension: 'minecraft:the_nether' },
	});
	newer.nativeEvent.observation.eventSequence = 2;
	const history = parse(buildNativeEventInput(record, mergePlannerRequest(older, newer).nativeEvent)).mergedEvents[0];
	assert.equal(history.observation.blocks, undefined);
	for (const key of ['death', 'deathScreen', 'recovery', 'failureClass', 'toolBroke', 'currentAction', 'perception']) assert.notEqual(history.observation[key], undefined, key);
	assert.deepEqual(history.observation.world, { dimension: 'minecraft:the_nether' });
});

test('an owed event newer than the wake\'s own sample keeps its world', () => {
	// A steer that failed is merged back on top of newer queued wakes: the wake's own sample is then the older one.
	const newest = wake('threat', 3), stale = wake('projectile', 2);
	newest.nativeEvent.observation.inventory = { items: [{ slot: 0, itemId: 'minecraft:iron_pickaxe', count: 1 }] };
	newest.nativeEvent.observation.eventSequence = 3;
	stale.nativeEvent.observation.inventory = { items: [{ slot: 0, itemId: 'minecraft:oak_log', count: 1 }] };
	stale.nativeEvent.observation.eventSequence = 2;
	const input = buildNativeEventInput(record, mergePlannerRequest(newest, stale).nativeEvent);
	assert.match(input, /iron_pickaxe/, 'the newest inventory still reaches the model');
	const payload = parse(input);
	const kept = payload.mergedEvents.find((entry) => (entry.eventSequence ?? entry.observation?.eventSequence) === 3);
	assert.ok(kept?.observation?.inventory, 'the newer owed event keeps its own inventory');
});

test('live-shaped samples are ordered by their own timestamps, also when a merge pairs a program\'s sequence with an older sample', () => {
	// Live observation wakes carry their sequence on the request only; each sample has its own observedAtEpochMs.
	const sample = (at, itemId) => ({ observedAtEpochMs: at, player: { health: 18 }, inventory: { items: [{ slot: 0, itemId, count: 1 }] }, world: { dimension: 'minecraft:overworld' } });
	const older = { goalRevision: 1, priority: 'urgent', trigger: 'damage', eventSequence: 5, nativeEvent: { event: 'observation', trigger: 'damage', observation: sample(1_000, 'minecraft:oak_log') } };
	const newer = { goalRevision: 1, priority: 'urgent', trigger: 'damage', eventSequence: 9, nativeEvent: { event: 'observation', trigger: 'damage', observation: sample(2_000, 'minecraft:iron_pickaxe') } };
	assert.match(buildNativeEventInput(record, mergePlannerRequest(newer, older).nativeEvent), /iron_pickaxe/, 'newer owed observation keeps its world');
	const forward = parse(buildNativeEventInput(record, mergePlannerRequest(older, newer).nativeEvent));
	assert.ok(forward.mergedEvents.every((entry) => entry.observation?.inventory === undefined), 'in order, owed events leave the world to the wake');
	// A program event's sequence (10) lands beside an older observation wake's sample (sequence 5, earlier timestamp).
	// (the steer-failure requeue: pending holds the newer program decision, the failed delivery is the older wake).
	const program = { goalRevision: 1, priority: 'urgent', trigger: 'damage', eventSequence: 10, nativeEvent: { event: 'program_attention', programId: 'p-1', goalRevision: 1, eventSequence: 10,
		status: { engineState: 'PAUSED', decision: { decisionId: 'p-1:d-1', trigger: 'damage' } }, observation: sample(2_000, 'minecraft:iron_pickaxe') } };
	const delivery = { goalRevision: 1, priority: 'urgent', trigger: 'continuation', eventSequence: 5, nativeEvent: { event: 'observation', trigger: 'continuation', observation: sample(1_000, 'minecraft:oak_log') } };
	const merged = mergePlannerRequest(program, delivery);
	assert.equal(merged.nativeEvent.eventSequence, 10, 'the program\'s sequence sits beside the older sample');
	assert.match(buildNativeEventInput(record, merged.nativeEvent), /iron_pickaxe/, 'the newest inventory still reaches the model');
});

test('older failed receipts of an owed result are capped at 8 beside its newest 8', () => {
	const first = ended(1, 'FAILED'), next = wake('threat', 3);
	first.nativeEvent.result.receipts = Array.from({ length: 64 }, (_, index) => ({ actionId: `a-${index}`, state: 'FAILED', reasonCode: `r-${index}` }));
	first.nativeEvent.result.failure = 'the whole program failed';
	const history = parse(buildNativeEventInput(record, mergePlannerRequest(next, first).nativeEvent)).mergedEvents.find((entry) => entry.program?.result !== undefined);
	assert.equal(history.program.result.receipts.length, 16);
	assert.equal(history.program.result.omittedReceipts, 48);
	assert.equal(history.program.result.receipts.at(-1).actionId, 'a-63', 'the newest receipt is kept');
	assert.equal(history.program.result.failure, 'the whole program failed');
});

test('86 owed danger wakes from a long step stay in order and the wake stays bounded', () => {
	// Fresh r5: a 13.7 min obtain kept the model's turn open; 86 owed wakes reached the model at its end in one 1 MB wake.
	const world = (sequence) => ({ blocks: Array.from({ length: 120 }, (_, x) => ({ x: x + sequence, y: 64, z: sequence, blockId: 'minecraft:stone' })),
		entities: Array.from({ length: 12 }, (_, index) => ({ uuid: `00000000-0000-4000-8000-${String(index).padStart(12, '0')}`, type: 'minecraft:zombie', x: index + sequence, y: 64, z: 0, distance: 8 + index })),
		inventory: { items: Array.from({ length: 30 }, (_, slot) => ({ slot, itemId: 'minecraft:cobblestone', count: 64 - slot })) } });
	let merged = null;
	for (let sequence = 1; sequence <= 86; sequence += 1) {
		const next = wake('damage', sequence);
		next.nativeEvent.observation.player.health = 20 - (sequence % 10);
		Object.assign(next.nativeEvent.observation, world(sequence));
		merged = merged === null ? next : mergePlannerRequest(merged, next);
	}
	const input = buildNativeEventInput(record, merged.nativeEvent);
	const payload = parse(input);
	assert.equal(payload.mergedEvents.length, 86, 'every owed event is still listed');
	assert.deepEqual(payload.mergedEvents.map((entry) => entry.eventSequence ?? entry.observation?.eventSequence), Array.from({ length: 86 }, (_, index) => index + 1));
	assert.ok(payload.mergedEvents.every((entry) => entry.observation.blocks === undefined && entry.observation.entities === undefined && entry.observation.inventory === undefined));
	assert.ok(Buffer.byteLength(input) < 200_000, `wake ${Buffer.byteLength(input)} bytes`);
	// The raw queue is untouched: steering still reads each owed event's full facts.
	assert.equal(merged.nativeEvent.mergedEvents[0].observation.blocks.length, 120);
});

test('owed history past 16 KB shortens its oldest non-danger entries first and keeps every threat row and failure', () => {
	// Decision logs from 24 Nov on: 49 of 334 wakes carrying owed history held over 16 KB of it, up to 155 KB.
	const watched = (sequence) => Array.from({ length: 10 }, (_, index) => ({ uuid: `00000000-0000-4000-8000-${String(sequence * 100 + index).padStart(12, '0')}`,
		type: 'minecraft:blaze', distance: 12 + index, bearing: index * 10, signals: ['ranged_sight'], lineOfSight: true, risk: 65.4, expectedHitDamage: 6 }));
	const attention = (sequence) => ({ goalRevision: 1, priority: 'urgent', trigger: 'attention', nativeEvent: { event: 'observation', trigger: 'attention', eventSequence: sequence,
		observation: { observedAtEpochMs: sequence, player: { health: 20, x: sequence, y: 64, z: 0, threats: watched(sequence) }, world: { dimension: 'minecraft:the_nether' } } } });
	const hit = (sequence) => ({ goalRevision: 1, priority: 'urgent', trigger: 'damage', nativeEvent: { event: 'observation', trigger: 'damage', eventSequence: sequence,
		observation: { observedAtEpochMs: sequence, player: { health: 12, x: sequence, y: 64, z: 0, lastAttacker: { type: 'minecraft:blaze' }, threats: watched(sequence) }, world: { dimension: 'minecraft:the_nether' } } } });
	const failed = ended(3, 'FAILED');
	failed.nativeEvent.result.failure = 'the bridge to the fortress failed';
	let merged = null;
	for (let sequence = 1; sequence <= 30; sequence += 1) {
		const next = sequence === 3 ? failed : sequence % 10 === 5 ? hit(sequence) : attention(sequence);
		merged = merged === null ? next : mergePlannerRequest(merged, next);
	}
	const payload = parse(buildNativeEventInput(record, merged.nativeEvent));
	const owed = payload.mergedEvents;
	assert.equal(owed.length, 30, 'every owed event is still listed');
	assert.deepEqual(owed.map((entry) => entry.eventSequence ?? entry.observation?.eventSequence), Array.from({ length: 30 }, (_, index) => index + 1));
	const bytes = Buffer.byteLength(JSON.stringify(owed));
	const hits = owed.filter((entry) => entry.trigger === 'damage');
	const hitBytes = hits.reduce((total, entry) => total + Buffer.byteLength(JSON.stringify(entry)), 0);
	// Each entry here lists 10 mobs no other entry lists: a distinct mob is never dropped, so its row is outside the bound.
	const rows = owed.filter((entry) => entry.trigger !== 'damage').flatMap((entry) => [...(entry.hud?.threats ?? []), ...(entry.observation?.player?.threats ?? [])]);
	assert.equal(new Set([...rows, ...hits.flatMap((entry) => entry.hud?.threats ?? entry.observation?.player?.threats)].map((row) => row.uuid)).size, 290, 'every mob an owed entry listed is still listed');
	assert.ok(bytes <= 16_384 + hitBytes + Buffer.byteLength(JSON.stringify(rows)), `owed history ${bytes} bytes`);
	assert.equal(hits.length, 3, 'each hit stays');
	for (const entry of hits) {
		assert.equal(entry.hud?.threats?.length ?? entry.observation?.player?.threats?.length, 10, 'a hit keeps all its threat rows');
		assert.ok(JSON.stringify(entry).includes('minecraft:blaze'), 'a hit keeps its attacker');
	}
	const failure = owed.find((entry) => entry.eventSequence === 3);
	assert.equal(failure.program.result.failure, 'the bridge to the fortress failed', 'an owed failure keeps its explanation');
	assert.equal(failure.program.result.receipts.at(-1).state, 'FAILED');
	assert.equal(owed[0].shortened, true, 'the oldest non-danger entry is shortened first');
	assert.equal(owed[0].trigger, 'attention');
	// 290 mobs no entry shares never fit 16 KB, so every entry is shortened; each still lists its own mobs.
	assert.equal((owed.at(-1).hud?.threats ?? owed.at(-1).observation?.player?.threats).length, 10, 'the newest entry keeps every mob it listed');
	// The raw queue is untouched: steering still reads each owed event's full facts.
	assert.equal(merged.nativeEvent.mergedEvents[0].observation.player.threats.length, 10);
});

test('a long fight lists each mob once in its shortened owed entries, with sightings, latest distance and the hits it landed', () => {
	// Decision logs from 24 Nov on: after shortening, threat rows were the largest part of 23 of 48 owed lists still over
	// 16 KB, the same few mobs repeated in every entry.
	const blaze = (index) => `00000000-0000-4000-8000-${String(index).padStart(12, '0')}`;
	const rows = (sequence) => Array.from({ length: 8 }, (_, index) => ({ uuid: blaze(index), type: 'minecraft:blaze', distance: 20 - (sequence % 7) - index,
		bearing: index * 40, signals: index === 0 && sequence > 20 ? ['ranged_sight', 'targeting'] : ['ranged_sight'], targeting: index === 0 && sequence > 20,
		lineOfSight: true, targetable: true, risk: 65.4, expectedHitDamage: 6, perception: 'visible', closingSpeed: 0.4, approaching: true }));
	let health = 20;
	const step = (sequence) => {
		const hit = sequence % 6 === 0;
		if (hit) health -= 3;
		return { goalRevision: 1, priority: 'urgent', trigger: hit ? 'damage' : 'threat', nativeEvent: { event: 'observation', trigger: hit ? 'damage' : 'threat', eventSequence: sequence,
			observation: { observedAtEpochMs: sequence, player: { health, x: sequence, y: 64, z: 0, ...(hit ? { lastAttacker: { uuid: blaze(0), type: 'minecraft:blaze', distance: 6 } } : {}),
				threats: rows(sequence).map((row) => (row.signals.length > 1 ? row : { ...row, signals: [...row.signals, 'imminent'] })) }, world: { dimension: 'minecraft:the_nether' } } } };
	};
	let merged = null;
	for (let sequence = 1; sequence <= 30; sequence += 1) merged = merged === null ? step(sequence) : mergePlannerRequest(merged, step(sequence));
	const owed = parse(buildNativeEventInput(record, merged.nativeEvent)).mergedEvents;
	assert.equal(owed.length, 30, 'every owed event is still listed');
	const listed = (entry) => [...(entry.hud?.threats ?? []), ...(entry.observation?.player?.threats ?? [])];
	const shortened = owed.filter((entry) => entry.shortened === true);
	assert.ok(shortened.length >= 20, `${shortened.length} entries shortened`);
	const first = shortened.flatMap(listed);
	// One row per mob is never dropped and sits outside the bound.
	const bytes = Buffer.byteLength(JSON.stringify(owed));
	assert.ok(bytes <= 16_384 + Buffer.byteLength(JSON.stringify(first)), `owed history ${bytes} bytes`);
	assert.deepEqual(first.map((row) => row.uuid).sort(), Array.from({ length: 8 }, (_, index) => blaze(index)), 'each mob is listed once across the shortened entries');
	const attacker = first.find((row) => row.uuid === blaze(0));
	assert.equal(attacker.sightings, shortened.length, 'the row counts every shortened entry that listed the mob');
	assert.equal(attacker.distance, 20 - 1, 'the row keeps the first distance');
	assert.equal(attacker.latestDistance, 20 - (shortened.at(-1).eventSequence % 7), 'and the latest one');
	assert.equal(attacker.targeting, true, 'a later targeting row is kept');
	assert.ok(attacker.signals.includes('targeting'));
	const shortenedHits = shortened.filter((entry) => entry.trigger === 'damage').length;
	assert.ok(shortenedHits >= 2);
	assert.equal(attacker.hits, shortenedHits, 'each hit it landed is counted');
	assert.equal(attacker.healthLost, 3 * shortenedHits, 'and the health those hits took');
	for (const entry of shortened.filter((entry) => entry.trigger === 'damage')) {
		assert.equal(entry.hud?.lastAttacker?.uuid ?? entry.observation?.player?.lastAttacker?.uuid, blaze(0), 'a shortened hit still names its attacker');
		assert.match(String(entry.hud?.health ?? entry.observation?.player?.health), /\d/, 'and the health after it');
	}
	const full = owed.filter((entry) => entry.shortened !== true);
	assert.ok(full.length > 0 && full.every((entry) => listed(entry).length === 8), 'the newest entries keep every row of their own');
	// The model reads the encoded wake, with lean input on or off: the folded counts reach it.
	for (const lean of ['', '1']) {
		const saved = process.env.ARENA_LEAN_INPUT;
		process.env.ARENA_LEAN_INPUT = lean;
		try {
			const seen = decodeModelFacts(parse(encodeNativeEventInput(buildNativeEventInput(record, merged.nativeEvent)))).mergedEvents;
			const rows = seen.filter((entry) => entry.shortened === true).flatMap((entry) => [...(entry.observation?.threats ?? []), ...(entry.hud?.threats ?? []), ...(entry.observation?.player?.threats ?? [])]);
			const row = rows.find((candidate) => candidate.uuid === blaze(0));
			assert.ok(row, `lean ${lean || 'off'}: the attacker's row reaches the model`);
			assert.deepEqual([row.sightings, row.latestDistance, row.hits, row.healthLost], [attacker.sightings, attacker.latestDistance, attacker.hits, attacker.healthLost], `lean ${lean || 'off'}`);
		} finally {
			if (saved === undefined) delete process.env.ARENA_LEAN_INPUT; else process.env.ARENA_LEAN_INPUT = saved;
		}
	}
	// The raw queue is untouched: steering still reads each owed event's full facts.
	assert.equal(merged.nativeEvent.mergedEvents.at(-1).observation.player.threats.length, 8);
});

test('a promoted aiming threat row interrupts and reaches model input', () => {
	const skeleton = '00000000-0000-4000-8000-000000000009';
	const entries = Array.from({ length: 7 }, (_, index) => ({ uuid: `00000000-0000-4000-8000-00000000000${index}`, type: 'minecraft:zombie', distance: 6, signals: ['attacked'] }));
	entries.push({ uuid: skeleton, type: 'minecraft:skeleton', distance: 10, signals: ['targeting', 'ranged_sight', 'ranged_aiming'] });
	const request = { goalRevision: 1, priority: 'urgent', trigger: 'threat',
		nativeEvent: { event: 'observation', trigger: 'threat', eventSequence: 9, observation: { player: { health: 20, threats: entries } } } };
	assert.equal(nativeSteerInterruption(request), 'danger');
	const input = buildNativeEventInput(record, request.nativeEvent);
	assert.match(input, /ranged_aiming/);
	assert.ok(input.includes(skeleton.slice(-12)) || input.includes(skeleton), 'the aiming threat is identified in model input');
});

for (const [trigger, player, lead] of [
	['drowning', { underWater: true, air: 60, maxAir: 300, breathable: { x: 4, y: 65, z: 8, distance: 1, direction: 'up' } }, /drowning\. 3s air left; Breathable 4,65,8 1m up/],
	['cloud', { clouds: [{ harmful: true, contact: true, nearestExit: { x: 4, y: 64, z: 8 } }], harm: { source: 'minecraft:dragon_breath', hpLossPerSecond: 3 } }, /harmful cloud contact\. 3 HP\/s; Nearest exit 4,64,8/],
	['projectile', { incomingProjectiles: [{ type: 'minecraft:small_fireball', damaging: true, etaSeconds: 0.4, bearing: 20 }] }, /incoming small_fireball hits in 0.4s, bearing 20/],
]) test(`${trigger} wake and program decision lead with the current danger facts`, () => {
	for (const event of ['observation', 'program_attention']) {
		const input = buildNativeEventInput(record, { event, trigger, observation: { player },
			...(event === 'program_attention' ? { status: { engineState: 'SUSPENDED', decision: { decisionId: 'd1', trigger, priority: 'urgent' } } } : {}) });
		assert.match(input.split('\n')[0], lead);
		assert.doesNotMatch(input.split('\n')[0], /Update; act on fresh facts/);
	}
});

test('F1 air feedback distinguishes surfacing from travel and offers refill and route choices', () => {
	const input = buildNativeEventInput(record, { event: 'observation', trigger: 'drowning', observation: {
		player: { underWater: true, air: 290, maxAir: 300, waterMotion: 'sinking', breathable: { x: 666.5, y: 62.75, z: 2522.5, distance: 2, direction: 'up' } },
	} });
	assert.match(input.split('\n')[0], /14.5s air left; Breathable 666.5,62.75,2522.5 2m up/);
	assert.match(input.split('\n')[0], /Surfacing alone does not advance a route.*do_step escape.*swims to air and out onto dry footing.*moveTo travel.*doors create air/);
	assert.doesNotMatch(input.split('\n')[0], /hold jump/);
});

test('afloat recovery is explained after surfacing, including when the air bar is full', () => {
	for (const air of [0, 140, 300]) {
		const player = { health: 14, inWater: true, underWater: false, onGround: false, air, maxAir: 300 };
		const lead = patch => buildNativeEventInput(record, { event: 'observation', trigger: 'attention',
			observation: { player: { ...player, ...patch }, currentAction: { active: false } } }).split('\n')[0];
		assert.match(lead({}), /body still afloat.*Released input sinks.*Guard deletion cancels/);
		for (const patch of [{ onGround: true }, { inWater: false }, { passenger: true }, { dead: true }]) {
			assert.doesNotMatch(lead(patch), /body still afloat/);
		}
	}
});

test('ground-ahead facts reach model event HUD before any movement command', () => {
	const groundAhead = { status: 'unknown', at: 0.5, drop: 0, atLeast: true };
	const input = decodeModelFacts(parse(encodeNativeEventInput(buildNativeEventInput(record, {
		event: 'observation', trigger: 'attention', observation: { player: { health: 20, onGround: true, groundAhead } },
	}))));
	assert.deepEqual(input.observation.groundAhead, groundAhead);
});
