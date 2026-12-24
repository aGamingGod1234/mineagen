// Provider-free "guard me while I build": node scripts/quality/test-guard-live.mjs PLAN.json OUT_DIR JAR [--strict|--descriptive]
// PLAN.json: { seeds: [...], walks: 4, legs: 4 }. One fresh natural world per seed, night, monsters on, normal speed. A
// "player" without weapon or armour goes a random route: legs of 15-35 blocks, standing 8-15 s after each as if it built.
// On every leg one mob (zombie, skeleton, spider or creeper, drawn) is set down 12-18 blocks from it, on top of the
// night's own. A bot 4-8 blocks away does one of two things on the very same walk, the order of the two drawn:
//   guard   one guard order.
//   follow  one follow_entity order: what it can do without guarding. Its own default reflexes defend it on both sides.
// An order that ends is given again after THINK_MS, a model round trip. Route, mobs, places and the bot's sword and armour
// are drawn from the seed and the walk's number, so nobody picked them. Per walk and side: the damage the player took (the
// game's own counter), its death, the bot's damage and deaths, the share of time within NEAR blocks, the ends of its orders.
// One pair passes when the guarded player fared better: it lived and the followed one died; or both died and it lived a
// quarter longer; or both lived and it took less damage. A pair where neither player took any, where both died about as
// soon, or where a side is broken, says nothing and is INVALID.
import { appendFile, mkdir, readFile, readdir } from 'node:fs/promises';
import path from 'node:path';
import { damageCounter } from './lib/damage-counter.mjs';
import { join } from './lib/live-bodies.mjs';
import { fresh, placeOnLand, playDice } from './lib/natural-land.mjs';
import { boot, unshownTickRate } from './watch-replay.mjs';
import { finishRun, EDIT_LOOP_HELP, FIXTURE_OUTCOME_HELP } from './lib/fixture-run.mjs';

const USAGE = 'Usage: test-guard-live.mjs PLAN.json OUT_DIR JAR [--strict|--descriptive] under slot.sh live with ARENA_HEADLESS_SERVER_TEMPLATE, JAVA_HOME, MINEAGEN_PLAYERS_GUARD=on and MINEAGEN_PLAYERS_FOLLOW_GIVE=on';
const cli = process.argv.slice(2);
if (cli.includes('--help')) { console.log(USAGE + '\n' + EDIT_LOOP_HELP + '\n' + FIXTURE_OUTCOME_HELP); process.exit(0); }
const strict = !cli.includes('--descriptive');
const [planFile, outArg, jarArg] = cli.filter(arg => !['--strict', '--descriptive'].includes(arg));
const template = process.env.ARENA_HEADLESS_SERVER_TEMPLATE, port = Number(process.env.SLOT_PORT_BASE);
if (!planFile || !outArg || !jarArg || !template || !port) { console.error(USAGE); process.exit(2); }
const plan = JSON.parse(await readFile(planFile, 'utf8'));
const walks = plan.walks ?? 4, legs = plan.legs ?? 4;
const NEAR = 8, THINK_MS = 6_000, LEG_MS = 25_000, ORDER_MS = 600_000;
const MOBS = ['zombie', 'skeleton', 'spider', 'creeper'], ARMOUR = [['head', 'helmet'], ['chest', 'chestplate'], ['legs', 'leggings'], ['feet', 'boots']];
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
		const player = await join(s, 'Player'), bot = await join(s, 'Bot');
		// A person at work goes on working: no reflex of ours fights or runs for the player.
		await s.bridge.send('reflex_update', player.record.agentId, { revision: 2, rules: [], yield: false });
		for (const body of [player, bot]) body.damage = await damageCounter(text => s.command(text), body.name);
		for (let walk = 0; walk < walks; walk++) await playPair(s, player, bot, seed, walk);
	} catch (error) {
		console.log(`[seed ${seed}] ERROR ${String(error?.stack ?? error).split('\n').slice(0, 2).join(' ')}`);
	} finally {
		await s?.stop().catch(() => {});
	}
}
const report = await finishRun(rows, { file: path.join(out, 'result.json'), planned: plan.seeds.length * walks, strict });
console.log(JSON.stringify(report));
process.exit(report.exitCode);

