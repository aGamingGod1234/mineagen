// Provider-free "a dig hits nobody who stands in the way": node scripts/quality/test-bystander-live.mjs OUT_DIR JAR [ROUNDS] [--descriptive]
// One server, a stone floor in the sky. The body stands in a one-block hole in solid stone and is told to walk out, so the
// walk digs, while somebody stands in the same hole for STAND_MS and then is taken away: the scene in which two bots killed
// each other. (dig_to and mine_vein with somebody in front of the block refuse by themselves, checked 24 Dec.) Golem, wolf
// and horse stand at the wall of a small room instead. Read: the bystander's health, the digger's and whether it got out.
// Spared: another bot, a villager, an iron golem, a tamed wolf and horse, a calm zombified piglin. A cow nobody owns is the
// control: it must be hit, or the dig never pointed at anybody.
// Then the other half: a bot struck once by a mate must not strike back; struck twice within 5 s it must defend itself.
// Last, two bots on exactly the same point in that hole, both told to walk out, the same way or opposite ways: both get out unhurt.
// The same with arrows whose shooter does not look at the struck body.
// Run it once with MINEAGEN_PLAYERS_SPARE_MATES=on and once with it off; off shows how often the hit happens at all.
import { appendFile, mkdir, readdir, readFile } from 'node:fs/promises';
import path from 'node:path';
import { join } from './lib/live-bodies.mjs';
import { finishRun, EDIT_LOOP_HELP, FIXTURE_OUTCOME_HELP } from './lib/fixture-run.mjs';
import { boot, unshownTickRate } from './watch-replay.mjs';

const USAGE = 'Usage: test-bystander-live.mjs OUT_DIR JAR [ROUNDS] [--strict|--descriptive] with ARENA_HEADLESS_SERVER_TEMPLATE, JAVA_HOME, SLOT_PORT_BASE and MINEAGEN_PLAYERS_SPARE_MATES=on|off';
const cli = process.argv.slice(2);
if (cli.includes('--help')) { console.log(USAGE + '\n' + EDIT_LOOP_HELP + '\n' + FIXTURE_OUTCOME_HELP); process.exit(0); }
const strict = !cli.includes('--descriptive');
const [outArg, jarArg, roundsArg = '3'] = cli.filter(arg => !['--strict', '--descriptive'].includes(arg));
const template = process.env.ARENA_HEADLESS_SERVER_TEMPLATE, port = Number(process.env.SLOT_PORT_BASE), rounds = Number(roundsArg);
if (!outArg || !jarArg || !template || !port || !(rounds > 0)) { console.error(USAGE); process.exit(2); }
const STAND_MS = 4_000, Y = 201, on = process.env.MINEAGEN_PLAYERS_SPARE_MATES === 'on';
const out = path.resolve(outArg);
await mkdir(out, { recursive: true });
if ((await readdir(out)).length) { console.error('Use a fresh output directory'); process.exit(2); }
const sleep = ms => new Promise(done => setTimeout(done, ms));
const ints = uuid => { const hex = uuid.replaceAll('-', ''); return `[I;${[0, 8, 16, 24].map(i => parseInt(hex.slice(i, i + 8), 16) | 0).join(',')}]`; };
const MOBS = {
	villager: () => '', iron_golem: () => '', wolf: owner => `,Owner:${owner},Sitting:1b`, horse: owner => `,Owner:${owner},Tame:1b`,
	zombified_piglin: () => '', cow: () => '',
};
/** These do not fit the hole, or stand below the line of sight in it. */
const IN_ROOM = new Set(['iron_golem', 'wolf', 'horse']);
const rows = [];
let s = null;
for (const signal of ['SIGTERM', 'SIGINT']) process.on(signal, () => { void (s?.stop() ?? Promise.resolve()).finally(() => process.exit(130)); });
const note = async (row) => { rows.push(row); await appendFile(path.join(out, 'runs.jsonl'), `${JSON.stringify(row)}\n`); console.log(`${row.name} ${row.pass ? 'PASS' : row.error ? 'ERROR' : 'FAIL'} ${JSON.stringify(row)}`); };

