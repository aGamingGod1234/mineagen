#!/usr/bin/env node
// Classifies changed files for CI so unchanged layers skip redundant jobs without dropping coverage.
// Fails open (runs everything) on empty/unreadable diffs, unknown events, or unrecognized paths.
import { execFileSync } from 'node:child_process';
import { appendFileSync, readFileSync } from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { parseArgs } from 'node:util';

const ZERO_SHA = /^0+$/;
const ALL_TARGETS = Object.freeze(['26.1', '26.2', '26.3', '26.4']);

// Must stay in sync with coordinatorRuntimeIncludes / coordinatorRuntimeExcludes in build.gradle.
export const COORDINATOR_RUNTIME_INCLUDES = Object.freeze([
	'package.json',
	'package-lock.json',
	'config/**',
	'src/**',
	'scripts/read-decisions.mjs',
]);

export const COORDINATOR_RUNTIME_EXCLUDES = Object.freeze([
	'**/__pycache__/**',
	'**/*.pyc',
	'config/headless-provider-matrix.json',
	'src/benchmark/**',
	'src/decision-eval/**',
	'src/headless-matrix.mjs',
	'src/headless-world.mjs',
	'src/headless-world-spawn.mjs',
	'src/intervention-audit.mjs',
]);

function matchesGlob(file, pattern) {
	const regex = pattern.replace(/\*\*\/|\*\*|\*|[.+^${}()|[\]\\]/g, (token) => {
		if (token === '**/') return '(?:.+/)?';
		if (token === '**') return '.*';
		if (token === '*') return '[^/]*';
		return `\\${token}`;
	});
	return new RegExp(`^${regex}$`).test(file);
}

// Read by people and agents only: no build, package or test opens them.
const ROOT_DOCS = new Set([
	'AGENTS.md',
	'ARCHITECTURE.md',
	'CLAUDE.md',
	'CONTRIBUTING.md',
	'DESIGN.md',
	'DEVELOPMENT.md',
	'PRODUCT.md',
	'README.md',
	'SECURITY.md',
]);

export function isDocOnly(file) {
	if (file.startsWith('docs/')) return !file.startsWith('docs/distribution/');
	return file.startsWith('evals/') || file.startsWith('ops/') || ROOT_DOCS.has(file)
		|| file === '.github/pull_request_template.md';
}

export function isCoordinatorRuntimeFile(file) {
	if (!file.startsWith('coordinator/')) return false;
	const rel = file.slice('coordinator/'.length);
	if (!COORDINATOR_RUNTIME_INCLUDES.some((pattern) => matchesGlob(rel, pattern))) return false;
	return !COORDINATOR_RUNTIME_EXCLUDES.some((pattern) => matchesGlob(rel, pattern));
}

const JAVA_ROOT_FILES = new Set([
	'build.gradle',
	'settings.gradle',
	'gradle.properties',
	'gradle.lockfile',
	'gradlew',
	'gradlew.bat',
]);

const JAVA_SCRIPT_FILES = new Set([
	'scripts/check-mixin-targets.py',
	'scripts/fetch-libs.sh',
	'scripts/live-server.py',
	'scripts/owned-live-server.py',
	'scripts/side-by-side.py',
	'scripts/test-door-close.py',
	'scripts/prepare-server-template.mjs',
]);

const WORKFLOW_FULL_FILES = new Set([
	'.github/workflows/coordinator.yml',
	'.github/workflows/reliability.yml',
	'.github/workflows/release.yml',
	'scripts/ci-changes.mjs',
	'scripts/gradle-cache-key.mjs',
	'scripts/tests/ci-changes.test.mjs',
	'scripts/tests/public-export.test.mjs',
]);

const GATE_AND_JS_SCRIPT_FILES = new Set([
	'.github/workflows/pr-metadata-gate.yml',
	'scripts/check-public-tree.mjs',
	'scripts/pull-request-text.mjs',
	'scripts/public-tree-exemptions.json',
	'scripts/doctor.mjs',
	'scripts/loot-yield.mjs',
	'scripts/generate-agent-skins.mjs',
]);

