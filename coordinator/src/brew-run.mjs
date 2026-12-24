// brew: make up to three bottles of one potion, as a player does: fill bottles with water, stand at a brewing stand, lay
// bottles, blaze powder and the ingredients in one after the other, wait each brew out, take the potions along.
// The way to a potion is read from the game's own recipes (config/howto-index.json). What is held, made or found is used;
// anything the bot has no way to get is named before the first step. do_step brew, which exists with skills.brew on.
import { howtoIndex } from './howto.mjs';
import { pageRows } from './loot-step.mjs';
import { heldCounts, planObtain } from './obtain-plan.mjs';
import { seenIds } from './obtain-runner.mjs';
import { bare, bodyAt, cellKey, eyeDistance, heldOf, id, REACH, rowsOf, stationVisit } from './station-visit.mjs';

export const BREW_DEFAULT_TIMEOUT_MS = 420_000;
export const BREW_MIN_TIMEOUT_MS = 60_000;
export const BREW_MAX_TIMEOUT_MS = 1_200_000;
export const BREW_MOST = 3;
const MENU = 'minecraft:brewing_stand';
const STAND = 'brewing_stand';
const INGREDIENT_SLOT = 3, FUEL_SLOT = 4;
const POWDER = 'blaze_powder';
// One brew takes 400 ticks (20 s); the rest is for a slow server.
const BREW_MS = 30_000;
const LOOK_MS = 2_000;
const STAND_MS = 90_000;
const WATER_VIEW = 48;
const FILL_TRIES = 4;
/** Where a player gets what no plan of ours reaches. */
const SOURCES = { water: 'there is no water in the Nether, fill bottles before', nether_wart: 'nether wart grows by the stairs of a Nether fortress', blaze_powder: 'blaze powder comes from the rods of blazes in a Nether fortress', brewing_stand: 'a brewing stand takes 1 blaze rod and 3 cobblestone',
	magma_cream: 'magma cream is a slime ball and blaze powder, or drops from magma cubes', ghast_tear: 'ghasts drop their tears', rabbit_foot: 'rabbits drop a foot now and then', phantom_membrane: 'phantoms drop membranes' };

/** A bag slot's place on the brewing screen: five of its own, then the 27 of the bag, then the hotbar. */
export const brewSlot = (slot) => (slot < 9 ? slot + 32 : slot - 4);
const PLAIN = { water: 'Water Bottle', awkward: 'Awkward Potion', mundane: 'Mundane Potion', thick: 'Thick Potion', turtle_master: 'Potion of the Turtle Master' };
const words = (kind) => kind.split('_').map((word) => word[0].toUpperCase() + word.slice(1)).join(' ');
/** The name the game shows for a kind of potion; the longer and the stronger ones carry the plain one's name. */
export const potionName = (kind) => { const base = kind.replace(/^(long|strong)_/, ''); return PLAIN[base] ?? `Potion of ${words(base)}`; };

/** The potion a request names ("fire resistance", "Potion of Swiftness II"), as the recipes' own word, or null. */
export function potionKind(text, index = howtoIndex()) {
	let kind = String(text ?? '').trim().toLowerCase().replace(/^minecraft:/, '').replace(/[\s-]+/g, '_').replace(/^potion[:_](of_)?(the_)?/, '').replace(/_potions?$/, '');
	kind = kind.replace(/^extended_/, 'long_').replace(/_ii$/, '').replace(/^(?=.)/, /_ii$/.test(kind) ? 'strong_' : '');
	return kind !== 'water' && index.recipes[`potion:${kind}`] ? kind : null;
}

/** Every way from a water bottle to a potion: [{ stages: ['water', ..., kind], ingredients: [...] }], shortest first. */
export function brewWays(kind, index = howtoIndex(), seen = []) {
	if (kind === 'water') return [{ stages: ['water'], ingredients: [] }];
	if (seen.includes(kind) || seen.length > 6) return [];
	return (index.recipes[`potion:${kind}`] ?? []).flatMap(([, , parts]) => {
		const from = parts.find(([part]) => part.startsWith('potion:'))?.[0].slice(7), ingredient = parts.find(([part]) => !part.startsWith('potion:'))?.[0];
		return from === undefined || ingredient === undefined ? [] : brewWays(from, index, [...seen, kind]).map((way) => ({ stages: [...way.stages, kind], ingredients: [...way.ingredients, ingredient] }));
	}).sort((a, b) => a.ingredients.length - b.ingredients.length);
}

