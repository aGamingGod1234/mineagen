import assert from 'node:assert/strict';
import { execFile } from 'node:child_process';
import childProcess from 'node:child_process';
import { syncBuiltinESMExports } from 'node:module';
import { readFile } from 'node:fs/promises';
import { fileURLToPath } from 'node:url';
import { promisify } from 'node:util';
import test from 'node:test';

import { builtInVoiceProfiles, VoiceProfileStore } from '../src/voice/voice-profile-store.mjs';
import { createVoiceHttpServer, createVoiceRequestHeaders } from '../src/voice/voice-http-server.mjs';

const execFileAsync = promisify(execFile);

// Observe the real fixture's blocked-state boundary in each spawned generation.
// This stays in the test harness; production RPC need not expose test diagnostics.
function observeBlockedWorkers(context) {
	const originalSpawn = childProcess.spawn;
	const generations = [];
	const mocked = context.mock.method(childProcess, 'spawn', (...args) => {
		const child = originalSpawn(...args);
		let acknowledge, fail, stderr = '';
		const blocked = new Promise((resolve, reject) => { acknowledge = resolve; fail = reject; });
		blocked.catch(() => {});
		child.stderr.on('data', chunk => {
			stderr += chunk.toString();
			if (stderr.includes('ARENA_FIXTURE_INFERENCE_BLOCKED')) acknowledge();
		});
		child.once('close', () => fail(new Error('Fixture exited before acknowledging blocked inference')));
		generations.push(blocked);
		return child;
	});
	syncBuiltinESMExports();
	context.after(() => { mocked.mock.restore(); syncBuiltinESMExports(); });
	return async (generation) => {
		assert.ok(generations[generation - 1], `worker generation ${generation} was spawned`);
		let timer;
		try {
			await Promise.race([generations[generation - 1], new Promise((_, reject) => {
				timer = setTimeout(() => reject(new Error('Fixture did not acknowledge blocked inference')), 2500);
			})]);
		} finally { clearTimeout(timer); }
	};
}

test('interrupted local speech reloads a cold worker within its configured HTTP deadline', async context => {
	const blocked = observeBlockedWorkers(context);
	const { LocalSpeechProvider } = await import('../src/voice/local-speech-provider.mjs');
	const provider = new LocalSpeechProvider({ executable: process.execPath,
		scriptPath: fileURLToPath(new URL('../test-support/local-speech-rpc-fixture.mjs', import.meta.url)), timeoutMs: 5_000 });
	const secret = 'local-reload-loopback-secret';
	const worker = createVoiceHttpServer({ provider, profileStore: new VoiceProfileStore(), secret, port: 0, requestTimeoutMs: 5_000 });
	try {
		await provider.warmup();
		const address = await worker.start();
		const send = (text, signal) => {
			const body = JSON.stringify({ agentId: '00000000-0000-4000-8000-000000000001', profileId: 'voice.auto.v1',
				text, radius: 48, conversationSequence: 1 });
			return fetch(`http://127.0.0.1:${address.port}/v1/tts`, { method: 'POST', body, signal,
				headers: { ...createVoiceRequestHeaders({ secret, path: '/v1/tts', contentType: 'application/json', body }), 'Content-Type': 'application/json' } });
		};
		assert.equal((await send('initial warm line')).status, 200);
		const controller = new AbortController();
		const interrupted = send('block-worker', controller.signal);
		await blocked(1);
		controller.abort();
		await assert.rejects(interrupted, { name: 'AbortError' });
		assert.equal((await send('cold-reload:200 after interruption')).status, 200,
			'a cold model reload must use the configured local deadline');
		assert.equal((await send('cold-reload subsequent short line')).status, 200);
		assert.equal(worker.statusSnapshots().find(status => status.component === 'voice:tts').state, 'ready');
	} finally { await worker.close(); await provider.close(); }
});

