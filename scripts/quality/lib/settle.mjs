// Stops playing a room's repeats once its answer is clear (room-batch.mjs, for comparisons of two or more arms).
//
// Most practice rooms give the same result every time they are played, so the tenth copy rarely says more than the third.
// Copies of a room (ROOM.c1, ROOM.c2, ... or ROOM-r1, ...) are read in their planned order. A room settles as
//   same: in its first 3 valid copies every arm ended the same way, with as many deaths, and no arm took more damage
//     than another in all of them;
//   different: its first 7 valid copies split cleanly: every arm repeats itself, and at least one arm differs. An arm
//     that passes more but dies more is no clean split. 7 against 0 of 7 stays significant after the many-room (Holm)
//     correction of up to 85 rooms.
// Every other room plays all its copies: one that ends both ways, one with a copy that is valid on one arm only (a build
// that hangs now and then would lose exactly those copies), one whose deaths or damage are recorded in some places and
// missing in others, one that plays several cases a run (its rows come in the order its cases finished, so copies cannot
// be matched), and one with more than 10 copies, which are there to find a small effect that an early stop would miss.
//
// What that does to a 10-a-side comparison judged by Fisher's test at p < 0.05 (exact, coordinator/test/settle.test.mjs):
// the chance of calling two equal arms different stays under 1.3%, and the chance of seeing a room that always passed
// drop to half its passes goes from 62% to 59%.
//
// A copy still playing holds the reading back, so which copies finish first cannot choose the answer. A copy that is
// lost or invalid on every arm counts as no copy. Copies already playing when a room settles still finish: one that ends
// otherwise, or lacks a count the others have, reopens the room, which then counts as neither and plays its other copies.
import path from 'node:path';
import { armResult, copyNumber, copyOrder, lineScript, repeatGroup, roomBar } from './room-batch-core.mjs';

export const SAME_AFTER = 3, DIFFERENT_AFTER = 7, MOST_COPIES = 10;

const sameEnd = (a, b) => a.pass === b.pass && a.deaths === b.deaths;
/** Recorded in some places and missing in others: unknown evidence, which never settles a room. */
const patchy = values => values.some(Number.isFinite) && !values.every(Number.isFinite);

/**
 * The state of one room from its copies in order. copies: [{ ARM: { pass, deaths, damage } | null }], null being an arm
 * without a valid result (or { several: true }, several cases), deaths and damage null when unrecorded. Returns { settled: null | 'same' | 'different', copies }.
 */
export function judgeCopies(copies, arms) {
	const valid = [];
	for (const copy of copies) {
		if (arms.some(arm => copy?.[arm]?.several)) break;
		const missing = arms.filter(arm => !copy?.[arm]).length;
		if (missing === arms.length) continue;
		if (missing) break;
		valid.push(copy);
		const n = valid.length, first = valid[0];
		if (!arms.every(arm => sameEnd(copy[arm], first[arm]))) break;
		if (n < SAME_AFTER) continue;
		if (unevenRecord(valid, arms)) continue;
		const same = arms.every(arm => sameEnd(first[arm], first[arms[0]]));
		if (same && !hurtMore(valid, arms)) return { settled: 'same', copies: n };
		if (!same && n >= DIFFERENT_AFTER && !passesButDies(first, arms)) return { settled: 'different', copies: n };
	}
	return { settled: null, copies: copies.filter(copy => copy && arms.every(arm => copy[arm])).length };
}

const passesButDies = (copy, arms) => arms.some(a => arms.some(b => copy[a].pass && !copy[b].pass && copy[a].deaths > copy[b].deaths));

/** Whether one arm took more damage than another in every copy. */
const hurtMore = (copies, arms) => arms.some(a => arms.some(b => copies.every(copy => copy[a].damage > copy[b].damage)));

/** Whether deaths or damage are recorded in some of these runs and missing in others. */
const unevenRecord = (copies, arms) => ['deaths', 'damage'].some(field => patchy(copies.flatMap(copy => arms.map(arm => copy[arm][field]))));