// From how many seconds on an effect is the long potion's: 8:00 against 3:00 for most, less for these.
const LONG_FROM = { poison: 60, regeneration: 60, slowness: 180, weakness: 180, slow_falling: 180, turtle_master: 30 };
/** Whether a bottle with this tooltip is a potion of this kind: a long or strong one carries the plain one's name, its effect line differs. */
export function isKind(kind, tooltip = []) {
	if (tooltip[0] !== potionName(kind)) return false;
	const base = kind.replace(/^(long|strong)_/, ''), effect = String(tooltip[1] ?? ''), [, minutes, seconds] = /\((\d+):(\d+)\)/.exec(effect) ?? [];
	const variant = (base === 'turtle_master' ? / VI\b/ : / (II|IV)\b/).test(effect) ? 'strong_' : minutes !== undefined && Number(minutes) * 60 + Number(seconds) >= (LONG_FROM[base] ?? 300) ? 'long_' : '';
	return kind === variant + base;
}
/** How far along a way a bottle with this tooltip is; -1 when it is not of it. */
const stageOf = (way, tooltip) => way.stages.findIndex((stage) => isKind(stage, tooltip));
const nameOf = (row) => (bare(row?.itemId) === 'potion' ? String(row.tooltip?.[0] ?? '') : '');
// What a hotbar slot gives up for the bottles only when there is nothing else in it to give.
const GEAR = /_(sword|axe|pickaxe|shovel|hoe|spear)$|^(bow|crossbow|trident|mace|shield)$|bucket$/;
const listed = (items) => { const counts = new Map(); for (const item of items) counts.set(item, (counts.get(item) ?? 0) + 1); return counts; };

/**
 * brew: { potion, x?, y?, z?: a stand it knows }; count: bottles, 1 to 3.
 * obtain(item, count, timeoutMs) fetches or crafts; placed is the ledger of stations to pick up again, brewing the one
 * of stands an order of this bot left bottles in ({ x, y, z, dimension, worldId, slots, kinds }); names() reads the
 * tooltip of every item in the bag, Map slot -> lines. Returns { state, reasonCode, potion, brewed, message }.
 */
