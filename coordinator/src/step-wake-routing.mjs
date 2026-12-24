import { ORE_LEAD_STOP_CODE, STALL_STOP_CODE, STALL_STOP_STEPS, stepFolds } from './wake-filter.mjs';

// A running step's until "seen:<block>" came into view (a verb whose body does not stop itself on it).
export const STEP_UNTIL_TRIGGER = 'step_until_seen';
// A running travel_to or dig_to came within reach of a vein of needed ore (native-tool-runtime.mjs stepOreLead).
export const STEP_ORE_TRIGGER = 'needed_ore_in_reach';
// A running step's search has made no progress for minutes (wake-filter.mjs STEP_STALL_WAKE_MS).
export const STEP_STALLED_TRIGGER = 'step_stalled';

/**
 * How an observation is routed while a step runs: the step's own sighting, a needed ore vein in reach, and a search that
 * has stalled wake the model; a blocking walk is stopped with the ore line; anything else the step would fold is folded.
 *
 * Returns `{ wake: trigger }` for an urgent wake the caller schedules, `{ hold: true }` when the caller holds the wake for
 * the model's own action, or null when no step takes the observation and the later wake rules decide.
 *
 * @param {object} input
 * @param {object} input.record The agent record.
 * @param {object} input.attention The observation's attention verdict (trigger, priority).
 * @param {object} input.observation The observation.
 * @param {boolean} input.forcedContinuation A pending continuation, which no step folds.
 * @param {boolean} input.failureSteerOwed A failure steer is still owed to the model.
 * @param {boolean} input.modelCallOpen The model's own call is running.
 * @param {object} input.runtime The native tool runtime.
 * @param {object} input.wakeFilter The coordinator's wake filter.
 * @param {() => string[]} input.neededResources What the task still needs, read only when an ore lead is looked for.
 * @param {(verdict: string, reason: string) => void} input.trace Writes one `native_wake_filtered` row.
 */
export function routeStepWake({ record, attention, observation, forcedContinuation, failureSteerOwed, modelCallOpen, runtime, wakeFilter, neededResources, trace }) {
	// A step owns ordinary progress (wake-filter.mjs stepFolds): sightings, routine updates and the coordinator's loop and
	// stall notes are folded into the wake its end brings. A major discovery and a failure still owed to the model wake as
	// before, and so does a search whose stall notes have run for minutes.
	const step = forcedContinuation ? null : runtime.runningStep(record);
	// The step's own until "seen:<block>" sighting is the step's news, not ordinary: it wakes the model at once.
	const untilSeen = step === null ? null : runtime.stepSighting(record, observation);
	if (untilSeen !== null) {
		trace('wake', `step ${step} until seen:${untilSeen}`);
		return { wake: STEP_UNTIL_TRIGGER };
	}
	// A vein of needed ore in reach of the running step wakes the model once (issue #349): a player stops for it and
	// carries on. Only a sample the step would fold; danger and a failure still owed keep their own path.
	// A blocking walk (moveTo, travelTo) runs inside the model's own call, where no wake arrives until it ends.
	const blockingWalk = !forcedContinuation && runtime.blockingWalk?.(record) === true;
	const oreLead = step === null || blockingWalk || failureSteerOwed || !stepFolds(step, attention, observation) ? null
		: runtime.stepOreLead?.(record, observation, neededResources) ?? null;
	if (oreLead !== null) {
		trace('wake', `step ${step}: ${oreLead}`);
		return { wake: STEP_ORE_TRIGGER };
	}
	// The same lead ends a blocking walk's call with the ore line, the walk running on (ore-lead rooms round 1: 4 of 10
	// walked past with moveTo this way).
	if (blockingWalk && !failureSteerOwed && stepFolds('travel_to', attention, observation)) {
		const lead = runtime.stepOreLead?.(record, observation, neededResources) ?? null;
		if (lead !== null) {
			// The line rides only this call's result: taken out first, so a stop that does not happen (no run left, danger
			// already standing, the walk just ended) leaves no stale line for the next unrelated wake.
			const line = runtime.oreLeadLine?.(record) ?? lead;
			// An obtain still after the AI's own item runs on and brings the sighting with its result (order-stops.mjs).
			const kept = runtime.keepOreForOrder?.(record, neededResources) === true;
			const stopped = !kept && runtime.interruptBlockingTool(record.agentId, { forkStop: { reasonCode: ORE_LEAD_STOP_CODE, message: line } });
			trace(stopped ? 'stop' : 'fold', `${kept ? 'obtain runs on' : 'blocking walk'}: ${lead}`);
		}
	}
	if (!stepFolds(step, attention, observation) || failureSteerOwed
		|| wakeFilter.discovery(record.agentId, { attention, observation, goalText: record.currentGoal }) !== null) return null;
	wakeFilter.fold(record.agentId, attention.trigger, observation, runtime.reflexEvents(record));
	// A search stuck for minutes (its loop and stall notes keep coming, no item gained) is handed back to the model
	// (wake-filter.mjs stalled): a background step wakes it while the step runs on; obtain, which runs inside the model's
	// own call, is stopped with its own code so its result reaches the model now.
	// obtain is judged only while its own find drives the body: walking to a seen block, gathering and crafting are progress.
	// A turn waiting for its own predecessor can be interrupted through that wait. An unrelated open turn cannot.
	const waiting = modelCallOpen && runtime.waitingForStep?.(record) === true;
	const judged = STALL_STOP_STEPS.has(step) ? (runtime.searching?.(record) === true ? step : null) : modelCallOpen && !waiting ? null : step;
	const stall = wakeFilter.stalled(record.agentId, judged, attention.trigger, observation, runtime.reflexEvents(record));
	if (stall === null) {
		trace('fold', `step ${step} running`);
		return { hold: true };
	}
	if (stall.stop) {
		const minutes = Math.max(1, Math.round(stall.stalledMs / 60_000));
		const stopped = runtime.interruptBlockingTool(record.agentId, { forkStop: { reasonCode: STALL_STOP_CODE,
			message: `Searched ${minutes} min without progress (no item gained; ${stall.notes} loop or stall notes)` } });
		trace(stopped ? 'stop' : 'fold', `step ${step} stalled ${Math.round(stall.stalledMs / 1_000)} s`);
		return { hold: true };
	}
	if (waiting) runtime.interruptBlockingTool(record.agentId, { forkStop: { reasonCode: STALL_STOP_CODE,
		message: `The running ${step} stalled for ${Math.round(stall.stalledMs / 1000)} seconds. The next step was withdrawn.` } });
	wakeFilter.noteStall(record.agentId, stall.stalledMs, observation);
	trace('wake', `step ${step} stalled ${Math.round(stall.stalledMs / 1_000)} s`);
	return { wake: STEP_STALLED_TRIGGER };
}
