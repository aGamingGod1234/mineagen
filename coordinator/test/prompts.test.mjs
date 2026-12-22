import assert from 'node:assert/strict';
import test from 'node:test';

import { SCRIPT_ACTION_REFERENCE, ARENA_SCRIPT_API_REFERENCE } from '../src/prompts.mjs';
import { ACTION_FIELDS } from '../src/constants.mjs';
import { parseArenaScript } from '../src/arena-script/parser.mjs';
import { ArenaScriptInterpreter } from '../src/arena-script/interpreter.mjs';
import { createInterpreterFacts } from '../src/arena-script/facts.mjs';
import { SCRIPT_BINDINGS, PLAYER_MEMBER_PRIMITIVES } from '../src/arena-script/minecraft-api.mjs';
import { validateAction } from '../src/schema.mjs';

test('native program reference shares the actual language, action contract and examples within its response budget', () => {
	// Well under the 16 KiB tool page.
	assert.ok(Buffer.byteLength(ARENA_SCRIPT_API_REFERENCE) <= 15_735);
	assert.ok(ARENA_SCRIPT_API_REFERENCE.includes(SCRIPT_ACTION_REFERENCE));
	assert.match(ARENA_SCRIPT_API_REFERENCE, /Watcher example/);
	assert.match(ARENA_SCRIPT_API_REFERENCE, /world\.queryMemory/);
	assert.match(ARENA_SCRIPT_API_REFERENCE, /runtime never calls a model/);
	assert.match(ARENA_SCRIPT_API_REFERENCE, /[Bb]ound(?:ed)? background(?::true)? work/);
	assert.match(ARENA_SCRIPT_API_REFERENCE, /Author source live from current facts/);
	assert.doesNotMatch(ARENA_SCRIPT_API_REFERENCE, /Return exactly one JSON object/);
	assert.match(ARENA_SCRIPT_API_REFERENCE, /an unqueued PROGRAM_EXHAUSTED needs another model decision/);
	assert.doesNotMatch(ARENA_SCRIPT_API_REFERENCE, /each PROGRAM_EXHAUSTED costs/);
	assert.match(ARENA_SCRIPT_API_REFERENCE, /larger counts \(16 planks\) stack crafts and take the result once\. CRAFT_PARTIAL gives amount\/reason/);
	assert.match(ARENA_SCRIPT_API_REFERENCE, /A break result naming a faster inventory tool means selectTool to it before the next block/);
});

test('script bindings and the installed tool reference include every shared player action', () => {
	for (const primitive of Object.keys(ACTION_FIELDS)) {
		const member = primitive.replace(/_([a-z])/g, (_match, letter) => letter.toUpperCase());
		assert.equal(PLAYER_MEMBER_PRIMITIVES[member], primitive);
		assert.ok(SCRIPT_ACTION_REFERENCE.includes(`player.${member}(`), primitive);
	}
	assert.match(SCRIPT_ACTION_REFERENCE, /player\.equipItem\(\{ sourceSlot, targetSlot, expectedItemId \}\)/);
	assert.doesNotMatch(SCRIPT_ACTION_REFERENCE, /player\.equipItem\([^)]*minRemainingDurability/);
});

