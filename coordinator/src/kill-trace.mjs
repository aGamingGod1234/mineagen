/**
 * The entity_killed trace row. The kill's at block goes in as position (the trace keeps at as its timestamp);
 * positioned says whether it came, which is not the same as whether the body saw the kill.
 */
export function killTraceFields(record, payload) {
	return { agentId: record.agentId, goalRevision: record.goalRevision, entityType: payload.entityType, positioned: payload.at !== undefined,
		...(payload.at === undefined ? {} : { position: { x: payload.at.x, y: payload.at.y, z: payload.at.z } }) };
}
