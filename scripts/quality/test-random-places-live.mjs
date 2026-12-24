#!/usr/bin/env node
// Random places: the body alone (no model call) gets walk and dig orders recorded in full games, each somewhere it has
// never been, and the count of orders not finished says how it plays. Scored with the full games' own rule for one move
// (lib/breakdowns.mjs classifyMove); README.md "Random places" lists where the count differs. Three steps:
//   --draw POOL.jsonl --batch NAME --places N [--per-world 8] --out DRAW.json
//       draws the orders and new worlds (lib/random-places.mjs). A new batch name is a new set of worlds.
//   DRAW.json OUT_DIR JAR --world wNNN --survey
//       puts the body down in each place and freezes the start cell and the order as absolute numbers
//       (OUT_DIR/result.json rows, .place). A place with no fitting start (deep sea, lava in the walls) is dropped here,
//       before any arm plays it. --freeze DRAW.json BATCH_OUT/ARM/result.json --out PLACES.json joins them.
//   PLACES.json OUT_DIR JAR --world wNNN
//       plays the frozen places: every arm gets the same world, start, bag, health, food, hour, mobs and first order.
//       Then three more orders (--orders at the draw) with nothing reset, each drawn as the games followed an order that
//       ended that way, asking again for the same target about as often as they did (nextOrder), but never for one the body
//       already stands at unless the recorded walk began at its goal too (freeFinish). row.finished counts them.
//   --compare A/result.json B/result.json --planned PLACES.json
//       orders finished, compared place by place: the place is the unit, however many orders it holds.
// Launch the middle two under slot.sh live (SLOT_PORT_BASE) with ARENA_HEADLESS_SERVER_TEMPLATE and JAVA_HOME.
// FIXTURE_TICK_RATE sets the clock while the body plays (sprint: as fast as the machine goes); setup runs at 20.
// The ground round every place is generated once a machine and kept in RANDOM_PLACES_GROUND (default: beside the warm
// servers); each side starts from a copy, so only the first pays for it. RANDOM_PLACES_GROUND=fresh generates it every time.
import { createHash } from 'node:crypto';
import { existsSync } from 'node:fs';
import { cp, readFile, rename, stat, writeFile, mkdir, readdir, rm } from 'node:fs/promises';
import path from 'node:path';
import { setTimeout as pause } from 'node:timers/promises';
import { fileURLToPath } from 'node:url';
import { damageCounter, damageEvidence, deathCounter } from './lib/damage-counter.mjs';
import { FIXTURE_OUTCOME_HELP, finishRun } from './lib/fixture-run.mjs';
import { regionFiles } from './lib/room-worlds.mjs';
import { classifyMove } from './lib/breakdowns.mjs';
import { aim, aimsAtSeen, asCounted, bagCommands, cameOut, comparePlaces, drawPlaces, freeFinish, nextOrder, orderAfterOrder, pickaxeOf, placedOrder, randomFrom, rankSeen, recordedRuns, sameTarget, seenGoals, sideOrder, tunnelBox, tunnelCells, tunnelCommands } from './lib/random-places.mjs';

const argv = process.argv.slice(2);
const flag = (name, fallback = null) => { const i = argv.indexOf(name); return i < 0 ? fallback : argv[i + 1]; };
const has = name => argv.includes(name);
const json = async file => JSON.parse(await readFile(file, 'utf8'));
const USAGE = 'Usage: test-random-places-live.mjs PLACES.json OUT_DIR JAR --world wNNN [--survey] | --draw POOL.jsonl --batch NAME --places N [--orders 4] --out FILE | --freeze DRAW.json RESULT.json --out FILE | --compare A.json B.json [--planned PLACES.json]';
if (has('--help')) { console.log(`${USAGE}\n${FIXTURE_OUTCOME_HELP}`); process.exit(0); }

