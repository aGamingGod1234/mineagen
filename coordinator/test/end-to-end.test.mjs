import assert from 'node:assert/strict';
import test from 'node:test';

import { AgentPlanner } from '../src/agent-planner.mjs';
import { AgentRegistry } from '../src/agent-registry.mjs';
import { PlanningScheduler } from '../src/planning-scheduler.mjs';
import { eventually, factToWireObservation, realPlannerProvider, record, start } from './fixtures/dynamic-main-fixture.mjs';

const PROFILES = [
	{ ...record('agent-55'), model: 'gpt-5.5', reasoningEffort: 'xhigh' },
	{ ...record('agent-56'), model: 'gpt-5.6-sol', reasoningEffort: 'high' },
];

test('two agents playing at once, through a reconnect, each see only their own goal and position', async () => {
	const turns = [];
	const provider = realPlannerProvider(async (input, options, { agentId, model }) => {
		turns.push({ agentId, model, input });
		await new Promise(() => {});
	});
	const registry = new AgentRegistry({ agentCap: 2 }), scheduler = new PlanningScheduler();
	const planner = new AgentPlanner({ registry, scheduler, codexService: provider });
	const run = await start({ registry, scheduler, planner, codexService: provider, initialRegistry: PROFILES });
	const readies = () => run.bridge.sent.filter((message) => message.type === 'agent_ready').length;
	try {
		await eventually(() => readies() === 2);
		run.bridge.emit('disconnected');
		run.bridge.emit('ready', { serverInstanceId: 'test-2', registry: PROFILES });
		await eventually(() => readies() === 4);
		PROFILES.forEach(({ agentId }, index) => {
			run.bridge.emit('goal_control', { agentId, payload: { operation: 'start', goalRevision: 1, goal: `private goal for ${agentId}` } });
			run.bridge.emit('observation', { agentId, payload: factToWireObservation({ player: { x: 1000 + index * 1111, health: 20 } }, 1, 1, true, 1) });
		});
		await eventually(() => new Set(turns.map((turn) => turn.agentId)).size === 2);
		PROFILES.forEach(({ agentId, model }, index) => {
			const own = turns.filter((turn) => turn.agentId === agentId), other = PROFILES[1 - index].agentId;
			for (const turn of own) {
				assert.equal(turn.model, model);
				assert.match(turn.input, new RegExp(`private goal for ${agentId}`));
				assert.match(turn.input, new RegExp(String(1000 + index * 1111)));
				assert.doesNotMatch(turn.input, new RegExp(`${other}|${1000 + (1 - index) * 1111}`));
			}
		});
	} finally {
		await run.coordinator.stop();
	}
});
