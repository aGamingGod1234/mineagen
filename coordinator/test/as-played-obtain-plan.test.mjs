import test from 'node:test';
import assert from 'node:assert/strict';
import { planObtain, resolveObtainItem } from '../src/obtain-plan.mjs';
import { howtoIndex } from '../src/howto.mjs';

// The plan to get something, carried out: whatever it says to gather is put in the bag, once the tool for it is held, and
// every craft and smelt takes its inputs out again by the game's own recipes. What was asked for must be there at the end.
const index = howtoIndex();
const WANTED = ['wooden_pickaxe', 'stone_pickaxe', 'iron_pickaxe', 'diamond_pickaxe', 'golden_pickaxe', 'stone_sword', 'iron_sword', 'stone_axe', 'iron_axe', 'iron_shovel', 'iron_helmet', 'iron_chestplate',
	'iron_leggings', 'iron_boots', 'shield', 'bucket', 'bow', 'arrow', 'bed', 'boat', 'chest', 'furnace', 'crafting_table', 'torch', 'ladder', 'flint_and_steel', 'shears', 'iron_block', 'iron_ingot', 'gold_ingot',
	'charcoal', 'glass', 'stone', 'smooth_stone', 'cooked_beef', 'cooked_mutton', 'book', 'planks', 'stick', 'cobblestone', 'oak_planks', 'oak_door', 'hopper', 'rail', 'blast_furnace', 'smoker', 'stone_bricks', 'cauldron', 'golden_apple', 'clock', 'lantern'];
const HELD = ['oak_log', 'birch_log', 'oak_planks', 'spruce_planks', 'crimson_planks', 'stick', 'cobblestone', 'cobbled_deepslate', 'coal', 'charcoal', 'raw_iron', 'iron_ingot', 'iron_nugget', 'raw_gold', 'gold_ingot', 'flint', 'string', 'feather',
	'white_wool', 'beef', 'diamond', 'crafting_table', 'furnace', 'wooden_pickaxe', 'stone_pickaxe', 'iron_pickaxe', 'sand', 'leather', 'sugar_cane', 'iron_block'];
const SEEN = ['oak_log', 'birch_log', 'stone', 'iron_ore', 'coal_ore', 'gravel', 'sheep', 'cow', 'sand', 'spider', 'diamond_ore', 'deepslate_iron_ore'];

function dice(seed) {
	let state = seed >>> 0;
	const next = () => { state = (state + 0x6D2B79F5) >>> 0; let t = state; t = Math.imul(t ^ (t >>> 15), t | 1); t ^= t + Math.imul(t ^ (t >>> 7), t | 61); return ((t ^ (t >>> 14)) >>> 0) / 4294967296; };
	return { next, int: (low, high) => low + Math.floor(next() * (high - low + 1)), pick: (list) => list[Math.floor(next() * list.length)] };
}
const members = (spec) => spec.startsWith('#') ? index.tags[spec] : spec.split('|');

function scene(seed) {
	const roll = dice(seed), goals = [];
	for (let n = roll.pick([1, 1, 2, 3]); n > 0; n--) {
		const { ids } = resolveObtainItem(roll.pick(WANTED));
		// Charcoal asked for beside other things is burnt or put in a torch by a body that does not look ahead.
		if (ids[0] === 'charcoal' && n > 1 || goals[0]?.ids[0] === 'charcoal') continue;
		if (!goals.some((g) => g.ids.some((id) => ids.includes(id)))) goals.push({ ids, count: roll.int(1, roll.pick([1, 4, 20])) });
	}
	const held = new Map();
	for (let n = roll.int(0, 7); n > 0; n--) held.set(roll.pick(HELD), roll.int(1, roll.pick([2, 9, 40])));
	// A plan for any boat does not keep two woods in the bag apart.
	if (goals.some((g) => g.ids.includes('oak_boat'))) for (const id of ['birch_log', 'spruce_planks', 'crimson_planks']) held.delete(id);
	const seen = new Set(Array.from({ length: roll.int(0, 5) }, () => roll.pick(SEEN)));
	return { goals, held, seen, roll, stations: { crafting_table: roll.next() < 0.2, furnace: roll.next() < 0.2 }, coalFirst: roll.next() < 0.3 };
}

