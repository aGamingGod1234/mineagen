import assert from 'node:assert/strict';
import test from 'node:test';
import { AgentRegistry } from '../src/agent-registry.mjs';
import { NativeToolRuntime } from '../src/native-tool-runtime.mjs';
import { normalizeMinecraftToolCall } from '../src/native-minecraft-tools.mjs';
import { EPISODE_GAP_MS, JOB_DANGER_EVENT, JOB_ENDED_EVENT, JOB_NIGHT_EVENT, JOB_RESULT_BYTES, MAX_DANGER_STOPS, SkillJobs, jobResultView, mobSteer, mobStop } from '../src/skill-jobs.mjs';
import { LAVA_FLOW_TRIGGER } from '../src/observation-facts.mjs';
import { protectedNativeWake } from '../src/native-wake-events.mjs';
import { buildNativeEventInput } from '../src/wake-input.mjs';
import { DEATH, FakePlanner, eventually, factToWireObservation, immutableGoalSpec, start } from './fixtures/dynamic-main-fixture.mjs';

const JOBS_ENV = 'MINEAGEN_SKILLS_BACKGROUND_JOBS';
const OWNS_ENV = 'MINEAGEN_SKILLS_MODEL_OWNS_JOB_STOPS';

/** Runs fn with the two switches set as given, restoring the environment after. */
async function withSwitches({ jobs = false, owns = false }, fn) {
	const saved = [process.env[JOBS_ENV], process.env[OWNS_ENV]];
	if (jobs) process.env[JOBS_ENV] = 'on'; else delete process.env[JOBS_ENV];
	if (owns) process.env[OWNS_ENV] = 'on'; else delete process.env[OWNS_ENV];
	try { return await fn(); }
	finally {
		for (const [name, value] of [[JOBS_ENV, saved[0]], [OWNS_ENV, saved[1]]]) { if (value === undefined) delete process.env[name]; else process.env[name] = value; }
	}
}

const RECORD = Object.freeze({ agentId: 'agent-a', goalRevision: 1 });
const OBTAIN = Object.freeze({ kind: 'obtain', arguments: { item: 'oak_log', count: 2, timeoutMs: 900_000 } });

/** A SkillJobs with recording dependencies; the operation's result is released by hand. */
function harness({ now = () => 0, health = 20, stopWaitMs } = {}) {
	const events = [], traces = [], cancels = [], interrupts = [], leases = [], disarmed = [], ended = [], stopping = [];
	const steps = new Map();
	let action;
	let runs = 0;
	const run = { interruptedBy: null, forkStop: null, resolveInterruption() {} };
	const deps = {
		blockingRun: async (record, operation) => { runs += 1; return operation(run); },
		epoch: () => 1,
		latest: () => ({ goalRevision: 1, observation: { player: { health } }, eventSequence: 7 }),
		steps,
		orders: { end: (agentId, id, ended_) => ended.push({ id, ...ended_ }), stopping: (agentId, id, by) => stopping.push({ id, by }) },
		action: () => action,
		cancel: async (record, actionId, by) => { cancels.push({ actionId, by }); action = undefined; return { state: 'CANCELLED' }; },
		interrupt: (agentId, options) => { interrupts.push(options ?? null); run.interruptedBy = options?.forkStop ? 'fork' : 'danger'; run.forkStop = options?.forkStop ?? null; return true; },
		disarm: (agentId) => disarmed.push(agentId),
		workStarted: (record, kind, options) => {
			const lease = { kind, ...options, released: 0, extended: 0 }; leases.push(lease);
			return Object.assign(() => { lease.released += 1; }, { extend: (ms) => { lease.extended += ms; } });
		},
		onEvent: (record, event) => { events.push(event); },
		now,
		trace: (event, fields) => traces.push({ event, ...fields }),
		stopWaitMs,
	};
	const jobs = new SkillJobs(deps);
	return { jobs, deps, run, events, traces, cancels, interrupts, leases, disarmed, ended, stopping, steps, runs: () => runs, setAction: (value) => { action = value; } };
}

/** An operation that waits until released with a result. */
function pending() {
	let release;
	const done = new Promise((resolve) => { release = resolve; });
	return { operation: () => done, release };
}

test('both switches off: obtain and find run as the blocking call they were', async () => {
	await withSwitches({}, async () => {
		const h = harness();
		const result = await h.jobs.start({}, RECORD, OBTAIN, async () => ({ state: 'SUCCEEDED', reasonCode: 'OBTAINED' }));
		assert.deepEqual(result, { state: 'SUCCEEDED', reasonCode: 'OBTAINED' });
		assert.equal(h.leases.length, 0, 'no job lease: the call keeps its own');
		assert.equal(h.events.length, 0);
		assert.equal(h.jobs.running('agent-a'), null);
		assert.equal(h.jobs.gate({ tool: { kind: 'action', actionType: 'travel_to' } }, RECORD), null, 'nothing is gated with no job');
	});
});

test('switch on: the call returns RUNNING at once, and the job\'s end wakes the model with its own result', async () => {
	await withSwitches({ jobs: true }, async () => {
		const h = harness();
		const entry = { goalRevision: 1, verb: 'obtain', orderId: 4 };
		h.steps.set('agent-a', entry);
		const op = pending();
		const receipt = await h.jobs.start({}, RECORD, OBTAIN, op.operation);
		assert.equal(receipt.state, 'RUNNING');
		assert.match(receipt.jobId, /^job-/);
		assert.deepEqual(receipt.target, { item: 'oak_log', count: 2 });
		assert.match(receipt.message, new RegExp(`cancelAction ${receipt.jobId}`));
		assert.equal(h.jobs.holds(entry), true, 'the job keeps the do_step entry, so its wakes fold as a step\'s');
		assert.equal(h.leases.length, 1);
		assert.equal(h.leases[0].kind, 'action');
		assert.ok(h.leases[0].timeoutMs >= 900_000, 'the job\'s lease covers its own timeout');
		assert.equal(h.events.length, 0);
		const result = { state: 'SUCCEEDED', reasonCode: 'OBTAINED', held: 2, asked: 2 };
		op.release(result);
		await eventually(() => h.events.length === 1);
		const [event] = h.events;
		assert.equal(event.event, JOB_ENDED_EVENT);
		assert.equal(event.priority, 'ordinary');
		assert.deepEqual(event.job.result, result, 'the wake carries the result the call would have returned');
		assert.equal(event.job.jobId, receipt.jobId);
		assert.equal(event.observation.player.health, 20);
		assert.equal(h.leases[0].released, 1);
		assert.equal(h.steps.has('agent-a'), false, 'the step entry goes with the job');
		assert.deepEqual(h.ended, [{ id: 4, result }], 'the order ends with the job');
		assert.equal(h.jobs.running('agent-a'), null);
	});
});

