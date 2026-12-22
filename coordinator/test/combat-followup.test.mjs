import assert from 'node:assert/strict';
import test from 'node:test';

import { AgentRegistry } from '../src/agent-registry.mjs';
import { DANGER_STEER_INTERVAL_MS, DangerSteerCoalescer, dangerSteerFacts } from '../src/danger-steer-coalescer.mjs';
import { BURNING_INSTRUCTION, FIRE_CONTACT_INSTRUCTION, HAZARD_CONTACT_INSTRUCTION, NO_TASK_DANGER_INSTRUCTION } from '../src/dynamic-main.mjs';
import { normalizeMinecraftToolCall } from '../src/native-minecraft-tools.mjs';
import { NativeToolRuntime } from '../src/native-tool-runtime.mjs';
import { validateProtocolV2Payload } from '../src/protocol-v2.mjs';
import { validateAction } from '../src/schema.mjs';
import { FakePlanner, eventually, start, resolveNativeSteerInput } from './fixtures/dynamic-main-fixture.mjs';

const ZOMBIE_A = '00000000-0000-0000-0000-0000000000a1';
const ZOMBIE_B = '00000000-0000-0000-0000-0000000000a2';
const CREEPER = '00000000-0000-0000-0000-0000000000cc';
const tick = () => new Promise(resolve => setImmediate(resolve));

function threat(uuid, type, distance, { swelling = false } = {}) {
	return { uuid, type, distance, bearing: 0, targeting: true, swelling, lineOfSight: true, signals: swelling ? ['swelling'] : ['targeting'] };
}

/** An adapted observation of the agent being hit, as dynamic-main hands it to steering. */
function hurt(health, threats = [threat(ZOMBIE_B, 'minecraft:zombie', 2)]) {
	return { player: { x: 0, y: 64, z: 0, health, lastAttacker: { uuid: ZOMBIE_B, type: 'minecraft:zombie', distance: 2 }, threats, threat: threats[0] ?? null },
		items: [], entities: [], blocks: [], inventory: { items: [], tagCounts: {} } };
}

const damageSteer = (health, threats) => ({ priority: 'urgent', trigger: 'damage', nativeEvent: { event: 'observation', trigger: 'damage', observation: hurt(health, threats) } });

test('fight_target accepts the model opt-out continueWithAttackers and rejects a non-boolean', () => {
	const action = validateAction({ type: 'fight_target', targetId: ZOMBIE_A, timeoutMs: 15_000, continueWithAttackers: false });
	assert.equal(action.continueWithAttackers, false);
	assert.throws(() => validateAction({ type: 'fight_target', targetId: ZOMBIE_A, timeoutMs: 15_000, continueWithAttackers: 'yes' }));
	const tool = normalizeMinecraftToolCall('act', { actionType: 'fight_target', arguments: { targetId: ZOMBIE_A, timeoutMs: 15_000, continueWithAttackers: false } });
	assert.equal(tool.arguments.continueWithAttackers, false);
});

test('danger steering: the first hit steers at once, repeats fold into one timed summary', () => {
	const coalescer = new DangerSteerCoalescer();
	assert.equal(coalescer.offer(damageSteer(18), 0).action, 'deliver');
	const folded = coalescer.offer(damageSteer(16), 600);
	assert.equal(folded.action, 'fold');
	assert.equal(folded.dueInMs, DANGER_STEER_INTERVAL_MS - 600);
	assert.equal(coalescer.offer(damageSteer(15), 1200).action, 'fold');
	const flushed = coalescer.flush(DANGER_STEER_INTERVAL_MS);
	assert.deepEqual(flushed.dangerSummary, { foldedEvents: 2, hitsSinceLastUpdate: 2, healthAtLastUpdate: 18, healthNow: 15, attackers: ['minecraft:zombie'] });
	assert.equal(flushed.nativeEvent.observation.player.health, 15, 'the latest facts are delivered, not the first folded ones');
	assert.equal(coalescer.flush(DANGER_STEER_INTERVAL_MS + 1), null);
	assert.equal(coalescer.offer(damageSteer(14), DANGER_STEER_INTERVAL_MS * 2 + 1).action, 'deliver', 'after the interval the next hit steers again');
});

