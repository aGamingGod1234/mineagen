// food.anyMeat: an order for the meat of one land animal is an order for a meal. Any grown cow, pig, sheep or chicken on
// the way serves, and the order ends once the bag holds what was asked, or a trip's food with no more animals at hand.
import { getSwitch } from './switches.mjs';

/** Hunger plus saturation of each land meat once cooked (skill-fits.mjs FOOD_POINTS). */
const WORTH = Object.freeze({ beef: 15.8, porkchop: 15.8, mutton: 12.6, chicken: 10.2, rabbit: 9 });
const MEATS = Object.freeze(Object.keys(WORTH));
/** The animals a hunt takes when it was sent for another. Rabbits outrun it for one small piece, so only when asked for. */
const HERDS = Object.freeze({ cow: 'beef', pig: 'porkchop', sheep: 'mutton', chicken: 'chicken' });
/** A trip's food: NETHER_FOOD_POINTS, what the kit check asks. 77 of 79 recorded Overworld stays ate less. */
export const MEAL_POINTS = 128;
/** With a trip's food in the bag, animals this near are still taken; nothing is searched for. */
const AT_HAND = 16;
/** Hunts in a row that brought nothing before the order gives up. */
const EMPTY_HUNTS = 3;

/** Four steaks: what 73 of 79 recorded Overworld stays and 13 of 17 Nether stays ate at most. */
const TRIP_POINTS = 64;
/** An animal worth turning round for. */
const IN_VIEW = 32;
/** Daylight left for a hunt and the way back: dayTime at which hunts stop paying. */
const LAST_HUNT = 9_000;

const bare = (id) => String(id ?? '').replace(/^minecraft:/, '');
const held = (counts, id) => counts?.get(id) ?? 0;
const remembered = (o) => (o?.continuity?.rememberedSections ?? []).includes('entities');
const pieces = (points, meat) => Math.ceil(points / WORTH[meat] - 1e-6);
const young = (row) => row?.baby === true || row?.appearance?.baby === true;

export function anyMeatOn(environment) {
	return getSwitch('food.anyMeat', environment).value === true;
}

/** Whether the food held is enough to go down or through a portal: four steaks, eight while a grown animal is in view. */
export function foodForTrip(points, animalInView) {
	return points >= (animalInView ? MEAL_POINTS : TRIP_POINTS);
}

/** Whether a hunt may take the place of the AI's own order: by day, short of a trip's food, a grown animal in view. */
export function huntFirst(o, points) {
	const day = Number(o?.world?.dayTime) % 24_000;
	return points < TRIP_POINTS && day < LAST_HUNT && grownNear(o, new Set(Object.keys(HERDS)), IN_VIEW) !== null;
}

/** The nearest grown animal of these kinds seen within reach, or null. */
function grownNear(o, herds, reach) {
	const at = o?.player;
	if (remembered(o) || ![at?.x, at?.z].every(Number.isFinite)) return null;
	return (o.entities ?? []).filter((row) => herds.has(bare(row?.type)) && row.alive !== false && row.visible !== false && row.perceivedBy !== 'sound'
		&& row.remembered !== true && !young(row) && [row.x, row.z].every(Number.isFinite))
		.map((row) => ({ row, d: Math.hypot(row.x - at.x, row.z - at.z) })).filter(({ d }) => d <= reach).sort((a, b) => a.d - b.d)[0]?.row ?? null;
}

/** The meal an obtain target stands for, or null: the switch is off, or it is not the meat of one land animal. */
export function mealOf(ids, count, environment) {
	if (!anyMeatOn(environment) || ids.length !== 1) return null;
	const raw = !ids[0].startsWith('cooked_');
	const meat = ids[0].replace(/^cooked_/, '');
	return Object.hasOwn(WORTH, meat) ? new Meal(meat, raw, count) : null;
}

class Meal {
	#asked;
	#raw;
	#worth;
	#empty = 0;
	#before = null;

	constructor(meat, raw, count) {
		this.#asked = meat;
		this.#raw = raw;
		this.#worth = count * WORTH[meat];
		/** What counts as held: the meat asked for first, then every other. */
		const kinds = [meat, ...MEATS.filter((other) => other !== meat)];
		this.ids = raw ? [...kinds, ...kinds.map((kind) => `cooked_${kind}`)] : kinds.map((kind) => `cooked_${kind}`);
	}

