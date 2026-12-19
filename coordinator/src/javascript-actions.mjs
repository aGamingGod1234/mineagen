import { BLOCK_FACES, MAX_IDENTIFIER_LENGTH } from './constants.mjs';
import { UNSEARCHABLE_BLOCKS } from './native-minecraft-tools.mjs';
import { visibleObservation, visibleEntity } from './player-visible-facts.mjs';
import { validateAction, ValidationError } from './schema.mjs';

const offsets = { up: [0, 1, 0], down: [0, -1, 0], east: [1, 0, 0], west: [-1, 0, 0], south: [0, 0, 1], north: [0, 0, -1] };
const armour = { head: '_helmet', chest: '_chestplate', legs: '_leggings', feet: '_boots' };
const eyeHeight = { standing: 1.62, crouching: 1.27, swimming: 0.4, fall_flying: 0.4, spin_attack: 0.4, sleeping: 0.2 };
const placeable = /^minecraft:(?:stone|cobblestone|cobbled_deepslate|deepslate|dirt|grass_block|gravel|tuff|granite|sand|diorite|andesite|obsidian|basalt|netherrack|nether_bricks|blackstone|end_stone|[a-z_]+_(?:planks|log)|crafting_table|furnace|torch|chest)$/;
const axes = ['x', 'y', 'z'];
const xyz = ({ x, y, z }) => ({ x, y, z });
const same = (a, b) => axes.every(k => a[k] === b[k]);
const distance = (a, b) => Math.hypot(a.x - b.x, a.y - b.y, a.z - b.z);
const finite = p => axes.every(k => Number.isFinite(p?.[k]));
const current = (o, section) => !o.continuity?.rememberedSections?.includes(section);
const visible = row => row && row.visible !== false && row.remembered !== true && (row.perceivedBy === undefined || row.perceivedBy === 'sight');
const localBlocks = o => current(o, 'blocks') ? (o.blocks ?? []).filter(visible) : [];
const entities = o => current(o, 'entities') ? (o.entities ?? []).filter(e => visible(e) && e.perceivedBy === 'sight') : [];
const items = o => current(o, 'inventory') ? o.inventory?.items ?? [] : [];

// Only validation inside this module becomes a guest failure. In particular an authority
// exception from observe, action or inspect must stop the program at its caller.
class InvalidCall extends Error {
	constructor(code, message) { super(message); this.code = code; }
}
function check(ok, code, message) {
	if (!ok) throw new InvalidCall(code, message);
}

function id(value) {
	check(typeof value === 'string' && /^(?:[a-z0-9_.-]+:)?[a-z0-9_./-]+$/.test(value), 'INVALID_FIELD', 'Expected an item or block identifier');
	const name = value.includes(':') ? value : 'minecraft:' + value;
	check(name.length <= MAX_IDENTIFIER_LENGTH, 'INVALID_FIELD', 'Identifier is too long');
	return name;
}

function point(value) {
	const p = value?.position ?? value;
	check(finite(p) && Math.abs(p.x) <= 30_000_000 && Math.abs(p.z) <= 30_000_000 && Math.abs(p.y) <= 2_048,
		'INVALID_FIELD', 'Expected finite x, y, z inside the world');
	return xyz(p);
}

function eye(o) {
	const height = eyeHeight[o.player.pose] ?? (o.player.crouching ? 1.27 : 1.62);
	return { ...o.position, y: o.position.y + height };
}

// A tall mob's feet may be close while its whole body is below melee reach, and
// a large mob's nearest hitbox face can be closer than its reported position.
function meleeReach(o, target) {
	const box = target.bounds;
	if (!box) return Number.isFinite(target.distance) && target.distance >= 0 && target.distance <= 3;
	const from = eye(o);
	const gap = (low, high, at) => Math.max(low - at, 0, at - high);
	return Math.hypot(gap(box.minX, box.maxX, from.x), gap(box.minY, box.maxY, from.y), gap(box.minZ, box.maxZ, from.z)) < 3;
}

function blocksAt(position, rows) {
	const cells = new Map();
	for (const b of rows) {
		if (!visible(b) || !axes.every(k => Number.isSafeInteger(b[k])) || !b.blockId) continue;
		const key = [b.x, b.y, b.z].join(',');
		if (cells.has(key)) continue;
		cells.set(key, { ...xyz(b), blockId: b.blockId, distance: distance(position, b),
			placeableFaces: BLOCK_FACES.filter(face => b.placeableFaces?.includes(face)) });
	}
	return [...cells.values()].sort((a, b) => a.distance - b.distance);
}

