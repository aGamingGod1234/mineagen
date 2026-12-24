#!/usr/bin/env node
// Which of two builds finishes more walks and digs in random places neither has seen? No model call; about 325
// machine-minutes for 400 places, about 55 minutes of clock on 6 machines.
//   node scripts/quality/compare-places.mjs --old REF --new REF --batch FRESH_NAME --vms N --out FRESH_DIR
//        [--places 400] [--pool ORDERS.jsonl] [--old-jar JAR] [--new-jar JAR] [--snapshot IMAGE] [--dry-run]
// A jar not given is the one CI built for that commit. Each side also runs its own coordinator code, because the body's
// default reflexes come from there; the test itself is this checkout's on both sides. The old build surveys the places,
// then both play each world side by side on one machine. When not to use it: README.md "Random places".
import { execFileSync, spawn } from 'node:child_process';
import { createHash } from 'node:crypto';
import { existsSync } from 'node:fs';
import { cp, mkdir, mkdtemp, readFile, readdir, rm, writeFile } from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { BUNDLE_PATHS } from './lib/boat-pool.mjs';
import { compareLines, comparePlaces, ordersByType } from './lib/random-places.mjs';

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../..'), argv = process.argv.slice(2);
const flag = (name, fallback = null) => { const at = argv.indexOf(name); return at < 0 ? fallback : argv[at + 1]; };
const USAGE = 'Usage: compare-places.mjs --old REF --new REF --batch FRESH_NAME --vms N --out FRESH_DIR [--places 400] [--pool ORDERS.jsonl] [--old-jar JAR] [--new-jar JAR] [--snapshot IMAGE] [--dry-run]';
const fail = message => { console.error(message); process.exit(2); };
if (argv.includes('--help')) { console.log(USAGE); process.exit(0); }
for (const name of ['--old', '--new', '--batch', '--vms', '--out']) if (!flag(name)) fail(`${name} is missing\n${USAGE}`);
const out = path.resolve(flag('--out')), dry = argv.includes('--dry-run'), places = Number(flag('--places', 400)), vms = Number(flag('--vms'));
const pool = path.resolve(flag('--pool') ?? path.join(process.env.ARENA_PRIVATE_INPUTS ?? '', 'random-places', 'pool.jsonl'));
if (!existsSync(pool)) fail(`no recorded orders at ${pool}: set ARENA_PRIVATE_INPUTS or give --pool`);
if (!(places > 0 && vms > 0)) fail(USAGE);
if (existsSync(out) && (await readdir(out)).length) fail(`${out} is not empty`);

const TOOL = ['scripts/quality/test-random-places-live.mjs', 'scripts/quality/lib/random-places.mjs', 'scripts/quality/lib/breakdowns.mjs'];
const test = path.join(root, TOOL[0]), git = (...args) => execFileSync('git', ['-C', root, ...args], { encoding: 'utf8', maxBuffer: 1 << 26 }).trim();
const run = (file, args) => new Promise((done, reject) => spawn(process.execPath, [file, ...args], { cwd: root, stdio: 'inherit' }).on('error', reject).on('exit', done));
/** The jar CI built for a commit: the newest finished Coordinator run's Minecraft 26.3 artifact. */
async function builtJar(commit, to) {
	const runs = JSON.parse(execFileSync('gh', ['run', 'list', '--workflow', 'coordinator.yml', '--commit', commit, '--status', 'success', '--limit', '1', '--json', 'databaseId'], { cwd: root, encoding: 'utf8' }));
	if (!runs.length) fail(`CI has no finished build of ${commit}; give its jar with --old-jar or --new-jar`);
	execFileSync('gh', ['run', 'download', String(runs[0].databaseId), '-n', 'mineagen-mc26.3', '-D', to], { cwd: root, stdio: 'inherit' });
	const found = (await readdir(to, { recursive: true })).find(name => /(^|\/)mineagen-(?!voice)[^/]*\.jar$/.test(name));
	return found ? path.join(to, found) : fail(`CI's build of ${commit} holds no jar`);
}
/** One side's code, as the machine unpacks it: the commit's own, with this checkout's copy of the test laid over it. */
async function packCode(commit, to) {
	const work = await mkdtemp(path.join(os.tmpdir(), 'compare-places-'));
	try {
		const has = BUNDLE_PATHS.filter(name => { try { git('cat-file', '-e', `${commit}:${name}`); return true; } catch { return false; } });
		execFileSync('tar', ['x', '-C', work], { input: execFileSync('git', ['-C', root, 'archive', commit, ...has], { maxBuffer: 1 << 29 }) });
		for (const file of TOOL) { await mkdir(path.dirname(path.join(work, file)), { recursive: true }); await cp(path.join(root, file), path.join(work, file)); }
		execFileSync('tar', ['czf', to, '-C', work, '.']);
	} finally { await rm(work, { recursive: true, force: true }); }
}