test('every shipped program example compiles and executes its intended branch with schema-valid player commands', () => {
	const examples = [...ARENA_SCRIPT_API_REFERENCE.matchAll(/(?:Multi-tree collection example:|Watcher example[^\n]*)\n([\s\S]*?)(?=\n\nWatcher example|\ntryResult: )/g)].map((match) => match[1]);
	assert.equal(examples.length, 2);
	const base = { player: { x: 0, y: 64, z: 0, health: 20 }, blocks: [{ stableId: 'block-1', blockId: 'minecraft:oak_log', x: 1, y: 64, z: 0, tags: ['#minecraft:logs'] }],
		items: [], entities: [], inventory: { items: [], tagCounts: { '#minecraft:logs': 0 } } };
	const results = [];
	for (const [index, source] of examples.entries()) {
		const vm = new ArenaScriptInterpreter(parseArenaScript(source), SCRIPT_BINDINGS, { parameters: { threatId: '00000000-0000-0000-0000-000000000002' } });
		let observation = structuredClone(base);
		let yielded = vm.start(createInterpreterFacts(observation));
		const dispatched = [];
		for (let steps = 0; yielded.kind === 'command' && steps < 8; steps += 1) {
			const args = yielded.call.primitive === 'wait' ? { durationMs: yielded.call.arguments } : yielded.call.arguments;
			validateAction({ type: yielded.call.primitive, ...args });
			dispatched.push(yielded.call.primitive);
			if (yielded.call.primitive === 'break_block') {
				observation.blocks = [];
				observation.items = [{ stableId: '00000000-0000-0000-0000-000000000001', itemId: 'minecraft:oak_log', count: 8, x: 1, y: 64, z: 0, tags: ['#minecraft:logs'] }];
			} else if (yielded.call.primitive === 'pick_up_item') {
				observation.items = [];
				observation.inventory = { items: [{ itemId: 'minecraft:oak_log', count: 8, slot: 0 }], tagCounts: { '#minecraft:logs': 8 } };
			}
			yielded = vm.resume({ stateToken: yielded.stateToken, state: 'SUCCEEDED', reasonCode: 'DONE' }, createInterpreterFacts(observation));
		}
		if (index === 1) {
			yielded = vm.runWatcher('watcher-0', createInterpreterFacts({ ...observation, player: { ...observation.player, health: 8 } }));
			assert.equal(yielded.call.primitive, 'block_with_shield');
			validateAction({ type: yielded.call.primitive, ...yielded.call.arguments });
			yielded = vm.resume({ stateToken: yielded.stateToken, state: 'SUCCEEDED', reasonCode: 'DONE' }, createInterpreterFacts(observation));
			assert.equal(yielded.kind, 'watcher_decision', 'defense requests reassessment before unrelated work');
		} else {
			assert.deepEqual(dispatched, ['break_block', 'pick_up_item'], 'mine aims itself and stragglers are collected once after the loop');
			assert.equal(yielded.kind, 'finish');
		}
		results.push(yielded.kind);
	}
	assert.deepEqual(results, ['finish', 'watcher_decision']);
});

test('shipped defensive watcher reacts to the agent-chosen visible threat before damage and ignores other entities', () => {
	const source = /Watcher example[^\n]*\n([\s\S]*?)\ntryResult: /.exec(ARENA_SCRIPT_API_REFERENCE)[1];
	const threatId = '00000000-0000-0000-0000-000000000002';
	const vm = new ArenaScriptInterpreter(parseArenaScript(source), SCRIPT_BINDINGS, { parameters: { threatId } });
	const observation = { player: { x: 0, y: 64, z: 0, health: 20 }, blocks: [], items: [], entities: [], inventory: { items: [], tagCounts: {} } };
	let step = vm.start(createInterpreterFacts(observation));
	step = vm.resume({ stateToken: step.stateToken, state: 'SUCCEEDED', reasonCode: 'DONE' }, createInterpreterFacts(observation));
	assert.equal(step.kind, 'idle');
	const entity = { stableId: '00000000-0000-0000-0000-000000000003', type: 'minecraft:skeleton', x: 2, y: 64, z: 0 };
	assert.equal(vm.runWatcher('watcher-0', createInterpreterFacts({ ...observation, entities: [entity] })).kind, 'idle');
	step = vm.runWatcher('watcher-0', createInterpreterFacts({ ...observation, entities: [{ ...entity, stableId: threatId }] }));
	assert.equal(step.call.primitive, 'block_with_shield');
	validateAction({ type: step.call.primitive, ...step.call.arguments });
	assert.deepEqual({ ...step.call.arguments }, { durationMs: 750 });
});