if (has('--draw')) {
	const pool = (await readFile(flag('--draw'), 'utf8')).split('\n').filter(Boolean).map(line => JSON.parse(line));
	const worlds = drawPlaces({ pool, batch: flag('--batch'), places: Number(flag('--places')), perWorld: Number(flag('--per-world', 8)) });
	await writeFile(flag('--out'), JSON.stringify({ batch: flag('--batch'), orders: Number(flag('--orders', 4)), worlds, links: recordedRuns(pool).links }));
	const kinds = {};
	for (const place of worlds.flatMap(world => world.places)) { const key = `${place.from.type} ${place.kind}`; kinds[key] = (kinds[key] ?? 0) + 1; }
	console.log(JSON.stringify({ worlds: worlds.length, kinds }));
	process.exit(0);
}
if (has('--freeze')) {
	const at = argv.indexOf('--freeze'), draw = await json(argv[at + 1]), rows = new Map((await json(argv[at + 2])).map(row => [row.name, row]));
	const dropped = {};
	for (const world of draw.worlds) world.places = world.places.flatMap(place => {
		const row = rows.get(place.id);
		if (row?.place) return [{ ...place, ...row.place }];
		const why = String(row?.dropped ?? row?.error ?? 'never surveyed').split('\n')[0].slice(0, 80);
		dropped[why] = (dropped[why] ?? 0) + 1;
		return [];
	});
	draw.worlds = draw.worlds.filter(world => world.places.length);
	await writeFile(flag('--out'), JSON.stringify(draw));
	console.log(JSON.stringify({ worlds: draw.worlds.length, places: draw.worlds.reduce((n, world) => n + world.places.length, 0), dropped }));
	process.exit(0);
}
if (has('--compare')) {
	const at = argv.indexOf('--compare'), [a, b] = [await json(argv[at + 1]), await json(argv[at + 2])].map(rows => new Map(rows.map(row => [row.name, asCounted(row)])));
	// Against the places file a room that never came home counts as lost too.
	const names = has('--planned') ? (await json(flag('--planned'))).worlds.flatMap(world => world.places.map(place => place.id)) : [...new Set([...a.keys(), ...b.keys()])];
	console.log(JSON.stringify(comparePlaces(names, a, b)));
	process.exit(0);
}

const { boot, fixtureTickRate } = await import('./watch-replay.mjs');
const { ReflexBook } = await import('../../coordinator/src/reflexes.mjs');
const [placesFile, outArg, jarArg] = argv.filter((value, i) => !value.startsWith('--') && argv[i - 1] !== '--world');
const template = process.env.ARENA_HEADLESS_SERVER_TEMPLATE, port = Number(process.env.SLOT_PORT_BASE);
if (!placesFile || !outArg || !jarArg || !flag('--world') || !template || !port || !process.env.JAVA_HOME) { console.error(USAGE); process.exit(2); }
const surveying = has('--survey');
// The body is dressed and turned at 20 ticks a second, or, with RANDOM_PLACES_SETUP=fast, at the clock it plays at: a command
// or a look takes about as many ticks either way, and a server at 20 answers one command a tick.
const setupRate = () => process.env.RANDOM_PLACES_SETUP === 'fast' ? s.fastRate() : s.normalRate();
// The side this server plays (compare-places.mjs), packed with its code: its name and its fixed rule for the orders it is given.
const side = process.env.RANDOM_PLACES_SIDE ? await json(process.env.RANDOM_PLACES_SIDE) : {};
// The recorded order as this side's own code would write it now; it lies beside that code (places-side.mjs packCode).
const { asWritten } = side.asWritten ? await import(new URL('../../as-written.mjs', import.meta.url)) : {};
const drawn = await json(placesFile), world = drawn.worlds.find(row => row.world === flag('--world'));
if (!world) { console.error(`no world ${flag('--world')}`); process.exit(2); }
const out = path.resolve(outArg);
await mkdir(out, { recursive: true });
if ((await readdir(out)).length) { console.error('Use a fresh output directory'); process.exit(2); }

const AGENT = 'Probe', OVERWORLD = 'minecraft:overworld';
const sleep = ms => new Promise(done => setTimeout(done, ms));
const round = (value, digits = 2) => Math.round(value * 10 ** digits) / 10 ** digits;
const number = text => Number((/(-?\d+(?:\.\d+)?)[fdbs]?\s*$/.exec(String(text).trim()) ?? [])[1]);
const rows = [], GROUND_CHUNKS = 7;
// Minecraft's watchdog counts how far a server is behind its clock, so at the fast clock a busy machine gets a healthy one killed.
const bootWorld = (dir, ready) => boot(path.join(out, dir), { jar: path.resolve(jarArg), template, port, world: ready, seed: world.seed, tickRate: fixtureTickRate(), spawnMonsters: true, readyTimeoutMs: 60_000, discardOnStop: true, extraProperties: 'max-tick-time=-1\n' });
// Only the ground: made for the servers beside this one, unless one of them is at it already.
if (has('--ground')) { await readyGround({ wait: false }); await rm(out, { recursive: true, force: true }); process.exit(0); }
const setupBegan = Date.now(), ground = surveying ? null : await readyGround();
const s = await bootWorld('run', ground);
console.log(`[ground] ${ground ? 'ready-made' : 'fresh'}, server up after ${Math.round((Date.now() - setupBegan) / 100) / 10} s`);
const stop = signal => { try { s.child?.kill('SIGKILL'); } catch { /* already gone */ } process.exit(signal); };
process.on('SIGTERM', () => stop(143));
process.on('SIGINT', () => stop(130));
process.on('unhandledRejection', error => console.error(`unhandled: ${error?.message ?? error}`));

/**
 * This world as generated, with the ground round every place in it: made by the first server of a machine to need it,
 * with the clock stopped so nothing in it has moved, and waited for by the others. Null when every server makes its own.
 */
