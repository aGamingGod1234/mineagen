import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import test from 'node:test';
import { fileURLToPath } from 'node:url';

// The planner runs on the coordinator's one thread: a plan that never ends holds up every bot on the server. Each bag is
// planned in a process of its own, so such a plan fails the test instead of holding it up.
const LIMIT_MS = 60_000;
const SCRIPT = `
const [plan, howto, bag] = process.argv.slice(1);
const { planObtain } = await import(plan);
const { howtoIndex } = await import(howto);
const { recipes, blockDrops, mobDrops } = howtoIndex();
const { held, seen, dimension } = JSON.parse(bag);
const ids = [...new Set([...Object.keys(recipes), ...Object.keys(blockDrops), ...Object.keys(mobDrops)])].sort();
for (const id of ids) {
	process.stderr.write(id + '\\n');
	planObtain({ ids: [id], count: 1 }, { held: new Map(Object.entries(held)), seen: new Set(seen), dimension });
}
process.stdout.write(String(ids.length));
`;
const file = (name) => new URL(`../src/${name}`, import.meta.url).href;

for (const [name, bag] of [
	['an empty bag', { held: {}, seen: [], dimension: 'minecraft:overworld' }],
	['iron tools', { held: { iron_pickaxe: 1, cobblestone: 64, stick: 8, oak_planks: 8, iron_ingot: 5 }, seen: ['oak_log', 'cow', 'iron_ore'], dimension: 'minecraft:overworld' }],
	['a bag in the Nether', { held: { iron_pickaxe: 1, gold_ingot: 4, netherrack: 64 }, seen: ['magma_cube'], dimension: 'minecraft:the_nether' }]
]) {
	test(`an order for any item is planned or refused, never searched for ever: ${name}`, () => {
		const ran = spawnSync(process.execPath, ['--input-type=module', '-e', SCRIPT, file('obtain-plan.mjs'), file('howto.mjs'), JSON.stringify(bag)],
			{ encoding: 'utf8', timeout: LIMIT_MS, cwd: fileURLToPath(new URL('..', import.meta.url)) });
		const last = ran.stderr.trim().split('\n').at(-1);
		assert.equal(ran.error, undefined, `stood on ${last}`);
		assert.equal(ran.status, 0, ran.stderr.slice(-2_000));
		assert.ok(Number(ran.stdout) > 1_000, `items planned: ${ran.stdout}`);
	});
}