test('the end wake shows a failed job\'s failure facts as a tool result does, within its byte cap', async () => {
	await withSwitches({ jobs: true }, async () => {
		const h = harness();
		const op = pending();
		await h.jobs.start({}, RECORD, OBTAIN, op.operation);
		const blocks = Array.from({ length: 600 }, (_, index) => ({ blockId: 'minecraft:stone', x: index, y: 60, z: 0 }));
		op.release({ state: 'FAILED', reasonCode: 'NO_ROUTE', message: 'no path to the tree', postAction: { observation: { blocks } } });
		await eventually(() => h.events.length === 1);
		const shown = h.events[0].job.result;
		assert.equal(shown.state, 'FAILED');
		assert.equal(shown.reasonCode, 'NO_ROUTE');
		assert.equal(typeof shown.failure, 'object', 'failure facts presented as for a tool result');
		assert.ok(Buffer.byteLength(JSON.stringify(shown), 'utf8') <= JOB_RESULT_BYTES);
		assert.deepEqual(jobResultView({ state: 'FAILED', reasonCode: 'NO_ROUTE', message: 'no path' }).failure.blockedBy, 'no path');
	});
});

test('a job\'s end merged with a long run of hits keeps its result when the owed history is shortened', () => {
	const record = { agentId: 'agent-a', goalRevision: 1, currentGoal: 'Get wood.' };
	const effects = Array.from({ length: 12 }, (_, index) => ({ id: `minecraft:effect_${index}`, amplifier: index, durationTicks: 1_000 + index }));
	const result = jobResultView({ state: 'FAILED', reasonCode: 'NO_ROUTE', message: 'no path to the tree', postAction: { observation: { blocks: Array.from({ length: 600 }, (_, index) => ({ blockId: 'minecraft:dirt', x: index, y: 61, z: 0 })) } } });
	const ended = { event: JOB_ENDED_EVENT, trigger: JOB_ENDED_EVENT, eventSequence: 1, job: { jobId: 'job-1', verb: 'obtain', target: { item: 'oak_log', count: 2 }, state: 'FAILED', result },
		observation: { eventSequence: 1, player: { x: 0, y: 64, z: 0, health: 20, effects } } };
	const hits = Array.from({ length: 30 }, (_, index) => ({ event: 'observation', trigger: 'damage', eventSequence: index + 2,
		observation: { eventSequence: index + 2, player: { x: 0, y: 64, z: 0, health: 19 - index % 10, lastAttacker: { type: 'minecraft:zombie' }, effects } } }));
	const input = buildNativeEventInput(record, { event: 'observation', trigger: 'damage', eventSequence: 100, mergedEvents: [ended, ...hits], observation: { eventSequence: 100, player: { x: 0, y: 64, z: 0, health: 9 } } });
	const payload = JSON.parse(input.slice(input.indexOf('\n') + 1));
	const entry = payload.mergedEvents.find(({ event }) => event === JOB_ENDED_EVENT);
	assert.equal(entry.shortened, true, 'the history went over its budget and the job\'s end was shortened');
	assert.deepEqual(entry.job.result, result, 'its result survives');
	assert.equal(entry.job.jobId, 'job-1');
});

test('switch on: a job that ends at once hands its result back in the call, with no wake', async () => {
	await withSwitches({ jobs: true }, async () => {
		const h = harness();
		const result = await h.jobs.start({}, RECORD, OBTAIN, async () => ({ state: 'FAILED', reasonCode: 'NO_SUCH_ITEM' }));
		assert.equal(result.reasonCode, 'NO_SUCH_ITEM');
		await new Promise((resolve) => setImmediate(resolve));
		assert.equal(h.events.length, 0);
		assert.equal(h.leases[0].released, 1);
		await assert.rejects(h.jobs.start({}, RECORD, OBTAIN, async () => { throw Object.assign(new Error('busy'), { code: 'NATIVE_ACTION_IN_PROGRESS' }); }), { code: 'NATIVE_ACTION_IN_PROGRESS' });
	});
});

test('switch on: a habit\'s own obtain stays blocking (the habit reads its result)', async () => {
	await withSwitches({ jobs: true }, async () => {
		const h = harness();
		const op = pending();
		const call = h.jobs.start({ habitTurned: true }, RECORD, OBTAIN, op.operation);
		let settled = false;
		call.then(() => { settled = true; });
		await new Promise((resolve) => setTimeout(resolve, 10));
		assert.equal(settled, false);
		op.release({ state: 'SUCCEEDED' });
		assert.equal((await call).state, 'SUCCEEDED');
		assert.equal(h.leases.length, 0);
	});
});

test('while a job runs: reads and chat pass, other body orders are refused, cancel and fight stop it', async () => {
	await withSwitches({ jobs: true }, async () => {
		const h = harness();
		const op = pending();
		const receipt = await h.jobs.start({}, RECORD, OBTAIN, op.operation);
		for (const tool of [{ kind: 'observe' }, { kind: 'inspect', section: 'blocks' }, { kind: 'action_status', actionId: 'x' }, { kind: 'action', actionType: 'chat', arguments: {} }, { kind: 'reflexes', reflexes: [] }]) {
			assert.equal(h.jobs.gate({ tool }, RECORD), null, tool.kind);
		}
		for (const tool of [{ kind: 'action', actionType: 'travel_to' }, { kind: 'start_action', actionType: 'mine_vein' }, { kind: 'obtain' }, { kind: 'action', actionType: 'wait' },
			{ kind: 'observe', step: { verb: 'look' } }]) {
			assert.throws(() => h.jobs.gate({ tool }, RECORD), (error) => error.code === 'NATIVE_ACTION_IN_PROGRESS' && error.message.includes(receipt.jobId), JSON.stringify(tool));
		}
		// cancelAction with the job's id: the job is stopped, its leg cancelled, and the call answers with the job's result.
		h.setAction({ actionId: 'leg-1', goalRevision: 1 });
		h.jobs.running('agent-a').entry = { orderId: 9 };
		const gated = h.jobs.gate({ tool: { kind: 'cancel_action', actionId: receipt.jobId, goalRevision: 1 } }, RECORD);
		assert.equal(typeof gated.then, 'function');
		assert.equal(h.interrupts.at(-1).forkStop.reasonCode, 'JOB_STOPPED');
		op.release({ state: 'INTERRUPTED', reasonCode: 'JOB_STOPPED' });
		const answered = await gated;
		assert.equal(answered.result.state, 'CANCELLED');
		assert.equal(answered.result.job.result.reasonCode, 'JOB_STOPPED');
		assert.deepEqual(h.cancels, [{ actionId: 'leg-1', by: 'model' }]);
		assert.deepEqual(h.stopping, [{ id: 9, by: 'model' }], 'the order ledger puts the stop down to the model');
		await new Promise((resolve) => setImmediate(resolve));
		assert.equal(h.events.length, 0, 'the cancel reports the stop; no end wake follows');
		assert.equal(h.jobs.running('agent-a'), null);
		// A fight stops the next job first, then runs.
		const second = pending();
		await h.jobs.start({}, RECORD, OBTAIN, second.operation);
		const fight = h.jobs.gate({ tool: { kind: 'action', actionType: 'fight_target', arguments: {} } }, RECORD);
		second.release({ state: 'INTERRUPTED', reasonCode: 'JOB_STOPPED' });
		const stopped = await fight;
		assert.equal(stopped.result, undefined);
		assert.equal(stopped.stoppedJob.result.reasonCode, 'JOB_STOPPED');
		assert.equal(h.events.length, 0);
	});
});

