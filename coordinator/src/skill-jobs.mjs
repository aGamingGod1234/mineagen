import { randomUUID } from 'node:crypto';
import { getSwitch } from './switches.mjs';
import { actionLeaseTimeoutMs, requestedActionTimeoutMs } from './work-lease-supervisor.mjs';
import { nativeSteerInterruption } from './danger-lines.mjs';
import { STALL_STOP_CODE } from './wake-filter.mjs';
import { SEARCH_LOW_HEALTH } from './search-danger.mjs';
import { LAVA_FLOW_TRIGGER, placeHurt } from './observation-facts.mjs';
import { MAX_TOOL_RESULT_BYTES, toolResultContent } from './native-minecraft-tools.mjs';
import { isStationOrder } from './station-order.mjs';

/**
 * Background obtain and find (switch skills.backgroundJobs). The call starts the skill and returns RUNNING at once, so
 * the model's turn can end and every later input reaches it: obtain and find used to hold the model's call for up to
 * 15 minutes, and what happened meanwhile only reached it as a steer into that one call. The job runs on the same
 * blocking run and body as before; its end wakes the model with the result the call would have returned.
 *
 * While it runs the body is the job's: reads, inspection and chat pass; fight, flee and escape stop it first, and
 * cancelAction with its jobId stops it; any other body order is refused as NATIVE_ACTION_IN_PROGRESS, as a busy body
 * is. A death or a new goal (the runtime's dispose) ends it with no wake.
 *
 * skills.modelOwnsJobStops: obtain's and find's own stops for a mob and for night no longer end the job. The model is
 * woken once per episode with the fact (danger urgent, night ordinary) and the job goes on; a mob's danger steer does
 * not cut it either (lava, fire, air, a fall or a cloud still does). Lava, air, a reflex that held the body, and any stop at low health (find's SEARCH_LOW_HEALTH) still end it.
 */
export const JOB_ENDED_EVENT = 'skill_job_ended';
export const JOB_DANGER_EVENT = 'skill_job_danger';
export const JOB_NIGHT_EVENT = 'skill_job_night';
// The code the job ends with when an order of the model stopped it.
export const JOB_STOPPED_CODE = 'JOB_STOPPED';
const JOB_KINDS = new Set(['obtain', 'find']);
// Calls that never move the body: they pass while a job runs.
const READ_KINDS = new Set(['observe', 'inspect', 'capabilities', 'action_status', 'task_plan', 'notebook', 'query_memory', 'task_memory', 'reflexes']);
// Orders that take the body for themselves: the job is stopped first, then they run as asked.
const STOP_ACTIONS = new Set(['fight_target', 'fight_until', 'use_ranged', 'flee_from', 'escape']);
const STOP_KINDS = new Set(['action', 'start_action']);
// A mob's hit ends these (find-search.mjs HIT_STOPS); a fall, lava or fire gives other codes.
const HIT_STOPS = new Set(['TRAVEL_DAMAGED', 'NAVIGATION_DAMAGED', 'DAMAGE_TAKEN']);
const MOB_STOPS = new Set(['HOSTILE_NEAR', 'BLAZE_EXPOSURE']);
// Stops of one kind closer together than this are one episode, one wake. A night runs about 7 minutes of game time.
export const EPISODE_GAP_MS = Object.freeze({ danger: 30_000, night: 300_000 });
// Past this many mob stops the job stops for the next one as before: a mob it cannot shake is the model's to handle.
export const MAX_DANGER_STOPS = 20;
// How long a stop order waits for the job to hand back before the order is refused as still stopping.
const STOP_WAIT_MS = 15_000;

const codedError = (code, message) => Object.assign(new Error(message), { code });
// A job's end result as the wake shows it: a quarter of a tool result's cap, so it still fits beside the owed history
// (wake-input.mjs MAX_OWED_EVENT_BYTES, 16 KB) when the end wake is merged into a later one.
export const JOB_RESULT_BYTES = 4_096;

/** The job's result as the call would have shown it (failure facts presented, sizes capped), within JOB_RESULT_BYTES. */
export function jobResultView(result) {
	return JSON.parse(toolResultContent(result, true, MAX_TOOL_RESULT_BYTES - JOB_RESULT_BYTES).contentItems[0].text);
}

