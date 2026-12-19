import { readFileSync } from 'node:fs';
import { getSwitch } from './switches.mjs';

// Build the topic index from the same text the player can read in the workspace.
const CONTROL_REFERENCE = readFileSync(new URL('../config/minecraft-agent/.codex/skills/minecraft-control/references/control-reference.md', import.meta.url), 'utf8');

// Keep command signatures, observations, receipts and safety. A topic lookup and the
// complete file must never disagree about what examples or advice are available.
export function controlReferenceInstructions(text, environment = process.env) {
	if (!getSwitch('plan.goalOnly', environment).value) return text;
	const controls = text.replace(/\r\n/g, '\n')
		.replace(/^### Live advisory plan\n[\s\S]*?(?=^# Minecraft player control$)/m, '')
		.replace(/^## Trip preparation\n[\s\S]*?(?=^## Portals and dimension changes$)/m, '')
		.replace(/^```[^\n]*\n[\s\S]*?^```$/gm, '')
		.replace(/^## Tool examples\n\nThese examples .*$/m, '## Tools')
		.replace(/^(?:The objective is |Plan as a program: |Control topic routines |For a resource goal |One call for a long trip, |- Example, |These inputs fail |A combined turn ).*$/gm, '')
		.replace('After death, keep the project goal and compare recovery with rebuilding. ', '')
		.replace(' (the item to collect, e.g. `minecraft:ender_pearl`)', ' (the item to collect)')
		.replace(' (now.intent)', '')
		.replace(' (default false; true keeps a plan-counted mob to one target)', ' (default false)')
		.replace(' (one target, no plan count)', ' (one target)')
		.replace(' Replace these illustrative coordinates with current evidence.', '')
		.replace(/ This example reads .*$/m, '')
		.replace(/ The body looks around first, .*?(?= It returns FIND_SEEN)/, '')
		.replace(/; without 10 obsidian, .*?(?= Control topic action:build)/, '.')
		.replace(/; when the route is observed safe, .*?(?= At a sight boundary)/, '.');
	// Each action has an explicit fields line or takes no arguments. Its worked
	// scenarios (including combat and portal tactics) are outside this contract.
	return controls.replace(/^## Advanced action reference\n[\s\S]*?(?=^## Dependent calls and rejected inputs$)/m,
		actions => actions.split('\n').filter(line => /^(?:##|Fields:|No arguments\.|Call through act)/.test(line))
			.map(line => line.startsWith('Fields:') ? line.split(/(?<=\.) (?=[A-Z])/, 1)[0] : line).join('\n\n') + '\n\n')
		.replace(/\n{3,}/g, '\n\n').trimEnd() + '\n';
}

function indexReference(text, goalOnly) {
	const topics = new Map([['all', { title: 'Complete Minecraft control reference', text }]]);
	const headings = [...text.matchAll(/^(#{1,3}) ([^\r\n]+)\r?$/gm)]
		.map((match) => ({ level: match[1].length, title: match[2], offset: match.index }));

	const overviewEnd = headingOffset(goalOnly ? 'Tools' : 'Tool examples');
	const actionsStart = headingOffset('Advanced action reference');
	const validationStart = headingOffset('Dependent calls and rejected inputs');
	topics.set('overview', { title: 'Control workflow and behavioral rules', text: text.slice(0, overviewEnd) });
	topics.set('tools', { title: goalOnly ? 'All native tool contracts' : 'All native tool contracts and examples', text: text.slice(overviewEnd, actionsStart) });
	topics.set('actions', { title: goalOnly ? 'All action contracts' : 'All action contracts and examples', text: text.slice(actionsStart, validationStart) });
	topics.set('validation', { title: 'Dependent calls and rejected inputs', text: text.slice(validationStart) });

	for (const [id, title] of Object.entries({ plan: 'Live advisory plan', workflow: 'Read facts, choose, act, verify', observations: 'Observations and memory', preparation: 'Trip preparation', travel: 'Cave travel', portals: 'Portals and dimension changes', survival: 'Survival and recovery', precision: 'Input ownership and precision', interaction: 'Interaction details', programs: 'Programs, standing guards and watchers' })) {
		if (goalOnly && ['plan', 'preparation', 'travel'].includes(id)) continue;
		const heading = headings.find((entry) => entry.title === title);
		if (heading === undefined) throw new Error(`Missing Minecraft control reference heading: ${title}`);
		const end = headings.find((entry) => entry.offset > heading.offset && entry.level <= heading.level)?.offset ?? text.length;
		topics.set(id, { title, text: text.slice(heading.offset, end) });
	}
	for (const [prefix, start, end] of [['tool', overviewEnd, actionsStart], ['action', actionsStart, validationStart]]) {
		const entries = headings.filter((heading) => heading.level === 3 && heading.offset > start && heading.offset < end);
		for (let index = 0; index < entries.length; index += 1) {
			const heading = entries[index];
			topics.set(`${prefix}:${heading.title}`, { title: heading.title, text: text.slice(heading.offset, entries[index + 1]?.offset ?? end) });
		}
	}
	if (!goalOnly) topics.set('tool:taskPlan', topics.get('plan'));
	if (!goalOnly) topics.set('routines', { title: 'Construction and combat facts (no stored programs)', text: readFileSync(new URL('../config/minecraft-agent/.codex/skills/minecraft-control/references/routine-examples.md', import.meta.url), 'utf8') });
	return topics;

	function headingOffset(title) {
		const heading = headings.find((entry) => entry.title === title);
		if (heading === undefined) throw new Error(`Missing Minecraft control reference heading: ${title}`);
		return heading.offset;
	}
}

const TOPICS = indexReference(CONTROL_REFERENCE, false);
let controls;
function currentTopics() {
	if (!getSwitch('plan.goalOnly').value) return TOPICS;
	return controls ??= indexReference(controlReferenceInstructions(CONTROL_REFERENCE), true);
}

export function controlReferenceTopics() {
	return [...currentTopics().keys()];
}

export const CONTROL_REFERENCE_TOPICS = Object.freeze([...TOPICS.keys()]);

export function minecraftControlReference({ topic, offset = 0 } = {}) {
	const topics = currentTopics();
	if (topic === undefined) return {
		version: 1, section: 'control',
		detail: topics !== TOPICS ? 'Read the relevant topic before unfamiliar calls. Follow nextOffset to read a whole topic.'
			: 'Read the relevant topic before unfamiliar calls. Topics are unchanged control contracts and examples; queries perform no gameplay. Follow nextOffset to read a whole topic.',
		topics: [...topics].map(([id, reference]) => ({ id, title: reference.title, characters: Array.from(reference.text).length })),
		completeReference: { tool: 'capabilities', arguments: { section: 'control', topic: 'all', offset: 0 } },
	};
	const entry = topics.get(topic);
	if (entry === undefined) throw new TypeError(`Unknown Minecraft control reference topic: ${topic}`);
	if (!Number.isSafeInteger(offset) || offset < 0) throw new TypeError('Control reference offset must be a nonnegative safe integer');
	const characters = Array.from(entry.text);
	if (offset > characters.length) throw new TypeError('Control reference offset exceeds this topic');
	// Unicode code-point offsets reconstruct the original exactly. Bound the
	// complete JSON result, including escaping, below the existing 16 KiB limit.
	let count = Math.min(characters.length - offset, 12_000);
	for (;;) {
		const nextOffset = offset + count;
		const result = {
			version: 1, section: 'control', topic, title: entry.title, offset,
			reference: characters.slice(offset, nextOffset).join(''),
			coverage: { totalCharacters: characters.length, returnedCharacters: count, complete: nextOffset === characters.length },
			...(nextOffset < characters.length ? { nextOffset } : {}),
		};
		if (Buffer.byteLength(JSON.stringify(result), 'utf8') <= 15_000) return result;
		count = Math.floor(count * 0.9);
	}
}