const PACKAGING_SENSITIVE_COORD = new Set([
	'coordinator/package.json',
	'coordinator/package-lock.json',
	'coordinator/config/dynamic-agents.json',
	'coordinator/src/dynamic-main.mjs',
	'coordinator/src/job-gate.mjs',
	'coordinator/src/posix-process-group.mjs',
	'coordinator/src/posix-process-wrapper.mjs',
]);

// Non-Java repo files directly read by verifyCore (GoalCandidateExtractionVerification, WatchVerification).
const JAVA_VERIFICATION_EXTERNAL_FILES = new Set([
	'coordinator/test/fixtures/reflex-danger-rows.jsonl',
	'scripts/quality/ladder.json',
	'scripts/quality/test-progress-live.mjs',
	'scripts/run-headless-provider-matrix.mjs',
]);

const WIN_COORD_SENSITIVE_PATTERNS = [
	/^coordinator\/package(?:-lock)?\.json$/,
	/^coordinator\/scripts\//,
	/^coordinator\/src\/(?:child-process-lifecycle|owned-windows-job|owned-job-|windows|posix-process|dynamic-main|codex-|claude-|voice|local-speech|provider-|agent-workspace|notebook-|boat-|auth|experience-store)/,
	/^coordinator\/src\/benchmark\/windows/,
	/^coordinator\/test\/.*(?:win|process|lifecycle|job|voice|speech|workspace|codex|claude|boat|path|file|auth|notebook|fixture-servers|public-tree|rough-)/i,
	/^coordinator\/.*\.ps1$/,
];

// Java that decides how the body plays or what the screen shows, and Java tests. None of it installs, packages or starts
// anything on Windows, so a pull request leaves the Windows package job to main. Any other Java path keeps it.
const JAVA_WITHOUT_WINDOWS_PACKAGING = [
	/^src\/(?:main|client)\/java\/dev\/agaminggod\/mineagen\/(?:(?:server\/(?:runtime|perception|watch)|client|control|pov|risk|world|agent)\/|server\/Switches\.java$)/,
	/^(?:src|voice-addon\/src)\/test\//,
];

const STRATEGY_GUIDE =
	'coordinator/config/minecraft-agent/.codex/skills/minecraft-control/references/strategy-guide.md';

