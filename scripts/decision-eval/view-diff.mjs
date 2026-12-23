#!/usr/bin/env node
// Which recorded decisions does a change show differently to the model? No model calls.
//
//   node scripts/decision-eval/view-diff.mjs --base REF [--head REF|CHECKOUT] [--cases <file|dir>]... [--split all]
//       [--provider claude|codex] [--model M] [--effort E] [--recorded DIR] [--json OUT] [--keep-worktrees]
//
// Each build renders every case through its own production code (run.mjs --dry-run, the same render a decision eval
// sends). Then a scripted stand-in for the model replays, through the build's own provider service, the calls models
// made at that moment (read from the decision-eval sample cache, --recorded) and the calls that reach each canned
// reply, and everything it reads is hashed: the wake message as written, every tool result as the provider returns it,
// and what the runner recorded of each call. The two builds are compared byte for byte, with the instructions and tools
// every case shares (the prefix) and the rejections of a fixed set of bad calls. A case where all of these match shows
// the model the bytes it got on the base, so its recorded answers stand: asking again buys nothing. Only the changed
// and not-compared cases need samples: pass the printed --ids to eval.mjs.
//
// Exit 0 every case compared and unchanged; 1 some cases changed or could not be compared (the --ids line lists
// them), or the change touches the decision-eval harness itself (run the whole set); 2 a render or the probe failed, no case rendered, or the builds differ in what they could render; 3 bad
// arguments, no cases or no recorded calls.
//
// Recorded calls are read for the one provider, model and effort compared (default the decision eval's own default):
// a moment with no recorded call on that profile is not compared (exit 1), and a profile with none at all is refused
// (exit 3). The report gives every recorded profile's coverage of the compared moments.
//
// Limits: exit 0 holds for that one profile; a sample on another profile is not covered. A change to what the body does, rather than to what the model reads,
// shows as unchanged here; test it with practice rooms. So does a change that only shows for calls no recorded answer
// made, or in situations none of the recorded moments has. Both builds render with the head's harness
// (coordinator/src/decision-eval), so a harness change itself does not show: a change that touches it never exits 0.
// Default cases: the train set under ARENA_PRIVATE_INPUTS. Default recorded calls: the decision-eval sample cache.

import { spawn } from 'node:child_process';
import { existsSync, readdirSync, readFileSync, statSync } from 'node:fs';
import { mkdtemp, readFile, rm, writeFile } from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import { parseArgs } from 'node:util';
import { HARNESS_ROOT, RUNNER_SCRIPT, removeWorktrees, resolveBuild } from './builds.mjs';
import { compareRenders, viewDiffExitCode, viewDiffText } from '../../coordinator/src/decision-eval/view-diff.mjs';
import { recordedScripts } from '../../coordinator/src/decision-eval/view-probe.mjs';
import { privateInput } from '../../coordinator/scripts/private-inputs.mjs';
import { defaultModel } from '../../coordinator/src/default-models.mjs';

const usage = 'usage: node scripts/decision-eval/view-diff.mjs --base REF [--head REF|CHECKOUT] [--cases <file|dir>]... [--provider claude|codex] [--model M] [--effort E] [--recorded DIR] [--json OUT]';
const DEFAULT_RECORDED = path.join(os.homedir(), '.cache', 'arena-decision-eval');
let args;
try {
		({ values: args } = parseArgs({ options: {
		base: { type: 'string' }, head: { type: 'string', default: HARNESS_ROOT }, cases: { type: 'string', multiple: true }, split: { type: 'string', default: 'all' },
		provider: { type: 'string', default: 'claude' }, model: { type: 'string' }, effort: { type: 'string', default: 'low' },
	recorded: { type: 'string', default: DEFAULT_RECORDED }, json: { type: 'string' }, 'keep-worktrees': { type: 'boolean', default: false }, help: { type: 'boolean', default: false },
	'expect-fixture-sha256': { type: 'string' },
} }));
} catch (error) {
	console.error(`${error.message}\n${usage}`);
	process.exit(3);
}

if (args.help || !args.base) {
	console.log(usage);
	process.exit(args.help ? 0 : 3);
}
if (!['claude', 'codex'].includes(args.provider)) {
	console.error(`--provider must be claude or codex\n${usage}`);
	process.exit(3);
}
if (args.provider === 'codex' && !args.model) {
	console.error('--model is required with --provider codex');
	process.exit(3);
}
// The profile whose recorded calls are replayed: the one run.mjs plays when --model is left out.
if (!args.model) args.model = defaultModel(args.provider);
const profileName = profile => `${profile.provider} ${profile.model} ${profile.effort}`;
const wanted = profileName({ provider: args.provider, model: args.model, effort: args.effort });
// The renders run with each build's coordinator folder as their working directory: a relative path must not move.
const fixtureHash = args['expect-fixture-sha256'];
if (fixtureHash?.startsWith('@')) args['expect-fixture-sha256'] = `@${path.resolve(fixtureHash.slice(1))}`;
if (!args.cases?.length) {
	try { args.cases = [privateInput('coordinator/test/fixtures/decision-eval/train')]; }
	catch (error) {
		console.error(`no --cases given and no default train set: ${error.message}`);
		process.exit(3);
	}
}

/** Every sample row in a decision-eval cache folder (its build folders of <case>-<hash>.jsonl files). */
function cacheRows(root) {
	const rows = [];
	const visit = (folder, depth) => {
		for (const entry of readdirSync(folder, { withFileTypes: true })) {
			const file = path.join(folder, entry.name);
			if (entry.isDirectory() && depth < 2) visit(file, depth + 1);
			else if (entry.isFile() && entry.name.endsWith('.jsonl')) {
				for (const line of readFileSync(file, 'utf8').split('\n')) {
					if (!line.trim()) continue;
					try { rows.push(JSON.parse(line)); } catch { /* a torn last line of a live cache */ }
				}
			}
		}
	};
	visit(root, 0);
	return rows;
}

