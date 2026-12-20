// A checkpoint batch played under a test card (verdict.mjs): after every pass it reads the games in planned order and,
// once the card stops, the batch starts no new game. Running games finish and are reported as played after the verdict.
//
// The reading is verdict.mjs's own (readPairs on the batch folder's summary.json): repeat 1 of every save point first,
// a queued or running game ends it, so games that finish early cannot choose the verdict. The first verdict is locked
// in OUT/verdict-lock.json, so `verdict.mjs judge CARD OUT --new A --old B` gives the same one later. A lock that a
// `judge` run under another card put on the live folder is refused, never written up as this card's verdict.

import { readLock, readPairs, writeLock } from '../verdict.mjs';
import { cardHash, cardProblems, judgeSequence, makeRule, stopped } from './sequential.mjs';

// The numbers scoreGame (lib/checkpoint-batch-core.mjs) writes for every known game, which a count card can judge.
const COUNT_FIELDS = ['deaths', 'playedMinutes', 'calls', 'decisionP50Ms'];
// stopWhen keys that end a game as answered (QUESTION_ANSWERED in lib/stop-when.mjs), not as a stall.
const ANSWERING_STOPS = ['advancement', 'items', 'carried'];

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
	if (metric.kind === 'count' && metric.field !== undefined && !COUNT_FIELDS.includes(metric.field)) problems.push(`metric.field ${JSON.stringify(metric.field)} is not a count a game scores (${COUNT_FIELDS.join(', ')})`);
	const both = Object.entries(plan.savepoints ?? {}).filter(([, point]) => !point.arms || (point.arms.includes(newArm) && point.arms.includes(oldArm)));
	if (!both.length) problems.push('no save point plays both card arms');
	for (const [name, point] of both) {
		if (metric.kind !== 'count' && metric.target && !(point.targets ?? []).includes(metric.target)) problems.push(`save point ${name} does not score ${metric.target}: add it to its targets`);
		// A stall stop (stallMinutes, startStall) does not score as answered, so it is fine for a milestone. A count card
		// refuses stallMinutes: a stalled game keeps its known count from a shorter game, so an arm stuck in a death loop
		// is cut short with fewer deaths and wins pairs against an arm still playing.
		const stall = (point.stopWhen ?? plan.stopWhen ?? {}).stallMinutes;
		if (metric.kind === 'count' && stall !== undefined) problems.push(`save point ${name} stops a game after stallMinutes ${stall} with no progress, so an arm stuck in a loop has its ${metric.field ?? 'deaths'} count read from a shorter game and can win pairs while playing worse: drop stallMinutes while a count card is played`);
		const question = Object.keys(point.stopWhen ?? plan.stopWhen ?? {}).filter(key => ANSWERING_STOPS.includes(key));
		if (!question.length) continue;
		const stops = `save point ${name} stops a game once its stopWhen ${question.join(' and ')} question is answered`;
		// A game stopped once its question is answered scores every milestone it had not reached as unknown, so with a
		// question that comes before the card's milestone the only known pairs left would be misses against misses.
		if (metric.kind !== 'count' && metric.target) problems.push(`${stops}, which leaves ${metric.target} unknown in every game that answers it first: drop that stopWhen while the card is played (stallMinutes may stay)`);
		// A count is read from however long the game played, so the arm that answers sooner plays fewer minutes and scores
		// fewer deaths and calls whether or not it plays better; even decisionP50Ms then comes from a different stretch of
		// the game. Every count field is refused rather than reading each one as "on the way to the answer".
		if (metric.kind === 'count') problems.push(`${stops}, so the arm that answers sooner plays fewer minutes and its ${metric.field ?? 'deaths'} count is read from a shorter game, whether or not it plays better: drop that stopWhen while a count card is played`);
	}
	const plannedPairs = both.reduce((total, [, point]) => total + (point.repeats ?? 0), 0);
	if (Number.isInteger(card.maxPairs) && plannedPairs < card.maxPairs) problems.push(`the plan has ${plannedPairs} pairs, fewer than the card's maxPairs ${card.maxPairs}: add repeats, or lower maxPairs`);
	return problems;
}


/**
 * Watches a checkpoint batch under a card. update() re-reads the folder after a pass; finish() reads it once more after
 * the batch ended; reached() is true once no new game may start: the card stopped, or the folder's lock is another card's.
 *
 * verdict.mjs keys the lock in OUT/verdict-lock.json by the two arms only, so the first lock stands for every card. A
 * `verdict.mjs judge` run on the live folder that locks first under this card gives this card's verdict. One that locks
 * under another card (an edited card, another question) is refused: it is never written up as this card's verdict, no
 * new game starts, and the batch exits non-zero naming both cards.
 *
 * finish() runs after the batch relabelled its queued games "not started" and its running ones "not finished". Those no
 * longer end the reading (verdict.mjs reads them as unknown once a batch ended), so it can reach a verdict on pairs the
 * reading in the loop never got past. Which pairs it skips depends on when the batch ended, not on their results. It
 * locks that verdict, as `verdict.mjs judge` on the folder would, but reports it as reached at the end: only a verdict
 * a pass locked, or found locked, stopped the batch early.
 */
