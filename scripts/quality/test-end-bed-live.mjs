#!/usr/bin/env node
// end.bedByPortal on a live server through the production coordinator, with a script in the model's place (no model call):
//   node scripts/quality/test-end-bed-live.mjs OUT_DIR JAR [--off] [--only steps,corner,side,night,nobed]
// The End portal's room as the game builds it per case (test/helpers/portal-room.mjs), silverfish spawner and lava in, 300
// blocks apart. The bag holds 12 eyes, a bed and a normal kit; the script orders a walk up the steps, as a bot does there.
//   steps, corner, side  by day from three stands recorded bots took: the bed must go down before the walk and the
//          respawn be set. The portal is opened, the body steps in, dies there, wakes, walks in again and fetches its things.
//   night  the same from the steps by night: the click lays the body down, it must get up by itself and go on.
//   nobed  no bed in the bag: nothing may be put down, only the walk goes out.
// --off plays steps with the switch off: no bed, the body wakes at the world's spawn.
// The server's own answers decide (the player's respawn data, positions, clear ITEM 0), never what the body reports.
// Launch under slot.sh live with ARENA_HEADLESS_SERVER_TEMPLATE and JAVA_HOME.
import { appendFileSync, existsSync } from 'node:fs';
import { mkdir, readdir } from 'node:fs/promises';
import path from 'node:path';
import { FIXTURE_OUTCOME_HELP, finishRun } from './lib/fixture-run.mjs';

const cli = process.argv.slice(2), AGENT = 'Probe', OW = 'execute in minecraft:overworld run', FLOOR = 149;
if (cli.includes('--help') || cli.length < 2) { console.log(`Usage: test-end-bed-live.mjs OUT_DIR JAR [--off] [--only CASES]\n${FIXTURE_OUTCOME_HELP}`); process.exit(cli.includes('--help') ? 0 : 2); }
const OFF = cli.includes('--off'), only = cli.includes('--only') ? cli[cli.indexOf('--only') + 1].split(',') : null;
if (!process.env.JAVA_HOME || !process.env.ARENA_HEADLESS_SERVER_TEMPLATE || !process.env.SLOT_PORT_BASE || !existsSync(cli[1])) { console.error('A jar, JAVA_HOME, ARENA_HEADLESS_SERVER_TEMPLATE and a live slot are required'); process.exit(2); }
process.env.MINEAGEN_END_BED_BY_PORTAL = OFF ? 'off' : 'on';
const { createDynamicCoordinator } = await import('../../coordinator/src/dynamic-main.mjs');
const { bedByPortalOn } = await import('../../coordinator/src/end-bed.mjs');
if (bedByPortalOn() === OFF) { console.error('The switch did not take its setting: nothing would be tested'); process.exit(2); }
const { AgentRegistry } = await import('../../coordinator/src/agent-registry.mjs');
const { PlanningScheduler } = await import('../../coordinator/src/planning-scheduler.mjs');
const { ReplayPlanner, idleProvider } = await import('../../coordinator/src/decision-eval/replay-harness.mjs');
const { normalizeMinecraftToolCall } = await import('../../coordinator/src/native-minecraft-tools.mjs');
const { defaultModel, fixtureCatalogCodexModels } = await import('../../coordinator/src/default-models.mjs');
const { boot, unshownTickRate } = await import('./watch-replay.mjs');
const { portalRoom } = await import('../../coordinator/test/helpers/portal-room.mjs');

const out = path.resolve(cli[0]), jar = path.resolve(cli[1]);
await mkdir(out, { recursive: true });
if ((await readdir(out)).length) throw new Error('Use a fresh output directory');
const sleep = ms => new Promise(resolve => setTimeout(resolve, ms));
const events = [];
const log = (actor, event, fields) => { events.push({ actor, event, ...fields }); appendFileSync(path.join(out, 'events.jsonl'), JSON.stringify({ at: Date.now(), actor, event, ...fields }) + '\n'); };

