// Provider-free "follow me" and "bring me that": node scripts/quality/test-follow-live.mjs PLAN.json OUT_DIR JAR [--strict|--descriptive]
// PLAN.json: { seeds: [...], walks: 5, legs: 4, jobs: 6 }. One fresh natural world per seed, monsters on, normal speed. Three bodies: a
// "player" that walks a random route (legs of 25-70 blocks in a random direction, standing still 2-6 s between them) and two
// followers on the very same walk, both starting 6-14 blocks from the player:
//   order  one follow_entity order, then one give_item order.
//   hand   what the AI has without them: every THINK_MS (a model round trip) one travel_to to where its own observation
//          shows the player, or last showed them; then the walk to the player, a look at them and a drop_item.
// After the walk the player works on the spot: jobs times it walks to a drawn place within 4 blocks and digs the ground
// beside it, the followers still following; read twice a second is how close each comes (under CROWD blocks is in the way).
// The route is drawn from the seed and the walk's number, so nobody picked it. The giver starts its hand-over 20-60 blocks
// from the player, who stands still. Per walk and side: share of the walk within NEAR blocks of the player (positions read
// over RCON each second), the largest gap, whether the player held the items at the end (counted in the player's bag),
// deaths, the longest time in a row within CROWD of the working player, and each order's end. A walk whose player died or never moved 20 blocks is INVALID.
import { appendFile, mkdir, readFile, readdir } from 'node:fs/promises';
import path from 'node:path';
import { respawnBody } from './room-body-link.mjs';
import { join } from './lib/live-bodies.mjs';
import { boot, unshownTickRate } from './watch-replay.mjs';
import { finishRun, EDIT_LOOP_HELP, FIXTURE_OUTCOME_HELP } from './lib/fixture-run.mjs';

const USAGE = 'Usage: test-follow-live.mjs PLAN.json OUT_DIR JAR [--strict|--descriptive] under slot.sh live with ARENA_HEADLESS_SERVER_TEMPLATE, JAVA_HOME and MINEAGEN_PLAYERS_FOLLOW_GIVE=on';
const cli = process.argv.slice(2);
if (cli.includes('--help')) { console.log(USAGE + '\n' + EDIT_LOOP_HELP + '\n' + FIXTURE_OUTCOME_HELP); process.exit(0); }
const strict = !cli.includes('--descriptive');
const [planFile, outArg, jarArg] = cli.filter(arg => !['--strict', '--descriptive'].includes(arg));
const template = process.env.ARENA_HEADLESS_SERVER_TEMPLATE, port = Number(process.env.SLOT_PORT_BASE);
if (!planFile || !outArg || !jarArg || !template || !port) { console.error(USAGE); process.exit(2); }
const plan = JSON.parse(await readFile(planFile, 'utf8'));
const walks = plan.walks ?? 5, legs = plan.legs ?? 4, jobs = plan.jobs ?? 6;
const NEAR = 8, CROWD = 1.5, CROWD_MAX_S = 1, THINK_MS = Number(process.env.FOLLOW_THINK_MS ?? 6_000), GIVE_MS = 90_000;
const GIFTS = [['minecraft:bread', 3], ['minecraft:iron_ingot', 5], ['minecraft:cobblestone', 64], ['minecraft:oak_log', 16], ['minecraft:torch', 20], ['minecraft:diamond', 1]];
const out = path.resolve(outArg);
await mkdir(out, { recursive: true });
if ((await readdir(out)).length) { console.error('Use a fresh output directory'); process.exit(2); }
const sleep = ms => new Promise(done => setTimeout(done, ms));
/** A small seeded generator (mulberry32), so a walk is the same walk every time. */
const dice = (seed) => { let a = seed >>> 0; return () => { a = (a + 0x6D2B79F5) >>> 0; let t = a; t = Math.imul(t ^ (t >>> 15), t | 1); t ^= t + Math.imul(t ^ (t >>> 7), t | 61); return ((t ^ (t >>> 14)) >>> 0) / 4294967296; }; };
const gap = (a, b) => a && b ? Math.hypot(a[0] - b[0], a[1] - b[1], a[2] - b[2]) : NaN;
/** The player as this body's own observation shows them, or null. */
const seenPlayer = (body, name) => (body.latest()?.entities ?? []).find(e => (e.type ?? e.typeId) === 'minecraft:player' && [e.name, e.displayName, e.playerName].includes(name)) ?? null;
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
		const player = await join(s, 'Player'), order = await join(s, 'Order'), hand = await join(s, 'Hand');
		for (let walk = 0; walk < walks; walk++) await playWalk(s, { player, order, hand }, seed, walk);
	} catch (error) {
		console.log(`[seed ${seed}] ERROR ${String(error?.stack ?? error).split('\n').slice(0, 2).join(' ')}`);
	} finally {
		await s?.stop().catch(() => {});
	}
}
const report = await finishRun(rows, { file: path.join(out, 'result.json'), planned: plan.seeds.length * walks * 2, strict });
console.log(JSON.stringify(report));
process.exit(report.exitCode);

