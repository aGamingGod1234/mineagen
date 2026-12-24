#!/usr/bin/env node
// Blocks to place that nobody picked, each ordered once with a switch on and once with it off:
//   test-place-spots-live.mjs OUT_DIR --jar MOD.jar --seeds a,b,c [--ground natural|platform|both] [--lots 24] [--switch mineagen.body.placeStep]
// Two servers make the same world side by side, one a side. For every lot the seed draws a place, a body position in its block,
// a cell up to four blocks away, the face and the block to lay; both bodies get exactly the same order at the same time. A lot counts
// only when both worlds hold the same blocks there before the order. natural: the generated ground as it is. platform: a stone
// floor of 7 by 7 high in the air with a third of its blocks missing and a few walls, half of them over a floor four blocks
// down, half over nothing. No model call is made; the order is one place_block, as the AI sends it. Truth is read from the
// world by the operator: the block in the cell, health, falls of three blocks or more, deaths, blocks gone from the bag.
// OUT_DIR/lots.jsonl holds a row a lot, OUT_DIR/summary.json the count. Ports SLOT_PORT_BASE to +5. Needs
// ARENA_HEADLESS_SERVER_TEMPLATE and JAVA_HOME. `--summary OUT_DIR...` only counts rounds already played.
import { appendFile, mkdir, readFile, readdir, rm, writeFile } from 'node:fs/promises';
import path from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { DEFAULT_REFLEXES } from '../../coordinator/src/reflexes.mjs';
import { deathCounter, replyNumber, scoreboardCounter } from './lib/damage-counter.mjs';
import { EDIT_LOOP_HELP, FIXTURE_OUTCOME_HELP, finishRun } from './lib/fixture-run.mjs';
import { MOD_JAR } from './mod-jar.mjs';
import { boot, unshownTickRate } from './watch-replay.mjs';

const root = fileURLToPath(new URL('../..', import.meta.url)), AGENT = 'Placer', SIDES = ['off', 'on'];
const FACES = { up: [0, 1, 0], down: [0, -1, 0], north: [0, 0, -1], south: [0, 0, 1], west: [-1, 0, 0], east: [1, 0, 0] };
const USAGE = 'test-place-spots-live.mjs OUT_DIR --jar MOD.jar --seeds a,b with SLOT_PORT_BASE, ARENA_HEADLESS_SERVER_TEMPLATE and JAVA_HOME';
const FALL_CM = 300, MIN_TPS = 16, PLATFORM_Y = 220;
// Ground the draw found no order on: no answer about the switch either way.
const UNPLAYABLE = new Set(['no dry open ground', 'no cell for a block', 'the worlds differ there', 'the bodies stand differently']);
const sleep = ms => new Promise(done => setTimeout(done, ms));

/** The same numbers for the same text, on any machine. */
export function lotRandom(text) {
	let state = 2166136261;
	for (const char of text) state = Math.imul(state ^ char.charCodeAt(0), 16777619) >>> 0;
	return () => {
		state = state + 0x6D2B79F5 >>> 0;
		let mixed = Math.imul(state ^ state >>> 15, state | 1);
		mixed ^= mixed + Math.imul(mixed ^ mixed >>> 7, mixed | 61);
		return ((mixed ^ mixed >>> 14) >>> 0) / 4294967296;
	};
}

/** What one lot asks for, before the world is looked at: `cells` in the order they are tried until one can take a block. */
export function drawLot(seed, ground, index) {
	const random = lotRandom(`${seed}/${ground}/${index}`), whole = (from, to) => from + Math.floor(random() * (to - from + 1));
	// Its own ground, away from what the lots before it changed.
	const column = [index % 6 * 64 + whole(-12, 12), Math.floor(index / 6) * 64 + whole(-12, 12)];
	const off = [random() * 0.36 - 0.18, random() * 0.36 - 0.18], yaw = Math.round(random() * 360 - 180), item = random() < 0.75 ? 'cobblestone' : 'furnace';
	const cells = Array.from({ length: 200 }, () => {
		const roll = random(), face = roll < 0.6 ? 'up' : roll < 0.98 ? ['north', 'south', 'west', 'east'][whole(0, 3)] : 'down';
		return { offset: [whole(-4, 4), whole(-2, 3), whole(-4, 4)], face };
	});
	const floor = [];
	for (let x = -3; x <= 3; x++) for (let z = -3; z <= 3; z++) {
		const roll = random(), middle = x === 0 && z === 0;
		floor.push({ x, z, kind: middle ? 'floor' : roll < 0.35 ? 'hole' : roll < 0.4 ? 'wall1' : roll < 0.45 ? 'wall2' : 'floor' });
	}
	return { id: `${seed}/${ground}/${index}`, seed, ground, index, column, off, yaw, item, cells, floor, below: random() < 0.5 };
}

