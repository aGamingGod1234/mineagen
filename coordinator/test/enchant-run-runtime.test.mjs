import assert from 'node:assert/strict';
import test from 'node:test';

// The switch is read as the tool is built, so it is set before the tool is loaded.
process.env.MINEAGEN_SKILLS_ENCHANT = 'on';
const { NativeToolRuntime } = await import('../src/native-tool-runtime.mjs');
const { adaptObservation } = await import('../src/observation-adapter.mjs');
const { MINECRAFT_DYNAMIC_TOOLS, normalizeMinecraftToolCall } = await import('../src/native-minecraft-tools.mjs');
const order = (target) => normalizeMinecraftToolCall('do_step', { verb: 'enchant', target, why: 'a faster pickaxe' });

// do_step enchant on the production path: the same runtime, menu reads and body actions a game uses, with a table standing by.
test('do_step enchant enchants the pickaxe through the runtime, shuts the screen and runs no kit trip', { timeout: 30_000 }, async () => {
	const record = { agentId: 'enchant-agent', goalRevision: 1, provider: 'codex', model: 'gpt-6.1-sol', reasoningEffort: 'low', serviceTier: 'default' };
	let sequence = 1, open = false, item = false, lapis = 0, done = false, stateId = 0, held = 4;
	const sent = [], traces = [];
	const items = () => [...(item ? [] : [{ itemId: 'minecraft:iron_pickaxe', slot: 3, count: 1 }]), ...(held > 0 ? [{ itemId: 'minecraft:lapis_lazuli', slot: 9, count: held }] : [])];
	const observation = () => adaptObservation({ ready: true, position: { x: 0.5, y: 64, z: 0.5 }, view: { yaw: 0, pitch: 0 }, world: { dimension: 'minecraft:overworld', gameTime: 1000, dayTime: 1000, raining: false, thundering: false }, player: { health: 20, foodLevel: 20, onGround: true },
		inventory: { selectedSlot: 0, items: items() }, blocks: [{ blockId: 'minecraft:enchanting_table', x: 2, y: 64, z: 0 }], entities: [] });
	const runtime = new NativeToolRuntime({ kitHabit: true, registry: { get: () => record }, trace: (event, fields) => { traces.push({ event, ...fields }); },
		requestObservation: async () => ({ observation: observation(), eventSequence: ++sequence }),
		inspectObservation: async (_r, query) => query.section === 'hud' ? { section: 'hud', vitals: { xpLevel: 5 }, eventSequence: ++sequence }
			: query.section !== 'menu' ? { section: query.section, entries: [], coverage: { hasMore: false }, eventSequence: ++sequence }
			: { section: 'menu', eventSequence: ++sequence, coverage: { hasMore: false }, menu: open
				? { menuId: 'minecraft:enchantment', containerId: 3, stateId, slotCount: 38, details: { materialCount: lapis, options: [2, 5, 7].map((cost, i) => ({ buttonId: i, requiredLevel: item && !done ? cost : 0, levelCost: i + 1, materialCost: i + 1, enabled: item && !done && cost <= 5 && lapis > i })) } }
				: { menuId: 'minecraft:inventory', containerId: 0, stateId: 0, slotCount: 46, details: {} },
			entries: open ? [{ slot: 0, itemId: item ? 'minecraft:iron_pickaxe' : 'minecraft:air', count: item ? 1 : 0, fingerprint: done ? 'b' : 'a', tooltip: ['Iron Pickaxe', ...(done ? ['Efficiency II'] : []), ''] }] : [] },
		bridge: { send: async (type, _agent, payload) => {
			if (type !== 'action_command') return;
			sent.push(payload.actionType);
			stateId += 1;
			if (payload.actionType === 'interact_block') { assert.equal(payload.arguments.x, 2); open = true; }
			if (payload.actionType === 'menu_transfer') {
				if (payload.arguments.sourceSlot === 0) item = false;
				else if (payload.arguments.destinationSlot === 0) { assert.equal(payload.arguments.sourceSlot, 32); item = true; }
				else { assert.equal(payload.arguments.sourceSlot, 2); lapis += payload.arguments.count; held -= payload.arguments.count; }
			}
			if (payload.actionType === 'menu_button') { assert.equal(payload.arguments.buttonId, 1); lapis -= 2; done = true; }
			if (payload.actionType === 'menu_close') { held += lapis; lapis = 0; item = false; open = false; }
			queueMicrotask(() => runtime.onActionResult(record, { actionId: payload.actionId, goalRevision: 1, state: 'SUCCEEDED', reasonCode: 'ACTION_COMPLETED', executionStarted: true }));
		} } });
	runtime.updateObservation(record, observation(), { eventSequence: sequence });
	try {
		const result = await runtime.execute({ agentId: record.agentId, goalRevision: 1, turnId: 't', callId: 'c1', tool: order({ item: 'iron pickaxe' }) }, record);
		assert.equal(result.reasonCode, 'ENCHANTED', JSON.stringify(result));
		assert.deepEqual(result.enchantments, ['Efficiency II']);
		assert.deepEqual([held, item, open], [2, false, false]);
		assert.deepEqual(sent, ['interact_block', 'menu_transfer', 'menu_transfer', 'menu_button', 'menu_transfer', 'menu_close']);
		assert.equal(traces.filter((row) => row.event === 'native_iron_topup').length, 0);
	} finally { await runtime.dispose(record.agentId, 'test_complete'); }
});

