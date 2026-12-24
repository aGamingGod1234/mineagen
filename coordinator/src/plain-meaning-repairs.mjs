import { heldCounts, keepPickaxeMakings, planObtain, resolveObtainItem, OBTAIN_STATIONS } from './obtain-plan.mjs';
import { nearStation } from './obtain-runner.mjs';
import { howtoIndex } from './howto.mjs';
import { adjustedTool, normalizeMinecraftToolCall } from './native-minecraft-tools.mjs';
import { getSwitch } from './switches.mjs';

/**
 * Orders refused for their form, run as they were meant (switch orders.plainMeaning). Only a refused order is ever read
 * again, so no order that runs today can change. The refusal itself says what is wrong; each rule below answers one kind
 * of refusal the way the AI itself answered it in the recorded games, and the reading is told in the order's result.
 * What names a place, a slot, a mob or a menu is never guessed: those orders stay refused.
 */
const isPlainObject = (value) => value !== null && typeof value === 'object' && !Array.isArray(value);
/** How much, how far, how long: past its limit such a number means the limit. A coordinate or a slot does not. */
const MEASURES = new Set(['tolerance', 'radius', 'within', 'distance', 'timeoutMs', 'durationMs', 'maxBlocks', 'maxTicks', 'size', 'limit', 'minHealth']);
/** Verbs that look for themselves before each move, so they can wait for the running step like any other. */
const WAITING_VERBS = new Set(['obtain', 'gather', 'find', 'craft', 'smelt']);
/** Used with one press: how long the button is held changes nothing. Food and bows are not here. */
const ONE_PRESS = /(?:^|:)(?:(?:[a-z_]+_)?bucket|flint_and_steel|fire_charge|ender_pearl|ender_eye|[a-z_]*boat|[a-z_]*raft)$/;
/** Minecraft's own numbers for what is worn and held in the other hand. */
const WORN_SLOTS = { 36: 'feet', 37: 'legs', 38: 'chest', 39: 'head', 40: 'offhand' };
const MAX_BLOCK_SEARCHES = 4;
const NEUTRAL_CONTROL = { forward: 0, strafe: 0, jump: false, sneak: false, sprint: false, attack: false, use: false, hand: 'main' };
/** An unlimited search runs up to nine minutes; the AI, refused, set 25 to 120 seconds. */
const FIND_TIMEOUT_MS = 90_000;
const MAX_READINGS = 6;
export const IN_HAND_NOW = 'minecraft:in_hand_now';

/** The object the order's own fields live in, and a copy of the call with that object replaced. */
function fieldsOf(name, args) {
	const key = name === 'do_step' ? 'target' : ['act', 'startAction', 'replaceAction'].includes(name) ? 'arguments' : null;
	if (key === null) return { type: name, fields: args, put: (fields) => fields };
	return { type: name === 'do_step' ? args.verb : args.actionType, fields: isPlainObject(args[key]) ? args[key] : {}, put: (fields) => ({ ...args, [key]: fields }) };
}

/** A survey's include list with block ids written as it takes them and no more searches than it runs, or null when that is not what is wrong. */
function readInclude(include) {
	if (!Array.isArray(include)) return null;
	const written = include.map(entry => (/^minecraft:\w+$/.test(entry) ? `blocks:${entry}` : entry));
	let searches = 0;
	const kept = written.filter(entry => !String(entry).startsWith('blocks:') || ++searches <= MAX_BLOCK_SEARCHES), left = written.filter(entry => !kept.includes(entry));
	if (left.length === 0 && written.every((entry, index) => entry === include[index])) return null;
	return { include: kept, note: left.length === 0 ? `read as ${kept.join(', ')}` : `one look searches ${MAX_BLOCK_SEARCHES} blocks; not searched: ${left.join(', ')}` };
}

