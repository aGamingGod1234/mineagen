import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import test from 'node:test';
import { MINECRAFT_DYNAMIC_TOOLS, minecraftCapabilities, normalizeMinecraftToolCall } from '../src/native-minecraft-tools.mjs';
import { validateAction } from '../src/schema.mjs';

const ENV = 'MINEAGEN_PLAYERS_GUARD';
const withSwitch = (value, run) => {
	const before = process.env[ENV];
	if (value === undefined) delete process.env[ENV]; else process.env[ENV] = value;
	try { return run(); } finally { if (before === undefined) delete process.env[ENV]; else process.env[ENV] = before; }
};
const guard = (target, more = {}) => normalizeMinecraftToolCall('do_step', { verb: 'guard', target, why: 'asked', ...more });

test('with the switch off guard does not exist for the AI', () => withSwitch(undefined, () => {
	const doStep = MINECRAFT_DYNAMIC_TOOLS.find(({ name }) => name === 'do_step').inputSchema.properties;
	assert.ok(!doStep.verb.enum.includes('guard'));
	assert.doesNotMatch(doStep.target.description, /guard \{/);
	assert.throws(() => guard({ player: 'Steve' }), { code: 'INVALID_MINECRAFT_TOOL_ARGUMENTS' });
	assert.ok(!minecraftCapabilities({}).actions.some(({ actionType }) => actionType === 'guard'));
}));

test('with the switch on do_step offers it, says how, and starts it for a player or a place', () => {
	const src = fileURLToPath(new URL('../src/native-minecraft-tools.mjs', import.meta.url));
	const out = spawnSync(process.execPath, ['--input-type=module', '-e',
		`const { MINECRAFT_DYNAMIC_TOOLS: tools, normalizeMinecraftToolCall: call } = await import(${JSON.stringify(src)});
		const step = (target) => call('do_step', { verb: 'guard', target, why: 'asked', after: 'act-1' });
		console.log(JSON.stringify({ shown: tools.find(t => t.name === 'do_step').inputSchema.properties, mate: step({ player: ' Steve ' }), place: step({ at: [4.5, 64, -1], timeoutMs: 60000 }) }));`],
	{ env: { ...process.env, [ENV]: 'on' }, encoding: 'utf8' });
	const { shown, mate, place } = JSON.parse(out.stdout);
	assert.ok(shown.verb.enum.includes('guard'));
	assert.match(shown.target.description, /guard \{player\}.*guard \{at:\[x,y,z\]\}/);
	assert.deepEqual([mate.kind, mate.actionType, mate.after, mate.arguments], ['start_action', 'guard', 'act-1', { targetSelector: 'Steve', timeoutMs: 600_000 }]);
	assert.deepEqual(place.arguments, { x: 4, y: 64, z: -1, timeoutMs: 60_000 });
});

test('a guard that names nobody, both or something else is refused with the reason', () => withSwitch('on', () => {
	const refused = (target, pattern) => assert.throws(() => guard(target), (error) => error.code === 'INVALID_MINECRAFT_TOOL_ARGUMENTS' && pattern.test(error.message));
	refused({}, /one of two/);
	refused({ player: 'Steve', at: [0, 64, 0] }, /one of two/);
	refused({ at: [0, 64] }, /\[x,y,z\]/);
	refused({ player: ' ' }, /name or uuid/);
	refused({ player: 'Steve', distance: 3 }, /not distance/);
	validateAction({ type: 'guard', targetSelector: 'Steve', timeoutMs: 1000 });
	validateAction({ type: 'guard', x: 0, y: 64, z: 0, timeoutMs: 1000 });
	assert.throws(() => validateAction({ type: 'guard', timeoutMs: 1000 }), /either/);
	assert.throws(() => validateAction({ type: 'guard', targetSelector: 'Steve', x: 0, y: 64, z: 0, timeoutMs: 1000 }), /either/);
}));
