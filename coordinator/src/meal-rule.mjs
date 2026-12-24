// food.anyMeat: an order for the meat of one land animal is an order for a meal. Any grown cow, pig, sheep or chicken on
// the way serves, and the order ends once the bag holds what was asked, or a trip's food. A bot that is not hungry looks a few
// minutes for the first animal, no longer: the bar and one steak last over an hour.
import { getSwitch } from './switches.mjs';

/** Hunger plus saturation of each land meat once cooked (skill-fits.mjs FOOD_POINTS). */
const WORTH = Object.freeze({ beef: 15.8, porkchop: 15.8, mutton: 12.6, chicken: 10.2, rabbit: 9 });
const MEATS = Object.freeze(Object.keys(WORTH));
/** The animals a hunt takes when it was sent for another. Rabbits outrun it for one small piece, so only when asked for. */
const HERDS = Object.freeze({ cow: 'beef', pig: 'porkchop', sheep: 'mutton', chicken: 'chicken' });
/** Eight steaks, enough with any number of animals in view. 77 of 79 recorded Overworld stays ate less. */
export const MEAL_POINTS = 126;
/** Hunts in a row that brought nothing before the order gives up. */
const EMPTY_HUNTS = 3;
/** Not hungry (the body eats under this), a look for an animal ends after this long without one: in 70 recorded searches one was near within 4 minutes 50 times, else mostly not for 15. */
const HUNGRY = 18;
const LOOK_MS = 240_000;
/** A furnace takes this long a piece, and this long to be set up, loaded and emptied. */
const COOK_MS = 10_000;
const KITCHEN_MS = 60_000;

/** Four steaks: what 73 of 79 recorded Overworld stays and 13 of 17 Nether stays ate at most. */
const TRIP_POINTS = 63;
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

/** The land meat an id names and whether it is raw, or null. */
function meatOf(name) {
	const meat = bare(name).replace(/^cooked_/, '');
	return Object.hasOwn(WORTH, meat) ? { meat, raw: !bare(name).startsWith('cooked_') } : null;
}

/** The bag's land meats as it is worth cooked; ready leaves out what is still raw. */
function worthOf(counts, ready) {
	return MEATS.reduce((sum, meat) => sum + WORTH[meat] * (held(counts, `cooked_${meat}`) + (ready ? 0 : held(counts, meat))), 0);
}

/** The meal an obtain target stands for, or null: the switch is off, or it is not the meat of one land animal. loads: what obtain has in furnaces. */
export function mealOf(ids, count, { loads = [], now = Date.now, environment = undefined } = {}) {
	const asked = ids.length === 1 && anyMeatOn(environment) ? meatOf(ids[0]) : null;
	return asked === null ? null : new Meal(asked.meat, asked.raw, count, loads, now);
}

/** How many of the meat an order named the bag stands for, any land meat counted by its worth; enough for a trip meets every order. 0 with the switch off. */
export function mealHeld(name, asked, counts, environment) {
	const wanted = anyMeatOn(environment) ? meatOf(name) : null;
	if (wanted === null) return 0;
	const points = worthOf(counts, !wanted.raw);
	return Math.max(points >= TRIP_POINTS - 0.01 ? asked : 0, Math.floor(points / WORTH[wanted.meat] + 1e-6));
}

class Meal {
	#asked;
	#raw;
	#count;
	#loads;
	#now;
	/** Time spent looking since the last meat came in. */
	#looked = 0;
	/** What the bag is worth when the order is filled: what it held at the start, and the pieces the order was short of then. */
	#worth = null;
	#start = 0;
	#had = 0;
	#empty = 0;
	#before = null;

	constructor(meat, raw, count, loads, now) {
		this.#asked = meat;
		this.#raw = raw;
		this.#count = count;
		this.#loads = loads;
		this.#now = now;
		/** What counts as held: the meat asked for first, then every other. */
		const kinds = [meat, ...MEATS.filter((other) => other !== meat)];
		this.ids = raw ? [...kinds, ...kinds.map((kind) => `cooked_${kind}`)] : kinds.map((kind) => `cooked_${kind}`);
	}

	/** An order's count is a total of its own meat (every caller adds what it holds), so what it is short of is on top of the other meats held. */
	#open(counts) {
		if (this.#worth !== null) return;
		this.#start = this.#ready(counts);
		this.#had = held(counts, this.#name(this.#asked));
		this.#worth = this.#start + Math.max(0, this.#count - this.#had) * WORTH[this.#asked];
	}

	/** What the order can count now: an order for cooked meat still has to cook the raw. */
	#ready(counts) {
		return worthOf(counts, !this.#raw);
	}

