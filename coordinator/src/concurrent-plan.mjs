import { completeInventory, goalOf, verifyOrder } from './order-evidence.mjs';
import { nativeSteerInterruption } from './danger-lines.mjs';
import { harvestable, MINE_REACH } from './need-sources.mjs';
import { cellKey, directBlockEvidence, liveSample } from './fact-provenance.mjs';
import { survivalDangerShown } from './observation-facts.mjs';

const slow = new Set(['travel_to', 'dig_to', 'mine', 'build', 'build_shelter']);
const movement = new Set(['travel_to', 'dig_to', 'navigate_to', 'move_to']);
// An answer to a mob is never held back for a step that has ended or gone wrong.
const defence = /^(fight_target|fight_until|flee_from|use_ranged|block_with_shield|attack)$/;
// Named with after, these go ahead in danger, hurt or mid-chase: they are what helps then.
const urgent = tool => defence.test(tool.actionType) || /^(rest|build_shelter|use_item|escape)$/.test(tool.actionType);
// How long a queued step waits for the first view after the step before it, as a repeating walk does.
const FRESH_VIEW_MS = 1_500;
const refuse = message => ({ refused: message });
// These take a fresh look before every move of their own (they carry after only with orders.plainMeaning).
const looksItself = new Set(['obtain', 'gather', 'find']);
const sameOrder = (a, b) => a.actionType === b.actionType && JSON.stringify(a.arguments) === JSON.stringify(b.arguments);

// Offer only the exact destination. Nearby ore may be on the far side of a wall.
export function mineTarget(target, observation, arrival = false) {
	if (![target?.x, target?.y, target?.z].every(Number.isSafeInteger)) return null;
	return mineableBlock(directBlockEvidence(observation).get(cellKey(target)), observation, arrival);
}

function mineableBlock(block, observation, arrival) {
	if (!block || !/^minecraft:[a-z_]+_(?:ore|log)$/.test(block.blockId) || block.blockId === 'minecraft:nether_gold_ore') return null;
	const { player, inventory } = observation;
	if (arrival && (player?.onGround !== true || observation.continuity?.rememberedSections?.includes('player')
		|| !(Math.hypot(player.x - block.x, player.y - block.y, player.z - block.z) <= MINE_REACH))) return null;
	if (block.blockId.endsWith('_ore')) {
		// The body reserves the last two uses. Both durability representations must agree that it can dig.
		if (!completeInventory(observation) || !harvestable(block.blockId, inventory.items.filter(item =>
			(item.usesLeft === undefined || item.usesLeft > 2) && (!(item.maxDamage > 0) || item.maxDamage - (item.damage ?? 0) > 2)))) return null;
	}
	return block.blockId;
}

// Steps, jumps and stairs briefly look like falling. While the first step runs only a drop that hurts counts, and a
// hit, a hazard or a mob; a send still needs both feet down.
const HARMLESS_FALL = 3;
function safe(observation, running = false) {
	const player = observation?.player, moving = running && !(player?.fallDistance > HARMLESS_FALL);
	return (moving || player?.onGround !== false) && liveSample(observation) && player?.health > 8 && nativeSteerInterruption({ observation }) !== 'danger'
		&& !survivalDangerShown(moving ? { ...player, fallDistance: 0 } : player);
}

function needsPlan(slot, tool) {
	return slot.invited || slot.counted || tool.actionType === 'mine_vein';
}

// While the first step runs, one further step may wait for it. Once it has ended the body is free again: a step written
// as its follow-up is told once if the first went wrong, and every later one is an ordinary order.
export class ConcurrentPlans {
	#slots = new Map();

