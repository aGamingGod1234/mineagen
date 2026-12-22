import assert from 'node:assert/strict';
import test from 'node:test';
import { MEASURED_SESSION, estimateHourlyTokens, measureTokenBudget, representativeWake, representativeRecord, representativeRecordedWake } from '../src/benchmark/token-budget.mjs';
import { EVENT_BLOCK_DEFAULTS, buildNativeEventInput } from '../src/dynamic-main.mjs';
import { ModelObservationViews, decodeModelFacts, encodeNativeEventInput } from '../src/model-fact-encoding.mjs';

const payload = (input) => decodeModelFacts(JSON.parse(input.slice(input.indexOf('\n') + 1)));

test('a representative wake stays inside its byte budget for every provider', () => {
	const sizes = measureTokenBudget();
	assert.ok(sizes.eventRawBytes <= 11_000, `raw event ${sizes.eventRawBytes} bytes`);
	assert.ok(sizes.eventEncodedFirstBytes <= 9_000, `first encoded event ${sizes.eventEncodedFirstBytes} bytes`);
	assert.ok(sizes.eventEncodedRepeatBytes <= 7_500, `repeat encoded event ${sizes.eventEncodedRepeatBytes} bytes`);
	assert.ok(sizes.eventEncodedRepeatBytes < sizes.eventEncodedFirstBytes / 2,
		`repeated wake event delta ${sizes.eventEncodedRepeatBytes} bytes vs full ${sizes.eventEncodedFirstBytes} bytes`);
	assert.ok(sizes.toolSchemaBytes <= 34_500, `tool schemas ${sizes.toolSchemaBytes} bytes`);
});

test('a wake with the recorded section mix stays inside its byte budget, full and lean', () => {
	// This wake carries the mix of recorded decision-test wakes: a now header, tagged gear and tagged blocks.
	const sizes = {};
	const previous = process.env.ARENA_LEAN_INPUT;
	try {
		for (const lean of ['0', '1']) {
			process.env.ARENA_LEAN_INPUT = lean;
			const views = new ModelObservationViews(), record = representativeRecord();
			const first = encodeNativeEventInput(buildNativeEventInput(record, representativeRecordedWake(1)), views);
			const repeat = encodeNativeEventInput(buildNativeEventInput(record, representativeRecordedWake(2)), views);
			sizes[lean] = { first: Buffer.byteLength(first), repeat: Buffer.byteLength(repeat), now: Object.keys(payload(first).now ?? {}).length };
		}
	} finally { if (previous === undefined) delete process.env.ARENA_LEAN_INPUT; else process.env.ARENA_LEAN_INPUT = previous; }
	assert.ok(sizes[0].now >= 5 && sizes[1].now >= 5, `the now header is part of the mix: ${JSON.stringify(sizes)}`);
	assert.ok(sizes[0].first <= 11_500, `full first wake ${sizes[0].first} bytes`);
	assert.ok(sizes[0].repeat <= 2_150, `full repeat wake ${sizes[0].repeat} bytes`);
	assert.ok(sizes[1].first <= 6_500, `lean first wake ${sizes[1].first} bytes`);
	assert.ok(sizes[1].repeat <= 1_430, `lean repeat wake ${sizes[1].repeat} bytes`);
	assert.ok(sizes[1].first <= sizes[0].first * 0.6, `lean saves at least 40%: ${sizes[1].first} vs ${sizes[0].first}`);
});