async function placeOnLand(s, body, x, z) {
	await s.command(`forceload add ${x} ${z}`);
	for (let wait = 0; wait < 1200 && !/time is/i.test(await s.command(`execute if loaded ${x} 0 ${z} run time query gametime`)); wait++) await sleep(50);
	const at = async (over, cell, block) => /passed/i.test(String(await s.command(`execute positioned ${x} 0 ${z} positioned over ${over} if block ${cell} ${block}`)));
	const top = (block) => at('motion_blocking', '~ ~-1 ~', block);
	// The highest block that is no leaf may be a trunk inside its crown: a body set down there hangs in the tree, where nobody starts a walk.
	const wet = await top('minecraft:water') || await top('minecraft:lava') || await top('#minecraft:ice') || await top('minecraft:powder_snow')
		|| await at('motion_blocking_no_leaves', '~ ~-1 ~', '#minecraft:logs') || await at('motion_blocking_no_leaves', '~ ~ ~', '#minecraft:leaves') || await at('motion_blocking_no_leaves', '~ ~1 ~', '#minecraft:leaves');
	if (!wet) await s.command(`execute in minecraft:overworld positioned ${x} 0 ${z} positioned over motion_blocking_no_leaves run tp ${body.name} ~0.5 ~ ~0.5`);
	await s.command(`forceload remove ${x} ${z}`);
	return !wet;
}

async function fresh(s, body) {
	if (!(await body.health() > 0)) await respawnBody({ command: s.command, health: body.health, sleep, send: (...args) => s.bridge.send(...args) }, body.record, body.name);
	for (const text of [`clear ${body.name}`, `effect clear ${body.name}`, `effect give ${body.name} minecraft:instant_health 1 20 true`, `effect give ${body.name} minecraft:saturation 2 20 true`]) await s.command(text);
}

