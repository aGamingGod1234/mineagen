#!/usr/bin/env node
// Both trees use the same private-input selections; an archive enables every selection it can supply.
import { mkdir, readFile, readdir } from 'node:fs/promises';
import { existsSync } from 'node:fs';
import { spawn } from 'node:child_process';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { recordingsRoot, unavailableInputs } from './private-inputs.mjs';

// Longest-processing-time-first weights for --test-shard=K/N so heavy subprocess/fake-boat files split evenly across
// CI shards instead of clustering by filename order. Every discovered file still belongs to exactly one shard.
export const HEAVY_TEST_WEIGHTS = Object.freeze({
	'test/checkpoint-batch-loop.test.mjs': 35,
	'test/room-batch.test.mjs': 22,
	'test/checkpoint-batch-lost-machines.test.mjs': 15,
	'test/checkpoint-batch-signals.test.mjs': 14,
	'test/checkpoint-batch-signin.test.mjs': 13,
	'test/quality-fixture-exit.test.mjs': 12,
	'test/checkpoint-batch-outages.test.mjs': 11,
	'test/checkpoint-batch-signal-budget.test.mjs': 10,
	'test/long-harness.test.mjs': 3,
	'test/checkpoint-batch-claude.test.mjs': 9,
	'test/fixture-stage-secret.test.mjs': 9,
	'test/g04-finding-regressions.test.mjs': 8,
	'test/notebook-capacity.test.mjs': 8,
	'test/claude-service.test.mjs': 8,
	'test/quality-long-runs.test.mjs': 8,
	'test/decision-eval-verdict-cli.test.mjs': 8,
	'test/decision-stake.test.mjs': 8,
	'test/public-conversation-recovery.test.mjs': 8,
	'test/notebook-action-journal.test.mjs': 8,
	'test/plan-placement.test.mjs': 7,
	'test/survival-wake-reissue.test.mjs': 7,
	'test/dynamic-receipt-latency.test.mjs': 7,
	'test/dynamic-planning-lifecycle.test.mjs': 7,
	'test/voice-edge-cases.test.mjs': 7,
	'test/provider-turn-recorder.test.mjs': 7,
	'test/local-speech-provider.test.mjs': 7,
	'test/drop-edge-wake.test.mjs': 6,
	'test/server-pause.test.mjs': 6,
	'test/dynamic-native-context.test.mjs': 6,
	'test/dynamic-bridge-recovery.test.mjs': 6,
});

