// Provider-free "bring me my stuff, I died over there": node scripts/quality/test-fetch-live.mjs PLAN.json OUT_DIR JAR [--strict|--descriptive]
// PLAN.json: { seeds: [...], deaths: 5 }. One fresh natural world per seed, monsters on, normal speed, by day. A "player" with
// a drawn bag (8 to 24 stacks, worn iron among them) dies 40-150 blocks from home and is back at home without anything. The
// bot stands beside home with a bag of its own that holds some of the same kinds. It gets one fetch_things order with the
// place as a person remembers it (up to 5 blocks off, height up to 3 off). An order that ends without FETCHED* is given
// again after THINK_MS, at most ORDERS times. Place, bag and error are drawn from the seed and the death's number.
// Passes when the player holds at least 90% of the items that lay there, the bot did not die and still has its own.
// INVALID: no dry ground, or the death dropped nothing.
import { appendFile, mkdir, readFile, readdir } from 'node:fs/promises';
import path from 'node:path';
import { join } from './lib/live-bodies.mjs';
import { fresh, placeOnLand, playDice } from './lib/natural-land.mjs';
import { boot, unshownTickRate } from './watch-replay.mjs';
import { finishRun, EDIT_LOOP_HELP, FIXTURE_OUTCOME_HELP } from './lib/fixture-run.mjs';

const USAGE = 'Usage: test-fetch-live.mjs PLAN.json OUT_DIR JAR [--strict|--descriptive] under slot.sh live with ARENA_HEADLESS_SERVER_TEMPLATE, JAVA_HOME and MINEAGEN_PLAYERS_FETCH_THINGS=on';
const cli = process.argv.slice(2);
if (cli.includes('--help')) { console.log(USAGE + '\n' + EDIT_LOOP_HELP + '\n' + FIXTURE_OUTCOME_HELP); process.exit(0); }
const strict = !cli.includes('--descriptive');
const [planFile, outArg, jarArg] = cli.filter(arg => !['--strict', '--descriptive'].includes(arg));
const template = process.env.ARENA_HEADLESS_SERVER_TEMPLATE, port = Number(process.env.SLOT_PORT_BASE);
if (!planFile || !outArg || !jarArg || !template || !port) { console.error(USAGE); process.exit(2); }
const plan = JSON.parse(await readFile(planFile, 'utf8'));
const deaths = plan.deaths ?? 5;
const THINK_MS = 6_000, ORDERS = 5, ORDER_MS = 600_000, ENOUGH = 0.9;
// What a player carries: [item, most a stack]. Every kind at most once, so a count in the bag is a count of these things.
const KINDS = [['iron_sword', 1], ['iron_pickaxe', 1], ['iron_axe', 1], ['stone_shovel', 1], ['iron_helmet', 1], ['iron_chestplate', 1], ['iron_leggings', 1], ['iron_boots', 1], ['shield', 1], ['bow', 1], ['bucket', 1], ['arrow', 64],
	['cobblestone', 64], ['dirt', 64], ['oak_log', 64], ['oak_planks', 64], ['torch', 64], ['coal', 64], ['raw_iron', 40], ['iron_ingot', 30], ['gold_ingot', 12], ['diamond', 8], ['redstone', 40], ['lapis_lazuli', 30],
	['bread', 20], ['cooked_beef', 20], ['apple', 10], ['wheat_seeds', 20], ['string', 12], ['bone', 12], ['gunpowder', 8], ['ender_pearl', 6], ['white_wool', 20], ['stick', 30], ['flint', 10], ['sand', 64]];
const OWN = [['iron_sword', 1], ['stone_pickaxe', 1], ['cobblestone', 32], ['bread', 12]];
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
		const player = await join(s, 'Player'), bot = await join(s, 'Bot');
		// The player is a person waiting at home: no reflex of ours walks or fights for it.
		await s.bridge.send('reflex_update', player.record.agentId, { revision: 2, rules: [], yield: false });
		for (let death = 0; death < deaths; death++) await playDeath(s, player, bot, seed, death);
	} catch (error) {
		console.log(`[seed ${seed}] ERROR ${String(error?.stack ?? error).split('\n').slice(0, 2).join(' ')}`);
	} finally {
		await s?.stop().catch(() => {});
	}
}
const report = await finishRun(rows, { file: path.join(out, 'result.json'), planned: plan.seeds.length * deaths, strict });
console.log(JSON.stringify(report));
process.exit(report.exitCode);