test('a crashed local worker recovers through a cold warmup probe bounded by the local deadline', async () => {
	const { LocalSpeechProvider } = await import('../src/voice/local-speech-provider.mjs');
	const provider = new LocalSpeechProvider({ executable: process.execPath,
		scriptPath: fileURLToPath(new URL('../test-support/local-speech-cold-warmup-fixture.mjs', import.meta.url)), timeoutMs: 5_000 });
	const secret = 'local-cold-probe-loopback-secret';
	// Scaled bootstrap shape: the probe deadline equals the local deadline, so a 1.5-second cold load fits.
	const worker = createVoiceHttpServer({ provider, profileStore: new VoiceProfileStore(), secret, port: 0,
		requestTimeoutMs: 5_000, probeTimeoutMs: 5_000, initialProbeDelayMs: 50, maxProbeDelayMs: 1_500 });
	try {
		const address = await worker.start();
		let sequence = 0;
		const send = async text => {
			const body = JSON.stringify({ agentId: '00000000-0000-4000-8000-000000000001', profileId: 'voice.auto.v1',
				text, radius: 48, conversationSequence: sequence++ });
			const response = await fetch(`http://127.0.0.1:${address.port}/v1/tts`, { method: 'POST', body,
				headers: { ...createVoiceRequestHeaders({ secret, path: '/v1/tts', contentType: 'application/json', body }), 'Content-Type': 'application/json' } });
			await response.arrayBuffer();
			return response.status;
		};
		assert.equal(await send('initial cold line'), 200);
		assert.notEqual(await send('crash-worker'), 200);
		assert.equal(worker.statusSnapshots().find(status => status.component === 'voice:tts').state, 'degraded');
		const started = Date.now();
		let status;
		while ((status = await send(`after crash ${sequence}`)) !== 200 && Date.now() - started < 8_000) {
			await new Promise(resolve => setTimeout(resolve, 20));
		}
		assert.equal(status, 200, 'the warmup probe must be allowed to finish a cold model load');
		assert.equal(worker.statusSnapshots().find(status => status.component === 'voice:tts').state, 'ready');
	} finally { await worker.close(); await provider.close(); }
});

