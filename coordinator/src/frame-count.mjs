import { FRAME_EYES } from './eye-plan.mjs';
import { getSwitch } from './switches.mjs';

// end.frameCount: which cells of an End portal frame hold an eye, kept in plan memory (known.endFrames). An eye never leaves
// a frame, so what was seen set stays set; one known only from the bot's own click goes again once its cell is seen empty. A sample lists at most 8 frame blocks, and none once the body has left the room.

const FRAME = 'minecraft:end_portal_frame', EYE = 'minecraft:ender_eye', PORTAL = 'minecraft:end_portal';
const OVERWORLD = 'minecraft:overworld', END = 'minecraft:the_end';
const MAX_FRAMES = 4, MAX_SAMPLES = 64, CLICK_LIFE_MS = 60_000;
const RING = [-1, 0, 1].flatMap(i => [[-2, i], [2, i], [i, -2], [i, 2]]);

export const frameCountOn = (environment = process.env) => getSwitch('end.frameCount', environment).value === true;

const keyOf = (x, z) => `${x},${z}`;
const whole = p => [p?.x, p?.y, p?.z].every(Number.isSafeInteger);
const keptIn = (o, section) => o?.continuity?.rememberedSections?.includes(section) === true;
const eyeOf = b => {
	if ([true, 'true'].includes(b.state?.eye)) return true;
	if ([false, 'false'].includes(b.state?.eye)) return false;
	const m = /["[,{]\s*eye["=:\s]+(true|false)/.exec(typeof b.blockState === 'string' ? b.blockState : '');
	return m ? m[1] === 'true' : null;
};
const cellsOf = frame => [...frame.set, ...frame.empty].map(key => key.split(',').map(Number));
/** Every centre whose ring of 12 holds all these cells. */
function centres(cells) {
	if (!cells.length) return [];
	const fits = (cx, cz) => cells.every(([x, z]) => RING.some(([dx, dz]) => cx + dx === x && cz + dz === z));
	return RING.map(([dx, dz]) => [cells[0][0] - dx, cells[0][1] - dz]).filter(([cx, cz]) => fits(cx, cz));
}

/** The remembered frame this cell belongs to, or a new one. */
function frameFor(known, p, make) {
	const rows = known.endFrames ?? [];
	const found = rows.find(f => f.y === p.y && centres([...cellsOf(f), [p.x, p.z]]).length > 0);
	if (found || !make) return found ?? null;
	const frame = { y: p.y, set: [], empty: [], clicked: [], open: false };
	known.endFrames = [...rows, frame].slice(-MAX_FRAMES);
	return frame;
}
function mark(frame, p, eye, clicked = false) {
	const key = keyOf(p.x, p.z), wasClick = frame.clicked.includes(key);
	if (frame.set.includes(key) ? !wasClick || clicked : !eye && frame.empty.includes(key)) return false;
	for (const list of ['set', 'empty', 'clicked']) frame[list] = frame[list].filter(k => k !== key);
	(eye ? frame.set : frame.empty).push(key);
	if (clicked) frame.clicked.push(key);
	return true;
}
/** open: the portal was seen or gone through; else a full frame is an open one. */
const isOpen = frame => frame.open || frame.set.length === FRAME_EYES;
/** Newest last: the frame the body last had to do with is the one its counts are about. */
function latest(known, frame) {
	if (known.endFrames.at(-1) === frame) return false;
	known.endFrames = [...known.endFrames.filter(f => f !== frame), frame];
	return true;
}

/** Frame blocks in a live sample, the portal inside them, and the step into the End. */
export function rememberFrameEyes(known, o, environment = process.env) {
	if (!frameCountOn(environment) || o?.ready !== true) return false;
	const dimension = o.world?.dimension;
	if (dimension === END) {
		const last = known.endFrames?.at(-1);
		if (!last || last.open) return false;
		last.open = true; return true;
	}
	if (dimension !== OVERWORLD || keptIn(o, 'blocks')) return false;
	const rows = [...(o.blocks ?? []), ...(o.landmarks ?? [])].filter(b => whole(b) && b.remembered !== true && b.visible !== false);
	let changed = false;
	for (const b of rows) {
		const eye = b.blockId === FRAME ? eyeOf(b) : null;
		if (eye === null) continue;
		const frame = frameFor(known, b, true);
		changed = [mark(frame, b, eye), latest(known, frame)].includes(true) || changed;
	}
	for (const b of rows) {
		if (b.blockId !== PORTAL) continue;
		const frame = known.endFrames?.find(f => f.y === b.y && cellsOf(f).every(([x, z]) => Math.max(Math.abs(x - b.x), Math.abs(z - b.z)) <= 3));
		if (frame && !frame.open) { frame.open = true; latest(known, frame); changed = true; }
	}
	return changed;
}

