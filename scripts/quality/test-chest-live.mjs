// Provider-free chest check: node scripts/quality/test-chest-live.mjs PLAN.json OUT_DIR [JAR]
// PLAN.json: { seeds: [<seed>...], at: [[x, z]...] }.
// One fresh normal server per seed, monsters off: this asks whether the hands do the job, not how a fight goes. Near every
// point two chests are put on open land and one inside a village house of the game's own, each at a spot found by rule, not
// picked. Then the body gets seven orders, one after another, as do_step chest. No model call.
//   put        three named things, one of them an exact count
//   spare      "put your things away": all but tools, armour, food, torches and one building stack
//   fetch      an exact count out of the farther chest, which it has never opened
//   again      the rest of that, from what it remembers
//   house-put  into the chest inside the house, its place named
//   house-take out of it again
//   tidy       a chest filled with loose part stacks
// The server is asked what the chests and the bag hold before and after: an order passes when exactly the asked things moved
// and nothing was gained or lost over all of them together. Launch under slot.sh live with ARENA_HEADLESS_SERVER_TEMPLATE,
// JAVA_HOME and MINEAGEN_PLAYERS_CHESTS=on.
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
import { followGoalRevision, inspectionObserve } from './room-body-link.mjs';
import { finishRun, EDIT_LOOP_HELP, FIXTURE_OUTCOME_HELP } from './lib/fixture-run.mjs';
import { openLand, placeBody } from './lib/place-body.mjs';
import { isTidy, itemsIn, judge, together } from './lib/chest-scenes.mjs';
import { MOD_JAR } from './mod-jar.mjs';

const root = fileURLToPath(new URL('../..', import.meta.url));
const USAGE = 'Usage: MINEAGEN_PLAYERS_CHESTS=on test-chest-live.mjs PLAN.json OUT_DIR [JAR] under slot.sh live with ARENA_HEADLESS_SERVER_TEMPLATE and JAVA_HOME';
if (process.argv.includes('--help')) { console.log(`${USAGE}\n${EDIT_LOOP_HELP}\n${FIXTURE_OUTCOME_HELP}`); process.exit(0); }
const [planFile, outArg, jarArg] = process.argv.slice(2);
const template = process.env.ARENA_HEADLESS_SERVER_TEMPLATE, port = Number(process.env.SLOT_PORT_BASE);
if (!planFile || !outArg || !template || !port || !process.env.JAVA_HOME || process.env.MINEAGEN_PLAYERS_CHESTS !== 'on') { console.error(USAGE); process.exit(2); }
const plan = JSON.parse(await readFile(planFile, 'utf8'));
const out = path.resolve(outArg);
await mkdir(out, { recursive: true });
if ((await readdir(out)).length) { console.error('Use a fresh output directory'); process.exit(2); }
const sleep = (ms) => new Promise((done) => setTimeout(done, ms));
const NAME = 'Keeper';
const HOUSES = ['plains/houses/plains_small_house_1', 'plains/houses/plains_medium_house_1', 'savanna/houses/savanna_small_house_1', 'snowy/houses/snowy_small_house_1', 'taiga/houses/taiga_small_house_1', 'desert/houses/desert_small_house_1'];
const BAG = [['stone_pickaxe', 1], ['bread', 5], ['cobblestone', 64], ['cobblestone', 50], ['raw_iron', 23], ['oak_log', 40], ['torch', 12], ['diorite', 31]];
const MESSY = [[2, 'oak_log', 10], [5, 'cobblestone', 50], [6, 'birch_log', 5], [11, 'cobblestone', 50], [12, 'oak_log', 60], [20, 'iron_ingot', 3], [26, 'iron_ingot', 9]];
const ORDERS = ['put', 'spare', 'fetch', 'again', 'house-put', 'house-take', 'tidy'];
const rows = [];
const add = async (row) => { rows.push(row); await appendFile(path.join(out, 'rows.jsonl'), `${JSON.stringify(row)}\n`); console.log(`${row.name}: ${row.pass ? 'done' : row.error ? `INVALID ${row.error.slice(0, 160)}` : `NOT done, ${row.failReason}`} ${row.result?.reasonCode ?? ''} ${row.seconds ?? ''}s`); };
let current = null;
for (const signal of ['SIGTERM', 'SIGINT']) process.on(signal, () => { void (current?.stop() ?? Promise.resolve()).finally(() => process.exit(130)); });

