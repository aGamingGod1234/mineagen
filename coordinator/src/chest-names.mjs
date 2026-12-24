// "The chest called Storage": which chest that is. A chest is called what the sign on it, over it or beside it says, else the
// name an anvil gave it, which shows only on its open screen. What was read is kept with the chest ledger (chest-orders.mjs).
import { hostileOn } from './obtain-runner.mjs';

const CONTAINER = /(^|_)(chest|barrel|shulker_box)$/;
// Opened only to read their own name: a trapped chest gives a redstone signal.
const PLAIN = /^(chest|barrel)$/;
const SIGN = /_sign$/;
const DOOR = /^(?!iron_)[a-z_]+_door$/;
const FACING = Object.freeze({ north: [0, -1], south: [0, 1], west: [-1, 0], east: [1, 0] });
/** How far round the body a named chest is looked for; one whose name is already known may stand farther off. */
export const NAME_SEARCH = 48;
const KNOWN_SEARCH = 160;
const DOOR_SEARCH = 24;
const MAX_DOORS = 6;
const MAX_OPENED = 12;
const HOUSE = 8;
const KEPT_LABELS = 128;
// Words people put round the name: "my Storage chest" is called Storage.
const FILLER = new Set(['the', 'my', 'our', 'your', 'a', 'an', 'chest', 'chests', 'box', 'barrel', 'called', 'named', 'labelled', 'labeled', 's']);

const bare = (value) => String(value ?? '').replace(/^minecraft:/, '');
const cellText = (row) => `${row.x},${row.y},${row.z}`;
const finite = (row) => [row?.x, row?.y, row?.z].every(Number.isFinite);
const bodyAt = (o) => [o?.position, o?.player].find(finite) ?? null;
const labelKey = (dimension, cell) => `${dimension}|${cellText(cell)}`;

/** The words of a name that count: no case, marks, plural s or filler. */
export function nameWords(text) {
	const all = String(text ?? '').normalize('NFKC').toLowerCase().split(/[^\p{L}\p{N}]+/u).filter(Boolean);
	const kept = all.filter((word) => !FILLER.has(word));
	return (kept.length > 0 ? kept : all).map((word) => (word.length > 3 && word.endsWith('s') && !word.endsWith('ss') ? word.slice(0, -1) : word));
}

/** 2: that is its name; 1: its label holds every asked word; 0: another chest. Nothing is guessed from a near miss. */
export function nameRank(wanted, label) {
	const want = nameWords(wanted), has = nameWords(label);
	if (want.length === 0 || has.length === 0) return 0;
	return want.join(' ') === has.join(' ') ? 2 : want.every((word) => has.includes(word)) ? 1 : 0;
}

/** The chests of `chests` a sign speaks of: the one it hangs on, else under it, else at the block it hangs on, else beside it. */
export function signedChests(sign, chests) {
	const at = new Map(chests.map((row) => [cellText(row), row]));
	const pick = (...cells) => cells.map(([x, y, z]) => at.get(`${sign.x + x},${sign.y + y},${sign.z + z}`)).filter(Boolean);
	const [fx, fz] = /_wall_(hanging_)?sign$/.test(bare(sign.blockId)) ? FACING[sign.state?.facing] ?? [0, 0] : [0, 0];
	const hung = fx !== 0 || fz !== 0;
	const rows = [hung ? pick([-fx, 0, -fz]) : [], pick([0, -1, 0]), pick([0, -2, 0]), pick([0, 1, 0]),
		hung ? pick([-fx, -1, -fz], [-fx, 1, -fz]) : [], pick([1, 0, 0], [-1, 0, 0], [0, 0, 1], [0, 0, -1])].find((found) => found.length > 0) ?? [];
	return [...new Set(rows.flatMap((row) => [row, otherHalf(row, chests)]).filter(Boolean))];
}

/** The other half of a double chest, or null. */
export function otherHalf(chest, chests) {
	if (!['left', 'right'].includes(chest.state?.type)) return null;
	return chests.find((row) => row.blockId === chest.blockId && row.y === chest.y && Math.abs(row.x - chest.x) + Math.abs(row.z - chest.z) === 1
		&& row.state?.facing === chest.state.facing && row.state?.type === (chest.state.type === 'left' ? 'right' : 'left')) ?? null;
}

/** What each chest is called, by `dimension|x,y,z`: { text, by: 'sign'|'name' }. Lives as long as the chest ledger. */
export const chestLabels = (ledger) => (ledger.labels ??= new Map());
export const labelOf = (ledger, chest) => chestLabels(ledger).get(labelKey(chest.dimension, chest)) ?? null;

