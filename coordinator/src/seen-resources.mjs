// The seen-resource model: every source the body has actually seen, with the nearest seen position, kept across calls.
// Rows: { id, kind: 'block'|'container'|'mob', x, y, z, count, distance, seenAt, source, dimension, placed, opened?, stableId?, health? }

import { deadSample, directBlockEvidence } from './fact-provenance.mjs';
import { grounded } from './search-coverage.mjs';

/** A remembered row is dropped after this long unseen, or when the body is this far from it. */
export const RESOURCE_TTL_MS = 30 * 60_000;
export const RESOURCE_KEEP_RADIUS = 256;

// Generated terrain is everywhere and the planner digs into it on its own: never a row.
const TERRAIN = /^minecraft:(air|cave_air|void_air|stone|deepslate|granite|diorite|andesite|tuff|dirt|coarse_dirt|grass_block|podzol|rooted_dirt|mud|sand|red_sand|gravel|clay|calcite|dripstone_block|netherrack|end_stone|bedrock|water|lava|short_grass|tall_grass|fern|large_fern|snow|snow_block|ice|packed_ice|blue_ice|sandstone|red_sandstone|terracotta|basalt|blackstone|soul_sand|soul_soil|bubble_column|seagrass|tall_seagrass|kelp|kelp_plant)$/;
const CONTAINERS = new Set(['minecraft:chest', 'minecraft:trapped_chest', 'minecraft:barrel', 'minecraft:vault']);
const ORE = /_ore$|^minecraft:ancient_debris$/;
const MAX_SPENT_ORES = 128;
// Mobs worth a row: anything a plan may kill for a drop. Built mobs (a village's golem) are marked placed.
const BUILT_MOBS = new Set(['minecraft:iron_golem', 'minecraft:snow_golem']);
// A placed block this close (horizontally) to a sighted structure's position, or within twice its seen size, belongs to it.
const STRUCTURE_REACH = 48;
const LOCAL_KEPT = /_ore$|^minecraft:ancient_debris$|_(log|wood|stem|hyphae)$|^minecraft:(chest|trapped_chest|barrel|vault)$/;

const id = (value) => { const text = String(value ?? '').trim(); return text.includes(':') ? text : `minecraft:${text}`; };
const finite = (...values) => values.every(Number.isFinite);

/** Plain row objects from an array or the compact { columns, rows } table form. */
function list(value) {
	if (Array.isArray(value)) return value;
	if (value && Array.isArray(value.rows) && Array.isArray(value.columns)) {
		return value.rows.map((row) => Object.fromEntries([...Object.entries(value.defaults ?? {}), ...value.columns.map((column, index) => [column, row[index]])]));
	}
	return [];
}

// Use the same exact-cell evidence as the observation store, including a fresh crosshair hit.
// The resource reader also accepts compact table rows.
function shownBlocks(o) {
	return directBlockEvidence({ ...o, blocks: list(o.blocks), landmarks: list(o.world?.landmarks ?? o.landmarks), nearbyContainers: list(o.nearbyContainers) });
}

// Only full, solid vanilla ores. A slab, a chest or an unknown block can share a cell with the player's feet.
export const SOLID_ORE = /^minecraft:(?:(?:deepslate_)?(?:coal|iron|copper|gold|redstone|lapis|diamond|emerald)_ore|nether_(?:gold|quartz)_ore|ancient_debris)$/;

// In an ordinary grounded stance the feet occupy this cell, never the supporting cell below.
// This rules out a remembered solid ore but tells us nothing about the replacement. Direct evidence wins.
export function occupiedOreCell(o, shown) {
	if (o?.ready !== true || o.death || deadSample(o) || !o.world?.dimension || !o.world.worldId || !Number.isSafeInteger(o.world.gameTime)) return null;
	const p = o.player, at = o.position ?? p;
	const old = o.continuity?.rememberedSections ?? [];
	if (old.includes('world') || old.includes('player') || old.includes('position')
		|| p?.gameMode !== 'survival' || !(p.health > 0) || !['standing', 'crouching'].includes(p.pose)
		|| grounded(p) !== true || p.passenger !== false || p.suffocating !== false || p.horizontalCollision !== false || p.verticalCollision !== true
		|| !finite(at.x, at.y, at.z) || (o.position && ['x', 'y', 'z'].some((axis) => p[axis] !== undefined && p[axis] !== at[axis]))) return null;
	const key = `${Math.floor(at.x)},${Math.floor(at.y + 1e-3)},${Math.floor(at.z)}`;
	return shown.has(key) ? null : key;
}