async function playWalk(s, { player, order, hand }, seed, walk) {
	const roll = dice(Number(BigInt.asIntN(32, BigInt(seed))) ^ Math.imul(walk + 1, 0x9E3779B1));
	const row = (side) => ({ name: `${seed}/${walk}/${side}`, seed: String(seed), walk, side, startedAt: Date.now() });
	const sides = [{ body: order, row: row('order') }, { body: hand, row: row('hand') }];
	try {
		for (const body of [player, order, hand]) await fresh(s, body);
		await s.command('time set 1000');
		let x, z, landed = false;
		for (let i = 0; i < 40 && !landed; i++) { x = Math.round((roll() - 0.5) * 6000); z = Math.round((roll() - 0.5) * 6000); landed = await placeOnLand(s, player, x, z); }
		for (const { body } of sides) {
			landed = false;
			for (let i = 0; i < 40 && !landed; i++) { const a = roll() * 2 * Math.PI, d = 6 + roll() * 8; landed = await placeOnLand(s, body, Math.round(x + Math.cos(a) * d), Math.round(z + Math.sin(a) * d)); }
		}
		if (!landed) throw new Error('no dry ground found');
		await sleep(3000);
		for (const side of sides) { side.near = 0; side.samples = 0; side.far = 0; side.deaths = await side.body.deaths(); }
		const playerDeaths = await player.deaths(), from = await player.pos();
		let walking = true, walked = 0, last = from;
		const route = [];
		const follow = order.start('follow_entity', { targetSelector: player.name, distance: 3, timeoutMs: 600_000 }, 600_000);
		let followEnd = null;
		follow.done.then(end => { followEnd = end; });
		let following = true;
		const steering = steer(hand, player.name, () => following);
		const sampling = (async () => {
			while (walking) {
				const [p, ...others] = await Promise.all([player.pos(), order.pos(), hand.pos()]);
				if (p && last) walked += gap(p, last);
				last = p ?? last;
				others.forEach((at, i) => { const d = gap(at, p); if (Number.isFinite(d)) { sides[i].samples++; if (d <= NEAR) sides[i].near++; sides[i].far = Math.max(sides[i].far, d); } });
				await sleep(1000);
			}
		})();
		for (let leg = 0; leg < legs; leg++) {
			const a = roll() * 2 * Math.PI, d = 25 + roll() * 45, at = await player.pos(), pause = 2000 + roll() * 4000;
			if (!at) break;
			const end = await player.start('travel_to', { x: Math.round(at[0] + Math.cos(a) * d), z: Math.round(at[2] + Math.sin(a) * d), tolerance: 2, build: false, timeoutMs: 45_000 }, 45_000).done;
			route.push(`${end.state} ${end.code}`);
			await sleep(pause);
		}
		walking = false;
		await sampling;
		await work(player, sides, roll);
		following = false;
		const steered = await steering;
		follow.cancel();
		await follow.done;
		const died = await player.deaths() > playerDeaths;
		for (const side of sides) Object.assign(side.row, side.work, { walked: Math.round(walked), route, nearShare: side.samples ? side.near / side.samples : null, farthest: Math.round(side.far), walkSeconds: side.samples, walkDeaths: await side.body.deaths() - side.deaths });
		sides[0].row.followEnd = followEnd;
		sides[1].row.steered = steered;
		if (died || walked < 20) for (const { row: r } of sides) r.notExercised = died ? 'the player died on the walk' : `the player walked only ${Math.round(walked)} blocks`;
		// The hand-over, one side after the other; the player stands where the walk ended.
		for (const side of sides) await handOver(s, side, player, roll);
	} catch (error) {
		for (const { row: r } of sides) r.error = String(error?.message ?? error).slice(0, 300);
	}
	for (const { row: r } of sides) {
		if (!r.error && !r.notExercised) r.pass = r.nearShare >= 0.5 && r.gave === r.asked && r.walkDeaths === 0 && r.giveDeaths === 0 && !(r.side === 'order' && r.crowdSeconds > CROWD_MAX_S);
		if (r.pass === false) r.failReason = `near ${Math.round(100 * r.nearShare)}% of the walk, player got ${r.gave} of ${r.asked}, deaths ${r.walkDeaths + r.giveDeaths}, in the player's way ${r.crowdSeconds} s in a row`;
		rows.push(r);
		await appendFile(path.join(out, 'runs.jsonl'), `${JSON.stringify(r)}\n`);
		console.log(`${r.name} ${r.error ?? r.notExercised ?? `${r.pass ? 'PASS' : 'FAIL'} near=${Math.round(100 * r.nearShare)}% of ${r.walkSeconds}s farthest=${r.farthest} walked=${r.walked} gave=${r.gave}/${r.asked} in ${r.giveSeconds}s closest=${r.closest} crowd=${r.crowdSeconds}s jobs=${r.jobsDone} deaths=${r.walkDeaths}+${r.giveDeaths}`}\n   ${r.followEnd ? `follow ${r.followEnd.code}: ${r.followEnd.message}` : `steered ${r.steered?.length ?? 0} times: ${(r.steered ?? []).join(' ')}`}\n   give ${r.giveEnd?.code}: ${r.giveEnd?.message}`);
	}
}

/** The player digs round about; per side the closest it came and the longest time in a row within CROWD of the player. */
async function work(player, sides, roll) {
	const centre = await player.pos();
	let busy = true, done = 0;
	for (const side of sides) side.work = { closest: null, crowdSeconds: 0, workNearShare: 0 };
	const reading = (async () => {
		const since = sides.map(() => null), near = sides.map(() => 0);
		let samples = 0;
		while (busy) {
			const [p, ...others] = await Promise.all([player.pos(), ...sides.map(side => side.body.pos())]), now = Date.now();
			if (p) samples++;
			others.forEach((at, i) => {
				if (!at || !p) return;
				const flat = Math.hypot(at[0] - p[0], at[2] - p[2]), level = Math.abs(at[1] - p[1]) < 2, w = sides[i].work;
				if (level) w.closest = Math.min(w.closest ?? Infinity, Math.round(flat * 100) / 100);
				if (gap(at, p) <= NEAR) near[i]++;
				if (!level || flat >= CROWD) { since[i] = null; return; }
				since[i] ??= now;
				w.crowdSeconds = Math.max(w.crowdSeconds, Math.round((now - since[i]) / 100) / 10);
			});
			await sleep(500);
		}
		sides.forEach((side, i) => { side.work.workNearShare = samples ? near[i] / samples : null; });
	})();
	for (let job = 0; job < jobs && centre; job++) {
		const a = roll() * 2 * Math.PI, d = 1 + roll() * 3, turn = Math.floor(roll() * 4);
		await player.start('travel_to', { x: Math.round(centre[0] + Math.cos(a) * d), z: Math.round(centre[2] + Math.sin(a) * d), tolerance: 1, build: false, timeoutMs: 8_000 }, 8_000).done;
		const at = await player.pos();
		if (!at) break;
		const [dx, dz] = [[1, 0], [-1, 0], [0, 1], [0, -1]][turn];
		const end = await player.start('break_block', { x: Math.floor(at[0]) + dx, y: Math.floor(at[1]) - 1, z: Math.floor(at[2]) + dz, timeoutMs: 6_000 }, 6_000).done;
		if (end.state === 'SUCCEEDED') done++;
	}
	busy = false;
	await reading;
	for (const side of sides) side.work.jobsDone = done;
}

