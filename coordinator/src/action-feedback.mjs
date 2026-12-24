/** Java-side clocks of a terminal result for the latency trace: accepted, started and ended. Never shown to the model. */
export function serverTimingTraceFields(payload) {
	const timing = payload?.timing ?? {};
	const fields = { javaElapsedMs: payload?.elapsedMs, javaEndedAtEpochMs: payload?.observedAtEpochMs, javaAcceptedAtEpochMs: timing.acceptedAtEpochMs,
		javaStartedAtEpochMs: timing.startedAtEpochMs, javaStartedTick: timing.startedTick, javaEndedTick: timing.endedTick };
	return Object.fromEntries(Object.entries(fields).filter(([, value]) => Number.isSafeInteger(value)));
}

/** Grounding, teleports and break-attribution evidence stay coordinator-side; travel and observed resources carry the facts. */
export function modelActionObservation(value) {
	const { onGround: _onGround, teleportTick: _teleportTick, revealedBlocks: _revealedBlocks, ...rest } = structuredClone(value);
	return rest;
}

export function terminalReceipt(active, payload) {
	return {
		worldId: active.worldId, actionId: active.actionId, goalRevision: active.goalRevision, actionType: active.actionType,
		state: payload.state, reasonCode: String(payload.reasonCode ?? '').slice(0, 128),
		...(payload.cause === undefined ? {} : { cause: payload.cause }),
		...(typeof payload.executionStarted === 'boolean' ? { executionStarted: payload.executionStarted } : {}),
		...(typeof payload.physicalAttempted === 'boolean' ? { physicalAttempted: payload.physicalAttempted } : {}),
		...(payload.actionObservation === undefined ? {} : { actionObservation: structuredClone(payload.actionObservation) }),
		...(Number.isSafeInteger(payload.actionObservation?.worldTick) ? { tick: payload.actionObservation.worldTick } : {}),
	};
}

// Command IDs are unique per player and revision. Progress, a terminal result
// and a late correction must still name the action the coordinator issued.
export function matchesAction(active, record, payload) {
	return active !== undefined && active.actionId === payload.actionId && active.goalRevision === record.goalRevision
		&& (payload.goalRevision === undefined || payload.goalRevision === active.goalRevision)
		&& (payload.actionType === undefined || payload.actionType === active.actionType)
		&& (payload.commandId === undefined || payload.commandId === active.actionId);
}