async function playPair(s, player, bot, seed, walk) {
	const roll = playDice(seed, walk), row = { name: `${seed}/${walk}`, seed: String(seed), walk, startedAt: Date.now() };
	const angle = () => roll() * 2 * Math.PI;
	// Everything the two sides share is drawn before either plays.
	const spots = Array.from({ length: 40 }, () => [Math.round((roll() - 0.5) * 6000), Math.round((roll() - 0.5) * 6000)]);
	const beside = Array.from({ length: 40 }, () => [angle(), 4 + roll() * 4]);
	const route = Array.from({ length: legs }, () => ({ way: angle(), length: 15 + roll() * 20, stand: 8_000 + roll() * 7_000,
		mobs: Array.from({ length: 1 }, () => ({ type: MOBS[Math.floor(roll() * MOBS.length)], after: roll() * 12_000, way: angle(), far: 12 + roll() * 6 })) }));
	const gear = { sword: roll() < 0.5 ? 'stone' : 'iron', armour: roll() < 0.5 ? null : 'iron' };
	const sides = roll() < 0.5 ? ['guard', 'follow'] : ['follow', 'guard'];
	Object.assign(row, { gear, first: sides[0], mobs: route.map(leg => leg.mobs.map(mob => mob.type)) });
	try {
		for (const side of sides) row[side] = await playSide(s, player, bot, side, { spots, beside, route, gear });
		const { guard, follow } = row;
		if ([guard, follow].some(one => one.playerDamage === null)) row.notExercised = 'the damage counter was unreadable';
		else if (guard.playerDamage === 0 && follow.playerDamage === 0) row.notExercised = 'nothing hurt the player on either side';
		else if (guard.playerDied !== follow.playerDied) row.pass = !guard.playerDied;
		else if (!guard.playerDied) row.pass = guard.playerDamage < follow.playerDamage;
		else if (Math.max(guard.seconds, follow.seconds) < 1.25 * Math.min(guard.seconds, follow.seconds)) row.notExercised = `both players died about as soon, after ${guard.seconds} and ${follow.seconds} s`;
		else row.pass = guard.seconds > follow.seconds;
		const told = one => `${one.playerDied ? 'died after' : 'lived through'} ${one.seconds} s, damage ${one.playerDamage}`;
		if (row.pass === false) row.failReason = `the guarded player ${told(guard)}; the followed one ${told(follow)}`;
	} catch (error) { row.error = String(error?.message ?? error).slice(0, 300); }
	rows.push(row);
	await appendFile(path.join(out, 'runs.jsonl'), `${JSON.stringify(row)}\n`);
	console.log(`${row.name} ${row.error ?? row.notExercised ?? (row.pass ? 'PASS' : 'FAIL')} ${gear.sword} sword, ${gear.armour ?? 'no'} armour, mobs ${row.mobs.flat().join(' ')}`);
	for (const side of sides) if (row[side]) { const r = row[side]; console.log(`   ${side}: player hurt ${r.playerDamage}${r.playerDied ? ' DIED' : ''}, bot hurt ${r.botDamage} deaths ${r.botDeaths}, near ${Math.round(100 * r.nearShare)}% of ${r.seconds}s; ${r.ends.map(end => `${end.code}: ${end.message}`).join(' | ')}`); }
}

