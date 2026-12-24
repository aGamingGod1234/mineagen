// One side of a random places comparison as a machine plays it: its commit's own code, this checkout's copy of the test laid over it,
// and its switches in side.json. Used by compare-places.mjs and places-queue.mjs; play-from-code.mjs unpacks it. Rejects with what is wrong.
import { execFileSync } from 'node:child_process';
import { cp, mkdir, mkdtemp, readFile, rm, writeFile } from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { BUNDLE_PATHS } from './boat-pool.mjs';

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../../..');
const git = (...args) => execFileSync('git', ['-C', root, ...args], { encoding: 'utf8', stdio: ['ignore', 'pipe', 'ignore'], maxBuffer: 1 << 26 }).trim();
const refuse = message => { throw new Error(message); };
export const TOOL = ['scripts/quality/test-random-places-live.mjs', 'scripts/quality/lib/random-places.mjs', 'scripts/quality/lib/breakdowns.mjs'];

/** Reflex switches that wait for a fight order or for the model: neither happens here. */
const IDLE = ['reflex.unarmouredFloor', 'reflex.airLastBreath'];
/** How a side's switches are set for its run: { env }, with the ones the mod reads as Java properties in REPLAY_JAVA_OPTS. */
export async function switchEnv(work, name, wanted) {
	if (!Object.keys(wanted).length) return {};
	const { SWITCHES } = await import(pathToFileURL(path.join(work, 'coordinator/src/switches.mjs'))), env = {}, java = [];
	for (const [key, value] of Object.entries(wanted)) {
		const entry = SWITCHES.find(item => item.name === key);
		if (!entry) refuse(`${name}: its commit has no switch ${key}`);
		// No coordinator plays here, only the body and the default reflexes: any other switch would leave the side as it was.
		if (entry.side === 'coordinator' && (!entry.readers.some(reader => /reflexes\.mjs|retreat-recovery\.mjs finishFirst/.test(reader)) || IDLE.includes(key))) refuse(`${name}: nothing in this test reads ${key}`);
		// Each reader has its own word for on: the first one it takes.
		const raw = entry.parser.kind === 'boolean' ? ['on', 'off', 'true', 'false', '1', '0', key].find(word => entry.parser.parse(word) === (value === 'on')) : String(value);
		if (raw === undefined || entry.parser.kind === 'boolean' && !['on', 'off'].includes(value)) refuse(`${name}: ${key} cannot be set to ${value}`);
		if (entry.env) env[entry.env] = raw; else java.push(`-D${entry.property}=${raw}`);
	}
	return java.length ? { ...env, REPLAY_JAVA_OPTS: java.join(' ') } : env;
}
/** A commit's switches, { name: { value, side } }: the value each has when nobody sets it, in the words switches are set with, and who reads it. */
export async function switchesIn(commit) {
	const work = await mkdtemp(path.join(os.tmpdir(), 'places-switches-'));
	try {
		execFileSync('tar', ['xf', '-', '-C', work], { input: execFileSync('git', ['-C', root, 'archive', commit, 'coordinator/src'], { maxBuffer: 1 << 29 }) });
		const { SWITCHES } = await import(pathToFileURL(path.join(work, 'coordinator/src/switches.mjs')));
		return Object.fromEntries(SWITCHES.map(({ name, side, default: value }) => [name, { side, value: value === true ? 'on' : value === false ? 'off' : String(value ?? '') }]));
	} finally { await rm(work, { recursive: true, force: true }); }
}
/** The scripts these files load, themselves included: what measures must be one copy on every side. */
export async function scriptsOf(files) {
	const seen = new Set(), queue = [...files];
	for (let file; (file = queue.pop());) {
		if (seen.has(file)) continue;
		seen.add(file);
		for (const [, to] of (await readFile(path.join(root, file), 'utf8')).matchAll(/(?:from|import\()\s*'(\.[^']+)'/g)) { const next = path.posix.join(path.posix.dirname(file), to); if (next.startsWith('scripts/')) queue.push(next); }
	}
	return [...seen];
}
/** One side's code, as the machine unpacks it: the commit's own, with this checkout's copy of the test and the side's settings laid over it. `asWritten` is a file that comes along as as-written.mjs. */
export async function packCode(commit, to, { switches, asWritten, ...side }) {
	const work = await mkdtemp(path.join(os.tmpdir(), 'compare-places-'));
	try {
		const has = BUNDLE_PATHS.filter(name => { try { git('cat-file', '-e', `${commit}:${name}`); return true; } catch { return false; } });
		execFileSync('tar', ['x', '-C', work], { input: execFileSync('git', ['-C', root, 'archive', commit, ...has], { maxBuffer: 1 << 29 }) });
		for (const file of await scriptsOf(TOOL)) { await mkdir(path.dirname(path.join(work, file)), { recursive: true }); await cp(path.join(root, file), path.join(work, file)); }
		if (asWritten) await cp(asWritten, path.join(work, 'as-written.mjs'));
		await writeFile(path.join(work, 'side.json'), JSON.stringify({ ...side, ...(asWritten ? { asWritten: true } : {}), env: await switchEnv(work, side.name, switches) }));
		execFileSync('tar', ['czf', to, '-C', work, '.']);
	} finally { await rm(work, { recursive: true, force: true }); }
}