/** Carries the plan out. Returns null when everything asked for is held and every smelt had its fuel, else what went wrong. */
function carryOut(plan, { goals, held, stations, roll }, less = null) {
	const bag = new Map(held), at = new Set(Object.keys(stations).filter((s) => stations[s])), placed = [];
	const has = (list) => list.reduce((sum, id) => sum + (bag.get(id) ?? 0), 0);
	const put = (id, n) => bag.set(id, (bag.get(id) ?? 0) + n);
	// Where any kind will do, the kinds something else asks for more closely go in last, and wood that cannot burn goes first.
	const asked = [...goals.map((g) => g.ids), ...plan.ops.flatMap((op) => op.inputs.map((i) => members(i.spec)))];
	const width = new Map();
	const wide = (id) => width.get(id) ?? width.set(id, /^(crimson|warped)_/.test(id) ? 999 : Math.min(998, ...asked.filter((list) => list.includes(id)).map((list) => list.length))).get(id);
	const take = (list, n) => {
		for (const id of [...list].sort((a, b) => wide(b) - wide(a) || (bag.get(b) ?? 0) - (bag.get(a) ?? 0))) { const used = Math.min(bag.get(id) ?? 0, n); put(id, -used); n -= used; }
		return n === 0;
	};
	const left = plan.ops.map((op) => op.times), gathered = new Set();
	let ticks = 0;
	const mineable = (block) => { const set = index.toolSets[index.harvest[block]]; return !set?.all.length || has(set.all) > 0; };
	for (let moved = true; moved;) {
		moved = false;
		for (const need of plan.needs) {
			if (gathered.has(need) || (need.kind === 'mine' && !need.blocks.every(mineable))) continue;
			gathered.add(need); moved = true;
			// Of several kinds that serve, one tree or one rock usually gives one kind.
			put(roll.pick(need.accept), need.count - (need === less ? 1 : 0));
		}
		// One craft, then whatever its product lets the body gather.
		let worked = false;
		plan.ops.forEach((op, i) => {
			if (left[i] === 0 || worked) return;
			if (op.station !== 'inventory' && !at.has(op.station)) { if (!take([op.station], has([op.station]) > 0 ? 1 : 0) || bag.get(op.station) === undefined) return; at.add(op.station); placed.push(op.station); }
			const widest = (list) => Math.max(0, ...list.filter((id) => bag.get(id) > 0).map(wide));
			const choices = op.choices ? [...op.choices].sort((a, b) => widest(b.input) - widest(a.input)) : [{ output: op.outputs[0], recipeId: op.recipeId }];
			for (const choice of choices) while (left[i] > 0) {
				const recipe = index.recipes[choice.output].find((r) => (r[3] ?? choice.output) === choice.recipeId && r[0] === op.station);
				if (!recipe[2].every(([spec, n]) => has(members(spec)) >= n)) break;
				for (const [spec, n] of recipe[2]) take(members(spec), n);
				put(choice.output, recipe[1]);
				if (op.kind === 'smelt') ticks += 200;
				left[i]--; moved = worked = true;
			}
		});
	}
	if (gathered.size < plan.needs.length) return `never holds the tool for ${plan.needs.filter((n) => !gathered.has(n)).map((n) => n.accept[0])}`;
	const undone = plan.ops.filter((_, i) => left[i] > 0);
	if (undone.length > 0) return `cannot do ${undone.map((op) => `${op.kind} ${op.outputs[0]} at ${op.station}`)}`;
	for (const station of placed) put(station, 1);
	for (const { ids, count } of goals) if (!take(ids, count)) return `too few ${ids[0]}`;
	for (const id of ['coal', 'charcoal']) while (ticks > 0 && has([id]) > 0) { take([id], 1); ticks -= 1600; }
	const wood = index.tags['#planks'].filter((id) => index.fuels[id] >= 300);
	while (ticks > 0 && has(wood) > 0) { take(wood, 1); ticks -= 300; }
	return ticks > 0 ? `no fuel for ${ticks / 200} smelts` : null;
}
const told = (s) => JSON.stringify({ goals: s.goals.map((g) => [g.ids[0], g.count]), held: [...s.held], seen: [...s.seen], stations: s.stations, coalFirst: s.coalFirst });


test('whatever is asked for, gathering and crafting what the plan says ends with it in the bag', () => {
	const met = { smelts: 0, tools: 0, held: 0, several: 0, wood: 0, nothing: 0 };
	for (let seed = 1; seed <= 1200; seed++) {
		const s = scene(seed), [first, ...also] = s.goals, plan = planObtain({ ...first, also }, s);
		assert.deepEqual(plan.unreachable, [], told(s));
		assert.equal(carryOut(plan, s), null, `${told(s)} by ${JSON.stringify(plan.needs.map((n) => [n.accept[0], n.count, n.tool]))}`);
		met.smelts += plan.fuel !== null; met.tools += plan.tools.length > 1; met.held += s.held.size > 2; met.several += also.length > 0; met.nothing += plan.needs.length === 0;
		met.wood += plan.fuel !== null && !plan.needs.some((n) => n.accept.includes('coal'));
	}
	for (const [kind, n] of Object.entries(met)) assert.ok(n >= 40, `only ${n} scenes of kind ${kind}`);
});

test('the plan asks for nothing to spare: with one less of any of it, what was asked for cannot be made', () => {
	let tried = 0;
	for (let seed = 1; seed <= 800; seed++) {
		const s = scene(seed), [first, ...also] = s.goals, plan = planObtain({ ...first, also }, s);
		for (const need of plan.needs) {
			// Coal is dug for whole batches: planks left over from the crafts can stand in for the last of it.
			if (need.accept.includes('coal')) continue;
			tried++;
			assert.notEqual(carryOut(plan, s, need), null, `${told(s)}: ${need.count} ${need.accept[0]} is more than it takes`);
		}
	}
	assert.ok(tried >= 1500, `only ${tried}`);
});
