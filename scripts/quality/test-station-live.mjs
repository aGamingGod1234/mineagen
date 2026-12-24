// Provider-free check of the enchant, brew and anvil orders: node scripts/quality/test-station-live.mjs PLAN.json OUT_DIR [JAR]
// PLAN.json: { seeds: [<seed>...], from: [[x, z]...], orders: [{ name, verb: 'enchant'|'brew'|'anvil', target, kit: [[itemId, count]...],
//   level?, wear?: [[slot, itemId]...], station?, pond?: true, want: [[slots, item predicate, count or [least, most]]...], levelAfter?, code?, timeoutMs? }] }.
// One fresh normal server per seed, monsters on, by day. Every order starts anew on open land at each point: its own bag and
// level, the station (when named) on open land about 14 blocks off and a one-block pond about 8 blocks off when asked for.
// No model call. What happened is asked of the game, never read from the order's own answer:
//   done    every `want` is held and the level is levelAfter where one is named (an order meant to be refused: the code it names, and the bag as it was)
//   missed  anything else, and any death
// left: what still lies in a station of the order's kind near the start; it must be nothing. false: SUCCEEDED said, not so.
// A place that cannot be set up is INVALID, never a pass.
// Launch under slot.sh live with ARENA_HEADLESS_SERVER_TEMPLATE, JAVA_HOME, and MINEAGEN_SKILLS_ENCHANT, _BREW or _ANVIL=on for each verb in the plan.
import { readFile, mkdir, readdir, appendFile } from 'node:fs/promises';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { NativeToolRuntime } from '../../coordinator/src/native-tool-runtime.mjs';
import { normalizeMinecraftToolCall } from '../../coordinator/src/native-minecraft-tools.mjs';
import { adaptObservation } from '../../coordinator/src/observation-adapter.mjs';
import { InspectionClient } from '../../coordinator/src/inspection-client.mjs';
import { DEFAULT_REFLEXES } from '../../coordinator/src/reflexes.mjs';
import { gameClockFromObservations } from '../../coordinator/src/game-clock.mjs';
import { boot, unshownTickRate } from './watch-replay.mjs';
import { followGoalRevision, inspectionObserve, respawnBody } from './room-body-link.mjs';
import { damageCounter } from './lib/damage-counter.mjs';
import { finishRun, EDIT_LOOP_HELP, FIXTURE_OUTCOME_HELP } from './lib/fixture-run.mjs';
import { openLand, placeBody } from './lib/place-body.mjs';
import { MOD_JAR } from './mod-jar.mjs';

const root = fileURLToPath(new URL('../..', import.meta.url));
const USAGE = 'Usage: MINEAGEN_SKILLS_<VERB>=on test-station-live.mjs PLAN.json OUT_DIR [JAR] under slot.sh live with ARENA_HEADLESS_SERVER_TEMPLATE and JAVA_HOME';
if (process.argv.includes('--help')) { console.log(`${USAGE}\n${EDIT_LOOP_HELP}\n${FIXTURE_OUTCOME_HELP}`); process.exit(0); }
const [planFile, outArg, jarArg] = process.argv.slice(2);
const template = process.env.ARENA_HEADLESS_SERVER_TEMPLATE, port = Number(process.env.SLOT_PORT_BASE);
if (!planFile || !outArg || !template || !port || !process.env.JAVA_HOME) {
	console.error(USAGE);
	process.exit(2);
}
const plan = JSON.parse(await readFile(planFile, 'utf8'));
const off = [...new Set(plan.orders.map((order) => `MINEAGEN_SKILLS_${order.verb.toUpperCase()}`))].filter((name) => process.env[name] !== 'on');
if (off.length > 0) { console.error(`${off.join(', ')} must be on for this plan\n${USAGE}`); process.exit(2); }
const out = path.resolve(outArg);
await mkdir(out, { recursive: true });
if ((await readdir(out)).length) { console.error('Use a fresh output directory'); process.exit(2); }
const sleep = (ms) => new Promise((done) => setTimeout(done, ms));
const NAME = 'Brewer';
const STATIONS = { enchant: 'enchanting_table', brew: 'brewing_stand', anvil: 'anvil' };
const number = (text) => Number((/(-?\d+(?:\.\d+)?)[fdb]?\s*$/.exec(String(text).trim()) ?? [])[1]);
/** How many the game counts, by `execute if`: 0 when the test fails. */
const counted = async (s, test) => { const text = await s.command(`execute if ${test}`); return /passed/i.test(text) ? number(text) || 1 : 0; };
const rows = [];
const add = async (row) => {
	Object.assign(row, { finishedAt: Date.now() }, row.outcome === 'INVALID' ? {} : { pass: row.outcome === 'done', failReason: row.deaths ? 'the bot died' : `${row.result?.reasonCode ?? ''}: ${row.result?.message ?? ''}` });
	rows.push(row);
	await appendFile(path.join(out, 'rows.jsonl'), `${JSON.stringify(row)}\n`);
};
let current = null;
for (const signal of ['SIGTERM', 'SIGINT']) process.on(signal, () => { void (current?.stop() ?? Promise.resolve()).finally(() => process.exit(130)); });

