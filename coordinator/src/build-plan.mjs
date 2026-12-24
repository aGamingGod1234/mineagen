// build structure:"plan": a whole building the model writes as boxes and blocks, turned into the layers the body builds
// (ServerPlanController.java). Pure: no world, no bag. Switch build.plan.
import { getSwitch } from './switches.mjs';

export const buildPlanEnabled = (env = process.env) => getSwitch('build.plan', env).value;

export const MAX_PLAN_SIDE = 48;
export const MAX_PLAN_CELLS = 4_096;
/** Layers and palette together; the whole action's arguments may take 32,768 bytes. */
export const MAX_PLAN_BYTES = 30_000;
const SYMBOLS = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789';
/** In a wire row: air to clear, and a cell the plan says nothing about. */
const AIR = '.', LEAVE = ' ';
const SHAPES = Object.freeze(['box', 'walls', 'shell', 'cells', 'clear', 'roof', 'layers']);
/** Blocks whose ends look different from their sides: the face clicked decides which way they lie. */
const TURNED = /^minecraft:(?!mushroom_)(?:\w+_(?:log|stem)|(?:polished_)?basalt|quartz_pillar|purpur_pillar|hay_block|bone_block|(?:stripped_)?bamboo_block)$/;
const STEP = Object.freeze({ north: [0, 0, -1], south: [0, 0, 1], west: [-1, 0, 0], east: [1, 0, 0] });

export class BuildPlanError extends Error {}
const bad = (message) => { throw new BuildPlanError(message); };

/** "oak_door[facing=south]" as { id, state }: the full block name with its properties, or null for air. */
export function planBlock(text, where) {
	const match = /^\s*(?:minecraft:)?([a-z0-9_]+)\s*(?:\[([a-z0-9_=,\s]+)\])?\s*$/.exec(typeof text === 'string' ? text : '');
	if (!match) bad(`${where}: block must be a name such as "cobblestone" or "oak_door[facing=south]"`);
	if (match[1] === 'air') return null;
	const id = `minecraft:${match[1]}`;
	const properties = match[2] === undefined ? '' : match[2].replace(/\s/g, '');
	if (properties && !/^[a-z0-9_]+=[a-z0-9_]+(,[a-z0-9_]+=[a-z0-9_]+)*$/.test(properties)) bad(`${where}: write properties as [name=value,name=value]`);
	return { id, state: properties ? `${id}[${properties}]` : id, properties: new Map(properties ? properties.split(',').map((entry) => entry.split('=')) : []) };
}

function whole(value, where) {
	if (!Number.isInteger(value) || Math.abs(value) > MAX_PLAN_SIDE) bad(`${where} must be whole numbers from -${MAX_PLAN_SIDE} to ${MAX_PLAN_SIDE}, counted from the plan's own 0,0,0`);
	return value;
}

function corners(value, where) {
	if (!Array.isArray(value) || value.length !== 6) bad(`${where} must be [x1,y1,z1,x2,y2,z2]`);
	value.forEach((number) => whole(number, where));
	const [a, b, c, d, e, f] = value;
	return { x1: Math.min(a, d), y1: Math.min(b, e), z1: Math.min(c, f), x2: Math.max(a, d), y2: Math.max(b, e), z2: Math.max(c, f) };
}

/**
 * The model's plan, { parts } or { layers, key } or both (parts are laid over the layers, later parts over earlier ones),
 * as { palette, layers, ground, from, size, blocks }: layers bottom to top, each a list of rows north to south, one symbol
 * a cell; ground is the layer that is the plan's y 0; from is the plan cell of the first symbol.
 */
