// Containers as sources for obtain's planner, priced by the walk to it and the mean count of each item one opened chest
// holds (config/loot-yield.json, from the game's own loot tables: scripts/loot-yield.mjs).
import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';

let cached = null;
const config = () => (cached ??= JSON.parse(readFileSync(fileURLToPath(new URL('../config/loot-yield.json', import.meta.url)), 'utf8')));
export function lootYields() {
	return config().tables;
}

// Job blocks that mark a village building (scripts/loot-yield.mjs reads them from the game's village buildings).
export const JOB_BLOCK = /^(minecraft:)?(smithing_table|grindstone|blast_furnace|smoker|cartography_table|fletching_table|stonecutter|loom|water_cauldron|cauldron|brewing_stand|barrel)$/;

/**
 * Mean count of an item in one village building of a kind, chests it may not have included: the building kind is the
 * job block standing in it ('none' for an ordinary house).
 */
export function houseYield(job, item, { houses = config().houses, yields = lootYields() } = {}) {
	const kind = houses?.[bare(job ?? 'none')] ?? houses?.none;
	if (!kind || !(kind.buildings > 0)) return 0;
	const id = bare(item);
	return Object.entries(kind.chests).reduce((sum, [table, n]) => sum + n * (yields[table]?.[id] ?? 0), 0) / kind.buildings;
}

// Structures whose chests sit behind a fight the planner does not price (pillager outposts, bastions, fortresses, ancient
// and end cities, trial chambers, mansions) are left out on purpose. So is the mineshaft: its loot rides in chest minecarts.
const STRUCTURE_TABLES = [
	[/^village/, (name) => name.startsWith('chests/village/')],
	[/^shipwreck/, (name) => /^chests\/shipwreck_/.test(name)],
	[/^ruined.portal/, (name) => name === 'chests/ruined_portal'],
	[/^desert.(temple|pyramid)/, (name) => name === 'chests/desert_pyramid'],
	[/^jungle.(temple|pyramid)/, (name) => name === 'chests/jungle_temple'],
	[/^igloo/, (name) => name === 'chests/igloo_chest'],
	[/^buried.treasure/, (name) => name === 'chests/buried_treasure'],
	[/^(ocean|underwater).ruin/, (name) => /^chests\/underwater_ruin_/.test(name)],
	[/^stronghold/, (name) => /^chests\/stronghold_/.test(name)],
];
// How far from a structure's sighted point its chests lie (a village spreads wider than a shipwreck).
const STRUCTURE_REACH = { village: 48 };
const DEFAULT_REACH = 32;
export const structureReach = (name) => STRUCTURE_REACH[bare(name).replace(/_/g, ' ').toLowerCase().split(' ')[0]] ?? DEFAULT_REACH;
const CONTAINERS = /^(minecraft:)?(chest|trapped_chest|barrel)$/;

const bare = (value) => String(value ?? '').replace(/^minecraft:/, '');
const structureName = (row) => bare(row?.structure ?? row?.what ?? '').replace(/_/g, ' ').toLowerCase();

/** The chest tables of a structure by its sighted name, or [] when its chests are not a priced source. */
export function structureTables(name, yields = lootYields()) {
	const key = bare(name).replace(/_/g, ' ').toLowerCase();
	const match = STRUCTURE_TABLES.find(([pattern]) => pattern.test(key));
	return match ? Object.keys(yields).filter(match[1]) : [];
}

/** Mean count of an item in one opened chest of any of these tables (each table equally likely). */
export function chestYield(tables, item, yields = lootYields()) {
	if (tables.length === 0) return 0;
	const id = bare(item);
	return tables.reduce((sum, table) => sum + (yields[table]?.[id] ?? 0), 0) / tables.length;
}

const finite = (row) => [row?.x, row?.y, row?.z].every(Number.isFinite);
// Ledger keys carry the dimension (obtain-runner lootKey): the same coordinates in another dimension are another place.
const keyIn = (dimension) => (row) => `${dimension ?? 'minecraft:overworld'}|${Math.floor(row.x)},${Math.floor(row.y)},${Math.floor(row.z)}`;

