#!/usr/bin/env node
import { writeFile } from 'node:fs/promises';
import { parseArgs } from 'node:util';
import { pathToFileURL } from 'node:url';
import { runGate } from '../check-public-tree.mjs';
import { resolveContext, collectComparison, gh } from './lib/stake-comparison.mjs';
import { printStake } from '../../coordinator/src/decision-eval/decision-stake.mjs';
import { formatStake, stakeHeadline, STAKE_MARKER } from '../../coordinator/src/decision-eval/stake-summary.mjs';

class PublicationBlocked extends Error {}

// Exceptions can contain command arguments and paths outside the text scanner's patterns. Keep them
// for local diagnosis only. Preserve failure and comparison states in the copy used for all CI output.
function publicReport(report) {
	const copy = structuredClone(report);
	if (copy.comparisonError) copy.comparisonError = 'base comparison failed';
	for (const row of copy.results) if (row.error) row.error = 'episode replay failed';
	const replays = copy.replays;
	if (replays?.error) replays.error = 'replay unavailable';
	for (const pair of [replays?.searchDanger, replays?.portalRoute]) {
		for (const side of [pair?.base, pair?.head]) if (side?.error) side.error = 'replay unavailable';
	}
	return copy;
}

export async function publishStake(context, localReport, { api = gh, print } = {}) {
	const report = publicReport(localReport);
	// Check generated text before writing the Actions summary, comment or status.
	const body = formatStake(report);
	const description = stakeHeadline(report).description.slice(0, 140);
	const scan = await runGate(['--text', '-'], { input: `${body}\n${description}` });
	if (scan.status !== 0) throw new PublicationBlocked('Gameplay report blocked by privacy scan');
	if (print) await print(report);
	// A superseded workflow must never overwrite the current PR's sticky comment/status.
	const pull = JSON.parse(await api('api', `repos/${context.repo}/pulls/${context.pr}`));
	if (pull.head.sha !== context.head) throw new PublicationBlocked('Superseded PR head; refusing publication');
	const pages = JSON.parse(await api('api', '--paginate', '--slurp', `repos/${context.repo}/issues/${context.pr}/comments?per_page=100`));
	const matches = pages.flat().filter(comment => comment.body.includes(STAKE_MARKER));
	if (matches.length > 1) throw new Error('Multiple stake markers; refusing to add or guess a comment');
	const existing = matches[0];
	const payload = JSON.stringify({ body });
	// Structured stdin via gh's --input avoids shell quoting and preserves Markdown/newlines.
	const posted = JSON.parse(await api('api', '--method', existing ? 'PATCH' : 'POST',
		existing ? `repos/${context.repo}/issues/comments/${existing.id}` : `repos/${context.repo}/issues/${context.pr}/comments`, '--input', '-', { input: payload }));
	await api('api', '--method', 'POST', `repos/${context.repo}/statuses/${context.head}`, '-f', `state=${report.pass ? 'success' : 'failure'}`, '-f', 'context=gameplay-stake',
		'-f', `description=${description}`, '-f', `target_url=${context.summaryUrl ?? posted.html_url}`);
	return posted;
}

export async function reportStakeFailure(context, error, { api = gh, log = console.error } = {}) {
	if (error instanceof PublicationBlocked) {
		log('Gameplay stake publication blocked by privacy or head checks.');
		return;
	}
	log('Gameplay stake publication failed. Run node scripts/quality/check.mjs locally for diagnostics.');
	if (!context?.head || !context.repo) return;
	await api('api', '--method', 'POST', `repos/${context.repo}/statuses/${context.head}`, '-f', 'state=error', '-f', 'context=gameplay-stake',
		'-f', 'description=Gameplay stake publication failed.', ...(context.summaryUrl ? ['-f', `target_url=${context.summaryUrl}`] : []))
		.catch(() => log('Could not post the gameplay stake error status.'));
}

async function main() {
	let context = null;
	try {
		const { values } = parseArgs({ options: { base: { type: 'string' }, head: { type: 'string' }, pr: { type: 'string' }, 'post-status': { type: 'boolean' }, out: { type: 'string' } } });
		context = await resolveContext(values);
		const report = await collectComparison(context);
		if (values.out) await writeFile(values.out, JSON.stringify(values['post-status'] ? publicReport(report) : report, null, 2) + '\n');
		if (values['post-status']) {
			if (!context.pr) throw new Error('PR number is required to publish');
			await publishStake(context, report, { print: printStake });
			console.log('Updated the gameplay report.');
		} else await printStake(report);
		process.exitCode = report.pass ? 0 : 1;
	} catch (error) {
		process.exitCode = 2;
		if (process.argv.includes('--post-status')) await reportStakeFailure(context, error);
		else console.error(error.message);
	}
}
if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) await main();