test('unchanged goal, goalSpec and taskMemory are named instead of repeated within one provider context', () => {
	const record = representativeRecord();
	const views = new ModelObservationViews();
	const first = payload(encodeNativeEventInput(buildNativeEventInput(record, representativeWake(1)), views));
	assert.ok(first.goalSpec && first.taskMemory);
	assert.equal(first.sameAsPreviousEvent, undefined);
	const second = payload(encodeNativeEventInput(buildNativeEventInput(record, representativeWake(2)), views));
	assert.deepEqual(second.sameAsPreviousEvent, ['situation', 'goal', 'goalSpec', 'taskMemory']);
	assert.equal(second.conversation, undefined);
	assert.equal(second.goalSpec, undefined);
	assert.equal(second.goal, undefined, 'short fields are retained when their value exceeds the marker');

	const changed = representativeWake(3);
	// A store revision alone is bookkeeping: it does not defeat the omission.
	changed.taskMemory = { ...changed.taskMemory, revision: 42 };
	assert.deepEqual(payload(encodeNativeEventInput(buildNativeEventInput(record, changed), views)).sameAsPreviousEvent, ['situation', 'goal', 'goalSpec', 'taskMemory']);
	changed.taskMemory = { ...changed.taskMemory, lessons: [{ kind: 'lesson', key: 'lava', label: 'Lava', summary: 'Lava below the fortress bridge.' }] };
	const third = payload(encodeNativeEventInput(buildNativeEventInput(record, changed), views));
	assert.deepEqual(third.sameAsPreviousEvent, ['situation', 'goal', 'goalSpec']);
	assert.equal(third.taskMemory.lessons[0].key, 'lava');
	assert.equal(third.taskMemory.revision, undefined);

	views.reset();
	assert.equal(payload(encodeNativeEventInput(buildNativeEventInput(record, representativeWake(4)), views)).sameAsPreviousEvent, undefined, 'a new provider context gets everything again');
	const nether = representativeWake(5);
	nether.observation.world = { ...nether.observation.world, dimension: 'minecraft:the_nether' };
	assert.equal(payload(encodeNativeEventInput(buildNativeEventInput(record, nether), views)).sameAsPreviousEvent, undefined, 'another world identity is a new baseline');

	const failed = new ModelObservationViews();
	encodeNativeEventInput(buildNativeEventInput(record, representativeWake(6)), failed);
	failed.forgetEventView();
	assert.equal(payload(encodeNativeEventInput(buildNativeEventInput(record, representativeWake(7)), failed)).sameAsPreviousEvent, undefined, 'an undelivered turn is not a baseline');
});

test('event blocks omit only fields that follow from the row, and say so', () => {
	const wake = representativeWake(1);
	wake.observation.blocks = [
		{ stableId: '1,64,0', x: 1, y: 64, z: 0, blockId: 'minecraft:stone', tags: ['minecraft:mineable/pickaxe'], state: {}, bounds: [{ minX: 0, minY: 0, minZ: 0, maxX: 1, maxY: 1, maxZ: 1 }] },
		{ stableId: '2,64,0', x: 2, y: 64, z: 0, blockId: 'minecraft:oak_slab', tags: ['minecraft:slabs'], state: { type: 'bottom' }, bounds: [{ minX: 0, minY: 0, minZ: 0, maxX: 1, maxY: 0.5, maxZ: 1 }] },
		{ stableId: 'custom', x: 3, y: 64, z: 0, blockId: 'minecraft:dirt', tags: ['a'] },
		{ stableId: '4,64,0', x: 4, y: 64, z: 0, blockId: 'minecraft:dirt', tags: ['b'] },
	];
	const observation = payload(buildNativeEventInput(representativeRecord(), wake)).observation;
	assert.equal(observation.blockDefaults, EVENT_BLOCK_DEFAULTS);
	assert.deepEqual(observation.blockTags, { 'minecraft:stone': ['minecraft:mineable/pickaxe'], 'minecraft:oak_slab': ['minecraft:slabs'] });
	assert.deepEqual(observation.blocks[0], { x: 1, y: 64, z: 0, blockId: 'minecraft:stone' });
	assert.deepEqual(observation.blocks[1], { x: 2, y: 64, z: 0, blockId: 'minecraft:oak_slab', state: { type: 'bottom' }, bounds: [{ minX: 0, minY: 0, minZ: 0, maxX: 1, maxY: 0.5, maxZ: 1 }] });
	assert.equal(observation.blocks[2].stableId, 'custom', 'a stableId that is not x,y,z is kept');
	assert.deepEqual(observation.blocks[2].tags, ['a'], 'disagreeing tags for one blockId stay on the rows');
	assert.deepEqual(observation.blocks[3].tags, ['b']);
});

