// Stops playing a room's repeats once its answer is clear (room-batch.mjs, for comparisons of two or more arms).
//
// Most practice rooms give the same result every time they are played, so the tenth copy rarely says more than the third.
// Copies of a room (ROOM.c1, ROOM.c2, ... or ROOM-r1, ...) are read in their planned order. A room settles as
//   same: in its first 3 valid copies every arm ended the same way, with as many deaths, and damage does not set them apart;
//   different: its first 7 valid copies split cleanly: every arm repeats itself, and at least one arm differs. An arm
//     that passes more but dies more is no clean split. 7 against 0 of 7 stays significant after the many-room (Holm)
//     correction of up to 85 rooms.
// Every other room plays all its copies: one that ends both ways, one with a copy that is valid on one arm only (a build
// that hangs now and then would lose exactly those copies), one whose deaths or damage are recorded on one arm only, and
// one that plays several cases a run (its rows come in the order its cases finished, so copies cannot be matched).
//
// What that does to a 10-a-side comparison judged by Fisher's test at p < 0.05 (exact, coordinator/test/settle.test.mjs):
// the chance of calling two equal arms different stays under 1.3%, and the chance of seeing a room that always passed
// drop to half its passes goes from 62% to 59%.
//
// A copy still playing holds the reading back, so which copies finish first cannot choose the answer. A copy that is
// lost or invalid on every arm counts as no copy. Copies already playing when a room settles still finish: the summary
// names a room settled as the same whose later copies set its arms apart.
import path from 'node:path';
import { fisher } from './benchmark-score.mjs';
import { armResult, copyNumber, copyOrder, lineScript, repeatGroup, roomBar } from './room-batch-core.mjs';

export const SAME_AFTER = 3, DIFFERENT_AFTER = 7;

const sameEnd = (a, b) => a.pass === b.pass && a.deaths === b.deaths;
/** Recorded in some places and missing in others: unknown evidence, which never settles a room. */
const patchy = values => values.some(Number.isFinite) && !values.every(Number.isFinite);

/**
 * The state of one room from its copies in order. copies: [{ ARM: { pass, deaths, damage } | null }], null being an arm
 * without a valid result, deaths and damage null when unrecorded. Returns { settled: null | 'same' | 'different', copies }.
 */
export function judgeCopies(copies, arms) {
	const valid = [];
	for (const copy of copies) {
		const missing = arms.filter(arm => !copy?.[arm]).length;
		if (missing === arms.length) continue;
		if (missing) break;
		valid.push(copy);
		const n = valid.length, first = valid[0];
		if (!arms.every(arm => sameEnd(copy[arm], first[arm]))) break;
		if (n < SAME_AFTER) continue;
		const same = arms.every(arm => sameEnd(first[arm], first[arms[0]]));
		if (same && !damageOpen(valid, arms)) return { settled: 'same', copies: n };
		if (!same && n >= DIFFERENT_AFTER && !patchy(arms.map(arm => first[arm].deaths)) && !passesButDies(first, arms)) return { settled: 'different', copies: n };
	}
	return { settled: null, copies: copies.filter(copy => copy && arms.every(arm => copy[arm])).length };
}

const passesButDies = (copy, arms) => arms.some(a => arms.some(b => copy[a].pass && !copy[b].pass && copy[a].deaths > copy[b].deaths));

/** Whether damage leaves the arms' likeness open: recorded in part, or one arm took more in every copy than another took in any. */
function damageOpen(copies, arms) {
	const lists = arms.map(arm => copies.map(copy => copy[arm].damage));
	return patchy(lists.flat()) || (Number.isFinite(lists[0][0]) && lists.some(a => lists.some(b => Math.min(...a) > Math.max(...b))));
}

/**
 * Whether a batch settles its rooms one by one: a comparison (its arms play another jar, or some room gives them another
 * command; equal arms are repeats) that no card, --valid or --play-all governs and no real model plays.
 */
export const settlesRooms = ({ card = null, valid = null, playAll = false, player, jars, rooms }) => !card && valid === null && !playAll && player === undefined && jars.length > 1
	&& (new Set(jars).size > 1 || rooms.some(room => new Set(room.lines.map(({ env, args }) => JSON.stringify([Object.entries(env).sort(), args]))).size > 1));

