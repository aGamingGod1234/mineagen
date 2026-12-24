/** A running travel_to or dig_to's own target arguments as compact text ({x:120,y:64,z:-30}), or null. */
export function stepTargetText(args) {
	if (args === null || typeof args !== 'object') return null;
	// timeoutMs and stopWhenSeen are set by do_step itself, not part of the target the model gave.
	const parts = Object.entries(args).filter(([key]) => key !== 'timeoutMs' && key !== 'stopWhenSeen').filter(([, value]) => Number.isFinite(value) || typeof value === 'string' && value.length <= 24)
		.map(([key, value]) => `${key}:${typeof value === 'string' ? JSON.stringify(value) : value}`);
	return parts.length === 0 ? null : `{${parts.slice(0, 8).join(',')}}`;
}

// Ground distance off the straight walk to the target, distinct from distance to the body.
// A depth-only dig has no horizontal target.
export function offWay(row, player, args) {
	if (![player?.x, player?.z, args?.x, args?.z].every(Number.isFinite)) return null;
	const dx = args.x - player.x, dz = args.z - player.z, length = dx * dx + dz * dz;
	const along = length === 0 ? 0 : Math.min(1, Math.max(0, ((row.x + 0.5 - player.x) * dx + (row.z + 0.5 - player.z) * dz) / length));
	return Math.hypot(row.x + 0.5 - (player.x + along * dx), row.z + 0.5 - (player.z + along * dz));
}
