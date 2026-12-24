import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import test from 'node:test';
import { fileURLToPath } from 'node:url';

import { MINECRAFT_DYNAMIC_TOOLS, minecraftCapabilities, normalizeMinecraftToolCall } from '../src/native-minecraft-tools.mjs';
import { validateAction } from '../src/schema.mjs';
import { STEP_ACTIONS } from '../src/wake-filter.mjs';

const TOOLS = fileURLToPath(new URL('../src/native-minecraft-tools.mjs', import.meta.url));

/** What a coordinator started with work.farm on or off makes of a farm call and shows the model. */
function started(value, pick = 'off') {
	const env = { ...process.env, MINEAGEN_WORK_FARM: value, MINEAGEN_WORK_FARM_PICK: pick };
	return JSON.parse(execFileSync(process.execPath, ['--input-type=module', '-e', `
		const tools = await import(${JSON.stringify(`file://${TOOLS}`)});
		const call = (args) => { try { const { actionType, kind, arguments: a, after } = tools.normalizeMinecraftToolCall('do_step', args); return { kind, actionType, arguments: a, after }; } catch (error) { return { code: error.code, message: error.message }; } };
		console.log(JSON.stringify({
			text: JSON.stringify(tools.MINECRAFT_DYNAMIC_TOOLS), actions: tools.minecraftCapabilities().actions.filter((row) => row.actionType === 'farm'),
			crops: call({ verb: 'farm', target: { job: 'crops', what: 'wheat', count: 12 }, why: 'food', after: 'act-1' }),
			timed: call({ verb: 'farm', target: { job: 'milk', timeoutMs: 60000 }, why: 'cake' }),
			badJob: call({ verb: 'farm', target: { job: 'fish' }, why: 'x' }),
			wide: call({ verb: 'farm', target: { job: 'trees', radius: 40 }, why: 'x' }),
			pick: call({ verb: 'farm', target: { job: 'pick', what: 'sugar_cane', count: 20 }, why: 'paper' }),
			raw: (() => { try { tools.normalizeMinecraftToolCall('act', { actionType: 'farm', arguments: { job: 'crops' } }); return 'accepted'; } catch { return 'refused'; } })(),
		}));`], { env, encoding: 'utf8' }));
}

test('with work.farm off nothing the model reads names farm and the verb is refused', () => {
	const off = started('off');
	assert.doesNotMatch(off.text, /\bfarm\b/);
	assert.deepEqual(off.actions, []);
	assert.equal(off.crops.code, 'INVALID_MINECRAFT_TOOL_ARGUMENTS');
	assert.equal(off.raw, 'refused');
	if (process.env.MINEAGEN_WORK_FARM === undefined) {
		assert.equal(off.text, JSON.stringify(MINECRAFT_DYNAMIC_TOOLS), 'off is the default');
		assert.throws(() => normalizeMinecraftToolCall('do_step', { verb: 'farm', target: { job: 'crops' }, why: 'food' }));
		assert.ok(!minecraftCapabilities().actions.some((row) => row.actionType === 'farm'));
	}
});

test('with work.farm on do_step farm is one background order with a ten minute limit', () => {
	const on = started('on');
	const step = JSON.parse(on.text).find((tool) => tool.name === 'do_step').inputSchema.properties;
	assert.ok(step.verb.enum.includes('farm'));
	assert.match(step.target.description, /farm \{job:crops\|breed\|shear\|milk\|trees/);
	assert.match(step.target.description, /Only when asked, or on what you planted or bred yourself/);
	assert.equal(on.actions[0].call, 'do_step {verb:"farm",target:{job:"crops"}}');
	assert.deepEqual(on.crops, { kind: 'start_action', actionType: 'farm', arguments: { timeoutMs: 600_000, job: 'crops', what: 'wheat', count: 12 }, after: 'act-1' });
	assert.equal(on.timed.arguments.timeoutMs, 60_000);
	assert.match(on.badJob.message, /job/);
	assert.match(on.wide.message, /radius/);
	for (const name of ['act', 'startAction', 'replaceAction']) {
		assert.ok(!JSON.parse(on.text).find((tool) => tool.name === name).inputSchema.properties.actionType.enum.includes('farm'), `${name}: one way in, as for escape`);
	}
});

test('work.farmPick adds one job; off nothing names it and it is refused', () => {
	const off = started('on'), on = started('on', 'on');
	assert.doesNotMatch(off.text, /pick gathers|\|pick/);
	assert.match(off.pick.message, /job/);
	assert.match(on.text, /milk\|trees\|pick,what/);
	assert.match(on.text, /pick gathers count of what sugar_cane\|bamboo\|melon\|pumpkin\|sweet_berries/);
	assert.deepEqual(on.pick.arguments, { timeoutMs: 600_000, job: 'pick', what: 'sugar_cane', count: 20 });
	assert.doesNotMatch(started('off', 'on').text, /\bfarm\b/, 'it needs work.farm');
});

test('farm arguments keep the bounds the body checks, and a running farm order is a step', () => {
	const farm = (rest) => validateAction({ type: 'farm', job: 'crops', timeoutMs: 600_000, ...rest });
	farm({}); farm({ x: 1, y: 64, z: -3, radius: 16, count: 81, what: 'minecraft:wheat' });
	for (const bad of [{ job: 'fish' }, { count: 0 }, { count: 82 }, { radius: 3 }, { radius: 17 }, { x: 1 }, { what: 'w'.repeat(65) }, { itemId: 'minecraft:wheat' }]) assert.throws(() => farm(bad), JSON.stringify(bad));
	assert.ok(STEP_ACTIONS.has('farm'));
});