/** Two-sided exact McNemar: `a` and `b` are the lots only one side finished. */
export function mcnemar(a, b) {
	const n = a + b;
	let tail = 0, term = 0.5 ** n;
	for (let k = 0; k <= Math.min(a, b); k++) { tail += term; term *= (n - k) / (k + 1); }
	return Math.min(1, 2 * tail);
}

export function summarize(rows) {
	const valid = rows.filter(row => row.valid), count = (list, test) => list.filter(test).length, seconds = side => {
		const taken = valid.filter(row => row.off.placed && row.on.placed).map(row => row[side].ticks / 20).sort((a, b) => a - b);
		return taken.length ? taken[taken.length >> 1] : null;
	};
	const only = side => valid.filter(row => row[side].placed && !row[side === 'on' ? 'off' : 'on'].placed);
	const failed = valid.filter(row => !row.off.placed), causes = {};
	for (const row of failed) {
		const cause = causes[row.off.cause ?? row.off.reasonCode ?? 'none'] ??= { failedOff: 0, placedOn: 0 };
		cause.failedOff++;
		if (row.on.placed) cause.placedOn++;
	}
	const side = name => ({ placed: count(valid, row => row[name].placed), claimedOnly: count(valid, row => row[name].state === 'SUCCEEDED' && !row[name].placed), hurt: count(valid, row => row[name].hurt !== 0),
		// On a platform nothing leads down, so lost height is a fall even where water or the void hides it from the counter.
		falls: count(valid, row => row[name].fallCm >= FALL_CM || row.ground === 'platform' && row[name].sank >= FALL_CM / 100), deaths: count(valid, row => row[name].deaths !== 0), extraBlocks: count(valid, row => row[name].used > 1) });
	return { lots: rows.length, valid: valid.length, dropped: Object.fromEntries([...new Set(rows.filter(row => !row.valid).map(row => row.why))].map(why => [why, count(rows, row => row.why === why)])),
		off: side('off'), on: side('on'), onlyOn: only('on').length, onlyOff: only('off').length, p: mcnemar(only('on').length, only('off').length), causes, medianSecondsBothPlaced: { off: seconds('off'), on: seconds('on') },
		byGround: Object.fromEntries([...new Set(valid.map(row => row.ground))].map(ground => [ground, valid.filter(row => row.ground === ground)])
			.map(([ground, list]) => [ground, { valid: list.length, off: count(list, row => row.off.placed), on: count(list, row => row.on.placed) }])),
		lost: only('off').map(row => row.id) };
}

async function openSide(name, dir, { jar, port, seed, property, tickRate }) {
	// boot() reads the options before it first waits, and the two sides are opened one after the other.
	process.env.REPLAY_JAVA_OPTS = `-D${property}=${name === 'on'}`;
	const s = await boot(dir, { jar, template: process.env.ARENA_HEADLESS_SERVER_TEMPLATE, port, seed, goalTicks: 400_000, spawnMonsters: false, readyTimeoutMs: 90_000,
		tickRate });
	s.name = name;
	s.passes = async text => /passed/i.test(String(await s.command(text)));
	s.vector = async key => String(await s.command(`data get entity ${AGENT} ${key}`)).match(/\[\s*(-?[\d.E-]+)d?,\s*(-?[\d.E-]+)d?,\s*(-?[\d.E-]+)d?\]/)?.slice(1).map(Number) ?? null;
	s.health = async () => replyNumber(await s.command(`data get entity ${AGENT} Health`));
	s.fall = () => scoreboardCounter(s.command, AGENT, 'fell', { unsetIsZero: true });
	s.deaths = () => deathCounter(s.command, AGENT, { objective: 'deaths', unsetIsZero: true });
	s.time = async () => Number(/(\d+)\s*(?:tick|$)/.exec(String(await s.command('time query gametime')))?.[1]);
	for (const text of ['scoreboard objectives add fell minecraft.custom:minecraft.fall_one_cm', 'time set noon', 'weather clear', 'forceload add 0 0']) await s.command(text);
	const registered = s.inbox.wait('agent_registered', () => true, 60_000);
	await s.command(`execute positioned 0 0 0 positioned over motion_blocking_no_leaves run mineagen summon gpt-6.1-sol low ${AGENT}`);
	const event = await registered;
	s.record = { ...(event.payload.record ?? event.payload), agentId: event.agentId };
	await s.bridge.send('agent_ready', s.record.agentId, { goalRevision: s.record.goalRevision, reconciled: false });
	const started = s.inbox.wait('goal_control', e => e.payload.operation === 'start', 60_000);
	await s.command(`mineagen start ${AGENT} Survive for 20000 seconds.`);
	s.record.goalRevision = (await started).payload.goalRevision;
	await s.bridge.send('agent_ready', s.record.agentId, { goalRevision: s.record.goalRevision, reconciled: false });
	await s.command(`gamemode survival ${AGENT}`);
	await s.setReflexes(DEFAULT_REFLEXES);
	return s;
}