	/** Meat in the bag as it is worth cooked; ready only: without what an order for cooked meat still has to cook. */
	#points(counts, ready = false) {
		return MEATS.reduce((sum, meat) => sum + WORTH[meat] * (held(counts, `cooked_${meat}`) + (ready && !this.#raw ? 0 : held(counts, meat))), 0);
	}

	/** The bag holds what was asked, or a trip's food. */
	fed(counts) {
		return this.#points(counts, true) >= Math.min(this.#worth, MEAL_POINTS) - 0.01;
	}

	/** Nothing is left to do: all of it cooked, and no more to hunt for. */
	done(counts, o) {
		return this.fed(counts) && (this.over || this.#short(counts, o) <= 0) && (this.#raw || MEATS.every((meat) => held(counts, meat) === 0));
	}

	#short(counts, o) {
		const have = this.#points(counts);
		return (have >= MEAL_POINTS - 0.01 && this.#near(o) === null ? MEAL_POINTS : this.#worth) - have;
	}

	#herds() {
		return new Set([...Object.keys(HERDS), ...(this.#asked === 'rabbit' ? ['rabbit'] : [])]);
	}

	#meatOf(type) {
		return bare(type) === 'rabbit' ? 'rabbit' : HERDS[bare(type)] ?? null;
	}

	#near(o, reach = AT_HAND) {
		return grownNear(o, this.#herds(), reach);
	}

	/** The next plan's target: the kind to hunt while something is short, else whatever is raw, to cook it. */
	goal(counts, o) {
		const short = this.#short(counts, o);
		const kinds = MEATS.filter((meat) => held(counts, meat) > 0);
		if (short > 0 && !this.over) {
			const meat = this.#meatOf(this.#near(o, 48)?.type) ?? this.#asked;
			return { ids: [this.#name(meat)], count: this.#total(counts, meat) + pieces(short, meat) };
		}
		if (this.#raw || kinds.length === 0) return { ids: [this.#name(this.#asked)], count: this.#total(counts, this.#asked) + Math.max(1, pieces(short, this.#asked)) };
		const [first, ...also] = kinds.map((meat) => ({ ids: [`cooked_${meat}`], count: this.#total(counts, meat) }));
		return { ...first, also };
	}

	#name(meat) {
		return this.#raw ? meat : `cooked_${meat}`;
	}

	#total(counts, meat) {
		return held(counts, meat) + (this.#raw ? 0 : held(counts, `cooked_${meat}`));
	}

	/**
	 * Where the next animal is: `find` (obtain's locate) for all the herds at once. Young ones are left out of what it
	 * sees, and its search stops at the first of any kind.
	 */
	async locate(find, need, body, options) {
		const herds = [...this.#herds()].sort((a, b) => need.mobs.includes(b) - need.mobs.includes(a));
		const grown = async () => {
			const o = await body.observe();
			return Array.isArray(o?.entities) ? { ...o, entities: o.entities.filter((row) => !young(row)) } : o;
		};
		const search = typeof body.search === 'function' ? (target, rest) => body.search({ ...target, also: herds.slice(1) }, rest) : undefined;
		return find({ ...need, mobs: herds }, { ...body, observe: grown, search }, options);
	}

	/** The hunt for the animal found: its own meat, as many pieces as are still short, and the total to hold after it. */
	hunt(need, mob, counts, o) {
		// The last hunt ended full (brought was not asked).
		if (this.#before !== null) this.#empty = 0;
		this.#before = this.#points(counts);
		const meat = this.#meatOf(mob.mob) ?? need.accept[0];
		const count = Math.max(1, pieces(this.#short(counts, o), meat));
		return { need: { ...need, accept: [meat], mobs: [bare(mob.mob)], count }, total: held(counts, meat) + count };
	}

	/** After a hunt that did not end full: whether it still brought meat. Three empty ones in a row end the hunting. */
	brought(counts) {
		const more = this.#before !== null && this.#points(counts) > this.#before;
		this.#before = null;
		this.#empty = more ? 0 : this.#empty + 1;
		return more;
	}

	get over() {
		return this.#empty >= EMPTY_HUNTS;
	}

	/** The raw kinds obtain keeps its tries under: over ends them all, whichever animal the last hunt was for. */
	get meats() {
		return MEATS;
	}

	/** What is held, in words: "5 cooked_beef, 4 cooked_mutton". */
	text(counts) {
		return this.ids.filter((id) => held(counts, id) > 0).map((id) => `${held(counts, id)} ${id}`).join(', ') || 'no meat';
	}
}