test('danger steering: materially new facts are never held back', () => {
	const coalescer = new DangerSteerCoalescer();
	coalescer.noteDelivered(damageSteer(18), 0);
	assert.equal(coalescer.offer(damageSteer(17), 100).action, 'fold', 'the turn input already carried the first hit');
	const creeper = coalescer.offer(damageSteer(17, [threat(ZOMBIE_B, 'minecraft:zombie', 2), threat(CREEPER, 'minecraft:creeper', 6)]), 200);
	assert.equal(creeper.action, 'deliver', 'a new threat type steers at once');
	assert.equal(creeper.request.dangerSummary.foldedEvents, 1, 'and carries the hits folded before it');
	const swelling = coalescer.offer(damageSteer(17, [threat(CREEPER, 'minecraft:creeper', 5, { swelling: true })]), 300);
	assert.equal(swelling.action, 'deliver', 'a creeper starting to swell steers at once');
	assert.equal(coalescer.offer(damageSteer(13, [threat(CREEPER, 'minecraft:creeper', 5, { swelling: true })]), 350).action, 'deliver', 'crossing 70% health steers at once');
	assert.equal(coalescer.offer(damageSteer(11, [threat(CREEPER, 'minecraft:creeper', 5, { swelling: true })]), 400).action, 'fold');
	assert.equal(coalescer.offer(damageSteer(10, [threat(CREEPER, 'minecraft:creeper', 5, { swelling: true })]), 500).action, 'deliver', 'crossing half health steers at once');
	assert.equal(coalescer.offer({ priority: 'urgent', trigger: 'threat', nativeEvent: { event: 'observation', observation: hurt(10, [threat(CREEPER, 'minecraft:creeper', 5, { swelling: true })]) } }, 600).action, 'deliver', 'a new trigger kind steers at once');
	assert.equal(coalescer.offer(damageSteer(9, [threat(CREEPER, 'minecraft:creeper', 5, { swelling: true })]), 700).action, 'fold');
	const chat = coalescer.offer({ priority: 'urgent', trigger: 'conversation', nativeEvent: { event: 'conversation' } }, 800);
	assert.equal(chat.action, 'deliver', 'non-danger steers are never delayed');
	assert.equal(chat.request.dangerSummary.hitsSinceLastUpdate, 1, 'and carry the folded hits');
	assert.equal(dangerSteerFacts({ trigger: 'lava' }), null, 'only damage and threat steers are coalesced');
});

// The approved neutral danger lines with byte budgets; the guard compares whole lines, so any rewording lands here on purpose.
const APPROVED_DANGER_LINES = Object.freeze({
	noTask: ['Live Minecraft event: danger. You have no active task; any finished task stays finished, so do not redo it. Options include: fight_target, flee_from, eat or drink, shield or totem, equip armor and weapons, move away. Other work is a player request and needs takeTask.', 271],
	hazardContact: ['Live Minecraft event: lava/fire contact. Move horizontally out now, holding jump toward higher exits (player.exits up1). Jump alone may leave you in lava. Lava costs ~8 HP/s; burn continues after exit. Escape before food or guards.', 239],
	fireContact: ['Live Minecraft event: standing in fire. It re-ignites you each tick; the burn grows while you stay. Step to a fire-free cell (harm.exits); breaking the fire block also puts it out. Burn continues after exit. Escape before food or guards.', 239],
	burning: ['Live Minecraft event: burn continues after exit. Move clear of nearby fire/lava first. Water/rain extinguish; fire resistance blocks damage. Burn time unknown; food in healing.', 180],
});
const approvedDangerLine = (line, [expected, budget]) => line === expected && Buffer.byteLength(line, 'utf8') <= budget;

