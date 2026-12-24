import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import test from 'node:test';

import { CONTROL_REFERENCE_TOPICS } from '../src/minecraft-control-reference.mjs';
import { MINECRAFT_DYNAMIC_TOOLS, minecraftCapabilities, normalizeMinecraftToolCall, toolResultContent } from '../src/native-minecraft-tools.mjs';
import { agentInstructions } from '../src/minecraft-agent-workspace.mjs';
import { NativeToolRuntime } from '../src/native-tool-runtime.mjs';
import { DEFAULT_REFLEXES, DIMENSION_REFLEXES, MAX_REFLEXES, ReflexBook, STANCES, STANCE_SETTINGS } from '../src/reflexes.mjs';

const referenceUrl = new URL('../config/minecraft-agent/.codex/skills/minecraft-control/references/control-reference.md', import.meta.url);

test('complete control reference is lossless through bounded existing-tool pages', async () => {
	const source = await readFile(referenceUrl, 'utf8');
	const index = minecraftCapabilities({ section: 'control' });
	assert.equal(index.section, 'control');
	assert.deepEqual(index.completeReference.arguments, { section: 'control', topic: 'all', offset: 0 });
	assert.ok(index.topics.some(({ id }) => id === 'validation'));
	let text = '', offset = 0, pages = 0;
	for (;;) {
		const args = { section: 'control', topic: 'all', offset };
		assert.deepEqual(normalizeMinecraftToolCall('capabilities', args), { kind: 'capabilities', ...args });
		const page = minecraftCapabilities(args);
		const rendered = toolResultContent(page).contentItems[0].text;
		assert.ok(Buffer.byteLength(rendered, 'utf8') <= 16_384);
		assert.deepEqual(JSON.parse(rendered), page, 'transport must not truncate a reference page');
		assert.equal(page.offset, offset);
		assert.equal(page.coverage.returnedCharacters, Array.from(page.reference).length);
		text += page.reference;
		pages += 1;
		if (page.nextOffset === undefined) {
			assert.equal(page.coverage.complete, true);
			break;
		}
		assert.equal(page.coverage.complete, false);
		assert.ok(page.nextOffset > offset);
		offset = page.nextOffset;
	}
	assert.ok(pages > 1, 'full original documentation remains available beyond one transport page');
	assert.equal(text, source, 'every byte of the original instructions and examples is recoverable');
});