// Danger no mob makes: these still cut a job whose stops the model owns, as they cut a blocking call.
const PLACE_TRIGGERS = new Set(['lava', LAVA_FLOW_TRIGGER, 'fire', 'drowning', 'suffocation', 'fall', 'cloud']);

/**
 * A danger wake or steer the model owns with skills.modelOwnsJobStops on: every event in it is a mob's (a hostile, its
 * projectile, a creeper, a drawn bow, a hit with an attacker). Lava, fire, air, a fall or a cloud, or a hit with no
 * attacker, in lava or fire, or whose own source is a place (lastAttacker stays set 5 s, hurtBy names the last hit's
 * source), is not: that still cuts the job.
 */
export function mobSteer(request) {
	const top = request?.nativeEvent ?? null;
	const events = [top, ...(Array.isArray(top?.mergedEvents) ? top.mergedEvents : [])].filter((event) => event !== null && typeof event === 'object');
	if (events.length === 0) return !PLACE_TRIGGERS.has(request?.trigger);
	return events.every((event) => {
		const trigger = event.trigger ?? (event === top ? request?.trigger : undefined);
		if (PLACE_TRIGGERS.has(trigger)) return false;
		const player = (event.observation ?? (event === top ? request?.observation : null))?.player ?? {};
		return trigger !== 'damage' || typeof player.lastAttacker?.type === 'string' && player.inLava !== true && player.onFire !== true && !placeHurt(player);
	});
}

/** The mob stops the model owns with skills.modelOwnsJobStops on: a hostile near, a mob's hit, a blaze in sight. */
export function mobStop(code, message = '') {
	return MOB_STOPS.has(code) || HIT_STOPS.has(code) && /\bmob\b/.test(String(message ?? ''));
}

export class SkillJobs {
	#deps;
	#jobs = new Map();
	// Lifecycle ends per agent (dispose): an order that stopped a job checks no death or new goal came while it waited.
	#disposals = new Map();

