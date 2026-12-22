/**
 * When the AI gives a new order while an older one runs, and it already knew the older one was running, the new order
 * is its decision and takes over (switch orders.newerTakesOver). This file holds the rule; native-tool-runtime.mjs
 * stops the old order and starts the new one.
 */

// An order the AI wrote this long after it was told the last one still runs was written knowing that.
// Calls written together, or by one script, follow each other within milliseconds.
const NEWER_ORDER_MS = 1_000;
// Longest that danger waits for the first step of an order that is taking over.
const FIRST_STEP_MS = 1_500;
// These go with a running order instead of ending it: the hands, the eyes, and waiting for it.
const BESIDE_ORDERS = new Set(['chat', 'wait', 'look_at', 'select_tool', 'select_item', 'equip_item', 'drop_item', 'menu_click', 'menu_close', 'respawn']);
// Not get, gather or find: those first look at the bag and the view, and often need no movement at all.
const NEWER_ORDER_KINDS = new Set(['action', 'start_action', 'sequence']);

// An order as the AI wrote it, whatever the order of its fields. A new time limit alone is the same order.
function orderText({ actionType, arguments: args, actions }) {
	if (actions !== undefined) return JSON.stringify(actions.map(orderText));
	const sorted = (entry) => Array.isArray(entry) ? entry.map(sorted) : entry === null || typeof entry !== 'object' ? entry
		: Object.fromEntries(Object.keys(entry).sort().map((key) => [key, sorted(entry[key])]));
	return JSON.stringify([actionType, sorted({ ...args, timeoutMs: undefined })]);
}

/**
 * An answer has just told the AI that this order still runs. asked: the order as the AI wrote it, when this call
 * started it. For a list of steps that is the whole list, and the step that runs now.
 */
export function noteTold(running, { started, tool, blocking, now }) {
	if (running === undefined) return;
	const step = tool.kind === 'sequence' ? tool.actions[running.inSequence - 1] : tool;
	if (started && step?.actionType === running.actionType) running.asked ??= [orderText(tool), orderText(step)];
	if (!blocking) running.toldAt ??= now;
}

/** Whether the AI's order takes over from the running one. */
export function takesOver(active, { tool, requestArrivedAt }, now) {
	if (active.toldAt === undefined) return false;
	// Measured from when the AI wrote the call: a slow read in the same message may have held it up.
	const heldUp = Number.isFinite(requestArrivedAt) ? Math.max(0, performance.now() - requestArrivedAt) : 0;
	if (now - heldUp - active.toldAt < NEWER_ORDER_MS) return false;
	if (active.cancelling || active.cancellationUncertain || active.dispatchUncertain || active.engineActionId !== undefined) return false;
	if (!NEWER_ORDER_KINDS.has(tool.kind) || BESIDE_ORDERS.has(tool.actionType)) return false;
	if (tool.kind === 'sequence' && tool.actions.every((step) => BESIDE_ORDERS.has(step.actionType))) return false;
	// The same order again is not a change of mind. The one sent may have gained details of ours.
	return !(active.asked ?? [orderText(active)]).includes(orderText(tool));
}

/** Danger that comes up while an order takes over waits for that order's first real step, then calls the AI back. */
export function firstStepWake(clock, run, interrupt) {
	let owed = null, timer = null;
	const give = () => {
		if (timer !== null) clock.clearTimeout(timer);
		if (owed === null || run.finished) return;
		const { mob } = owed;
		owed = null;
		run.firstStep = null;
		if (!(mob && run.ownStop !== undefined)) interrupt();
	};
	return {
		wake: (mob) => {
			owed = { mob: (owed?.mob ?? true) && mob };
			timer ??= clock.setTimeout(give, FIRST_STEP_MS);
		},
		sent: (actionType) => {
			if (actionType === 'control' || BESIDE_ORDERS.has(actionType)) return;
			run.firstStep = null;
			give();
		},
		stop: () => { if (timer !== null) clock.clearTimeout(timer); },
	};
}
