#!/usr/bin/env node
// Enumerate commits from the event's immutable endpoints. GitHub may truncate the push
// payload, and a diff (even a non-empty one) says nothing about intermediate commits.
import { execFileSync } from 'node:child_process';
import { appendFileSync, readFileSync } from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const ZERO = '0'.repeat(40);
const MATRIX_LIMIT = 256;

function sha(value, label) {
	if (typeof value !== 'string' || !/^[a-f0-9]{40}$/.test(value) || value === ZERO) {
		throw new Error(`Missing or invalid ${label} SHA`);
	}
	return value;
}

export function architectureRevisions({ event, payload, revision, cwd = process.cwd() }) {
	const git = (...args) => execFileSync('git', args, {
		cwd, encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'],
	}).trim();
	const commit = ref => git('rev-parse', '--verify', `${ref}^{commit}`);
	if (git('rev-parse', '--is-shallow-repository') !== 'false') throw new Error('Full history required');
	const tip = commit(sha(revision, 'workflow'));
	if (commit('HEAD') !== tip) throw new Error('Checkout differs from workflow revision');

	const selected = new Set();
	function add(id) {
		selected.add(id);
		if (selected.size > MATRIX_LIMIT) {
			throw new Error(`At least ${selected.size} revisions exceed the ${MATRIX_LIMIT}-job matrix limit. Split the change.`);
		}
	}
	function addRange(base, head) {
		const range = base ? `${base}..${head}` : head;
		// One extra entry is enough to reject an oversized plan, even on a fresh import.
		for (const id of git('rev-list', `--max-count=${MATRIX_LIMIT + 1}`, '--reverse', '--topo-order', range, '--').split('\n')) {
			if (id) add(id);
		}
	}

	if (event === 'push') {
		const { ref, before, after, created, deleted, commits, repository } = payload;
		if (!/^refs\/(heads|tags)\/.+/.test(ref) || deleted !== false || created !== (before === ZERO)) {
			throw new Error('Invalid push or deleted ref');
		}
		// An annotated tag may give us a tag object instead of the peeled commit.
		if (commit(sha(after, 'push after')) !== tip) throw new Error('Push differs from workflow revision');
		let base;
		if (created) {
			// A new ref has no before SHA. Walk all commits off the default branch, including
			// side branches. Also keep payload commits if the default branch has since advanced.
			const branch = repository?.default_branch;
			if (!branch) throw new Error('Missing default branch for new ref');
			if (ref !== `refs/heads/${branch}`) base = commit(`refs/remotes/origin/${branch}`);
			if (!Array.isArray(commits)) throw new Error('Missing new-ref commit list');
		} else {
			sha(before, 'push before');
			// A forced update can leave the old tip unreachable from every fetched ref.
			// Request that exact object. If unavailable, never substitute the new tip's parent.
			try {
				base = commit(before);
			} catch (error) {
				if (!payload.forced) throw error;
				git('fetch', '--no-tags', 'origin', before);
				base = commit(before);
			}
		}
		addRange(base, tip);
		for (const row of commits ?? []) {
			const id = sha(row.id, 'pushed commit');
			if (!selected.has(id)) {
				git('merge-base', '--is-ancestor', id, tip);
				add(id);
			}
		}
		// Rewinds and tags can introduce no new history. Check their destination anyway.
		add(tip);
		if (payload.size !== undefined && (!Number.isSafeInteger(payload.size) || payload.size < 0 || payload.size > selected.size)) {
			throw new Error('Incomplete push history');
		}
	} else if (event === 'pull_request') {
		const pr = payload.pull_request;
		const base = sha(pr?.base?.sha, 'PR base');
		const head = sha(pr?.head?.sha, 'PR head');
		// Check both parents of the actual proposed merge, even for a draft or a fork.
		if (typeof pr.draft !== 'boolean' || git('show', '-s', '--format=%P', tip) !== `${base} ${head}`) {
			throw new Error('Expected the event PR merge with its base and head');
		}
		addRange(base, head);
		if (selected.size !== pr.commits) throw new Error('Incomplete PR history');
		add(head);
		add(tip);
	} else if (event === 'merge_group') {
		const group = payload.merge_group;
		const base = sha(group?.base_sha, 'merge group base');
		if (payload.action !== 'checks_requested' || tip !== group.head_sha || tip === base) {
			throw new Error('Expected the requested merge group revision');
		}
		git('merge-base', '--is-ancestor', base, tip);
		addRange(base, tip);
	} else {
		throw new Error(`Unsupported architecture event: ${event}`);
	}

	if (!selected.has(tip)) throw new Error('No architecture check for the workflow revision');
	return [...selected];
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
	const commits = architectureRevisions({
		event: process.env.GITHUB_EVENT_NAME,
		payload: JSON.parse(readFileSync(process.env.GITHUB_EVENT_PATH, 'utf8')),
		revision: process.env.GITHUB_SHA,
	});
	console.log(`Checking ${commits.length} architecture revision(s)`);
	appendFileSync(process.env.GITHUB_OUTPUT, `commits=${JSON.stringify(commits)}\n`);
}
