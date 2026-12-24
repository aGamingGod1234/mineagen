import test from 'node:test';
import assert from 'node:assert/strict';
import { minecraftCapabilities, normalizeMinecraftToolCall } from '../src/native-minecraft-tools.mjs';
import { isNativeBodyTool } from '../src/codex-service.mjs';

test('gather normalizes to a body tool with defaults, carried reflexes and bare ids', () => {
	assert.deepEqual(normalizeMinecraftToolCall('gather', { itemId: 'oak_log', count: 6 }),
		{ kind: 'gather', arguments: { itemId: 'minecraft:oak_log', count: 6, blockIds: ['minecraft:oak_log'], radius: 16, timeoutMs: 120_000 } });
	const coal = normalizeMinecraftToolCall('gather', { itemId: 'minecraft:coal', count: 8, blockIds: ['coal_ore', 'minecraft:deepslate_coal_ore'], radius: 24 });
	assert.deepEqual(coal.arguments.blockIds, ['minecraft:coal_ore', 'minecraft:deepslate_coal_ore']);
	assert.ok(isNativeBodyTool(coal), 'a body tool: it owns the player while it runs');
	const carried = normalizeMinecraftToolCall('gather', { itemId: 'oak_log', count: 2, reflexes: [{ id: 'g-lava', kind: 'trigger', when: { type: 'in_lava' }, do: { type: 'leave_lava' } }] });
	assert.equal(carried.reflexes.length, 1);
	assert.throws(() => normalizeMinecraftToolCall('gather', { itemId: 'oak_log', count: 0 }));
	assert.throws(() => normalizeMinecraftToolCall('gather', { itemId: 'oak_log', count: 6, x: 1 }));
});

test('gather stops NO_TOOL when a break drops nothing for want of the right tool', async () => {
	const { NativeToolRuntime } = await import('../src/native-tool-runtime.mjs');
	const { goalSpecFingerprint } = await import('../src/goal-spec.mjs');
	const fields = { originalRequest: 'get cobblestone', predicate: { type: 'inventory_contains', itemId: 'minecraft:cobblestone', count: 3 }, createdAtTick: 10 };
	const record = () => ({ agentId: 'agent-a', provider: 'codex', model: 'gpt-5.6-sol', reasoningEffort: 'low', serviceTier: 'fast',
		goalRevision: 3, currentGoal: fields.originalRequest, currentGoalSpec: { ...fields, fingerprint: goalSpecFingerprint(fields) } });
	const observation = { player: { x: 0.5, y: 64, z: 0.5, yaw: 0, pitch: 0, health: 20 }, world: { dimension: 'minecraft:overworld' }, inventory: { items: [] },
		blocks: [0, 1, 2].map((dz) => ({ blockId: 'minecraft:stone', x: 1, y: 64, z: dz, visible: true })), items: [] };
	const commands = [];
	let runtime, sequence = 1;
	runtime = new NativeToolRuntime({
		bridge: { send: async (type, agentId, payload) => {
			if (type !== 'action_command') return;
			commands.push(payload.actionType);
			queueMicrotask(() => runtime.onActionResult(record(), { actionId: payload.actionId, goalRevision: payload.goalRevision, state: 'SUCCEEDED',
				reasonCode: payload.actionType === 'break_block' ? 'BLOCK_BROKEN' : 'ACTION_COMPLETED',
				message: payload.actionType === 'break_block' ? 'Broken with hand; no block drops without correct tool/tier, needs any pickaxe; no drops seen' : 'Action completed' }));
		} },
		requestObservation: async (_record, { afterEventSequence }) => ({ eventSequence: Math.max(afterEventSequence, sequence++) + 1, observation: structuredClone(observation) }),
	});
	runtime.updateObservation(record(), structuredClone(observation), { eventSequence: 1 });
	const tool = normalizeMinecraftToolCall('gather', { itemId: 'cobblestone', count: 3, blockIds: ['stone'], timeoutMs: 30_000 });
	const result = await runtime.execute({ agentId: 'agent-a', goalRevision: 3, turnId: 'turn-1', callId: 'call-1', tool }, record());
	const state = result.state ?? result.result?.state, reasonCode = result.reasonCode ?? result.result?.reasonCode;
	assert.equal(reasonCode, 'NO_TOOL', JSON.stringify(result).slice(0, 600));
	assert.equal(state, 'FAILED');
	assert.equal(commands.filter((type) => type === 'break_block').length, 1, 'one break, not a block punched after block');
});

