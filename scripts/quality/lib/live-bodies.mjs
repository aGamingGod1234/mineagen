// Several bodies on one booted test server, each driven by hand: join(s, name) summons one and returns its orders and readings.
import { DEFAULT_REFLEXES } from '../../../coordinator/src/reflexes.mjs';
import { followGoalRevision } from '../room-body-link.mjs';
import { deathCounter } from './damage-counter.mjs';

const sleep = ms => new Promise(done => setTimeout(done, ms));
const number = text => Number((/(-?\d+(?:\.\d+)?)[fdb]?\s*$/.exec(String(text).trim()) ?? [])[1]);
const TERMINAL = ['SUCCEEDED', 'FAILED', 'CANCELLED', 'TIMED_OUT'];

/** Summons a body at the world origin's surface, with the default reflexes; s comes from watch-replay.mjs boot(). */
export async function join(s, name) {
	const registered = s.inbox.wait('agent_registered', () => true, 60_000);
	await s.command('forceload add 0 0');
	for (let wait = 0; wait < 1200 && !/time is/i.test(await s.command('execute if loaded 0 0 0 run time query gametime')); wait++) await sleep(50);
	const reply = await s.command(`execute positioned 0 0 0 positioned over motion_blocking_no_leaves run mineagen summon gpt-6.1-sol low ${name}`);
	const e = await registered.catch(error => { throw new Error(`${error.message}: ${reply}`); });
	const record = { ...(e.payload.record ?? e.payload), agentId: e.agentId, provider: 'codex', model: 'gpt-6.1-sol', reasoningEffort: 'low', serviceTier: 'default' };
	await s.bridge.send('agent_ready', record.agentId, { goalRevision: record.goalRevision, reconciled: false });
	const started = s.inbox.wait('goal_control', g => g.agentId === record.agentId && g.payload.operation === 'start', 120_000);
	await s.command(`mineagen start ${name} Survive for 36000 seconds.`);
	record.goalRevision = (await started).payload.goalRevision;
	await s.bridge.send('agent_ready', record.agentId, { goalRevision: record.goalRevision, reconciled: false });
	followGoalRevision(s.bridge, record);
	let latest = null, ordinal = 0;
	s.bridge.on('observation', ev => { if (ev.agentId === record.agentId && ev.payload.ready) latest = ev.payload; });
	await s.bridge.send('reflex_update', record.agentId, { revision: 1, rules: DEFAULT_REFLEXES.map(rule => ({ ...structuredClone(rule), coordinatorDefault: true })), yield: false });
	/** Starts one body action; done resolves with its end, cancel() asks the body to stop. */
	const start = (actionType, args, waitMs) => {
		const id = `${name}-${++ordinal}`;
		const ended = s.inbox.wait('action_result', e => e.payload.actionId === id && TERMINAL.includes(e.payload.state), waitMs + 30_000);
		const done = (async () => {
			try {
				await s.bridge.send('action_command', record.agentId, { actionId: id, traceId: id, goalRevision: record.goalRevision, actionType, arguments: args,
					provenance: { provider: record.provider, model: record.model, reasoningEffort: record.reasoningEffort, serviceTier: record.serviceTier, traceId: id, programId: 'live-bodies', programVersion: 1, sourceStepId: id, eventSequence: latest?.eventSequence ?? 0 } });
				const result = (await ended).payload;
				await s.bridge.send('action_result_ack', record.agentId, { actionId: id, goalRevision: record.goalRevision });
				return { state: result.state, code: result.reasonCode, message: String(result.message ?? '').slice(0, 300) };
			} catch (error) { ended.catch(() => {}); return { state: 'ERROR', code: 'HARNESS', message: String(error?.message ?? error).slice(0, 200) }; }
		})();
		return { done, cancel: () => s.bridge.send('action_cancel', record.agentId, { actionId: id, goalRevision: record.goalRevision }).catch(() => {}) };
	};
	const pos = async () => String(await s.command(`data get entity ${name} Pos`)).match(/\[\s*(-?[\d.]+)d?,\s*(-?[\d.]+)d?,\s*(-?[\d.]+)d?\]/)?.slice(1).map(Number) ?? null;
	return { name, record, start, pos, latest: () => latest,
		health: async () => number(await s.command(`data get entity ${name} Health`)),
		deaths: () => deathCounter(text => s.command(text), name, { objective: 'deaths', unsetIsZero: true }),
		held: async (item) => number((/(\d+)/.exec(String(await s.command(`clear ${name} ${item} 0`))) ?? [])[1] ?? 0) || 0 };
}