/** One rule's answer to one refusal: the call written again with { field: what was read }, or null when the meaning is not clear. */
function readAgain(name, args, message) {
	const { type, fields, put } = fieldsOf(name, args);
	const set = (changes, notes) => {
		const next = { ...fields, ...changes };
		for (const key of Object.keys(next)) if (next[key] === undefined) delete next[key];
		return { args: put(next), notes };
	};
	const drop = (key, why) => set({ [key]: undefined }, { [key]: `left out: ${why}` });
	if (/^(?:at most \d+ blocks:|include entries are )/.test(message)) {
		const inside = isPlainObject(args.survey), read = readInclude(inside ? args.survey.include : args.include);
		return read === null ? null : { args: inside ? { ...args, survey: { ...args.survey, include: read.include } } : { ...args, include: read.include }, notes: { include: read.note } };
	}
	if (/^include and exclude are only valid for survey$/.test(message) && isPlainObject(args.inspectAfter)) {
		const { include: _include, exclude: _exclude, ...look } = args.inspectAfter;
		return { args: { ...args, inspectAfter: look }, notes: { include: `left out: only the survey section takes it` } };
	}
	let match = message.match(/^(?:action\.)?(\w+) must be (?:an integer )?between (-?[\d.]+) and (-?[\d.]+)$/);
	if (match !== null) {
		const [, key, low, high] = match, value = fields[key];
		const measured = MEASURES.has(key) || (key === 'count' && ['obtain', 'gather'].includes(type));
		if (!measured || !Number.isFinite(value) || value < 0 || (value === 0 && key !== 'tolerance')) return null;
		const limit = Math.min(Number(high), Math.max(Number(low), /integer/.test(message) ? Math.round(value) : value));
		return limit === value ? null : set({ [key]: limit }, { [key]: `${limit} (nearest to ${value} it can do)` });
	}
	match = message.match(/^(?:action\.)?(\w+) must be one of ([\w, ]+)$/);
	if (match !== null && typeof fields[match[1]] === 'string' && fields[match[1]].length >= 4) {
		// northeast begins with north, prefer begins preferred: one choice fits, or none is taken.
		const [, key, choices] = match, value = fields[key].toLowerCase(), all = choices.split(', ');
		const same = all.filter(choice => choice.toLowerCase() === value), fits = same.length === 1 ? same : all.filter(choice => value.startsWith(choice.toLowerCase()) || choice.toLowerCase().startsWith(value));
		return fits.length === 1 ? set({ [key]: fits[0] }, { [key]: `${fits[0]} (for ${fields[key]})` }) : null;
	}
	if (/^(?:action\.)?desiredState must be a string$/.test(message) && isPlainObject(fields.desiredState) && typeof fields.itemId === 'string') {
		// The body wants the block's name first: minecraft:white_bed[facing=west].
		const text = `${fields.itemId}[${Object.entries(fields.desiredState).map(([key, value]) => `${key}=${value}`).join(',')}]`;
		return set({ desiredState: text }, { desiredState: `read as ${text}` });
	}
	if (/^materials must be /.test(message) && Array.isArray(fields.materials) && fields.materials.length === 1) return set({ materials: fields.materials[0] }, { materials: 'the one block named' });
	switch (type) {
		case 'travel_to':
			if (/^fightThrough does not apply to retrace/.test(message)) return drop('fightThrough', 'the walk back along the known way does not fight; a mob in the way can stop it');
			// Portal steps name the dimension they lead to; the place itself is here.
			if (/^dimension requires retrace:true$/.test(message) && fields.tolerance <= 1) return drop('dimension', 'x,y,z are read in the dimension you are in now; a lit portal there takes you across');
			if (/^Unknown field 'mineOnArrival'$/.test(message)) return drop('mineOnArrival', 'only do_step travel_to takes it. Mine it when you are there');
			if (/^Unknown field 'sprint'$/.test(message)) return drop('sprint', 'the walk sets its own pace');
			if (/^mineOnArrival needs a plain travel_to/.test(message) && name === 'do_step') {
				const { mineOnArrival: _step, ...rest } = args, { mineOnArrival: _target, ...target } = fields;
				return { args: { ...rest, target }, notes: { mineOnArrival: 'left out: it goes only with a walk that has no after, until, keepGoing or stopWhenSeen. Mine it when you are there' } };
			}
			break;
		case 'mine': case 'mine_vein':
			// A vein mine starts at x, y, z and aims itself; naming the ore or log there asks for the same.
			if (/^Unknown field 'autoAim'$/.test(message)) return drop('autoAim', 'a vein mine aims itself');
			if (/^Unknown field 'expectedBlockId'$/.test(message) && /_(?:ore|log|stem)$|ancient_debris$/.test(fields.expectedBlockId)) return drop('expectedBlockId', 'a vein mine takes the log or ore at x,y,z');
			break;
		case 'build_shelter':
			if (/^Required field 'action\.[xyz]' is missing$/.test(message) && name === 'do_step' && !['x', 'y', 'z'].some(key => fields[key] !== undefined))
				return { args: { ...args, verb: 'build', target: { structure: 'shelter', ...(fields.itemId === undefined ? {} : { materials: fields.itemId }),
					...(fields.timeoutMs === undefined ? {} : { timeoutMs: fields.timeoutMs }) } }, notes: { verb: 'read as build structure shelter: here, its opening on the side you face' } };
			break;
		case 'use_item':
			if (/^Required field 'action\.durationMs' is missing$/.test(message) && ONE_PRESS.test(fields.expectedItemId ?? '')) return set({ durationMs: 100 }, { durationMs: '100 (one press)' });
			break;
		case 'interact_block':
		case 'interact_entity':
			if (/^Required field 'action\.expectedItemId' is missing$/.test(message)) return set({ expectedItemId: IN_HAND_NOW }, { expectedItemId: 'whatever is in the hand then' });
			break;
		case 'equip_item':
			if (/^(?:action\.)?targetSlot must be /.test(message) && WORN_SLOTS[fields.targetSlot] !== undefined) return set({ targetSlot: WORN_SLOTS[fields.targetSlot] }, { targetSlot: `${WORN_SLOTS[fields.targetSlot]} (slot ${fields.targetSlot})` });
			break;
		case 'control': {
			const missing = Object.keys(NEUTRAL_CONTROL).filter(key => fields[key] === undefined);
			if (/^Required field 'action\.\w+' is missing$/.test(message) && missing.length > 0) return set(Object.fromEntries(missing.map(key => [key, NEUTRAL_CONTROL[key]])), { control: `${missing.join(', ')}: not pressed` });
			break;
		}
		case 'control_sequence':
			if (/^Required field 'action\.maxTicks' is missing$/.test(message) && Array.isArray(fields.frames) && fields.frames.every(frame => frame?.ticks > 0)) {
				const ticks = fields.frames.reduce((sum, frame) => sum + frame.ticks, 0);
				return set({ maxTicks: ticks }, { maxTicks: `${ticks}, the length of its frames` });
			}
			if (/ is missing$|^frames?\b/.test(message) && Array.isArray(fields.frames) && fields.frames.every(isPlainObject)) {
				const missing = Object.keys(NEUTRAL_CONTROL).filter(key => fields.frames.some(frame => frame[key] === undefined));
				if (missing.length > 0) return set({ frames: fields.frames.map(frame => ({ ...NEUTRAL_CONTROL, ...frame })) }, { frames: `${missing.join(', ')}: not pressed where a frame does not say` });
			}
			break;
		case 'furnace_transaction': case 'smelt':
			if (/^take_output needs either no stack fields/.test(message) && fields.inventorySlot === undefined) return set({ expectedItemId: undefined, count: undefined }, { take_output: 'takes all that is ready' });
			break;
		case 'inspect':
			if (/^include and exclude are only valid for survey$/.test(message)) return set({ include: undefined, exclude: undefined }, { include: `left out: only the survey section takes it` });
			break;
		case 'capabilities':
			if (/^topic and offset require the control reference section$/.test(message) && fields.section === undefined) return set({ section: 'control' }, { section: 'control, where the topics are' });
			break;
	}
	if (name === 'do_step' && /^Unknown field 'background'$/.test(message)) return drop('background', 'the verb decides whether a step runs in the background');
	return null;
}

