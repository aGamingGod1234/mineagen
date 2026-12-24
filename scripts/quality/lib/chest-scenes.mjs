// What a live chest check asks of the server: what a chest and a bag hold, and whether an order moved exactly what it was asked to.

/** The stacks of an item list as the game prints it, each without what is nested in it (enchantments, damage). */
function stacks(reply) {
	const text = String(reply), rows = [];
	let depth = 0, row = '';
	for (const c of text.slice(text.indexOf('[') + 1)) {
		if (c === '}') depth -= 1;
		if (depth === 1 && c !== '}') row += c;
		if (c === '{') depth += 1;
		if (c === '}' && depth === 0) { rows.push(row); row = ''; }
	}
	return rows.filter((one) => /\bid: "/.test(one));
}

/** Items of a `data get block X Y Z Items` or `data get entity NAME Inventory` answer: { id: count }, without minecraft:. */
export function itemsIn(reply) {
	const counts = {};
	for (const stack of stacks(reply)) {
		const id = /\bid: "(?:minecraft:)?([^"]+)"/.exec(stack)[1], count = Number(/\bcount: (\d+)/.exec(stack)?.[1] ?? 1);
		counts[id] = (counts[id] ?? 0) + count;
	}
	return counts;
}

/** Sum of several such counts. */
export function together(...parts) {
	const all = {};
	for (const part of parts) for (const [id, n] of Object.entries(part)) all[id] = (all[id] ?? 0) + n;
	return all;
}

/** Ids whose number differs: [[id, before, after]]. */
export const changed = (before, after) => [...new Set([...Object.keys(before), ...Object.keys(after)])].filter((id) => (before[id] ?? 0) !== (after[id] ?? 0))
	.map((id) => [id, before[id] ?? 0, after[id] ?? 0]);

/** The verdict on one order: right things in the chests afterwards, and nothing gained or lost over bag and chests together. */
export function judge({ want, chestsBefore, chestsAfter, bagBefore, bagAfter }) {
	const lost = changed(together(chestsBefore, bagBefore), together(chestsAfter, bagAfter));
	if (lost.length > 0) return { pass: false, why: `items gained or lost: ${lost.map(([id, a, b]) => `${id} ${a} to ${b}`).join(', ')}`, lost: true };
	const wrong = changed(want, chestsAfter);
	return wrong.length === 0 ? { pass: true } : { pass: false, why: `in the chests: ${wrong.map(([id, a, b]) => `${id} ${b}, wanted ${a}`).join(', ')}`, lost: false };
}

/** Whether a chest's slots are tidy: no two stacks of a kind that would fit in one, each kind together, no gap before the last. */
export function isTidy(reply, limit = 64) {
	const rows = stacks(reply).map((stack) => ({ slot: Number(/\bSlot: (\d+)b/.exec(stack)?.[1]), id: /\bid: "([^"]+)"/.exec(stack)[1], count: Number(/\bcount: (\d+)/.exec(stack)?.[1] ?? 1) }))
		.sort((a, b) => a.slot - b.slot);
	const ids = rows.map((row) => row.id);
	return rows.every((row, i) => row.slot === i) && ids.filter((id, i) => id !== ids[i - 1]).length === new Set(ids).size
		&& [...new Set(ids)].every((id) => rows.filter((row) => row.id === id && row.count < limit).length <= 1);
}
