// The breakdown count: how often a job the bot started ended not done. The same rule scores one body action in a random
// place (classifyMove) and a whole recorded game (classifyMove, then laterFinished for its sensible stops;
// scripts/quality/breakdown-count.mjs).
// A breakdown is a job that ended not done, a death, lost kit, or stuck. A sensible stop (lava ahead, a mob close) is
// right at that moment, so it is counted apart and is a breakdown only when its job is never finished.
// Every reason code is listed by hand from the code that emits it. A code nobody listed is 'unknown', never 'done'.

const DONE = 'done', STOP = 'sensible-stop', BROKE = 'broke', SUPERSEDED = 'superseded', UNKNOWN = 'unknown';
export const MOVE_TYPES = Object.freeze(['travel_to', 'dig_to']);
const move = (cls, why) => Object.freeze({ class: cls, why });

/** Every code travel_to and dig_to can end with: its class and why. */
export const MOVE_CODES = Object.freeze({
	// The job's own end.
	ARRIVED: move(DONE, 'the body stands within the asked distance of the place'),
	DESTINATION_REACHED: move(DONE, 'a remembered-path walk ended on the place or through the portal it aimed at'),
	DIG_GOAL_REACHED: move(DONE, 'the dig reached its height or place'),
	TARGET_SEEN: move(DONE, 'the caller asked to stop when this block came into view, and it did'),
	// Reported as a success, but the asked place was not reached.
	DIG_LIMIT_REACHED: move(STOP, 'the caller\'s block limit ran out before the goal; done only for a tunnel ordered by heading and length, which has no other goal'),
	OPEN_SKY_REACHED: move(STOP, 'the climb came out under open sky below the asked height'),
	// Danger ahead: stopping is right, the job is still open.
	LAVA_AHEAD: move(STOP, 'lava beside or under the next cell'),
	LAVA_INCOMING: move(STOP, 'seen lava was flowing into the cell the body stood in, so it backed out'),
	LAVA_OPENED: move(STOP, 'a mined block let lava in'),
	LAVA_STEP: move(STOP, 'the next step was beside lava'),
	LAVA_FLOW: move(STOP, 'lava was flowing across the way'),
	TUNNEL_LAVA_PLUGGED: move(STOP, 'lava came into the tunnel and was plugged'),
	TUNNEL_FLOODED: move(STOP, 'water or lava flowed into the tunnel, so it backed out'),
	WATER_AHEAD: move(STOP, 'a body of water ahead, or the eyes are under water'),
	HOSTILE_NEAR: move(STOP, 'a hostile mob came close'),
	CAVE_OPENING: move(STOP, 'the next step drops into a cave or has no floor'),
	UNSEEN_BELOW: move(STOP, 'the drop under the floor cannot be seen'),
	FALLING_BLOCKS: move(STOP, 'sand or gravel kept falling into the dig'),
	DAMAGE_TAKEN: move(STOP, 'the body was hurt while digging'),
	TRAVEL_DAMAGED: move(STOP, 'the body was hurt while walking'),
	NAVIGATION_DAMAGED: move(STOP, 'the body was hurt on this leg'),
	LOW_HEALTH: move(STOP, 'health fell to the trip\'s limit'),
	LOW_HEALTH_BAILOUT: move(STOP, 'a fight on the way was left at low health'),
	LOW_FOOD: move(STOP, 'too hungry to sprint or heal'),
	BREATH_NOT_COVERED: move(STOP, 'the swim is longer than the breath left'),
	BREATH_LOW: move(STOP, 'breath ran low, so it went up for air'),
	AIR_RESERVE_REACHED: move(STOP, 'air fell to the reserve'),
	VOID_EDGE: move(STOP, 'the next step was over the void'),
	// Ended not done.
	IN_LAVA: move(BROKE, 'the body got into lava'),
	ON_FIRE: move(BROKE, 'the body got into fire'),
	AGENT_DEAD: move(BROKE, 'the body died on the way'),
	NO_ROUTE: move(BROKE, 'no way on was found, or no progress for a while'),
	NO_PATH: move(BROKE, 'no path was found'),
	NO_SEEN_ROUTE: move(BROKE, 'no seen way on after looking again'),
	NO_STANDABLE_PATH: move(BROKE, 'no place to stand at the target'),
	NO_PROGRESS: move(BROKE, 'the walk stopped gaining on its path'),
	PATH_BLOCKED: move(BROKE, 'the walk could not recover from repeated stalls'),
	PATH_LIMIT_REACHED: move(BROKE, 'the path search ran out'),
	REACHED_FRONTIER: move(BROKE, 'the seen path ended short of the place'),
	DESTINATION_NEAR_UNVERIFIED: move(BROKE, 'close, but not standing at the place'),
	STALLED_IN_PLACE: move(BROKE, 'the feet did not move and nothing was mined or placed'),
	SNEAK_HOLDS_EDGE: move(BROKE, 'crouching held the body at an edge'),
	MISSED_LANDING: move(BROKE, 'a jump did not land where planned'),
	DISPLACED: move(BROKE, 'the body was pushed off its path'),
	SURFACE_NOT_FOUND: move(BROKE, 'swimming, no surface was found'),
	BUILD_FAILED: move(BROKE, 'a bridge, pillar or tunnel step could not be made'),
	OUT_OF_BLOCKS: move(BROKE, 'no block left to build on with'),
	NO_FLOOR: move(BROKE, 'a hole under the next step could not be filled'),
	NO_PLACEMENT_SUPPORT: move(BROKE, 'nothing to place a block against'),
	INVENTORY_FULL: move(BROKE, 'a full bag ended the whole move'),
	NO_TOOL: move(BROKE, 'no carried tool for the block'),
	TOOL_WORN: move(BROKE, 'the tools for the block are nearly broken'),
	ORE_TOOL_REQUIRED: move(BROKE, 'an ore in the way needs a better tool'),
	UNBREAKABLE: move(BROKE, 'the block in the way cannot be broken'),
	DIG_STUCK: move(BROKE, 'the dig could not reach, see or step into its next cell'),
	INVALID_DIG_GOAL: move(BROKE, 'the goal does not fit the dig\'s shape'),
	TRAVEL_TIMEOUT: move(BROKE, 'the time given ran out before arrival'),
	ACTION_TIMED_OUT: move(BROKE, 'the time given ran out before the dig\'s goal'),
	ACTION_TIMEOUT: move(BROKE, 'the time given ran out'),
	HELD_BY_REFLEX: move(BROKE, 'reflexes held the body so long the move could not run'),
	PORTAL_NOT_REACHED: move(BROKE, 'could not step into the portal'),
	PORTAL_NOT_CROSSED: move(BROKE, 'stood in the portal and did not cross'),
	DIMENSION_TRANSITION: move(BROKE, 'a portal took the body somewhere else before the place was reached'),
	ACTION_DIMENSION_CHANGED: move(BROKE, 'the body changed dimension during the walk'),
	UNSUPPORTED_NAVIGATION_MODE: move(BROKE, 'riding or gliding, so it could not walk'),
	SEARCH_BOUNDARY: move(SUPERSEDED, 'the search reached the edge of the circle its caller drew; the caller moves on'),
	// A fight on the way that failed and ended the trip.
	TARGET_ESCAPED: move(BROKE, 'a fight on the way ended the trip'),
	TARGET_UNREACHABLE: move(BROKE, 'a fight on the way ended the trip'),
	APPROACH_BLOCKED: move(BROKE, 'a fight on the way ended the trip'),
	FIGHT_TIMED_OUT: move(BROKE, 'a fight on the way ended the trip'),
	// Called off from outside the body; a cancel by death is a breakdown (see classifyMove).
	ACTION_CANCELLED: move(SUPERSEDED, 'called off by the AI or by the order it was part of'),
});