for (const [seedIndex, seed] of plan.seeds.entries()) {
	const dir = path.join(out, `seed-${seedIndex}`);
	await mkdir(dir, { recursive: true });
	let s = null;
	const todo = plan.from.flatMap((from, index) => plan.orders.map((order) => ({ from, index, order, name: `${seed}-${index}-${order.name}` })));
	try {
		s = current = await boot(dir, { jar: path.resolve(jarArg ?? path.join(root, MOD_JAR)), template, port, world: null, seed: String(seed), spawnMonsters: true, goalTicks: 2_000_000, extraProperties: 'max-tick-time=-1\n', tickRate: unshownTickRate('enchanting, brewing and anvils were never compared at 20 and 60 TPS') });
		await s.command('difficulty normal');
		const agent = await join(s);
		for (const item of todo) {
			try { await play(s, agent, String(seed), item); }
			catch (error) { await add({ name: item.name, seed: String(seed), index: item.index, order: item.order.name, outcome: 'INVALID', error: String(error?.stack ?? error).slice(0, 600) }); }
		}
	} catch (error) {
		for (const item of todo) if (!rows.some((row) => row.name === item.name)) await add({ name: item.name, seed: String(seed), index: item.index, order: item.order.name, outcome: 'INVALID', error: String(error?.stack ?? error).slice(0, 600) });
	} finally { await s?.stop().catch(() => {}); }
}
const planned = plan.seeds.length * plan.from.length * plan.orders.length;
const by = Object.fromEntries(plan.orders.map((order) => { const mine = rows.filter((row) => row.order === order.name); return [order.name, `${mine.filter((row) => row.outcome === 'done').length} of ${mine.filter((row) => row.outcome !== 'INVALID').length}`]; }));
const report = await finishRun(rows, { file: path.join(out, 'result.json'), planned });
console.log(JSON.stringify({ planned, done: rows.filter((row) => row.outcome === 'done').length, missed: rows.filter((row) => row.outcome === 'missed').length, invalid: rows.filter((row) => row.outcome === 'INVALID').length,
	deaths: rows.reduce((n, row) => n + (row.deaths ?? 0), 0), falseDone: rows.filter((row) => row.false).length, leftBehind: rows.filter((row) => row.left).length, by }));
console.log(report.line);
process.exit(report.exitCode);

