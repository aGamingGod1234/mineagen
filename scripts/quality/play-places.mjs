#!/usr/bin/env node
// One server's share of a room of compare-places.mjs:
//   play-places.mjs PLACES.json OUT --plays WORLD:SIDE,WORLD:SIDE,... --side NAME CODE.tgz JAR [--side ...]
// The servers of a machine take the room's plays (a side in a world) from one list, each its next as soon as it is free,
// so none waits for a slower neighbour, and each keeps to the side its Java is already warm on where it can (nextPlay).
// PLACES_GROUND_AHEAD=1: a third server makes the ground of the worlds to come, on the processors two games leave idle (needs 3 GB more).
// OUT/WORLD-SIDE/ holds each play (OUT/WORLD-SIDE.again/ its replay), OUT/result.json every row with its side.
import { spawn } from 'node:child_process';
import { mkdir, readFile, readdir } from 'node:fs/promises';
import path from 'node:path';
import { finishRun } from './lib/fixture-run.mjs';
import { nextPlay } from './lib/random-places.mjs';

const argv = process.argv.slice(2), [places, outArg] = argv, sides = {};
argv.forEach((word, i) => { if (word === '--side') sides[argv[i + 1]] = { code: argv[i + 2], jar: argv[i + 3] }; });
const plays = (argv.includes('--plays') ? argv[argv.indexOf('--plays') + 1] : '').split(',').filter(Boolean).map(play => ({ world: play.split(':')[0], side: play.split(':')[1] }));
if (!places || !outArg || !plays.length || plays.some(play => !sides[play.side]?.jar)) { console.error('Usage: play-places.mjs PLACES.json OUT --plays WORLD:SIDE,... --side NAME CODE.tgz JAR [--side ...]'); process.exit(2); }
const out = path.resolve(outArg), file = path.join(out, 'result.json');
await mkdir(out, { recursive: true });
const taken = path.join(path.dirname(out), '.taken');
await mkdir(taken, { recursive: true });

let child = null, maker = null;
for (const signal of ['SIGTERM', 'SIGINT']) process.on(signal, () => { child?.kill(signal); maker?.kill(signal); setTimeout(() => process.exit(143), 2000); });
const run = (side, to, world, extra = [], env = {}) => spawn(process.execPath, ['scripts/quality/play-from-code.mjs', side.code, 'scripts/quality/test-random-places-live.mjs', path.resolve(places), to, side.jar, '--world', world, ...extra], { stdio: 'inherit', env: { ...process.env, ...env } });
const ended = child => new Promise(done => child.on('error', () => done(null)).on('exit', done));
const claim = name => mkdir(path.join(taken, name)).then(() => true, () => false);
/** Makes each world's ground ahead of the servers that play it. One that fails is made by the first of those instead. */
const makeGround = async () => {
	const env = { SLOT_PORT_BASE: String(Number(process.env.SLOT_PORT_BASE) + 50), ARENA_FIXTURE_HOST_SLOT: `${process.env.ARENA_FIXTURE_HOST_SLOT ?? ''}ground` };
	for (const world of new Set(plays.map(play => play.world))) { maker = run(Object.values(sides)[0], path.join(path.dirname(out), `.ground-${world}`), world, ['--ground'], env); await ended(maker); }
	maker = null;
};
const making = process.env.PLACES_GROUND_AHEAD === '1' && process.env.ARENA_FIXTURE_HOST_DIR && process.env.RANDOM_PLACES_GROUND !== 'fresh' && await claim('ground') ? makeGround() : null;
const rows = [];
await finishRun(rows, { file, strict: false, setExitCode: false, hits: false, switches: null });
let last = null;
for (;;) {
	const gone = new Set((await readdir(taken)).filter(name => name !== 'ground').map(Number)), at = nextPlay(plays, gone, last);
	if (at === null) break;
	// Making the folder is the claim: only one server can.
	if (!await claim(String(at))) continue;
	const { world, side } = plays[at], own = sides[side], dir = path.join(out, `${world}-${side}`), began = Date.now();
	last = side;
	const start = to => ended(child = run(own, to, world));
	// The summary is written last: without it the server never came up or died on the way, so the play is given once more.
	const home = at => Promise.all(['result.json', 'result-summary.json'].map(name => readFile(path.join(at, name), 'utf8').then(JSON.parse))).then(([result]) => result, () => null);
	let exit = await start(dir), played = await home(dir);
	if (!played) { exit = await start(`${dir}.again`); played = await home(`${dir}.again`) ?? []; }
	rows.push(...played.map(row => ({ ...row, side })));
	console.log(`[play] ${world} ${side}: ${played.length} places, exit ${exit}, ${Math.round((Date.now() - began) / 1000)} s`);
	// Each play has folded its own hits in; over all of them a hit could belong to another server's body.
	await finishRun(rows, { file, strict: false, setExitCode: false, hits: false, switches: null });
}
await making;
