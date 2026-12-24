// What a build structure:"plan" really left behind, read by operator commands and never shown to the body: every cell of the
// plan against the drawing, and every cell round it against a copy of the ground taken before the play.
import { compileBuildPlan } from '../../../coordinator/src/build-plan.mjs';

const SYMBOLS = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789';
/** Four squares of 48 x 48, each in slabs 14 high (a clone holds 32,768 blocks), round the start, copied this far east. */
const HALF = 48, SLAB = 14, SLABS = 2, BELOW = 8, AWAY = 512;
const passed = reply => /passed/i.test(String(reply));
const all = async (list, work, width = 24) => {
	const out = [];
	for (let i = 0; i < list.length; i += width) out.push(...await Promise.all(list.slice(i, i + width).map(work)));
	return out;
};

/** The ground before the play: null when it could not be copied (then nothing is said about what was broken round it). */
export async function copyGround(command, [x, y, z]) {
	const low = [x - HALF, y - BELOW, z - HALF];
	for (const far of [0, AWAY]) await command(`forceload add ${low[0] + far} ${low[2]} ${low[0] + far + 95} ${low[2] + 95}`);
	const steps = [0, 16, 32, 48, 64, 80, 95];
	for (let i = 0; i < 300; i++) {
		const loaded = await all(steps.flatMap(dx => steps.flatMap(dz => [0, AWAY].map(far => [low[0] + far + dx, low[2] + dz]))), ([cx, cz]) => command(`execute if loaded ${cx} ${y} ${cz}`));
		if (loaded.every(passed)) break;
		if (i === 299) return null;
		await new Promise(done => setTimeout(done, 100));
	}
	for (const dx of [0, 48]) for (const dz of [0, 48]) for (let i = 0; i < SLABS; i++) {
		const a = [low[0] + dx, low[1] + i * SLAB, low[2] + dz];
		const reply = await command(`clone ${a.join(' ')} ${a[0] + 47} ${a[1] + SLAB - 1} ${a[2] + 47} ${a[0] + AWAY} ${a[1]} ${a[2]}`);
		if (!/cloned/i.test(String(reply)) && !/no blocks/i.test(String(reply))) return null;
	}
	return { low, high: [low[0] + 95, low[1] + SLABS * SLAB - 1, low[2] + 95] };
}

/** The drawing's cells in the world: what each should be, or null for open. */
export function planCells(target, at) {
	const plan = compileBuildPlan(target), cells = [];
	plan.layers.forEach((layer, y) => layer.forEach((row, z) => [...row].forEach((symbol, x) => {
		if (symbol === ' ') return;
		cells.push({ at: [at[0] + plan.from.x + x, at[1] + plan.from.y + y, at[2] + plan.from.z + z], block: symbol === '.' ? null : plan.palette[SYMBOLS.indexOf(symbol)] });
	})));
	return { cells, low: ['x', 'y', 'z'].map((axis, i) => at[i] + plan.from[axis]), high: ['x', 'y', 'z'].map((axis, i) => at[i] + plan.from[axis] + plan.size[axis] - 1) };
}

/** { blocks, asDrawn, open, opened, wrong, outside }: outside lists changed cells the plan does not draw, in the rooms and round the building, null when unknown. */
export async function planTruth(command, target, at, ground) {
	const { cells, low, high } = planCells(target, at);
	// A torch asked for as "torch" stands on a wall as wall_torch.
	// Drawn dirt grows grass; grass under a wall turns to dirt.
	const wants = block => /^minecraft:(dirt|grass_block)$/.test(block) ? ['minecraft:dirt', 'minecraft:grass_block'] : /^minecraft:(soul_|redstone_)?torch$/.test(block) ? [block, block.replace(/torch$/, 'wall_torch')] : [block];
	const half = cell => cells.some(other => other.block && /_(door|bed)\b/.test(other.block) && (other.block.includes('_door')
		? other.at[0] === cell.at[0] && other.at[2] === cell.at[2] && other.at[1] === cell.at[1] - 1
		: other.at[1] === cell.at[1] && Math.abs(other.at[0] - cell.at[0]) + Math.abs(other.at[2] - cell.at[2]) === 1));
	const right = await all(cells, async cell => {
		if (cell.block === null) return half(cell) || passed(await command(`execute if block ${cell.at.join(' ')} #minecraft:air`)) || passed(await command(`execute if block ${cell.at.join(' ')} #minecraft:replaceable`));
		for (const want of wants(cell.block)) if (passed(await command(`execute if block ${cell.at.join(' ')} ${want}`))) return true;
		return false;
	});
	const blocks = cells.filter(cell => cell.block !== null).length;
	const wrong = cells.filter((_, i) => !right[i]);
	const out = { blocks, asDrawn: cells.filter((cell, i) => cell.block !== null && right[i]).length, open: cells.length - blocks,
		opened: cells.filter((cell, i) => cell.block === null && right[i]).length, wrong: wrong.slice(0, 40).map(cell => `${cell.block?.replace('minecraft:', '') ?? 'open'} at ${cell.at.join(',')}`), outside: null };
	// The earth before and behind a door has to go.
	const doors = cells.filter(cell => /_door\b/.test(cell.block ?? '')).map(cell => cell.at);
	const doorway = cell => doors.some(at => Math.abs(at[0] - cell[0]) + Math.abs(at[2] - cell[2]) === 1 && (cell[1] === at[1] || cell[1] === at[1] + 1));
	const places = new Set(cells.map(cell => cell.at.join(' '))), drawn = cell => places.has(cell.join(' '));
	if (ground) out.outside = await changed(command, near(ground, low, high), drawn, doorway, cell => cell.every((v, i) => v >= low[i] && v <= high[i]));
	return out;
}

