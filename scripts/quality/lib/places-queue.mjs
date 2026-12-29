// What places-queue.mjs decides, apart from machines and files: which plays a request still needs, whose turn it is, and what its result says.
import { asCounted, judgeSide, lostServers, sieved, signFlip } from './random-places.mjs';

/** What is wrong with a request, or null. The commit, jar and places are looked at by the caller. */
export function requestProblem(request) {
	const { name, lane, ref, jar, places, ids, plays = 1 } = request ?? {}, strange = Object.keys(request ?? {}).find(key => !['name', 'lane', 'switch', 'ref', 'jar', 'places', 'ids', 'plays', 'whole', 'alone'].includes(key));
	if (strange) return `${strange} is not a setting of a request`;
	if (!/^[a-z0-9][a-z0-9-]*$/.test(name ?? '')) return 'name must be small letters, digits and dashes';
	if (!/^[a-z0-9][a-z0-9-]*$/.test(lane ?? '')) return 'lane must be small letters, digits and dashes';
	const switches = switchesOf(request);
	if (!Object.keys(switches).length && !(request.alone && request.switch === undefined) || Object.values(switches).some(value => typeof value !== 'string' || !value)) return 'switch must be a name, a list of names, or { "NAME": "VALUE" }';
	if (!/^[0-9a-f]{40}$/.test(ref ?? '')) return 'ref must be the full commit the jar was built from';
	if (typeof jar !== 'string' || !jar.startsWith('/')) return 'jar must be a full path';
	if (typeof places !== 'string' || !places.startsWith('/')) return 'places must be the full path of a surveyed places file';
	if (ids !== undefined && (!Array.isArray(ids) || !ids.length || new Set(ids).size !== ids.length)) return 'ids must be a list of different place ids';
	if (request.alone !== undefined && typeof request.alone !== 'boolean') return 'alone must be true or false';
	if (request.whole !== undefined && typeof request.whole !== 'boolean') return 'whole must be true or false';
	if (!Number.isInteger(plays) || plays < 1 || plays > 3) return 'plays must be 1, 2 or 3';
	return null;
}
/** A request's own switches as { name: value }. */
export const switchesOf = ({ switch: own }) => typeof own === 'string' ? { [own]: 'on' } : Array.isArray(own) ? Object.fromEntries(own.map(name => [name, 'on'])) : own && typeof own === 'object' ? own : {};

/**
 * The request a free machine takes next: one with only a few plays left, for a play lost on the way must not hold back a whole
 * answer; then those the owner put `first`, in that order; then of the lanes with work left, the one with the fewest machines on it; then one that has waited half an hour; then a small one; then the lane served longest ago; inside a lane the oldest. `open` holds
 * { lane, at, places } of requests with plays nobody has taken.
 */
export function nextRequest(open, { busy = {}, served = {}, now = Date.now(), small = 40, few = 8, left = () => Infinity, first = [], patience = 30 * 60_000 } = {}) {
	const late = request => now - Math.max(served[request.lane] ?? 0, request.at) > patience, large = request => (request.places?.length ?? 0) > small, rest = request => left(request) <= few, rank = request => (first.indexOf(request.name) + 1) || first.length + 1;
	return [...open].sort((a, b) => rest(b) - rest(a) || rank(a) - rank(b) || (busy[a.lane] ?? 0) - (busy[b.lane] ?? 0) || late(b) - late(a) || large(a) - large(b) || (served[a.lane] ?? 0) - (served[b.lane] ?? 0) || a.at - b.at)[0] ?? null;
}

/**
 * One turn of a request: { worlds, plays } for play-places.mjs, at most about `limit` plays of a place. `sides` are those of the
 * request in the order they are played, `missing(side, place, nth)` says whether that play is still to be had. The sides of a
 * world go together; a side that needs other places of it than the other gets the world under a second name.
 */
export function nextTurn({ worlds, sides, plays, missing, limit = 80 }) {
	const out = { worlds: [], plays: [], takes: [] };
	for (let nth = 1; nth <= plays; nth++) for (const [k, world] of worlds.entries()) {
		const named = new Map();
		for (const side of k % 2 ? [...sides].reverse() : sides) {
			const places = world.places.filter(place => missing(side, place, nth));
			if (!places.length) continue;
			const ids = places.map(place => place.id).join();
			if (!named.has(ids)) { named.set(ids, `${world.world}n${nth}${'abc'[named.size]}`); out.worlds.push({ ...world, world: named.get(ids), places }); }
			out.plays.push({ world: named.get(ids), side });
			out.takes.push(...places.map(place => ({ side, place: place.id, nth, world: named.get(ids) })));
		}
		if (out.takes.length >= limit) return out;
	}
	return out;
}

