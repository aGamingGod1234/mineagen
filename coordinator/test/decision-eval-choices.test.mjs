import assert from 'node:assert/strict';
import { mkdir, mkdtemp, readFile, rm, writeFile } from 'node:fs/promises';
import { setTimeout as delay } from 'node:timers/promises';
import os from 'node:os';
import path from 'node:path';
import test from 'node:test';

import { validateCase } from '../src/decision-eval/schema.mjs';
import { createJudge } from '../src/decision-eval/judge.mjs';
import { choiceTask, choiceVerdict, combineLabels, fisherTwoSided, summarizeChoices } from '../src/decision-eval/choices.mjs';
import { scoreChoices } from '../../scripts/decision-eval/choices.mjs';
import { CREEPER, synthCase } from './fixtures/decision-eval-synth.mjs';

const OPTIONS = [
	{ id: 'retreat_cover', says: 'back off or wall off', ok: true },
	{ id: 'fight', says: 'fight it', ok: true },
	{ id: 'ignore', says: 'carry on with the current work', ok: false },
];
const choiceCase = (id = 'choice-01', extra = {}) => synthCase({ id, expect: { choices: { skill: 'fighting', selection: 'trigger', options: OPTIONS, ...extra } } });
const flee = { name: 'act', args: { actionType: 'flee_from', arguments: { targetId: CREEPER, distance: 16, timeoutMs: 8000 } } };
const mine = { name: 'act', args: { actionType: 'break_block', arguments: { x: 1, y: 63, z: 0 } } };
const observe = { name: 'observe', args: {} };

// A fake classifier: labels each answer by its first call, and records the prompts it was given.
function fakeClassifier(prompts = []) {
	return async ({ prompt, provider, model, schema }) => {
		prompts.push({ prompt, provider, model, schema });
		const answers = JSON.parse(prompt.slice(prompt.indexOf('ANSWERS_JSON') + 'ANSWERS_JSON'.length));
		const label = a => (a.calls.length === 0 ? 'ignore' : a.calls[0].tool === 'observe' ? 'read_only' : a.calls[0].args?.actionType === 'flee_from' ? 'retreat_cover' : 'ignore');
		return { text: JSON.stringify({ labels: answers.map(a => ({ id: a.id, label: label(a), rationale: 'r' })) }), costUsd: 0.01 };
	};
}

test('a case may carry a menu with several acceptable choices, and the menu is checked', () => {
	assert.equal(validateCase(choiceCase()).expect.choices.options.length, 3);
	assert.throws(() => validateCase(choiceCase('c', { options: OPTIONS.map(o => ({ ...o, ok: false })) })), /at least one acceptable/);
	assert.throws(() => validateCase(choiceCase('c', { options: [...OPTIONS, { id: 'unlisted', says: 'x', ok: false }] })), /other than read_only and unlisted/);
	assert.throws(() => validateCase(choiceCase('c', { skill: 'dancing' })), /skill/);
	assert.throws(() => validateCase(choiceCase('c', { selection: 'random' })), /selection/);
	assert.throws(() => validateCase(choiceCase('c', { options: [OPTIONS[0]] })), /2 to 8 options/);
	assert.throws(() => validateCase(synthCase({ id: 'none', expect: {} })), /predicates, a judge rubric, or choices/);
});

test('any acceptable option is good, a listed unacceptable one is wrong, reads and unlisted answers are style', () => {
	const c = choiceCase();
	assert.equal(choiceVerdict(c, 'fight'), 'good');
	assert.equal(choiceVerdict(c, 'retreat_cover'), 'good');
	assert.equal(choiceVerdict(c, 'ignore'), 'wrong');
	assert.equal(choiceVerdict(c, 'read_only'), 'read_first');
	assert.equal(choiceVerdict(c, 'unlisted'), 'unlisted');
	assert.throws(() => choiceVerdict(c, 'dance'), /not an option/);
	assert.deepEqual(combineLabels(c, [{ label: 'fight' }, { label: 'fight' }]), { label: 'fight', verdict: 'good', agree: true });
	assert.equal(combineLabels(c, [{ label: 'fight' }, { label: 'ignore' }]).verdict, 'unsure');
	assert.equal(combineLabels(c, [{ label: 'fight' }, null]).verdict, 'unlabelled');
});

