import { readdir, readFile, stat, unlink } from 'node:fs/promises';
import path from 'node:path';
import { fileTurn, readFileInTurn, replaceFile } from './file-turns.mjs';

// Every order text gets its own plan file, so a player who gives orders for months would collect them without end.
const KEEP_NEWEST = 512;
const KEEP_MS = 30 * 24 * 60 * 60 * 1000;
const PLAN_FILE = /^[0-9a-f]{64}\.json$/;

/** Marks the plan of an order that a newer order replaced. Only such a plan may ever be removed. */
export async function closePlan(file) {
	let saved;
	try { saved = JSON.parse(await readFileInTurn(file, 'utf8')); } catch { return; }
	if (saved === null || typeof saved !== 'object' || saved.closed === true) return;
	await replaceFile(file, JSON.stringify({ ...saved, closed: true }), 'utf8');
}

/**
 * Removes replaced plans nobody has touched for keepMs, but never one of the keepNewest latest. An order still open keeps
 * its plan whatever its age, and so does a file without the mark, whose order may be open. Returns how many went.
 */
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
		// Age and mark are looked at in the file's own turn: a bot may have been given this order again since.
		if (await fileTurn(file, async () => {
			if (now - await touched(file) <= keepMs || JSON.parse(await readFile(file, 'utf8'))?.closed !== true) return false;
			await unlink(file);
			return true;
		}).catch(() => false)) removed++;
	}
	return removed;
}
