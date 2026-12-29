#!/usr/bin/env node
// Which builds finish more walks and digs than main in random places none has seen? Main plus one to four sides, no model
// call. About 160 machine-minutes a side for 400 places, main included: main and one side take about 55 minutes on 6 machines.
//   node scripts/quality/compare-places.mjs --round ROUND.json --vms N --out FRESH_DIR [--pool ORDERS.jsonl] [--snapshot IMAGE] [--dry-run]
//   node scripts/quality/compare-places.mjs --old REF --new REF --batch FRESH_NAME [--places 400] --vms N --out FRESH_DIR ...
// ROUND.json: { "batch": "FRESH_NAME", "places": 400 | "DRAW.json" | "PLACES.json", "look": false,
//               "main": { "ref": "COMMIT" }, "sides": { "NAME": { "ref": "COMMIT", "switches": { "travel.gazeGuard": "off" },
//                 "orders": [{ "type": "travel_to", "when": { "build": false }, "set": { "build": true } }] } } }
//   node scripts/quality/compare-places.mjs --score DIR     reads a played folder again by today's rules; starts and writes nothing
// `"quick": true` plays on ground made once a machine and as fast as the machine goes, at about 40% of the cost. It missed its
// proof (first orders ended differently at 3.5% of 403 places, limit 3%), so it gives no verdict and no share of its own: only a
// sieve between sides that all play that way (places-queue.mjs).
// `asWritten` beside `ref` is a module, asWritten({ game, id, type, order, o }), that gives each recorded order back as the side's own code would
// write it now. Such a side has other orders than main, so it gets numbers and never a verdict; play the same build with the recorded orders beside it.
// `switches` are named as in coordinator/src/switches.mjs of the side's own commit, on or off (or the value the switch takes).
// `orders` is a fixed rule for the orders that side is given, for a change that sends
// other orders than the recorded ones; null in `when` means not given, null in `set` leaves the setting out. `look` is a
// first look: numbers, no verdict, up to six sides. `"combined": true` marks the round of everything kept together, which
// is judged over all orders only; `"mainDiedOf": ["zombie"]` what main died of in earlier random places, so a side's
// death is called new only when main never showed it. `builtOn` is a places file a side was made on; the report also gives
// its count without those, and a round's verdict leaves them out. `jar` beside `ref` names a jar; otherwise it is the one CI built, which it keeps
// for three days and only for commits on main.
// `"base": "version-3am"` measures against another build than the bot on main: it stands under `main`, may have switches, and is printed by that name.
// Each side runs its own commit's coordinator code, because the body's default reflexes come from there; the test itself
// and every script it uses are this checkout's on every side. Main surveys the places, then every side plays each world close together in time.
// When not to use it: README.md "Random places".
import { execFileSync, spawn } from 'node:child_process';
import { createHash } from 'node:crypto';
import { existsSync } from 'node:fs';
import { cp, mkdir, mkdtemp, readFile, readdir, rm, writeFile } from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import { isDeepStrictEqual } from 'node:util';
import { fileURLToPath } from 'node:url';
import { packCode, scriptsOf, TOOL } from './lib/places-side.mjs';
import { asCounted, judgeSide, lostServers, orderRuleProblem, ordersByType, playPlan, seatPlan, sideLines, sieved, switchesNotTaken } from './lib/random-places.mjs';
import { mergeSwitchRecords } from './lib/switch-record.mjs';
import { SWITCHES as HERE } from '../../coordinator/src/switches.mjs';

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
	const strange = Object.keys(side).find(key => !['ref', 'jar', 'switches', 'orders', 'builtOn', 'asWritten'].includes(key));
	if (strange) fail(`${name}: ${strange} is not a setting of a side`);
	const wrong = orderRuleProblem(side.orders ?? []);
	if (wrong) fail(`${name}: ${wrong}`);
}
if (round.base !== undefined && !/^[a-z][a-z0-9-]*$/.test(round.base) || round.base === 'main' || names.includes(round.base)) fail('base is a name of its own in small letters, digits and dashes');
if (builds.main.asWritten || builds.main.orders?.length || (!round.base && Object.keys(builds.main.switches ?? {}).length)) fail('main plays as it is: no order rule, no orders of its own and no switches (a build with switches needs a `base` name)');
const out = scoring ?? path.resolve(flag('--out')), builtOnCopy = name => path.join(out, 'inputs', `${name}-built-on.json`), builtOn = {};
// Scoring again reads the round's own copies: the files it was started with may be gone.
for (const name of names) if (round.sides[name].builtOn) builtOn[name] = new Set((await json(scoring && existsSync(builtOnCopy(name)) ? builtOnCopy(name) : round.sides[name].builtOn)).worlds.flatMap(world => world.places.map(place => place.id)));
const dry = argv.includes('--dry-run'), look = round.look === true, quick = round.quick === true;
if (!scoring && existsSync(out) && (await readdir(out)).length) fail(`${out} is not empty`);
// A number draws new places; a file holds places drawn, or surveyed, before.
const given = !scoring && typeof round.places === 'string' ? await json(round.places) : null, surveyed = Boolean(given?.worlds.every(world => world.places.every(place => place.start)));
const pool = path.resolve(flag('--pool') ?? path.join(process.env.ARENA_PRIVATE_INPUTS ?? '', 'random-places', 'pool.jsonl'));
if (!scoring && !given && !(round.places > 0)) fail('places is a number, or a file of drawn or surveyed places');
if (!scoring && !given && !existsSync(pool)) fail(`no recorded orders at ${pool}: set ARENA_PRIVATE_INPUTS or give --pool`);