export function classifyChanges(files, { event = 'push', draft = false } = {}) {
	const isPr = event === 'pull_request';
	const isPush = event === 'push';

	const fullResult = (reason) => ({
		code: true,
		run_node_tests: true,
		run_java_core: isPr && draft,
		run_java_targets: !(isPr && draft),
		mc_matrix: JSON.stringify(ALL_TARGETS),
		run_python_script_tests: true,
		win_coord: true,
		win_pkg: true,
		win_all_targets: true,
		reason,
	});

	if (!isPr && !isPush) return fullResult(`full (event=${event})`);
	if (!Array.isArray(files) || files.length === 0) return fullResult('full (empty diff)');

	const normalized = files.map((file) => file.trim().replaceAll('\\', '/')).filter(Boolean);
	if (normalized.length === 0) return fullResult('full (empty diff)');
	if (normalized.every(isDocOnly)) {
		return {
			code: false,
			run_node_tests: false,
			run_java_core: false,
			run_java_targets: false,
			// Keep mc_matrix non-empty so Actions matrix validation never rejects a skipped job.
			mc_matrix: JSON.stringify(['26.3']),
			run_python_script_tests: false,
			win_coord: false,
			win_pkg: false,
			win_all_targets: false,
			reason: 'docs-only',
		};
	}

	let javaAll = false;
	let java263 = false;
	let javaCore = false;
	let coordRuntime = false;
	let coordFiles = false;
	let coordWinSensitive = false;
	let packaging = false;
	let nodeTests = false;
	let pythonScriptTests = false;
	let full = false;
	let fullFile = null;

	for (const file of normalized) {
		if (isDocOnly(file)) continue;
		if (WORKFLOW_FULL_FILES.has(file)) {
			full = true;
			fullFile = file;
			break;
		}
		if (file === STRATEGY_GUIDE) {
			javaAll = true;
			java263 = true;
			javaCore = true;
			coordRuntime = true;
			coordFiles = true;
			nodeTests = true;
			packaging = true;
			pythonScriptTests = true;
			continue;
		}
		if (
			file.startsWith('src/')
			|| file.startsWith('voice-addon/')
			|| file.startsWith('gradle/')
			|| file.startsWith('libs/')
			|| file.startsWith('server-template/')
			|| JAVA_ROOT_FILES.has(file)
			|| JAVA_SCRIPT_FILES.has(file)
			|| /^scripts\/test_mixin_.*\.py$/.test(file)
			|| /^scripts\/tests\/test_.*\.py$/.test(file)
		) {
			javaAll = true;
			java263 = true;
			javaCore = true;
			pythonScriptTests = true;
			// coordinator/test inspects Java sources, Switches.java, wire schemas, and gradle.properties.
			nodeTests = true;
			if (!isPr || !JAVA_WITHOUT_WINDOWS_PACKAGING.some((pattern) => pattern.test(file))) packaging = true;
			continue;
		}
		if (file.startsWith('docs/distribution/')) {
			packaging = true;
			continue;
		}
		if (file === 'LICENSE') {
			java263 = true;
			packaging = true;
			continue;
		}
		if (JAVA_VERIFICATION_EXTERNAL_FILES.has(file)) {
			javaCore = true;
			java263 = true;
			nodeTests = true;
			coordFiles = true;
			if (file.endsWith('.ps1')) {
				packaging = true;
				coordWinSensitive = true;
			}
			continue;
		}
		if (file.startsWith('scripts/') && file.endsWith('.ps1')) {
			packaging = true;
			// Several coordinator tests parse and invoke PowerShell scripts on Linux and Windows.
			nodeTests = true;
			coordFiles = true;
			coordWinSensitive = true;
			continue;
		}
		if (file === 'coordinator/fixtures/voice-worker-cross-runtime-fixture.mjs') {
			java263 = true;
			nodeTests = true;
			coordFiles = true;
			coordWinSensitive = true;
			continue;
		}
		if (file.startsWith('coordinator/src/switches/')) {
			// The mod's jar carries these files too, and Switches.java reads them.
			java263 = true;
		}
		if (isCoordinatorRuntimeFile(file)) {
			coordRuntime = true;
			coordFiles = true;
			javaCore = true;
			nodeTests = true;
			if (PACKAGING_SENSITIVE_COORD.has(file)) {
				packaging = true;
			}
			if (file.startsWith('coordinator/src/voice/')) {
				// :voice-addon:verifyVoiceAddon runs coordinator/fixtures/voice-worker-cross-runtime-fixture.mjs,
				// which imports coordinator/src/voice/*.mjs directly.
				java263 = true;
				packaging = true;
			}
			if (file === 'coordinator/src/owned-windows-job.ps1') {
				// scripts/tests/test_live_server_process_tree_cleanup.py inspects this wrapper on 26.3.
				java263 = true;
				pythonScriptTests = true;
			}
			if (WIN_COORD_SENSITIVE_PATTERNS.some((pattern) => pattern.test(file))) {
				coordWinSensitive = true;
			}
			continue;
		}
		if (
			file.startsWith('coordinator/')
			|| file.startsWith('scripts/quality/')
			|| file.startsWith('scripts/decision-eval/')
			|| file.startsWith('scripts/hooks/')
			|| (file.startsWith('scripts/tests/') && file.endsWith('.test.mjs'))
			|| GATE_AND_JS_SCRIPT_FILES.has(file)
		) {
			nodeTests = true;
			coordFiles = true;
			if (
				file.endsWith('.ps1')
				|| /^scripts\/(?:check-public-tree|prepare-server-template|doctor)\.mjs$/.test(file)
				|| file.startsWith('scripts/hooks/')
				|| (file.startsWith('scripts/tests/') && file.endsWith('.test.mjs'))
				|| /^scripts\/quality\/(?:room-batch|fixture-servers|boat-pool|lib\/(?:fixture-play|windows|signin-health))/.test(file)
				|| WIN_COORD_SENSITIVE_PATTERNS.some((pattern) => pattern.test(file))
			) {
				coordWinSensitive = true;
			}
			continue;
		}
		// Unrecognized path: fail open so a new top-level file is never skipped silently.
		full = true;
		fullFile = file;
		break;
	}

	if (full) return fullResult(`full (${fullFile})`);

	const runJavaTargets = isPr && draft
		? false
		: (javaAll || java263 || (!isPr && coordRuntime));
	const runJavaCore = isPr && draft
		? (javaCore || java263 || javaAll || coordRuntime)
		: (!runJavaTargets && (javaCore || coordRuntime));
	const targets = javaAll ? ALL_TARGETS : ['26.3'];

	const winCoord = isPr ? coordWinSensitive : coordFiles;
	const winPkg = isPr ? packaging : (packaging || coordRuntime);
	const winAllTargets = javaAll || packaging;

	const labels = [];
	if (javaAll) labels.push('java');
	else if (java263) labels.push('java-26.3');
	if (coordRuntime) labels.push('coord-runtime');
	else if (coordFiles) labels.push('coord-non-runtime');
	if (packaging && !javaAll && !coordRuntime) labels.push('packaging');
	if (isPr && draft) labels.push('draft');

	return {
		code: true,
		run_node_tests: nodeTests,
		run_java_core: runJavaCore,
		run_java_targets: runJavaTargets,
		mc_matrix: JSON.stringify(targets),
		run_python_script_tests: pythonScriptTests,
		win_coord: winCoord,
		win_pkg: winPkg,
		win_all_targets: winAllTargets,
		reason: labels.join('+') || 'scoped',
	};
}

