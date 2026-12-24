import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import test from 'node:test';
import { MINECRAFT_DYNAMIC_TOOLS, minecraftCapabilities, normalizeMinecraftToolCall } from '../src/native-minecraft-tools.mjs';

const ENV = 'MINEAGEN_PLAYERS_FOLLOW_GIVE';
const withSwitch = (value, run) => {
	const before = process.env[ENV];
	if (value === undefined) delete process.env[ENV]; else process.env[ENV] = value;
	try { return run(); } finally { if (before === undefined) delete process.env[ENV]; else process.env[ENV] = before; }
};
const step = (verb, target, more = {}) => normalizeMinecraftToolCall('do_step', { verb, target, why: 'asked', ...more });

test('with the switch off neither verb exists for the AI', () => withSwitch(undefined, () => {
	const doStep = MINECRAFT_DYNAMIC_TOOLS.find(({ name }) => name === 'do_step').inputSchema.properties;
	assert.ok(!doStep.verb.enum.includes('follow') && !doStep.verb.enum.includes('give'));
	assert.doesNotMatch(doStep.target.description, /follow \{player/);
	assert.throws(() => step('follow', { player: 'Steve' }), { code: 'INVALID_MINECRAFT_TOOL_ARGUMENTS' });
	assert.ok(!JSON.stringify(minecraftCapabilities({})).includes('give_item'));
}));

test('with the switch on do_step offers both and says how', () => {
	const src = fileURLToPath(new URL('../src/native-minecraft-tools.mjs', import.meta.url));
	const out = spawnSync(process.execPath, ['--input-type=module', '-e',
		`const { MINECRAFT_DYNAMIC_TOOLS } = await import(${JSON.stringify(src)}); console.log(JSON.stringify(MINECRAFT_DYNAMIC_TOOLS.find(t => t.name === 'do_step').inputSchema.properties));`],
	{ env: { ...process.env, [ENV]: 'on' }, encoding: 'utf8' });
	const shown = JSON.parse(out.stdout);
	assert.ok(shown.verb.enum.includes('follow') && shown.verb.enum.includes('give'));
	assert.match(shown.target.description, /follow \{player.*give \{player,item,count\?\}/);
});
