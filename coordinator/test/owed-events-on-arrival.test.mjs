import test from 'node:test';
import assert from 'node:assert/strict';
import { mergePlannerRequest, buildNativeEventInput } from '../src/dynamic-main.mjs';

const facts = input => JSON.parse(input.slice(input.indexOf('\n') + 1));
const task = { goalRevision: 1, currentGoal: 'Beat the game' };
const hit = (sequence, seen = {}) => ({ goalRevision: 1, priority: 'urgent', trigger: 'damage', nativeEvent: { event: 'observation', trigger: 'damage', eventSequence: sequence, observation: {
	eventSequence: sequence, observedAtEpochMs: 1_000 * sequence, world: { dimension: 'minecraft:overworld' },
	player: { x: sequence, y: 64, z: 0, health: 20 - sequence % 19, lastAttacker: { type: 'minecraft:zombie' } }, inventory: { items: [{ slot: 0, itemId: 'minecraft:dirt', count: 1 + sequence % 60 }] },
	entities: [{ uuid: `e-${sequence}`, type: 'minecraft:zombie', x: sequence + 2, y: 64, z: 0, distance: 2, hostile: true, alive: true, appearance: { pose: 'standing' } }], ...seen } } });
const queue = requests => requests.reduce((merged, request) => mergePlannerRequest(merged, request), null).nativeEvent;
/** Thirty books with long names: an event tells them now, and history leaves them out. */
const carried = size => ({ items: Array.from({ length: 30 }, (_, slot) => ({ slot, itemId: 'minecraft:written_book', count: 1, displayName: `${slot} ${'e'.repeat(size / 30)}` })) });
/** The same events without anything worked out for them before, as after a restart. */
const unprepared = nativeEvent => ({ ...nativeEvent, mergedEvents: structuredClone(nativeEvent.mergedEvents) });

/** How much data `run` turns into text or back: the work that held every bot when a long list was delivered. */
function textWork(run) {
	const { stringify, parse } = JSON;
	let characters = 0;
	JSON.stringify = (...args) => { const text = stringify(...args); characters += text?.length ?? 0; return text; };
	JSON.parse = (text, ...rest) => { characters += String(text).length; return parse(text, ...rest); };
	try { run(); } finally { JSON.stringify = stringify; JSON.parse = parse; }
	return characters;
}

test('delivering a wake does not go through everything a bot saw at each kept event again', () => {
	const owing = size => ({ ...queue(Array.from({ length: 5 }, (_, index) => hit(index + 1, { inventory: carried(size) }))), ...hit(30).nativeEvent });
	const little = owing(30), much = owing(9_000);
	assert.equal(buildNativeEventInput(task, much), buildNativeEventInput(task, little), 'history leaves the pockets out');
	const work = textWork(() => buildNativeEventInput(task, little));
	assert.equal(textWork(() => buildNativeEventInput(task, much)), work);
	// The count does see that work: a list nothing was worked out for costs far more.
	const unknown = textWork(() => buildNativeEventInput(task, unprepared(much)));
	assert.ok(unknown > 2 * work, `${unknown} against ${work}`);
});

test('an event joining a long list is the only one worked out', () => {
	const joining = count => { const before = Array.from({ length: count }, (_, index) => hit(100 + index)).reduce((merged, request) => mergePlannerRequest(merged, request), null), next = hit(500); return textWork(() => mergePlannerRequest(before, next)); };
	assert.equal(joining(30), joining(10));
});

test('a kept event says what its own message would have said, on both sides of the byte budget', () => {
	const failed = { actionId: 'order-1', actionType: 'obtain', state: 'FAILED', reasonCode: 'NO_PATH', message: 'w'.repeat(2_000) };
	const tasks = [task, { ...task, goalRevision: 12_345, currentGoalSpec: { type: 'text', body: 'g'.repeat(3_000) } }];
	const told = { 'whole under both tasks': 0, 'shortened by the big task only': 0, 'shortened under both': 0 };
	for (let size = 3_000; size <= 15_000; size += 750) {
		const native = queue([hit(1, { lastResult: failed, inventory: carried(size) }), hit(2)]);
		const texts = tasks.map((record) => {
			const delivered = facts(buildNativeEventInput(record, native)).mergedEvents;
			native.mergedEvents.forEach((event, index) => {
				const { goal, goalSpec, goalRevision, mode, conversation, observation, ...own } = facts(buildNativeEventInput(record, event));
				const { observation: kept, observationFieldsEqualToCurrent, ...message } = delivered[index];
				assert.deepEqual(message, own, `size ${size}`);
				assert.ok(Object.keys(kept).length > 1);
				for (const [key, value] of Object.entries(kept)) if (key !== 'world') assert.deepEqual(value, observation[key], `${key} at size ${size}`);
			});
			return JSON.stringify(delivered[0]);
		});
		assert.equal(buildNativeEventInput(tasks[1], unprepared(native)), buildNativeEventInput(tasks[1], native));
		const whole = texts.map((text) => text.includes(failed.message));
		told[whole[1] ? 'whole under both tasks' : whole[0] ? 'shortened by the big task only' : 'shortened under both'] += 1;
	}
	for (const [kind, times] of Object.entries(told)) assert.ok(times > 0, `no event was ${kind}`);
});

test('a switch changed after an event arrived counts at delivery', (t) => {
	const before = process.env.ARENA_LEAN_INPUT;
	t.after(() => { if (before === undefined) delete process.env.ARENA_LEAN_INPUT; else process.env.ARENA_LEAN_INPUT = before; });
	const seen = { ready: true, entities: [{ uuid: 'blaze', type: 'minecraft:blaze', x: 8, y: 66, z: 0, distance: 6, hostile: true, alive: true }] };
	const texts = ['', '1'].map((arrival) => {
		process.env.ARENA_LEAN_INPUT = arrival;
		const native = queue([hit(1, seen), hit(2)]);
		return ['', '1'].map((delivery) => {
			process.env.ARENA_LEAN_INPUT = delivery;
			const text = buildNativeEventInput(task, native);
			assert.equal(text, buildNativeEventInput(task, unprepared(native)));
			return text;
		});
	});
	assert.notEqual(texts[0][0], texts[0][1]);
	assert.deepEqual(texts[0], texts[1]);
});

test('an event newer than the sample the wake is told from keeps its whole world', () => {
	const native = queue([hit(1), hit(5)]);
	const [older, newer] = facts(buildNativeEventInput(task, { ...native, eventSequence: 3, observation: hit(3).nativeEvent.observation })).mergedEvents;
	assert.equal(older.observation.entities, undefined);
	assert.equal(newer.observation.entities.length, 1);
});