function gitOutput(args, cwd) {
	return execFileSync('git', ['-c', 'core.quotepath=off', ...args], {
		cwd,
		encoding: 'utf8',
		stdio: ['ignore', 'pipe', 'ignore'],
	}).trim();
}

function commitExists(ref, cwd) {
	if (!ref || ZERO_SHA.test(ref)) return false;
	try {
		execFileSync('git', ['cat-file', '-e', `${ref}^{commit}`], { cwd, stdio: 'ignore' });
		return true;
	} catch {
		return false;
	}
}

export function detectChangedFiles({ event, base, cwd = process.cwd() } = {}) {
	try {
		if (event === 'pull_request') {
			// Require both parents so we only trust GitHub's synthetic PR merge commit (base..head).
			if (commitExists('HEAD^1', cwd) && commitExists('HEAD^2', cwd)) {
				const diff = gitOutput(['diff', '--name-only', '--no-renames', 'HEAD^1', 'HEAD'], cwd);
				return diff ? diff.split(/\r?\n/).filter(Boolean) : null;
			}
			return null;
		}
		if (event === 'push') {
			// Never fall back to HEAD^1 when the pre-push base SHA is missing from a shallow checkout
			// (multi-commit push or force-push) or all-zeros (new branch): fail open instead.
			if (!base || ZERO_SHA.test(base) || !commitExists(base, cwd)) return null;
			const diff = gitOutput(['diff', '--name-only', '--no-renames', base, 'HEAD'], cwd);
			return diff ? diff.split(/\r?\n/).filter(Boolean) : null;
		}
		return null;
	} catch {
		return null;
	}
}

function main() {
	const { values } = parseArgs({
		options: {
			event: { type: 'string', default: process.env.GITHUB_EVENT_NAME ?? 'push' },
			draft: { type: 'string', default: 'false' },
			base: { type: 'string', default: '' },
			target: { type: 'string', default: '' },
			'github-output': { type: 'string', default: '' },
			'files-stdin': { type: 'boolean', default: false },
		},
	});
	const draft = values.draft === 'true';
	const files = values['files-stdin']
		? readFileSync(0, 'utf8').split(/\r?\n/).filter(Boolean)
		: detectChangedFiles({ event: values.event, base: values.base });
	const result = files === null
		? classifyChanges([], { event: values.event, draft })
		: classifyChanges(files, { event: values.event, draft });

	// For a job that serves one Minecraft version: whether this diff needs it.
	if (values.target) result.run_target = result.run_java_targets && JSON.parse(result.mc_matrix).includes(values.target);

	const lines = Object.entries(result).map(([key, value]) => `${key}=${value}`);
	console.log(`Changed files: ${files === null ? '(unavailable; fail-open)' : files.length}`);
	for (const line of lines) console.log(line);
	if (values['github-output']) {
		appendFileSync(values['github-output'], `${lines.join('\n')}\n`, 'utf8');
	}
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
	main();
}