/** The copy cut to {@link ROUND} blocks round the plan: farther out leaves fall and water runs on their own. */
const ROUND = 7;
const near = (ground, low, high) => ({ low: ground.low.map((v, i) => Math.max(v, low[i] - ROUND)), high: ground.high.map((v, i) => Math.min(v, high[i] + ROUND)) });

const SOIL = ['#minecraft:dirt', 'minecraft:grass_block', 'minecraft:podzol', 'minecraft:mycelium'];
const LOOSE = ['minecraft:gravel', '#minecraft:sand'];

/** Cells that differ from the copy, by halving the boxes that differ; at most 200. */
async function changed(command, ground, drawn, allowed, within) {
	const found = [];
	if (ground.low.some((v, i) => v > ground.high[i])) return null;
	let boxes = [];
	for (let y = ground.low[1]; y <= ground.high[1]; y += SLAB) boxes.push([[ground.low[0], y, ground.low[2]], [ground.high[0], Math.min(ground.high[1], y + SLAB - 1), ground.high[2]]]);
	while (boxes.length > 0 && found.length < 200) {
		const same = await all(boxes, async ([a, b]) => passed(await command(`execute if blocks ${a.join(' ')} ${b.join(' ')} ${a[0] + AWAY} ${a[1]} ${a[2]} all`)));
		const next = [];
		boxes.forEach(([a, b], i) => {
			if (same[i]) return;
			const size = a.map((v, axis) => b[axis] - v), axis = size.indexOf(Math.max(...size));
			if (size[axis] === 0) { if (!drawn(a) && !allowed(a)) found.push(a); return; }
			const middle = a[axis] + Math.floor(size[axis] / 2);
			next.push([a, b.map((v, i2) => i2 === axis ? middle : v)], [a.map((v, i2) => i2 === axis ? middle + 1 : v), b]);
		});
		boxes = next;
	}
	// Leaves, grass and flowers round a new house are cut by anyone; the rest counts.
	const rows = await all(found, async cell => {
		const was = [cell[0] + AWAY, cell[1], cell[2]].join(' ');
		if (passed(await command(`execute if block ${cell.join(' ')} #minecraft:air`))) {
			// A tree that stood in the building is felled.
			for (const soft of [...within(cell) ? ['#minecraft:logs'] : [], '#minecraft:leaves', '#minecraft:replaceable', '#minecraft:flowers', ...LOOSE]) if (passed(await command(`execute if block ${was} ${soft}`))) return null;
			return `${passed(await command(`execute if block ${was} #minecraft:logs`)) ? 'log ' : ''}gone at ${cell.join(',')}`;
		}
		// Gravel and sand hanging over a cave fall in the copy as soon as it is made.
		for (const loose of LOOSE) if (passed(await command(`execute if block ${cell.join(' ')} ${loose}`))) return null;
		// The copy loses tall flowers and what lies loose; no plant is ever laid outside a plan.
		for (const plant of ['#minecraft:flowers', '#minecraft:replaceable']) if (passed(await command(`execute if block ${cell.join(' ')} ${plant}`))) return null;
		// Cactus and cane grow, mushrooms and vines spread by themselves.
		for (const grown of ['minecraft:cactus', 'minecraft:sugar_cane', 'minecraft:brown_mushroom', 'minecraft:red_mushroom', 'minecraft:bamboo', 'minecraft:vine']) if (passed(await command(`execute if block ${cell.join(' ')} ${grown}`))) return null;
		// Covered grass turns to dirt, grass spreads, leaves count their distance to a trunk, a nest its honey.
		for (const live of ['#minecraft:leaves', '#minecraft:replaceable', '#minecraft:beehives']) if (passed(await command(`execute if block ${was} ${live}`)) && passed(await command(`execute if block ${cell.join(' ')} ${live}`))) return null;
		const soil = async at => { for (const kind of SOIL) if (passed(await command(`execute if block ${at} ${kind}`))) return true; return false; };
		if (await soil(was) && await soil(cell.join(' '))) return null;
		return `placed or changed at ${cell.join(',')}`;
	});
	return rows.filter(Boolean);
}
