import { closeSync, createReadStream, createWriteStream, existsSync, openSync, readFileSync, readSync } from 'node:fs';
import { open, readdir, readFile, rename, stat, unlink } from 'node:fs/promises';
import path from 'node:path';
import { createInterface } from 'node:readline';
import { pipeline } from 'node:stream/promises';
import { createGunzip, createGzip, gunzip, gunzipSync } from 'node:zlib';
import { promisify } from 'node:util';

const gunzipAsync = promisify(gunzip);

export const isGzipPath = file => typeof file === 'string' && file.endsWith('.gz');

/** Resolve a JSONL path transparently to either its uncompressed form or its `.gz` companion. */
export function resolveJsonlPath(file) {
	if (!file) return null;
	if (existsSync(file)) return file;
	if (!file.endsWith('.gz') && existsSync(`${file}.gz`)) return `${file}.gz`;
	if (file.endsWith('.gz') && existsSync(file.slice(0, -3))) return file.slice(0, -3);
	return null;
}

function missingError(file) {
	return Object.assign(new Error(`ENOENT: no such file or directory, open '${file}'`), { code: 'ENOENT', path: file });
}

/** Open a UTF-8 readable stream for a `.jsonl` or `.jsonl.gz` file. Call `close()` in a `finally` block. */
export function openJsonlStream(file) {
	const resolved = resolveJsonlPath(file);
	if (!resolved) throw missingError(file);
	if (!isGzipPath(resolved)) {
		const raw = createReadStream(resolved, { encoding: 'utf8', highWaterMark: 256 * 1024 });
		return { path: resolved, input: raw, close: () => raw.destroy() };
	}
	const raw = createReadStream(resolved, { highWaterMark: 256 * 1024 });
	const unzip = createGunzip();
	raw.on('error', error => unzip.destroy(error));
	raw.pipe(unzip);
	unzip.setEncoding('utf8');
	return { path: resolved, input: unzip, close: () => { unzip.destroy(); raw.destroy(); } };
}

/** Bound allocation to one record, including when the capture exceeds V8's string limit. */
export async function readJsonl(file, accept, { notebook = false } = {}) {
	const stream = openJsonlStream(file);
	const lines = createInterface({ input: stream.input, crlfDelay: Infinity });
	let droppedLines = 0, rows = 0;
	try {
		for await (const line of lines) {
			if (!line.trim()) continue;
			let row;
			try { row = JSON.parse(notebook ? line.slice(line.indexOf(' ') + 1) : line); }
			catch { droppedLines++; continue; }
			await accept(row); rows++;
		}
	} finally { lines.close(); stream.close(); }
	return { rows, droppedLines };
}

export async function readJsonlText(file) {
	const resolved = resolveJsonlPath(file);
	if (!resolved) throw missingError(file);
	if (!isGzipPath(resolved)) return readFile(resolved, 'utf8');
	return (await gunzipAsync(await readFile(resolved))).toString('utf8');
}

export function readJsonlTextSync(file) {
	const resolved = resolveJsonlPath(file);
	if (!resolved) throw missingError(file);
	if (!isGzipPath(resolved)) return readFileSync(resolved, 'utf8');
	return gunzipSync(readFileSync(resolved)).toString('utf8');
}

/**
 * Synchronous line-by-line scan for `.jsonl` and `.jsonl.gz` files. Avoids converting large captures into one string
 * so files past V8's string limit still scan without allocation errors. Returns false if the file does not exist.
 */
export function forEachJsonlLineSync(file, accept) {
	const resolved = resolveJsonlPath(file);
	if (!resolved) return false;
	if (!isGzipPath(resolved)) {
		let fd;
		try { fd = openSync(resolved, 'r'); } catch (error) { if (error.code === 'ENOENT') return false; throw error; }
		try {
			const buffer = Buffer.alloc(1 << 20);
			let rest = '';
			for (let n; (n = readSync(fd, buffer, 0, buffer.length, null)) > 0;) {
				const lines = (rest + buffer.toString('utf8', 0, n)).split('\n');
				rest = lines.pop();
				for (const line of lines) accept(line.endsWith('\r') ? line.slice(0, -1) : line);
			}
			if (rest) accept(rest.endsWith('\r') ? rest.slice(0, -1) : rest);
		} finally { closeSync(fd); }
		return true;
	}
	const buf = gunzipSync(readFileSync(resolved));
	let start = 0;
	while (start < buf.length) {
		const nl = buf.indexOf(10, start);
		const end = nl < 0 ? buf.length : nl;
		const trimEnd = end > start && buf[end - 1] === 13 ? end - 1 : end;
		accept(buf.toString('utf8', start, trimEnd));
		if (nl < 0) break;
		start = nl + 1;
	}
	return true;
}