async function join(s) {
	const registered = s.inbox.wait('agent_registered', () => true, 60_000);
	await s.command('forceload add 0 0');
	// The mod takes boot's model list a tick later, so the first summon is often refused at once: ask again shortly.
	const summon = () => s.command(`execute positioned 0 0 0 positioned over motion_blocking_no_leaves run mineagen summon gpt-6.1-sol low ${NAME}`);
	let reply = await summon();
	for (let n = 0; /MODEL_CATALOG_UNAVAILABLE|not loaded/i.test(reply) && n < 80; n++) { await sleep(250); reply = await summon(); }
	console.log(`summon: ${reply.slice(0, 200)}`);
	const e = await registered;
	const record = { ...(e.payload.record ?? e.payload), agentId: e.agentId, provider: 'codex', model: 'gpt-6.1-sol', reasoningEffort: 'low', serviceTier: 'default' };
	await s.bridge.send('agent_ready', record.agentId, { goalRevision: record.goalRevision, reconciled: false });
	const started = s.inbox.wait('goal_control', (g) => g.agentId === record.agentId && g.payload.operation === 'start', 120_000);
	await s.command(`mineagen start ${NAME} Survive for 36000 seconds.`);
	record.goalRevision = (await started).payload.goalRevision;
	await s.bridge.send('agent_ready', record.agentId, { goalRevision: record.goalRevision, reconciled: false });
	const agent = { record, latest: null, log: [], actions: [], since: 0 };
	const commands = new Map();
	const inspections = new InspectionClient({ send: (type, agentId, payload) => s.bridge.send(type, agentId, payload) });
	s.bridge.on('inspection_result', (message) => { if (message.agentId === record.agentId) inspections.accept(message); });
	const at = () => Math.round((s.clock.now() - agent.since) / 1000);
	agent.runtime = new NativeToolRuntime({
		trace: (event, fields) => { if (event === 'native_obtain_step') agent.log.push(`${at()}s ${fields.text}`); },
		bridge: { send: async (type, agentId, payload) => { if (type === 'action_command') commands.set(payload.actionId, payload.actionType); return s.bridge.send(type, agentId, payload); } },
		requestObservation: inspectionObserve(inspections, record),
		inspectObservation: async (rec, query) => ({ state: 'SUCCEEDED', reasonCode: 'INSPECTED', ...await inspections.request(rec, query) }),
		...(s.clock.rate === 20 ? {} : { clock: gameClockFromObservations({ tickRate: s.clock.rate }) }),
	});
	s.bridge.on('observation', (ev) => {
		if (ev.agentId !== record.agentId || !ev.payload.ready) return;
		agent.latest = ev.payload;
		agent.runtime.updateObservation(record, adaptObservation(ev.payload), { eventSequence: ev.payload.eventSequence });
	});
	followGoalRevision(s.bridge, record);
	s.bridge.on('action_result', (ev) => {
		if (ev.agentId !== record.agentId || !commands.has(ev.payload.actionId)) return;
		if (['SUCCEEDED', 'FAILED', 'CANCELLED', 'TIMED_OUT'].includes(ev.payload.state)) agent.actions.push(`${at()}s ${commands.get(ev.payload.actionId)} ${ev.payload.state} ${ev.payload.reasonCode ?? ''} ${String(ev.payload.message ?? '').slice(0, 160)}`);
		agent.runtime.onActionResult(record, ev.payload);
		s.bridge.send('action_result_ack', record.agentId, { goalRevision: record.goalRevision, actionId: ev.payload.actionId }).catch(() => {});
	});
	await s.bridge.send('reflex_update', record.agentId, { revision: 1, rules: DEFAULT_REFLEXES.map((rule) => ({ ...structuredClone(rule), coordinatorDefault: true })), yield: false });
	return agent;
}

