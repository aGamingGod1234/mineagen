import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import test from 'node:test';
import { fileURLToPath } from 'node:url';
import { planObtain } from '../src/obtain-plan.mjs';

// A synchronous search blocks every bot on the server. Run the real recipe rings in a child so
// a regression fails the test instead of wedging the test runner.
const SCRIPT = `
const [plan, howto, bag] = process.argv.slice(1);
const { planObtain } = await import(plan);
const { howtoIndex } = await import(howto);
const { recipes, blockDrops, mobDrops } = howtoIndex();
const { held, seen, dimension, goal } = JSON.parse(bag);
const options = { held: new Map(Object.entries(held)), seen: new Set(seen), dimension };
if (goal) {
	process.stdout.write(JSON.stringify(planObtain(goal, options)));
} else {
	const ids = [...new Set([...Object.keys(recipes), ...Object.keys(blockDrops), ...Object.keys(mobDrops)])].sort();
	for (const id of ids) {
		process.stderr.write(id + '\\n');
		planObtain({ ids: [id], count: 1 }, options);
	}
	process.stdout.write(String(ids.length));
}
`;
const file = (name) => new URL(`../src/${name}`, import.meta.url).href;

function run(bag, timeout) {
	const ran = spawnSync(process.execPath, ['--input-type=module', '-e', SCRIPT, file('obtain-plan.mjs'), file('howto.mjs'), JSON.stringify(bag)],
		{ encoding: 'utf8', timeout, cwd: fileURLToPath(new URL('..', import.meta.url)) });
	const last = ran.stderr.trim().split('\n').at(-1);
	assert.equal(ran.error, undefined, `stood on ${last || bag.goal?.ids}`);
	assert.equal(ran.status, 0, ran.stderr.slice(-2_000));
	return JSON.parse(ran.stdout);
}

for (const [name, bag] of [
	['an empty bag', { held: {}, seen: [], dimension: 'minecraft:overworld' }],
	['iron tools', { held: { iron_pickaxe: 1, cobblestone: 64, stick: 8, oak_planks: 8, iron_ingot: 5 }, seen: ['oak_log', 'cow', 'iron_ore'], dimension: 'minecraft:overworld' }],
	['a bag in the Nether', { held: { iron_pickaxe: 1, gold_ingot: 4, netherrack: 64 }, seen: ['magma_cube'], dimension: 'minecraft:the_nether' }]
]) {
	test(`an order for any item is planned or refused, never searched for ever: ${name}`, () => {
		const count = run(bag, 60_000);
		assert.ok(count > 1_000, `items planned: ${count}`);
	});
}

const one = (id) => ({ ids: [id], count: 1 });
const nether = (held, id, ...also) => run({ held, dimension: 'minecraft:the_nether', goal: { ...one(id), also: also.map(one) } }, 3_000);

test('four string still make white wool among all the ways to mix dyes', () => {
	const dyes = { poppy: 1, dandelion: 1, bone_meal: 1, lapis_lazuli: 1, ink_sac: 1, cocoa_beans: 1, cactus: 1 };
	const plan = nether({ ...dyes, string: 4 }, 'white_wool');
	assert.deepEqual(plan.unreachable, []);
	assert.deepEqual(plan.needs, []);
	assert.deepEqual(plan.ops.map(op => [op.recipeId, op.inputs]), [['white_wool_from_string', [{ spec: 'string', count: 4 }]]]);
	assert.ok(nether(dyes, 'white_wool').unreachable.length);
	assert.ok(nether({}, 'white_bed').unreachable.length);
});

for (const order of [['white_wool', 'red_wool'], ['red_wool', 'white_wool']]) {
	test(`make both colours from eight string and one dye, starting with ${order[0]}`, () => {
		const plan = nether({ string: 8, red_dye: 1 }, ...order);
		assert.deepEqual(plan.unreachable, []);
		assert.deepEqual(plan.needs, []);
		assert.deepEqual(plan.ops.map(op => [op.recipeId, op.times]), [['white_wool_from_string', 2], ['dye_red_wool', 1]]);
		assert.deepEqual(plan.ops[0].inputs, [{ spec: 'string', count: 8 }]);
		assert.ok(nether({ string: 7, red_dye: 1 }, ...order).unreachable.length);
	});
}

const craft = (spec, count = 1) => ['inventory', 1, [[spec, count]]];
const indexWith = (recipes) => ({ recipes, blockDrops: {}, mobDrops: {}, tags: {} });

test('a held ingredient excluded to prevent a cycle is still available on a sibling path', () => {
	const index = indexWith({ target: [craft('a', 2), craft('b')], a: [craft('x')], b: [craft('x')], x: [craft('a|missing')] });
	const plan = planObtain(one('target'), { index, held: new Map([['a', 1]]) });
	assert.deepEqual(plan.unreachable, []);
	assert.deepEqual(plan.ops.map(op => op.recipeId), ['x', 'b', 'target']);
});

test('a long detour stops before exhausting the stack and leaves a shorter route open', () => {
	const recipes = { target: [craft('step0'), craft('step48')] };
	for (let i = 0; i < 50; i++) recipes['step' + i] = [craft('step' + (i + 1))];
	const plan = planObtain(one('target'), { index: indexWith(recipes), held: new Map([['step50', 1]]) });
	assert.deepEqual(plan.unreachable, []);
	assert.deepEqual(plan.ops.map(op => op.recipeId), ['step49', 'step48', 'target']);
});

test('a wide dead end has a hard limit and still allows a direct craft', () => {
	const missing = Array.from({ length: 6_000 }, (_, i) => 'missing' + i);
	let lookups = 0;
	const recipes = new Proxy({ target: [craft(missing.join('|')), craft('seed')] }, {
		get(rows, id) { lookups++; return rows[id]; }
	});
	const plan = planObtain(one('target'), { index: indexWith(recipes), held: new Map([['seed', 1]]) });
	assert.ok(lookups <= 5_000, `${lookups} recipe lookups`);
	assert.deepEqual(plan.unreachable, []);
	assert.deepEqual(plan.ops[0].inputs, [{ spec: 'seed', count: 1 }]);
});

test('repeated ingredients cannot expand a small recipe graph into an unbounded plan', () => {
	const recipes = {};
	for (let i = 0; i < 9; i++) {
		const input = ['step' + (i + 1), 1];
		recipes['step' + i] = [['inventory', 1, [input, input, input]]];
	}
	const plan = planObtain(one('step0'), { index: indexWith(recipes), held: new Map([['step9', 3 ** 9]]) });
	assert.ok(plan.unreachable.length);
	assert.ok(plan.ops.reduce((sum, op) => sum + op.times, 0) <= 5_000);
});
