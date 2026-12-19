import { createInterface } from 'node:readline';
import { newQuickJSWASMModuleFromVariant } from 'quickjs-emscripten-core';
import release from '@jitl/quickjs-wasmfile-release-sync';

// This function is compiled inside QuickJS. The submitted AsyncFunction has only
// the guest global scope, never this closure, a host function or a Node object.
function start(initial) {
	'use strict';
	const { parse, stringify } = JSON;
	const { freeze, values, defineProperty, getPrototypeOf } = Object;
	const { isFinite } = Number;
	const GuestPromise = Promise;
	const string = String;
	const truncate = Function.call.bind(String.prototype.slice);
	const { source, facts, calls } = parse(initial);
	const bot = Object.create(null);
	const expose = (name, descriptor) => {
		defineProperty(bot, name, { ...descriptor, enumerable: true });
		defineProperty(globalThis, name, descriptor);
	};
	function snapshot(value) {
		if (value && typeof value === 'object') {
			const children = values(value);
			for (let i = 0; i < children.length; i++) snapshot(children[i]);
			freeze(value);
		}
		return value;
	}
	let current = snapshot(facts);
	for (const key of ['position', 'player', 'inventory', 'entities', 'sounds', 'blocks', 'survey', 'currentAction', 'coverage']) {
		expose(key, { get: () => current[key] });
	}

	// Pin the prototypes used by JSON envelopes, facts and promise resolution.
	for (const target of [Object.prototype, Array.prototype, Promise.prototype, Promise]) freeze(target);
	function json(key, value) {
		if (value === null || typeof value === 'string' || typeof value === 'boolean' || isFinite(value)) return value;
		if (typeof value === 'object' && !(value instanceof GuestPromise)) return value;
		throw new TypeError('Expected JSON data');
	}
	let pending, request, outcome, violation;
	for (const name of calls) {
		expose(name, { value: freeze((...args) => {
			if (pending || outcome) {
				violation = 'Only one call may be pending. Await each call.';
				throw new Error(violation);
			}
			const promise = new GuestPromise(resolve => { pending = resolve; });
			try { request = stringify(['call', name, args], json); }
			catch { violation = 'Expected JSON arguments'; }
			return promise;
		}) });
	}
	defineProperty(globalThis, 'bot', { value: freeze(bot) });
	const AsyncFunction = getPrototypeOf(async function () {}).constructor;
	async function run() {
		try {
			const value = await new AsyncFunction('"use strict";\n' + source)();
			outcome = stringify(['return', value === undefined ? null : value], json);
		} catch (error) {
			let message = 'JavaScript exception';
			try { message = truncate(string(error), 0, 256); } catch {}
			outcome = stringify(['error', 'JAVASCRIPT_RUNTIME', message]);
		}
	}
	run();
	// Only the outer driver retains this function. Drain jobs before polling so
	// simultaneous actions and detached calls are rejected before any dispatch.
	return function step(update) {
		if (update !== undefined) {
			const { facts, result } = parse(update);
			current = snapshot(facts);
			const settle = pending;
			pending = request = undefined;
			settle(result);
			return;
		}
		if (violation || (pending && outcome)) {
			return stringify(['error', 'JAVASCRIPT_CALL', violation || 'Await each call before returning']);
		}
		return outcome || request || '["error","JAVASCRIPT_STALLED","Promise cannot make progress"]';
	};
}

const engine = await newQuickJSWASMModuleFromVariant(release);
const runtime = engine.newRuntime();
runtime.setMemoryLimit(16 * 1024 * 1024);
runtime.setMaxStackSize(256 * 1024);
const vm = runtime.newContext();
let remainingMs = 2_000;
let deadline;
runtime.setInterruptHandler(() => performance.now() >= deadline);

function unwrap(result) {
	if (result.error) {
		result.error.dispose();
		throw new Error('Guest execution failed');
	}
	return result.value;
}

let step;
function resume(line) {
	const input = vm.newString(line);
	try {
		if (!step) {
			const init = unwrap(vm.evalCode('(' + start.toString() + ')'));
			step = unwrap(vm.callFunction(init, vm.undefined, input));
			init.dispose();
		} else {
			unwrap(vm.callFunction(step, vm.undefined, input)).dispose();
		}
	} finally { input.dispose(); }
	unwrap(runtime.executePendingJobs(2_048));
	if (runtime.hasPendingJob()) return '["error","JAVASCRIPT_CPU","Too many pending jobs"]';
	const output = unwrap(vm.callFunction(step, vm.undefined));
	try { return vm.getString(output); }
	finally { output.dispose(); }
}

for await (const line of createInterface({ input: process.stdin, crlfDelay: Infinity })) {
	const before = performance.now();
	deadline = before + Math.min(350, remainingMs);
	let message;
	try { message = resume(line); }
	catch { message = '["error","JAVASCRIPT_RUNTIME","Guest execution failed or exceeded memory limits"]'; }
	const after = performance.now();
	remainingMs -= after - before;
	if (after >= deadline) message = '["error","JAVASCRIPT_CPU","JavaScript exceeded its CPU budget"]';
	if (Buffer.byteLength(message) > 16_384) message = '["error","JAVASCRIPT_OUTPUT","JavaScript message exceeds 16 KiB"]';
	process.stdout.write(message + '\n');
}