async function playSide(s, player, bot, side, { spots, beside, route, gear }) {
	// Peaceful takes away what the other side left behind.
	await s.command('difficulty peaceful');
	for (const body of [player, bot]) await fresh(s, body);
	await s.command(`item replace entity ${bot.name} hotbar.0 with minecraft:${gear.sword}_sword`);
	await s.command(`item replace entity ${bot.name} weapon.offhand with minecraft:shield`);
	if (gear.armour) for (const [slot, piece] of ARMOUR) await s.command(`item replace entity ${bot.name} armor.${slot} with minecraft:${gear.armour}_${piece}`);
	await s.command('time set 14000');
	let landed = false;
	for (const [x, z] of spots) if (landed = await placeOnLand(s, player, x, z)) break;
	const start = landed && await player.pos();
	if (!start) throw new Error('no dry ground found');
	landed = false;
	for (const [way, far] of beside) if (landed = await placeOnLand(s, bot, Math.round(start[0] + Math.cos(way) * far), Math.round(start[2] + Math.sin(way) * far))) break;
	if (!landed) throw new Error('no dry ground beside the player');
	await sleep(3000);
	await s.command('difficulty normal');
	const before = { player: await player.damage(), bot: await bot.damage(), playerDeaths: await player.deaths(), botDeaths: await bot.deaths() };
	const since = Date.now(), ends = [];
	let going = true, near = 0, samples = 0, playerDied = false;
	const ordering = (async () => {
		while (going) {
			const run = side === 'guard' ? bot.start('guard', { targetSelector: player.name, timeoutMs: ORDER_MS }, ORDER_MS)
				: bot.start('follow_entity', { targetSelector: player.name, distance: 3, timeoutMs: ORDER_MS }, ORDER_MS);
			let ended = null;
			run.done.then(end => { ended = end; });
			while (going && !ended) await sleep(250);
			if (!ended) run.cancel();
			ends.push(await run.done);
			for (let waited = 0; waited < THINK_MS && going; waited += 250) await sleep(250);
		}
	})();
	const watching = (async () => {
		while (going) {
			const [p, b, deaths] = await Promise.all([player.pos(), bot.pos(), player.deaths()]);
			if (deaths > before.playerDeaths) { playerDied = true; going = false; break; }
			if (p && b) { samples++; if (Math.hypot(p[0] - b[0], p[1] - b[1], p[2] - b[2]) <= NEAR) near++; }
			await sleep(1000);
		}
	})();
	for (const leg of route) {
		if (!going) break;
		const coming = leg.mobs.map(async mob => { await sleep(mob.after); if (going) await send(s, player, mob); });
		await goLeg(player, leg, () => going);
		for (let waited = 0; waited < leg.stand && going; waited += 250) await sleep(250);
		await Promise.all(coming);
	}
	going = false;
	await Promise.all([ordering, watching]);
	const less = (a, b) => a === null || b === null ? null : Math.round((a - b) * 10) / 10;
	return { playerDamage: less(await player.damage(), before.player), playerDied: playerDied || await player.deaths() > before.playerDeaths,
		botDamage: less(await bot.damage(), before.bot), botDeaths: await bot.deaths() - before.botDeaths, seconds: Math.round((Date.now() - since) / 1000), nearShare: samples ? near / samples : 0, ends };
}

/** A walk that a mob breaks off is taken up again at once: the player does not wait for its guard. */
async function goLeg(player, leg, going) {
	const from = await player.pos(), until = Date.now() + LEG_MS;
	if (!from) return;
	const x = Math.round(from[0] + Math.cos(leg.way) * leg.length), z = Math.round(from[2] + Math.sin(leg.way) * leg.length);
	while (going() && until - Date.now() > 2000) {
		const end = await player.start('travel_to', { x, z, tolerance: 2, build: false, timeoutMs: until - Date.now() }, LEG_MS).done;
		if (end.state === 'SUCCEEDED') return;
		await sleep(500);
	}
}

async function send(s, player, mob) {
	const at = await player.pos();
	if (!at) return;
	const x = Math.round(at[0] + Math.cos(mob.way) * mob.far), z = Math.round(at[2] + Math.sin(mob.way) * mob.far);
	await s.command(`execute in minecraft:overworld positioned ${x} 0 ${z} positioned over motion_blocking_no_leaves run summon minecraft:${mob.type} ~0.5 ~ ~0.5`);
}