// A far sight sample can repeat after the body moves away. As in search coverage, only a fresh
// exact sighting can restore that ore. This short, per-world history never creates a block fact.
function resourceDisproof(memory, o, dimension) {
	const shown = shownBlocks(o);
	const feet = occupiedOreCell(o, shown);
	return (cell, blockId, copiedTick) => {
		const hit = shown.get(cell);
		if (hit && id(hit.blockId) !== blockId) return true;
		if ((feet !== cell && !memory.spentOre?.size) || !SOLID_ORE.test(blockId)) return false;
		const key = `${dimension}|${blockId}@${cell}`;
		if (feet === cell) {
			memory.spentOre ??= new Map();
			memory.spentOre.set(key, o.world.gameTime);
			if (memory.spentOre.size > MAX_SPENT_ORES) memory.spentOre.delete(memory.spentOre.keys().next().value);
			return true;
		}
		const spent = memory.spentOre.get(key);
		if (spent === undefined) return false;
		const tick = hit ? hit.lastSeenTick ?? o.world?.gameTime : copiedTick;
		if (!Number.isSafeInteger(tick) || tick < spent) return true;
		memory.spentOre.delete(key);
		return false;
	};
}

function bodyOf(observation) {
	const p = observation?.player ?? {};
	const x = p.x ?? observation?.position?.x, y = p.y ?? observation?.position?.y, z = p.z ?? observation?.position?.z;
	return finite(x, y, z) ? { x, y: y + 1.62, z, dimension: observation?.world?.dimension ?? 'minecraft:overworld' } : null;
}

function rowOf(kind, blockId, x, y, z, { count = 1, source, seenAt, dimension, placed = false, opened, stableId, health } = {}) {
	const row = { id: id(blockId), kind, x: Math.floor(x), y: Math.floor(y), z: Math.floor(z), count: Math.max(1, Math.round(count)), distance: Infinity,
		seenAt, source, dimension, placed };
	// A block sighting alone says nothing about whether a chest's loot has rolled.
	if (kind === 'container' && typeof opened === 'boolean') row.opened = opened;
	// Seen along an open sight line (scan, landmark, far sight, entity): not enclosed. rememberKnownBlocks marks the rest.
	row.enclosed = false;
	if (kind === 'mob') { if (stableId !== undefined) row.stableId = stableId; if (Number.isFinite(health)) row.health = health; }
	return row;
}

/** Rows from one observation: what is seen now (never remembered rows). */
export function observedResources(observation, { now = Date.now() } = {}) {
	const body = bodyOf(observation);
	if (body === null || deadSample(observation)) return [];
	const { dimension } = body;
	const out = [];
	const remembered = observation.continuity?.rememberedSections ?? [];
	const block = (row, source) => {
		if (row?.visible === false || row?.stale === true || row?.perceivedBy === 'sound') return;
		const blockId = id(row?.blockId ?? row?.id);
		if (!finite(row?.x, row?.y, row?.z) || TERRAIN.test(blockId)) return;
		const container = CONTAINERS.has(blockId);
		out.push(rowOf(container ? 'container' : 'block', blockId, row.x, row.y, row.z, { count: Number.isFinite(row.count) ? row.count : 1, source, seenAt: now, dimension,
			placed: source === 'sighted' && !ORE.test(blockId), opened: row.opened }));
	};
	// The local scan and landmarks are hundreds of rows (leaves, flowers): from them only what a plan takes there and then
	// (ores, logs, containers). Placed blocks come from far sight's resources rows.
	if (!remembered.includes('blocks')) for (const row of list(observation.blocks)) if (LOCAL_KEPT.test(id(row?.blockId))) block(row, 'local');
	if (!remembered.includes('landmarks')) for (const row of list(observation.world?.landmarks ?? observation.landmarks)) if (LOCAL_KEPT.test(id(row?.blockId))) block(row, 'landmark');
	const sighted = remembered.includes('sighted') ? {} : observation.sighted ?? {};
	for (const row of list(sighted.resources)) block(row, 'sighted');
	// A placed block or container inside a structure the body sees (a village's door, chest or well) names it.
	const structures = list(sighted.structures).filter((row) => typeof row?.structure === 'string' && finite(row.x, row.z));
	for (const row of out) {
		if (!row.placed && row.kind !== 'container') continue;
		const near = structures.map((one) => ({ one, d: Math.hypot(one.x - row.x, one.z - row.z) }))
			.filter(({ one, d }) => d <= Math.max(STRUCTURE_REACH, (Number.isFinite(one.size) ? one.size : 0) * 2)).sort((a, b) => a.d - b.d)[0];
		if (near) row.structure = near.one.structure;
	}
	for (const row of list(sighted.blocks)) block(row, 'sighted');
	for (const row of list(sighted.veins)) block(row, 'vein');
	for (const row of list(observation?.entities)) {
		const type = row?.type ?? row?.entityType;
		if (!type || type === 'minecraft:item' || type === 'minecraft:player' || row?.alive === false || !finite(row?.x, row?.y, row?.z)) continue;
		out.push(rowOf('mob', type, row.x, row.y, row.z, { source: 'entity', seenAt: now, dimension, placed: BUILT_MOBS.has(id(type)), stableId: row.stableId ?? row.uuid, health: row.health }));
	}
	return out;
}

