import assert from 'node:assert/strict';
import test from 'node:test';
import { AgentRegistry, DynamicAgentState } from '../src/agent-registry.mjs';
import { validateProtocolV2Payload } from '../src/protocol-v2.mjs';
import { FakePlanner, RecordingGoalSupervisor, record, factToWireObservation, DEATH, eventually, start, NativeLifecycleClock, resolveNativeSteerInput } from './fixtures/dynamic-main-fixture.mjs';

test('native coordinator ingress preserves infinite effects through planning and fresh observe', async () => {
	const registry = new AgentRegistry();
	const planner = new FakePlanner(registry);
	let observed, releaseTurn;
	const turnGate = new Promise((resolve) => { releaseTurn = resolve; });
	planner.requestNativeTurn = async (request) => {
		planner.requests.push(request);
		observed = await request.executeTool({ agentId: request.agentId, goalRevision: request.goalRevision,
			turnId: 'infinite-effect-turn', callId: 'observe-effects', tool: { kind: 'observe' } });
		await turnGate;
		return { status: 'completed', toolCalls: 1 };
	};
	const run = await start({ registry, planner,
		config: { bridge: { port: 25570, secret: 's'.repeat(32) }, codex: { controlProtocol: 'native_tools' } } });
	const runtimeErrors = [];
	run.coordinator.on('runtimeError', (error) => runtimeErrors.push(error));
	try {
		run.bridge.emit('goal_control', { agentId: 'agent-a', payload: { operation: 'start', goalRevision: 1, goal: 'Observe my active effects.' } });
		const payload = factToWireObservation({ player: { x: 0, y: 64, z: 0, health: 20 } }, 1, 1, false, 1);
		payload.player.effects = [
			{ effectId: 'minecraft:speed', amplifier: 0, duration: 120 },
			{ effectId: 'minecraft:haste', amplifier: 1, duration: -1 },
		];
		run.bridge.emit('observation', { agentId: 'agent-a', payload: validateProtocolV2Payload('observation', payload) });
		await eventually(() => observed !== undefined);
		assert.equal(planner.requests.length, 1);
		assert.equal(observed.freshness.fresh, true);
		assert.ok(observed.eventSequence > payload.eventSequence, 'native observe completes with a newer server sample');
		assert.deepEqual(observed.observation.player.effects, payload.player.effects);
		assert.deepEqual(runtimeErrors, []);
		assert.equal(run.bridge.sent.some((message) => message.type === 'agent_error'), false);
		assert.equal(run.bridge.connected, true);
	} finally {
		releaseTurn();
		await run.coordinator.stop();
	}
});

for (const ending of ['stuck', 'stopped']) {
	test(`native background lifetime ${ending} retains bounded ownership through timestamp-only heartbeats`, async () => {
		const clock = new NativeLifecycleClock(), registry = new AgentRegistry(), planner = new FakePlanner(registry);
		let completed = false;
		planner.requestNativeTurn = async request => {
			planner.requests.push(request);
			if (planner.requests.length > 1) return new Promise(() => {});
			await request.executeTool({ agentId: request.agentId, goalRevision: request.goalRevision, turnId: 'background', callId: 'run',
				tool: { kind: 'start_action', actionType: 'wait', arguments: { durationMs: 60000 } } });
			completed = true;
			return { toolCalls: 1 };
		};
		const run = await start({ registry, planner, ...clock.dependencies(), config: { bridge: { port: 25570, secret: 's'.repeat(32) }, codex: { controlProtocol: 'native_tools' } } });
		const observations = () => run.bridge.sent.filter(message => message.type === 'request_observation');
		try {
			run.bridge.emit('goal_control', { agentId: 'agent-a', payload: { operation: 'start', goalRevision: 1, goal: 'Wait.' } });
			const wire = factToWireObservation({ player: { x: 0, y: 64, z: 0, health: 20 }, inventory: { items: [] } }, 1, 1, false, 1);
			wire.world.worldId = 'lifetime-test-world';
			run.bridge.emit('observation', { agentId: 'agent-a', payload: wire });
			await eventually(() => completed && run.bridge.sent.some(message => message.type === 'action_command'));
			await clock.advance(0);
			const before = observations().length;
			for (let i = 1; i <= 3; i++) {
				await clock.advance(1000);
				run.bridge.emit('observation', { agentId: 'agent-a', payload: { ...run.bridge.latestObservations.get('agent-a'), eventSequence: run.bridge.latestSequences.get('agent-a') + 1, observedAtEpochMs: i * 1000, attention: false, changedFacts: [] } });
				await clock.advance(0);
			}
			assert.equal(planner.requests.length, 1);
			assert.equal(observations().length, before, 'no idle recovery while the body owns its deadline');
			const command = run.bridge.sent.find(message => message.type === 'action_command');
			if (ending === 'stopped') {
				run.bridge.emit('goal_control', { agentId: 'agent-a', payload: { operation: 'stop', goalRevision: 2 } });
				await eventually(() => registry.get('agent-a').goalRevision === 2);
				await clock.advance(61000);
				assert.equal(planner.requests.length, 1);
				assert.equal(observations().length, before);
			} else {
				await clock.advance(27000);
				assert.equal(observations().length, before + 1, 'a real stall still requests recovery');
				run.bridge.emit('observation', { agentId: 'agent-a', payload: { ...run.bridge.latestObservations.get('agent-a'), eventSequence: 20, observedAtEpochMs: clock.now, attention: false } });
				await eventually(() => planner.requests.length === 2);
				assert.match(planner.requests[1].input, /continuation/);
			}
		} finally { await run.coordinator.stop(); }
	});
}