/**
 * Watches a batch. update(room, outcome) reads a copy that came home; done(room) says whether its group is settled, so
 * the queue leaves the copy out; report(outcomes) lists every group with what all its copies gave.
 */
export function settleWatch({ rooms, arms, out, meta = {}, code = null, read = armResult, log = () => {} }) {
	const groups = new Map(), results = new Map();
	for (const room of copyOrder(rooms, room => room.room)) {
		const key = repeatGroup(room.room);
		if (!groups.has(key)) groups.set(key, { rooms: [], settled: null, copies: 0 });
		groups.get(key).rooms.push(room);
	}
	// Planned order is the copy number's, whatever order the file lists them in.
	for (const group of groups.values()) group.rooms.sort((a, b) => copyNumber(a.room) - copyNumber(b.room));
	const update = async (room, outcome) => {
		const group = groups.get(repeatGroup(room.room));
		if (!group) return;
		const found = outcome?.lost ? arms.map(() => null) : await Promise.all(arms.map(arm => read(path.join(out, 'rooms', room.room, arm), outcome.arms?.[arm] ?? {},
			{ linePlanned: room.plannedByArm?.[arm] ?? room.planned, script: lineScript(room, arm), code, bar: roomBar(meta, room.room) })));
		results.set(room.room, Object.fromEntries(arms.map((arm, i) => [arm, found[i]])));
		if (group.settled) return;
		const copies = [];
		for (const copy of group.rooms) { if (!results.has(copy.room)) break; copies.push(results.get(copy.room)); }
		const state = judgeCopies(copies, arms);
		Object.assign(group, state);
		if (state.settled) log(`room ${repeatGroup(room.room)}: ${state.settled} in its first ${state.copies} valid copies; its copies not yet started are not played`);
	};
	const report = outcomes => {
		const skipped = new Set(outcomes.filter(outcome => outcome?.skipped).map(outcome => outcome.room)), lost = new Set(outcomes.filter(outcome => outcome?.lost).map(outcome => outcome.room));
		return [...groups].map(([group, { settled, copies, rooms: all }]) => {
			const home = all.map(room => results.get(room.room)).filter(Boolean);
			const counts = Object.fromEntries(arms.map(arm => { const valid = home.map(copy => copy[arm]).filter(Boolean); return [arm, { pass: valid.filter(run => run.pass).length, valid: valid.length, died: valid.filter(run => run.deaths > 0).length }]; }));
			const apart = field => arms.some(a => arms.some(b => fisher(counts[a][field], counts[a].valid - counts[a][field], counts[b][field], counts[b].valid - counts[b][field]) < 0.05));
			return { group, settled, copies, planned: all.length, notPlayed: all.filter(room => skipped.has(room.room)).length, lost: all.filter(room => lost.has(room.room)).length,
				counts, laterApart: settled === 'same' && (apart('pass') || apart('died')) };
		});
	};
	return { update, done: room => Boolean(groups.get(repeatGroup(room.room))?.settled), report };
}

/** The summary lines: how many rooms settled, the rooms that differ by name, and the copies not played. */
export function settleText(report) {
	const is = settled => report.filter(group => group.settled === settled), open = is(null), short = open.filter(group => group.lost), apart = report.filter(group => group.laterApart);
	const counts = group => Object.entries(group.counts).map(([arm, { pass, valid, died }]) => `${arm} ${pass}/${valid} passed${died ? `, died in ${died}` : ''}`).join('; ');
	return [`rooms that stopped early: ${is('same').length} the same on every arm after ${SAME_AFTER} valid copies or more, ${is('different').length} different after ${DIFFERENT_AFTER} or more. Played on: ${open.length}${short.length ? `, ${short.length} of them with copies lost` : ''}. ${report.reduce((total, group) => total + group.notPlayed, 0)} copies not played (--play-all plays them)`,
		...is('different').map(group => `  different: ${group.group} (${counts(group)})`),
		...apart.map(group => `  NOT THE SAME AFTER ALL: ${group.group} (${counts(group)}): its first ${group.copies} valid copies agreed, and copies already playing set its arms apart`)].join('\n');
}