const test = path.join(root, TOOL[0]), lost = (rows, of) => rows / of > 0.05, git = (...args) => execFileSync('git', ['-C', root, ...args], { encoding: 'utf8', maxBuffer: 1 << 26 }).trim();
const run = (file, args) => new Promise((done, reject) => spawn(process.execPath, [file, ...args], { cwd: root, stdio: 'inherit' }).on('error', reject).on('exit', done));
/** The jar CI built for a commit: the newest finished Coordinator run's Minecraft 26.3 artifact. */
async function builtJar(commit, to) {
	const runs = JSON.parse(execFileSync('gh', ['run', 'list', '--workflow', 'coordinator.yml', '--commit', commit, '--status', 'success', '--limit', '1', '--json', 'databaseId'], { cwd: root, encoding: 'utf8' }));
	if (!runs.length) fail(`CI has no finished build of ${commit}; give the side its jar`);
	try {
	execFileSync('gh', ['run', 'download', String(runs[0].databaseId), '-n', 'mineagen-mc26.3', '-D', to], { cwd: root, stdio: 'inherit' });
	} catch { fail(`CI keeps no jar of ${commit} (only commits on main have one, for three days); give the side its jar`); }
	const found = (await readdir(to, { recursive: true })).find(name => /(^|\/)mineagen-(?!voice)[^/]*\.jar$/.test(name));
	return found ? path.join(to, found) : fail(`CI's build of ${commit} holds no jar`);
}
if (!scoring) await mkdir(path.join(out, 'inputs'), { recursive: true });
const sides = scoring ? round.builds : {}, jars = new Map();
if (!scoring) for (const [name, { ref, jar: own, switches = {}, orders = [], asWritten }] of Object.entries(builds)) {
	const commit = git('rev-parse', '--verify', `${ref}^{commit}`), jar = path.join(out, 'inputs', `${name}.jar`), code = path.join(out, 'inputs', `${name}-code.tgz`);
	if (!own && !jars.has(commit)) jars.set(commit, await builtJar(commit, path.join(out, 'inputs', `ci-${name}`)));
	await cp(own ?? jars.get(commit), jar);
	await packCode(commit, code, { name, switches, orders, asWritten }).catch(error => fail(error.message));
	sides[name] = { commit, jar, code, switches, orders, ...(asWritten ? { asWritten: createHash('sha256').update(await readFile(asWritten)).digest('hex') } : {}), sha256: createHash('sha256').update(await readFile(jar)).digest('hex') };
}
if (!scoring) for (const name of Object.keys(builtOn)) await cp(round.sides[name].builtOn, builtOnCopy(name));
if (!scoring) await writeFile(path.join(out, 'round.json'), JSON.stringify({ ...round, look, quick, tool: git('rev-parse', 'HEAD'), toolChanged: Boolean(git('status', '--porcelain', '--', ...await scriptsOf(TOOL))), builds: sides }, null, 2));

