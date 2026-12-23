// Compares two dry-run renders of the recorded decisions (run.mjs --dry-run output) to find which decisions a change
// shows differently to the model. A decision counts as unchanged only when everything compared is byte-identical:
// the prefix (instructions and tools), its wake, and what the build's provider service shows a scripted stand-in for
// the model that replays the calls recorded at that moment (view-probe.mjs), plus the rejections of a fixed set of
// bad calls. A moment the probe could not compare is never unchanged.

import { WIRE_SCRIPTS_PER_CASE } from './view-probe.mjs';

const sameConfig = (a, b) => ['provider', 'model', 'effort', 'wording'].every(key => (a?.[key] ?? null) === (b?.[key] ?? null));

/** Compares two dry-run run JSONs. Returns the prefix change, the changed and unchanged cases, and problems. */
export function compareRenders(base, head) {
	const errors = [
		...(base.summary?.renderErrors ?? []).map(error => ({ build: 'base', ...error })),
		...(head.summary?.renderErrors ?? []).map(error => ({ build: 'head', ...error })),
	];
	// A missing prefix hash on both sides would compare equal; it means the build did not render.
	for (const [name, run] of [['base', base], ['head', head]]) if (!run.build?.prefixSha256) errors.push({ build: name, code: 'NO_PREFIX', message: 'no instructions and tools hash' });
	if (!sameConfig(base.config, head.config)) errors.push({ build: 'both', code: 'CONFIG_DIFFERS', message: 'the builds rendered for different provider, model, effort or wording' });
	const probe = { base: base.viewProbe, head: head.viewProbe };
	// A probe that did not run, or failed, means nothing after the wake was compared: nothing may count as unchanged.
	const probeProblem = ['base', 'head'].map(name => !probe[name] ? `${name}: no wire probe` : probe[name].error ? `${name}: ${probe[name].error}` : null).filter(Boolean);
	if (!probeProblem.length && probe.base.version !== probe.head.version) probeProblem.push(`the builds ran different probe versions (${probe.base.version}, ${probe.head.version})`);
	const compared = probeProblem.length === 0;
	const prefixChanged = base.build?.prefixSha256 !== head.build?.prefixSha256;
	const rejectionsChanged = compared && probe.base.rejections !== probe.head.rejections;
	const ids = [...new Set([...Object.keys(base.renders ?? {}), ...Object.keys(head.renders ?? {})])].sort();
	const changed = [], unchanged = [], onlyOne = [], notCompared = [];
	for (const id of ids) {
		const a = base.renders?.[id], b = head.renders?.[id];
		if (!a?.encodedSha256 || !b?.encodedSha256) { onlyOne.push({ id, base: Boolean(a?.encodedSha256), head: Boolean(b?.encodedSha256) }); continue; }
		const wake = a.encodedSha256 !== b.encodedSha256;
		const why = [];
		if (prefixChanged) why.push('instructions or tools');
		if (wake) why.push('wake');
		const reason = !compared ? 'probe failed' : probe.base.notCompared?.[id] ?? probe.head.notCompared?.[id]
			?? (probe.base.cases?.[id] === undefined || probe.head.cases?.[id] === undefined ? 'not probed' : null);
		if (reason === null) {
			if (probe.base.cases[id] !== probe.head.cases[id]) why.push('what the model reads after its wake');
			if (rejectionsChanged) why.push('rejections');
		}
		if (why.length) changed.push({ id, wake, why, bytes: [a.encodedBytes ?? null, b.encodedBytes ?? null] });
		else if (reason !== null) notCompared.push({ id, reason });
		else unchanged.push(id);
	}
	return { base: base.build ?? null, head: head.build ?? null, prefixChanged, rejectionsChanged, probeProblem, probeCounts: compared ? probe.head.counts ?? null : null,
		profile: compared ? { provider: probe.head.provider ?? null, model: probe.head.model ?? null, effort: probe.head.effort ?? null } : null,
		cases: ids.length, changed, unchanged, notCompared, onlyOne, errors };
}

