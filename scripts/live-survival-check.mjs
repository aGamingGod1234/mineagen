// A fixed planner gathers a log, orders two ore checks and asks for a respawn after a deliberate death.
// The normal Survival runtime handles the refusal, new footing, second dig and pickup.
import assert from 'node:assert/strict';
import { once } from 'node:events';
import { readFileSync } from 'node:fs';
import { setTimeout as sleep } from 'node:timers/promises';
import { AgentRegistry } from '../coordinator/src/agent-registry.mjs';
import { parseInventory } from '../coordinator/src/benchmark/checkpoint.mjs';
import { idleProvider } from '../coordinator/src/decision-eval/replay-harness.mjs';
import { defaultModel } from '../coordinator/src/default-models.mjs';
import { createDynamicCoordinator } from '../coordinator/src/dynamic-main.mjs';
import { HeadlessRconClient } from '../coordinator/src/headless-rcon.mjs';
import { normalizeMinecraftToolCall } from '../coordinator/src/native-minecraft-tools.mjs';
import { PlanningScheduler } from '../coordinator/src/planning-scheduler.mjs';
import { MultiplexedServerBridge } from '../coordinator/src/protocol-v2.mjs';
import { replyNumber, scoreboardCounter } from './quality/lib/damage-counter.mjs';
import { ScriptedPlanner } from './quality/lib/scripted-planner.mjs';

const { rconPort, rconPassword, bridgePort, bridgeSecret } = JSON.parse(readFileSync(0, 'utf8'));
const rcon = new HeadlessRconClient({ port: rconPort, password: rconPassword });
const command = async text => (await rcon.command(text)).text;
const connection = { port: bridgePort, secret: bridgeSecret };
const bridge = new MultiplexedServerBridge(connection, {});
// The coordinator's clock trails the server's saved registration. Exercise planning and physical actions under skew.
const registry = new AgentRegistry({ now: () => Date.now() - 8 * 3_600_000 });
const model = defaultModel('codex');
const goal = 'Collect the log and iron safely';
const name = 'Probe';

class SurvivalPlanner extends ScriptedPlanner {
	async requestGoalSpec({ request }) {
		return { requestId: request.requestId, summary: goal, predicate: { type: 'operator_confirmed' } };
	}
	async run(request) {
		await seen(request, { x: 0, y: 79, z: 0, blockId: 'minecraft:oak_log' }, 'a view of the log');
		const hidden = hideDrop();
		await super.run(request);
		if (this.results[0]?.state !== 'SUCCEEDED') {
			// The result names only the last reason. What each step of the order did, and what the bot saw last, say why.
			for (const row of terminals) console.error('Step:', JSON.stringify(row).slice(0, 1500));
			console.error('The last view:', JSON.stringify(lastView)?.slice(0, 4000));
		}
		assert.equal(this.results[0]?.state, 'SUCCEEDED', JSON.stringify(this.results));
		await until(() => commands.length && commands.length === acknowledgements.length, 'gather acknowledgements');
		const moved = await hidden;
		console.error(/^Modified entity data/.test(moved) ? 'The log lay behind the lip.'
			: `The log was gone before it could be moved, so this game does not test the lip: ${moved}`);
		await world(1);
		gathered(request.agentId, request.goalRevision);
		await checkMining(request);
	}
	async interrupt(agentId) {
		// Release any idle follow-up turn when the coordinator reports death.
		for (const turn of this.turns) {
			if (turn.request.agentId === agentId) turn.finish({ status: 'interrupted', toolCalls: 0 });
		}
	}
}

const planner = new SurvivalPlanner(registry, {
	calls: [{ name: 'do_step', arguments: { verb: 'gather', target: { itemId: 'oak_log', count: 1, radius: 4, timeoutMs: 20000 }, why: goal } }],
	budgetMs: 40000, log() {},
});
const coordinator = createDynamicCoordinator({ bridge: connection,
	codex: { controlProtocol: 'native_tools', launchProfile: { agentId: 'coordinator', model, reasoningEffort: 'low', serviceTier: 'default' } },
}, { env: {}, bridge, registry, planner, scheduler: new PlanningScheduler(), codexService: idleProvider, memoryDirectory: null,
	traceWriter: { write() {} } });

