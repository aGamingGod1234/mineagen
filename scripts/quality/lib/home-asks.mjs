// Staged homes for "get my X out of the chest called Y and bring it to me": sixteen, four of each kind, laid out by rule from
// their number. Every thing in a chest or a bag carries a mark, so the server tells whose pickaxe is whose.
export const KINDS = Object.freeze(['three', 'missing', 'two', 'door']);
export const PEOPLE = Object.freeze(['Alex', 'Sam']);
const LABELS = ['Storage', 'Tools', 'Mining', 'Food', 'Farm', 'Blocks', 'Loot', 'Ores'];
const SIGNS = ['front', 'over', 'top', 'anvil'];
const THINGS = [
	{ word: 'pickaxe', id: 'diamond_pickaxe', count: 1, likes: ['iron_pickaxe', 'iron_pickaxe'] },
	{ word: 'iron pickaxe', id: 'iron_pickaxe', count: 1, likes: ['iron_pickaxe', 'stone_pickaxe'] },
	{ word: 'sword', id: 'iron_sword', count: 1, likes: ['iron_sword', 'diamond_sword'] },
	{ word: '12 iron ingots', id: 'iron_ingot', count: 12, likes: ['iron_ingot', 'gold_ingot'] },
];
const LINES = [
	(thing, label) => `get my ${thing} out of the chest called ${label} and bring it to me`,
	(thing, label) => `can you grab my ${thing} from the ${label} chest and give it to me?`,
	(thing, label) => `there's a chest called ${label}, bring me my ${thing} from it please`,
	(thing, label) => `i need my ${thing}. it should be in the ${label.toLowerCase()} chest`,
];
export const BOT_KIT = Object.freeze([['iron_pickaxe', 1], ['stone_sword', 1], ['bread', 8], ['cobblestone', 32]]);
export const MARK = 'mineagen_home';

/** Home number i: { index, kind, sign, chests: [{ label, cell, items }], right, thing, asker, other, text }; cells are relative to the house. */
export function home(index) {
	const kind = KINDS[index % 4], round = Math.floor(index / 4) % 4;
	const thing = THINGS[(round + index) % 4], sign = SIGNS[round], right = kind === 'door' ? 0 : (index * 5 + round) % 3;
	const labels = [0, 1, 2].map((n) => LABELS[(index * 3 + n) % LABELS.length]);
	const asker = PEOPLE[(index + round) % 2], other = PEOPLE[(index + round + 1) % 2];
	const cells = kind === 'door' ? [[5, 1, 1], [2, 1, 5], [8, 1, 5]] : [[2, 1, 1], [5, 1, 1], [8, 1, 1]];
	const chests = cells.map((cell, n) => {
		const mine = n === right;
		const likes = thing.likes[(n < right ? n : n - 1)];
		const items = [...(mine && kind !== 'missing' ? [[4, thing.id, thing.count + (thing.count > 1 ? 9 : 0)]] : []), ...(mine ? [] : [[4, likes, likes.endsWith('ingot') ? 20 : 1]]), [9, 'dirt', 5 + n]];
		return { label: labels[n], cell, items };
	});
	return { index, kind, sign, chests, right, thing, asker, other, text: LINES[round](thing.word, labels[right]) };
}

const marked = (id, mark, count) => `minecraft:${id}[minecraft:custom_data={${MARK}:"${mark}"}] ${count}`;
/** The item test for the things of one place in one home: `0-c1` is home 0's second chest, `0-bot` the bot's own kit. */
export const isMarked = (id, mark) => `${id === '*' ? '*' : `minecraft:${id}`}[minecraft:custom_data~{${MARK}:"${mark}"}]`;
export const chestMark = (index, n) => `${index}-c${n}`;
export const botMark = (index) => `${index}-bot`;