/**
 * The bot's own clicks with an eye on a frame, for eyes no sample showed. A click reports success whether or not the eye went
 * in, so a click counts only once the bag holds as many eyes fewer as cells were clicked.
 */
export class FrameClicks {
	#samples = []; #clicks = [];
	sample(known, o, environment = process.env) {
		if (!frameCountOn(environment) || o?.ready !== true || o.player?.dead === true) return false;
		if (!Array.isArray(o.inventory?.items) || keptIn(o, 'inventory') || !Number.isFinite(o.observedAtEpochMs)) return false;
		const eyes = o.inventory.items.reduce((n, i) => n + (i?.itemId === EYE && i.count > 0 ? i.count : 0), 0);
		this.#samples = [...this.#samples, { at: o.observedAtEpochMs, eyes }].slice(-MAX_SAMPLES);
		return this.#settle(known);
	}
	click(known, receipt, dimension, environment = process.env) {
		const args = receipt?.arguments, end = receipt?.observedAtEpochMs, start = receipt?.timing?.startedAtEpochMs ?? end - (receipt?.elapsedMs ?? 0);
		if (!frameCountOn(environment) || receipt.state !== 'SUCCEEDED' || receipt.actionType !== 'interact_block' || dimension !== OVERWORLD) return false;
		if (args?.expectedItemId !== EYE || !whole(args) || !Number.isFinite(end) || !frameFor(known, args, false)) return false;
		if (!this.#clicks.some(c => c.x === args.x && c.y === args.y && c.z === args.z)) this.#clicks.push({ x: args.x, y: args.y, z: args.z, start, end });
		return this.#settle(known);
	}
	#settle(known) {
		if (!this.#clicks.length) return false;
		const first = Math.min(...this.#clicks.map(c => c.start)), last = Math.max(...this.#clicks.map(c => c.end));
		const before = this.#samples.filter(s => s.at < first).at(-1), after = this.#samples.find(s => s.at > last);
		if (!after) return false;
		const clicks = this.#clicks.splice(0);
		if (!before || first - before.at > CLICK_LIFE_MS || before.eyes - after.eyes < clicks.length) return false;
		let changed = false;
		for (const c of clicks) { const frame = frameFor(known, c, false); if (frame && mark(frame, c, true, true)) { latest(known, frame); changed = true; } }
		return changed;
	}
}

/** Frames a saved file may hold; anything else is dropped. */
export function restoreFrames(rows) {
	return (Array.isArray(rows) ? rows : []).filter(f => Number.isSafeInteger(f?.y) && [f.set, f.empty].every(list => Array.isArray(list) && list.every(k => /^-?\d+,-?\d+$/.test(k))))
		.map(f => { const set = [...new Set(f.set)]; return { y: f.y, set, empty: [...new Set(f.empty)].filter(k => !set.includes(k)), clicked: (Array.isArray(f.clicked) ? f.clicked : []).filter(k => set.includes(k)), open: f.open === true }; })
		.filter(f => centres(cellsOf(f)).length > 0).slice(-MAX_FRAMES);
}

/** { x, y, z, set, unseen, open, empty: ["x,y,z"] } of the frame last had to do with, or null: none, or the switch is off. */
export function frameHeld(known, environment = process.env) {
	const frame = frameCountOn(environment) ? known?.endFrames?.at(-1) : null;
	if (!frame) return null;
	const cells = cellsOf(frame), at = centres(cells), [x, z] = at.length === 1 ? at[0] : cells[0], open = isOpen(frame);
	return { x, y: frame.y, z, set: open ? FRAME_EYES : frame.set.length, unseen: open ? 0 : FRAME_EYES - cells.length, open,
		empty: open ? [] : frame.empty.map(k => { const [a, b] = k.split(','); return `${a},${frame.y},${b}`; }) };
}

/** Eyes, pearls and rods a plan check may count as got: 12 fill a frame, so what it holds and any margin above 12 are not to be fetched again. */
export function frameCredit(known, ids, count, held, environment = process.env) {
	const frame = frameHeld(known, environment);
	if (!frame || frame.set === 0) return 0;
	const short = Math.max(0, FRAME_EYES - frame.set);
	if (ids.every(id => id === EYE || id === 'minecraft:ender_pearl') && ids.length > 0) return Math.max(0, count - short);
	if (ids.length === 1 && ids[0] === 'minecraft:blaze_rod') return Math.max(0, count - Math.ceil(Math.max(0, short - held.eyes - held.powder) / 2));
	return 0;
}
