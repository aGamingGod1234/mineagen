import { bodyDanger } from './fork-rule.mjs';
import { searchDanger } from './search-danger.mjs';

const TABLE = 'minecraft:crafting_table';
const ROCK = 'minecraft:netherrack';

// Only a manual break, alone or before walking away. Obtain handles its own workstations.
// The receipt names the new drop even when the player no longer faces it.
export function manualTableDrop(tool, index, result) {
	if (result?.state !== 'SUCCEEDED' || result.reasonCode !== 'BLOCK_BROKEN') return null;
	if (tool.kind === 'sequence') {
		if (tool.finish || tool.actions[index]?.actionType !== 'break_block'
			|| tool.actions.slice(index + 1).some(step => step.actionType !== 'travel_to')) return null;
	} else if (tool.kind !== 'action' || tool.actionType !== 'break_block' || index !== null) return null;
	const message = result.message ?? '';
	if (!message.includes('no inventory room for crafting_table') || /lava/i.test(message)) return null;
	return /\bminecraft:crafting_table uuid=([0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12})\b/i.exec(message)?.[1] ?? null;
}

function safe(o) {
	return o?.world?.dimension === 'minecraft:the_nether' && o.player?.health >= 10
		&& !bodyDanger(o) && !searchDanger(o) && !o.continuity?.rememberedSections?.includes('inventory')
		&& Array.isArray(o.inventory?.items);
}

// Spend at most one backpack slot of loose Nether rock and leave at least a full stack for building.
export function spareStack(o) {
	if (!safe(o) || o.inventory.items.some(row => row.itemId === TABLE && row.count > 0)) return null;
	const slots = new Map();
	for (const row of o.inventory.items) {
		const slot = row.slot === 'mainhand' ? o.inventory.selectedSlot : row.slot;
		if (!Number.isInteger(slot) || slot < 0 || slot > 35) continue;
		if (slots.has(slot) || !Number.isInteger(row.count) || row.count < 1 || row.count > 64) return null;
		slots.set(slot, row);
	}
	if (slots.size !== 36) return null;
	let spare = null, total = 0;
	for (const [slot, row] of slots) {
		if (row.itemId !== ROCK) continue;
		total += row.count;
		if (slot >= 9 && (spare === null || row.count < spare.count)) spare = { slot, count: row.count };
	}
	return spare && total - spare.count >= 64 ? spare : null;
}

export async function recoverTable(uuid, { observe, act, stopped }) {
	if (stopped()) return null;
	const spare = spareStack(await observe());
	if (!spare || stopped()) return null;
	const drop = await act('drop_item', spare);
	if (drop.state !== 'SUCCEEDED') return drop;
	if (stopped()) return drop;
	const fresh = await observe();
	if (stopped() || !safe(fresh) || fresh.inventory.items.some(row => row.slot === spare.slot || row.itemId === TABLE)) return drop;
	return act('pick_up_item', { targetSelector: uuid, timeoutMs: 5000 });
}

// The break result after a recovery try. The break keeps its own state; an interruption, or a pickup still
// running when control returns, marks only the recovery, and the running step stays visible to cancel.
export function recoveredBreak(outcome, recovery, interruptedBy) {
	if (interruptedBy === null && recovery?.state !== 'RUNNING') return recovery ? { ...outcome, tableRecovery: recovery.reasonCode } : outcome;
	return { ...outcome, tableRecovery: 'INTERRUPTED', interruptedBy: interruptedBy ?? recovery.interruptedBy ?? 'danger',
		...(recovery === null ? {} : { tableRecoveryStep: recovery }) };
}
