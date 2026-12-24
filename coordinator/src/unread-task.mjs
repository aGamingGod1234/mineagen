import { DynamicAgentState } from './agent-registry.mjs';

/** No other reading of a new task helps: it is gone, or the agent is busy, dead, full or in a player's hands (DraftRefusal.java tells the player). */
export const TERMINAL_GOAL_SPEC_REJECTIONS = new Set(['UNKNOWN_GOAL_DRAFT', 'GOAL_DRAFT_AGENT_MISMATCH', 'STALE_GOAL_DRAFT',
	'INVALID_TRANSITION', 'QUEUE_FULL', 'NO_CURRENT_GOAL', 'GOAL_DRAFT_FORBIDDEN', 'AGENT_RESERVED']);
const WORKING = new Set([DynamicAgentState.STARTING, DynamicAgentState.PLANNING, DynamicAgentState.ACTING]);

export const unreadTask = (why) => Object.assign(new Error(`${why}; the pending draft requires operator correction or cancellation`),
	{ code: 'GOAL_SPEC_TRANSLATION_REJECTED' });

/** A new task that could not be read. An agent_error would fail the task the agent is on, so that one goes on and the players get a notice. */
export async function reportUnreadTask(record, error, { fail, warn, tell }) {
	const working = WORKING.has(record?.state);
	if (working) warn(error);
	else await fail(error);
	if (!record) return;
	try {
		await tell({ severity: 'warning', code: 'TASK_NOT_READ',
			message: `I couldn't work out that new task, so it didn't start. ${working ? "I'm going on with the one I have." : 'Try saying it another way.'}` });
	} catch (untold) { warn(untold); }
}