// Codes that mean the job is over only when the body itself says it succeeded.
const SUCCESS_CODES = new Set(['ARRIVED', 'DESTINATION_REACHED', 'DIG_GOAL_REACHED', 'TARGET_SEEN', 'DIG_LIMIT_REACHED', 'OPEN_SKY_REACHED']);

/** Whether a tunnel was ordered by heading and length alone, so digging that length is the whole job. */
export const lengthOnlyTunnel = args => args?.pattern === 'tunnel' && args.x === undefined && args.z === undefined;

/**
 * One travel_to or dig_to result: 'done', 'sensible-stop', 'broke', 'superseded', or 'unknown' for a code or a
 * code-and-state pair nobody listed. args (the action's own arguments) is optional; only a dig that ran out of its
 * block limit reads it.
 */
export function classifyMove({ actionType, state, reasonCode, message = '', args = null } = {}) {
	const row = Object.hasOwn(MOVE_CODES, reasonCode ?? '') ? MOVE_CODES[reasonCode] : null;
	if (!MOVE_TYPES.includes(actionType) || row === null) return UNKNOWN;
	if (SUCCESS_CODES.has(reasonCode) !== (state === 'SUCCEEDED')) return UNKNOWN;
	if (reasonCode === 'ACTION_CANCELLED' && /Lifecycle changed to DEAD/.test(message ?? '')) return BROKE;
	if (reasonCode === 'DIG_LIMIT_REACHED' && lengthOnlyTunnel(args)) return DONE;
	return row.class;
}

