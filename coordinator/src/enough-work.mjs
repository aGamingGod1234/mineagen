/**
 * orders.enoughForTheWork: the block and time limits our own item orders write follow the work still to do. They were fixed
 * numbers: 32 blocks for a tunnel to an ore at any distance, though a tunnel cuts 2 blocks a step and so ends 16 steps on.
 * Only raised, never lowered; only for an order that names where it ends. A search leg by heading keeps its length.
 */
// Cells one step or level cuts, by pattern (find-search.mjs STEP_CELLS). No shaft: item orders dig one only down to water or
// lava, and its few blocks are the brake that keeps it from going deep toward a source.
const STEP_CELLS = Object.freeze({ tunnel: 2, stairs_down: 3, stairs_up: 3, steep_down: 4 });
// Over 446 finished digs (24 Dec) nine in ten took at most 1.13 times those cells; falling gravel and a turn take the rest.
const SPARE = 1.25, SPARE_BLOCKS = 8;
// A tunnel longer than this to one block is no longer the way to it: it keeps the limit it was given.
const FARTHEST_TUNNEL = 40;
// Nine in ten digs took at most 1.8 s a mined block, eight in ten flat walks 1 s a block of way.
const START_MS = 20_000, MS_A_BLOCK = 2_000, MS_A_STEP = 1_000, MS_A_LEVEL = 4_000;
const LONGEST_MS = 300_000;
// A walk given less is one step of a longer walk of ours (obtain-runner.mjs FILL_LEG_MS), looked at again after it.
const SHORTEST_WALK_MS = 30_000;

const raised = (args, key, wanted) => (Number.isFinite(args[key]) && args[key] < wanted ? { ...args, [key]: wanted } : args);

/** {@code args} of a dig_to or travel_to, with limits that reach its named end from {@code at} (the body's feet); unchanged when they do already. */
export function enoughForTheWork(type, args, at) {
	if (!args || !at || ![at.x, at.y, at.z].every(Number.isFinite)) return args;
	const levels = Number.isFinite(args.y) ? Math.abs(Math.floor(args.y) - Math.floor(at.y + 0.01)) : 0;
	const named = Number.isFinite(args.x) && Number.isFinite(args.z);
	if (type === 'dig_to') {
		const cells = STEP_CELLS[args.pattern];
		if (cells === undefined || !(args.pattern === 'tunnel' ? named : Number.isFinite(args.y))) return args;
		// A tunnel runs along the axes, one after the other.
		const steps = args.pattern === 'tunnel' ? Math.abs(Math.floor(args.x) - Math.floor(at.x)) + Math.abs(Math.floor(args.z) - Math.floor(at.z)) : levels;
		if (args.pattern === 'tunnel' && steps > FARTHEST_TUNNEL) return args;
		const blocks = Math.ceil(SPARE * cells * steps) + SPARE_BLOCKS;
		return raised(raised(args, 'maxBlocks', blocks), 'timeoutMs', Math.min(LONGEST_MS, START_MS + blocks * MS_A_BLOCK));
	}
	if (type === 'travel_to' && named && args.timeoutMs >= SHORTEST_WALK_MS)
		return raised(args, 'timeoutMs', Math.min(LONGEST_MS, Math.ceil(START_MS + Math.hypot(args.x - at.x, args.z - at.z) * MS_A_STEP + levels * MS_A_LEVEL)));
	return args;
}