export function compileBuildPlan({ parts, layers, key }) {
	if (parts === undefined && layers === undefined) bad('a plan needs parts (a list of shapes) or layers with a key');
	const cells = new Map();
	const put = (x, y, z, block) => {
		cells.set(`${x},${y},${z}`, { x, y, z, block });
		if (cells.size > MAX_PLAN_CELLS * 4) bad(`the plan is too big: at most ${MAX_PLAN_CELLS} blocks; build it in parts`);
	};
	if (layers !== undefined) readLayers(layers, key, put);
	else if (key !== undefined && !(Array.isArray(parts) && parts.some((part) => part?.layers !== undefined))) bad('key goes with layers; in parts, name each block');
	if (parts !== undefined) {
		if (!Array.isArray(parts) || parts.length === 0 || parts.length > 256) bad('parts must be a list of 1 to 256 shapes');
		parts.forEach((part, index) => readPart(part, `parts[${index}]`, put, key));
	}
	// A door's top half and a bed's head come with the block itself: whatever a wall or floor put there makes way.
	// Drawn with both halves, the second one is that top or head and opens nothing beyond it.
	const halves = [];
	for (const { x, y, z, block } of cells.values()) {
		if (block?.id.endsWith('_door')) halves.push({ x, y, z, id: block.id, step: [0, 1, 0], along: y });
		else if (block?.id.endsWith('_bed')) {
			const step = STEP[block.properties.get('facing') ?? ''];
			if (!step) bad(`the bed at ${x},${y},${z} needs a facing, such as "red_bed[facing=north]": its head lies that way`);
			halves.push({ x, y, z, id: `${block.id} ${step}`, step, along: x * step[0] + z * step[2] });
		}
	}
	const second = new Set();
	for (const { x, y, z, id, step } of halves.sort((a, b) => a.along - b.along)) {
		if (second.has(`${x},${y},${z} ${id}`)) continue;
		put(x + step[0], y + step[1], z + step[2], null);
		second.add(`${x + step[0]},${y + step[1]},${z + step[2]} ${id}`);
	}
	// A log or pillar named without a way it lies stands upright on what is drawn below it or on the ground, as anyone means it.
	for (const cell of cells.values()) {
		if (cell.block === null || cell.block.properties.has('axis') || !TURNED.test(cell.block.id)) continue;
		if (cell.y > 1 && !cells.get(`${cell.x},${cell.y - 1},${cell.z}`)?.block) continue;
		cell.block = planBlock(`${cell.block.id}[${[...cell.block.properties, ['axis', 'y']].map((entry) => entry.join('=')).join(',')}]`, 'a post');
	}
	const blocks = [...cells.values()].filter((cell) => cell.block !== null);
	if (blocks.length === 0) bad('the plan has no block to place');
	if (blocks.length > MAX_PLAN_CELLS) bad(`the plan has ${blocks.length} blocks and one order builds at most ${MAX_PLAN_CELLS}; build it in parts`);
	const from = {}, size = {};
	for (const axis of ['x', 'y', 'z']) {
		const values = [...cells.values()].map((cell) => cell[axis]);
		from[axis] = Math.min(...values);
		// The ground row is always there, empty or not: the body counts the layers from it.
		if (axis === 'y') from.y = Math.min(from.y, 0);
		size[axis] = Math.max(...values) - from[axis] + 1;
		if (size[axis] > MAX_PLAN_SIDE) bad(`the plan is ${size[axis]} long along ${axis}; at most ${MAX_PLAN_SIDE}`);
	}
	const palette = [];
	const symbolOf = new Map();
	const rows = Array.from({ length: size.y }, () => Array.from({ length: size.z }, () => Array(size.x).fill(LEAVE)));
	const amounts = new Map();
	for (const { x, y, z, block } of cells.values()) {
		let symbol = AIR;
		if (block !== null) {
			symbol = symbolOf.get(block.state);
			if (symbol === undefined) {
				if (palette.length >= SYMBOLS.length) bad(`the plan uses more than ${SYMBOLS.length} kinds of block`);
				symbol = SYMBOLS[palette.length];
				symbolOf.set(block.state, symbol);
				palette.push(block.state);
			}
			amounts.set(block.id, (amounts.get(block.id) ?? 0) + 1);
		}
		rows[y - from.y][z - from.z][x - from.x] = symbol;
	}
	const wire = rows.map((layer) => layer.map((row) => row.join('').trimEnd()));
	const compiled = { palette, layers: wire, ground: 0 - from.y, from, size, blocks: Object.fromEntries(amounts) };
	if (compiled.ground >= size.y) bad('y 0 is the ground row (the floor, set into the ground): the plan must reach it');
	if (Buffer.byteLength(JSON.stringify({ palette, layers: wire }), 'utf8') > MAX_PLAN_BYTES) bad('the plan is too long to send in one order; build it in parts');
	return compiled;
}

function readLayers(layers, key, put, where = 'layers') {
	if (!Array.isArray(layers) || layers.length === 0 || layers.length > MAX_PLAN_SIDE) bad(`${where} must be a list of 1 to ${MAX_PLAN_SIDE} layers, bottom first`);
	if (key === null || typeof key !== 'object' || Array.isArray(key)) bad(`${where} need key: which symbol is which block, such as {"#":"cobblestone"}`);
	const blocks = new Map();
	for (const [symbol, name] of Object.entries(key)) {
		if ([...symbol].length !== 1 || symbol === LEAVE) bad(`key "${symbol}" must be one character, not a space (a space leaves the cell as it is)`);
		blocks.set(symbol, planBlock(name, `key "${symbol}"`));
	}
	if (!blocks.has(AIR)) blocks.set(AIR, null);
	layers.forEach((layer, y) => {
		const rows = typeof layer === 'string' ? layer.split('\n') : layer;
		if (!Array.isArray(rows) || rows.length > MAX_PLAN_SIDE) bad(`${where}[${y}] must be a list of at most ${MAX_PLAN_SIDE} rows, north to south`);
		rows.forEach((row, z) => {
			if (typeof row !== 'string') bad(`${where}[${y}][${z}] must be text, one character a cell, west to east`);
			[...row].forEach((symbol, x) => {
				if (symbol === LEAVE) return;
				if (!blocks.has(symbol)) bad(`${where}[${y}][${z}] uses "${symbol}", which key does not name`);
				if (x >= MAX_PLAN_SIDE) bad(`${where}[${y}][${z}] is longer than ${MAX_PLAN_SIDE}`);
				put(x, y, z, blocks.get(symbol));
			});
		});
	});
}

