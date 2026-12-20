// A room batch played under a test card (verdict.mjs): judges the pairs as rooms come home and says when to stop.
//
// The verdict reads room copies in their planned order and never skips one still playing, so which copies finish first
// (short rooms, fast machines) cannot choose the verdict. Every copy plays both arms side by side on one machine; each of
// its rows is one pair. Invalid, lost and unknown rows count as no pair (lib/sequential.mjs). Once the verdict is reached,
// the batch starts no more rooms; rooms already playing finish and are reported as played after the verdict. The
// verdict is also locked in OUT/verdict-lock.json, so `verdict.mjs judge` on the folder gives the same one.

import { collectRuns } from './benchmark-score.mjs';
import { repeatGroup } from './room-batch-core.mjs';
import { cardHash, cardProblems, judgeSequence, makeRule, stopped } from './sequential.mjs';
import { roomPairs, writeLock } from '../verdict.mjs';

/**
 * Plays rooms copy by copy across the room groups (A.c1, B.c1, A.c2, B.c2, ...), keeping the commands file's order of
 * groups and of copies within a group, so every look sees every room.
 */
export function interleaveCopies(rooms) {
	const groups = new Map();
	for (const room of rooms) {
		const key = repeatGroup(room.room);
		if (!groups.has(key)) groups.set(key, []);
		groups.get(key).push(room);
	}
	const lists = [...groups.values()], order = [];
	for (let i = 0; order.length < rooms.length; i++) for (const list of lists) if (i < list.length) order.push(list[i]);
	return order;
}

/** Problems with a card for a room batch: the card's own, then the arms and the planned pairs. */
export function roomCardProblems(card, { arms, newArm, oldArm, rooms }) {
	const problems = cardProblems(card);
	if (!newArm || !oldArm) problems.push('--card needs --new ARM and --old ARM');
	else {
		for (const arm of [newArm, oldArm]) if (!arms.includes(arm)) problems.push(`--card arm ${arm} is not one of the batch arms (${arms.join(', ')})`);
		if (newArm === oldArm) problems.push('--new and --old name the same arm');
	}
	if (card.metric?.kind === 'time') problems.push('a room card judges pass or a count; time to a milestone is for checkpoint games');
	const plannedPairs = rooms.reduce((total, room) => total + Math.max(1, room.planned ?? 1), 0);
	if (Number.isInteger(card.maxPairs) && plannedPairs < card.maxPairs) problems.push(`the commands file plans ${plannedPairs} pairs, fewer than the card's maxPairs ${card.maxPairs}: list more copies, or lower maxPairs`);
	return problems;
}

/**
 * Watches a batch under a card. update(planned, settled) re-judges after a room settles (planned: every room in play
 * order, top-ups included; settled: room name -> outcome). reached() is true once the card stopped.
 */
export function cardWatch({ card, newArm, oldArm, out, log = () => {}, collect = collectRuns }) {
	const rule = makeRule(card), hash = cardHash(card);
	let final = null, latest = null, chain = Promise.resolve();
	const judge = async (planned, settled) => {
		const runs = await collect(out);
		const byName = new Map();
		for (const run of runs) {
			// collectRuns names a copy ROOM with copy K for ROOM.cK, and ROOM with copy 1 for a name without a copy suffix.
			for (const name of [`${run.room}.c${run.copy}`, run.copy === 1 ? run.room : null]) if (name && settled.has(name)) { (byName.get(name) ?? byName.set(name, []).get(name)).push(run); break; }
		}
		const outcomes = [], keys = [];
		let rooms = 0;
		for (const room of planned) {
			if (!settled.has(room.room)) break;
			rooms++;
			for (const pair of roomPairs(byName.get(room.room) ?? [], { newArm, oldArm, metric: card.metric })) { outcomes.push(pair.outcome); keys.push(pair.key); }
		}
		const result = judgeSequence(rule, outcomes);
		const decided = outcomes.filter(outcome => outcome !== null && outcome !== undefined).length;
		latest = { ...result, rooms, roomsSettled: settled.size, pairsDecided: decided, pairsRead: outcomes.length };
		if (!final && stopped(result.verdict) && !result.ranOut) {
			final = { ...latest, at: new Date().toISOString() };
			await writeLock({ source: out, newArm, oldArm }, card, result, keys.map((key, i) => ({ key, outcome: outcomes[i] })));
			log(`card ${hash}: ${result.verdict} after ${result.pairs} pairs (${result.wins} won, ${result.losses} lost) from the first ${rooms} copies; starting no more rooms`);
		}
		return latest;
	};
	return {
		rule, hash,
		update: (planned, settled) => (chain = chain.then(() => judge(planned, settled), error => { log(`card verdict failed: ${error.message}`); return latest; })),
		reached: () => final !== null,
		/** The verdict as it stood at the stop (or at the batch's end when it never stopped), and what came after. */
		report: ({ skipped = 0 } = {}) => {
			const at = final ?? latest;
			const verdict = final ? final.verdict : at && stopped(at.verdict) ? at.verdict : 'RUNNING';
			return { rule: rule.rule, cardHash: hash, newArm, oldArm, verdict, stoppedEarly: Boolean(final), pairs: at?.pairs ?? 0, wins: at?.wins ?? 0, losses: at?.losses ?? 0,
				ties: (at?.pairs ?? 0) - (at?.wins ?? 0) - (at?.losses ?? 0), why: at?.why ?? null, roomsJudged: at?.rooms ?? 0, signP: at?.signP ?? null,
				afterVerdict: final && latest ? { rooms: latest.rooms - final.rooms, pairs: latest.pairs - final.pairs, wins: latest.wins - final.wins, losses: latest.losses - final.losses } : null,
				roomsSkipped: skipped };
		},
	};
}

/** The summary line for summary.txt. */
export function cardLine(report, card) {
	const after = report.afterVerdict && report.afterVerdict.rooms > 0 ? `; ${report.afterVerdict.rooms} copies already playing finished after it (${report.afterVerdict.pairs} pairs, not counted)` : '';
	const stop = report.stoppedEarly ? `stopped early, ${report.roomsSkipped} planned copies not played` : report.verdict === 'RUNNING' ? 'the batch ran out of copies before a verdict: play more copies under the same card' : 'played to the end';
	return `card ${report.cardHash} (${report.rule}, ${card.question ?? 'no question'}): ${report.verdict} on ${report.newArm} v ${report.oldArm} after ${report.pairs} pairs (${report.wins} won, ${report.losses} lost, ${report.ties} tied); ${stop}${after}`;
}
