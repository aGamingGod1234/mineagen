#!/usr/bin/env node
// Provider-free walk back up a remembered route: node scripts/quality/test-way-up-live.mjs OUT_DIR offtrail|blocked|restart [JAR] [--descriptive]
// The body walks down a built staircase from open sky into a deep corridor, then is asked to walk its own route back up
// with travel_to retrace:true to the open-sky footstep where it started, as the model does from now.up's hint. One fresh
// server per run (route memory starts empty), WAYUP_REPS runs (default 1).
//   offtrail  the body dies at the corridor end and respawns at a bed spot one floor up and four blocks to the side of
//             its footsteps (a side pocket joined to the corridor by a step), so retrace starts off its route.
//   blocked   the corridor is a loop the body walked both ways round; the shorter side then fills with gravel (a
//             collapse) before the retrace from the far end, so one remembered stretch cannot be walked.
//   restart   the server stops at the corridor end and starts again on the same world; the body comes back where it
//             stood and retraces from there, so the route is only known if route memory was saved with the world.
// Each row: pass (feet within 2 blocks of the open-sky start), the retrace results by reason (noRoute counts NO_ROUTE),
// seconds to surface (game time from the first retrace call), and what routeMemory.wayUp reported before it (null on a
// jar without it). Fixture commands build terrain, set the bed spot, kill the body and fill the collapse only; the body
// walks every step. Launch under slot.sh live (SLOT_PORT_BASE) with ARENA_HEADLESS_SERVER_TEMPLATE and JAVA_HOME.
import { mkdir, readdir, writeFile } from 'node:fs/promises';
import path from 'node:path';
import { boot, unshownTickRate } from './watch-replay.mjs';
import { finishRun, FIXTURE_OUTCOME_HELP } from './lib/fixture-run.mjs';
import { damageCounter, deathCounter } from './lib/damage-counter.mjs';
import { MOD_JAR } from './mod-jar.mjs';

const cli = process.argv.slice(2);
const USAGE = 'Usage: test-way-up-live.mjs OUT_DIR offtrail|blocked|restart [JAR] [--descriptive] under slot.sh live with ARENA_HEADLESS_SERVER_TEMPLATE and JAVA_HOME';
if (cli.includes('--help')) { console.log(USAGE + '\n' + FIXTURE_OUTCOME_HELP); process.exit(0); }
const strict = !cli.includes('--descriptive');
const [outArg, scenario, jarArg] = cli.filter(arg => !arg.startsWith('--'));
const template = process.env.ARENA_HEADLESS_SERVER_TEMPLATE, port = Number(process.env.SLOT_PORT_BASE);
if (!outArg || !['offtrail', 'blocked', 'restart'].includes(scenario) || !template || !port || !process.env.JAVA_HOME) {
	console.error(USAGE);
	process.exit(2);
}
const out = path.resolve(outArg), jar = path.resolve(jarArg ?? process.env.WAYUP_JAR ?? MOD_JAR);
await mkdir(out, { recursive: true });
if ((await readdir(out)).length) { console.error('Use a fresh output directory'); process.exit(2); }
const A = 'Probe', SEED = '1001', OW = 'minecraft:overworld';
// Open sky at the top of the staircase; each step down is one block east and one down; the corridor runs east at y85.
const TOP = { x: 0.5, y: 101, z: 0.5 }, DEEP = 85, END = 30;
const results = [];
const sleep = ms => new Promise(done => setTimeout(done, ms));
let server = null;
process.on('SIGTERM', () => { server?.child?.kill('SIGTERM'); process.exit(143); });