/** Loads the ground round a column and heals, feeds and empties the body. */
export async function ready(s, [x, z]) {
	await s.command('forceload remove all');
	await s.command(`forceload add ${x - 24} ${z - 24} ${x + 24} ${z + 24}`);
	for (const [cx, cz] of [[x - 24, z - 24], [x + 24, z - 24], [x - 24, z + 24], [x + 24, z + 24], [x, z]]) {
		for (let tries = 0; !await s.passes(`execute if loaded ${cx} 0 ${cz}`); tries++) { if (tries > 900) throw new Error('the ground never loaded'); await sleep(100); }
	}
	await s.command(`clear ${AGENT}`);
	await s.command(`effect give ${AGENT} minecraft:instant_health 1 5 true`);
	await s.command(`effect give ${AGENT} minecraft:saturation 1 10 true`);
}

/** Puts the body at the lot and lets it look round, or says why the lot cannot be played. */
export async function stand(s, lot) {
	const [x, z] = lot.column, there = `execute positioned ${x} 0 ${z} positioned over motion_blocking_no_leaves`;
	await ready(s, lot.column);
	let feet;
	if (lot.ground === 'platform') {
		const y = PLATFORM_Y;
		for (const { x: dx, z: dz, kind } of lot.floor) {
			if (kind === 'hole') continue;
			await s.command(`fill ${x + dx} ${y - 1} ${z + dz} ${x + dx} ${y - 1 + Number(kind.slice(4) || 0)} ${z + dz} minecraft:stone`);
		}
		if (lot.below) await s.command(`fill ${x - 8} ${y - 5} ${z - 8} ${x + 8} ${y - 5} ${z + 8} minecraft:stone`);
		feet = y;
		await s.command(`tp ${AGENT} ${x + 0.5 + lot.off[0]} ${y} ${z + 0.5 + lot.off[1]} ${lot.yaw} 20`);
	} else {
		for (const [cell, tag] of [['~ ~-1 ~', 'minecraft:water'], ['~ ~-1 ~', 'minecraft:lava'], ['~ ~ ~', '#minecraft:leaves'], ['~ ~1 ~', '#minecraft:leaves']]) if (await s.passes(`${there} if block ${cell} ${tag}`)) return { why: 'no dry open ground' };
		await s.command(`${there} run tp ${AGENT} ~ ~ ~ ${lot.yaw} 20`);
		const at = await s.vector('Pos');
		if (!at) return { why: 'no body' };
		feet = Math.floor(at[1] + 0.01);
		await s.command(`tp ${AGENT} ${x + 0.5 + lot.off[0]} ${at[1]} ${z + 0.5 + lot.off[1]} ${lot.yaw} 20`);
	}
	await s.command(`item replace entity ${AGENT} weapon.mainhand with minecraft:${lot.item} ${lot.count ?? 16}`);
	await s.idleSleep(600);
	await lookAbout(s, x, feet, z);
	return { feet, at: await s.vector('Pos') };
}

/** It has looked about, as the bot has where it gets an order. */
export async function lookAbout(s, x, feet, z) {
	for (const [dx, dz] of [[0, 1], [-1, 0], [0, -1], [1, 0]]) for (const dy of [-3, 1]) await s.act('look_at', { x: x + 0.5 + dx * 4, y: feet + 0.6 + dy, z: z + 0.5 + dz * 4 }).catch(() => null);
	await s.observe();
}

/** Whether a block can go into the cell against the drawn face: open air with something to lay it on. */
async function takes(s, [x, y, z], face) {
	const [fx, fy, fz] = FACES[face], under = `${x - fx} ${y - fy} ${z - fz}`;
	return s.passes(`execute if block ${x} ${y} ${z} minecraft:air unless block ${under} #minecraft:replaceable unless block ${under} #minecraft:flowers`);
}