/** The worker freezes this detached JSON view. Keep space in the pipe for a simultaneous receipt. */
export function javascriptFacts(observation) {
	const o = visibleObservation(observation ?? {});
	const live = o.ready !== false && o.player?.dead !== true && current(o, 'player');
	const survey = live && current(o, 'sighted') ? Object.fromEntries(Object.entries(o.sighted ?? {})
		.filter(([, rows]) => Array.isArray(rows)).map(([key, rows]) => [key, rows.filter(visible)])) : {};
	const position = live && current(o, 'position') ? o.position : undefined;
	const facts = {
		position, player: live ? { ...o.player, ...o.view, position } : { dead: true },
		inventory: live ? items(o) : [],
		blocks: finite(position) ? blocksAt(position, [...localBlocks(o), ...(survey.blocks ?? []), ...(survey.poi ?? [])]) : [],
		entities: live ? entities(o).map(visibleEntity) : [],
		sounds: live && current(o, 'heard') ? o.heard ?? [] : [], survey,
		currentAction: { active: o.currentAction?.active === true, actionType: o.currentAction?.actionType },
	};
	const encoded = JSON.stringify(facts);
	check(Buffer.byteLength(encoded) <= 768 * 1024, 'RESULT_LIMIT', 'Observation exceeds the JavaScript fact limit');
	return JSON.parse(encoded);
}

async function reachable(host, value) {
	const p = point(value);
	check(axes.every(k => Number.isInteger(p[k])), 'INVALID_FIELD', 'Block coordinates must be integers');
	let o = observe(host);
	let block = localBlocks(o).find(b => same(p, b));
	// The passive list has a per-type cap. A focused read still requires
	// line of sight and interaction range on the server.
	if (!block && current(o, 'blocks')) {
		const page = await inspect(host, { section: 'block', ...p });
		o = observe(host);
		block = localBlocks(o).find(b => same(p, b)) ?? (visible(page.block) && same(p, page.block) ? page.block : null);
	}
	check(block, 'TARGET_NOT_VISIBLE', 'Block is not in the current local view');
	const expected = value.blockId ?? value.position?.blockId;
	check(expected === undefined || id(expected) === block.blockId, 'TARGET_CHANGED', 'A different block now occupies that cell');
	const from = eye(o);
	const gap = axes.map(k => Math.max(0, block[k] - from[k], from[k] - block[k] - 1));
	check(Math.hypot(...gap) <= 4.5, 'TARGET_OUT_OF_RANGE', 'Block is out of reach');
	return block;
}

// The collector emits the selected hotbar stack once as "mainhand", without its numeric slot.
function carried(o, key) {
	const slot = Number.isInteger(key) ? key : key?.slot;
	const expected = Number.isInteger(key) ? null : id(key?.itemId ?? key);
	for (const item of items(o)) {
		const source = item.slot === 'mainhand' ? o.inventory.selectedSlot : item.slot;
		if (!Number.isInteger(source) || source < 0 || source > 35 || !(item.count > 0)) continue;
		if (expected !== null && item.itemId !== expected) continue;
		if (slot === undefined || slot === source || slot === item.slot) return { ...item, slot: source };
	}
	throw new InvalidCall('ITEM_NOT_FOUND', 'No matching stack in the requested inventory slot');
}

// Even in the hotbar use an explicit slot: select_item by id can select the wrong duplicate.
function selection(o, item) {
	return { type: 'select_tool', sourceSlot: item.slot, hotbarSlot: item.slot < 9 ? item.slot : o.inventory.selectedSlot,
		expectedItemId: item.itemId, minRemainingDurability: 0 };
}

function receipt(result) {
	const success = result?.state === 'SUCCEEDED';
	return {
		state: success ? 'SUCCEEDED' : 'FAILED',
		reasonCode: typeof result?.reasonCode === 'string' ? result.reasonCode.slice(0, 128) : success ? 'SUCCEEDED' : 'ACTION_FAILED',
		message: typeof result?.message === 'string' ? result.message.slice(0, 512) : success ? '' : 'No successful receipt',
	};
}

async function send(host, request) {
	let validated;
	try { validated = validateAction(request); }
	catch (error) {
		if (!(error instanceof ValidationError)) throw error;
		throw new InvalidCall(error.code, error.message);
	}
	const result = receipt(await host.action(validated));
	check(result.state === 'SUCCEEDED', result.reasonCode, result.message);
	return result;
}

