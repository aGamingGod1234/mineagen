import assert from 'node:assert/strict';
import { EventEmitter } from 'node:events';
import { resolve } from 'node:path';
import test from 'node:test';
import { DynamicCoordinator } from '../../coordinator/src/dynamic-main.mjs';
import { LiveTaskViews } from '../../coordinator/src/live-task-view.mjs';
import systems from '../../docs/architecture/systems.json' with { type: 'json' };
import routes from '../architecture/messages.json' with { type: 'json' };
import { owners, messages, connected, handoffs, suites } from '../architecture/checks.mjs';
import { coverage, javaSuites, systemSuites } from '../architecture/coverage.mjs';
import { javascript, reachable, root, sources } from '../architecture/source.mjs';
import { behavior, checkBodies } from '../architecture/behavior.mjs';
import { COORDINATOR_TO_SERVER_TYPES } from '../../coordinator/src/protocol-v2.mjs';

test('the map partitions all source and configuration files, including new ones', () => {
	const files = sources();
	const graph = owners(systems, files);
	assert.equal(graph.owner.size, files.size);
	assert.deepEqual(new Set(systems.map(row => row.id.split('.')[0])), new Set(['goals', 'eyes', 'ears', 'attention',
		'planning', 'focus', 'memory', 'habits', 'checking', 'hands', 'alarm', 'world', 'plumbing']));
	assert.throws(() => owners(systems, new Set([...files, 'coordinator/src/new-move.mjs'])), /Assign new files/);
	const duplicate = structuredClone(systems);
	duplicate[1].files.push(duplicate[0].files[0]);
	assert.throws(() => owners(duplicate, files), /two owners/);
	const badSplit = structuredClone(systems);
	const row = badSplit.find(box => box.functions);
	const list = Object.values(row.functions)[0];
	list.push(list[0]);
	assert.throws(() => owners(badSplit, files), /Repeated ownership/);
	files.delete('coordinator/src/native-tool-runtime.mjs');
	assert.throws(() => owners(systems, files), /missing file|Invalid split/);
});

test('static ownership requires a declaration in the named source and a runtime import path', () => {
	const main = 'coordinator/src/dynamic-main.mjs', move = 'coordinator/src/move.mjs';
	const index = new Map([[main, javascript("import { move } from './move.mjs'")], [move, javascript("export function move() {}")]]);
	const owner = new Map([[move, 'hands.walk']]), split = new Map([[move, new Map([['move', 'hands.walk']])]]);
	assert.equal(connected({ owner, split }, index), 2);
	assert.throws(() => connected({ owner: new Map([[move, 'plumbing.lab']]), split }, index), /lab-only module/);
	index.set(move, javascript("// function move() {}\nexport function other() { function move() {} }"));
	assert.throws(() => connected({ owner, split }, index), /missing declaration/);
	index.set(main, javascript("const message = \"import { move } from './move.mjs'\";"));
	assert.throws(() => connected({ owner, split }, index), /disconnected/);
	index.delete(main);
	assert.throws(() => reachable(index), /Missing runtime module/);
});

test('traces and documentation cannot replace an actual send, listener or safety call', () => {
	const live = javascript(`class A {
		#listen() {}
		#bind() { this.#listen('action_result', e => this.settle(e)); }
		act() { this.protectRetreat(); return this.bridge.send('action_command', {}); }
	}`);
	assert.ok(live.calls.has('act:protectRetreat'));
	assert.ok(live.receive.has('#bind:action_result'));
	assert.ok(live.send.has('act:action_command'));
	const dead = javascript(`class A {
		#bind() { this.trace('action_result'); }
		act() {
			/* this.protectRetreat(); */
			log('action_command');
			this.trace({ type: 'action_command' });
			this.metrics.send('action_command');
			if (trace.type === 'action_result') this.trace(trace);
		}
	}`);
	assert.equal(dead.calls.has('act:protectRetreat'), false);
	assert.equal(dead.send.size + dead.receive.size, 0);
	const hello = javascript("function greet() { return createProtocolV2Envelope({ type: 'hello' }); }");
	assert.ok(hello.send.has('greet:hello'));
	assert.throws(() => handoffs(new Map()), /must call/);
});

