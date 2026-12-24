// Provider-free "light this place up": node scripts/quality/test-light-live.mjs PLAN.json OUT_DIR JAR [--strict|--descriptive]
// PLAN.json: { seeds: [...], places: 5 }. One fresh natural world per seed, night, monsters on, normal speed. Every place is
// drawn from the seed and its number, so nobody picked it: three in four times a round area (radius 8-16), else a way of
// 30-60 blocks. The body is set down inside the area, or where the way begins, with 64 torches and a stone sword.
// An order that a mob breaks off is given again, up to ORDERS times, after a peaceful moment that stands for the AI's own
// fight: this test is about the light.
// Judged by the game, not by the order's own word. Markers stand on every second spot of the open ground in the area where
// a mob can stand. The game reads only day and lamp light together, so for the reading a roof high above shuts the sky out;
// what is lit under it is lit by torches. Pass: at most DARK of the spots are dark, and no death. A place where fewer than
// MIN_SPOTS spots are dark before (water, a village) is INVALID.
import { appendFile, mkdir, readFile, readdir } from 'node:fs/promises';
import path from 'node:path';
import { join } from './lib/live-bodies.mjs';
import { fresh, placeOnLand, playDice } from './lib/natural-land.mjs';
import { boot, unshownTickRate } from './watch-replay.mjs';
import { finishRun, EDIT_LOOP_HELP, FIXTURE_OUTCOME_HELP } from './lib/fixture-run.mjs';

const USAGE = 'Usage: test-light-live.mjs PLAN.json OUT_DIR JAR [--strict|--descriptive] under slot.sh live with ARENA_HEADLESS_SERVER_TEMPLATE, JAVA_HOME and MINEAGEN_WORK_LIGHT=on';
const cli = process.argv.slice(2);
if (cli.includes('--help')) { console.log(USAGE + '\n' + EDIT_LOOP_HELP + '\n' + FIXTURE_OUTCOME_HELP); process.exit(0); }
const strict = !cli.includes('--descriptive');
const [planFile, outArg, jarArg] = cli.filter(arg => !['--strict', '--descriptive'].includes(arg));
const template = process.env.ARENA_HEADLESS_SERVER_TEMPLATE, port = Number(process.env.SLOT_PORT_BASE);
if (!planFile || !outArg || !jarArg || !template || !port) { console.error(USAGE); process.exit(2); }
const plan = JSON.parse(await readFile(planFile, 'utf8'));
const places = plan.places ?? 5;
const DARK = 0.1, MIN_SPOTS = 20, ORDERS = 5, ORDER_MS = 600_000, ROOF_Y = 300, ROOF_MARGIN = 17, WAY_HALF = 4;
const AGAIN = new Set(['HOSTILE_NEAR', 'DAMAGE_TAKEN', 'TRAVEL_DAMAGED', 'LIGHT_TIMED_OUT']);
const NO_LIGHT = '{condition:"minecraft:location_check",predicate:{light:{light:{max:0}}}}';
const out = path.resolve(outArg);
await mkdir(out, { recursive: true });
if ((await readdir(out)).length) { console.error('Use a fresh output directory'); process.exit(2); }
const sleep = ms => new Promise(done => setTimeout(done, ms));
const rows = [];
let current = null;
process.on('unhandledRejection', (error) => console.log(`[harness] unhandled: ${String(error?.message ?? error).slice(0, 200)}`));
for (const signal of ['SIGTERM', 'SIGINT']) process.on(signal, () => { void (current?.stop() ?? Promise.resolve()).finally(() => process.exit(130)); });

for (const [seedIndex, seed] of plan.seeds.entries()) {
	let s;
	try {
		const dir = path.join(out, `seed-${seedIndex}`);
		await mkdir(dir, { recursive: true });
		s = current = await boot(dir, { jar: path.resolve(jarArg), template, port: port + (seedIndex % 20) * 4, world: null, seed: String(seed), spawnMonsters: true, goalTicks: 2_000_000, tickRate: unshownTickRate('its waits run on the wall clock'), extraProperties: 'max-tick-time=-1\n' });
		await s.command('scoreboard objectives add deaths deathCount').catch(() => {});
		const bot = await join(s, 'Lamplighter');
		for (let place = 0; place < places; place++) await playPlace(s, bot, seed, place);
	} catch (error) {
		console.log(`[seed ${seed}] ERROR ${String(error?.stack ?? error).split('\n').slice(0, 2).join(' ')}`);
	} finally {
		await s?.stop().catch(() => {});
	}
}
const report = await finishRun(rows, { file: path.join(out, 'result.json'), planned: plan.seeds.length * places, strict });
console.log(JSON.stringify(report));
process.exit(report.exitCode);

