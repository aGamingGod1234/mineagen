#!/usr/bin/env node
// Both trees use the same private-input selections; an archive enables every selection it can supply.
import { readFile, readdir } from 'node:fs/promises';
import { appendFileSync, existsSync } from 'node:fs';
import { spawn } from 'node:child_process';
import { createHash } from 'node:crypto';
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

// Every *.test.mjs under dir (repository-relative, forward slashes, sorted), as the runner and its tests discover them.
export async function discoverTestFiles(root, dir = 'test') {
	const entries = await readdir(path.join(root, dir), { withFileTypes: true });
	const nested = await Promise.all(entries.map(e => e.isDirectory() ? discoverTestFiles(root, path.join(dir, e.name)) : /\.test\.mjs$/.test(e.name) ? [path.join(dir, e.name).split(path.sep).join('/')] : []));
	return nested.flat().sort();
}

// GitHub Actions sets both; other CI services set CI.
export function isCi(env = process.env) {
	return env.GITHUB_ACTIONS === 'true' || /^(1|true)$/i.test(env.CI ?? '');
}

const plural = (count, noun) => `${count} ${noun}${count === 1 ? '' : 's'}`;
const digest = list => createHash('sha256').update(list.join('\n')).digest('hex').slice(0, 12);

/**
 * What one run selects: the private selections omitted here, the files that could run (eligible) and this run's share
 * of them. Explicit file arguments keep their meaning: a request for private-only files may select nothing and pass.
 * A full-suite or shard run that selects nothing is never expected, so CI fails it (emptyFailure).
 */
export function planSelection({ discovered, manifest, archive, argv, platform = process.platform, ci = false }) {
	const omitted = manifest.tests.filter(entry => unavailableInputs(entry, archive).length > 0);
	const skippedModules = new Set(omitted.filter(e => e.test === '*').map(e => e.file));
	const titles = omitted.filter(e => e.test !== '*').map(e => e.test);
	const { shard, rest: requested } = parseShardFlag(argv);
	const files = requested.filter(arg => arg.endsWith('.test.mjs'));
	const weights = defaultShardWeights(platform);
	const eligible = (files.length ? files : discovered).filter(file => !skippedModules.has(file));
	const selected = shard ? partitionShard(eligible, shard.index, shard.total, weights) : eligible;
	const load = list => list.reduce((sum, file) => sum + (weights[file] ?? 1), 0);
	const plan = {
		shard, files, requested, omitted, skippedModules, titles, eligible, selected,
		weightSet: weights === WINDOWS_HEAVY_TEST_WEIGHTS ? 'windows' : 'default',
		discovered: discovered.length, archive: Boolean(archive), ci,
		load: { selected: load(selected), eligible: load(eligible) },
		eligibleDigest: digest(eligible), selectedDigest: digest(selected),
		emptyFailure: null,
	};
	if (!discovered.length) plan.emptyFailure = 'no test files were discovered under test/';
	else if (!files.length && !selected.length) plan.emptyFailure = shard
		? `shard ${shard.index}/${shard.total} selected no test files of ${eligible.length} eligible`
		: `the full suite selected no test files of ${discovered.length} discovered`;
	return plan;
}

// The eligible digest lets a reviewer check both shards started with the same files. Tests check the partition.
export function selectionReceipt(plan) {
	const shard = plan.shard ? `shard ${plan.shard.index}/${plan.shard.total}` : '';
	const scope = plan.files.length ? plural(plan.files.length, 'requested file') + (shard ? ', ' + shard : '') : shard || 'full suite';
	const load = plan.shard ? ` (load ${plan.load.selected} of ${plan.load.eligible}, ${plan.weightSet} weights)` : '';
	return `Test selection: ${scope}; ${plural(plan.discovered, 'test file')} discovered; `
		+ `${plural(plan.omitted.length, 'private selection')} unavailable here (${unavailableParts(plan)}); `
		+ `${plan.eligible.length} eligible, ${plan.selected.length} selected${load}; `
		+ `eligible set ${plan.eligibleDigest}, selection ${plan.selectedDigest}.`;
}

const unavailableParts = plan => `${plural(plan.omitted.length - plan.titles.length, 'whole file')}, `
	+ `${plural(plan.titles.length, 'test')} by name; archive ${plan.archive ? 'set' : 'unset'}`;

