#!/usr/bin/env node
// Fails on four mistakes that are wrong in any program: a name used before it is set, a name that does not exist, the
// same field written twice in one object, and the same name declared twice. Node finds most of them only when the line
// runs. TypeScript finds them; every other complaint it has is ignored.
//
// Usage: cd coordinator && npm ci && npm run check:mistakes && npm prune --omit=dev
// The prune removes TypeScript again: practice rooms copy all of node_modules to rented machines.
import { execFileSync, spawnSync } from 'node:child_process';
import { mkdirSync, mkdtempSync, readFileSync, realpathSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const MISTAKES = new Map(Object.entries({
	'used before it is set': [2448, 2449, 2729],
	// TypeScript words an unknown name differently when it can guess what was meant, such as a forgotten `this.`.
	'unknown name': [2304, 2552, 2580, 2581, 2582, 2583, 2584, 2591, 2592, 2593, 2662, 2663, 2693, 18004],
	'same field written twice': [1117, 1119],
	'name declared twice': [2300, 2393, 2440, 2451, 2492, 2528],
}).flatMap(([mistake, codes]) => codes.map(code => [`TS${code}`, mistake])));

// One of each mistake, checked with the real files. If any goes unreported the checker did not do its job, for example
// because it stopped at a file it could not parse, and a clean result would mean nothing. `status` exists in a browser
// and not in Node.
const PROBE = 'sure-mistakes-probe.mjs';
const PROBE_TEXT = `console.log(early); const early = 1;
console.log(status);
console.log({ field: 1, field: 2 });
class Twice { run() { return 1; } run() { return 2; } }
console.log(Twice);
`;

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const modules = path.join(root, 'coordinator/node_modules');
const files = execFileSync('git', ['ls-files', '-z', '--cached', '--others', '--exclude-standard', '--', 'coordinator/*.mjs', 'scripts/*.mjs'], { cwd: root, encoding: 'utf8' }).split('\0').filter(Boolean);
const copy = mkdtempSync(path.join(realpathSync.native(tmpdir()), 'sure-mistakes-'));
let output;
try {
	for (const file of files) {
		mkdirSync(path.dirname(path.join(copy, file)), { recursive: true });
		// These replacements keep every line number. TypeScript refuses `?.#field`, which Node accepts; it would read types
		// out of /** comments, where an unknown name is not a mistake in the program; and @ts- comments switch it off.
		writeFileSync(path.join(copy, file), readFileSync(path.join(root, file), 'utf8').replaceAll('?.#', '.#').replace(/\/\*\*(?!\/)/g, '/* ').replaceAll('@ts-', '@ts_'));
	}
	writeFileSync(path.join(copy, PROBE), PROBE_TEXT);
	writeFileSync(path.join(copy, 'tsconfig.json'), JSON.stringify({
		compilerOptions: { allowJs: true, checkJs: true, noEmit: true, strict: false, skipLibCheck: true, target: 'esnext', lib: ['esnext'], module: 'nodenext', maxNodeModuleJsDepth: 0,
			types: ['node'], typeRoots: [path.join(modules, '@types')] },
		files: [PROBE, ...files],
	}));
	const run = spawnSync(process.execPath, [path.join(modules, 'typescript/bin/tsc'), '--pretty', 'false', '-p', copy], { cwd: copy, encoding: 'utf8', maxBuffer: 1 << 28 });
	output = `${run.stdout}${run.stderr}${run.error ?? ''}`;
} finally {
	rmSync(copy, { recursive: true, force: true });
}

const reports = [...output.matchAll(/^(.+?)\((\d+),\d+\): error (TS\d+): (.*)$/gm)]
	.map(([, file, line, code, text]) => ({ file, line, mistake: MISTAKES.get(code), text }));
const seen = new Set(reports.filter(report => report.file === PROBE).map(report => report.mistake));
const missed = [...new Set(MISTAKES.values())].filter(mistake => !seen.has(mistake));
if (missed.length) {
	console.error(`The check did not work: it missed its own examples of: ${missed.join(', ')}. Run npm ci in coordinator. TypeScript said:\n${output.slice(0, 4000)}`);
	process.exit(2);
}
const found = reports.filter(report => report.mistake && report.file !== PROBE);
for (const { file, line, mistake, text } of found) console.error(`${file}:${line}: ${mistake}: ${text}`);
console.log(`${files.length} files checked, ${found.length} sure mistakes`);
process.exit(found.length ? 1 : 0);