/** Places after which a request is looked at, to see whether it can still show a clear gain. */
export const LOOKS = [40, 80, 120];
/**
 * How many places the next look goes by, or null while it is not due. It is always the first ones of the order drawn by lot, all home:
 * those that merely came home first would be the quick ones, and a bot that dies is quick.
 */
export function dueLook(places, isHome, looked) {
	const missing = places.findIndex(place => !isHome(place)), look = missing < 0 ? null : LOOKS.findLast(n => n <= missing);
	return look && look > looked ? look : null;
}
/** Whether a turn was played for this very request: one changed since under the same name has other sides. */
export const playedFor = (chunk, request) => ['base', 'with'].every(side => chunk.sides[side]?.key === request?.sides[side].key);
/** The share of a normal curve below x (Abramowitz and Stegun 7.1.26, good to 1e-7). */
function below(x) {
	const t = 1 / (1 + 0.3275911 * Math.abs(x) / Math.SQRT2), tail = t * (0.254829592 + t * (-0.284496736 + t * (1.421413741 + t * (-1.453152027 + t * 1.061405429)))) * Math.exp(-x * x / 2) / 2;
	return x < 0 ? tail : 1 - tail;
}
/**
 * Whether a clear gain (z over 1.96 at all `planned` places) is out of sight: reached less than one time in ten even if every place
 * still to come gained `hope` orders on average. `differences` are the played places', one each. It only ever ends a test without a
 * gain, so it can make no false one; and a test it ends has not shown that the change is worse.
 */
export function outOfSight(differences, planned, hope) {
	const n = differences.length, left = planned - n;
	if (!n || left <= 0) return false;
	const sum = differences.reduce((a, b) => a + b, 0), spread = Math.sqrt(differences.reduce((all, d) => all + (d - sum / n) ** 2, 0) / n) || 1;
	return 1 - below((1.96 * spread * Math.sqrt(planned) - sum - hope * left) / (spread * Math.sqrt(left))) < 0.1;
}

/**
 * Whether a request handed in has its answer, and if not, the copy kept when it was accepted (null: none). An answer stands for the
 * file it was given to, word for word. That is asked first: the queue looks every few seconds at every request ever answered, and a
 * kept copy is up to megabytes.
 */
export async function keptCopy(raw, { answered, answeredTo, read }) {
	if (answered && await answeredTo().catch(() => null) === raw) return { settled: true };
	return { settled: false, kept: await read().catch(() => null) };
}

/** Runs the work given under one name one after another, and that under different names side by side. */
export function oneAtATime() {
	const last = new Map();
	return (name, work) => {
		const own = (last.get(name) ?? Promise.resolve()).then(work, work), done = () => { if (last.get(name) === own) last.delete(name); };
		last.set(name, own);
		own.then(done, done);
		return own;
	};
}

/** The switches a request truly changes: one the base has at that value already, set or by default, would compare a build with itself. */
export const trueChanges = (own, base) => Object.keys(own).filter(key => !(key in base) || own[key] !== base[key] && !(own[key].trim() && String(base[key]).trim() && Number(own[key]) === Number(base[key])));

/**
 * The switches asked for that one server's record ({ coordinator, server } lines) does not prove. The coordinator's half says what was asked
 * for, not what the mod did: it counts only for a switch `coordinatorOnly` says yes to, and for every other one only the server's own line does.
 */
export function unproven(asked, record, coordinatorOnly) {
	const words = lines => new Set(lines.flatMap(line => line.split(/\s+/)).filter(word => word.includes('=')).map(word => word.replace(/(@env|@property|\?)$/, ''))), server = words(record.server), coordinator = words(record.coordinator);
	if (!server.size) return ['any switch: its server does not say how they stood'];
	return Object.entries(asked).filter(([name, value]) => !(coordinatorOnly(name) ? coordinator : server).has(`${name}=${value}`)).map(([name]) => name);
}

