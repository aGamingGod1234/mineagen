import test from 'node:test';
import assert from 'node:assert/strict';
import { leftOver, plan } from '../move-switches-to-files.mjs';

test('a switch of the branch becomes a file, and one that main changed too is left to its owner', () => {
	const base = new Map([['kept', 'a'], ['turnedOn', 'a'], ['gone', 'a'], ['both', 'a'], ['same', 'a'], ['mainOnly', 'a']]);
	const branch = new Map([['kept', 'a'], ['turnedOn', 'b'], ['both', 'b'], ['same', 'b'], ['mainOnly', 'a'], ['new', 'n'], ['landed', 'x'], ['landedOther', 'x']]);
	const main = new Map([['kept', 'a'], ['turnedOn', 'a'], ['gone', 'a'], ['both', 'c'], ['same', 'b'], ['mainOnly', 'd'], ['landed', 'x'], ['landedOther', 'y']]);
	const { write, remove, clash } = plan(base, branch, main);
	assert.deepEqual([...write], [['new', 'n'], ['turnedOn', 'b']]);
	assert.deepEqual(remove, ['gone']);
	assert.deepEqual(clash, ['both', 'landedOther']);
});

test('rows of the branch\'s own switches are carried over, any other line is named', () => {
	const diff = [
		'--- a/coordinator/test/switches.test.mjs', '+++ b/coordinator/test/switches.test.mjs',
		"-	['fight.ownShelter', 'A.java', 'x'],", "+	['fight.ownShelter', 'A.java', 'x'],	['dig.layFloor', 'B.java', 'y'],",
		"+		'dig.layFloor': { env: 'MINEAGEN_DIG_LAY_FLOOR', table: [] },", '+			properties: [[undefined, false]] },',
		'+				// new (no old reader)', "+	['route.eyesHold', 'coordinator/src/moved.mjs', 'z'],", "+test('something new', () => {",
	].join('\n');
	assert.deepEqual(leftOver(diff, ['dig.layFloor']), ["+	['route.eyesHold', 'coordinator/src/moved.mjs', 'z'],", "+test('something new', () => {"]);
});

test('a line that uses a new switch but is no list row is named', () => {
	const rows = ["+	entry({ name: 'dig.layFloor', side: 'server', default: false, parser: ON_WORD, status: 'experimental',",
		'+			new Switch("dig.layFloor", null, "mineagen.dig.layFloor", "server", false, JAVA_GET_BOOLEAN, null, "experimental"),',
		'+				"true".equalsIgnoreCase(p.get("mineagen.dig.layFloor")),',
		'+		String[] names = { "instincts", "travel.shallowShore", "travel.skipBuried", "fight.recover", "watch", "dig.layFloor" };'];
	const uses = ["-export const PREP_RULES = Object.freeze(['stock.foodFloor', 'stock.portalGate']);", "+export const PREP_RULES = Object.freeze(['stock.foodFloor', 'stock.portalGate', 'dig.layFloor']);",
		"+	assert.equal(getSwitch('dig.layFloor', {}).value, false);", '+		if (Switches.get("dig.layFloor")) return;'];
	assert.deepEqual(leftOver([...rows, ...uses].join('\n'), ['dig.layFloor']), uses);
});
