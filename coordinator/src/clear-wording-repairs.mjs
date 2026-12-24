import { getSwitch } from './switches.mjs';

const on = () => getSwitch('orders.clearWording').value;
const isPlainObject = (value) => value !== null && typeof value === 'object' && !Array.isArray(value);
const rename = (target, from, to) => { target[to] = target[from]; delete target[from]; };

/**
 * Slips in one dig whose meaning is clear from the order itself. asked is the dig as the AI wrote it, before other
 * repairs; the caller shows the notes. Not here on purpose: a walk to closer than 1 block and a retrace with
 * fightThrough. Two readers found the order the bot can run does less than the AI asked for in those.
 */
export function repairClearAction(type, input, asked = input) {
	if (type !== 'dig_to' || !isPlainObject(input) || !on()) return { arguments: input };
	const args = { ...input }, adjusted = {};
	for (const key of ['x', 'z']) if (Number.isFinite(args[key]) && !Number.isInteger(args[key])) {
		adjusted[key] = `${Math.floor(args[key])} (the block holding ${args[key]})`;
		args[key] = Math.floor(args[key]);
	}
	// Without y only a tunnel can run. A named pattern, stairs included, or a shaft limit asks for another dig.
	if (asked?.pattern === undefined && args.pattern === undefined && args.y === undefined && args.maxShaftY === undefined && (args.x !== undefined || args.z !== undefined)) {
		args.pattern = 'tunnel';
		adjusted.pattern = 'tunnel (no y given)';
	}
	return Object.keys(adjusted).length === 0 ? { arguments: input } : { arguments: args, adjusted };
}

/** The same for a do_step's own fields. Changes the caller's copy of the call and adds its notes. */
export function repairClearStep(args, adjusted) {
	if (!isPlainObject(args.target) || !on()) return;
	const target = { ...args.target }, has = key => target[key] !== undefined;
	const note = (key, text) => { adjusted[`target.${key}`] = text; };
	// Moved also beside a field it cannot go with: the step's own check then says so.
	if (args.verb === 'travel_to' && typeof target.mineOnArrival === 'boolean' && args.mineOnArrival === undefined) {
		if (target.mineOnArrival) args.mineOnArrival = true;
		note('mineOnArrival', 'read as mineOnArrival beside target');
		delete target.mineOnArrival;
	} else if (args.verb === 'build' && typeof target.itemId === 'string' && !has('materials')) {
		rename(target, 'itemId', 'materials');
		note('itemId', 'read as materials');
	} else if (args.verb === 'find') {
		// A search with no distance or time runs up to nine minutes, so a blockId alone is still refused.
		const bounded = ['within', 'radius', 'timeoutMs'].some(has);
		if (typeof target.radius === 'number' && !has('within')) { rename(target, 'radius', 'within'); note('radius', 'read as within'); }
		if (bounded && typeof target.blockId === 'string' && !has('block')) { rename(target, 'blockId', 'block'); note('blockId', 'read as block'); }
	} else return;
	args.target = target;
}