test('the classifier is blind: no acceptable flags and no model name reach it, and its cache ignores the flags', async () => {
	const dir = await mkdtemp(path.join(os.tmpdir(), 'de-choices-'));
	try {
		const prompts = [];
		const judge = createJudge({ playerProvider: 'codex', overrides: { provider: 'claude', model: 'claude-opus-5-5', effort: 'medium', allowSameFamily: true }, task: choiceTask(), invoke: fakeClassifier(prompts), cacheFile: path.join(dir, 'cache.jsonl') });
		const c = choiceCase();
		const rows = await judge(c, [{ caseId: c.id, sample: 0, provider: 'claude', model: 'claude-opus-5-5', calls: [flee] }, { caseId: c.id, sample: 0, provider: 'codex', calls: [observe] }]);
		assert.deepEqual(rows.map(r => r.label), ['retreat_cover', 'read_only']);
		assert.equal(prompts.length, 1);
		assert.ok(!/"ok"|claude|opus|codex|gpt/i.test(prompts[0].prompt), 'no acceptable flags or model identity in the prompt');
		assert.ok(prompts[0].prompt.includes('back off or wall off'));
		assert.deepEqual(prompts[0].schema.properties.labels.items.properties.label.enum, ['retreat_cover', 'fight', 'ignore', 'read_only', 'unlisted']);
		// Flipping which options are acceptable does not change what the classifier is asked, so the cache answers.
		const flipped = choiceCase(); flipped.expect.choices.options = OPTIONS.map(o => ({ ...o, ok: !o.ok || o.id === 'fight' }));
		const again = createJudge({ playerProvider: 'codex', overrides: { provider: 'claude', model: 'claude-opus-5-5', effort: 'medium', allowSameFamily: true }, task: choiceTask(), invoke: fakeClassifier(prompts), cacheFile: path.join(dir, 'cache.jsonl') });
		await again(flipped, [{ caseId: c.id, sample: 0, calls: [flee] }]);
		assert.equal(prompts.length, 1);
		assert.equal(again.ledger.cacheHits, 1);
	} finally { await rm(dir, { recursive: true, force: true }); }
});

test('summaries give error rate and style per skill, two-sided Fisher with Holm, and mark thin skills', () => {
	const fight = choiceCase('f'), gather = choiceCase('g', { skill: 'gathering' });
	const rows = [];
	for (let i = 0; i < 25; i++) {
		rows.push({ model: 'sol', caseDef: fight, label: i < 15 ? 'ignore' : 'fight', verdict: i < 15 ? 'wrong' : 'good' });
		rows.push({ model: 'claude', caseDef: fight, label: i < 2 ? 'ignore' : i < 12 ? 'retreat_cover' : 'fight', verdict: i < 2 ? 'wrong' : 'good' });
	}
	for (let i = 0; i < 5; i++) for (const model of ['sol', 'claude']) rows.push({ model, caseDef: gather, label: 'read_only', verdict: 'read_first' });
	const s = summarizeChoices(rows, { models: ['sol', 'claude'], minMoments: 20, selection: 'trigger' });
	assert.equal(s.skills.fighting.sol.errorRate, 15 / 25);
	assert.equal(s.skills.fighting.claude.errorRate, 2 / 25);
	assert.deepEqual(s.skills.fighting.claude.style, { retreat_cover: 10, fight: 13 });
	assert.ok(s.skills.fighting.p < 0.001);
	assert.equal(s.skills.fighting.pHolm, s.skills.fighting.p, 'one tested skill: Holm leaves p as it is');
	assert.equal(s.skills.gathering.sol.tooFew, true);
	assert.equal(s.skills.gathering.pHolm, undefined);
	assert.equal(s.skills.all.sol.readFirstShare, 5 / 30);
	assert.equal(summarizeChoices(rows, { models: ['sol', 'claude'], selection: 'failure' }).skills.all.sol.moments, 0);
	assert.ok(Math.abs(fisherTwoSided(3, 1, 1, 3) - 0.4857) < 1e-3);
});

