import assert from 'node:assert/strict';
import test from 'node:test';

// The switch is read as the tool is built, so it is set before the tool is loaded.
process.env.MINEAGEN_PLAYERS_CHESTS = 'on';
const { NativeToolRuntime } = await import('../src/native-tool-runtime.mjs');
const { adaptObservation } = await import('../src/observation-adapter.mjs');
const { normalizeMinecraftToolCall } = await import('../src/native-minecraft-tools.mjs');

// do_step chest on the production path: the same runtime, menu pages and body actions a game uses, with a chest in reach.
test('do_step chest puts iron away and fetches part of it again through the runtime, from what it remembers', { timeout: 30_000 }, async () => {
	const record = { agentId: 'chest-agent', goalRevision: 1, provider: 'codex', model: 'gpt-6.1-sol', reasoningEffort: 'low', serviceTier: 'default' };
	const CHEST = { x: 2, y: 64, z: 0 };
	let sequence = 1, open = false, stateId = 1;
	const bag = new Map([[3, 40], [4, 8]]), chest = new Map();
	const sent = [];
	const item = (count) => (count > 0 ? { itemId: 'minecraft:iron_ingot', count, maxStackSize: 64, fingerprint: 'a'.repeat(64) } : { itemId: 'minecraft:air', count: 0 });
	const put = (side, slot, n) => { const left = (side.get(slot) ?? 0) + n; if (left > 0) side.set(slot, left); else side.delete(slot); };
	const observation = () => adaptObservation({ ready: true, position: { x: 0.5, y: 64, z: 0.5 }, view: { yaw: 0, pitch: 0 }, world: { dimension: 'minecraft:overworld', gameTime: 1000, dayTime: 1000, raining: false, thundering: false }, player: { health: 20, foodLevel: 20, air: 300, maxAir: 300, onGround: true },
		inventory: { selectedSlot: 0, items: [...bag].map(([slot, count]) => ({ ...item(count), slot })) }, entities: [], blocks: [],
		nearbyContainers: [{ ...CHEST, blockId: 'minecraft:chest', distance: 1.6, withinInteractionRange: true, capabilities: ['transfer_container'] }] });
	const runtime = new NativeToolRuntime({ kitHabit: true, registry: { get: () => record }, trace: () => {},
		requestObservation: async () => ({ observation: observation(), eventSequence: ++sequence }),
		inspectObservation: async (_r, query) => {
			if (query.section !== 'menu') return { section: query.section, entries: [], coverage: { hasMore: false }, eventSequence: ++sequence };
			if (!open) return { section: 'menu', eventSequence: ++sequence, coverage: { hasMore: false }, menu: { menuId: 'minecraft:inventory', containerId: 0, stateId: 0, slotCount: 46 }, entries: [] };
			const entries = Array.from({ length: query.limit }, (_, i) => query.offset + i).filter((slot) => slot < 63).map((slot) => ({ slot, ...item(slot < 27 ? chest.get(slot) ?? 0 : 0) }));
			return { section: 'menu', eventSequence: ++sequence, coverage: { hasMore: true, nextOffset: query.offset + entries.length }, menu: { menuId: 'minecraft:generic_9x3', containerId: 3, stateId, slotCount: 63 }, entries };
		},
		bridge: { send: async (type, _agent, payload) => {
			if (type !== 'action_command') return;
			const { actionType, arguments: args } = payload;
			sent.push(actionType);
			let message;
			if (actionType === 'interact_block') { assert.deepEqual([args.x, args.y, args.z], [2, 64, 0]); open = true; }
			if (actionType === 'menu_click') {
				assert.equal(args.stateId, stateId);
				const slot = args.slot - 27 - 27;
				assert.equal(bag.get(slot), args.expectedCount);
				put(chest, 0, bag.get(slot)); bag.delete(slot);
				stateId += 2; message = `Vanilla QUICK_MOVE input applied once; containerId=3, stateId=${stateId}; menu state changed`;
			}
			if (actionType === 'menu_transfer') { put(chest, args.sourceSlot, -args.count); put(bag, args.destinationSlot - 54, args.count); stateId += 2; }
			if (actionType === 'menu_close') { assert.equal(args.stateId, stateId); open = false; }
			queueMicrotask(() => runtime.onActionResult(record, { actionId: payload.actionId, goalRevision: 1, state: 'SUCCEEDED', reasonCode: 'ACTION_COMPLETED', executionStarted: true, ...(message ? { message } : {}) }));
		} } });
	runtime.updateObservation(record, observation(), { eventSequence: sequence });
	const step = (callId, target) => runtime.execute({ agentId: record.agentId, goalRevision: 1, turnId: 't', callId, tool: normalizeMinecraftToolCall('do_step', { verb: 'chest', target, why: 'home' }) }, record);
	try {
		const away = await step('c1', { do: 'put', items: ['iron_ingot'] });
		assert.deepEqual([away.state, away.reasonCode, chest.get(0), bag.size, open], ['SUCCEEDED', 'PUT_IN_CHEST', 48, 0, false], JSON.stringify(away));
		assert.deepEqual(sent, ['interact_block', 'menu_click', 'menu_click', 'menu_close'], 'one read before and after, no kit trip');
		const back = await step('c2', { do: 'take', items: ['iron_ingot*15'] });
		assert.deepEqual([back.reasonCode, chest.get(0), [...bag.values()], open], ['TAKEN_FROM_CHEST', 33, [15], false], JSON.stringify(back));
		assert.match(back.message, /33 iron_ingot/);
	} finally { await runtime.dispose(record.agentId, 'test_complete'); }
});