// Calls one profile made are replayed only for that profile: another model's moves say nothing about this one's.
let recorded, rows;
try {
	if (!statSync(args.recorded).isDirectory()) throw new Error('not a folder');
	rows = cacheRows(args.recorded);
	recorded = recordedScripts(rows.filter(row => profileName(row) === wanted));
} catch (error) {
	console.error(`cannot read recorded calls from ${args.recorded} (${error.message}): pass --recorded <decision-eval cache folder>`);
	process.exit(3);
}
/** Moments with recorded calls, per profile. */
const coverage = new Map();
for (const [name, scripts] of [...new Set(rows.map(profileName))].map(name => [name, recordedScripts(rows.filter(row => profileName(row) === name))])) {
	if (Object.keys(scripts).length) coverage.set(name, new Set(Object.keys(scripts)));
}
const coverageText = ids => [...coverage].map(([name, found]) => [name, ids === null ? found.size : ids.filter(id => found.has(id)).length])
	.sort((a, b) => b[1] - a[1] || a[0].localeCompare(b[0])).slice(0, 8).map(([name, count]) => `${name} ${count}${ids === null ? '' : `/${ids.length}`}`).join(', ');
if (Object.keys(recorded).length === 0) {
	console.error(`no recorded calls for ${wanted} in ${args.recorded}, so nothing after the wake can be compared for it. Recorded moments by profile: ${coverageText(null) || 'none'}. Pick one with --provider/--model/--effort, or pass --recorded <decision-eval cache folder>`);
	process.exit(3);
}

/** Renders every case on one build with run.mjs --dry-run; returns its run JSON. */
async function render(build, scratch, name) {
	const out = path.join(scratch, `${name}.json`);
	const runArgs = [path.join(build.root, RUNNER_SCRIPT), ...args.cases.flatMap(entry => ['--cases', path.resolve(entry)]), '--split', args.split,
		'--provider', args.provider, ...(args.model ? ['--model', args.model] : []), '--effort', args.effort,
		...(args['expect-fixture-sha256'] ? ['--expect-fixture-sha256', args['expect-fixture-sha256']] : []), '--dry-run', '--out', out,
		// One recorded-call file and one work root for both builds: workspace paths reach the model.
		'--recorded-calls', recordedFile, '--root', path.join(scratch, 'work')];
	const code = await new Promise((resolve, reject) => {
		const child = spawn(process.execPath, runArgs, { cwd: path.join(build.root, 'coordinator'), stdio: ['ignore', 'pipe', 'pipe'] });
		children.add(child);
		let errorText = '';
		// run.mjs prints its usage on stdout and its errors on stderr; either may explain a failure.
		child.stdout.on('data', chunk => { errorText += chunk; });
		child.stderr.on('data', chunk => { errorText += chunk; });
		child.on('error', reject);
		child.on('close', status => { children.delete(child); status === 0 ? resolve(0) : reject(new Error(`render on ${name} (${build.commit?.slice(0, 12)}) failed: ${errorText.trim().slice(-1500) || `exit ${status}`}`)); });
	});
	if (code !== 0 || !existsSync(out)) throw new Error(`render on ${name} wrote no result`);
	return JSON.parse(await readFile(out, 'utf8'));
}

const temporary = [];
const children = new Set();
const scratch = await mkdtemp(path.join(os.tmpdir(), 'view-diff-'));
const recordedFile = path.join(scratch, 'recorded-calls.json');
let cleaning = false;
const cleanUp = async () => {
	for (const child of children) child.kill();
	if (!args['keep-worktrees']) await removeWorktrees(temporary);
	await rm(scratch, { recursive: true, force: true });
};
for (const signal of ['SIGINT', 'SIGTERM']) process.on(signal, () => {
	if (cleaning) return;
	cleaning = true;
	cleanUp().finally(() => process.exit(130));
});
let exitCode = 3;
try {
	await writeFile(recordedFile, JSON.stringify(recorded));
	const baseBuild = await resolveBuild(args.base, 'base', { temporary, captureHarness: true });
	const headBuild = await resolveBuild(args.head, 'head', { temporary, captureHarness: true });
	const [base, head] = [await render(baseBuild, scratch, 'base'), await render(headBuild, scratch, 'head')];
	const result = compareRenders(base, head);
	// Both builds render with the head's harness, so a change to the harness itself is invisible here: never a clean answer.
	result.harnessChanged = baseBuild.originalHarness !== headBuild.originalHarness;
	if (args.json) await writeFile(args.json, `${JSON.stringify(result, null, 1)}\n`);
	console.log(viewDiffText(result));
	if (result.harnessChanged) console.log(`the change touches the decision-eval harness, which both builds rendered with, so a change to it does not show here: nothing counts as unchanged; run the whole set, with no --ids`);
	const ids = [...result.unchanged, ...result.changed.map(entry => entry.id), ...result.notCompared.map(entry => entry.id)];
	if (ids.length) console.log(`recorded moments by profile (this run: ${wanted}): ${coverageText(ids)}`);
	exitCode = result.harnessChanged && viewDiffExitCode(result) === 0 ? 1 : viewDiffExitCode(result);
} catch (error) {
	console.error(error.message);
	exitCode = 2;
} finally {
	if (!cleaning) { cleaning = true; await cleanUp(); }
}
process.exit(exitCode);
