// gather's pure target picking (NativeToolRuntime #executeGather): where the body is, which seen block is next and where to stand.

/** A gather step's own timeout, ended by gather's deadline (an obtain inside it passes only what is left of its own). */
export function gatherStepTimeout(wantMs, deadlineAt, now = Date.now()) {
	return Math.max(1_000, Math.min(wantMs, deadlineAt - now));
}

/** The body's feet position in a live or test sample (live samples have no top-level position). */
export function gatherBodyAt(observation) {
	const value = observation?.position ?? observation?.player?.position ?? observation?.player;
	return value && [value.x, value.y, value.z].every(Number.isFinite) ? { x: value.x, y: value.y, z: value.z } : null;
}

/** Within a player's block reach (4.5 from the eye to the block centre). */
export function gatherInReach(body, block) {
	return Math.hypot(block.x + 0.5 - body.x, block.y + 0.5 - (body.y + 1.62), block.z + 0.5 - body.z) <= 4.4;
}

/** Seen blocks of the wanted ids within radius; the same tree (within 2.5 of the last broken) first, then the nearest. */
export function gatherTarget(observation, wanted, radius, body, last, failed) {
	const rows = [...(observation.blocks ?? []), ...(observation.world?.landmarks ?? observation.landmarks ?? []), ...(observation.routeMemory?.seenResources ?? [])];
	const seen = new Map();
	for (const row of rows) {
		if (!wanted.has(row?.blockId) || ![row.x, row.y, row.z].every(Number.isSafeInteger)) continue;
		const key = `${row.x},${row.y},${row.z}`;
		if (failed.has(key) || seen.has(key)) continue;
		if (Math.hypot(row.x + 0.5 - body.x, row.z + 0.5 - body.z) > radius) continue;
		seen.set(key, { x: row.x, y: row.y, z: row.z, blockId: row.blockId });
	}
	const eye = { x: body.x, y: body.y + 1.62, z: body.z };
	const distance = (block, from) => Math.hypot(block.x + 0.5 - from.x, block.y + 0.5 - from.y, block.z + 0.5 - from.z);
	const sameTree = last === null ? [] : [...seen.values()].filter((block) => Math.hypot(block.x - last.x, block.z - last.z) <= 2.5 && Math.abs(block.y - last.y) <= 6);
	const pool = sameTree.length ? sameTree : [...seen.values()];
	return pool.sort((a, b) => distance(a, eye) - distance(b, eye))[0] ?? null;
}

/** Where to stand for a block: beside its column on the body's side, at the column's lowest seen wanted block (the trunk foot). */
export function gatherStand(observation, wanted, target, body) {
	const rows = [...(observation.blocks ?? []), ...(observation.world?.landmarks ?? observation.landmarks ?? []), ...(observation.routeMemory?.seenResources ?? [])];
	const footY = rows.filter((row) => wanted.has(row?.blockId) && row.x === target.x && row.z === target.z && Number.isSafeInteger(row.y))
		.reduce((low, row) => Math.min(low, row.y), target.y);
	const dx = body.x - (target.x + 0.5), dz = body.z - (target.z + 0.5);
	const step = Math.abs(dx) >= Math.abs(dz) ? { x: Math.sign(dx) || 1, z: 0 } : { x: 0, z: Math.sign(dz) || 1 };
	return { x: target.x + 0.5 + step.x, y: footY, z: target.z + 0.5 + step.z };
}