async function readyGround({ wait = true } = {}) {
	const root = process.env.RANDOM_PLACES_GROUND ?? (process.env.ARENA_FIXTURE_HOST_DIR ? path.join(process.env.ARENA_FIXTURE_HOST_DIR, 'ground') : 'fresh');
	if (root === 'fresh') return null;
	const places = createHash('sha256').update(JSON.stringify(world.places.map(({ from, start }) => [from.start.dim, start]))).digest('hex').slice(0, 12), kept = path.join(root, `${world.seed}-${places}`), lock = `${kept}.lock`, made = path.join(kept, 'world');
	await mkdir(root, { recursive: true });
	for (;;) {
		if (existsSync(made)) return made;
		if (await mkdir(lock).then(() => true, () => false)) break;
		if (!wait) return null;
		// Its maker died: a world takes well under a minute.
		if (Date.now() - (await stat(lock).catch(() => ({ mtimeMs: Date.now() }))).mtimeMs > 240_000) await rm(lock, { recursive: true, force: true });
		await sleep(250);
	}
	let maker = null;
	try {
		if (existsSync(made)) return made;
		maker = await bootWorld('ground', null);
		await maker.command('tick freeze');
		for (const { from, start } of world.places) await loadChunks(maker, from.start.dim, start);
		await maker.command('save-off');
		await maker.command('forceload remove all');
		await maker.command(`execute in minecraft:the_nether run forceload remove all`);
		await maker.command('tick unfreeze');
		const saved = String(await maker.command('save-all flush'));
		if (!/saved the game/i.test(saved)) throw new Error(`the ground was not saved: ${saved.slice(0, 120)}`);
		const temp = `${kept}.tmp-${process.pid}`;
		await cp(path.join(out, 'ground', 'server', 'world'), path.join(temp, 'world'), { recursive: true, filter: from => path.basename(from) !== 'session.lock' });
		await rename(temp, kept);
		return made;
	} finally {
		await maker?.stop().catch(error => console.log(`ground server stop: ${error.message}`));
		await rm(path.join(out, 'ground'), { recursive: true, force: true }).catch(() => {});
		await rm(lock, { recursive: true, force: true });
	}
}
/**
 * Generates the chunks a body at this start sees and walks into, in the order a play without ready ground makes them: the
 * box of loadGround first, then the rest. Trees, ores and springs reach into the next chunk, so another order is another place.
 */
async function loadChunks(server, dim, [x, , z]) {
	const [cx, cz] = [Math.floor(x / 16), Math.floor(z / 16)], until = Date.now() + 120_000, near = [x - 40, z - 40, x + 40, z + 40].map(Math.floor);
	// A command takes at most 256 chunks, so the rest comes a quarter at a time.
	const quarters = [[-GROUND_CHUNKS, -GROUND_CHUNKS], [0, -GROUND_CHUNKS], [-GROUND_CHUNKS, 0], [0, 0]].map(([ax, az]) => [cx + ax, cz + az, cx + ax + GROUND_CHUNKS, cz + az + GROUND_CHUNKS].map(chunk => chunk * 16 + 8));
	for (const box of [near, ...quarters]) {
		await server.command(`execute in ${dim} run forceload add ${box.join(' ')}`);
		for (const [bx, bz] of [[box[0], box[1]], [box[0], box[3]], [box[2], box[1]], [box[2], box[3]], [(box[0] + box[2]) / 2, (box[1] + box[3]) / 2]]) while (!/passed/i.test(String(await server.command(`execute in ${dim} if loaded ${Math.floor(bx)} 0 ${Math.floor(bz)}`)))) {
			if (Date.now() > until) throw new Error('the ground was never made');
			await sleep(50);
		}
	}
}

const command = text => s.command(text);
const passes = async text => /passed/i.test(String(await command(text)));
const position = async () => String(await command(`data get entity ${AGENT} Pos`)).match(/\[\s*(-?[\d.E-]+)d?,\s*(-?[\d.E-]+)d?,\s*(-?[\d.E-]+)d?\]/)?.slice(1).map(Number) ?? null;
const health = async () => number(await command(`data get entity ${AGENT} Health`));
// Blocks a bot bridges and pillars with. Vanilla counts each one a player puts down.
const PLAIN = ['cobblestone', 'cobbled_deepslate', 'stone', 'deepslate', 'diorite', 'andesite', 'granite', 'tuff', 'dirt', 'gravel', 'sand', 'netherrack', 'basalt', 'blackstone', 'calcite', 'end_stone', 'sandstone', 'red_sandstone',
	...['oak', 'spruce', 'birch', 'jungle', 'acacia', 'dark_oak', 'cherry', 'mangrove', 'pale_oak'].flatMap(wood => [`${wood}_planks`, `${wood}_log`])];
