import { basename, resolve } from 'node:path';
import { SERVER_TO_COORDINATOR_TYPES, COORDINATOR_TO_SERVER_TYPES } from '../../coordinator/src/protocol-v2.mjs';
import { reachable, root, verification } from './source.mjs';
import { coverage, systemSuites } from './coverage.mjs';

export function owners(systems, files, areas = coverage) {
	const ids = new Set(), owner = new Map(), split = new Map();
	for (const { id, label, purpose, files: paths, functions } of systems) {
		if (!/^[a-z]+\.[a-z]+$/.test(id) || ids.has(id) ||
			!label?.trim() || !purpose?.trim() || !Array.isArray(paths) || !paths.length) throw new Error('Invalid or repeated system ' + id);
		ids.add(id);
		for (const path of paths) {
			if (!files.has(path)) throw new Error(id + ' lists a missing file ' + path);
			if (owner.has(path)) throw new Error(path + ' has two owners, ' + owner.get(path) + ' and ' + id);
			owner.set(path, id);
		}
		for (const [file, names] of Object.entries(functions ?? {})) {
			if (!files.has(file) || !Array.isArray(names) || !names.length) throw new Error('Invalid split for ' + file);
			if (!split.has(file)) split.set(file, new Map());
			const overrides = split.get(file);
			for (const name of names) {
				if (overrides.has(name)) throw new Error('Repeated ownership of ' + file + ' ' + name);
				overrides.set(name, id);
			}
		}
	}
	equalSets('Systems with required tests', ids, new Set(systemSuites(areas).keys()));
	const unassigned = [...files].filter(f => !owner.has(f));
	if (unassigned.length) throw new Error('Assign new files in docs/architecture/systems.json\n' + unassigned.join('\n'));
	return { owner, split };
}

export function connected({ owner, split }, index) {
	const active = reachable(index);
	for (const [file, id] of owner) {
		if (id === 'plumbing.lab' && active.has(file))
			throw new Error('The coordinator imports a lab-only module ' + file);
		if (!id.startsWith('plumbing.') && file.endsWith('.mjs') && !active.has(file))
			throw new Error(id + ' is disconnected from dynamic-main.mjs in ' + file);
	}
	for (const [file, overrides] of split) for (const [name, id] of overrides) {
		if (!index.get(file)?.declared.has(name)) throw new Error(id + ' lists a missing declaration ' + file + ' ' + name);
	}
	return active.size;
}

function equalSets(label, expected, actual) {
	const missing = [...expected].filter(x => !actual.has(x));
	const extra = [...actual].filter(x => !expected.has(x));
	if (missing.length || extra.length) throw new Error(label + ' missing [' + missing + '] extra [' + extra + ']');
}

export function messages(index, rows) {
	const types = new Set(), found = new Set(), unique = new Set();
	const endpoints = new Map();
	for (const [file, unit] of index) {
		const key = basename(file).replace(/\.(mjs|java)$/, '');
		endpoints.set(key, endpoints.has(key) ? null : { unit, java: file.endsWith('.java') });
	}
	for (const key of COORDINATOR_TO_SERVER_TYPES) types.add('out:' + key);
	for (const key of SERVER_TO_COORDINATOR_TYPES) types.add('in:' + key);
	if (types.size !== COORDINATOR_TO_SERVER_TYPES.length + SERVER_TO_COORDINATOR_TYPES.length) throw new Error('Duplicate bridge type');
	equalSets('Java inbound types', new Set(COORDINATOR_TO_SERVER_TYPES), endpoints.get('MultiplexedServerBridge').unit.allowed);
	function endpoint(site, kind, type) {
		const [file, method] = site.split('/');
		const end = endpoints.get(file);
		if (!end || !end.unit[kind].has(method + ':' + type)) throw new Error('No unique ' + kind + ' of ' + type + ' in ' + site);
		return end.java;
	}
	for (const row of rows) {
		const [type, send, receive] = row;
		if (row.length !== 3 || unique.has(row.join())) throw new Error('Invalid or repeated message route ' + row);
		unique.add(row.join());
		const fromJava = endpoint(send, 'send', type);
		if (fromJava === endpoint(receive, 'receive', type)) throw new Error('Both ends are on the same side for ' + type);
		found.add((fromJava ? 'in:' : 'out:') + type);
	}
	equalSets('Bridge routes', types, found);
	return types.size;
}

// A declared helper alone says nothing about whether the gameplay path still uses it.
// These calls identify the handoffs exercised by the behavior tests.
const calls = {
	'dynamic-main': {
		'#bindBridge': ['updateObservation', 'onActionProgress', 'onActionResult', 'admitRespawnResult'],
		'#nativeTurnInput': ['reserveOrders', 'buildNativeEventInput'],
		'#executeNativeToolCall': ['execute'],
	},
	'native-tool-runtime': {
		execute: ['claim'],
		'#executeTool': ['#executeStep', '#executeKeepGoing', '#executeObtain', 'protectRetreat'],
		'#executeObtain': ['#runObtain'],
		'#runObtain': ['keepKit', 'runObtain'],
		'#nextLeg': ['continuationStop', '#executeAction'],
		'#executeAction': ['#planReady', 'protectRetreat', 'offer'],
		'#settleActionResult': ['receipt', '#retainReceipt', 'ended'],
	},
	'system1/habits': {
		protectRetreat: ['retreatInterruption'], beforeOrder: ['#netherKitGate'],
		'#prepareNetherKit': ['sameSideApproach'], '#portalStockGate': ['sameSideApproach'],
	},
	'live-task-view': { observe: ['rememberFortress'], '#memoryFacts': ['#options'], '#options': ['needOptions'] },
	'need-sources': { resourceText: ['readyStep'], readyStep: ['directBlockEvidence', 'nativeSteerInterruption'] },
	'order-recovery': { reserve: ['#eligible'], needsContinuation: ['#eligible'], '#eligible': ['nativeSteerInterruption'] },
	'skill-fits': { crossingPlan: ['portalReadiness'] },
};

export function handoffs(index) {
	let count = 0;
	for (const [file, callers] of Object.entries(calls)) {
		const unit = index.get('coordinator/src/' + file + '.mjs');
		for (const [caller, targets] of Object.entries(callers)) for (const target of targets) {
			if (!unit?.calls.has(caller + ':' + target)) throw new Error(file + ' ' + caller + ' must call ' + target);
			count++;
		}
	}
	return count;
}

export function suites(index, areas = coverage) {
	const registered = verification(index);
	const java = new Set(), files = new Map();
	for (const [id, { node, java: checks }] of systemSuites(areas)) {
		for (const suite of checks) {
			if (!registered.has(suite + 'Verification')) throw new Error(id + ' needs ' + suite + 'Verification in verifyAll');
			if (java.has(suite)) throw new Error('Duplicate Java suite ' + suite);
			java.add(suite);
		}
		for (const suite of node) {
			if (!/^[a-z0-9-]+$/.test(suite)) throw new Error('Invalid suite name ' + suite);
			const path = resolve(root, 'coordinator/test/' + suite + '.test.mjs');
			if (files.has(path)) throw new Error('Duplicate architecture suite ' + suite);
			files.set(path, id);
		}
	}
	equalSets('Instrumented Java suites', new Set([...java].map(name => name + 'Verification')), registered);
	return { files, java };
}
