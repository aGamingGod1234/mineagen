import { leavingPortal } from '../src/portal-readiness.mjs';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';
import { agentInstructions } from '../src/minecraft-agent-workspace.mjs';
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
	const door = agentInstructions(text, DOOR);
	assert.doesNotMatch(door, /16–32 cooked food|128 prepared food points/);
	assert.match(door, /wear an iron-or-better helmet, chestplate, leggings and boots and equip a shield in the off hand, then cross with the food you carry/);
	assert.match(door, /Never leave a lit portal to hunt\./);
	assert.match(door, /eat carried food or get nearby food, then resume\./);
	assert.match(door, /Follow kit preparation returned by the portal walk\./);
	const off = agentInstructions(text, { MINEAGEN_PREP_RULES_OFF: 'on' });
	assert.doesNotMatch(off, /Before entering the Nether|Follow kit preparation|35 iron/);
	assert.match(off, /Carry a sword and cover blocks\./);
	const both = agentInstructions(text, DOOR_NO_PREP);
	assert.match(both, /At a lit portal, cross with the food you carry/);
	assert.doesNotMatch(both, /helmet, chestplate|Follow kit preparation/);
	assert.throws(() => agentInstructions(text.replace('Stock cooked food', 'Carry meals'), DOOR), /no longer holds/);
});

// The runtime gates, with the door read from the process environment as in a game.
const record = { agentId: 'door', provider: 'codex', model: 'gpt-6.1-sol', reasoningEffort: 'low', goalRevision: 1 };
const PORTAL = { dimension: 'minecraft:overworld', x: 104, y: 64, z: 695, lit: true };
const atPortal = items => ({ ready: true, observedAtEpochMs: Date.now(), world: { worldId: 'w', dimension: 'minecraft:overworld' },
	player: { x: 110.5, y: 64, z: 695.5, health: 20, foodLevel: 20, skyOpen: true, onGround: true }, position: { x: 110.5, y: 64, z: 695.5 },
	inventory: { selectedSlot: 0, items }, blocks: [], items: [], entities: [], sighted: { portalFrames: [PORTAL] } });
const walk = () => normalizeMinecraftToolCall('do_step', { verb: 'travel_to', target: { x: 104.5, y: 64, z: 695.5, tolerance: 1 }, why: 'use the lit portal' });

async function harness(t, { environment, items, stock = () => null, died = false }) {
	const saved = Object.fromEntries(['MINEAGEN_READY_CROSSING', 'MINEAGEN_PORTAL_GO_IN', 'MINEAGEN_PORTAL_DOOR', 'MINEAGEN_PREP_RULES_OFF'].map(key => [key, process.env[key]]));
	const put = values => { for (const [key, value] of Object.entries(values)) { if (value === undefined) delete process.env[key]; else process.env[key] = value; } };
	put({ MINEAGEN_READY_CROSSING: undefined, MINEAGEN_PORTAL_GO_IN: undefined, MINEAGEN_PORTAL_DOOR: undefined, MINEAGEN_PREP_RULES_OFF: undefined, ...environment });
	const commands = [], traces = [];
	let runtime, n = 0;
	runtime = new NativeToolRuntime({ registry: { get: () => record }, portalStock: stock, diedSincePortal: () => died,
		trace: (event, fields) => traces.push({ event, ...fields }),
		bridge: { send: async (type, agentId, payload) => {
			commands.push({ type, payload });
			// The walk to the portal arrives; every errand step finds no way on.
			const arrives = payload.actionType === 'travel_to' && Number.isFinite(payload.arguments?.x);
			if (type === 'action_command') setTimeout(() => runtime.onActionResult(record, { actionId: payload.actionId, goalRevision: 1,
				state: arrives ? 'SUCCEEDED' : 'FAILED', reasonCode: arrives ? 'ARRIVED' : 'NO_ROUTE', executionStarted: true, physicalAttempted: true }), 1);
		} },
		requestObservation: async () => ({ observation: atPortal(structuredClone(items)), eventSequence: ++n + 1 }) });
	runtime.updateObservation(record, atPortal(structuredClone(items)), { eventSequence: ++n + 1 });
	t.after(async () => { await runtime.dispose(record.agentId, 'test_complete'); put(saved); });
	let call = 0;
	const step = async tool => {
		const result = await runtime.execute({ agentId: record.agentId, goalRevision: 1, turnId: `t${++call}`, callId: `c${call}`, tool, extendLease: () => {} }, record);
		if (result?.state === 'RUNNING' && result.actionId) {
			await new Promise(resolve => setImmediate(resolve));
			return runtime.execute({ agentId: record.agentId, goalRevision: 1, turnId: `s${call}`, callId: `s${call}`, tool: { kind: 'action_status', actionId: result.actionId } }, record);
		}
		return result;
	};
	const walksIn = () => commands.filter(row => row.type === 'action_command' && row.payload.actionType === 'travel_to'
		&& Math.abs(row.payload.arguments?.x - PORTAL.x) <= 3 && Math.abs(row.payload.arguments?.z - PORTAL.z) <= 3).length;
	return { step, traces, walksIn };
}

