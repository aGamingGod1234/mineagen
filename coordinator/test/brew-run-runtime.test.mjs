import assert from 'node:assert/strict';
import test from 'node:test';

// The switch is read as the tool is built, so it is set before the tool is loaded.
process.env.MINEAGEN_SKILLS_BREW = 'on';
const { NativeToolRuntime } = await import('../src/native-tool-runtime.mjs');
const { adaptObservation } = await import('../src/observation-adapter.mjs');
const { MINECRAFT_DYNAMIC_TOOLS, normalizeMinecraftToolCall } = await import('../src/native-minecraft-tools.mjs');
const order = (target) => normalizeMinecraftToolCall('do_step', { verb: 'brew', target, why: 'fire in the Nether' });

// do_step brew on the production path: the same runtime, menu reads and body actions a game uses, at a burning stand.
test('do_step brew brews one bottle through the runtime, telling water from other potions by the name in the bag', { timeout: 60_000 }, async () => {
	const record = { agentId: 'brew-agent', goalRevision: 1, provider: 'codex', model: 'gpt-6.1-sol', reasoningEffort: 'low', serviceTier: 'default' };
	let sequence = 1, open = false, stateId = 0, looks = 0;
	const NAMES = { water: 'Water Bottle', awkward: 'Awkward Potion', fire: 'Potion of Fire Resistance', healing: 'Potion of Healing' }, NEXT = { water: ['nether_wart', 'awkward'], awkward: ['magma_cream', 'fire'] };
	const bag = new Map([[3, 'healing'], [4, 'water'], [9, 'nether_wart'], [10, 'magma_cream']]), stand = [null, null, null, null, null];
	const sent = [];
	const item = (name) => (name === null || name === undefined ? 'air' : NAMES[name] ? 'potion' : name);
	const observation = () => adaptObservation({ ready: true, position: { x: 0.5, y: 64, z: 0.5 }, view: { yaw: 0, pitch: 0 }, world: { dimension: 'minecraft:overworld', gameTime: 1000, dayTime: 1000, raining: false, thundering: false }, player: { health: 20, foodLevel: 20, onGround: true },
		inventory: { selectedSlot: 0, items: [...bag].map(([slot, name]) => ({ slot, itemId: `minecraft:${item(name)}`, count: 1 })) }, blocks: [{ blockId: 'minecraft:brewing_stand', x: 2, y: 64, z: 0 }], entities: [] });
	const row = (slot, name) => ({ slot, itemId: `minecraft:${item(name)}`, count: name ? 1 : 0, fingerprint: name ?? 'none', tooltip: name ? [NAMES[name] ?? name] : [] });
	const menu = (query) => {
		if (open && ++looks % 2 === 0) for (const [slot, name] of stand.slice(0, 3).entries()) if (name && NEXT[name]?.[0] === stand[3]) { stand[slot] = NEXT[name][1]; stand[3] = null; }
		const all = open ? stand.map((name, slot) => row(slot, name)) : Array.from({ length: 46 }, (_, slot) => row(slot, slot >= 36 ? bag.get(slot - 36) : bag.get(slot)));
		const entries = all.slice(query.offset, query.offset + query.limit), end = query.offset + entries.length;
		return { section: 'menu', eventSequence: ++sequence, coverage: { hasMore: end < all.length, nextOffset: end }, menu: open ? { menuId: 'minecraft:brewing_stand', containerId: 3, stateId, slotCount: 41, details: { fuel: 7, brewingTicks: 0 } }
			: { menuId: 'minecraft:inventory', containerId: 0, stateId: 0, slotCount: 46, details: {} }, entries };
	};
	const runtime = new NativeToolRuntime({ kitHabit: true, registry: { get: () => record }, trace: () => {},
		requestObservation: async () => ({ observation: observation(), eventSequence: ++sequence }),
		inspectObservation: async (_r, query) => (query.section === 'menu' ? menu(query) : { section: query.section, entries: [], coverage: { hasMore: false }, eventSequence: ++sequence }),
		bridge: { send: async (type, _agent, payload) => {
			if (type !== 'action_command') return;
			const args = payload.arguments;
			sent.push(payload.actionType);
			stateId += 1;
			if (payload.actionType === 'interact_block') open = true;
			if (payload.actionType === 'menu_transfer') { const slot = args.sourceSlot >= 32 ? args.sourceSlot - 32 : args.sourceSlot + 4; stand[args.destinationSlot] = bag.get(slot); bag.delete(slot); }
			if (payload.actionType === 'menu_click') { bag.set(4, stand[args.slot]); stand[args.slot] = null; }
			if (payload.actionType === 'menu_close') open = false;
			queueMicrotask(() => runtime.onActionResult(record, { actionId: payload.actionId, goalRevision: 1, state: 'SUCCEEDED', reasonCode: 'ACTION_COMPLETED', executionStarted: true }));
		} } });
	runtime.updateObservation(record, observation(), { eventSequence: sequence });
	try {
		const result = await runtime.execute({ agentId: record.agentId, goalRevision: 1, turnId: 't', callId: 'c1', tool: order({ potion: 'fire resistance', count: 1 }) }, record);
		assert.equal(result.reasonCode, 'BREWED', JSON.stringify(result));
		assert.deepEqual([bag.get(3), bag.get(4), open], ['healing', 'fire', false]);
		assert.deepEqual(stand, [null, null, null, null, null]);
		assert.deepEqual(sent.filter((type) => type !== 'wait'), ['interact_block', 'menu_transfer', 'menu_transfer', 'menu_transfer', 'menu_click', 'menu_close']);
	} finally { await runtime.dispose(record.agentId, 'test_complete'); }
});

test('the verb is offered with the switch on, and its target is checked', () => {
	const step = MINECRAFT_DYNAMIC_TOOLS.find((row) => row.name === 'do_step');
	assert.ok(step.inputSchema.properties.verb.enum.includes('brew'));
	assert.equal(step.inputSchema.properties.verb.enum.includes('enchant'), false);
	assert.deepEqual(order({ potion: 'Potion of Swiftness', count: 2, x: 1, y: 64, z: -3 }).arguments.brew, { potion: 'swiftness', x: 1, y: 64, z: -3 });
	for (const target of [{}, { potion: 'luck' }, { potion: 'water' }, { potion: 'healing', count: 4 }, { potion: 'healing', x: 1 }]) assert.throws(() => order(target), JSON.stringify(target));
});