const countBlocks = async () => { for (const block of PLAIN) await command(`scoreboard objectives add placed_${block} minecraft.used:minecraft.${block}`); };
/** Plain blocks placed so far, or null when a counter could not be read. A counter never touched has no score yet, which is 0. */
async function blocksPlaced() {
	let total = 0;
	for (const block of PLAIN) {
		const reply = String(await command(`scoreboard players get ${AGENT} placed_${block}`)), score = /has (-?\d+) /.exec(reply);
		if (score) total += Number(score[1]); else if (!/none is set/i.test(reply)) return null;
	}
	return total;
}
const deaths = () => deathCounter(command, AGENT, { objective: 'deaths', unsetIsZero: true });

async function register() {
	let event = null;
	await command('forceload add 0 0');
	for (let attempt = 0; attempt < 3 && !event; attempt++) {
		const registered = s.inbox.wait('agent_registered', () => true, 45_000).catch(() => null);
		await command(`execute positioned 0 0 0 positioned over motion_blocking_no_leaves run mineagen summon gpt-6.1-sol low ${AGENT}`);
		event = await registered;
	}
	if (!event) throw new Error('agent never registered');
	s.record = { ...(event.payload.record ?? event.payload), agentId: event.agentId };
	await s.bridge.send('agent_ready', s.record.agentId, { goalRevision: s.record.goalRevision, reconciled: false });
	const started = s.inbox.wait('goal_control', e => e.payload.operation === 'start', 60_000);
	// Longer than any world's play, so no place is cut short by the goal ending.
	await command(`mineagen start ${AGENT} Survive for 100000 seconds.`);
	s.record.goalRevision = (await started).payload.goalRevision;
	await s.bridge.send('agent_ready', s.record.agentId, { goalRevision: s.record.goalRevision, reconciled: false });
	await command(`gamemode survival ${AGENT}`);
}

/** Generates the ground around a column and waits for it, so an arm never plays against missing chunks. */
async function loadGround(dim, x, z) {
	const box = [x - 40, z - 40, x + 40, z + 40].map(Math.floor);
	await command(`execute in ${dim} run forceload add ${box.join(' ')}`);
	const corners = [[box[0], box[1]], [box[0], box[3]], [box[2], box[1]], [box[2], box[3]], [Math.floor(x), Math.floor(z)]];
	const until = Date.now() + 90_000;
	for (const [cx, cz] of corners) while (!await passes(`execute in ${dim} if loaded ${cx} 0 ${cz}`)) {
		if (Date.now() > until) throw new Error('the ground never loaded');
		await sleep(50);
	}
}
const freeGround = dim => command(`execute in ${dim} run forceload remove all`);
/** Holds the body unhurt while the ground is made ready. */
const hold = () => command(`effect give ${AGENT} minecraft:resistance 600 5 true`);

/** A start of the drawn kind near the place's centre: { start: [x, y, z] } or { dropped: why }. */
async function findStart(place) {
	const { from, kind } = place, dim = from.start.dim, random = randomFrom(`${place.id}/start`), wantY = Math.round(from.start.at[1]);
	let [x, z] = place.center;
	if (dim !== OVERWORLD) { x = Math.round(x / 2); z = Math.round(z / 2); }
	if (kind === 'surface' || kind === 'water') {
		const biome = kind === 'water' && !/ocean|river/.test(from.start.biome ?? '') ? 'minecraft:river' : from.start.biome;
		const found = biome ? /\[(-?\d+), ~?(-?\d+|~), (-?\d+)\]/.exec(String(await command(`execute positioned ${x} 70 ${z} run locate biome ${biome}`))) : null;
		if (found) { x = Number(found[1]); z = Number(found[3]); }
	}
	await loadGround(dim, x, z);
	const at = `execute in ${dim}`;
	if (kind === 'tunnel') {
		for (let i = 0; i < 8; i++) {
			const cell = [x + Math.round((random() - 0.5) * 48), Math.max(-58, wantY), z + Math.round((random() - 0.5) * 48)];
			// Water or lava touching the carved stair would pour into it; further off it stays, as real tunnels meet it too.
			// The fill is a count: a spot it changes is not used.
			const box = tunnelBox(tunnelCells(place, cell).cells).join(' ');
			let wet = false;
			for (const fluid of ['lava', 'water']) wet ||= /Successfully filled/i.test(String(await command(`${at} run fill ${box} minecraft:stone replace minecraft:${fluid}`)));
			if (wet) { x += 40; await loadGround(dim, x, z); continue; }
			return { start: [cell[0] + 0.5, cell[1], cell[2] + 0.5] };
		}
		return { dropped: 'water or lava beside every tunnel tried' };
	}
	let best = null;
	for (let i = 0; i < 14; i++) {
		const [cx, cz] = [x + Math.round((random() - 0.5) * 56), z + Math.round((random() - 0.5) * 56)];
		if (kind === 'cave') {
			const reply = String(await command(`${at} run spreadplayers ${cx} ${cz} 0 6 under ${Math.max(-56, wantY + 3)} false ${AGENT}`));
			if (/could not|unable|invalid/i.test(reply)) continue;
			const spot = await position();
			if (!spot) continue;
			const miss = Math.abs(spot[1] - wantY);
			if (spot[1] > (dim === OVERWORLD ? -60 : 5) && (!best || miss < best.miss)) best = { miss, start: [Math.floor(spot[0]) + 0.5, Math.round(spot[1]), Math.floor(spot[2]) + 0.5] };
			if (best?.miss <= 3) break;
			continue;
		}
		const spot = `${at} positioned ${cx} 0 ${cz} positioned over motion_blocking_no_leaves`;
		const water = await passes(`${spot} if block ~ ~-1 ~ minecraft:water`);
		const open = !await passes(`${spot} if block ~ ~-1 ~ #minecraft:logs`) && !await passes(`${spot} if block ~ ~-1 ~ minecraft:lava`);
		if (!open || water !== (kind === 'water')) continue;
		// Ground under low branches: a body put inside the leaves sees nothing beside itself, and no order can start.
		if (await passes(`${spot} if block ~ ~ ~ #minecraft:leaves`) || await passes(`${spot} if block ~ ~1 ~ #minecraft:leaves`)) continue;
		await command(`${spot} run tp ${AGENT} ~ ~ ~`);
		const feet = await position();
		if (feet) return { start: [cx + 0.5, Math.round(feet[1]) - (water ? 1 : 0), cz + 0.5] };
	}
	if (best && best.miss <= 24) return { start: best.start };
	return { dropped: kind === 'cave' ? 'no cave near that height' : kind === 'water' ? 'no water nearby' : 'no dry ground nearby' };
}

