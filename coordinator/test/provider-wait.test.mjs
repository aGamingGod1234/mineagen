import assert from 'node:assert/strict';
import test from 'node:test';

import { AgentRegistry } from '../src/agent-registry.mjs';
import { codexTurnError } from '../src/codex-app-server.mjs';
import { ProviderWait } from '../src/provider-wait.mjs';
import { FakePlanner, eventually, factToWireObservation, record, start } from './fixtures/dynamic-main-fixture.mjs';

const SECOND = 1_000;
const MINUTE = 60 * SECOND;
/** What the installed Codex needs for its first five quick requests, after which the turn ends (measured). */
const REFUSAL_MS = 3_100;
const overloaded = () => codexTurnError({ codexErrorInfo: { httpConnectionFailed: { httpStatusCode: 503 } }, message: 'unexpected status 503' }, 'refused');

/** Bots with an order on one server, and a provider that refuses until `refusesFor` has passed. The clock is the test's. */
async function server({ bots, refusesFor, resting = [], body = null, early = 0 }) {
	const registry = new AgentRegistry(), planner = new FakePlanner(registry), names = Array.from({ length: bots }, (_, index) => `bot-${index}`);
	let now = Date.now(), nextTimer = 0;
	const began = now, timers = new Map(), sequences = new Map(), tries = [], worked = [];
	planner.requestNativeTurn = async (request) => {
		tries.push({ at: now - began, bot: request.agentId });
		if (tries.length === 1 && body !== null) await body(request);
		if (now - began < refusesFor) {
			await new Promise((resolve) => { later(resolve, REFUSAL_MS); });
			throw overloaded();
		}
		worked.push({ at: now - began, bot: request.agentId, input: String(typeof request.input === 'function' ? await request.input() : request.input) });
		return { status: 'completed', toolCalls: 1 };
	};
	const later = (callback, delay) => { timers.set(++nextTimer, { callback, due: now + Math.max(0, delay > 10 ? delay - early : delay) }); return nextTimer; };
	const cancel = (id) => { timers.delete(id); };
	const translate = planner.requestGoalSpec.bind(planner);
	planner.requestGoalSpec = async (request) => {
		tries.push({ at: now - began, bot: 'translator' });
		if (now - began >= refusesFor) return translate(request);
		await new Promise((resolve) => { later(resolve, REFUSAL_MS); });
		throw overloaded();
	};
	const run = await start({ registry, planner, epochNow: () => now, goalClock: () => now, initialRegistry: [...names, ...resting].map((name) => record(name)),
		goalSchedule: later, cancelGoalSchedule: cancel, goalStuckSchedule: later, cancelGoalStuckSchedule: cancel, setGoalSpecTimeout: later, clearGoalSpecTimeout: cancel,
		config: { bridge: { port: 25570, secret: 's'.repeat(32) }, codex: { controlProtocol: 'native_tools' } } });
	const look = (agentId) => {
		const sequence = (sequences.get(agentId) ?? 0) + 1;
		sequences.set(agentId, sequence);
		const revision = resting.includes(agentId) ? 0 : 1;
		run.bridge.emit('observation', { agentId, payload: factToWireObservation({ player: { x: sequence, y: 64, z: 0, health: 20 } }, revision, sequence, false, revision) });
	};
	const settle = async () => { for (let index = 0; index < 20; index += 1) await new Promise((resolve) => setImmediate(resolve)); };
	for (const agentId of names) {
		run.bridge.emit('goal_control', { agentId, payload: { operation: 'start', goalRevision: 1, goal: 'Collect wood.' } });
		look(agentId);
	}
	// Nobody has been refused yet, so every bot asks once; a turn that starts late would otherwise count at a later time.
	await eventually(() => tries.length >= bots);
	await settle();
	return {
		run, registry, names, tries, worked, look, settle, stop: () => run.coordinator.stop(),
		told: () => run.bridge.sent.filter(({ type }) => type === 'agent_notice').map(({ agentId, payload }) => ({ agentId, message: payload.message })),
		sent: (type) => run.bridge.sent.filter((message) => message.type === type),
		/** Until `at` after the start; each request for a look is answered, as the game does. */
		async until(at) {
			let asked = run.bridge.sent.length;
			while (true) {
				const next = [...timers].filter(([, timer]) => timer.due <= began + at).sort((a, b) => a[1].due - b[1].due)[0];
				if (next === undefined) break;
				timers.delete(next[0]);
				now = Math.max(now, next[1].due);
				await next[1].callback();
				await settle();
				for (const { agentId } of run.bridge.sent.slice(asked).filter(({ type }) => type === 'request_observation')) { asked = run.bridge.sent.length; look(agentId); await settle(); }
				asked = run.bridge.sent.length;
			}
			now = began + at;
		},
	};
}

