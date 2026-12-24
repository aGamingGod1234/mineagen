import { UNREACHED, sameVein as joinedOre } from './find-search.mjs';
import { getSwitch } from './switches.mjs';
import { harvestable } from './need-sources.mjs';
import { sameVein } from './wake-filter.mjs';

/**
 * Two stops an obtain no longer takes while it works toward the item the AI asked for (run.ownOrder, set by
 * native-tool-runtime.mjs #executeObtain): useful ore in reach (skills.orderKeepsOre) and a dip with breath to spare
 * (skills.orderKeepsDip). The kit trip an obtain adds once the item is in hand, and the AI's own walks, keep both stops.
 */

const AIR_FACT = 'player.air';
const ORE_LINES = 3;

/**
 * Whether the ore sighting ({ row, resource }) waits for the running obtain's result rather than ending it. It is kept
 * once per vein: each leg of the order notices the vein afresh. neededNames: what the task needs, asked again at the end.
 */
export function keepOre(run, lead, neededNames) {
	if (lead == null || run?.ownOrder !== true || !getSwitch('skills.orderKeepsOre').value) return false;
	run.oreSeen ??= [];
	run.oreNeeds = neededNames;
	if (!run.oreSeen.some((other) => sameVein(other.row, lead.row))) run.oreSeen.push(lead);
	return true;
}

/**
 * The obtain's result with the useful ore it passed: what is still remembered there (a mined vein is forgotten) and
 * still needed now that the order is over, nearest first, each spot once. Whether a carried tool mines it is judged from
 * the items held now: the pickaxe it was seen with may have broken since. known: seen-resources.mjs rows from the body.
 * Ore joined to a place this order gave up on is not told: one it could not reach (run.oreMissed, kept by the obtain
 * body's missPlace) or whose way in flooded (floods: obtain-runner.mjs approaches, which an obtain keeps off for a while). An older
 * order's plain miss does not count, because the body may stand on another side of the ore now. Memory holds one spot per 6 blocks (seen-resources.mjs
 * MERGE), so a second vein that close to a missed one goes untold with it.
 */
export function withOreSeen(result, run, { known = [], floods = [], needed = () => true, items = [] } = {}) {
	const missed = [...(run.oreMissed ?? []).filter((place) => place.why === UNREACHED), ...floods.map(({ source }) => source)];
	const told = new Set();
	const left = (run.oreSeen ?? []).flatMap(({ row, resource }) => {
		const near = known.filter((entry) => sameVein({ ...entry, blockId: entry.id }, row));
		const shut = joinedOre(missed.filter((place) => place.blockId === undefined || sameVein({ ...row, blockId: place.blockId }, row)), near);
		const there = near.filter((entry) => !shut.has(entry)).map((entry) => ({ entry, off: Math.hypot(entry.x - row.x, entry.y - row.y, entry.z - row.z) }))
			.sort((a, b) => a.off - b.off)[0]?.entry;
		if (there === undefined || told.has(there) || !needed(row.blockId)) return [];
		told.add(there);
		return [{ row, resource, there, mines: harvestable(row.blockId, items) }];
	}).sort((a, b) => a.there.distance - b.there.distance).slice(0, ORE_LINES);
	if (left.length === 0 || result === null || typeof result !== 'object') return result;
	const line = left.map(({ row, resource, there, mines }) => `${row.blockId.replace(/^minecraft:/, '')} x${Number.isFinite(row.visible) ? row.visible : 1} @${there.x},${there.y},${there.z}, `
		+ `${Math.round(there.distance)} from you, ${resource} still needed, ${mines ? 'your pickaxe mines it' : 'no pickaxe you carry mines it'}`).join('; ');
	return { ...result,
		message: `${result.message ?? result.reasonCode ?? 'obtain ended'}. Useful ore passed on the way and left there: ${line}${left.some(({ mines }) => mines) ? ' (travel_to @x,y,z then do_step mine @x,y,z)' : ''}` };
}

/**
 * What the body does by itself under water in an obtain (24 recorded games, 97 dips): a walk, search or dig leg turns
 * for air at once and most are out within 2 s; a fight or a vein keeps it under until the body's own rise. obtain hands
 * back by itself under a third of its air (fork-rule.mjs bodyDanger, 5 of 15 s) and the default air reflex rises at 4.5 s.
 */
export const BODY_RISE_S = 5;
/** From a danger hand-back to the AI's next body order: median 5.9 s over 194 of them (5.2 s over the 46 under water). */
export const ANSWER_S = 6;
/** The swim the body reckons with when it sees no air (ReflexSensors UNKNOWN_SWIM_S). */
export const UNSEEN_SWIM_S = 2;

/** Seconds of air at which the AI is called: its answer and the swim to the seen air fit in before the body's own rise. */
export function dipCallAir(player) {
	const swim = player?.breathable?.seconds;
	return BODY_RISE_S + ANSWER_S + (Number.isFinite(swim) ? swim : UNSEEN_SWIM_S);
}

/**
 * The sample as an obtain takes it (skills.orderKeepsDip): { payload, held }. The server raises the air fact as the head
 * goes under, whatever the air, and again at 7.5 and 3 s. Above dipCallAir the fact is taken out (the attention with it
 * when nothing else changed), so a mob, lava or fire in the same sample is still judged. A sample at or below it, or one
 * whose air is unknown, keeps its fact. After a held one the call is owed: every such sample raises the fact until the
 * obtain is really stopped or the head is out, because a mob in the same sample outranks it and a search may hold that
 * wake. A held dip that lasts into the kit trip is called at once, as a dip that starts there is.
 * While obtain hunts fish (run.diving, fish-meal.mjs catchFish, with or without the switch) it comes up for air by itself:
 * the call waits for the air at which obtain hands back anyway.
 */
export function orderDip(payload, player, run) {
	const same = { payload, held: false };
	if (run === undefined || run === null || payload == null || player == null || run.diving !== true && !getSwitch('skills.orderKeepsDip').value) return same;
	if (player.underWater !== true || run.interruptedBy != null) { run.dipHeld = false; return same; }
	const facts = Array.isArray(payload.changedFacts) ? payload.changedFacts : [];
	const raised = facts.includes(AIR_FACT);
	const callAir = run.diving === true ? BODY_RISE_S : run.ownOrder === true ? dipCallAir(player) : Infinity;
	if (Number.isFinite(player.airSecondsLeft) && player.airSecondsLeft > callAir) {
		if (!raised) return same;
		run.dipHeld = true;
		const changedFacts = facts.filter((fact) => fact !== AIR_FACT);
		const named = typeof payload.trigger === 'string' && payload.trigger.trim().length > 0;
		return { payload: { ...payload, changedFacts, ...(changedFacts.length === 0 && !named ? { attention: false } : {}) }, held: true };
	}
	if (run.dipHeld !== true || raised) return same;
	const { sampleOnly: _sampleOnly, ...rest } = payload;
	return { payload: { ...rest, attention: true, changedFacts: [...facts, AIR_FACT] }, held: false };
}

/** The sample's payload as the running obtain takes it (orderDip); a held dip joins the AI's next input and is traced. */
export function withoutOrderDip(payload, { record, observation, player, runtime, wakeFilter, trace }) {
	const dip = orderDip(payload, player, runtime.orderRun?.(record));
	if (dip.held) {
		wakeFilter.fold(record.agentId, 'drowning', observation, runtime.reflexEvents(record));
		trace({ agentId: record.agentId, goalRevision: record.goalRevision, trigger: 'drowning', verdict: 'hold', reason: `obtain runs on: ${player.airSecondsLeft} s of air`, steer: true });
	}
	return dip.payload;
}