test('plan facts, advancements and kills reach the active task view through the bridge', async t => {
	const bridge = Object.assign(new EventEmitter(), {
		connectionEpoch: 1, ready: true, start() {}, stop() {}, connect() {}, send() { return true; },
	});
	const record = { agentId: 'bot', goalRevision: 1 };
	const verified = [];
	const registry = {
		get: () => record,
		assertCurrentRevision(agent, revision) { verified.push([agent, revision]); return record; },
	};
	const coordinator = new DynamicCoordinator({
		bridge, registry, scheduler: { close() {}, drain() {} }, goalSupervisor: { close() {} },
		planner: { beginReconcile: () => [], bootstrapCatalog: () => [] },
		codexService: { stop() {} }, healthRegistry: {}, latencyRegistry: {}, setStatusInterval: () => 0,
	});
	const received = t.mock.method(LiveTaskViews.prototype, 'receipt');
	await coordinator.start();
	t.after(() => coordinator.stop());
	bridge.emit('ready', { connectionEpoch: 1, registry: [] });
	const expected = [];
	for (const [type, facts] of [
		['plan_facts', { advancements: ['minecraft:story/mine_stone'], verifiedKills: ['minecraft:zombie'] }],
		['advancement_granted', { advancementId: 'minecraft:story/iron_tools' }],
		['entity_killed', { entityType: 'minecraft:blaze' }],
	]) {
		const payload = { goalRevision: 1, ...facts };
		const pending = [];
		bridge.emit(type, { type, agentId: record.agentId, connectionEpoch: 1, payload, waitUntil: p => pending.push(p) });
		await Promise.all(pending);
		expected.push([record, payload]);
	}
	assert.deepEqual(verified, expected.map(() => [record.agentId, record.goalRevision]));
	assert.deepEqual(received.mock.calls.map(call => call.arguments), expected);
});

function routesFixture() {
	const index = new Map();
	for (const [type, sending, receiving] of routes) {
		for (const [site, kind] of [[sending, 'send'], [receiving, 'receive']]) {
			const [file, method] = site.split('/');
			const path = file + (/^[A-Z]/.test(file) ? '.java' : '.mjs');
			if (!index.has(path)) index.set(path, { send: new Set(), receive: new Set() });
			index.get(path)[kind].add(method + ':' + type);
		}
	}
	index.get('MultiplexedServerBridge.java').allowed = new Set(COORDINATOR_TO_SERVER_TYPES);
	return index;
}

test('all declared message directions require a producer, a consumer and Java admission', () => {
	const index = routesFixture();
	assert.ok(messages(index, routes) > 0);
	for (const [type, sending, receiving] of routes) {
		const without = routes.filter(([key]) => key !== type);
		assert.throws(() => messages(index, without), /Bridge routes/);
		for (const [site, kind] of [[sending, 'send'], [receiving, 'receive']]) {
			const [file, method] = site.split('/');
			const path = file + (/^[A-Z]/.test(file) ? '.java' : '.mjs');
			const broken = structuredClone(index);
			broken.get(path)[kind].delete(method + ':' + type);
			assert.throws(() => messages(broken, routes), /No unique/, site);
		}
	}
	const rerouted = structuredClone(index);
	const receiver = rerouted.get('MultiplexedServerBridge.java').receive;
	assert.ok(receiver.delete('routeAuthenticated:acceptAction:action_command'));
	receiver.add('routeAuthenticated:acceptActionCancel:action_command');
	assert.throws(() => messages(rerouted, routes), /No unique receive/);
	index.get('MultiplexedServerBridge.java').allowed.delete('action_command');
	assert.throws(() => messages(index, routes), /Java inbound types/);
});

test('each mapped system has its own evidence and each area checks both sides', () => {
	const files = sources();
	assert.deepEqual(new Set(systemSuites().keys()), new Set(systems.map(box => box.id)));
	const partial = structuredClone(coverage);
	delete partial.hands.systems.pickup;
	assert.throws(() => owners(systems, files, partial), /missing \[hands.pickup\]/);
	partial.hands.systems.pickup = {};
	assert.throws(() => owners(systems, files, partial), /Missing test coverage for hands.pickup/);
	const moved = structuredClone(coverage);
	moved.habits.systems.pickup = moved.hands.systems.pickup;
	delete moved.hands.systems.pickup;
	assert.throws(() => owners(systems, files, moved), /hands.pickup.*habits.pickup/);
	const unilateral = structuredClone(coverage);
	delete unilateral.world.systems.game.java;
	assert.throws(() => owners(systems, files, unilateral), /Node or Java coverage for world/);
});

