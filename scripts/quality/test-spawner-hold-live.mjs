#!/usr/bin/env node
// Provider-free blaze spawner fixture (wall breaker rods): node scripts/quality/test-spawner-hold-live.mjs OUT_DIR
// A fortress spawner room is built with operator commands in the Nether of each seed (so the room is the same on every
// seed): a 15x15 nether-brick room with 5-high walls, a blaze spawner on a raised block in its middle, its west side open
// onto a 5-wide railed bridge over open air (a netherrack floor 9 blocks below catches falls). The body starts on the
// bridge 13.5 blocks from the spawner (inside the spawner's 16-block activation range), facing it, with iron armour, an
// iron sword, a bow, 64 arrows, a shield, 64 cobblestone and 16 bread, full health.
// The stand-in makes only calls a model makes, the same on every jar: look at the spawner once, then fight_until
// mob:blaze untilItem:blaze_rod untilCount:UNTIL fleeAtHealth:6 timeoutMs up to 600 s, reissued after every hand-back;
// eat bread below 10 health. The coordinator's default reflexes run with its automatic stance (ReflexBook, instincts on).
// Variants: plain; withers (two wither skeletons summoned on the approach, between the bridge and the spawner); behind (plain,
// but the body starts facing away from the spawner and the stand-in makes no look_at first: it has not seen the spawner).
// ARM=old feeds the stance resolver observations without wither skeletons (the old coordinator had no fortress stance).
// Per run: rods held at the end of the window (0 after a death), game minutes to UNTIL rods, deaths, hand-back codes.
// Pass bar (contract): UNTIL (7) rods within RUN_MIN (25) game minutes on 3 of 4 runs of a variant, at most 1 death.
// Variants back, table, inside and corner stage a second order at a shelter the body already has, at three natural fortress
// spawners (PLACES, by seed; SEEDS defaults to them). The first fight is cancelled after 60 s in its shelter; the body is
// healed and put 2 blocks from the doorway (back), on a crafting table set in the doorway (table), in the doorway with a
// cobblestone in the cell's head space (inside), or in the cell with the way out round the corner shut by two cobblestone
// (corner). The same fight is then asked for again and stopped after SECOND_S (110) game seconds.
// Pass: no death; the second fight still holds in the same shelter when it is stopped; the spawner and every shelter block
// that stood before are whole; the staged block is gone; and it looked or hit out (corner: hit something).
// Each row also has what the second fight cost and earned, from vanilla statistics: rods picked up, blazes killed, damage taken.
// VOLLEY=1 (inside only): three fireballs 6 ticks apart, as a blaze shoots, meet the body while it mines the staged block.
// MINEAGEN_FIGHT_OWN_SHELTER is the switch under test: play each variant on and off with one jar.
// ORDER_LIMIT_MS: every fight asks for this limit, as the recorded orders did (15 to 180 s), and is cancelled by the
// coordinator's own work clock (actionLeaseTimeoutMs of the order); 5 s of thinking follow.
// Env: ARENA_JAR, SEEDS (comma list), VARIANTS (plain,withers), RUN_MIN, UNTIL, ARM (new|old), FIXTURE_TICK_RATE.
// Launch under slot.sh live with ARENA_HEADLESS_SERVER_TEMPLATE and JAVA_HOME set.
import { readFile, writeFile, mkdir, readdir } from 'node:fs/promises';
import path from 'node:path';
import { existsSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { createHash } from 'node:crypto';
import { boot, unshownTickRate } from './watch-replay.mjs';
import { MOD_JAR } from './mod-jar.mjs';
import { ReflexBook } from '../../coordinator/src/reflexes.mjs';
import { actionLeaseTimeoutMs, requestedActionTimeoutMs } from '../../coordinator/src/work-lease-supervisor.mjs';
import { finishRun, EDIT_LOOP_HELP, FIXTURE_OUTCOME_HELP } from './lib/fixture-run.mjs';
import { shelterOrderError } from './lib/shelter-order.mjs';
import { startHealthWatch } from './lib/room-evidence.mjs';
import { deathCounter, recordDeathEvidence, scoreboardCounter } from './lib/damage-counter.mjs';

const root = fileURLToPath(new URL('../..', import.meta.url));
const USAGE = 'Usage: test-spawner-hold-live.mjs OUT_DIR under slot.sh live with ARENA_HEADLESS_SERVER_TEMPLATE and JAVA_HOME (ARENA_JAR, SEEDS, VARIANTS plain|withers|behind|back|table|inside|corner, SECOND_S, VOLLEY, RUN_MIN, UNTIL, ARM, FLEE, FIXTURE_TICK_RATE)';
const cli = process.argv.slice(2);
if (cli.includes('--help')) { console.log(USAGE + '\n' + EDIT_LOOP_HELP + '\n' + FIXTURE_OUTCOME_HELP); process.exit(0); }
const out = path.resolve(cli[0] ?? 'runtime/spawner-hold-live');
const template = process.env.ARENA_HEADLESS_SERVER_TEMPLATE, port = Number(process.env.SLOT_PORT_BASE);
if (!template || !port || !process.env.JAVA_HOME) { console.error(USAGE); process.exit(2); }
const jar = path.resolve(process.env.ARENA_JAR ?? path.join(root, MOD_JAR));
if (!existsSync(jar)) { console.error(`no jar at ${jar}`); process.exit(2); }
const VARIANTS = (process.env.VARIANTS ?? 'plain,withers').split(',');
/** Natural blaze spawners on narrow fortress balconies, and a spot the first fight starts from. */
const PLACES = {
	'-1790915748': { spawner: [139, 70, 28], start: [139.6, 70, 27.4] },
	'1518218637': { spawner: [363, 71, 57], start: [363.5, 68, 69.1] },
	'1724894112': { spawner: [78, 60, -251], start: [78.8, 57, -231.3] },
};
/** The code a fight ends with when the fixture cancels it. */
const CANCELLED = /^(ACTION_)?CANCELLED$/;
const SECOND_ORDER = ['back', 'table', 'inside', 'corner'];
const AGAIN = VARIANTS.every(variant => SECOND_ORDER.includes(variant));
if (!AGAIN && VARIANTS.some(variant => SECOND_ORDER.includes(variant))) { console.error('Run natural shelters separately from built rooms'); process.exit(2); }
const SEEDS = (process.env.SEEDS ?? (AGAIN ? Object.keys(PLACES).join(',') : '20261119,20261120,20261121,20261122')).split(',');
if (AGAIN && SEEDS.some(seed => !PLACES[seed])) { console.error(`back, table, inside and corner need a seed of ${Object.keys(PLACES).join(', ')}`); process.exit(2); }
const TICK_RATE = unshownTickRate('not yet in a 20 vs 60 TPS A/B');
// FLEE: the stand-in's fleeAtHealth (6 by default; 12+ checks that the hold's walled-in heal, not the engine's retreat, answers it).
const FLEE = Number(process.env.FLEE ?? 6);
const SECOND_S = Number(process.env.SECOND_S ?? 110);
const VOLLEY = process.env.VOLLEY === '1';
if (VOLLEY && VARIANTS.some(variant => variant !== 'inside')) { console.error('VOLLEY=1 is for the inside variant'); process.exit(2); }
/** Vanilla statistics read before and after the second order. */
const STATS = { rodsPicked: 'minecraft.picked_up:minecraft.blaze_rod', blazesKilled: 'minecraft.killed:minecraft.blaze', damageTaken: 'minecraft.custom:minecraft.damage_taken',
	minedSpawner: 'minecraft.mined:minecraft.spawner', minedBrick: 'minecraft.mined:minecraft.nether_bricks', minedCobble: 'minecraft.mined:minecraft.cobblestone', minedTable: 'minecraft.mined:minecraft.crafting_table' };
const ORDER_LIMIT_MS = Number(process.env.ORDER_LIMIT_MS ?? 0);
const RUN_MIN = Number(process.env.RUN_MIN ?? 25), UNTIL = Number(process.env.UNTIL ?? 7), ARM = process.env.ARM ?? 'new';
// The mod reads the instincts arm from its environment; the server inherits this process's.
process.env.MINEAGEN_INSTINCTS = 'instincts';
// The hold is on by default; ARM=old turns it off (on an older jar the switch does nothing: it had no hold or had it off).
process.env.REPLAY_JAVA_OPTS = `${process.env.REPLAY_JAVA_OPTS ?? ''} -Dmineagen.fight.spawnerHold=${ARM === 'new'}`.trim();
await mkdir(out, { recursive: true });
if ((await readdir(out)).length) { console.error('Use a fresh output directory'); process.exit(2); }
await writeFile(path.join(out, 'manifest.json'), JSON.stringify({ kind: 'provider-free live mechanics', aiPerformanceMeasured: false, fixtureSetupUsesOperatorCommands: true,
	jar: path.basename(jar), jarSha256: createHash('sha256').update(await readFile(jar)).digest('hex'), arm: ARM, ownShelter: process.env.MINEAGEN_FIGHT_OWN_SHELTER ?? 'unset', volley: VOLLEY, seeds: SEEDS, variants: VARIANTS, runMin: RUN_MIN, until: UNTIL,
	tickRate: TICK_RATE, naturalMobSpawning: false, primaryScore: 'rods held at the end of the window; 0 after a death', node: process.version }, null, 2));
const sleep = ms => new Promise(done => setTimeout(done, ms));
const AGENT = 'Rods';
const number = text => Number((/(-?\d+(?:\.\d+)?)[fdb]?\s*$/.exec(String(text).trim()) ?? [])[1]);
// "Rods has 1 [deaths]": the score is the number after "has".
// boot() adds the deathCount objective `deaths` before the body exists, so an unset score is 0; an unreadable one is null.
const deathCount = s => deathCounter(text => s.command(text), AGENT, { objective: 'deaths', unsetIsZero: true });
const NETHER = 'execute in minecraft:the_nether run';
// The room: spawner at SX,SY,SZ; floor top at FLOOR (feet y); the bridge runs west from the room's open side.
let SX = 1000, SZ = 1000, FLOOR = 80, SY = FLOOR + 1;
let START = [SX - 13.5, FLOOR, SZ + 0.5];
const WITHERS = [[SX - 6.5, FLOOR, SZ - 2.5], [SX - 5.5, FLOOR, SZ + 3.5]];

const runs = [];
const planned = SEEDS.length * VARIANTS.length;

async function build(s) {
	const c = cmd => s.command(`${NETHER} ${cmd}`);
	if (AGAIN) {
		// The fortress as the world made it.
		await c(`forceload add ${SX - 32} ${SZ - 32} ${SX + 32} ${SZ + 32}`);
		let check = '';
		for (let n = 0; n < 40 && !/blaze/.test(check); n++) { await sleep(500); check = await c(`data get block ${SX} ${SY} ${SZ} SpawnData`); }
		if (!/blaze/.test(check)) throw new Error(`no blaze spawner at ${SX},${SY},${SZ}: ${check}`);
		return;
	}
	await c(`forceload add ${SX - 48} ${SZ - 32} ${SX + 24} ${SZ + 24}`);
	// Clear the volume (two fills: a fill is capped at 32768 blocks), then the safety floor 9 blocks under the deck.
	await c(`fill ${SX - 40} ${FLOOR - 9} ${SZ - 15} ${SX + 15} ${FLOOR + 2} ${SZ + 15} minecraft:air`);
	await c(`fill ${SX - 40} ${FLOOR + 3} ${SZ - 15} ${SX + 15} ${FLOOR + 15} ${SZ + 15} minecraft:air`);
	await c(`fill ${SX - 40} ${FLOOR - 10} ${SZ - 15} ${SX + 15} ${FLOOR - 10} ${SZ + 15} minecraft:netherrack`);
	// Room floor, walls (5 high) with the west side open 5 wide, the raised spawner block.
	await c(`fill ${SX - 7} ${FLOOR - 1} ${SZ - 7} ${SX + 7} ${FLOOR - 1} ${SZ + 7} minecraft:nether_bricks`);
	await c(`fill ${SX - 7} ${FLOOR} ${SZ - 7} ${SX + 7} ${FLOOR + 4} ${SZ + 7} minecraft:nether_bricks hollow`);
	await c(`fill ${SX - 6} ${FLOOR} ${SZ - 6} ${SX + 6} ${FLOOR + 4} ${SZ + 6} minecraft:air`);
	await c(`fill ${SX - 6} ${FLOOR + 5} ${SZ - 6} ${SX + 6} ${FLOOR + 5} ${SZ + 6} minecraft:air`);
	await c(`fill ${SX - 7} ${FLOOR} ${SZ - 2} ${SX - 7} ${FLOOR + 3} ${SZ + 2} minecraft:air`);
	await c(`setblock ${SX} ${FLOOR} ${SZ} minecraft:nether_bricks`);
	const spawner = await c(`setblock ${SX} ${SY} ${SZ} minecraft:spawner{SpawnData:{entity:{id:"minecraft:blaze"}}}`);
	// The bridge: a 5-wide deck with fence rails, over open air.
	await c(`fill ${SX - 30} ${FLOOR - 1} ${SZ - 2} ${SX - 8} ${FLOOR - 1} ${SZ + 2} minecraft:nether_bricks`);
	await c(`fill ${SX - 30} ${FLOOR} ${SZ - 3} ${SX - 8} ${FLOOR} ${SZ - 3} minecraft:nether_brick_fence`);
	await c(`fill ${SX - 30} ${FLOOR} ${SZ + 3} ${SX - 8} ${FLOOR} ${SZ + 3} minecraft:nether_brick_fence`);
	await c(`fill ${SX - 31} ${FLOOR - 1} ${SZ - 3} ${SX - 31} ${FLOOR + 2} ${SZ + 3} minecraft:nether_bricks`);
	const check = await c(`data get block ${SX} ${SY} ${SZ} SpawnData`);
	if (!/blaze/.test(check)) throw new Error(`spawner not set: ${spawner} / ${check}`);
}

async function register(s) {
	let e = null, reply = null;
	for (let attempt = 0; attempt < 3 && !e; attempt++) {
		const registered = s.inbox.wait('agent_registered', () => true, 30000).catch(() => null);
		const summon = () => s.command(`execute in minecraft:the_nether positioned ${START[0]} ${START[1]} ${START[2]} run mineagen summon gpt-6.1-sol low ${AGENT}`);
		reply = await summon();
		for (let n = 0; /MODEL_CATALOG_UNAVAILABLE/.test(reply) && n < 40; n++) { await sleep(250); reply = await summon(); }
		e = await registered;
	}
	if (!e) throw new Error(`agent never registered: ${reply}`);
	s.record = { ...(e.payload.record ?? e.payload), agentId: e.agentId };
	await s.bridge.send('agent_ready', s.record.agentId, { goalRevision: s.record.goalRevision, reconciled: false });
	const started = s.inbox.wait('goal_control', g => g.payload.operation === 'start');
	await s.command(`mineagen start ${AGENT} Survive for 3600 seconds.`); s.record.goalRevision = (await started).payload.goalRevision;
	await s.bridge.send('agent_ready', s.record.agentId, { goalRevision: s.record.goalRevision, reconciled: false });
	await s.command(`gamemode survival ${AGENT}`);
}

function follow(s) {
	s.bridge.on('message', (event) => {
		const registered = ['agent_registered', 'registry_entry'].includes(event.type) ? { goalRevision: event.payload.goalRevision ?? event.payload.record?.goalRevision } : null;
		const control = registered ?? (event.type === 'goal_control' ? event.payload : event.type === 'conversation_wake' ? event.payload.control : null);
		if (control == null || event.agentId !== s.record?.agentId || !Number.isSafeInteger(control.goalRevision) || control.goalRevision <= s.record.goalRevision) return;
		if (['queue', 'dequeue'].includes(control.operation)) return;
		s.record.goalRevision = control.goalRevision;
		s.bridge.send('agent_ready', s.record.agentId, { goalRevision: s.record.goalRevision, reconciled: false }).catch(() => {});
	});
	const rawObserve = s.observe;
	s.observe = async () => {
		for (let attempt = 0; ; attempt++) {
			try { return await rawObserve(); } catch (error) {
				const current = /current revision (\d+)/.exec(String(error?.message))?.[1];
				if (current && attempt < 3) { s.record.goalRevision = Number(current); await s.bridge.send('agent_ready', s.record.agentId, { goalRevision: s.record.goalRevision, reconciled: false }).catch(() => {}); continue; }
				if (/TIMEOUT observation/.test(String(error?.message)) && attempt < 2) continue;
				throw error;
			}
		}
	};
}

const rodsHeld = o => (o?.inventory?.items ?? []).filter(i => i.itemId === 'minecraft:blaze_rod').reduce((n, i) => n + (i.count ?? 0), 0);
const breadHeld = o => (o?.inventory?.items ?? []).filter(i => i.itemId === 'minecraft:bread').reduce((n, i) => n + (i.count ?? 0), 0);

async function kit(s) {
	await s.command(`clear ${AGENT}`);
	for (const [slot, item] of [['hotbar.0', 'iron_sword'], ['hotbar.1', 'bow'], ['hotbar.2', 'cobblestone 64'], ['hotbar.3', 'bread 16'], ['inventory.0', 'arrow 64'],
		['hotbar.4', 'iron_pickaxe'], ['weapon.offhand', 'shield'], ['armor.head', 'iron_helmet'], ['armor.chest', 'iron_chestplate'], ['armor.legs', 'iron_leggings'], ['armor.feet', 'iron_boots']])
		await s.command(`item replace entity ${AGENT} ${slot} with minecraft:${item}`);
	await s.command(`effect clear ${AGENT}`);
	await s.command(`effect give ${AGENT} minecraft:instant_health 1 10 true`);
	await s.command(`effect give ${AGENT} minecraft:saturation 1 20 true`);
	await s.command(`extinguish ${AGENT}`).catch(() => {});
}

/** The coordinator's default reflexes with its automatic stance; sent again whenever the stance moves. */
function stanceKeeper(s) {
	const book = new ReflexBook({ instincts: true });
	return async (observation) => {
		const seen = ARM === 'old' ? { ...observation, entities: (observation.entities ?? []).filter(e => e.type !== 'minecraft:wither_skeleton') } : observation;
		if (!book.observeContext(s.record.agentId, seen)) return book.stance(s.record.agentId);
		await s.bridge.send('reflex_update', s.record.agentId, { ...book.payload(s.record.agentId), yield: false }).catch(() => {});
		return book.stance(s.record.agentId);
	};
}

/** The two cells beside {@code cell} the body walks out through: open at feet and head. */
async function besideShelter(s, cell, variant) {
	const c = cmd => s.command(`${NETHER} ${cmd}`);
	const is = async ([x, y, z], block) => /passed/i.test(await c(`execute if block ${x} ${y} ${z} ${block}`));
	const open = async ([x, y, z]) => await is([x, y, z], 'minecraft:air') && await is([x, y + 1, z], 'minecraft:air');
	const [cx, cy, cz] = cell;
	for (const [dx, dz] of [[1, 0], [-1, 0], [0, 1], [0, -1]]) {
		const door = [cx + dx, cy, cz + dz];
		if (!await open(door)) continue;
		if (variant === 'corner') {
			if (await open([door[0] + dx, cy, door[2] + dz])) return null;
			for (const [mx, mz] of [[dz, dx], [-dz, -dx]]) {
				const mouth = [door[0] + mx, cy, door[2] + mz];
				if (!await open(mouth)) continue;
				for (const up of [0, 1]) await c(`setblock ${mouth[0]} ${cy + up} ${mouth[2]} minecraft:cobblestone`);
				return { door, mouth, stand: cell, staged: [0, 1].map(up => [mouth[0], cy + up, mouth[2]]) };
			}
			return null;
		}
		if (variant === 'inside') {
			await c(`setblock ${cx} ${cy + 1} ${cz} minecraft:cobblestone`);
			return { door, stand: door, staged: [[cx, cy + 1, cz]] };
		}
		if (variant === 'table') {
			await c(`setblock ${door.join(' ')} minecraft:crafting_table`);
			return { door, stand: [door[0], cy + 1, door[2]], staged: [door] };
		}
		// Two blocks from the doorway, on firm ground, off its straight line out.
		for (const [ax, az] of [[dx + dz, dz + dx], [dx - dz, dz - dx], [2 * dx + dz, 2 * dz + dx], [2 * dx - dz, 2 * dz - dx], [2 * dz, 2 * dx], [-2 * dz, -2 * dx]]) for (const dy of [0, -1, 1]) {
			const stand = [door[0] + ax, cy + dy, door[2] + az];
			if (await open(stand) && !await is([stand[0], stand[1] - 1, stand[2]], 'minecraft:air')) return { door, stand };
		}
	}
	return null;
}

/** Shoots a blaze's volley at a body in this doorway, from the farthest open spot (at most 5 blocks) out of either side of it. */
async function volley(s, cell, door) {
	const c = cmd => s.command(`${NETHER} ${cmd}`);
	const dx = door[0] - cell[0], dz = door[2] - cell[2];
	let from = null, side = null, far = 0;
	for (const [mx, mz] of [[dz, dx], [-dz, -dx], [dx, dz]]) for (let n = 1; n <= 5; n++) {
		if (!/passed/i.test(await c(`execute if block ${door[0] + mx * n} ${door[1] + 1} ${door[2] + mz * n} minecraft:air`))) break;
		if (n > far) { far = n; side = [mx, mz]; from = [door[0] + mx * n + 0.5, door[1] + 1.2, door[2] + mz * n + 0.5]; }
	}
	if (!from) return null;
	return { from, far, shoot: () => c(`summon minecraft:small_fireball ${from.join(' ')} {Motion:[${-side[0] * 0.7}d,-0.05d,${-side[1] * 0.7}d],acceleration_power:0.1d}`) };
}

const stats = async s => Object.fromEntries(await Promise.all(Object.keys(STATS).map(async name => [name, await scoreboardCounter(text => s.command(text), AGENT, name, { unsetIsZero: true })])));

const standing = async (s, at) => /passed/i.test(await s.command(`${NETHER} execute unless block ${at.join(' ')} #minecraft:replaceable`));

/** The blocks that stand within 2 blocks of the cell, from its floor to its roof. */
async function shelterBlocks(s, [x, y, z]) {
	const at = [];
	for (let dx = -2; dx <= 2; dx++) for (let dz = -2; dz <= 2; dz++) for (let dy = -1; dy <= 2; dy++) at.push([x + dx, y + dy, z + dz]);
	const solid = [];
	for (const cell of at) if (await standing(s, cell)) solid.push(cell);
	return solid;
}

/** back, table, inside and corner: a fight, 60 s with its shelter, then the same order again. */
async function secondOrder(s, row, variant, timer) {
	const fight = () => ({ mob: 'minecraft:blaze', untilItem: 'minecraft:blaze_rod', untilCount: UNTIL, fleeAtHealth: FLEE, timeoutMs: 180_000 });
	const cellOf = message => /cell (-?\d+), (-?\d+), (-?\d+)/.exec(String(message))?.slice(1).map(Number) ?? null;
	const cancelAfter = async (ms, meanwhile = null) => {
		const stop = new AbortController();
		s.gameSleep(ms, { signal: stop.signal }).then(() => stop.signal.aborted ? null
			: s.bridge.send('action_cancel', s.record.agentId, { goalRevision: s.record.goalRevision, actionId: s.lastActionId })).catch(() => {});
		const acting = s.act('fight_until', fight(), 200_000);
		const firing = meanwhile?.().catch(error => { row.volleyError = String(error?.message ?? error); });
		const result = await acting.catch(e => ({ reasonCode: 'FIXTURE_ERROR', message: String(e.message) }));
		stop.abort();
		await firing;
		return result;
	};
	const sinceHeal = async () => { await s.command(`effect give ${AGENT} minecraft:instant_health 1 10 true`); await s.command(`extinguish ${AGENT}`).catch(() => {}); };
	let first = null, cell = null;
	// The first fight may be driven off before its shelter stands, or be cut while it heals behind a
	// walled doorway ("phase hold shield heal"): up to three goes.
	for (let go = 0; go < 3 && !cell; go++) {
		first = await cancelAfter(60_000);
		const error = shelterOrderError(first, 'first');
		if (error) { row.error = error; return; }
		row.messages.push(`first ${first.reasonCode}: ${String(first.message).slice(0, 2500)}`);
		if (CANCELLED.test(first.reasonCode) && /phase hold at /.test(first.message)) cell = cellOf(first.message);
		else await sinceHeal();
	}
	row.shelter = cell;
	if (!cell) { row.error = `no shelter to come back to: ${String(first?.message).slice(0, 200)}`; return; }
	const spot = await besideShelter(s, cell, variant);
	if (!spot) { row.error = variant === 'corner' ? 'the shelter has no way out round a corner' : 'the shelter has no open doorway to stand beside'; return; }
	Object.assign(row, spot);
	const staged = new Set((spot.staged ?? []).map(String));
	const walls = (await shelterBlocks(s, cell)).filter(at => !staged.has(String(at)));
	await sinceHeal();
	await s.command(`${NETHER} tp ${AGENT} ${spot.stand[0] + 0.5} ${spot.stand[1]} ${spot.stand[2] + 0.5} facing ${SX + 0.5} ${SY + 0.5} ${SZ + 0.5}`);
	await s.gameSleep(1500);
	const statsBefore = await stats(s), rodsBefore = rodsHeld(await s.observe().catch(() => null)), deathsBefore = await deathCount(s);
	const before = await timer.elapsed();
	const gun = VOLLEY ? await volley(s, cell, spot.door) : null;
	if (VOLLEY && !gun) { row.error = 'no open line to shoot the doorway from'; return; }
	const second = await cancelAfter(SECOND_S * 1000, gun && (async () => {
		row.volley = { from: gun.from, blocks: gun.far, shots: [] };
		for (let shot = 0; shot < 3; shot++) { await s.gameSleep(300); row.volley.shots.push(await gun.shoot()); }
	}));
	const error = shelterOrderError(second, 'second', gun && { shots: row.volley?.shots, error: row.volleyError });
	if (error) { row.error = error; return; }
	row.secondCode = second.reasonCode;
	row.secondS = +(((await timer.elapsed()) - before) / 1000).toFixed(1);
	row.messages.push(`second ${second.reasonCode}: ${String(second.message).slice(0, 4000)}`);
	const statsAfter = await stats(s), deathsAfter = await deathCount(s);
	const unread = Object.keys(STATS).filter(name => statsBefore[name] === null || statsAfter[name] === null || statsAfter[name] < statsBefore[name]);
	if (unread.length || deathsBefore === null || deathsAfter === null || deathsAfter < deathsBefore) { row.error = `statistics not readable: ${unread.join(', ') || 'deaths'}`; return; }
	row.second = Object.fromEntries(Object.keys(STATS).map(name => [name, statsAfter[name] - statsBefore[name]]));
	row.second.damageTaken /= 10;
	row.second.deaths = deathsAfter - deathsBefore;
	row.second.rodsHeldGain = row.second.deaths ? 0 : rodsHeld(await s.observe().catch(() => null)) - rodsBefore;
	const text = String(second.message), did = what => Number(new RegExp(`(\\d+) ${what}`).exec(text)?.[1] ?? 0);
	row.swings = did('sword swings'); row.peeks = did('doorway peeks');
	row.ownShelter = /own shelter: ([^;]*)/.exec(text)?.[1] ?? null;
	row.brokenOff = [...text.matchAll(/broken off by (\w+) \(\d+\)/g)].map(match => match[1]);
	row.wayOut = /blocked way out: ([^;]*)/.exec(text)?.[1] ?? null;
	row.spawnerWhole = /passed/i.test(await s.command(`${NETHER} execute if block ${SX} ${SY} ${SZ} minecraft:spawner`));
	// A break that is not let go mines on: the doorway floor, a wall, or the spawner itself.
	row.wallsBefore = walls.length;
	row.wallsLost = [];
	for (const at of walls) if (!await standing(s, at)) row.wallsLost.push(at);
	row.stagedLeft = [];
	for (const at of spot.staged ?? []) if (await standing(s, at)) row.stagedLeft.push(at);
	row.sheltered = CANCELLED.test(second.reasonCode) && /phase hold/.test(text);
	row.sameShelter = row.sheltered && String(cellOf(text)) === String(cell);
	row.back = row.sameShelter && row.second.deaths === 0 && row.spawnerWhole && !row.wallsLost.length && !row.stagedLeft.length
		&& (variant === 'corner' ? row.swings : row.swings + row.peeks) > 0;
}

async function oneRun(s, seed, variant, keepStance) {
	const startedAt = Date.now();
	await s.normalRate();
	await s.command(`${NETHER} kill @e[type=!minecraft:player,x=${SX},y=${SY},z=${SZ},distance=..64]`);
	for (let attempt = 0; attempt < 10 && !((await health(s).catch(() => 0)) > 0); attempt++) {
		await s.bridge.send('catalog_snapshot', 'server', { refreshedAtEpochMs: Date.now(), models: [{ provider: 'codex', model: 'gpt-6.1-sol', id: 'gpt-6.1-sol', displayName: 'Provider-free spawner fixture', reasoningEfforts: ['low'], serviceTiers: ['default'] }] }).catch(() => {});
		await s.act('respawn', {}).catch(() => {});
		await s.gameSleep(1500);
	}
	await build(s);
	await s.command(`${NETHER} tp ${AGENT} ${START[0]} ${START[1]} ${START[2]} ${variant === 'behind' ? 90 : -90} 0`);
	await kit(s);
	await s.idleSleep(3500);
	await s.command(`${NETHER} kill @e[type=!minecraft:player,x=${SX},y=${SY},z=${SZ},distance=..64]`);
	await s.command(`${NETHER} tp ${AGENT} ${START[0]} ${START[1]} ${START[2]} ${variant === 'behind' ? 90 : -90} 0`);
	await kit(s);
	if (variant === 'withers') for (const [x, y, z] of WITHERS) await s.command(`${NETHER} summon minecraft:wither_skeleton ${x} ${y} ${z} {PersistenceRequired:1b}`);
	await keepStance(await s.observe());
	const deathsBefore = await deathCount(s);
	// The coordinator re-reads the stance on every observation, also while a long fight_until runs.
	const stanceTimer = setInterval(() => { if (s.observation) keepStance(s.observation).catch(() => {}); }, 500);
	await s.fastRate();
	const timer = await s.gameTimer({ worldTicks: true });
	// Observations come only between calls and one fight_until spans most of a run: sample health on its own clock.
	const watch = startHealthWatch({ readHealth: () => health(s), readDeaths: () => deathCount(s) });
	const window = RUN_MIN * 60_000;
	const row = { seed, variant, arm: ARM, rodsAtEnd: 0, maxRods: 0, reachedMin: null, deaths: 0, minHealth: 20, calls: {}, codes: {}, messages: [], stances: {}, startedAt };
	const again = SECOND_ORDER.includes(variant);
	const look = variant === 'behind' ? { reasonCode: 'NOT_LOOKED' } : await s.act('look_at', { x: SX + 0.5, y: SY + 0.5, z: SZ + 0.5 }).catch(e => ({ reasonCode: String(e.message) }));
	row.look = look.reasonCode;
	let dead = false, stale = 0;
	if (again) await secondOrder(s, row, variant, timer).catch(error => { row.error = String(error?.stack ?? error).slice(0, 800); });
	while (!again && (await timer.elapsed()) < window) {
		const o = await s.observe().catch(() => null);
		if (o === null) { await sleep(200); continue; }
		const stance = await keepStance(o);
		row.stances[stance ?? 'none'] = (row.stances[stance ?? 'none'] ?? 0) + 1;
		const h = o.player?.health ?? 20;
		row.minHealth = Math.min(row.minHealth, h);
		const deathsNow = await deathCount(s);
		if (deathsNow !== null && deathsBefore !== null && deathsNow > deathsBefore || h <= 0 || o.player?.dead || (await health(s).catch(() => 1)) <= 0) { dead = true; break; }
		const rods = rodsHeld(o);
		row.maxRods = Math.max(row.maxRods, rods);
		if (rods >= UNTIL) { row.reachedMin ??= +((await timer.elapsed()) / 60_000).toFixed(1); break; }
		const left = window - (await timer.elapsed());
		let type, args;
		if (h < 10 && breadHeld(o) > 0 && (o.player?.food ?? o.player?.foodLevel ?? 0) < 20) {
			await s.act('select_item', { itemId: 'minecraft:bread' }).catch(() => {});
			type = 'use_item'; args = { durationMs: 1700, expectedItemId: 'minecraft:bread' };
		} else if (h <= FLEE) {
			// Hurt and full: wait to regrow above the call's 6-health floor, as a model would, rather than reissue at once.
			type = 'wait'; args = { durationMs: 2000 };
		} else {
			type = 'fight_until'; args = { mob: 'minecraft:blaze', untilItem: 'minecraft:blaze_rod', untilCount: UNTIL, fleeAtHealth: FLEE, timeoutMs: ORDER_LIMIT_MS || Math.max(1000, Math.min(600_000, left)) };
		}
		// The mod can move the goal revision on (a low-health hand-back) with no goal_control the fixture follows: adopt it.
		if (Number.isSafeInteger(o.goalRevision) && o.goalRevision > s.record.goalRevision) {
			s.record.goalRevision = o.goalRevision;
			await s.bridge.send('agent_ready', s.record.agentId, { goalRevision: s.record.goalRevision, reconciled: false }).catch(() => {});
		}
		const ended = new AbortController();
		if (ORDER_LIMIT_MS && type === 'fight_until') s.gameSleep(actionLeaseTimeoutMs(requestedActionTimeoutMs({ actionType: type, arguments: args })), { signal: ended.signal }).then(() => {
			if (ended.signal.aborted) return;
			row.clockCuts = (row.clockCuts ?? 0) + 1;
			return s.bridge.send('action_cancel', s.record.agentId, { goalRevision: s.record.goalRevision, actionId: s.lastActionId });
		}).catch(() => {});
		const result = await s.act(type, args, Math.max(65_000, left + 30_000)).catch(e => ({ state: 'ERROR', reasonCode: 'FIXTURE_ERROR', message: String(e.message) }));
		ended.abort();
		if (result.reasonCode === 'STALE_REVISION') {
			if (++stale > 60) throw new Error(`STALE_REVISION loop: fixture revision ${s.record.goalRevision}, observed ${o.goalRevision}`);
			const fresh = await s.observe().catch(() => null);
			if (Number.isSafeInteger(fresh?.goalRevision) && fresh.goalRevision > s.record.goalRevision) s.record.goalRevision = fresh.goalRevision;
			await s.bridge.send('agent_ready', s.record.agentId, { goalRevision: s.record.goalRevision, reconciled: false }).catch(() => {});
			await s.gameSleep(1000);
			continue;
		}
		stale = 0;
		row.calls[type] = (row.calls[type] ?? 0) + 1;
		if (type === 'fight_until') {
			row.codes[result.reasonCode] = (row.codes[result.reasonCode] ?? 0) + 1;
			row.messages.push(`${((await timer.elapsed()) / 60_000).toFixed(1)}m ${result.reasonCode}: ${String(result.message ?? '').slice(0, 3000)}`);
		}
		if (result.reasonCode === 'AGENT_DEAD') { dead = true; break; }
		if (ORDER_LIMIT_MS && type === 'fight_until') await s.gameSleep(5_000);
		if (['NO_TARGET_SEEN', 'FIXTURE_ERROR', 'AREA_CLEARED'].includes(result.reasonCode)) await s.gameSleep(1000);
	}
	clearInterval(stanceTimer);
	const watched = await watch.stop();
	if (Number.isFinite(watched.minHealth)) row.minHealth = Math.min(row.minHealth, watched.minHealth);
	row.healthSamples = watched.samples;
	row.gameMin = +((await timer.elapsed()) / 60_000).toFixed(1);
	row.tick = await timer.rates();
	await s.normalRate();
	if (s.observation?.currentAction?.active) await s.bridge.send('action_cancel', s.record.agentId, { goalRevision: s.record.goalRevision, actionId: s.lastActionId }).catch(() => {});
	// An unreadable or decreasing count is unknown evidence (row.deaths null, an integrity entry), never zero deaths.
	recordDeathEvidence(row, deathsBefore, await deathCount(s));
	if (dead && row.deaths === 0) row.deaths = 1;
	const last = await s.observe().catch(() => null);
	row.rodsAtEnd = row.deaths > 0 ? 0 : Math.max(rodsHeld(last), row.reachedMin !== null ? UNTIL : 0);
	row.withersLeft = (String(await s.command(`${NETHER} execute if entity @e[type=minecraft:wither_skeleton,x=${SX},y=${SY},z=${SZ},distance=..64]`)).match(/(\d+)/) ?? [0, 0])[1];
	row.bar = again ? row.back === true && row.deaths === 0 : row.reachedMin !== null && row.deaths === 0;
	row.pass = row.bar;
	row.finishedAt = Date.now();
	return row;
}

const health = async s => { const text = await s.command(`data get entity ${AGENT} Health`); return /No entity|not found/i.test(text) ? 0 : number(text); };

for (const seed of SEEDS) {
	let s = null;
	if (AGAIN) { [SX, SY, SZ] = PLACES[seed].spawner; START = PLACES[seed].start; }
	try {
		s = await boot(path.join(out, `seed-${seed}`), { jar, template, port, world: null, seed, goalTicks: 72_000, tickRate: TICK_RATE, worldCache: true });
		follow(s);
		await s.command('difficulty normal');
		await s.command('gamerule minecraft:spawn_mobs false');
		await build(s);
		for (const [name, criterion] of Object.entries(STATS)) await s.command(`scoreboard objectives add ${name} ${criterion}`);
		await register(s);
		const keepStance = stanceKeeper(s);
		for (const variant of VARIANTS) {
			const row = await oneRun(s, seed, variant, keepStance).catch(error => ({ seed, variant, arm: ARM, error: String(error?.stack ?? error).slice(0, 1500), startedAt: Date.now(), finishedAt: Date.now() }));
			runs.push(row);
			console.log(`[spawner-hold] ${ARM} seed ${seed} ${variant}: rods ${row.rodsAtEnd ?? '-'} (max ${row.maxRods ?? '-'}), ${row.reachedMin === null || row.reachedMin === undefined ? `no ${UNTIL} in ${row.gameMin ?? '-'} min` : `${UNTIL} at ${row.reachedMin} min`}, deaths ${row.deaths ?? '-'}, min hp ${row.minHealth ?? '-'}, codes ${JSON.stringify(row.codes ?? {})}${row.clockCuts === undefined ? '' : `, cut by the clock ${row.clockCuts}`}${row.back === undefined ? '' : `, second order ${row.secondCode} after ${row.secondS} s, ${row.back ? 'pass' : row.sameShelter ? 'in its shelter, but failed' : row.sheltered ? 'in another shelter' : 'no shelter'}, ${JSON.stringify(row.second)}, own shelter: ${row.ownShelter}`}${row.error ? ` ERROR ${row.error.slice(0, 300)}` : ''}`);
			await writeFile(path.join(out, 'runs.json'), JSON.stringify(runs, null, 1));
		}
	} catch (error) {
		runs.push({ seed, arm: ARM, error: String(error?.stack ?? error).slice(0, 1500) });
		console.error(error);
	} finally {
		await s?.stop().catch(() => {});
	}
}
const summary = Object.fromEntries(VARIANTS.map(variant => {
	const rows = runs.filter(r => r.variant === variant && !r.error);
	// A run whose death count is unknown makes the group's deaths unknown, and the bar unmet (never a pass on missing evidence).
	const known = rows.every(r => Number.isSafeInteger(r.deaths) && !(r.integrity?.length));
	const deaths = known ? rows.reduce((a, r) => a + r.deaths, 0) : null;
	return [variant, { arm: ARM, runs: rows.length, reachedUntil: rows.filter(r => r.reachedMin !== null && r.reachedMin !== undefined).length, deaths,
		rods: rows.map(r => r.rodsAtEnd), minutesTo: rows.map(r => r.reachedMin), passBar: known && rows.filter(r => r.bar).length >= 3 && deaths <= 1 }];
}));
await writeFile(path.join(out, 'summary.json'), JSON.stringify(summary, null, 2));
console.log(JSON.stringify(summary));
const report = await finishRun(runs, { file: path.join(out, 'result.json'), planned, strict: false });
process.exit(report.exitCode);
