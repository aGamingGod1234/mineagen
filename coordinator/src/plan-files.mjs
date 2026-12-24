import { readdir, stat, unlink } from 'node:fs/promises';
import path from 'node:path';
import { fileTurn } from './file-turns.mjs';

// Every order text gets its own plan file, so a player who gives orders for months would collect them without end.
const KEEP_NEWEST = 512;
const KEEP_MS = 30 * 24 * 60 * 60 * 1000;
const PLAN_FILE = /^[0-9a-f]{64}\.json$/;

/** Removes plans nobody has touched for keepMs, but never one of the keepNewest latest. A file the disk refuses stays. Returns how many went. */
export async function removeOldPlans(directory, { now = Date.now(), keepNewest = KEEP_NEWEST, keepMs = KEEP_MS } = {}) {
	const names = (await readdir(directory)).filter((name) => PLAN_FILE.test(name));
	if (names.length <= keepNewest) return 0;
	const touched = (file) => stat(file).then(({ mtimeMs }) => mtimeMs, () => Infinity);
	const files = [];
	for (const name of names) { const file = path.join(directory, name); files.push({ file, at: await touched(file) }); }
	files.sort((a, b) => b.at - a.at);
	let removed = 0;
	for (const { file, at } of files.slice(keepNewest)) {
		if (now - at <= keepMs) continue;
		// Looked at again in the file's own turn: a bot may have taken this plan up since.
		if (await fileTurn(file, async () => now - await touched(file) > keepMs && unlink(file).then(() => true, () => false))) removed++;
	}
	return removed;
}
