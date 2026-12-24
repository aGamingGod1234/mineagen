import test from 'node:test';
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { BUILD_PLAN_TOPIC, BuildPlanError, compileBuildPlan } from '../src/build-plan.mjs';

const at = (plan, x, y, z) => {
	const symbol = plan.layers[y - plan.from.y]?.[z - plan.from.z]?.[x - plan.from.x] ?? ' ';
	return symbol === ' ' ? 'leave' : symbol === '.' ? 'air' : plan.palette['ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789'.indexOf(symbol)].replace('minecraft:', '');
};
const example = () => JSON.parse(/```json executor-call\n([\s\S]*?)\n```/.exec(BUILD_PLAN_TOPIC)[1]).arguments.target;

test('the topic\'s own house compiles to a floor, walls, a door you walk in by, and a closed roof', () => {
	const plan = compileBuildPlan(example());
	assert.equal(at(plan, 3, 0, 3), 'cobblestone');
	assert.equal(at(plan, 0, 2, 0), 'oak_log[axis=y]');
	assert.equal(at(plan, 3, 1, 5), 'oak_door[facing=north]');
	assert.equal(at(plan, 3, 2, 5), 'air');
	assert.equal(at(plan, 2, 1, 2), 'air');
	assert.equal(at(plan, 1, 2, 1), 'torch');
	assert.equal(at(plan, 5, 2, 5), 'glass');
	assert.equal(plan.ground, 0);
	assert.deepEqual([plan.from.x, plan.from.z], [-1, -1]);
	// Every column over the inside has a roof block, and the gable ends are shut.
	for (let x = 1; x <= 5; x++) for (let z = 1; z <= 4; z++) {
		assert.ok([4, 5, 6].some((y) => at(plan, x, y, z).startsWith('oak_stairs')), `${x},${z}`);
	}
	assert.equal(at(plan, 0, 4, 2), 'oak_planks');
	assert.equal(at(plan, 3, 3, 6), 'oak_stairs[facing=north]');
	assert.equal(at(plan, 3, 3, -1), 'oak_stairs[facing=south]');
	const placed = Object.values(plan.blocks).reduce((sum, count) => sum + count, 0);
	assert.equal(placed, plan.layers.flat().join('').replace(/[. ]/g, '').length);
});

test('layers and key read as drawn, south rows last, a space leaves the cell', () => {
	const plan = compileBuildPlan({ layers: [['###', '# #', '###'], '#.#\n\n###'], key: { '#': 'minecraft:stone_bricks' } });
	assert.deepEqual(plan.layers, [['AAA', 'A A', 'AAA'], ['A.A', '', 'AAA']]);
	assert.deepEqual(plan.blocks, { 'minecraft:stone_bricks': 13 });
});

test('a drawing may stand among the shapes, with its own key or the order\'s', () => {
	const alone = compileBuildPlan({ layers: [['###', '#.#']], key: { '#': 'cobblestone' } });
	const drawn = { layers: [['###', '#.#']], key: { '#': 'cobblestone' } };
	assert.deepEqual(compileBuildPlan({ parts: [drawn] }), alone);
	assert.deepEqual(compileBuildPlan({ parts: [{ layers: drawn.layers }], key: drawn.key }), alone);
	assert.equal(at(compileBuildPlan({ parts: [drawn, { cells: [1, 0, 1], block: 'glass' }] }), 1, 0, 1), 'glass');
	assert.throws(() => compileBuildPlan({ parts: [{ layers: drawn.layers }] }), /parts\[0\]\.layers need key/);
	assert.throws(() => compileBuildPlan({ parts: [{ ...drawn, block: 'dirt' }] }), /only a key/);
	assert.throws(() => compileBuildPlan({ parts: [{ box: [0, 0, 0, 1, 0, 1], block: 'dirt' }], key: drawn.key }), /key goes with layers/);
});

test('a roof of odd width has one ridge row, and shapes below y 0 move the ground row', () => {
	const roof = compileBuildPlan({ parts: [{ roof: [0, 0, 0, 2, 8], block: 'spruce_stairs', top: 'spruce_slab', fill: 'spruce_planks' }] });
	assert.equal(at(roof, 0, 0, 4), 'spruce_stairs[facing=east]');
	assert.equal(at(roof, 2, 0, 4), 'spruce_stairs[facing=west]');
	assert.equal(at(roof, 1, 1, 4), 'spruce_slab');
	const cellar = compileBuildPlan({ parts: [{ shell: [0, -4, 0, 5, 0, 5], block: 'cobblestone' }] });
	assert.equal(cellar.ground, 4);
	assert.equal(at(cellar, 2, -2, 2), 'leave');
});

test('a wall that starts on the ground, at y 1, keeps an empty ground row under it', () => {
	const wall = compileBuildPlan({ parts: [{ box: [0, 1, 0, 3, 2, 0], block: 'cobblestone' }] });
	assert.equal(wall.ground, 0);
	assert.deepEqual(wall.layers, [[''], ['AAAA'], ['AAAA']]);
});

test('a bed clears the cell its head comes into and a door the one its top half does', () => {
	const plan = compileBuildPlan({ parts: [{ box: [0, 0, 0, 3, 3, 3], block: 'dirt' }, { cells: [1, 1, 2], block: 'red_bed[facing=north]' }] });
	assert.equal(at(plan, 1, 1, 1), 'air');
	assert.equal(at(plan, 1, 1, 2), 'red_bed[facing=north]');
});