/** A search written with a walk's or gather's words. */
function readFind(args) {
	const { blockId, item, entityType, radius, within = radius, yaw, distance, timeoutMs, ...rest } = args.target;
	// The same thing named twice is one thing; two different ones are not read.
	const bare = (id) => String(id).replace(/^minecraft:/, ''), named = { block: rest.block ?? blockId ?? item, mob: rest.mob ?? entityType };
	if ([rest.block, blockId, item].some(id => id !== undefined && bare(id) !== bare(named.block)) || [rest.mob, entityType].some(id => id !== undefined && bare(id) !== bare(named.mob))) return null;
	const { block, mob } = named;
	delete rest.block; delete rest.mob;
	if (mob !== undefined) rest.mob = mob;
	if ((block === undefined && !['biome', 'mob', 'structure'].some(key => rest[key] !== undefined)) || Object.keys(rest).some(key => !['biome', 'mob', 'structure', 'throwCap', 'allowEyeReserveUse'].includes(key))) return null;
	const until = args.until === `seen:${block}` || args.until === `seen:minecraft:${bare(block)}`;
	if (distance !== undefined) {
		// A direction to look in is a walk that stops at the sight of it.
		if (yaw === undefined || typeof block !== 'string' || Object.keys(rest).length > 0 || radius !== undefined || args.target.within !== undefined) return null;
		return { args: { ...args, verb: 'travel_to', target: { yaw, distance, stopWhenSeen: block, ...(timeoutMs === undefined ? {} : { timeoutMs }) } }, notes: { verb: `read as travel_to that way until ${block} is seen` } };
	}
	if ([blockId, item, entityType, radius, yaw].every(value => value === undefined) && !until && timeoutMs !== undefined) return null;
	const { until: _until, ...order } = args;
	return { args: { ...(until ? order : args), target: { ...rest, ...(block === undefined ? {} : { block }), ...(within === undefined ? {} : { within }), timeoutMs: timeoutMs ?? FIND_TIMEOUT_MS } },
		notes: { ...(blockId === undefined ? {} : { 'target.blockId': 'read as block' }), ...(item === undefined ? {} : { 'target.item': 'read as block' }), ...(entityType === undefined ? {} : { 'target.entityType': 'read as mob' }),
			...(yaw === undefined ? {} : { 'target.yaw': 'left out: without a distance the search looks all round' }), ...(until ? { until: 'left out: a find ends at the sight of it' } : {}), ...(radius === undefined ? {} : { 'target.radius': 'read as within' }), ...(timeoutMs === undefined ? { 'target.timeoutMs': `${FIND_TIMEOUT_MS / 1000} s, none was given` } : {}) } };
}