/** Every code a get-item order can end with when the item is not in hand: its class and why. */
export const ORDER_CODES = Object.freeze({
	OBTAINED: move(DONE, 'the asked number is in hand'),
	DANGER: move(STOP, 'a mob or another danger came up'),
	LOW_HEALTH: move(STOP, 'low health'),
	NIGHT: move(STOP, 'night on open ground without armour'),
	NEEDED_ORE_IN_REACH: move(BROKE, 'put down for useful ore close by; no danger, the order just ended'),
	SEARCH_STALLED: move(BROKE, 'the search made no progress for minutes'),
	HELD_BY_REFLEX: move(BROKE, 'reflexes held the body so long the order could not run'),
	NO_SOURCE: move(BROKE, 'no source of the item was found or reached'),
	OBTAIN_STUCK: move(BROKE, 'the order ran out of steps that work'),
	OBTAIN_TIMEOUT: move(BROKE, 'the time given ran out'),
	NO_WAY: move(BROKE, 'no way to make the item from here'),
	NO_TOOL: move(BROKE, 'no carried tool for a needed block'),
	TOOL_WORN: move(BROKE, 'the tool for a needed block is nearly broken'),
	NO_SUCH_ITEM: move(BROKE, 'the asked item does not exist'),
	OBSERVATION_UNAVAILABLE: move(BROKE, 'the order could not see the world any more'),
	CANCELLED: move(SUPERSEDED, 'called off by the AI'),
});

/** One get-item order. The item in hand decides, whatever the code says: some orders are stopped on an extra trip after it. */
export function classifyOrder({ reasonCode, held, asked } = {}) {
	if (!Object.hasOwn(ORDER_CODES, reasonCode ?? '')) return UNKNOWN;
	if (Number.isFinite(held) && Number.isFinite(asked)) {
		if (held >= asked) return DONE;
		if (reasonCode === 'OBTAINED') return UNKNOWN;
	}
	return ORDER_CODES[reasonCode].class;
}

// A walk's own default distance to its place, and how far off a dig's height still counts as that height. A later move within PLACE_BLOCKS counts
// as got there even when the stopped walk asked for 1 or 2: the count asks whether the job was over, not whether the last step was exact.
const PLACE_BLOCKS = 3, HEIGHT_BLOCKS = 2;
// A later walk or dig this long after a stop still belongs to the stopped job; past it, passing by is chance.
export const RESUME_MS = 600_000;
const N = '(-?[\\d.]+)';
const WALK_AT = new RegExp(`; at ${N},${N},${N}; (\\d+) blocks left to the target \\(yaw (-?\\d+)\\)(?:, (-?\\d+) above)?`);
const DIG_AT = new RegExp(`(?:^|[.;] )At ${N},${N},${N}, (\\w+)`);
// The short walks: not counted as jobs here, but arriving with one can finish a stopped job.
export const SHORT_WALKS = Object.freeze(['move_to', 'navigate_to']);
const STOPPED_AT = new RegExp(`; stopped at ${N},${N},${N}`);
const RETRACED = new RegExp(`^Retraced .*?; target ${N},${N},${N}`);
// A remembered-path walk that stops names its next waypoint and the distance to that, not the place it was sent to.
const RETRACE_STOP = /^Retrace /;
const point = (m, i = 1) => ({ x: Number(m[i]), y: Number(m[i + 1]), z: Number(m[i + 2]) });

/**
 * Where a move ended and where it was going, from its message and (when known) its arguments. target has x and z, a y,
 * or both; slack is how far off a target worked out from a rounded distance and bearing can be. null means not on record.
 */
