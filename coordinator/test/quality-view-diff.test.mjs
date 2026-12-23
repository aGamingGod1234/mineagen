import assert from 'node:assert/strict';
import { execFile } from 'node:child_process';
import path from 'node:path';
import test from 'node:test';
import { fileURLToPath } from 'node:url';
import { compareRenders, viewDiffExitCode, viewDiffText } from '../src/decision-eval/view-diff.mjs';
import { mkdir, mkdtemp, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import * as runner from '../src/decision-eval/runner.mjs';
import * as renderModule from '../src/decision-eval/render.mjs';
import { cannedCall, cannedHistories, loadProduction, probeViews, recordedScripts } from '../src/decision-eval/view-probe.mjs';

const cli = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..', '..', 'scripts', 'decision-eval', 'view-diff.mjs');
const run = (args, env = process.env) => new Promise((resolve) => execFile(process.execPath, [cli, ...args], { timeout: 60_000, env }, (error, stdout, stderr) => resolve({ code: error?.code ?? 0, stdout, stderr })));

const probeOf = (ids, over = {}) => ({ version: 2, error: null, provider: 'claude', model: 'm', effort: 'low', cases: Object.fromEntries(ids.map(id => [id, `w-${id}`])), notCompared: {}, rejections: 'j',
	counts: { samples: ids.length, recordedSequences: ids.length, cannedHistories: 0, normalisedCalls: ids.length, rejectionCalls: 1 }, ...over });
const render = (prefix, renders, renderErrors = [], extra = {}, probe = probeOf(Object.keys(renders))) => ({
	build: { commit: 'a'.repeat(40), dirty: false, prefixSha256: prefix, ...extra },
	config: { provider: 'claude', model: 'm', effort: 'low' },
	renders: Object.fromEntries(Object.entries(renders).map(([id, hash]) => [id, { encodedSha256: hash, encodedBytes: 100 }])),
	summary: { renderErrors },
	...(probe === null ? {} : { viewProbe: probe }),
});

test('identical renders change nothing and need no calls', () => {
	const result = compareRenders(render('p', { a: '1', b: '2' }), render('p', { a: '1', b: '2' }));
	assert.equal(result.prefixChanged, false);
	assert.deepEqual([result.changed.length, result.unchanged], [0, ['a', 'b']]);
	assert.equal(viewDiffExitCode(result), 0);
	assert.match(viewDiffText(result), /0 shown differently, 2 unchanged/);
	assert.doesNotMatch(viewDiffText(result), /--ids/);
});

test('a changed wake lists only that decision for the eval', () => {
	const result = compareRenders(render('p', { a: '1', b: '2', c: '3' }), render('p', { a: '1', b: 'X', c: '3' }));
	assert.deepEqual(result.changed.map(entry => [entry.id, entry.wake]), [['b', true]]);
	assert.equal(viewDiffExitCode(result), 1);
	assert.match(viewDiffText(result), /^--ids b$/m);
	// When the change also touches the harness both builds render with, the other moments were never compared: no selection.
	const touched = viewDiffText({ ...result, harnessChanged: true });
	assert.doesNotMatch(touched, /^--ids/m);
	assert.match(touched, /every decision needs samples: run the whole set, with no --ids/);
});

test('a changed prefix changes every decision and prints no --ids', () => {
	const result = compareRenders(render('p', { a: '1', b: '2' }), render('q', { a: '1', b: '2' }));
	assert.equal(result.prefixChanged, true);
	assert.deepEqual(result.changed.map(entry => [entry.id, entry.wake]), [['a', false], ['b', false]]);
	assert.equal(viewDiffExitCode(result), 1);
	assert.match(viewDiffText(result), /instructions or tools changed/);
	assert.doesNotMatch(viewDiffText(result), /^--ids/m);
	assert.match(viewDiffText(result), /every decision needs samples: run the whole set, with no --ids/);
});

test('a decision rendered on one build only, or a render error, is never reported as unchanged', () => {
	const result = compareRenders(render('p', { a: '1', b: '2' }), render('p', { a: '1' }, [{ caseId: 'b', code: 'NO_WAKE', message: 'x' }]));
	assert.deepEqual(result.onlyOne, [{ id: 'b', base: true, head: false }]);
	assert.deepEqual(result.unchanged, ['a']);
	assert.equal(result.errors[0].build, 'head');
	assert.equal(viewDiffExitCode(result), 2);
	assert.match(viewDiffText(result), /1 rendered on one build only: b \(base\)/);
	assert.match(viewDiffText(result), /1 render errors: head b NO_WAKE/);
});

test('a render without a wake hash counts as not rendered', () => {
	const head = render('p', { a: '1' });
	head.renders.a.encodedSha256 = undefined;
	const result = compareRenders(render('p', { a: '1' }), head);
	assert.deepEqual([result.unchanged.length, result.onlyOne.length], [0, 1]);
	assert.equal(viewDiffExitCode(result), 2);
});

test('no rendered decisions is an error, not a clean result', () => {
	const result = compareRenders(render('p', {}), render('p', {}));
	assert.equal(viewDiffExitCode(result), 2);
	assert.match(viewDiffText(result), /no decisions rendered/);
});

test('the report names uncommitted head changes', () => {
	const result = compareRenders(render('p', { a: '1' }), render('p', { a: '1' }, [], { dirty: true }));
	assert.match(viewDiffText(result), /\(uncommitted changes\)/);
});

test('the CLI exits 3 on bad arguments and 2 on an unknown build', async () => {
	assert.equal((await run([])).code, 3);
	assert.equal((await run(['--base', 'HEAD', '--no-such-flag'])).code, 3);
	assert.equal((await run(['--help'])).code, 0);
	const noCases = await run(['--base', 'HEAD'], { ...process.env, ARENA_PRIVATE_INPUTS: '' });
	assert.equal(noCases.code, 3);
	assert.match(noCases.stderr, /no --cases given and no default train set/);
	const recorded = await mkdtemp(path.join(tmpdir(), 'view-diff-recorded-'));
	try {
		await mkdir(path.join(recorded, 'build'));
		await writeFile(path.join(recorded, 'build', 'a-0.jsonl'), `${JSON.stringify({ caseId: 'a', provider: 'claude', model: 'claude-y', effort: 'low', calls: [{ name: 'observe', args: {} }] })}\n`);
		const unknown = await run(['--base', 'no-such-ref-for-view-diff', '--cases', cli, '--recorded', recorded, '--model', 'claude-y']);
		assert.equal(unknown.code, 2);
		assert.match(unknown.stderr, /neither a checkout nor a commit/);
	} finally { await rm(recorded, { recursive: true, force: true }); }
});

test('what the model reads after its wake, or a rejection, is a change even when the wake is the same', () => {
	const ids = ['a', 'b', 'c'];
	const result = compareRenders(render('p', { a: '1', b: '2', c: '3' }), render('p', { a: '1', b: '2', c: '3' }, [], {}, probeOf(ids, { cases: { a: 'w-a', b: 'other', c: 'w-c' } })));
	assert.deepEqual(result.changed.map(entry => [entry.id, entry.why]), [['b', ['what the model reads after its wake']]]);
	assert.equal(viewDiffExitCode(result), 1);
	assert.match(viewDiffText(result), /^--ids b$/m);
	const rejected = compareRenders(render('p', { a: '1', b: '2' }), render('p', { a: '1', b: '2' }, [], {}, probeOf(['a', 'b'], { rejections: 'k' })));
	assert.equal(rejected.changed.length, 2);
	assert.match(viewDiffText(rejected), /rejection of a bad call reads differently/);
	assert.doesNotMatch(viewDiffText(rejected), /^--ids/m);
	assert.match(viewDiffText(rejected), /run the whole set/);
});

test('a moment the probe could not compare is never unchanged: it exits 1 and goes in --ids', () => {
	const head = probeOf(['a'], { notCompared: { b: 'no recorded calls at this moment' } });
	const result = compareRenders(render('p', { a: '1', b: '2' }, [], {}, probeOf(['a'], { notCompared: { b: 'no recorded calls at this moment' } })), render('p', { a: '1', b: '2' }, [], {}, head));
	assert.deepEqual([result.unchanged, result.notCompared], [['a'], [{ id: 'b', reason: 'no recorded calls at this moment' }]]);
	assert.equal(viewDiffExitCode(result), 1);
	assert.match(viewDiffText(result), /not compared, so they need samples: 1 no recorded calls at this moment/);
	assert.match(viewDiffText(result), /^--ids b$/m);
	// A case one probe hashed and the other skipped is not compared either.
	const missing = compareRenders(render('p', { a: '1' }), render('p', { a: '1' }, [], {}, probeOf([], {})));
	assert.deepEqual([missing.unchanged, missing.notCompared.map(entry => entry.reason), viewDiffExitCode(missing)], [[], ['not probed'], 1]);
});

test('an unchanged report names the one profile it covers', () => {
	const text = viewDiffText(compareRenders(render('p', { a: '1' }), render('p', { a: '1' })));
	assert.match(text, /byte-identical for claude m at low effort/);
	assert.match(text, /Not compared: other providers, models or efforts/);
});

test('a missing or failed probe leaves nothing unchanged and exits 2', () => {
	for (const probe of [null, { version: 2, error: 'no recorded calls were given' }]) {
		const result = compareRenders(render('p', { a: '1' }), render('p', { a: '1' }, [], {}, probe));
		assert.deepEqual([result.unchanged.length, result.notCompared.map(entry => entry.id)], [0, ['a']]);
		assert.equal(viewDiffExitCode(result), 2);
		assert.match(viewDiffText(result), /nothing after the wake was compared .*no decision counts as unchanged/);
	}
	const versions = compareRenders(render('p', { a: '1' }), render('p', { a: '1' }, [], {}, probeOf(['a'], { version: 3 })));
	assert.equal(viewDiffExitCode(versions), 2);
});

test('a missing prefix hash or a different render config is an error, not a match', () => {
	const result = compareRenders(render(undefined, { a: '1' }), render(undefined, { a: '1' }));
	assert.equal(viewDiffExitCode(result), 2);
	assert.ok(result.errors.some(error => error.code === 'NO_PREFIX'));
	const head = render('p', { a: '1' });
	head.config.model = 'other';
	assert.ok(compareRenders(render('p', { a: '1' }), head).errors.some(error => error.code === 'CONFIG_DIFFERS'));
});

test('the CLI refuses codex without a model, and a missing or empty recorded-call folder, before rendering', async () => {
	const codex = await run(['--base', 'HEAD', '--cases', cli, '--provider', 'codex']);
	assert.equal(codex.code, 3);
	assert.match(codex.stderr, /--model is required with --provider codex/);
	const root = await mkdtemp(path.join(tmpdir(), 'view-diff-recorded-'));
	try {
		const missing = await run(['--base', 'HEAD', '--cases', cli, '--recorded', path.join(root, 'absent')]);
		assert.equal(missing.code, 3);
		assert.match(missing.stderr, /cannot read recorded calls/);
		const empty = await run(['--base', 'HEAD', '--cases', cli, '--recorded', root]);
		assert.equal(empty.code, 3);
		assert.match(empty.stderr, /no recorded calls for claude/);
		// Rows from another profile do not stand in for this one: the run is refused, naming the profiles that have rows.
		await mkdir(path.join(root, 'build'));
		await writeFile(path.join(root, 'build', 'a-1.jsonl'), `${JSON.stringify({ caseId: 'a', provider: 'codex', model: 'gpt-x', effort: 'low', calls: [{ name: 'observe', args: {} }] })}\n`);
		const other = await run(['--base', 'HEAD', '--cases', cli, '--recorded', root, '--model', 'claude-y']);
		assert.equal(other.code, 3);
		assert.match(other.stderr, /no recorded calls for claude claude-y low .*codex gpt-x low 1/);
	} finally { await rm(root, { recursive: true, force: true }); }
});

test('recorded scripts: distinct sequences per moment, most frequent first, probe-mode rows skipped', () => {
	const call = (name, args = {}) => ({ name, args, normalized: null });
	const scripts = recordedScripts([
		{ caseId: 'a', calls: [call('act', { actionType: 'x' })] },
		{ caseId: 'a', calls: [call('observe'), call('act', { actionType: 'y' })] },
		{ caseId: 'a', calls: [call('observe'), call('act', { actionType: 'y' })] },
		{ caseId: 'a', calls: [{ ...call('observe'), probe: true }] },
		{ caseId: 'b', calls: [] },
		{ calls: [call('act')] },
	]);
	assert.deepEqual(Object.keys(scripts), ['a']);
	assert.deepEqual(scripts.a.map(entry => [entry.count, entry.calls.map(c => c.name)]), [[2, ['observe', 'act']], [1, ['act']]]);
});

test('canned histories walk every choice of every step, and name the call that reaches each', () => {
	const choice = (actionType) => ({ when: { all: [{ firstAction: [actionType] }] }, result: {} });
	assert.deepEqual(cannedHistories([]), []);
	const histories = cannedHistories([{ canned: [choice('a'), choice('b')] }, { canned: [choice('c'), choice('d')] }]);
	assert.deepEqual(histories.map(history => history.map(call => call.args.actionType)), [['a', 'c'], ['a', 'd'], ['b', 'c'], ['b', 'd']]);
	assert.equal(cannedHistories([{ canned: [choice('a'), choice('b')] }, { canned: [choice('c'), choice('d')] }], 3), null);
	assert.deepEqual(cannedCall({ recorded: { command: { actionType: 'mine_block', arguments: { x: 1 } } }, when: {} }), { name: 'act', args: { actionType: 'mine_block', arguments: { x: 1 } } });
	assert.deepEqual(cannedCall({ when: { tool: 'capabilities' } }), { name: 'capabilities', args: {} });
	assert.deepEqual(cannedCall({ when: { all: [{ tool: { in: ['observe', 'inspect'] } }] } }), { name: 'observe', args: {} });
	assert.equal(cannedCall({ when: { none: true } }), null);
});

// The controls the coverage rests on: the real probe drives the production Claude and Codex services through the
// decision-eval runner. Probing the same build twice must match; a change to a canned reply, to a recorded call or to
// the normaliser must not.
for (const provider of ['claude', 'codex']) {
	test(`control (${provider}): the wire probe is repeatable and sees replies, recorded calls and the normaliser`, async () => {
		const breakLog = { actionType: 'break_block', arguments: { x: 1, y: 2, z: 3, expectedBlockId: 'minecraft:oak_log' } };
		const stepCase = (reasonCode) => ({ id: 'step', steps: [{ canned: [{ when: { all: [{ firstAction: ['break_block'] }] }, recorded: { command: breakLog },
			result: { state: 'FAILED', reasonCode, actionType: 'break_block' } }] }] });
		const cases = (reasonCode = 'NO_LINE_OF_SIGHT') => [stepCase(reasonCode), { id: 'plain' }];
		const renders = new Map([['step', { input: 'Minecraft event\n{"event":"tick"}', recoverySummary: null }], ['plain', { input: 'Minecraft event\n{}', recoverySummary: null }]]);
		const recorded = (args = { x: 4 }) => ({ step: [{ calls: [{ name: 'act', args: breakLog }], count: 1 }], plain: [{ calls: [{ name: 'no_such_tool', args: {} }, { name: 'act', args: { actionType: 'navigate_to', arguments: args } }], count: 1 }] });
		const root = await mkdtemp(path.join(tmpdir(), 'view-probe-wire-'));
		const probe = (options = {}) => probeViews(options.cases ?? cases(), renders, { provider, model: provider === 'codex' ? 'gpt-6.1-sol' : 'claude-opus-5-5', runner, render: renderModule,
			recorded: options.recorded ?? recorded(), root: path.join(root, 'work'), load: options.load });
		const asRun = (result) => ({ build: { commit: 'a'.repeat(40), prefixSha256: 'p' }, config: {}, renders: { step: { encodedSha256: 's' }, plain: { encodedSha256: 'q' } }, summary: {}, viewProbe: result });
		try {
			const first = await probe();
			assert.equal(first.error, null);
			assert.deepEqual([first.counts.samples, first.counts.cannedHistories, first.notCompared], [3, 1, {}]);
			const again = compareRenders(asRun(first), asRun(await probe()));
			assert.deepEqual([viewDiffExitCode(again), again.unchanged], [0, ['plain', 'step']]);
			const reply = compareRenders(asRun(first), asRun(await probe({ cases: cases('TARGET_MOVED') })));
			assert.deepEqual(reply.changed.map(entry => entry.id), ['step']);
			const call = compareRenders(asRun(first), asRun(await probe({ recorded: recorded({ x: 5 }) })));
			assert.deepEqual(call.changed.map(entry => entry.id), ['plain']);
			const rejectNavigate = async () => {
				const { production } = await loadProduction();
				return { production: { ...production, normalizeMinecraftToolCall: (name, args) => {
					if (args?.actionType === 'navigate_to') throw new Error('navigate_to is retired');
					return production.normalizeMinecraftToolCall(name, args);
				} }, error: null };
			};
			const normaliser = compareRenders(asRun(first), asRun(await probe({ load: rejectNavigate })));
			assert.ok(normaliser.changed.some(entry => entry.id === 'plain'));
			assert.equal(viewDiffExitCode(normaliser), 1);
			// What the model's process is started with is read too: the CLI arguments and the tool server's first reply
			// (Claude), the app-server arguments (Codex).
			const transcripts = new Map();
			await probeViews(cases(), renders, { provider, model: provider === 'codex' ? 'gpt-6.1-sol' : 'claude-opus-5-5', runner, render: renderModule, recorded: recorded(), root: path.join(root, 'work'), transcripts });
			const text = transcripts.get('plain').join('\n');
			if (provider === 'claude') {
				assert.match(text, /launch\0.*"--tools",""/);
				assert.match(text, /initialize\0.*"serverInfo"/);
			} else assert.match(text, /^launch\0.*features\.shell_tool=false/m);
			// The whole launch the build resolves is read, so an argument added outside buildCodexArgs (such as the
			// longer exec yield behind a switch) is a change too.
			const launchEdit = (edit) => async () => {
				const { production } = await loadProduction();
				return { production: { ...production, resolveCodexLaunch: (config, dependencies) => { const resolved = production.resolveCodexLaunch(config, dependencies); return { ...resolved, args: edit(resolved.args) }; } }, error: null };
			};
			for (const edit of [(args) => args.filter((arg) => arg !== 'features.shell_tool=false'), (args) => [...args, '-c', 'features.code_mode.default_exec_yield_time_ms=1860000']]) {
				const launch = compareRenders(asRun(first), asRun(await probe({ load: launchEdit(edit) })));
				assert.deepEqual(launch.changed.map(entry => entry.id), provider === 'codex' ? ['plain', 'step'] : []);
			}
			const none = await probe({ recorded: {} });
			assert.deepEqual(none.notCompared, { step: 'no recorded calls at this moment', plain: 'no recorded calls at this moment' });
			assert.match((await probeViews(cases(), renders, { provider, runner, render: renderModule })).error, /no recorded calls were given/);
		} finally { await rm(root, { recursive: true, force: true }); }
	});
}

test('historical builds compare the original harness before the runner is copied in', async () => {
	const { git, harnessDigest, removeWorktrees, resolveBuild, RUNNER_SCRIPT } = await import('../../scripts/decision-eval/builds.mjs');
	const root = await mkdtemp(path.join(tmpdir(), 'view-diff-history-'));
	const temporary = [];
	const options = { harnessRoot: root, temporary, captureHarness: true };
	try {
		await git(root, 'init', '--quiet');
		await mkdir(path.join(root, 'coordinator', 'node_modules'), { recursive: true });
		await mkdir(path.dirname(path.join(root, RUNNER_SCRIPT)), { recursive: true });
		await writeFile(path.join(root, 'coordinator', 'package-lock.json'), '{}');
		await writeFile(path.join(root, RUNNER_SCRIPT), '// original');
		await git(root, 'add', '.');
		await git(root, '-c', 'user.name=Fixture', '-c', 'user.email=fixture@example.invalid', 'commit', '--quiet', '-m', 'Original runner');
		const original = await harnessDigest(root);
		await writeFile(path.join(root, RUNNER_SCRIPT), '// overlay');
		const historical = await resolveBuild('HEAD', 'history', options);
		const checkout = await resolveBuild(root, 'checkout', options);
		assert.equal(historical.originalHarness, original);
		assert.notEqual(historical.originalHarness, checkout.originalHarness);
		assert.equal(await harnessDigest(historical.root), checkout.originalHarness);
	} finally {
		await removeWorktrees(temporary, { harnessRoot: root });
		await rm(root, { recursive: true, force: true });
	}
});
