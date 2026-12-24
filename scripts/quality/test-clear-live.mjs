// Provider-free "dig a hole here", "tear that down", "flatten this": node scripts/quality/test-clear-live.mjs PLAN.json OUT_DIR JAR [--strict|--descriptive]
// PLAN.json: { seeds: [...], boxes: 5 }. One fresh natural world per seed, monsters on, normal speed, by day. Each box is one
// clear_box order to a body set down 4-9 blocks beside it, with iron tools and 64 cobblestone. The four kinds take turns;
// place, size and starting side are drawn from the seed and the box's number, so nobody picked them:
//   hole   2-6 wide and long, 2-5 deep in the natural ground, and what stands on it up to 3 high
//   wall   stone bricks, 4-9 long, 2-6 high, on the ground as it lies
//   hut    hollow oak planks 5-7 x 4-5 x 5-7 with a door opening
//   hill   natural ground 6-10 wide and long, down to the height of its middle (20 blocks at least, else drawn again)
// A place with water or lava in the box or beside it is drawn again: there the order leaves blocks standing on purpose. An
// order stopped by a mob, a hit or its time limit is given again, up to ORDERS in all, as an AI would. Counted from the
// world itself, not from what the body says: blocks in the box before and after, the cobblestone of its own pillar left
// behind, whether it stands outside the hole, health lost and deaths. A box passes with nothing left, the body out, no death.
import { appendFile, mkdir, readFile, readdir } from 'node:fs/promises';
import path from 'node:path';
import { join } from './lib/live-bodies.mjs';
import { fresh, placeOnLand, playDice } from './lib/natural-land.mjs';
import { boot, unshownTickRate } from './watch-replay.mjs';
import { finishRun, EDIT_LOOP_HELP, FIXTURE_OUTCOME_HELP } from './lib/fixture-run.mjs';

const USAGE = 'Usage: test-clear-live.mjs PLAN.json OUT_DIR JAR [--strict|--descriptive] under slot.sh live with ARENA_HEADLESS_SERVER_TEMPLATE, JAVA_HOME and MINEAGEN_WORK_CLEAR=on';
const cli = process.argv.slice(2);
if (cli.includes('--help')) { console.log(USAGE + '\n' + EDIT_LOOP_HELP + '\n' + FIXTURE_OUTCOME_HELP); process.exit(0); }
const strict = !cli.includes('--descriptive');
const [planFile, outArg, jarArg] = cli.filter(arg => !['--strict', '--descriptive'].includes(arg));
const template = process.env.ARENA_HEADLESS_SERVER_TEMPLATE, port = Number(process.env.SLOT_PORT_BASE);
if (!planFile || !outArg || !jarArg || !template || !port) { console.error(USAGE); process.exit(2); }
const plan = JSON.parse(await readFile(planFile, 'utf8'));
const boxes = plan.boxes ?? 5;
const KINDS = ['hole', 'wall', 'hut', 'hill'], ORDERS = 3, ORDER_MS = 600_000, HILL_BLOCKS = 20, FILLER = 'minecraft:cobblestone';
const AGAIN = new Set(['HOSTILE_NEAR', 'DAMAGE_TAKEN', 'CLEAR_TIMED_OUT']);
const BAG = [['iron_pickaxe', 1], ['iron_pickaxe', 1], ['iron_shovel', 1], ['iron_shovel', 1], ['iron_axe', 1], ['cobblestone', 64]];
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
		await s.command('difficulty normal');
		await s.command('scoreboard objectives add deaths deathCount').catch(() => {});
		const digger = await join(s, 'Digger');
		for (let box = 0; box < boxes; box++) await playBox(s, digger, seed, box, KINDS[(seedIndex * boxes + box) % KINDS.length]);
	} catch (error) {
		console.log(`[seed ${seed}] ERROR ${String(error?.stack ?? error).split('\n').slice(0, 2).join(' ')}`);
	} finally {
		await s?.stop().catch(() => {});
	}
}
const report = await finishRun(rows, { file: path.join(out, 'result.json'), planned: plan.seeds.length * boxes, strict });
console.log(JSON.stringify(report));
process.exit(report.exitCode);

/** The blocks between two corners that are not air. */
async function standing(s, [from, to]) {
	// A region compared with itself: the game answers how many blocks it compared, air left out.
	const reply = String(await s.command(`execute if blocks ${from.join(' ')} ${to.join(' ')} ${from.join(' ')} masked`));
	const count = /count:?\s*(\d+)/i.exec(reply)?.[1];
	if (count === undefined) throw new Error(`blocks not counted: ${reply.slice(0, 120)}`);
	return Number(count);
}

/** How many blocks of one kind stand between two corners, by copying them high into the air; the copy is taken away again. */
async function countOf(s, [from, to], block) {
	const high = 285, up = [from[0], high, from[2]], top = [to[0], high + to[1] - from[1], to[2]];
	const reply = String(await s.command(`clone ${from.join(' ')} ${to.join(' ')} ${up.join(' ')} filtered ${block} force`));
	const count = Number(/cloned (\d+)/i.exec(reply)?.[1] ?? (/no blocks/i.test(reply) ? 0 : NaN));
	if (!Number.isFinite(count)) throw new Error(`${block} not counted: ${reply.slice(0, 120)}`);
	if (count > 0) await s.command(`fill ${up.join(' ')} ${top.join(' ')} minecraft:air`);
	return count;
}

function wider([from, to], side, down, up) { return [[from[0] - side, from[1] - down, from[2] - side], [to[0] + side, to[1] + up, to[2] + side]]; }