const commands = [], terminals = [], acknowledgements = [], errors = [], lifecycle = [];
coordinator.on('runtimeError', error => errors.push(`${bridge.ready ? 'connected' : 'not connected'}: ${error.message}`));
bridge.on('goal_control', event => lifecycle.push(event));
const send = bridge.send.bind(bridge);
bridge.send = async (type, agentId, payload, ...rest) => {
	const sent = await send(type, agentId, payload, ...rest);
	if (type === 'action_command') commands.push({ agentId, ...payload });
	if (type === 'action_result_ack') acknowledgements.push({ agentId, ...payload });
	return sent;
};
bridge.on('action_result', ({ agentId, payload }) => terminals.push({ agentId, ...payload }));
let lastView = null;
bridge.on('observation', ({ payload }) => { lastView = payload; });

// The bot digs the log from the block west of it, one block higher. A log that lands at the west wall of that hole is
// behind the lip, out of the bot's view; by chance that is about 1 game in 50. Put it there every time.
async function hideDrop() {
	await new Promise(resolve => bridge.on('action_result', ({ payload }) => {
		if (payload.actionType === 'break_block' && payload.state === 'SUCCEEDED') resolve();
	}));
	return command('execute positioned 0.5 79 0.5 as @e[type=item,distance=..3] run data merge entity @s {Motion:[0.0d,0.0d,0.0d],Pos:[0.13d,79.0d,0.5d]}');
}

async function until(predicate, label, timeout = 10000) {
	const end = Date.now() + timeout;
	do {
		if (await predicate()) return;
		await sleep(50);
	} while (Date.now() < end);
	throw new Error('Timed out waiting for ' + label);
}

async function gameTick() {
	const reply = await command('time query gametime');
	const tick = Number(/time is (\d+)/i.exec(reply)?.[1]);
	assert.ok(Number.isSafeInteger(tick), 'Minecraft did not report its tick count');
	return tick;
}

// Nothing is ordered during these waits: they pass game ticks, so the server may run them as fast as it can.
async function passTicks(count, label) {
	const end = await gameTick() + count;
	await command('tick rate 200');
	try { await until(async () => await gameTick() >= end, label, 25000); }
	finally { await command('tick rate 20'); }
}

const criteria = { mine: 'minecraft.mined:minecraft.oak_log', pickup: 'minecraft.picked_up:minecraft.oak_log',
	damage: 'minecraft.custom:minecraft.damage_taken', deaths: 'deathCount' };
async function world(expected) {
	assert.match(await command('execute if entity @a[name=Probe,gamemode=survival]'), /passed/i);
	assert.equal(replyNumber(await command('data get entity Probe Health')), 20);
	assert.match(await command('execute if block 0 79 0 minecraft:' + (expected ? 'air' : 'oak_log')), /passed/i);
	const bag = parseInventory(await command('data get entity Probe Inventory'));
	assert.ok(bag.some(item => item.id === 'minecraft:iron_axe'));
	assert.equal(bag.filter(item => item.id === 'minecraft:oak_log').reduce((n, item) => n + item.count, 0), expected);
	for (const objective of Object.keys(criteria)) {
		const count = await scoreboardCounter(command, name, objective);
		assert.equal(count, ['mine', 'pickup'].includes(objective) ? expected : 0, objective);
	}
}