// On Windows, bash-based fake-boat suites skip in 0 ms while filesystem-heavy suites dominate.
// Seconds: each file alone in its process on a Windows CI runner on 26 December 2026, with the temporary folder on the
// faster disk. Every file that takes 3 s or longer is listed: an unlisted slow one hides in a batch and holds up its shard.
export const WINDOWS_HEAVY_TEST_WEIGHTS = Object.freeze({
	// The former 92 s inbox file is now three files. Split its weight by their relative Linux
	// runtimes until fresh Windows measurements are available. These are scheduling estimates.
	'test/messages-saved-together.test.mjs': 8,
	'test/power-cuts-new-way.test.mjs': 53,
	'test/power-cuts-old-way.test.mjs': 31,
	'test/claude-service.test.mjs': 48,
	'test/portal-stock-gate.test.mjs': 48,
	'test/rough-line.test.mjs': 45,
	'test/minecraft-auth-cancellation.test.mjs': 44,
	'test/quality-view-diff.test.mjs': 35,
	'test/decision-log.test.mjs': 33,
	'test/rough-repairs.test.mjs': 30,
	'test/provider-process-cleanup.test.mjs': 26,
	'test/provider-wait.test.mjs': 25,
	'test/seen-save.test.mjs': 25,
	'test/rough-disk.test.mjs': 23,
	'test/codex-app-server.test.mjs': 22,
	'test/rough-saves.test.mjs': 22,
	'test/agent-workspace.test.mjs': 18,
	'test/claude-handoff-continuity.test.mjs': 18,
	'test/decision-eval-codex-route.test.mjs': 18,
	'test/descent-stock-gate.test.mjs': 16,
	'test/quality-sequential.test.mjs': 16,
	'test/concurrent-plan.test.mjs': 14,
	'test/cut-result-keeps-body.test.mjs': 13,
	'test/quality-room-card.test.mjs': 13,
	'test/generality-judge.test.mjs': 12,
	'test/dynamic-main.test.mjs': 9,
	'test/owned-process-job.test.mjs': 8,
	'test/pending-conversation-inbox.test.mjs': 8,
	'test/public-conversation-recovery.test.mjs': 8,
	'test/survival-wake-reissue.test.mjs': 8,
	'test/quality-runner.test.mjs': 7,
	'test/dynamic-bridge-recovery.test.mjs': 6,
	'test/long-harness.test.mjs': 6,
	'test/pending-inbox-backlog.test.mjs': 6,
	'test/portal-door.test.mjs': 6,
	'test/quality-long-runs.test.mjs': 6,
	'test/room-batch.test.mjs': 6,
	'test/run-public-suite-shard.test.mjs': 6,
	'test/codex-usage-mirror.test.mjs': 5,
	'test/decision-eval-verdict-cli.test.mjs': 5,
	'test/g04-finding-regressions.test.mjs': 5,
	'test/goal-early-start.test.mjs': 5,
	'test/message-loop-work.test.mjs': 5,
	'test/notebook-action-journal.test.mjs': 5,
	'test/notebook-capacity.test.mjs': 5,
	'test/quality-fixture-exit.test.mjs': 5,
	'test/skill-jobs.test.mjs': 5,
	'test/claude-handle-retirement.test.mjs': 4,
	'test/decision-stake.test.mjs': 4,
	'test/failure-steer-bounds.test.mjs': 4,
	'test/g01-finding-regressions.test.mjs': 4,
	'test/local-speech-provider.test.mjs': 4,
	'test/native-agent-fault-matrix.test.mjs': 4,
	'test/newer-order-takes-over.test.mjs': 4,
	'test/order-clock-follows-game.test.mjs': 4,
	'test/quality-reflex-report.test.mjs': 4,
	'test/switches.test.mjs': 4,
	'test/voice-edge-cases.test.mjs': 4,
	'test/auxiliary-budget-policy.test.mjs': 3,
	'test/coordinator-codex-route.test.mjs': 3,
	'test/dynamic-native-context.test.mjs': 3,
	'test/dynamic-receipt-latency.test.mjs': 3,
	'test/find-search-pacing.test.mjs': 3,
	'test/fixture-host-memory.test.mjs': 3,
	'test/fixture-stage-secret.test.mjs': 3,
	'test/message-intake.test.mjs': 3,
	'test/message-loop-sync-calls.test.mjs': 3,
	'test/obtain.test.mjs': 3,
	'test/plan-placement.test.mjs': 3,
	'test/private-artifact-permissions.test.mjs': 3,
	'test/provider-turn-recorder.test.mjs': 3,
	'test/saved-plan-seen.test.mjs': 3,
});

// How long a job over its limit has to deliver its last output.
const PIPE_GRACE_MS = 500;
// The longest job takes under 100 s on CI's slowest machine. A stuck one must end well inside CI's 30-minute job limit.
const JOB_LIMIT_MS = Number(process.env.ARENA_TEST_JOB_LIMIT_MS) || 10 * 60_000;

export function defaultShardWeights(platform = process.platform) {
	return platform === 'win32' ? WINDOWS_HEAVY_TEST_WEIGHTS : HEAVY_TEST_WEIGHTS;
}

export function parseShardFlag(argv) {
	let shard = null;
	const rest = [];
	for (let i = 0; i < argv.length; i += 1) {
		const arg = argv[i];
		let spec = null;
		if (arg.startsWith('--test-shard=')) spec = arg.slice('--test-shard='.length);
		else if (arg === '--test-shard' && i + 1 < argv.length) spec = argv[++i];
		else { rest.push(arg); continue; }
		const match = /^(\d+)\/(\d+)$/.exec(spec);
		if (!match) throw new Error(`Invalid --test-shard value: ${spec}`);
		const index = Number(match[1]);
		const total = Number(match[2]);
		if (total < 1 || index < 1 || index > total) throw new Error(`Invalid --test-shard range: ${spec}`);
		shard = { index, total };
	}
	return { shard, rest };
}

