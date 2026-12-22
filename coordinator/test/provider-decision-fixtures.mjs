export function finishDecisionJson({ summary = 'Done' } = {}) {
	return JSON.stringify({ summary, directive: 'finish', source: null });
}