// The loot table has rolled, but only an inspection can tell whether anything remains.
// The server lists a transfer target only when visible. Never walk to inspect an unknown remainder.
export function canInspectRolledChest(o, cell) {
	const remembered = o.continuity?.rememberedSections ?? [];
	if (remembered.includes('nearbyContainers')) return false;
	const here = (row) => row.x === cell.x && row.y === cell.y && row.z === cell.z;
	const ray = o.interaction?.rayTarget;
	if (!remembered.includes('interaction') && ray?.type === 'block' && here(ray) && bare(ray.blockId) !== 'chest') return false;
	if (!remembered.includes('blocks') && o.blocks?.some((row) => here(row) && bare(row.blockId) !== 'chest')) return false;
	return o.nearbyContainers?.some((row) => here(row) && bare(row.blockId) === 'chest' && row.withinInteractionRange === true
		&& row.visible !== false && row.stale !== true && row.perceivedBy !== 'sound' && row.capabilities?.includes('transfer_container')) === true;
}

/**
 * structures: earlier sightings kept by the caller, since a structure leaves the sighted rows once the body walks off.
 * A container outside any known structure is someone's storage, not loot.
 */
export function lootSources(o, { opened = new Set(), searched = new Set(), structures: known = [], partial = new Set(), yields = lootYields() } = {}) {
	const at = o?.position ?? o?.player;
	if (!finite(at)) return [];
	const dimension = o.world?.dimension;
	const key = keyIn(dimension);
	const structures = (o.sighted?.structures ?? []).filter(finite)
		.map((row) => ({ name: structureName(row), x: row.x, y: row.y, z: row.z, tables: structureTables(structureName(row), yields) }))
		.filter((row) => row.tables.length > 0);
	const remembered = known.filter((row) => finite(row) && (!row.dimension || row.dimension === dimension))
		.map((row) => ({ name: structureName(row), x: row.x, y: row.y, z: row.z, tables: structureTables(structureName(row), yields) }))
		.filter((row) => row.tables.length > 0 && !structures.some((s) => s.name === row.name && Math.hypot(s.x - row.x, s.z - row.z) < 48));
	const all = [...structures, ...remembered];
	const distance = (row) => Math.hypot(row.x + 0.5 - at.x, row.y + 0.5 - at.y, row.z + 0.5 - at.z);
	const owner = (row) => all.filter((s) => Math.hypot(s.x - row.x, s.z - row.z) <= (STRUCTURE_REACH[s.name.split(' ')[0]] ?? DEFAULT_REACH))
		.sort((a, b) => Math.hypot(a.x - row.x, a.z - row.z) - Math.hypot(b.x - row.x, b.z - row.z))[0] ?? null;
	// Containers: the shared seen-resource rows (they carry opened) and the blocks in view now, which a row may not hold yet.
	const shared = Array.isArray(o.seenResources) ? o.seenResources.filter((row) => row?.kind === 'container' && (!row.dimension || row.dimension === dimension)) : [];
	// A chest whose taking a stop cut short (partial) stays a source although its loot is rolled.
	const rolled = new Set(shared.filter((row) => row.opened === true).map(key).filter((cell) => !partial.has(cell)));
	const rows = [...shared, ...[...(o.blocks ?? []), ...(o.nearbyContainers ?? [])].map((row) => ({ ...row, id: row.blockId }))];
	const chests = new Map();
	for (const row of rows) {
		if (!finite(row) || !CONTAINERS.test(row.id ?? row.blockId ?? '') || opened.has(key(row))) continue;
		const inspect = rolled.has(key(row));
		if (inspect && !canInspectRolledChest(o, row)) continue;
		const home = owner(row);
		if (home === null) continue;
		chests.set(key(row), { kind: 'chest', x: row.x, y: row.y, z: row.z, distance: distance(row), tables: home.tables, structure: home.name,
			...(inspect ? { inspectRolled: true, dimension, worldId: o.world?.worldId } : {}) });
	}
	const places = all.filter((row) => !searched.has(key(row)))
		.map((row) => ({ kind: 'structure', name: row.name, x: row.x, y: row.y, z: row.z, distance: distance(row), tables: row.tables }));
	return [...chests.values(), ...places].sort((a, b) => a.distance - b.distance);
}

// What the body takes from an opened chest besides the plan's own items: what a player grabs on the way through.
export const LOOT_KEEP = /^(iron_ingot|iron_nugget|raw_iron|gold_ingot|gold_nugget|raw_gold|diamond|emerald|obsidian|coal|charcoal|flint|ender_pearl|bread|apple|golden_apple|enchanted_golden_apple|carrot|potato|baked_potato|beetroot|cooked_[a-z]+|beef|porkchop|mutton|chicken|rabbit|cod|salmon|wheat|hay_block|string|leather|book|bucket|water_bucket|lava_bucket|shield|bow|arrow|torch|[a-z_]*_bed|(iron|diamond|stone|golden|chainmail)_(pickaxe|axe|shovel|sword|helmet|chestplate|leggings|boots)|flint_and_steel|tnt|saddle)$/;
