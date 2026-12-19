import { runJavascriptSandbox } from './javascript-sandbox.mjs';
import { executeJavascriptCall, javascriptFacts } from './javascript-actions.mjs';
import { classifyObservationTrigger } from './observation-facts.mjs';
import { hazardEdge } from './native-program-executor.mjs';
import { MAX_PROGRAM_ACTIONS } from './arena-script/limits.mjs';

const terminal = new Set(['SUCCEEDED', 'FAILED', 'CANCELLED', 'TIMED_OUT']);

// NativeToolRuntime publishes adaptObservation facts: the position and sounds
// belong to the player and each visible entity is keyed by its stable id.
function programView(observation) {
	if (!observation?.player || observation.ready !== true) return observation;
	const { x, y, z, heard } = observation.player;
	return { ...observation, position: { x, y, z }, heard,
		entities: (observation.entities ?? []).map(e => ({ ...e, uuid: e.stableId, position: { x: e.x, y: e.y, z: e.z } })) };
}

function unavailable(o) {
	return !o || o.ready !== true || !o.player || ![o.player.x, o.player.y, o.player.z].every(Number.isFinite) || o.player.dead === true
		|| o.player.health <= 0 || o.status === 'PLAYER_DEAD' || o.death != null;
}

function progress(run) {
	return {
		engine: 'JavaScript', programId: run.programId, programVersion: 1, eventSequence: run.eventSequence,
		actions: run.actions, actionsSucceeded: run.succeeded, actionsFailed: run.failed,
		calls: run.calls, callsFailed: run.callsFailed, receipts: run.receipts.slice(),
	};
}

// The coordinator owns the body even while the child is waiting for a receipt.
// No request from an expired program can acquire a new action or resume its guest.
export class JavascriptProgramExecutor {
	#runs = new Map();

	status(record) {
		const run = this.#runs.get(record.agentId);
		if (run && record.goalRevision === run.revision) return { ...progress(run), engineState: run.stop ? 'STOPPING' : 'ACTIVE' };
	}

	cancel(agentId, reasonCode = 'NATIVE_PROGRAM_CANCELLED') {
		const run = this.#runs.get(agentId);
		if (!run || run.stop) return;
		const state = reasonCode === 'DANGER' ? 'YIELDED' : reasonCode === 'PROGRAM_DEADLINE' ? 'TIMED_OUT' : 'CANCELLED';
		run.stop = { state, reasonCode };
		run.controller.abort();
	}

	onObservation(record, { observation, eventSequence, priority }) {
		const run = this.#runs.get(record.agentId);
		if (!run || run.stop) return;
		if (record.goalRevision !== run.revision) return this.cancel(record.agentId, 'STALE_PLAN');
		if (!Number.isSafeInteger(eventSequence) || eventSequence <= run.eventSequence) return;
		const before = run.observation;
		run.observation = programView(observation);
		run.eventSequence = eventSequence;
		if (unavailable(observation) || before.world?.worldId !== observation.world?.worldId) {
			this.cancel(record.agentId, 'PLAYER_UNAVAILABLE');
		} else if (priority === 'urgent' || observation.reflexes?.firing || hazardEdge(before, observation)
			|| classifyObservationTrigger({}, observation, { previousPlayer: before.player }).priority === 'urgent') {
			this.cancel(record.agentId, 'DANGER');
		}
	}