async function playPlace(s, bot, seed, place) {
	const roll = playDice(seed, place), way = roll() < 0.25;
	const row = { name: `${seed}/${place}`, seed: String(seed), place, kind: way ? 'way' : 'area', startedAt: Date.now(), ends: [] };
	let loaded = null;
	try {
		await s.command('difficulty peaceful');
		await s.command('kill @e[type=minecraft:marker]');
		await fresh(s, bot);
		await s.command(`give ${bot.name} minecraft:torch 64`);
		await s.command(`item replace entity ${bot.name} hotbar.1 with minecraft:stone_sword`);
		let landed = false;
		for (let i = 0; i < 40 && !landed; i++) landed = await placeOnLand(s, bot, Math.round((roll() - 0.5) * 6000), Math.round((roll() - 0.5) * 6000));
		const at = landed && await bot.pos();
		if (!at) throw new Error('no dry ground found');
		const [x, y, z] = at.map(Math.floor), turn = roll() * 2 * Math.PI, size = roll();
		const radius = 8 + Math.floor(size * 9), long = 30 + size * 30;
		const target = way ? [Math.round(x + Math.cos(turn) * long), y, Math.round(z + Math.sin(turn) * long)] : [x, y, z];
		const inside = way ? nearLine([x, z], [target[0], target[2]]) : (px, pz) => Math.hypot(px - x, pz - z) <= radius - 1;
		const reach = way ? WAY_HALF : radius, low = [Math.min(x, target[0]) - reach, Math.min(z, target[2]) - reach], high = [Math.max(x, target[0]) + reach, Math.max(z, target[2]) + reach];
		loaded = `${low[0] - ROOF_MARGIN} ${low[1] - ROOF_MARGIN} ${high[0] + ROOF_MARGIN} ${high[1] + ROOF_MARGIN}`;
		await s.command(`forceload add ${loaded}`);
		await sleep(4000);
		row.spots = await mark(s, low, high, inside);
		Object.assign(row, way ? { long: Math.round(long) } : { radius });
		row.darkBefore = await readDark(s, low, high);
		if (row.darkBefore < MIN_SPOTS) { row.notExercised = `only ${row.darkBefore} dark spots before`; return; }
		await s.command('time set 14000');
		await s.command('difficulty normal');
		const deaths = await bot.deaths(), t0 = Date.now();
		for (let order = 0; order < ORDERS; order++) {
			const end = await bot.start('light_area', { x: target[0], y: target[1], z: target[2], ...(way ? {} : { radius }), timeoutMs: ORDER_MS }, ORDER_MS).done;
			row.ends.push(end);
			if (!AGAIN.has(end.code) || await bot.deaths() > deaths) break;
			await s.command('difficulty peaceful');
			await sleep(1500);
			await s.command('difficulty normal');
		}
		row.seconds = Math.round((Date.now() - t0) / 1000);
		row.deaths = await bot.deaths() - deaths;
		row.torches = 64 - await bot.held('minecraft:torch');
		row.darkAfter = await readDark(s, low, high);
		row.pass = row.deaths === 0 && row.darkAfter <= DARK * row.spots;
		if (!row.pass) row.failReason = row.deaths ? 'died' : `${row.darkAfter} of ${row.spots} spots still dark`;
	} catch (error) { row.error = String(error?.message ?? error).slice(0, 300); } finally {
		if (loaded) await s.command(`forceload remove ${loaded}`).catch(() => {});
		rows.push(row);
		await appendFile(path.join(out, 'runs.jsonl'), `${JSON.stringify(row)}\n`);
		console.log(`${row.name} ${row.kind} ${row.radius ?? row.long ?? ''} ${row.error ?? row.notExercised ?? (row.pass ? 'PASS' : 'FAIL')} dark ${row.darkBefore} to ${row.darkAfter} of ${row.spots}, ${row.torches} torches, ${row.seconds}s, deaths ${row.deaths}\n   ${row.ends.map(end => `${end.code}: ${end.message}`).join('\n   ')}`);
	}
}

function nearLine([ax, az], [bx, bz]) {
	const dx = bx - ax, dz = bz - az, all = dx * dx + dz * dz;
	return (px, pz) => { const t = Math.min(1, Math.max(0, ((px - ax) * dx + (pz - az) * dz) / all)); return Math.hypot(px - ax - t * dx, pz - az - t * dz) <= WAY_HALF; };
}

async function counted(s, selector) { return Number(/count:?\s*(\d+)/i.exec(String(await s.command(`execute if entity ${selector}`)))?.[1] ?? 0); }

/** A marker on every second spot of the open ground; how many stand. */
async function mark(s, low, high, inside) {
	const jobs = [];
	for (let x = low[0]; x <= high[0]; x += 2) for (let z = low[1]; z <= high[1]; z += 2) {
		if (!inside(x, z)) continue;
		jobs.push(s.command(`execute in minecraft:overworld positioned ${x} 0 ${z} positioned over motion_blocking_no_leaves unless block ~ ~-1 ~ minecraft:water unless block ~ ~-1 ~ minecraft:lava unless block ~ ~-1 ~ #minecraft:leaves unless block ~ ~-1 ~ #minecraft:logs unless block ~ ~-1 ~ minecraft:cactus unless block ~ ~ ~ #minecraft:leaves run summon minecraft:marker ~0.5 ~ ~0.5 {Tags:["spot"]}`));
		if (jobs.length % 20 === 0) await Promise.all(jobs);
	}
	await Promise.all(jobs);
	return counted(s, '@e[type=minecraft:marker,tag=spot]');
}

/** How many spots get no lamp light, read under a roof that shuts the sky out; the roof is taken away again. */
async function readDark(s, low, high) {
	const roof = block => s.command(`execute in minecraft:overworld run fill ${low[0] - ROOF_MARGIN} ${ROOF_Y} ${low[1] - ROOF_MARGIN} ${high[0] + ROOF_MARGIN} ${ROOF_Y} ${high[1] + ROOF_MARGIN} minecraft:${block}`);
	const put = String(await roof('stone'));
	if (!/filled \d+/i.test(put)) throw new Error(`no roof: ${put.slice(0, 160)}`);
	let last = -1, dark = -1;
	try {
		// The game works the light out over several ticks: read until two readings agree.
		for (let i = 0; i < 15; i++) {
			await sleep(2000);
			await s.command('tag @e[type=minecraft:marker,tag=dark] remove dark');
			await s.command(`execute as @e[type=minecraft:marker,tag=spot] at @s if predicate ${NO_LIGHT} run tag @s add dark`);
			last = dark;
			dark = await counted(s, '@e[type=minecraft:marker,tag=dark]');
			if (i > 1 && dark === last) return dark;
		}
	} finally { await roof('air'); }
	throw new Error(`the light did not settle: ${last}, ${dark}`);
}