function receipts(agentId) {
	assert.ok(commands.length > 0);
	const key = row => JSON.stringify([row.agentId, row.goalRevision, row.actionId]);
	for (const rows of [commands, terminals, acknowledgements]) {
		assert.equal(new Set(rows.map(key)).size, rows.length);
		assert.deepEqual(rows.map(key).sort(), commands.map(key).sort());
	}
	const steps = commands.map(c => {
		assert.equal(c.agentId, agentId);
		for (const id of [c.actionId, c.traceId]) assert.ok(typeof id === 'string' && id.length > 0);
		const t = terminals.find(row => key(row) === key(c));
		assert.equal(t.actionType, c.actionType);
		assert.equal(t.traceId, c.traceId);
		if (t.executionStarted) {
			const { acceptedAtEpochMs, startedAtEpochMs, startedTick, endedTick } = t.timing ?? {};
			const clocks = [acceptedAtEpochMs, startedAtEpochMs, t.observedAtEpochMs, startedTick, endedTick];
			assert.ok(clocks.every(n => Number.isSafeInteger(n) && n > 0), c.actionType + ' missing execution time');
			assert.ok(acceptedAtEpochMs <= startedAtEpochMs && startedAtEpochMs <= t.observedAtEpochMs);
			assert.ok(startedTick <= endedTick);
		}
		return [c.actionType, t.state, t.reasonCode, t.executionStarted, t.physicalAttempted];
	});
	return steps;
}

function gathered(agentId, goalRevision) {
	assert.ok(commands.every(c => c.goalRevision === goalRevision));
	const steps = receipts(agentId);
	console.error('Survival actions', steps);
	const digs = steps.filter(([type]) => type === 'break_block');
	assert.deepEqual(digs, [
		['break_block', 'FAILED', 'UNSEEN_BELOW', false, false],
		['break_block', 'SUCCEEDED', 'BLOCK_BROKEN', true, true],
	]);
	assert.ok(steps.slice(steps.indexOf(digs[0]) + 1, steps.indexOf(digs[1]))
		.some(([type, state, , started, physical]) => type === 'navigate_to' && state === 'SUCCEEDED' && started && physical));
}

// Wait for a first-person view, taken after this call, that holds the block, so every order starts from the same state.
async function seen({ agentId, goalRevision }, wanted, label) {
	const since = await gameTick();
	let found = false;
	const observe = ({ agentId: observer, payload: view }) => {
		if (observer === agentId && view.goalRevision === goalRevision && view.ready && view.world?.gameTime >= since
			&& view.blocks?.some(b => b.x === wanted.x && b.y === wanted.y && b.z === wanted.z && b.blockId === wanted.blockId)) found = true;
	};
	bridge.on('observation', observe);
	try {
		await bridge.send('request_observation', agentId, { goalRevision });
		await until(() => found, label);
	} catch (error) {
		console.error('The last view before giving up:', JSON.stringify(lastView)?.slice(0, 4000));
		throw error;
	} finally {
		bridge.off('observation', observe);
	}
}