// A far-sight search that names stone (bulk terrain) is refused whole by the server.
test('gather walks to a remembered placed block and never sends bulk terrain to the far-sight search', async () => {
	const { NativeToolRuntime } = await import('../src/native-tool-runtime.mjs');
	const record = () => ({ agentId: 'agent-v', provider: 'codex', model: 'test-model', reasoningEffort: 'low', serviceTier: 'fast', goalRevision: 3, currentGoal: 'get cobblestone' });
	const world = { worldId: 'w1', dimension: 'minecraft:overworld' };
	const state = { x: 0.5, cobble: 0, broken: false };
	const observe = () => ({ player: { x: state.x, y: 64, z: 0.5, yaw: 0, pitch: 0, health: 20 }, world, items: [],
		inventory: { items: state.cobble > 0 ? [{ slot: 0, itemId: 'minecraft:cobblestone', count: state.cobble }] : [] },
		blocks: state.x > 10 && !state.broken ? [{ blockId: 'minecraft:cobblestone', x: 14, y: 64, z: 0, visible: true }] : [] });
	const sent = [];
	let runtime, sequence = 1;
	runtime = new NativeToolRuntime({
		bridge: { send: async (type, _agentId, payload) => {
			sent.push({ type, payload });
			if (type !== 'action_command') return;
			if (['move_to', 'navigate_to', 'travel_to'].includes(payload.actionType)) state.x = 12.5;
			if (payload.actionType === 'break_block') { state.broken = true; state.cobble = 1; }
			queueMicrotask(() => runtime.onActionResult(record(), { actionId: payload.actionId, goalRevision: payload.goalRevision, state: 'SUCCEEDED',
				reasonCode: payload.actionType === 'break_block' ? 'BLOCK_BROKEN' : 'ACTION_COMPLETED', message: 'done' }));
		} },
		requestObservation: async (_record, { afterEventSequence }) => ({ eventSequence: Math.max(afterEventSequence, sequence++) + 1, observation: observe() }),
	});
	// Seen earlier from the plaza: a village wall's cobblestone 14 blocks off, now out of the local scan.
	runtime.updateObservation(record(), { ...observe(), sighted: { resources: [{ blockId: 'minecraft:cobblestone', x: 14, y: 64, z: 0, distance: 13.5, bearing: 0, count: 6 }] } }, { eventSequence: 1 });
	const tool = normalizeMinecraftToolCall('gather', { itemId: 'cobblestone', count: 1, blockIds: ['cobblestone', 'stone'], radius: 24, timeoutMs: 30_000 });
	const result = await runtime.execute({ agentId: 'agent-v', goalRevision: 3, turnId: 'turn-1', callId: 'call-1', tool }, record());
	const reasonCode = result.reasonCode ?? result.result?.reasonCode;
	assert.equal(reasonCode, 'GATHER_DONE', JSON.stringify(result).slice(0, 600));
	assert.ok(!JSON.stringify(sent).includes('blocks:minecraft:stone'), 'no search names bulk terrain');
	const actions = sent.filter((entry) => entry.type === 'action_command').map((entry) => entry.payload.actionType);
	assert.ok(actions.indexOf('break_block') > 0 && actions.slice(0, actions.indexOf('break_block')).some((type) => /move|navigate|travel/.test(type)), actions.join(','));
});