test('a fight that stops a job gets its result within the byte cap, as the end wake does', async () => {
	await withSwitches({ jobs: true }, async () => {
		const h = harness();
		const op = pending();
		await h.jobs.start({}, RECORD, OBTAIN, op.operation);
		const fight = h.jobs.gate({ tool: { kind: 'action', actionType: 'fight_target', arguments: {} } }, RECORD);
		const blocks = Array.from({ length: 600 }, (_, index) => ({ blockId: 'minecraft:stone', x: index, y: 60, z: 0 }));
		op.release({ state: 'INTERRUPTED', reasonCode: 'JOB_STOPPED', postAction: { observation: { blocks } } });
		const stopped = await fight;
		assert.equal(stopped.stoppedJob.result.reasonCode, 'JOB_STOPPED');
		assert.ok(Buffer.byteLength(JSON.stringify(stopped.stoppedJob.result), 'utf8') <= JOB_RESULT_BYTES);
	});
});

test('while a job runs: every fight or flight order stops it, as a step too; actionStatus answers for the job', async () => {
	await withSwitches({ jobs: true }, async () => {
		for (const tool of [{ kind: 'start_action', actionType: 'fight_until', arguments: {} }, { kind: 'start_action', actionType: 'use_ranged', arguments: {} },
			{ kind: 'action', actionType: 'flee_from', arguments: {} }, { kind: 'start_action', actionType: 'fight_until', arguments: {}, step: { verb: 'fight_until' } },
			{ kind: 'action', actionType: 'escape', arguments: {}, step: { verb: 'escape' } }]) {
			const h = harness();
			const op = pending();
			const receipt = await h.jobs.start({}, RECORD, OBTAIN, op.operation);
			assert.deepEqual(h.jobs.gate({ tool: { kind: 'action_status', actionId: receipt.jobId } }, RECORD).result, { state: 'RUNNING', jobId: receipt.jobId, verb: 'obtain', target: receipt.target });
			const gated = h.jobs.gate({ tool }, RECORD);
			op.release({ state: 'INTERRUPTED', reasonCode: 'JOB_STOPPED' });
			assert.equal((await gated).stoppedJob.result.reasonCode, 'JOB_STOPPED', JSON.stringify(tool));
		}
	});
});

test('a job\'s longer trip extends the job\'s own lease, not the call\'s', async () => {
	await withSwitches({ jobs: true }, async () => {
		const h = harness();
		let extendLease;
		const op = pending();
		await h.jobs.start({ extendLease: () => assert.fail('the call\'s lease ended with RUNNING') }, RECORD, OBTAIN, (run, request) => { extendLease = request.extendLease; return op.operation(); });
		extendLease(60_000);
		assert.equal(h.leases[0].extended, 60_000);
		op.release({ state: 'SUCCEEDED' });
		await eventually(() => h.leases[0].released === 1);
		extendLease(60_000);
		assert.equal(h.leases[0].extended, 60_000, 'no extension after the end');
	});
});

test('a stop that gives up waiting leaves the job\'s end to wake the model, and its stops the model\'s again', async () => {
	await withSwitches({ jobs: true, owns: true }, async () => {
		const h = harness({ stopWaitMs: 20 });
		const op = pending();
		const receipt = await h.jobs.start({}, RECORD, OBTAIN, op.operation);
		// The stop's wait timer is unref'd (it must not hold a stopping coordinator open); this keeps the test's loop alive.
		const alive = setInterval(() => {}, 1_000);
		try { await assert.rejects(h.jobs.gate({ tool: { kind: 'cancel_action', actionId: receipt.jobId, goalRevision: 1 } }, RECORD), (error) => error.code === 'NATIVE_ACTION_IN_PROGRESS' && /still stopping/.test(error.message)); }
		finally { clearInterval(alive); }
		assert.equal(h.run.ownStop('danger', 'HOSTILE_NEAR', 'HOSTILE_NEAR', ''), true, 'the job\'s mob stops are the model\'s again');
		op.release({ state: 'INTERRUPTED', reasonCode: 'JOB_STOPPED' });
		await eventually(() => h.events.some(({ event }) => event === JOB_ENDED_EVENT));
		assert.equal(h.events.find(({ event }) => event === JOB_ENDED_EVENT).job.result.reasonCode, 'JOB_STOPPED', 'the result no order collected reaches the model');
	});
});

test('a fight or flight order waiting on a job\'s stop is refused as stale when the body dies meanwhile', async () => {
	await withSwitches({ jobs: true }, async () => {
		const h = harness();
		const op = pending();
		await h.jobs.start({}, RECORD, OBTAIN, op.operation);
		const flee = h.jobs.gate({ tool: { kind: 'action', actionType: 'flee_from', arguments: {} } }, RECORD);
		h.jobs.dispose('agent-a');
		op.release({ state: 'INTERRUPTED', reasonCode: 'JOB_STOPPED' });
		await assert.rejects(flee, { code: 'STALE_NATIVE_TOOL' });
		assert.equal(h.events.length, 0);
	});
});

test('a death or a new goal ends the job with no wake and no lease left', async () => {
	await withSwitches({ jobs: true }, async () => {
		const h = harness();
		const op = pending();
		await h.jobs.start({}, RECORD, OBTAIN, op.operation);
		h.jobs.dispose('agent-a');
		assert.equal(h.leases[0].released, 1);
		assert.equal(h.jobs.running('agent-a'), null);
		op.release({ state: 'FAILED', reasonCode: 'NATIVE_ACTION_CANCELLED' });
		await new Promise((resolve) => setTimeout(resolve, 5));
		assert.equal(h.events.length, 0);
		assert.equal(h.leases[0].released, 1, 'released once');
	});
	await withSwitches({ jobs: true, owns: true }, async () => {
		const h = harness();
		const op = pending();
		await h.jobs.start({}, RECORD, OBTAIN, op.operation);
		h.jobs.dispose('agent-a');
		assert.equal(h.run.ownStop('danger', 'HOSTILE_NEAR', 'HOSTILE_NEAR', ''), false, 'a leg unwinding after a death owns no stop');
		assert.equal(h.run.ownStop('night', 'night'), false);
		op.release({ state: 'FAILED' });
		await new Promise((resolve) => setTimeout(resolve, 5));
		assert.equal(h.events.length, 0, 'no stale wake');
	});
});

test('an old job unwinding after a dispose leaves the next job, its step and its order alone', async () => {
	await withSwitches({ jobs: true }, async () => {
		const h = harness();
		const first = pending();
		h.steps.set('agent-a', { goalRevision: 1, orderId: 1 });
		await h.jobs.start({}, RECORD, OBTAIN, first.operation);
		h.jobs.dispose('agent-a');
		const nextEntry = { goalRevision: 1, orderId: 2 };
		h.steps.set('agent-a', nextEntry);
		const second = pending();
		const receipt = await h.jobs.start({}, RECORD, OBTAIN, second.operation);
		first.release({ state: 'FAILED', reasonCode: 'NATIVE_ACTION_CANCELLED' });
		await new Promise((resolve) => setTimeout(resolve, 5));
		assert.equal(h.jobs.running('agent-a').jobId, receipt.jobId);
		assert.equal(h.steps.get('agent-a'), nextEntry);
		assert.equal(h.ended.some(({ id }) => id === 2), false);
		assert.equal(h.events.length, 0);
	});
});

