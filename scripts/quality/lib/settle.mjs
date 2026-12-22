// Stops playing a room's repeats once its answer is clear (room-batch.mjs, for comparisons of two or more arms).
//
// Most practice rooms give the same result every time they are played, so the tenth copy rarely says more than the third.
// Copies of a room (ROOM.c1, ROOM.c2, ... or ROOM-r1, ...) are read in their planned order. Reading stops when
//   same: the first 3 valid copies ended the same way on every arm (and no arm took more damage in all 3 of them), or
//   different: the first 5 valid copies split cleanly: every arm repeats itself, and at least one arm differs.
// A room that ends one way once and another way the next time is never stopped: it plays every copy listed.
//
// What that does to a 10-a-side comparison judged by Fisher's test at p < 0.05 (exact, coordinator/test/settle.test.mjs):
// the chance of calling two equal arms different goes from at most 1.3% to at most 1.4%, and the chance of seeing a room
// that always passed drop to half its passes goes from 62% to 59%.
//
// A copy still playing holds the reading back, so which copies finish first cannot choose the answer. An invalid or lost
// copy counts as no copy.
import path from 'node:path';
import { armResult, copyNumber, copyOrder, lineScript, repeatGroup, roomBar } from './room-batch-core.mjs';

export const SAME_AFTER = 3, DIFFERENT_AFTER = 5;

/**
 * The state of one room from its valid copies in order. copies: [{ ARM: { result, damage } }], result being how the
 * copy ended (any string) and damage a number or null when unknown. Returns { settled: null | 'same' | 'different', copies }.
 */
export function judgeCopies(copies, arms) {
	const steady = (arm, n) => copies.slice(0, n).every(copy => copy[arm].result === copies[0][arm].result);
	for (let n = SAME_AFTER; n <= copies.length; n++) {
		if (!arms.every(arm => steady(arm, n))) return { settled: null, copies: copies.length };
		const same = arms.every(arm => copies[0][arm].result === copies[0][arms[0]].result);
		if (same && !hurtMore(copies.slice(0, n), arms)) return { settled: 'same', copies: n };
		if (!same && n >= DIFFERENT_AFTER) return { settled: 'different', copies: n };
	}
	return { settled: null, copies: copies.length };
}

/** Whether the arms are a comparison: they play another jar, or some room gives them another command. Equal arms are repeats. */
export const armsDiffer = ({ jars, rooms }) => new Set(jars).size > 1 || rooms.some(room => new Set(room.lines.map(({ env, args }) => JSON.stringify([Object.entries(env).sort(), args]))).size > 1);

/** Whether one arm took more damage in every copy than another arm took in any. Unknown damage says nothing. */
function hurtMore(copies, arms) {
	const ranges = arms.map(arm => copies.map(copy => copy[arm].damage)).filter(list => list.every(Number.isFinite))
		.map(list => ({ low: Math.min(...list), high: Math.max(...list) }));
	return ranges.some(a => ranges.some(b => a.low > b.high));
}

/**
 * Watches a batch. update(room, outcome) reads a copy that came home; done(room) says whether its group is settled, so
 * the queue leaves the copy out; report() lists every group with what was read.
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
		const read1 = arm => read(path.join(out, 'rooms', room.room, arm), outcome.arms?.[arm] ?? {}, { linePlanned: room.plannedByArm?.[arm] ?? room.planned, script: lineScript(room, arm), code, bar: roomBar(meta, room.room) });
		const found = outcome?.lost ? null : await Promise.all(arms.map(read1));
		results.set(room.room, found && found.every(Boolean) ? Object.fromEntries(arms.map((arm, i) => [arm, found[i]])) : null);
		const key = repeatGroup(room.room), group = groups.get(key);
		if (!group || group.settled) return;
		const copies = [];
		for (const copy of group.rooms) {
			if (!results.has(copy.room)) break;
			if (results.get(copy.room)) copies.push(results.get(copy.room));
		}
		const state = judgeCopies(copies, arms);
		group.copies = state.copies;
		if (!state.settled) return;
		group.settled = state.settled;
		group.ends = Object.fromEntries(arms.map(arm => [arm, copies[0][arm].result]));
		log(`room ${key}: ${state.settled} on every one of its first ${state.copies} valid copies; its other copies are not played`);
	};
	return {
		update,
		done: room => Boolean(groups.get(repeatGroup(room.room))?.settled),
		report: () => [...groups].map(([group, { settled, copies, ends, rooms: all }]) => ({ group, settled, copies, planned: all.length, ends: ends ?? null })),
	};
}

/** The summary lines: how many rooms settled, the rooms that differ by name, and the copies saved. */
export function settleText(report, skipped) {
	const same = report.filter(group => group.settled === 'same').length, different = report.filter(group => group.settled === 'different');
	const lines = [`rooms settled early: ${same} the same on every arm (${SAME_AFTER} valid copies or more), ${different.length} different (${DIFFERENT_AFTER} or more); ${report.length - same - different.length} played every copy listed. ${skipped} copies not played (--play-all plays them)`];
	for (const group of different) lines.push(`  ${group.group}: ${Object.entries(group.ends).map(([arm, end]) => `${arm} ${end}`).join(', ')}, ${group.copies} of ${group.copies} copies each`);
	return lines.join('\n');
}