const draw = path.join(out, 'draw.json'), frozen = path.join(out, 'places.json');
const worldsOf = async file => (await json(file)).worlds.map(world => world.world);
const command = (side, file, world, extra = '') => `RANDOM_PLACES_GROUND=fresh FIXTURE_TICK_RATE=60 node scripts/quality/play-from-code.mjs ${sides[side].code} ${TOOL[0]} ${file} $OUT ${sides[side].jar} --world ${world}${extra}`;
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
	const drawn = await worldsOf(draw), survey = async (name, list) => await batch(name, ['main'], list.map(world => `@${world} ${command('main', draw, world, ' --survey')}`));
	const surveyOf = async () => (await Promise.all(['survey', 'survey-again'].map(name => json(path.join(out, name, 'main', 'result.json')).catch(() => [])))).flat();
	const surveyedIn = (rows, world) => rows.some(row => row.world === world && !row.error);
	await survey('survey', drawn);
	if (!dry) {
		let rows = await surveyOf(), gone = drawn.filter(world => !surveyedIn(rows, world));
		if (gone.length) { await survey('survey-again', gone); rows = (await surveyOf()).filter((row, i, all) => !row.error || !all.some(other => other.name === row.name && !other.error)); gone = drawn.filter(world => !surveyedIn(rows, world)); }
		if (lost(gone.length, drawn.length)) fail(`the survey of ${gone.length} of ${drawn.length} worlds gave no place`);
		await writeFile(path.join(out, 'survey.json'), JSON.stringify(rows));
		if (await run(test, ['--freeze', draw, path.join(out, 'survey.json'), '--out', frozen])) fail('the survey gave no places');
	}
}
const worlds = await worldsOf(existsSync(frozen) ? frozen : draw), sideNames = Object.keys(sides), orders = existsSync(frozen) ? frozen : draw, SERVERS = ['left', 'right'];
// The quick way plays as fast as the machine goes: a clock a busy machine cannot hold makes the server run after it once it is set back.
const rooms = quick ? playPlan(worlds, sideNames, round.batch) : null, seats = quick ? [] : seatPlan(worlds, sideNames, round.batch);
const cameHome = at => ['result.json', 'result-summary.json'].every(file => existsSync(path.join(at, file)));
/** Every side in every world: its room, and the folders its first try and its replays leave. */
const plays = quick
	? Object.entries(rooms).flatMap(([room, list]) => list.map(play => ({ ...play, room, tries: ['', '.again'].flatMap(again => SERVERS.map(server => path.join('play', 'rooms', room, server, `${play.world}-${play.side}${again}`))).concat(['', '.again'].flatMap(again => SERVERS.map(server => path.join('play-again', 'rooms', room, server, `${play.world}-${play.side}${again}`)))) })))
	: seats.flatMap(({ room, seats: pair }) => pair.flatMap((seat, i) => seat ? [{ ...seat, room, tries: ['play', 'play-again'].map(name => path.join(name, 'rooms', room, SERVERS[i])) }] : []));