test('modelOwnsJobStops on: one leg\'s stop seen twice (obtain, then find) counts once toward the cap', async () => {
	await withSwitches({ jobs: true, owns: true }, async () => {
		const h = harness();
		const op = pending();
		await h.jobs.start({}, RECORD, OBTAIN, op.operation);
		for (let index = 0; index < MAX_DANGER_STOPS; index += 1) {
			assert.equal(h.run.ownStop('danger', 'HOSTILE_NEAR', 'HOSTILE_NEAR', '', `leg-${index}`), true);
			assert.equal(h.run.ownStop('danger', 'HOSTILE_NEAR', 'HOSTILE_NEAR', '', `leg-${index}`), true, 'the same leg again: the same answer');
		}
		assert.equal(h.run.ownStop('danger', 'HOSTILE_NEAR', 'HOSTILE_NEAR', '', 'leg-next'), false, 'the cap counts legs');
		assert.equal(h.run.ownStop('danger', 'HOSTILE_NEAR', 'HOSTILE_NEAR', '', 'leg-next'), false);
	});
});

test('modelOwnsJobStops on: a mob stop at low health still ends the job', async () => {
	await withSwitches({ jobs: true, owns: true }, async () => {
		const h = harness({ health: 6 });
		const op = pending();
		await h.jobs.start({}, RECORD, OBTAIN, op.operation);
		assert.equal(h.run.ownStop('danger', 'HOSTILE_NEAR', 'HOSTILE_NEAR', ''), false);
		assert.equal(h.events.length, 0);
	});
});

test('modelOwnsJobStops off: a danger wake starting a turn cuts the job, as the danger steer cut the blocking call', async () => {
	await withSwitches({ jobs: true }, async () => {
		const h = harness();
		const op = pending();
		await h.jobs.start({}, RECORD, OBTAIN, op.operation);
		assert.equal(h.run.ownStop, undefined, 'obtain and find keep their own stop rules');
		assert.equal(h.jobs.wakeStarted('agent-a', { nativeEvent: { event: 'observation', trigger: 'chat' } }), false);
		assert.equal(h.jobs.wakeStarted('agent-a', { nativeEvent: { event: 'observation', trigger: 'damage' } }), true);
		assert.equal(h.interrupts.at(-1), null, 'a danger interruption');
		op.release({ state: 'INTERRUPTED', reasonCode: 'DANGER' });
		await eventually(() => h.events.length === 1);
		assert.equal(h.events[0].job.result.reasonCode, 'DANGER', 'the stopped result comes back as the job\'s end');
	});
});

test('modelOwnsJobStops on: a mob stop wakes the model once per episode and the job goes on; other stops end it', async () => {
	let clock = 0;
	await withSwitches({ jobs: true, owns: true }, async () => {
		const h = harness({ now: () => clock });
		const op = pending();
		const receipt = await h.jobs.start({}, RECORD, OBTAIN, op.operation);
		assert.deepEqual(h.disarmed, ['agent-a'], 'an armed danger cut is dropped: the model is woken instead');
		assert.equal(typeof h.run.ownStop, 'function');
		const zombieHit = { nativeEvent: { event: 'observation', trigger: 'damage', observation: { player: { health: 15, lastAttacker: { uuid: 'z', type: 'minecraft:zombie', distance: 2 } } } } };
		assert.equal(h.jobs.wakeStarted('agent-a', zombieHit), false, 'no cut for a mob\'s danger wake');
		assert.equal(h.run.ownStop('danger', 'TRAVEL_DAMAGED: hit by a mob', 'TRAVEL_DAMAGED', 'Stopped: took damage from a mob (minecraft:zombie)'), true);
		assert.equal(h.events.length, 1);
		assert.equal(h.events[0].event, JOB_DANGER_EVENT);
		assert.equal(h.events[0].priority, 'urgent');
		assert.equal(h.events[0].job.state, 'RUNNING');
		assert.match(h.events[0].job.stop, new RegExp(`keeps running: cancelAction ${receipt.jobId}`));
		clock += 10_000;
		assert.equal(h.run.ownStop('danger', 'HOSTILE_NEAR: zombie', 'HOSTILE_NEAR', 'zombie 6 blocks'), true, 'the same episode goes on');
		assert.equal(h.events.length, 1, 'no second wake in one episode');
		clock += EPISODE_GAP_MS.danger + 1;
		assert.equal(h.run.ownStop('danger', 'HOSTILE_NEAR: skeleton', 'HOSTILE_NEAR', ''), true);
		assert.equal(h.events.length, 2, 'a new episode wakes again');
		// Lava, air, low health and a reflex hold still end the job as before.
		for (const code of ['LAVA_AHEAD', 'LOW_HEALTH', 'HELD_BY_REFLEX', 'DROWNING']) assert.equal(h.run.ownStop('danger', code, code, 'lava ahead'), false, code);
		assert.equal(h.run.ownStop('danger', 'fall', 'TRAVEL_DAMAGED', 'Stopped: took fall damage'), false, 'a fall is not a mob');
		assert.equal(h.run.ownStop('night', 'night falls: 2 min of open-sky walking'), true);
		assert.equal(h.events.at(-1).event, JOB_NIGHT_EVENT);
		assert.equal(h.events.at(-1).priority, 'ordinary');
		clock += 60_000;
		assert.equal(h.run.ownStop('night', 'night'), true);
		assert.equal(h.events.filter(({ event }) => event === JOB_NIGHT_EVENT).length, 1, 'one night wake per night');
		op.release({ state: 'SUCCEEDED', reasonCode: 'OBTAINED' });
		await eventually(() => h.events.some(({ event }) => event === JOB_ENDED_EVENT));
		assert.equal(h.run.ownStop('danger', 'HOSTILE_NEAR', 'HOSTILE_NEAR', ''), false, 'an ended job owns no stop');
	});
});

test('modelOwnsJobStops on: stops with no leg (a hostile between legs, seen on every retry) count once per episode', async () => {
	await withSwitches({ jobs: true, owns: true }, async () => {
		let now = 0;
		const h = harness({ now: () => now });
		const op = pending();
		await h.jobs.start({}, RECORD, OBTAIN, op.operation);
		for (let index = 0; index < 3 * MAX_DANGER_STOPS; index += 1) { now += 1000; assert.equal(h.run.ownStop('danger', 'HOSTILE_NEAR', 'HOSTILE_NEAR', ''), true, `retry ${index}`); }
		for (let index = 0; index < MAX_DANGER_STOPS - 1; index += 1) assert.equal(h.run.ownStop('danger', 'HOSTILE_NEAR', 'HOSTILE_NEAR', '', `leg-${index}`), true, 'one count used, the legs have the rest');
		assert.equal(h.run.ownStop('danger', 'HOSTILE_NEAR', 'HOSTILE_NEAR', '', 'leg-last'), false, 'the cap still holds');
		op.release({ state: 'INTERRUPTED', reasonCode: 'DANGER' });
		await eventually(() => h.events.some(({ event }) => event === JOB_ENDED_EVENT));
	});
});

test('modelOwnsJobStops on: past the cap of mob stops the job stops for the next one', async () => {
	await withSwitches({ jobs: true, owns: true }, async () => {
		let now = 0;
		const h = harness({ now: () => now });
		const op = pending();
		await h.jobs.start({}, RECORD, OBTAIN, op.operation);
		for (let index = 0; index < MAX_DANGER_STOPS; index += 1) { assert.equal(h.run.ownStop('danger', 'HOSTILE_NEAR', 'HOSTILE_NEAR', ''), true); now += EPISODE_GAP_MS.danger; }
		assert.equal(h.run.ownStop('danger', 'HOSTILE_NEAR', 'HOSTILE_NEAR', ''), false);
		op.release({ state: 'INTERRUPTED', reasonCode: 'DANGER' });
		await eventually(() => h.events.some(({ event }) => event === JOB_ENDED_EVENT));
	});
});

