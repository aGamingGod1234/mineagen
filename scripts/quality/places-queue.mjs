#!/usr/bin/env node
// One queue for everybody's quick checks of a bot change on random places: the shared base against the base plus one switch.
//   places-queue.mjs check QUEUE REQUEST.json    says what is wrong with a request; starts nothing
//   places-queue.mjs status QUEUE
//   places-queue.mjs run QUEUE --store DIR       plays whatever QUEUE/in holds until it is stopped; start it again and it goes on
// QUEUE/base.json: { "ref": COMMIT, "jar": FILE, "switches": { NAME: VALUE } }, the base every request is set against. Its plays of a
// place are kept and shared. QUEUE/machines.txt: a boat machine a line, made from the room image; read again before every turn, so
// a line added joins and a line taken out leaves after its turn. QUEUE/sealed.txt: batch names whose places are refused.
// QUEUE/first.txt: names of requests that go before all others, in that order.
// QUEUE/fleet.json: { "image", "most", "idleMinutes", "until"?, "check"? }: machines of its own, made from that image when plays wait and
// deleted once nothing has been asked for that long. `most` is a number, or [[ISO TIME, NUMBER], ...] for one that changes; read again
// all the time, and a machine over it goes after its turn. `check` is a command that must say yes (exit 0) before any is made.
// QUEUE/in/NAME.json: { "lane", "switch", "ref", "jar", "places", "ids"?, "plays"?, "whole"? } (lib/places-queue.mjs). The answer goes to
// QUEUE/out/NAME/result.txt, with result.json and every row beside it, or refused.txt; `--board FILE` also gets a line for each.
// Every side plays the quick way of compare-places.mjs, which missed its proof as a stand-in for the normal one: these answers are
// a sieve between two sides played alike, never a verdict or a share.
import { execFile, execFileSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import { existsSync } from 'node:fs';
import { appendFile, copyFile, mkdir, mkdtemp, readFile, readdir, rename, rm, stat, writeFile } from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { promisify } from 'node:util';
import { boatPool, buildBundle, createMachine, destroyMachine, machineState, remote, upload, waitHydrated } from './lib/boat-pool.mjs';
import { LIVE } from './lib/boat-warm.mjs';
import { answer, answerLines, dueLook, firstTries, heldToLog, nextRequest, nextTurn, oneAtATime, outOfSight, placeGains, playedFor, requestProblem, switchesOf, trueChanges, unproven } from './lib/places-queue.mjs';
import { withHiddenDeath } from './lib/random-places.mjs';
import { packCode, scriptsOf, switchesIn, TOOL } from './lib/places-side.mjs';
import { lithiumJar, targetProperties } from '../prepare-server-template.mjs';
import { mergeSwitchRecords } from './lib/switch-record.mjs';

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../..'), argv = process.argv.slice(2), [mode, queueArg, file] = argv;
const flag = name => argv.includes(name) ? argv[argv.indexOf(name) + 1] : null;
if (!['check', 'status', 'run'].includes(mode) || !queueArg) { console.error('Usage: places-queue.mjs check QUEUE REQUEST.json | status QUEUE | run QUEUE --store DIR [--board FILE] [--limit PLAYS]'); process.exit(2); }
const queue = path.resolve(queueArg), at = (...parts) => path.join(queue, ...parts);
const json = async from => JSON.parse(await readFile(from, 'utf8')), git = (...args) => execFileSync('git', ['-C', root, ...args], { encoding: 'utf8', stdio: ['ignore', 'pipe', 'ignore'] }).trim();
// Several machines may save one file at the same moment: each save waits for the one before it, and the last one asked for stays.
const inTurn = oneAtATime();
const save = (to, value) => { const text = typeof value === 'string' ? value : JSON.stringify(value); return inTurn(to, async () => { await mkdir(path.dirname(to), { recursive: true }); await writeFile(`${to}.tmp`, text); await rename(`${to}.tmp`, to); }); };
const hash = (...parts) => createHash('sha256').update(JSON.stringify(parts)).digest('hex').slice(0, 16);
const words = async name => (await readFile(at(name), 'utf8').catch(() => '')).split('\n').map(line => line.replace(/#.*/, '').trim()).filter(Boolean);
const refuse = message => { throw new Error(message); };

const registries = new Map();
/** A commit's switches, looked up once. */
const registry = ref => { if (!registries.has(ref)) registries.set(ref, switchesIn(ref).catch(error => { registries.delete(ref); throw error; })); return registries.get(ref); };

/** Every coordinator file a jar carries must be its commit's: { stale } names those that are not, `late` says its Java may be older. */
async function lookInto({ ref, jar }) {
	const dir = await mkdtemp(path.join(os.tmpdir(), 'places-jar-'));
	try {
		execFileSync('unzip', ['-q', jar, 'mineagen/coordinator/*', '-d', dir]);
		const blobs = new Map(git('ls-tree', '-r', ref, 'coordinator').split('\n').map(line => { const [info, name] = line.split('\t'); return [name, info.split(' ')[2]]; })), stale = [];
		for (const entry of await readdir(path.join(dir, 'mineagen'), { recursive: true, withFileTypes: true })) if (entry.isFile()) {
			const full = path.join(entry.parentPath, entry.name), name = path.relative(path.join(dir, 'mineagen'), full), data = await readFile(full);
			if (blobs.has(name) && blobs.get(name) !== createHash('sha1').update(`blob ${data.length}\0`).update(data).digest('hex')) stale.push(name);
		}
		// A jar does not say which commit its Java is from. One written before the last change of the Java was committed may lack it.
		return { stale, late: (await stat(jar)).mtimeMs < 1000 * Number(git('log', '-1', '--format=%ct', ref, '--', 'src')) };
	} finally { await rm(dir, { recursive: true, force: true }); }
}
const sha = async file => createHash('sha256').update(await readFile(file)).digest('hex');

/** Whether a commit has this switch: a file of its own, or an entry in the one list that commits before those files carry. */
function hasSwitch(ref, name) {
	try { git('cat-file', '-e', `${ref}:coordinator/src/switches/${name}.txt`); return true; } catch { return git('show', `${ref}:coordinator/src/switches.mjs`).includes(`name: '${name}'`); }
}

/** A request with everything looked up: its places by world, and both sides. Rejects with what is wrong. */
async function accept(raw, name) {
	const request = { ...raw, name }, wrong = requestProblem(request);
	if (wrong) refuse(wrong);
	const base = await json(at('base.json')), own = switchesOf(request), plays = request.plays ?? 1;
	if (!existsSync(request.jar)) refuse(`no jar at ${request.jar}`);
	try { git('cat-file', '-e', `${request.ref}^{commit}`); } catch { refuse(`no commit ${request.ref} in this repository`); }
	const known = request.alone ? Object.keys(own) : trueChanges(own, { ...Object.fromEntries(Object.entries(await registry(base.ref)).map(([key, { value }]) => [key, value])), ...base.switches });
	if (!known.length && !request.alone) refuse('the base has all its switches set just so already');
	for (const key of known) if (!hasSwitch(request.ref, key)) refuse(`commit ${request.ref.slice(0, 9)} has no switch ${key}`);
	const looked = await lookInto(request).catch(error => refuse(`${request.jar} is no mod jar: ${error.message.slice(0, 200)}`)), baseLooked = await lookInto(base);
	if (looked.stale.length) refuse(`the jar was not built from ${request.ref.slice(0, 9)}: it carries another ${looked.stale.slice(0, 3).join(', ')}`);
	if (baseLooked.stale.length) refuse("the base's own jar is not of its commit: tell the queue's owner");
	let onBase = true;
	try { git('merge-base', '--is-ancestor', base.ref, request.ref); } catch { onBase = false; }
	const drawn = await json(request.places).catch(() => refuse(`${request.places} is no places file`));
	if ((await words('sealed.txt')).includes(drawn.batch)) refuse(`the places of ${drawn.batch} are sealed`);
	const wanted = request.ids ? new Set(request.ids) : null, worlds = (drawn.worlds ?? []).map(world => ({ ...world, places: world.places.filter(place => !wanted || wanted.has(place.id)) })).filter(world => world.places.length)
		// By lot, so that the first places stand for the rest, and by the same lot for every lane, so that they share the base's plays.
		.map(world => [hash('lot', world.seed, world.world), world]).sort(([a], [b]) => a < b ? -1 : 1).map(([, world]) => world);
	const all = worlds.flatMap(world => world.places), missing = wanted ? [...wanted].filter(id => !all.some(place => place.id === id)) : [];
	if (missing.length) refuse(`not in the places file: ${missing.slice(0, 5).join(', ')}`);
	if (!all.length || all.some(place => !place.start || !place.order)) refuse('the places must be surveyed ones, each with its start and order');
	const side = async ({ ref, jar, switches }) => { const sha256 = await sha(jar); return { ref, jar, sha256, switches, key: hash(sha256, ref, switches, tool) }; };
	return { ...request, plays, own, against: base.name, onBase, times: request.alone ? { with: plays } : { base: Math.max(plays, base.plays ?? plays), with: plays }, looked: request.whole || request.alone ? null : 0, late: looked.late, batch: drawn.batch, orders: drawn.orders, links: drawn.links, worlds, places: all.map(place => place.id),
		keys: Object.fromEntries(worlds.flatMap(world => world.places.map(place => [place.id, hash(world.seed, place, drawn.orders, drawn.links)]))),
		sides: { base: await side(base), with: await side({ ...request, switches: { ...base.switches, ...own } }) } };
}
/** What measures: rows of one version of it are never set beside another's. */
const tool = hash('quick 1', await Promise.all((await scriptsOf(TOOL)).map(name => readFile(path.join(root, name), 'utf8'))));

if (mode === 'check') {
	try { const found = await accept(await json(file), path.basename(file, '.json')); console.log(`fine: ${found.places.length} places in ${found.worlds.length} worlds, ${found.plays} time(s) a side, base plus ${Object.keys(found.own).join(', ')}${found.onBase ? '' : "\nNOTE: its commit does not hold the base's, so more than the switch may differ"}${found.late ? '\nNOTE: the jar is older than the last commit that changed Java: was it built with that change in it?' : ''}`); } catch (error) { console.log(`REFUSED: ${error.message}`); process.exit(1); }
	process.exit(0);
}
if (mode === 'status') { console.log(await readFile(at('status.txt'), 'utf8').catch(() => 'never started')); process.exit(0); }

const store = path.resolve(flag('--store') ?? refuse('run needs --store DIR')), board = flag('--board'), limit = Number(flag('--limit') ?? 60);
await mkdir(at('in'), { recursive: true });
await mkdir(path.join(store, 'chunks'), { recursive: true });
const clock = () => new Date().toLocaleTimeString('en-US', { timeZone: 'Asia/Singapore', hour: 'numeric', minute: '2-digit' });
const log = async message => { console.log(`${clock()} ${message}`); };
const tell = async message => { if (board) await appendFile(board, `- ${clock()} SGT queue: ${message}\n`); await log(message); };

// The plays kept: store/SIDE/PLACE.NTH.json, one row each. tries counts plays given and not brought home, by the same name.
const rowFile = (request, side, place, nth) => path.join(store, 'rows', request.sides[side].key, `${request.keys[place]}.${nth}.json`);
const triesFile = path.join(store, 'tries.json'), tries = await json(triesFile).catch(() => ({})), servedFile = path.join(store, 'served.json'), served = await json(servedFile).catch(() => ({}));
const requests = new Map(), chunks = new Map(), workers = new Map();
const flying = () => new Set([...chunks.values()].flatMap(chunk => chunk.takes.map(take => take.file)));
const missingOf = request => { const taken = flying(); const times = timesOf(request); return (side, place, nth) => { if (nth > times[side]) return false; const row = rowFile(request, side, place.id, nth); return !existsSync(row) && !taken.has(row); }; };
/** How often each side of a request is to be played. */
const timesOf = request => request.times ?? { base: request.plays, with: request.plays };
const filesOf = request => Object.entries(timesOf(request)).flatMap(([side, times]) => request.places.flatMap(place => Array.from({ length: times }, (_, i) => rowFile(request, side, place, i + 1))));
const nextOf = request => nextTurn({ worlds: request.worlds, sides: Object.keys(timesOf(request)), plays: Math.max(...Object.values(timesOf(request))), missing: missingOf(request), limit });

/** Both sides packed and their jars kept, so that nothing a lane moves or builds anew can change a request being played. */
async function ready(request) {
	for (const side of Object.values(request.sides)) {
		const kept = path.join(store, 'jars', `${side.sha256.slice(0, 16)}.jar`);
		await mkdir(path.dirname(kept), { recursive: true });
		if (!existsSync(kept)) { await copyFile(side.jar, `${kept}.tmp`); await rename(`${kept}.tmp`, kept); }
		// Built anew between the look at it and the copy, it would be kept under the old one's name for good.
		if (await sha(kept) !== side.sha256) { await rm(kept); refuse('its jar changed while it was being read: hand it in again'); }
		side.jar = kept;
		await packed(side);
	}
	return request;
}
const bad = new Map();
async function readRequests() {
	const text = new Map();
	for (const file of (await readdir(at('in'))).filter(name => name.endsWith('.json'))) text.set(file.slice(0, -5), await readFile(at('in', file), 'utf8').catch(() => ''));
	// Its file taken out of QUEUE/in takes a request back, and a changed one is a new request. A turn being played still ends, and its rows are kept.
	for (const [name, request] of requests) if (text.get(name) !== request.raw) { requests.delete(name); await log(`${name}: ${text.has(name) ? 'changed' : 'taken back'}`); }
	for (const [name, raw] of text) {
		if (requests.has(name)) continue;
		const done = ['result.txt', 'refused.txt'].find(answer => existsSync(at('out', name, answer)));
		// An answer stands for the file it was given to, word for word. Asked first: this runs every few seconds over every request ever
		// answered, and the kept copy of one is up to megabytes.
		if (done && await readFile(at('out', name, 'request.json'), 'utf8').catch(() => null) === raw) continue;
		const file = path.join(store, 'accepted', `${name}.json`), kept = await json(file).catch(() => null);
		try {
			let asked = null;
			// Perhaps still being written.
			try { asked = JSON.parse(raw); } catch { bad.set(name, (bad.get(name) ?? 0) + 1); if (bad.get(name) <= 5) continue; }
			bad.delete(name);
			if (done) { let n = 1; while (existsSync(at('out', `${name}.${n}`))) n++; await rename(at('out', name), at('out', `${name}.${n}`)); }
			if (!asked) refuse('the request is no JSON');
			const request = kept?.raw === raw ? kept : await ready({ ...await accept(asked, name), raw, at: Date.now() });
			await save(file, request);
			requests.set(name, request);
			await log(`${name}: accepted, ${request.places.length} places, ${request.plays} time(s) a side`);
		} catch (error) { await save(at('out', name, 'refused.txt'), `${error.message}\n`); await save(at('out', name, 'request.json'), raw); await tell(`${name} REFUSED: ${error.message}`); }
	}
}
/** A request's answer from every play of the base there is by now, and as many of its own as it asked for. */
async function judged(request) {
	const rows = async (side, times) => Object.fromEntries((await Promise.all(request.places.flatMap(place => Array.from({ length: times }, async (_, i) => { const file = rowFile(request, side, place, i + 1); return existsSync(file) ? [`${place}#${i + 1}`, { ...await json(file), name: `${place}#${i + 1}` }] : null; })))).filter(Boolean));
	const [base, own] = [await rows('base', 3), await rows('with', request.plays)], result = answer(request.places, request.plays, base, own), first = firstTries(Object.fromEntries(Object.entries(base).filter(([key]) => Number(key.split('#')[1]) <= request.plays)), own);
	result.invalid = [result.invalid, first.invalid].filter(Boolean).join('; ') || null;
	const said = [...new Set(Object.values(own).flatMap(row => row.switchesSaid ?? []))], before = new Set(Object.values(base).flatMap(row => row.switchesSaid ?? [])), other = said.filter(word => !before.has(word) && !Object.keys(request.own).some(key => word.startsWith(`${key}=`)));
	const unsure = [...Object.values(base), ...Object.values(own)].filter(row => row.deathsUnsure);
	const { base: one, with: two } = request.sides, build = side => `commit ${side.ref.slice(0, 9)}, jar ${side.sha256.slice(0, 12)}`;
	const note = [`${request.against ?? 'all eight'}: ${build(one)}; yours: ${build(two)}`, ...(request.late ? ['the jar is older than the last commit that changed Java: was it built with that change in it?'] : []), ...(request.places.length < 40 ? [`only ${request.places.length} places: too few to see less than a large gain`] : []), ...(other.length ? [`other switches unlike all eight's: ${other.join(' ')}`] : []), ...(unsure.length ? [`INVALID, counted for neither side: ${unsure.length} plays from servers whose log tells of another number of deaths than the test: ${unsure.slice(0, 5).map(row => row.name).join(', ')}`] : ["deaths checked against each server's own log"]), `rows: ${at('out', request.name)}/base.json and with.json`];
	const lines = answerLines({ name: request.name, switches: request.own, places: request.places.length, plays: request.plays }, result, { replayed: first.lost, onBase: request.onBase !== false, stopped: request.stopped, note, against: request.against });
	return { base, own, result, two, text: `${lines.join('\n')}\n` };
}
async function finish(request) {
	if (request.alone) return await playedAlone(request);
	const { base, own, result, two, text } = await judged(request), one = value => Math.round(value * 10) / 10;
	await save(at('out', request.name, 'base.json'), base); await save(at('out', request.name, 'with.json'), own); await save(at('out', request.name, 'result.json'), result);
	await save(at('out', request.name, 'result.txt'), text);
	await save(at('out', request.name, 'request.json'), request.raw);
	requests.delete(request.name);
	await tell(`${request.name} ${request.stopped ? `STOPPED EARLY after ${request.places.length} of ${request.stopped.planned} places, no clear gain in sight` : 'DONE'} (cheap way, a sieve, not a verdict): orders ${one(result.costs.main.finished)} to ${one(result.costs.side.finished)} of ${one(result.orders)}, p ${result.p}, commit ${two.ref.slice(0, 9)}, deaths ${one(result.deathsA)} to ${one(result.deathsB)}${result.invalid ? `, INVALID: ${result.invalid}` : ''}. ${at('out', request.name, 'result.txt')}`);
}
/** One side played alone, to steady a base: no answer of its own, but every answer given against it is written anew beside the old one. */
async function playedAlone(request) {
	const { key } = request.sides.with, again = [];
	for (const file of (await readdir(path.join(store, 'accepted'))).filter(name => name.endsWith('.json'))) {
		const other = await json(path.join(store, 'accepted', file));
		if (other.alone || other.sides.base.key !== key || !existsSync(at('out', other.name, 'result.txt')) || await readFile(at('out', other.name, 'request.json'), 'utf8').catch(() => null) !== other.raw) continue;
		const { base, result, text } = await judged(other);
		if (!result.basePlays) continue;
		await save(at('out', other.name, 'base-more.json'), base); await save(at('out', other.name, 'result-more.json'), result); await save(at('out', other.name, 'result-more.txt'), `AFTER A REPLAY of the base. Where only near misses are played again, a false gain is a little likelier (about 3.4% of the time instead of 2.4%).\n${text}`);
		again.push(other.name);
	}
	await save(at('out', request.name, 'with.json'), Object.fromEntries(await Promise.all(request.places.flatMap(place => Array.from({ length: request.plays }, async (_, i) => [`${place}#${i + 1}`, { ...await json(rowFile(request, 'with', place, i + 1)), name: `${place}#${i + 1}` }])))));
	await save(at('out', request.name, 'request.json'), request.raw);
	await save(at('out', request.name, 'result.txt'), `${request.name}: one side played alone, ${request.places.length} places ${request.plays} times, to steady the answers given against it. No comparison. Its plays: with.json.\nWritten anew in result-more.txt: ${again.join(', ') || 'none'}\n`);
	requests.delete(request.name);
	await tell(`${request.name} DONE: the base played ${request.plays} times in ${request.places.length} places; ${again.length} answers written anew in their result-more.txt: ${again.join(', ')}`);
}
/** Ends a request that can no longer show a clear gain: its answer is made of the places both sides have played. */
async function lookEarly(request) {
	// Accepted before this rule was written down, or wanted whole.
	if (!Number.isInteger(request.looked)) return;
	const planned = request.places.length;
	const times = timesOf(request), files = (place, wanted = times) => ['base', 'with'].map(side => Array.from({ length: wanted[side] }, (_, i) => rowFile(request, side, place, i + 1))), look = dueLook(request.places, place => files(place).flat().every(existsSync), request.looked);
	if (!look) return;
	const home = request.places.slice(0, look);
	const all = await Promise.all(home.map(place => Promise.all(files(place).map(side => Promise.all(side.map(json)))))), rows = side => Object.fromEntries(home.flatMap((place, p) => all[p][side].map((row, i) => [`${place}#${i + 1}`, row])));
	request.looked = look;
	if (outOfSight(placeGains(home, request.plays, rows(0), rows(1)).filter(place => place.whole).map(place => place.gain), planned, 0.05 * request.orders * request.plays)) {
		request.stopped = { planned };
		request.places = home;
		request.worlds = request.worlds.map(world => ({ ...world, places: world.places.filter(place => home.includes(place.id)) })).filter(world => world.places.length);
	}
	await save(path.join(store, 'accepted', `${request.name}.json`), request);
	await log(`${request.name}: looked at after ${home.length} of ${planned} places, ${request.stopped ? 'no clear gain in sight: ended' : 'goes on'}`);
}
const complete = request => filesOf(request).every(existsSync);

/** Keeps a finished turn's rows. A play that never came home, or that the test itself broke, is given up to three times. */
async function harvest(chunk, room) {
	const wrongSwitch = [];
	const found = new Map();
	if (room) for (const server of ['left', 'right']) for (const { world, side } of chunk.plays) for (const again of ['', '.again']) {
		const dir = path.join(room, server, `${world}-${side}${again}`), summary = await json(path.join(dir, 'result-summary.json')).catch(() => null), rows = (await json(path.join(dir, 'result.json')).catch(() => null))?.map(withHiddenDeath);
		if (!summary || !rows) continue;
		const record = mergeSwitchRecords([summary.switches]), list = await registry(chunk.sides[side].ref);
		const serverSaid = new Set(record.server.flatMap(line => line.split(/\s+/)).map(word => word.replace(/(@env|@property)$/, '')));
		const unset = unproven(chunk.switches[side], record, key => list[key]?.side === 'coordinator');
		if (unset.length) { wrongSwitch.push(`${side}: ${unset.join(', ')}`); continue; }
		for (const row of heldToLog(rows, await readFile(path.join(dir, 'run/server.log'), 'utf8').catch(() => null))) found.set(`${world}/${side}/${row.name}`, { ...row, serverLost: again !== '', world: row.world.replace(/n\d[abc]$/, ''), switchesSaid: [...serverSaid].filter(word => word.includes('=')) });
	}
	if (wrongSwitch.length) return wrongSwitch;
	for (const take of chunk.takes) {
		const row = found.get(`${take.world}/${take.side}/${take.place}`);
		const key = path.relative(path.join(store, 'rows'), take.file), { serverLost, ...played } = row ?? {}, had = tries[key] ?? { broken: 0, machine: 0 };
		// The first one that came home stands.
		if (existsSync(take.file)) continue;
		// How often the game or the test broke under this play before it came home: a bot that crashes its server must not look whole.
		if (row && !row.error) { await save(take.file, { ...played, brokenFirst: had.broken + (serverLost ? 1 : 0) }); continue; }
		// A turn whose machine was lost before it began cost this play nothing.
		if (!room && !chunk.started) continue;
		tries[key] = room ? { ...had, broken: had.broken + 1 } : { ...had, machine: had.machine + 1 };
		if (tries[key].broken >= 3 || tries[key].machine >= 5) await save(take.file, { name: take.place, world: take.world.replace(/n\d[abc]$/, ''), error: row?.error ?? (room ? 'its server was lost three times' : 'its machine was lost five times'), brokenFirst: tries[key].broken });
	}
	await save(triesFile, tries);
	return null;
}

const work = await mkdtemp(path.join(os.tmpdir(), 'places-queue-'));
const lithium = await lithiumJar(targetProperties(root));
const bundle = await buildBundle({ root, ref: 'HEAD', jars: {}, inputs: [{ local: lithium, name: path.basename(lithium) }], helper: path.join(root, 'scripts/quality/lib/room-batch-remote.mjs'), work });
const pool = boatPool({ snapshot: null, bundle, waitSeconds: 120, log });
const layouts = await json(path.join(store, 'layouts.json')).catch(() => ({})), sent = {};
let stopping = false;
for (const signal of ['SIGTERM', 'SIGINT']) process.on(signal, () => { stopping = true; log(`${signal}: turns being played are picked up at the next start`); setTimeout(() => process.exit(0), 500); });

/** Packs a side once and keeps it; its name says what is in it. */
const packing = new Map();
const packed = ({ key, ref, switches }) => { if (!packing.has(key)) packing.set(key, (async () => { const to = path.join(store, 'code', `${key}.tgz`); if (!existsSync(to)) { await mkdir(path.dirname(to), { recursive: true }); await packCode(ref, `${to}.tmp`, { name: key, switches }); await rename(`${to}.tmp`, to); } return to; })().catch(error => { packing.delete(key); throw error; })); return packing.get(key); };
async function send(id, layout, local, name) {
	const there = `${path.posix.dirname(layout.code)}/inputs/${name}`;
	if (!(sent[id] ??= new Set()).has(name)) { await upload(id, local, there); sent[id].add(name); }
	return there;
}
/** Whether boat says a machine is no longer there. No answer is no such word. */
const gone = id => machineState(id).then(state => !LIVE.has(state), error => /not_found|\(404\)/.test(error.message));
async function playTurn(id, vm, chunk) {
	const layout = layouts[id].layout, request = chunk.request, roomDir = path.join(store, 'played');
	if (!chunk.started) {
		const local = path.join(store, 'chunks', `${chunk.room}-places.json`), sides = [];
		await save(local, chunk.placesFile);
		for (const side of ['base', 'with'].filter(side => chunk.plays.some(play => play.side === side))) {
			const { key, jar, sha256 } = chunk.sides[side];
			sides.push('--side', side, await send(id, layout, await packed(chunk.sides[side]), `${key}.tgz`), await send(id, layout, jar, `${sha256.slice(0, 16)}.jar`));
		}
		const places = await send(id, layout, local, `${chunk.room}-places.json`), args = ['scripts/quality/play-places.mjs', places, '$OUT', '--plays', chunk.plays.map(play => `${play.world}:${play.side}`).join(','), ...sides];
		const job = { room: chunk.room, code: layout.code, outDir: `${layout.out}/${chunk.room}`, javaHome: layout.javaHome, template: layout.template, serverMods: [`${path.posix.dirname(layout.code)}/inputs/${path.basename(lithium)}`], timeoutMs: 75 * 60_000, wrapper: layout.wrapper, env: {},
			lines: ['left', 'right'].map(arm => ({ arm, jar: '-', env: { FIXTURE_TICK_RATE: 'sprint' }, args })) };
		await pool.start(vm, job);
		chunk.started = Date.now();
		await save(path.join(store, 'chunks', `${chunk.room}.json`), { ...chunk, machine: id });
		await log(`${request}: turn ${chunk.room} on ${id}, ${chunk.takes.length} plays`);
	}
	vm.outDir = layout.out;
	for (let silent = 0; ;) {
		if (Date.now() - chunk.started > 85 * 60_000) throw new Error('its turn never ended');
		// The turn goes on without us, so one connection that breaks loses nothing: only a machine that is known to be gone, or that
		// has not answered for ten minutes, ends it.
		try {
			if (await pool.poll(vm, chunk.room) === 'done') { await pool.fetch(vm, chunk.room, roomDir); return path.join(roomDir, chunk.room); }
			silent = 0;
		} catch (error) {
			if (stopping || ++silent >= 40 || await gone(id)) throw error;
			if (silent === 1) await log(`machine ${id} did not answer, asking again: ${error.message.slice(0, 120)}`);
			await new Promise(done => setTimeout(done, 15_000));
		}
	}
}
async function endTurn(chunk, room) {
	const wrong = await harvest(chunk, room), asked = requests.get(chunk.request), request = playedFor(chunk, asked) ? asked : null;
	chunks.delete(chunk.room);
	await rename(path.join(store, 'chunks', `${chunk.room}.json`), path.join(store, 'chunks', `${chunk.room}.done`)).catch(() => {});
	if (wrong && request) { await save(at('out', request.name, 'request.json'), request.raw); await save(at('out', request.name, 'refused.txt'), `INVALID: a server did not play with these switches: ${wrong.join('; ')}\n`); requests.delete(request.name); await tell(`${request.name} INVALID: a server did not play with ${wrong.join('; ')}`); }
}
// Its own machines: { ID: { at } }, kept on disk so that a restart finds them again.
const fleetFile = path.join(store, 'fleet.json'), fleet = await json(fleetFile).catch(() => ({})), leaving = new Map();
// Machines whose files are still arriving, and how many in a row were lost before their first turn came home.
const filling = new Set();
let wasted = 0;
let sizing = null, making = 0, notBefore = 0, asked = Date.now(), told = 0;
const listed = async () => [...new Set([...await words('machines.txt'), ...Object.keys(fleet).filter(id => !leaving.has(id) && !filling.has(id))])];
const waiting = () => { const taken = flying(); return [...requests.values()].reduce((sum, request) => sum + filesOf(request).filter(file => !existsSync(file) && !taken.has(file)).length, 0); };
const mostNow = most => Array.isArray(most) ? most.filter(([from]) => Date.parse(from) <= Date.now()).at(-1)?.[1] ?? 0 : most;
async function letGo(id, why) {
	leaving.set(id, why);
	if (workers.has(id)) return;
	await destroyMachine(id).catch(async error => { if (!await gone(id)) throw error; });
	delete fleet[id]; await save(fleetFile, fleet); leaving.delete(id);
	await log(`machine ${id} deleted: ${why}; ${Object.keys(fleet).length} of its own left`);
}
/** Makes machines while plays wait that no free machine will take, and deletes them all once nothing has been asked for a while. */
async function sizeFleet() {
	// A file being written is read again next time; only one that is not there says the queue makes no machines.
	const plan = existsSync(at('fleet.json')) ? await json(at('fleet.json')) : null, left = waiting(), over = !plan || plan.until && Date.now() > Date.parse(plan.until);
	if (left || chunks.size) asked = Date.now();
	if (over || Date.now() - asked > plan.idleMinutes * 60_000) { for (const id of Object.keys(fleet)) await letGo(id, over ? 'its time is over' : 'nothing to play').catch(error => log(`machine ${id} NOT deleted: ${error.message}`)); return; }
	for (const [id, why] of leaving) await letGo(id, why).catch(error => log(`machine ${id} NOT deleted: ${error.message}`));
	const most = mostNow(plan.most), playing = id => [...chunks.values()].some(chunk => chunk.machine === id || chunk.room.endsWith(`-${id.slice(-4)}`)), staying = Object.keys(fleet).filter(id => !leaving.has(id));
	for (const id of staying.sort((a, b) => playing(a) - playing(b)).slice(0, Math.max(0, staying.length - most))) await letGo(id, `${most} are allowed now`).catch(error => log(`machine ${id} NOT deleted: ${error.message}`));
	const spare = workers.size - chunks.size, more = Math.min(most - Object.keys(fleet).length - making, Math.ceil(left / limit) - Math.max(0, spare) - making);
	if (more <= 0 || Date.now() < notBefore) return;
	notBefore = Date.now() + 60_000;
	if (plan.check) try { await promisify(execFile)(plan.check[0], plan.check.slice(1), { timeout: 3 * 60_000 }); } catch (error) {
		notBefore = Date.now() + 10 * 60_000;
		if (Date.now() - told > 60 * 60_000) { told = Date.now(); await tell(`NO MORE MACHINES: ${`${error.stdout ?? ''}`.trim().slice(0, 300) || error.message}`); }
		return;
	}
	making += more;
	for (let i = 0; i < more; i++) (async () => {
		try {
			const { id } = await createMachine({ from: plan.image, ttlSeconds: 7200, name: `places-queue-${Date.now().toString(36)}${i}` });
			filling.add(id);
			fleet[id] = { at: Date.now() }; await save(fleetFile, fleet);
			await waitHydrated(id, { log }).finally(() => filling.delete(id));
			await log(`machine ${id} made; ${Object.keys(fleet).length} of its own`);
		} catch (error) { notBefore = Date.now() + 5 * 60_000; await log(`machine NOT made: ${error.message}`); } finally { making--; }
	})();
}
/** Ends whatever an earlier start left playing or waiting warm there: it would only fill the memory. */
const clear = id => remote(id, "for p in '[r]oom-batch-remote' '[p]lay-places' '[p]lay-from-code' '[t]est-random-places' '[m]ineagen.fixtureHostPort'; do pkill -KILL -f -- \"$p\"; done; true", { timeoutMs: 60_000 });
/** One machine: ready it, then turn after turn while it is listed. */
async function work1(id, resumed) {
	const vm = { id };
	let extended = 0;
	try {
		if (await gone(id)) throw new Error('it is not running');
		if (resumed) { const room = await playTurn(id, vm, resumed); await endTurn(resumed, room); vm.useful = true; }
		// A turn begun in the moment the queue was stopped is known to nobody: it must not play beside the next.
		else await clear(id);
		// The machine keeps its folder while the code is the same, so its Java stays warm over a restart of the queue.
		if (layouts[id]?.code !== git('rev-parse', 'HEAD')) {
			await pool.keepAlive(vm); extended = Date.now();
			await clear(id);
			layouts[id] = { code: git('rev-parse', 'HEAD'), layout: await pool.prepare(vm) }; await save(path.join(store, 'layouts.json'), layouts); }
		await log(`machine ${id} ready`);
		while (!stopping && (await listed()).includes(id)) {
			if (Date.now() - extended > 40 * 60_000) { await pool.keepAlive(vm); extended = Date.now(); }
			const busy = {};
			for (const chunk of chunks.values()) busy[chunk.lane] = (busy[chunk.lane] ?? 0) + 1;
			const first = (await readFile(at('first.txt'), 'utf8').catch(() => '')).split(/\s+/).filter(Boolean);
			const open = [...requests.values()].filter(request => nextOf(request).takes.length), request = nextRequest(open, { busy, served, first, left: request => nextOf(request).takes.length });
			if (!request) { await new Promise(done => setTimeout(done, 5000)); continue; }
			const turn = nextOf(request), room = `t${Date.now().toString(36)}-${id.slice(-4)}`;
			const chunk = { room, request: request.name, lane: request.lane, plays: turn.plays, takes: turn.takes.map(take => ({ ...take, file: rowFile(request, take.side, take.place, take.nth) })), sides: request.sides, switches: Object.fromEntries(Object.entries(request.sides).map(([side, { switches }]) => [side, switches])),
				placesFile: { batch: request.batch, orders: request.orders, links: request.links, worlds: turn.worlds } };
			chunks.set(room, chunk);
			served[request.lane] = Date.now();
			let home = null;
			// Stopping breaks the connections too; the turn is picked up at the next start.
			try { await save(servedFile, served); home = await playTurn(id, vm, chunk); } catch (error) { if (!stopping) await endTurn(chunk, null); throw error; }
			await endTurn(chunk, home);
			vm.useful = true; wasted = 0;
			await log(`${request.name}: turn ${room} home after ${Math.round((Date.now() - chunk.started) / 60_000)} min`);
		}
		await log(`machine ${id} let go`);
	} catch (error) {
		if (stopping) return;
		await log(`machine ${id} lost: ${error.message}`);
		if (resumed && chunks.has(resumed.room)) await endTurn(resumed, null);
		delete layouts[id]; delete sent[id];
		if (fleet[id]) {
			leaving.set(id, 'lost');
			if (!vm.useful && ++wasted >= 3) { notBefore = Date.now() + 15 * 60_000; await tell(`${wasted} new machines in a row were lost before they played anything (${error.message.slice(0, 150)}): the next is tried in 15 minutes`); }
			return;
		}
		await new Promise(done => setTimeout(done, 60_000));
	} finally { workers.delete(id); }
}

for (const name of (await readdir(path.join(store, 'chunks'))).filter(name => /^t.*(?<!-places)\.json$/.test(name))) { const chunk = await json(path.join(store, 'chunks', name)); chunks.set(chunk.room, chunk); }
await readRequests();
for (const chunk of [...chunks.values()]) if (layouts[chunk.machine]) { workers.set(chunk.machine, true); work1(chunk.machine, chunk); } else await endTurn(chunk, null);
await log(`started: tool ${tool}, ${requests.size} requests open, ${chunks.size} turns picked up`);
while (!stopping) {
	await readRequests();
	// Asking boat takes a while on a busy computer; turns do not wait for it.
	sizing ??= sizeFleet().catch(error => log(`machines: ${error.message}`)).finally(() => { sizing = null; });
	for (const id of await listed()) if (!workers.has(id)) { workers.set(id, true); work1(id, null); }
	for (const request of [...requests.values()]) await lookEarly(request);
	for (const request of [...requests.values()]) if (complete(request)) await finish(request);
	const left = request => filesOf(request).filter(file => !existsSync(file)).length;
	await save(at('status.txt'), [`${clock()} SGT, ${workers.size} machine(s)`, ...[...requests.values()].sort((a, b) => a.at - b.at).map(request => `${request.name} (${request.lane}): ${left(request)} of ${filesOf(request).length} plays to go, on ${[...chunks.values()].filter(chunk => chunk.request === request.name).length} machine(s)`)].join('\n') + '\n');
	await new Promise(done => setTimeout(done, 5000));
}