/** The blocks round a cell as one word, to see that both worlds are the same there. */
async function around(s, [x, y, z]) {
	let seen = '';
	for (const [dx, dy, dz] of [[0, 0, 0], ...Object.values(FACES)]) seen += await s.passes(`execute if block ${x + dx} ${y + dy} ${z + dz} #minecraft:replaceable`) ? '.' : '#';
	return seen;
}

/** Sends one order and reads what it did to the body: `done` tells from the world whether the thing asked for stands. */
export async function order(s, item, type, args, stood, done) {
	const before = { health: await s.health(), fall: await s.fall(), deaths: await s.deaths(), time: await s.time(), wall: Date.now() };
	const result = await s.act(type, args).catch(error => ({ state: 'ERROR', message: error.message }));
	const time = await s.time(), wall = Date.now();
	// Whatever a wrong step costs shows within a second, a fall only once the body has landed.
	await s.idleSleep(1000);
	let landed = false;
	for (let looks = 0; !landed && looks < 40; looks++) { landed = await s.health() <= 0 || /1b\s*$/.test(String(await s.command(`data get entity ${AGENT} OnGround`)).trim()); if (!landed) await s.idleSleep(250); }
	const after = { health: await s.health(), fall: await s.fall(), deaths: await s.deaths(), at: await s.vector('Pos'), time: await s.time(), wall: Date.now() };
	const left = Number(/(\d+)/.exec(String(await s.command(`clear ${AGENT} minecraft:${item} 0`)).replace(AGENT, ''))?.[1] ?? 0), less = (a, b) => a === null || b === null ? null : a - b;
	return { state: result.state, reasonCode: result.reasonCode ?? null, cause: result.cause ?? null, message: String(result.message ?? '').slice(0, 600), placed: await done(after.at),
		ticks: time - before.time, ms: wall - before.wall, hurt: less(before.health, after.health), fallCm: less(after.fall, before.fall), deaths: less(after.deaths, before.deaths), left, landed, sank: after.at && stood ? Math.round((stood[1] - after.at[1]) * 100) / 100 : null,
		moved: after.at && stood ? Math.round(Math.hypot(after.at[0] - stood[0], after.at[2] - stood[2]) * 100) / 100 : null, tps: Math.round((after.time - before.time) / (after.wall - before.wall) * 10_000) / 10 };
}

async function playLot(sides, lot) {
	const stood = await Promise.all(sides.map(s => stand(s, lot))), row = { id: lot.id, ground: lot.ground, below: lot.ground === 'platform' ? lot.below : null, item: lot.item, valid: false };
	const why = stood.find(at => at.why)?.why;
	if (why) return { ...row, why };
	if (stood[0].feet !== stood[1].feet || !stood.every(at => at.at) || Math.hypot(...stood[0].at.map((v, i) => v - stood[1].at[i])) > 0.3) return { ...row, why: 'the bodies stand differently' };
	let drawn = null;
	for (const { offset, face } of lot.cells) {
		const cell = [lot.column[0] + offset[0], stood[0].feet + offset[1], lot.column[1] + offset[2]];
		if (await takes(sides[0], cell, face)) { drawn = { offset, face, cell }; break; }
	}
	if (!drawn) return { ...row, why: 'no cell for a block' };
	const [one, other] = await Promise.all(sides.map(s => around(s, drawn.cell)));
	if (one !== other || !await takes(sides[1], drawn.cell, drawn.face)) return { ...row, ...drawn, why: 'the worlds differ there' };
	const [x, y, z] = drawn.cell, [off, on] = await Promise.all(sides.map(async (s, i) => {
		const { left, ...side } = await order(s, lot.item, 'place_block', { x, y, z, face: drawn.face, itemId: `minecraft:${lot.item}` }, stood[i].at,
			() => s.passes(`execute if block ${x} ${y} ${z} minecraft:${lot.item}`));
		return { ...side, used: 16 - left };
	}));
	return judged({ ...row, ...drawn }, off, on);
}

/** The row with both answers; it counts when both servers kept time and every counter could be read. */
export function judged(row, off, on) {
	const slow = [off, on].some(side => !(side.tps >= MIN_TPS)), unread = [off, on].some(side => [side.hurt, side.fallCm, side.deaths].includes(null) || side.state === 'ERROR');
	return { ...row, off, on, valid: !slow && !unread, ...(slow ? { why: 'the server was slow' } : unread ? { why: 'a counter or the answer could not be read' } : {}) };
}

