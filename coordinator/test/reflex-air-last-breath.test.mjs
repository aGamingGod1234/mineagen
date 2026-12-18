import assert from 'node:assert/strict';
import test from 'node:test';
import { AIR_LAST_BREATH, ReflexBook, normalizeReflexEntries } from '../src/reflexes.mjs';

const live = () => ({ world: { dimension: 'minecraft:overworld' }, player: { health: 20 } });
const dead = () => ({ player: { dead: true }, status: 'PLAYER_DEAD' });
const air = (book) => book.list('a').filter((row) => row.id.startsWith('default-air')).map((row) => `${row.id}${row.default ? '*' : ''}`);
const rule = (book, id) => book.payload('a').rules.find((entry) => entry.id === id);

const withSwitch = (value, body) => {
	const before = process.env.MINEAGEN_REFLEX_AIR_LAST_BREATH;
	if (value === undefined) delete process.env.MINEAGEN_REFLEX_AIR_LAST_BREATH; else process.env.MINEAGEN_REFLEX_AIR_LAST_BREATH = value;
	try { return body(); } finally { if (before === undefined) delete process.env.MINEAGEN_REFLEX_AIR_LAST_BREATH; else process.env.MINEAGEN_REFLEX_AIR_LAST_BREATH = before; }
};

test('reflex.airLastBreath on: a switch-off of the air reflex leaves the last breath, which the model cannot remove', () => withSwitch('on', () => {
	const book = new ReflexBook({ instincts: false });
	book.observeContext('a', live());
	assert.deepEqual(air(book), ['default-air*'], 'with the air reflex on, no last breath beside it');
	book.apply('a', normalizeReflexEntries([{ id: 'default-air', remove: true }]));
	assert.deepEqual(air(book), ['default-air-last*'], 'the switch-off quiets the early rise; the last breath takes its place');
	assert.deepEqual(rule(book, 'default-air-last').when, [{ type: 'air_below', bubbles: 1 }]);
	assert.deepEqual(rule(book, 'default-air-last').do, { type: 'swim_up' });
	book.apply('a', normalizeReflexEntries([{ id: AIR_LAST_BREATH.id, remove: true }, { id: '*', remove: true }]));
	assert.deepEqual(air(book), ['default-air-last*'], 'the model cannot remove it');
	assert.equal(book.observeContext('a', live()), false, 'the same context sends nothing new');
	book.observeContext('a', dead());
	book.observeContext('a', live());
	assert.deepEqual(air(book), ['default-air*'], 'a respawn brings the air reflex back and the last breath leaves');
}));

test('reflex.airLastBreath on: a model rule replacing the air reflex keeps the last breath under it', () => withSwitch('on', () => {
	const book = new ReflexBook({ instincts: false });
	book.observeContext('a', live());
	book.apply('a', normalizeReflexEntries([{ id: 'default-air', when: { type: 'air_below', bubbles: 2 }, do: { type: 'swim_up' } }]));
	assert.deepEqual(air(book), ['default-air', 'default-air-last*']);
}));

test('reflex.airLastBreath off (the old behaviour): a switch-off leaves no rise at all', () => withSwitch(undefined, () => {
	const book = new ReflexBook({ instincts: false });
	book.observeContext('a', live());
	book.apply('a', normalizeReflexEntries([{ id: 'default-air', remove: true }]));
	assert.deepEqual(air(book), []);
	assert.equal(book.observeContext('a', live()), false);
	assert.deepEqual(air(book), []);
}));