for (const { name, refusesFor, most, notices } of [
	{ name: '5 seconds', refusesFor: 5 * SECOND, most: 11, notices: 0 },
	{ name: '2 minutes', refusesFor: 2 * MINUTE, most: 16, notices: 1 },
	{ name: '20 minutes', refusesFor: 20 * MINUTE, most: 40, notices: 1 },
]) {
	test(`ten bots wait together while the provider refuses for ${name}, then all go on with their order`, async () => {
		const game = await server({ bots: 10, refusesFor });
		try {
			await game.until(refusesFor);
			const refused = game.tries.length;
			assert.ok(refused <= most, `${refused} refused turns, at most ${most}: ${game.tries.map(({ at }) => Math.round(at / SECOND)).join(' ')}`);
			for (const bot of game.names) {
				const lines = game.told().filter(({ agentId }) => agentId === bot);
				assert.deepEqual(lines.map(({ message }) => message), notices === 0 ? [] : ["Codex is turning me away for now. I'll keep trying by myself."], bot);
			}
			await game.until(refusesFor + 2 * MINUTE);
			const first = game.names.map((bot) => game.worked.find((turn) => turn.bot === bot)?.at ?? Infinity);
			assert.ok(Math.max(...first) <= refusesFor + 100 * SECOND, `all back at work: ${first.map((at) => Math.round((at - refusesFor) / SECOND)).join(' ')} s after`);
			for (const bot of game.names) assert.equal(game.registry.get(bot).currentGoal, 'Collect wood.');
			assert.deepEqual(game.sent('agent_error'), []);
			assert.equal(game.told().length, notices * 10, 'nothing more is said once it works');
		} finally { await game.stop(); }
	});
}

test('the body goes on with what it is doing when the provider refuses', async () => {
	let started, trouble;
	const game = await server({ bots: 1, refusesFor: 5 * SECOND, body: async (request) => {
		try {
			started = await request.executeTool({ agentId: request.agentId, goalRevision: 1, turnId: 'turn', callId: 'call',
				tool: { kind: 'start_action', actionType: 'move_to', arguments: { x: 30, y: 64, z: 0, tolerance: 1 } } });
		} catch (error) { trouble = error; }
	} });
	try {
		assert.equal(trouble, undefined);
		assert.notEqual(started, undefined);
		assert.equal(game.sent('action_command').length, 1);
		await game.until(4 * SECOND);
		assert.deepEqual(game.sent('action_cancel'), []);
	} finally { await game.stop(); }
});

