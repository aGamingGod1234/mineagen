// What a room batch cost on the cloud, for batch.json and the summary's cost line. A pool machine is billed from its
// start, and one lease is only part of that: `boat usage` counts every batch that ever ran on it, so each batch takes the
// share of its own lease.
import { roomVerdict } from './fixture-run.mjs';
import { repeatGroup } from './room-batch-core.mjs';

/**
 * The part of a machine's usage ({ seconds, dollars, since, until }, as `boat usage` gives it: seconds and dollars since
 * the machine started) that falls after leasedAt (epoch ms). null when the usage could not be read.
 */
export function billedShare(usage, leasedAt) {
	const since = Date.parse(usage?.since), until = Date.parse(usage?.until);
	if (!Number.isFinite(usage?.seconds) || !(until > since) || !Number.isFinite(leasedAt)) return null;
	const share = Math.min(1, Math.max(0, (until - leasedAt) / (until - since)));
	return { seconds: Math.round(usage.seconds * share), dollars: Number.isFinite(usage.dollars) ? Number((usage.dollars * share).toFixed(5)) : null };
}

/**
 * The batch's billed time over its machines, the copies that gave a valid run on every arm, and the play time of the
 * copies an early stop left out (lib/settle.mjs), each counted at the mean length of its room's played copies. seconds is
 * null when any machine's usage is unknown: a part of the bill is not the bill. null for a pool that bills nothing.
 */
export function batchCost({ machines, outcomes, merged }) {
	if (!machines.some(vm => vm.billed || vm.usage?.error)) return null;
	const total = field => machines.every(vm => Number.isFinite(vm.billed?.[field])) ? machines.reduce((sum, vm) => sum + vm.billed[field], 0) : null;
	const played = outcomes.filter(outcome => outcome && !outcome.lost && !outcome.skipped && Number.isFinite(outcome.seconds));
	// A copy is valid on an arm when it has rows there and every one of them reads PASS or FAIL.
	const validOn = (arm, room) => { const rows = merged[arm].rows.filter(row => row.room === room); return rows.length > 0 && rows.every(row => ['PASS', 'FAIL'].includes(roomVerdict(row).verdict)); };
	const lengths = new Map();
	for (const { room, seconds } of played) lengths.set(repeatGroup(room), [...lengths.get(repeatGroup(room)) ?? [], seconds]);
	const mean = list => list.reduce((sum, seconds) => sum + seconds, 0) / list.length;
	// A copy lost once and then skipped is lost evidence, not a copy the early stop saved.
	const left = outcomes.filter(outcome => outcome?.skipped && !outcome.attempts && lengths.has(repeatGroup(outcome.room)));
	return { seconds: total('seconds'), dollars: total('dollars'), playedCopies: played.length, playSeconds: played.reduce((sum, outcome) => sum + outcome.seconds, 0),
		validCopies: played.filter(outcome => Object.keys(merged).every(arm => validOn(arm, outcome.room))).length,
		leftOutCopies: left.length, leftOutSeconds: Math.round(left.reduce((sum, outcome) => sum + mean(lengths.get(repeatGroup(outcome.room))), 0)) };
}

const minutes = seconds => `${(seconds / 60).toFixed(1)} min`;

export function costText(cost) {
	const bill = cost.seconds === null ? 'unknown (a machine\'s usage could not be read)' : `${minutes(cost.seconds)}${cost.dollars === null ? '' : ` ($${cost.dollars.toFixed(4)})`}`;
	return `cost: billed ${bill}; ${minutes(cost.playSeconds)} of play over ${cost.playedCopies} copies, ${cost.validCopies} of them valid on every arm`
		+ (cost.leftOutCopies ? `; ${cost.leftOutCopies} copies left out, about ${minutes(cost.leftOutSeconds)} of play` : '');
}