for (const outcome of ['empty', 'transient', 'circuit']) {
	test(`native DEAD ${outcome} turn retries death facts through real supervision`, async () => {
		const clock = new NativeLifecycleClock(), registry = new AgentRegistry(), planner = new FakePlanner(registry);
		planner.requestNativeTurn = async request => {
			planner.requests.push(request);
			if (planner.requests.length > 1) return new Promise(() => {});
			if (outcome === 'circuit') throw Object.assign(new Error('cooldown'), { code: 'PROVIDER_CIRCUIT_OPEN', nextProbeAtEpochMs: 5000 });
			if (outcome === 'transient') throw Object.assign(new Error('transport unavailable'), { code: 'ECONNRESET' });
			return { toolCalls: 0 };
		};
		const run = await start({ registry, planner, ...clock.dependencies(), epochNow: () => clock.now, initialRegistry: [{ ...record(), state: DynamicAgentState.DEAD, currentGoal: 'Survive.', goalRevision: 4, death: { ...DEATH, score: 42 } }], config: { bridge: { port: 25570, secret: 's'.repeat(32) }, codex: { controlProtocol: 'native_tools' } } });
		try {
			await eventually(() => planner.requests.length === 1);
			await clock.advance(0);
			await clock.advance(2000);
			if (outcome === 'circuit') {
				assert.equal(planner.requests.length, 1, 'death recovery honors the provider probe deadline');
				await clock.advance(3000);
			}
			await eventually(() => planner.requests.length === 2);
			assert.equal(registry.get('agent-a').state, DynamicAgentState.DEAD);
			assert.equal(planner.requests[1].goalRevision, 4);
			assert.equal(planner.requests[1].preserveState, true);
			assert.match(planner.requests[1].input, /player_death/);
			assert.match(planner.requests[1].input, /"score":42/, 'death score survives reconnect and recovery retries');
			assert.equal(run.bridge.sent.some(message => message.type === 'request_observation'), false);
			run.bridge.emit('goal_control', { agentId: 'agent-a', payload: { operation: 'stop', goalRevision: 5 } });
			await eventually(() => registry.get('agent-a').goalRevision === 5);
			await clock.advance(900001);
			assert.equal(planner.requests.length, 2, 'old recovery cannot cross goal revision');
		} finally { await run.coordinator.stop(); }
	});
}

for (const toolCalls of [0, 1]) {
	test(`idle failed steering replays pending conversation after ${toolCalls}-tool completion`, async () => {
		const registry = new AgentRegistry(), planner = new FakePlanner(registry);
		let finish, steerAttempts = 0;
		const gate = new Promise(resolve => { finish = resolve; });
		planner.requestNativeTurn = async request => { planner.requests.push(request); if (planner.requests.length === 1) await gate; else return new Promise(() => {}); return { toolCalls }; };
		planner.steerNativeTurn = async () => { steerAttempts++; throw Object.assign(new Error('ended'), { code: 'TURN_NOT_ACTIVE' }); };
		const run = await start({ registry, planner, config: { bridge: { port: 25570, secret: 's'.repeat(32) }, codex: { controlProtocol: 'native_tools' } } });
		const message = sequence => run.bridge.emit('conversation_event', { agentId: 'agent-a', payload: { sequence, kind: 'player_message', sourceId: 'player-a', recipientId: 'agent-a', scope: 'direct', text: `Question ${sequence}`, goalRevision: 0, observedAtEpochMs: sequence } });
		try {
			message(1); await eventually(() => planner.requests.length === 1);
			message(2); await eventually(() => steerAttempts === 1);
			finish(); await eventually(() => planner.requests.length === 2);
			assert.match(planner.requests[1].input, /Question 2/);
			assert.equal(planner.requests[1].preserveState, true);
			assert.equal(registry.get('agent-a').state, DynamicAgentState.IDLE);
		} finally { finish(); await run.coordinator.stop(); }
	});
}