// The server already publishes a sample in each action result's tick.
test('gather looks at the sample the server publishes with each break instead of asking for another collect', async () => {
	const { NativeToolRuntime } = await import('../src/native-tool-runtime.mjs');
	const record = () => ({ agentId: 'agent-g', provider: 'codex', model: 'test-model', reasoningEffort: 'low', serviceTier: 'fast', goalRevision: 3, currentGoal: 'get logs' });
	const world = { worldId: 'w1', dimension: 'minecraft:overworld' };
	const logs = new Set(['1,64,0', '1,65,0', '1,66,0', '1,67,0', '1,68,0']);
	let held = 0, sequence = 1, requests = 0, breaks = 0;
	const observe = () => ({ player: { x: 0.5, y: 64, z: 0.5, yaw: 0, pitch: 0, health: 20 }, world, items: [],
		inventory: { items: held > 0 ? [{ slot: 0, itemId: 'minecraft:oak_log', count: held }] : [] },
		blocks: [...logs].map((key) => { const [x, y, z] = key.split(',').map(Number); return { blockId: 'minecraft:oak_log', x, y, z, visible: true }; }) });
	let runtime;
	runtime = new NativeToolRuntime({
		bridge: { send: async (type, _agentId, payload) => {
			if (type !== 'action_command') return;
			if (payload.actionType === 'break_block') {
				breaks += 1;
				logs.delete(`${payload.arguments.x},${payload.arguments.y},${payload.arguments.z}`);
				held += 1;
			}
			// As the bridge does: the result, then the observation published in the same tick.
			queueMicrotask(() => {
				runtime.onActionResult(record(), { actionId: payload.actionId, goalRevision: payload.goalRevision, state: 'SUCCEEDED', reasonCode: payload.actionType === 'break_block' ? 'BLOCK_BROKEN' : 'ACTION_COMPLETED', message: 'done' });
				runtime.updateObservation(record(), observe(), { eventSequence: ++sequence });
			});
		} },
		requestObservation: async (_record, { afterEventSequence }) => { requests += 1; return { eventSequence: Math.max(afterEventSequence, sequence++) + 1, observation: observe() }; },
	});
	runtime.updateObservation(record(), observe(), { eventSequence: 1 });
	const tool = normalizeMinecraftToolCall('gather', { itemId: 'oak_log', count: 5, timeoutMs: 30_000 });
	const result = await runtime.execute({ agentId: 'agent-g', goalRevision: 3, turnId: 'turn-1', callId: 'call-1', tool }, record());
	assert.equal(result.reasonCode ?? result.result?.reasonCode, 'GATHER_DONE', JSON.stringify(result).slice(0, 600));
	assert.equal(breaks, 5);
	assert.equal(requests, 1, `${requests} observation requests for ${breaks} breaks`);
});

async function floorGather({ refusal = {}, change = () => {}, walk = true, retry = true } = {}) {
	const { NativeToolRuntime } = await import('../src/native-tool-runtime.mjs');
	const record = { agentId: 'gatherer', provider: 'codex', model: 'test-model', reasoningEffort: 'low', serviceTier: 'fast', goalRevision: 3, currentGoal: 'get cobblestone' };
	const target = { x: -2, y: 63, z: 1, blockId: 'minecraft:stone' };
	const support = { ...target, x: -1, blockId: 'minecraft:deepslate', placeableFaces: ['up'], replaceable: false,
		boundsTruncated: false, bounds: [{ minX: 0, minY: 0, minZ: 0, maxX: 1, maxY: 1, maxZ: 1 }] };
	const o = { world: { worldId: 'world', dimension: 'minecraft:overworld' }, player: { x: -1.5, y: 64, z: 1.5,
		health: 20, onGround: true, threats: [] }, inventory: { items: [] }, blocks: [target, support], items: [] };
	const gain = () => { o.inventory.items = [{ itemId: 'minecraft:cobblestone', count: 1 }]; };
	const commands = [];
	let digs = 0, current = record;
	const runtime = new NativeToolRuntime({
		registry: { get: () => current },
		bridge: { send: async (type, agent, command) => {
			if (type !== 'action_command') return;
			commands.push(command);
			const { actionId, actionType, goalRevision } = command;
			let result = { state: 'SUCCEEDED', reasonCode: 'ACTION_COMPLETED', executionStarted: true, physicalAttempted: true };
			if (actionType === 'break_block') {
				if (++digs === 1 || !retry) result = { state: 'FAILED', reasonCode: 'UNSEEN_BELOW', executionStarted: false, physicalAttempted: false,
					actionObservation: { target: { kind: 'block', position: { x: -2, y: 63, z: 1 }, expectedId: target.blockId, currentId: target.blockId, worldChanged: false } }, ...refusal };
				else { gain(); result.reasonCode = 'BLOCK_BROKEN'; }
			}
			if (actionType === 'navigate_to' && walk) o.player.x = command.arguments.x;
			change({ actionType, o, digs, gain, result, runtime, steer: () => { current = { ...record, goalRevision: 4 }; } });
			queueMicrotask(() => runtime.onActionResult(record, { actionId, actionType, goalRevision, ...result }));
		} },
		requestObservation: async (_, { afterEventSequence }) => ({ eventSequence: afterEventSequence + 1, observation: structuredClone(o) }),
	});
	runtime.updateObservation(record, structuredClone(o), { eventSequence: 1 });
	const tool = normalizeMinecraftToolCall('gather', { itemId: 'cobblestone', count: 1, blockIds: ['stone'] });
	const result = await runtime.execute({ agentId: record.agentId, goalRevision: 3, turnId: 'turn', callId: 'call', tool }, record);
	return { result, commands, digs, walks: commands.filter(c => c.actionType === 'navigate_to').length };
}