test('sight, workstation and tool-wear facts stay small next to a representative wake', async () => {
	const { encodeNativeEventInput: encode } = await import('../src/model-fact-encoding.mjs');
	const { withToolWear } = await import('../src/resource-facts.mjs');
	const sizes = (mutate) => {
		const wake = representativeWake(1);
		mutate(wake.observation);
		const raw = buildNativeEventInput(representativeRecord(), wake);
		return { raw: Buffer.byteLength(raw), encoded: Buffer.byteLength(encode(raw)) };
	};
	const base = sizes(() => {});
	const cave = { x: -452, y: 80, z: 131, distance: 15, bearing: -34, air: 61 };
	const vein = { blockId: 'minecraft:iron_ore', x: -441, y: 84, z: 126, distance: 4, bearing: 12, visible: 3 };
	const structure = { structure: 'village', x: -400, y: 63, z: 200, distance: 90, bearing: -20, new: true };
	const typical = sizes((observation) => { observation.sighted = { caves: [cave], veins: [vein] }; });
	const full = sizes((observation) => { observation.sighted = { structures: Array(4).fill(structure), caves: Array(3).fill(cave), veins: Array(4).fill(vein) }; });
	const leftBehind = sizes((observation) => { observation.leftBehind = [{ blockId: 'minecraft:crafting_table', x: -436, y: 86, z: 120, distance: 21 }]; });
	assert.ok(typical.encoded - base.encoded <= 256, `typical sighted costs ${typical.encoded - base.encoded} bytes`);
	assert.ok(full.encoded - base.encoded <= 900, `every sighted row costs ${full.encoded - base.encoded} bytes`);
	assert.ok(leftBehind.encoded - base.encoded <= 128, `one left-behind workstation costs ${leftBehind.encoded - base.encoded} bytes`);
	// Java sends damage:0/maxDamage:0 on every stack; the model view keeps wear only where it can change.
	const javaRows = (observation) => { observation.inventory.items = observation.inventory.items.map((item) => ({ damage: 0, maxDamage: 0, ...item })); };
	assert.deepEqual(sizes(javaRows), base, 'the always-zero damage pair on blocks never reaches the model');
	const rows = representativeWake(1).observation.inventory;
	javaRows({ inventory: rows });
	assert.ok(Buffer.byteLength(JSON.stringify(withToolWear(rows))) < Buffer.byteLength(JSON.stringify(rows)), 'wear rows are smaller than raw rows');
});

test('the hourly estimate counts the context each call re-reads', () => {
	const unbounded = estimateHourlyTokens({ calls: MEASURED_SESSION.modelCalls, turns: MEASURED_SESSION.turns, prefixTokens: 15_000, eventTokens: 4_000, toolResultTokens: 1_000, toolResults: 416, maxContextTokens: 160_000 });
	const rotated = estimateHourlyTokens({ calls: MEASURED_SESSION.modelCalls, turns: MEASURED_SESSION.turns, prefixTokens: 15_000, eventTokens: 4_000, toolResultTokens: 1_000, toolResults: 416, maxContextTokens: 64_000 });
	assert.ok(rotated.averageContextTokens < unbounded.averageContextTokens);
	assert.equal(rotated.averageContextTokens, 15_000 + 24_500);
});

test('model call and turn usage become flat trace fields', async () => {
	const { modelCallTraceFields, turnUsageTraceFields } = await import('../src/dynamic-main.mjs');
	assert.deepEqual(modelCallTraceFields({ last: { inputTokens: 70_205, cachedInputTokens: 70_000, cacheWriteInputTokens: 200, outputTokens: 40 },
		call: { provider: 'claude', turnId: '1:2', contextTokens: 70_205, rotations: 1, firstEventMs: 2_100, streamMs: 900, totalMs: 3_000, extra: 'ignored' } }),
	{ provider: 'claude', turnId: '1:2', contextTokens: 70_205, inputTokens: 70_205, cachedInputTokens: 70_000, cacheWriteInputTokens: 200, outputTokens: 40, rotations: 1, firstEventMs: 2_100, streamMs: 900, totalMs: 3_000 });
	assert.deepEqual(turnUsageTraceFields({ calls: 2, input: 5, cacheRead: 9, cacheWrite: 1, output: 7, costUsd: null, contextTokens: 15 }),
		{ modelCalls: 2, inputTokens: 5, cachedInputTokens: 9, cacheWriteInputTokens: 1, outputTokens: 7, contextTokens: 15 });
	assert.deepEqual(turnUsageTraceFields(undefined), {});
	assert.deepEqual(modelCallTraceFields({ call: { handoffBudget: { creditUsd: -0.1, totalReadUsd: 0.2, totalElectiveWriteUsd: 0.3, unsettledDebtUsd: 0.1, lastPayloadBytes: 1400, reservedWriteUsd: null, privateText: 'discard', lastWriteUsd: Infinity } } }).handoffBudget,
		{ creditUsd: -0.1, totalReadUsd: 0.2, totalElectiveWriteUsd: 0.3, unsettledDebtUsd: 0.1, lastPayloadBytes: 1400 });
});