export function newResourceMemory() {
	return { rows: new Map() };
}

// Blocks of one id within this many blocks are one source (a well, a house wall): the nearest member stands for it.
const MERGE = 6;
const keyOf = (row) => row.kind === 'mob' ? `${row.dimension}|mob|${row.stableId ?? `${row.id}@${row.x},${row.y},${row.z}`}`
	: row.kind === 'container' ? `${row.dimension}|${row.id}@${row.x},${row.y},${row.z}` : null;

/**
 * Merges an observation into memory (mutated and returned). Re-seen rows refresh; a remembered block or container whose
 * cell the body now sees holding something else is dropped; rows past RESOURCE_TTL_MS or RESOURCE_KEEP_RADIUS go.
 */
export function rememberResources(memory, observation, { now = Date.now() } = {}) {
	const body = bodyOf(observation);
	if (body === null || deadSample(observation)) return memory;
	const rows = memory.rows;
	// A cell the observation shows now with another block (or air) no longer holds what was remembered there.
	const disproved = resourceDisproof(memory, observation, body.dimension);
	for (const [key, row] of rows) {
		if (row.kind === 'mob') continue;
		if (row.dimension === body.dimension && disproved(`${row.x},${row.y},${row.z}`, row.id)) rows.delete(key);
	}
	for (const row of observedResources(observation, { now })) {
		if (row.kind !== 'mob' && disproved(`${row.x},${row.y},${row.z}`, row.id)) continue;
		const exact = keyOf(row);
		if (exact !== null) {
			// Far sight alone can show a different container at the same position.
			if (row.kind === 'container') for (const other of CONTAINERS) {
				if (other !== row.id) rows.delete(keyOf({ ...row, id: other }));
			}
			const prior = rows.get(exact);
			const expired = prior?.kind === 'container' && now - prior.seenAt > RESOURCE_TTL_MS;
			rows.set(exact, expired ? row : { ...prior, ...row });
			continue;
		}
		const known = rows.get(`${row.dimension}|${row.id}@${row.x},${row.y},${row.z}`);
		if (known?.enclosed) known.enclosed = false;
		// A block: one row per id and neighbourhood (a MERGE-sized grid cell), at the nearest member seen. A door is its own row.
		let merged = false;
		const cellKey = (bx, by, bz) => `${row.dimension}|${row.id}#${bx},${by},${bz}`;
		const [bx, by, bz] = [Math.floor(row.x / MERGE), Math.floor(row.y / MERGE), Math.floor(row.z / MERGE)];
		const bucket = row.id.endsWith('_door') ? null : cellKey(bx, by, bz);
		// The same id within MERGE blocks may sit in a neighbouring grid cell: the 27 cells around are checked.
		let key = null, old = null;
		if (bucket !== null) {
			for (let dx = -1; dx <= 1 && old === null; dx++) for (let dy = -1; dy <= 1 && old === null; dy++) for (let dz = -1; dz <= 1 && old === null; dz++) {
				const candidate = rows.get(cellKey(bx + dx, by + dy, bz + dz));
				if (candidate && Math.abs(candidate.x - row.x) <= MERGE && Math.abs(candidate.y - row.y) <= MERGE && Math.abs(candidate.z - row.z) <= MERGE) {
					key = cellKey(bx + dx, by + dy, bz + dz); old = candidate;
				}
			}
		}
		if (old) {
			const closer = Math.hypot(row.x + 0.5 - body.x, row.z + 0.5 - body.z) < Math.hypot(old.x + 0.5 - body.x, old.z + 0.5 - body.z);
			rows.set(key, { ...old, ...(closer ? { x: row.x, y: row.y, z: row.z } : {}), count: Math.max(old.count, row.count), seenAt: now,
				source: closer ? row.source : old.source, placed: old.placed || row.placed, enclosed: false, ...(row.structure ? { structure: row.structure } : {}) });
			merged = true;
		}
		if (!merged) rows.set(bucket ?? `${row.dimension}|${row.id}@${row.x},${row.y},${row.z}`, row);
	}
	for (const [key, row] of rows) {
		const far = row.dimension === body.dimension && Math.hypot(row.x + 0.5 - body.x, row.z + 0.5 - body.z) > RESOURCE_KEEP_RADIUS;
		if (now - row.seenAt > RESOURCE_TTL_MS || far) rows.delete(key);
	}
	return memory;
}