test('gather steps onto a seen neighbour only after the floor gate refused, then breaks the original block once', async () => {
	const { result, commands } = await floorGather();
	assert.deepEqual(commands.map(c => c.actionType), ['look_at', 'break_block', 'navigate_to', 'look_at', 'break_block']);
	assert.equal(result.reasonCode, 'GATHER_DONE');
	assert.equal(result.broken, 1);
	const walk = commands[2].arguments;
	assert.deepEqual([walk.x, walk.y, walk.z, walk.sprint], [-0.5, 64, 1.5, false]);
	for (const { arguments: a } of [commands[1], commands[4]]) {
		assert.deepEqual([a.x, a.y, a.z, a.expectedBlockId], [-2, 63, 1, 'minecraft:stone']);
		assert.equal(a.acceptLavaRisk, undefined);
	}
});

test('gather needs an unattempted matching refusal and a currently seen, safe, clear stance', async () => {
	for (const refusal of [{ reasonCode: 'PROTECTION_DENIED' }, { physicalAttempted: true }, { executionStarted: true },
		{ physicalAttempted: undefined }, { actionObservation: undefined }]) assert.equal((await floorGather({ refusal })).walks, 0);
	for (const unsafe of [o => { o.blocks[1].blockId = 'minecraft:stone_slab'; }, o => { o.blocks[1].blockId = 'minecraft:oak_fence'; },
		o => { o.blocks[1].blockId = 'minecraft:magma_block'; }, o => { o.blocks[1].placeableFaces = []; },
		o => { o.blocks[1].bounds[0].maxY = 0.5; }, o => { o.blocks[1].boundsTruncated = true; }, o => { o.blocks[1].stale = true; },
		o => { o.velocity = { x: 0.2, z: 0 }; }, o => { o.blocks[1].fluid = { type: 'minecraft:water' }; },
		o => o.blocks.push({ ...o.blocks[1], y: 65 }), o => { o.player.onGround = false; }, o => { o.player.heardLava = { distance: 3 }; },
		o => { o.continuity = { rememberedSections: ['blocks'] }; }, o => { o.player.threats = [{ distance: 3, type: 'minecraft:zombie' }]; }]) {
		const run = await floorGather({ change: ({ o, digs }) => { if (digs) unsafe(o); } });
		assert.equal(run.walks, 0, String(unsafe));
	}
});

test('gather checks the arrival, danger, inventory, target and support again before swinging, with one retry at most', async () => {
	assert.equal((await floorGather({ walk: false })).digs, 1);
	for (const change of [({ o }) => { o.player.onFire = true; }, ({ o }) => { o.player.health--; }, ({ o }) => { o.world.worldId = 'elsewhere'; },
		({ o }) => { o.blocks[0].blockId = 'minecraft:dirt'; }, ({ o }) => { o.blocks.pop(); }, ({ gain }) => gain(),
		({ o }) => { o.player.threats = [{ type: 'minecraft:zombie', distance: 1 }]; }]) {
		const run = await floorGather({ change: (ctx) => { if (ctx.actionType === 'look_at' && ctx.digs) change(ctx); } });
		assert.equal(run.walks, 1);
		assert.equal(run.digs, 1, String(change));
	}
	const stopped = await floorGather({ retry: false });
	assert.equal(stopped.digs, 2);
	assert.equal(stopped.walks, 1);
});

