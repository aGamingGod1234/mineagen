import assert from 'node:assert/strict';
import test from 'node:test';
import { AgentRegistry, DynamicAgentState } from '../src/agent-registry.mjs';
import { normalizeMinecraftToolCall } from '../src/native-minecraft-tools.mjs';
import { validateProtocolV2Payload } from '../src/protocol-v2.mjs';
import { DEATH, DeferredCompletionBridge, FakePlanner, record, immutableGoalSpec, eventually, start } from './fixtures/dynamic-main-fixture.mjs';

// While a finished goal waits for the operator's confirmation the model decides nothing, and every way the wait ends clears it.
const NATIVE_CONFIG = {
	bridge: { port: 25570, secret: 's'.repeat(32) },
	codex: { controlProtocol: 'native_tools', launchProfile: { agentId: 'coordinator', model: 'gpt-5.6-sol', reasoningEffort: 'high', serviceTier: 'fast' } },
};
const ZOMBIE = '00000000-0000-0000-0000-0000000000a1';
const FIGHT = normalizeMinecraftToolCall('act', { actionType: 'fight_target', arguments: { targetId: ZOMBIE, timeoutMs: 15_000 } });
const FINISH = { kind: 'finish', summary: 'Armor equipped.' };
const PLAYER = '11111111-1111-4111-8111-111111111111';
const settle = async () => { for (let index = 0; index < 8; index += 1) await new Promise((resolve) => setImmediate(resolve)); };

function scriptedPlanner(registry, turns) {
	const planner = new FakePlanner(registry);
	planner.outcomes = [];
	planner.steerNativeTurn = async () => {};
	planner.requestNativeTurn = async (request) => {
		planner.requests.push(request);
		const turn = planner.requests.length;
		let calls = 0;
		for (const [index, step] of (turns[turn - 1] ?? []).entries()) {
			calls += 1;
			const outcome = await request.executeTool({ agentId: request.agentId, goalRevision: request.goalRevision, turnId: `turn-${turn}`, callId: `call-${turn}-${index}`, tool: step })
				.then((result) => ({ turn, tool: step.kind, result }), (error) => ({ turn, tool: step.kind, error }));
			planner.outcomes.push(outcome);
		}
		return { status: 'completed', toolCalls: calls };
	};
	return planner;
}

async function launch(turns, { automaticInspections = true } = {}) {
	const bridge = new DeferredCompletionBridge();
	bridge.automaticInspections = automaticInspections;
	const registry = new AgentRegistry();
	const planner = scriptedPlanner(registry, turns);
	const run = await start({ bridge, registry, planner, config: NATIVE_CONFIG });
	bridge.emit('goal_control', { agentId: 'agent-a', payload: { operation: 'start', goalRevision: 1, goal: 'Equip netherite armor.', goalSpec: immutableGoalSpec('Equip netherite armor.', { type: 'operator_confirmed' }) } });
	bridge.emit('observation', { agentId: 'agent-a', payload: { goalRevision: 1, eventSequence: 1, observation: { player: { x: 0, y: 64, z: 0 } } } });
	return { bridge, registry, planner, run };
}

function answerCompletion(bridge, index, verified) {
	const completion = bridge.sent.filter(({ type }) => type === 'goal_completed')[index];
	bridge.emit('goal_completion_result', { agentId: 'agent-a', payload: {
		goalRevision: 1, traceId: completion.payload.traceId, goalFingerprint: completion.payload.goalFingerprint,
		verified, reasonCode: verified ? 'PREDICATE_SATISFIED' : 'PREDICATE_FAILED', facts: [{ type: 'operator_confirmed', satisfied: verified }],
	} });
}

const waitingSends = (bridge) => bridge.sent.filter(({ type, payload }) => type === 'planning_state' && payload.waiting !== undefined);
const fights = (bridge) => bridge.sent.filter(({ type, payload }) => type === 'action_command' && payload.actionType === 'fight_target');