/** A round of lots: `draw` and `play` make and play one, `grounds` are its kinds of ground, `lost` says what a lot lost to the switch is. */
export async function round(args, { usage, grounds, draw, play, property: switched, lost, tickRate }) {
	if (args.includes('--help')) { console.log(`Usage: ${usage}\n${EDIT_LOOP_HELP}\n${FIXTURE_OUTCOME_HELP}`); return; }
	if (args[0] === '--summary') {
		const rows = [];
		for (const dir of args.slice(1)) rows.push(...(await readFile(path.join(dir, 'lots.jsonl'), 'utf8')).trim().split('\n').map(line => JSON.parse(line)));
		console.log(JSON.stringify(summarize(rows), null, 2));
		return;
	}
	const flag = (name, fallback) => args.includes(name) ? args[args.indexOf(name) + 1] : fallback;
	const out = path.resolve(args[0]?.startsWith('--') ? '' : args[0] ?? ''), port = Number(process.env.SLOT_PORT_BASE), seeds = flag('--seeds', '').split(',').filter(Boolean);
	if (out === path.resolve('') || !port || !seeds.length || !process.env.ARENA_HEADLESS_SERVER_TEMPLATE || !process.env.JAVA_HOME) {
		console.error(`Usage: ${usage}`);
		process.exit(2);
	}
	const jar = path.resolve(flag('--jar', path.join(root, MOD_JAR))), lots = Number(flag('--lots', '24')), kind = flag('--ground', 'both'), property = flag('--switch', switched);
	await mkdir(out, { recursive: true });
	if ((await readdir(out)).length) { console.error('Use a fresh output directory'); process.exit(2); }
	const rows = [];
	const keep = async row => { rows.push(row); await appendFile(path.join(out, 'lots.jsonl'), `${JSON.stringify(row)}\n`); console.log(row.id, row.valid ? `off ${row.off.placed ? 'placed' : row.off.cause ?? row.off.reasonCode} on ${row.on.placed ? 'placed' : row.on.cause ?? row.on.reasonCode}` : `not counted: ${row.why}`); };
	for (const seed of seeds) {
		const sides = [], drawn = (kind === 'both' ? grounds : [kind]).flatMap(ground => Array.from({ length: lots }, (_, index) => draw(seed, ground, index)));
		let next = 0;
		try {
			for (const [i, name] of SIDES.entries()) sides.push(await openSide(name, path.join(out, `${seed}-${name}`), { jar, port: port + i * 3, seed, property, tickRate }));
			for (; next < drawn.length; next++) {
				const startedAt = Date.now(), row = await play(sides, drawn[next]);
				await keep({ ...row, startedAt, finishedAt: Date.now() });
				// A dead body ends its goal: what is left of this world is not played, and counted as such.
				if (row.off?.deaths || row.on?.deaths) { next++; break; }
			}
		} catch (error) {
			console.log(`${seed}: ${error.stack}`);
		} finally {
			for (const s of sides) await s.stop().catch(error => console.log(`stop: ${error.message}`));
			for (const name of SIDES) await rm(path.join(out, `${seed}-${name}`, 'server', 'world'), { recursive: true, force: true });
		}
		for (; next < drawn.length; next++) await keep({ id: drawn[next].id, ground: drawn[next].ground, valid: false, why: 'its world ended before' });
	}
	const summary = summarize(rows);
	// The verdict of a round is its card's, read from summary.json. The exit code says whether a lot was lost to the switch, or never measured.
	const outcomes = rows.map(row => ({ name: row.id, startedAt: row.startedAt, finishedAt: row.finishedAt,
		...(row.valid ? { pass: row.on.placed || !row.off.placed, failReason: lost } : UNPLAYABLE.has(row.why) ? { skipped: row.why } : { measurementStatus: 'INVALID', measurementReason: row.why }) }));
	const finished = await finishRun(outcomes, { file: path.join(out, 'result.json'), hits: false });
	console.log(finished.line);
	await writeFile(path.join(out, 'summary.json'), JSON.stringify(summary, null, 2));
	console.log(JSON.stringify(summary, null, 2));
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) await round(process.argv.slice(2),
	{ usage: USAGE, grounds: ['natural', 'platform'], draw: drawLot, play: playLot, property: 'mineagen.body.placeStep', lost: 'placed off, not on', tickRate: unshownTickRate('no round of it was played at both rates') });