/** Where a play's finished results came home (the summary is written last), or null when no try did. */
const homeOf = play => play.tries.map(at => path.join(out, at)).find(cameHome) ?? null;
const play = async (name, only) => {
	const wanted = new Set(only.map(one => one.room));
	if (!quick) return await batch(name, SERVERS, seats.filter(({ room }) => wanted.has(room)).flatMap(({ room, seats: pair }) => pair.map((seat, i) => `@${room}:${SERVERS[i]} ${command(seat?.side ?? 'main', orders, seat?.world ?? worlds[0], seat ? '' : ' --survey')}`))); // an empty last seat surveys a world again, which plays no order and is never read
	const builds = Object.entries(sides).map(([side, { code, jar }]) => `--side ${side} ${code} ${jar}`).join(' ');
	return await batch(name, SERVERS, [...wanted].map(room => `@${room} FIXTURE_TICK_RATE=sprint node scripts/quality/play-places.mjs ${orders} $OUT --plays ${only.filter(one => one.room === room).map(one => `${one.world}:${one.side}`).join(',')} ${builds}`));
};
if (!scoring) {
	await play('play', plays);
	// A lost server takes eight places of one side at once. Those play once more before anything is read; a result that came home is never replaced.
	const gone = dry ? [] : plays.filter(one => !homeOf(one));
	if (gone.length) await play('play-again', gone);
}
if (dry) { console.log(`${worlds.length} worlds, ${quick ? Object.keys(rooms).length : seats.length} rooms of two servers; nothing started`); process.exit(0); }

// A replay must not hide a change that hangs or crashes its server: the first try is counted on its own. The batch plays a room again by itself
// when its machine is lost; which of its two servers was to blame is not known, so both count.
const twice = new Set(((await json(path.join(out, 'play', 'batch.json')).catch(() => ({}))).outcomes ?? []).filter(room => room.attempts > 1).map(room => room.room));
const firstCame = ({ room, tries }) => !twice.has(room) && tries.slice(0, quick ? 2 : 1).some(at => cameHome(path.join(out, at)));
const lostFirst = Object.fromEntries(Object.keys(sides).map(name => [name, plays.filter(one => one.side === name && !firstCame(one)).map(one => one.world)]));
const rows = Object.fromEntries(Object.keys(sides).map(name => [name, new Map()])), records = Object.fromEntries(Object.keys(sides).map(name => [name, []]));
for (const one of plays) {
	const at = homeOf(one);
	if (!at) continue; // one that never came home: its places count as lost
	for (const row of await json(path.join(at, 'result.json'))) {
		if (row.world !== one.world || (row.side ?? one.side) !== one.side) fail(`${one.room} played ${row.side} in ${row.world}, not ${one.side} in ${one.world}`);
		rows[one.side].set(row.name, asCounted(row));
	}
	records[one.side].push((await json(path.join(at, 'result-summary.json')).catch(() => ({}))).switches ?? null);
}
/**
 * The switches a side played with, as name=value. The coordinator's half says what was asked for, not what the mod did: it counts
 * for switches only the coordinator reads, and for every other one only the server's own line does.
 */
