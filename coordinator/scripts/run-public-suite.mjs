#!/usr/bin/env node
// Both trees use the same private-input selections; an archive enables every selection it can supply.
import { readFile, readdir } from 'node:fs/promises';
import { existsSync } from 'node:fs';
import { spawn } from 'node:child_process';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { recordingsRoot, unavailableInputs } from './private-inputs.mjs';

// Longest-processing-time-first weights for --test-shard=K/N so heavy subprocess/fake-boat files split evenly across
// CI shards instead of clustering by filename order. Every discovered file still belongs to exactly one shard.
export const HEAVY_TEST_WEIGHTS = Object.freeze({
	'test/room-batch.test.mjs': 45,
	'test/headless-matrix.test.mjs': 40,
	'test/checkpoint-batch-loop.test.mjs': 35,
	'test/notebook-action-journal.test.mjs': 25,
	'test/voice-edge-cases.test.mjs': 16,
	'test/boat-runner.test.mjs': 16,
	'test/decision-eval-verdict-cli.test.mjs': 15,
	'test/program-operation-parity.test.mjs': 14,
	'test/g04-finding-regressions.test.mjs': 13,
	'test/dynamic-planning-lifecycle.test.mjs': 12,
	'test/checkpoint-batch-lost-machines.test.mjs': 12,
	'test/checkpoint-batch-outages.test.mjs': 12,
	'test/checkpoint-batch-signin.test.mjs': 11,
	'test/checkpoint-batch-signal-budget.test.mjs': 10,
	'test/long-harness.test.mjs': 10,
	'test/provider-turn-recorder.test.mjs': 10,
	'test/native-tool-runtime.test.mjs': 10,
	'test/claude-service.test.mjs': 8,
	'test/checkpoint-batch-signals.test.mjs': 8,
	'test/local-speech-provider.test.mjs': 8,
});

// On Windows, bash-based fake-boat suites skip in 0 ms while filesystem-heavy suites dominate.
export const WINDOWS_HEAVY_TEST_WEIGHTS = Object.freeze({
	'test/claude-service.test.mjs': 75,
	'test/notebook-action-journal.test.mjs': 63,
	'test/headless-matrix.test.mjs': 55,
	'test/decision-eval-verdict-cli.test.mjs': 34,
	'test/decision-log.test.mjs': 30,
	'test/public-conversation-recovery.test.mjs': 28,
	'test/codex-app-server.test.mjs': 23,
	'test/pending-inbox-backlog.test.mjs': 22,
	'test/pending-conversation-inbox.test.mjs': 19,
	'test/voice-edge-cases.test.mjs': 16,
	'test/room-batch.test.mjs': 15,
	'test/provider-process-cleanup.test.mjs': 15,
	'test/agent-workspace.test.mjs': 14,
	'test/notebook-capacity.test.mjs': 14,
	'test/g04-finding-regressions.test.mjs': 14,
	'test/program-operation-parity.test.mjs': 13,
	'test/portal-stock-gate.test.mjs': 13,
	'test/dynamic-planning-lifecycle.test.mjs': 12,
	'test/minecraft-auth-cancellation.test.mjs': 10,
});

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

async function runSuite() {
	const root = fileURLToPath(new URL('../', import.meta.url));
	const manifestPath = 'test/private-inputs.json';
	const manifest = JSON.parse(await readFile(path.join(root, manifestPath), 'utf8'));
	const archive = process.env.ARENA_PRIVATE_INPUTS;
	if (archive && !existsSync(archive)) throw Error('ARENA_PRIVATE_INPUTS archive root does not exist: ' + archive);
	// Tests read recordings from ARENA_PRIVATE_INPUTS directly, so they get the folder that holds them.
	const recordings = recordingsRoot(archive);
	// The archive holds recordings only. A selection marked source checkout reads files or Git history that only the
	// private checkout has, so it stays omitted wherever those are absent, archive or not. privateTest and privateModule
	// (private-inputs.mjs) skip by the same rule when a file is run directly.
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
	const args = ['--test', '--test-reporter=tap', '--test-concurrency=4', '--test-timeout=900000'];
	if (titles.length) args.push('--test-skip-pattern', '^(?:' + titles.map(escape).join('|') + ')$');
	const { shard, rest: requested } = parseShardFlag(process.argv.slice(2));
	const files = requested.filter(arg => arg.endsWith('.test.mjs'));
	let selected = (files.length ? files : discovered).filter(file => !skippedModules.has(file));
	if (shard) selected = partitionShard(selected, shard.index, shard.total);
	if (!selected.length) process.exit(0);
	args.push(...requested.filter(arg => !files.includes(arg)), ...selected);
	// A session's model override (coordinator/src/default-models.mjs) must not change the defaults tests pin.
	const env = { ...process.env };
	if (recordings) env.ARENA_PRIVATE_INPUTS = recordings;
	delete env.ARENA_CODEX_MODEL;
	delete env.ARENA_CLAUDE_MODEL;
	const child = spawn(process.execPath, args, { cwd: root, stdio: 'inherit', env });
	child.on('error', error => { console.error(error); process.exitCode = 1; });
	child.on('exit', (code, signal) => { process.exitCode = signal ? 1 : code ?? 1; });
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
	await runSuite();
}