test('collection example mines without lookAt or per-block pickup, collects stragglers once and verifies inventory', () => {
	const source = /Multi-tree collection example:\n([\s\S]*?)\n\nWatcher example/.exec(ARENA_SCRIPT_API_REFERENCE)[1];
	assert.doesNotMatch(source, /lookAt/);
	const observation = { player: { x: 0, y: 64, z: 0, health: 20 },
		blocks: [{ stableId: 'block-1', blockId: 'minecraft:oak_log', x: 1, y: 64, z: 0, tags: ['#minecraft:logs'] }],
		items: [], entities: [], inventory: { items: [], tagCounts: { '#minecraft:logs': 0 } } };
	const done = { state: 'SUCCEEDED', reasonCode: 'DONE' };
	const missing = new ArenaScriptInterpreter(parseArenaScript(source), SCRIPT_BINDINGS);
	assert.equal(missing.start(createInterpreterFacts({ ...observation, blocks: [] })).kind, 'idle');
	const failedMine = new ArenaScriptInterpreter(parseArenaScript(source), SCRIPT_BINDINGS);
	let step = failedMine.start(createInterpreterFacts(observation));
	assert.equal(step.call.primitive, 'break_block', 'mine is the first and only per-block action');
	assert.deepEqual({ ...step.call.arguments }, { x: 1, y: 64, z: 0, timeoutMs: 30000 });
	step = failedMine.resume({ stateToken: step.stateToken, state: 'FAILED', reasonCode: 'TARGET_NOT_VISIBLE' }, createInterpreterFacts(observation));
	assert.equal(step.kind, 'idle', 'a failed mine requests reassessment without further actions');
	const inventory = { items: [{ itemId: 'minecraft:oak_log', count: 8, slot: 0 }], tagCounts: { '#minecraft:logs': 8 } };
	const collected = new ArenaScriptInterpreter(parseArenaScript(source), SCRIPT_BINDINGS);
	step = collected.start(createInterpreterFacts(observation));
	step = collected.resume({ stateToken: step.stateToken, state: 'SUCCEEDED', reasonCode: 'BLOCK_BROKEN' }, createInterpreterFacts({ ...observation, blocks: [], inventory }));
	assert.equal(step.kind, 'finish', 'automatic collection ends the loop without targeting a vanished drop');
	const straggler = new ArenaScriptInterpreter(parseArenaScript(source), SCRIPT_BINDINGS);
	const drop = { stableId: '00000000-0000-0000-0000-000000000001', itemId: 'minecraft:oak_log', count: 1, x: 3, y: 64, z: 0, tags: ['#minecraft:logs'] };
	step = straggler.start(createInterpreterFacts(observation));
	step = straggler.resume({ stateToken: step.stateToken, state: 'SUCCEEDED', reasonCode: 'BLOCK_BROKEN' }, createInterpreterFacts({ ...observation, blocks: [], items: [drop] }));
	assert.equal(step.call.primitive, 'pick_up_item', 'a drop that was not collected is picked up once the loop ends');
	assert.equal(step.call.arguments.targetSelector, drop.stableId);
	step = straggler.resume({ stateToken: step.stateToken, ...done }, createInterpreterFacts({ ...observation, blocks: [], inventory }));
	assert.equal(step.kind, 'finish');
});

