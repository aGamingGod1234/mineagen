import assert from 'node:assert/strict';
import test from 'node:test';
import { NativeToolRuntime } from '../src/native-tool-runtime.mjs';
import { normalizeMinecraftToolCall } from '../src/native-minecraft-tools.mjs';
import { orderDip } from '../src/order-stops.mjs';
import { routeStepWake } from '../src/step-wake-routing.mjs';

process.env.MINEAGEN_NETHER_KIT = 'off';

const keepAlive = setInterval(() => {}, 1000);
test.after(() => clearInterval(keepAlive));

// kit.ironTripArmour through the production obtain path: after an iron kit obtain down a mine, the kit habit runs a nested
// obtain for the chestplate's raw iron, at most once per IRON_TOPUP_SPACING_MS per agent; this replay has no ore.
async function session({ onSearch = null, onLeg = null } = {}) {
	const record = { agentId: 'trip-agent', goalRevision: 1, provider: 'codex', model: 'gpt-6.1-sol', reasoningEffort: 'low', serviceTier: 'default' };
	let sequence = 1;
	const traces = [];
	const observation = { world: { dimension: 'minecraft:overworld' },
		player: { x: 0.5, y: 20, z: 0.5, yaw: 0, health: 20, air: 300, maxAir: 300, onGround: true, skyOpen: false },
		inventory: { selectedSlot: 0, items: [{ itemId: 'minecraft:iron_pickaxe', slot: 'mainhand', count: 1 }, { itemId: 'minecraft:shield', slot: 'offhand', count: 1 },
			{ itemId: 'minecraft:iron_ingot', slot: 10, count: 6 }, { itemId: 'minecraft:oak_planks', slot: 11, count: 8 }, { itemId: 'minecraft:crafting_table', slot: 1, count: 1 }, { itemId: 'minecraft:flint', slot: 12, count: 1 }] }, blocks: [] };
	for (let x = -3; x <= 3; x++) for (let z = -3; z <= 3; z++) observation.blocks.push({ blockId: 'minecraft:stone', x, y: 19, z, placeableFaces: ['up'] });
	const take = (itemId, count) => {
		const row = observation.inventory.items.find(item => item.itemId === itemId);
		row.count -= count;
		observation.inventory.items = observation.inventory.items.filter(item => item.count > 0);
	};
	const runtime = new NativeToolRuntime({ kitHabit: true, registry: { get: () => record }, trace: (event, fields) => { traces.push({ event, ...fields }); },
		requestObservation: async () => ({ observation: structuredClone(observation), eventSequence: ++sequence }),
		inspectObservation: async (_r, q) => ({ section: q.section, entries: observation.blocks, coverage: { hasMore: false }, eventSequence: ++sequence }),
		bridge: { send: async (type, _a, p) => {
			if (type !== 'action_command') return;
			const a = p.arguments;
			if (p.actionType === 'place_block') { observation.blocks.push({ blockId: a.itemId, x: a.x, y: a.y, z: a.z }); take(a.itemId, 1); }
			if (p.actionType === 'break_block') {
				const table = block => block.x === a.x && block.y === a.y && block.z === a.z && block.blockId === 'minecraft:crafting_table';
				if (observation.blocks.some(table)) observation.inventory.items.push({ itemId: 'minecraft:crafting_table', slot: 1, count: 1 });
				observation.blocks = observation.blocks.filter(block => !table(block));
			}
			if (p.actionType === 'craft_table' || p.actionType === 'craft_inventory') {
				assert.ok(['minecraft:bucket', 'minecraft:flint_and_steel'].includes(a.recipeId), `unexpected recipe ${a.recipeId}`);
				take('minecraft:iron_ingot', a.recipeId === 'minecraft:bucket' ? 3 : 1);
				if (a.recipeId === 'minecraft:flint_and_steel') take('minecraft:flint', 1);
				observation.inventory.items.push({ itemId: a.recipeId, slot: 5, count: 1 });
			}
			// The search finds nothing: every leg ends at once with no ore seen.
			if (onSearch && traces.some(row => row.event === 'native_iron_topup') && !['craft_table', 'craft_inventory', 'place_block', 'break_block', 'equip_item', 'select_tool'].includes(p.actionType)) { const hook = onSearch; onSearch = null; hook(runtime, record); }
			const state = ['craft_table', 'craft_inventory', 'place_block', 'break_block', 'equip_item', 'select_tool'].includes(p.actionType) ? 'SUCCEEDED' : 'FAILED';
			const answer = () => runtime.onActionResult(record, { actionId: p.actionId, goalRevision: 1, state, reasonCode: state === 'SUCCEEDED' ? 'ACTION_COMPLETED' : 'NO_PATH', executionStarted: true });
			// onLeg: the trip's first walk or dig is under way as the hook runs, and ends after it.
			if (onLeg && traces.some(row => row.event === 'native_iron_topup') && ['travel_to', 'dig_to'].includes(p.actionType)) { const hook = onLeg; onLeg = null; setTimeout(() => { hook(runtime, record); answer(); }, 20); return; }
			queueMicrotask(answer);
		} } });
	runtime.updateObservation(record, structuredClone(observation), { eventSequence: sequence });
	const obtain = async (item, extra = {}) => runtime.execute({ agentId: record.agentId, goalRevision: 1, turnId: 't', callId: `c-${item}`,
		tool: normalizeMinecraftToolCall('do_step', { verb: 'obtain', target: { item, timeoutMs: 60000, ...extra }, why: 'iron trip armour acceptance' }) }, record);
	return { obtain, traces, dispose: () => runtime.dispose(record.agentId, 'test_complete') };
}