export function gameCardWatch({ card, newArm, oldArm, out, log = () => {} }) {
	const rule = makeRule(card), hash = cardHash(card);
	const options = { source: out, newArm, oldArm };
	let final = null, latest = null, refused = null;
	// readLock's entry, or the one writeLock found already held, go through here alike.
	const adopt = async (lock, atEnd) => {
		if (lock.cardDiffers) {
			const { verdict = null, pairs = null, wins = null, losses = null } = lock.result ?? {};
			refused = { card: lock.card ?? null, question: lock.question ?? null, verdict, pairs, wins, losses, at: lock.at ?? null };
			await log(`card ${hash}: ${refusalText(refused, { newArm, oldArm })}; starting no new game`);
			return;
		}
		final = { ...lock.result, at: lock.at, atEnd, lockedByJudge: true };
		await log(`card ${hash}: ${final.verdict} after ${final.pairs} pairs (${final.wins} won, ${final.losses} lost), locked by verdict.mjs judge${atEnd ? ', found when the batch ended' : '; starting no new game'}`);
	};
	const read = async atEnd => {
		if (final || refused) return;
		const lock = await readLock(options, card);
		if (lock) return adopt(lock, atEnd);
		const pairs = await readPairs(out, { newArm, oldArm, metric: card.metric });
		const result = judgeSequence(rule, pairs.map(pair => pair.outcome));
		latest = { ...result, pending: pairs.pending ?? null, pairsRead: pairs.length };
		if (!stopped(result.verdict) || result.ranOut) return;
		// A `judge` run on the live folder between the read above and this write locks first: its lock is adopted the same way.
		const held = await writeLock(options, card, result, pairs);
		if (held) return adopt(held, atEnd);
		final = { ...latest, at: new Date().toISOString(), atEnd, lockedByJudge: false };
		await log(`card ${hash}: ${final.verdict} after ${final.pairs} pairs (${final.wins} won, ${final.losses} lost)${atEnd ? ', reached when the batch ended' : '; starting no new game'}`);
	};
	return {
		hash,
		update: () => read(false),
		finish: () => read(true),
		reached: () => final !== null || refused !== null,
		refused: () => refused,
		/** The verdict and how it was reached (early, at the end), the refusal, or where the reading stood without one (RUNNING, as room-card.mjs writes it). */
		report: ({ notStarted = 0 } = {}) => {
			const base = { rule: rule.rule, cardHash: hash, question: card.question ?? null, newArm, oldArm, gamesNotStarted: notStarted };
			if (refused) return { ...base, verdict: 'REFUSED', stoppedEarly: false, reachedAtEnd: false, lockedUnder: refused };
			const at = final ?? latest;
			return { ...base, verdict: final ? final.verdict : 'RUNNING', stoppedEarly: Boolean(final && !final.atEnd), reachedAtEnd: Boolean(final?.atEnd),
				lockedByJudge: final?.lockedByJudge ?? false, pairs: at?.pairs ?? 0, wins: at?.wins ?? 0, losses: at?.losses ?? 0,
				ties: (at?.pairs ?? 0) - (at?.wins ?? 0) - (at?.losses ?? 0), why: at?.why ?? null, signP: at?.signP ?? null };
		},
	};
}

const refusalText = (locked, { newArm, oldArm }) => `REFUSED: verdict-lock.json already holds ${locked.verdict ?? 'a verdict'} for ${newArm} v ${oldArm}`
	+ ` locked under card ${locked.card ?? '(unknown)'}${locked.question ? ` ("${locked.question}")` : ''} by verdict.mjs judge on the live folder, not under this card;`
	+ ' that verdict answers the other card, and this folder can give this card none';

/** The summary line for summary.txt, from the report alone (--score writes it again from verdict.json). */
export function gameCardLine(report, card) {
	const head = `card ${report.cardHash} (${report.rule}, ${card.question ?? 'no question'})`;
	if (report.verdict === 'REFUSED') {
		return `${head}: ${refusalText(report.lockedUnder ?? {}, report)}. The batch started no new game after it (${report.gamesNotStarted} planned games not started): play this card again in a new batch`;
	}
	const counts = `${report.pairs} pairs (${report.wins} won, ${report.losses} lost, ${report.ties} tied)`;
	if (report.stoppedEarly) return `${head}: ${report.verdict} on ${report.newArm} v ${report.oldArm} after ${counts}; stopped early, ${report.gamesNotStarted} planned games not started`;
	if (report.reachedAtEnd) {
		return `${head}: ${report.verdict} on ${report.newArm} v ${report.oldArm} after ${counts}; reached when the batch ended, not early: the games it left unplayed (${report.gamesNotStarted} not started) read as unknown, so this reading went past pairs the batch never finished`;
	}
	return `${head}: no verdict: the batch ended before the card's next look (invalid, unknown or not-started games use up repeats: deadline, spend meter, sign-in health or STOP); a new batch under the same card starts its count again, so plan more repeats beyond maxPairs (${report.newArm} v ${report.oldArm}: ${counts} at the last look)`;
}