export async function runBrew({ brew, count = BREW_MOST, timeoutMs = BREW_DEFAULT_TIMEOUT_MS }, body, { now = Date.now, obtain, placed = [], brewing = [], names = async () => new Map(), index = howtoIndex() } = {}) {
	const potion = brew.potion, wanted = Math.min(BREW_MOST, Math.max(1, count));
	const visit = stationVisit({ kind: STAND, menuId: MENU, named: brew, placed }, body, { now, deadline: now() + timeoutMs });
	const { over, left, step, act } = visit;
	// lit: whether the stand's fire burns; null while only an unopened one is in view.
	let brewed = 0, way = null, inside = null, lit = null;
	const end = (state, reasonCode, message, extra = {}) => ({ state, reasonCode, item: `potion:${potion}`, potion: potionName(potion), brewed, ...extra, message,
		...(visit.running === null ? {} : { running: visit.running }) });
	// inside: our bottles in a stand, { at: that stand, slots, stage, cooking: whether the next ingredient went in }.
	const where = () => (inside === null ? '' : ` ${inside.slots.length} x ${potionName(way.stages[inside.stage])} in the brewing stand at ${cellKey(inside.at)}: ask again to go on with them.`);
	const place = (o) => ({ dimension: o.world?.dimension ?? null, worldId: o.world?.worldId ?? null });
	const ours = (o, at = visit.at) => brewing.findIndex((row) => at !== null && cellKey(row) === cellKey(at) && row.dimension === place(o).dimension && row.worldId === place(o).worldId);
	const forget = (o, at) => { const known = ours(o, at); if (known >= 0) brewing.splice(known, 1); };
	const halted = () => { const stop = visit.halted(); return end(stop.state, stop.reasonCode ?? 'BREW_TIMED_OUT', `${stop.why}; ${brewed} of ${wanted} brewed.${where()}`); };
	const fetched = async (item, n) => {
		const got = await obtain(item, n, Math.max(30_000, left() - STAND_MS));
		return got?.state === 'SUCCEEDED' || heldOf(await body.observe(), item) >= n ? null
			: end(got?.state ?? 'FAILED', got?.reasonCode ?? 'NO_INGREDIENT', `No ${item.replaceAll('_', ' ')}: ${got?.message ?? 'none was found'}`, got?.running ? { running: got.running } : {});
	};
	/** Bag bottles by stage of the way: [[slot...] per stage]. */
	const bottles = async () => {
		const called = await names(), rows = way.stages.map(() => []);
		for (const row of rowsOf(await body.observe())) {
			const stage = row.itemId === 'potion' && row.slot !== null ? stageOf(way, called.get(row.slot)) : -1;
			if (stage >= 0) rows[stage].push(row.slot);
		}
		return rows;
	};

	/** Fills empty bottles at the nearest water source, looking for one when none is in view. */
	const fill = async (short) => {
		const held = rowsOf(await body.observe()).find((row) => row.name === 'mainhand')?.itemId;
		let swapped = null;
		try { return await fillAll(short, (one) => { swapped ??= one; }); }
		finally {
			// Back as it was: a fight looks for its weapon in the hotbar.
			if (swapped !== null && rowsOf(await body.observe()).some((row) => row.slot === swapped.slot && row.itemId === swapped.itemId)) await act('select_tool', { sourceSlot: swapped.slot, hotbarSlot: swapped.into, expectedItemId: id(swapped.itemId), minRemainingDurability: 0 });
			else if (held !== undefined) await act('select_item', { itemId: id(held) });
		}
	};
	const fillAll = async (short, displaced) => {
		const failed = new Set();
		let done = 0, looked = false;
		while (done < short && failed.size < FILL_TRIES) {
			if (over()) return halted();
			const o = await body.observe(), at = bodyAt(o);
			const near = typeof body.blocksNear === 'function' ? await body.blocksNear() : [];
			const source = [...near, ...(o.blocks ?? [])].filter((row) => row?.blockId === 'minecraft:water' && String(row.state?.level) === '0' && !failed.has(cellKey(row)))
				.map((row) => ({ x: row.x, y: row.y, z: row.z, d: eyeDistance(at, row) })).filter((row) => row.d <= WATER_VIEW).sort((a, b) => a.d - b.d)[0];
			if (source === undefined) {
				if (looked || typeof body.search !== 'function') break;
				looked = true;
				step('find water to fill the bottles');
				await body.search({ block: 'minecraft:water' }, { timeoutMs: Math.min(180_000, Math.max(1_000, left() - STAND_MS)) });
				continue;
			}
			if (!await visit.walkTo(source)) { if (over()) return halted(); visit.lastWhy ??= 'no way to the water'; failed.add(cellKey(source)); continue; }
			const here = await visit.unsafe('before filling the bottles');
			if (here === null) return halted();
			const empty = rowsOf(here).find((row) => row.itemId === 'glass_bottle' && row.slot !== null);
			if (empty === undefined) break;
			const selected = here.inventory?.selectedSlot;
			if (empty.slot >= 9) {
				const bar = new Map(rowsOf(here).filter((row) => row.slot !== null && row.slot < 9).map((row) => [row.slot, row.itemId])), slots = [0, 1, 2, 3, 4, 5, 6, 7, 8];
				const into = slots.find((slot) => !bar.has(slot)) ?? slots.find((slot) => !GEAR.test(bar.get(slot))) ?? selected ?? 0;
				if (GEAR.test(bar.get(into) ?? '')) displaced({ slot: empty.slot, into, itemId: bar.get(into) });
				await act('select_tool', { sourceSlot: empty.slot, hotbarSlot: into, expectedItemId: id('glass_bottle'), minRemainingDurability: 0 });
			}
			else if (empty.slot !== selected) await act('select_item', { itemId: id('glass_bottle') });
			const before = heldOf(here, 'glass_bottle');
			await act('use_item', { durationMs: 1000, mode: 'once', expectedItemId: id('glass_bottle'), aimX: source.x + 0.5, aimY: source.y + 0.5, aimZ: source.z + 0.5 });
			if (heldOf(await body.observe(), 'glass_bottle') < before) { done += 1; step(`filled ${done} of ${short} bottle(s)`); }
			else failed.add(cellKey(source));
		}
		if (over()) return halted();
		return done >= short ? null : end('FAILED', 'NO_WATER', `Filled ${done} of ${short} bottles: ${visit.lastWhy ?? 'no water source to be found'}.`);
	};

	const page = async () => { const open = await visit.read(); return open?.menu.type === MENU ? { menu: open.menu, rows: [0, 1, 2, 3, 4].map((slot) => { const row = pageRows(open.page).find((one) => one.slot === slot); return row?.count > 0 && bare(row.itemId) !== 'air' ? row : null; }) } : null; };
	/** Waits, watching the body, until the brew that runs is over. */
	const wait = async (until) => {
		for (const began = now(); now() - began < BREW_MS;) {
			if (over() || await visit.unsafe('while the potions brew') === null) return null;
			const open = await page();
			if (open === null) { visit.lastWhy = 'the screen closed'; return null; }
			if (until(open)) return open;
			await act('wait', { durationMs: Math.min(LOOK_MS, Math.max(100, left())) });
		}
		return null;
	};
	const potionRows = (open) => open.rows.slice(0, 3).filter((row) => row !== null);

	const o = await body.observe();
	const held = heldCounts(o);
	const inView = visit.seen(o);
	visit.at = inView;
	// The way that lacks least, by what is held; then the shorter one.
	const lacking = (one) => [...listed(one.ingredients)].filter(([item, n]) => (held.get(item) ?? 0) < n);
	way = brewWays(potion, index).sort((a, b) => lacking(a).length - lacking(b).length)[0];
	if (way === undefined) return end('FAILED', 'NO_INGREDIENT', `No way to brew ${potionName(potion)} from water.`);
	const last = way.stages.length - 1;
	/** What the brewing from one stage on takes that is not in the bag, in the order to get it: [[item, how many it must hold]]. */
	const needs = (from, empties, counts) => {
		const stand = inView === null && (counts.get(STAND) ?? 0) === 0 ? [[STAND, 1]] : [];
		const parts = [...listed(way.ingredients.slice(from))];
		// Powder for the fire comes on top of powder that is an ingredient.
		const powder = (parts.find(([item]) => item === POWDER)?.[1] ?? 0) + (lit === false ? 1 : 0);
		return [...stand, ...parts.filter(([item]) => item !== POWDER), ...(powder > 0 ? [[POWDER, powder]] : []), ...(empties > 0 ? [['glass_bottle', empties]] : [])]
			.filter(([item, n]) => (counts.get(item) ?? 0) < n);
	};
	/** The bottles to work on: the ones furthest along of which there are enough, else water, filled up from empty ones. */
	const start = async () => {
		const rows = await bottles();
		for (let stage = last - 1; stage > 0; stage--) if (rows[stage].length >= wanted) return { stage, slots: rows[stage].slice(0, wanted), short: 0 };
		return { stage: 0, slots: rows[0].slice(0, wanted), short: wanted - Math.min(wanted, rows[0].length) };
	};
	/** The ending when something is missing that no plan of ours reaches, said before any walk for it; else null. */
	const beyond = (stage, short, sample) => {
		const counts = heldCounts(sample), missing = needs(stage, short, counts), dry = short > 0 && sample.world?.dimension === 'minecraft:the_nether';
		if (missing.length === 0 && !dry) return null;
		// One plan for all of it, so a powder is not counted twice.
		const [first, ...also] = missing.map(([item, n]) => ({ ids: [item], count: n }));
		const out = first === undefined ? [] : [...planObtain({ ...first, also }, { held: counts, seen: seenIds(sample), index, dimension: sample.world?.dimension }).unreachable ?? []].map(bare);
		if (dry) out.push('water');
		const say = (item) => item.replaceAll('_', ' ');
		return out.length === 0 ? null : end('FAILED', 'NO_INGREDIENT', `Cannot brew ${potionName(potion)}: missing ${[...missing.map(([item, n]) => `${n - (counts.get(item) ?? 0)} ${say(item)}`), ...(dry ? [`water in ${short} bottle(s)`] : [])].join(', ')}. No way to get ${out.map(say).join(', ')} from here: ${
			out.map((item) => SOURCES[item]).filter(Boolean).join('; ') || 'bring it'}.`, { missing: missing.map(([item]) => item) });
	};
	let from = await start();
	// With a stand in view that is looked at first: bottles of a stopped order may wait in it, and its fire may still burn.
	if (inView === null) {
		lit = false;
		const cannot = beyond(from.stage, from.short, o);
		if (cannot !== null) return cannot;
	}

	const approach = async () => { const why = await visit.approach(); return why !== null ? end('FAILED', 'NO_STAND', why) : over() ? halted() : null; };
	const stand = async () => {
		while (true) {
			const away = await approach();
			if (away !== null) return away;
			// Fetching and setting the stand down move things about in the bag; the bottles are looked up here, while its own screen is up.
			from = await start();
			if (await visit.open()) return null;
			if (over()) return halted();
			if (!await visit.shut()) return end('FAILED', 'NOT_BREWED', 'Another screen stayed open.');
			visit.giveUp();
		}
	};
	/** What lies in the open stand: null when it is empty, how far our own bottles are, else 'busy': somebody else's are theirs. */
	const lying = (open, own) => {
		const rows = potionRows(open), waiting = open.rows[INGREDIENT_SLOT];
		if (rows.length === 0) return waiting === null ? null : 'busy';
		const stages = new Set(rows.map((row) => stageOf(way, row.tooltip)));
		const [stage] = stages;
		return own === undefined || rows.map((row) => row.slot).join() !== own.slots.join() || stages.size !== 1 || stage < 0 || !own.kinds.includes(way.stages[stage])
			|| waiting !== null && bare(waiting.itemId) !== way.ingredients[stage] ? 'busy' : stage;
	};

	const busy = (open) => end('FAILED', 'STAND_BUSY', `The brewing stand at ${cellKey(visit.at)} holds something else (${open.rows.filter(Boolean).map((row) => nameOf(row) || bare(row.itemId)).join(', ')}): empty it or name another.${where()}`);
	const work = async () => {
		let stage = null, own;
		if (inView !== null) {
			const away = await stand();
			if (away !== null) return away;
			const here = await body.observe();
			own = brewing[ours(here)];
			// Only our own brew is waited out; a stand somebody else uses is said to be busy at once.
			const open = own === undefined ? await page() : await wait((one) => !(one.menu.details?.brewingTicks > 0));
			if (open === null) return over() ? halted() : end('FAILED', 'NOT_BREWED', `The brewing stand could not be read (${visit.lastWhy ?? 'it brews without end'}).`);
			const there = lying(open, own);
			if (there === 'busy') return busy(open);
			// Only now is it known what became of our bottles; an order that ended before this look still remembers them.
			forget(here, visit.at);
			stage = there;
			lit = open.menu.details?.fuel > 0 || open.rows[FUEL_SLOT] !== null;
			if (stage !== null) inside = { at: visit.at, slots: own.slots, stage, cooking: false };
		}
		const goOn = stage !== null, short = goOn ? 0 : from.short, sample = await body.observe();
		const cannot = beyond(goOn ? stage : from.stage, short, sample);
		if (cannot !== null) { cannot.message += where(); return cannot; }
		const errands = needs(goOn ? stage : from.stage, short, heldCounts(sample));
		if (errands.length > 0 || short > 0) {
			if (!await visit.shut()) return end('FAILED', 'NOT_BREWED', 'The stand stayed open.');
			for (const [item, n] of errands) {
				const failed = await fetched(item, n);
				if (failed !== null) return failed;
				if (over()) return halted();
			}
			if (short > 0) {
				const dry = await fill(short);
				if (dry !== null) return dry;
			}
		}
		if (visit.screen === null) {
			const away = await stand();
			if (away !== null) return away;
		}
		let open = await page();
		if (open === null) return over() ? halted() : end('FAILED', 'NOT_BREWED', `The brewing stand could not be read (${visit.lastWhy ?? 'the screen closed'}).`);
		// Somebody may have used the stand meanwhile, or this is another one than the one looked at first.
		const still = lying(open, goOn && cellKey(inside.at) === cellKey(visit.at) ? own : undefined);
		// Taken out by somebody meanwhile: there is nothing of ours to come back to.
		if (still === null && inside !== null && cellKey(inside.at) === cellKey(visit.at)) inside = null;
		if (still !== stage) return still === null ? end('FAILED', 'NOT_BREWED', `The stand at ${cellKey(visit.at)} is empty.${where()}`) : busy(open);
		if (!goOn) {
			if (from.short > 0) return end('FAILED', 'NO_BOTTLES', `${from.slots.length} of ${wanted} bottles are still in the bag at the stand.`);
			stage = from.stage;
			for (const [n, slot] of from.slots.entries()) {
				if (!await visit.move(brewSlot(slot), n, 1, 'potion')) return over() ? halted() : end('FAILED', 'NOT_BREWED', `A bottle did not go into the stand (${visit.lastWhy ?? 'no answer'}).${where()}`);
				inside = { at: visit.at, slots: [...inside?.slots ?? [], n], stage, cooking: false };
			}
			open = await page();
			if (open === null || potionRows(open).length === 0) return over() ? halted() : end('FAILED', 'NO_BOTTLES', 'No water bottle went into the stand.');
		}
		// The ingredient of this step may have been in the stand already; what the way still takes was fetched above.
		const n = potionRows(open).length;
		inside = { at: visit.at, slots: potionRows(open).map((row) => row.slot), stage, cooking: false };
		for (; stage < last; stage++) {
			const ingredient = way.ingredients[stage];
			step(`brew ${n} x ${potionName(way.stages[stage + 1])} with ${ingredient}`);
			const put = async (item, slot) => {
				const row = rowsOf(await body.observe()).find((one) => one.itemId === item && one.slot !== null);
				return row !== undefined && await visit.move(brewSlot(row.slot), slot, 1, item);
			};
			if (open.rows[INGREDIENT_SLOT] === null && !await put(ingredient, INGREDIENT_SLOT)) return over() ? halted() : end('FAILED', 'NO_INGREDIENT', `No ${ingredient.replaceAll('_', ' ')} went into the stand (${visit.lastWhy ?? 'none held'}).${where()}`);
			if (!(open.menu.details?.fuel > 0) && open.rows[FUEL_SLOT] === null && !await put(POWDER, FUEL_SLOT)) return over() ? halted() : end('FAILED', 'NO_FUEL', `The stand has no fire and no blaze powder is held.${where()}`);
			const before = potionRows(open).map((row) => row.fingerprint).join();
			inside.cooking = true;
			open = await wait((one) => one.rows[INGREDIENT_SLOT] === null && !(one.menu.details?.brewingTicks > 0) && potionRows(one).map((row) => row.fingerprint).join() !== before);
			if (open === null) return over() ? halted() : end('FAILED', 'NOT_BREWED', `The brew with ${ingredient} did not end (${visit.lastWhy ?? 'the potions did not change'}).${where()}`);
			inside = { ...inside, stage: stage + 1, cooking: false };
		}
		const name = nameOf(potionRows(open)[0]);
		for (const row of potionRows(open)) {
			if (await visit.quickMove(row.slot, 'potion', 1)) { brewed += 1; const rest = inside.slots.filter((slot) => slot !== row.slot); inside = rest.length > 0 ? { ...inside, slots: rest } : null; continue; }
			if (over()) return halted();
			return end('FAILED', 'NOT_BREWED', `The potions are done, but ${brewed} of ${n} came along: no room in the bag?${where()}`);
		}
		inside = null;
		return end('SUCCEEDED', 'BREWED', `Brewed ${brewed} x ${name}${brewed < wanted ? ` (${wanted} asked; the bottles in the stand were gone on with)` : ''}.`);
	};
	let result;
	try { result = await work(); }
	finally {
		if (!await visit.shut()) step('the brewing screen may still be open');
		// Which bottles are ours is remembered for the next order; a brew that runs now may be over by then.
		if (inside !== null) {
			const o = await body.observe(), { x, y, z } = inside.at;
			forget(o, inside.at);
			brewing.push({ x, y, z, ...place(o), slots: inside.slots, kinds: [way.stages[inside.stage], ...(inside.cooking ? [way.stages[inside.stage + 1]] : [])] });
		}
		// A stand with something in it stays: breaking it would spill the potions.
		if (inside !== null) for (const station of placed.filter((row) => row.kind === STAND && cellKey(row) === cellKey(inside.at))) placed.splice(placed.indexOf(station), 1);
	}
	result.message += await visit.pickUp(obtain);
	if (visit.running !== null) result.running = visit.running;
	return result;
}