// Seed a known pair of ore blocks, then face away until the sight memory expires.
// A second seam behind stone is a negative control. A coordinate cannot grant sight.
async function checkMining(request) {
	const { agentId, goalRevision } = request;
	const mined = 'minecraft.mined:minecraft.iron_ore';
	const picked = 'minecraft.picked_up:minecraft.raw_iron';
	for (const [key, criterion] of [['ore', mined], ['iron', picked]]) {
		await command('scoreboard objectives add ' + key + ' ' + criterion);
		await command('scoreboard players set Probe ' + key + ' 0');
	}
	await command('give Probe stone_pickaxe');
	await command('fill 8 80 -5 8 81 -5 iron_ore');
	await command('fill 8 80 5 8 81 5 iron_ore');
	await command('fill 7 80 3 7 83 7 stone');
	assert.match(await command('execute if block 7 80 5 stone if block 7 81 5 stone'), /passed/i);
	await command('tp Probe 5.5 80 -4.5 -90 15');
	await seen(request, { x: 8, y: 80, z: -5, blockId: 'minecraft:iron_ore' }, 'a view of the exposed ore');
	await command('tp Probe 5.5 80 -4.5 90 10');
	await passTicks(220, 'short-term sight memory to expire');
	for (const [callId, z, expected] of [['covered', 5, 0], ['exposed', -5, 2]]) {
		await command(`tp Probe 5.5 80 ${z + 0.5} 90 10`);
		assert.match(await command('execute if entity @a[name=Probe,y_rotation=89..91,gamemode=survival]'), /passed/i);
		assert.match(await command(`execute if block 8 80 ${z} iron_ore if block 8 81 ${z} iron_ore`), /passed/i);
		const before = commands.length;
		const tool = normalizeMinecraftToolCall('do_step', { verb: 'mine', target: { x: 8, y: 80, z, maxBlocks: 2, timeoutMs: 15000 },
			why: 'Recover the two pieces of iron after turning away' });
		const action = await request.executeTool({ agentId, goalRevision, turnId: 'mine-' + callId, callId, tool });
		assert.ok(action.actionId, JSON.stringify(action));
		await until(() => acknowledgements.length === before + 1, callId + ' mining receipt', 20000);
		assert.equal(commands.length, before + 1);
		assert.equal(commands[before].actionId, action.actionId);
		assert.equal(commands[before].goalRevision, goalRevision);
		const steps = receipts(agentId).slice(before);
		console.error('Mining', callId, steps);
		const [type, state, code, started, physical] = steps[0];
		assert.equal(type, 'mine_vein');
		if (expected) {
			assert.deepEqual([state, code, started, physical], ['SUCCEEDED', 'VEIN_MINED', true, true]);
			assert.match(await command(`execute if block 8 80 ${z} air if block 8 81 ${z} air`), /passed/i);
		} else {
			assert.deepEqual([state, code], ['FAILED', 'INVALID_VEIN_TARGET']);
			assert.match(await command('execute if block 7 80 5 stone if block 7 81 5 stone if block 8 80 5 iron_ore if block 8 81 5 iron_ore'), /passed/i);
		}
		for (const key of ['ore', 'iron']) assert.equal(await scoreboardCounter(command, name, key), expected, key);
		const bag = parseInventory(await command('data get entity Probe Inventory'));
		assert.equal(bag.filter(item => item.id === 'minecraft:raw_iron').reduce((n, item) => n + item.count, 0), expected);
		await world(1);
	}
}

// Force a new life only after scoring both tasks. The death turn must be able to
// respawn once. It may never act on the new body using its previous permission.
async function checkRespawn(agentId) {
	const before = commands.length;
	await command('spawnpoint Probe 7 80 0');
	await command('kill Probe');
	const control = operation => lifecycle.find(e => e.agentId === agentId && e.payload.operation === operation);
	const deathTurn = () => planner.turns.find(t => /"trigger"\s*:\s*"player_death"/.test(t.request.input));
	await until(() => control('dead') && deathTurn(), 'a death turn');
	assert.equal(await scoreboardCounter(command, name, 'deaths'), 1);
	const { request, finish } = deathTurn();
	const invoke = (callId, tool) => request.executeTool({ agentId, goalRevision: request.goalRevision,
		turnId: 'death', callId, tool });
	const reply = await invoke('return', normalizeMinecraftToolCall('act', { actionType: 'respawn', arguments: {} }));
	assert.equal(reply.state, 'SUCCEEDED');
	assert.equal(reply.reasonCode, 'VANILLA_RESPAWNED');
	await until(() => control('respawn') && acknowledgements.length === before + 1, 'respawn acknowledgement');
	const stale = await invoke('previous-life', normalizeMinecraftToolCall('observe', {}));
	assert.equal(stale.reasonCode, 'STALE_PLAN');
	finish({ status: 'completed', toolCalls: 2 });
	assert.equal(commands.length, before + 1);
	assert.equal(commands[before].goalRevision, request.goalRevision);
	assert.deepEqual(receipts(agentId).slice(before), [['respawn', 'SUCCEEDED', 'VANILLA_RESPAWNED', true, true]]);
	assert.match(await command('execute positioned 7.5 80 0.5 if entity @a[name=Probe,distance=..1,gamemode=survival]'), /passed/i);
	assert.equal(replyNumber(await command('data get entity Probe Health')), 20);
	assert.equal(await scoreboardCounter(command, name, 'deaths'), 1);
}

