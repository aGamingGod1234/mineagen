import test from 'node:test';
import assert from 'node:assert/strict';
import { EventEmitter } from 'node:events';
import { MultiplexedServerBridge, createBridgeAuthenticationProof } from '../src/protocol-v2.mjs';
import { classifyObservationTrigger } from '../src/dynamic-main.mjs';
import { adaptObservation } from '../src/observation-adapter.mjs';
import { NativeToolRuntime } from '../src/native-tool-runtime.mjs';

const secret = 's'.repeat(32);
const record = { agentId: 'agent-a', provider: 'codex', model: 'gpt-5.6-sol', reasoningEffort: 'high', serviceTier: 'priority', goalRevision: 1, currentGoal: 'Collect stone', currentGoalSpec: null };
const registered = { ...record, schemaVersion: 1, skinVariant: 'teal', state: 'ACTING', queue: [], createdAtEpochMs: 1, updatedAtEpochMs: 1 };
delete registered.currentGoalSpec;
const envelope = (type, messageId, payload, agentId = 'agent-a') => ({ protocolVersion: 2, serverInstanceId: 'server-instance', agentId, type, messageId, payload });
class FakeSocket extends EventEmitter {
  writes = []; destroyed = false;
  write(data) { this.writes.push(JSON.parse(String(data))); return true; }
  pause() {} resume() {} setNoDelay() {}
  destroy() { if (!this.destroyed) { this.destroyed = true; this.emit('close'); } }
}
function fixture(options = {}, registry = [registered]) {
  const socket = new FakeSocket();
  const bridge = new MultiplexedServerBridge({ port: 25570, secret, ...options }, { socketFactory: () => socket, schedule: () => 1, cancelSchedule() {} });
  const errors = [];
  bridge.on('protocolError', error => errors.push(error.code));
  bridge.on('listenerError', error => errors.push(String(error.stack)));
  const emit = frames => socket.emit('data', Buffer.from(frames.map(JSON.stringify).join('\n') + '\n'));
  bridge.start(); socket.emit('connect');
  const challenge = socket.writes.at(-1);
  const clientNonce = challenge.payload.clientNonce;
  const serverNonce = Buffer.alloc(32, 7).toString('base64url');
  emit([envelope('auth_response', 'auth', { replyTo: challenge.messageId, clientNonce, serverNonce, proof: createBridgeAuthenticationProof(secret, 'server', { clientNonce, serverNonce, serverInstanceId: 'server-instance' }) }, 'server')]);
  emit([envelope('hello_ack', 'hello', { replyTo: socket.writes.at(-1).messageId, authenticated: true, registry }, 'server')]);
  assert.equal(bridge.ready, true);
  return { socket, bridge, emit, errors };
}
function observation(sequence, playerChanges = {}, changedFacts = []) {
  return {
    goalRevision: 1, observedAtEpochMs: sequence * 50, ready: true, status: 'ACTING', eventSequence: sequence,
    attention: changedFacts.length > 0, changedFacts,
    position: { x: 0, y: 64, z: 0 }, velocity: { x: 0, y: 0, z: 0 }, view: { yaw: 0, pitch: 0 },
    player: { health: 20, maxHealth: 20, armor: 0, foodLevel: 20, saturation: 5, gameMode: 'survival', onGround: true, inWater: false, onFire: false, air: 300, maxAir: 300, suffocating: false, fallDistance: 0, effects: [], ...playerChanges },
    inventory: { items: [], selectedItem: 'minecraft:air' }, entities: [], blocks: [], nearbyContainers: [],
    world: { dimension: 'minecraft:overworld', gameTime: sequence, dayTime: sequence, raining: false, thundering: false },
    currentAction: { active: false }, lastResult: { present: false },
  };
}
const occupancy = () => ({ ingest() {}, candidates() { return []; }, async load() {}, async flush() {}, clear() {} });

const nextTurn = () => new Promise(setImmediate);
async function runCase({ name, hazard = null, combined = true, repeatedDelta = false }) {
  const f = fixture();
  const received = [];
  let previousPlayer = adaptObservation(observation(1)).player;
  f.bridge.on('observation', event => {
    const payload = event.payload;
    const fresh = adaptObservation(payload);
    received.push({ sequence: payload.eventSequence, player: fresh.player, ...classifyObservationTrigger(payload, payload, { previousPlayer }) });
    previousPlayer = fresh.player;
  });
  try {
    const changes = hazard ? [hazard.path] : [];
    const first = observation(2, hazard?.player ?? {}, changes);
    const last = observation(3, hazard?.player ?? {}, repeatedDelta ? changes : []);
    if (!hazard) first.attention = true;
    const frames = [envelope('observation', 'first', first), envelope('observation', 'last', last)];
    if (combined) f.emit(frames); else for (const frame of frames) f.emit([frame]);
    await nextTurn();
    await nextTurn();
    assert.deepEqual(f.errors, []);
    assert.equal(received.at(-1).sequence, 3);
    for (const [field, value] of Object.entries(hazard?.player ?? {})) {
      // Adapter names onFire as fire, but keeps all the target hazard fields.
      assert.equal(received.at(-1).player[field === 'onFire' ? 'fire' : field], value);
    }
    const urgent = received.filter(row => row.priority === 'urgent');
    assert.equal(urgent.length > 0, hazard !== null, `${name}: urgent classification`);
    if (hazard) assert.equal(urgent[0].trigger, hazard.trigger);
  } finally {
    f.bridge.stop();
    assert.equal(f.socket.destroyed, true);
  }
}
const hazards = [
  { path: 'player.air', player: { inWater: true, air: 50 }, trigger: 'suffocation' },
  { path: 'player.suffocating', player: { suffocating: true }, trigger: 'suffocation' },
  { path: 'player.fallDistance', player: { onGround: false, fallDistance: 7 }, trigger: 'fall' },
];

