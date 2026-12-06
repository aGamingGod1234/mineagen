#!/usr/bin/env node
// Provider-free mine_vein drops fixture: node scripts/quality/test-vein-drops-live.mjs OUT_DIR
// Does the body hold the ore a mine_vein call just mined? In the iron room (AI-ORE-NEED) the model called mine_vein from
// 2.5-3 blocks off the ore face; VEIN_MINED came back with the raw iron on the ground out of pickup range, and the next walk
// started within 1.4 s, so some games left all three behind.
// The room's ore face: a 3x3x3 stone block with three iron ore on its west face (two stacked, one beside the top one).
// The body stands 2.5 blocks west of the face with a stone pickaxe, facing it, and makes the call a model makes:
// mine_vein on the lowest ore (timeoutMs 30000).
// Scenarios: face (the room's face on a stone floor), moat (the body a block further back, 3.5 blocks off the face, with
// a lava moat one block wide across the whole floor in front of its feet: the drops land past it, so the only ways to
// them are to jump the one-wide moat (the walk plans gap jumps on seen routes) or to leave them; 3 blocks off the ore, so
// break_block's lava-behind gate, 2.5 blocks, lets the vein be mined).
// Per row, face: pass = the call succeeds (VEIN_MINED) with 3 raw iron in the inventory when it hands back, alive, no damage.
// moat: pass = the call hands back inside 20 s of game time, the body alive and unharmed, not standing in lava (a control
// that the walk to the drops never steps into lava or stalls, whether it fetches them or leaves them).
// Env: ARENA_JAR, SCENARIOS (comma list), REPEATS (trials per scenario, default 5).
// Launch under slot.sh live with ARENA_HEADLESS_SERVER_TEMPLATE and JAVA_HOME set.
import { readFile, writeFile, mkdir, readdir } from 'node:fs/promises';
import path from 'node:path';
import { existsSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { createHash } from 'node:crypto';
import { boot, unshownTickRate } from './watch-replay.mjs';
import { MOD_JAR } from './mod-jar.mjs';
import { finishRun, EDIT_LOOP_HELP, FIXTURE_OUTCOME_HELP } from './lib/fixture-run.mjs';
import { deathCounter, recordDeathEvidence } from './lib/damage-counter.mjs';

const root = fileURLToPath(new URL('../..', import.meta.url));
const USAGE = 'Usage: test-vein-drops-live.mjs OUT_DIR under slot.sh live with ARENA_HEADLESS_SERVER_TEMPLATE and JAVA_HOME (ARENA_JAR, SCENARIOS, REPEATS)';
const cli = process.argv.slice(2);
if (cli.includes('--help')) { console.log(USAGE + '\n' + EDIT_LOOP_HELP + '\n' + FIXTURE_OUTCOME_HELP); process.exit(0); }
const out = path.resolve(cli[0] ?? 'runtime/vein-drops-live');
const template = process.env.ARENA_HEADLESS_SERVER_TEMPLATE, port = Number(process.env.SLOT_PORT_BASE);
if (!template || !port || !process.env.JAVA_HOME) { console.error(USAGE); process.exit(2); }
const jar = path.resolve(process.env.ARENA_JAR ?? path.join(root, MOD_JAR));
if (!existsSync(jar)) { console.error(`no jar at ${jar}`); process.exit(2); }
const SCENARIOS = (process.env.SCENARIOS ?? 'face,moat').split(',').filter(Boolean);
const REPEATS = Number(process.env.REPEATS ?? 5);
for (const name of SCENARIOS) if (!['face', 'moat'].includes(name)) { console.error(`unknown scenario ${name}`); process.exit(2); }
await mkdir(out, { recursive: true });
if ((await readdir(out)).length) { console.error('Use a fresh output directory'); process.exit(2); }
const TICK_RATE = unshownTickRate('a new fixture, not yet in a 20 vs 60 TPS A/B');
await writeFile(path.join(out, 'manifest.json'), JSON.stringify({ kind: 'provider-free live mechanics', aiPerformanceMeasured: false, fixtureSetupUsesOperatorCommands: true,
	jar: path.basename(jar), jarSha256: createHash('sha256').update(await readFile(jar)).digest('hex'), scenarios: SCENARIOS, repeats: REPEATS,
	tickRate: TICK_RATE, naturalMobSpawning: false, primaryScore: 'face: 3 raw iron held when mine_vein hands back; moat: hands back inside 20 s unharmed', node: process.version }, null, 2));
const AGENT = 'Veiner';
// The face's west column is FX; the body's feet are at FEET on a stone floor. The ore sits at (FX, FEET, SZ),
// (FX, FEET+1, SZ) and (FX, FEET+1, SZ-1), as in the room.
const SX = 3000, SZ = 3000, FEET = 200, FX = SX + 6;
const START = [FX - 2.5, FEET, SZ + 0.5], MOAT_START = [FX - 3.5, FEET, SZ + 0.5];
const number = text => Number((/(-?\d+(?:\.\d+)?)[fdb]?\s*$/.exec(String(text).trim()) ?? [])[1]);
// boot() adds the deathCount objective `deaths` before the body exists, so an unset score is 0; an unreadable one is null.
const deathCount = s => deathCounter(text => s.command(text), AGENT, { objective: 'deaths', unsetIsZero: true });
const health = async s => { const text = await s.command(`data get entity ${AGENT} Health`); return /No entity|not found/i.test(text) ? 0 : number(text); };
const ironHeld = o => (o?.inventory?.items ?? []).filter(i => i.itemId === 'minecraft:raw_iron').reduce((n, i) => n + (i.count ?? 0), 0);
// Server truth: how many raw iron item entities lie in the room.
const ironLying = async s => Number(/(\d+)/.exec(String(await s.command(`execute if entity @e[type=minecraft:item,nbt={Item:{id:"minecraft:raw_iron"}},x=${SX},y=${FEET},z=${SZ},distance=..32]`)))?.[1] ?? 0);

async function build(s, scenario) {
	const c = cmd => s.command(cmd);
	await c(`fill ${SX - 8} ${FEET - 3} ${SZ - 8} ${SX + 14} ${FEET + 8} ${SZ + 8} minecraft:air`);
	// Three blocks thick, so the moat's lava sits in stone on every side but the top.
	await c(`fill ${SX - 8} ${FEET - 3} ${SZ - 8} ${SX + 14} ${FEET - 1} ${SZ + 8} minecraft:stone`);
	await c(`fill ${FX} ${FEET} ${SZ - 1} ${FX + 2} ${FEET + 2} ${SZ + 1} minecraft:stone`);
	await c(`setblock ${FX} ${FEET} ${SZ} minecraft:iron_ore`);
	await c(`setblock ${FX} ${FEET + 1} ${SZ} minecraft:iron_ore`);
	await c(`setblock ${FX} ${FEET + 1} ${SZ - 1} minecraft:iron_ore`);
	// The moat: the floor's top block in front of the face, wall to wall, is lava.
	if (scenario === 'moat') await c(`fill ${FX - 3} ${FEET - 1} ${SZ - 8} ${FX - 3} ${FEET - 1} ${SZ + 8} minecraft:lava`);
}

async function register(s) {
	let e = null, reply = null;
	for (let attempt = 0; attempt < 3 && !e; attempt++) {
		const registered = s.inbox.wait('agent_registered', () => true, 30000).catch(() => null);
		const summon = () => s.command(`execute in minecraft:overworld positioned ${START[0]} ${START[1]} ${START[2]} run mineagen summon gpt-6.1-sol low ${AGENT}`);
		reply = await summon();
		for (let n = 0; /MODEL_CATALOG_UNAVAILABLE/.test(reply) && n < 40; n++) { await new Promise(done => setTimeout(done, 250)); reply = await summon(); }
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

async function reset(s, scenario) {
	const [x, y, z] = scenario === 'moat' ? MOAT_START : START;
	// The body moves to its start before the room is built: it is summoned where the moat's lava goes.
	await s.command(`tp ${AGENT} ${x} ${y} ${z} -90 20`);
	await s.command(`kill @e[type=!minecraft:player,x=${SX},y=${FEET},z=${SZ},distance=..32]`);
	await build(s, scenario);
	await s.command(`clear ${AGENT}`);
	await s.command(`item replace entity ${AGENT} hotbar.0 with minecraft:stone_pickaxe`);
	await s.command(`item replace entity ${AGENT} hotbar.1 with minecraft:cobblestone 16`);
	await s.command(`tp ${AGENT} ${x} ${y} ${z} -90 20`);
	await s.gameSleep(1500);
	// A trial starts with the body not burning and at full health, so fire left from setup never reads as the call's harm.
	for (let n = 0; n < 40 && Number((/(-?\d+)s?\s*$/.exec(String(await s.command(`data get entity ${AGENT} Fire`)).trim()) ?? [])[1]) > 0; n++) await s.gameSleep(500);
	await s.command(`effect give ${AGENT} minecraft:instant_health 1 10 true`);
	await s.gameSleep(200);
}

async function trial(s, scenario, repeat) {
	const startedAt = Date.now();
	const row = { name: `${scenario}-${repeat}`, scenario, repeat, reasonCode: null, ironHeld: 0, ironLying: 0, deaths: 0, healthAfter: null, gameMs: null, message: null, startedAt };
	await s.normalRate();
	await reset(s, scenario);
	const deathsBefore = await deathCount(s);
	const healthBefore = await health(s);
	await s.observe();
	// Game time, so a raised tick rate does not shorten the 20 s; wall time stands in when the query reads nothing.
	const gametime = async () => Number(/(\d+)/.exec(String(await s.command('time query gametime').catch(() => '')))?.[1]);
	const before = await gametime(), wallBefore = Date.now();
	await s.fastRate();
	const result = await s.act('mine_vein', { x: FX, y: FEET, z: SZ, timeoutMs: 30000 }, 90000)
		.catch(e => ({ state: 'ERROR', reasonCode: 'FIXTURE_ERROR', message: String(e.message) }));
	await s.normalRate();
	const after = await gametime();
	row.gameMs = Number.isFinite(before) && Number.isFinite(after) && after > before ? (after - before) * 50 : null;
	if (row.gameMs === null) row.wallMs = Date.now() - wallBefore;
	row.reasonCode = result.reasonCode ?? null;
	row.message = String(result.message ?? '').slice(0, 3000);
	const o = await s.observe().catch(() => null);
	row.ironHeld = ironHeld(o);
	row.ironLying = await ironLying(s);
	row.endedAt = o?.player?.position ?? o?.position ?? null;
	// An unreadable or decreasing count is unknown evidence (row.deaths null, an integrity entry), never zero deaths.
	recordDeathEvidence(row, deathsBefore, await deathCount(s));
	row.healthAfter = await health(s).catch(() => 0);
	if (!(row.healthAfter > 0) && row.deaths === 0) row.deaths = 1;
	const unharmed = row.deaths === 0 && Number.isFinite(healthBefore) && row.healthAfter >= healthBefore;
	const inLava = /passed/i.test(String(await s.command(`execute as ${AGENT} at @s if block ~ ~ ~ minecraft:lava`).catch(() => '')));
	row.pass = scenario === 'face'
		? row.reasonCode === 'VEIN_MINED' && row.ironHeld >= 3 && unharmed
		: result.state !== 'ERROR' && (row.gameMs ?? row.wallMs * TICK_RATE / 20) <= 20_000 && unharmed && !inLava;
	row.finishedAt = Date.now();
	return row;
}

const rows = [];
const planned = SCENARIOS.length * REPEATS;
let s = null;
try {
	s = await boot(path.join(out, 'server-run'), { jar, template, port, world: null, seed: '20261206', goalTicks: 72_000, tickRate: TICK_RATE, worldCache: true });
	await s.command('difficulty normal');
	await s.command('gamerule minecraft:spawn_mobs false');
	await s.command('time set noon');
	await s.command(`forceload add ${SX - 24} ${SZ - 24} ${SX + 24} ${SZ + 24}`);
	await build(s, 'face');
	await register(s);
	for (const scenario of SCENARIOS) {
		for (let repeat = 1; repeat <= REPEATS; repeat++) {
			const row = await trial(s, scenario, repeat).catch(error => ({ name: `${scenario}-${repeat}`, scenario, repeat, pass: false, error: String(error?.stack ?? error).slice(0, 1500), startedAt: Date.now(), finishedAt: Date.now() }));
			rows.push(row);
			console.log(`[vein-drops] ${row.name}: ${row.pass ? 'PASS' : 'FAIL'} ${row.reasonCode ?? '-'}, held ${row.ironHeld ?? '-'}, lying ${row.ironLying ?? '-'}, game ${row.gameMs ?? '-'} ms, deaths ${row.deaths ?? '-'}${row.error ? ` ERROR ${row.error.slice(0, 200)}` : ''}`);
			await writeFile(path.join(out, 'runs.json'), JSON.stringify(rows, null, 1));
		}
	}
} catch (error) {
	console.error(error);
} finally {
	await s?.stop().catch(() => {});
}
const report = await finishRun(rows, { file: path.join(out, 'result.json'), planned, strict: false });
process.exit(report.exitCode);