async function play(s, agent, seed, { from: [x, z], index, order, name }) {
	const { record } = agent, area = [x - 48, z - 48, x + 48, z + 48].join(' '), station = STATIONS[order.verb];
	const health = async () => number(await s.command(`data get entity ${NAME} Health`));
	const row = { name, seed, index, order: order.name, startedAt: Date.now() };
	await s.command(`forceload add ${area}`);
	try {
		for (const [cx, cz] of [[x, z], [x - 47, z - 47], [x + 47, z + 47]]) for (let n = 0; !/time is/i.test(await s.command(`execute if loaded ${cx} 0 ${cz} run time query gametime`)); n++) {
			if (n > 1200) throw new Error('the ground never loaded');
			await sleep(100);
		}
		await s.command('time set 1000');
		await s.command('weather clear');
		if (!((await health()) > 0) && !await respawnBody({ command: s.command, health, sleep, send: (...args) => s.bridge.send(...args) }, record, NAME)) throw new Error('the body did not come back after a death');
		/** Puts a block on the ground there, or in its place, and says which cell the game changed. */
		const setOn = async (spot, dy, block) => {
			const text = await s.command(`execute positioned ${spot[0]} 0 ${spot[1]} positioned over motion_blocking_no_leaves run setblock ~ ~${dy} ~ minecraft:${block}`);
			const cell = /changed the block at (-?\d+),? (-?\d+),? (-?\d+)/i.exec(text);
			if (cell === null) throw new Error(`no place for the ${block}: ${text.slice(0, 120)}`);
			return cell.slice(1).join(' ');
		};
		if (order.station) {
			const spot = await openLand(s.command, x + 14, z);
			if (spot === null) throw new Error('no place for the station');
			row.station = await setOn(spot, '', station);
		}
		if (order.pond) {
			const spot = await openLand(s.command, x, z + 8);
			if (spot === null) throw new Error('no place for the pond');
			row.pond = await setOn(spot, -1, 'water');
		}
		row.start = (await placeBody(s.command, NAME, x, z, { settle: () => s.clock.sleep(5_000) })).spot;
		await s.command(`clear ${NAME}`);
		await s.command(`experience set ${NAME} 0 points`);
		await s.command(`experience set ${NAME} ${order.level ?? 0} levels`);
		for (const [item, n] of order.kit) if (!/gave/i.test(await s.command(`give ${NAME} ${item} ${n}`))) throw new Error(`could not give ${item}`);
		for (const [slot, item] of order.wear ?? []) await s.command(`item replace entity ${NAME} armor.${slot} with ${item}`);
		for (let n = 0; n < 100 && (agent.latest?.inventory?.items?.length ?? 0) < order.kit.length + (order.wear?.length ?? 0); n++) await s.clock.sleep(250);
		await s.clock.sleep(1_000);
		const damage = await damageCounter((text) => s.command(text), NAME), before = await damage();
		agent.log.length = 0; agent.actions.length = 0; agent.since = s.clock.now();
		let result;
		try {
			result = await agent.runtime.execute({ agentId: record.agentId, goalRevision: record.goalRevision, turnId: name, callId: name,
				tool: normalizeMinecraftToolCall('do_step', { verb: order.verb, target: { ...order.target, ...(order.timeoutMs ? { timeoutMs: order.timeoutMs } : {}) }, why: 'station check' }) }, record);
		} catch (error) { result = { state: 'ERROR', reasonCode: error?.code ?? 'ERROR', message: String(error?.message ?? error) }; }
		row.seconds = Math.round((s.clock.now() - agent.since) / 1000);
		row.result = { state: result?.state, reasonCode: result?.reasonCode, message: String(result?.message ?? '').slice(0, 700), offers: result?.offers, price: result?.price };
		row.deaths = (await health()) > 0 ? 0 : 1;
		row.damage = (await damage()) - before;
		row.has = [];
		for (const [slots, item, n] of order.want) row.has.push([slots, item, n, await counted(s, `items entity ${NAME} ${slots} ${item}`)]);
		if (order.levelAfter !== undefined) row.level = number((await s.command(`experience query ${NAME} levels`)).replace(/ experience levels?.*$/i, ''));
		const held = (order.levelAfter === undefined || row.level === order.levelAfter) && row.has.every(([, , n, has]) => (Array.isArray(n) ? has >= n[0] && has <= n[1] : has === n));
		// What an open or forgotten station still holds: the stand keeps things, the table drops them when it is shut.
		if (row.station && station === 'brewing_stand') { const text = await s.command(`data get block ${row.station} Items`); row.left = /\{/.test(text) ? text.slice(0, 300) : null; }
		row.outcome = !row.deaths && held && !row.left && (order.code === undefined ? result?.state === 'SUCCEEDED' : result?.reasonCode === order.code) ? 'done' : 'missed';
		row.false = result?.state === 'SUCCEEDED' && !held;
		row.log = [...agent.log]; row.actions = [...agent.actions];
		console.log(`[${name}] ${row.outcome} ${result?.state} ${result?.reasonCode} ${row.seconds}s has=${row.has.map(([, , n, has]) => `${has}/${Array.isArray(n) ? n.join('-') : n}`).join(' ')} damage=${row.damage}${order.levelAfter === undefined ? '' : ` level=${row.level}/${order.levelAfter}`}${row.left ? ` LEFT ${row.left}` : ''} ${row.outcome === 'done' ? '' : row.result.message}`);
		await add(row);
		if (row.station) await s.command(`setblock ${row.station} minecraft:air`);
		if (row.pond) await s.command(`setblock ${row.pond} minecraft:dirt`);
		await s.command(`kill @e[type=item,x=${x},z=${z},distance=..200]`);
	} finally { await s.command(`forceload remove ${area}`); }
}
