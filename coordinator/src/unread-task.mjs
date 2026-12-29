import { DynamicAgentState } from './agent-registry.mjs';

/** No other reading of a new task helps: it is gone, or the agent is busy, dead, full or in a player's hands (DraftRefusal.java tells the player). */
export const TERMINAL_GOAL_SPEC_REJECTIONS = new Set(['UNKNOWN_GOAL_DRAFT', 'GOAL_DRAFT_AGENT_MISMATCH', 'STALE_GOAL_DRAFT',
	'INVALID_TRANSITION', 'QUEUE_FULL', 'NO_CURRENT_GOAL', 'GOAL_DRAFT_FORBIDDEN', 'AGENT_RESERVED']);
const WORKING = new Set([DynamicAgentState.STARTING, DynamicAgentState.PLANNING, DynamicAgentState.ACTING]);

export const unreadTask = (why) => Object.assign(new Error(`${why}. The new task was refused. Try saying it another way.`),
	{ code: 'GOAL_SPEC_TRANSLATION_REJECTED' });

/** The notice ends only this draft. An agent_error would also fail the running task. */
export function taskRefusal(record, requestId) {
	const working = WORKING.has(record?.state);
	return { working, notice: { severity: 'warning', code: 'TASK_NOT_READ', requestId,
		message: `I couldn't work out that new task, so it didn't start. ${working ? "I'm going on with the one I have." : 'Try saying it another way.'}` } };
}

/** Keep the failed proposal for the next translation, but never resend it as a pending answer. */
export function recordRejectedProposal(entry, reasonCode) {
	entry.rejectionAttempts += 1;
	entry.serverRejected = true;
	entry.correctiveFeedback = {
		attempt: entry.rejectionAttempts,
		reasonCode,
		rejectedProposal: entry.proposal,
	};
	entry.proposal = null;
}
