import { deadSample, evidenceClock, freshEvidence } from './fact-provenance.mjs';

const SPAWNER = 'minecraft:spawner';
const BLAZE = 'minecraft:blaze';
const NETHER = 'minecraft:the_nether';
const MAX_CAGES = 16;
const cell = r => [r?.x, r?.y, r?.z].every(Number.isSafeInteger);
const same = (a, b) => a.x === b.x && a.y === b.y && a.z === b.z;

// A closer look can identify the mob. Neither a later distant sighting nor a
// TARGET_SEEN receipt for the same block should erase that information.
export function rememberSpawner(known, dimension, row) {
	if (!cell(row)) return false;
	const all = known.structuresSeen;
	const previous = all.find(r => r.id === SPAWNER && r.dimension === dimension && same(r, row));
	const mob = row.appearance?.mob ?? row.mob;
	if (previous) {
		if (!mob || mob === previous.mob) return false;
		previous.mob = mob;
		return true;
	}
	all.push({ id: SPAWNER, dimension, x: row.x, y: row.y, z: row.z, ...(mob ? { mob } : {}) });
	const cages = all.filter(r => r.id === SPAWNER && r.dimension === dimension);
	if (cages.length > MAX_CAGES) all.splice(all.indexOf(cages[0]), 1);
	return true;
}

export function currentLandmark(o, row) {
	if (!row || row.visible === false || row.remembered || row.dimension && row.dimension !== o.world?.dimension) return false;
	const sample = evidenceClock(null, o), seen = evidenceClock(row, o);
	return freshEvidence(sample, seen) && freshEvidence(seen, sample);
}

export function visibleCages(o) {
	const carried = o?.continuity?.rememberedSections ?? [];
	if (o?.ready !== true || deadSample(o) || carried.includes('world')) return [];
	return [
		...(carried.includes('sighted') ? [] : o.sighted?.blocks ?? []),
		...(carried.includes('landmarks') ? [] : o.landmarks ?? []),
		...(carried.includes('blocks') ? [] : o.blocks ?? []),
	].filter(r => r?.blockId === SPAWNER && cell(r) && currentLandmark(o, r));
}

// A Nether spawner can also belong to a bastion. An unidentified cage is only a
// fortress lead if the player has seen the fortress nearby. A known mob wins.
export function blazeCages(o, remembered, fortress) {
	const rows = remembered.filter(r => (r?.id === SPAWNER || r?.kind === 'spawner') && cell(r)
		&& (!r.dimension || r.dimension === NETHER) && r.nether !== false);
	const current = o?.world?.dimension === NETHER ? visibleCages(o) : [];
	const blocks = o?.world?.dimension !== NETHER || o?.continuity?.rememberedSections?.includes('blocks') ? [] : o?.blocks ?? [];
	return [...current, ...rows].filter(row => {
		if (blocks.some(b => b?.blockId && b.blockId !== SPAWNER && same(b, row) && currentLandmark(o, b))) return false;
		const local = fortress && Math.hypot(row.x - fortress.x, row.z - fortress.z,
			Number.isFinite(fortress.y) ? row.y - fortress.y : 0) <= 64;
		if (fortress && !local) return false;
		const mobs = list => list.filter(v => same(v, row)).map(v => v.appearance?.mob ?? v.mob).filter(Boolean);
		const seen = mobs(current), types = seen.length ? seen : mobs(rows);
		return types.length ? types.every(mob => mob === BLAZE) : Boolean(local);
	});
}
