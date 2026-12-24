import { nativeSteerInterruption } from './danger-lines.mjs';
import { liveSample } from './fact-provenance.mjs';
import { survivalDangerShown } from './observation-facts.mjs';
import { observationPosition } from './observed-memory-store.mjs';
import { verifyOrder } from './order-evidence.mjs';

const YAW = Object.freeze({ north: 180, south: 0, east: -90, west: 90 });

// A repeated walk or tunnel starts a new trip relative to the body. Count only
// ground covered in the requested direction. Falling or being pushed back is
// not progress. A step's requested pickup can also end the trip.
export function continuationStop(active, outcome, observation, published, until) {
	const o = observation;
	if (outcome.executionStarted !== true || outcome.physicalAttempted !== true) return 'UNVERIFIED_MOVEMENT';
	if (o?.ready !== true || !liveSample(o) || !active.worldId || !active.dimension
		|| o.world?.worldId !== active.worldId || o.world?.dimension !== active.dimension
		|| o.continuity?.rememberedSections?.some(k => ['world', 'player', 'position', 'threats'].includes(k))) return 'STALE_PLAN';
	if (!o.player || !(o.player.health > 8) || o.player.onGround === false || o.reflexes?.firing
		|| survivalDangerShown(o.player) || nativeSteerInterruption({ observation: o }) === 'danger') return 'DANGER';
	if (published && (o.currentAction?.active || o.lastResult?.actionId && o.lastResult.actionId !== active.actionId)) return 'STALE_PLAN';
	if (until?.startsWith('has:')) {
		const goal = { verb: active.actionType, target: active.arguments, until };
		const held = published ? verifyOrder(goal, null, o).status : 'unknown';
		if (held !== 'short') return held === 'met' ? 'TARGET_HELD' : 'COUNT_UNKNOWN';
	}
	const from = active.startPosition?.position;
	const to = observationPosition(published ? o : outcome.actionObservation);
	if (!from || !to) return 'NO_PROGRESS';
	const yaw = active.actionType === 'dig_to' ? YAW[active.arguments.heading] : active.arguments.yaw;
	const angle = yaw * Math.PI / 180;
	const forward = (from.x - to.x) * Math.sin(angle) + (to.z - from.z) * Math.cos(angle);
	if (forward >= 1 - 1e-6) return null;
	// Clearing a two-high tunnel one column at a time can leave the player
	// just inside the next cell. Require both the completed dig and a real
	// step into that cell. Nudging a boundary or falling doesn't qualify.
	if (active.actionType === 'dig_to' && active.arguments.pattern === 'tunnel'
		&& outcome.reasonCode === 'DIG_LIMIT_REACHED' && published && o.lastResult?.actionId === active.actionId
		&& forward >= 0.5 && Math.floor(from.y) === Math.floor(to.y)) {
		const axis = yaw === 0 || yaw === 180 ? 'z' : 'x';
		if (Math.floor(from[axis]) !== Math.floor(to[axis])) return null;
	}
	return 'NO_PROGRESS';
}
