// One visit to a block with a screen (an enchanting table, a brewing stand) for an order that works on it: walk to one it
// is told of or sees, or set a carried one down, open it, move things in and out, shut it, take its own one along again.
// The order (enchant-run.mjs, brew-run.mjs) says what to do on the open screen; this says how the body gets there and back.
import { bodyDanger } from './fork-rule.mjs';
import { facesToward } from './loot-step.mjs';
import { nightMoveStop } from './night-cover.mjs';
import { hostileOn, isDanger, placementCells } from './obtain-runner.mjs';

export const REACH = 4.4;
// A station in view farther than this is no errand for one order; the one it names may lie anywhere.
const STATION_VIEW = 48;
const NEAR = 24;
const MENU_MS = 5_000;
const WORN = { helmet: 'head', chestplate: 'chest', leggings: 'legs', boots: 'feet' };
/** InventoryMenu's armour slots, by the name a worn piece's row carries. */
const ARMOUR_SLOT = { head: 5, chest: 6, legs: 7, feet: 8 };

export const bare = (value) => String(value ?? '').replace(/^minecraft:/, '');
export const id = (value) => `minecraft:${bare(value)}`;
const finite = (row) => [row?.x, row?.y, row?.z].every(Number.isFinite);
export const bodyAt = (o) => (finite(o?.position) ? o.position : finite(o?.player) ? o.player : null);
export const eyeDistance = (body, cell) => Math.hypot(cell.x + 0.5 - body.x, cell.y + 0.5 - body.y - 1.62, cell.z + 0.5 - body.z);
export const cellKey = (cell) => `${cell.x},${cell.y},${cell.z}`;

/** Bag and armour rows with a real inventory slot number (null for a worn or offhand piece), and their wear where it is known. */
export function rowsOf(o) {
	const selected = o?.inventory?.selectedSlot;
	return (o?.inventory?.items ?? []).filter((row) => row?.count > 0).map((row) => ({ itemId: bare(row.itemId), count: row.count, name: row.slot, ...(row.maxDamage > 0 ? { damage: row.damage ?? 0, maxDamage: row.maxDamage } : {}),
		slot: Number.isSafeInteger(row.slot) && row.slot >= 0 && row.slot < 36 ? row.slot : row.slot === 'mainhand' && Number.isSafeInteger(selected) ? selected : null }));
}
export const heldOf = (o, itemId) => rowsOf(o).filter((row) => row.itemId === itemId).reduce((n, row) => n + row.count, 0);

/**
 * kind: the block ('enchanting_table'), kinds: all it goes by (a chipped anvil is an anvil); menuId: its screen; named: { x, y, z } the order knows, or anything else;
 * placed: the ledger of stations to pick up again; beforeShut(visit): what goes back where before the screen shuts.
 */
