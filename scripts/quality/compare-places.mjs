#!/usr/bin/env node
// Which builds finish more walks and digs than main in random places none has seen? Main plus one to four sides, no model
// call. About 160 machine-minutes a side for 400 places, main included: main and one side take about 55 minutes on 6 machines.
//   node scripts/quality/compare-places.mjs --round ROUND.json --vms N --out FRESH_DIR [--pool ORDERS.jsonl] [--snapshot IMAGE] [--dry-run]
//   node scripts/quality/compare-places.mjs --old REF --new REF --batch FRESH_NAME [--places 400] --vms N --out FRESH_DIR ...
// ROUND.json: { "batch": "FRESH_NAME", "places": 400 | "DRAW.json" | "PLACES.json", "look": false,
//               "main": { "ref": "COMMIT" }, "sides": { "NAME": { "ref": "COMMIT", "switches": { "travel.gazeGuard": "off" },
//                 "orders": [{ "type": "travel_to", "when": { "build": false }, "set": { "build": true } }] } } }
//   node scripts/quality/compare-places.mjs --score DIR     reads a played folder again; starts nothing
// `switches` are named as in coordinator/src/switches.mjs of the side's own commit, on or off (or the value the switch takes).
// `orders` is a fixed rule for the orders that side is given, for a change that sends
// other orders than the recorded ones; null in `when` means not given, null in `set` leaves the setting out. `look` is a
// first look: numbers, no verdict, up to six sides. `"combined": true` marks the round of everything kept together, which
// is judged over all orders only; `"mainDiedOf": ["zombie"]` what main died of in earlier random places, so a side's
// death is called new only when main never showed it. `builtOn` is a places file a side was made on; the report also gives
// its count without those. `jar` beside `ref` names a jar; otherwise it is the one CI built for that commit.
// Each side runs its own commit's coordinator code, because the body's default reflexes come from there; the test itself
// is this checkout's on every side. Main surveys the places, then every side plays each world close together in time.
// When not to use it: README.md "Random places".
import { execFileSync, spawn } from 'node:child_process';
import { createHash } from 'node:crypto';
import { existsSync } from 'node:fs';
import { cp, mkdir, mkdtemp, readFile, readdir, rm, writeFile } from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { BUNDLE_PATHS } from './lib/boat-pool.mjs';
import { judgeSide, orderRuleProblem, ordersByType, seatPlan, sideLines, withoutTurnedBack } from './lib/random-places.mjs';
import { mergeSwitchRecords } from './lib/switch-record.mjs';

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../..'), argv = process.argv.slice(2);
const flag = (name, fallback = null) => { const at = argv.indexOf(name); return at < 0 ? fallback : argv[at + 1]; };
const USAGE = 'Usage: compare-places.mjs (--round ROUND.json | --old REF --new REF --batch FRESH_NAME [--places 400]) --vms N --out FRESH_DIR [--pool ORDERS.jsonl] [--old-jar JAR] [--new-jar JAR] [--snapshot IMAGE] [--machines ID,...] [--dry-run] | --score DIR';
const fail = message => { console.error(message); process.exit(2); };
if (argv.includes('--help')) { console.log(USAGE); process.exit(0); }
const json = async file => JSON.parse(await readFile(file, 'utf8'));
const scoring = flag('--score') ? path.resolve(flag('--score')) : null;
const round = scoring ? await json(path.join(scoring, 'round.json')) : flag('--round') ? await json(flag('--round')) : { batch: flag('--batch'), places: Number(flag('--places', 400)), main: { ref: flag('--old'), jar: flag('--old-jar') ?? undefined }, sides: { new: { ref: flag('--new'), jar: flag('--new-jar') ?? undefined } } };
const names = Object.keys(round.sides ?? {}), builds = { main: round.main, ...round.sides }, vms = scoring ? 1 : Number(flag('--vms'));
if (!(scoring ?? flag('--out')) || !(vms > 0) || !round.batch) fail(USAGE);
if (names.length < 1 || names.length > (round.look === true ? 6 : 4) || names.includes('main') || names.some(name => !/^[a-z][a-z0-9-]*$/.test(name))) fail('a round has one to four sides beside main (a first look up to six), named in small letters, digits and dashes');
for (const [name, side] of Object.entries(builds)) {
	if (!side?.ref) fail(`${name} has no ref\n${USAGE}`);
	const strange = Object.keys(side).find(key => !['ref', 'jar', 'switches', 'orders', 'builtOn'].includes(key));
	if (strange) fail(`${name}: ${strange} is not a setting of a side`);
	const wrong = orderRuleProblem(side.orders ?? []);
	if (wrong) fail(`${name}: ${wrong}`);
}
if (builds.main.orders?.length) fail('main plays the recorded orders as they are');
const builtOn = {};
for (const name of names) if (round.sides[name].builtOn) builtOn[name] = new Set((await json(round.sides[name].builtOn)).worlds.flatMap(world => world.places.map(place => place.id)));
const out = scoring ?? path.resolve(flag('--out')), dry = argv.includes('--dry-run'), look = round.look === true;
if (!scoring && existsSync(out) && (await readdir(out)).length) fail(`${out} is not empty`);
// A number draws new places; a file holds places drawn, or surveyed, before.
const given = typeof round.places === 'string' ? await json(round.places) : null, surveyed = Boolean(given?.worlds.every(world => world.places.every(place => place.start)));
const pool = path.resolve(flag('--pool') ?? path.join(process.env.ARENA_PRIVATE_INPUTS ?? '', 'random-places', 'pool.jsonl'));
if (!given && !(round.places > 0)) fail('places is a number, or a file of drawn or surveyed places');
if (!scoring && !given && !existsSync(pool)) fail(`no recorded orders at ${pool}: set ARENA_PRIVATE_INPUTS or give --pool`);