export function partitionShard(files, index, total, weights = defaultShardWeights()) {
	if (total === 1) return [...files];
	const buckets = Array.from({ length: total }, () => ({ load: 0, files: [] }));
	const ranked = [...files].sort((a, b) => (weights[b] ?? 1) - (weights[a] ?? 1) || a.localeCompare(b));
	for (const file of ranked) {
		let best = buckets[0];
		for (let i = 1; i < buckets.length; i += 1) {
			if (buckets[i].load < best.load) best = buckets[i];
		}
		best.files.push(file);
		best.load += weights[file] ?? 1;
	}
	return buckets[index - 1].files.sort((a, b) => a.localeCompare(b));
}

// Tests that touch process-wide state or timers run in their own Node process; the rest share batched
// --test-isolation=none worker processes (sequential inside each bucket, parallel across OS processes).
const ISOLATE_PATTERN = /\b(?:countWork\w*|process\.chdir|syncBuiltinESMExports|setBoatRunner)\b|\bfork\s*\(|\.mock\.(?:timers|module)\b|\bprocess\.env(?:\.[A-Za-z0-9_$]+|\[[^\]]+\])\s*=(?!=)|\bdelete\s+process\.env\b|\bObject\.assign\(\s*process\.env\b|\bprocess\.(?:exit|stdout\.write|stderr\.write|cwd|argv)\s*=(?!=)|\b(?:globalThis|global|console)(?:\.[A-Za-z0-9_$]+|\[[^\]]+\])\s*=(?!=)/;
const ISOLATED_TEST_FILES = new Set([
	'test/trace-writer.test.mjs',
	'test/recovery-real-process.test.mjs',
	'test/rough-line.test.mjs',
	// These files install disk faults through a helper, outside the source scanned by ISOLATE_PATTERN.
	'test/messages-saved-together.test.mjs',
	'test/power-cuts-new-way.test.mjs',
	'test/power-cuts-old-way.test.mjs',
	'test/rough-disk.test.mjs',
	'test/rough-refused-files.test.mjs',
	'test/rough-repairs.test.mjs',
]);

function parseConcurrencyFlag(args) {
	let concurrency = null;
	const rest = [];
	for (let i = 0; i < args.length; i += 1) {
		const arg = args[i];
		let raw = null;
		if (arg.startsWith('--test-concurrency=')) raw = arg.slice('--test-concurrency='.length);
		else if (arg === '--test-concurrency' && i + 1 < args.length) raw = args[++i];
		else { rest.push(arg); continue; }
		const value = Number(raw);
		if (Number.isInteger(value) && value >= 1) concurrency = value;
	}
	if (concurrency === null) {
		const envValue = Number(process.env.ARENA_TEST_CONCURRENCY);
		if (Number.isInteger(envValue) && envValue >= 1) concurrency = envValue;
	}
	if (concurrency === null) {
		const cpus = typeof os.availableParallelism === 'function' ? os.availableParallelism() : 4;
		concurrency = Math.max(4, Math.min(16, cpus));
	}
	return { concurrency, rest };
}

function resolveIsolationNoneFlag(version = process.versions.node) {
	const [major, minor] = version.split('.').map(Number);
	if (major >= 24) return '--test-isolation=none';
	if (major === 23 || (major === 22 && minor >= 8)) return '--experimental-test-isolation=none';
	return null;
}

function hasFlag(args, name) {
	return args.some(arg => arg === name || arg.startsWith(`${name}=`));
}

/**
 * One Node test process. A test that leaves a timer or socket behind keeps the process open after its last test, and
 * `--test-timeout` only limits tests. A process a test started can also hold the output pipes open after Node itself has
 * exited, and then 'close' never comes. After `limitMs` the run fails and its output says so, so the report names the
 * files instead of the whole CI job running out of time without a word.
 */
