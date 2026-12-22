const TERMINAL = new Set(['SUCCEEDED', 'FAILED', 'CANCELLED', 'TIMED_OUT']);

/** One acceptance predicate for recovery operations, used by execution and its presenters. */
export function nativeOperationRejection(context, tool) {
	const { goalRevision, action, terminal } = context;
	const reject = (code, message) => ({ code, message });
	if (tool.kind === 'action_status') return null;
	if (tool.kind === 'replace_action') {
		if (context.finishing) return reject('NATIVE_ACTION_IN_PROGRESS', 'A finishing native sequence owns the player until its fresh sample and goal verification settle');
		if (context.sweeping) return reject('NATIVE_ACTION_IN_PROGRESS', 'A camera sweep owns this player until sampling completes');
		if (!action && terminal != null && terminal.actionId === tool.actionId && tool.goalRevision === goalRevision && TERMINAL.has(terminal.state)) {
			return context.completing ? reject('NATIVE_COMPLETION_IN_PROGRESS', 'Goal completion verification is already running') : null;
		}
		if (context.blocking) return reject('NATIVE_ACTION_IN_PROGRESS', 'A blocking native body tool is already running');
	}
	if (tool.kind === 'cancel_action' || tool.kind === 'replace_action') {
		if (tool.goalRevision !== goalRevision || action?.goalRevision !== tool.goalRevision || action.actionId !== tool.actionId) return reject('STALE_ACTION', 'Action handle does not match an active action for this goal');
		return action.cancelling ? reject('CANCELLATION_IN_PROGRESS', 'The exact action is already being cancelled') : null;
	}
	return reject('INVALID_NATIVE_TOOL', 'Unsupported recovery operation');
}