await mkdir(path.join(out, 'inputs'), { recursive: true });
const sides = {};
for (const side of ['old', 'new']) {
	const commit = git('rev-parse', '--verify', `${flag(`--${side}`)}^{commit}`), jar = path.join(out, 'inputs', `${side}.jar`), code = path.join(out, 'inputs', `${side}-code.tgz`);
	await cp(flag(`--${side}-jar`) ?? await builtJar(commit, path.join(out, 'inputs', `ci-${side}`)), jar);
	await packCode(commit, code);
	sides[side] = { commit, jar, code, sha256: createHash('sha256').update(await readFile(jar)).digest('hex') };
}
await writeFile(path.join(out, 'sides.json'), JSON.stringify({ batch: flag('--batch'), places, tool: git('rev-parse', 'HEAD'), toolChanged: Boolean(git('status', '--porcelain', '--', ...TOOL)), ...sides }, null, 2));

const draw = path.join(out, 'draw.json'), frozen = path.join(out, 'places.json'), lines = path.join(out, 'survey.txt'), playLines = path.join(out, 'play.txt');
const worldsOf = async file => JSON.parse(await readFile(file, 'utf8')).worlds.map(world => world.world);
const command = (side, file, world, extra = '') => `FIXTURE_TICK_RATE=60 node scripts/quality/play-from-code.mjs ${sides[side].code} ${TOOL[0]} ${file} $OUT $JAR --world ${world}${extra}`;
const batch = async (name, file, arms) => await run(path.join(root, 'scripts/quality/room-batch.mjs'), ['--commands', file, ...arms.flatMap(side => ['--arm', `${side}=${sides[side].jar}`]),
	'--pool', 'boat', '--vms', String(vms), '--out', path.join(out, name), '--play-all', ...(flag('--snapshot') ? ['--snapshot', flag('--snapshot')] : []), ...(dry ? ['--dry-run'] : [])]);
// About one place in twenty has no fitting start and is dropped by the survey, before either side plays it.
if (await run(test, ['--draw', pool, '--batch', flag('--batch'), '--places', String(Math.ceil(places * 1.05 / 8) * 8), '--out', draw])) fail('the draw failed');
await writeFile(lines, (await worldsOf(draw)).map(world => `@${world} ${command('old', draw, world, ' --survey')}`).join('\n') + '\n');
if (dry) { await batch('survey', lines, ['old']); console.log(`${(await worldsOf(draw)).length} worlds drawn; nothing started`); process.exit(0); }
await batch('survey', lines, ['old']);
if (await run(test, ['--freeze', draw, path.join(out, 'survey', 'old', 'result.json'), '--out', frozen])) fail('the survey gave no places');
await writeFile(playLines, (await worldsOf(frozen)).flatMap(world => ['old', 'new'].map(side => `@${world}:${side} ${command(side, frozen, world)}`)).join('\n') + '\n');
await batch('play', playLines, ['old', 'new']);

const names = JSON.parse(await readFile(frozen, 'utf8')).worlds.flatMap(world => world.places.map(place => place.id));
const [a, b] = await Promise.all(['old', 'new'].map(async side => new Map(JSON.parse(await readFile(path.join(out, 'play', side, 'result.json'), 'utf8')).map(row => [row.name, row]))));
const result = { ...comparePlaces(names, a, b), byType: { old: ordersByType(a), new: ordersByType(b) } };
await writeFile(path.join(out, 'compare.json'), JSON.stringify(result, null, 2));
console.log(compareLines(result).join('\n'));
process.exit(result.invalid ? 3 : 0);