test('mixed terrain still packs into one row table with optional columns and reconstructs exactly', async () => {
	const { mixedTerrainBlocks } = await import('../src/benchmark/token-budget.mjs');
	const { encodeModelFacts } = await import('../src/model-fact-encoding.mjs');
	const sizes = measureTokenBudget();
	assert.ok(sizes.mixedTerrainEncodedBytes <= 10_000, `mixed terrain event ${sizes.mixedTerrainEncodedBytes} bytes`);
	const wake = representativeWake(1);
	wake.observation.blocks = mixedTerrainBlocks();
	const raw = buildNativeEventInput(representativeRecord(), wake);
	const encoded = JSON.parse(encodeNativeEventInput(raw).slice(raw.indexOf('\n') + 1));
	assert.ok(Array.isArray(encoded.data.observation.blocks.$rows.optional));
	const expected = JSON.parse(raw.slice(raw.indexOf('\n') + 1));
	expected.observation = { ...expected.hud, ...expected.observation };
	delete expected.hud;
	assert.deepEqual(expected.conversation.entries, []);
	assert.equal(expected.conversation.omittedEntries, 0);
	delete expected.conversation;
	assert.deepEqual(decodeModelFacts(encoded), expected);
	const nulls = [{ a: 1, b: null }, { a: 2 }, { a: 3, b: 4 }];
	assert.deepEqual(decodeModelFacts(encodeModelFacts({ rows: nulls, pad: 'x'.repeat(1_100) })).rows, nulls, 'a real null in a sometimes-missing column stays exact');
});

test('budget compaction keeps block tags only for retained rows', () => {
	const wake = representativeWake(1);
	wake.observation.blocks = Array.from({ length: 32 }, (_, index) => ({ stableId: `${index},64,0`, x: index, y: 64, z: 0, blockId: `minecraft:block_${index}`, tags: [`minecraft:tag_${index}`, 'x'.repeat(300)] }));
	const observation = payload(buildNativeEventInput(representativeRecord(), wake)).observation;
	assert.ok(observation.blocks.length < 32, 'the oversized event was compacted');
	assert.deepEqual(Object.keys(observation.blockTags).sort(), observation.blocks.map((block) => block.blockId).sort());
});

test('raw sound perception events are dropped from model inputs only when heard is present', async () => {
	const { presentHeardSounds } = await import('../src/model-fact-encoding.mjs');
	const events = [{ sequence: 1, type: 'sound', soundId: 'minecraft:block.lava.pop' }, { sequence: 2, type: 'title', text: 'Night' }];
	const silent = representativeWake(1);
	silent.observation.perception = { latestSequence: 2, events };
	assert.equal(payload(buildNativeEventInput(representativeRecord(), silent)).observation.perception.events.length, 2, 'no heard section: unchanged');
	const hearing = representativeWake(1);
	hearing.observation.perception = { latestSequence: 2, events };
	hearing.observation.player = { ...hearing.observation.player, heard: [{ sound: 'lava', direction: 'ahead', elevation: 'level', distance: 6 }] };
	const perception = payload(buildNativeEventInput(representativeRecord(), hearing)).observation.perception;
	assert.deepEqual(perception.events.map((event) => event.type), ['title']);
	assert.equal(perception.soundEventsInHeard, 1);
	const tool = presentHeardSounds({ state: 'SUCCEEDED', observation: { heard: [], perception: { events } } });
	assert.deepEqual(tool.observation.perception.events.map((event) => event.type), ['title']);
	const plain = { observation: { perception: { events } } };
	assert.equal(presentHeardSounds(plain).observation.perception, plain.observation.perception);
});