	/** Meat in the bag and in the furnace, as it is worth cooked. */
	#points(counts) {
		return worthOf(counts, false) + this.#loads.reduce((sum, load) => sum + (WORTH[meatOf(load.output)?.meat] ?? 0) * load.want, 0);
	}

	/** The bag holds what was asked, or enough to leave with. */
	fed(counts) {
		this.#open(counts);
		return this.#ready(counts) >= Math.min(this.#worth, TRIP_POINTS) - 0.01;
	}

	/** The order is filled, or the bag is good for a trip as it stands. Meat still raw then stays raw. */
	done(counts, o) {
		this.#open(counts);
		return this.#ready(counts) >= this.#worth - 0.01 || this.#enough(this.#ready(counts), o) || this.over && this.fed(counts);
	}

	/** Good for a trip: the same amount every check asks for before a trip. */
	#enough(points, o) {
		return foodForTrip(points, this.#near(o) !== null);
	}

	/** The count the order can report: its own meat at the start and what came since, never the whole of it before it is fed. */
	count(counts) {
		const came = this.#had + Math.floor((this.#ready(counts) - this.#start) / WORTH[this.#asked] + 1e-6);
		return this.fed(counts) ? Math.max(this.#count, came) : Math.max(0, Math.min(this.#count - 1, came));
	}

	/** Time to keep back for cooking what is raw. */
	#kitchen(counts) {
		const raw = this.#raw ? 0 : MEATS.reduce((sum, meat) => sum + held(counts, meat), 0);
		return raw === 0 ? 0 : KITCHEN_MS + raw * COOK_MS;
	}

	/** Time a hunt may still take. */
	time(counts, left) {
		return left - this.#kitchen(counts);
	}

	#short(counts, o) {
		const have = this.#points(counts);
		return this.#enough(have, o) ? 0 : Math.min(this.#worth, this.#near(o) === null ? TRIP_POINTS : MEAL_POINTS) - have;
	}

	#herds() {
		return new Set([...Object.keys(HERDS), ...(this.#asked === 'rabbit' ? ['rabbit'] : [])]);
	}

	#meatOf(type) {
		return bare(type) === 'rabbit' ? 'rabbit' : HERDS[bare(type)] ?? null;
	}

	#near(o, reach = IN_VIEW) {
		return grownNear(o, this.#herds(), reach);
	}

	/** The next plan's target: the kind to hunt while something is short and there is time to cook it, else whatever is raw, to cook it. */
	goal(counts, o, left = Infinity) {
		this.#open(counts);
		const short = this.#short(counts, o);
		const kinds = MEATS.filter((meat) => held(counts, meat) > 0);
		if (short > 0 && !this.over && (kinds.length === 0 || this.time(counts, left) > KITCHEN_MS / 2)) {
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
		const search = typeof body.search === 'function' ? (target, rest) => body.search({ ...target, also: herds.slice(1), grown: true }, rest) : undefined;
		const hungry = !((await body.observe())?.player?.foodLevel >= HUNGRY);
		const timeoutMs = hungry ? options.timeoutMs : Math.min(options.timeoutMs, Math.max(5_000, LOOK_MS - this.#looked));
		const from = this.#now();
		const found = await find({ ...need, mobs: herds }, { ...body, observe: grown, search }, { ...options, timeoutMs });
		this.#looked += this.#now() - from;
		if (!found && !hungry && this.#looked >= LOOK_MS - 1_000) this.#empty = EMPTY_HUNTS;
		return found;
	}

	/** The hunt for the animal found: its own meat, as many pieces as are still short and there is time to cook, and the total to hold after it. */
	hunt(need, mob, counts, o, left = Infinity) {
		this.#open(counts);
		// The last hunt ended full (brought was not asked).
		if (this.#before !== null) { this.#empty = 0; this.#looked = 0; }
		this.#before = this.#points(counts);
		const meat = this.#meatOf(mob.mob) ?? need.accept[0];
		const time = this.#raw ? Infinity : Math.floor((this.time(counts, left) - KITCHEN_MS) / COOK_MS);
		const count = Math.max(1, Math.min(time, pieces(this.#short(counts, o), meat)));
		return { need: { ...need, accept: [meat], mobs: [bare(mob.mob)], count }, total: held(counts, meat) + count };
	}

	/** After a hunt that did not end full: whether it still brought meat. Three empty ones in a row end the hunting. */
	brought(counts) {
		const more = this.#before !== null && this.#points(counts) > this.#before;
		this.#before = null;
		this.#empty = more ? 0 : this.#empty + 1;
		if (more) this.#looked = 0;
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