test('mob steers: a hostile, its arrow, a creeper, a hit with an attacker; not lava, fire, air, a fall, a cloud or a hit from nothing', () => {
	const wake = (trigger, player = {}, extra = {}) => ({ nativeEvent: { event: 'observation', trigger, observation: { player }, ...extra } });
	const attacker = { lastAttacker: { uuid: 'z', type: 'minecraft:zombie', distance: 2 } };
	for (const request of [wake('damage', attacker), wake('threat'), wake('projectile'), wake('threat', { threats: [{ type: 'minecraft:creeper', swelling: true }] })]) assert.equal(mobSteer(request), true, JSON.stringify(request));
	for (const trigger of ['lava', LAVA_FLOW_TRIGGER, 'fire', 'drowning', 'suffocation', 'fall', 'cloud']) assert.equal(mobSteer(wake(trigger, attacker)), false, trigger);
	assert.equal(mobSteer(wake('damage')), false, 'a hit with no attacker');
	assert.equal(mobSteer(wake('damage', { ...attacker, inLava: true })), false, 'a hit in lava');
	assert.equal(mobSteer(wake('damage', { ...attacker, onFire: true })), false, 'a hit while burning');
	assert.equal(mobSteer(wake('damage', { ...attacker, hurtBy: 'fall' })), false, 'a fall within 5 s of a zombie\'s hit');
	assert.equal(mobSteer(wake('damage', { ...attacker, hurtBy: 'mob_attack by minecraft:zombie' })), true, 'the zombie\'s own hit');
	assert.equal(mobSteer(wake('damage', { ...attacker, hurtBy: 'arrow' })), true, 'an arrow');
	assert.equal(mobSteer(wake('damage', { ...attacker, harm: { source: 'minecraft:fall' } })), false, 'a fall shown as harm');
	assert.equal(mobSteer(wake('threat', {}, { mergedEvents: [{ event: 'observation', trigger: 'lava' }] })), false, 'lava merged in still cuts');
});

test('modelOwnsJobStops on: a wake for lava, fire, air or a fall starting a turn still cuts the job', async () => {
	await withSwitches({ jobs: true, owns: true }, async () => {
		const h = harness();
		const op = pending();
		await h.jobs.start({}, RECORD, OBTAIN, op.operation);
		assert.equal(h.jobs.wakeStarted('agent-a', { nativeEvent: { event: 'observation', trigger: 'lava', observation: { player: { inLava: true } } } }), true);
		assert.equal(h.interrupts.at(-1), null, 'a danger interruption, as for a blocking call');
		op.release({ state: 'INTERRUPTED', reasonCode: 'DANGER' });
		await eventually(() => h.events.some(({ event }) => event === JOB_ENDED_EVENT));
	});
});

test('mob stops: a hostile near, a mob\'s hit and a blaze; not a fall or lava', () => {
	assert.equal(mobStop('HOSTILE_NEAR'), true);
	assert.equal(mobStop('BLAZE_EXPOSURE'), true);
	assert.equal(mobStop('NAVIGATION_DAMAGED', 'took damage from a mob'), true);
	assert.equal(mobStop('NAVIGATION_DAMAGED', 'took fall damage'), false);
	assert.equal(mobStop('LAVA_AHEAD', 'a mob'), false);
});

test('job wakes are protected and show the job', () => {
	const job = { jobId: 'job-1', verb: 'obtain', target: { item: 'oak_log', count: 2 }, state: 'SUCCEEDED', result: { state: 'SUCCEEDED', reasonCode: 'OBTAINED' } };
	assert.equal(protectedNativeWake({ priority: 'ordinary', nativeEvent: { event: JOB_ENDED_EVENT, trigger: JOB_ENDED_EVENT } }), true);
	assert.equal(protectedNativeWake({ priority: 'ordinary', nativeEvent: { event: JOB_NIGHT_EVENT, trigger: JOB_NIGHT_EVENT } }), true);
	const input = buildNativeEventInput({ agentId: 'agent-a', goalRevision: 1, currentGoal: 'Get wood.' }, { event: JOB_ENDED_EVENT, trigger: JOB_ENDED_EVENT, job, observation: { player: { health: 20 } } });
	const payload = JSON.parse(input.slice(input.indexOf('\n') + 1));
	assert.deepEqual(payload.job, job);
	const plain = buildNativeEventInput({ agentId: 'agent-a', goalRevision: 1, currentGoal: 'Get wood.' }, { event: 'observation', trigger: 'observation', observation: { player: { health: 20 } } });
	assert.equal(JSON.parse(plain.slice(plain.indexOf('\n') + 1)).job, undefined, 'no job field otherwise');
});

// The coordinator end to end: the fake bridge plays the mod, the fake planner the model.
const CONFIG = { bridge: { port: 25570, secret: 's'.repeat(32) }, codex: { controlProtocol: 'native_tools' } };
const TREE = Object.freeze([{ blockId: 'minecraft:oak_log', x: 30, y: 64, z: 30 }, { blockId: 'minecraft:oak_log', x: 30, y: 65, z: 30 }]);