async function build(s) {
	await s.command('forceload add -16 -16 48 32');
	for (let i = 0; i < 600 && !/time is/i.test(await s.command('execute if loaded 40 0 20 run time query gametime')); i++) await sleep(100);
	await s.command('difficulty peaceful'); await s.command('time set noon');
	await s.command('fill -4 70 -4 36 100 12 minecraft:stone');
	await s.command('fill -4 101 -4 36 130 12 minecraft:air');
	await s.command('fill -4 131 -4 36 160 12 minecraft:air');
	// The staircase: three cells tall so each step down has the head room of the step above it.
	for (let x = 1; x <= 101 - DEEP; x++) await s.command(`fill ${x} ${101 - x} 0 ${x} ${103 - x} 0 minecraft:air`);
	await s.command(`fill ${101 - DEEP} ${DEEP} 0 ${END} ${DEEP + 1} 0 minecraft:air`);
	if (scenario === 'offtrail') {
		// The bed spot: a pocket one floor up, joined to the corridor at x24 by a step.
		await s.command(`fill 24 ${DEEP + 1} 3 27 ${DEEP + 2} 5 minecraft:air`);
		await s.command(`fill 24 ${DEEP} 1 24 ${DEEP + 2} 2 minecraft:air`);
	} else {
		// A second corridor at z6 and the two ends joining them, so the remembered route is a loop.
		await s.command(`fill ${101 - DEEP} ${DEEP} 6 ${END} ${DEEP + 1} 6 minecraft:air`);
		await s.command(`fill ${101 - DEEP} ${DEEP} 0 ${101 - DEEP} ${DEEP + 1} 6 minecraft:air`);
		await s.command(`fill ${END} ${DEEP} 0 ${END} ${DEEP + 1} 6 minecraft:air`);
	}
}

async function act(s, type, args) {
	const id = `wayup-${++s.ordinal}`;
	const wait = (args.timeoutMs ?? 60000) * Math.max(1, 20 / s.tickRate) + 30000;
	const next = s.inbox.wait('action_result', e => e.payload.actionId === id && ['SUCCEEDED', 'FAILED', 'CANCELLED', 'TIMED_OUT'].includes(e.payload.state), wait);
	try {
		await s.bridge.send('action_command', s.record.agentId, { actionId: id, traceId: id, goalRevision: s.record.goalRevision, actionType: type, arguments: args,
			provenance: { provider: s.record.provider, model: s.record.model, reasoningEffort: s.record.reasoningEffort, serviceTier: s.record.serviceTier, traceId: id, programId: 'way-up-fixture', programVersion: 1, sourceStepId: id, eventSequence: s.observation?.eventSequence ?? 0 } });
	} catch (error) { next.catch(() => {}); throw error; }
	const r = (await next).payload;
	await s.bridge.send('action_result_ack', s.record.agentId, { actionId: id, goalRevision: s.record.goalRevision });
	return r;
}
async function walk(s, x, y, z) {
	const r = await act(s, 'travel_to', { x, y, z, tolerance: 1, build: false, timeoutMs: 90000 });
	if (r.state !== 'SUCCEEDED') throw new Error(`outbound walk to ${x},${y},${z}: ${r.reasonCode} ${r.message}`);
	return r;
}
async function move(s, x, y, z) {
	const r = await act(s, 'navigate_to', { x, y, z, tolerance: 0.5, sprint: false, timeoutMs: 30000 });
	if (r.state !== 'SUCCEEDED') throw new Error(`outbound move to ${x},${y},${z}: ${r.reasonCode} ${r.message}`);
	return r;
}
const TICK_RATE = unshownTickRate('measured only at 20 TPS so far: retrace legs and the outbound control walk are timed in ticks');
function follow(s) {
	s.bridge.on('goal_control', g => { if (g.agentId === s.record.agentId && Number.isSafeInteger(g.payload.goalRevision)) { s.record.goalRevision = g.payload.goalRevision; s.bridge.send('agent_ready', s.record.agentId, { goalRevision: s.record.goalRevision, reconciled: false }).catch(() => {}); } });
}
const where = o => ({ x: +o.position.x.toFixed(2), y: +o.position.y.toFixed(2), z: +o.position.z.toFixed(2) });