/**
 * 0 every decision compared and unchanged; 1 some decisions changed or could not be compared (both need samples);
 * 2 a render or the probe failed, or a decision rendered on one build only.
 */
export function viewDiffExitCode(result) {
	if (result.errors.length || result.onlyOne.length || result.cases === 0 || result.probeProblem?.length) return 2;
	return result.changed.length || result.notCompared?.length ? 1 : 0;
}

/** The plain-text report: what changed, what was compared, and the --ids for eval.mjs. */
export function viewDiffText(result) {
	const short = (build) => build?.commit?.slice(0, 12) ?? 'unknown';
	const lines = [`base ${short(result.base)} head ${short(result.head)}${result.head?.dirty ? ' (uncommitted changes)' : ''}: ${result.cases} recorded decisions`];
	if (result.cases === 0) lines.push('no decisions rendered: check --cases');
	if (result.prefixChanged) lines.push('the instructions or tools changed: every decision is shown differently');
	if (result.rejectionsChanged) lines.push('the rejection of a bad call reads differently: every decision is shown differently');
	if (result.probeProblem?.length) lines.push(`nothing after the wake was compared (${result.probeProblem.join('; ')}): no decision counts as unchanged`);
	const reasons = new Map();
	for (const entry of result.changed) for (const why of entry.why ?? []) reasons.set(why, (reasons.get(why) ?? 0) + 1);
	lines.push(`${result.changed.length} shown differently${reasons.size ? ` (${[...reasons].map(([why, count]) => `${why} ${count}`).join(', ')})` : ''}, ${result.unchanged.length} unchanged${result.notCompared?.length ? `, ${result.notCompared.length} not compared` : ''}`);
	if (result.notCompared?.length) {
		const why = new Map();
		for (const entry of result.notCompared) why.set(entry.reason, (why.get(entry.reason) ?? 0) + 1);
		lines.push(`not compared, so they need samples: ${[...why].map(([reason, count]) => `${count} ${reason}`).join(', ')}`);
	}
	if (result.unchanged.length && result.probeCounts) {
		const counts = result.probeCounts, profile = result.profile;
		lines.push(`unchanged means byte-identical for ${profile.provider} ${profile.model} at ${profile.effort} effort: the instructions, tools and wake, what the model's process is started with, and what that provider's service showed a stand-in replaying ${counts.recordedSequences} of this profile's recorded call sequences (up to ${WIRE_SCRIPTS_PER_CASE} most frequent a moment) and ${counts.cannedHistories} canned-reply paths (${counts.samples} replays), ${counts.normalisedCalls} recorded calls through the normaliser and ${counts.rejectionCalls} sample bad calls. Their recorded answers on this profile stand (0 calls). Not compared: other providers, models or efforts, what the body does, calls this profile never made at a moment (and its rarer sequences over the wire), situations none of the recorded moments has, and changes to the decision-eval harness itself.`);
	}
	if (result.onlyOne.length) lines.push(`${result.onlyOne.length} rendered on one build only: ${result.onlyOne.map(entry => `${entry.id} (${entry.base ? 'base' : 'head'})`).join(', ')}`);
	if (result.errors.length) lines.push(`${result.errors.length} render errors: ${result.errors.slice(0, 5).map(error => `${error.build} ${error.caseId ?? ''} ${error.code ?? ''}`.replace(/\s+/g, ' ').trim()).join('; ')}`);
	const sample = [...result.changed.map(entry => entry.id), ...(result.notCompared ?? []).map(entry => entry.id)];
	// A touched harness (harnessChanged, set by the CLI) was never compared, so no selection stands either.
	if (result.prefixChanged || result.rejectionsChanged || result.harnessChanged) lines.push(`every decision needs samples: run the whole set, with no --ids`);
	else if (sample.length) lines.push(`--ids ${sample.join(',')}`);
	return lines.join('\n');
}