async function launch() {
	const registry = new AgentRegistry();
	const planner = new FakePlanner(registry);
	planner.steers = [];
	planner.steerNativeTurn = async (request) => { planner.steers.push(request); return { turnId: 'deciding' }; };
	planner.interrupt = async () => {};
	const turns = [];
	let obtained = null, startedAt = null;
	planner.requestNativeTurn = (request) => {
		planner.requests.push(request);
		const promise = new Promise((resolve) => turns.push(resolve));
		if (planner.requests.length === 1) {
			startedAt = Date.now();
			obtained = request.executeTool({ agentId: request.agentId, goalRevision: request.goalRevision, turnId: 'turn-1', callId: 'call-1',
				tool: normalizeMinecraftToolCall('do_step', { verb: 'obtain', target: { item: 'oak_log', count: 4 }, why: 'wood for tools' }) });
			obtained.catch(() => {});
		}
		return promise;
	};
	const traces = [];
	const run = await start({ registry, planner, config: CONFIG, traceWriter: { write(event, details) { traces.push({ event, ...details }); } } });
	let resultSequence = 10_000;
	const send = run.bridge.send.bind(run.bridge);
	run.bridge.send = async (type, agentId, payload, options) => {
		await send(type, agentId, payload, options);
		if (type === 'action_cancel') queueMicrotask(() => run.bridge.emit('action_result', { agentId, payload: { goalRevision: 1, actionId: payload.actionId, state: 'CANCELLED', reasonCode: 'MODEL_CANCELLED', executionStarted: true, eventSequence: ++resultSequence } }));
	};
	const sampleInspection = run.bridge.sampleInspection.bind(run.bridge);
	run.bridge.sampleInspection = (request) => {
		if (!['blocks', 'survey'].includes(request.payload.query.section)) return sampleInspection(request);
		run.bridge.replyInspection(request, { entries: run.bridge.latestObservations.get(request.agentId)?.blocks ?? [], coverage: { hasMore: false } });
	};
	let sequence = 0;
	const observe = () => {
		const wire = factToWireObservation({ player: { x: 0, y: 64, z: 0, health: 20 }, inventory: { selectedSlot: 0, items: [] }, blocks: TREE }, 1, ++sequence, false, 1);
		run.bridge.emit('observation', { agentId: 'agent-a', payload: { ...wire, observedAtEpochMs: Date.now() } });
	};
	const legs = () => run.bridge.sent.filter(({ type }) => type === 'action_command');
	// The walk to the tree ends hit by a zombie, as the mod reports it.
	const hit = () => {
		const leg = legs().at(-1);
		run.bridge.emit('action_result', { agentId: 'agent-a', payload: { goalRevision: 1, actionId: leg.payload.actionId, actionType: leg.payload.actionType, state: 'FAILED',
			reasonCode: 'TRAVEL_DAMAGED', message: 'Stopped: took damage from a mob (minecraft:zombie)', executionStarted: true, physicalAttempted: true, eventSequence: ++resultSequence } });
		observe();
	};
	const call = (tool, callId) => planner.requests.at(-1).executeTool({ agentId: 'agent-a', goalRevision: 1, turnId: `turn-${planner.requests.length}`, callId, tool });
	const payloadOf = async (request) => {
		const input = typeof request.input === 'function' ? await request.input() : request.input;
		return JSON.parse(String(input).slice(String(input).indexOf('\n') + 1));
	};
	run.bridge.emit('goal_control', { agentId: 'agent-a', payload: { operation: 'start', goalRevision: 1, goal: 'Get wood.', goalSpec: immutableGoalSpec('Get wood.') } });
	observe();
	await eventually(() => planner.requests.length === 1);
	return { run, planner, traces, legs, hit, observe, call, payloadOf, obtained: () => obtained, startedAt: () => startedAt,
		endTurns: () => { for (const resolve of turns.splice(0)) resolve({ status: 'completed', toolCalls: 1 }); },
		stop: async () => { for (const resolve of turns.splice(0)) resolve({ status: 'completed', toolCalls: 1 }); await run.coordinator.stop(); } };
}

/** The first turn after the first whose wake names this event (as itself or merged into a newer wake). */
async function wakeFor(game, event) {
	for (const request of game.planner.requests.slice(1)) {
		const payload = await game.payloadOf(request);
		if (payload.event === event) return payload;
		const merged = payload.mergedEvents?.find((entry) => entry.event === event);
		if (merged !== undefined) return merged;
	}
	return null;
}

test('game: both switches off, obtain holds the model\'s call and a mob\'s hit ends it in that call', async () => {
	await withSwitches({}, async () => {
		const game = await launch();
		try {
			let settled = null;
			game.obtained().then((value) => { settled = value; }, (error) => { settled = { error }; });
			await eventually(() => game.legs().length === 1);
			await new Promise((resolve) => setTimeout(resolve, 100));
			assert.equal(settled, null, 'the call is still running');
			game.hit();
			await eventually(() => settled !== null);
			assert.equal(settled.state, 'INTERRUPTED');
			assert.equal(settled.reasonCode, 'DANGER');
			assert.equal(game.planner.requests.length, 1, 'no second turn: the result came back in the call');
			assert.equal(game.traces.some(({ event }) => /^skill_job_/.test(event)), false);
		} finally { await game.stop(); }
	});
});

test('game: background jobs on, stops off: RUNNING within 2 s, and the hit ends the job, whose result wakes the model', async () => {
	await withSwitches({ jobs: true }, async () => {
		const game = await launch();
		try {
			const receipt = await game.obtained();
			assert.ok(Date.now() - game.startedAt() < 2_000, 'returned within 2 s');
			assert.equal(receipt.state, 'RUNNING');
			assert.match(receipt.jobId, /^job-/);
			assert.equal(receipt.step.started, true);
			await eventually(() => game.legs().length === 1);
			// The model reads and chats while the job runs; a new body order is refused with a clear code.
			const look = await game.call(normalizeMinecraftToolCall('observe', {}), 'look-1');
			assert.ok(look !== null && typeof look === 'object');
			await assert.rejects(game.call(normalizeMinecraftToolCall('travelTo', { x: 5, y: 64, z: 5 }), 'walk-1'), (error) => error.code === 'NATIVE_ACTION_IN_PROGRESS' && error.message.includes(receipt.jobId));
			game.endTurns();
			await eventually(() => game.traces.some(({ event }) => event === 'native_turn_completed'));
			game.hit();
			await eventually(() => game.traces.some(({ event }) => event === 'skill_job_ended'));
			await eventually(() => game.planner.requests.length >= 2);
			const wake = await wakeFor(game, 'skill_job_ended');
			assert.ok(wake !== null, 'a turn starts for the job\'s end');
			assert.equal(wake.job.jobId, receipt.jobId);
			assert.equal(wake.job.result.state, 'INTERRUPTED', JSON.stringify(wake.job).slice(0, 400));
			assert.equal(wake.job.result.reasonCode, 'DANGER', 'today\'s stop rule ended the job');
			assert.match(wake.job.result.message, /TRAVEL_DAMAGED/);
		} finally { await game.stop(); }
	});
});

test('game: background jobs on, stops the model\'s: a hit starts a turn within 10 s while the job runs on', async () => {
	await withSwitches({ jobs: true, owns: true }, async () => {
		const game = await launch();
		try {
			const receipt = await game.obtained();
			assert.equal(receipt.state, 'RUNNING');
			await eventually(() => game.legs().length === 1);
			// The model ends its turn on the RUNNING receipt.
			game.endTurns();
			await eventually(() => game.traces.some(({ event }) => event === 'native_turn_completed'));
			const hitAt = Date.now();
			game.hit();
			await eventually(() => game.planner.requests.length >= 2);
			assert.ok(Date.now() - hitAt < 10_000);
			const wake = await wakeFor(game, 'skill_job_danger');
			assert.ok(wake !== null, 'the turn is for the job\'s danger');
			assert.equal(wake.job.state, 'RUNNING');
			assert.match(wake.job.stop, /TRAVEL_DAMAGED/);
			// The job goes on: obtain walks to the tree again, and no end was reported.
			await eventually(() => game.legs().length >= 2);
			assert.equal(game.traces.some(({ event }) => event === 'skill_job_ended'), false);
			// The danger steer into the open turn does not cut the job.
			const steered = game.planner.steers.length;
			const zombie = { uuid: 'zombie-1', type: 'minecraft:zombie', distance: 2 };
			game.run.bridge.emit('observation', { agentId: 'agent-a', payload: { ...factToWireObservation({ player: { x: 0, y: 64, z: 0, health: 12, lastAttacker: zombie }, inventory: { selectedSlot: 0, items: [] }, blocks: TREE }, 1, 900, true, 1, ['player.health']), observedAtEpochMs: Date.now() } });
			await eventually(() => game.planner.steers.length > steered);
			const dangerSteer = game.planner.steers.slice(steered).find((steer) => typeof steer.onInterrupt === 'function');
			assert.ok(dangerSteer !== undefined, 'the hit is steered into the open turn as danger');
			assert.equal(dangerSteer.onInterrupt(), false, 'the steer does not cut the job');
			await new Promise((resolve) => setTimeout(resolve, 200));
			assert.equal(game.traces.some(({ event }) => event === 'skill_job_ended'), false, 'still running after the steer');
			assert.equal(game.run.bridge.sent.some(({ type }) => type === 'action_cancel'), false, 'no leg was cut');
			// cancelAction with the job's id stops it in that call.
			const cancelled = await game.call(normalizeMinecraftToolCall('cancelAction', { actionId: receipt.jobId, goalRevision: 1 }), 'cancel-1');
			assert.equal(cancelled.state, 'CANCELLED');
			assert.equal(cancelled.jobId, receipt.jobId);
			await eventually(() => game.traces.some(({ event, stoppedBy }) => event === 'skill_job_ended' && stoppedBy === 'model'));
		} finally { await game.stop(); }
	});
});