const usable = row => Number.isInteger(row?.finished) && !row.error && !row.integrity?.length;
/** A place's plays that count, and there are never more than three of a side. */
const playsOf = (rows, id) => [1, 2, 3].map(nth => rows[`${id}#${nth}`]).map(row => row && asCounted(row)).filter(usable), mean = rows => rows.reduce((sum, row) => sum + row.finished, 0) / rows.length;
/**
 * What each place gained, { gain, whole }: the orders finished in `plays` plays with the change, against as many average plays of the
 * base, which may have been played more often. By the same rules the answer counts by. `whole` says that every play with the change counts.
 */
export function placeGains(places, plays, base, side) {
	return places.map(id => {
		const [a, b] = [playsOf(base, id), playsOf(side, id)];
		return { gain: a.length && b.length ? Math.round(6 * (mean(b) - mean(a))) / 6 * plays : 0, whole: b.length === plays && a.length >= plays };
	});
}

/** Every number in it but the shares, p values and minutes an order, times `by`: what is counted over six pairs, brought back to the plays asked for. */
const RATES = new Set(['finishedA', 'finishedB', 'gap', 'p', 'minutesPerFinished']);
const scaled = (value, by, key) => typeof value === 'number' ? RATES.has(key) ? value : Math.round(value * by * 1e6) / 1e6 : value && typeof value === 'object' && !Array.isArray(value) ? Object.fromEntries(Object.entries(value).map(([name, part]) => [name, scaled(part, by, name)])) : value;
/**
 * A request's answer from its rows, { `${place}#${nth}`: row } a side. The place is the unit of the test, however often it was
 * played. No verdict: a piece is judged again in the joined version's round.
 */
export function answer(places, plays, base, side) {
	const read = rows => new Map(Object.entries(rows).map(([key, row]) => [key, row && asCounted(row)]));
	const keys = places.flatMap(id => Array.from({ length: plays }, (_, i) => `${id}#${i + 1}`)), judged = judgeSide(keys, read(base), read(side)), gains = placeGains(places, plays, base, side).map(place => place.gain);
	const tested = { p: Number(signFlip(gains.map(gain => Math.round(6 * gain / plays))).toPrecision(3)), placesWon: gains.filter(gain => gain > 0).length, placesLost: gains.filter(gain => gain < 0).length };
	const good = places.map(id => [id, playsOf(base, id), playsOf(side, id)]), more = good.filter(([, a]) => a.length > plays).length;
	if (good.every(([, a, b]) => !a.length || !b.length || a.length === plays && b.length === plays)) return { ...sieved(judged), ...tested };
	// As many plays count on both sides of a place as came home there, so the totals are made of the very averages the test is: six
	// pairs a place, in which each of its one, two or three plays a side comes equally often, and all of it brought back to `plays` plays.
	const six = [new Map(), new Map()], names = good.flatMap(([id, ...sides]) => Array.from({ length: 6 }, (_, i) => { const name = `${id}/${i}`; sides.forEach((rows, s) => rows.length && six[s].set(name, rows[i % rows.length])); return name; }));
	const { verdict, missed, ...wide } = judgeSide(names, ...six), numbers = scaled(wide, plays / 6), { invalid, planned, lostA, lostB } = judged;
	for (const cost of Object.values(numbers.costs)) cost.causes = [...new Map(cost.causes.map(cause => [cause.place, cause])).values()];
	numbers.firstOrders.p = null;
	return { ...numbers, ...(judged.verdict === 'INVALID' ? { verdict: 'INVALID' } : {}), invalid, planned, lostA, lostB, ...(more ? { basePlays: { more, plays: good.reduce((sum, [, a]) => sum + a.length, 0) } } : {}), ...tested };
}

/**
 * Plays that broke before they came home, { lost: [base, side], invalid }. The base's are shared, so a bad day of theirs cannot
 * end every request; the side's own may be its change crashing the game. A world is one event: a lost server takes all its places.
 */
export function firstTries(base, side) {
	const broken = rows => Object.values(rows).filter(row => row?.brokenFirst > 0 || row?.error), worlds = rows => [...new Set(broken(rows).map(row => `${row.world}#${row.name?.split('#')[1]}`))];
	const lost = [broken(base).length, broken(side).length], planned = Object.keys(side).length;
	return { lost, invalid: [lost[1] > planned * 0.05 && lost[1] > lost[0] ? `${lost[1]} of ${planned} plays with yours broke at the first try` : null, lostServers(worlds(base), worlds(side))].filter(Boolean).join('; ') || null };
}