// A look of the bot and a timer that fires a millisecond early both reach for the kept message in the middle of the wait.
for (const { name, looks = false, early = 0 } of [{ name: 'that stands still' }, { name: 'whose looks come in', looks: true }, { name: 'whose timers fire early', early: 1 }]) {
	test(`what a player says meanwhile to a resting bot ${name} is answered afterwards, once`, async () => {
		const game = await server({ bots: 3, refusesFor: 2 * MINUTE, resting: ['rester'], early });
		try {
			await game.until(20 * SECOND);
			const before = game.tries.length;
			game.run.bridge.emit('conversation_event', { agentId: 'rester', payload: { sequence: 1, kind: 'player_message', sourceId: 'player-a', sourceName: 'Alex', operator: true,
				recipientId: 'rester', scope: 'direct', text: 'Where is my axe?', goalRevision: 0, observedAtEpochMs: 1_787_184_000_001 } });
			await new Promise((resolve) => setTimeout(resolve, 50));
			if (looks) game.look('rester');
			await game.settle();
			assert.equal(game.tries.length, before, 'the bot knows the provider refuses and does not ask');
			await game.until(5 * MINUTE);
			const told = game.worked.filter(({ bot }) => bot === 'rester').filter(({ input }) => input.includes('Where is my axe?'));
			assert.ok(told.length >= 1, 'the message reached the AI');
			assert.ok(told[0].at <= 2 * MINUTE + 100 * SECOND);
			assert.ok(game.tries.filter(({ at }) => at < 2 * MINUTE).length <= 14);
		} finally { await game.stop(); }
	});
}

test('an order given meanwhile is understood afterwards, without its own knocking', async () => {
	const game = await server({ bots: 2, refusesFor: 2 * MINUTE, resting: ['rester'] });
	try {
		await game.until(20 * SECOND);
		game.run.bridge.emit('goal_spec_request', { agentId: 'rester', payload: { requestId: '00000000-0000-0000-0000-000000000101', originalRequest: 'Get a good pickaxe', candidateIds: ['minecraft:iron_pickaxe'] } });
		await game.settle();
		await game.until(2 * MINUTE);
		assert.ok(game.tries.length <= 10, `${game.tries.length} refused turns`);
		assert.deepEqual(game.told().filter(({ agentId }) => agentId === 'rester').length, 1);
		await game.until(4 * MINUTE);
		assert.ok(game.sent('goal_spec_proposal').some(({ agentId }) => agentId === 'rester'));
	} finally { await game.stop(); }
});

test('the wait grows with each refusal, has a random part, and one good answer does not start the rush again', () => {
	let now = 0;
	const wait = (random) => { now = 0; return new ProviderWait({ now: () => now, random: () => random }); };
	for (const [random, waits] of [[0, [6, 12, 24, 48, 60, 60]], [1, [9, 18, 36, 72, 90, 90]]]) {
		const gate = wait(random);
		for (const seconds of waits) {
			const until = gate.refused('codex', 'a');
			assert.equal(until - now, seconds * SECOND);
			assert.equal(gate.hold('codex', 'b'), until);
			now = until;
			assert.equal(gate.hold('codex', 'a'), null);
			assert.notEqual(gate.hold('codex', 'b'), null, 'only one tries');
			assert.equal(gate.hold('claude', 'b'), null, 'another provider is not held');
		}
		gate.answered('codex', {});
		assert.equal(gate.hold('codex', 'b'), null);
		assert.equal(gate.refused('codex', 'a') - now, waits.at(-1) * SECOND, 'the next refusal waits about as long as before');
	}
});

test('refusals of turns already under way join the wait, and a try that ends for another reason passes to the next bot', () => {
	let now = 0;
	const gate = new ProviderWait({ now: () => now, random: () => 0 });
	const until = gate.refused('codex', 'a');
	now = SECOND;
	for (const bot of ['b', 'c', 'd']) assert.equal(gate.refused('codex', bot), until);
	now = until;
	assert.equal(gate.hold('codex', 'b'), null);
	assert.ok(gate.refused('codex', 'c') < now + 7 * SECOND, 'an old turn does not make the wait longer while another tries');
	gate.gaveUp('codex', 'b');
	assert.equal(gate.hold('codex', 'c'), null);
	now += 30 * SECOND;
	assert.equal(gate.hold('codex', 'd'), null, 'a try that is never heard of again holds nobody back');
});