const TOOL = ['scripts/quality/test-random-places-live.mjs', 'scripts/quality/lib/random-places.mjs', 'scripts/quality/lib/breakdowns.mjs'];
const test = path.join(root, TOOL[0]), git = (...args) => execFileSync('git', ['-C', root, ...args], { encoding: 'utf8', maxBuffer: 1 << 26 }).trim();
const run = (file, args) => new Promise((done, reject) => spawn(process.execPath, [file, ...args], { cwd: root, stdio: 'inherit' }).on('error', reject).on('exit', done));
/** The jar CI built for a commit: the newest finished Coordinator run's Minecraft 26.3 artifact. */
async function builtJar(commit, to) {
	const runs = JSON.parse(execFileSync('gh', ['run', 'list', '--workflow', 'coordinator.yml', '--commit', commit, '--status', 'success', '--limit', '1', '--json', 'databaseId'], { cwd: root, encoding: 'utf8' }));
	if (!runs.length) fail(`CI has no finished build of ${commit}; give the side its jar`);
	execFileSync('gh', ['run', 'download', String(runs[0].databaseId), '-n', 'mineagen-mc26.3', '-D', to], { cwd: root, stdio: 'inherit' });
	const found = (await readdir(to, { recursive: true })).find(name => /(^|\/)mineagen-(?!voice)[^/]*\.jar$/.test(name));
	return found ? path.join(to, found) : fail(`CI's build of ${commit} holds no jar`);
}
/** How a side's switches are set for its run: { env }, with the ones the mod reads as Java properties in REPLAY_JAVA_OPTS. */
async function switchEnv(work, name, wanted) {
	if (!Object.keys(wanted).length) return {};
	const { SWITCHES } = await import(pathToFileURL(path.join(work, 'coordinator/src/switches.mjs'))), env = {}, java = [];
	for (const [key, value] of Object.entries(wanted)) {
		const entry = SWITCHES.find(item => item.name === key);
		if (!entry) fail(`${name}: its commit has no switch ${key}`);
		// Each reader has its own word for on: the first one it takes.
		const raw = entry.parser.kind === 'boolean' ? ['on', 'off', 'true', 'false', '1', '0'].find(word => entry.parser.parse(word) === (value === 'on')) : String(value);
		if (raw === undefined || entry.parser.kind === 'boolean' && !['on', 'off'].includes(value)) fail(`${name}: ${key} cannot be set to ${value}`);
		if (entry.env) env[entry.env] = raw; else java.push(`-D${entry.property}=${raw}`);
	}
	return java.length ? { ...env, REPLAY_JAVA_OPTS: java.join(' ') } : env;
}
/** One side's code, as the machine unpacks it: the commit's own, with this checkout's copy of the test and the side's settings laid over it. */
async function packCode(commit, to, { switches, ...side }) {
	const work = await mkdtemp(path.join(os.tmpdir(), 'compare-places-'));
	try {
		const has = BUNDLE_PATHS.filter(name => { try { git('cat-file', '-e', `${commit}:${name}`); return true; } catch { return false; } });
		execFileSync('tar', ['x', '-C', work], { input: execFileSync('git', ['-C', root, 'archive', commit, ...has], { maxBuffer: 1 << 29 }) });
		for (const file of TOOL) { await mkdir(path.dirname(path.join(work, file)), { recursive: true }); await cp(path.join(root, file), path.join(work, file)); }
		await writeFile(path.join(work, 'side.json'), JSON.stringify({ ...side, env: await switchEnv(work, side.name, switches) }));
		execFileSync('tar', ['czf', to, '-C', work, '.']);
	} finally { await rm(work, { recursive: true, force: true }); }
}