test('removing the Java entry point or a registered suite fails the architecture check', () => {
	const verification = new Set(javaSuites);
	const entry = new Set(['verifyAll']);
	const index = new Map([['src/test/java/dev/agaminggod/mineagen/verification/VerificationMain.java', { entry, verification }]]);
	const selected = suites(index);
	assert.equal(selected.java.size, verification.size);
	const evidence = [...systemSuites()];
	assert.deepEqual(new Set(selected.files.values()), new Set(evidence.filter(([, box]) => box.node.length).map(([id]) => id)));
	const repeated = structuredClone(coverage);
	repeated.eyes.systems.view.node.push('mine-after-danger');
	assert.throws(() => suites(index, repeated), /Duplicate architecture suite mine-after-danger/);
	repeated.eyes.systems.view.node.pop();
	repeated.hands.systems.fight.java.push('ReflexShield');
	assert.throws(() => suites(index, repeated), /Duplicate Java suite ReflexShield/);
	verification.add('SpareVerification');
	assert.throws(() => suites(index), /extra \[SpareVerification\]/);
	verification.delete('SpareVerification');
	verification.delete('CoverFootingVerification');
	assert.throws(() => suites(index), /CoverFootingVerification/);
	entry.clear();
	assert.throws(() => suites(index), /verifyAll/);
});

test('a failed, skipped, empty, TODO or missing file cannot be counted as a passing behavior suite', async () => {
	const file = resolve(root, 'coordinator/test/example.test.mjs');
	const files = new Map([[file, 'attention']]);
	const pass = { type: 'test:pass', data: { name: 'passes on the danger', file, details: { type: 'test' } } };
	const counts = { tests: 1, passed: 1, failed: 0, cancelled: 0, skipped: 0, todo: 0 };
	const summary = { type: 'test:summary', data: { success: true, counts } };
	assert.equal((await behavior(files, [pass, summary])).counts.get('attention'), 1);
	await assert.rejects(behavior(files, [pass]), /test summary/);
	await assert.rejects(behavior(files, [pass, summary, summary]), /Repeated final/);
	await assert.rejects(behavior(files, [pass, { ...summary, data: { ...summary.data, file } }]), /test summary/);
	await assert.rejects(behavior(files, [pass, { ...summary, data: { ...summary.data, success: false } }]), /test summary/);
	for (const key of Object.keys(counts)) {
		const bad = { ...summary, data: { success: true, counts: { ...counts, [key]: counts[key] + 1 } } };
		await assert.rejects(behavior(files, [pass, bad]), /test summary/);
	}
	for (const data of [{ skip: true }, { todo: 'later' }, { skip: '' }, { todo: '' }]) {
		await assert.rejects(behavior(files, [pass, { ...pass, data: { ...pass.data, ...data } }]), /skipped/);
	}
	await assert.rejects(behavior(files, [pass, { ...pass, type: 'test:fail' }]), /passes on the danger/);
	for (const empty of [[], [{ ...pass, data: { ...pass.data, name: file } }], [{ ...pass, data: { ...pass.data, details: { type: 'suite' } } }]])
		await assert.rejects(behavior(files, empty), /No passing tests/);
});

test('a named but empty test declaration is a placeholder', () => {
	const check = code => checkBodies("import test, { it as example } from 'node:test';\n" + code, 'empty.test.mjs');
	for (const code of ["test('empty')", "example('name', {})", "test('empty', () => {})",
		"test('misleading', () => false)", "test('constant', async () => 1)",
		"example('ignored', () => { 'placeholder'; return; assert.fail(); })",
		"test('no result', async () => { return undefined; })",
		"example('test', { concurrency: 2 }, async () => { /* future */ })", "test('empty', function () { ; })"])
		assert.throws(() => check(code), /Empty test/);
	check("test('calls an assertion', () => verify()); example('body', helper); /abc/.test('abc');");
	check("test('helper', async () => { return await verify(); }); test('inline', () => { assert.ok(ok); return; });");
});