export async function rotatedJsonlFiles(file) {
	const base = path.basename(file).replace(/\.gz$/, '');
	const dir = path.dirname(file);
	const entries = await readdir(dir);
	// Match base, base.gz, base.<N>, base.<N>.gz; if both uncompressed and .gz exist for one generation, prefer uncompressed.
	const byGen = new Map();
	for (const name of entries) {
		const gz = name.endsWith('.gz');
		const plain = gz ? name.slice(0, -3) : name;
		let gen = null;
		if (plain === base) gen = 0;
		else if (plain.startsWith(base + '.') && /^\d+$/.test(plain.slice(base.length + 1))) gen = Number(plain.slice(base.length + 1));
		if (gen === null) continue;
		const existing = byGen.get(gen);
		if (!existing || (existing.gz && !gz)) byGen.set(gen, { name, gz });
	}
	return [...byGen.entries()]
		.sort((a, b) => b[0] - a[0])
		.map(([, entry]) => path.join(dir, entry.name));
}

export async function writeJsonl(file, rows, { append = false } = {}) {
	const handle = await open(file, append ? 'a' : 'w');
	try {
		let chunk = '';
		for (const row of rows) {
			chunk += JSON.stringify(row) + '\n';
			if (chunk.length >= 262_144) {
				await handle.writeFile(chunk);
				chunk = '';
			}
		}
		if (chunk.length > 0) await handle.writeFile(chunk);
	} finally { await handle.close(); }
}

/**
 * Atomically gzip a finished JSONL file (`file` -> `file.gz`), unlinking the original only after the `.gz` file is
 * completely written and renamed into place. On any error the temporary file is removed and the original stays intact.
 */
export async function compressJsonlFile(file, { level = 6 } = {}) {
	if (!file || isGzipPath(file)) return { compressed: false, source: file, target: file };
	let beforeBytes;
	try { beforeBytes = (await stat(file)).size; }
	catch (error) { if (error.code === 'ENOENT') return { compressed: false, source: file, target: `${file}.gz` }; throw error; }
	const target = `${file}.gz`;
	const tmp = `${target}.tmp-${process.pid}-${Date.now()}`;
	try {
		await pipeline(createReadStream(file), createGzip({ level }), createWriteStream(tmp));
		await rename(tmp, target);
		const afterBytes = (await stat(target)).size;
		await unlink(file);
		return { compressed: true, source: file, target, beforeBytes, afterBytes };
	} catch (error) {
		await unlink(tmp).catch(() => {});
		throw error;
	}
}

const RUN_JOURNAL_FILE = /^(?:quality-(?:protocol|samples|usage|provider-usage)\.jsonl|(?:protocol|coordinator|coordinator-private|provider-turns\.private)\.jsonl(?:\.\d+)?|decision-.+\.jsonl(?:\.\d+)?)$/;

/**
 * Compress finished run JSONL journals directly inside `directory`. Only regular files matching known finished-run
 * journals are compressed; missing directories and per-file errors never destroy uncompressed originals.
 */
export async function compressRunJournals(directory, { level = 6, concurrency = 4 } = {}) {
	if (!directory) return [];
	let entries;
	try { entries = await readdir(directory, { withFileTypes: true }); }
	catch (error) { if (error.code === 'ENOENT') return []; throw error; }
	const files = entries
		.filter(entry => entry.isFile() && RUN_JOURNAL_FILE.test(entry.name))
		.map(entry => path.join(directory, entry.name));
	const results = new Array(files.length);
	let next = 0;
	const workers = Math.max(1, Math.min(concurrency, files.length));
	await Promise.all(Array.from({ length: workers }, async () => {
		while (next < files.length) {
			const index = next++;
			const file = files[index];
			try {
				results[index] = await compressJsonlFile(file, { level });
			} catch (error) {
				results[index] = { compressed: false, source: file, target: `${file}.gz`, error: error.message };
			}
		}
	}));
	return results;
}