await mkdir(path.join(out, 'inputs'), { recursive: true });
const sides = scoring ? round.builds : {}, jars = new Map();
if (!scoring) for (const [name, { ref, jar: own, switches = {}, orders = [] }] of Object.entries(builds)) {
	const commit = git('rev-parse', '--verify', `${ref}^{commit}`), jar = path.join(out, 'inputs', `${name}.jar`), code = path.join(out, 'inputs', `${name}-code.tgz`);
	if (!own && !jars.has(commit)) jars.set(commit, await builtJar(commit, path.join(out, 'inputs', `ci-${name}`)));
	await cp(own ?? jars.get(commit), jar);
	await packCode(commit, code, { name, switches, orders });
	sides[name] = { commit, jar, code, switches, orders, sha256: createHash('sha256').update(await readFile(jar)).digest('hex') };
}
if (!scoring) await writeFile(path.join(out, 'round.json'), JSON.stringify({ ...round, look, tool: git('rev-parse', 'HEAD'), toolChanged: Boolean(git('status', '--porcelain', '--', ...TOOL)), builds: sides }, null, 2));

const draw = path.join(out, 'draw.json'), frozen = path.join(out, 'places.json');
const worldsOf = async file => (await json(file)).worlds.map(world => world.world);
const command = (side, file, world, extra = '') => `FIXTURE_TICK_RATE=60 node scripts/quality/play-from-code.mjs ${sides[side].code} ${TOOL[0]} ${file} $OUT ${sides[side].jar} --world ${world}${extra}`;
const batch = async (name, arms, lines) => {
	await writeFile(path.join(out, `${name}.txt`), lines.join('\n') + '\n');
	return await run(path.join(root, 'scripts/quality/room-batch.mjs'), ['--commands', path.join(out, `${name}.txt`), ...arms.flatMap(arm => ['--arm', `${arm}=${sides.main.jar}`]), '--pool', 'boat', '--vms', String(vms), '--out', path.join(out, name), '--play-all',
		...['--snapshot', '--machines'].flatMap(name => flag(name) ? [name, flag(name)] : []), ...(dry ? ['--dry-run'] : [])]);
};
if (scoring) { /* surveyed already */ } else if (surveyed) await writeFile(frozen, JSON.stringify(given));
else {
	// About one place in twenty has no fitting start and is dropped by the survey, before any side plays it.
	if (given) await writeFile(draw, JSON.stringify(given));
	else if (await run(test, ['--draw', pool, '--batch', round.batch, '--places', String(Math.ceil(round.places * 1.05 / 8) * 8), '--out', draw])) fail('the draw failed');
	await batch('survey', ['main'], (await worldsOf(draw)).map(world => `@${world} ${command('main', draw, world, ' --survey')}`));
	if (!dry && await run(test, ['--freeze', draw, path.join(out, 'survey', 'main', 'result.json'), '--out', frozen])) fail('the survey gave no places');
}
const worlds = await worldsOf(existsSync(frozen) ? frozen : draw), seats = seatPlan(worlds, Object.keys(sides), round.batch);
// An empty last seat surveys a world again, which plays no order and is never read.
if (!scoring) await batch('play', ['left', 'right'], seats.flatMap(({ room, seats: pair }) => pair.map((seat, i) => `@${room}:${i ? 'right' : 'left'} ${command(seat?.side ?? 'main', existsSync(frozen) ? frozen : draw, seat?.world ?? worlds[0], seat ? '' : ' --survey')}`)));
if (dry) { console.log(`${worlds.length} worlds, ${seats.length} rooms of two servers; nothing started`); process.exit(0); }