async function playDeath(s, player, bot, seed, death) {
	const roll = playDice(seed, death), row = { name: `${seed}/${death}`, seed: String(seed), death, startedAt: Date.now(), ends: [] };
	const angle = () => roll() * 2 * Math.PI;
	const homes = Array.from({ length: 40 }, () => [Math.round((roll() - 0.5) * 6000), Math.round((roll() - 0.5) * 6000)]);
	const beside = Array.from({ length: 40 }, () => [angle(), 4 + roll() * 4]), far = Array.from({ length: 40 }, () => [angle(), 40 + roll() * 110]);
	const kinds = [...KINDS].map(kind => [roll(), kind]).sort((a, b) => a[0] - b[0]).slice(0, 8 + Math.floor(roll() * 17)).map(([, [item, most]]) => [item, 1 + Math.floor(roll() * most)]);
	const wrong = [Math.round((roll() - 0.5) * 7), Math.round((roll() - 0.5) * 6), Math.round((roll() - 0.5) * 7)];
	try {
		await s.command('kill @e[type=item]');
		for (const body of [player, bot]) await fresh(s, body);
		await s.command('time set 1000');
		const home = await land(s, player, homes, [0, 0], true);
		if (!home) { row.notExercised = 'no dry ground found'; return; }
		if (!await land(s, bot, beside, home)) { row.notExercised = 'no dry ground beside home'; return; }
		const spot = await land(s, player, far, home);
		if (!spot) { row.notExercised = 'no dry ground to die on'; return; }
		for (const [item, count] of kinds) await s.command(`give ${player.name} minecraft:${item} ${count}`);
		for (const [item, count] of OWN) await s.command(`give ${bot.name} minecraft:${item} ${count}`);
		await sleep(2500);
		const died = await player.pos();
		await s.command(`kill ${player.name}`);
		await sleep(1500);
		await fresh(s, player);
		if (!await placeOnLand(s, player, Math.floor(home[0]), Math.floor(home[2]))) { row.notExercised = 'home was gone'; return; }
		await sleep(2000);
		const lost = await bag(player, kinds);
		row.lay = kinds.reduce((sum, [, count]) => sum + count, 0);
		if (lost > 0) { row.notExercised = `the death dropped nothing, the player still holds ${lost}`; return; }
		const botDeaths = await bot.deaths(), at = died.map((value, i) => Math.floor(value) + wrong[i]);
		Object.assign(row, { away: Math.round(Math.hypot(died[0] - home[0], died[2] - home[2])), kinds: kinds.length, wrong });
		const since = Date.now();
		for (let order = 0; order < ORDERS; order++) {
			const end = await bot.start('fetch_things', { targetSelector: player.name, x: at[0], y: at[1], z: at[2], timeoutMs: ORDER_MS }, ORDER_MS).done;
			row.ends.push(end);
			if (/^FETCHED/.test(end.code) && !/same order/.test(end.message) || await bot.deaths() > botDeaths) break;
			await sleep(THINK_MS);
		}
		row.seconds = Math.round((Date.now() - since) / 1000);
		await sleep(2000);
		row.got = await bag(player, kinds);
		row.botDied = await bot.deaths() > botDeaths;
		row.own = {};
		for (const [item] of OWN) row.own[item] = await bot.held(`minecraft:${item}`);
		row.keptOwn = row.own.iron_sword >= 1 && row.own.stone_pickaxe >= 1;
		row.pass = row.got >= ENOUGH * row.lay && !row.botDied && row.keptOwn;
		if (!row.pass) row.failReason = `the player got ${row.got} of ${row.lay} back${row.botDied ? ', the bot died' : ''}${row.keptOwn ? '' : ', the bot gave its own away'}`;
	} catch (error) {
		row.error = String(error?.message ?? error).slice(0, 300);
	} finally {
		rows.push(row);
		await appendFile(path.join(out, 'runs.jsonl'), `${JSON.stringify(row)}\n`);
		console.log(`${row.name} ${row.error ?? row.notExercised ?? `${row.pass ? 'PASS' : 'FAIL'} got ${row.got} of ${row.lay} (${row.kinds} kinds) from ${row.away} blocks in ${row.seconds}s, own ${JSON.stringify(row.own)}`}`);
		for (const end of row.ends) console.log(`   ${end.code}: ${end.message}`);
	}
}

/** Sets the body on the first dry one of the drawn spots; [x,z] straight, or a turn and a distance round a place. */
async function land(s, body, spots, round, straight = false) {
	for (const [a, b] of spots) {
		const [x, z] = straight ? [a, b] : [Math.round(round[0] + Math.cos(a) * b), Math.round(round[2] + Math.sin(a) * b)];
		if (await placeOnLand(s, body, x, z)) { await sleep(500); return body.pos(); }
	}
	return null;
}

async function bag(player, kinds) {
	let sum = 0;
	for (const [item] of kinds) sum += await player.held(`minecraft:${item}`);
	return sum;
}