test('danger lines are the approved neutral text within the budget each replaced', () => {
	assert.ok(approvedDangerLine(NO_TASK_DANGER_INSTRUCTION, APPROVED_DANGER_LINES.noTask), NO_TASK_DANGER_INSTRUCTION);
	assert.ok(approvedDangerLine(HAZARD_CONTACT_INSTRUCTION, APPROVED_DANGER_LINES.hazardContact), HAZARD_CONTACT_INSTRUCTION);
	assert.ok(approvedDangerLine(BURNING_INSTRUCTION, APPROVED_DANGER_LINES.burning), BURNING_INSTRUCTION);
	assert.ok(approvedDangerLine(FIRE_CONTACT_INSTRUCTION, APPROVED_DANGER_LINES.fireContact), FIRE_CONTACT_INSTRUCTION);
	// The no-task line names some of the allowed self-care and says so; the enforced allowlist is wider (look, wait, pick up food).
	assert.match(NO_TASK_DANGER_INSTRUCTION, /Options include: /);
	assert.doesNotMatch(NO_TASK_DANGER_INSTRUCTION, /Allowed now|Defend yourself/);
	for (const steer of ['Eat steak before moving out of lava.', 'Run away from the piglin.', 'Attack the nearest mob.']) {
		const [hazard] = APPROVED_DANGER_LINES.hazardContact;
		assert.equal(approvedDangerLine(hazard.replace(' Lava costs', ` ${steer} Lava costs`), APPROVED_DANGER_LINES.hazardContact), false, steer);
		assert.equal(approvedDangerLine(`${hazard} ${steer}`, APPROVED_DANGER_LINES.hazardContact), false, steer);
		const [burning] = APPROVED_DANGER_LINES.burning;
		assert.equal(approvedDangerLine(burning.replace(' food in healing.', ` ${steer}`), APPROVED_DANGER_LINES.burning), false, steer);
		const compactMutation = `Live Minecraft event: lava. Lava hits for 4 health per 0.5 s. ${steer}`;
		assert.ok(Buffer.byteLength(compactMutation) <= APPROVED_DANGER_LINES.hazardContact[1], 'mutation fits the budget');
		assert.equal(approvedDangerLine(compactMutation, APPROVED_DANGER_LINES.hazardContact), false, steer);
	}
});

const record = { agentId: 'survivor', provider: 'codex', model: 'test', reasoningEffort: 'high', goalRevision: 1 };

/** A blocking fight that danger handed back while its body action still runs. */
async function interruptedFight(t) {
	const sent = [];
	const runtime = new NativeToolRuntime({
		bridge: { send: async (type, agentId, payload) => sent.push({ type, agentId, payload: validateProtocolV2Payload(type, payload) }) },
		requestObservation: async (_record, { afterEventSequence }) => ({ observation: hurt(17), eventSequence: afterEventSequence + 1 }),
	});
	t.after(() => runtime.disposeAll());
	runtime.updateObservation(record, hurt(20), { eventSequence: 1 });
	let callId = 0;
	const h = {
		call: (name, args) => runtime.execute({ agentId: record.agentId, goalRevision: 1, turnId: 'turn', callId: String(++callId), tool: normalizeMinecraftToolCall(name, args) }, record),
		commands: () => sent.filter(entry => entry.type === 'action_command'),
		cancels: () => sent.filter(entry => entry.type === 'action_cancel').map(entry => entry.payload.actionId),
		finish: (actionId, state, reasonCode = state) => runtime.onActionResult(record, { actionId, goalRevision: 1, state, reasonCode }),
	};
	const first = h.call('act', { actionType: 'fight_target', arguments: { targetId: ZOMBIE_B, timeoutMs: 15_000 } });
	await tick();
	assert.equal(runtime.interruptBlockingTool(record.agentId), true);
	const interrupted = await first;
	assert.equal(interrupted.interruptedBy, 'danger');
	return { ...h, interrupted };
}

