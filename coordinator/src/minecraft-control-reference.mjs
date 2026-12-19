import { readFileSync } from 'node:fs';
import { JAVASCRIPT_API, JAVASCRIPT_ONLY_TOOL_NAMES } from './javascript-api.mjs';
import { getSwitch, javascriptProgramsEnabled } from './switches.mjs';

// Build the topic index from the same text the player can read in the workspace.
const CONTROL_REFERENCE = readFileSync(new URL('../config/minecraft-agent/.codex/skills/minecraft-control/references/control-reference.md', import.meta.url), 'utf8');

// Strip the interpreter's contracts before building either the complete reference
// or its indexes. Keep the native calls, including the separate reflexes tool.
function javascriptReference(text) {
	return text.replace(/\r\n/g, '\n')
		.replace(/^## Programs, standing guards and watchers\n[\s\S]*?(?=^## Tool examples$)/m, '')
		.replace(/^### runProgram\n[\s\S]*?(?=^### reflexes$)/m, () => `### runProgram\n\n${JAVASCRIPT_API}\n\n`)
		.replace(/^### queueProgram\n[\s\S]*?(?=^### programStatus$)/m, '')
		.replace(/^### respondProgram\n[\s\S]*?(?=^### cancelProgram$)/m, '')
		.replace(', pending decision, pendingSuccessor summary,', '')
		.replace(' The summary carries the exact queue identity and execution bounds.', '')
		.replace(', including a pending notebook load,', '')
		.replace(/^```json executor-bad-call\n\{"tool":"(?:queueProgram|cancelQueuedProgram|runProgram)".*\n```\n?/gm, '')
		.replace(/^Read the shared ArenaScript .*\n\n/m, '')
		.replace(/^RunProgram executes your ArenaScript [\s\S]*?(?=^## Interaction details$)/m, '')
		.replace('postAction.observation and program observation already contain', 'postAction.observation already contains')
		.replace(/^3\. For repeated work, .*?(?=Use sequence for )/m, '3. ')
		.replace(' ArenaScript player.state().harm is null when no harm is perceived.', '')
		.replace(/ Continue a live-authored background program .*? match\./, '')
		.replace(/^Declare `program\.onUnhandledAttention.*\n\n/m, '')
		.replace(/ The filter does not turn .*$/m, '')
		.replace(/^```javascript\n[\s\S]*?^```\n\n/gm, '')
		.replace(/ Optional player\.state\(\)\.incomingProjectiles .*$/m, '')
		.replace(', or `world.state().dimension` in ArenaScript', '')
		.replace(/ A routine can stop for your decision .*$/m, '')
		.replace(' Author bounded interrupt handlers that execute those choices.', '')
		.replace(/^(?:Use program\.watch|The default survival policy|Inside ArenaScript|Guard facts report).*\n\n/gm, '')
		.replace(/; use a standing guard .*$/m, '.')
		.replace(' and bounded interrupts', '')
		.replace(' or a guard.', '.')
		.replace('; `runProgram({reflexes:[...]})` does the same when offered', '')
		.replace(', `do_step`, a runProgram that starts a program, or a standing order', ' or `do_step`')
		.replace('; your program keeps waiting on that action.', '.')
		.replace(/ Programs read `world\.state\(\)\.reflexes` .*$/m, '')
		.replace(/ Standing guards remain .*?(?= Time a firing holds)/, '')
		.replace(" or the program's timeoutMs.", '.')
		.replace('act, sequence and runProgram all accept', 'act and sequence accept')
		.replace(/, runProgram with source\/standing .*?lookup;/, '. Rules need no lookup;')
		.replace(' Use watchers/standing guards for larger escapes.', '')
		.replace('success-dependent program steps and sequences', 'success-dependent sequences')
		.replace(/ In ArenaScript, player\.moveTo .*$/m, '')
		.replace(' Program deadlines still apply.', '')
		.trimEnd() + '\n';
}

// Select only the facts, safety rules and offered contracts. Neither the
// workspace nor a topic lookup should carry an example from the larger menu.
const JAVASCRIPT_FACTS = ['Observations and memory', 'Portals and dimension changes', 'Survival and recovery'];
function javascriptOnlyReference(text) {
	const sections = text.split(/(?=^## )/m);
	const facts = sections.filter(section => JAVASCRIPT_FACTS.includes(section.split('\n', 1)[0].slice(3))).join('')
		.replace(/; choose coordinates with moveTo.*$/m, '.')
		.replace('Notebook stores model-authored notes up to 2048 characters. ', '')
		.replace(/ Selecting food with .*$/m, '')
		.replace(/^After death, [\s\S]*?(?=^At a firing report)/m, '')
		.replace(' Send the physical response or rule repair before narrating it in chat.', '');
	const tools = sections.find(section => section.startsWith('## Tool examples\n')) ?? '';
	const contracts = tools.split(/(?=^### )/m)
		.filter(section => JAVASCRIPT_ONLY_TOOL_NAMES.includes(section.split('\n', 1)[0].slice(4)))
		.map(section => section.replace(/^```[^\n]*\n[\s\S]*?^```\n\n/gm, '').trimEnd())
		.join('\n\n')
		.replace('versioned action fields, query sections, limits, and runtime support', 'limits and runtime support')
		.replace('; use `finish` for that.', '.')
		.replace('; turn or use lookAround with survey to see around.', '.')
		.replace(/, or add `reflexes` .*?(?= An entry with)/, '.')
		.replace(' For close danger, the short escape or defense call itself carries them.', '')
		.replace(" by pick_up_item's route", '')
		.replace(' or obtain a visible source', '')
		.replace(/^- Default rules: .*\n/m, '') // The standalone setup vocabulary also lists defaults.
		.replace(/ but `fight_target`.*?(?=: the shield turns)/, '')
		.replace(/it stands aside for `fight_target`.*?(?=an escape)/, 'it stands aside for ')
		.replace(/ Health lost under the firing .*$/m, '')
		.replace(/^- Example, .*\n/m, '')
		.replace(/^When work is already blocked .*?(?=Rules need no lookup)/m, '')
		.replace('; attach rules to ready act/sequence calls.', '.')
		.replace(' but a fight_target, fight_until, use_ranged or flee_from', '');
	return `${facts}## Tools\n\n${contracts}\n`;
}

// Keep command signatures, observations, receipts and safety. A topic lookup and the
// complete file must never disagree about what examples or advice are available.
export function controlReferenceInstructions(text, environment = process.env) {
	if (javascriptProgramsEnabled(environment)) text = javascriptReference(text);
	if (getSwitch('program.javascriptOnly', environment).value) return javascriptOnlyReference(text);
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

function indexReference(text, goalOnly, javascript = false, javascriptOnly = false) {
	const topics = new Map([['all', { title: 'Complete Minecraft control reference', text }]]);
	const headings = [...text.matchAll(/^(#{1,3}) ([^\r\n]+)\r?$/gm)]
		.map((match) => ({ level: match[1].length, title: match[2], offset: match.index }));

	const overviewEnd = headingOffset(goalOnly || javascriptOnly ? 'Tools' : 'Tool examples');
	const actionsStart = javascriptOnly ? text.length : headingOffset('Advanced action reference');
	const validationStart = javascriptOnly ? text.length : headingOffset('Dependent calls and rejected inputs');
	topics.set('overview', { title: 'Control workflow and behavioral rules', text: text.slice(0, overviewEnd) });
	topics.set('tools', { title: goalOnly || javascriptOnly ? 'All native tool contracts' : 'All native tool contracts and examples', text: text.slice(overviewEnd, actionsStart) });
	if (!javascriptOnly) topics.set('actions', { title: goalOnly ? 'All action contracts' : 'All action contracts and examples', text: text.slice(actionsStart, validationStart) });
	if (!javascriptOnly) topics.set('validation', { title: 'Dependent calls and rejected inputs', text: text.slice(validationStart) });

	for (const [id, title] of Object.entries({ plan: 'Live advisory plan', workflow: 'Read facts, choose, act, verify', observations: 'Observations and memory', preparation: 'Trip preparation', travel: 'Cave travel', portals: 'Portals and dimension changes', survival: 'Survival and recovery', precision: 'Input ownership and precision', interaction: 'Interaction details', programs: 'Programs, standing guards and watchers' })) {
		if (goalOnly && ['plan', 'preparation', 'travel'].includes(id)) continue;
		if (javascript && id === 'programs') continue;
		if (javascriptOnly && !JAVASCRIPT_FACTS.includes(title)) continue;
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
	if (javascript) topics.set('programs', topics.get('tool:runProgram'));
	if (!goalOnly && !javascriptOnly) {
		topics.set('tool:taskPlan', topics.get('plan'));
		const routines = readFileSync(new URL('../config/minecraft-agent/.codex/skills/minecraft-control/references/routine-examples.md', import.meta.url), 'utf8');
		topics.set('routines', {
			title: 'Construction and combat facts (no stored programs)',
			text: javascript ? routines.replace(' and world.state().portalFrames[0] show', ' shows') : routines,
		});
	}
	return topics;

	function headingOffset(title) {
		const heading = headings.find((entry) => entry.title === title);
		if (heading === undefined) throw new Error(`Missing Minecraft control reference heading: ${title}`);
		return heading.offset;
	}
}

const TOPICS = indexReference(CONTROL_REFERENCE, false);
const variants = new Map();
function currentTopics() {
	const goalOnly = getSwitch('plan.goalOnly').value;
	const javascript = javascriptProgramsEnabled();
	const javascriptOnly = getSwitch('program.javascriptOnly').value;
	if (!goalOnly && !javascript) return TOPICS;
	const key = `${goalOnly}:${javascript}:${javascriptOnly}`;
	if (!variants.has(key)) variants.set(key, indexReference(controlReferenceInstructions(CONTROL_REFERENCE), goalOnly, javascript, javascriptOnly));
	return variants.get(key);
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
