// A room batch played under a test card (verdict.mjs): judges the pairs as rooms come home and says when to stop.
//
// The verdict reads room copies in their planned order and never skips one still playing, so which copies finish first
// (short rooms, fast machines) cannot choose the verdict. Every copy plays both arms side by side on one machine; each of
// its rows is one pair. Invalid, lost and unknown rows count as no pair (lib/sequential.mjs). Once the verdict is reached,
// the batch starts no more rooms; rooms already playing finish and are reported as played after the verdict. The
// verdict is also locked in OUT/verdict-lock.json, so `verdict.mjs judge` on the folder gives the same one; a verdict
// that folder already holds for these arms stands and is reported as locked. A user's stop (Ctrl-C) ends the reading at
// the first copy it cut short, in both readers, so the moment of the stop never chooses a verdict.
//
// The live reading is verdict.mjs's own (readPairs on the batch folder, in copyOrder): the same copy names, the same
// order, the same scoring, so the live verdict and a later `judge` read the same pairs.

import { copyOrder } from './room-batch-core.mjs';
import { cardHash, cardProblems, judgeSequence, makeRule, stopped } from './sequential.mjs';
import { ROOM_FIELDS, readPairs, writeLock } from '../verdict.mjs';

/**
 * Plays rooms copy by copy across the room groups (A.c1, B.c1, A.c2, B.c2, ... and the same for -rN names), keeping the
 * commands file's order of groups and of copies within a group, so every look sees every room. This is copyOrder, the
 * order verdict.mjs reads copies in.
 */
export const interleaveCopies = rooms => copyOrder(rooms, room => room.room);

/** Problems with a card for a room batch: the card's own, then the arms and the planned pairs. */
export function roomCardProblems(card, { arms, newArm, oldArm, rooms }) {
	const problems = cardProblems(card);
	if (!newArm || !oldArm) problems.push('--card needs --new ARM and --old ARM');
	else {
		for (const arm of [newArm, oldArm]) if (!arms.includes(arm)) problems.push(`--card arm ${arm} is not one of the batch arms (${arms.join(', ')})`);
		if (newArm === oldArm) problems.push('--new and --old name the same arm');
	}
	if (card.metric?.kind === 'time') problems.push('a room card judges pass or a count; time to a milestone is for checkpoint games');
	// The room loader keeps only ROOM_FIELDS of a run, so verdict.mjs refuses a count on any other: refused here before play.
	if (card.metric?.kind === 'count' && !ROOM_FIELDS.includes(card.metric.field ?? 'deaths')) problems.push(`a room card can count only ${ROOM_FIELDS.join(', ')} (metric.field ${card.metric.field}): room runs carry no other field yet; play it without --card`);
	// A copy gives as many scored pairs as the smaller of the two compared arms plans (an @ROOM:ARM line plans its own).
	const armPlanned = (room, arm) => room.plannedByArm?.[arm] ?? room.planned ?? 1;
	const plannedPairs = rooms.reduce((total, room) => total + Math.max(1, Math.min(armPlanned(room, newArm), armPlanned(room, oldArm))), 0);
	// A room with more than one result row a run is refused before it plays: verdict.mjs cannot pair its rows yet (they
	// come in the order its cases finished; pairing by case is next work), so the batch would stop at its first reading.
	const multiRow = [...new Set(rooms.filter(room => [newArm, oldArm].some(arm => armPlanned(room, arm) > 1)).map(room => room.room.replace(/\.c\d+$/, '')))];
	if (multiRow.length) problems.push(`${multiRow.join(', ')} ${multiRow.length === 1 ? 'gives' : 'give'} more than one result row a run on a compared arm: a card cannot judge such a room yet (pairing by case is next work); play it without --card`);
	if (Number.isInteger(card.maxPairs) && plannedPairs < card.maxPairs) problems.push(`the commands file plans ${plannedPairs} pairs, fewer than the card's maxPairs ${card.maxPairs}: list more copies, or lower maxPairs`);
	return problems;
}

/**
 * Watches a batch under a card. update(planned, settled) re-judges after a room settles (planned: every room in play
 * order; settled: room name -> outcome). reached() is true once the card stopped.
 */
