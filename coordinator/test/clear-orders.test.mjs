import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import test from 'node:test';
import { MINECRAFT_DYNAMIC_TOOLS, minecraftCapabilities, normalizeMinecraftToolCall } from '../src/native-minecraft-tools.mjs';
import { validateAction } from '../src/schema.mjs';

const ENV = 'MINEAGEN_WORK_CLEAR';
const withSwitch = (value, run) => {
	const before = process.env[ENV];
	if (value === undefined) delete process.env[ENV]; else process.env[ENV] = value;
	try { return run(); } finally { if (before === undefined) delete process.env[ENV]; else process.env[ENV] = before; }
};
const clear = (target, more = {}) => normalizeMinecraftToolCall('do_step', { verb: 'clear', target, why: 'asked', ...more });

test('with the switch off clear does not exist for the AI', () => withSwitch(undefined, () => {
	const doStep = MINECRAFT_DYNAMIC_TOOLS.find(({ name }) => name === 'do_step').inputSchema.properties;
	assert.ok(!doStep.verb.enum.includes('clear'));
	assert.doesNotMatch(doStep.target.description, /clear \{from/);
	assert.throws(() => clear({ from: [0, 60, 0], to: [2, 62, 2] }), { code: 'INVALID_MINECRAFT_TOOL_ARGUMENTS' });
	assert.ok(!JSON.stringify(minecraftCapabilities({})).includes('clear_box'));
}));

test('with the switch on do_step offers it, says how, and starts it', () => {
	const src = fileURLToPath(new URL('../src/native-minecraft-tools.mjs', import.meta.url));
	const out = spawnSync(process.execPath, ['--input-type=module', '-e',
		`const { MINECRAFT_DYNAMIC_TOOLS: tools, normalizeMinecraftToolCall: call } = await import(${JSON.stringify(src)});
		console.log(JSON.stringify({ shown: tools.find(t => t.name === 'do_step').inputSchema.properties, step: call('do_step', { verb: 'clear', target: { from: [4, 60, -1], to: { x: 0, y: 63.7, z: 2 }, only: ['Oak Planks', 'minecraft:glass'] }, why: 'asked', after: 'act-1' }) }));`],
	{ env: { ...process.env, [ENV]: 'on' }, encoding: 'utf8' });
	const { shown, step } = JSON.parse(out.stdout);
	assert.ok(shown.verb.enum.includes('clear'));
	assert.match(shown.target.description, /clear \{from:\[x,y,z\],to:\[x,y,z\]/);
	assert.deepEqual([step.kind, step.actionType, step.after, step.arguments], ['start_action', 'clear_box', 'act-1',
		{ x: 4, y: 60, z: -1, toX: 0, toY: 63, toZ: 2, only: ['minecraft:oak_planks', 'minecraft:glass'], timeoutMs: 600_000 }]);
});

test('a clear that names no box, or one too big, is refused with the reason', () => withSwitch('on', () => {
	const refused = (target, pattern) => assert.throws(() => clear(target), (error) => error.code === 'INVALID_MINECRAFT_TOOL_ARGUMENTS' && pattern.test(error.message));
	refused({}, /needs from and to/);
	refused({ from: [0, 60], to: [1, 61, 1] }, /needs from and to/);
	refused({ from: [0, 60, 0], to: [32, 60, 0] }, /33x1x1: at most 32 a side/);
	refused({ from: [0, 60, 0], to: [31, 64, 31] }, /4096 blocks in one order/);
	refused({ from: [0, 60, 0], to: [1, 61, 1], size: 3 }, /not size/);
	refused({ from: [0, 60, 0], to: [1, 61, 1], only: 'dirt' }, /only is a list/);
	const action = { type: 'clear_box', x: 0, y: 60, z: 0, toX: 15, toY: 63, toZ: 15, timeoutMs: 1000 };
	validateAction(action);
	assert.throws(() => validateAction({ ...action, toY: 90 }), /at most/);
	assert.throws(() => validateAction({ ...action, toZ: undefined }));
}));
