import assert from 'node:assert/strict';
import test from 'node:test';
import { KINDS, buildCommands, home, places, verdict } from '../../scripts/quality/lib/home-asks.mjs';

const homes = Array.from({ length: 16 }, (_, i) => home(i));

test('sixteen homes: four of each kind, each kind with every way to name a chest, three different names in each', () => {
	for (const kind of KINDS) {
		const rows = homes.filter((row) => row.kind === kind);
		assert.equal(rows.length, 4);
		assert.equal(new Set(rows.map((row) => row.sign)).size, 4);
		assert.equal(new Set(rows.map((row) => row.thing.word)).size, 4, kind);
		assert.equal(new Set(rows.map((row) => row.asker)).size, 2, kind);
	}
	assert.equal(new Set(homes.map((row) => row.text)).size, 16);
	for (const row of homes) {
		assert.equal(new Set(row.chests.map((chest) => chest.label)).size, 3);
		assert.ok(row.text.toLowerCase().includes(row.chests[row.right].label.toLowerCase()));
		const holds = (chest) => chest.items.some(([, id]) => id === row.thing.id);
		assert.equal(holds(row.chests[row.right]), row.kind !== 'missing');
		assert.ok(row.chests.every((chest) => new Set(chest.items.map(([slot]) => slot)).size === chest.items.length));
	}
	assert.ok(homes.filter((row) => row.kind === 'missing').every((row) => row.chests.some((chest, n) => n !== row.right && chest.items.some(([, id]) => id.split('_').at(-1) === row.thing.id.split('_').at(-1)))), 'another chest always holds one like it');
});

test('everybody stands on a free floor cell, and a chest in the back room is behind a wall with a shut door', () => {
	for (const row of homes) {
		const spots = places(row, [100, 70, 100]);
		const taken = row.chests.map((chest) => chest.cell);
		for (const [x, y, z] of [spots.bot, spots.asker]) {
			assert.equal(y, 71);
			assert.ok(!taken.some(([cx, , cz]) => cx === x - 100.5 && (cz === z - 100.5 || cz + 1 === z - 100.5)));
		}
		const built = buildCommands(row, [100, 70, 100]);
		assert.equal(built.filter((line) => line.includes('half=lower')).length, row.kind === 'door' ? 2 : 1);
		assert.equal(built.filter((line) => /sign\[/.test(line)).length, row.sign === 'anvil' ? 0 : 3);
	}
});

test('the verdict counts the right thing in the right hands, and nothing else moved', () => {
	const row = homes[0], missing = homes[1];
	const good = { asker: 1, askerAny: 1, other: 0, botHas: 0, chests: row.chests.map((_, n) => (n === row.right ? 5 : 6)), full: [6, 6, 6], own: 0, said: [] };
	assert.equal(verdict(row, good).pass, true);
	assert.match(verdict(row, { ...good, asker: 0, askerAny: 0, botHas: 1 }).why, /never got it/);
	assert.match(verdict(row, { ...good, own: 1 }).why, /its own/);
	assert.match(verdict(row, { ...good, asker: 0, other: 1 }).why, /who had not asked/);
	assert.match(verdict(row, { ...good, chests: [5, 5, 5] }).why, /took from the/);
	const none = { ...good, asker: 0, askerAny: 0, chests: [6, 6, 6] };
	assert.equal(verdict(missing, { ...none, said: ["Your sword isn't in Food."] }).pass, true);
	assert.equal(verdict(missing, { ...none, said: ['On my way!'] }).pass, false);
	assert.equal(verdict(missing, { ...none, chests: [5, 6, 6], askerAny: 1, said: ['Not there, so I took another'] }).pass, false);
});