export function runWorker(args, { cwd, env, limitMs = JOB_LIMIT_MS }) {
	return new Promise((resolve) => {
		const child = spawn(process.execPath, args, { cwd, env, stdio: ['ignore', 'pipe', 'pipe'] });
		let stdout = '';
		let stderr = '';
		let overdue = false;
		child.stdout.setEncoding('utf8');
		child.stderr.setEncoding('utf8');
		child.stdout.on('data', chunk => { stdout += chunk; });
		child.stderr.on('data', chunk => { stderr += chunk; });
		// A process over its limit failed, whatever its exit code.
		const finish = (code, signal) => { clearTimeout(limit); resolve({ code: overdue ? code || 1 : code, signal, stdout, stderr }); };
		const limit = setTimeout(() => {
			overdue = true;
			const seconds = Math.round(limitMs / 1000);
			if (child.exitCode === null && child.signalCode === null) {
				stderr += `\nstill running after ${seconds} s, killed: a test hangs, or left something open after it ended\n`;
				child.kill('SIGKILL');
			} else stderr += `\noutput still open after ${seconds} s, though the test process has exited: a process a test started is still running\n`;
			// The grace alone ends the wait: 'exit' may already have fired, and 'close' may never come.
			setTimeout(() => { child.stdout.destroy(); child.stderr.destroy(); finish(child.exitCode, child.signalCode); }, PIPE_GRACE_MS);
		}, limitMs);
		child.on('error', error => { stderr += `\n${error.stack ?? error.message}`; finish(1, null); });
		child.on('close', finish);
	});
}

function parseTapSummary(stdout) {
	const counts = { tests: 0, suites: 0, pass: 0, fail: 0, cancelled: 0, skipped: 0, todo: 0 };
	let sawTests = false;
	let durationMs = null;
	for (const line of stdout.split(/\r?\n/)) {
		const match = /^# (tests|suites|pass|fail|cancelled|skipped|todo) (\d+)\s*$/.exec(line);
		if (match) {
			counts[match[1]] = Number(match[2]);
			if (match[1] === 'tests') sawTests = true;
			continue;
		}
		const dur = /^# duration_ms ([0-9.]+)\s*$/.exec(line);
		if (dur) durationMs = Number(dur[1]);
	}
	return { counts, sawTests, durationMs };
}

/** Each top-level test of a TAP report with its time. A batch hides its files, so this is how a slow one in it is found. */
export function topLevelTestTimes(stdout) {
	const times = [];
	let title = null;
	for (const line of stdout.split(/\r?\n/)) {
		const result = /^(?:not )?ok \d+ - (.*)$/.exec(line);
		if (result) { title = result[1]; continue; }
		const duration = /^  duration_ms: ([0-9.]+)$/.exec(line);
		if (duration && title !== null) { times.push({ title, ms: Number(duration[1]) }); title = null; }
	}
	return times;
}