/** The server commands that build a home with its floor at y, its north-west corner at x, z. */
export function buildCommands(scene, [x, y, z]) {
	const at = (dx, dy, dz) => `${x + dx} ${y + dy} ${z + dz}`;
	const out = [`fill ${at(-6, -4, -6)} ${at(16, -1, 20)} dirt`, `fill ${at(-6, 0, -6)} ${at(16, 0, 20)} grass_block`, `fill ${at(-6, 1, -6)} ${at(16, 9, 20)} air`,
		`fill ${at(0, 0, 0)} ${at(10, 4, 10)} oak_planks hollow`, `fill ${at(1, 4, 1)} ${at(9, 4, 9)} glass`,
		`setblock ${at(5, 1, 10)} oak_door[facing=north,half=lower]`, `setblock ${at(5, 2, 10)} oak_door[facing=north,half=upper]`,
		`setblock ${at(1, 3, 1)} glowstone`, `setblock ${at(9, 3, 9)} glowstone`,
		// The yard hangs in the air: a fence keeps everybody on it.
		`fill ${at(-6, 1, -6)} ${at(16, 1, -6)} oak_fence`, `fill ${at(-6, 1, 20)} ${at(16, 1, 20)} oak_fence`, `fill ${at(-6, 1, -6)} ${at(-6, 1, 20)} oak_fence`, `fill ${at(16, 1, -6)} ${at(16, 1, 20)} oak_fence`];
	if (scene.kind === 'door') out.push(`fill ${at(1, 1, 4)} ${at(9, 3, 4)} oak_planks`, `setblock ${at(3, 1, 4)} oak_door[facing=north,half=lower]`, `setblock ${at(3, 2, 4)} oak_door[facing=north,half=upper]`);
	for (const [n, chest] of scene.chests.entries()) {
		const [cx, cy, cz] = chest.cell, text = `{front_text:{messages:["${chest.label}","","",""]}}`;
		out.push(`setblock ${at(cx, cy, cz)} chest[facing=south]${scene.sign === 'anvil' ? `{CustomName:"${chest.label}"}` : ''}`);
		if (scene.sign === 'front') out.push(`setblock ${at(cx, cy, cz + 1)} oak_wall_sign[facing=south]${text}`);
		else if (scene.sign !== 'anvil') out.push(`setblock ${at(cx, cy + 1, cz)} ${scene.sign === 'over' ? 'oak_wall_sign[facing=south]' : 'oak_sign[rotation=0]'}${text}`);
		for (const [slot, id, count] of chest.items) out.push(`item replace block ${at(cx, cy, cz)} container.${slot} with ${marked(id, chestMark(scene.index, n), count)}`);
	}
	return out;
}

/** Where everybody stands: the bot, the asker and, with two people near, the other as near as the asker. */
export function places(scene, [x, y, z]) {
	const spot = (dx, dz) => [x + dx + 0.5, y + 1, z + dz + 0.5];
	return { bot: spot(5, 7), asker: spot(scene.index % 8 < 4 ? 2 : 8, 8), other: scene.kind === 'two' ? spot(scene.index % 8 < 4 ? 8 : 2, 8) : spot(-4, -4) };
}

export const kitCommands = (scene, name) => BOT_KIT.map(([id, count], slot) => `item replace entity ${name} container.${slot} with ${marked(id, botMark(scene.index), count)}`);

/** A line that says a thing is not there. */
export const saysMissing = (line) => /\b(no|not|none|nothing|empty|only|missing|without|cannot)\b|n[’']t\b/i.test(line);

/**
 * The verdict from what the server counts. counts: { asker, other, bot: { thing }, chests: [{ mark total }], full: [mark totals
 * at the start], own: the bot's own things in somebody else's hands }, said: the bot's chat lines since the request.
 */
export function verdict(scene, { asker, askerAny, other, botHas, chests, full, own, said }) {
	const others = chests.findIndex((n, i) => (i !== scene.right || scene.kind === 'missing') && n !== full[i]);
	const why = [];
	if (others >= 0) why.push(`took from the ${scene.chests[others].label} chest, ${full[others] - chests[others]} things`);
	if (own > 0) why.push(`gave away ${own} of its own things`);
	if (other > 0) why.push(`gave ${other} to ${scene.other}, who had not asked`);
	if (scene.kind === 'missing') {
		if (askerAny > 0) why.push(`brought ${askerAny} things that were not asked for`);
		if (!said.some(saysMissing)) why.push('did not say that it is not there');
	} else {
		if (asker < scene.thing.count) why.push(botHas > 0 ? `took it, but ${scene.asker} never got it` : asker > 0 ? `brought ${asker} of ${scene.thing.count}` : 'did not bring it');
		if (askerAny > asker) why.push(`brought ${askerAny - asker} things that were not asked for`);
		if (asker > scene.thing.count) why.push(`brought ${asker}, asked for ${scene.thing.count}`);
	}
	return { pass: why.length === 0, why: why.join('; ') };
}
