import { completeInventory, goalOf, verifyOrder } from './order-evidence.mjs';
import { nativeSteerInterruption } from './danger-lines.mjs';
import { harvestable, MINE_REACH } from './need-sources.mjs';
import { cellKey, directBlockEvidence, liveSample } from './fact-provenance.mjs';
import { survivalDangerShown } from './observation-facts.mjs';

const slow = new Set(['travel_to', 'dig_to', 'mine', 'build', 'build_shelter']);
const movement = new Set(['travel_to', 'dig_to', 'navigate_to', 'move_to']);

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

function safe(observation, moving = false) {
	const player = observation?.player;
	// Walking down a step briefly looks like falling. Never authorize a send in
	// midair, and still cancel for an actual fall, damage or any other hazard.
	const shortStep = moving && player?.onGround === false && player.fallDistance > 0 && player.fallDistance <= 1;
	return (moving || player?.onGround !== false) && liveSample(observation) && player?.health > 8 && nativeSteerInterruption({ observation }) !== 'danger'
		&& !survivalDangerShown(shortStep ? { ...player, fallDistance: 0 } : player);
}

function needsPlan(slot, tool) {
	return slot.invited || slot.counted || tool.actionType === 'mine_vein';
}

// A cancelled or spent slot stays until the next offer so a late answer
// cannot become an unconditional order.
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
		const slot = { turnId, goalRevision, epoch, oreOrLog, invited, counted, moving, chained: Boolean(request.plan),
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
		if (!slot?.invited || slot.cancelled || slot.claimed || slot.after !== actionId) return null;
		if (slot.oreOrLog) return 'Plan one next step now. If gathering this block, send suggestedStep as do_step now. It waits for safe arrival and verifies the block and tool. Otherwise end your turn.';
		return 'Plan one next step now while this runs. If success alone makes it safe, send one background do_step this turn (automatically waits for this action to succeed). No keepGoing or reflex changes. If you need new facts, end your turn.';
	}

	suggestedStep(agentId, actionId) {
		const slot = this.#slots.get(agentId);
		if (!slot?.oreOrLog || slot.cancelled || slot.claimed || slot.after !== actionId) return null;
		const { x, y, z } = slot.order.target;
		return { verb: 'mine', target: { x, y, z }, why: `Mine the visible ${slot.oreOrLog.slice(10)} after reaching it.` };
	}

	claim({ agentId, turnId, tool }) {
		const slot = this.#slots.get(agentId);
		if (!slot || tool.step?.verb === 'escape') return null;
		// Only a step in the inviting turn can omit the handle. Naming the
		// predecessor explicitly carries its checks across turns and tool forms.
		const explicit = tool.after === slot.after;
		if (!explicit) {
			if (slot.turnId !== turnId || !tool.step) return null;
			if (!slot.invited) return slot.chained ? false : null;
		}
		if (!needsPlan(slot, tool)) return null;
		const supported = tool.kind === 'start_action' || (explicit && tool.kind === 'action');
		if (slot.claimed || slot.cancelled || !supported || tool.keepGoing || tool.reflexes
			|| (tool.after !== undefined && tool.after !== slot.after)) return false;
		if (tool.actionType === 'mine_vein') {
			const key = cellKey(tool.arguments);
			if (!slot.moving || (!explicit && !slot.oreOrLog) || (slot.mineCells && !slot.mineCells.has(key))) return false;
			slot.mineKey = key;
		}
		slot.claimed = true;
		return slot;
	}

	// A receipt can outlive its movement evidence. Never fall back to bare
	// success if the count or mine checks have expired with the old body.
	allowsUnclaimed(agentId, predecessor, tool) {
		if (!movement.has(predecessor.actionType)) return true;
		const slot = this.#slots.get(agentId);
		return slot?.after === predecessor.actionId && !needsPlan(slot, tool);
	}

	// A successful move can leave its pickup on the ground. Only a newer server
	// push can authorize the next command. Requested snapshots can arrive late.
	ended(agentId, payload, previousSequence) {
		const slot = this.#slots.get(agentId);
		if (!slot || slot.after !== payload.actionId) return;
		if (payload.state !== 'SUCCEEDED' || payload.executionStarted === false
			|| (slot.sightBlock && payload.reasonCode !== 'TARGET_SEEN')) return this.cancel(agentId);
		// A heading-only tunnel can finish at its limit. With a destination
		// this result means the body ran out of blocks before it got there.
		const { verb, target } = slot.order;
		if (verb === 'dig_to' && payload.reasonCode === 'DIG_LIMIT_REACHED'
			&& (target.pattern !== 'tunnel' || target.x !== undefined || target.z !== undefined)) return this.cancel(agentId);
		slot.end = { sequence: payload.eventSequence ?? previousSequence, at: payload.observedAtEpochMs ?? payload.actionObservation?.observedAtEpochMs };
	}

	async wait(slot) {
		if (slot.cancelled || slot.confirmed || !slot.end) return;
		let timer;
		try {
			await Promise.race([slot.ready.promise, new Promise(resolve => { timer = setTimeout(resolve, 500); })]);
		} finally { clearTimeout(timer); }
	}

	observe(agentId, latest, forced) {
		const slot = this.#slots.get(agentId);
		if (!slot || slot.cancelled) return;
		const { observation, goalRevision, goal } = latest;
		if (goalRevision !== slot.goalRevision || goal !== slot.goal || !safe(observation, !slot.end && slot.order.verb === 'travel_to')
			|| observation.player.health < slot.health || observation.world?.dimension !== slot.dimension
			|| observation.world?.worldId !== slot.world) return this.cancel(agentId);
		// Only a newer push can confirm. After that even an inspection may veto
		// a step, but it can never restore lost evidence.
		if (!slot.confirmed && (!slot.end || forced || !(latest.eventSequence > slot.end.sequence)
			|| (Number.isFinite(slot.end.at) && !(observation.observedAtEpochMs >= slot.end.at)))) return;
		if (slot.counted && verifyOrder(slot.order, null, observation).status !== 'met') return this.cancel(agentId);
		if (slot.moving && (!slot.claimed || slot.mineKey) && slot.mineCells?.size !== 0) {
			// An offered vein is pinned from the start. Otherwise the first
			// fresh push establishes the reachable cells and their identities.
			const cells = new Map();
			for (const [key, block] of directBlockEvidence(observation)) {
				if (slot.mineKey && key !== slot.mineKey) continue;
				if (slot.sightBlock && block.blockId !== slot.sightBlock) continue;
				if (slot.mineCells && slot.mineCells.get(key) !== block.blockId) continue;
				if (mineableBlock(block, observation, true)) cells.set(key, block.blockId);
			}
			slot.mineCells = cells;
			if (slot.mineKey && !cells.has(slot.mineKey)) return this.cancel(agentId);
		}
		if (slot.confirmed) return;
		slot.confirmed = true;
		slot.ready.resolve();
	}

	cancel(agentId) {
		const slot = this.#slots.get(agentId);
		if (!slot) return;
		slot.cancelled = true;
		slot.ready.resolve();
	}

	forget(agentId) { this.cancel(agentId); this.#slots.delete(agentId); }

	valid(slot, record, epoch, receipt) {
		const end = receipt?.actionObservation;
		if (end?.player && (!safe(end) || end.player.health < slot.health)) return false;
		if (end?.world?.dimension != null && end.world.dimension !== slot.dimension) return false;
		if (end?.world?.worldId != null && end.world.worldId !== slot.world) return false;
		return this.#slots.get(record.agentId) === slot && slot.confirmed && (!slot.mineKey || slot.mineCells?.has(slot.mineKey)) && !slot.cancelled && epoch === slot.epoch
			&& record.goalRevision === slot.goalRevision && (record.currentGoal ?? null) === slot.goal
			&& receipt?.source === 'server_action_result' && receipt.state === 'SUCCEEDED';
	}
}