/** The body as it was when the order was given: bag, worn tools, armour, hour, weather, then place. */
async function dress(place) {
	const { start: from } = place.from, [x, y, z] = place.start;
	await command(`clear ${AGENT}`);
	await command(`effect clear ${AGENT}`);
	await hold();
	for (const text of bagCommands(AGENT, from)) {
		const reply = String(await command(text));
		if (/unknown|expected|invalid|incorrect/i.test(reply)) throw new Error(`bag: ${text}: ${reply.slice(0, 120)}`);
	}
	await command(`time set ${from.day}`);
	await command(`weather ${from.rain ? 'rain' : 'clear'}`);
	if (place.kind === 'tunnel') for (const text of tunnelCommands(tunnelCells(place, place.start).cells)) await command(`execute in ${from.dim} run ${text}`);
	await command(`execute in ${from.dim} run tp ${AGENT} ${x} ${y} ${z}`);
	// A change of dimension leaves the body unhurtable for 60 ticks.
	await s.idleSleep(3500);
	// Only the body can turn to a slot; without this it holds whatever slot the last place left. An empty hand borrows a stick for
	// it. Done away from the last place's mobs, and asked again when something of that place still had the body.
	const slot = from.sel ?? 0, inHand = from.bag?.find(([at, item, count]) => at === 'mainhand' && item && item !== 'air' && count > 0)?.[1];
	if (!inHand) await command(`item replace entity ${AGENT} hotbar.${slot} with minecraft:stick`);
	for (let sent = 1; ; sent++) {
		const held = await s.act('select_tool', { sourceSlot: slot, hotbarSlot: slot, expectedItemId: `minecraft:${inHand ?? 'stick'}`, minRemainingDurability: 0 });
		if (held.state === 'SUCCEEDED') break;
		if (sent === 3) throw new Error(`could not hold ${inHand ?? 'an empty hand'}: ${held.reasonCode}`);
		await s.idleSleep(500);
	}
	if (!inHand) await command(`item replace entity ${AGENT} hotbar.${slot} with minecraft:air`);
}

/** Turns once on the spot, as the bot has already looked about where it gets an order, and returns what it saw. */
async function lookRound([x, y, z]) {
	const seen = [];
	for (const [dx, dz] of [[0, 1], [-1, 0], [0, -1], [1, 0]]) {
		await s.act('look_at', { x: x + dx * 12, y: y + 0.6, z: z + dz * 12 }).catch(() => null);
		const o = await s.observe();
		seen.push(...(o.landmarks ?? []), ...(o.blocks ?? []));
	}
	return seen;
}

/** Health and hunger as recorded, set last so nothing regrows before the order. */
async function bodyState(from) {
	await command(`effect give ${AGENT} minecraft:instant_health 1 5 true`);
	// Each go is read back: hunger's level is capped, so a well fed body needs more than one.
	for (let tries = 0; tries < 5; tries++) {
		const now = number(await command(`data get entity ${AGENT} foodLevel`));
		if (!(Math.abs(now - from.food) > 0)) break;
		// Saturation feeds once, a point a level.
		if (now < from.food) { await command(`effect give ${AGENT} minecraft:saturation 1 ${from.food - now - 1} true`); await s.idleSleep(200); continue; }
		const spare = number(await command(`data get entity ${AGENT} foodSaturationLevel`));
		// Hunger costs 0.005 exhaustion a tick per level and 4 exhaustion a point, saturation first; three seconds of it.
		await command(`effect give ${AGENT} minecraft:hunger 3 ${Math.min(255, Math.max(0, Math.round(4 * (spare + now - from.food) / 0.3) - 1))} true`);
		await s.idleSleep(3300);
		await command(`effect clear ${AGENT} minecraft:hunger`);
	}
	await command(`effect clear ${AGENT} minecraft:resistance`);
	const now = await health();
	if (Number.isFinite(now) && now > from.hp) await command(`damage ${AGENT} ${round(now - from.hp)} minecraft:generic`);
}