/**
 * Finds the chests called `name`. deps: { body, ledger, walk, goTo, over, left, step, openForName }, all from the chest order;
 * openForName(cell) opens a chest, reads and closes it, and gives its anvil name ('' for none, null when it did not open).
 * The answer is a search: find() gives { chests, choices }, the chests of that name, or none and what the chests met are
 * called; find(tried) then looks for another of the same name among the chests already met, opening none.
 */
export async function namedChestSearch(name, { body, ledger, goTo, walk, over, left, step, openForName }) {
	const labels = chestLabels(ledger);
	const first = await body.observe();
	const dimension = first.world?.dimension ?? 'minecraft:overworld';
	const home = bodyAt(first);
	const met = new Map(), read = new Set(), opened = new Set(), doors = new Set();
	let turned = false;
	const going = () => !over() && left() > 0;
	const away = (row, at) => Math.hypot(row.x + 0.5 - at.x, row.y - at.y, row.z + 0.5 - at.z);
	const meet = (rows) => { for (const row of rows) {
		const id = bare(row.blockId ?? row.id);
		if (finite(row) && CONTAINER.test(id) && id !== 'ender_chest' && (row.dimension ?? dimension) === dimension) met.set(cellText(row), { ...met.get(cellText(row)), x: row.x, y: row.y, z: row.z, dimension, id });
	} };
	const seen = (o) => [...(o.seenResources ?? []).filter((row) => row.kind === undefined || row.kind === 'container' || row.kind === 'block'), ...(o.blocks ?? []), ...(o.nearbyContainers ?? [])];
	const label = (cell, text, by) => { labels.set(labelKey(dimension, cell), { text, by }); if (labels.size > KEPT_LABELS) labels.delete(labels.keys().next().value); };
	const called = (rank) => [...met.values()].filter((row) => nameRank(name, labelOf(ledger, row)?.text) === rank);

	/** Reads every sign in reach of the chest the body stands at, for all the chests round it. */
	const readSigns = async (cell) => {
		const chestsHere = new Set();
		for (const front of [false, true]) {
			if (front) {
				// The text is on the side people open it from.
				const facing = FACING[met.get(cellText(cell))?.facing];
				const at = bodyAt(await body.observe());
				if (facing === undefined || at === null || (at.x - cell.x - 0.5) * facing[0] + (at.z - cell.z - 0.5) * facing[1] > 0.7) break;
				await walk('navigate_to', { x: cell.x + 0.5 + 1.5 * facing[0], y: cell.y, z: cell.z + 0.5 + 1.5 * facing[1], tolerance: 0.8, sprint: false }, 10_000);
			}
			if (!going()) return;
			await body.act('look_at', { x: cell.x + 0.5, y: cell.y + 0.5, z: cell.z + 0.5 });
			const rows = (await body.blocksNear()).map((row) => ({ ...row, blockId: bare(row.blockId) }));
			const chests = rows.filter((row) => CONTAINER.test(row.blockId));
			meet(chests);
			for (const row of chests) if (row.state?.facing) met.get(cellText(row)).facing = row.state.facing;
			for (const sign of rows.filter((row) => SIGN.test(row.blockId))) {
				const owners = signedChests(sign, chests).filter((row) => !chestsHere.has(cellText(row)));
				if (owners.length === 0 || !going()) continue;
				await body.act('look_at', { x: sign.x + 0.5, y: sign.y + 0.5, z: sign.z + 0.5 });
				const text = (await body.sign(sign))?.join(' ').replace(/\s+/g, ' ').trim() ?? '';
				if (text === '') continue;
				for (const row of owners) { label(row, text, 'sign'); chestsHere.add(cellText(row)); read.add(cellText(row)); }
			}
			if (chestsHere.has(cellText(cell))) break;
		}
		// Its sign is gone: what it was called no longer holds.
		if (!chestsHere.has(cellText(cell)) && labels.get(labelKey(dimension, cell))?.by === 'sign') labels.delete(labelKey(dimension, cell));
	};

	/** Goes in through the nearest door not tried yet and looks round; false when there is none. */
	const throughADoor = async (o) => {
		const at = bodyAt(o);
		const door = [...seen(o), ...(await body.blocksNear())].filter((row) => finite(row) && DOOR.test(bare(row.blockId ?? row.id)) && (row.dimension ?? dimension) === dimension
			&& row.state?.half !== 'upper' && away(row, home) <= DOOR_SEARCH && ![...doors].some((one) => Math.hypot(one.x - row.x, one.z - row.z) < 0.5 && Math.abs(one.y - row.y) <= 1))
			.sort((a, b) => away(a, at) - away(b, at))[0];
		if (door === undefined || doors.size >= MAX_DOORS) return false;
		const cell = { x: door.x, y: door.y, z: door.z };
		doors.add(cell);
		step(`look for a chest called ${name} through the door at ${cellText(cell)}`);
		const near = await walk('navigate_to', { x: cell.x + 0.5, y: cell.y, z: cell.z + 0.5, tolerance: 2, sprint: false }, 20_000);
		if (!going() || near?.state !== 'SUCCEEDED') return true;
		const danger = async () => { const now = await body.observe(); const mob = hostileOn({ ...now, entities: (now.entities ?? []).filter((row) => !finite(row) || Math.hypot(row.x - cell.x - 0.5, row.z - cell.z - 0.5) <= HOUSE) }); if (mob !== null) step(`not going in: ${mob}`); return mob !== null; };
		if (await danger()) return true;
		await body.act('set_door', { ...cell, open: true });
		const shut = () => body.act('set_door', { ...cell, open: false });
		if (await danger()) { await shut(); return true; }
		const known = met.size;
		await walk('navigate_to', { x: cell.x + 0.5, y: cell.y, z: cell.z + 0.5, tolerance: 0.6, sprint: false }, 10_000);
		if (!going()) return true;
		await body.look?.({ pitch: 15, untilSeen: () => null });
		meet(seen(await body.observe()));
		if (met.size === known && going()) await shut();
		return true;
	};

	const find = async (tried = null) => { while (going()) {
		const o = await body.observe(), at = bodyAt(o);
		if (at === null) break;
		meet(seen(o));
		for (const [key, row] of labels) {
			const [where, x, y, z] = [key.split('|')[0], ...key.split('|')[1].split(',').map(Number)];
			if (where === dimension && nameRank(name, row.text) === 2 && away({ x, y, z }, at) <= KNOWN_SEARCH && !met.has(cellText({ x, y, z }))) met.set(cellText({ x, y, z }), { x, y, z, dimension, id: 'chest' });
		}
		// Read again on this order: a sign may have been changed since.
		const sure = called(2).filter((row) => read.has(cellText(row)) && tried?.has(cellText(row)) !== true);
		if (sure.length > 0) return { chests: sure, choices: [] };
		const rank = (row) => (nameRank(name, labelOf(ledger, row)?.text) > 0 ? 0 : 1);
		const next = [...met.values()].filter((row) => !read.has(cellText(row)) && (rank(row) === 0 || away(row, at) <= NAME_SEARCH)).sort((a, b) => rank(a) - rank(b) || away(a, at) - away(b, at))[0];
		if (next !== undefined) {
			read.add(cellText(next));
			step(`read what the ${next.id} at ${cellText(next)} is called`);
			if (await goTo(next)) await readSigns(next);
			continue;
		}
		if (tried !== null) break;
		if (!turned) { turned = true; step(`look round for a chest called ${name}`); await body.look?.({ pitch: 15, untilSeen: () => null }); continue; }
		// One whose label holds the words among others ("Storage 2") serves when no chest is called just that.
		const close = called(1).filter((row) => read.has(cellText(row)));
		if (new Set(close.map((row) => labelOf(ledger, row).text)).size === 1) return { chests: close, choices: [] };
		if (close.length > 0) return { chests: [], several: true, choices: close };
		const unnamed = [...met.values()].filter((row) => PLAIN.test(row.id) && !opened.has(cellText(row)) && labelOf(ledger, row)?.by !== 'sign' && away(row, at) <= NAME_SEARCH)
			.sort((a, b) => away(a, at) - away(b, at))[0];
		if (unnamed !== undefined && opened.size < MAX_OPENED) {
			opened.add(cellText(unnamed));
			step(`open the ${unnamed.id} at ${cellText(unnamed)} to read its name`);
			const text = await openForName(unnamed);
			if (text) label(unnamed, text, 'name'); else if (text === '') labels.delete(labelKey(dimension, unnamed));
			continue;
		}
		if (!(await throughADoor(o))) break;
	}
	return { chests: [], choices: [...met.values()].filter((row) => labelOf(ledger, row) !== null) }; };
	return find;
}