export function movePlaces({ message = '', args = null } = {}) {
	const text = message ?? '';
	const walk = WALK_AT.exec(text), dig = DIG_AT.exec(text), retraced = RETRACED.exec(text), short = STOPPED_AT.exec(text);
	const end = walk ? point(walk) : retraced ? point(retraced) : dig ? point(dig) : short ? point(short) : null;
	const given = {};
	for (const axis of ['x', 'y', 'z']) if (Number.isFinite(args?.[axis])) given[axis] = args[axis];
	let target = null, slack = 0;
	if (given.x !== undefined && given.z !== undefined || given.y !== undefined) target = given;
	else if (retraced) target = point(retraced);
	else if (walk && !RETRACE_STOP.test(text)) {
		const left = Number(walk[4]), yaw = Number(walk[5]) * Math.PI / 180;
		target = { x: end.x - Math.sin(yaw) * left, z: end.z + Math.cos(yaw) * left };
		if (walk[6] !== undefined) target.y = end.y + Number(walk[6]);
		// Half a block and half a degree of rounding.
		slack = 0.7 + left * 0.009;
	}
	return { end, target, slack };
}

function reaches(stop, end) {
	const { target, slack } = stop, tolerance = Math.max(PLACE_BLOCKS, stop.tolerance ?? 0);
	if (target.x !== undefined && target.z !== undefined) {
		if (Math.hypot(end.x - target.x, end.z - target.z) > tolerance + slack) return false;
		return target.y === undefined || Math.abs(end.y - target.y) <= Math.max(HEIGHT_BLOCKS, stop.tolerance ?? 0) + slack;
	}
	// A height alone: at it, or past it in the direction the dig was going.
	if (Math.abs(end.y - target.y) <= HEIGHT_BLOCKS) return true;
	return stop.end !== null && Math.sign(target.y - stop.end.y) === Math.sign(end.y - target.y);
}

/**
 * Whether the job a move left open was finished by a later move: one that itself ended done and ended at the same place
 * (or height). Rows are { actionType, state, reasonCode, message, args, at }, at in ms. Returns that move, undefined when
 * there is none, or null when the stop's place is not on record.
 */
export function finishedBy(stop, later, { withinMs = RESUME_MS } = {}) {
	const places = movePlaces(stop);
	if (places.target === null) return null;
	const open = { ...places, tolerance: stop.args?.tolerance };
	return later.find((row) => {
		if (row.at !== undefined && stop.at !== undefined && (row.at <= stop.at || row.at - stop.at > withinMs)) return false;
		const arrived = SHORT_WALKS.includes(row.actionType) && row.state === 'SUCCEEDED' && row.reasonCode === 'DESTINATION_REACHED';
		if (!arrived && classifyMove(row) !== DONE) return false;
		const { end } = movePlaces(row);
		return end !== null && reaches(open, end);
	});
}

/** finishedBy as true, false or null. */
export const laterFinished = (stop, later, options) => { const by = finishedBy(stop, later, options); return by === null ? null : by !== undefined; };

/** Whether a later order (rows in time order) ended with at least the number of this item the open one asked for. */
export const orderLaterFinished = (open, later) => later.some((row) => row.item === open.item && row.held >= open.asked);

/**
 * The verdict on a job once the rest of the run is known: 'finished', 'finished-later', 'breakdown', 'superseded' or
 * 'unknown'. A sensible stop finished later is one finished job; one never finished is a breakdown.
 */
export function jobVerdict(cls, finishedLater) {
	if (cls === DONE) return 'finished';
	if (cls === STOP) return finishedLater ? 'finished-later' : 'breakdown';
	return cls === BROKE ? 'breakdown' : cls;
}

// Stuck: this long with jobs ending and none of them finished.
export const STUCK_MS = 600_000;

/**
 * Stretches of STUCK_MS or more between two finished jobs (or the start, or the end) in which at least three jobs ended
 * not done. jobs are { at, cls } in time order. Time with no failed job (a night in bed, long thinking) is not stuck.
 */
export function stuckStretches(jobs, { from, to, stuckMs = STUCK_MS } = {}) {
	const out = [];
	let start = from, failed = 0;
	const close = (at) => {
		if (at - start >= stuckMs && failed >= 3) out.push({ from: start, to: at, failed });
		start = at;
		failed = 0;
	};
	for (const job of jobs) {
		if (job.cls === DONE) close(job.at);
		else if (job.cls === BROKE || job.cls === STOP) failed++;
	}
	close(to);
	return out;
}