test('what cannot be built is refused with the reason', () => {
	for (const [plan, reason] of [
		[{}, /needs parts/],
		[{ parts: [{ box: [0, 0, 0, 1, 1, 1] }] }, /block must be a name/],
		[{ parts: [{ box: [0, 0, 0, 1, 1], block: 'dirt' }] }, /\[x1,y1,z1,x2,y2,z2\]/],
		[{ parts: [{ box: [0, 0, 0, 30, 30, 30], block: 'dirt' }] }, /too big|at most/],
		[{ parts: [{ box: [-30, 0, 0, 30, 0, 0], block: 'dirt' }] }, /long along x/],
		[{ parts: [{ clear: [0, 0, 0, 1, 1, 1] }] }, /no block to place/],
		[{ parts: [{ cells: [0, 0, 0], block: 'red_bed' }] }, /needs a facing/],
		[{ parts: [{ dome: [0, 0, 0], block: 'dirt' }] }, /exactly one of/],
		[{ parts: [{ box: [0, 0, 0, 1, 1, 1], block: 'dirt', hollow: true }] }, /hollow is not known/],
		[{ parts: [{ roof: [0, 0, 0, 4, 4], block: 'oak_planks' }] }, /kind of stairs/],
		[{ parts: [{ roof: [0, 0, 0, 4, 4], block: 'oak_stairs' }] }, /needs fill/],
		[{ layers: [['#']], key: {} }, /key does not name/],
		[{ parts: [{ box: [0, -4, 0, 1, -3, 1], block: 'dirt' }] }, /y 0 is the ground row/],
	]) assert.throws(() => compileBuildPlan(plan), (error) => error instanceof BuildPlanError && reason.test(error.message), JSON.stringify(plan));
});

const run = (on, code) => JSON.parse(execFileSync(process.execPath, ['--input-type=module', '-e', code], {
	cwd: new URL('../src/', import.meta.url), encoding: 'utf8', env: { ...process.env, MINEAGEN_BUILD_PLAN: on ? 'on' : 'off' } }));

test('switched off, nothing the AI reads or may send names the plan; on, do_step build takes it', () => {
	const code = (target) => `import { MINECRAFT_DYNAMIC_TOOLS, normalizeMinecraftToolCall } from './native-minecraft-tools.mjs';
import { CONTROL_REFERENCE_TOPICS } from './minecraft-control-reference.mjs';
let call; try { call = normalizeMinecraftToolCall('do_step', { verb: 'build', target: ${JSON.stringify(target)}, why: 'a house' }); } catch (error) { call = { refused: error.message }; }
console.log(JSON.stringify({ named: JSON.stringify(MINECRAFT_DYNAMIC_TOOLS).includes('structure:plan'), topic: CONTROL_REFERENCE_TOPICS.includes('action:build plan'), call }));`;
	const off = run(false, code(example()));
	assert.equal(off.named, false);
	assert.equal(off.topic, false);
	assert.match(off.call.refused, /structure|parts/);
	const on = run(true, code({ ...example(), at: { x: 100.5, y: 63, z: -20 } }));
	assert.equal(on.named, true);
	assert.equal(on.topic, true);
	const text = JSON.stringify(on.call);
	assert.match(text, /"structure":"plan"/);
	assert.match(text, /"x":100,"y":63,"z":-20/);
	assert.match(text, /"offset":\[-1,-1\]/);
	assert.match(run(true, code({ ...example(), size: 4 })).call.refused, /size/);
});

test('a plain log stands upright on what is drawn below it, and lies as named', () => {
	const plan = compileBuildPlan({ parts: [{ cells: [[0, 1, 0], [0, 2, 0], [3, 5, 0]], block: 'oak_log' }, { cells: [[1, 2, 0]], block: 'oak_log[axis=x]' }, { cells: [[4, 1, 0]], block: 'mushroom_stem' }] });
	assert.deepEqual([[0, 1, 0], [0, 2, 0], [3, 5, 0], [1, 2, 0], [4, 1, 0]].map((cell) => at(plan, ...cell)), ['oak_log[axis=y]', 'oak_log[axis=y]', 'oak_log', 'oak_log[axis=x]', 'mushroom_stem']);
});

test('a door or bed drawn with both halves opens nothing beyond it', () => {
	const door = compileBuildPlan({ parts: [{ box: [0, 1, 0, 0, 4, 0], block: 'stone' }, { cells: [[0, 1, 0], [0, 2, 0]], block: 'oak_door[facing=north]' }] });
	assert.deepEqual([1, 2, 3, 4].map((y) => at(door, 0, y, 0)), ['oak_door[facing=north]', 'air', 'stone', 'stone']);
	const bed = compileBuildPlan({ parts: [{ box: [0, 1, -3, 0, 1, 0], block: 'stone' }, { cells: [[0, 1, -2], [0, 1, -1]], block: 'red_bed[facing=north]' }] });
	assert.deepEqual([0, -1, -2, -3].map((z) => at(bed, 0, 1, z)), ['stone', 'red_bed[facing=north]', 'air', 'stone']);
});