	async run(record, { source, programId, maxActions = 64, timeoutMs = 30_000, provenance }, context) {
		const { agentId, goalRevision: revision } = record;
		if (this.#runs.has(agentId)) throw new Error('Program already running');
		if (unavailable(context.observation)) return { state: 'CANCELLED', reasonCode: 'PLAYER_UNAVAILABLE' };
		if (!Number.isSafeInteger(maxActions) || maxActions < 1 || maxActions > MAX_PROGRAM_ACTIONS) throw new RangeError('Invalid action limit');
		const run = { programId, revision, observation: programView(context.observation), eventSequence: context.eventSequence,
			controller: new AbortController(), actions: 0, succeeded: 0, failed: 0, calls: 0, callsFailed: 0, receipts: [] };
		this.#runs.set(agentId, run);
		const assertCurrent = () => {
			if (this.#runs.get(agentId) !== run || run.controller.signal.aborted) throw new Error('Program ended');
		};
		const refresh = async (after) => {
			assertCurrent();
			const fresh = await context.refreshObservation();
			assertCurrent();
			if (!Number.isSafeInteger(fresh?.eventSequence) || fresh.eventSequence <= after) {
				throw Object.assign(new Error('Missing fresh observation'), { code: 'FRESH_OBSERVATION_REQUIRED' });
			}
			this.onObservation(record, fresh);
			assertCurrent();
		};
		const action = async ({ type, ...args }) => {
			assertCurrent();
			if (run.actions >= maxActions) {
				run.stop = { state: 'YIELDED', reasonCode: 'PROGRAM_ACTION_LIMIT' };
				throw new Error('Action limit');
			}
			const stepId = 'js-' + ++run.actions;
			const actionId = programId + ':' + stepId;
			// Dispatch and cancellation can observe the same terminal result.
			// Record it once even if the guest has already been stopped.
			const pending = run.pending = { actionId, settle(result) {
				if (run.pending !== pending) return;
				if (!terminal.has(result?.state) || typeof result.reasonCode !== 'string') {
					throw Object.assign(new Error('Unconfirmed body result'), { code: 'INVALID_ACTION_RESULT' });
				}
				run.pending = null;
				if (result.state === 'SUCCEEDED') run.succeeded++;
				else run.failed++;
				run.receipts.push({ actionId, actionType: type, bodyActionId: result.actionId, sourceStepId: stepId,
					state: result.state, reasonCode: result.reasonCode, physicalAttempted: result.physicalAttempted });
			} };
			const eventSequence = run.eventSequence;
			const result = await context.executeAction({ actionId, action: { type, arguments: args },
				provenance: { ...provenance, programId, traceId: programId, version: 1, stepId, eventSequence } });
			pending.settle(result);
			assertCurrent();
			if (result.state === 'CANCELLED' || result.state === 'TIMED_OUT') {
				run.stop = { state: result.state, reasonCode: result.reasonCode };
				run.controller.abort();
				assertCurrent();
			}
			await refresh(eventSequence);
			return result;
		};
		const call = async (request) => {
			assertCurrent();
			run.calls++;
			const before = run.actions;
			if (request.name === 'findBlocks') run.coverage = null;
			const result = await executeJavascriptCall(request, {
				observe: () => { assertCurrent(); return run.observation; }, action,
				inspect: async query => {
					assertCurrent();
					try {
						const page = await context.inspect(query);
						assertCurrent();
						return page;
					} catch (error) {
						assertCurrent();
						if (!['TARGET_NOT_VISIBLE', 'TARGET_OUT_OF_RANGE'].includes(error.code)) throw error;
						return { state: 'FAILED', reasonCode: error.code, message: error.message };
					}
				},
				coverage: value => { run.coverage = value; },
			});
			assertCurrent();
			if (result.state === 'FAILED') {
				run.callsFailed++;
				run.lastFailure = result;
			}
			if (run.actions === before) await refresh(run.eventSequence);
			return { result, facts: { ...javascriptFacts(run.observation), coverage: run.coverage } };
		};

		let outcome;
		try {
			if (context.observation.reflexes?.firing || classifyObservationTrigger({}, context.observation).priority === 'urgent') {
				this.cancel(agentId, 'DANGER');
			}
			const value = await runJavascriptSandbox({ source, facts: javascriptFacts(run.observation),
				signal: run.controller.signal, call, timeoutMs });
			// Arbitrary player JSON must never be interpreted as a Minecraft fact,
			// receipt or wake by the presentation layer.
			outcome = { state: 'YIELDED', reasonCode: 'PROGRAM_EXHAUSTED', returnJson: JSON.stringify(value) };
		} catch (error) {
			if (error.code === 'JAVASCRIPT_TIMEOUT') this.cancel(agentId, 'PROGRAM_DEADLINE');
			outcome = run.stop ?? { state: run.pending ? 'UNKNOWN' : 'FAILED',
				reasonCode: error.code ?? 'PROGRAM_EXECUTION_FAILED', message: String(error.message).slice(0, 256) };
		} finally {
			run.controller.abort();
			// Keep the body reserved until the native cancellation has been acknowledged.
			if (run.pending) {
				const pending = run.pending;
				try { pending.settle(await context.cancelAction(pending.actionId)); }
				catch { outcome = { state: 'UNKNOWN', reasonCode: 'PROGRAM_CANCEL_ACK_TIMEOUT' }; }
			}
			this.#runs.delete(agentId);
		}
		return { ...outcome, ...progress(run), ...(run.lastFailure && { lastFailure: run.lastFailure }),
			...(run.stop?.reasonCode === 'DANGER' && { observation: structuredClone(run.observation) }) };
	}
}