async function taskView(bridge, goalRevision) {
	const before = bridge.sent.filter(({ type }) => type === 'task_view').length;
	bridge.emit('task_view_request', { agentId: 'agent-a', payload: { goalRevision } });
	await eventually(() => bridge.sent.filter(({ type }) => type === 'task_view').length > before);
	const view = bridge.sent.filter(({ type }) => type === 'task_view').at(-1).payload;
	validateProtocolV2Payload('task_view', view);
	return view;
}

async function awaitingAgent(turns) {
	const launched = await launch(turns);
	await eventually(() => launched.bridge.sent.some(({ type }) => type === 'goal_completed'));
	answerCompletion(launched.bridge, 0, false);
	await eventually(() => waitingSends(launched.bridge).some(({ payload }) => payload.waiting === 'operator_confirmation'));
	return launched;
}

test('a finish awaiting confirmation sends waiting at once, and a body action while waiting keeps it', async () => {
	const { bridge, planner, run } = await awaitingAgent([[FINISH, FIGHT]]);
	try {
		const set = waitingSends(bridge).find(({ payload }) => payload.waiting === 'operator_confirmation');
		validateProtocolV2Payload('planning_state', set.payload);
		assert.equal(set.payload.goalRevision, 1);
		assert.equal(typeof set.payload.stepStatus, 'string', 'waiting always rides with stepStatus, so the send stays display only');
		assert.equal((await taskView(bridge, 1)).waiting, 'operator_confirmation');
		await eventually(() => fights(bridge).length === 1);
		await settle();
		assert.equal(planner.outcomes[0].result.state, 'AWAITING_OPERATOR_CONFIRMATION');
		assert.equal(waitingSends(bridge).at(-1).payload.waiting, 'operator_confirmation', 'defending while waiting is not a new finish');
		assert.equal((await taskView(bridge, 1)).waiting, 'operator_confirmation');
	} finally {
		await run.coordinator.stop();
	}
});

test('a question still open ends at once when Minecraft has already moved on, and its late answer changes nothing', async () => {
	const questions = [
		[FINISH, 'goal_completed', 'NATIVE_COMPLETION_CANCELLED', (bridge) => answerCompletion(bridge, 0, true)],
		[{ kind: 'observe' }, 'inspection_request', 'INSPECTION_CANCELLED', (bridge, asked) => bridge.emit('inspection_result', { agentId: 'agent-a', payload: {
			goalRevision: 1, requestId: asked.payload.requestId, error: { code: 'STALE_REVISION', message: 'Inspection goal revision is stale' } } })],
	];
	for (const [tool, type, code, answerLate] of questions) {
		for (const control of [{ operation: 'complete', goalRevision: 2 }, { operation: 'steer', goalRevision: 2, goal: 'Dig a cellar.' }]) {
			const { bridge, planner, registry, run } = await launch([[tool]], { automaticInspections: false });
			try {
				await eventually(() => bridge.sent.some((message) => message.type === type));
				const asked = bridge.sent.find((message) => message.type === type);
				bridge.emit('goal_control', { agentId: 'agent-a', payload: control });
				await eventually(() => planner.outcomes.length > 0 && registry.get('agent-a').goalRevision === 2);
				assert.equal(planner.outcomes[0].error?.code, code, control.operation);
				await settle();
				const now = () => [registry.get('agent-a').currentGoal, registry.get('agent-a').state, planner.outcomes.length];
				const before = now();
				answerLate(bridge, asked);
				await settle();
				assert.deepEqual(now(), before, `${type} ${control.operation}`);
				assert.equal(bridge.sent.some((message) => message.type === 'agent_error'), false, `${type} ${control.operation}`);
			} finally {
				await run.coordinator.stop();
			}
		}
	}
});

