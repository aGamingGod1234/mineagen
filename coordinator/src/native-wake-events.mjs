const PROTECTED_TRIGGERS = new Set(['damage', 'threat', 'fire', 'lava', 'lava_flow', 'drowning', 'suffocation', 'fall', 'projectile', 'action_failure', 'dimension_changed']);
const FAILURES = new Set(['FAILED', 'TIMED_OUT', 'REJECTED', 'CANCELLED']);
const snapshots = new WeakMap();
const snapshotKeys = new WeakMap();
let prepareOwedEvent = () => {};

/** wake-input.mjs works out an event's facts here, once, as the event joins a list: at delivery a long list would hold every bot. */
export function prepareOwedEventsWith(prepare) { prepareOwedEvent = prepare; }

export function protectedNativeWake(request) {
	const event = request?.nativeEvent;
	if (event?.mergedEvents?.length > 0) return true;
	const trigger = event?.trigger ?? request?.trigger;
	return request?.priority === 'urgent' || PROTECTED_TRIGGERS.has(trigger)
		// A background obtain or find's end or stop (skill-jobs.mjs) carries its result: it is never dropped for a newer wake.
		|| event?.event?.startsWith('skill_job_')
		// A retained failure is protected only until a steer carrying it was accepted by the provider.
		|| FAILURES.has(event?.observation?.lastResult?.state) && request?.failureSteered !== true;
}

function eventsOf(request) {
	const event = request?.nativeEvent;
	if (event === undefined) return [];
	if (event.mergedEvents !== undefined) return event.mergedEvents;
	const trigger = event.trigger ?? request.trigger;
	if (!protectedNativeWake(request)) return [];
	const metadata = JSON.stringify([trigger, request.dangerSummary]);
	const cached = snapshots.get(event);
	if (cached?.metadata === metadata) return [cached.snapshot];
	const key = JSON.stringify({ ...event, trigger, ...(request.dangerSummary === undefined ? {} : { dangerSummary: request.dangerSummary }) });
	const snapshot = JSON.parse(key);
	snapshotKeys.set(snapshot, key);
	snapshots.set(event, { metadata, snapshot });
	return [snapshot];
}

/** A delayed steer that swaps in a fresher observation keeps these, so a threat or hit that left perception before delivery is still reported. */
export function owedWakeEvents(request) {
	return eventsOf(request);
}

// Only a routine heartbeat (no attention) is owed solely for its retained failure; every attention envelope keeps its own facts.
function failureOnlyKey(event) {
	const last = event?.observation?.lastResult;
	if (event?.event !== 'observation' || event.trigger !== 'observation' || event.dangerSummary !== undefined
		|| !FAILURES.has(last?.state) || typeof last.actionId !== 'string') return null;
	return `failure:${last.actionId}`;
}

// Ordinary news is told by the newest observation. Only a result and a broken tool ride on their own sample alone.
const ORDINARY_NEWS = new Set(['observation', 'attention', 'structure_sighted', 'tool_broke', 'resource_discovery', 'lava_heard', 'furnace_ready', 'heal_opportunity',
	'context_entry', 'no_progress', 'repeated_result']);

/**
 * What a wake that waited still owes beside the newest observation: its dangers with their own facts, and one short entry,
 * without the old surroundings, for the end of an order the body has since moved on from or a tool that broke.
 */