test('an iron kit obtain down a mine opens one top-up; the next iron kit obtain soon after does not', { timeout: 60_000 }, async () => {
	const { obtain, traces, dispose } = await session();
	try {
		const first = await obtain('bucket');
		assert.equal(first.state, 'SUCCEEDED', JSON.stringify(first));
		assert.equal(traces.filter(row => row.event === 'native_iron_topup').length, 1);
		assert.match(first.message, /kit \(\d+ s more\): mining the iron_chestplate's iron stopped \(/);
		const second = await obtain('flint_and_steel');
		assert.equal(second.state, 'SUCCEEDED', JSON.stringify(second));
		assert.equal(traces.filter(row => row.event === 'native_iron_topup').length, 1, 'spaced out: no second top-up within 5 minutes');
	} finally { await dispose(); }
});

test('with MINEAGEN_IRON_TRIP_ARMOUR=off the iron kit obtain hands back with no top-up', { timeout: 60_000 }, async () => {
	process.env.MINEAGEN_IRON_TRIP_ARMOUR = 'off';
	const { obtain, traces, dispose } = await session();
	try {
		const result = await obtain('bucket');
		assert.equal(result.state, 'SUCCEEDED', JSON.stringify(result));
		assert.equal(traces.filter(row => row.event === 'native_iron_topup').length, 0);
		assert.doesNotMatch(result.message, /iron_chestplate/);
	} finally { delete process.env.MINEAGEN_IRON_TRIP_ARMOUR; await dispose(); }
});

test('needed ore in reach that stops the iron trip hands its own line back, not danger, with the kit time', { timeout: 60_000 }, async () => {
	const line = 'Needed ore on your way: iron_ore @3,18,0, 3 blocks E; mine it, then carry on';
	const { obtain, dispose } = await session({ onSearch: (runtime, record) => runtime.interruptBlockingTool(record.agentId, { forkStop: { reasonCode: 'NEEDED_ORE_IN_REACH', message: line } }) });
	try {
		const result = await obtain('bucket');
		assert.equal(result.reasonCode, 'NEEDED_ORE_IN_REACH', JSON.stringify(result));
		assert.ok(result.message.includes(line), result.message);
		assert.doesNotMatch(result.message, /for danger/);
		assert.ok(Number.isSafeInteger(result.kitSeconds) && result.kitSeconds >= 0, JSON.stringify(result));
	} finally { await dispose(); }
});

test('skills.orderKeepsOre and orderKeepsDip leave the added trip as it was: useful ore and a dip still end it', { timeout: 60_000 }, async () => {
	process.env.MINEAGEN_SKILLS_ORDER_KEEPS_ORE = 'on';
	process.env.MINEAGEN_SKILLS_ORDER_KEEPS_DIP = 'on';
	const traced = [];
	let dip = null;
	const { obtain, dispose } = await session({ onLeg: (runtime, record) => {
		const seen = { world: { dimension: 'minecraft:overworld' }, player: { x: 0.5, y: 20, z: 0.5 }, inventory: { items: [{ itemId: 'minecraft:iron_pickaxe', slot: 'mainhand', count: 1 }] },
			sighted: { veins: [{ x: 8, y: 20, z: 0, distance: 8, bearing: 0, blockId: 'minecraft:iron_ore', visible: 2 }] } };
		dip = orderDip({ attention: true, changedFacts: ['player.air'] }, { underWater: true, air: 298, airSecondsLeft: 14.9, breathable: { seconds: 0.5 } }, runtime.orderRun(record));
		routeStepWake({ record, attention: { trigger: 'observation', priority: 'ordinary' }, observation: seen, forcedContinuation: false, failureSteerOwed: false, modelCallOpen: true, runtime,
			wakeFilter: { discovery: () => null, fold: () => {}, stalled: () => null, noteStall: () => {} }, neededResources: () => ['iron'], trace: (verdict, reason) => traced.push(`${verdict} ${reason}`) });
	} });
	try {
		const result = await obtain('bucket');
		assert.equal(dip.held, false, 'the dip keeps its fact');
		assert.ok(traced.includes('stop blocking walk: iron_ore in reach 8 blocks, iron needed'), JSON.stringify(traced));
		assert.equal(result.reasonCode, 'NEEDED_ORE_IN_REACH', JSON.stringify(result));
		assert.equal(result.held, 1, 'the bucket is in hand');
	} finally {
		delete process.env.MINEAGEN_SKILLS_ORDER_KEEPS_ORE;
		delete process.env.MINEAGEN_SKILLS_ORDER_KEEPS_DIP;
		await dispose();
	}
});

test('kit.tripOverrule: ironTrip:false skips the trip that was due and says so; the next iron kit obtain may still run one', { timeout: 60_000 }, async () => {
	process.env.MINEAGEN_KIT_TRIP_OVERRULE = 'on';
	const { obtain, traces, dispose } = await session();
	try {
		const skipped = await obtain('bucket', { ironTrip: false });
		assert.equal(skipped.state, 'SUCCEEDED', JSON.stringify(skipped));
		assert.equal(traces.filter(row => row.event === 'native_iron_topup').length, 0);
		assert.equal(traces.filter(row => row.event === 'native_iron_trip_skipped').length, 1);
		assert.ok(skipped.kit.includes('iron trip skipped (ironTrip:false)'), JSON.stringify(skipped.kit));
		assert.doesNotMatch(skipped.message, /iron_chestplate's iron/);
		// A skip does not start the spacing clock: the next iron kit obtain runs the trip.
		const next = await obtain('flint_and_steel');
		assert.equal(next.state, 'SUCCEEDED', JSON.stringify(next));
		assert.equal(traces.filter(row => row.event === 'native_iron_topup').length, 1);
	} finally { delete process.env.MINEAGEN_KIT_TRIP_OVERRULE; await dispose(); }
});

test('kit.tripOverrule off: obtain refuses an ironTrip key, so the off arm keeps its schema', () => {
	assert.throws(() => normalizeMinecraftToolCall('do_step', { verb: 'obtain', target: { item: 'bucket', ironTrip: false }, why: 'off arm' }));
	process.env.MINEAGEN_KIT_TRIP_OVERRULE = 'on';
	try {
		assert.equal(normalizeMinecraftToolCall('do_step', { verb: 'obtain', target: { item: 'bucket', ironTrip: false }, why: 'on' }).arguments.ironTrip, false);
		assert.equal('ironTrip' in normalizeMinecraftToolCall('do_step', { verb: 'obtain', target: { item: 'bucket', ironTrip: true }, why: 'on' }).arguments, false);
		assert.throws(() => normalizeMinecraftToolCall('do_step', { verb: 'obtain', target: { item: 'bucket', ironTrip: 'no' }, why: 'on' }));
	} finally { delete process.env.MINEAGEN_KIT_TRIP_OVERRULE; }
});