function observe(host) {
	const o = host.observe();
	check(o?.ready !== false && o?.player && !o.player.dead && !(o.player.health <= 0) && finite(o.position)
		&& current(o, 'position') && current(o, 'player'), 'OBSERVATION_UNAVAILABLE', 'A live player observation is required');
	return o;
}

function food(o, item) {
	check(item.tags?.some(tag => /^#c:foods(?:\/|$)/.test(tag)), 'INVALID_FIELD', 'That stack is not observed food');
	check(Number.isFinite(o.player.foodLevel) && o.player.foodLevel < 20, 'INVALID_FIELD', 'Need observed hunger to eat');
}

function count(o, itemId) {
	return items(o).reduce((n, item) => item.itemId === itemId ? n + item.count : n, 0);
}

async function eat(host, o, key) {
	const item = carried(o, key);
	food(o, item);
	const choose = selection(o, item);
	if (item.slot !== o.inventory.selectedSlot) {
		await send(host, choose);
		o = observe(host);
	}
	check(o.inventory?.selectedSlot === choose.hotbarSlot && o.inventory.selectedItem === item.itemId,
		'SELECTION_NOT_CONFIRMED', 'The selected hand no longer holds the expected food');
	food(o, carried(o, { slot: choose.hotbarSlot, itemId: item.itemId }));
	const before = count(o, item.itemId), hunger = o.player.foodLevel;
	// Allow time to start using the item, without holding long enough to eat a second dried kelp.
	const durationMs = item.itemId === 'minecraft:dried_kelp' ? 1_000 : item.itemId === 'minecraft:honey_bottle' ? 2_400 : 2_000;
	const result = await send(host, { type: 'use_item', durationMs, hand: 'main', expectedItemId: item.itemId });
	const after = observe(host);
	check(after.player.foodLevel > hunger || (current(after, 'inventory') && Array.isArray(after.inventory?.items) && count(after, item.itemId) < before),
		'CONSUMPTION_NOT_CONFIRMED', 'Neither hunger nor the carried food count confirmed eating');
	return result;
}

async function inspect(host, query) {
	const page = await host.inspect(query);
	if (page?.state !== undefined && page.state !== 'SUCCEEDED') {
		const failure = receipt(page);
		throw new InvalidCall(failure.reasonCode, failure.message);
	}
	check(page, 'INSPECTION_FAILED', 'No inspection result');
	return page;
}

async function findBlocks(host, start, [key, range = 24, limit = 64]) {
	const blockId = id(key);
	check(Number.isFinite(range) && range > 0 && range <= 24 && Number.isInteger(limit) && limit >= 1 && limit <= 64,
		'INVALID_FIELD', 'Expected range above 0 through 24 and limit from 1 through 64');
	const local = [];
	let offset = 0, more = false, omitted = false;
	// Byte-limited pages can contain fewer than 32 entries, including a single omitted row.
	for (let i = 0; i < 5; i++) {
		const page = await inspect(host, { section: 'blocks', offset, limit: 32 });
		const packed = page.entries?.$rows;
		const rows = packed ? packed.rows.map(row => ({ ...packed.defaults, ...Object.fromEntries(packed.columns.map((k, j) => [k, row[j]])) })) : page.entries;
		check(Array.isArray(rows), 'INSPECTION_FAILED', 'Missing visible block entries');
		local.push(...rows);
		more = page.coverage?.hasMore === true;
		omitted ||= !!page.coverage?.omittedEntry || page.coverage?.hasMore === undefined;
		if (!more) break;
		const next = page.coverage.nextOffset;
		if (!Number.isSafeInteger(next) || next <= offset) break;
		offset = next;
	}
	const surveyed = !UNSEARCHABLE_BLOCKS.has(blockId);
	const survey = surveyed ? await inspect(host, { section: 'survey', include: ['blocks:' + blockId], limit: 8 }) : null;
	const far = survey?.survey?.blocks ?? [];
	check(!surveyed || (survey.survey && Array.isArray(far)), 'INSPECTION_FAILED', 'Missing block survey');
	const o = observe(host);
	check(o.world?.dimension === start.world?.dimension && same(o.position, start.position), 'TARGET_CHANGED', 'Player moved during the block search');
	const hits = blocksAt(o.position, [...localBlocks(o), ...local, ...far]).filter(b => b.blockId === blockId && b.distance <= range);
	host.coverage?.({ blockId, range, limit, localRows: local.length, localHasMore: more, surveyRows: far.length,
		surveyed, visibleOnly: true, limited: more || omitted || survey?.coverage?.complete !== true || far.some(b => b.count > 1) || hits.length > limit });
	return hits.slice(0, limit);
}

async function execute({ name, args } = {}, host) {
	const arity = { walkTo: [1, 2], lookAt: [1], dig: [1], place: [3], attack: [1], equip: [2], eat: [1], findBlocks: [1, 2, 3] };
	check(typeof name === 'string' && Object.hasOwn(arity, name) && Array.isArray(args) && arity[name].includes(args.length),
		'INVALID_FIELD', 'Unknown call or wrong number of arguments');
	const [a, b, c] = args;
	const o = observe(host);
	switch (name) {
		case 'walkTo': {
			const p = point(a);
			check(args.length === 1 || b && typeof b === 'object' && !Array.isArray(b) && Object.keys(b).every(k => k === 'sprint' || k === 'tolerance'),
				'INVALID_FIELD', 'Walking options are sprint and tolerance');
			check(!localBlocks(o).some(q => q.blockId === 'minecraft:lava' && axes.every(k => q[k] === Math.floor(p[k]))),
				'INVALID_FIELD', 'Walk target is in observed lava');
			return send(host, { type: 'navigate_to', ...p, sprint: true, tolerance: 1, timeoutMs: 30_000, ...b });
		}
		case 'lookAt': {
			const p = point(a);
			check(distance(p, eye(o)) > 0, 'INVALID_FIELD', 'Cannot look at the eye position');
			return send(host, { type: 'look_at', ...p });
		}
		case 'dig': {
			const block = await reachable(host, a);
			const expectedBlockId = block.blockId;
			check(!/:(lava|water|bedrock|nether_portal|air|cave_air|void_air)$/.test(expectedBlockId), 'INVALID_FIELD', 'Block cannot be dug');
			const p = xyz(block);
			await send(host, { type: 'look_at', x: p.x + 0.5, y: p.y + 0.5, z: p.z + 0.5 });
			await reachable(host, { ...p, blockId: expectedBlockId });
			return send(host, { type: 'break_block', ...p, expectedBlockId, timeoutMs: 15_000 });
		}
		case 'place': {
			const support = await reachable(host, a);
			const latest = observe(host);
			check(typeof b === 'string' && Object.hasOwn(offsets, b) && support.placeableFaces?.includes(b),
				'INVALID_FIELD', 'Support face is not currently placeable');
			const { itemId } = carried(latest, c);
			check(placeable.test(itemId) || latest.coverage?.sections?.blocks?.placeableFacesFor === itemId,
				'INVALID_FIELD', 'Unconfirmed block item');
			const [dx, dy, dz] = offsets[b];
			const dest = { x: support.x + dx, y: support.y + dy, z: support.z + dz };
			check(!localBlocks(latest).some(row => same(row, dest) && row.replaceable !== true), 'INVALID_FIELD', 'Destination is occupied');
			return send(host, { type: 'place_block', ...dest, face: b, itemId, faceMode: 'strict' });
		}
		case 'attack': {
			const target = entities(o).find(e => e.uuid === (a?.uuid ?? a));
			const nonliving = target?.type === 'minecraft:end_crystal' || target?.parentId != null;
			check(target && target.pickable !== false && (target.alive === true || (nonliving && target.pickable && target.alive === undefined)), 'TARGET_NOT_VISIBLE', 'No live target in sight');
			check(meleeReach(o, target), 'TARGET_TOO_FAR', 'Target is out of reach');
			return send(host, { type: 'attack', targetId: target.uuid, timeoutMs: 3_000 });
		}
		case 'equip': {
			const item = carried(o, a);
			if (b === 'mainhand') return send(host, selection(o, item));
			check(b === 'offhand' || (typeof b === 'string' && Object.hasOwn(armour, b) && item.itemId.endsWith(armour[b])),
				'INVALID_SLOT', 'Item does not fit that equipment slot');
			return send(host, { type: 'equip_item', sourceSlot: item.slot, targetSlot: b, expectedItemId: item.itemId });
		}
		case 'eat': return eat(host, o, a);
		case 'findBlocks': return findBlocks(host, o, args);
	}
}

export async function executeJavascriptCall(call, host) {
	try { return await execute(call ?? {}, host); }
	catch (error) {
		if (!(error instanceof InvalidCall)) throw error;
		return { state: 'FAILED', reasonCode: error.code, message: error.message.slice(0, 512) };
	}
}
