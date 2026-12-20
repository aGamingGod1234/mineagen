// A checkpoint batch played under a test card (verdict.mjs): after every pass it reads the games in planned order and,
// once the card stops, the batch starts no new game. Running games finish and are reported as played after the verdict.
//
// The reading is verdict.mjs's own (readPairs on the batch folder's summary.json): repeat 1 of every save point first,
// a queued or running game ends it, so games that finish early cannot choose the verdict. The first verdict is locked
// in OUT/verdict-lock.json, so `verdict.mjs judge CARD OUT --new A --old B` gives the same one later.

import { readLock, readPairs, writeLock } from '../verdict.mjs';
import { cardHash, cardProblems, judgeSequence, makeRule, stopped } from './sequential.mjs';

/** Problems with a card for a checkpoint plan: the card's own, then its arms, milestone and planned pairs. */
export function gameCardProblems(card, plan, { newArm, oldArm }) {
	const problems = cardProblems(card);
	const arms = Object.keys(plan.arms ?? {});
	if (!newArm || !oldArm) problems.push('plan.card needs "new" and "old": the two arms it compares');
	else {
		for (const arm of [newArm, oldArm]) if (!arms.includes(arm)) problems.push(`card arm ${arm} is not one of the plan's arms (${arms.join(', ')})`);
		if (newArm === oldArm) problems.push('"new" and "old" name the same arm');
	}
	const metric = card.metric ?? {};
	if (metric.kind !== 'count' && !metric.target) problems.push('a checkpoint card names the milestone it is judged on in metric.target');
	const both = Object.entries(plan.savepoints ?? {}).filter(([, point]) => !point.arms || (point.arms.includes(newArm) && point.arms.includes(oldArm)));
	if (!both.length) problems.push('no save point plays both card arms');
	if (metric.kind !== 'count' && metric.target) for (const [name, point] of both) {
		if (!(point.targets ?? []).includes(metric.target)) problems.push(`save point ${name} does not score ${metric.target}: add it to its targets`);
	}
	const plannedPairs = both.reduce((total, [, point]) => total + (point.repeats ?? 0), 0);
	if (Number.isInteger(card.maxPairs) && plannedPairs < card.maxPairs) problems.push(`the plan has ${plannedPairs} pairs, fewer than the card's maxPairs ${card.maxPairs}: add repeats, or lower maxPairs`);
	return problems;
}

/** Watches a checkpoint batch under a card. update() re-reads the folder after a pass; reached() is true once it stopped. */
export function gameCardWatch({ card, newArm, oldArm, out, log = () => {} }) {
	const rule = makeRule(card), hash = cardHash(card);
	let final = null, latest = null;
	const update = async () => {
		if (final) return final;
		// A verdict locked earlier on this folder (a restarted runner) stands.
		const lock = await readLock({ source: out, newArm, oldArm }, card);
		if (lock) { final = { ...lock.result, at: lock.at, gamesAfter: 0 }; return final; }
		const pairs = await readPairs(out, { newArm, oldArm, metric: card.metric });
		const result = judgeSequence(rule, pairs.map(pair => pair.outcome));
		latest = { ...result, pending: pairs.pending ?? null, pairsRead: pairs.length };
		if (stopped(result.verdict) && !result.ranOut) {
			await writeLock({ source: out, newArm, oldArm }, card, result, pairs);
			final = { ...latest, at: new Date().toISOString() };
			await log(`card ${hash}: ${result.verdict} after ${result.pairs} pairs (${result.wins} won, ${result.losses} lost); starting no new game`);
		}
		return latest;
	};
	return {
		hash,
		update,
		reached: () => final !== null,
		/** The verdict at the stop, or where the reading stood when the batch ended without one. */
		report: ({ notStarted = 0 } = {}) => {
			const at = final ?? latest;
			const verdict = final ? final.verdict : 'RUNNING';
			return { rule: rule.rule, cardHash: hash, newArm, oldArm, verdict, stoppedEarly: Boolean(final), pairs: at?.pairs ?? 0, wins: at?.wins ?? 0, losses: at?.losses ?? 0,
				ties: (at?.pairs ?? 0) - (at?.wins ?? 0) - (at?.losses ?? 0), why: at?.why ?? null, signP: at?.signP ?? null, gamesNotStarted: notStarted };
		},
	};
}

/** The summary line for summary.txt. */
export function gameCardLine(report, card) {
	const stop = report.stoppedEarly ? `stopped early, ${report.gamesNotStarted} planned games not started` : 'the batch ended before a verdict: play more repeats under the same card';
	return `card ${report.cardHash} (${report.rule}, ${card.question ?? 'no question'}): ${report.verdict} on ${report.newArm} v ${report.oldArm} after ${report.pairs} pairs (${report.wins} won, ${report.losses} lost, ${report.ties} tied); ${stop}`;
}