test('local speech RPC responses use the original stdout outside global redirects', async () => {
	const source = await readFile(fileURLToPath(new URL('../src/voice/local-speech-worker.py', import.meta.url)), 'utf8');
	assert.match(source, /_RPC_STDOUT\s*=\s*sys\.stdout/);
	assert.match(source, /def _respond\(value\):[\s\S]*?_RPC_STDOUT\.write\(/);
	assert.doesNotMatch(source, /def _respond\(value\):\s+sys\.stdout\.write\(/);
});

// Only a hang should end here. The first Python start on a fresh Windows machine reads its libraries from a cold disk and
// alone can take over 10 s.
const PYTHON_LIMIT_MS = 60_000;

async function runPythonFixture(label, fixture, args = []) {
	const python = process.env.ARENA_AGENT_SPEECH_PYTHON
		?? (process.platform === 'win32' ? 'python' : 'python3');
	const timeoutMs = PYTHON_LIMIT_MS;
	const started = performance.now();
	let stdout;
	try {
		({ stdout } = await execFileAsync(python, [fixture, ...args], { timeout: timeoutMs, windowsHide: true }));
	} catch (error) {
		// node:test's TAP error omits execFile's child metadata and output, and truncates long messages: keep the stack dump
		// in the message, budgeting each JSON-encoded stream.
		const tail = (value, budget) => {
			let output = String(value ?? '').slice(-budget);
			while (JSON.stringify(output).length > budget) output = output.slice(256);
			return output;
		};
		throw new Error(`${label} fixture failed: ${JSON.stringify({
			executable: python,
			fixture,
			timeoutMs,
			elapsedMs: Math.round(performance.now() - started),
			code: error.code ?? null,
			killed: error.killed ?? false,
			signal: error.signal ?? null,
			stdoutTail: tail(error.stdout, 2_000),
			stderrHead: tail(String(error.stderr ?? '').slice(0, 700), 1_000),
			// Keep the latest phase even when a many-thread traceback fills the tail.
			stderrProgress: tail(String(error.stderr ?? '').split('\n')
				.filter(line => /^(ARENA_[A-Z_]+_PHASE |Timeout \()/.test(line)).join('\n'), 1_000),
			stderrTail: tail(error.stderr, 4_500),
		})}`, { cause: error });
	}
	return stdout;
}

test('local speech worker serializes concurrent TTS, STT, and warmup model work', async () => {
	const fixture = fileURLToPath(new URL('../test-support/local-speech-inference-concurrency-check.py', import.meta.url));
	const stdout = await runPythonFixture('Local speech concurrency', fixture);
	assert.deepEqual(JSON.parse(stdout.trim()), {
		requests: 8,
		warmupRequests: 2,
		maximumConcurrentInference: 1,
		maximumConcurrentWarmupOrInference: 1,
		weightedOrder: ['stt-1', 'stt-2', 'stt-3', 'tts-1', 'stt-4', 'tts-2'],
	});
});

test('all built-in profiles reach Chatterbox with distinct bounded conditioning', async () => {
	const fixture = fileURLToPath(new URL('../test-support/local-speech-voice-conditioning-check.py', import.meta.url));
	const voiceIds = builtInVoiceProfiles().map(({ voiceId }) => voiceId);
	const stdout = await runPythonFixture('Local speech voice conditioning', fixture, [JSON.stringify(voiceIds)]);
	const received = JSON.parse(stdout.trim());
	assert.equal(received.length, 16);
	assert.equal(new Set(received.map((conditioning) => JSON.stringify(conditioning))).size, 16);
	for (const conditioning of received) {
		assert.deepEqual(Object.keys(conditioning).sort(), ['cfg_weight', 'exaggeration', 'temperature']);
		assert.ok(conditioning.exaggeration >= 0.5 && conditioning.exaggeration <= 0.8);
		assert.ok(conditioning.cfg_weight >= 0.3 && conditioning.cfg_weight <= 0.5);
		assert.ok(conditioning.temperature >= 0.78 && conditioning.temperature <= 0.82);
	}
});

test('invalid local TTS tuning fails its warmup channel before serving requests', async () => {
	const python = process.env.ARENA_AGENT_SPEECH_PYTHON
		?? (process.platform === 'win32' ? 'python' : 'python3');
	const fixture = fileURLToPath(new URL('../test-support/local-speech-tuning-warmup-check.py', import.meta.url));
	for (const variable of ['ARENA_LOCAL_TTS_EXAGGERATION', 'ARENA_LOCAL_TTS_CFG_WEIGHT']) {
		const { stdout } = await execFileAsync(python, [fixture, variable], { timeout: PYTHON_LIMIT_MS, windowsHide: true });
		assert.deepEqual(JSON.parse(stdout.trim()), { sttReady: true, ttsReady: false });
	}
});

test('local speech provider keeps one bounded process for TTS and STT', async () => {
	let providerModule = null;
	try { providerModule = await import('../src/voice/local-speech-provider.mjs'); }
	catch { }
	assert.equal(typeof providerModule?.LocalSpeechProvider, 'function');

	const provider = new providerModule.LocalSpeechProvider({
		executable: process.execPath,
		scriptPath: fileURLToPath(new URL('../test-support/local-speech-rpc-fixture.mjs', import.meta.url)),
		timeoutMs: 2_000,
	});
	try {
		const synthesized = await provider.synthesize({ text: 'Hello there.', voiceId: 'ignored', speed: 1 });
		assert.deepEqual(synthesized, {
			sampleRateHz: 24_000,
			channels: 1,
			sampleFormat: 's16le',
			pcm: Buffer.from([1, 0, 2, 0]),
			provider: 'local-chatterbox',
			model: 'chatterbox-v1',
			voiceId: 'local.chatterbox.v1.e4530565',
		});
		const transcript = await provider.transcribe({ pcm: Buffer.alloc(1_920, 1) });
		assert.deepEqual(transcript, { transcript: 'I can hear you.', confidence: 0.87 });
	} finally {
		await provider.close();
	}
});

test('local speech provider starts model warmup before the first utterance', async () => {
	const { LocalSpeechProvider } = await import('../src/voice/local-speech-provider.mjs');
	const provider = new LocalSpeechProvider({
		executable: process.execPath,
		scriptPath: fileURLToPath(new URL('../test-support/local-speech-rpc-fixture.mjs', import.meta.url)),
		timeoutMs: 2_000,
	});
	try {
		assert.deepEqual(await provider.warmup(), { sttReady: true, ttsReady: true });
		const synthesized = await provider.synthesize({ text: 'Warm response.', voiceId: 'ignored', speed: 1 });
		assert.equal(synthesized.pcm.length, 4);
	} finally {
		await provider.close();
	}
});

test('local speech provider rejects malformed worker audio instead of forwarding it to voice chat', async () => {
	let providerModule = null;
	try { providerModule = await import('../src/voice/local-speech-provider.mjs'); }
	catch { /* covered by the API assertion below */ }
	assert.equal(typeof providerModule?.LocalSpeechProvider, 'function');
	const provider = new providerModule.LocalSpeechProvider({
		executable: process.execPath,
		scriptPath: fileURLToPath(new URL('../test-support/local-speech-rpc-fixture.mjs', import.meta.url)),
		timeoutMs: 2_000,
	});
	try {
		await assert.rejects(
			provider.synthesize({ text: 'malformed', voiceId: 'ignored', speed: 1 }),
			(error) => error?.code === 'TTS_MALFORMED_AUDIO',
		);
	} finally {
		await provider.close();
	}
});

test('aborting inference restarts the serial worker so replacement speech is not delayed', async (context) => {
	const blockedAt = observeBlockedWorkers(context);
	const { LocalSpeechProvider } = await import('../src/voice/local-speech-provider.mjs');
	const provider = new LocalSpeechProvider({
		executable: process.execPath,
		scriptPath: fileURLToPath(new URL('../test-support/local-speech-rpc-fixture.mjs', import.meta.url)),
		timeoutMs: 1_000,
	});
	const controller = new AbortController();
	try {
		const blocked = provider.synthesize({ text: 'block-worker', voiceId: 'ignored', speed: 1, signal: controller.signal });
		blocked.catch(() => {}); // Keep an acknowledgement failure from leaving an unobserved request rejection.
		await blockedAt(1);
		controller.abort();
		await assert.rejects(blocked, (error) => error?.name === 'AbortError');
		const replacement = await provider.synthesize({ text: 'replacement', voiceId: 'ignored', speed: 1 });
		assert.equal(replacement.pcm.length, 4);
	} finally {
		const firstClose = provider.close();
		assert.strictEqual(provider.close(), firstClose);
		await firstClose;
	}
});

test('local speech subprocess receives only the local runtime environment', async () => {
	const { createLocalSpeechEnvironment, localVoiceId } = await import('../src/voice/local-speech-provider.mjs');
	const environment = createLocalSpeechEnvironment({
		PATH: 'runtime-path',
		ARENA_LOCAL_STT_MODEL: 'small.en',
		FISH_AUDIO_API_KEY: 'must-not-cross-boundary',
		DEEPGRAM_API_KEY: 'must-not-cross-boundary',
		ARENA_AGENT_BRIDGE_SECRET: 'must-not-cross-boundary',
		OPENAI_API_KEY: 'must-not-cross-boundary',
	});
	assert.equal(environment.PATH, 'runtime-path');
	assert.equal(environment.ARENA_LOCAL_STT_MODEL, 'small.en');
	assert.equal(environment.FISH_AUDIO_API_KEY, undefined);
	assert.equal(environment.DEEPGRAM_API_KEY, undefined);
	assert.equal(environment.ARENA_AGENT_BRIDGE_SECRET, undefined);
	assert.equal(environment.PYTHONUNBUFFERED, '1');
	assert.match(localVoiceId('fish-profile-a'), /^local\.chatterbox\.v1\.[0-9a-f]{8}$/);
	assert.equal(localVoiceId('local.chatterbox.v1.deadbeef'), 'local.chatterbox.v1.deadbeef');
});

test('aborting one inference preserves unrelated pending speech work', async (context) => {
	const blockedAt = observeBlockedWorkers(context);
	const { LocalSpeechProvider } = await import('../src/voice/local-speech-provider.mjs');
	const provider = new LocalSpeechProvider({
		executable: process.execPath,
		scriptPath: fileURLToPath(new URL('../test-support/local-speech-rpc-fixture.mjs', import.meta.url)),
		timeoutMs: 5_000,
	});
	const controller = new AbortController();
	try {
		const blocked = provider.synthesize({ text: 'block-worker', signal: controller.signal });
		const pending = provider.transcribe({ pcm: Buffer.alloc(1_920, 1) });
		blocked.catch(() => {});
		pending.catch(() => {});
		await blockedAt(1);
		controller.abort();
		await assert.rejects(blocked, (error) => error?.name === 'AbortError');
		assert.deepEqual(await pending, { transcript: 'I can hear you.', confidence: 0.87 });
	} finally {
		await provider.close();
	}
});

test('aborting replayed inference stops its current worker before replacement work', async (context) => {
	const blockedAt = observeBlockedWorkers(context);
	const { LocalSpeechProvider } = await import('../src/voice/local-speech-provider.mjs');
	const provider = new LocalSpeechProvider({
		executable: process.execPath,
		scriptPath: fileURLToPath(new URL('../test-support/local-speech-rpc-fixture.mjs', import.meta.url)),
		timeoutMs: 5_000,
	});
	const firstController = new AbortController();
	const replayedController = new AbortController();
	try {
		const first = provider.synthesize({ text: 'block-worker', signal: firstController.signal });
		const replayed = provider.synthesize({ text: 'block-worker', signal: replayedController.signal });
		first.catch(() => {});
		replayed.catch(() => {});
		await blockedAt(1);
		firstController.abort();
		await assert.rejects(first, (error) => error?.name === 'AbortError');
		await blockedAt(2);
		replayedController.abort();
		await assert.rejects(replayed, (error) => error?.name === 'AbortError');

		const replacement = provider.synthesize({ text: 'replacement' });
		let timer;
		const completed = await Promise.race([
			replacement.then(() => true),
			new Promise((resolve) => { timer = setTimeout(() => resolve(false), 1_000); }),
		]).finally(() => clearTimeout(timer));
		assert.equal(completed, true, 'replayed cancellation relinquishes the current serial worker');
		assert.equal((await replacement).pcm.length, 4);
	} finally {
		await provider.close();
	}
});

test('cancellation before worker startup remains a separate case', async () => {
	const { LocalSpeechProvider } = await import('../src/voice/local-speech-provider.mjs');
	const provider = new LocalSpeechProvider({ executable: process.execPath,
		scriptPath: fileURLToPath(new URL('../test-support/local-speech-rpc-fixture.mjs', import.meta.url)), timeoutMs: 5000 });
	const controller = new AbortController();
	controller.abort();
	try {
		await assert.rejects(provider.synthesize({ text: 'block-worker', signal: controller.signal }), { name: 'AbortError' });
		assert.equal((await provider.synthesize({ text: 'replacement' })).pcm.length, 4);
	} finally { await provider.close(); }
});

test('acknowledged blocked inference keeps pending work blocked until cancellation', async (context) => {
	const blockedAt = observeBlockedWorkers(context);
	const { LocalSpeechProvider } = await import('../src/voice/local-speech-provider.mjs');
	const provider = new LocalSpeechProvider({ executable: process.execPath,
		scriptPath: fileURLToPath(new URL('../test-support/local-speech-rpc-fixture.mjs', import.meta.url)), timeoutMs: 5000 });
	const controller = new AbortController();
	const blocked = provider.synthesize({ text: 'block-worker', signal: controller.signal });
	const rejected = assert.rejects(blocked, { name: 'AbortError' });
	try {
		await blockedAt(1);
		const pending = provider.transcribe({ pcm: Buffer.alloc(1920) });
		let settled = false;
		pending.then(() => { settled = true; });
		await new Promise(resolve => setTimeout(resolve, 50));
		assert.equal(settled, false, 'acknowledged work is still blocked before abort');
		controller.abort(); await rejected;
		assert.equal((await pending).transcript, 'I can hear you.');
	} finally { controller.abort(); await provider.close(); await rejected; }
});

test('default provider discovery aborts promptly through its production access seam', async () => {
	const { LocalSpeechProvider } = await import('../src/voice/local-speech-provider.mjs');
	const controller = new AbortController();
	let entered;
	const accessEntered = new Promise((resolve) => { entered = resolve; });
	let observedSignal = null;
	const discovering = LocalSpeechProvider.createIfAvailable({
		executable: 'stalled-python',
		scriptPath: 'stalled-worker.py',
		signal: controller.signal,
		accessFile: (filePath, signal) => {
			observedSignal = signal;
			entered();
			return new Promise(() => {});
		},
	});
	const firstBoundary = await Promise.race([
		accessEntered.then(() => 'entered'),
		discovering.then(() => 'settled', () => 'settled'),
	]);
	assert.equal(firstBoundary, 'entered', 'production provider discovery uses the injected access seam');
	controller.abort();
	await assert.rejects(discovering, (error) => error.name === 'AbortError');
	assert.equal(observedSignal, controller.signal);
});
