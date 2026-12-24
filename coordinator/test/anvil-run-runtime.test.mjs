import assert from 'node:assert/strict';
import test from 'node:test';

// The switch is read as the tool is built, so it is set before the tool is loaded.
process.env.MINEAGEN_SKILLS_ANVIL = 'on';
const { NativeToolRuntime } = await import('../src/native-tool-runtime.mjs');
const { adaptObservation } = await import('../src/observation-adapter.mjs');
const { MINECRAFT_DYNAMIC_TOOLS, normalizeMinecraftToolCall } = await import('../src/native-minecraft-tools.mjs');
const order = (target) => normalizeMinecraftToolCall('do_step', { verb: 'anvil', target, why: 'mend the pickaxe' });

// do_step anvil on the production path: the wear comes from the observation, the name from the bag's screen, the price from the anvil's.
test('do_step anvil tells the price, then repairs through the runtime with the name typed in again', { timeout: 60_000 }, async () => {
	const record = { agentId: 'anvil-agent', goalRevision: 1, provider: 'codex', model: 'gpt-6.1-sol', reasoningEffort: 'low', serviceTier: 'default' };
	let sequence = 1, open = false, item = false, on = 0, held = 5, typed = null, worn = 100, stateId = 0;
	const sent = [];
	const pickaxe = () => ({ itemId: 'minecraft:iron_pickaxe', count: 1, fingerprint: String(worn), tooltip: [typed === null && item ? 'Iron Pickaxe' : 'Digger', 'Unbreaking I', ''] });
	const observation = () => adaptObservation({ ready: true, position: { x: 0.5, y: 64, z: 0.5 }, view: { yaw: 0, pitch: 0 }, world: { dimension: 'minecraft:overworld', gameTime: 1000, dayTime: 1000, raining: false, thundering: false }, player: { health: 20, foodLevel: 20, onGround: true },
		inventory: { selectedSlot: 0, items: [...(item ? [] : [{ itemId: 'minecraft:iron_pickaxe', slot: 3, count: 1, damage: worn, maxDamage: 250 }]), { itemId: 'minecraft:iron_ingot', slot: 9, count: held }] }, blocks: [{ blockId: 'minecraft:chipped_anvil', x: 2, y: 64, z: 0 }], entities: [] });
	const page = (offset) => {
		const air = { itemId: 'minecraft:air', count: 0 };
		const all = open ? [{ slot: 0, ...(item ? pickaxe() : air) }, { slot: 1, ...(on > 0 ? { itemId: 'minecraft:iron_ingot', count: on } : air) }, { slot: 2, ...(item && on > 0 ? { ...pickaxe(), fingerprint: 'new' } : air) }]
			: Array.from({ length: 46 }, (_, slot) => ({ slot, ...(slot === 39 ? pickaxe() : slot === 9 ? { itemId: 'minecraft:iron_ingot', count: held, tooltip: ['Iron Ingot'] } : air) }));
		const end = Math.min(all.length, offset + 9);
		return { section: 'menu', eventSequence: ++sequence, coverage: { hasMore: end < all.length, nextOffset: end }, entries: all.slice(offset, end), menu: open ? { menuId: 'minecraft:anvil', containerId: 3, stateId, slotCount: 39, details: { levelCost: item ? on : 0, canTakeResult: item && on > 0 } }
			: { menuId: 'minecraft:inventory', containerId: 0, stateId: 0, slotCount: 46, details: {} } };
	};
	const runtime = new NativeToolRuntime({ kitHabit: true, registry: { get: () => record }, trace: () => {},
		requestObservation: async () => ({ observation: observation(), eventSequence: ++sequence }),
		inspectObservation: async (_r, query) => query.section === 'hud' ? { section: 'hud', vitals: { xpLevel: 5 }, eventSequence: ++sequence }
			: query.section !== 'menu' ? { section: query.section, entries: [], coverage: { hasMore: false }, eventSequence: ++sequence } : page(query.offset ?? 0),
		bridge: { send: async (type, _agent, { actionType, arguments: args, actionId }) => {
			if (type !== 'action_command') return;
			sent.push(actionType);
			stateId += 1;
			if (actionType === 'interact_block') { assert.equal(args.x, 2); open = true; }
			if (actionType === 'anvil_rename') typed = args.name;
			if (actionType === 'menu_transfer') {
				if (args.sourceSlot === 2) { assert.equal(args.destinationSlot, 33); assert.equal(typed, 'Digger'); worn = 0; on = 0; item = false; }
				else if (args.sourceSlot === 0) item = false;
				else if (args.destinationSlot === 0) { assert.equal(args.sourceSlot, 33); item = true; }
				else { assert.deepEqual([args.sourceSlot, args.destinationSlot], [3, 1]); on += args.count; held -= args.count; }
			}
			if (actionType === 'menu_close') { held += on; on = 0; item = false; open = false; typed = null; }
			queueMicrotask(() => runtime.onActionResult(record, { actionId, goalRevision: 1, state: 'SUCCEEDED', reasonCode: 'ACTION_COMPLETED', executionStarted: true }));
		} } });
	runtime.updateObservation(record, observation(), { eventSequence: sequence });
	const ask = (target, n) => runtime.execute({ agentId: record.agentId, goalRevision: 1, turnId: 't', callId: `c${n}`, tool: order(target) }, record);
	try {
		const price = await ask({ item: 'iron pickaxe' }, 1);
		assert.equal(price.reasonCode, 'ANVIL_PRICE', JSON.stringify(price));
		assert.deepEqual(price.price, { levels: 2, iron_ingot: 2 });
		assert.deepEqual([held, worn, open], [5, 100, false]);
		sent.length = 0;
		const done = await ask({ item: 'iron pickaxe', with: 'iron_ingot', levels: 2 }, 2);
		assert.equal(done.reasonCode, 'ANVIL_DONE', JSON.stringify(done));
		assert.deepEqual([held, worn, item, open], [3, 0, false, false]);
		assert.deepEqual(sent, ['interact_block', 'menu_transfer', 'menu_transfer', 'anvil_rename', 'menu_transfer', 'menu_close']);
	} finally { await runtime.dispose(record.agentId, 'test_complete'); }
});

test('the verb is offered with the switch on, and its target is checked', () => {
	const step = MINECRAFT_DYNAMIC_TOOLS.find((row) => row.name === 'do_step');
	assert.ok(step.inputSchema.properties.verb.enum.includes('anvil'));
	assert.deepEqual(order({ item: 'Diamond Pickaxe', with: 'minecraft:diamond', count: 2, name: ' Rocky ', levels: 5, x: 1, y: 64, z: -3 }).arguments.anvil, { with: 'diamond', count: 2, name: 'Rocky', levels: 5, x: 1, y: 64, z: -3 });
	for (const target of [{}, { item: 'iron_pickaxe', levels: 40 }, { item: 'iron_pickaxe', count: 2 }, { item: 'iron_pickaxe', x: 1 }, { item: 'iron_pickaxe', name: '' }, { item: 'iron_pickaxe', name: 'x'.repeat(51) }, { item: 'iron_pickaxe', enchantment: 'fortune' }]) assert.throws(() => order(target), JSON.stringify(target));
});