export function stationVisit({ kind, kinds = [kind], menuId, named = null, placed = [], beforeShut = null }, body, { now = Date.now, deadline }) {
	const name = kind.replaceAll('_', ' ');
	const passed = new Set();
	const left = () => deadline - now();
	const step = (text) => body.note?.(text);
	const session = (menu) => ({ menuId: menu.type, containerId: menu.containerId, stateId: menu.stateId });
	const visit = { stop: null, running: null, screen: null, lastWhy: null, at: null, off: null, left, step };
	const over = visit.over = () => visit.stop !== null || body.interrupted?.() === true || body.stopped?.() === true || left() <= 0;

	/** Why the order ends now that over() holds: { state, why } and the code, null when only the time is up. */
	visit.halted = () => {
		if (body.stopped?.() === true) return { state: 'CANCELLED', reasonCode: 'CANCELLED', why: 'Cancelled' };
		if (visit.stop === null && body.interrupted?.() !== true) return { state: 'TIMED_OUT', reasonCode: null, why: `The time ran out${visit.lastWhy === null ? '' : ` (last: ${visit.lastWhy})`}` };
		const fork = body.forkStop?.() ?? null;
		return { state: 'INTERRUPTED', reasonCode: visit.stop?.code ?? fork?.reasonCode ?? 'DANGER', why: visit.stop?.why ?? fork?.message ?? 'Danger stopped the order' };
	};
	const act = visit.act = async (type, args) => {
		if (over()) return { state: 'INTERRUPTED', reasonCode: 'DANGER' };
		const result = await body.act(type, Number.isFinite(args.timeoutMs) ? { ...args, timeoutMs: Math.max(1_000, Math.min(args.timeoutMs, left())) } : args);
		if (result?.state === 'RUNNING' && typeof result.actionId === 'string') visit.running = { actionId: result.actionId, ...(result.recoveryHint === undefined ? {} : { recoveryHint: result.recoveryHint }) };
		if (result?.state !== 'SUCCEEDED') visit.lastWhy = `${type} ${result?.reasonCode ?? 'failed'}`;
		if (body.interrupted?.() !== true && isDanger(result, result?.reasonCode === 'HOSTILE_NEAR' ? await body.observe() : null)) visit.stop = { code: 'DANGER', why: `${result.reasonCode}: ${String(result.message ?? '').slice(0, 160)}` };
		return result;
	};
	/** Danger on or near the body, looked at anew; latches the stop. */
	const unsafe = visit.unsafe = async (when) => {
		const o = await body.observe();
		const risk = bodyDanger(o) ?? hostileOn(o);
		if (risk) visit.stop = { code: 'DANGER', why: `${when}: ${risk}` };
		return risk ? null : o;
	};
	/** The open screen: { page, menu }, or null when it cannot be read. */
	const read = visit.read = async () => {
		for (let tries = 0; ; tries++) {
			try {
				const page = await body.menu();
				return page?.menu ? { page, menu: { ...page.menu, type: page.menu.menuId ?? page.menu.type } } : null;
			} catch (error) { if (tries >= 2) { visit.lastWhy = `screen unreadable: ${String(error?.message ?? error).slice(0, 80)}`; return null; } }
		}
	};
	/** One screen action on the screen as it is now; false when it is not ours any more or refused it. */
	visit.press = async (type, args, wanted = menuId) => {
		const open = await read();
		if (open?.menu.type !== wanted) { visit.lastWhy ??= 'the screen closed'; return null; }
		return act(type, { ...session(open.menu), ...args });
	};
	visit.move = async (from, to, count, itemId) => (await visit.press('menu_transfer', { sourceSlot: from, destinationSlot: to, count, expectedItemId: id(itemId), timeoutMs: MENU_MS }))?.state === 'SUCCEEDED';
	/** Shift-click: the game finds the place in the bag itself. */
	visit.quickMove = async (slot, itemId, count, wanted = menuId) => {
		const result = await visit.press('menu_click', { slot, button: 0, clickType: 'QUICK_MOVE', expectedItemId: id(itemId), expectedCount: count }, wanted);
		return result?.state === 'SUCCEEDED' && result.reasonCode !== 'MENU_INPUT_NO_CHANGE';
	};
	/** Shuts our screen, also once danger has latched. */
	visit.shut = async () => {
		if (visit.screen === null) return true;
		await beforeShut?.(visit);
		const open = await read();
		if (open?.menu.type === 'minecraft:inventory') { visit.screen = null; return true; }
		if ((await body.closeMenu(session(open?.menu ?? visit.screen)))?.state === 'SUCCEEDED') visit.screen = null;
		return visit.screen === null;
	};

	const inBag = (sample, itemId) => rowsOf(sample).filter((one) => one.itemId === itemId && one.slot !== null);
	let offRow = null;
	visit.worn = (row) => Object.hasOwn(ARMOUR_SLOT, row.name);
	/** A worn piece comes off first, never with danger near; a station takes only what is in the bag. Returns its bag row, or null; visit.off is what to put on again. */
	visit.takeOff = async (row) => {
		const before = await visit.unsafe(`before taking off the ${row.itemId}`);
		if (before === null || !await visit.quickMove(ARMOUR_SLOT[row.name], row.itemId, 1, 'minecraft:inventory')) return null;
		// A spare of the same kind may lie in the bag: ours is the one in a slot that held none.
		const had = new Set(inBag(before, row.itemId).map((one) => one.slot));
		visit.off = row;
		return offRow = inBag(await body.observe(), row.itemId).find((one) => !had.has(one.slot)) ?? null;
	};
	/** Puts it on again, also once danger has latched. */
	visit.putOn = async () => {
		const row = visit.off, piece = Object.keys(WORN).find((one) => row.itemId.endsWith(`_${one}`));
		const bag = inBag(await body.observe(), row.itemId), own = bag.find((one) => one.slot === offRow?.slot) ?? bag[0];
		if (own === undefined || (await body.wearAgain({ sourceSlot: own.slot, targetSlot: WORN[piece], expectedItemId: id(row.itemId) }))?.state !== 'SUCCEEDED') return false;
		visit.off = null;
		return true;
	};

	/** Stands the body within reach of a cell. */
	const walkTo = visit.walkTo = async (cell) => {
		let o = await body.observe(), at = bodyAt(o);
		if (at === null) return false;
		if (eyeDistance(at, cell) <= REACH) return true;
		const spot = { x: cell.x + 0.5, y: cell.y, z: cell.z + 0.5 };
		const near = ['navigate_to', { ...spot, tolerance: 2, sprint: false, timeoutMs: 30_000 }];
		const legs = Math.hypot(spot.x - at.x, spot.z - at.z) > NEAR ? [['travel_to', { ...spot, tolerance: 6, build: false, timeoutMs: 180_000 }], near] : [near];
		for (const [type, args] of legs) {
			const night = nightMoveStop(o, type, args, { openSky: body.openSky?.() ?? null });
			if (night !== null) { visit.stop = { code: 'NIGHT', why: `Waiting for morning: ${night}` }; return false; }
			await act(type, args);
			if (over()) return false;
			o = await body.observe();
			at = bodyAt(o);
			if (at !== null && eyeDistance(at, cell) <= REACH) return true;
		}
		return false;
	};
	/** The station to go to: the one the order names, then those in view, nearest first; ones given up on are out. */
	const seen = visit.seen = (o) => {
		const at = bodyAt(o);
		if (at === null) return null;
		const inView = (o.continuity?.rememberedSections ?? []).includes('blocks') ? [] : (o.blocks ?? []).filter((row) => kinds.includes(bare(row?.blockId)) && finite(row) && eyeDistance(at, row) <= STATION_VIEW)
			.sort((a, b) => eyeDistance(at, a) - eyeDistance(at, b));
		const cell = [...(finite(named) ? [named] : []), ...inView].find((one) => !passed.has(cellKey(one)));
		return cell === undefined ? null : { x: cell.x, y: cell.y, z: cell.z };
	};
	visit.giveUp = () => { if (visit.at !== null) passed.add(cellKey(visit.at)); };
	/** A carried one is set down beside the body. */
	const place = async () => {
		const o = await body.observe(), carried = kinds.find((one) => heldOf(o, one) > 0) ?? kind;
		const near = typeof body.blocksNear === 'function' ? await body.blocksNear() : [];
		for (const cell of placementCells({ ...o, blocks: [...near, ...(o.blocks ?? [])] }).slice(0, 8)) {
			const result = await act('place_block', { x: cell.x, y: cell.y, z: cell.z, face: cell.face, itemId: id(carried) });
			if (result?.state === 'SUCCEEDED') {
				placed.push({ kind: carried, x: cell.x, y: cell.y, z: cell.z, dimension: o.world?.dimension ?? null });
				step(`placed the ${name} at ${cellKey(cell)}`);
				return { x: cell.x, y: cell.y, z: cell.z };
			}
			if (over()) return null;
		}
		return null;
	};
	/** Stands the body at a station it has not given up on. Null once there (or over() holds), else why none can be used. */
	visit.approach = async () => {
		while (!over()) {
			const o = await body.observe();
			if (visit.at === null || passed.has(cellKey(visit.at))) visit.at = seen(o);
			if (visit.at === null) {
				if (!kinds.some((one) => heldOf(o, one) > 0)) return `No ${name} could be used${visit.lastWhy === null ? '' : `; last: ${visit.lastWhy}`}.`;
				visit.at = await place();
				if (over()) return null;
				if (visit.at === null) return `The carried ${name} found no place here (${visit.lastWhy ?? 'no free cell'}): stand on open ground.`;
			}
			step(`to the ${name} at ${cellKey(visit.at)}`);
			if (await walkTo(visit.at)) return null;
			if (over()) return null;
			visit.lastWhy ??= 'no way to it';
			visit.giveUp();
		}
		return null;
	};
	/** Opens the station the body stands at. Only one seen there is used: a cell the order names could by now hold anything. */
	visit.open = async () => {
		const o = await unsafe(`before opening the ${name}`);
		if (o === null) return false;
		const cell = visit.at, here = (rows) => rows.find((row) => row?.x === cell.x && row.y === cell.y && row.z === cell.z);
		const there = here(o.blocks ?? []) ?? here(typeof body.blocksNear === 'function' ? await body.blocksNear() : []);
		if (!kinds.includes(bare(there?.blockId))) { visit.lastWhy = `no ${name} seen at ${cellKey(cell)}${there ? ` (${bare(there.blockId)})` : ''}`; return false; }
		const hand = id(rowsOf(o).find((row) => row.slot !== null && row.slot === o.inventory?.selectedSlot)?.itemId ?? 'air');
		for (const face of facesToward(cell, bodyAt(o))) {
			const opened = await act('interact_block', { ...cell, face, hand: 'main', expectedItemId: hand });
			if (opened?.state === 'SUCCEEDED') {
				visit.screen = (await read())?.menu ?? null;
				return visit.screen?.type === menuId;
			}
			if (opened?.reasonCode !== 'TARGET_OBSTRUCTED' || over()) return false;
		}
		return false;
	};
	/**
	 * Our own station comes along again when a pickaxe is there to break it; without one it would be lost. obtain's own
	 * cleanup does the breaking. Returns what to add to the answer.
	 */
	visit.pickUp = async (obtain) => {
		const ours = () => placed.some((station) => kinds.includes(station.kind));
		if (!ours()) return '';
		// The ledger forgets a station out of walking reach, so a stopped order says where its own one stands.
		if (over()) return ` The ${name} still stands at ${placed.filter((station) => kinds.includes(station.kind)).map(cellKey).join(' and ')}.`;
		const pickaxe = rowsOf(await body.observe()).find((row) => row.itemId.endsWith('_pickaxe'));
		const cleaned = pickaxe === undefined ? null : await obtain(pickaxe.itemId, 1, Math.max(30_000, left()));
		if (cleaned?.running) visit.running = cleaned.running;
		return ours() ? ` The ${name} stands at ${cellKey(visit.at)}${pickaxe === undefined ? ': no pickaxe to take it along' : ''}.` : '';
	};
	return visit;
}