	offer(request, active, latest, epoch, originalMine = undefined) {
		const { agentId, goalRevision, turnId, tool } = request;
		const step = request.planStep ?? tool.step;
		if (!active) return null;
		const order = { verb: active.actionType ?? tool.actionType, ...step, target: active.arguments ?? tool.arguments };
		const moving = movement.has(order.verb);
		if (!moving && !slow.has(order.verb)) return null;
		// A count or sighting still matters when this action was itself queued,
		// or when the player was too hurt to invite another step at dispatch.
		const sight = order.target?.stopWhenSeen;
		const counted = order.until?.startsWith('has:');
		const invited = Boolean(step && !request.plan && !tool.after && !tool.keepGoing && !active.legChain && !step.seen && !sight && (!order.until || goalOf(order))
			&& latest?.goalRevision === goalRevision && safe(latest.observation));
		if (!invited && !moving && !counted) return null;
		const { world, player } = latest?.observation ?? {};
		const current = invited && order.verb === 'travel_to' ? mineTarget(order.target, latest.observation) : null;
		const oreOrLog = originalMine === undefined || originalMine === current ? current : null;
		this.cancel(agentId);
		const slot = { turnId, goalRevision, first: [tool, active].map(({ actionType, arguments: args }) => ({ actionType, arguments: args })), epoch, oreOrLog, invited, counted, moving, chained: Boolean(request.plan),
			after: active.actionId, goal: latest?.goal, order, ready: Promise.withResolvers(),
			world: world?.worldId, dimension: world?.dimension, health: player?.health };
		this.#slots.set(agentId, slot);
		if (sight) slot.sightBlock = sight.includes(':') ? sight : `minecraft:${sight}`;
		if (oreOrLog) slot.mineCells = new Map([[cellKey(order.target), oreOrLog]]);
		if (latest?.goalRevision !== goalRevision || !liveSample(latest.observation)) this.cancel(agentId);
		return this.invitation(agentId, active.actionId);
	}

	invitation(agentId, actionId) {
		const slot = this.#slots.get(agentId);
		if (!slot?.invited || slot.cancelled || slot.hurt || slot.claimed || slot.after !== actionId) return null;
		if (slot.oreOrLog) return 'Plan one next step now. If gathering this block, send suggestedStep as do_step now. It waits for safe arrival and verifies the block and tool. Otherwise end your turn.';
		return 'Plan one next step now while this runs. If success alone makes it safe, send one background do_step this turn (automatically waits for this action to succeed). No keepGoing or reflex changes. If you need new facts, end your turn.';
	}

	suggestedStep(agentId, actionId) {
		const slot = this.#slots.get(agentId);
		if (!slot?.oreOrLog || slot.cancelled || slot.hurt || slot.claimed || slot.after !== actionId) return null;
		const { x, y, z } = slot.order.target;
		return { verb: 'mine', target: { x, y, z }, why: `Mine the visible ${slot.oreOrLog.slice(10)} after reaching it.` };
	}

	/** The claim this order holds on the slot, null for an ordinary order, or { refused: why }. running: the body's current action id. */
	claim({ agentId, turnId, tool }, running = null) {
		const slot = this.#slots.get(agentId);
		if (!slot || tool.step?.verb === 'escape') return null;
		// Only a step in the inviting turn can omit the handle. Naming the
		// predecessor explicitly carries its checks across turns and tool forms.
		const explicit = tool.after === slot.after, runs = running === slot.after, held = slot.claimed;
		const answer = urgent(tool) && ['start_action', 'action'].includes(tool.kind);
		if (!explicit) {
			if (slot.turnId !== turnId || !tool.step) return null;
			if (!slot.invited && !slot.chained) return null;
			const lost = slot.cancelled || slot.hurt, supported = tool.kind === 'start_action' && !tool.keepGoing && !tool.reflexes;
			if (defence.test(tool.actionType) || lost && urgent(tool)) return null;
			if (held?.pending) return refuse('One step already waits for the running one. End your turn.');
			if (runs) {
				if (slot.first.some(first => sameOrder(first, tool))) return refuse('This step already runs. End your turn.');
				if (slot.cancelled) return refuse('Not queued: the step before it still runs and cannot take a follow-up now. End your turn, or stop that step first.');
				if (!slot.invited || lost) return refuse(`Not queued unseen: ${slot.trouble ?? 'the step before it still runs'}. To start it when that step ends well, send it with after:${slot.after}; or stop that step first.`);
				if (!supported || tool.after !== undefined) return refuse('Not queued: only one plain background do_step can wait for the running step. End your turn.');
			} else if (held) {
				return running && sameOrder(held.tool, tool) ? refuse('This step already runs. End your turn.') : null;
			} else {
				if (!slot.invited || slot.told || !lost && (!supported || tool.after !== undefined)) return null;
				if (lost) {
					slot.told = true;
					return refuse(`Not started: ${slot.why ?? slot.trouble}. Check the facts; the next order runs as usual.`);
				}
			}
		} else if (held && !(runs && answer && !held.urgent)) {
			return refuse(runs ? 'One step already waits for the running one. End your turn, or stop that step first.' : `after:${tool.after} was already used. Send the step without after.`);
		}
		if (!needsPlan(slot, tool) || looksItself.has(tool.kind)) return null;
		if (explicit && slot.cancelled && !answer) {
			return refuse(`Not started: ${slot.why ?? 'the evidence for it is gone'}. ${runs ? 'End your turn, or stop the running step first.' : 'Send the step without after if it is still right.'}`);
		}
		if (!['start_action', 'action'].includes(tool.kind)) return refuse('Only a single body action can wait here. Send the step without after.');
		const claim = { slot, tool, explicit, urgent: explicit && answer, after: slot.after, goalRevision: slot.goalRevision, pending: true };
		if (tool.actionType === 'mine_vein') {
			const key = cellKey(tool.arguments);
			if (!slot.moving || (!explicit && !slot.oreOrLog) || (slot.mineCells && !slot.mineCells.has(key))) return refuse('Not queued: this block has not been seen from the end of the running step.');
			claim.mineKey = key;
		}
		if (held) held.withdrawn = 'an order that answers danger took its place';
		return slot.claimed = claim;
	}