export function waitedWakeEvents(request, newestResult) {
	const own = request.nativeEvent;
	const movedOn = (last) => typeof last?.actionId === 'string' && last.actionId !== newestResult?.actionId;
	const short = ({ event, trigger, eventSequence, observation }) => {
		const last = observation?.lastResult;
		const ended = movedOn(last) && (last.state === 'SUCCEEDED' || FAILURES.has(last.state));
		if (!ended && observation?.toolBroke === undefined) return [];
		return [{ event: 'observation', trigger: event === 'observation' && trigger ? trigger : 'observation', ...(eventSequence === undefined ? {} : { eventSequence }), observation: {
			...(observation.observedAtEpochMs === undefined ? {} : { observedAtEpochMs: observation.observedAtEpochMs }),
			...(ended ? { lastResult: last } : {}), ...(observation.toolBroke === undefined ? {} : { toolBroke: observation.toolBroke }) } }];
	};
	const trigger = own.trigger ?? request.trigger;
	// A finished job is told by the wake itself, so only its sample is history. A queue's events stand for themselves.
	const ownOnly = own.mergedEvents === undefined;
	const plain = (event) => event.dangerSummary === undefined && (event.event === 'observation'
		// Ordinary news is owed only for a failure it carries; without one it was urgent, and keeps its own facts.
		? ORDINARY_NEWS.has(event.trigger) && FAILURES.has(event.observation?.lastResult?.state)
		: ownOnly && !PROTECTED_TRIGGERS.has(event.trigger) && request.priority !== 'urgent');
	const events = eventsOf(request).flatMap((event) => plain(event) ? short(event) : [event]);
	const told = (key, value) => events.some((event) => JSON.stringify(event.observation?.[key]) === JSON.stringify(value));
	// The wake's own sample is not among the events when nothing in it was protected, or when a later wake replaced it.
	for (const entry of short({ ...own, trigger })) {
		const { lastResult, toolBroke } = entry.observation;
		if (lastResult !== undefined && !events.some((event) => event.observation?.lastResult?.actionId === lastResult.actionId)
			|| toolBroke !== undefined && !told('toolBroke', toolBroke)) events.push(entry);
	}
	return events;
}

const SIGHTED_KINDS = ['structures', 'built', 'poi'];
const sightedName = (row) => row.structure ?? row.blockId ?? row.blocks?.join('+');
// One building's rows move as more of it comes into view.
const SAME_PLACE_BLOCKS = 48;

/**
 * The newest observation, plus the places a waited wake was made for when they have left view since: they still stand.
 * Their distance and bearing are taken anew from where the body is now.
 */
export function withWaitedSightings(newest, wake) {
	const player = newest.player;
	if (!Number.isFinite(player?.x) || !Number.isFinite(player.z)
		|| newest.world?.dimension !== wake.observation.world?.dimension) return newest;
	const kept = {};
	for (const kind of SIGHTED_KINDS) {
		const seen = newest.sighted?.[kind] ?? [];
		const gone = (wake.observation.sighted?.[kind] ?? []).filter((row) => (wake.trigger === 'structure_sighted' || row?.new === true)
			&& Number.isFinite(row?.x) && Number.isFinite(row.z)
			&& !seen.some((other) => sightedName(other) === sightedName(row) && Math.hypot(other.x - row.x, other.z - row.z) <= SAME_PLACE_BLOCKS));
		if (gone.length === 0) continue;
		kept[kind] = [...seen, ...gone.map(({ new: _, bearing, distance, ...row }) => {
			const dx = row.x + 0.5 - player.x, dz = row.z + 0.5 - player.z;
			const turn = Math.atan2(-dx, dz) * 180 / Math.PI - player.yaw;
			return { ...row, distance: Math.round(Math.hypot(dx, (row.y ?? player.y) - player.y, dz)),
				...(Number.isFinite(turn) ? { bearing: Math.round(turn - 360 * Math.round(turn / 360)) } : {}) };
		})];
	}
	return Object.keys(kept).length === 0 ? newest : { ...newest, sighted: { ...newest.sighted, ...kept } };
}

export function carryNativeWakeEvents(previous, next, merged) {
	if (previous?.nativeEvent === undefined || next?.nativeEvent === undefined
		|| previous.goalRevision !== next.goalRevision) return merged;
	const unique = new Map();
	for (const event of [...eventsOf(previous), ...eventsOf(next)]) {
		// Envelopes owed only for the same failed action differ just in their snapshot: keep the latest one.
		const failure = failureOnlyKey(event);
		if (failure !== null) {
			unique.delete(failure);
			unique.set(failure, event);
			continue;
		}
		const key = snapshotKeys.get(event) ?? JSON.stringify(event);
		if (!unique.has(key)) unique.set(key, event);
	}
	if (unique.size === 0) return merged;
	for (const event of unique.values()) prepareOwedEvent(event);
	return { ...merged, nativeEvent: { ...merged.nativeEvent, mergedEvents: [...unique.values()] } };
}