const rows = Object.fromEntries(Object.keys(sides).map(name => [name, new Map()])), records = Object.fromEntries(Object.keys(sides).map(name => [name, []]));
for (const { room, seats: pair } of seats) for (const [i, seat] of pair.entries()) {
	const at = path.join(out, 'play', 'rooms', room, i ? 'right' : 'left');
	if (!seat || !existsSync(path.join(at, 'result.json'))) continue; // a seat that never came home: its places count as lost
	for (const row of await json(path.join(at, 'result.json'))) {
		if (row.world !== seat.world || (row.side ?? seat.side) !== seat.side) fail(`${room} played ${row.side} in ${row.world}, not ${seat.side} in ${seat.world}`);
		rows[seat.side].set(row.name, withoutTurnedBack(row));
	}
	records[seat.side].push((await json(path.join(at, 'result-summary.json')).catch(() => ({}))).switches ?? null);
}
/** The switches a side's servers and coordinator code said they played with, as name=value. */
const switchesOf = name => { const { coordinator, server } = mergeSwitchRecords(records[name]); return new Set([...coordinator, ...server].flatMap(line => line.split(/\s+/)).filter(word => word.includes('=')).map(word => word.replace(/(@env|@property|\?)$/, ''))); };
const places = (await json(frozen)).worlds.flatMap(world => world.places.map(place => place.id)), report = {}, mainSwitches = switchesOf('main');
for (const name of names) {
	const differs = [...switchesOf(name)].filter(word => !mainSwitches.has(word)), judged = judgeSide(places, rows.main, rows[name], { combined: round.combined === true, mainDiedOf: round.mainDiedOf ?? [] });
	// A side whose switch never took is another bot than the one asked about.
	const unset = Object.keys(sides[name].switches).filter(key => !differs.some(word => word.startsWith(`${key}=`)));
	if (unset.length) Object.assign(judged, { invalid: `not played with ${unset.join(', ')} changed`, verdict: 'INVALID' });
	report[name] = { ...judged, switches: differs, ...(builtOn[name] ? { unseen: judgeSide(places.filter(id => !builtOn[name].has(id)), rows.main, rows[name]) } : {}), byType: { main: ordersByType(rows.main), side: ordersByType(rows[name]) } };
}
await writeFile(path.join(out, 'rows.json'), JSON.stringify(Object.fromEntries(Object.entries(rows).map(([name, map]) => [name, [...map.values()]]))));
await writeFile(path.join(out, 'compare.json'), JSON.stringify(report, null, 2));
console.log(names.flatMap(name => [...sideLines(name, report[name], { look }), ...(report[name].unseen ? [`  without the places it was built on: main ${report[name].unseen.finishedA}%, ${name} ${report[name].unseen.finishedB}% (p ${report[name].unseen.p}) over ${report[name].unseen.places}`] : []), `  switches unlike main's: ${report[name].switches.join(' ') || 'none'}`]).join('\n'));
process.exit(names.some(name => report[name].invalid) ? 3 : 0);