for (const [seedIndex, seed] of plan.seeds.entries()) {
	const dir = path.join(out, `seed-${seedIndex}`);
	await mkdir(dir, { recursive: true });
	let s = null;
	const missing = (index) => ORDERS.filter((order) => !rows.some((row) => row.name === `${seed}-${index}-${order}`));
	try {
		s = current = await boot(dir, { jar: path.resolve(jarArg ?? path.join(root, MOD_JAR)), template, port, world: null, seed: String(seed), spawnMonsters: false, goalTicks: 2_000_000, extraProperties: 'max-tick-time=-1\n', tickRate: unshownTickRate('chests were never compared at 20 and 60 TPS') });
		await s.normalRate();
		await s.command('difficulty peaceful');
		const agent = await join(s);
		for (const [index, at] of plan.at.entries()) {
			try { await playPlace(s, agent, String(seed), index, at); }
			catch (error) { for (const order of missing(index)) await add({ name: `${seed}-${index}-${order}`, order, error: String(error?.stack ?? error).slice(0, 600) }); }
		}
	} catch (error) {
		for (const index of plan.at.keys()) for (const order of missing(index)) await add({ name: `${seed}-${index}-${order}`, order, error: String(error?.stack ?? error).slice(0, 600) });
	} finally { await s?.stop().catch(() => {}); }
}
const report = await finishRun(rows, { file: path.join(out, 'result.json'), planned: plan.seeds.length * plan.at.length * ORDERS.length });
console.log(JSON.stringify(Object.fromEntries(ORDERS.map((order) => [order, `${rows.filter((row) => row.order === order && row.pass).length}/${rows.filter((row) => row.order === order && !row.error).length}`]))));
console.log(report.line);
process.exit(report.exitCode);

async function join(s) {
	const registered = s.inbox.wait('agent_registered', () => true, 60_000);
	await s.command('forceload add 0 0');
	const summon = () => s.command(`execute positioned 0 0 0 positioned over motion_blocking_no_leaves run mineagen summon gpt-6.1-sol low ${NAME}`);
	// The mod takes boot's model list a tick later, so the first summon is often refused at once: ask again shortly.
	let reply = await summon();
	for (let n = 0; /MODEL_CATALOG_UNAVAILABLE|not loaded/i.test(reply) && n < 80; n++) { await sleep(250); reply = await summon(); }
	const e = await registered;
	const record = { ...(e.payload.record ?? e.payload), agentId: e.agentId, provider: 'codex', model: 'gpt-6.1-sol', reasoningEffort: 'low', serviceTier: 'default' };
	await s.bridge.send('agent_ready', record.agentId, { goalRevision: record.goalRevision, reconciled: false });
	const started = s.inbox.wait('goal_control', (g) => g.agentId === record.agentId && g.payload.operation === 'start', 120_000);
	await s.command(`mineagen start ${NAME} Survive for 36000 seconds.`);
	record.goalRevision = (await started).payload.goalRevision;
	await s.bridge.send('agent_ready', record.agentId, { goalRevision: record.goalRevision, reconciled: false });
	const agent = { record, latest: null, log: [], actions: [] };
	const commands = new Map();
	const inspections = new InspectionClient({ send: (type, agentId, payload) => s.bridge.send(type, agentId, payload) });
	s.bridge.on('inspection_result', (message) => { if (message.agentId === record.agentId) inspections.accept(message); });
	agent.runtime = new NativeToolRuntime({
		trace: (event, fields) => { if (event === 'native_obtain_step') agent.log.push(fields.text); },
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
		if (['SUCCEEDED', 'FAILED', 'CANCELLED', 'TIMED_OUT'].includes(ev.payload.state)) agent.actions.push(`${commands.get(ev.payload.actionId)} ${ev.payload.state} ${ev.payload.reasonCode ?? ''} ${String(ev.payload.message ?? '').slice(0, 160)}`);
		agent.runtime.onActionResult(record, ev.payload);
		s.bridge.send('action_result_ack', record.agentId, { goalRevision: record.goalRevision, actionId: ev.payload.actionId }).catch(() => {});
	});
	await s.bridge.send('reflex_update', record.agentId, { revision: 1, rules: DEFAULT_REFLEXES.map((rule) => ({ ...structuredClone(rule), coordinatorDefault: true })), yield: false });
	return agent;
}