/** "smelt 8 raw_iron" names what goes into the furnace: what comes out of it, or the name as it is (worn gear melted down to nuggets is not meant). */
function smeltedFrom(thing, index = howtoIndex()) {
	const { ids } = resolveObtainItem(thing, index), cooks = (id) => (index.recipes[id] ?? []).filter(([station]) => station === 'furnace');
	if (ids.length === 0 || ids.some(id => cooks(id).length > 0)) return thing;
	const takes = (input) => input.split('|').some(one => ids.includes(one) || index.tags[one]?.some(id => ids.includes(id)));
	const made = Object.keys(index.recipes).filter(id => !id.endsWith('_nugget') && cooks(id).some(([, , inputs]) => inputs.some(([input]) => takes(input))));
	return made.length === 1 ? made[0] : thing;
}

/** craft or smelt that names the thing to end up with, as obtain does, instead of a recipe or a furnace. */
function readMake(args) {
	const { item, itemId, count = 1, timeoutMs, ...rest } = args.target;
	const named = item ?? itemId;
	if (typeof named !== 'string' || (item !== undefined && itemId !== undefined) || Object.keys(rest).some(key => key !== 'fuel')) return null;
	const thing = args.verb === 'smelt' ? smeltedFrom(named) : named;
	return { args: { ...args, verb: 'obtain', target: { item: thing, count, ...(timeoutMs === undefined ? {} : { timeoutMs }) } }, more: args.verb, fuel: rest.fuel,
		notes: { verb: `read as: ${args.verb} ${count} more ${thing} from what is held; nothing is fetched`, ...(rest.fuel === undefined ? {} : { fuel: 'any fuel held may be used, this one too' }) } };
}

/** A sequence is refused for one of its steps; each step is read by itself. */
function readSequence(args) {
	if (!Array.isArray(args.actions)) return null;
	const notes = {};
	let hand;
	const actions = args.actions.map((action, index) => {
		if (!isPlainObject(action)) return action;
		let step = action;
		try { normalizeMinecraftToolCall('act', action); }
		catch (error) {
			const read = readOrder('act', action, error);
			if (read !== null) {
				step = read.args;
				for (const [key, note] of Object.entries(read.notes)) notes[`actions[${index}].${key}`] = note;
			}
		}
		if (step.actionType === 'select_item') hand = step.arguments?.itemId;
		else if (step.actionType === 'select_tool') hand = step.arguments?.expectedItemId;
		if (hand !== undefined && step.arguments?.expectedItemId === IN_HAND_NOW && step.arguments.hand !== 'off') step = { ...step, arguments: { ...step.arguments, expectedItemId: hand } };
		return step;
	});
	return Object.keys(notes).length === 0 ? null : { args: { ...args, actions }, notes };
}

/** Reads one refused call again until it is accepted: { args, tool, notes }, or null when its meaning stays unclear. */
function readOrder(name, original, refusal) {
	let args = original, error = refusal, notes = {}, extra = {};
	for (let round = 0; round < MAX_READINGS; round += 1) {
		if (error?.code !== 'INVALID_MINECRAFT_TOOL_ARGUMENTS' || !isPlainObject(args)) return null;
		let read = null;
		if (name === 'sequence') read = readSequence(args);
		else if (name === 'do_step' && WAITING_VERBS.has(args.verb) && typeof args.after === 'string' && args.keepGoing === undefined && /^after and keepGoing apply/.test(error.message)) {
			const { after, ...rest } = args;
			extra = { ...extra, after };
			read = { args: rest, notes: { after: 'starts when that step has ended well' } };
		} else if (name === 'do_step' && isPlainObject(args.target) && args.verb === 'find') read = readFind(args);
		else if (name === 'do_step' && isPlainObject(args.target) && ['craft', 'smelt'].includes(args.verb) && /^Unknown field 'item(?:Id)?'$/.test(error.message)) read = readMake(args);
		read ??= readAgain(name, args, String(error.message ?? ''));
		if (read === null) return null;
		args = read.args;
		notes = { ...notes, ...read.notes };
		if (read.more !== undefined) extra = { ...extra, more: read.more, fuel: read.fuel };
		try {
			const tool = normalizeMinecraftToolCall(name, args);
			const { more, fuel, after } = extra;
			return { args, notes, tool: adjustedTool({ ...tool, ...(after === undefined ? {} : { after }), ...(more === undefined ? {} : { arguments: { ...tool.arguments, more, ...(fuel === undefined ? {} : { fuel }) } }) }, tool, notes) };
		} catch (next) { error = next; }
	}
	return null;
}

