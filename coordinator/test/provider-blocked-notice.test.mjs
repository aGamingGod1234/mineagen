import assert from 'node:assert/strict';
import test from 'node:test';

import { AgentRegistry } from '../src/agent-registry.mjs';
import { codexTurnError } from '../src/codex-app-server.mjs';
import { FakePlanner, FakeProvider, eventually, factToWireObservation, start } from './fixtures/dynamic-main-fixture.mjs';

const MINUTE = 60_000;

/** One bot with an order. `answer(turn)` returns an error to refuse that turn with, or null to let it work. */
async function play({ answer, read, provider = 'codex', failover, allowance, bridge }) {
	const registry = new AgentRegistry();
	const planner = new FakePlanner(registry);
	let now = Date.now(), nextTimer = 0, turns = 0, reads = 0, sequence = 1;
	const timers = new Map();
	planner.requestNativeTurn = async (request) => {
		turns += 1;
		if (allowance !== undefined) request.onVerbose('live_allowance', JSON.stringify(allowance(now)));
		const error = await answer(turns, request);
		if (error) throw error;
		return { status: 'completed', toolCalls: 1 };
	};
	if (read !== undefined) planner.requestGoalSpec = async () => { reads += 1; const error = read(reads); if (error) throw error; return { requestId: READING, summary: 'Wood.', predicate: { type: 'operator_confirmed' } }; };
	const later = (callback, delay) => { timers.set(++nextTimer, { callback, due: now + Math.max(0, delay) }); return nextTimer; }, cancel = (id) => { timers.delete(id); };
	const codexService = new FakeProvider();
	if (failover !== undefined) codexService.failover = failover;
	const run = await start({ registry, planner, codexService, epochNow: () => now, goalClock: () => now, ...(bridge === undefined ? {} : { bridge }),
		goalSchedule: later, cancelGoalSchedule: cancel, setGoalSpecTimeout: later, clearGoalSpecTimeout: cancel,
		config: { bridge: { port: 25570, secret: 's'.repeat(32) }, codex: { controlProtocol: 'native_tools' } } });
	const agentId = 'agent-a';
	if (provider !== 'codex') run.bridge.emit('agent_registered', { agentId, payload: { ...registry.get(agentId), provider } });
	const look = () => run.bridge.emit('observation', { agentId, payload: factToWireObservation({ player: { x: sequence, y: 64, z: 0, health: 20 } }, 1, sequence++, false, 1) });
	const settle = async () => { for (let index = 0; index < 30; index += 1) await new Promise((resolve) => setImmediate(resolve)); };
	run.bridge.emit('goal_control', { agentId, payload: { operation: 'start', goalRevision: 1, goal: 'Collect wood.' } });
	look();
	await eventually(() => turns >= 1);
	await settle();
	return {
		run, turns: () => turns, reads: () => reads, stop: () => run.coordinator.stop(),
		told: () => run.bridge.sent.filter(({ type }) => type === 'agent_notice').map(({ payload }) => payload),
		/** Time passes; each request for a look is answered, as the game does. */
		async pass(ms) {
			const until = now + ms;
			await settle();
			let asked = run.bridge.sent.length;
			while (true) {
				const next = [...timers].filter(([, timer]) => timer.due <= until).sort((a, b) => a[1].due - b[1].due)[0];
				if (next === undefined) break;
				timers.delete(next[0]);
				now = Math.max(now, next[1].due);
				await next[1].callback();
				await settle();
				if (run.bridge.sent.slice(asked).some(({ type }) => type === 'request_observation')) { look(); await settle(); }
				asked = run.bridge.sent.length;
			}
			now = until;
		},
	};
}