export function cardWatch({ card, newArm, oldArm, out, log = () => {} }) {
	const rule = makeRule(card), hash = cardHash(card);
	let final = null, latest = null, chain = Promise.resolve();
	const judge = async (planned, settled) => {
		// The settled copies as they stand before the read: one that settles during it waits for the next update. A copy
		// settled lost is one unknown pair, as `judge` reads it once the batch ends.
		const done = [...settled];
		const lost = done.filter(([, outcome]) => outcome?.lost).map(([name]) => name);
		const pairs = await readPairs(out, { newArm, oldArm, metric: card.metric, live: { names: planned.map(room => room.room), settled: done.map(([name]) => name), lost } });
		const outcomes = pairs.map(pair => pair.outcome);
		const result = judgeSequence(rule, outcomes);
		const decided = outcomes.filter(outcome => outcome !== null && outcome !== undefined).length;
		const copyOf = pair => pair.key.replace(/#\d+$/, '');
		const rooms = new Set(pairs.map(copyOf)).size;
		latest = { ...result, rooms, roomsSettled: settled.size, pairsDecided: decided, pairsRead: outcomes.length, unknownPairs: outcomes.length - decided };
		if (!final && stopped(result.verdict) && !result.ranOut) {
			// The pairs the verdict read: a reading can already hold pairs past the verdict's own, counted after it.
			const read = outcomes.slice(0, result.consumed);
			const held = await writeLock({ source: out, newArm, oldArm }, card, result, pairs);
			if (held) {
				// A verdict already locked on this folder for these arms (a `verdict.mjs judge` while the batch played) stands,
				// as `judge` gives it: the batch reports that verdict under the card it was locked under, never this one.
				const lockedRead = held.read ?? [];
				final = { ...held.result, rooms: new Set(lockedRead.map(([key]) => key.replace(/#\d+$/, ''))).size, unknownPairs: held.unknown ?? lockedRead.filter(([, outcome]) => outcome === null).length,
					lockedEarlier: true, lockedCard: held.card, lockedCardDiffers: held.cardDiffers, at: held.at ?? new Date().toISOString() };
				log(`card ${hash}: this folder already holds a verdict for ${newArm} v ${oldArm}, ${final.verdict}${held.cardDiffers ? ` under card ${held.card ?? '(unknown)'}` : ''}; it stands, so the batch reports it and starts no more rooms`);
			} else {
				final = { ...latest, rooms: new Set(pairs.slice(0, result.consumed).map(copyOf)).size, unknownPairs: read.filter(outcome => outcome === null || outcome === undefined).length, at: new Date().toISOString() };
				log(`card ${hash}: ${result.verdict} after ${result.pairs} pairs (${result.wins} won, ${result.losses} lost) from the first ${final.rooms} copies; starting no more rooms`);
			}
		}
		// What came after the verdict, counted on its own: the verdict stays frozen at its pair, the pairs past it are
		// tallied here. Each reading extends the one before, so the verdict's pair keeps its place in every later one.
		if (final) {
			const before = new Set(pairs.slice(0, final.consumed).map(copyOf));
			const later = outcomes.slice(final.consumed).filter(outcome => outcome !== null && outcome !== undefined);
			latest.after = { rooms: new Set(pairs.slice(final.consumed).map(copyOf).filter(copy => !before.has(copy))).size,
				pairs: later.length, wins: later.filter(outcome => outcome > 0).length, losses: later.filter(outcome => outcome < 0).length };
		}
		return latest;
	};
	return {
		rule, hash,
		// Every update reads, and none rejects: a reading that throws is logged, and the next update reads afresh.
		update: (planned, settled) => (chain = chain.catch(() => {}).then(() => judge(planned, settled)).catch(error => { log(`card verdict failed: ${error.message}`); return latest; })),
		reached: () => final !== null,
		/** The verdict as it stood at the stop (or at the batch's end when it never stopped), and what came after. */
		report: ({ skipped = 0, userStopped = false } = {}) => {
			const at = final ?? latest;
			const verdict = final ? final.verdict : at && stopped(at.verdict) ? at.verdict : 'RUNNING';
			// Early only when the verdict left planned copies unplayed; one reached at the last copy played to the end.
			return { rule: rule.rule, cardHash: hash, newArm, oldArm, verdict, stoppedEarly: Boolean(final) && skipped > 0, pairs: at?.pairs ?? 0, wins: at?.wins ?? 0, losses: at?.losses ?? 0,
				ties: (at?.pairs ?? 0) - (at?.wins ?? 0) - (at?.losses ?? 0), why: at?.why ?? null, roomsJudged: at?.rooms ?? 0, signP: at?.signP ?? null, unknownPairs: at?.unknownPairs ?? 0,
				afterVerdict: final ? latest?.after ?? null : null,
				// Set when the folder already held a verdict for these arms: the card that one was locked under.
				lockedEarlier: Boolean(final?.lockedEarlier), lockedCard: final?.lockedCard ?? null, lockedCardDiffers: final?.lockedCardDiffers ?? false,
				userStopped: Boolean(userStopped) && !final,
				roomsSkipped: skipped };
		},
	};
}

/** The summary line for summary.txt. */
export function cardLine(report, card) {
	const after = report.afterVerdict && report.afterVerdict.rooms > 0 ? `; ${report.afterVerdict.rooms} copies already playing finished after it (${report.afterVerdict.pairs} pairs, not counted)` : '';
	const stop = report.stoppedEarly ? `stopped early, ${report.roomsSkipped} planned copies not played`
		: report.verdict === 'RUNNING' ? (report.userStopped ? 'no verdict: the batch was stopped before the card\'s next look, and a stop locks none'
			: 'no verdict: the batch ran out of copies before the card\'s next look (invalid or lost copies use up pairs); a new batch under the same card starts its count again, so list more spare copies beyond maxPairs')
			: 'played to the end';
	const locked = report.lockedEarlier
		? `; this folder already held this verdict${report.lockedCardDiffers ? `, locked under card ${report.lockedCard ?? '(unknown)'}` : ''}, and it stands` : '';
	return `card ${report.cardHash} (${report.rule}, ${card.question ?? 'no question'}): ${report.verdict} on ${report.newArm} v ${report.oldArm} after ${report.pairs} pairs (${report.wins} won, ${report.losses} lost, ${report.ties} tied${report.unknownPairs ? `; ${report.unknownPairs} unknown, not counted` : ''})${locked}; ${stop}${after}`;
}