test('a perception change made only of new sounds is not attention when heard is present', async () => {
	const { routinePerceptionChange, classifyObservationTrigger } = await import('../src/dynamic-main.mjs');
	const wire = (events, heard = []) => ({ heard, perception: { latestSequence: events.at(-1)?.sequence ?? 0, events } });
	const sounds = [{ sequence: 4, type: 'sound' }, { sequence: 5, type: 'sound' }];
	const payloadFor = { attention: true, changedFacts: ['perception'] };
	assert.equal(routinePerceptionChange(payloadFor, wire(sounds), 3), true);
	assert.equal(routinePerceptionChange(payloadFor, wire([...sounds, { sequence: 6, type: 'title' }]), 3), false, 'a title is still news');
	assert.equal(routinePerceptionChange({ ...payloadFor, changedFacts: ['perception', 'heard'] }, wire(sounds), 3), false, 'heard lava keeps its own fact');
	assert.equal(routinePerceptionChange(payloadFor, { perception: wire(sounds).perception }, 3), false, 'without heard nothing changes');
	assert.equal(routinePerceptionChange(payloadFor, wire(sounds), undefined), false, 'unknown baseline');
	assert.equal(classifyObservationTrigger({ attention: false, changedFacts: [] }, {}).attention, false);
});

test('an eye of ender flight reaches the next wake as attention, beside the heard summary', async () => {
	const { routinePerceptionChange } = await import('../src/dynamic-main.mjs');
	const flight = { sequence: 7, type: 'eye_of_ender_flight', from: { x: 0.5, y: 70, z: 0.5 }, to: { x: 8.5, y: 78, z: -7.5 }, yaw: -135, heading: 'northeast', flewBlocks: 11.3, vertical: 'rose', outcome: 'shattered' };
	const wake = representativeWake(1);
	wake.observation.perception = { latestSequence: 8, events: [flight, { sequence: 8, type: 'sound', soundId: 'minecraft:entity.ender_eye.death' }] };
	wake.observation.player = { ...wake.observation.player, heard: [{ sound: 'ender_eye', direction: 'ahead', elevation: 'level', distance: 6 }] };
	const observation = payload(buildNativeEventInput(representativeRecord(), wake)).observation;
	assert.deepEqual(observation.perception.events, [flight], 'raw builder retains the wire flight for final encoding');
	const { encodeNativeEventInput, ModelObservationViews, decodeModelFacts } = await import('../src/model-fact-encoding.mjs');
	const projected = decodeModelFacts(payload(encodeNativeEventInput(buildNativeEventInput(representativeRecord(), wake), new ModelObservationViews()))).observation;
	assert.deepEqual(projected.perception.events, []);
	assert.equal(projected['eye7'], '1,70,1 -135/11 up@78 broke');
	assert.equal(routinePerceptionChange({ attention: true, changedFacts: ['perception'] }, { heard: [], perception: wake.observation.perception }, 6), false, 'a flight is news, not routine sound');
});

test('rotating the recorded Sol Codex session at 64k context tokens halves its input', async () => {
	const { readFile } = await import('node:fs/promises');
	const { replayContextRotation } = await import('../src/benchmark/token-budget.mjs');
	const { DEFAULT_CONTEXT_ROTATION_TOKENS } = await import('../src/context-carry-over.mjs');
	const series = JSON.parse(await readFile(new URL('./fixtures/codex-sol-context-series.json', import.meta.url), 'utf8'));
	const calls = series.calls.map(([context, cached]) => ({ context, cached }));
	const prefixTokens = calls[0].context;
	const before = replayContextRotation({ calls, turnEnds: series.turnEnds, prefixTokens, thresholdTokens: 0 });
	const after = replayContextRotation({ calls, turnEnds: series.turnEnds, prefixTokens, thresholdTokens: DEFAULT_CONTEXT_ROTATION_TOKENS });
	// Recorded: 68 calls, 6,883,432 input tokens, 101,227 average context, 253,672 uncached.
	assert.equal(before.inputTokens, 6_883_432);
	assert.ok(after.inputTokens <= before.inputTokens * 0.5, `${after.inputTokens} input tokens after rotation`);
	assert.ok(after.averageContextTokens < 50_000, `${after.averageContextTokens} average context tokens`);
	// Each fresh thread's first call is counted wholly uncached, so uncached input grows a little; weighting cached input at
	// a tenth of the uncached price the session still costs about a third less.
	const weighted = ({ inputTokens, uncachedInputTokens }) => uncachedInputTokens + (inputTokens - uncachedInputTokens) / 10;
	assert.ok(weighted(after) <= weighted(before) * 0.7, `${Math.round(weighted(after))} vs ${Math.round(weighted(before))} weighted tokens`);
});
