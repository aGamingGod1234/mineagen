import { leavingPortal } from '../src/portal-readiness.mjs';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';
import { agentInstructions, KIT_RULE } from '../src/minecraft-agent-workspace.mjs';
import { LiveTaskViews } from '../src/live-task-view.mjs';
import { normalizeMinecraftToolCall } from '../src/native-minecraft-tools.mjs';
import { NativeToolRuntime } from '../src/native-tool-runtime.mjs';
import { emptyKnown, evaluatePlanCheck } from '../src/plan-checks.mjs';
import { crossingPlan, portalNextStage, PORTAL_ENTRY_NEXT, ROUTE_BYTES, portalEntryPrep, routeLine } from '../src/skill-fits.mjs';
import { describeSwitches, getSwitch, PREP_RULES, resolveSwitches } from '../src/switches.mjs';

// portal.door (default off): with the door on, the bot crosses with the food it carries; full iron and the shield stay
// required, and the kit check lets go after one failed errand. prep.rulesOff turns the preparation rules off as a group.

const DOOR = { MINEAGEN_PORTAL_DOOR: 'on' };
const DOOR_NO_PREP = { MINEAGEN_PORTAL_DOOR: 'on', MINEAGEN_PREP_RULES_OFF: 'on' };
const item = (id, count = 1, slot) => ({ itemId: `minecraft:${id}`, count, ...(slot === undefined ? {} : { slot }) });
const KIT = Object.entries({ head: 'iron_helmet', chest: 'iron_chestplate', legs: 'iron_leggings', feet: 'iron_boots', offhand: 'shield' })
	.map(([slot, id]) => item(id, 1, slot));
const cow = (n, distance = 8) => ({ stableId: `cow-${n}`, type: 'minecraft:cow', distance, alive: true, x: distance, y: 64, z: n });
const sample = (items, { entities = [], y = 64, skyOpen } = {}) => ({ ready: true, observedAtEpochMs: 1000,
	world: { worldId: 'w', dimension: 'minecraft:overworld' }, position: { x: 0, y, z: 0 }, player: { health: 20, foodLevel: 20, ...(skyOpen === undefined ? {} : { skyOpen }) },
	inventory: { items }, entities });
const litFrame = (y = 60) => { const known = emptyKnown(); known.frames.push({ dimension: 'minecraft:overworld', x: 0, y, z: 0, axis: 'x', obsidian: 10, needed: 10, lit: true }); return known; };
const visited = () => { const known = emptyKnown(); known.visitedDimensions.push('minecraft:the_nether'); return known; };
const route = (o, { known = litFrame(), environment = DOOR, ...rest } = {}) => routeLine({ observation: o, known, evaluate: evaluatePlanCheck, environment, ...rest });
const enters = text => text.startsWith(`usual next step: ${PORTAL_ENTRY_NEXT}`);