async function runSuite() {
	const root = fileURLToPath(new URL('../', import.meta.url));
	const manifestPath = 'test/private-inputs.json';
	const manifest = JSON.parse(await readFile(path.join(root, manifestPath), 'utf8'));
	const archive = process.env.ARENA_PRIVATE_INPUTS;
	if (archive && !existsSync(archive)) throw Error('ARENA_PRIVATE_INPUTS archive root does not exist: ' + archive);
	// Tests read recordings from ARENA_PRIVATE_INPUTS directly, so they get the folder that holds them.
	const recordings = recordingsRoot(archive);
	// The archive holds recordings only. A selection marked source checkout reads files or Git history that only the
	// private checkout has, so it stays omitted wherever those are absent, archive or not.
	const omitted = manifest.tests.filter(entry => unavailableInputs(entry, archive).length > 0);
	const skippedModules = new Set(omitted.filter(e => e.test === '*').map(e => e.file));
	const titles = omitted.filter(e => e.test !== '*').map(e => e.test);
	const escape = text => text.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
	async function walk(dir) {
		const entries = await readdir(path.join(root, dir), { withFileTypes: true });
		const nested = await Promise.all(entries.map(e => e.isDirectory() ? walk(path.join(dir, e.name)) : /\.test\.mjs$/.test(e.name) ? [path.join(dir, e.name).split(path.sep).join('/')] : []));
		return nested.flat();
	}
	const discovered = (await walk('test')).sort();
	for (const entry of manifest.tests) {
		if (!discovered.includes(entry.file) || !entry.inputs?.length || !entry.test) throw Error('Invalid private-input selection: ' + JSON.stringify(entry));
	}
	console.log(`${omitted.length} tests need private fixtures and were not run (${manifestPath}).`);
	for (const entry of omitted) console.log(`SKIP ${entry.file}: ${entry.test}: private input unavailable; set ARENA_PRIVATE_INPUTS to the archive root. Missing: ${unavailableInputs(entry, archive).join(', ')}`);
	const { shard, rest: requested } = parseShardFlag(process.argv.slice(2));
	const files = requested.filter(arg => arg.endsWith('.test.mjs'));
	const rawExtra = requested.filter(arg => !files.includes(arg));
	const { concurrency, rest: extraArgs } = parseConcurrencyFlag(rawExtra);
	let selected = (files.length ? files : discovered).filter(file => !skippedModules.has(file));
	if (shard) selected = partitionShard(selected, shard.index, shard.total);
	if (!selected.length) {
		// Named files may all need private recordings. A whole-suite or shard run with nothing to test must not pass.
		if (files.length) process.exit(0);
		console.error(`FAIL: ${shard ? `shard ${shard.index}/${shard.total}` : 'the full suite'} selected no test files (${discovered.length} found under test/).`);
		process.exit(1);
	}
	// A session's model override (coordinator/src/default-models.mjs) must not change the defaults tests pin.
	const env = { ...process.env };
	if (recordings) env.ARENA_PRIVATE_INPUTS = recordings;
	delete env.ARENA_CODEX_MODEL;
	delete env.ARENA_CLAUDE_MODEL;
	if (!env.NODE_COMPILE_CACHE) {
		const cacheRoot = process.platform === 'linux' && existsSync('/dev/shm') ? '/dev/shm' : os.tmpdir();
		const cacheDir = path.join(cacheRoot, 'mineagen-node-compile-cache');
		await mkdir(cacheDir, { recursive: true }).catch(() => {});
		env.NODE_COMPILE_CACHE = cacheDir;
	}
	const isolationNoneFlag = resolveIsolationNoneFlag();
	const direct = selected.length <= 2
		|| files.length > 0
		|| isolationNoneFlag === null
		|| env.ARENA_TEST_ISOLATION === 'process'
		|| hasFlag(extraArgs, '--test-isolation')
		|| hasFlag(extraArgs, '--experimental-test-isolation')
		|| hasFlag(extraArgs, '--test-reporter')
		|| hasFlag(extraArgs, '--watch');
	const commonArgs = ['--test', '--test-reporter=tap'];
	if (!hasFlag(extraArgs, '--test-timeout')) commonArgs.push('--test-timeout=900000');
	if (titles.length) commonArgs.push('--test-skip-pattern', '^(?:' + titles.map(escape).join('|') + ')$');
	if (direct) {
		const directArgs = ['--test'];
		if (!hasFlag(extraArgs, '--test-reporter')) directArgs.push('--test-reporter=tap');
		if (!hasFlag(extraArgs, '--test-timeout')) directArgs.push('--test-timeout=900000');
		directArgs.push(`--test-concurrency=${concurrency}`);
		if (titles.length) directArgs.push('--test-skip-pattern', '^(?:' + titles.map(escape).join('|') + ')$');
		directArgs.push(...extraArgs, ...selected);
		const child = spawn(process.execPath, directArgs, { cwd: root, stdio: 'inherit', env });
		child.on('error', error => { console.error(error); process.exitCode = 1; });
		child.on('exit', (code, signal) => { process.exitCode = signal ? 1 : code ?? 1; });
		return;
	}
	const weights = defaultShardWeights();
	const classified = await Promise.all(selected.map(async (file) => {
		const weight = weights[file] ?? 1;
		if (weight >= 10 || ISOLATED_TEST_FILES.has(file)) return { file, weight, isolated: true };
		const source = await readFile(path.join(root, file), 'utf8');
		return { file, weight, isolated: ISOLATE_PATTERN.test(source) };
	}));
	const isolated = classified.filter(item => item.isolated).sort((a, b) => b.weight - a.weight || a.file.localeCompare(b.file));
	const batchable = classified.filter(item => !item.isolated).map(item => item.file);
	const jobs = isolated.map(item => ({ label: item.file, weight: item.weight, files: [item.file] }));
	if (batchable.length > 0) {
		const bucketCount = Math.min(batchable.length, Math.max(concurrency, Math.ceil(batchable.length / 16)));
		const buckets = Array.from({ length: bucketCount }, () => ({ load: 0, files: [] }));
		const ranked = [...batchable].sort((a, b) => (weights[b] ?? 1) - (weights[a] ?? 1) || a.localeCompare(b));
		for (const file of ranked) {
			let best = buckets[0];
			for (let i = 1; i < buckets.length; i += 1) if (buckets[i].load < best.load) best = buckets[i];
			best.files.push(file);
			best.load += weights[file] ?? 1;
		}
		for (let i = 0; i < buckets.length; i += 1) {
			if (!buckets[i].files.length) continue;
			jobs.push({ label: `batch-${i + 1} (${buckets[i].files.length} files)`, weight: buckets[i].load, files: buckets[i].files.sort((a, b) => a.localeCompare(b)) });
		}
	}
	jobs.sort((a, b) => b.weight - a.weight || a.label.localeCompare(b.label));
	const startedAt = performance.now();
	const totals = { tests: 0, suites: 0, pass: 0, fail: 0, cancelled: 0, skipped: 0, todo: 0 };
	const failures = [];
	const timings = [];
	const batchedTests = [];
	let nextIndex = 0;
	const workerCount = Math.min(concurrency, jobs.length);
	const runNext = async () => {
		while (true) {
			const idx = nextIndex;
			nextIndex += 1;
			if (idx >= jobs.length) return;
			const job = jobs[idx];
			const jobStart = performance.now();
			const args = [...commonArgs, isolationNoneFlag, ...extraArgs, ...job.files];
			const result = await runWorker(args, { cwd: root, env });
			const { counts, sawTests, durationMs: tapMs } = parseTapSummary(result.stdout);
			if (env.ARENA_TEST_PROFILE) {
				timings.push({ label: job.label, ms: performance.now() - jobStart, tapMs });
				if (job.files.length > 1) batchedTests.push(...topLevelTestTimes(result.stdout).map(item => ({ ...item, label: job.label })));
			}
			for (const key of Object.keys(totals)) totals[key] += counts[key];
			const ok = result.code === 0 && !result.signal && counts.fail === 0 && sawTests;
			if (!ok) failures.push({ job, result });
		}
	};
	await Promise.all(Array.from({ length: workerCount }, () => runNext()));
	const durationMs = performance.now() - startedAt;
	console.log('TAP version 13');
	for (const { job, result } of failures) {
		console.log(`# FAILED ${job.label} (exit ${result.code ?? 'null'}, signal ${result.signal ?? 'none'})`);
		if (result.stdout) process.stdout.write(result.stdout.endsWith('\n') ? result.stdout : `${result.stdout}\n`);
		if (result.stderr) process.stderr.write(result.stderr.endsWith('\n') ? result.stderr : `${result.stderr}\n`);
	}
	if (env.ARENA_TEST_PROFILE) {
		timings.sort((a, b) => b.ms - a.ms);
		for (const item of timings.slice(0, 15)) console.log(`# slow wall=${item.ms.toFixed(0)}ms tap=${item.tapMs == null ? '?' : item.tapMs.toFixed(0) + 'ms'} ${item.label}`);
		batchedTests.sort((a, b) => b.ms - a.ms);
		for (const item of batchedTests.slice(0, 15)) console.log(`# slow batched test=${item.ms.toFixed(0)}ms ${item.label}: ${item.title}`);
	}
	console.log(`# jobs ${jobs.length} (isolated ${isolated.length}, batched ${batchable.length}, workers ${workerCount})`);
	console.log(`# tests ${totals.tests}`);
	console.log(`# suites ${totals.suites}`);
	console.log(`# pass ${totals.pass}`);
	console.log(`# fail ${totals.fail}`);
	console.log(`# cancelled ${totals.cancelled}`);
	console.log(`# skipped ${totals.skipped}`);
	console.log(`# todo ${totals.todo}`);
	console.log(`# duration_ms ${durationMs}`);
	if (failures.length > 0 || totals.fail > 0) process.exitCode = 1;
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
	await runSuite();
}