test('program reference tells agents to collect observed drops and never pause for routine reassessment', () => {
	assert.match(ARENA_SCRIPT_API_REFERENCE, /player\.pickUpItem/);
	assert.match(ARENA_SCRIPT_API_REFERENCE, /Do not use program\.checkpoint for routine reassessment/);
	assert.doesNotMatch(ARENA_SCRIPT_API_REFERENCE, /checkpoint for a new plan/);
	assert.match(ARENA_SCRIPT_API_REFERENCE, /player\.control\(\{ forward, strafe, jump, sneak, sprint, attack, use, yaw, pitch, selectedSlot, hand, ticks \}\)/);
	assert.match(ARENA_SCRIPT_API_REFERENCE, /Await each frame before another body action/);
	assert.match(ARENA_SCRIPT_API_REFERENCE, /player\.equipItem\(\{ sourceSlot, targetSlot, expectedItemId \}\)/);
	assert.match(ARENA_SCRIPT_API_REFERENCE, /start bounded background:true runProgram/);
	assert.match(ARENA_SCRIPT_API_REFERENCE, /paginate nextOffset/);
	assert.match(ARENA_SCRIPT_API_REFERENCE, /Author source live from current facts/);
	assert.match(ARENA_SCRIPT_API_REFERENCE, /current facts/);
	assert.match(ARENA_SCRIPT_API_REFERENCE, /ArenaScript can't call it/);
	assert.match(ARENA_SCRIPT_API_REFERENCE, /inspect owns entityType\/recipe filters/);
	assert.match(ARENA_SCRIPT_API_REFERENCE, /no named or saved programs/);
	assert.match(ARENA_SCRIPT_API_REFERENCE, /player\.state\(\)\.velocity\/\.heard\/\.heardLava and world\.state\(\)\.landmarks/);
	assert.match(ARENA_SCRIPT_API_REFERENCE, /observationIntervalMs:100\.\.5000/);
	assert.match(ARENA_SCRIPT_API_REFERENCE, /program\.parameters\(\)/);
	assert.match(ARENA_SCRIPT_API_REFERENCE, /Bulk work is one program: program\.repeatUntil/);
	assert.match(ARENA_SCRIPT_API_REFERENCE, /player\.mine turns to a visible part/);
	assert.match(ARENA_SCRIPT_API_REFERENCE, /Nearby drops collect during mining/);
	// Preparation and travel are stated as facts and tradeoffs; the planner chooses what to gather and where to go.
	assert.doesNotMatch(ARENA_SCRIPT_API_REFERENCE, /Prepare for the whole trip|Gather accessible ore|Choose and verify travel equipment|Give moveTo\/navigateTo the far target|Reassess at|Check each movement receipt/);
	assert.doesNotMatch(ARENA_SCRIPT_API_REFERENCE, /runProgram accepts noteKey[^\n]*entityType/);
});

test('program reference states the language rules, respawn, crafting and retry facts', () => {
	assert.match(ARENA_SCRIPT_API_REFERENCE, /exactly one.*onUnhandledAttention/i);
	assert.match(ARENA_SCRIPT_API_REFERENCE, /continue_and_notify.*continue for routine movement\/action observations/i);
	assert.match(ARENA_SCRIPT_API_REFERENCE, /pause_and_notify.*pause when unexpected attention must halt/i);
	assert.match(ARENA_SCRIPT_API_REFERENCE, /observed facts only/i);
	assert.match(ARENA_SCRIPT_API_REFERENCE, /player\.navigateTo\(\{ x, y, z, tolerance, sprint, timeoutMs \}\)/);
	assert.match(ARENA_SCRIPT_API_REFERENCE, /do not navigate to floating item coordinates/i);
	assert.match(ARENA_SCRIPT_API_REFERENCE, /multi-tree collection example/i);
	assert.match(ARENA_SCRIPT_API_REFERENCE, /watcher example/i);
	assert.match(ARENA_SCRIPT_API_REFERENCE, /no ambient Math/i);
	assert.match(ARENA_SCRIPT_API_REFERENCE, /bracket.*computed.*optional access/i);
	assert.match(ARENA_SCRIPT_API_REFERENCE, /Iterate observed or literal immutable arrays with for-of/i);
	assert.match(ARENA_SCRIPT_API_REFERENCE, /128 iterations and 1024 operations per resume/i);
	assert.match(ARENA_SCRIPT_API_REFERENCE, /world\.nearest\(candidates\) by distance/i);
	assert.match(ARENA_SCRIPT_API_REFERENCE, /\+ joins strings with strings, finite numbers, booleans or null/i);
	assert.match(ARENA_SCRIPT_API_REFERENCE, /A fact the sample lacks .* reads null/i);
	assert.match(ARENA_SCRIPT_API_REFERENCE, /coordinate-free player\.respawn\(\)/i);
	assert.match(ARENA_SCRIPT_API_REFERENCE, /valid only while the authoritative player facts report dead/i);
	assert.match(ARENA_SCRIPT_API_REFERENCE, /respawnDimensionId.*respawnX.*respawnY.*respawnZ.*respawnYaw.*respawnPitch.*respawnForced.*gameMode/s);
	assert.match(ARENA_SCRIPT_API_REFERENCE, /never invent.*respawn/i);
	assert.match(ARENA_SCRIPT_API_REFERENCE, /craft with exact registered recipe\/tool ids/i);
	assert.match(ARENA_SCRIPT_API_REFERENCE, /craft.*count is minimum output.*stack crafts and take the result once/i);
	assert.match(ARENA_SCRIPT_API_REFERENCE, /never repeat an action signature after deterministic failure/i);
	assert.match(ARENA_SCRIPT_API_REFERENCE, /acknowledge briefly.*first concrete world action.*same program/i);
	assert.match(ARENA_SCRIPT_API_REFERENCE, /never replace a physical goal with.*chat-only/i);
});
