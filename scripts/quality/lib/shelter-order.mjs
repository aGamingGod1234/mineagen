/** A broken fixture gives no evidence, even when the doorway ended up open. */
export function shelterOrderError(result, order, volley = null) {
	if (!result?.reasonCode || result.reasonCode === 'FIXTURE_ERROR' || result.state === 'ERROR') {
		return `no result for the ${order} order: ${String(result?.message ?? 'missing action result').slice(0, 200)}`;
	}
	if (volley && (volley.error || volley.shots?.length !== 3)) return `incomplete volley: ${volley.error || 'missing shots'}`;
	return null;
}
