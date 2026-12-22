const PROTECTED_TRIGGERS = new Set(['damage', 'threat', 'fire', 'lava', 'lava_flow', 'drowning', 'suffocation', 'fall', 'projectile', 'action_failure', 'dimension_changed']);
const FAILURES = new Set(['FAILED', 'TIMED_OUT', 'REJECTED', 'CANCELLED']);
const snapshots = new WeakMap();
const snapshotKeys = new WeakMap();

export function protectedNativeWake(request) {
	const event = request?.nativeEvent;
	if (event?.mergedEvents?.length > 0) return true;
	const trigger = event?.trigger ?? event?.status?.decision?.trigger ?? request?.trigger;
	return request?.priority === 'urgent' || PROTECTED_TRIGGERS.has(trigger)
		|| event?.event?.startsWith('program_') && event.event !== 'program_planning_due'
		// A background obtain or find's end or stop (skill-jobs.mjs) carries its result: it is never dropped for a newer wake.
		|| event?.event?.startsWith('skill_job_')
		// A retained failure is protected only until a steer carrying it was accepted by the provider.
		|| FAILURES.has(event?.observation?.lastResult?.state) && request?.failureSteered !== true;
}

function eventsOf(request) {
	const event = request?.nativeEvent;
	if (event === undefined) return [];
	if (event.mergedEvents !== undefined) return event.mergedEvents;
	const trigger = event.trigger ?? event.status?.decision?.trigger ?? request.trigger;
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

const resultOnly = ({ event, trigger, eventSequence, observation }) => ({ event, trigger, ...(eventSequence === undefined ? {} : { eventSequence }),
	observation: { ...(observation.observedAtEpochMs === undefined ? {} : { observedAtEpochMs: observation.observedAtEpochMs }), lastResult: observation.lastResult } });

/**
 * What a wake that waited still owes beside the newest observation: its dangers with their own facts, and the end of an
 * order the body has since moved on from, as a result alone without its old surroundings.
 */
export function waitedWakeEvents(request, newestResult) {
	// News of nothing dangerous is protected only for the failure it carries; everything else in it is in the newest observation.
	const failureOnly = ({ event, trigger, dangerSummary, observation }) => event === 'observation' && ['observation', 'attention'].includes(trigger)
		&& dangerSummary === undefined && FAILURES.has(observation?.lastResult?.state);
	const movedOn = (last) => typeof last?.actionId === 'string' && last.actionId !== newestResult?.actionId;
	const events = eventsOf(request).flatMap((event) => !failureOnly(event) ? [event]
		: movedOn(event.observation.lastResult) ? [resultOnly(event)] : []);
	const own = request.nativeEvent, last = own.observation?.lastResult;
	// A success rides only on the wake's observation, which the newest one replaces.
	if (last?.state === 'SUCCEEDED' && movedOn(last) && !events.some((event) => event.observation?.lastResult?.actionId === last.actionId)) {
		events.push(resultOnly({ ...own, trigger: own.trigger ?? request.trigger }));
	}
	return events;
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
	return { ...merged, nativeEvent: { ...merged.nativeEvent, mergedEvents: [...unique.values()] } };
}