test('at a lit portal the door crosses with the food carried, where main sends the bot back out', () => {
	// Full iron, a shield, 5 cooked mutton (63 points); without the door the route asks for 256 points before the portal.
	const kit = [...KIT, item('iron_pickaxe'), item('iron_sword'), item('cooked_mutton', 5), item('oak_log', 15)];
	assert.match(route(sample(kit), { environment: {} }), /before entering the portal \(food 63\/256/);
	const door = route(sample(kit));
	assert.ok(enters(door), door);
	assert.match(door, /offhand shield, full iron or better; cross with the food carried, no quota, no hunt/);
	// A herd in view is no reason to leave while food is carried.
	assert.ok(enters(route(sample(kit, { entities: [cow(1), cow(2)] }))));
	// And no wood errand at the frame either.
	const noWood = [...KIT, item('iron_pickaxe'), item('cooked_beef', 17)];
	assert.match(route(sample(noWood), { environment: {} }), /obtain log count 15 before entering the portal/);
	assert.ok(enters(route(sample(noWood))));
});

test('with no food at all, one try at the animals in view; nothing in view or a failed try crosses', () => {
	const bare = [...KIT, item('iron_pickaxe'), item('cobblestone', 20), item('oak_log', 4)];
	assert.match(route(sample(bare, { entities: [cow(1), cow(2), { ...cow(3), type: 'minecraft:pig' }] })),
		/^usual next step: obtain cooked_beef count 2 using a furnace, taking only the cow in view, before entering the portal \(no food held: one try/);
	assert.ok(enters(route(sample(bare))), 'nothing in view: no search');
	assert.ok(enters(route(sample(bare, { entities: [cow(1)] }), { foodHandedBack: true })), 'the one try failed: cross');
	// Far and unseen animals are not in view.
	assert.ok(enters(route(sample(bare, { entities: [cow(1, 100), { ...cow(2), visible: false }] }))));
});

test('raw meat carried is cooked at the portal when a furnace is at hand, never hunted for', () => {
	const raw = [...KIT, item('iron_pickaxe'), item('beef', 3), item('cobblestone', 20), item('oak_log', 3)];
	assert.match(route(sample(raw)), /^usual next step: obtain cooked_beef count 3 using a furnace before entering the portal \(3 raw beef held: cook it here, no hunt/);
	assert.ok(enters(route(sample(raw), { foodHandedBack: true })), 'a failed cook lets go');
	assert.ok(enters(route(sample([...KIT, item('beef', 3), item('oak_log', 3)]))), 'no furnace and no stone: straight in');
});

test('a surface bot with a lit portal known down a mine and food carried is sent to it', () => {
	const kit = [...KIT, item('iron_pickaxe'), item('cooked_beef', 4)];
	assert.ok(enters(route(sample(kit), { known: litFrame(-54) })));
});

test('after a death past the portal the re-kit asks for armour and tools, not a food stock', () => {
	const after = route(sample([item('wooden_pickaxe')]), { known: visited(), diedSincePortal: true });
	assert.doesNotMatch(after, /food 0\/128/);
	assert.match(route(sample([item('wooden_pickaxe')]), { known: visited(), diedSincePortal: true, environment: {} }), /food 0\/128 points .*re-kit after a death/);
});

test('door with the preparation rules off names no kit, only the food rule', () => {
	const text = route(sample([item('iron_pickaxe'), item('cooked_beef', 2)]), { environment: DOOR_NO_PREP });
	assert.ok(enters(text), text);
	assert.match(text, /cross with the food carried, no quota, no hunt\)$/);
	assert.doesNotMatch(text, /full iron/);
});

test('every door line fits the route budget unclipped', () => {
	const lines = [
		route(sample([...KIT, item('cooked_beef', 2)])),
		route(sample([...KIT], { entities: [{ ...cow(1), type: 'minecraft:chicken' }] })),
		route(sample([...KIT, item('porkchop', 3), item('furnace'), item('coal', 2)])),
		route(sample([item('cooked_beef', 2)]), { environment: DOOR_NO_PREP }),
	];
	for (const text of lines) assert.ok(Buffer.byteLength(text) <= ROUTE_BYTES && !text.endsWith('…'), text);
});

test('the lit-portal hint follows the switches', () => {
	const saved = { door: process.env.MINEAGEN_PORTAL_DOOR, prep: process.env.MINEAGEN_PREP_RULES_OFF };
	try {
		delete process.env.MINEAGEN_PORTAL_DOOR; delete process.env.MINEAGEN_PREP_RULES_OFF;
		assert.match(portalEntryPrep(), /16 cooked food or 128 food points before crossing$/);
		process.env.MINEAGEN_PORTAL_DOOR = 'on';
		assert.match(portalEntryPrep(), /offhand shield, full iron or better; cross with the food carried, no quota, no hunt$/);
		process.env.MINEAGEN_PREP_RULES_OFF = 'on';
		assert.match(portalEntryPrep(), /; cross with the food carried, no quota, no hunt$/);
	} finally {
		for (const [key, value] of [['MINEAGEN_PORTAL_DOOR', saved.door], ['MINEAGEN_PREP_RULES_OFF', saved.prep]]) {
			if (value === undefined) delete process.env[key]; else process.env[key] = value;
		}
	}
});

test('prep.rulesOff turns the five preparation rules off together and leaves the rest', () => {
	assert.equal(getSwitch('portal.door', {}).value, false);
	assert.equal(getSwitch('prep.rulesOff', {}).value, false);
	for (const name of PREP_RULES) {
		assert.equal(getSwitch(name, {}).value, true, name);
		assert.deepEqual({ ...getSwitch(name, { MINEAGEN_PREP_RULES_OFF: 'on' }) }, { value: false, source: 'env' }, name);
	}
	assert.equal(getSwitch('kit.habit', { MINEAGEN_PREP_RULES_OFF: 'on' }).value, true);
	const { line } = describeSwitches(resolveSwitches({ MINEAGEN_PREP_RULES_OFF: 'on' }, { sides: ['coordinator'] }));
	assert.match(line, / stock\.foodFloor=off@env /);
	assert.match(line, / kit\.ironTripArmour=off@env /);
	assert.match(line, / prep\.rulesOff=on@env/);
});

test('the in-game instructions swap the kit sentence per arm, and refuse a changed file', () => {
	const text = readFileSync(new URL('../config/minecraft-agent/AGENTS.md', import.meta.url), 'utf8');
	assert.equal(agentInstructions(text, {}), text);
	assert.ok(text.includes(KIT_RULE), 'the file asks for the same list as the code');
	const door = agentInstructions(text, DOOR);
	assert.doesNotMatch(door, /16–32 cooked food|128 prepared food points/);
	assert.match(door, /wear an iron-or-better helmet, chestplate, leggings and boots and equip a shield in the off hand, then cross with the food you carry/);
	assert.match(door, /Never leave a lit portal to hunt\./);
	assert.match(door, /eat carried food or get nearby food, then resume\./);
	const strict = agentInstructions(text, STRICT);
	for (const old of [door, strict]) {
		assert.doesNotMatch(old, /say once what is missing|26 iron/);
		assert.match(old, /Casting tools and armour take 35 iron with the shield\. .*Follow kit preparation returned by the portal walk\./);
	}
	assert.match(strict, /helmet, chestplate, leggings and boots, equip a shield in the off hand, and stock/);
	const off = agentInstructions(text, { MINEAGEN_PREP_RULES_OFF: 'on' });
	assert.doesNotMatch(off, /Before entering the Nether|say once what is missing|26 iron/);
	assert.match(off, /Carry a sword and cover blocks\./);
	const both = agentInstructions(text, DOOR_NO_PREP);
	assert.match(both, /At a lit portal, cross with the food you carry/);
	assert.doesNotMatch(both, /helmet, chestplate|say once what is missing/);
	assert.throws(() => agentInstructions(text.replace('Stock cooked food', 'Carry meals'), DOOR), /no longer holds/);
});

// The runtime gates, with the door read from the process environment as in a game.
const record = { agentId: 'door', provider: 'codex', model: 'gpt-6.1-sol', reasoningEffort: 'low', goalRevision: 1 };
const PORTAL = { dimension: 'minecraft:overworld', x: 104, y: 64, z: 695, lit: true };
const portalView = items => ({ ready: true, observedAtEpochMs: Date.now(), world: { worldId: 'w', dimension: 'minecraft:overworld' },
	player: { x: 110.5, y: 64, z: 695.5, health: 20, foodLevel: 20, skyOpen: true, onGround: true }, position: { x: 110.5, y: 64, z: 695.5 },
	inventory: { selectedSlot: 0, items }, blocks: [], items: [], entities: [], sighted: { portalFrames: [PORTAL] } });
const atPortal = portalView;
const walk = () => normalizeMinecraftToolCall('do_step', { verb: 'travel_to', target: { x: 104.5, y: 64, z: 695.5, tolerance: 1 }, why: 'use the lit portal' });

async function harness(t, { environment, items, stock = () => null, frames = [PORTAL], player = {}, onCommand = null, look = () => {} }) {
	const atPortal = rows => { const o = portalView(rows); return { ...o, player: { ...o.player, ...player }, sighted: { portalFrames: frames } }; };
	const saved = Object.fromEntries(['MINEAGEN_READY_CROSSING', 'MINEAGEN_PORTAL_DOOR', 'MINEAGEN_PREP_RULES_OFF'].map(key => [key, process.env[key]]));
	const put = values => { for (const [key, value] of Object.entries(values)) { if (value === undefined) delete process.env[key]; else process.env[key] = value; } };
	put({ MINEAGEN_READY_CROSSING: undefined, MINEAGEN_PORTAL_DOOR: undefined, MINEAGEN_PREP_RULES_OFF: undefined, ...environment });
	const commands = [], traces = [];
	let runtime, n = 0;
	runtime = new NativeToolRuntime({ registry: { get: () => record }, portalStock: stock,
		trace: (event, fields) => traces.push({ event, ...fields }),
		bridge: { send: async (type, agentId, payload) => {
			commands.push({ type, payload });
			if (type === 'action_command' && onCommand?.(payload)) {
				setTimeout(() => runtime.onActionResult(record, { actionId: payload.actionId, goalRevision: record.goalRevision, state: 'SUCCEEDED', reasonCode: 'EQUIPPED', executionStarted: true, physicalAttempted: true }), 5);
				return;
			}
			// The walk to the portal arrives; every errand step finds no way on.
			const arrives = payload.actionType === 'travel_to' && Number.isFinite(payload.arguments?.x);
			if (type === 'action_command') setTimeout(() => runtime.onActionResult(record, { actionId: payload.actionId, goalRevision: record.goalRevision,
				state: arrives ? 'SUCCEEDED' : 'FAILED', reasonCode: arrives ? 'ARRIVED' : 'NO_ROUTE', executionStarted: true, physicalAttempted: true }), 1);
		} },
		requestObservation: async () => (look(), { observation: atPortal(structuredClone(items)), eventSequence: ++n + 1 }) });
	runtime.updateObservation(record, atPortal(structuredClone(items)), { eventSequence: ++n + 1 });
	t.after(async () => { await runtime.dispose(record.agentId, 'test_complete'); put(saved); });
	let call = 0;
	const step = async tool => {
		const result = await runtime.execute({ agentId: record.agentId, goalRevision: record.goalRevision, turnId: `t${++call}`, callId: `c${call}`, tool, extendLease: () => {} }, record);
		if (result?.state === 'RUNNING' && result.actionId) {
			await new Promise(resolve => setImmediate(resolve));
			return runtime.execute({ agentId: record.agentId, goalRevision: record.goalRevision, turnId: `s${call}`, callId: `s${call}`, tool: { kind: 'action_status', actionId: result.actionId } }, record);
		}
		return result;
	};
	const walksIn = () => commands.filter(row => row.type === 'action_command' && row.payload.actionType === 'travel_to'
		&& Math.abs(row.payload.arguments?.x - PORTAL.x) <= 3 && Math.abs(row.payload.arguments?.z - PORTAL.z) <= 3).length;
	const actions = () => commands.filter(row => row.type === 'action_command').map(row => row.payload.actionType);
	const start = tool => runtime.execute({ agentId: record.agentId, goalRevision: record.goalRevision, turnId: `t${++call}`, callId: `c${call}`, tool, extendLease: () => {} }, record);
	const see = (player = {}) => { const o = atPortal(structuredClone(items)); runtime.updateObservation(record, { ...o, player: { ...o.player, ...player } }, { eventSequence: ++n + 1 }); };
	return { step, start, see, traces, walksIn, actions };
}

test('the kit check at the frame asks for no food with the door on', async t => {
	const items = [...KIT, item('iron_sword', 1, 0), item('cooked_beef', 2, 1)];
	const main = await harness(t, { environment: { MINEAGEN_READY_CROSSING: 'off' }, items });
	assert.match((await main.step(walk())).stockedFirst, /^Nether kit first: obtain/);
	assert.equal(main.walksIn(), 0);
	const door = await harness(t, { environment: DOOR, items });
	await door.step(walk());
	assert.equal(door.walksIn(), 1);
});

test('the kit check lets go after one failed iron errand with the door on, two on main', async t => {
	const items = [...KIT.filter(piece => piece.slot !== 'chest'), item('iron_sword', 1, 0), item('cooked_beef', 20, 1)];
	const main = await harness(t, { environment: { MINEAGEN_READY_CROSSING: 'off' }, items });
	for (let i = 0; i < 2; i++) assert.match((await main.step(walk())).stockedFirst, /^Nether kit first: obtain 1 iron_chestplate/);
	const door = await harness(t, { environment: DOOR, items });
	assert.match((await door.step(walk())).stockedFirst, /^Nether kit first: obtain 1 iron_chestplate/);
	await door.step(walk());
	assert.equal(door.walksIn(), 1);
	assert.equal(door.traces.some(row => row.event === 'native_nether_kit_shortage_release'), true);
});

test('the portal gate turns one walk per life for the door\'s food try, then lets the bot in', async t => {
	const line = 'usual next step: obtain cooked_beef count 2 using a furnace, taking only the cow in view, before entering the portal (no food held: one try at the animals in view, then cross)';
	const stock = () => ({ line, item: 'cooked_beef', count: 2, portals: [PORTAL], worldId: 'w', deaths: 0, floor: null });
	const door = await harness(t, { environment: DOOR, items: [...KIT, item('iron_sword', 1, 0)], stock });
	assert.match((await door.step(walk())).stockedFirst, /^Stock first at the portal: obtain cooked_beef count 2 /);
	await door.step(walk());
	assert.equal(door.walksIn(), 1);
	assert.equal(door.traces.filter(row => row.event === 'native_portal_stock_turned').length, 1);
});

const READY = {};
const STRICT = { MINEAGEN_READY_CROSSING: 'off' };
const gear = [item('stone_pickaxe', 1, 0), item('stone_sword', 1, 1), item('cobblestone', 32, 2)];
const full = [...KIT, ...gear, item('cooked_porkchop', 4, 3)];
const core = [...KIT.filter(p => !['feet', 'head'].includes(p.slot)), ...gear, item('cooked_beef', 10, 3)];

for (const [name, items] of [['full armour with four meals', full], ['chest and legs with ten steaks', core]]) {
	test(`ready crossing keeps the portal walk with ${name}, including a second stock check`, async t => {
		const stock = () => ({ line: 'stock', item: 'cooked_beef', count: 20, portals: [PORTAL], worldId: 'w', deaths: 0, floor: 256 });
		const base = await harness(t, { environment: STRICT, items, stock });
		assert.match((await base.step(walk())).stockedFirst, /Nether kit first/);
		assert.equal(base.walksIn(), 0);
		const enabled = await harness(t, { environment: READY, items, stock });
		assert.match(portalNextStage(), /check the approach/i);
		await enabled.step(walk());
		assert.equal(enabled.walksIn(), 1);
		assert.equal(enabled.traces.filter(row => row.event === 'native_portal_ready').length, 1);
		const text = route(atPortal(items), { environment: READY });
		assert.ok(enters(text) && Buffer.byteLength(text) <= ROUTE_BYTES);
		assert.doesNotMatch(text, /full iron|16 cooked|obtain/);
		assert.match(route(atPortal(items), { known: visited(), environment: READY }), /kit ready/);
	});
}

test('ready crossing keeps a reachable bed and does not change other preparation experiments', () => {
	assert.match(route(atPortal([...full, item('red_bed')]), { environment: READY }), /place_block red_bed/);
	for (const environment of [STRICT, { ...READY, ...DOOR }, { ...READY, MINEAGEN_PREP_RULES_OFF: 'on' }, { ...READY, MINEAGEN_NETHER_KIT: 'off' }])
		assert.equal(crossingPlan(atPortal(full), environment), null);
	const original = readFileSync(new URL('../config/minecraft-agent/AGENTS.md', import.meta.url), 'utf8');
	const instructions = agentInstructions(original, READY);
	assert.match(instructions, /Stock cooked food before mining/);
	assert.match(agentInstructions(original, STRICT), /128 prepared food points/);
	assert.doesNotMatch(instructions, /128 prepared/);
	assert.ok(Buffer.byteLength(instructions) <= 6450);
});

test('the nearby portal exception needs real protection, tools, cover, prepared food and safe footing', () => {
	for (const slot of ['chest', 'legs', 'offhand', 0, 1, 2, 3]) {
		assert.equal(crossingPlan(atPortal(core.filter(i => i.slot !== slot)), READY).ready, false, String(slot));
	}
	for (const player of [{ health: 17 }, { foodLevel: 17 }, { onGround: false }, { inLava: true }, { recentDamage: {} },
		{ incomingProjectiles: [{}] }, { threats: [{ targeting: true }] }, { threats: [{ signals: ['ranged_aiming'] }] }]) {
		const o = atPortal(full);
		Object.assign(o.player, player);
		assert.match(route(o, { environment: READY }), /take cover/);
	}
	for (const items of [[...full.slice(0, -1), item('cooked_beef', 3)], [...core.slice(0, -1), item('cooked_beef', 8)],
		[...full.slice(0, -1), item('beef', 64)], full.map(i => i.slot === 'offhand' ? { ...i, damage: 334, maxDamage: 336 } : i)])
		assert.equal(crossingPlan(atPortal(items), READY).ready, false);
});

test('a failed food hunt with no animal left in view does not keep the bot at the portal', () => {
	const short = [...full.slice(0, -1), item('cooked_beef', 3)];
	assert.match(route(atPortal(short), { environment: READY }), /obtain cooked_beef count 9/);
	assert.ok(enters(route(atPortal(short), { environment: READY, foodHandedBack: true })));
	assert.match(route({ ...atPortal(short), entities: [cow(1)] }, { environment: READY, foodHandedBack: true }), /obtain cooked_beef/);
});

test('a hungry bot with nothing to eat gets food at the portal instead of a wait that cannot end', () => {
	const bare = full.slice(0, -1), hungry = (items, player = {}, more = {}) => {
		const o = { ...atPortal(items), ...more };
		Object.assign(o.player, { foodLevel: 12 }, player);
		return o;
	};
	for (const player of [{}, { health: 11 }]) {
		assert.match(route(hungry(bare, player), { environment: READY }), /obtain cooked_\w+ count \d+ before crossing/);
		// The hunt failed and no animal is in view: the ordinary route takes over, as before the exception.
		assert.equal(route(hungry(bare, player), { environment: READY, foodHandedBack: true }), route(hungry(bare, player), { environment: STRICT, foodHandedBack: true }));
		assert.match(route(hungry(bare, player, { entities: [cow(1)] }), { environment: READY, foodHandedBack: true }), /obtain cooked_beef/);
	}
	assert.match(route(hungry(full), { environment: READY }), /take cover, recover/, 'food in hand is eaten first');
	assert.match(route(hungry(bare, { threats: [{ targeting: true }] }), { environment: READY }), /take cover/, 'danger still comes first');
	const chicken = [...bare, { itemId: 'minecraft:chicken', count: 6 }];
	for (const foodLevel of [14, 17]) assert.match(route(hungry(chicken, { foodLevel }), { environment: READY }), /obtain cooked_chicken count \d+ before crossing/, 'raw chicken is not eaten at this hunger');
	assert.match(route(hungry(chicken, { foodLevel: 13 }), { environment: READY }), /take cover, recover/, 'below 14 it is');
});

test('a hungry bot whose food all lies in the main inventory is told to move it into reach, not to wait', () => {
	const at = (food, player = {}) => {
		const o = atPortal([...full.slice(0, -1), ...food]);
		Object.assign(o.player, { foodLevel: 17 }, player);
		return o;
	};
	const steak = slot => item('cooked_beef', 9, slot);
	assert.match(route(at([steak(20)]), { environment: READY }), /select_tool sourceSlot:20 hotbarSlot:\d expectedItemId:minecraft:cooked_beef/);
	assert.match(crossingPlan(at([steak(20)]), READY).next, /^select_tool sourceSlot:20/, 'the portal plan names the same step');
	assert.match(route(at([steak(20), steak(8)]), { environment: READY }), /take cover, recover/, 'food in the hotbar is eaten where it is');
	assert.match(route(at([steak(20)], { threats: [{ targeting: true }] }), { environment: READY }), /take cover/, 'danger still comes first');
	assert.ok(enters(route(at([steak(20)], { foodLevel: 20 }), { environment: READY })), 'a full bot does not stop to sort its bag');
});

test('a piece whose obtain failed this life no longer holds the bot at the portal', async () => {
	for (const [slot, id] of [['offhand', 'shield'], ['chest', 'iron_chestplate'], ['legs', 'iron_leggings'], [0, 'stone_pickaxe'], [1, 'stone_sword']]) {
		const o = atPortal(full.filter(i => i.slot !== slot)), kitHandedBack = new Set([`minecraft:${id}`]);
		assert.match(route(o, { environment: READY }), new RegExp(`obtain ${id}`));
		const text = route(o, { environment: READY, kitHandedBack });
		assert.equal(text, route(o, { environment: STRICT, kitHandedBack }), id);
		assert.doesNotMatch(text, new RegExp(`obtain ${id}`));
	}
	// The failed obtain itself is what gives the piece up.
	const v = new LiveTaskViews({ environment: READY }), record = { agentId: 'a', goalRevision: 1, currentGoal: 'beat the game', currentGoalSpec: { predicate: { type: 'entity_killed_by_agent', entityType: 'minecraft:ender_dragon' } } };
	await v.observe(record, atPortal(full.filter(i => i.slot !== 'offhand')));
	assert.match(v.continuity(record).route, /obtain shield/);
	v.noteFoodHandback(record, { kind: 'obtain', arguments: { item: 'shield' } }, { state: 'FAILED', reasonCode: 'NO_SOURCE', item: 'shield' });
	assert.doesNotMatch(v.continuity(record).route, /obtain shield/);
});

test('a worn tool is replaced by asking for one more than obtain still counts', () => {
	const worn = (id, slot, maxDamage) => ({ ...item(id, 1, slot), damage: maxDamage - 10, maxDamage });
	for (const [slot, row, next] of [[0, worn('stone_pickaxe', 0, 131), 'obtain stone_pickaxe count 2'],
		[1, worn('stone_sword', 1, 131), 'obtain stone_sword count 2'], ['offhand', worn('shield', 'offhand', 336), 'obtain shield count 2']]) {
		const items = full.map(i => i.slot === slot ? row : i);
		assert.equal(crossingPlan(atPortal(items), READY).next, next);
	}
	assert.equal(crossingPlan(atPortal(full.filter(i => i.slot !== 0)), READY).next, 'obtain stone_pickaxe');
});

test('old, distant and other-world portals do not relax preparation', () => {
	for (const section of ['world', 'sighted', 'inventory', 'position', 'player'])
		assert.equal(crossingPlan({ ...atPortal(full), continuity: { rememberedSections: [section] } }, READY), null);
	for (const change of [{ position: { x: 104, y: 80, z: 695 } }, { world: { dimension: 'minecraft:the_nether' } },
		{ sighted: { portalFrames: [{ ...PORTAL, lit: false }] } }])
		assert.equal(crossingPlan({ ...atPortal(full), ...change }, READY), null);
	assert.equal(crossingPlan(atPortal(full), READY).targets({ x: 800, y: 64, z: 695 }), false);
});

test('a short step out of the frame is not a portal entry or a supply run', t => {
	const old = process.env.MINEAGEN_READY_CROSSING;
	t.after(() => { if (old === undefined) delete process.env.MINEAGEN_READY_CROSSING; else process.env.MINEAGEN_READY_CROSSING = old; });
	process.env.MINEAGEN_READY_CROSSING = 'on';
	const o = atPortal([]);
	o.blocks = [{ x: 110, y: 64, z: 695, blockId: 'minecraft:nether_portal', state: { axis: 'x' } }];
	const move = z => ({ actionType: 'move_to', arguments: { x: 110, y: 64, z } });
	assert.ok(leavingPortal(o, [move(694), move(693)]));
	for (const moves of [[move(695)], [move(694), move(696)], [move(677)], [move(694), { actionType: 'travel_to' }]])
		assert.equal(leavingPortal(o, moves), false);
	o.position.z = 696;
	assert.equal(leavingPortal(o, [move(694)]), false);
});

test('a partial or absent bag cannot waive portal preparation', () => {
	for (const inventory of [undefined, {}, { items: full, partial: true }, { items: full, truncated: true }, { items: full, complete: false }]) {
		assert.equal(crossingPlan({ ...atPortal(full), inventory }, READY), null);
	}
	assert.equal(crossingPlan({ ...atPortal(full), resultCoverage: {} }, READY), null);
	assert.equal(crossingPlan(atPortal(full), READY).ready, true);
});

for (const [name, items] of [['full', full], ['core', core]]) {
	test(`an unambiguous lit opening on this floor works without a height, with ${name} kit`, async t => {
		const door = await harness(t, { environment: READY, items });
		const move = normalizeMinecraftToolCall('do_step', { verb: 'travel_to', target: { x: 104.5, z: 695.5, tolerance: 1 }, why: 'Enter this portal.' });
		await door.step(move);
		assert.equal(door.walksIn(), 1);
		assert.equal(door.traces.filter(r => r.event === 'native_portal_ready').length, 1);
	});
}

test('a missing height applies only to the current floor and a visible opening, not its surroundings', () => {
	const o = atPortal(core), target = { x: 104.5, z: 695.5 };
	const frame = { ...PORTAL, axis: 'x', interior: [2, 3] };
	const matches = (portalFrames, to = target) => crossingPlan({ ...o, sighted: { portalFrames } }, READY)?.targets(to) ?? false;
	assert.equal(matches([frame]), true);
	assert.equal(matches([frame], { ...target, x: 105.5 }), true);
	assert.equal(matches([frame], { ...target, x: 106.5 }), false);
	assert.equal(matches([frame], { ...target, z: 696.5 }), false);
	assert.equal(matches([{ ...frame, axis: 'z' }], { ...target, z: 696.5 }), true);
	assert.equal(matches([frame], { ...target, y: 80 }), false);
	assert.equal(matches([frame], { ...target, dimension: 'minecraft:the_end' }), false);
	assert.equal(matches([frame], { ...target, y: null }), false);
	assert.equal(matches([{ ...frame, y: 60 }]), false);
	assert.equal(matches([{ ...frame, visible: false }]), false);
	assert.equal(matches([{ ...frame, dimension: 'minecraft:the_nether' }]), false);
	assert.equal(matches([frame, { ...frame, y: 68 }]), false);
	assert.equal(matches([frame, { ...frame, y: 68 }], { ...target, y: 64 }), true);
});

test('at a lit portal the missing kit is said once and the second walk goes in, with no errand', async t => {
	const bare = [item('stone_pickaxe', 1, 0), item('stone_sword', 1, 1), item('iron_ingot', 3, 2)];
	const stock = () => ({ line: 'usual next step: obtain log count 15 before entering the portal (wood 5/15 logs)', item: 'log', count: 15, portals: [PORTAL], worldId: 'w', deaths: 0, floor: 256 });
	const h = await harness(t, { environment: READY, items: bare, stock });
	const first = await h.step(walk());
	assert.equal(first.reasonCode, 'NETHER_KIT_SHORT');
	assert.match(first.message, /shield \(1 iron\), iron_chestplate \(8 iron\), iron_leggings \(7 iron\); 3 iron held, 13 more to get\. obtain log count 15 .*order the walk again to go in as you are/);
	assert.equal(h.walksIn(), 0);
	await h.step(walk());
	assert.equal(h.walksIn(), 1);
	assert.deepEqual(h.traces.filter(row => /turned/.test(row.event)), []);
});

const build = () => normalizeMinecraftToolCall('do_step', { verb: 'build', target: { structure: 'nether_portal' }, why: 'cast the frame here' });
test('the portal job names the missing armour and its iron once, then builds', async t => {
	const h = await harness(t, { environment: READY, items: [item('shield', 1, 'offhand'), item('iron_chestplate', 1, 'chest'), item('raw_iron', 2, 2)], frames: [] });
	const first = await h.step(build());
	assert.equal(first.reasonCode, 'NETHER_KIT_SHORT');
	assert.match(first.message, /^Before the portal, not on yet: iron_leggings \(7 iron\); 2 iron held, 5 more to get\./);
	assert.deepEqual(h.actions(), []);
	await h.step(build());
	assert.deepEqual(h.actions(), ['build']);
});

test('the portal job starts at once with the list on, with a whole frame in view, or with the old rule', async t => {
	const whole = { ...PORTAL, lit: false, obsidian: 10, needed: 10 };
	for (const [items, environment, frames] of [[core, READY, []], [gear, READY, [PORTAL]], [gear, READY, [whole]], [gear, STRICT, []]]) {
		const h = await harness(t, { environment, items, frames });
		await h.step(build());
		assert.deepEqual(h.actions(), ['build']);
	}
	// A broken ruined portal in view is no portal yet: the job still says what is missing.
	const h = await harness(t, { environment: READY, items: gear, frames: [{ ...PORTAL, lit: false, obsidian: 6, needed: 10 }] });
	assert.equal((await h.step(build())).reasonCode, 'NETHER_KIT_SHORT');
	assert.deepEqual(h.actions(), []);
});

test('a hunted bot walks into the lit portal unasked', async t => {
	for (const player of [{ threats: [{ targeting: true }] }, { recentDamage: {} }]) {
		const h = await harness(t, { environment: READY, items: gear, player });
		await h.step(walk());
		assert.equal(h.walksIn(), 1);
		assert.deepEqual(h.traces.filter(row => row.event === 'native_portal_short_asked'), []);
	}
});

test('a portal job chained after another order is not judged until its turn', async t => {
	// The leggings go on, and the result arrives before the view that shows them worn.
	const items = [...core.filter(i => i.slot !== 'legs'), item('iron_leggings', 1, 8)];
	const h = await harness(t, { environment: READY, items, frames: [],
		onCommand: ({ actionType }) => actionType === 'equip_item' && Object.assign(items.at(-1), { slot: 'legs' }) });
	const wear = { actionType: 'equip_item', arguments: { sourceSlot: 8, targetSlot: 'legs', expectedItemId: 'minecraft:iron_leggings' } };
	const equip = await h.start(normalizeMinecraftToolCall('startAction', wear));
	assert.equal(equip.state, 'RUNNING', JSON.stringify(equip));
	await h.step({ ...build(), after: equip.actionId });
	assert.deepEqual(h.actions(), ['equip_item', 'build']);
	assert.deepEqual(h.traces.filter(row => row.event === 'native_portal_job_asked'), []);
	// Still short when its turn comes: it is asked then.
	const rest = [...gear, item('iron_leggings', 1, 8)];
	const bare = await harness(t, { environment: READY, items: rest, frames: [],
		onCommand: ({ actionType }) => actionType === 'equip_item' && Object.assign(rest.at(-1), { slot: 'legs' }) });
	const legs = await bare.start(normalizeMinecraftToolCall('startAction', wear));
	const answer = JSON.stringify(await bare.step({ ...build(), after: legs.actionId }));
	assert.match(answer, /NETHER_KIT_SHORT.*not on yet: shield \(1 iron\), iron_chestplate \(8 iron\);/);
	assert.deepEqual(bare.actions(), ['equip_item']);
});

test('a portal job goes ahead when the look at the bag fails, and takes no second look once it was asked', async t => {
	const fails = await harness(t, { environment: READY, items: gear, frames: [], look: () => { throw Object.assign(new Error('no answer'), { code: 'INSPECTION_TIMEOUT' }); } });
	await fails.step(build()).catch(() => {});
	assert.deepEqual(fails.actions(), ['build']);
	assert.deepEqual(fails.traces.filter(row => row.event === 'native_portal_job_asked'), []);
	let looks = 0, atBuild = null;
	const h = await harness(t, { environment: READY, items: gear, frames: [], look: () => { looks++; }, onCommand: () => { atBuild ??= looks; return false; } });
	assert.equal((await h.step(build())).reasonCode, 'NETHER_KIT_SHORT');
	const before = looks;
	await h.step(build());
	assert.equal(atBuild, before);
});

test('the missing kit is said once a life: a new goal does not ask again, a death does', async t => {
	const h = await harness(t, { environment: READY, items: gear, frames: [] });
	assert.equal((await h.step(build())).reasonCode, 'NETHER_KIT_SHORT');
	record.goalRevision = 2;
	t.after(() => { record.goalRevision = 1; });
	h.see();
	await h.step(build());
	assert.deepEqual(h.actions(), ['build']);
	h.see({ health: 0, dead: true });
	h.see();
	assert.equal((await h.step(build())).reasonCode, 'NETHER_KIT_SHORT');
});

test('the route asks for the chestplate and leggings before the portal, and for a helmet or boots only from spare iron', () => {
	const kit = [item('iron_pickaxe', 1, 0), item('stone_sword', 1, 1), item('shield', 1, 'offhand'), item('water_bucket', 1, 2), item('bucket', 1, 3),
		item('flint_and_steel', 1, 4), item('cooked_beef', 48, 5), item('oak_log', 20, 6), item('cobblestone', 64, 7), item('furnace', 1, 9)];
	const at = items => { const o = atPortal(items); o.sighted = {}; return route(o, { environment: READY, known: emptyKnown() }); };
	assert.match(at([...kit, item('iron_chestplate', 1, 'chest')]), /obtain iron_leggings/);
	const both = [...kit, item('iron_chestplate', 1, 'chest'), item('iron_leggings', 1, 'legs')];
	assert.match(at(both), /nether_portal/);
	assert.match(at([...both, item('iron_ingot', 4, 8)]), /obtain iron_boots/);
	assert.match(at([...both, item('iron_helmet', 1, 8)]), /equip_item iron_helmet/);
});