/** The AI without the order: one walk a thought to where it sees the player, or last saw them. */
async function steer(body, name, going) {
	const ends = [];
	let last = null, run = null;
	while (going()) {
		const seen = seenPlayer(body, name);
		if (seen) last = { x: seen.x ?? seen.position?.x, y: seen.y ?? seen.position?.y, z: seen.z ?? seen.position?.z };
		if (last) {
			if (run) { run.cancel(); ends.push((await run.done).code); }
			run = body.start('travel_to', { x: last.x, y: last.y, z: last.z, tolerance: 3, build: false, timeoutMs: 60_000 }, 60_000);
		}
		for (let waited = 0; waited < THINK_MS && going(); waited += 250) await sleep(250);
	}
	if (run) { run.cancel(); ends.push((await run.done).code); }
	return ends;
}

async function handOver(s, side, player, roll) {
	const { body, row } = side, [item, asked] = GIFTS[Math.floor(roll() * GIFTS.length)];
	await fresh(s, body);
	await s.command(`clear ${player.name}`);
	const at = await player.pos();
	let landed = false;
	for (let i = 0; i < 40 && !landed; i++) { const a = roll() * 2 * Math.PI, d = 20 + roll() * 40; landed = await placeOnLand(s, body, Math.round(at[0] + Math.cos(a) * d), Math.round(at[2] + Math.sin(a) * d)); }
	await s.command(`give ${body.name} ${item} ${asked}`);
	await sleep(3000);
	const deaths = await body.deaths(), t0 = Date.now();
	Object.assign(row, { gift: item, asked });
	if (side.row.side === 'order') row.giveEnd = await body.start('give_item', { targetSelector: player.name, itemId: item, count: asked, timeoutMs: GIVE_MS }, GIVE_MS).done;
	else row.giveEnd = await handGive(body, player, item, asked, at);
	row.giveSeconds = Math.round((Date.now() - t0) / 1000);
	await sleep(1500);
	row.gave = await player.held(item);
	row.giveDeaths = await body.deaths() - deaths;
}

/** By hand: walk to the place the player named (it is told), look at them, drop the stack; one thought between calls. */
async function handGive(body, player, item, asked, at) {
	const until = Date.now() + GIVE_MS;
	let end = null;
	while (Date.now() < until) {
		end = await body.start('travel_to', { x: at[0], y: at[1], z: at[2], tolerance: 2, build: false, timeoutMs: Math.max(1000, until - Date.now()) }, GIVE_MS).done;
		await sleep(THINK_MS);
		if (end.state === 'SUCCEEDED') break;
	}
	if (end?.state !== 'SUCCEEDED') return end;
	const seen = seenPlayer(body, player.name) ?? { x: at[0], y: at[1], z: at[2] };
	await body.start('look_at', { x: seen.x ?? seen.position.x, y: (seen.y ?? seen.position.y) + 1, z: seen.z ?? seen.position.z }, 10_000).done;
	await sleep(THINK_MS);
	const inventory = body.latest()?.inventory, row = (inventory?.items ?? []).find(stack => stack.itemId === item);
	const slot = row?.slot === 'mainhand' ? inventory.selectedSlot : row?.slot;
	if (!Number.isInteger(slot)) return { state: 'FAILED', code: 'NOT_HELD', message: `no ${item} in the bag` };
	return body.start('drop_item', { slot, count: asked }, 10_000).done;
}
