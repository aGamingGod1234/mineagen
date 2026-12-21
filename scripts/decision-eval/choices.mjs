#!/usr/bin/env node
// Scores two models' answers on cases that carry expect.choices: error rate and style per skill (see
// coordinator/src/decision-eval/choices.mjs). Each run file comes from run.mjs on the same cases.
//
//   node scripts/decision-eval/choices.mjs --cases <file|dir> --run sol=<run.json> --run claude=<run.json> --out <dir>
//     [--classifier claude:claude-opus-5-5:medium --classifier codex:gpt-6.1-sol:medium] [--max-usd 20] [--min-moments 20]
//     [--cache-file <judge-cache.jsonl>] [--concurrency 4] [--direct-sign-in]
//
// Both classifiers label every answer, blind to the model and to which options are acceptable. Writes <out>/choices.json
// (every answer's labels and verdict, and the summaries) and <out>/choices.md.
import { mkdir, writeFile } from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import { pathToFileURL } from 'node:url';
import { parseArgs } from 'node:util';
import { loadCases, loadRun, sampleErrored } from '../../coordinator/src/decision-eval/grade.mjs';
import { createJudge } from '../../coordinator/src/decision-eval/judge.mjs';
import { choiceTask, combineLabels, summarizeChoices } from '../../coordinator/src/decision-eval/choices.mjs';

const DEFAULT_CLASSIFIERS = ['claude:claude-opus-5-5:medium', 'codex:gpt-6.1-sol:medium'];

export function parseClassifier(text) {
	const [provider, model, effort = 'medium'] = String(text).split(':');
	if (!['claude', 'codex'].includes(provider) || !model) throw new Error(`--classifier must be claude|codex:<model>[:effort], got ${text}`);
	return { provider, model, effort };
}

export async function scoreChoices({ cases, runs, classifiers, invoke, cacheFile = null, maxUsd = 20, concurrency = 8, minMoments = 20, directSignIn = false, log = () => {} }) {
	const choiceCases = cases.filter(c => c.expect?.choices);
	const caseById = new Map(choiceCases.map(c => [c.id, c]));
	const models = Object.keys(runs);
	if (models.length !== 2) throw new Error('give exactly two --run model=<file>');
	const answers = [];
	const skipped = { errored: 0, unknownCase: 0 };
	for (const model of models) for (const sample of runs[model]) {
		if (!caseById.has(sample.caseId)) { skipped.unknownCase++; continue; }
		if (sampleErrored(sample)) { skipped.errored++; continue; }
		answers.push({ model, sample, caseDef: caseById.get(sample.caseId), labels: new Array(classifiers.length) });
	}
	const byCase = new Map();
	for (const a of answers) {
		const group = byCase.get(a.caseDef.id);
		if (group) group.push(a);
		else byCase.set(a.caseDef.id, [a]);
	}
	const groups = [...byCase.values()];
	// Every classifier is built before any call, so a Codex classifier with no relay is refused before the other spends.
	const judges = classifiers.map(config => createJudge({ playerProvider: config.provider === 'claude' ? 'codex' : 'claude', overrides: { ...config }, task: choiceTask(),
		cacheFile, maxSpendUsd: maxUsd, concurrency, directSignIn, ...(invoke ? { invoke } : {}) }));
	for (const judge of judges) if (judge.route) log(judge.route.line);
	const ledgers = await Promise.all(classifiers.map(async (config, idx) => {
		const judge = judges[idx];
		await Promise.all(groups.map(async group => {
			try {
				const rows = await judge(group[0].caseDef, group.map(a => a.sample));
				group.forEach((a, i) => { a.labels[idx] = rows[i] ? { label: rows[i].label, rationale: rows[i].rationale, by: `${config.provider}:${config.model}` } : null; });
			} catch (error) {
				group.forEach(a => { a.labels[idx] = { label: null, error: String(error?.message ?? error).slice(0, 200), by: `${config.provider}:${config.model}` }; });
			}
		}));
		return { ...judge.ledger, durationsMs: undefined };
	}));
	const rows = answers.map(a => ({ model: a.model, caseDef: a.caseDef, sample: a.sample.sample, ...combineLabels(a.caseDef, a.labels), classifierLabels: a.labels }));
	const agreed = rows.filter(r => r.agree === true).length, labelled = rows.filter(r => r.agree !== null).length;
	return {
		models, cases: choiceCases.length, answers: rows.length, skipped, ledgers,
		agreement: { agreed, labelled, share: labelled ? agreed / labelled : null },
		summaries: { trigger: summarizeChoices(rows, { models, minMoments, selection: 'trigger' }), failure: summarizeChoices(rows, { models, minMoments, selection: 'failure' }) },
		rows: rows.map(({ caseDef, ...r }) => ({ caseId: caseDef.id, skill: caseDef.expect.choices.skill, selection: caseDef.expect.choices.selection, ...r })),
	};
}