const READING = '00000000-0000-4000-8000-000000000001';
const silent = (code) => Object.assign(new Error('no answer'), { code });
const NO_ANSWER = "I'm getting no answer from Codex right now. I'll keep trying by myself. If this lasts, check the internet connection of the computer running this world.";
const refused = (codexErrorInfo) => codexTurnError({ codexErrorInfo, message: 'refused, see https://example.invalid/account' }, 'refused');
const weekly = (hours) => (now) => ({ provider: 'codex', windows: [{ id: 'weekly', label: 'weekly', usedPercent: 100, resetsAt: now + hours * 60 * MINUTE }] });

test('a used-up Codex allowance is told once, however often the bot tries again', async () => {
	const game = await play({ answer: () => refused('usageLimitExceeded') });
	try {
		assert.deepEqual(game.told(), [{ severity: 'warning', code: 'PROVIDER_BLOCKED', message: "Codex has no usage left right now. I'll carry on by myself when it's back." }]);
		await game.pass(45 * MINUTE);
		assert.ok(game.turns() >= 5, `it kept trying: ${game.turns()} turns`);
		assert.equal(game.told().length, 1);
	} finally { await game.stop(); }
});

test('a refused Codex login says what to do', async () => {
	for (const info of ['unauthorized', { httpConnectionFailed: { httpStatusCode: 401 } }]) {
		const game = await play({ answer: () => refused(info) });
		try {
			assert.deepEqual(game.told().map(({ message }) => message), ["Codex won't let me in. Sign it in again or check its API key on the computer running this world, then restart Minecraft there too."]);
			await game.pass(45 * MINUTE);
			assert.ok(game.turns() >= 5, `it kept trying: ${game.turns()} turns`);
			assert.equal(game.told().length, 1);
		} finally { await game.stop(); }
	}
});

test('the provider passing on a busy moment is not called a used-up allowance', async () => {
	for (const info of ['rateLimitExceeded', { responseStreamConnectionFailed: { httpStatusCode: 429 } }]) {
		const game = await play({ answer: () => refused(info) });
		try { assert.deepEqual(game.told().map(({ message }) => message), ["Codex is turning me away for now. I'll keep trying by myself."]); } finally { await game.stop(); }
	}
});

test('a spending limit says it has to be raised', async () => {
	const game = await play({ answer: () => refused('projectSpendLimitExceeded') });
	try { assert.deepEqual(game.told().map(({ message }) => message), ["Codex has reached its spending limit. Raise the limit, and I'll carry on by myself."]); } finally { await game.stop(); }
});

test('it says when the allowance is back, if Codex said so', async () => {
	const game = await play({ answer: () => refused('usageLimitExceeded'), allowance: weekly(5) });
	try { assert.deepEqual(game.told().map(({ message }) => message), ["Codex has no usage left right now. It should be back in about 5 hours, and I'll carry on by myself then."]); } finally { await game.stop(); }
});

test('a second trouble of another kind is told, and so is the same one after the bot had worked again', async () => {
	const answers = [refused('usageLimitExceeded'), refused('unauthorized'), refused('usageLimitExceeded'), null, refused('usageLimitExceeded')];
	const game = await play({ answer: (turn) => (turn <= answers.length ? answers[turn - 1] : refused('usageLimitExceeded')) });
	try {
		await game.pass(30 * MINUTE);
		assert.deepEqual(game.told().map(({ message }) => /usage/.test(message) ? 'usage' : 'login'), ['usage', 'login', 'usage']);
	} finally { await game.stop(); }
});

test('a busy moment that turns into a spending limit is told, because now someone has to act', async () => {
	const game = await play({ answer: (turn) => refused(turn === 1 ? 'rateLimitExceeded' : 'projectSpendLimitExceeded') });
	try {
		await game.pass(45 * MINUTE);
		assert.deepEqual(game.told().map(({ message }) => /spending limit/.test(message) ? 'spending limit' : 'busy'), ['busy', 'spending limit']);
	} finally { await game.stop(); }
});

