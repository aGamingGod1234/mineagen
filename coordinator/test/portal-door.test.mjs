import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';
import { agentInstructions } from '../src/minecraft-agent-workspace.mjs';
import { normalizeMinecraftToolCall } from '../src/native-minecraft-tools.mjs';
import { NativeToolRuntime } from '../src/native-tool-runtime.mjs';
import { emptyKnown, evaluatePlanCheck } from '../src/plan-checks.mjs';
import { PORTAL_ENTRY_NEXT, ROUTE_BYTES, portalEntryPrep, routeLine } from '../src/skill-fits.mjs';
import { describeSwitches, getSwitch, PREP_RULES, resolveSwitches } from '../src/switches.mjs';

// portal.door (default off): on 6 Dec 14 of 14 first lit frames were left within 18 minutes, 5 of 6 bots already in full
// iron with a shield, because the route, the lit-portal hint and the gates asked for 16-32 cooked food (128/256 points)
// before every crossing. With the door on, the bot crosses with the food it carries; it cooks raw meat it holds when a
// furnace is at hand and, with no food at all, takes one capped try at the animals already in view. Full iron and the
// shield stay required, and the kit check lets go after one failed errand. prep.rulesOff turns the preparation rules off
// as a group.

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
	// The 6 Dec kit: full iron, a shield, 5 cooked mutton (63 points). Main asks for 256 points before the portal.
	const kit = [...KIT, item('iron_pickaxe'), item('iron_sword'), item('cooked_mutton', 5), item('oak_log', 15)];
	assert.match(route(sample(kit), { environment: {} }), /before entering the portal \(food 63\/256/);
	const door = route(sample(kit));
	assert.ok(enters(door), door);
	assert.match(door, /offhand shield, full iron or better; cross with the food carried, no quota, no hunt/);
	// A herd in view is no reason to leave while food is carried.
	assert.ok(enters(route(sample(kit, { entities: [cow(1), cow(2)] }))));
	// And no wood errand at the frame either: main asks for 15 logs first.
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
	assert.throws(() => agentInstructions(text.replace('16–32 cooked food', '20 cooked food'), DOOR), /no longer holds/);
});

// The runtime gates, with the door read from the process environment as in a game.
const record = { agentId: 'door', provider: 'codex', model: 'gpt-6.1-sol', reasoningEffort: 'low', goalRevision: 1 };
const PORTAL = { dimension: 'minecraft:overworld', x: 104, y: 64, z: 695, lit: true };
const atPortal = items => ({ ready: true, observedAtEpochMs: Date.now(), world: { worldId: 'w', dimension: 'minecraft:overworld' },
	player: { x: 110.5, y: 64, z: 695.5, health: 20, foodLevel: 20, skyOpen: true, onGround: true }, position: { x: 110.5, y: 64, z: 695.5 },
	inventory: { selectedSlot: 0, items }, blocks: [], items: [], entities: [], sighted: { portalFrames: [PORTAL] } });
const walk = () => normalizeMinecraftToolCall('do_step', { verb: 'travel_to', target: { x: 104.5, y: 64, z: 695.5, tolerance: 1 }, why: 'use the lit portal' });

async function harness(t, { environment, items, stock = () => null }) {
	const saved = Object.fromEntries(['MINEAGEN_PORTAL_DOOR', 'MINEAGEN_PREP_RULES_OFF'].map(key => [key, process.env[key]]));
	const put = values => { for (const [key, value] of Object.entries(values)) { if (value === undefined) delete process.env[key]; else process.env[key] = value; } };
	put({ MINEAGEN_PORTAL_DOOR: undefined, MINEAGEN_PREP_RULES_OFF: undefined, ...environment });
	const commands = [], traces = [];
	let runtime, n = 0;
	runtime = new NativeToolRuntime({ registry: { get: () => record }, portalStock: stock,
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