const pct = v => (v === null || v === undefined ? '-' : `${Math.round(v * 100)}%`);
export function choicesMarkdown(result) {
	const lines = [`# Choices: ${result.models.join(' vs ')}`, '',
		`${result.cases} cases, ${result.answers} answers (${result.skipped.errored} errored samples left out). Classifiers agree on ${result.agreement.agreed} of ${result.agreement.labelled} (${pct(result.agreement.share)}); the rest are "unsure".`, ''];
	for (const [selection, summary] of Object.entries(result.summaries)) {
		lines.push(`## ${selection}-selected moments`, '', `| skill | ${result.models.map(m => `${m} wrong / graded`).join(' | ')} | p | p Holm | ${result.models.map(m => `${m} read-first / unlisted / unsure`).join(' | ')} |`,
			`|---|${result.models.map(() => '---:').join('|')}|---:|---:|${result.models.map(() => '---:').join('|')}|`);
		for (const [skill, row] of Object.entries(summary.skills)) {
			if (result.models.every(m => row[m].moments === 0)) continue;
			const cell = m => row[m].tooFew && skill !== 'all' ? `${row[m].wrong}/${row[m].graded} (too few)` : `${row[m].wrong}/${row[m].graded} (${pct(row[m].errorRate)})`;
			lines.push(`| ${skill} | ${result.models.map(cell).join(' | ')} | ${row.p === null ? '-' : row.p.toFixed(3)} | ${row.pHolm === undefined ? '-' : row.pHolm.toFixed(3)} | ${result.models.map(m => `${row[m].read_first} / ${row[m].unlisted} / ${row[m].unsure}`).join(' | ')} |`);
		}
		lines.push('', 'Style: share of each acceptable option among good answers.', '');
		for (const [skill, row] of Object.entries(summary.skills)) {
			if (skill === 'all' || result.models.every(m => row[m].good === 0)) continue;
			lines.push(`- **${skill}:** ${result.models.map(m => `${m} ${Object.entries(row[m].style).sort((a, b) => b[1] - a[1]).map(([k, v]) => `${k} ${v}`).join(', ') || '-'}`).join('; ')}`);
		}
		lines.push('');
	}
	return lines.join('\n');
}

async function main() {
	const { values: args } = parseArgs({ options: {
		cases: { type: 'string', multiple: true }, run: { type: 'string', multiple: true }, out: { type: 'string' }, classifier: { type: 'string', multiple: true },
		'max-usd': { type: 'string', default: '20' }, 'min-moments': { type: 'string', default: '20' }, 'cache-file': { type: 'string' }, concurrency: { type: 'string', default: '8' },
		'direct-sign-in': { type: 'boolean', default: false },
	} });
	if (!args.cases?.length || !args.run?.length || !args.out) { console.error('usage: choices.mjs --cases <file|dir> --run a=<run.json> --run b=<run.json> --out <dir>'); process.exit(2); }
	const cases = (await Promise.all(args.cases.map(c => loadCases(c)))).flat();
	const runs = {};
	for (const spec of args.run) { const [name, file] = spec.split('='); runs[name] = (await loadRun(file)).samples; }
	const result = await scoreChoices({ cases, runs, classifiers: (args.classifier ?? DEFAULT_CLASSIFIERS).map(parseClassifier),
		cacheFile: args['cache-file'] ?? path.join(os.homedir(), '.cache', 'arena-decision-eval', 'choice-cache.jsonl'),
		maxUsd: Number(args['max-usd']), concurrency: Number(args.concurrency), minMoments: Number(args['min-moments']),
		directSignIn: args['direct-sign-in'], log: line => console.error(line) });
	await mkdir(args.out, { recursive: true });
	await writeFile(path.join(args.out, 'choices.json'), JSON.stringify(result, null, 1));
	await writeFile(path.join(args.out, 'choices.md'), choicesMarkdown(result));
	console.log(choicesMarkdown(result));
}

if (import.meta.url === pathToFileURL(process.argv[1]).href) await main();