for (const hazard of hazards) for (const combined of [false, true]) {
  const name = `${hazard.path}-${combined ? 'combined' : 'separate'}`;
  test(name, () => runCase({ name, hazard, combined }));
}
test('air-latest-delta-preserved-control', () => runCase({ name: 'repeated air', hazard: hazards[0], repeatedDelta: true }));
test('health-comparison-control', () => runCase({ name: 'health', hazard: { path: 'player.health', player: { health: 19 }, trigger: 'damage' } }));
test('current-fire-control', () => runCase({ name: 'fire', hazard: { path: 'player.onFire', player: { onFire: true }, trigger: 'fire' } }));
test('healthy-administrative-wake-control', () => runCase({ name: 'healthy' }));

function receiptObservation(sequence, attention = false) {
  return { ...observation(sequence), attention, position: { x: sequence >= 3 ? 2 : 0, y: 64, z: 0 } };
}
async function receiptCase(spec) {
  const f = fixture();
  const order = [], samples = [];
  const runtime = new NativeToolRuntime({ bridge: f.bridge, registry: { get: () => record }, occupancy: occupancy(), requestObservation: async (_record, { afterEventSequence }) => {
    samples.push(afterEventSequence);
    return { eventSequence: afterEventSequence + 1, observation: adaptObservation(receiptObservation(afterEventSequence + 1)) };
  } });
  try {
    runtime.updateObservation(record, adaptObservation(receiptObservation(1)), { eventSequence: 1 });
    f.bridge.on('observation', event => {
      order.push(`observation:${event.payload.eventSequence}`);
      runtime.updateObservation(record, adaptObservation(event.payload), { eventSequence: event.payload.eventSequence, attention: event.payload.attention, priority: 'ordinary', trigger: 'attention', changedFacts: [] });
    });
    f.bridge.on('action_result', event => { order.push('action_result'); assert.equal(runtime.onActionResult(record, event.payload), true); });
    const tool = { kind: 'action', actionType: 'navigate_to', arguments: { x: 2, y: 64, z: 1, tolerance: 1, sprint: true, timeoutMs: 30000 } };
    const running = runtime.execute({ agentId: record.agentId, goalRevision: 1, turnId: 'turn', callId: 'call', tool }, record);
    for (let i = 0; i < 20 && !f.socket.writes.some(message => message.type === 'action_command'); i++) await new Promise(setImmediate);
    const command = f.socket.writes.find(message => message.type === 'action_command');
    assert.ok(command, 'default native executor must dispatch the action');
    const terminal = { traceId: command.payload.traceId, goalRevision: 1, actionId: command.payload.actionId, commandId: command.payload.actionId, actionType: command.payload.actionType, state: 'SUCCEEDED', reasonCode: 'DONE', message: '', elapsedMs: 1, observedAtEpochMs: 125 };
    const frames = {
      before: envelope('observation', 'before', receiptObservation(2)),
      result: envelope('action_result', 'result', terminal),
      after: envelope('observation', 'after', receiptObservation(3, true)),
      later: envelope('observation', 'later', receiptObservation(4, true)),
    };
    for (const chunk of spec.chunks) f.emit(chunk.map(key => frames[key]));
    const outcome = await running;
    assert.deepEqual(f.errors, []);
    assert.equal(outcome.state, 'SUCCEEDED');
    assert.equal(outcome.postAction.freshness.fresh, true);
    assert.equal(outcome.postAction.eventSequence, spec.expectedSamples.length ? spec.expectedSamples[0] + 1 : Number(spec.expectedOrder.at(-1).split(':')[1]));
    assert.equal(outcome.postAction.observation.player.x, 2);
    assert.deepEqual(order, spec.expectedOrder);
    assert.deepEqual(samples, spec.expectedSamples);
    return { name: spec.name, chunks: spec.chunks, order, explicitSampleRequests: samples, outcome: outcome.reasonCode, protocolErrors: f.errors };
  } finally {
    await runtime.disposeAll();
    f.bridge.stop();
    assert.equal(f.socket.destroyed, true);
  }
}
const specs = [
  { name: 'all separate', chunks: [['before'], ['result'], ['after']], expectedOrder: ['observation:2', 'action_result', 'observation:3'], expectedSamples: [] },
  { name: 'all combined reproducer', chunks: [['before', 'result', 'after']], expectedOrder: ['observation:2', 'action_result', 'observation:3'], expectedSamples: [] },
  { name: 'boundary before result', chunks: [['before'], ['result', 'after']], expectedOrder: ['observation:2', 'action_result', 'observation:3'], expectedSamples: [] },
  { name: 'boundary after result', chunks: [['before', 'result'], ['after']], expectedOrder: ['observation:2', 'action_result', 'observation:3'], expectedSamples: [] },
  { name: 'no pre-result sample to replace', chunks: [['result', 'after']], expectedOrder: ['action_result', 'observation:3'], expectedSamples: [] },
  { name: 'genuinely missing post-result publication', chunks: [['before', 'result']], expectedOrder: ['observation:2', 'action_result'], expectedSamples: [2] },
  { name: 'later post-result publication rescues combined chunk', chunks: [['before', 'result', 'after'], ['later']], expectedOrder: ['observation:2', 'action_result', 'observation:3', 'observation:4'], expectedSamples: [] },
  { name: 'both observations actually precede result', chunks: [['before', 'after', 'result']], expectedOrder: ['observation:3', 'action_result'], expectedSamples: [3] },
];