test('an old Codex turn refused after the link came back does not blame Claude Code', async () => {
	let refuse;
	const game = await play({ answer: (turn) => (turn === 1 ? new Promise((resolve) => { refuse = () => resolve(refused('unauthorized')); }) : null) });
	try {
		const [bot] = game.run.registry.list();
		game.run.bridge.emit('disconnected', {});
		game.run.bridge.emit('ready', { serverInstanceId: 'test', connectionEpoch: 2, registry: [{ ...bot, provider: 'claude' }] });
		await eventually(() => game.run.registry.get('agent-a')?.provider === 'claude');
		refuse();
		await game.pass(MINUTE);
		assert.deepEqual(game.told(), []);
	} finally { await game.stop(); }
});

test('nothing is told when a second sign-in takes over', async () => {
	const game = await play({ answer: (turn) => (turn === 1 ? refused('usageLimitExceeded') : null), failover: (provider, { now }) => ({ switched: true, alreadySwitched: false, from: 1, to: 2, sources: 2, retryAtEpochMs: now }) });
	try { await game.pass(MINUTE); assert.deepEqual(game.told(), []); } finally { await game.stop(); }
});

test('an ordinary failed turn tells nothing', async () => {
	const game = await play({ answer: () => refused('serverOverloaded') });
	try { assert.deepEqual(game.told(), []); } finally { await game.stop(); }
});

test('when the AI program gave its own reason, that is the only line', async () => {
	const game = await play({ answer: (turn, request) => { request.onVerbose('account_problem', "You've hit your limit · resets 3pm"); return refused('usageLimitExceeded'); } });
	try {
		await game.pass(8 * MINUTE);
		assert.deepEqual(game.told().map(({ code }) => code), ['PROVIDER_ACCOUNT_PROBLEM']);
	} finally { await game.stop(); }
});

test('an AI that gives no answer at all is told once, after a while', async () => {
	for (const code of ['PLANNING_TIMEOUT', 'PROCESS_EXITED', 'REQUEST_TIMEOUT', 'TURN_FAILED']) {
		const game = await play({ answer: () => silent(code) });
		try {
			assert.deepEqual(game.told(), [], 'one failed turn is a hiccup');
			await game.pass(45 * MINUTE);
			assert.ok(game.turns() >= 5, `it kept trying: ${game.turns()} turns`);
			assert.deepEqual(game.told().map(({ message }) => message), [NO_ANSWER], code);
		} finally { await game.stop(); }
	}
});

test('a free task the AI does not answer is not left at "reading your task"', async () => {
	let back = false;
	// Its earlier turn hangs, so only the reading of the task speaks.
	const game = await play({ answer: () => new Promise(() => {}), read: () => (back ? null : silent('PLANNING_TIMEOUT')) });
	try {
		game.run.bridge.emit('goal_spec_request', { agentId: 'agent-a', payload: { requestId: READING, originalRequest: 'get wood', candidateIds: [] } });
		await game.pass(5 * MINUTE);
		assert.ok(game.reads() >= 5, `it kept trying: ${game.reads()} times`);
		assert.deepEqual(game.told().map(({ message }) => message), [NO_ANSWER]);
		back = true;
		await game.pass(MINUTE);
		assert.equal(game.run.bridge.sent.filter(({ type }) => type === 'goal_spec_proposal').length > 0, true);
	} finally { await game.stop(); }
});

test('two failed turns and then an answer, over and over, tell nothing', async () => {
	const game = await play({ answer: (turn) => (turn % 3 === 0 ? null : silent('PLANNING_TIMEOUT')) });
	try { await game.pass(45 * MINUTE); assert.ok(game.turns() >= 6); assert.deepEqual(game.told(), []); } finally { await game.stop(); }
});

test('an answer the bot cannot use, or a turn we ended ourselves, is not called no answer', async () => {
	for (const code of ['INVALID_PROVIDER_OUTPUT', 'STALE_SESSION_GENERATION', 'TURN_INTERRUPTED']) {
		const game = await play({ answer: () => silent(code) });
		try { await game.pass(20 * MINUTE); assert.deepEqual(game.told(), [], code); } finally { await game.stop(); }
	}
});