test('the operator confirms by message, the new finish clears the wait', async () => {
	const { bridge, planner, run } = await awaitingAgent([[FINISH], [FINISH]]);
	try {
		bridge.emit('conversation_event', { agentId: 'agent-a', payload: {
			sequence: 1, kind: 'player_message', sourceId: PLAYER, operator: true, recipientId: 'agent-a', scope: 'direct',
			text: 'Looks good, you can finish.', goalRevision: 1, observedAtEpochMs: 11,
		} });
		await eventually(() => bridge.sent.filter(({ type }) => type === 'goal_completed').length === 2);
		answerCompletion(bridge, 1, true);
		await eventually(() => planner.outcomes.length === 2);
		assert.notEqual(planner.outcomes[1].result?.state, 'AWAITING_OPERATOR_CONFIRMATION');
		await eventually(() => waitingSends(bridge).at(-1).payload.waiting === '');
		assert.equal((await taskView(bridge, 1)).waiting, undefined);
	} finally {
		await run.coordinator.stop();
	}
});

test('a death keeps the revision but clears the wait in Minecraft at once', async () => {
	const { bridge, run } = await awaitingAgent([[FINISH]]);
	try {
		const before = waitingSends(bridge).length;
		bridge.emit('goal_control', { agentId: 'agent-a', payload: { operation: 'dead', goalRevision: 1, updatedAtEpochMs: Date.now(), death: DEATH } });
		await eventually(() => waitingSends(bridge).length > before);
		const cleared = waitingSends(bridge).at(-1).payload;
		assert.deepEqual([cleared.goalRevision, cleared.waiting], [1, '']);
		assert.equal((await taskView(bridge, 1)).waiting, undefined);
	} finally {
		await run.coordinator.stop();
	}
});

test('a replaced goal starts without the old wait', async () => {
	const { bridge, run } = await awaitingAgent([[FINISH]]);
	try {
		bridge.emit('goal_control', { agentId: 'agent-a', payload: { operation: 'replace', goalRevision: 2, goal: 'Mine iron.', goalSpec: immutableGoalSpec('Mine iron.', { type: 'operator_confirmed' }) } });
		bridge.emit('observation', { agentId: 'agent-a', payload: { goalRevision: 2, eventSequence: 2, observation: { player: { x: 0, y: 64, z: 0 } } } });
		await eventually(() => bridge.sent.some(({ type, payload }) => type === 'planning_state' && payload.goalRevision === 2));
		await settle();
		assert.equal((await taskView(bridge, 2)).waiting, undefined);
		assert.ok(!waitingSends(bridge).some(({ payload }) => payload.goalRevision === 2 && payload.waiting !== ''), 'revision 2 never says waiting');
	} finally {
		await run.coordinator.stop();
	}
});

test('an operator complete ends the wait in the view', async () => {
	const { bridge, registry, run } = await awaitingAgent([[FINISH]]);
	try {
		// Minecraft's complete moves the goal to a new revision (registry: only dead and respawn keep it).
		bridge.emit('goal_control', { agentId: 'agent-a', payload: { operation: 'complete', goalRevision: 2 } });
		await eventually(() => registry.get('agent-a').state === DynamicAgentState.COMPLETED);
		assert.equal((await taskView(bridge, 2)).waiting, undefined);
	} finally {
		await run.coordinator.stop();
	}
});

test('a reconnect starts without the old wait', async () => {
	const { bridge, registry, run } = await awaitingAgent([[FINISH]]);
	try {
		const before = waitingSends(bridge).length;
		bridge.emit('disconnected');
		await eventually(() => registry.get('agent-a').state === DynamicAgentState.DISCONNECTED);
		bridge.emit('ready', { serverInstanceId: 'test', registry: [{ ...record(), state: DynamicAgentState.STARTING, currentGoal: 'Equip netherite armor.', goalRevision: 1 }] });
		await eventually(() => bridge.sent.some((message) => message.type === 'agent_ready' && message.payload?.reconciled === true));
		await settle();
		assert.equal((await taskView(bridge, 1)).waiting, undefined);
		assert.ok(!waitingSends(bridge).slice(before).some(({ payload }) => payload.waiting !== ''), 'the new connection never says waiting');
	} finally {
		await run.coordinator.stop();
	}
});