try {
	s = await boot(out, { jar: path.resolve(jarArg), template, port, world: null, seed: '7', spawnMonsters: false, goalTicks: 2_000_000, tickRate: unshownTickRate('its waits run on the wall clock') });
	const digger = await join(s, 'Digger'), mate = await join(s, 'Mate');
	const uuid = async (name) => { const n = String(await s.command(`data get entity ${name} UUID`)).match(/\[I;\s*(-?\d+),\s*(-?\d+),\s*(-?\d+),\s*(-?\d+)\]/).slice(1).map(Number); const h = n.map(v => (v >>> 0).toString(16).padStart(8, '0')).join(''); return [h.slice(0, 8), h.slice(8, 12), h.slice(12, 16), h.slice(16, 20), h.slice(20)].join('-'); };
	const owner = ints(await uuid('Digger')), ids = { Digger: await uuid('Digger'), Mate: await uuid('Mate') };
	const mobHealth = async () => { const m = String(await s.command('data get entity @e[tag=bystander,limit=1] Health')).match(/(-?[\d.]+)f\s*$/); return m ? Number(m[1]) : 0; };
	const reset = async () => {
		for (const body of [digger, mate]) if (await body.deaths()) throw new Error(`${body.name} died in an earlier scene`); // a dead body takes no orders
		for (const text of ['kill @e[tag=bystander]', 'execute in minecraft:overworld run forceload add 0 0', `fill -9 ${Y - 1} -9 9 ${Y - 1} 9 minecraft:stone`, `fill -9 ${Y} -9 9 ${Y + 4} 9 minecraft:air`,
			'tp Digger 0.5 201 0.5 -90 20', 'tp Mate 0.5 201 8.5 180 0', 'clear Digger', 'clear Mate', 'give Digger minecraft:stone_pickaxe']) await s.command(text);
		for (const name of ['Digger', 'Mate']) for (const text of [`effect give ${name} minecraft:instant_health 1 20 true`, `effect give ${name} minecraft:saturation 2 20 true`]) await s.command(text);
		await sleep(5_500); // longer than any blow is remembered
	};
	/** Whether a body's own defence began after this moment, from the server's danger logs (only Mate is ever struck here). */
	const defendedSince = async (from) => {
		const dir = path.join(out, 'server', 'arena-watch');
		const logs = await Promise.all((await readdir(dir)).filter(name => name.endsWith('-danger.jsonl')).map(name => readFile(path.join(dir, name), 'utf8')));
		return logs.join('\n').split('\n').some(line => line.includes('"rule":"default-defend"') && Number(/"atMs":(\d+)/.exec(line)?.[1]) > from);
	};
	for (let round = 0; round < rounds; round++) {
		for (const kind of ['bot', ...Object.keys(MOBS)]) {
			const row = { name: `${round}/walk/${kind}`, kind, round, on };
			try {
				await reset();
				const room = IN_ROOM.has(kind), x = room ? 2.2 : 0.5;
				await s.command(`fill -3 ${Y} -3 6 ${Y + 4} 3 minecraft:stone`);
				await s.command(room ? `fill 0 ${Y} -1 2 ${Y + 2} 1 minecraft:air` : `fill 0 ${Y} 0 0 ${Y + 1} 0 minecraft:air`);
				await s.command(`tp Digger 0.5 ${Y} 0.5 -90 0`);
				if (kind === 'bot') await s.command(`tp Mate ${x} ${Y} 0.5 -90 0`);
				else await s.command(`summon minecraft:${kind} ${x} ${Y} 0.5 {NoAI:1b,PersistenceRequired:1b,Tags:["bystander"]${MOBS[kind](owner)}}`);
				await sleep(1_500);
				const health = kind === 'bot' ? mate.health : mobHealth, before = await health(), own = await digger.health();
				const dig = digger.start('travel_to', { x: 9, y: Y, z: 0, tolerance: 1, timeoutMs: 15_000 }, 15_000);
				await sleep(STAND_MS);
				row.lost = Math.round((before - await health()) * 10) / 10;
				await s.command(kind === 'bot' ? `tp Mate 0.5 ${Y} 8.5` : `tp @e[tag=bystander,limit=1] 0.5 ${Y} 8.5`);
				row.end = await dig.done;
				row.diggerLost = Math.round((own - await digger.health()) * 10) / 10;
				row.out = (await digger.pos())?.[0] > 6;
				row.pass = kind === 'cow' ? row.lost > 0 : row.lost === 0 && row.diggerLost === 0;
				if (!row.pass) row.failReason = `${kind} lost ${row.lost} health, the digger ${row.diggerLost}`;
			} catch (error) { row.error = String(error?.message ?? error).slice(0, 200); }
			await note(row);
		}
		// Arrows fall on Mate from above, shot by Digger, who looks the other way: a bow is aimed over the head or ahead of a walker.
		for (const [weapon, blows] of [['blow', 1], ['blow', 2], ['blow', 6], ['arrow', 1], ['arrow', 2]]) {
			const row = { name: `${round}/${weapon}s/${blows}`, kind: `${blows} ${weapon}${blows > 1 ? 's' : ''}`, round, on };
			try {
				await reset();
				// A wall behind each: a blow would throw them out of the other's reach.
				for (const x of [-1, 3]) await s.command(`fill ${x} ${Y} -1 ${x} ${Y + 2} 1 minecraft:stone`);
				await s.command(`tp Mate 2.5 ${Y} 0.5 90 0`);
				if (weapon === 'arrow') await s.command(`tp Digger 0.5 ${Y} 0.5 90 0`);
				// Unarmoured, six blows killed the struck body, and the scenes after it had nobody in them.
				if (blows === 6) for (const [slot, piece] of [['head', 'helmet'], ['chest', 'chestplate'], ['legs', 'leggings'], ['feet', 'boots']]) await s.command(`item replace entity Mate armor.${slot} with minecraft:iron_${piece}`);
				await sleep(1_500);
				// Whoever strikes looks first; after a fight the body still faced where it had turned to.
				if (weapon === 'blow') row.look = (await digger.start('look_at', { x: 2.5, y: Y + 1, z: 0.5 }, 3_000).done).code;
				const own = await digger.health(), theirs = await mate.health(), low = { own, theirs };
				// A fed body heals within seconds: the lowest reading counts, not the last.
				let reading = true;
				const watch = (async () => { while (reading) { low.own = Math.min(low.own, await digger.health()); low.theirs = Math.min(low.theirs, await mate.health()); await sleep(100); } })();
				row.ends = [];
				const from = Date.now();
				for (let i = 0; i < blows; i++) { if (i) await sleep(900); row.ends.push(weapon === 'arrow' ? String(await s.command(`execute at Mate run summon arrow ~ ~2.6 ~ {Owner:${owner},Motion:[0d,-1.5d,0d],damage:2d}`)).slice(0, 80) : (await digger.start('attack', { targetId: ids.Mate, timeoutMs: 3_000 }, 3_000).done).code); }
				await sleep(weapon === 'arrow' ? 8_000 : 5_000);
				reading = false;
				await watch;
				row.lost = Math.round((theirs - low.theirs) * 10) / 10;
				row.diggerLost = Math.round((own - low.own) * 10) / 10;
				row.defended = await defendedSince(from);
				// The body does not run after a shooter, so against arrows its defence starting is the answer, not a hit back.
				const answered = weapon === 'arrow' ? row.defended : row.diggerLost > 0;
				row.pass = row.lost > 0 && answered === (blows > 1);
				if (!row.pass) row.failReason = `struck ${blows}x for ${row.lost}, struck back for ${row.diggerLost}, defence ${row.defended ? 'began' : 'never began'}`;
			} catch (error) { row.error = String(error?.message ?? error).slice(0, 200); }
			await note(row);
		}
		for (const [ways, toward] of [['one way', 9], ['two ways', -9]]) {
			const row = { name: `${round}/same point/${ways}`, kind: `same point, ${ways}`, round, on };
			try {
				await reset();
				await s.command(`fill -4 ${Y} -3 4 ${Y + 4} 3 minecraft:stone`);
				await s.command(`fill 0 ${Y} 0 0 ${Y + 1} 0 minecraft:air`);
				await s.command('give Mate minecraft:stone_pickaxe');
				for (const name of ['Digger', 'Mate']) await s.command(`tp ${name} 0.5 ${Y} 0.5 -90 0`);
				await sleep(1_500);
				const bodies = [digger, mate], before = await Promise.all(bodies.map(body => body.health()));
				const ends = await Promise.all(bodies.map((body, i) => body.start('travel_to', { x: i ? toward : 9, y: Y, z: 0, tolerance: 1, timeoutMs: 30_000 }, 30_000).done));
				row.ends = ends.map(end => end.code);
				row.lost = await Promise.all(bodies.map(async (body, i) => Math.round((before[i] - await body.health()) * 10) / 10));
				row.at = await Promise.all(bodies.map(body => body.pos()));
				row.pass = row.at.every(at => Math.abs(at?.[0] ?? 0) > 5) && row.lost.every(lost => lost === 0);
				if (!row.pass) row.failReason = `ended ${row.ends.join(', ')} at x ${row.at.map(at => Math.round(at?.[0]))}, lost ${row.lost.join(' and ')}`;
			} catch (error) { row.error = String(error?.message ?? error).slice(0, 200); }
			await note(row);
		}
	}
} catch (error) { console.log(`ERROR ${String(error?.stack ?? error).split('\n').slice(0, 3).join(' ')}`); } finally { await s?.stop().catch(() => {}); }
const report = await finishRun(rows, { file: path.join(out, 'result.json'), planned: rounds * (Object.keys(MOBS).length + 8), strict });
console.log(JSON.stringify(report));
process.exit(report.exitCode);
