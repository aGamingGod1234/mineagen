import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import test from 'node:test';
import { MINECRAFT_DYNAMIC_TOOLS, minecraftCapabilities, normalizeMinecraftToolCall } from '../src/native-minecraft-tools.mjs';
import { validateAction } from '../src/schema.mjs';

const ENV = 'MINEAGEN_WORK_LIGHT';
const withSwitch = (value, run) => {
	const before = process.env[ENV];
	if (value === undefined) delete process.env[ENV]; else process.env[ENV] = value;
	try { return run(); } finally { if (before === undefined) delete process.env[ENV]; else process.env[ENV] = before; }
};
const light = (target) => normalizeMinecraftToolCall('do_step', { verb: 'light', target, why: 'asked' });

test('with the switch off light does not exist for the AI', () => withSwitch(undefined, () => {
	const doStep = MINECRAFT_DYNAMIC_TOOLS.find(({ name }) => name === 'do_step').inputSchema.properties;
	assert.ok(!doStep.verb.enum.includes('light'));
	assert.doesNotMatch(doStep.target.description, /light \{/);
	assert.throws(() => light({ at: [0, 64, 0] }), { code: 'INVALID_MINECRAFT_TOOL_ARGUMENTS' });
	assert.ok(!JSON.stringify(minecraftCapabilities({})).includes('light_area'));
}));

test('with the switch on do_step offers it, says how, and starts it for an area or a way', () => {
	const src = fileURLToPath(new URL('../src/native-minecraft-tools.mjs', import.meta.url));
	const out = spawnSync(process.execPath, ['--input-type=module', '-e',
		`const { MINECRAFT_DYNAMIC_TOOLS: tools, normalizeMinecraftToolCall: call } = await import(${JSON.stringify(src)});
		const step = (target) => call('do_step', { verb: 'light', target, why: 'asked', after: 'act-1' });
		console.log(JSON.stringify({ shown: tools.find(t => t.name === 'do_step').inputSchema.properties, area: step({ at: [4.5, 64, -1] }), way: step({ way: { x: 90, y: 70, z: 3 }, timeoutMs: 60000 }) }));`],
	{ env: { ...process.env, [ENV]: 'on' }, encoding: 'utf8' });
	const { shown, area, way } = JSON.parse(out.stdout);
	assert.ok(shown.verb.enum.includes('light'));
	assert.match(shown.target.description, /light \{at:\[x,y,z\],radius\?\}.*light \{way:\[x,y,z\]\}/);
	assert.deepEqual([area.kind, area.actionType, area.after, area.arguments], ['start_action', 'light_area', 'act-1', { x: 4, y: 64, z: -1, radius: 12, timeoutMs: 600_000 }]);
	assert.deepEqual(way.arguments, { x: 90, y: 70, z: 3, timeoutMs: 60_000 });
});

test('a light that names no place, both or too wide a one is refused with the reason', () => withSwitch('on', () => {
	const refused = (target, pattern) => assert.throws(() => light(target), (error) => error.code === 'INVALID_MINECRAFT_TOOL_ARGUMENTS' && pattern.test(error.message));
	refused({}, /one of two/);
	refused({ at: [0, 64, 0], way: [9, 64, 0] }, /one of two/);
	refused({ way: [9, 64, 0], radius: 5 }, /radius goes with at/);
	refused({ at: [0, 64] }, /\[x,y,z\]/);
	refused({ at: [0, 64, 0], radius: 25 }, /radius/);
	refused({ at: [0, 64, 0], torches: 3 }, /not torches/);
	validateAction({ type: 'light_area', x: 0, y: 64, z: 0, timeoutMs: 1000 });
	assert.throws(() => validateAction({ type: 'light_area', x: 0, y: 64, z: 0, radius: 0, timeoutMs: 1000 }), /radius/);
}));