test('game: a job that ends while the model\'s turn is still open reaches that turn with its result', async () => {
	await withSwitches({ jobs: true }, async () => {
		const game = await launch();
		try {
			const receipt = await game.obtained();
			assert.equal(receipt.state, 'RUNNING');
			await eventually(() => game.legs().length === 1);
			// The turn that called obtain has not ended when the job does.
			game.hit();
			await eventually(() => game.traces.some(({ event }) => event === 'skill_job_ended'));
			let carried = null;
			const seen = [];
			for (let tries = 0; carried === null && tries < 500; tries += 1) {
				for (const request of [...game.planner.steers, ...game.planner.requests.slice(1)]) {
					let payload;
					try { payload = await game.payloadOf(request); } catch (error) { seen.push(error.message); continue; }
					seen.push(payload.event);
					const entry = payload.event === 'skill_job_ended' ? payload : payload.mergedEvents?.find(({ event }) => event === 'skill_job_ended');
					if (entry !== undefined) { carried = entry; break; }
				}
				if (carried === null) await new Promise((resolve) => setTimeout(resolve, 10));
			}
			assert.ok(carried !== null, JSON.stringify([...new Set(seen)]));
			assert.equal(carried.job.jobId, receipt.jobId);
			assert.equal(carried.job.result.reasonCode, 'DANGER', 'the open turn gets the job\'s own result');
		} finally { await game.stop(); }
	});
});

test('game: escape as a step while a job runs stops the job, then escapes; no end wake follows', async () => {
	await withSwitches({ jobs: true }, async () => {
		const game = await launch();
		try {
			const receipt = await game.obtained();
			assert.equal(receipt.state, 'RUNNING');
			await eventually(() => game.legs().length === 1);
			const leg = game.legs()[0].payload.actionId;
			let escaped = null;
			game.call(normalizeMinecraftToolCall('do_step', { verb: 'escape' }), 'escape-1').then((value) => { escaped = value; }, (error) => { escaped = { error }; });
			await eventually(() => game.legs().some(({ payload }) => payload.actionType === 'escape') || escaped?.error !== undefined);
			assert.equal(escaped?.error, undefined, String(escaped?.error?.code ?? ''));
			assert.ok(game.run.bridge.sent.some(({ type, payload }) => type === 'action_cancel' && payload.actionId === leg), 'the job\'s leg was cut');
			await eventually(() => game.traces.some(({ event, jobId }) => event === 'skill_job_ended' && jobId === receipt.jobId));
			assert.equal(game.traces.find(({ event }) => event === 'skill_job_ended').stoppedBy, 'escape');
			await new Promise((resolve) => setTimeout(resolve, 200));
			assert.equal(await wakeFor(game, 'skill_job_ended'), null, 'the stop is the escape\'s to report');
		} finally { await game.stop(); }
	});
});

test('game: a new goal ends a running job: its leg is cut, no more legs, no job wake in the new goal', async () => {
	await withSwitches({ jobs: true, owns: true }, async () => {
		const game = await launch();
		try {
			const receipt = await game.obtained();
			assert.equal(receipt.state, 'RUNNING');
			await eventually(() => game.legs().length === 1);
			const leg = game.legs()[0].payload.actionId;
			game.endTurns();
			game.run.bridge.emit('goal_control', { agentId: 'agent-a', payload: { operation: 'replace', goalRevision: 2, goal: 'Find stone.', goalSpec: immutableGoalSpec('Find stone.') } });
			await eventually(() => game.run.bridge.sent.some(({ type, payload }) => type === 'action_cancel' && payload.actionId === leg));
			const legsAtCut = game.legs().length;
			game.observe();
			await new Promise((resolve) => setTimeout(resolve, 300));
			assert.equal(game.legs().filter(({ payload }) => payload.goalRevision !== 2).length, legsAtCut, 'no leg for the old goal after the cut');
			await eventually(() => game.traces.some(({ event, jobId, disposed }) => event === 'skill_job_ended' && jobId === receipt.jobId && disposed === true));
			assert.equal(await wakeFor(game, 'skill_job_ended'), null);
			assert.equal(await wakeFor(game, 'skill_job_danger'), null);
		} finally { await game.stop(); }
	});
});

// The portal stock habit (system1/habits.mjs) turns a walk into the lit portal into its own obtain, and reads that
// obtain's end: it must stay a blocking call with background jobs on, whether the walk came as an order or with after.
test('runtime: a habit\'s turned obtain stays blocking with jobs on, as an order and after a predecessor', async () => {
	await withSwitches({ jobs: true }, async () => {
		const before = process.env.MINEAGEN_PORTAL_STOCK_GATE, crossing = process.env.MINEAGEN_READY_CROSSING;
		delete process.env.MINEAGEN_PORTAL_STOCK_GATE;
		process.env.MINEAGEN_READY_CROSSING = 'off'; // with the crossing rules on, a walk into a lit portal is never turned
		const record = { agentId: 'stock-gate', provider: 'codex', model: 'm', reasoningEffort: 'low', goalRevision: 1 };
		const portal = { dimension: 'minecraft:overworld', x: 104, y: 64, z: 695, lit: true };
		const sample = () => ({ ready: true, observedAtEpochMs: Date.now(), world: { worldId: 'w', dimension: 'minecraft:overworld' },
			player: { x: 110.5, y: 64, z: 695.5, health: 20, foodLevel: 20, skyOpen: true, onGround: true }, position: { x: 110.5, y: 64, z: 695.5 },
			inventory: { selectedSlot: 0, items: [{ itemId: 'minecraft:iron_sword', slot: 0, count: 1 }, { itemId: 'minecraft:cooked_beef', slot: 1, count: 8 }] }, blocks: [], items: [], entities: [] });
		const stock = { line: 'usual next step: obtain cooked_porkchop count 9 before entering the portal', item: 'cooked_porkchop', count: 9, portals: [portal], worldId: 'w', deaths: 0 };
		let runtime, n = 0;
		runtime = new NativeToolRuntime({ registry: { get: () => record }, portalStock: () => stock, trace: () => {},
			bridge: { send: async (type, agentId, payload) => {
				const arrives = payload.actionType === 'travel_to' && Number.isFinite(payload.arguments?.x);
				// The walk east is still under way when the portal walk is ordered after it.
				const slow = payload.arguments?.x === 120.5;
				if (type === 'action_command') setTimeout(() => runtime.onActionResult(record, { actionId: payload.actionId, goalRevision: 1,
					state: arrives ? 'SUCCEEDED' : 'FAILED', reasonCode: arrives ? 'ARRIVED' : 'NO_ROUTE', executionStarted: true, physicalAttempted: true }), slow ? 100 : 1);
			} },
			requestObservation: async () => ({ observation: sample(), eventSequence: ++n + 1 }) });
		runtime.updateObservation(record, sample(), { eventSequence: ++n + 1 });
		let call = 0;
		const execute = (tool) => runtime.execute({ agentId: record.agentId, goalRevision: 1, turnId: `t${++call}`, callId: `c${call}`, tool, extendLease: () => {} }, record);
		try {
			const ordered = await execute(normalizeMinecraftToolCall('do_step', { verb: 'travel_to', target: { x: 104.5, y: 64, z: 695.5, tolerance: 1 }, why: 'use the lit portal' }));
			assert.equal(ordered.stockedTool?.kind, 'obtain', 'the walk was turned into the stock obtain');
			assert.notEqual(ordered.reasonCode, 'JOB_STARTED', 'the habit read the obtain\'s own end');
			const first = await execute(normalizeMinecraftToolCall('startAction', { actionType: 'travel_to', arguments: { x: 120.5, y: 64, z: 695.5, tolerance: 1 } }));
			assert.equal(first.state, 'RUNNING');
			const after = await execute(normalizeMinecraftToolCall('act', { actionType: 'travel_to', arguments: { x: 104.5, y: 64, z: 695.5, tolerance: 1 }, after: first.actionId }));
			assert.equal(after.stockedTool?.kind, 'obtain', 'the walk after was turned too');
			assert.notEqual(after.reasonCode, 'JOB_STARTED', 'the after path\'s turned obtain is blocking as well');
			assert.notEqual(after.state, 'RUNNING');
		} finally {
			await runtime.dispose(record.agentId, 'test_complete');
			if (before === undefined) delete process.env.MINEAGEN_PORTAL_STOCK_GATE; else process.env.MINEAGEN_PORTAL_STOCK_GATE = before;
			if (crossing === undefined) delete process.env.MINEAGEN_READY_CROSSING; else process.env.MINEAGEN_READY_CROSSING = crossing;
		}
	});
});

