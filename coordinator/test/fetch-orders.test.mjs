import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import test from 'node:test';
import { MINECRAFT_DYNAMIC_TOOLS, minecraftCapabilities, normalizeMinecraftToolCall } from '../src/native-minecraft-tools.mjs';
import { validateAction } from '../src/schema.mjs';

const ENV = 'MINEAGEN_PLAYERS_FETCH_THINGS';
const withSwitch = (value, run) => {
	const before = process.env[ENV];
	if (value === undefined) delete process.env[ENV]; else process.env[ENV] = value;
	try { return run(); } finally { if (before === undefined) delete process.env[ENV]; else process.env[ENV] = before; }
};
const fetchThings = (target) => normalizeMinecraftToolCall('do_step', { verb: 'fetch', target, why: 'asked' });

test('with the switch off fetch does not exist for the AI', () => withSwitch(undefined, () => {
	const doStep = MINECRAFT_DYNAMIC_TOOLS.find(({ name }) => name === 'do_step').inputSchema.properties;
	assert.ok(!doStep.verb.enum.includes('fetch'));
	assert.doesNotMatch(doStep.target.description, /fetch \{/);
	assert.throws(() => fetchThings({ player: 'Steve', at: [0, 64, 0] }), { code: 'INVALID_MINECRAFT_TOOL_ARGUMENTS' });
	assert.ok(!JSON.stringify(minecraftCapabilities({})).includes('fetch_things'));
}));

test('with the switch on do_step offers it, says how, and starts it', () => {
	const src = fileURLToPath(new URL('../src/native-minecraft-tools.mjs', import.meta.url));
	const out = spawnSync(process.execPath, ['--input-type=module', '-e',
		`const { MINECRAFT_DYNAMIC_TOOLS: tools, normalizeMinecraftToolCall: call } = await import(${JSON.stringify(src)});
		console.log(JSON.stringify({ shown: tools.find(t => t.name === 'do_step').inputSchema.properties, order: call('do_step', { verb: 'fetch', target: { player: ' Steve ', at: [200.5, 40, -310] }, why: 'asked', after: 'act-1' }) }));`],
	{ env: { ...process.env, [ENV]: 'on' }, encoding: 'utf8' });
	const { shown, order } = JSON.parse(out.stdout);
	assert.ok(shown.verb.enum.includes('fetch'));
	assert.match(shown.target.description, /fetch \{player,at:\[x,y,z\]\}/);
	assert.deepEqual([order.kind, order.actionType, order.after, order.arguments], ['start_action', 'fetch_things', 'act-1', { targetSelector: 'Steve', x: 200, y: 40, z: -310, timeoutMs: 600_000 }]);
});

test('a fetch without a player or a place is refused with the reason', () => withSwitch('on', () => {
	const refused = (target, pattern) => assert.throws(() => fetchThings(target), (error) => error.code === 'INVALID_MINECRAFT_TOOL_ARGUMENTS' && pattern.test(error.message));
	refused({ at: [0, 64, 0] }, /needs player/);
	refused({ player: 'Steve' }, /needs at/);
	refused({ player: 'Steve', at: [0, 64] }, /\[x,y,z\]/);
	refused({ player: 'Steve', at: [0, 64, 0], item: 'bread' }, /not item/);
	validateAction({ type: 'fetch_things', targetSelector: 'Steve', x: 0, y: 64, z: 0, timeoutMs: 1000 });
	assert.throws(() => validateAction({ type: 'fetch_things', x: 0, y: 64, z: 0, timeoutMs: 1000 }), /targetSelector/);
}));