/** The AI's call as the coordinator runs it. A refused one is read as it was meant when that is clear; onRead hears of it. */
export function readToolCall(name, args, onRead = () => {}) {
	try { return normalizeMinecraftToolCall(name, args); }
	catch (error) {
		if (!getSwitch('orders.plainMeaning').value) throw error;
		const read = readOrder(name, args, error);
		if (read === null) throw error;
		onRead({ toolName: name, refusal: String(error.message).slice(0, 200), read: read.notes });
		return read.tool;
	}
}

/** "Use whatever is in the hand", resolved when the step goes out. An unknown hand counts as empty: Minecraft then says what it holds. */
export function withItemInHand(tool, observation) {
	if (tool.arguments?.expectedItemId !== IN_HAND_NOW) return tool;
	const { items = [], selectedSlot } = observation?.inventory ?? {};
	const slots = tool.arguments.hand === 'off' ? ['offhand'] : ['mainhand', selectedSlot];
	const row = items.find(item => item?.count > 0 && slots.includes(item.slot));
	return { ...tool, arguments: { ...tool.arguments, expectedItemId: row?.itemId ?? 'minecraft:air' } };
}

/**
 * "Craft 2" and "smelt 8" ask for that many more, out of the bag; obtain counts what is held in the end and would go
 * out to look. So: what is held plus as many as the bag makes with the table and furnace at hand or in it, run with
 * bagOnly (obtain-runner.mjs), which fetches nothing. A smelt that names no fuel leaves the wood kept for the next pickaxe out of the fire.
 * { tool, note? }, or { refused } when the bag makes none.
 */
export function makeFromBag(tool, observation, index = howtoIndex()) {
	const { more, fuel, ...asked } = tool.arguments, bagOnly = more === 'smelt' && fuel === undefined ? 'spare' : 'all', counts = heldCounts(observation), target = resolveObtainItem(asked.item, index);
	const held = bagOnly === 'spare' ? keepPickaxeMakings(counts, target.ids, index) : counts, have = target.ids.reduce((sum, id) => sum + (counts.get(id) ?? 0), 0);
	const stations = Object.fromEntries(OBTAIN_STATIONS.map(kind => [kind, observation ? nearStation(observation, kind, []) !== null : false]));
	const plan = (count) => planObtain({ ids: target.ids, count: have + count }, { held, stations, index, dimension: observation?.world?.dimension });
	const possible = (count) => { const { needs, unreachable, ops } = plan(count); return needs.length === 0 && unreachable.length === 0 && ops.length > 0; };
	let count = target.ids.length === 0 ? 0 : asked.count;
	while (count > 0 && !possible(count)) count -= 1;
	if (count === 0) {
		const needs = target.ids.length === 0 ? [] : plan(1).needs, itself = have > 0 && needs.some(need => need.accept.some(id => target.ids.includes(id)));
		const lacks = needs.map(need => `${need.count} ${need.accept.length > 3 ? need.accept[0].replace(/^[a-z]+_/, 'any ') : need.accept[0]}`);
		return { refused: { state: 'NOT_STARTED', reasonCode: 'MATERIALS_NOT_HELD', message: `The bag does not hold what it takes to ${more} ${asked.item}`
			+ (itself ? `: it holds ${have} already, and nothing in it makes more.` : `${lacks.length === 0 ? '' : ` (missing ${lacks.join(', ')})`}. obtain goes and gets it${more === 'smelt' ? '; what is already in a furnace comes out with smelt operation take_output' : ''}.`) } };
	}
	return { tool: { ...tool, arguments: { ...asked, count: have + count, bagOnly } }, ...(count < asked.count ? { note: `the bag is enough for ${count} of the ${asked.count}` } : {}) };
}