/** The recorded hostile mobs, at their recorded distances on whatever ground is there. */
async function summonMobs(place) {
	const { start: from } = place.from, [x, y, z] = place.start, random = randomFrom(`${place.id}/mobs`), summoned = [];
	for (const [type, distance] of (from.mobs ?? []).slice(0, 6)) {
		const angle = random() * 2 * Math.PI, d = Math.max(3, Math.min(16, distance)), [mx, mz] = [x + Math.cos(angle) * d, z + Math.sin(angle) * d].map(Math.floor);
		if (place.kind === 'surface' || place.kind === 'water') { await command(`execute in ${from.dim} positioned ${mx} 0 ${mz} positioned over motion_blocking_no_leaves run summon ${type} ~ ~ ~`); summoned.push(type); continue; }
		// Underground: the nearest open two-high cell of that column, else the top of the carved stair.
		let placed = false;
		for (const dy of [0, 1, -1, 2, -2, 3, -3, 4, -4]) if (await passes(`execute in ${from.dim} positioned ${mx} ${y + dy} ${mz} if block ~ ~ ~ #minecraft:air if block ~ ~1 ~ #minecraft:air unless block ~ ~-1 ~ #minecraft:air`)) {
			await command(`execute in ${from.dim} run summon ${type} ${mx + 0.5} ${y + dy} ${mz + 0.5}`); summoned.push(type); placed = true; break;
		}
		if (!placed) summoned.push(`${type} (no room)`);
	}
	return summoned;
}

/** The default instincts, as the coordinator arms them for a playing bot; sent anew for each place, so a death or a used-up rule never carries over. */
let reflexRevision = 0, book = null;
async function armReflexes() {
	book = new ReflexBook({ now: () => s.clock.now() });
	if (!book.observeContext(s.record.agentId, await s.observe())) throw new Error('the default reflexes did not arm');
	await sendReflexes();
}
/** The defaults follow what the body sees (a wither skeleton near raises the health it runs at), as the coordinator has them do in a game. */
const followReflexes = async () => { if (book.observeContext(s.record.agentId, await s.observe())) await sendReflexes(); };
async function sendReflexes(payload = book.payload(s.record.agentId)) {
	const revision = ++reflexRevision;
	await s.bridge.send('reflex_update', s.record.agentId, { ...payload, revision });
	for (let i = 0; i < 80; i++) { if ((await s.observe()).reflexes?.revision === revision) return; await sleep(25); }
	throw new Error('the default reflexes were never echoed');
}

async function survey(place) {
	const found = await findStart(place);
	if (found.dropped) return { dropped: found.dropped };
	await dress({ ...place, start: found.start });
	const feet = await position();
	if (!feet || Math.hypot(feet[0] - found.start[0], feet[2] - found.start[2]) > 1.5 || Math.abs(feet[1] - found.start[1]) > 3) return { dropped: 'the body did not stay at the start' };
	const start = [found.start[0], place.kind === 'water' ? found.start[1] : round(feet[1]), found.start[2]], want = aim(place);
	let target = null;
	if (place.kind === 'tunnel') {
		// Its way there was dug for it; with none (openWay false) the order keeps its offset, through rock.
		const { end } = tunnelCells(place, start);
		if (end) target = { x: end[0], y: end[1], z: end[2] };
	} else if (place.from.type === 'travel_to' && aimsAtSeen(want)) {
		const ranked = seenGoals(rankSeen(await lookRound(start), start, want), place.from, start);
		if (!ranked.length) return { dropped: 'nothing in view to walk to' };
		target = ranked[0];
		// The top of a floor block is where the body stands; a wall block or an ore is aimed at itself.
		if (await passes(`execute in ${place.from.start.dim} if block ${target.x} ${target.y + 1} ${target.z} #minecraft:air`)) target = { ...target, y: target.y + 1 };
	}
	const at = goal => placedOrder(place, start, goal), free = order => freeFinish(place.from, order, start);
	// The dug way goes by whole blocks, so its end can lie nearer than the recorded offset did.
	if (target && free(at(target)) && place.kind === 'tunnel') target = null;
	return free(at(target)) ? { dropped: 'its goal is where the body stands' } : { place: { start, target, order: at(target) } };
}