	/**
	 * deps: blockingRun(record, operation), epoch(agentId), latest(agentId) (the latest observation entry), steps (the
	 * runtime's foreground step map), orders (order-ledger.mjs), action(agentId) (the running body action), cancel(record,
	 * actionId, by), interrupt(agentId, options) (interruptBlockingTool), disarm(agentId), workStarted(record, kind,
	 * options), onEvent(record, event), now(), trace(event, fields); stopWaitMs (optional, tests) replaces STOP_WAIT_MS.
	 */
	constructor(deps) { this.#deps = deps; }

	/** The running job of this agent, or null. */
	running(agentId) { return this.#jobs.get(agentId) ?? null; }

	/** True while a job holds this foreground step entry (the do_step that started it). */
	holds(entry) {
		if (entry == null) return false;
		for (const job of this.#jobs.values()) if (job.entry === entry) return true;
		return false;
	}

	/**
	 * Runs obtain or find (operation(run) on a blocking run). Off, or for a habit's own obtain (it reads the result), this
	 * is the blocking call as before. On, the job starts and the call returns RUNNING unless the job ended at once.
	 */
	async start(request, record, tool, operation) {
		const deps = this.#deps;
		// An enchant, brew or anvil order is a short errand the AI waits for (skills.enchant, skills.brew, skills.anvil).
		if (isStationOrder(tool)) return deps.blockingRun(record, (run) => operation(run, request));
		if (!getSwitch('skills.backgroundJobs').value || !JOB_KINDS.has(tool.kind) || request.habitTurned === true) return deps.blockingRun(record, (run) => operation(run, request));
		const owns = getSwitch('skills.modelOwnsJobStops').value === true;
		const { agentId } = record;
		const { timeoutMs: _timeoutMs, within: _within, ...target } = tool.arguments ?? {};
		const step = deps.steps.get(agentId);
		const job = { jobId: `job-${randomUUID().slice(0, 8)}`, verb: tool.kind, target, tool, record, goalRevision: record.goalRevision,
			entry: step?.goalRevision === record.goalRevision ? step : null, owns, settled: false, returned: false, disposed: false,
			stoppedBy: null, result: undefined, error: undefined, dangerStops: 0, dangerLeg: null, lastStop: {}, released: false, release: null };
		// The job's own lease: the call's lease ends with the RUNNING receipt.
		job.release = deps.workStarted(record, 'action', { timeoutMs: actionLeaseTimeoutMs(requestedActionTimeoutMs(tool)) });
		// A danger steer armed for the next blocking tool was meant to cut it; with the model owning the stops it is woken instead.
		if (owns) deps.disarm(agentId);
		this.#jobs.set(agentId, job);
		job.done = deps.blockingRun(record, (run) => {
			job.run = run;
			if (owns) run.ownStop = (kind, fact, code = null, message = '', leg = null) => this.#ownStop(job, kind, fact, code, message, leg);
			// The call's lease ended with the RUNNING receipt: a longer trip (obtain's iron trip, a count skill) extends the job's.
			return operation(run, { ...request, extendLease: (ms) => { if (!job.released) job.release?.extend?.(ms); } });
		}).then((result) => { job.result = result; }, (error) => { job.error = error; }).then(() => this.#ended(job))
			.catch((error) => deps.trace('skill_job_wake_failed', { agentId, jobId: job.jobId, code: error?.code ?? 'SKILL_JOB_WAKE_FAILED' }));
		// One turn of the event loop: a job that ends at once (refused, nothing to do, danger already armed) returns its result.
		await new Promise((resolve) => setImmediate(resolve));
		if (job.settled) {
			if (job.error !== undefined) throw job.error;
			return job.result;
		}
		job.returned = true;
		deps.trace('skill_job_started', { agentId, goalRevision: record.goalRevision, jobId: job.jobId, verb: job.verb, ownsStops: owns });
		return { state: 'RUNNING', reasonCode: 'JOB_STARTED', jobId: job.jobId, verb: job.verb, target,
			message: `${job.verb} runs on as background job ${job.jobId}: end your turn; its end wakes you with its result`
				+ (owns ? ', and a mob or nightfall wakes you while it runs on' : '')
				+ `. cancelAction ${job.jobId} stops it; fight, flee and escape stop it first; other body orders wait for its end.` };
	}

	/**
	 * A call while a job runs. Null: it passes. { result }: answered here (a cancel of the job). { stoppedJob }: the job
	 * was stopped and the call runs on. Throws NATIVE_ACTION_IN_PROGRESS for any other body order. Synchronous unless it stops.
	 */
	gate(request, record) {
		const job = this.#jobs.get(record.agentId);
		if (job === undefined) return null;
		const tool = request.tool;
		const stops = STOP_KINDS.has(tool.kind) && STOP_ACTIONS.has(tool.actionType);
		if (tool.kind === 'action_status' && tool.actionId === job.jobId) return { result: { state: 'RUNNING', jobId: job.jobId, verb: job.verb, target: job.target } };
		if (tool.kind === 'cancel_action') {
			const leg = this.#deps.action(record.agentId);
			if (tool.actionId === job.jobId || (leg !== undefined && tool.actionId === leg.actionId)) {
				return this.#stop(job, 'model').then((stopped) => ({ result: { state: 'CANCELLED', reasonCode: 'JOB_CANCELLED', jobId: job.jobId, job: stopped } }));
			}
		}
		if (stops) return this.#stop(job, tool.actionType).then((stopped) => ({ stoppedJob: stopped }));
		if (tool.step === undefined && (READ_KINDS.has(tool.kind) || tool.kind === 'action' && tool.actionType === 'chat')) return null;
		throw codedError('NATIVE_ACTION_IN_PROGRESS', `Background ${job.verb} job ${job.jobId} owns the body: end your turn and its end wakes you, `
			+ `or cancelAction ${job.jobId} to stop it; fight, flee and escape stop it themselves`);
	}

	/** A turn is starting for this wake. Danger cuts the job as the danger steer cuts a blocking call, unless the model owns it (a mob's). */
	wakeStarted(agentId, request) {
		const job = this.#jobs.get(agentId);
		if (job === undefined || job.settled || nativeSteerInterruption(request) !== 'danger' || job.owns && mobSteer(request)) return false;
		return this.#deps.interrupt(agentId);
	}

	/** The lifecycle ended (death, a new goal, a disconnect): the job ends with it, with no wake. */
	dispose(agentId) {
		this.#disposals.set(agentId, (this.#disposals.get(agentId) ?? 0) + 1);
		const job = this.#jobs.get(agentId);
		if (job === undefined) return;
		job.disposed = true;
		this.#release(job);
		this.#jobs.delete(agentId);
	}

	#release(job) {
		if (job.released) return;
		job.released = true;
		try { job.release?.(); } catch { /* the lease is the supervisor's to end */ }
	}

	async #stop(job, by) {
		job.stoppedBy ??= by;
		const { agentId } = job.record;
		const disposals = this.#disposals.get(agentId) ?? 0;
		// The model's own order ended its step: the order ledger files it as changed, not as stopped by the lifecycle.
		if (job.entry?.orderId != null) this.#deps.orders.stopping?.(agentId, job.entry.orderId, 'model');
		const leg = this.#deps.action(agentId);
		this.#deps.interrupt(agentId, { forkStop: { reasonCode: JOB_STOPPED_CODE, message: `stopped by ${by}` } });
		// The leg in flight is ended too: the order replaces it.
		if (leg !== undefined && leg.goalRevision === job.goalRevision) {
			try { await this.#deps.cancel(job.record, leg.actionId, by === 'model' ? 'model' : null); } catch { /* it ended on its own */ }
		}
		let timer = null;
		const settled = await Promise.race([job.done.then(() => true), new Promise((resolve) => { timer = setTimeout(() => resolve(false), this.#deps.stopWaitMs ?? STOP_WAIT_MS); timer.unref?.(); })]);
		clearTimeout(timer);
		// The order gave up on it: no one collects the result, so its end wakes the model as any job's end does, and its
		// own stops are the model's again meanwhile.
		if (!settled) job.stoppedBy = null;
		if (!settled) throw codedError('NATIVE_ACTION_IN_PROGRESS', `Background ${job.verb} job ${job.jobId} is still stopping; call again in a moment`);
		// A death keeps the goal revision: the order that stopped the job must not go on to the next body (as a step escape).
		const stale = () => job.disposed || (this.#disposals.get(agentId) ?? 0) !== disposals;
		if (stale()) throw codedError('STALE_NATIVE_TOOL', 'Lifecycle changed while stopping the background job');
		// A leg the stop left running (the runtime keeps one an interruption caught in flight) is cancelled as well.
		const kept = job.result?.running?.actionId ?? (job.result?.state === 'RUNNING' ? job.result.actionId : undefined);
		if (typeof kept === 'string' && this.#deps.action(agentId)?.actionId === kept) {
			try { await this.#deps.cancel(job.record, kept, by === 'model' ? 'model' : null); } catch { /* it ended on its own */ }
		}
		if (stale()) throw codedError('STALE_NATIVE_TOOL', 'Lifecycle changed while stopping the background job');
		return { jobId: job.jobId, verb: job.verb, target: job.target, result: jobResultView(this.#shown(job)) };
	}

	#shown(job) {
		if (job.error === undefined) return job.result;
		return { state: 'FAILED', reasonCode: job.error?.code ?? 'JOB_ERROR', message: String(job.error?.message ?? job.error).slice(0, 300) };
	}

	async #ended(job) {
		job.settled = true;
		this.#release(job);
		const { agentId } = job.record;
		if (this.#jobs.get(agentId) === job) this.#jobs.delete(agentId);
		// Ended before the call returned: the call itself hands the result back.
		if (!job.returned) return;
		const deps = this.#deps;
		if (job.entry !== null && deps.steps.get(agentId) === job.entry) deps.steps.delete(agentId);
		if (job.entry?.orderId != null) deps.orders.end(agentId, job.entry.orderId, job.error === undefined ? { result: job.result } : { error: job.error });
		let result = this.#shown(job);
		deps.trace('skill_job_ended', { agentId, goalRevision: job.goalRevision, jobId: job.jobId, verb: job.verb, state: result?.state ?? null, reasonCode: result?.reasonCode ?? null,
			...(job.stoppedBy === null ? {} : { stoppedBy: job.stoppedBy }), ...(job.disposed ? { disposed: true } : {}) });
		// The order that stopped it (still waiting on it) reports the stop; a dead body or a new goal has no one to report to.
		if (job.disposed || job.stoppedBy !== null || deps.latest(agentId)?.goalRevision !== job.goalRevision) return;
		// A stalled search's leg still running (step-wake-routing.mjs stops it): ended here, as the blocking call's caller did.
		if (result?.reasonCode === STALL_STOP_CODE && typeof result.running?.actionId === 'string') {
			const { running, ...rest } = result;
			let cancelled;
			try { cancelled = await deps.cancel(job.record, running.actionId, null); } catch (error) { cancelled = { state: 'FAILED', reasonCode: error?.code ?? 'ACTION_ERROR' }; }
			result = cancelled?.state === 'CANCELLED' ? { ...rest, stoppedLeg: { actionId: running.actionId, cancel: 'CANCELLED' } }
				: { ...result, stoppedLeg: { actionId: running.actionId, cancel: cancelled?.state ?? null } };
		}
		this.#notify(job, JOB_ENDED_EVENT, 'ordinary', { state: result?.state ?? 'FAILED', result: jobResultView(result) });
	}

	/** An own stop the model owns: wakes it once per episode and tells the skill to go on (true), or false to stop as before. */
	#ownStop(job, kind, fact, code, message, leg = null) {
		if (job.settled || job.disposed || job.stoppedBy !== null || !['danger', 'night'].includes(kind)) return false;
		if (kind === 'danger') {
			// One leg's stop seen twice (obtain's check, then find's) is one stop: the same answer, counted once.
			if (typeof leg === 'string' && job.dangerLeg?.leg === leg) return job.dangerLeg.owned;
			const health = this.#deps.latest(job.record.agentId)?.observation?.player?.health;
			const owned = mobStop(code, message) && job.dangerStops < MAX_DANGER_STOPS && !(Number.isFinite(health) && health <= SEARCH_LOW_HEALTH);
			if (typeof leg === 'string') job.dangerLeg = { leg, owned };
			if (!owned) return false;
			// A stop with no leg (a hostile seen between legs, checked again on every retry) counts once per episode: one
			// mob that stays near a retry loop must not use up the cap by itself. A leg's stop counts each time.
			const last = job.lastStop.danger;
			if (typeof leg === 'string' || last === undefined || this.#deps.now() - last >= EPISODE_GAP_MS.danger) job.dangerStops += 1;
		}
		const now = this.#deps.now();
		const last = job.lastStop[kind];
		job.lastStop[kind] = now;
		if (last !== undefined && now - last < EPISODE_GAP_MS[kind]) return true;
		const line = String(fact ?? kind).slice(0, 200);
		this.#deps.trace('skill_job_own_stop', { agentId: job.record.agentId, goalRevision: job.goalRevision, jobId: job.jobId, kind, code });
		this.#notify(job, kind === 'danger' ? JOB_DANGER_EVENT : JOB_NIGHT_EVENT, kind === 'danger' ? 'urgent' : 'ordinary', { state: 'RUNNING',
			stop: `${line}; the ${job.verb} job keeps running: cancelAction ${job.jobId}, fight, flee or escape stop it, or let it run` });
		return true;
	}

	#notify(job, event, priority, fields) {
		const { agentId } = job.record;
		const latest = this.#deps.latest(agentId);
		// A dead body keeps its goal revision: a leg unwinding after the dispose wakes no one.
		if (job.disposed || latest?.goalRevision !== job.goalRevision) return;
		const trace = (error) => this.#deps.trace('skill_job_wake_failed', { agentId, jobId: job.jobId, code: error?.code ?? 'SKILL_JOB_WAKE_FAILED' });
		try {
			Promise.resolve(this.#deps.onEvent(job.record, { event, trigger: event, priority, goalRevision: job.goalRevision, tool: job.tool,
				job: { jobId: job.jobId, verb: job.verb, target: job.target, ...fields },
				observation: structuredClone(latest.observation), eventSequence: latest.eventSequence })).catch(trace);
		} catch (error) { trace(error); }
	}
}