/** Whether a copy goes against a settled room: valid on one arm only, several cases, or an arm ends otherwise than in its first valid copy. */
const goesAgainst = (copy, first, arms) => arms.some(arm => copy[arm]) && arms.some(arm => !copy[arm] || copy[arm].several || !sameEnd(copy[arm], first[arm]));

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
		if (group.rooms.length > MOST_COPIES) return;
		if (!group.settled) {
			const copies = [];
			for (const copy of group.rooms) { if (!results.has(copy.room)) break; copies.push(results.get(copy.room)); }
			Object.assign(group, judgeCopies(copies, arms));
			if (group.settled) log(`room ${repeatGroup(room.room)}: ${group.settled} in its first ${group.copies} valid copies; its copies not yet started are not played`);
		}
		if (!group.settled || group.reopened) return;
		const home = group.rooms.map(copy => results.get(copy.room)).filter(Boolean), valid = home.filter(copy => arms.every(arm => copy[arm]));
		if (!home.some(copy => goesAgainst(copy, valid[0], arms)) && !unevenRecord(valid, arms)) return;
		group.reopened = true;
		log(`room ${repeatGroup(room.room)}: open again, a copy that was already playing ended otherwise or lacks a count`);
	};
	const report = outcomes => {
		const by = new Map(outcomes.filter(Boolean).map(outcome => [outcome.room, outcome]));
		// A copy lost once and then not played again is lost evidence, not a copy left out.
		const lost = room => { const outcome = by.get(room.room); return Boolean(outcome?.lost || (outcome?.skipped && outcome.attempts > 0)); };
		return [...groups].map(([group, { settled, reopened = false, copies, rooms: all }]) => {
			const home = all.map(room => results.get(room.room)).filter(Boolean), several = home.some(copy => arms.some(arm => copy[arm]?.several));
			const counts = several ? null : Object.fromEntries(arms.map(arm => {
				const valid = home.map(copy => copy[arm]).filter(Boolean);
				return [arm, { pass: valid.filter(run => run.pass).length, valid: valid.length, deaths: valid.length && valid.every(run => run.deaths !== null) ? valid.reduce((total, run) => total + run.deaths, 0) : null }];
			}));
			return { group, settled: reopened ? null : settled, reopened, copies, planned: all.length, notPlayed: all.filter(room => by.get(room.room)?.skipped && !lost(room)).length, lost: all.filter(lost).length, counts };
		});
	};
	return { update, done: room => { const group = groups.get(repeatGroup(room.room)); return Boolean(group?.settled && !group.reopened); }, report };
}

/** The summary lines: how many rooms settled, the rooms that differ or opened again by name, and the copies not played. */
export function settleText(report) {
	const is = settled => report.filter(group => group.settled === settled), open = is(null), short = open.filter(group => group.lost).length;
	const unread = is('same').filter(group => Object.values(group.counts).some(({ deaths }) => deaths === null)).length;
	const lost = report.reduce((total, group) => total + group.lost, 0);
	const counts = group => !group.counts ? 'several cases a run, counted in their rows' : Object.entries(group.counts).map(([arm, { pass, valid, deaths }]) => `${arm} ${pass}/${valid} passed, ${deaths ?? 'unknown'} deaths`).join('; ');
	return [`rooms that stopped early: ${is('same').length} the same on every arm after ${SAME_AFTER} valid copies or more${unread ? ` (${unread} of them record no deaths)` : ''}, ${is('different').length} different after ${DIFFERENT_AFTER} or more. Played on: ${open.length}${short ? `, ${short} of them with copies lost` : ''}. ${report.reduce((total, group) => total + group.notPlayed, 0)} copies not played (--play-all plays them)${lost ? `, ${lost} copies lost: ${report.filter(group => group.lost).map(group => `${group.group} ${group.lost}`).join(', ')}` : ''}`,
		...is('different').map(group => `  different: ${group.group} (${counts(group)})`),
		...report.filter(group => group.reopened).map(group => `  NOT SETTLED AFTER ALL: ${group.group} (${counts(group)}${group.notPlayed ? `; ${group.notPlayed} copies not played` : ''}): its first ${group.copies} valid copies gave a clear answer, and a copy already playing went against it or lacks a count`)].join('\n');
}