test('the verb is offered with the switch on, and its target is checked', () => {
	const step = MINECRAFT_DYNAMIC_TOOLS.find((row) => row.name === 'do_step');
	assert.ok(step.inputSchema.properties.verb.enum.includes('enchant'));
	assert.deepEqual(order({ item: 'Diamond Sword', levels: 2, x: 1, y: 64, z: -3 }).arguments.enchant, { levels: 2, x: 1, y: 64, z: -3 });
	for (const target of [{}, { item: 'iron_pickaxe', levels: 4 }, { item: 'iron_pickaxe', x: 1 }, { item: 'iron_pickaxe', enchantment: 'fortune' }]) assert.throws(() => order(target), JSON.stringify(target));
});

test('an order to enchant an iron pickaxe is no trip down the mine: the food stock before one does not turn it into a hunt', async () => {
	const record = { agentId: 'enchant-gate', goalRevision: 1, provider: 'codex', model: 'gpt-6.1-sol', reasoningEffort: 'low' };
	const traces = [];
	const observation = { ready: true, observedAtEpochMs: Date.now(), world: { worldId: 'w', dimension: 'minecraft:overworld' }, player: { x: 10.5, y: 64, z: 20.5, health: 20, foodLevel: 20, skyOpen: true, onGround: true }, position: { x: 10.5, y: 64, z: 20.5 },
		inventory: { selectedSlot: 0, items: [{ itemId: 'minecraft:stone_pickaxe', slot: 0, count: 1 }] }, blocks: [], items: [], entities: [] };
	let sequence = 1;
	const runtime = new NativeToolRuntime({ registry: { get: () => record }, trace: (event) => traces.push(event), requestObservation: async () => ({ observation, eventSequence: ++sequence }),
		descentStock: () => ({ line: 'usual next step: obtain cooked_beef count 26', item: 'cooked_beef', count: 26, y: 64, worldId: 'w', deaths: 0 }),
		bridge: { send: async (type, _agent, payload) => { if (type === 'action_command') setTimeout(() => runtime.onActionResult(record, { actionId: payload.actionId, goalRevision: 1, state: 'FAILED', reasonCode: 'NO_ROUTE', executionStarted: true, physicalAttempted: true }), 1); } } });
	runtime.updateObservation(record, observation, { eventSequence: 1 });
	const turned = () => traces.filter((event) => event === 'native_descent_stock_turned').length;
	const call = (tool, n) => runtime.execute({ agentId: record.agentId, goalRevision: 1, turnId: `t${n}`, callId: `c${n}`, tool, extendLease: () => {} }, record);
	try {
		const result = await call(order({ item: 'iron_pickaxe' }), 1);
		assert.equal(result.reasonCode, 'ITEM_NOT_HELD', JSON.stringify(result));
		assert.equal(turned(), 0);
		await call(normalizeMinecraftToolCall('do_step', { verb: 'obtain', target: { item: 'iron_pickaxe' }, why: 'mine' }), 2);
		assert.equal(turned(), 1, 'fetching one still stocks up first');
	} finally { await runtime.dispose(record.agentId, 'test_complete'); }
});