	/** The claimed step was sent or refused: it no longer holds other orders back. */
	settle(claim) { claim.pending = false; }

	/** The wait ended before the first step did. That step can still take a follow-up, this one again too. */
	release(claim) {
		if (claim.slot.claimed === claim && !claim.sent) claim.slot.claimed = null;
	}

	/** The step went to the body, or a supply trip took its place: what follows in the same order answers to its own checks. */
	sent(claim) { claim.sent = true; }

	/** Why a claimed step was not sent, for its reply. */
	lost(claim) { return claim.withdrawn ?? claim.slot.why ?? 'no fresh view confirmed it in time'; }

	/** Danger, or a stop of another kind, cut into the running call. A step not yet ended only loses what was queued unseen. */
	interrupted(agentId, danger) {
		const slot = this.#slots.get(agentId);
		if (!slot || slot.cancelled) return;
		if (slot.end) this.cancel(agentId, 'danger came first');
		else if (danger) this.#trouble(slot, 'danger came first');
	}

	#trouble(slot, why) {
		slot.hurt = true;
		slot.trouble = why;
		if (slot.claimed && !slot.claimed.explicit) slot.claimed.withdrawn = why;
	}

	// A receipt can outlive its movement evidence. Never fall back to bare
	// success if the count or mine checks have expired with the old body.
	allowsUnclaimed(agentId, predecessor, tool) {
		if (urgent(tool) || looksItself.has(tool.kind) || !movement.has(predecessor.actionType)) return true;
		const slot = this.#slots.get(agentId);
		return slot?.after === predecessor.actionId && !needsPlan(slot, tool);
	}

	// A successful move can leave its pickup on the ground. Only a newer server
	// push can authorize the next command. Requested snapshots can arrive late.
	ended(agentId, payload, previousSequence) {
		const slot = this.#slots.get(agentId);
		if (!slot || slot.after !== payload.actionId) return;
		if (payload.state !== 'SUCCEEDED' || payload.executionStarted === false
			|| (slot.sightBlock && payload.reasonCode !== 'TARGET_SEEN')) return this.cancel(agentId, `the step before it ended ${payload.reasonCode ?? payload.state}`);
		// A heading-only tunnel can finish at its limit. With a destination
		// this result means the body ran out of blocks before it got there.
		const { verb, target } = slot.order;
		if (verb === 'dig_to' && payload.reasonCode === 'DIG_LIMIT_REACHED'
			&& (target.pattern !== 'tunnel' || target.x !== undefined || target.z !== undefined)) return this.cancel(agentId, 'the dig ended before its goal');
		slot.end = { sequence: payload.eventSequence ?? previousSequence, at: payload.observedAtEpochMs ?? payload.actionObservation?.observedAtEpochMs };
	}

	async wait({ slot, urgent: now, withdrawn }) {
		if (slot.cancelled || slot.confirmed || now || withdrawn || !slot.end) return;
		let timer;
		try {
			await Promise.race([slot.ready.promise, new Promise(resolve => { timer = setTimeout(resolve, FRESH_VIEW_MS); })]);
		} finally { clearTimeout(timer); }
	}

	observe(agentId, latest, forced) {
		const slot = this.#slots.get(agentId);
		if (!slot || slot.cancelled) return;
		const { observation, goalRevision, goal } = latest;
		if (goalRevision !== slot.goalRevision || goal !== slot.goal || observation.world?.dimension !== slot.dimension
			|| observation.world?.worldId !== slot.world) return this.cancel(agentId, 'another goal or world');
		const claim = slot.claimed;
		if (!safe(observation, !slot.end)) {
			// Trouble on the way ends what was prepared unseen. A step that names its predecessor is judged on how the
			// body stands when that one has ended.
			if (!slot.end) this.#trouble(slot, 'danger or low health on the way');
			// Still in the air from a hop or a step down: the next view decides.
			else if (slot.confirmed || !safe(observation, true)) this.cancel(agentId, 'danger or low health');
			return;
		}
		// A step that names its predecessor chose to go on; one prepared unseen stops for any hurt.
		if (observation.player.health < slot.health && !claim?.explicit) this.#trouble(slot, 'the body was hurt on the way');
		// Only a newer push can confirm. After that even an inspection may veto
		// a step, but it can never restore lost evidence.
		if (!slot.confirmed && (!slot.end || forced || !(latest.eventSequence > slot.end.sequence)
			|| (Number.isFinite(slot.end.at) && !(observation.observedAtEpochMs >= slot.end.at)))) return;
		if (slot.counted && verifyOrder(slot.order, null, observation).status !== 'met') return this.cancel(agentId, `the bag does not show ${slot.order.until.slice(4)}`);
		if (slot.moving && (!claim || claim.mineKey) && slot.mineCells?.size !== 0) {
			// An offered vein is pinned from the start. Otherwise the first
			// fresh push establishes the reachable cells and their identities.
			const cells = new Map();
			for (const [key, block] of directBlockEvidence(observation)) {
				if (claim?.mineKey && key !== claim.mineKey) continue;
				if (slot.sightBlock && block.blockId !== slot.sightBlock) continue;
				if (slot.mineCells && slot.mineCells.get(key) !== block.blockId) continue;
				if (mineableBlock(block, observation, true)) cells.set(key, block.blockId);
			}
			slot.mineCells = cells;
			if (claim?.mineKey && !cells.has(claim.mineKey)) return this.cancel(agentId, 'the block, the tool or the reach for it is gone');
		}
		if (slot.confirmed) return;
		slot.confirmed = true;
		slot.ready.resolve();
	}

	cancel(agentId, why) {
		const slot = this.#slots.get(agentId);
		if (!slot) return;
		slot.why ??= why;
		slot.cancelled = true;
		slot.ready.resolve();
	}

	forget(agentId) { this.cancel(agentId); this.#slots.delete(agentId); }

	valid(claim, record, epoch, receipt) {
		const { slot } = claim;
		if (claim.withdrawn || slot.claimed !== claim || this.#slots.get(record.agentId) !== slot || epoch !== slot.epoch || record.goalRevision !== slot.goalRevision
			|| receipt?.source !== 'server_action_result' || receipt.state !== 'SUCCEEDED') return false;
		if (claim.urgent) return true;
		const end = receipt.actionObservation;
		if (end?.player && (!safe(end, true) || !claim.explicit && end.player.health < slot.health)) return false;
		if (end?.world?.dimension != null && end.world.dimension !== slot.dimension) return false;
		if (end?.world?.worldId != null && end.world.worldId !== slot.world) return false;
		return slot.confirmed && !slot.cancelled && (!claim.mineKey || slot.mineCells?.has(claim.mineKey)) && (record.currentGoal ?? null) === slot.goal;
	}
}