// Never interpolate paths or user arguments into GitHub Markdown. The digest identifies the selected set.
export function selectionSummary(plan) {
	const scope = plan.shard ? `shard ${plan.shard.index}/${plan.shard.total}, ${plan.weightSet} weights` : 'no shard';
	return [
		`### Coordinator test selection (${plan.shard ? `shard ${plan.shard.index}/${plan.shard.total}` : plan.files.length ? 'requested files' : 'full suite'})`,
		'',
		'| What | Count |',
		'| --- | --- |',
		`| Mode | ${plan.files.length ? plural(plan.files.length, 'requested file') + ', ' : ''}${scope} |`,
		`| Test files discovered | ${plan.discovered} |`,
		`| Private selections unavailable here | ${plan.omitted.length} (${unavailableParts(plan)}) |`,
		`| Eligible test files | ${plan.eligible.length} (set \`${plan.eligibleDigest}\`) |`,
		`| Selected in this run | ${plan.selected.length} (load ${plan.load.selected} of ${plan.load.eligible}; selection \`${plan.selectedDigest}\`) |`,
		'',
	].join('\n');
}

function appendStepSummary(text, env = process.env) {
	if (!env.GITHUB_STEP_SUMMARY) return;
	try { appendFileSync(env.GITHUB_STEP_SUMMARY, text + '\n'); }
	catch (error) { console.warn(`Could not write the step summary (${error.code ?? 'unknown error'})`); }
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
	const discovered = await discoverTestFiles(root);
	if (!discovered.length) {
		console.error('FAIL test selection: no test files were discovered under test/. An empty run tests nothing, so it cannot pass.');
		appendStepSummary('### Coordinator test selection\n\n**Result: failed.** No test files were discovered under test/.\n');
		process.exit(1);
	}
	for (const entry of manifest.tests) {
		if (!discovered.includes(entry.file) || !entry.inputs?.length || !entry.test) throw Error('Invalid private-input selection: ' + JSON.stringify(entry));
	}
	const plan = planSelection({ discovered, manifest, archive, argv: process.argv.slice(2), ci: isCi() });
	const { omitted, titles, selected, requested, files } = plan;
	const escape = text => text.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
	console.log(`${omitted.length} tests need private fixtures and were not run (${manifestPath}).`);
	for (const entry of omitted) console.log(`SKIP ${entry.file}: ${entry.test}: private input unavailable; set ARENA_PRIVATE_INPUTS to the archive root. Missing: ${unavailableInputs(entry, archive).join(', ')}`);
	console.log(selectionReceipt(plan));
	appendStepSummary(selectionSummary(plan));
	if (plan.emptyFailure) {
		// Fail closed in CI: an empty full-suite or shard run would otherwise pass while testing nothing.
		if (plan.ci) {
			console.error(`FAIL test selection: ${plan.emptyFailure}. An empty run tests nothing, so it cannot pass.`);
			appendStepSummary(`**Result: failed.** ${plan.emptyFailure}; an empty run tests nothing.\n`);
			process.exit(1);
		}
		console.warn(`WARN test selection: ${plan.emptyFailure}; CI fails this run.`);
	}
	if (!selected.length) process.exit(0);
	const args = ['--test', '--test-reporter=tap', '--test-concurrency=4', '--test-timeout=900000'];
	if (titles.length) args.push('--test-skip-pattern', '^(?:' + titles.map(escape).join('|') + ')$');
	args.push(...requested.filter(arg => !files.includes(arg)), ...selected);
	// A session's model override (coordinator/src/default-models.mjs) must not change the defaults tests pin.
	const env = { ...process.env };
	if (recordings) env.ARENA_PRIVATE_INPUTS = recordings;
	delete env.ARENA_CODEX_MODEL;
	delete env.ARENA_CLAUDE_MODEL;
	const child = spawn(process.execPath, args, { cwd: root, stdio: 'inherit', env });
	let finished = false;
	const finish = code => {
		if (finished) return;
		finished = true;
		process.exitCode = code;
		appendStepSummary(`**Result: ${code === 0 ? 'passed' : `failed (exit ${code})`}** for ${plural(selected.length, 'selected file')}.\n`);
	};
	child.on('error', error => { console.error(error); finish(1); });
	child.on('exit', (code, signal) => finish(signal ? 1 : code ?? 1));
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
	await runSuite();
}