// A player may bring the bot back without its model. Check both the committed life and the actual body.
async function checkManualRespawnOffline() {
	await coordinator.stop();
	await until(async () => /\| Disconnected\./.test(await command('mineagen status Probe')), 'the coordinator disconnect');
	await passTicks(65, 'the new body to lose spawn protection');
	const uuid = await command('data get entity Probe UUID');
	assert.match(uuid, /\[I;/);
	await command('kill Probe');
	await until(async () => /\| Dead /.test(await command('mineagen status Probe')), 'a second death while offline');
	assert.equal(await scoreboardCounter(command, name, 'deaths'), 2);
	assert.match(await command('mineagen respawn Probe'), /Respawning Probe/);
	await until(async () => /\| (Disconnected|Paused|Ready)\./.test(await command('mineagen status Probe')), 'a committed manual respawn');
	assert.equal(await command('data get entity Probe UUID'), uuid);
	assert.match(await command('execute positioned 7.5 80 0.5 if entity @a[name=Probe,distance=..1,gamemode=survival]'), /passed/i);
	assert.equal(replyNumber(await command('data get entity Probe Health')), 20);
	assert.equal(await scoreboardCounter(command, name, 'deaths'), 2);
}

try {
	await rcon.connect();
	// The console accepts logins while the server is still starting. The mod opens its bridge port at the end of that
	// start, and only then does the server answer a command, so an answer means the port is open. Connecting earlier
	// is refused once and retried, which this check would count as an error.
	await gameTick();
	await Promise.all([
		once(bridge, 'ready', { signal: AbortSignal.timeout(30000) }),
		coordinator.start(),
	]);
	await command('gamerule minecraft:spawn_mobs false');
	await command('gamerule minecraft:natural_health_regeneration false');
	await command('forceload add -9 -9 9 9');
	await until(async () => /time is/i.test(await command('execute if loaded -9 80 -9 if loaded 9 80 9 if loaded -9 80 9 if loaded 9 80 -9 run time query gametime')), 'platform chunks');
	await command('fill -9 78 -9 9 79 9 stone');
	await command('setblock 0 79 0 oak_log');
	// The server applies the model catalog on a later tick. Only this explicit
	// pre-registration refusal is safe to retry. Never repeat the gameplay order.
	const [[{ agentId }]] = await Promise.all([
		once(bridge, 'agent_registered', { signal: AbortSignal.timeout(45000) }),
		until(async () => {
			const reply = await command('execute positioned 0.5 80 0.5 run mineagen summon ' + model + ' low Probe');
			return !reply.includes('MODEL_CATALOG_UNAVAILABLE');
		}, 'server model catalog'),
	]);
	await command('tp Probe 0.5 80 0.5 90 80');
	await command('gamemode survival Probe');
	await command('clear Probe');
	await command('item replace entity Probe hotbar.0 with iron_axe');
	for (const [objective, criterion] of Object.entries(criteria)) {
		await command('scoreboard objectives add ' + objective + ' ' + criterion);
		await command('scoreboard players set Probe ' + objective + ' 0');
	}
	// Let the player's 60 ticks of spawn protection expire before judging safety.
	await passTicks(65, 'spawn protection to expire');
	await world(0);
	const [[event]] = await Promise.all([
		once(bridge, 'goal_control', { signal: AbortSignal.timeout(15000) }),
		command('mineagen start Probe ' + goal),
	]);
	assert.equal(event.agentId, agentId);
	assert.equal(event.payload.operation, 'start');
	const results = await planner.finished.promise;
	assert.equal(results.length, 1);
	assert.equal(results[0].state, 'SUCCEEDED', JSON.stringify(results));
	assert.ok(commands.every(c => c.goalRevision === event.payload.goalRevision));
	// Positive control outside the scored order. Invulnerability or a broken
	// scoreboard would otherwise make a zero-damage result meaningless.
	await command('damage Probe 2 minecraft:generic');
	assert.equal(replyNumber(await command('data get entity Probe Health')), 18);
	assert.equal(await scoreboardCounter(command, name, 'damage'), 20);
	await checkRespawn(agentId);
	await checkManualRespawnOffline();
} finally {
	planner.finishAll();
	try { await coordinator.stop(); } finally { await rcon.close(); }
}
assert.deepEqual(errors, []);
console.log('PASS: safe gathering, ore visibility and respawn');