/**
 * Forgets sources the agent's own action took (memory mutated and returned). A sample never lists air, so a mined
 * cell is otherwise never contradicted.
 * - break_block SUCCEEDED BLOCK_BROKEN: the broken cell.
 * - mine_vein SUCCEEDED VEIN_MINED: the start cell, and every row of the same ore within 2 when no seen block of it is left.
 */
export function forgetResourceResult(memory, observation, { actionType, arguments: args, state, reasonCode, message = null } = {}) {
	if (!memory?.rows || state !== 'SUCCEEDED' || !args || ![args.x, args.y, args.z].every(Number.isFinite)) return memory;
	const dimension = observation?.world?.dimension ?? observation?.dimension ?? null;
	const [x, y, z] = [Math.floor(args.x), Math.floor(args.y), Math.floor(args.z)];
	let reach = -1, ore = null;
	if (actionType === 'break_block' && reasonCode === 'BLOCK_BROKEN') reach = 0;
	else if (actionType === 'mine_vein' && reasonCode === 'VEIN_MINED') {
		reach = /no seen block of it is left/.test(String(message ?? '')) ? 2 : 0;
		ore = /mined: \d+ (minecraft:[a-z0-9_]+)/.exec(String(message ?? ''))?.[1] ?? null;
	}
	if (reach < 0) return memory;
	const same = (what) => ore !== null && what.replace(':deepslate_', ':') === ore.replace(':deepslate_', ':');
	for (const [key, row] of memory.rows) {
		if (row.kind === 'mob' || (dimension !== null && row.dimension !== dimension)) continue;
		const at = row.x === x && row.y === y && row.z === z;
		const near = Math.max(Math.abs(row.x - x), Math.abs(row.y - y), Math.abs(row.z - z)) <= reach;
		if (at || (near && same(row.id))) memory.rows.delete(key);
	}
	return memory;
}

/**
 * Merges blocks the body knows of without a sight line now (an ore a dig sighted through rock) as rows with `enclosed: true`.
 * As in rememberResources, a far or contradicted block is not merged: the store is copied every few seconds.
 */
export function rememberKnownBlocks(memory, observation, blocks, { now = Date.now(), source = 'vein', tick = null } = {}) {
	const body = bodyOf(observation);
	if (body === null || deadSample(observation) || !Array.isArray(blocks)) return memory;
	const disproved = resourceDisproof(memory, observation, body.dimension);
	for (const block of blocks) {
		const blockId = id(block?.blockId);
		if (!finite(block?.x, block?.y, block?.z) || TERRAIN.test(blockId)) continue;
		if (Math.hypot(Math.floor(block.x) + 0.5 - body.x, Math.floor(block.z) + 0.5 - body.z) > RESOURCE_KEEP_RADIUS) continue;
		const cell = `${Math.floor(block.x)},${Math.floor(block.y)},${Math.floor(block.z)}`;
		if (disproved(cell, blockId, block.tick)) continue;
		const key = `${body.dimension}|${blockId}@${cell}`;
		// The store keeps the game tick each block was last seen: its age, not the time of this copy, so a block not seen
		// for 30 min (mined out of sight, say) ages out instead of being refreshed every few seconds.
		const seenAt = Number.isFinite(tick) && Number.isFinite(block.tick) ? now - Math.max(0, tick - block.tick) * 50 : now;
		if (now - seenAt > RESOURCE_TTL_MS) continue;
		const old = memory.rows.get(key);
		if (old) { memory.rows.set(key, { ...old, seenAt: Math.max(old.seenAt, seenAt) }); continue; }
		const row = rowOf(CONTAINERS.has(blockId) ? 'container' : 'block', blockId, block.x, block.y, block.z, { source, seenAt, dimension: body.dimension });
		row.enclosed = true;
		memory.rows.set(key, row);
	}
	return memory;
}

/** Known rows of the body's dimension, nearest first, distance from the observation's body. */
export function knownResources(memory, observation, { ids = null, kinds = null, maxDistance = Infinity, includeOpened = true } = {}) {
	const body = bodyOf(observation);
	if (body === null || !memory?.rows) return [];
	const wanted = ids === null ? null : new Set([...ids].map(id));
	const kindSet = kinds === null ? null : new Set(kinds);
	const out = [];
	for (const row of memory.rows.values()) {
		if (row.dimension !== body.dimension) continue;
		if (wanted !== null && !wanted.has(row.id)) continue;
		if (kindSet !== null && !kindSet.has(row.kind)) continue;
		if (!includeOpened && row.kind === 'container' && row.opened) continue;
		const distance = Math.round(Math.hypot(row.x + 0.5 - body.x, row.y + 0.5 - body.y, row.z + 0.5 - body.z) * 10) / 10;
		if (distance > maxDistance) continue;
		out.push({ ...row, distance });
	}
	return out.sort((a, b) => a.distance - b.distance);
}