test('detached native action retains supervision until its actual receipt settles', async () => {
	const clock = new NativeLifecycleClock(), registry = new AgentRegistry(), planner = new FakePlanner(registry);
	let handle;
	planner.requestNativeTurn = async request => {
		planner.requests.push(request);
		if (planner.requests.length > 1) return new Promise(() => {});
		handle = await request.executeTool({ agentId: request.agentId, goalRevision: request.goalRevision, turnId: 'async-action', callId: 'start', tool: { kind: 'start_action', actionType: 'wait', arguments: { durationMs: 10000 } } });
		return { toolCalls: 1 };
	};
	const run = await start({ registry, planner, ...clock.dependencies(), config: { bridge: { port: 25570, secret: 's'.repeat(32) }, codex: { controlProtocol: 'native_tools' } } });
	try {
		run.bridge.emit('goal_control', { agentId: 'agent-a', payload: { operation: 'start', goalRevision: 1, goal: 'Wait.' } });
		run.bridge.emit('observation', { agentId: 'agent-a', payload: { goalRevision: 1, eventSequence: 1, observation: { player: { x: 0, y: 64, z: 0, health: 20 }, inventory: { items: [] } } } });
		await eventually(() => handle);
		await clock.advance(0);
		const before = run.bridge.sent.filter(message => message.type === 'request_observation').length;
		await clock.advance(3000);
		assert.equal(run.bridge.sent.filter(message => message.type === 'request_observation').length, before);
		run.bridge.emit('action_result', { agentId: 'agent-a', payload: { goalRevision: 1, actionId: handle.actionId, state: 'SUCCEEDED', reasonCode: 'DONE', eventSequence: 2 } });
		await clock.advance(0);
		await clock.advance(2000);
		assert.equal(run.bridge.sent.filter(message => message.type === 'request_observation').length, before + 1, 'settled action releases ownership to continuation recovery');
	} finally { await run.coordinator.stop(); }
});

test('actual wire position progress prevents false factual stall', async () => {
 const clock = new NativeLifecycleClock(), registry = new AgentRegistry(), planner = new FakePlanner(registry);
 let started = false;
 planner.requestNativeTurn = async request => {
  planner.requests.push(request);
  if (planner.requests.length > 1) return new Promise(() => {});
  await request.executeTool({agentId: request.agentId, goalRevision: request.goalRevision, turnId: 'review', callId: 'run', tool: {kind:'start_action',actionType:'wait',arguments:{durationMs:60000}}});
  started = true; return {toolCalls:1};
 };
 const run = await start({registry,planner,...clock.dependencies(),config:{bridge:{port:25570,secret:'s'.repeat(32)},codex:{controlProtocol:'native_tools'}}});
 try {
  run.bridge.emit('goal_control',{agentId:'agent-a',payload:{operation:'start',goalRevision:1,goal:'Continue moving.'}});
  const wire = factToWireObservation({player:{x:0,y:64,z:0,health:20},inventory:{items:[]}},1,1,false,1);
  wire.world.worldId = 'review-world';
  run.bridge.emit('observation',{agentId:'agent-a',payload:validateProtocolV2Payload('observation',wire)});
  await eventually(()=>started && run.bridge.sent.some(m=>m.type==='action_command'));
  await clock.advance(0);
  const before = run.bridge.sent.filter(m=>m.type==='request_observation').length;
  for(let index=1;index<=6;index++) {
   await clock.advance(4999);
   const latest = run.bridge.latestObservations.get('agent-a');
   const next = {...latest,eventSequence:run.bridge.latestSequences.get('agent-a')+1,observedAtEpochMs:clock.now,position:{x:index,y:64,z:0},attention:false,changedFacts:[]};
   run.bridge.emit('observation',{agentId:'agent-a',payload:validateProtocolV2Payload('observation',next)});
   await clock.advance(0);
  }
  await clock.advance(6);
  assert.equal(run.bridge.sent.filter(m=>m.type==='request_observation').length,before,'six authoritative forward position changes must reset factual stall timer');
 } finally {await run.coordinator.stop();}
});

test('expired conversation late success preserves successor provider lease', async () => {
 const clock = new NativeLifecycleClock(), registry = new AgentRegistry(), planner = new FakePlanner(registry);
 let finishFirst;
 const gate = new Promise(resolve => { finishFirst = resolve; });
 planner.getExecutionSettings = () => ({limits:{nativeTurnBudgetMs:100}});
 planner.requestNativeTurn = async request => { planner.requests.push(request); if(planner.requests.length===1) return gate; return new Promise(()=>{}); };
 const run = await start({registry,planner,...clock.dependencies(),config:{bridge:{port:25570,secret:'s'.repeat(32)},codex:{controlProtocol:'native_tools'}}});
 try {
  run.bridge.emit('conversation_event',{agentId:'agent-a',payload:{sequence:1,kind:'player_message',sourceId:'player-a',recipientId:'agent-a',scope:'direct',text:'Question one',goalRevision:0,observedAtEpochMs:1}});
  await eventually(()=>planner.requests.length===1);
  await clock.advance(100);
  await eventually(()=>planner.requests.length===2);
  assert.equal(planner.requests.length,2,'expiry creates replacement conversation turn');
  finishFirst({toolCalls:1});
  await clock.advance(0);
  await clock.advance(100);
  await eventually(()=>planner.requests.length===3);
  assert.equal(planner.requests.length,3,'replacement must retain its deadline after obsolete completion');
 } finally { finishFirst({toolCalls:1}); await run.coordinator.stop(); }
});