/** Draws a place and builds what is to be torn down there; null when the place does not suit. */
async function lay(s, body, kind, roll) {
	const whole = (least, most) => least + Math.floor(roll() * (most - least + 1));
	const x = Math.round((roll() - 0.5) * 6000), z = Math.round((roll() - 0.5) * 6000), turned = roll() < 0.5;
	const size = { hole: [whole(2, 6), whole(2, 5), whole(2, 6)], wall: [whole(4, 9), whole(2, 6), 1], hut: [whole(5, 7), whole(4, 5), whole(5, 7)], hill: [whole(6, 10), 5, whole(6, 10)] }[kind];
	const angle = roll() * 2 * Math.PI, gap = 4 + roll() * 5;
	if (!await placeOnLand(s, body, x, z)) return null;
	const ground = Math.floor((await body.pos())?.[1] ?? NaN);
	if (!Number.isFinite(ground)) return null;
	const [wide, tall, long] = turned ? [size[2], size[1], size[0]] : size;
	const west = x - Math.floor(wide / 2), north = z - Math.floor(long / 2);
	const box = kind === 'hole' ? [[west, ground - tall, north], [west + wide - 1, ground + 2, north + long - 1]]
		: [[west, ground, north], [west + wide - 1, ground + tall - 1, north + long - 1]];
	// Beside the box on the drawn side; the walk to it is part of the order.
	const reach = Math.max(Math.abs(Math.cos(angle)) / (wide / 2 + gap), Math.abs(Math.sin(angle)) / (long / 2 + gap));
	if (!await placeOnLand(s, body, Math.round(x + Math.cos(angle) / reach), Math.round(z + Math.sin(angle) / reach))) return null;
	await sleep(3000);
	for (const fluid of ['minecraft:water', 'minecraft:lava']) if (await countOf(s, wider(box, 1, 1, 1), fluid) > 0) return null;
	const [from, to] = box.map(corner => corner.join(' '));
	if (kind === 'wall') await s.command(`fill ${from} ${to} minecraft:stone_bricks`);
	if (kind === 'hut') {
		await s.command(`fill ${from} ${to} minecraft:oak_planks hollow`);
		await s.command(`fill ${x} ${ground + 1} ${north} ${x} ${ground + 2} ${north} minecraft:air`);
	}
	const before = await standing(s, box);
	if (kind === 'hill' && before < HILL_BLOCKS) return null;
	return { box, ground, before };
}

async function playBox(s, body, seed, number, kind) {
	const roll = playDice(seed, number);
	const row = { name: `${seed}/${number}/${kind}`, seed: String(seed), box: number, kind, startedAt: Date.now() };
	try {
		await fresh(s, body);
		await s.command('time set 1000');
		await s.command('weather clear');
		let site = null;
		for (let draw = 0; draw < 60 && !site; draw++) { site = await lay(s, body, kind, roll); row.draws = draw + 1; }
		if (!site) throw new Error('no place drawn that suits');
		const { box, ground, before } = site, round = wider(box, 8, 1, 13);
		for (const [item, count] of BAG) await s.command(`give ${body.name} minecraft:${item} ${count}`);
		const filler = await countOf(s, round, FILLER), deaths = await body.deaths(), health = await body.health(), t0 = Date.now();
		Object.assign(row, { from: box[0], to: box[1], before, orders: [] });
		let lowest = health, busy = true;
		const reading = (async () => { while (busy) { const now = await body.health(); if (Number.isFinite(now)) lowest = Math.min(lowest, now); await sleep(500); } })();
		for (let order = 0; order < ORDERS; order++) {
			const end = await body.start('clear_box', { x: box[0][0], y: box[0][1], z: box[0][2], toX: box[1][0], toY: box[1][1], toZ: box[1][2], timeoutMs: ORDER_MS }, ORDER_MS).done;
			row.orders.push(end);
			if (end.state === 'ERROR') throw new Error(end.message);
			if (!AGAIN.has(end.code) || await body.deaths() > deaths) break;
			await sleep(5000);
		}
		row.seconds = Math.round((Date.now() - t0) / 1000);
		busy = false;
		await reading;
		await sleep(1000);
		const at = (await body.pos())?.map(Math.floor) ?? null;
		row.end = at;
		row.deaths = await body.deaths() - deaths;
		row.healthLost = Math.round((health - lowest) * 10) / 10;
		// A body that died stands at its respawn point, where the box is not loaded; it has failed whatever is left.
		if (row.deaths === 0) {
			row.left = await standing(s, box);
			row.pillarLeft = Math.max(0, await countOf(s, round, FILLER) - filler);
			row.out = !!at && !(at[0] >= box[0][0] && at[0] <= box[1][0] && at[2] >= box[0][2] && at[2] <= box[1][2] && at[1] < ground);
		}
		row.pass = row.deaths === 0 && row.left === 0 && row.out;
		if (!row.pass) row.failReason = row.deaths ? `${row.deaths} deaths` : `${row.left} of ${before} blocks left${row.out ? '' : ', the body stands in the hole'}`;
	} catch (error) {
		row.error = String(error?.message ?? error).slice(0, 300);
	}
	row.finishedAt = Date.now();
	rows.push(row);
	await appendFile(path.join(out, 'runs.jsonl'), `${JSON.stringify(row)}\n`);
	console.log(`${row.name} ${row.error ?? `${row.pass ? 'PASS' : 'FAIL'} ${row.before - (row.left ?? row.before)}/${row.before} blocks in ${row.seconds}s, pillar left ${row.pillarLeft}, out=${row.out}, health lost ${row.healthLost}, deaths ${row.deaths}`}`);
	for (const end of row.orders ?? []) console.log(`   ${end.code}: ${end.message}`);
}