for (const spec of specs) test(`receipt: ${spec.name}`, () => receiptCase(spec));

function deliveredFrames(frames) {
  const f = fixture();
  const received = [];
  f.bridge.on('message', event => received.push(event));
  try {
    f.emit(frames);
    assert.deepEqual(f.errors, []);
    return received;
  } finally { f.bridge.stop(); assert.equal(f.socket.destroyed, true); }
}
const obsFrame = (sequence, payload = observation(sequence)) => envelope('observation', `obs-${sequence}`, payload);
test('adjacent quiet snapshots still coalesce to the latest facts', () => {
  const received = deliveredFrames([obsFrame(2), obsFrame(3), obsFrame(4)]);
  assert.deepEqual(received.map(event => event.payload.eventSequence), [4]);
  assert.equal(received[0].payload.attention, false);
});
test('attention evidence is retained even when the next snapshot is healthy', () => {
  const received = deliveredFrames([obsFrame(2, observation(2, { air: 50, inWater: true }, ['player.air'])), obsFrame(3)]);
  assert.deepEqual(received.map(event => event.payload.eventSequence), [2, 3]);
  assert.deepEqual(received[0].payload.changedFacts, ['player.air']);
  assert.equal(received[0].payload.player.air, 50);
  assert.equal(received[1].payload.player.air, 300);
});
test('unavailable observations remain ordered between live snapshots', () => {
  const unavailable = { goalRevision: 1, observedAtEpochMs: 125, ready: false, status: 'PLAYER_UNAVAILABLE', eventSequence: 3 };
  const received = deliveredFrames([obsFrame(2), obsFrame(3, unavailable), obsFrame(4)]);
  assert.deepEqual(received.map(event => event.payload.eventSequence), [2, 3, 4]);
  assert.equal(received[1].payload.ready, false);
});
test('same-revision lifecycle control is an observation ordering barrier', () => {
  const control = envelope('goal_control', 'resume', { operation: 'resume', goalRevision: 1, updatedAtEpochMs: 125 });
  const received = deliveredFrames([obsFrame(2), control, obsFrame(3)]);
  assert.deepEqual(received.map(event => event.type), ['observation', 'goal_control', 'observation']);
  assert.deepEqual(received.filter(event => event.type === 'observation').map(event => event.payload.eventSequence), [2, 3]);
});

test('interleaved agents retain their relative observation order', () => {
  const f = fixture({}, [registered, { ...registered, agentId: 'agent-b' }]);
  const received = [];
  f.bridge.on('observation', event => received.push(`${event.agentId}:${event.payload.eventSequence}`));
  try {
    f.emit([obsFrame(2), envelope('observation', 'agent-b-2', observation(2), 'agent-b'), obsFrame(3)]);
    assert.deepEqual(f.errors, []);
    assert.deepEqual(received, ['agent-a:2', 'agent-b:2', 'agent-a:3']);
  } finally { f.bridge.stop(); assert.equal(f.socket.destroyed, true); }
});

test('attention bursts drain through existing queue limits without losing evidence', async () => {
  const f = fixture({ inboundConnectionQueueCap: 4, inboundAgentQueueCap: 4 });
  const received = [];
  f.bridge.on('observation', event => {
    received.push(event.payload.eventSequence);
    event.waitUntil(Promise.resolve());
  });
  const sequences = Array.from({ length: 12 }, (_, index) => index + 2);
  try {
    f.emit(sequences.map(sequence => obsFrame(sequence, observation(sequence, { inWater: true, air: 50 }, ['player.air']))));
    for (let turn = 0; turn < 20 && received.length < sequences.length && f.errors.length === 0; turn++) await nextTurn();
    assert.deepEqual(f.errors, []);
    assert.deepEqual(received, sequences);
  } finally { f.bridge.stop(); assert.equal(f.socket.destroyed, true); }
});
