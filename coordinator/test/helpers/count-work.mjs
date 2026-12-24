import { Session } from 'node:inspector';
import { serialize, setFlagsFromString } from 'node:v8';

// Built-in calls whose cost grows with the data: the engine's own counts see one call, however much it copies or searches.
// Not counted: a spread ([...list], {...row}), which is syntax, and the search a regular expression does by itself (test, exec, match).
const NATIVE = [
	[Buffer, 'concat', (out) => out.length],
	[Buffer, 'from', (out) => out.length],
	[Buffer.prototype, 'copy', (copied) => copied],
	[Buffer.prototype, 'indexOf', (at, bytes, [, from = 0]) => (at === -1 ? bytes.length : at + 1) - from],
	[Object.getPrototypeOf(Uint8Array.prototype), 'set', (_, bytes, [source]) => source.length],
	[Buffer.prototype, 'toString', (out) => out.length],
	[String.prototype, 'indexOf', (at, text, [, from = 0]) => (at === -1 ? text.length : at + 1) - from],
	[String.prototype, 'includes', (_, text) => text.length],
	[String.prototype, 'split', (_, text) => text.length],
	[String.prototype, 'replace', (_, text) => text.length],
	[String.prototype, 'replaceAll', (_, text) => text.length],
	[Array.prototype, 'join', (text) => text.length],
	[Array.prototype, 'sort', (out) => out.length],
	[Array.prototype, 'toSorted', (out) => out.length],
	[Array.prototype, 'slice', (out) => out.length],
	[Array.prototype, 'concat', (out) => out.length],
	[JSON, 'parse', (_, json, [text]) => String(text).length],
	[JSON, 'stringify', (text) => text?.length ?? 0],
	[globalThis, 'structuredClone', (copy) => serialize(copy).length],
];

// Started when the test file loads: code that ran before the start is counted per call, not per block, and optimised code
// stops counting, so this process stays on plain code from here on. The suite runner gives such a file its own process.
setFlagsFromString('--no-opt');
setFlagsFromString('--no-maglev');
const session = new Session();
session.connect();
post('Profiler.enable');
post('Profiler.startPreciseCoverage', { callCount: true, detailed: true });

function post(method, params) {
	let answer;
	session.post(method, params, (error, result) => { if (error) throw error; answer = result; });
	return answer;
}

function countNative() {
	let native = 0;
	const originals = NATIVE.map(([owner, name]) => owner[name]);
	NATIVE.forEach(([owner, name, cost], index) => {
		owner[name] = function counted(...args) {
			const out = Reflect.apply(originals[index], this, args);
			native += cost(out, this, args);
			return out;
		};
	});
	return () => { NATIVE.forEach(([owner, name], index) => { owner[name] = originals[index]; }); return native; };
}

function blocks(source) {
	// Another user of the profiler in this process can switch block counts off, and every count would look cheap.
	if (!source.functions.some(({ isBlockCoverage }) => isBlockCoverage)) throw new Error('block counts are switched off');
	return source.functions.flatMap(({ ranges }) => ranges).reduce((sum, { count }) => sum + count, 0);
}

/**
 * How much work `run` (synchronous) makes one source file do: how often each block of its code ran, plus every byte or
 * item the built-ins above copied or searched meanwhile. A count, not a time, so a busy machine gives the same number.
 */
export function countWork(sourceUrl, run) {
	post('Profiler.takePreciseCoverage'); // Also sets the counts back to zero.
	const native = countNative();
	let copied;
	try { run(); } finally { copied = native(); }
	const source = post('Profiler.takePreciseCoverage').result.find(({ url }) => url === sourceUrl.href);
	if (source === undefined) throw new Error(`${sourceUrl.href} did not run`);
	return copied + blocks(source);
}

/**
 * The same for every source file under a folder, and for a `run` that ends later: all is counted until its promise is
 * done. `files` lists the code's work by file, most first, `code` is their sum, `copied` what the built-ins did.
 */
export async function countWorkUnder(directoryUrl, run) {
	post('Profiler.takePreciseCoverage');
	const native = countNative();
	let copied;
	try { await run(); } finally { copied = native(); }
	const files = post('Profiler.takePreciseCoverage').result
		// A file that ran nothing new has no block counts to show.
		.filter(({ url, functions }) => url.startsWith(directoryUrl.href) && functions.some(({ ranges }) => ranges.some(({ count }) => count > 0)))
		.map((source) => [source.url.slice(directoryUrl.href.length), blocks(source)]).sort(([, left], [, right]) => right - left);
	if (files.length === 0) throw new Error(`nothing under ${directoryUrl.href} ran`);
	return { files, code: files.reduce((sum, [, count]) => sum + count, 0), copied };
}