test('a second fight_target replaces the fight danger interrupted', async t => {
	const h = await interruptedFight(t);
	const second = h.call('act', { actionType: 'fight_target', arguments: { targetId: ZOMBIE_B, timeoutMs: 15_000 } });
	await tick();
	assert.deepEqual(h.cancels(), [h.interrupted.actionId], 'the exact interrupted fight is cancelled');
	h.finish(h.interrupted.actionId, 'CANCELLED');
	await tick();
	assert.equal(h.commands().length, 2, 'the replacement fight dispatches after the cancel receipt');
	h.finish(h.commands()[1].payload.actionId, 'SUCCEEDED', 'TARGET_KILLED');
	assert.equal((await second).reasonCode, 'TARGET_KILLED');
});

for (const [state, reasonCode] of [['CANCELLED', 'CANCELLED'], ['FAILED', 'NO_PATH']]) {
	test(`replaceAction switches the fight danger interrupted when it ends ${state}; other handles are refused`, async t => {
		const h = await interruptedFight(t);
		const flee = { goalRevision: 1, actionType: 'flee_from', arguments: { targetId: ZOMBIE_B, distance: 12, timeoutMs: 8_000 } };
		await assert.rejects(h.call('replaceAction', { ...flee, actionId: 'not-the-handle' }));
		await assert.rejects(h.call('startAction', { actionType: flee.actionType, arguments: flee.arguments }), 'a plain startAction cannot stack on the interrupted fight');
		const replacement = h.call('replaceAction', { ...flee, actionId: h.interrupted.actionId });
		await tick();
		h.finish(h.interrupted.actionId, state, reasonCode);
		await tick();
		assert.equal(h.commands().at(-1).payload.actionType, 'flee_from');
		h.finish(h.commands().at(-1).payload.actionId, 'SUCCEEDED', 'FLED');
		assert.deepEqual((await replacement).replacedAction, { actionId: h.interrupted.actionId, state, reasonCode });
	});
}