const yes = async (s, test) => /passed/i.test(await s.command(`execute if ${test}`));
/** The height of the open ground of a column: the first free block over it. */
async function groundAt(s, x, z) {
	await s.command(`execute positioned ${x}.5 0 ${z}.5 positioned over motion_blocking_no_leaves run summon marker ~ ~ ~ {Tags:["chest_ground"]}`);
	const y = Number(/(-?\d+(?:\.\d+)?)d/.exec(await s.command('data get entity @e[type=marker,tag=chest_ground,limit=1] Pos[1]'))?.[1]);
	await s.command('kill @e[type=marker,tag=chest_ground]');
	if (!Number.isFinite(y)) throw new Error(`no ground at ${x}, ${z}`);
	return Math.round(y);
}

/** Two chests on open land, 6 and 14 blocks off, and one in a house: beside a wall, on a floor, under a roof, with room to stand before it. */
async function build(s, index, [cx, cz]) {
	await s.command(`forceload add ${cx - 48} ${cz - 48} ${cx + 48} ${cz + 48}`);
	for (const [x, z] of [[cx, cz], [cx - 48, cz - 48], [cx + 48, cz + 48]]) for (let wait = 0; !await yes(s, `loaded ${x} 0 ${z}`); wait++) { if (wait > 1200) throw new Error('the place never loaded'); await sleep(100); }
	const chests = [];
	for (const [dx, dz] of [[6, 2], [-9, 11]]) {
		const spot = await openLand(s.command, cx + dx, cz + dz);
		if (spot === null) throw new Error('no open land for a chest');
		const chest = [spot[0], await groundAt(s, ...spot), spot[1]];
		await s.command(`setblock ${chest.join(' ')} chest`);
		chests.push(chest);
	}
	const land = await openLand(s.command, cx + 20, cz - 20);
	if (land === null) throw new Error('no open land for the house');
	const base = [land[0], await groundAt(s, ...land) - 1, land[1]], name = HOUSES[index % HOUSES.length];
	const [bx, by, bz] = base;
	// Level ground for it, as a village has: a house half in a hill has no door to go through.
	await s.command(`fill ${bx - 4} ${by - 2} ${bz - 4} ${bx + 14} ${by} ${bz + 14} dirt`);
	await s.command(`fill ${bx - 4} ${by + 1} ${bz - 4} ${bx + 14} ${by + 12} ${bz + 14} air`);
	const placed = await s.command(`place template minecraft:village/${name} ${bx} ${by} ${bz}`);
	if (!/loaded|placed/i.test(placed)) throw new Error(`house ${name}: ${placed}`);
	let inside = null;
	for (let y = by + 1; y <= by + 2 && inside === null; y++) for (let x = bx + 1; x <= bx + 9 && inside === null; x++) for (let z = bz + 1; z <= bz + 9 && inside === null; z++) {
		if (!await yes(s, `block ${x} ${y} ${z} air if block ${x} ${y + 1} ${z} air unless block ${x} ${y - 1} ${z} air`)) continue;
		if (await groundAt(s, x, z) <= y + 1) continue;
		const free = [], walls = [];
		for (const [dx, dz] of [[1, 0], [-1, 0], [0, 1], [0, -1]]) (await yes(s, `block ${x + dx} ${y} ${z + dz} air if block ${x + dx} ${y + 1} ${z + dz} air`) ? free : walls).push([dx, dz]);
		if (walls.length >= 1 && free.length >= 2) inside = [x, y, z];
	}
	if (inside === null) throw new Error(`no spot for a chest in ${name}`);
	await s.command(`setblock ${inside.join(' ')} chest`);
	chests.push(inside);
	return { chests, house: name };
}