for (let run = 1; run <= Number(process.env.WAYUP_REPS ?? 1); run++) {
	const row = { name: `way-up-${scenario}`, run, scenario, startedAt: Date.now(), retrace: [] };
	results.push(row);
	const dir = path.join(out, `run-${run}`);
	await mkdir(dir, { recursive: true });
	let s = null;
	try {
		s = server = await boot(dir, { jar, template, port, seed: SEED, tickRate: TICK_RATE, ...(scenario === 'restart' ? { discardOnStop: false } : {}) });
		await s.normalRate();
		await build(s);
		const registered = s.inbox.wait('agent_registered');
		await s.command(`execute positioned ${TOP.x} ${TOP.y} ${TOP.z} run mineagen summon gpt-6.1-sol low ${A}`);
		const e = await registered; s.record = { ...(e.payload.record ?? e.payload), agentId: e.agentId };
		follow(s);
		await s.bridge.send('agent_ready', s.record.agentId, { goalRevision: s.record.goalRevision, reconciled: false });
		const started = s.inbox.wait('goal_control', g => g.payload.operation === 'start');
		await s.command(`mineagen start ${A} Survive for 1200 seconds.`);
		s.record.goalRevision = (await started).payload.goalRevision;
		await s.bridge.send('agent_ready', s.record.agentId, { goalRevision: s.record.goalRevision, reconciled: false });
		await s.command(`gamerule minecraft:keep_inventory true`);
		const deaths = () => deathCounter(text => s.command(text), A, { objective: 'deaths', unsetIsZero: true });
		const readDamage = await damageCounter(text => s.command(text), A);
		await s.idleSleep(1500);
		row.start = where(await s.observe());
		await s.fastRate();
		// Outbound: down the stairs and along the corridor, the body's own footsteps.
		// Down the stairs by walking east (yaw -90): travel_to's seen-ground planner does not take a one-wide covered staircase.
		for (let i = 0; i < 4 && where(await s.observe()).y > DEEP + 0.5; i++)
			await act(s, 'control', { forward: 1, strafe: 0, jump: false, sneak: false, sprint: false, attack: false, use: false, yaw: -90, pitch: 25, selectedSlot: 0, hand: 'main', ticks: 60, instantLook: true });
		await walk(s, 101 - DEEP + 0.5, DEEP, 0.5);
		await walk(s, END + 0.5, DEEP, 0.5);
		if (scenario === 'blocked') {
			// Round the loop with path-finding moves: travel_to's straight-ahead legs cut back through the first corridor.
			for (const [x, z] of [[END, 6], [23, 6], [101 - DEEP, 6]]) await move(s, x + 0.5, DEEP, z + 0.5);
			// Through the near connector by walking north (yaw 180): a move there went back round by the far end, the
			// connector unseen, so the remembered route held no loop.
			await act(s, 'control', { forward: 1, strafe: 0, jump: false, sneak: false, sprint: false, attack: false, use: false, yaw: 180, pitch: 10, selectedSlot: 0, hand: 'main', ticks: 50, instantLook: true });
			row.connector = where(await s.observe());
			for (const [x, z] of [[101 - DEEP, 0], [23, 0], [END, 0], [END, 3]]) await move(s, x + 0.5, DEEP, z + 0.5);
		}
		row.outbound = where(await s.observe());
		if (scenario === 'offtrail') {
			await s.normalRate();
			await s.command(`spawnpoint ${A} 26 ${DEEP + 1} 4`);
			const dead = s.inbox.wait('goal_control', g => g.payload.operation === 'dead');
			await s.command(`kill ${A}`); await dead;
			await act(s, 'respawn', {});
			await s.idleSleep(1500);
			await s.fastRate();
		} else if (scenario === 'restart') {
			await s.normalRate();
			row.walkedBeforeRestart = (await s.observe()).routeMemory?.walkedCells ?? null;
			const record = s.record, ordinal = s.ordinal;
			await s.stop({ discard: false });
			// The same world in a new server process: the registry brings the agent and its body back where it stood.
			s = server = await boot(path.join(dir, 'after-restart'), { jar, template, port, world: path.join(dir, 'server', 'world'), seed: SEED, tickRate: TICK_RATE });
			await s.normalRate();
			s.record = { ...record };
			// The world keeps the actions it ran, so the next action ids carry on from the first server's.
			s.ordinal = ordinal;
			follow(s);
			const started = s.inbox.wait('goal_control', g => g.agentId === record.agentId && g.payload.operation === 'start', 20000);
			started.catch(() => {});
			await s.bridge.send('agent_ready', s.record.agentId, { goalRevision: s.record.goalRevision, reconciled: false });
			await s.idleSleep(3000);
			row.afterRestart = where(await s.observe());
			row.walkedAfterRestart = s.observation?.routeMemory?.walkedCells ?? null;
			console.log(`[${scenario} ${run}] after restart at ${JSON.stringify(row.afterRestart)}, walked cells ${row.walkedBeforeRestart} -> ${row.walkedAfterRestart}`);
			await s.fastRate();
		} else {
			await s.normalRate();
			// The collapse: the shorter side of the loop, between the body and the stairs.
			await s.command(`fill 21 ${DEEP} 0 23 ${DEEP + 1} 0 minecraft:gravel`);
			await s.idleSleep(1500);
			await s.fastRate();
		}
		const deathsBefore = await deaths();
		const before = await s.observe();
		row.retraceFrom = where(before);
		row.wayUp = before.routeMemory?.wayUp ?? null;
		const damage0 = await readDamage();
		const t0 = s.clock.now();
		// As the model after a stop it cannot get past: retrace again, up to three calls.
		for (let call = 0; call < 3; call++) {
			const r = await act(s, 'travel_to', { ...TOP, retrace: true, build: false, tolerance: 1, timeoutMs: 120000 });
			const at = where(await s.observe());
			row.retrace.push({ state: r.state, reasonCode: r.reasonCode, at, seconds: Math.round((s.clock.now() - t0) / 1000), message: String(r.message ?? '').slice(0, 600) });
			console.log(`[${scenario} ${run}] retrace ${call}: ${r.state} ${r.reasonCode} at ${JSON.stringify(at)}`);
			if (r.state === 'SUCCEEDED') break;
		}
		await s.normalRate();
		const end = await s.observe();
		row.end = where(end);
		row.distance = +Math.hypot(row.end.x - TOP.x, row.end.y - TOP.y, row.end.z - TOP.z).toFixed(2);
		row.surfaced = row.distance <= 2;
		row.secondsToSurface = row.surfaced ? row.retrace.at(-1).seconds : null;
		row.noRoute = row.retrace.filter(r => r.reasonCode === 'NO_ROUTE').length;
		row.damageTaken = (await readDamage()) - damage0;
		row.deaths = (await deaths()) - deathsBefore;
		row.pass = row.surfaced && row.deaths === 0;
		row.failReason = row.pass ? undefined : `ended ${row.distance} blocks from the open-sky start after ${row.retrace.map(r => r.reasonCode).join(', ')}`;
		row.finishedAt = Date.now();
	} catch (error) {
		row.error = String(error?.stack ?? error);
		console.log(`[${scenario} ${run}] error ${row.error}`);
	} finally {
		await s?.stop().catch(() => {});
		server = null;
	}
	await writeFile(path.join(out, 'results.json'), JSON.stringify(results, null, 2));
}
console.log(JSON.stringify(results.map(({ name, run, pass, noRoute, secondsToSurface, wayUp, retrace, error }) => ({ name, run, pass, noRoute, secondsToSurface,
	wayUp: wayUp && { connected: wayUp.connected, join: wayUp.join, length: wayUp.length }, reasons: retrace?.map(r => r.reasonCode), error: error?.slice(0, 200) }))));
const report = await finishRun(results, { file: path.join(out, 'result.json'), planned: results.length, strict });
console.log(JSON.stringify({ line: report.line }));
process.exit(report.exitCode);