async function play(place, row) {
	const { from, start, order } = place;
	const began = Date.now(), at0 = {}, mark = name => { at0[name] = round((Date.now() - began) / 1000); };
	await loadGround(from.start.dim, start[0], start[2]); mark('ground');
	// Without the last place's reflexes: a hungry body would eat from the bag it is being given.
	await sendReflexes({ rules: [], yield: false });
	await dress(place); mark('dress');
	await lookRound(start); mark('look');
	await bodyState(from.start); mark('body');
	await armReflexes(); mark('reflexes');
	row.mobs = await summonMobs(place); mark('mobs');
	await followReflexes();
	row.setupS = at0;
	const before = await s.observe(), at = [before.position.x, before.position.y, before.position.z];
	row.startedFrom = { at: at.map(v => round(v)), hp: before.player?.health, food: before.player?.food ?? before.player?.foodLevel, dim: before.world?.dimension };
	if (Math.hypot(at[0] - start[0], at[2] - start[2]) > 3 || Math.abs(at[1] - start[1]) > 4) throw new Error(`not at the start: ${row.startedFrom.at} for ${start}`);
	const readDamage = await damageCounter(command, AGENT), damageBefore = await readDamage(), deathsBefore = await deaths(), placedBefore = await blocksPlaced();
	if (deathsBefore === null) throw new Error('death counter unreadable');
	const planned = drawn.links?.length ? drawn.orders : 1;
	row.planned = planned;
	row.orders = [];
	// One after another with nothing reset: the ground, bag, health and hunger are what the last order left. A death ends
	// the place, and the orders it never got to count as not finished.
	let last = null;
	const hidden = await orderAfterOrder({ planned, before: deathsBefore, deaths, give: async nth => {
		const asked = nth === 1 ? { from, order, start } : await following(place, nth, last);
		if (nth > 1) await followReflexes();
		const ruled = sideOrder(side.orders, asked.from.type, asked.order);
		const given = asWritten ? await asWritten({ game: asked.from.game, id: asked.from.id, type: asked.from.type, order: ruled, o: await s.observe() }) : ruled, ended = await ask(asked.from.type, given);
		if (ended.outcome === 'unknown') throw new Error(`no rule for ${ended.state} ${ended.code}`);
		const died = await deaths() !== deathsBefore, done = ended.outcome === 'done' && !died;
		const end = (await position())?.map(v => round(v)) ?? null, outside = cameOut({ code: ended.code, died, end }, before.world?.dimension);
		row.orders.push({ position: nth, type: asked.from.type, order: asked.order, given, start: asked.start, again: asked.again, pauseS: asked.pauseS, ...(asked.redrawn ? { redrawn: asked.redrawn } : {}), recorded: { game: asked.from.game, id: asked.from.id }, ...ended, done: done || outside, ...(outside ? { cameOut: true } : {}), died, end });
		// What follows is still drawn as the games went on after such a stop.
		last = { type: asked.from.type, code: ended.code, done, order: asked.order, start: asked.start };
	} });
	if (hidden) row.hiddenDeath = hidden;
	const deathsAfter = await deaths();
	const placedAfter = await blocksPlaced();
	row.blocksPlaced = placedBefore === null || placedAfter === null ? null : placedAfter - placedBefore;
	row.finished = row.orders.filter(one => one.done).length;
	Object.assign(row, { deaths: deathsAfter === null ? null : deathsAfter - deathsBefore, ...damageEvidence(damageBefore, await readDamage()) });
	if (row.deaths === null) row.integrity = [{ file: 'scoreboard', error: 'death counter unreadable' }];
	row.pass = row.finished === planned;
	row[row.pass ? 'passReason' : 'failReason'] = `${row.finished} of ${planned}: ${row.orders.map(one => one.code).join(', ')}`;
}

/** Gives one order at the fast clock and says how it ended. */
async function ask(type, order) {
	await s.fastRate();
	// Ten minutes is the body's own limit for a walk that names none; it must end the order before this wait does.
	const timer = await s.gameTimer({ worldTicks: true }), wall = Date.now(), limit = (order.timeoutMs ?? 600_000) + 60_000;
	let result, rates = null, lowestAir = null, asking = true;
	const over = new AbortController();
	// The least breath left while the order ran (300 is full), read four times a second and the same on every side.
	const breath = (async () => {
		while (asking) {
			const air = number(await command(`data get entity ${AGENT} Air`).catch(() => ''));
			if (Number.isFinite(air)) lowestAir = Math.min(lowestAir ?? air, air);
			await pause(250, null, { signal: over.signal }).catch(() => {});
		}
	})();
	try {
		// Refused unrun when the goal moved on between two orders (a guard handing the body back): sent again, up to 3 times.
		for (let sent = 1; ; sent++) {
			result = await s.act(type, order, limit * Math.max(1, 20 / (Number(s.tickRate) || 400)));
			if (result.reasonCode !== 'STALE_REVISION' || sent === 3) break;
			await s.idleSleep(500);
		}
	} finally {
		// The clock slows before anything else (with RANDOM_PLACES_SETUP=fast it runs on): at full speed hundreds of ticks pass
		// while the harness tidies up, more the faster the machine, and the next order would start that much later in the game
		// than it does at 60 ticks a second.
		asking = false;
		over.abort();
		await setupRate();
		rates = await timer.rates().catch(() => null);
		await breath;
	}
	return { state: result.state, code: result.reasonCode, message: String(result.message ?? '').slice(0, 600), rates, lowestAir,
		outcome: classifyMove({ actionType: type, state: result.state, reasonCode: result.reasonCode, message: result.message, args: order }),
		gameSeconds: Number.isFinite(result.elapsedMs) ? round(result.elapsedMs / 1000, 1) : null, wallSeconds: round((Date.now() - wall) / 1000, 1) };
}