function readPart(part, where, put, key) {
	if (part === null || typeof part !== 'object' || Array.isArray(part)) bad(`${where} must be an object`);
	const shapes = SHAPES.filter((shape) => Object.hasOwn(part, shape));
	if (shapes.length !== 1) bad(`${where} needs exactly one of ${SHAPES.join(', ')}`);
	const [shape] = shapes;
	const allowed = shape === 'clear' ? [shape] : shape === 'roof' ? [shape, 'block', 'fill', 'top', 'ridge', 'overhang'] : [shape, 'block'];
	// A drawing among the shapes: its own key, or the order's.
	if (shape === 'layers') {
		if (Object.keys(part).some((name) => name !== 'layers' && name !== 'key')) bad(`${where}: layers take only a key`);
		readLayers(part.layers, part.key ?? key, put, `${where}.layers`);
		return;
	}
	const extra = Object.keys(part).filter((name) => !allowed.includes(name));
	if (extra.length > 0) bad(`${where}: ${extra.join(', ')} ${extra.length === 1 ? 'is' : 'are'} not known for ${shape}`);
	const block = shape === 'clear' ? null : planBlock(part.block, where);
	if (shape === 'cells') {
		const list = Array.isArray(part.cells) && part.cells.length > 0 && part.cells.every(Array.isArray) ? part.cells : [part.cells];
		for (const cell of list) {
			if (!Array.isArray(cell) || cell.length !== 3) bad(`${where}.cells must be [[x,y,z],...]`);
			cell.forEach((number) => whole(number, `${where}.cells`));
			put(...cell, block);
		}
		return;
	}
	if (shape === 'roof') { roof(part, block, where, put); return; }
	const { x1, y1, z1, x2, y2, z2 } = corners(part[shape], `${where}.${shape}`);
	if ((x2 - x1 + 1) * (y2 - y1 + 1) * (z2 - z1 + 1) > MAX_PLAN_SIDE ** 3) bad(`${where} is too big`);
	for (let y = y1; y <= y2; y++) for (let z = z1; z <= z2; z++) for (let x = x1; x <= x2; x++) {
		const side = x === x1 || x === x2 || z === z1 || z === z2;
		if (shape === 'walls' && !side) continue;
		if (shape === 'shell' && !side && y !== y1 && y !== y2) continue;
		put(x, y, z, block);
	}
}

/**
 * A sloped roof of stairs over the walls x1,z1 to x2,z2, its first row at y (one above the wall tops), rising a step a row
 * to a ridge along the longer side. overhang: how many blocks it reaches out past the walls. fill closes the two gable
 * ends in line with the walls; top is the ridge of an odd width (default fill, else the stairs).
 */
function roof(part, block, where, put) {
	const at = part.roof;
	if (!Array.isArray(at) || at.length !== 5) bad(`${where}.roof must be [x1,y,z1,x2,z2]: the walls it covers and its first row`);
	at.forEach((number) => whole(number, `${where}.roof`));
	if (block === null || !block.id.endsWith('_stairs') || block.properties.size > 0) bad(`${where}: a roof's block is a kind of stairs without properties, such as "oak_stairs"; for a flat roof use a box`);
	const x1 = Math.min(at[0], at[3]), x2 = Math.max(at[0], at[3]), z1 = Math.min(at[2], at[4]), z2 = Math.max(at[2], at[4]), y0 = at[1];
	const over = part.overhang ?? 0;
	if (![0, 1, 2].includes(over)) bad(`${where}.overhang must be 0, 1 or 2`);
	const ridge = part.ridge ?? (x2 - x1 >= z2 - z1 ? 'x' : 'z');
	if (ridge !== 'x' && ridge !== 'z') bad(`${where}.ridge must be "x" or "z"`);
	const fill = part.fill === undefined ? null : planBlock(part.fill, `${where}.fill`);
	const top = part.top === undefined ? fill : planBlock(part.top, `${where}.top`);
	if (fill === null && (ridge === 'x' ? z2 - z1 : x2 - x1) >= 2) bad(`${where}: a roof this wide needs fill, the block that closes the two gable ends: its upper rows rest on them`);
	const alongX = ridge === 'x';
	const [a1, a2, b1, b2] = alongX ? [x1, x2, z1, z2] : [z1, z2, x1, x2];
	const set = (a, y, b, what) => (alongX ? put(a, y, b, what) : put(b, y, a, what));
	const stairs = (facing) => planBlock(`${block.id}[facing=${facing}]`, where);
	const [rising, falling] = alongX ? [stairs('south'), stairs('north')] : [stairs('east'), stairs('west')];
	for (let row = -over; b1 + row <= b2 - row; row++) {
		const low = b1 + row, high = b2 - row, y = y0 + row;
		if (fill !== null) for (let b = low + 1; b < high; b++) if (row >= 0) { set(a1, y, b, fill); set(a2, y, b, fill); }
		for (let a = a1 - over; a <= a2 + over; a++) {
			if (low === high) set(a, y, low, top ?? rising);
			else { set(a, y, low, rising); set(a, y, high, falling); }
		}
	}
}

