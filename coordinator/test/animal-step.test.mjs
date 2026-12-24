import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import test from 'node:test';
import { fileURLToPath } from 'node:url';

import { MINECRAFT_DYNAMIC_TOOLS } from '../src/native-minecraft-tools.mjs';
import { validateAction } from '../src/schema.mjs';
import { STEP_ACTIONS } from '../src/wake-filter.mjs';

const TOOLS = fileURLToPath(new URL('../src/native-minecraft-tools.mjs', import.meta.url));

/** What a coordinator started with work.animals on or off makes of an animal call and shows the model. */
function started(value, fishing = 'off') {
	return JSON.parse(execFileSync(process.execPath, ['--input-type=module', '-e', `
		const tools = await import(${JSON.stringify(`file://${TOOLS}`)});
		const call = (args) => { try { const { actionType, kind, arguments: a, after } = tools.normalizeMinecraftToolCall('do_step', args); return { kind, actionType, arguments: a, after }; } catch (error) { return { code: error.code, message: error.message }; } };
		console.log(JSON.stringify({
			text: JSON.stringify(tools.MINECRAFT_DYNAMIC_TOOLS), actions: tools.minecraftCapabilities().actions.filter((row) => row.actionType === 'animal'),
			tame: call({ verb: 'animal', target: { job: 'tame', what: 'wolf' }, why: 'asked', after: 'act-1' }),
			ride: call({ verb: 'animal', target: { job: 'ride', x: 90, y: 70, z: -4, allowed: true, timeoutMs: 300000 }, why: 'asked' }),
			fish: call({ verb: 'animal', target: { job: 'fish', count: 5 }, why: 'asked' }),
			badJob: call({ verb: 'animal', target: { job: 'eat' }, why: 'x' }),
			raw: (() => { try { tools.normalizeMinecraftToolCall('act', { actionType: 'animal', arguments: { job: 'tame' } }); return 'accepted'; } catch { return 'refused'; } })(),
		}));`], { env: { ...process.env, MINEAGEN_WORK_ANIMALS: value, MINEAGEN_WORK_FISHING: fishing }, encoding: 'utf8' }));
}

test('with work.animals off nothing the model reads names the order and the verb is refused', () => {
	const off = started('off');
	assert.doesNotMatch(off.text, /animal \{job|"animal"/);
	assert.deepEqual(off.actions, []);
	assert.equal(off.tame.code, 'INVALID_MINECRAFT_TOOL_ARGUMENTS');
	assert.equal(off.raw, 'refused');
	if (process.env.MINEAGEN_WORK_ANIMALS === undefined) assert.equal(off.text, JSON.stringify(MINECRAFT_DYNAMIC_TOOLS), 'off is the default');
});

test('with work.animals on do_step animal is one background order with a ten minute limit', () => {
	const on = started('on');
	const step = JSON.parse(on.text).find((tool) => tool.name === 'do_step').inputSchema.properties;
	assert.ok(step.verb.enum.includes('animal'));
	assert.match(step.target.description, /animal \{job:tame\|lead\|ride\|stay\|follow/);
	assert.match(step.target.description, /is somebody's: ask first, then allowed:true/);
	assert.equal(on.actions[0].call, 'do_step {verb:"animal",target:{job:"tame",what:"wolf"}}');
	assert.deepEqual(on.tame, { kind: 'start_action', actionType: 'animal', arguments: { timeoutMs: 600_000, job: 'tame', what: 'wolf' }, after: 'act-1' });
	assert.equal(on.ride.arguments.timeoutMs, 300_000);
	assert.equal(on.ride.arguments.allowed, true);
	assert.match(on.badJob.message, /job/);
	assert.equal(on.raw, 'refused');
	for (const name of ['act', 'startAction', 'replaceAction']) {
		assert.ok(!JSON.parse(on.text).find((tool) => tool.name === name).inputSchema.properties.actionType.enum.includes('animal'), `${name}: one way in, as for escape`);
	}
});

test('work.fishing adds one job; off nothing names it and it is refused', () => {
	const off = started('on'), on = started('on', 'on');
	assert.doesNotMatch(off.text, /\|fish|fish catches/);
	assert.match(off.fish.message, /job/);
	assert.match(on.text, /ride\|stay\|follow\|fish,what/);
	assert.match(on.text, /fish catches count fish with a rod from the bag/);
	assert.deepEqual(on.fish.arguments, { timeoutMs: 600_000, job: 'fish', count: 5 });
	assert.equal(started('off', 'on').text, started('off').text, 'it needs work.animals');
});

test('animal arguments keep the bounds the body checks, and a running animal order is a step', () => {
	const animal = (rest) => validateAction({ type: 'animal', job: 'lead', timeoutMs: 600_000, ...rest });
	animal({}); animal({ what: 'cow', count: 4, x: 1, y: 64, z: -3, radius: 32, allowed: false });
	for (const bad of [{ job: 'eat' }, { count: 0 }, { count: 17 }, { radius: 3 }, { radius: 33 }, { x: 1 }, { what: 'w'.repeat(65) }, { allowed: 'yes' }, { itemId: 'minecraft:lead' }]) assert.throws(() => animal(bad), JSON.stringify(bad));
	assert.ok(STEP_ACTIONS.has('animal'));
});