/** Keeps one open turn, so the script can order whatever it likes through the coordinator's own tool path. */
class OpenTurn extends ReplayPlanner {
	latest = null;
	async requestGoalSpec({ request }) {
		return { requestId: request.requestId, summary: 'Beat the game', predicate: { type: 'entity_killed_by_agent', entityType: 'minecraft:ender_dragon', afterGoalStart: true } };
	}
	requestNativeTurn(request) { this.latest = request; log('script', 'turn', { goalRevision: request.goalRevision, backIn: /step into the End portal[^"]* again/.test(JSON.stringify(request.input ?? '')) }); return super.requestNativeTurn(request); }
	async steerNativeTurn(request) { log('script', 'steer', { goalRevision: request.goalRevision }); request.onInterrupt?.(); if (typeof request.input === 'function') await request.input(); }
	/** A death or a stop ends the turn, as it does with a real model; the coordinator then asks for the next one. */
	async interrupt() { this.finishAll('interrupted'); }
	finishAll(status = 'completed') { for (const turn of this.turns) turn.finish({ status, toolCalls: 0 }); }
}

const registry = new AgentRegistry(), planner = new OpenTurn(registry), rows = [];
let s, coordinator, calls = 0;
const send = async (name, args) => {
	const request = planner.latest, id = `bed-${++calls}`;
	log('script', 'order', { id, name, args });
	const result = await request.executeTool({ agentId: request.agentId, goalRevision: request.goalRevision, turnId: 'bed', callId: id, tool: normalizeMinecraftToolCall(name, args) })
		.catch(error => ({ state: 'FAILED', reasonCode: error?.code ?? 'ERROR', message: String(error?.message ?? error) }));
	log('script', 'result', { id, state: result?.state, reasonCode: result?.reasonCode, endBed: result?.endBed, message: String(result?.message ?? '').slice(0, 400) });
	return result;
};
/** An order of a turn that a death or a return to life has ended is given again in the next turn. */
const order = async (name, args) => {
	for (let turn = 0; ; turn++) {
		const before = planner.latest, result = await send(name, args);
		if (result?.reasonCode !== 'STALE_PLAN' || turn >= 3) return result;
		planner.finishAll('interrupted');
		for (const end = Date.now() + 15_000; planner.latest === before && Date.now() < end;) await sleep(100);
	}
};
const act = (actionType, args) => order('act', { actionType, arguments: args });
const until = async (test, ms, what) => { for (const end = Date.now() + ms; Date.now() < end; await sleep(250)) { const value = await test(); if (value) return value; } throw new Error(`Timed out: ${what}`); };
/** The bag as the server counts it: clear with a count of 0 takes nothing and answers how many match. */
const bag = async item => { const text = await s.command(`clear ${AGENT} minecraft:${item} 0`); const n = /(\d+) matching/.exec(text)?.[1]; if (n === undefined && !/no items/i.test(text)) throw new Error(`Unreadable bag: ${text}`); return Number(n ?? 0); };
const field = async path => s.command(`data get entity ${AGENT} ${path}`);
const dimension = async () => /minecraft:(overworld|the_nether|the_end)/.exec(await field('Dimension'))?.[1] ?? null;
const pos = async () => { const m = /\[(-?[\d.]+)d, (-?[\d.]+)d, (-?[\d.]+)d\]/.exec(await field('Pos')); return m ? m.slice(1).map(Number) : null; };
const alive = async () => Number(/(-?\d+(?:\.\d+)?)f?\s*$/.exec(await field('Health'))?.[1]) > 0;
const beds = from => events.slice(from).filter(row => row.event === 'native_end_bed');
const flat = (a, b) => Math.hypot(a[0] - b[0], a[2] - b[2]);
const KIT = ['iron_sword 1', 'ender_eye 12', 'iron_pickaxe 1', 'bow 1', 'arrow 64', 'cooked_beef 16', 'cobblestone 64'];

/** The room with its floor's corner at x, FLOOR, 0: runs of the same block along x, so it stands in a few hundred commands. */
async function build(x) {
	await s.command(`${OW} forceload add ${x - 16} -16 ${x + 32} 32`);
	await until(async () => /time is/i.test(await s.command(`execute in minecraft:overworld if loaded ${x} ${FLOOR} 0 run time query gametime`)), 60_000, 'the room loads');
	await s.command(`${OW} fill ${x - 1} ${FLOOR} -5 ${x + 11} ${FLOOR + 8} 16 minecraft:air`);
	const rows = portalRoom().sort((a, b) => a.y - b.y || a.z - b.z || a.x - b.x), name = b => `${b.blockId}${b.state ? `[${Object.entries(b.state).map(([k, v]) => `${k}=${v}`).join(',')}]` : ''}`;
	// Lava last: it would run before its rim stands.
	for (const lava of [false, true]) for (let i = 0; i < rows.length;) {
		let j = i + 1; const b = rows[i];
		while (rows[j]?.y === b.y && rows[j].z === b.z && rows[j].x === rows[j - 1].x + 1 && name(rows[j]) === name(b)) j++;
		if (/lava$/.test(b.blockId) === lava && b.blockId !== 'minecraft:spawner') await s.command(`${OW} fill ${x + b.x} ${FLOOR + b.y} ${b.z} ${x + rows[j - 1].x} ${FLOOR + b.y} ${b.z} ${name(b)}`);
		i = j;
	}
	await s.command(`${OW} fill ${x + 3} ${FLOOR} -5 ${x + 7} ${FLOOR + 4} -5 minecraft:stone_bricks`);
	await s.command(`${OW} setblock ${x + 5} ${FLOOR + 3} 6 minecraft:spawner{SpawnData:{entity:{id:"minecraft:silverfish"}}}`);
}

async function visit(row, x, { stand = [5.5, 2.5], bed = true, night = false } = {}) {
	await build(x);
	await s.command(`time set ${night ? 14000 : 2000}`);
	await s.command(`${OW} tp ${AGENT} ${x + stand[0]} ${FLOOR + 1} ${stand[1]} 0 0`);
	for (const line of [`clear ${AGENT}`, `gamemode survival ${AGENT}`, `effect give ${AGENT} minecraft:instant_health 1 5`, ...[['head', 'helmet'], ['chest', 'chestplate'], ['legs', 'leggings'], ['feet', 'boots']].map(([slot, piece]) => `item replace entity ${AGENT} armor.${slot} with minecraft:iron_${piece}`), ...[...KIT, ...(bed ? ['white_bed 1'] : [])].map(item => `give ${AGENT} minecraft:${item}`)]) await s.command(line);
	await sleep(2500);
	const portal = [x + 5.5, FLOOR + 3, 10.5], up = { x: x + 4.5, y: FLOOR + 4, z: 7.5, tolerance: 0.7, timeoutMs: 20_000 };
	const from = events.length, began = Date.now();
	const walked = await act('travel_to', up);
	row.walk = { state: walked?.state, reasonCode: walked?.reasonCode, seconds: +((Date.now() - began) / 1000).toFixed(1) };
	row.bed = beds(from).map(e => ({ ok: e.ok, why: e.why, at: e.at && [e.at.x - x, e.at.y - FLOOR, e.at.z] }));
	row.respawn = (await field('respawn')).slice(0, 220);
	row.bedsLeft = await bag('white_bed');
	row.atTop = (at => at && Math.abs(at[1] - FLOOR - 4) < 1.2)(await pos());
	row.early = !await alive();
	if (!bed) { row.pass = row.bed.length === 0 && walked?.state === 'SUCCEEDED'; return; }
	// The frames are filled by command: setting eyes is not what this plays.
	for (const [a, b] of [['4 3 8', '6 3 8'], ['4 3 12', '6 3 12'], ['3 3 9', '3 3 11'], ['7 3 9', '7 3 11']]) { const [p, q] = [a, b].map(t => { const [dx, dy, z] = t.split(' ').map(Number); return `${x + dx} ${FLOOR + dy} ${z}`; }); await s.command(`${OW} fill ${p} ${q} minecraft:end_portal_frame[eye=true]`); }
	await s.command(`${OW} fill ${x + 4} ${FLOOR + 3} 9 ${x + 6} ${FLOOR + 3} 11 minecraft:end_portal`);
	await s.command(`clear ${AGENT} minecraft:ender_eye`);
	const stepIn = async () => { await act('travel_to', up); await act('move_to', { x: x + 4.5, y: FLOOR + 3, z: 9.5, tolerance: 0.6, sprint: false }); for (let i = 0; i < 40; i++) { if (await dimension() === 'the_end') return true; await sleep(250); } return false; };
	row.inFirst = await stepIn();
	if (!row.inFirst) { row.pass = false; return; }
	await sleep(4000);
	const diedAt = await pos(), died = Date.now(); row.diedAt = diedAt?.map(Math.round);
	await s.command(`kill ${AGENT}`);
	await until(async () => { await sleep(1000); const r = await act('respawn', {}); return r?.state === 'SUCCEEDED' || await alive(); }, 90_000, 'the body comes back');
	await sleep(2000);
	const woke = await pos(); row.woke = { dimension: await dimension(), far: woke && Math.round(flat(woke, portal)), health: await alive() };
	if (OFF) { row.pass = row.bed.length === 0 && row.woke.far > 24; return; }
	const mark = events.length; await act('wait', { durationMs: 500 });
	row.lineLeadsBack = events.slice(mark - 20 < 0 ? 0 : mark - 20).some(e => e.backIn === true);
	row.inAgain = await stepIn(); row.secondsToEndAgain = +((Date.now() - died) / 1000).toFixed(1);
	if (row.inAgain && diedAt) { await act('travel_to', { x: diedAt[0], y: diedAt[1], z: diedAt[2], tolerance: 1, timeoutMs: 40_000 }); await sleep(2000); }
	row.gotBack = { sword: await bag('iron_sword').catch(() => null), arrows: await bag('arrow').catch(() => null), alive: await alive() };
	row.pass = row.bed.some(b => b.ok) && row.bedsLeft === 0 && row.atTop && !row.early && row.woke.dimension === 'overworld' && row.woke.far <= 16 && row.inAgain && row.gotBack.sword === 1;
}
const steps = (row, x) => visit(row, x), corner = (row, x) => visit(row, x, { stand: [3.5, 1.5] }), side = (row, x) => visit(row, x, { stand: [1.5, 8.5] });
const night = (row, x) => visit(row, x, { night: true }), nobed = (row, x) => visit(row, x, { bed: false });

const cases = Object.entries(OFF ? { steps } : { nobed, steps, corner, side, night }).filter(([name]) => only === null || only.includes(name));
try {
	s = await boot(out, { jar, template: process.env.ARENA_HEADLESS_SERVER_TEMPLATE, port: Number(process.env.SLOT_PORT_BASE), seed: '20261226', tickRate: unshownTickRate('its waits are wall clock'), handleGoalSpec: false, followRevision: false,
		onBridge: async (session, connection) => {
			const bridge = session.bridge, send = bridge.send.bind(bridge);
			bridge.send = async (type, agentId, payload, options) => { if (type === 'action_command') log('bridge', type, { actionType: payload.actionType, arguments: payload.arguments }); return send(type, agentId, payload, options); };
			bridge.on('action_result', event => log('game', 'action_result', { actionType: event.payload.actionType, state: event.payload.state, reasonCode: event.payload.reasonCode }));
			coordinator = createDynamicCoordinator({ bridge: connection, codex: { controlProtocol: 'native_tools', launchProfile: { agentId: 'coordinator', model: defaultModel('codex'), reasoningEffort: 'low', serviceTier: 'default' } } },
				{ bridge, registry, planner, scheduler: new PlanningScheduler(), codexService: idleProvider, memoryDirectory: null, traceWriter: { write: (event, fields) => log('coordinator', event, fields) } });
			await coordinator.start();
		} });
	const registered = s.inbox.wait('agent_registered', () => true, 45_000);
	await s.command('forceload add -16 -16 16 16');
	// The idle coordinator's own empty model list may land after the fixture's: it is sent again until the summon is taken.
	for (let i = 0; i < 20; i++) {
		await s.bridge.send('catalog_snapshot', 'server', { refreshedAtEpochMs: Date.now(), models: fixtureCatalogCodexModels().map(model => ({ provider: 'codex', model, id: model, displayName: 'Scripted play', reasoningEfforts: ['low'], serviceTiers: ['default'] })) });
		const said = await s.command(`execute positioned 0 0 0 positioned over motion_blocking_no_leaves run mineagen summon ${defaultModel('codex')} low ${AGENT}`);
		log('script', 'summon', { said });
		if (!/MODEL_CATALOG|UNSUPPORTED_MODEL/.test(said)) break;
		await sleep(1000);
	}
	const e = await registered; s.record = { ...(e.payload.record ?? e.payload), agentId: e.agentId };
	const started = s.inbox.wait('goal_control', event => event.payload.operation === 'start', 60_000);
	await s.command(`mineagen start ${AGENT} Beat the game.`); s.record.goalRevision = (await started).payload.goalRevision;
	await until(() => planner.latest, 60_000, 'the first turn');
	for (const [i, [name, play]] of cases.entries()) {
		const row = { name: OFF ? `${name}-off` : name, startedAt: Date.now(), modelCalls: 0 };
		rows.push(row);
		try { await play(row, 300 * i + 1000); } catch (error) { row.pass = false; row.error = error.message; }
		row.finishedAt = Date.now();
		console.log(JSON.stringify(row));
	}
} catch (error) { rows.push({ name: 'setup', pass: false, error: error.message }); }
finally {
	planner.finishAll();
	await coordinator?.stop().catch(() => {});
	await s?.stop().catch(error => console.error(`server stop: ${error.message}`));
	const summary = await finishRun(rows, { file: path.join(out, 'result.json'), planned: cases.length });
	console.log(summary.status);
	process.exit(process.exitCode ?? 0);
}
