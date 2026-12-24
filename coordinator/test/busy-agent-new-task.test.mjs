import assert from 'node:assert/strict';
import test from 'node:test';
import { AgentRegistry } from '../src/agent-registry.mjs';
import { FakePlanner, ManualTimerQueue, eventually, start } from './fixtures/dynamic-main-fixture.mjs';

// A player gives a free task ("beat the game") to a bot that is already working. Minecraft may refuse it, or its words may
// make no sense; either way the task the bot is on goes on. An agent_error at the running revision fails that task in Minecraft.
const REQUEST = { requestId: '00000000-0000-4000-8000-000000000901', originalRequest: 'Get a good pickaxe', candidateIds: ['minecraft:iron_pickaxe'] };

async function busy() {
	const timers = new ManualTimerQueue(), registry = new AgentRegistry(), planner = new FakePlanner(registry);
	const run = await start({ registry, planner, setGoalSpecTimeout: timers.schedule, clearGoalSpecTimeout: timers.cancel });
	run.bridge.emit('goal_control', { agentId: 'agent-a', payload: { operation: 'start', goalRevision: 1, updatedAtEpochMs: 2, goal: 'collect 64 oak logs' } });
	await eventually(() => registry.get('agent-a').currentGoal === 'collect 64 oak logs');
	const sent = (type) => run.bridge.sent.filter((message) => message.type === type);
	const refuse = (reasonCode) => run.bridge.emit('goal_spec_result', { agentId: 'agent-a', payload: { requestId: REQUEST.requestId, status: 'rejected', reasonCode } });
	return { run, timers, planner, sent, refuse };
}

for (const reasonCode of ['INVALID_TRANSITION', 'QUEUE_FULL', 'NO_CURRENT_GOAL', 'GOAL_DRAFT_FORBIDDEN', 'AGENT_RESERVED']) {
	test(`a new task Minecraft refuses with ${reasonCode} is not asked again and the running task goes on`, async () => {
		const { run, timers, planner, sent, refuse } = await busy();
		try {
			run.bridge.emit('goal_spec_request', { agentId: 'agent-a', payload: REQUEST });
			await eventually(() => sent('goal_spec_proposal').length === 1);
			refuse(reasonCode);
			await new Promise((resolve) => setImmediate(resolve));
			assert.equal(timers.pendingCount, 0, 'no other wording of the task changes what the bot is doing');
			assert.equal(planner.goalSpecRequests.length, 1);
			assert.deepEqual(sent('agent_error'), []);
		} finally { await run.coordinator.stop(); }
	});
}

test('a new task nobody can read leaves the running task alone, and the players are told', async () => {
	const { run, timers, sent, refuse } = await busy();
	try {
		run.bridge.emit('goal_spec_request', { agentId: 'agent-a', payload: REQUEST });
		for (let refusal = 1; refusal <= 4; refusal += 1) {
			await eventually(() => sent('goal_spec_proposal').length === refusal);
			refuse('INVALID_GOAL_PREDICATE');
			if (refusal <= 3) {
				await eventually(() => timers.pendingCount === 1);
				await timers.runNext();
			}
		}
		await eventually(() => sent('agent_notice').length + sent('agent_error').length > 0);
		assert.deepEqual(sent('agent_error'), []);
		assert.deepEqual(sent('agent_notice').map(({ payload }) => [payload.severity, payload.code]), [['warning', 'TASK_NOT_READ']]);
		assert.match(sent('agent_notice')[0].payload.message, /going on with/);
	} finally { await run.coordinator.stop(); }
});