/** How often the bot died by its server's own log, one line a death. Every line the game says about the bot is a death but these, so a new way to die is never missed. */
export const deathsLogged = log => log.split('\n').filter(line => /System chat: Probe (?!(?:joined|left) the game|has (?:made the advancement|completed the challenge|reached the goal))/.test(line)).length;

/**
 * A server's rows, held against its own log. When the log tells of another number of deaths than they do, or there is none, nobody
 * knows which of them hides a death: all of them are INVALID, and count for neither side.
 */
export function heldToLog(rows, log) {
	const logged = typeof log === 'string' ? deathsLogged(log) : null, counted = rows.reduce((sum, row) => sum + (row.deaths ?? 0), 0);
	if (logged === counted) return rows;
	const why = `its server's log tells of ${logged ?? 'an unknown number of'} deaths, its rows of ${counted}`;
	return rows.map(row => ({ ...row, integrity: [...(row.integrity ?? []), { file: 'server.log', error: why }], deathsUnsure: why }));
}

/** The result as a lane reads it. */
export function answerLines({ name, switches, places, plays }, result, { replayed = [0, 0], onBase = true, stopped = null, note = [], against = 'all eight' } = {}) {
	const { costs, minutes, firstOrders, extra } = result, one = value => Math.round(value * 10) / 10, often = result.basePlays, stops = { ...costs.main.stops, ...costs.side.stops };
	const deaths = cost => cost.causes.map(({ place, cause }) => `${place.split('#')[0]} ${cause.join('+')}`).join(', ');
	return [`${name}: ${against} against ${onBase ? `${against} plus` : "ANOTHER BUILD, whose commit does not hold the base's, so more than the switch may differ, plus"} ${Object.entries(switches).map(([key, value]) => `${key}=${value}`).join(' ')}`,
		'CHEAP WAY, A SIEVE, NOT A VERDICT. Never quote these shares as the bot\'s, and never set them beside a normal round.',
		...(stopped ? [`STOPPED EARLY after ${places} of ${stopped.planned} places: no clear gain in sight. That alone does not say the change is worse.`] : []),
		...(result.invalid ? [`INVALID: ${result.invalid}`] : []),
		`orders finished: ${one(costs.main.finished)} to ${one(costs.side.finished)} of ${one(result.orders)} (${result.finishedA}% to ${result.finishedB}%, ${extra > 0 ? '+' : ''}${one(extra)} orders), p ${result.p} by place`,
		...(often ? [`the base's numbers are the average of ALL its plays here: ${often.plays} plays of ${places} places, ${often.more} places played more often than yours`] : []),
		`places: ${places} played ${plays} time${plays > 1 ? 's' : ''} ${often ? 'with yours' : 'a side'}; more finished in ${result.placesWon}, fewer in ${result.placesLost}`,
		`first orders alone: ${one(firstOrders.main)} to ${one(firstOrders.side)} of ${one(firstOrders.places)}${plays > 1 || firstOrders.p === null ? '' : ` (p ${firstOrders.p})`}`,
		`deaths: ${one(result.deathsA)} to ${one(result.deathsB)}${often && result.deathsA ? ` (the base's ${costs.main.causes.length} in ${often.plays} plays)` : ''}${result.deathsA ? `; ${against}: ${deaths(costs.main)}` : ''}${result.deathsB ? `; with yours: ${deaths(costs.side)}` : ''}`,
		minutes ? `game-minutes: the ${one(minutes.both.orders)} same orders both finish ${one(minutes.both.main)} to ${one(minutes.both.side)}; in unfinished orders ${one(minutes.lost.main)} to ${one(minutes.lost.side)}` : 'game-minutes: unknown',
		`INVALID plays: ${result.lostA} to ${result.lostB} of ${result.planned}; broke at the first try, played again: ${replayed.join(' to ')}`,
		`what stopped them: ${Object.keys(stops).map(code => [code, costs.main.stops[code] ?? 0, costs.side.stops[code] ?? 0]).sort((x, y) => Math.abs(y[2] - y[1]) - Math.abs(x[2] - x[1])).slice(0, 8).map(([code, x, y]) => `${code} ${one(x)} to ${one(y)}`).join(', ')}`,
		...note];
}