/** The next order of a place, after the pause its game had there (at most 20 s), from wherever the body now is. */
async function following(place, nth, last) {
	const dim = place.from.start.dim;
	// The pickaxe is the start's, also when it has broken since: the orders of games without one are nearly all walks, so a side would gain by losing its tool.
	const draw = async id => nextOrder({ links: drawn.links, id, position: nth, last, body: { at: await position(), dim, pickaxe: pickaxeOf(place.from.start) } });
	let next = await draw(place.id);
	if (next.pauseS > 0) await s.idleSleep(next.pauseS * 1000);
	const { pauseS } = next, start = (await position()).map(v => round(v));
	// A walk that would end where the body already stands is drawn again: most often a goal just reached, asked for once more.
	for (let go = 1; ; go++) {
		const order = await placedNext(next, start, last, dim);
		if (go > 5 || !freeFinish(next.from, order, start)) return { ...next, pauseS, start, order, redrawn: go - 1 };
		next = await draw(`${place.id}/${go}`);
	}
}

async function placedNext(next, start, last, dim) {
	if (next.again) return sameTarget(next.from.args, last);
	const want = aim(next);
	let target = null;
	if (next.from.type === 'travel_to' && aimsAtSeen(want)) {
		// Something in view at about the recorded distance; with nothing like it in view, the recorded offset stands.
		const flat = Math.hypot(want.dx, want.dz);
		target = seenGoals(rankSeen(await lookRound(start), start, want), next.from, start).find(seen => Math.abs(Math.hypot(seen.x + 0.5 - start[0], seen.z + 0.5 - start[2]) - flat) <= Math.max(2, flat / 2) && Math.abs(seen.y + 1 - start[1] - want.dy) <= 4) ?? null;
		if (target && await passes(`execute in ${dim} if block ${target.x} ${target.y + 1} ${target.z} #minecraft:air`)) target = { ...target, y: target.y + 1 };
	}
	return placedOrder(next, start, target);
}

const results = path.join(out, 'result.json');
try {
	await register();
	await countBlocks();
	await hold();
	for (const place of world.places) {
		const { from } = place, row = { name: place.id, world: world.world, side: side.name, kind: place.kind, type: from.type, dim: from.start.dim, startedAt: Date.now(), recorded: { game: from.game, id: from.id, state: from.state, code: from.code } };
		rows.push(row);
		try {
			await setupRate();
			if (Number(await deaths()) > 0 && !(await health() > 0)) { await s.act('respawn', {}, 30_000).catch(() => null); await s.idleSleep(1500); }
			await hold();
			if (surveying) {
				const found = await survey(place);
				Object.assign(row, found);
				if (found.dropped) row.skipped = found.dropped; else row.pass = true;
			} else {
				Object.assign(row, { start: place.start, target: place.target, order: place.order });
				await play(place, row);
			}
		} catch (error) { row.error = String(error?.stack ?? error).slice(0, 1200); delete row.pass; }
		row.finishedAt = Date.now();
		await freeGround(from.start.dim).catch(() => null);
		console.log(`[${row.name}] ${row.kind} ${row.type} ${row.error ? `error ${row.error.split('\n')[0]}` : row.dropped ? `dropped: ${row.dropped}` : row.failReason ?? row.passReason ?? JSON.stringify(row.place)} ${round((row.finishedAt - row.startedAt) / 1000, 1)} s`);
		await writeFile(results, JSON.stringify(rows, null, 2));
	}
} catch (error) {
	console.log(`world ${world.world}: ${error?.stack ?? error}`);
	for (const place of world.places) if (!rows.some(row => row.name === place.id)) rows.push({ name: place.id, world: world.world, startedAt: Date.now(), error: String(error?.message ?? error) });
} finally {
	await s.stop().catch(error => console.log(`stop: ${error.message}`));
	// Terrain is nearly all a room weighs and its seed makes it again; results, logs and the watch stay whole.
	if (!process.env.ARENA_FIXTURE_KEEP) for (const file of await regionFiles(path.join(out, 'run', 'server')).catch(() => [])) await rm(file, { force: true });
}
const report = await finishRun(rows, { file: results, planned: world.places.length, strict: false });
console.log(report.line);
process.exit(report.exitCode);