/** What the model reads once the switch is on: the action:build_plan control topic. */
export const BUILD_PLAN_TOPIC = `### build plan

A whole building in one order: do_step build {structure:"plan", at?, parts, partial?}. You design it; the body picks the order, walks round it, clears what is in the way, steps up on blocks it takes away again, and places everything from your bag.

\`parts\`: shapes laid one after another, later ones over earlier ones. Cells are the plan's own whole numbers: x east, y up, z south, from 0,0,0; below zero is fine (a cellar, a roof edge). y 0 is the ground row: a floor there is set into the ground, so a door at y 1 is walked straight into. Shapes, each [x1,y1,z1,x2,y2,z2] with a \`block\`: \`box\` (solid: a floor, a path, a wall), \`walls\` (the four sides), \`shell\` (all six sides). \`cells\` [[x,y,z],...] for single blocks. \`clear\` [..] takes away what stands there (an archway, a cellar). \`roof\` [x1,y,z1,x2,z2] over those walls: \`block\` a kind of stairs, \`fill\` closes the gable ends, \`overhang\` 0 to 2 (each step out also goes a row lower; the gable ends reach out as far); its ridge runs along the longer side, or name \`ridge\` "x" or "z". Or draw it, in place of \`parts\` or as one of them: {"layers":[["###","#.#"],...],"key":{"#":"cobblestone"}}, the first layer is y 0, rows north to south, one character a cell, "." clears, a space leaves it.

\`block\`: an item you can place, with a state where it matters: "oak_door[facing=south]" (set the lower half only; facing is the way you look when walking in), "red_bed[facing=north]" (the foot; the head lies that way), "oak_stairs[facing=east]", "oak_slab[type=top]" (stairs rise toward their facing; chests, furnaces and ladders face you when you use them), "oak_log[axis=x]" for a beam lying east-west (axis=z north-south; a plain log on something stands upright). Corner stairs shape themselves from their neighbours. Torches: just "torch", the body puts it on the wall or floor beside it; a lantern under a ceiling is "lantern[hanging=true]".

\`at\` {x,y,z}: where the plan's 0,0,0 goes, y the ground block's own height. Left out, the body picks the flattest seen ground near you. One order: at most ${MAX_PLAN_SIDE} long each way, ${MAX_PLAN_CELLS} blocks.

Leave a doorway, or the house is shut with you on one side. Light the inside. Short of anything it places nothing and lists what is missing (BUILD_SHORT): that is also how to ask what a plan needs. \`partial\`:true builds with what you have. Above 3 high it also needs a few spare dirt or cobblestone of one kind to step up on; it gets them back. Stopped by a mob or the time limit, give the same order with the \`at\` it named: it goes on where it was. Ends PLAN_BUILT with the count.

\`\`\`json executor-call
{"tool":"do_step","arguments":{"verb":"build","target":{"structure":"plan","parts":[{"box":[0,0,0,6,0,5],"block":"cobblestone"},{"walls":[0,1,0,6,3,5],"block":"oak_planks"},{"cells":[[0,1,0],[6,1,0],[0,1,5],[6,1,5],[0,2,0],[6,2,0],[0,2,5],[6,2,5],[0,3,0],[6,3,0],[0,3,5],[6,3,5]],"block":"oak_log"},{"clear":[1,1,1,5,3,4]},{"cells":[[1,2,5],[5,2,5],[0,2,2],[6,2,2]],"block":"glass"},{"roof":[0,4,0,6,5],"block":"oak_stairs","fill":"oak_planks","overhang":1},{"cells":[[3,1,5]],"block":"oak_door[facing=north]"},{"cells":[[1,2,1],[5,2,1]],"block":"torch"}]},"why":"a small house with a door to the south"}}
\`\`\`
`;