test('the kit check at the frame asks for no food with the door on', async t => {
	const items = [...KIT, item('iron_sword', 1, 0), item('cooked_beef', 2, 1)];
	const main = await harness(t, { environment: {}, items });
	assert.match((await main.step(walk())).stockedFirst, /^Nether kit first: obtain/);
	assert.equal(main.walksIn(), 0);
	const door = await harness(t, { environment: DOOR, items });
	await door.step(walk());
	assert.equal(door.walksIn(), 1);
});

test('the kit check lets go after one failed iron errand with the door on, two on main', async t => {
	const items = [...KIT.filter(piece => piece.slot !== 'chest'), item('iron_sword', 1, 0), item('cooked_beef', 20, 1)];
	const main = await harness(t, { environment: {}, items });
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

// portal.goIn (default off): a lit portal means go in. Nothing is fetched there; carried armour goes on and healing comes first.
const GO_IN = { MINEAGEN_PORTAL_GO_IN: 'on' };
const barely = [item('shield', 1, 'offhand'), item('iron_boots', 1, 'feet'), item('iron_pickaxe', 1, 0), item('cooked_beef', 2, 1)];

test('with portal.goIn a walk into a lit portal goes in at once, however little the bot wears', async t => {
	const stock = () => ({ line: 'stock', item: 'cooked_beef', count: 20, portals: [PORTAL], worldId: 'w', deaths: 0, floor: 256 });
	for (const items of [barely, [item('dirt', 1, 0)]]) {
		const today = await harness(t, { environment: {}, items, stock });
		assert.match((await today.step(walk())).stockedFirst, /^Nether kit first/);
		assert.equal(today.walksIn(), 0);
		const goIn = await harness(t, { environment: GO_IN, items, stock });
		await goIn.step(walk());
		assert.equal(goIn.walksIn(), 1);
		assert.equal(goIn.traces.filter(row => row.event === 'native_portal_go_in').length, 1);
		assert.equal(goIn.traces.some(row => /turned/.test(row.event)), false);
		// A death took the kit: the walk check and the stock check stand as today.
		const back = await harness(t, { environment: GO_IN, items, stock, died: true });
		assert.match((await back.step(walk())).stockedFirst, /^Nether kit first/);
		assert.equal(back.walksIn(), 0);
	}
});

test('with portal.goIn the walk first puts on armour from the bag, and only that', async t => {
	const { step, walksIn, traces } = await harness(t, { environment: GO_IN, items: [item('dirt', 1, 0), item('iron_leggings', 1, 7)] });
	assert.match((await step(walk())).stockedFirst, /^Nether kit first: equip iron_leggings in legs/);
	assert.equal(walksIn(), 0);
	assert.equal(traces.some(row => row.event === 'native_portal_go_in'), false);
});

test('with portal.goIn the route at a lit portal fetches nothing', () => {
	const fetches = /obtain|gather|before crossing|before entering|full iron|16 cooked/;
	for (const items of [barely, [item('dirt', 1, 0)], [item('beef', 3, 0)]]) for (const known of [litFrame(), visited()]) {
		const text = route(atPortal(items), { known, environment: GO_IN });
		assert.ok(enters(text) && Buffer.byteLength(text) <= ROUTE_BYTES && !text.endsWith('…'), text);
		assert.doesNotMatch(text, fetches);
	}
	// Lit but out of reach: the way back to it, and no errand first.
	const away = sample(barely);
	assert.ok(enters(route(away, { environment: GO_IN })));
	assert.doesNotMatch(route(away, { environment: GO_IN }), fetches);
	assert.match(route(away, { environment: {} }), /obtain/);
	assert.doesNotMatch(portalNextStage(GO_IN), /now\.route/);
	assert.match(route(atPortal([...barely, item('red_bed')]), { environment: GO_IN }), /place_block red_bed/, 'a bed in the bag still comes first');
});

test('with portal.goIn the bot still puts on what it carries, heals and minds danger first', () => {
	assert.match(route(atPortal([...barely, item('iron_leggings', 1, 7)]), { environment: GO_IN }), /equip_item iron_leggings to legs/);
	for (const player of [{ health: 12 }, { foodLevel: 17 }, { threats: [{ targeting: true }] }, { inLava: true }]) {
		const o = atPortal(barely); Object.assign(o.player, player);
		assert.match(route(o, { environment: GO_IN }), /take cover/);
	}
	// Hungry with nothing to eat, waiting heals nothing: in it goes, unless something hunts it.
	const bare = barely.slice(0, 3), hungry = atPortal(bare);
	Object.assign(hungry.player, { health: 11, foodLevel: 9 });
	assert.ok(enters(route(hungry, { environment: GO_IN })));
	hungry.player.threats = [{ targeting: true }];
	assert.match(route(hungry, { environment: GO_IN }), /take cover/);
	// Below health 10 food is still the step, until its hunt failed.
	const weak = atPortal(bare);
	Object.assign(weak.player, { health: 9, foodLevel: 9 });
	assert.match(route(weak, { environment: GO_IN }), /obtain .* before crossing/);
	assert.ok(enters(route(weak, { environment: GO_IN, foodHandedBack: true })));
});

test('after a death portal.goIn leaves the re-kit line as it is', () => {
	for (const o of [sample(barely), atPortal(barely)])
		assert.equal(route(o, { environment: GO_IN, diedSincePortal: true }), route(o, { environment: {}, diedSincePortal: true }));
});

test('portal.goIn is off by default, needs portal.readyCrossing and says the rule in the instructions', () => {
	assert.equal(getSwitch('portal.goIn', {}).value, false);
	const text = readFileSync(new URL('../config/minecraft-agent/AGENTS.md', import.meta.url), 'utf8');
	const goIn = agentInstructions(text, GO_IN);
	assert.match(goIn, /A lit portal means go in/);
	assert.match(goIn, /Aim for full iron and a shield before lighting/);
	assert.match(goIn, /After a death re-kit first\./);
	assert.doesNotMatch(goIn, /Follow now\.route at the portal/);
	assert.ok(Buffer.byteLength(goIn) <= 6450);
	for (const other of [{ MINEAGEN_READY_CROSSING: 'off' }, DOOR, { MINEAGEN_PREP_RULES_OFF: 'on' }, { MINEAGEN_NETHER_KIT: 'off' }]) {
		assert.equal(agentInstructions(text, { ...GO_IN, ...other }), agentInstructions(text, other));
		assert.equal(portalNextStage({ ...GO_IN, ...other }), portalNextStage(other));
		assert.equal(route(atPortal(barely), { environment: { ...GO_IN, ...other } }), route(atPortal(barely), { environment: other }));
	}
});