test('scoreChoices labels both models with two classifiers and counts only agreed labels', async () => {
	const c = choiceCase();
	const runs = {
		sol: [{ caseId: c.id, sample: 0, provider: 'codex', calls: [mine] }],
		claude: [{ caseId: c.id, sample: 0, provider: 'claude', calls: [flee] }, { caseId: c.id, sample: 1, provider: 'claude', error: { code: 'TIMEOUT' } }],
	};
	const disagree = async args => {
		const out = await fakeClassifier()(args);
		if (args.provider === 'codex') out.text = out.text.replace('"ignore"', '"fight"');
		return out;
	};
	const result = await scoreChoices({ cases: [c], runs, invoke: disagree, classifiers: [{ provider: 'claude', model: 'claude-opus-5-5', effort: 'medium' }, { provider: 'codex', model: 'gpt-6.1-sol', effort: 'medium' }] });
	assert.equal(result.answers, 2);
	assert.equal(result.skipped.errored, 1);
	assert.deepEqual(result.rows.map(r => [r.model, r.verdict]), [['sol', 'unsure'], ['claude', 'good']]);
	assert.deepEqual(result.agreement, { agreed: 1, labelled: 2, share: 0.5 });
	assert.equal(result.summaries.trigger.skills.fighting.claude.good, 1);
});

test('scoreChoices runs independent classifiers concurrently while preserving classifier order', async () => {
	const c = choiceCase();
	const runs = {
		sol: [{ caseId: c.id, sample: 0, provider: 'codex', calls: [mine] }],
		claude: [{ caseId: c.id, sample: 0, provider: 'claude', calls: [flee] }],
	};
	let inFlight = 0, maxInFlight = 0;
	const invoke = async args => {
		inFlight += 1;
		maxInFlight = Math.max(maxInFlight, inFlight);
		await new Promise(resolve => setTimeout(resolve, args.provider === 'claude' ? 35 : 5));
		try { return await fakeClassifier()(args); }
		finally { inFlight -= 1; }
	};
	const classifiers = [
		{ provider: 'claude', model: 'claude-opus-5-5', effort: 'medium' },
		{ provider: 'codex', model: 'gpt-6.1-sol', effort: 'medium' },
	];
	const result = await scoreChoices({ cases: [c], runs, invoke, classifiers });
	assert.equal(maxInFlight, 2, 'both independent classifiers overlapped');
	assert.deepEqual(result.ledgers.map(l => l.config.provider), ['claude', 'codex']);
	assert.deepEqual(result.rows[0].classifierLabels.map(l => l.by), ['claude:claude-opus-5-5', 'codex:gpt-6.1-sol']);
});

// The Claude classifier comes first, so a classifier built on first use would start a Claude call before the Codex one is refused.
test('a Codex classifier with no relay is refused before the Claude classifier makes any call', { skip: process.platform === 'win32' && 'the stand-in claude is a shell script' }, async () => {
	const root = await mkdtemp(path.join(os.tmpdir(), 'choices-order-'));
	const bin = path.join(root, 'bin');
	const calls = path.join(root, 'claude-calls.txt');
	await mkdir(bin, { recursive: true });
	await writeFile(path.join(bin, 'claude'), `#!/bin/sh\necho called >> '${calls}'\nexit 1\n`, { mode: 0o755 });
	const previous = { CODEX_HOME: process.env.CODEX_HOME, PATH: process.env.PATH };
	process.env.CODEX_HOME = path.join(root, 'empty-codex-home');
	process.env.PATH = `${bin}${path.delimiter}${process.env.PATH}`;
	try {
		const c = choiceCase();
		const runs = { sol: [{ caseId: c.id, sample: 0, provider: 'codex', calls: [mine] }], claude: [{ caseId: c.id, sample: 0, provider: 'claude', calls: [flee] }] };
		const classifiers = [{ provider: 'claude', model: 'claude-opus-5-5', effort: 'medium' }, { provider: 'codex', model: 'gpt-6.1-sol', effort: 'medium' }];
		await assert.rejects(scoreChoices({ cases: [c], runs, classifiers }), /Codex judge refused/);
		// A call already under way would land after the refusal; give it time to show.
		await delay(1_000);
		assert.equal(await readFile(calls, 'utf8').catch(() => ''), '', 'no Claude classifier call');
	} finally {
		for (const [key, value] of Object.entries(previous)) if (value === undefined) delete process.env[key]; else process.env[key] = value;
		await rm(root, { recursive: true, force: true });
	}
});
