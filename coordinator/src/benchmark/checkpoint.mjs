/** Save points: rebuild a real game's state at a milestone as a long-run start on the same seed.
 * Terrain regenerates from the seed, so blocks the agent placed or dug are gone; portals it used are rebuilt. */
const DIMS = { overworld: 'minecraft:overworld', nether: 'minecraft:the_nether', end: 'minecraft:the_end' };

export const NAMED_MILESTONES = {
	iron_pickaxe: 'item:minecraft:iron_pickaxe>=1',
	nether: 'dim:nether',
	fortress: 'adv:nether/find_fortress',
	blaze_rods: 'item:minecraft:blaze_rod>=6',
	pearls: 'item:minecraft:ender_pearl>=12',
	eyes: 'item:minecraft:ender_eye>=12',
	stronghold: 'adv:story/follow_ender_eye',
	end: 'dim:end',
};

// Item compounds in any key order: older drops print `{components: {...}, count, Slot, id}`, 26.3 prints `{Slot, id, count, components: {...}}`.
// Each entry is read with its components block cut out, so an id or count nested inside components is never taken for the item's own.
// A quoted SNBT string ("..." or '...') may hold braces, the other quote and backslash escapes; none of them count.
function skipString(text, i) {
	const quote = text[i];
	for (i++; i < text.length; i++) {
		if (text[i] === '\\') i++;
		else if (text[i] === quote) return i;
	}
	return -1;
}

function compounds(text) {
	const out = [];
	for (let i = 0, depth = 0, from = -1; i < text.length; i++) {
		if (text[i] === '"' || text[i] === "'") { i = skipString(text, i); if (i < 0) break; continue; }
		if (text[i] === '{') { if (depth++ === 0) from = i; }
		else if (text[i] === '}' && --depth === 0) out.push(text.slice(from + 1, i));
	}
	return out;
}

function readItem(body) {
	const at = body.search(/\bcomponents: \{/);
	let components = '', rest = body;
	if (at >= 0) {
		const open = body.indexOf('{', at);
		const [inner] = compounds(body.slice(open));
		components = inner ?? '';
		rest = body.slice(0, at) + body.slice(open + components.length + 2);
	}
	const id = rest.match(/\bid: "([^"]+)"/)?.[1];
	if (!id) return null;
	const damage = components.match(/"minecraft:damage": (\d+)/)?.[1];
	return { id, count: Number(rest.match(/\bcount: (\d+)/)?.[1] ?? 1), slot: rest.match(/\bSlot: (\d+)b/)?.[1], damage: damage === undefined ? null : Number(damage) };
}

export function parseInventory(nbt) {
	const items = [];
	for (const body of compounds(String(nbt ?? ''))) {
		const item = readItem(body);
		if (item && item.slot !== undefined) items.push({ id: item.id, count: item.count, slot: Number(item.slot), damage: item.damage });
	}
	return items;
}