test('trace replay: kill, then a second zombie hitting every ~1.1 s no longer steers the turn 13 times', async () => {
	let release;
	const gate = new Promise(resolve => { release = resolve; });
	const clock = { now: 0, timers: new Map(), id: 0 };
	const registry = new AgentRegistry();
	const planner = new FakePlanner(registry);
	const steers = [];
	const traces = [];
	let bodyResult = null;
	planner.requestNativeTurn = async request => {
		planner.requests.push(request);
		if (planner.requests.length === 1) {
			bodyResult = await request.executeTool({ agentId: request.agentId, goalRevision: request.goalRevision,
				turnId: 'fight-replay', callId: 'blocking-fight', tool: { kind: 'action', actionType: 'wait', arguments: { durationMs: 30_000 } } });
			assert.equal(bodyResult.state, 'RUNNING');
			assert.equal(bodyResult.interruptedBy, 'danger');
			await gate;
		}
		return { status: 'completed', toolCalls: planner.requests.length === 1 ? 1 : 0 };
	};
	planner.steerNativeTurn = async request => {
		request.onInterrupt?.();
		steers.push({ at: clock.now, input: await resolveNativeSteerInput(request) });
		return { turnId: 'deciding' };
	};
	const run = await start({ registry, planner, controlNow: () => clock.now,
		setSteerTimeout: (callback, delay) => { const id = ++clock.id; clock.timers.set(id, { callback, due: clock.now + delay }); return id; },
		clearSteerTimeout: id => clock.timers.delete(id),
		traceWriter: { write(event, details) { traces.push({ event, ...details }); } },
		config: { bridge: { port: 25570, secret: 's'.repeat(32) },
			codex: { controlProtocol: 'native_tools', launchProfile: { agentId: 'coordinator', model: 'gpt-5.6-sol', reasoningEffort: 'high', serviceTier: 'fast' } } } });
	let actionSettled = false;
	run.coordinator.on('actionResult', () => { actionSettled = true; });
	const advance = async ms => {
		clock.now += ms;
		for (const [id, timer] of [...clock.timers]) if (timer.due <= clock.now) { clock.timers.delete(id); timer.callback(); }
		for (let index = 0; index < 6; index++) await tick();
	};
	let sequence = 0;
	const wire = (health, extraThreats = []) => ({ player: { x: 0, y: 64, z: 0, health, lastAttacker: { uuid: ZOMBIE_B, type: 'minecraft:zombie', distance: 2 } },
		threats: { entries: [threat(ZOMBIE_B, 'minecraft:zombie', 2), ...extraThreats] },
		items: [], entities: [], blocks: [], inventory: { items: [], tagCounts: {} } });
	try {
		run.bridge.emit('goal_control', { agentId: 'agent-a', payload: { operation: 'start', goalRevision: 1, goal: 'Survive the night.' } });
		run.bridge.emit('observation', { agentId: 'agent-a', payload: { goalRevision: 1, eventSequence: ++sequence, observation: wire(20) } });
		await eventually(() => planner.requests.length === 1);
		await eventually(() => run.bridge.sent.some(message => message.type === 'action_command'));
		// Zombie 1 is dead; zombie 2 lands 13 hits about 1.1 s apart while the model is still deciding.
		let currentHealth = 20;
		for (let hitIndex = 0; hitIndex < 13; hitIndex++) {
			currentHealth -= 1;
			run.bridge.emit('observation', { agentId: 'agent-a', payload: { goalRevision: 1, eventSequence: ++sequence, changedFacts: ['player.health'], observation: wire(currentHealth) } });
			await advance(1_100);
			if (hitIndex === 0) await eventually(() => bodyResult?.state === 'RUNNING');
		}
		const health = (steer) => Number.parseFloat(JSON.parse(steer.input.slice(steer.input.indexOf('\n') + 1)).hud.health);
		assert.ok(steers.length < 13, `per-hit steering must be coalesced (got ${steers.length})`);
		assert.ok(steers.length <= Math.ceil((13 * 1_100) / DANGER_STEER_INTERVAL_MS) + 2, `about one steer per ${DANGER_STEER_INTERVAL_MS} ms (got ${steers.length})`);
		for (let index = 1; index < steers.length; index++) {
			const gap = steers[index].at - steers[index - 1].at;
			const crossedHalf = [14, 10, 6].some((threshold) => health(steers[index - 1]) > threshold && health(steers[index]) <= threshold);
			assert.ok(gap >= DANGER_STEER_INTERVAL_MS || crossedHalf, `steers ${index - 1}->${index} only ${gap} ms apart without new facts`);
		}
		// A creeper appears: materially new, delivered immediately even inside the interval.
		const before = steers.length;
		run.bridge.emit('observation', { agentId: 'agent-a', payload: { goalRevision: 1, eventSequence: ++sequence, changedFacts: ['player.health'], observation: wire(currentHealth - 1, [threat(CREEPER, 'minecraft:creeper', 6)]) } });
		await advance(10);
		assert.equal(steers.length, before + 1, 'a new threat type is not held back');
		const folded = traces.filter(row => row.event === 'native_turn_steer_coalesced').length;
		const reported = steers.map(steer => JSON.parse(steer.input.slice(steer.input.indexOf('\n') + 1)).dangerSinceLastUpdate?.foldedEvents ?? 0)
			.reduce((total, count) => total + count, 0);
		assert.ok(folded > 0);
		assert.equal(reported, folded, 'every folded hit is reported in a later steer summary');
		assert.equal(health(steers.at(-1)), currentHealth - 1, 'the model always ends up with the latest health');
		const estimateTokens = input => Math.ceil(Buffer.byteLength(input, 'utf8') / 4);
		const queuedEveryUpdateTokens = steers.reduce((sum, steer) => sum + estimateTokens(steer.input), 0);
		const earlyPlusNewestTokens = estimateTokens(steers[0].input) + estimateTokens(steers.at(-1).input);
		assert.ok(earlyPlusNewestTokens < queuedEveryUpdateTokens, 'late-bound supersession needs only the first update and newest pending danger summary');
		assert.equal(run.bridge.sent.some(message => message.type === 'action_cancel'), false, 'danger steering must not cancel the physical action');
		const command = run.bridge.sent.find(message => message.type === 'action_command');
		run.bridge.emit('action_result', { agentId: 'agent-a', payload: { goalRevision: 1, actionId: command.payload.actionId,
			state: 'SUCCEEDED', reasonCode: 'WAITED', executionStarted: true, eventSequence: ++sequence } });
		release();
		await eventually(() => actionSettled);
	} finally { release(); await run.coordinator.stop(); }
});