test('runtime: stops the model\'s, a lava steer armed before the job still cuts it when a mob\'s steer follows', async () => {
	await withSwitches({ jobs: true, owns: true }, async () => {
		const record = { agentId: 'agent-a', provider: 'codex', model: 'm', reasoningEffort: 'low', goalRevision: 1 };
		const runtime = new NativeToolRuntime({ registry: { get: () => record }, trace: () => {}, bridge: { send: async () => {} } });
		const lava = { nativeEvent: { event: 'observation', trigger: 'lava', observation: { player: { inLava: true } } } };
		const zombie = { nativeEvent: { event: 'observation', trigger: 'damage', observation: { player: { lastAttacker: { uuid: 'z', type: 'minecraft:zombie', distance: 2 } } } } };
		const cutBy = async () => runtime.skillJobs.start({}, record, OBTAIN, async (run) => ({ state: 'INTERRUPTED', reasonCode: run.interruptedBy ?? 'NOT_CUT' }));
		try {
			for (const [first, second] of [[lava, zombie], [zombie, lava]]) {
				runtime.interruptBlockingTool(record.agentId, { armNext: true, steer: first });
				runtime.interruptBlockingTool(record.agentId, { armNext: true, steer: second });
				assert.equal((await cutBy()).reasonCode, 'danger', 'the lava arming survives the mob\'s steer and cuts the job at once');
			}
			// A mob's steer alone is the model's: the job is not cut.
			runtime.interruptBlockingTool(record.agentId, { armNext: true, steer: zombie });
			let release;
			const held = runtime.skillJobs.start({}, record, OBTAIN, (run) => new Promise((resolve) => { release = () => resolve({ state: 'SUCCEEDED', reasonCode: run.interruptedBy ?? 'NOT_CUT' }); }));
			assert.equal((await held).state, 'RUNNING');
			release();
		} finally { await runtime.dispose(record.agentId, 'test_complete'); }
	});
});

test('game: stops the model\'s, a burn in lava while the job runs still cuts it for danger', async () => {
	await withSwitches({ jobs: true, owns: true }, async () => {
		const game = await launch();
		try {
			const receipt = await game.obtained();
			assert.equal(receipt.state, 'RUNNING');
			await eventually(() => game.legs().length === 1);
			// An interrupted turn ends, as the real planner's does.
			game.planner.interrupt = async () => { game.endTurns(); };
			game.run.bridge.emit('observation', { agentId: 'agent-a', payload: { ...factToWireObservation({ player: { x: 0, y: 64, z: 0, health: 12, inLava: true }, inventory: { selectedSlot: 0, items: [] }, blocks: TREE }, 1, 900, true, 1, ['player.health']), observedAtEpochMs: Date.now() } });
			// The burn reaches the model as a steer or a reissued turn (a hazard mid-call); either way the job is cut.
			await eventually(() => game.traces.some(({ event, jobId }) => event === 'skill_job_ended' && jobId === receipt.jobId));
			const ended = game.traces.find(({ event, jobId }) => event === 'skill_job_ended' && jobId === receipt.jobId);
			assert.equal(ended.reasonCode, 'DANGER', 'cut for danger, as the blocking call was');
			assert.equal(game.traces.some(({ event }) => event === 'skill_job_own_stop'), false, 'not taken as a mob stop');
		} finally { await game.stop(); }
	});
});

test('game: a death while escape waits on the job\'s stop refuses the escape, so no escape reaches the next body', async () => {
	await withSwitches({ jobs: true }, async () => {
		const game = await launch();
		try {
			const receipt = await game.obtained();
			assert.equal(receipt.state, 'RUNNING');
			await eventually(() => game.legs().length === 1);
			// The mod holds its answer to the cancel until after the death.
			const held = [];
			const send = game.run.bridge.send;
			game.run.bridge.send = async (type, agentId, payload, options) => {
				if (type !== 'action_cancel') return send(type, agentId, payload, options);
				held.push(() => send(type, agentId, payload, options));
			};
			let escaped = null;
			game.call(normalizeMinecraftToolCall('do_step', { verb: 'escape' }), 'escape-1').then((value) => { escaped = value; }, (error) => { escaped = { error }; });
			await eventually(() => held.length > 0);
			const t0 = Date.now();
			game.run.bridge.emit('goal_control', { agentId: 'agent-a', payload: { operation: 'dead', goalRevision: 1, updatedAtEpochMs: t0, death: { ...DEATH, cause: 'Probe was slain by Zombie', gameMode: 'survival', diedAtEpochMs: t0 } } });
			await eventually(() => game.traces.some(({ event, jobId, disposed }) => event === 'skill_job_ended' && jobId === receipt.jobId && disposed === true) || escaped !== null);
			game.run.bridge.send = send;
			for (const release of held.splice(0)) await release();
			await eventually(() => escaped !== null);
			assert.equal(escaped.error?.code, 'STALE_NATIVE_TOOL', JSON.stringify(escaped).slice(0, 300));
			await new Promise((resolve) => setTimeout(resolve, 100));
			assert.equal(game.legs().some(({ payload }) => payload.actionType === 'escape'), false, 'no escape sent to the next body');
		} finally { await game.stop(); }
	});
});
