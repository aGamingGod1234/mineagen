import { spawn } from 'node:child_process';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const guest = fileURLToPath(new URL('./javascript-guest.mjs', import.meta.url));
const dependencies = join(dirname(guest), '..', 'node_modules');
const calls = new Set(['walkTo', 'dig', 'place', 'lookAt', 'findBlocks', 'attack', 'eat', 'equip']);
const MAX_CALLS = 64;
const MAX_OUTPUT = 16_384;
const MAX_UPDATE = 1_048_576;

function failure(code, message) {
	return Object.assign(new Error(message.slice(0, 256)), { code });
}

function encode(update) {
	if (!update.facts || typeof update.facts !== 'object' || Array.isArray(update.facts)) {
		throw failure('JAVASCRIPT_INPUT', 'Expected current game facts');
	}
	let json;
	try { json = JSON.stringify(update); } catch {}
	if (!json || Buffer.byteLength(json) > MAX_UPDATE) {
		throw failure('JAVASCRIPT_INPUT', 'Expected a JSON update of at most 1 MiB');
	}
	return json + '\n';
}

function checkData(value, depth = 0) {
	if (depth > 32) throw failure('JAVASCRIPT_OUTPUT', 'JSON exceeds depth 32');
	if (value && typeof value === 'object') {
		for (const key of Object.keys(value)) {
			if (key === '__proto__' || key === 'constructor' || key === 'prototype') {
				throw failure('JAVASCRIPT_OUTPUT', 'Prototype keys are not allowed');
			}
			checkData(value[key], depth + 1);
		}
	}
}

// One disposable process per program. Only this side can invoke a game action.
// Waiting for Minecraft counts against the wall deadline, never the VM budget.
export async function runJavascriptSandbox({ source, facts, signal, call, timeoutMs = 30_000 }) {
	const cancelled = () => failure('JAVASCRIPT_CANCELLED', 'Program cancelled');
	if (signal?.aborted) throw cancelled();
	if (typeof source !== 'string' || !source.trim() || Buffer.byteLength(source) > 65_536) {
		throw failure('JAVASCRIPT_SOURCE', 'Expected nonblank JavaScript of at most 65536 UTF-8 bytes');
	}
	if (!Number.isSafeInteger(timeoutMs) || timeoutMs < 1 || timeoutMs > 600_000) {
		throw failure('JAVASCRIPT_TIMEOUT', 'Expected a timeout of 1 to 600000 ms');
	}
	const initial = encode({ source, facts, calls: [...calls] });
	const deadline = performance.now() + timeoutMs;
	return new Promise((resolve, reject) => {
		const child = spawn(process.execPath, [
			process.allowedNodeEnvironmentFlags.has('--permission') ? '--permission' : '--experimental-permission',
			'--allow-fs-read=' + guest,
			...['quickjs-emscripten-core', '@jitl/quickjs-wasmfile-release-sync', '@jitl/quickjs-ffi-types'].map(dir => '--allow-fs-read=' + join(dependencies, dir)),
			'--disallow-code-generation-from-strings', '--max-old-space-size=96', guest,
		], { cwd: dependencies, env: {}, stdio: ['pipe', 'pipe', 'ignore'], windowsHide: true });

		let closed = false;
		let busy = false;
		let count = 0;
		let buffer = Buffer.alloc(0);
		let watchdog;
		const abort = () => finish(cancelled());
		const timeout = () => finish(failure('JAVASCRIPT_TIMEOUT', 'Program timed out'));
		const crashed = () => finish(failure('JAVASCRIPT_SANDBOX', 'JavaScript process stopped unexpectedly'));
		const timer = setTimeout(timeout, timeoutMs);
		function finish(error, value) {
			if (closed) return;
			closed = true;
			clearTimeout(timer);
			clearTimeout(watchdog);
			signal?.removeEventListener('abort', abort);
			child.kill('SIGKILL');
			child.stdin.destroy();
			child.stdout.destroy();
			if (error) reject(error);
			else resolve(value);
		}
		function send(line) {
			if (closed) return;
			if (performance.now() >= deadline) return timeout();
			// Even a stuck native operation that misses a VM interrupt cannot hang the coordinator.
			watchdog = setTimeout(() => finish(failure('JAVASCRIPT_CPU', 'JavaScript step timed out')), 3_000);
			child.stdin.write(line);
		}
		async function receive(line) {
			let frame;
			try { frame = JSON.parse(line); } catch { return crashed(); }
			if (!Array.isArray(frame)) return crashed();
			const [kind, value, args] = frame;
			if (kind === 'error' && typeof args === 'string' && /^JAVASCRIPT_[A-Z_]+$/.test(value)) {
				return finish(failure(value, args));
			}
			if (kind === 'return') {
				checkData(value);
				return finish(null, value);
			}
			if (kind !== 'call' || !calls.has(value) || !Array.isArray(args)) return crashed();
			if (++count > MAX_CALLS) throw failure('JAVASCRIPT_CALL_LIMIT', 'Program exceeds 64 calls');
			checkData(args);
			busy = true;
			let update;
			try { update = await call({ name: value, args }); }
			catch (error) {
				const code = typeof error?.code === 'string' && /^[A-Z][A-Z0-9_]{0,63}$/.test(error.code) ? error.code : 'JAVASCRIPT_CALL';
				throw failure(code, typeof error?.message === 'string' ? error.message : 'Game call failed');
			}
			if (closed) return;
			busy = false;
			send(encode({ result: update?.result ?? null, facts: update?.facts }));
		}
		child.once('error', crashed);
		child.once('close', crashed);
		child.stdin.on('error', crashed);
		child.stdout.on('error', crashed);
		child.stdout.on('data', (chunk) => {
			if (closed) return;
			if (busy) return crashed();
			if (performance.now() >= deadline) return timeout();
			if (buffer.length + chunk.length > MAX_OUTPUT + 1) {
				return finish(failure('JAVASCRIPT_OUTPUT', 'JavaScript message exceeds 16 KiB'));
			}
			buffer = Buffer.concat([buffer, chunk]);
			const newline = buffer.indexOf(10);
			if (newline < 0) return;
			if (newline !== buffer.length - 1) return crashed();
			const line = buffer.toString('utf8', 0, newline);
			buffer = Buffer.alloc(0);
			clearTimeout(watchdog);
			receive(line).catch(finish);
		});
		signal?.addEventListener('abort', abort, { once: true });
		send(initial);
	});
}