test('danger and drowning attention during a deciding native turn steer it and never interrupt it', async () => {
	let release;
	const gate = new Promise(resolve => { release = resolve; });
	const clock = { now: 0, timers: new Map(), id: 0 };
	const registry = new AgentRegistry();
	const planner = new FakePlanner(registry);
	const steers = [];
	planner.requestNativeTurn = async request => { planner.requests.push(request); if (planner.requests.length === 1) await gate; return { status: 'completed', toolCalls: 1 }; };
	planner.steerNativeTurn = async request => { steers.push({ at: clock.now, input: await resolveNativeSteerInput(request) }); return { turnId: 'deciding' }; };
	const run = await start({ registry, planner, controlNow: () => clock.now,
		setSteerTimeout: (callback, delay) => { const id = ++clock.id; clock.timers.set(id, { callback, due: clock.now + delay }); return id; },
		clearSteerTimeout: id => clock.timers.delete(id),
		config: { bridge: { port: 25570, secret: 's'.repeat(32) },
			codex: { controlProtocol: 'native_tools', launchProfile: { agentId: 'coordinator', model: 'gpt-5.6-sol', reasoningEffort: 'high', serviceTier: 'fast' } } } });
	const advance = async ms => {
		clock.now += ms;
		for (const [id, timer] of [...clock.timers]) if (timer.due <= clock.now) { clock.timers.delete(id); timer.callback(); }
		for (let index = 0; index < 6; index++) await tick();
	};
	let sequence = 0;
	const wire = (health, air = 300) => ({ player: { x: 0, y: 64, z: 0, health, air, lastAttacker: { uuid: ZOMBIE_B, type: 'minecraft:zombie', distance: 2 } },
		threats: { entries: [threat(ZOMBIE_B, 'minecraft:zombie', 2)] },
		items: [], entities: [], blocks: [], inventory: { items: [], tagCounts: {} } });
	try {
		run.bridge.emit('goal_control', { agentId: 'agent-a', payload: { operation: 'start', goalRevision: 1, goal: 'Survive the night.' } });
		run.bridge.emit('observation', { agentId: 'agent-a', payload: { goalRevision: 1, eventSequence: ++sequence, observation: wire(20) } });
		await eventually(() => planner.requests.length === 1);
		let health = 20;
		for (let hit = 0; hit < 8; hit++) {
			health -= 1;
			run.bridge.emit('observation', { agentId: 'agent-a', payload: { goalRevision: 1, eventSequence: ++sequence, changedFacts: ['player.health'], observation: wire(health) } });
			await advance(400);
		}
		const before = steers.length;
		run.bridge.emit('observation', { agentId: 'agent-a', payload: { goalRevision: 1, eventSequence: ++sequence, attention: true, changedFacts: ['player.air'], observation: wire(health, 150) } });
		await advance(10);
		await eventually(() => steers.length > before);
		assert.deepEqual(planner.interruptions, [], 'urgent attention never cancels the turn the model is reasoning in');
		assert.equal(planner.requests.length, 1, 'no replacement turn was started');
		assert.ok(steers.length > 0 && steers.length < 9, `danger hits are steered and coalesced (got ${steers.length})`);
		assert.equal(steers.length, before + 1, 'the half-air drowning warning is delivered at once, not folded');
		assert.match(steers.at(-1).input, /5\/10 bubbles/);
	} finally { release(); await run.coordinator.stop(); }
});