async function playPlace(s, agent, seed, index, at) {
	const { record } = agent;
	const { chests, house } = await build(s, index, at);
	const [near, far, home] = chests;
	const holds = async (chest) => itemsIn(await s.command(`data get block ${chest.join(' ')} Items`));
	const bag = async () => itemsIn(await s.command(`data get entity ${NAME} Inventory`));
	const all = async () => together(...await Promise.all(chests.map(holds)));
	const fill = async (chest, list) => { for (const [slot, id, n] of list) await s.command(`item replace block ${chest.join(' ')} container.${slot} with minecraft:${id} ${n}`); };
	const chestAt = ([x, y, z]) => ({ x, y, z });
	const kit = async () => {
		await s.command(`clear ${NAME}`);
		for (const [slot, [id, n]] of BAG.entries()) await s.command(`item replace entity ${NAME} container.${slot} with minecraft:${id} ${n}`);
		await s.clock.sleep(1_000);
	};
	const targets = {
		put: [{ do: 'put', items: ['raw_iron', 'log', 'cobblestone*70'], at: chestAt(near) }, (had) => together(had, { raw_iron: 23, oak_log: 40, cobblestone: 70 })],
		spare: [{ do: 'put' }, (had) => together(had, { raw_iron: 23, oak_log: 40, diorite: 31, cobblestone: 50 })],
		fetch: [{ do: 'take', items: ['iron_ingot*20'] }, (had) => together(had, { iron_ingot: -20 })],
		again: [{ do: 'take', items: ['iron_ingot'] }, (had) => ({ ...had, iron_ingot: 0 })],
		'house-put': [{ do: 'put', items: ['bread', 'diorite'], at: chestAt(home) }, (had) => together(had, { bread: 5, diorite: 31 })],
		'house-take': [{ do: 'take', at: chestAt(home) }, (had) => together(had, { bread: -5, diorite: -31 })],
		tidy: [{ do: 'tidy', at: chestAt(far) }, (had) => had],
	};
	for (const order of ORDERS) {
		const row = { name: `${seed}-${index}-${order}`, seed, index, order, house, chests, startedAt: Date.now() };
		try {
			await s.command('time set 1000');
			await s.command('weather clear');
			if (['put', 'fetch', 'house-put', 'tidy'].includes(order)) row.start = (await placeBody(s.command, NAME, ...at, { settle: () => s.clock.sleep(3_000) })).spot;
			if (['put', 'spare', 'house-put'].includes(order)) await kit();
			if (order === 'fetch') await fill(far, [[4, 'iron_ingot', 45], [9, 'coal', 7]]);
			if (order === 'tidy') { await s.command(`data modify block ${far.join(' ')} Items set value []`); await fill(far, MESSY); }
			const chestsBefore = await all(), bagBefore = await bag();
			agent.log.length = 0; agent.actions.length = 0;
			const since = s.clock.now(), [target, wanted] = targets[order];
			let result;
			try {
				result = await agent.runtime.execute({ agentId: record.agentId, goalRevision: record.goalRevision, turnId: row.name, callId: row.name, tool: normalizeMinecraftToolCall('do_step', { verb: 'chest', target, why: 'home' }) }, record);
			} catch (error) { result = { state: 'ERROR', reasonCode: error?.code ?? 'ERROR', message: String(error?.message ?? error) }; }
			row.seconds = Math.round((s.clock.now() - since) / 1000);
			row.result = { state: result?.state, reasonCode: result?.reasonCode, message: String(result?.message ?? '').slice(0, 700), moved: result?.moved };
			const verdict = judge({ want: wanted(chestsBefore), chestsBefore, bagBefore, chestsAfter: await all(), bagAfter: await bag() });
			if (verdict.pass && order === 'tidy' && !isTidy(await s.command(`data get block ${far.join(' ')} Items`))) Object.assign(verdict, { pass: false, why: 'the chest is not tidy' });
			if (verdict.pass && result?.state !== 'SUCCEEDED') Object.assign(verdict, { pass: false, why: `it was done but the answer says ${result?.state} ${result?.reasonCode}` });
			Object.assign(row, { pass: verdict.pass, ...(verdict.pass ? {} : { failReason: `${verdict.why}. ${row.result.message}`, falseDone: result?.state === 'SUCCEEDED' }), lost: verdict.lost === true });
		} catch (error) { row.error = String(error?.stack ?? error).slice(0, 600); }
		Object.assign(row, { finishedAt: Date.now(), log: [...agent.log], actions: [...agent.actions] });
		await add(row);
	}
	const [cx, cz] = at;
	await s.command(`forceload remove ${cx - 48} ${cz - 48} ${cx + 48} ${cz + 48}`);
}