test('gather stops for an interrupted or unverified walk and counts no success for a lost drop', async () => {
	const interrupted = await floorGather({ change: ({ actionType, runtime }) => {
		if (actionType === 'navigate_to') runtime.interruptBlockingTool('gatherer');
	} });
	assert.equal(interrupted.commands.at(-1).actionType, 'navigate_to');
	const unverified = await floorGather({ change: ({ actionType, result }) => {
		if (actionType === 'navigate_to') delete result.physicalAttempted;
	} });
	assert.equal(unverified.commands.at(-1).actionType, 'navigate_to');
	const lost = await floorGather({ change: ({ digs, o }) => { if (digs === 2) o.inventory.items = []; } });
	assert.equal(lost.digs, 2, 'do not mine a stale sighting of the removed block');
	assert.equal(lost.result.state, 'FAILED');
	assert.equal(lost.result.held, 0);
});

test('gather keeps an adjacent wanted block ahead of a walk and never follows a superseded order', async () => {
	const beside = await floorGather({ change: ({ digs, o }) => { if (digs === 1) o.blocks[1].blockId = 'minecraft:stone'; } });
	assert.equal(beside.walks, 0);
	assert.equal(beside.commands.at(-1).arguments.x, -1);
	await assert.rejects(floorGather({ change: ({ actionType, steer }) => { if (actionType === 'navigate_to') steer(); } }), { code: 'STALE_NATIVE_TOOL' });
	const mismatch = await floorGather({ change: ({ digs, result }) => {
		if (digs === 1 && result.actionObservation) result.actionObservation.target.position.x++;
	} });
	assert.equal(mismatch.walks, 0);
});

for (const [name, near] of [
	['lava heard', (o) => { o.player.heardLava = { distance: 11 }; }],
	['lava seen a moment ago', (o) => { o.player.lavaSeen = { distance: 9 }; }],
	['a recent hit', (o) => { o.player.recentDamage = { source: 'fall' }; }],
	['a zombie close by', (o) => { o.player.threats = [{ type: 'minecraft:zombie', distance: 3 }]; }],
]) test(`${name} does not end a gather while another wanted block is in reach`, async () => {
	const { result, commands, walks } = await floorGather({ change: ({ digs, o }) => {
		if (digs === 1) o.blocks[1].blockId = 'minecraft:stone';
		near(o);
	} });
	assert.equal(walks, 0);
	assert.equal(commands.at(-1).arguments.x, -1);
	assert.equal(result.reasonCode, 'GATHER_DONE');
});

test('a failed step aside goes on to the next wanted block', async () => {
	const { result, commands } = await floorGather({ walk: false, change: ({ actionType, o, result }) => {
		if (actionType !== 'navigate_to') return;
		Object.assign(result, { state: 'FAILED', reasonCode: 'NO_PATH' });
		o.blocks.push({ ...o.blocks[0], x: -2, z: 2 });
	} });
	assert.deepEqual([commands.at(-1).arguments.x, commands.at(-1).arguments.z], [-2, 2]);
	assert.equal(result.reasonCode, 'GATHER_DONE');
});

test('danger or a lost footing after the step aside goes on to the next wanted block', async () => {
	for (const spoil of [(o) => { o.player.heardLava = { distance: 11 }; }, (o) => { o.player.recentDamage = { source: 'fall' }; },
		(o) => { o.player.threats = [{ type: 'minecraft:zombie', distance: 3 }]; }, (o) => { o.blocks.splice(0, 1); }]) {
		const { result, commands, walks } = await floorGather({ change: ({ actionType, o, digs }) => {
			if (actionType !== 'look_at' || digs !== 1 || o.blocks.some((b) => b.z === 2)) return;
			o.blocks.push({ ...o.blocks[0], x: -1, z: 2 });
			spoil(o);
		} });
		assert.equal(walks, 1, String(spoil));
		assert.deepEqual([commands.at(-1).actionType, commands.at(-1).arguments.x, commands.at(-1).arguments.z], ['break_block', -1, 2], String(spoil));
		assert.equal(result.reasonCode, 'GATHER_DONE', String(spoil));
	}
});
