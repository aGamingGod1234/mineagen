// Watcher files (arena-watch/<agentId>-episodes.jsonl and -forecasts.jsonl, schema v1; -danger.jsonl rows carry their own
// schema field, see scripts/quality/README.md) written by the mod into the
// Minecraft server run directory. The runner copies them into the run's artifact directory during and after play,
// because finished runs lose their server directory to pruning.
import { cp, readdir, stat } from 'node:fs/promises';
import { existsSync } from 'node:fs';
import path from 'node:path';
import { readJsonlText } from '../../coordinator/src/benchmark/jsonl-stream.mjs';

export const WATCH_DIR = 'arena-watch';

/** Copies <serverDir>/arena-watch (default <runDir>/server) into <dest>/arena-watch. Returns the number of files copied (0 when there are none). */
export async function collectWatchFiles(runDir, dest = runDir, serverDir = path.join(runDir, 'server')) {
	const source = path.join(serverDir, WATCH_DIR);
	let names;
	try { names = (await readdir(source)).filter(name => name.endsWith('.jsonl') || name.endsWith('.jsonl.gz')); } catch (error) { if (error.code === 'ENOENT') return 0; throw error; }
	const target = path.join(dest, WATCH_DIR);
	for (const name of names) await cp(path.join(source, name), path.join(target, name), { force: true });
	return names.length;
}

/** The arena-watch directories under the given paths: the dir itself, <dir>/arena-watch, <dir>/server/arena-watch (only when no copy exists), or deeper. */
export async function findWatchDirs(dir, depth = 6) {
	if (path.basename(dir) === WATCH_DIR) return [dir];
	const own = path.join(dir, WATCH_DIR), live = path.join(dir, 'server', WATCH_DIR);
	// The live server copy is newer while a run plays; once it is gone the artifact copy is the record.
	if (existsSync(own) || existsSync(live)) return [await newest(own, live)];
	if (depth <= 0) return [];
	const found = [];
	for (const entry of await readdir(dir, { withFileTypes: true }).catch(() => [])) {
		if (!entry.isDirectory() || ['server', 'provider-workspaces', 'node_modules', 'world'].includes(entry.name)) continue;
		found.push(...await findWatchDirs(path.join(dir, entry.name), depth - 1));
	}
	return found;
}

async function newest(own, live) {
	const time = async dir => { try { return Math.max(0, ...await Promise.all((await readdir(dir)).map(async name => (await stat(path.join(dir, name))).mtimeMs))); } catch { return -1; } };
	return await time(live) > await time(own) ? live : own;
}

/** Parses JSONL text, skipping blank and unreadable lines (a copy taken mid-write can end in half a line). */
export function parseWatchLines(text) {
	const rows = [];
	let dropped = 0;
	for (const line of String(text).split('\n')) {
		if (!line.trim()) continue;
		try { rows.push(JSON.parse(line)); } catch { dropped++; }
	}
	return { rows, dropped };
}

/**
 * Episodes, forecasts and danger rows (damage, onset, clear, firing, reflex_event) of one arena-watch directory; the run is
 * the directory that holds it. dangerFiles counts the -danger.jsonl files, so no file (watch off, older mod) reads as unknown;
 * dangerDropped counts their malformed lines, so a corrupt file reads as unknown too.
 */
export async function readWatchDir(watchDir) {
	const episodes = [], forecasts = [], danger = [];
	let dropped = 0, dangerFiles = 0, dangerDropped = 0;
	for (const name of (await readdir(watchDir).catch(() => [])).sort()) {
		const plain = name.replace(/\.gz$/, '');
		// Progress journals are read by watch-time.mjs / stage-score.mjs; skip them here so readWatchDir does not
		// decompress and parse megabytes of lines only to discard them.
		if (!plain.endsWith('.jsonl') || plain.endsWith('-progress.jsonl')) continue;
		const parsed = parseWatchLines(await readJsonlText(path.join(watchDir, name)));
		dropped += parsed.dropped;
		if (plain.endsWith('-danger.jsonl')) { dangerFiles++; dangerDropped += parsed.dropped; danger.push(...parsed.rows); continue; }
		for (const row of parsed.rows) {
			if (row.type === 'episode' || plain.endsWith('-episodes.jsonl') && row.type === undefined) episodes.push(row);
			else if (row.type === 'forecast' || plain.endsWith('-forecasts.jsonl') && row.type === undefined) forecasts.push(row);
		}
	}
	let run = path.dirname(watchDir);
	if (path.basename(run) === 'server') run = path.dirname(run);
	return { run, watchDir, episodes, forecasts, danger, dangerFiles, dangerDropped, dropped };
}