const ownWord = word => HERE.some(entry => entry.side === 'coordinator' && word.startsWith(`${entry.name}=`));
const switchesOf = (name, of = records[name]) => { const { coordinator, server } = mergeSwitchRecords(of); return new Set([...coordinator.flatMap(line => line.split(/\s+/)).filter(ownWord), ...server.flatMap(line => line.split(/\s+/))].filter(word => word.includes('=')).map(word => word.replace(/(@env|@property|\?)$/, ''))); };
const places = (await json(frozen)).worlds.flatMap(world => world.places.map(place => place.id)), report = {}, mainSwitches = switchesOf('main');
const baseUnset = switchesNotTaken(sides.main.switches ?? {}, records.main.map(record => switchesOf('main', [record])), new Set());
for (const name of names) {
	const differs = [...switchesOf(name)].filter(word => !mainSwitches.has(word)), unseen = places.filter(id => !builtOn[name]?.has(id)), judged = judgeSide(look ? places : unseen, rows.main, rows[name], { combined: round.combined === true, mainDiedOf: round.mainDiedOf ?? [] });
	// A side whose switch never took is another bot than the one asked about.
	// Asked of every server that came home, each by its own record.
	const unset = switchesNotTaken(sides[name].switches, records[name].map(record => switchesOf(name, [record])), mainSwitches, sides.main.switches);
	if (baseUnset.length) Object.assign(judged, { invalid: `not every server of ${round.base} played with ${baseUnset.join(', ')}`, verdict: 'INVALID' });
	if (unset.length) Object.assign(judged, { invalid: `not every server played with ${unset.join(', ')} changed`, verdict: 'INVALID' });
	// "Unlike main's" means nothing when main's own servers do not say how theirs stood; a switch main's build does not have yet is not reported.
	const silent = records.main.filter(record => ![...switchesOf('main', [record])].some(word => !ownWord(word))).length;
	if (silent) Object.assign(judged, { invalid: `${silent} of main's servers did not say how their switches stood`, verdict: 'INVALID' });
	const crashed = lostServers(lostFirst.main, lostFirst[name]);
	if (crashed) Object.assign(judged, { invalid: crashed, verdict: 'INVALID' });
	// Nor is one whose rule changed no order.
	const given = [...rows[name].values()].flatMap(row => row.orders ?? []), changed = given.filter(order => !isDeepStrictEqual(order.given ?? order.order, order.order)).length;
	if ((sides[name].orders?.length || sides[name].asWritten) && !changed) Object.assign(judged, { invalid: 'its order rule changed no order', verdict: 'INVALID' });
	else if (sides[name].asWritten && judged.verdict !== 'INVALID') judged.verdict = 'ORDERS AS IT WRITES THEM, no verdict';
	report[name] = { ...(quick ? sieved(judged) : judged), lostFirst: [lostFirst.main.length, lostFirst[name].length], switches: differs, ordersChanged: changed, ...(look && builtOn[name] ? { unseen: (quick ? sieved : same => same)(judgeSide(unseen, rows.main, rows[name])) } : {}), byType: { main: ordersByType(rows.main), side: ordersByType(rows[name]) } };
}
if (!scoring) await writeFile(path.join(out, 'rows.json'), JSON.stringify(Object.fromEntries(Object.entries(rows).map(([name, map]) => [name, [...map.values()]]))));
if (!scoring) await writeFile(path.join(out, 'compare.json'), JSON.stringify(report, null, 2));
const asDrawn = existsSync(draw) ? (await json(draw)).worlds.flatMap(world => world.places).length : null, unsurveyed = asDrawn ? asDrawn - (await json(path.join(out, 'survey.json')).catch(() => [])).filter(row => !row.error).length : 0;
console.log(`${places.length} places in ${worlds.length} worlds${asDrawn ? `; ${asDrawn} were drawn, ${unsurveyed} of them could not be looked at, the rest had no fitting start` : ''}`);
if (round.base) console.log(`MEASURED AGAINST ${round.base}. The bot on main was not played on these places.`);
for (const name of names) for (const other of ['main', ...names.slice(0, names.indexOf(name))]) if (sides[name].sha256 === sides[other].sha256 && sides[name].commit !== sides[other].commit) console.log(`CHECK THE JARS: ${name} and ${other} are different commits with the same jar`);
const said = names.flatMap(name => [...sideLines(name, report[name], { look, quick }), ...(report[name].unseen ? [`  without the places it was built on: main ${report[name].unseen.finishedA}%, ${name} ${report[name].unseen.finishedB}% (p ${report[name].unseen.p}) over ${report[name].unseen.places}`] : []), `  servers lost at the first try and played again: ${report[name].lostFirst.join(' to ')} of ${worlds.length}`, `  switches unlike main's: ${report[name].switches.join(' ') || 'none'}`, ...(sides[name].orders?.length || sides[name].asWritten ? [`  orders its rule changed: ${report[name].ordersChanged}`] : [])]).join('\n');
console.log(round.base ? said.replace(/(?<![-\w])main(?![-\w])/g, round.base).replaceAll('ON MAIN', `ON ${round.base}`) : said);
process.exit(names.some(name => report[name].invalid) ? 3 : 0);