// Slot names live in the player record (`equipment: {head: ..., offhand: ...}`); the sampled equipment list has neither names nor the offhand.
export function parseEquipment(entityNbt, equipmentNbt = '') {
	const out = {};
	const text = String(entityNbt ?? '');
	const at = text.search(/\bequipment: \{/);
	if (at >= 0) {
		const [map = ''] = compounds(text.slice(text.indexOf('{', at)));
		for (const m of map.matchAll(/\b(head|chest|legs|feet|offhand): \{/g)) {
			const [body] = compounds(map.slice(m.index + m[0].length - 1));
			const item = body === undefined ? null : readItem(body);
			if (item) out[m[1]] = { id: item.id, damage: item.damage };
		}
	}
	if (Object.keys(out).length) return out;
	for (const body of compounds(String(equipmentNbt ?? '').replace(/^\s*\[/, ''))) {
		const item = readItem(body);
		const slot = item && { helmet: 'head', chestplate: 'chest', leggings: 'legs', boots: 'feet' }[item.id.match(/_(helmet|chestplate|leggings|boots)$/)?.[1]];
		if (slot) out[slot] = { id: item.id, damage: item.damage };
	}
	return out;
}

const countOf = (sample, id) => parseInventory(sample.inventoryNbt).filter(i => i.id === id).reduce((n, i) => n + i.count, 0)
	+ Object.values(parseEquipment(sample.entityNbt, sample.equipmentNbt)).filter(i => i.id === id).length;

/** `item:<id>>=N`, `dim:<overworld|nether|end>`, `adv:<path>`, `minute:<M>` (from the first sample), `at:<epochMs>` (the first sample at or after that wall time), or a name in NAMED_MILESTONES. */
export function milestoneTest(spec) {
	const text = NAMED_MILESTONES[spec] ?? spec;
	let m;
	if ((m = text.match(/^item:([a-z0-9_:]+)>=(\d+)$/))) return (s) => countOf(s, m[1]) >= Number(m[2]);
	if ((m = text.match(/^dim:(overworld|nether|end)$/))) return (s) => s.dimension === DIMS[m[1]];
	if ((m = text.match(/^adv:([a-z0-9_\/]+)$/))) return (s) => (s.advancements ?? []).includes(m[1]);
	if ((m = text.match(/^minute:(\d+(?:\.\d+)?)$/))) { const ms = Number(m[1]) * 60000; return (s, first) => s.at - first.at >= ms; }
	if ((m = text.match(/^at:(\d+)$/))) { const at = Number(m[1]); return (s) => s.at >= at; }
	throw new TypeError(`Unknown milestone ${spec}; use ${Object.keys(NAMED_MILESTONES).join(', ')} or item:/dim:/adv:/minute:/at:`);
}

const withDamage = (id, damage) => damage ? `${id}[minecraft:damage=${damage}]` : id;
const block = (p) => p.map(Math.floor);

function portalCommands(dimension, [x, y, z]) {
	return [
		`execute in ${dimension} run fill ${x - 1} ${y - 1} ${z} ${x + 2} ${y + 3} ${z} minecraft:obsidian`,
		// Open both sides so the agent can step out; only plain ground is cleared, never lava or water.
		...['#minecraft:replaceable', '#minecraft:base_stone_overworld', '#minecraft:base_stone_nether', '#minecraft:dirt'].map(tag => `execute in ${dimension} run fill ${x} ${y} ${z - 1} ${x + 1} ${y + 2} ${z + 1} minecraft:air replace ${tag}`),
		`execute in ${dimension} run fill ${x} ${y} ${z} ${x + 1} ${y + 2} ${z} minecraft:nether_portal[axis=x]`,
	];
}

// The fixture of a used bed whose foot is at x,y,z (head one block east), and the spawn it sets.
const bedFixture = (ow, [x, y, z]) => ({
	commands: [
		`execute in ${ow} run fill ${x - 1} ${y - 1} ${z - 1} ${x + 2} ${y - 1} ${z + 1} minecraft:stone`,
		`execute in ${ow} run fill ${x - 1} ${y} ${z - 1} ${x + 2} ${y + 1} ${z + 1} minecraft:air`,
		`execute in ${ow} run setblock ${x} ${y} ${z} minecraft:red_bed[facing=east,part=foot]`,
		`execute in ${ow} run setblock ${x + 1} ${y} ${z} minecraft:red_bed[facing=east,part=head]`],
	finalCommand: `execute in ${ow} run spawnpoint {agent} ${x} ${y} ${z}`,
});

/**
 * A prepared player's respawn: a bed placed and used in the Overworld, its foot at {@code foot} and its head one block
 * east. The cells round it are cleared to air over a stone floor so the bed stands and the body can stand up beside it;
 * the spawn is set by a vanilla bed interaction during preparation, without a forced spawn. A bed the
 * save point already had is taken away (a player has one spawn). With {@code item}, a spare bed goes in the bag.
 * Mutates and returns the checkpoint.
 */
export function withBedSpawn(checkpoint, [x, y, z], { item = false } = {}) {
	const setup = checkpoint.setup, ow = DIMS.overworld;
	const previous = checkpoint.bedSpawn?.dimension === ow ? checkpoint.bedSpawn.position : null;
	if (previous) {
		const old = bedFixture(ow, previous);
		setup.commands = setup.commands.filter(c => !old.commands.includes(c));
		setup.finalCommands = (setup.finalCommands ?? []).filter(c => c !== old.finalCommand);
		setup.loadChunks = (setup.loadChunks ?? []).filter(c => !(c.dimension === ow && c.position.join() === previous.join()));
		checkpoint.notes = (checkpoint.notes ?? []).filter(n => !n.startsWith('Respawn point: a red bed at '));
	}
	const bed = bedFixture(ow, [x, y, z]);
	setup.commands = [...setup.commands, ...bed.commands];
	setup.loadChunks = [...(setup.loadChunks ?? []).filter(c => !(c.dimension === ow && c.position.join() === [x, y, z].join())), { dimension: ow, position: [x, y, z] }].slice(-8);
	setup.usedBedSpawn = { dimension: ow, position: [x, y, z] };
	if (item) setup.inventory = [...setup.inventory, { item: 'minecraft:red_bed', count: 1 }];
	checkpoint.bedSpawn = { dimension: ow, position: [x, y, z] };
	checkpoint.notes = [...(checkpoint.notes ?? []).filter(n => !/bed spawn is not restored/.test(n)),
		`Respawn point: a red bed at ${x},${y},${z} in the Overworld (foot; head east), used through vanilla bed interaction; breaking it restores world-spawn recovery.${item ? ' A spare bed is in the bag.' : ''}`];
	return checkpoint;
}

/** The last overworld<->nether crossing at or before index i: the cell left behind and the cell arrived at. */
export function lastCrossing(samples, i) {
	for (let j = i; j > 0; j--) {
		const a = samples[j - 1], b = samples[j];
		const pair = new Set([a.dimension, b.dimension]);
		if (a.dimension !== b.dimension && pair.has(DIMS.overworld) && pair.has(DIMS.nether)) {
			const ow = a.dimension === DIMS.overworld ? a : b, ne = a.dimension === DIMS.nether ? a : b;
			return { overworld: block([ow.position.x, ow.position.y, ow.position.z]), nether: block([ne.position.x, ne.position.y, ne.position.z]) };
		}
	}
	return null;
}

/** One footstep in the mod's route memory: the block the feet stand in, as RouteMemory.point counts it. */
function footstep({ x, y, z }) { return [Math.floor(x), Math.floor(y + 0.5), Math.floor(z)]; }

/** Samples further apart than this are not one walk (a fall, a teleport, a respawn): the remembered route breaks there. */
export const ROUTE_BREAK_BLOCKS = 16;
/** A vanilla RCON command is read into a 1,460-byte buffer: each route command stays well under it. */
const ROUTE_COMMAND_CHARS = 1200;

/**
 * Start on the standing ground nearest the saved height, not on the highest ground of the cave scan. A carried walk ends
 * where the body stood, so retrace can join it from there; the no-route side of a way-home pair gets the same start so the
 * pair differs only by the route.
 */
export function withSavedFloorStart(checkpoint) {
	checkpoint.setup.startNearSavedY = true;
	return checkpoint;
}

/**
 * The walked way home a save point carries: the body's sampled positions in the save point's dimension, from the portal
 * it came through to the milestone, filled in between samples (about a second apart) so consecutive footsteps join, as
 * mineagen route commands that run once the body exists. The portal it came through is remembered as well. Blocks it dug
 * or placed on the way are not rebuilt: a footstep through a tunnel the regenerated world lacks is still remembered.
 */
export function withRoute(checkpoint, samples, { maxFootsteps = 4096 } = {}) {
	const index = checkpoint.sampleIndex, dimension = samples[index]?.dimension;
	if (!dimension) throw new Error('No milestone sample for the route');
	let from = index;
	while (from > 0 && samples[from - 1].dimension === dimension) from--;
	const walks = [];
	let last = null;
	for (let k = from; k <= index; k++) {
		const at = footstep(samples[k].position);
		const gap = last ? Math.max(...at.map((v, axis) => Math.abs(v - last[axis]))) : Infinity;
		if (gap === 0) continue;
		// A death ends the walk even when the respawn is close by: the mod keeps lives apart, and so does the carried route.
		const died = k > from && (samples[k].deathCounter ?? 0) !== (samples[k - 1].deathCounter ?? 0);
		if (!last || died || Math.hypot(at[0] - last[0], at[1] - last[1], at[2] - last[2]) > ROUTE_BREAK_BLOCKS) walks.push([]);
		else for (let t = 1; t < gap; t++) walks.at(-1).push(last.map((v, axis) => Math.round(v + (at[axis] - v) * t / gap)));
		walks.at(-1).push(at);
		last = at;
	}
	// The newest footsteps, as the mod keeps them.
	let budget = maxFootsteps;
	const kept = walks.reverse().map(walk => { const take = walk.slice(Math.max(0, walk.length - budget)); budget -= take.length; return take; }).filter(w => w.length > 1).reverse();
	const path = dimension.replace(/^minecraft:/, '');
	const commands = [];
	for (const walk of kept) {
		// Each command starts on the previous one's last footstep, so the remembered walk stays joined across commands.
		let line = [];
		for (const at of walk) {
			const next = [...line, at.join(' ')];
			if (line.length > 1 && `mineagen route remember {agent} ${path} ${next.join(';')}`.length > ROUTE_COMMAND_CHARS) {
				commands.push(`mineagen route remember {agent} ${path} ${line.join(';')}`);
				line = [line.at(-1), at.join(' ')];
			} else line = next;
		}
		if (line.length > 1) commands.push(`mineagen route remember {agent} ${path} ${line.join(';')}`);
	}
	const portal = (checkpoint.setup.loadChunks ?? []).find(c => c.dimension === dimension && dimension !== DIMS.overworld)?.position;
	if (portal) commands.push(`mineagen route portal {agent} ${path} ${portal.join(' ')}`);
	const footsteps = kept.reduce((n, walk) => n + walk.length, 0);
	checkpoint.setup.finalCommands = [...(checkpoint.setup.finalCommands ?? []).filter(c => !c.startsWith('mineagen route ')), ...commands];
	withSavedFloorStart(checkpoint);
	checkpoint.route = { dimension, footsteps, walks: kept.length, portal: portal ?? null, fromSample: from };
	checkpoint.notes = [...(checkpoint.notes ?? []).filter(n => !n.startsWith('Route memory: ')),
		`Route memory: ${footsteps} footsteps walked in ${path} since the portal${portal ? ` at ${portal.join(',')}` : ''}, in ${kept.length} joined stretch${kept.length === 1 ? '' : 'es'}; the blocks dug or placed along it are not rebuilt.`];
	return checkpoint;
}

export function buildCheckpoint(samples, { milestone, seed, source = null }) {
	if (!samples.length) throw new Error('No samples');
	const test = milestoneTest(milestone);
	const index = samples.findIndex(s => test(s, samples[0]));
	if (index < 0) throw new Error(`Milestone ${milestone} never reached in this game`);
	const s = samples[index];
	const pos = [s.position.x, s.position.y, s.position.z];
	const equipment = parseEquipment(s.entityNbt, s.equipmentNbt);
	const inventory = parseInventory(s.inventoryNbt).map(i => ({ item: withDamage(i.id, i.damage), count: i.count }));
	// The armour fixture covers the four armour slots; an offhand item (usually a shield) goes back in the bag.
	if (equipment.offhand) inventory.push({ item: withDamage(equipment.offhand.id, equipment.offhand.damage), count: 1 });
	const armour = Object.fromEntries(['head', 'chest', 'legs', 'feet'].filter(k => equipment[k]).map(k => [k, withDamage(equipment[k].id, equipment[k].damage)]));
	const setup = { dimension: s.dimension, position: pos, generality: true, commands: [], inventory, armour, effects: [], mobs: [], freezeUntilGoalStart: true,
		time: Number.isFinite(s.gameTime) ? s.gameTime % 24000 : 1000 };
	// Start on natural ground near the saved spot: a tunnel the agent dug does not exist in the regenerated world.
	// The player's earlier advancements come back too: the route reads a past Nether visit from story/enter_the_nether, and
	// without it a save point holding eyes was sent to build a Nether portal (recipe unlocks are left out).
	setup.advancements = (s.advancements ?? []).filter(a => typeof a === 'string' && /^[a-z0-9_]+\/[a-z0-9_\/]+$/.test(a) && !a.startsWith('recipes/')).slice(0, 128);
	if (s.dimension === DIMS.overworld || s.dimension === DIMS.end) setup.groundBelowCanopy = true;
	else Object.assign(setup, { naturalCave: true, caveMaxY: Math.min(120, Math.floor(pos[1]) + 12), caveMinY: Math.max(5, Math.floor(pos[1]) - 12) });
	const crossing = lastCrossing(samples, index);
	if (!crossing && samples[0].dimension === DIMS.nether) {
		// The game began in the Nether at a portal; a lit Nether portal makes its own Overworld exit when used.
		const cell = block([samples[0].position.x, samples[0].position.y, samples[0].position.z]);
		if (s.dimension === DIMS.nether && Math.hypot(cell[0] - pos[0], cell[2] - pos[2]) < 8) cell[2] = Math.floor(pos[2]) + 3;
		setup.loadChunks = [{ dimension: DIMS.nether, position: cell }];
		setup.commands.push(...portalCommands(DIMS.nether, cell));
	}
	if (crossing) {
		// The start search only tries columns 8k blocks from the saved spot, so a portal 3 blocks off cannot swallow the start.
		for (const [dim, cell] of [[DIMS.overworld, crossing.overworld], [DIMS.nether, crossing.nether]])
			if (dim === s.dimension && Math.hypot(cell[0] - pos[0], cell[2] - pos[2]) < 8) cell[2] = Math.floor(pos[2]) + 3;
		setup.loadChunks = [{ dimension: DIMS.overworld, position: crossing.overworld }, { dimension: DIMS.nether, position: crossing.nether }];
		setup.commands.push(...portalCommands(DIMS.overworld, crossing.overworld), ...portalCommands(DIMS.nether, crossing.nether));
	}
	return {
		milestone, sampleIndex: index, minute: Math.round((s.at - samples[0].at) / 600) / 100, seed: String(seed), source,
		priorAdvancements: s.advancements ?? [], deathsBefore: s.deathCounter ?? null, setup,
		notes: ['Terrain regenerates from the seed: placed blocks, chests and dropped items are gone.', 'Respawn point is the world spawn; a bed spawn is not restored.', 'Only tool wear is kept from item components; enchantments are dropped.'],
	};
}
