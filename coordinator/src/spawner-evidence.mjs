import { deadSample, evidenceClock, freshEvidence } from './fact-provenance.mjs';

const SPAWNER = 'minecraft:spawner';
const BLAZE = 'minecraft:blaze';
const NETHER = 'minecraft:the_nether';
const MAX_CAGES = 16;
// One fortress spreads its bridges over well more than the 64 blocks that vouch for an unidentified cage.
const CAGE_NEAR = 64, FORTRESS_SPREAD = 200;
const cell = r => [r?.x, r?.y, r?.z].every(Number.isSafeInteger);
const same = (a, b) => a.x === b.x && a.y === b.y && a.z === b.z;

// A closer look can identify the mob. Neither a later distant sighting nor a
// TARGET_SEEN receipt for the same block should erase that information.
export function rememberSpawner(known, dimension, row) {
	if (!cell(row)) return false;
	const all = known.structuresSeen;
	const previous = all.find(r => r.id === SPAWNER && r.dimension === dimension && same(r, row));
	const mob = row.appearance?.mob ?? row.mob;
	const back = all.filter(r => r.gone && r.id === SPAWNER && r.dimension === dimension && same(r, row));
	for (const r of back) delete r.gone;
	if (previous) {
		if (back.length && (!mob || mob === previous.mob)) return true;
		if (!mob || mob === previous.mob) return false;
		previous.mob = mob;
		return true;
	}
	all.push({ id: SPAWNER, dimension, x: row.x, y: row.y, z: row.z, ...(mob ? { mob } : {}) });
	const cages = all.filter(r => r.id === SPAWNER && r.dimension === dimension);
	if (cages.length > MAX_CAGES) all.splice(all.indexOf(cages[0]), 1);
	return true;
}

// Another block seen where the cage was: it is broken. The server never lists air, so an empty cell alone does not
// show it. The sighting still counts as history for a plan's "seen" check, but the cage is no longer a place to
// fight at, also after the bot looks away.
export function forgetBrokenSpawners(known, o) {
	const cages = known.structuresSeen.filter(r => r.id === SPAWNER && !r.gone && cell(r) && r.dimension === o?.world?.dimension);
	if (!cages.length) return false;
	const gone = visibleBlocks(o).filter(b => b.blockId !== SPAWNER).flatMap(b => cages.filter(r => same(r, b)));
	for (const r of gone) r.gone = true;
	return gone.length > 0;
}

// The bot broke the cage itself. Nothing else tells: the cell is air afterwards, which no view lists.
export function forgetMinedSpawner(known, dimension, receipt) {
	if (receipt?.actionType !== 'break_block' || receipt.state !== 'SUCCEEDED' || receipt.reasonCode !== 'BLOCK_BROKEN' || !cell(receipt.arguments)) return false;
	const rows = known.structuresSeen.filter(r => r.id === SPAWNER && !r.gone && r.dimension === dimension && cell(r) && same(r, receipt.arguments));
	for (const r of rows) r.gone = true;
	return rows.length > 0;
}

function visibleBlocks(o) {
	return o?.continuity?.rememberedSections?.includes('blocks') ? [] : (o?.blocks ?? []).filter(b => b?.blockId && cell(b) && currentLandmark(o, b));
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
	const blocks = o?.world?.dimension === NETHER ? visibleBlocks(o) : [];
	const gone = rows.filter(r => r.gone && !current.some(v => same(v, r)));
	return [...current, ...rows].filter(row => {
		if (gone.some(r => same(r, row)) || blocks.some(b => b.blockId !== SPAWNER && same(b, row))) return false;
		const away = fortress ? Math.hypot(row.x - fortress.x, row.z - fortress.z, Number.isFinite(fortress.y) ? row.y - fortress.y : 0) : Infinity;
		const mobs = list => list.filter(v => same(v, row)).map(v => v.appearance?.mob ?? v.mob).filter(Boolean);
		const seen = mobs(current), types = seen.length ? seen : mobs(rows);
		return types.length ? (!fortress || away <= FORTRESS_SPREAD) && types.every(mob => mob === BLAZE) : away <= CAGE_NEAR;
	});
}