test('every native tool and action has its narrow original contract available', () => {
	const expected = [
		...MINECRAFT_DYNAMIC_TOOLS.map(({ name }) => `tool:${name}`),
		...[...MINECRAFT_DYNAMIC_TOOLS.find(({ name }) => name === 'act').inputSchema.properties.arguments.description.matchAll(/([a-z_]+)\(/g)].map(([, name]) => `action:${name}`),
	];
	for (const topic of expected) {
		assert.ok(CONTROL_REFERENCE_TOPICS.includes(topic), `missing reference topic ${topic}`);
		const reference = minecraftCapabilities({ section: 'control', topic });
		assert.ok(reference.reference.includes('```json executor-call'), `missing accepted syntax for ${topic}`);
		assert.equal(JSON.parse(toolResultContent(reference).contentItems[0].text).reference, reference.reference);
	}
});

test('compact instructions keep decision, danger, recovery and verification rules with strong references', async () => {
	const skill = await readFile(new URL('../config/minecraft-agent/.codex/skills/minecraft-control/SKILL.md', import.meta.url), 'utf8');
	const original = await readFile(referenceUrl, 'utf8');
	assert.ok(Buffer.byteLength(skill) < Buffer.byteLength(original) * 0.35, 'always-loaded instructions should remove detailed example inflation');
	for (const rule of [
		/You choose every strategy, target, route, reaction and retry/,
		/postAction\.observation already contains inventory/,
		/Missing or coverage-omitted facts are unknown/,
		/Batch independent reads while the body works/,
		/Damage takes priority over gathering/,
		/Death interrupts the same project/,
		/Compare recovering earlier equipment with rebuilding/,
		/finish asks the server to verify goalSpec/,
		/AWAITING_OPERATOR_CONFIRMATION means report once with say, end the turn/,
		/Default minecraft:inventory\/containerId0 exists during ordinary gameplay and does not block it/,
		/action:<actionType> or tool:<name> for semantics and examples/,
	]) assert.match(skill, rule);
	// How to reach the reference is stated once, in the always-sent capabilities description.
	const capabilitiesDescription = MINECRAFT_DYNAMIC_TOOLS.find(({ name }) => name === 'capabilities').description;
	for (const rule of [/read tool:<name> or action:<actionType> before unfamiliar calls/, /follow nextOffset/, /topic all is complete/]) {
		assert.match(capabilitiesDescription, rule);
	}
});

test('reference fields stay scoped, bounded and explicitly read-only', () => {
	for (const args of [
		{ topic: 'all' }, { section: 'all', offset: 0 },
		{ section: 'control', topic: 'private-files' }, { section: 'control', offset: 0 },
		{ section: 'control', topic: 'all', offset: -1 }, { section: 'control', topic: 'all', offset: 0.5 },
		{ section: 'control', topic: 'all', path: '../auth.json' },
	]) assert.throws(() => normalizeMinecraftToolCall('capabilities', args), { code: 'INVALID_MINECRAFT_TOOL_ARGUMENTS' });
	assert.throws(() => minecraftCapabilities({ section: 'control', topic: 'all', offset: 1_000_000 }), /exceeds this topic/);
	assert.match(minecraftCapabilities({ section: 'control' }).detail, /queries perform no gameplay/);
});

test('each narrow action topic names every field the action accepts, optional ones marked', async () => {
	const { ACTION_FIELDS, OPTIONAL_ACTION_FIELDS } = await import('../src/constants.mjs');
	// act.actionType is generated from the validation field table (contracts), not a schema enum.
	const { SWITCHED_OFF_ACTIONS } = await import('../src/native-minecraft-tools.mjs');
	const actions = Object.keys(ACTION_FIELDS).filter(type => !SWITCHED_OFF_ACTIONS.has(type));
	for (const action of actions) {
		const reference = minecraftCapabilities({ section: 'control', topic: `action:${action}` }).reference;
		const declared = parseFieldDeclaration(reference.match(/^Fields:.*$/m)?.[0] ?? '');
		for (const field of ACTION_FIELDS[action] ?? []) {
			assert.ok(declared.has(field), `action:${action} Fields line omits ${field}`);
			const optional = (OPTIONAL_ACTION_FIELDS[action] ?? []).includes(field);
			assert.equal(declared.get(field), optional, `action:${action} marks ${field} ${optional ? 'required' : 'optional'}`);
		}
	}
});

test('portal crossings and dragon damage are discoverable topics that state the existing tool contracts', () => {
	const portals = minecraftCapabilities({ section: 'control', topic: 'portals' });
	assert.equal(portals.title, 'Portals and dimension changes');
	assert.match(portals.reference, /DIMENSION_TRANSITION/);
	assert.match(portals.reference, /does not retry the old leg/);
	assert.match(portals.reference, /fresh observation with the new dimension/);
	const attack = minecraftCapabilities({ section: 'control', topic: 'action:attack' }).reference;
	for (const required of [/parentId/, /partName/, /use that part uuid as `targetId`/, /End crystals/, /TARGET_NOT_LIVING/, /leads the dragon's flight/, /no arrow damage/, /not damage/]) assert.match(attack, required);
	// fight_target fights the dragon through a named part, as a player's swings land on parts.
	assert.match(attack, /fight_target also takes a part uuid/);
});

test('the Fields parser binds each optional marker to its own field', () => {
	const parsed = parseFieldDeclaration('Fields: `durationMs`, `hand` optional, `expectedItemId`, `mode` optional.');
	assert.deepEqual([...parsed], [['durationMs', false], ['hand', true], ['expectedItemId', false], ['mode', true]]);
	const prefixed = parseFieldDeclaration('Fields: `targetId`, optional `desiredRange` (1..6, default 2.5), `fleeAtHealth` and `flag` (default false). Prose `RESULT`.');
	assert.deepEqual([...prefixed], [['targetId', false], ['desiredRange', true], ['fleeAtHealth', true], ['flag', true]]);
});

// Splits the declaration (up to its first sentence end) into comma clauses outside parentheses. A field is optional
// when its own clause says `field` optional, or after a leading "optional" that introduces the rest of the list.
function parseFieldDeclaration(line) {
	const declared = new Map();
	let text = line.replace(/^Fields:\s*/, '');
	let depth = 0;
	const clauses = [''];
	for (let index = 0; index < text.length; index++) {
		const character = text[index];
		if (character === '(') depth++;
		if (character === ')') depth--;
		if (depth === 0 && character === '.' && (index === text.length - 1 || text[index + 1] === ' ')) break;
		if (depth === 0 && character === ',') clauses.push('');
		else clauses[clauses.length - 1] += character;
	}
	let listOptional = false;
	for (const clause of clauses) {
		const outer = clause.replace(/\([^()]*\)/g, '').trim();
		if (/^optional\s/.test(outer)) listOptional = true;
		for (const [, name] of clause.matchAll(/`([A-Za-z]+)`/g)) {
			if (declared.has(name)) continue;
			declared.set(name, listOptional || new RegExp(`\`${name}\`\\s+optional\\b`).test(outer));
		}
	}
	return declared;
}


test('survival guidance: always-loaded first-call rule and default reflexes, details in the survival topic; eye contracts explain landing and reserves', async () => {
	const agent = await readFile(new URL('../config/minecraft-agent/AGENTS.md', import.meta.url), 'utf8');
	const skill = await readFile(new URL('../config/minecraft-agent/.codex/skills/minecraft-control/SKILL.md', import.meta.url), 'utf8');
	assert.match(agent, /defaults on from spawn/);
	assert.match(agent, /switch a default off until respawn or dimension change/);
	assert.match(agent, /When danger already acts on you and no reflex handles it, your first call is the escape or the defence itself, not a lookup\./);
	const survival = minecraftCapabilities({ section: 'control', topic: 'survival' }).reference;
	assert.match(survival, /While safe, arm reflexes before exposed work/);
	assert.match(survival, /for a larger escape start do_step escape/);
	assert.match(survival, /When danger is visible, close or acting on you, your first call is the immediate survival or setup action/);
	assert.match(survival, /that same call carries reflexes for what follows/);
	assert.match(skill, /Fight in-reach melee mobs when healthy, flee creepers, escape fire\/lava, swim to the reported breathable target at low air, and retreat\/eat at low health/);
	assert.match(skill, /LOW_HEALTH_BAILOUT reports a bounded retreat attempt; pursue:false holds ground/);
	for (const action of ['use_item', 'use_ranged']) {
		const { reference } = minecraftCapabilities({ section: 'control', topic: `action:${action}` });
		assert.match(reference, /[Ii]nspect first/);
		assert.match(reference, /mode:"inspect"/);
		assert.match(reference, /footing:false.*unknown_terrain.*without support \(void\/fall\)/);
		assert.match(reference, /landing fields are authoritative/);
	}
	const eyes = minecraftCapabilities({ section: 'control', topic: 'action:use_item' }).reference;
	assert.match(eyes, /only locate a stronghold \(20% break per throw\)/);
	assert.match(eyes, /silverfish spawner, lava, stairs/);
	assert.match(eyes, /Keep 12 eyes minus pre-filled frames/);
});

function controlTopic(topic) {
	let text = '', offset = 0;
	for (;;) {
		const page = minecraftCapabilities({ section: 'control', topic, offset });
		text += JSON.parse(toolResultContent(page).contentItems[0].text).reference;
		if (page.nextOffset === undefined) return text;
		assert.ok(page.nextOffset > offset);
		offset = page.nextOffset;
	}
}

test('Survival guidance matches the armed defaults, priorities and stance thresholds across all reference pages', async () => {
	const agent = agentInstructions(await readFile(new URL('../config/minecraft-agent/AGENTS.md', import.meta.url), 'utf8'), {});
	const skill = await readFile(new URL('../config/minecraft-agent/.codex/skills/minecraft-control/SKILL.md', import.meta.url), 'utf8');
	const rules = controlTopic('tool:reflexes');
	assert.deepEqual(Object.keys(DIMENSION_REFLEXES), ['minecraft:the_end'], 'document any additional dimension sets');
	const end = DIMENSION_REFLEXES['minecraft:the_end'];
	assert.ok(agent.includes(`Keep all ${DEFAULT_REFLEXES.length} defaults`) && agent.includes(`+${end.length} in the End`));
	assert.ok(rules.includes(`the ${DEFAULT_REFLEXES.length} defaults`) && rules.includes(`at most ${MAX_REFLEXES} rules of your own`));
	const [base, extra] = rules.split(`The End adds ${end.length} defaults`);
	assert.ok(extra, 'document the additional End defaults');
	for (const [section, expected] of [[base, DEFAULT_REFLEXES], [extra, end]]) {
		const rows = [...section.matchAll(/^- `(default-[\w-]+)` \((\d)(, stance)?\) (.+?) -> (\w+)/gm)];
		assert.deepEqual(rows.map(([, id]) => id).sort(), expected.map(rule => rule.id).sort());
		for (const [, id, priority, stance, when, action] of rows) {
			const rule = expected.find(rule => rule.id === id);
			assert.deepEqual([Number(priority), stance ? 'stance' : 'trigger', action], [rule.priority, rule.kind, rule.do.type], id);
			for (const condition of rule.when) {
				if (condition.not && condition.type === 'health_below') assert.ok(when.includes(`health ${condition.value}+`), id);
				else assert.ok(when.includes(condition.type), id);
			}
		}
	}
	for (const stance of STANCES) {
		const values = ['default-retreat', 'default-cover', 'default-blaze-cover'].map(id => STANCE_SETTINGS[id][stance]);
		assert.ok(rules.toLowerCase().includes(`${stance} ${values.join('/')}`), stance);
	}
	const arrival = minecraftCapabilities({ section: 'strategy', topic: 'end-arrival' }).reference;
	for (const { id } of end) assert.ok(arrival.includes(id), id);
	const survival = controlTopic('survival');
	for (const text of [agent, skill, survival, rules]) {
		assert.match(text, /even if (?:the move|it) is refused/);
		assert.match(text, /now\.reflexes/);
	}
	const carriers = MINECRAFT_DYNAMIC_TOOLS.filter(tool => tool.name !== 'reflexes' && tool.inputSchema.properties.reflexes);
	assert.ok(agent.includes('Carry reflexes:[...] on do_step, act or sequence'));
	assert.deepEqual(carriers.map(tool => tool.name).sort(), ['act', 'do_step', 'sequence']);
	for (const { name } of carriers) assert.match(controlTopic(`tool:${name}`), /even if .* refused/);
	for (const text of [agent, skill, survival, rules, arrival, minecraftCapabilities({ section: 'strategy', topic: 'end' }).reference]) {
		assert.doesNotMatch(text, /(?:twelve|fourteen|12|14) (?:default |automatic )?(?:rules are armed|reflexes|defaults)|switch it off for a fight|drop by id to melee|id["']?:\s*["']default-|within a quarter second/i);
	}
});

test('a refused travel step keeps its carried removal and the documented guard restores a personal rule', async t => {
	const record = { agentId: 'a', provider: 'codex', model: 'test-model', reasoningEffort: 'low', goalRevision: 1, currentGoal: 'survive' };
	const sent = [];
	const runtime = new NativeToolRuntime({ reflexBook: new ReflexBook(), bridge: { send: async (type, id, payload) => sent.push({ type, payload }) } });
	t.after(() => runtime.dispose('a', 'test_complete'));
	let calls = 0;
	const run = (name, args) => runtime.execute({ ...record, turnId: 't', callId: String(++calls), tool: normalizeMinecraftToolCall(name, args) }, record);
	runtime.updateObservation(record, { ready: true, world: { dimension: 'minecraft:overworld' }, player: { health: 20 } }, { eventSequence: 1 });
	assert.ok(runtime.reflexList(record).some(row => row.id === 'default-defend' && row.default));
	await assert.rejects(run('do_step', { verb: 'travel_to', target: { yaw: 0, distance: 10 }, why: 'reach shelter',
		after: 'native:unknown', reflexes: [{ id: 'default-defend', remove: true }] }), { code: 'STALE_ACTION' });
	assert.ok(!sent.some(message => message.type === 'action_command'));
	assert.equal(sent.at(-1).type, 'reflex_update');
	assert.ok(!sent.at(-1).payload.rules.some(rule => rule.id === 'default-defend'));
	assert.match(runtime.reflexReport(record), /switched off: default-defend/);
	const listed = await run('reflexes', { reflexes: [] });
	assert.ok(!listed.reflexes.some(row => row.id === 'default-defend'));
	assert.ok(listed.reflexes.some(row => row.id === 'default-retreat' && row.default));
	const example = controlTopic('tool:reflexes').match(/`reflexes\((\{"reflexes":\[\{"id":"guard".*?\]\})\)`/);
	assert.ok(example);
	const args = JSON.parse(example[1]);
	const guard = normalizeMinecraftToolCall('reflexes', args).reflexes[0];
	const original = DEFAULT_REFLEXES.find(rule => rule.id === 'default-defend');
	for (const field of ['kind', 'priority', 'when', 'do']) assert.deepEqual(guard[field], original[field]);
	await run('reflexes', args);
	assert.ok(runtime.reflexList(record).some(row => row.id === guard.id && !row.default && row.lasts === 'dimension'));
});

test('reflex guidance does not limit authoring to rules the defaults miss', async () => {
	const agent = await readFile(new URL('../config/minecraft-agent/AGENTS.md', import.meta.url), 'utf8');
	const skill = await readFile(new URL('../config/minecraft-agent/.codex/skills/minecraft-control/SKILL.md', import.meta.url), 'utf8');
	const survival = controlTopic('survival'), reflexes = controlTopic('tool:reflexes');
	for (const text of [agent, skill, survival, reflexes]) {
		assert.doesNotMatch(text, /Add a rule only for a danger/);
		assert.doesNotMatch(text, /only missing (live-authored reflexes|protection|rules)/);
		assert.doesNotMatch(text, /needs only missing protection/);
	}
	assert.match(agent, /Add rules for any danger they miss \(control topic tool:reflexes\)/);
	assert.match(skill, /Arm live-authored reflexes on the first body call/);
	assert.match(skill, /Keep working rules, and revise failed rules of your own by the same id/);
	assert.match(survival, /Keep working definitions unchanged; add missing protection/);
	assert.match(reflexes, /Author every rule live; no saved or named sets/);
});

test('the always-loaded player instructions stay a few KB: the role, steps, the route, seven rules and reflexes on', async () => {
	const agent = await readFile(new URL('../config/minecraft-agent/AGENTS.md', import.meta.url), 'utf8');
	// Deliberately raised ceiling; never meet it by trimming text a measured round saw.
	assert.ok(Buffer.byteLength(agent) <= 6_450, `AGENTS.md grew to ${Buffer.byteLength(agent)} bytes`);
	for (const rule of [/Surface first: /, /one trip down/, /Caves before digging/, /Go down by stairs \(dig_to's default\), not a straight shaft/, /makes a shield/, /block with the shield facing them/]) assert.match(agent, rule);
	assert.match(agent, /you decide what to do and why, and the body decides how/);
	assert.match(agent, /nothing starts unless you name it/);
	assert.match(agent, /do_step \{verb, target, why, until\?\}/);
	assert.match(agent, /now\.route suggests the usual next step/);
	assert.match(agent, /Finish the goal while staying alive and keeping progress\./);
	assert.match(agent, /verify completion with finish, not actions alone\./);
	for (const rule of ['Batch the work', 'Finish what is in front of you', 'Leave nothing you will need again', 'Reuse before you rebuild', 'Take the shortest safe way, then commit', 'Every move has a destination', 'Be ready before the risk']) {
		assert.ok(agent.includes(rule), rule);
	}
	assert.equal([...agent.matchAll(/^[1-7]\. /gm)].length, 7, 'seven general rules');
	assert.deepEqual(agent.match(/\bdefault-[\w-]+/g).sort(), DEFAULT_REFLEXES.map(rule => rule.id).sort());
});

test('the in-game instructions are model-neutral and name the forks the body stops at', async () => {
	const agent = await readFile(new URL('../config/minecraft-agent/AGENTS.md', import.meta.url), 'utf8');
	const skill = await readFile(new URL('../config/minecraft-agent/.codex/skills/minecraft-control/SKILL.md', import.meta.url), 'utf8');
	const { NATIVE_AGENT_INSTRUCTIONS } = await import('../src/native-minecraft-tools.mjs');
	for (const text of [agent, skill, NATIVE_AGENT_INSTRUCTIONS]) assert.doesNotMatch(text, /\b(claude|codex|gpt|openai|anthropic|opus|sonnet|haiku|gemini)\b/i);
	const lines = agent.split('\n');
	assert.match(lines[2], /^You control one persistent Minecraft player .* You pick every step yourself; nothing starts unless you name it\. /);
	assert.ok(lines.includes('do_step covers most play. Use the low-level tools (act, sequence, startAction, moveTo, mine, control) only for what no verb does: one precise placement or click, a menu, eating or equipping, or a short repair. Read the control topic before an unfamiliar call.'));
	assert.match(agent, /the body stops it \(stuck, or a fork such as low health\)/);
	assert.match(agent, /When the body stopped it, answer its reason: recover, go around, change the way or the step/);
	assert.doesNotMatch(skill, /Runtime and other models choose no gameplay/);
	assert.match(skill, /Other models choose no gameplay; reflexes act for safety, and steps act only inside work you chose\./);
});
