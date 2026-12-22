const RESOURCE_SUFFIXES = ['_log', '_wood', '_ore', '_crop', '_crops', '_flower', '_mushroom',
	'crafting_table', 'furnace', 'chest', 'barrel', 'hay_block', 'pumpkin', 'melon'];
const RESOURCE_TAGS = new Set(['#minecraft:logs', '#minecraft:ores', '#minecraft:crops', '#minecraft:flowers']);
const BLOCK_META_CACHE = new Map();
const MAX_BLOCK_META_CACHE = 2_048;
const GOAL_SPEC_TEXT_CACHE = new WeakMap();
let lastGoalKeyA = undefined;
let lastGoalKeyB = undefined;
let lastGoalHaystack = '  ';

function blockDiscoveryMeta(blockId) {
	const cached = BLOCK_META_CACHE.get(blockId);
	if (cached !== undefined) return cached;
	const id = blockId.toLowerCase();
	const isLeaves = id.endsWith('_leaves');
	let suffixMatch = false;
	if (!isLeaves) {
		for (let i = 0; i < RESOURCE_SUFFIXES.length; i += 1) {
			if (id.endsWith(RESOURCE_SUFFIXES[i])) { suffixMatch = true; break; }
		}
	}
	const colon = id.lastIndexOf(':');
	const name = (colon >= 0 ? id.slice(colon + 1) : id).replaceAll('_', ' ');
	const lastSpace = name.lastIndexOf(' ');
	const kind = lastSpace >= 0 ? name.slice(lastSpace + 1) : name;
	const needles = [];
	const addNeedle = (word) => {
		if (word.length >= 3) {
			const padded = ` ${word} `;
			if (!needles.includes(padded)) needles.push(padded);
		}
	};
	addNeedle(name);
	addNeedle(kind);
	if (kind === 'leaves') addNeedle('leaf');
	else if (kind.endsWith('s')) addNeedle(kind.slice(0, -1));
	else addNeedle(`${kind}s`);
	const meta = { isLeaves, suffixMatch, needles };
	if (BLOCK_META_CACHE.size >= MAX_BLOCK_META_CACHE) BLOCK_META_CACHE.clear();
	BLOCK_META_CACHE.set(blockId, meta);
	return meta;
}

function goalHaystack(record) {
	const currentGoal = record.currentGoal ?? '';
	const currentGoalSpec = record.currentGoalSpec ?? '';
	if (currentGoal === lastGoalKeyA && currentGoalSpec === lastGoalKeyB) return lastGoalHaystack;
	let specJson;
	if (currentGoalSpec !== null && typeof currentGoalSpec === 'object') {
		specJson = GOAL_SPEC_TEXT_CACHE.get(currentGoalSpec);
		if (specJson === undefined) {
			specJson = JSON.stringify(currentGoalSpec);
			GOAL_SPEC_TEXT_CACHE.set(currentGoalSpec, specJson);
		}
	} else {
		specJson = JSON.stringify(currentGoalSpec);
	}
	const normalized = ` ${`${currentGoal} ${specJson}`.toLowerCase().replace(/[^a-z0-9]+/g, ' ')} `;
	lastGoalKeyA = currentGoal;
	lastGoalKeyB = currentGoalSpec;
	lastGoalHaystack = normalized;
	return normalized;
}

/** Terrain is a discovery only when the model's stated goal names it. */
export function isDiscoveryBlock(block, record = {}) {
	const blockId = block?.blockId;
	if (typeof blockId !== 'string' || blockId.length === 0) return false;
	const meta = blockDiscoveryMeta(blockId);
	if (!meta.isLeaves) {
		if (meta.suffixMatch) return true;
		const blockTags = block.tags;
		if (Array.isArray(blockTags)) {
			for (let i = 0; i < blockTags.length; i += 1) {
				if (RESOURCE_TAGS.has(blockTags[i])) return true;
			}
		}
	}
	const needles = meta.needles;
	if (needles.length === 0) return false;
	const haystack = goalHaystack(record);
	for (let i = 0; i < needles.length; i += 1) {
		if (haystack.includes(needles[i])) return true;
	}
	return false;
}
