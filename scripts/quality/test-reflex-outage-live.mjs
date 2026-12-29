#!/usr/bin/env node
/**
 * Default reflexes through a coordinator restart (issues 326 and 338), on the production coordinator path: a real
 * dynamic coordinator with its real bridge arms the default rules and one model rule, then stops. While no coordinator
 * is connected the body is dropped into lava; a fresh coordinator then connects, and the body is removed.
 *
 * --long-outage first runs the server past the default rules' one-hour lifetime (a tick sprint in peaceful), then, still
 * with no coordinator, shoves the body toward a drop, sets fire at its feet and brings a creeper to it before the lava.
 *
 *   node scripts/quality/test-reflex-outage-live.mjs --jar MOD_JAR --out FRESH_DIR [--repeats 3] [--long-outage]
 *
 * Needs JAVA_HOME, ARENA_HEADLESS_SERVER_TEMPLATE and SLOT_PORT_BASE. No model calls. Prints one JSON row per repeat.
 */
import { readFile, writeFile, mkdir, readdir } from 'node:fs/promises';
import { createHash } from 'node:crypto';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { parseArgs } from 'node:util';
import { createDynamicCoordinator } from '../../coordinator/src/dynamic-main.mjs';
import { AgentRegistry } from '../../coordinator/src/agent-registry.mjs';
import { PlanningScheduler } from '../../coordinator/src/planning-scheduler.mjs';
import { MultiplexedServerBridge } from '../../coordinator/src/protocol-v2.mjs';
import { ReplayPlanner, idleProvider } from '../../coordinator/src/decision-eval/replay-harness.mjs';
import { normalizeMinecraftToolCall } from '../../coordinator/src/native-minecraft-tools.mjs';
import { defaultModel, fixtureCatalogCodexModels } from '../../coordinator/src/default-models.mjs';
import { boot, raceTimeout, unshownTickRate } from './watch-replay.mjs';
import { requiredDeathCount } from './lib/damage-counter.mjs';
import { finishRun } from './lib/fixture-run.mjs';

const sleep = ms => new Promise(resolve => setTimeout(resolve, ms));
const AGENT = 'Keeper';
const TICK_RATE = unshownTickRate('its outage and lava watches are wall clock');
const MODEL_RULE = { id: 'model-swap', when: { type: 'tool_broke', tool: 'pickaxe' }, do: { type: 'select', tool: 'pickaxe' } };
const FLAT = 'level-type=minecraft:flat\ngenerator-settings={"layers":[{"block":"minecraft:bedrock","height":1},{"block":"minecraft:stone","height":3}],"biome":"minecraft:plains"}\n';

/** The production planner seam with no model: the first turn installs one rule of the model's own, then the turn holds. */
class HoldPlanner extends ReplayPlanner {
	async requestGoalSpec({ request }) { return { requestId: request.requestId, summary: 'Outage fixture', predicate: { type: 'operator_confirmed' } }; }
	requestNativeTurn(request) {
		const done = super.requestNativeTurn(request);
		if (!this.armed) {
			this.armed = true;
			void request.executeTool({ agentId: request.agentId, goalRevision: request.goalRevision, turnId: 'outage', callId: 'outage-0',
				tool: normalizeMinecraftToolCall('reflexes', { reflexes: [MODEL_RULE] }) }).catch(error => { this.error = error; });
		}
		return done;
	}
}

/** One production coordinator on its own bridge connection; the latest reflex status the mod reported to it. */
async function startCoordinator(bridge, connection, label, log) {
	const registry = new AgentRegistry(), planner = new HoldPlanner(registry);
	const seen = { reflexes: [], messages: [] };
	bridge.on('observation', ({ agentId, payload }) => { if (payload?.reflexes) seen.reflexes.push({ agentId, at: Date.now(), ...summary(payload.reflexes) }); });
	bridge.on('message', event => seen.messages.push(event));
	const coordinator = createDynamicCoordinator({ bridge: connection,
		codex: { controlProtocol: 'native_tools', launchProfile: { agentId: 'coordinator', model: defaultModel('codex'), reasoningEffort: 'low', serviceTier: 'default' } } }, {
		bridge, registry, planner, scheduler: new PlanningScheduler(), codexService: idleProvider, memoryDirectory: null,
		traceWriter: { write: (event, fields) => log(label, event, fields) },
	});
	await coordinator.start();
	return { coordinator, bridge, registry, planner, seen };
}

const summary = status => ({ revision: status.revision, rules: status.rules.map(row => row.id), firing: status.firing?.id ?? null });
const number = text => Number(/(-?\d+(?:\.\d+)?)[fdb]?\s*$/.exec(String(text).trim())?.[1]);
async function until(check, ms, label) {
	for (const end = Date.now() + ms; Date.now() < end; await sleep(200)) { const value = await check(); if (value) return value; }
	throw new Error(`timed out: ${label}`);
}

/** Lava pool (y80, z 1..3) beside a stone pad (y80, z -3..0) on a floor at y79, as test-default-reflex-live builds it. */
async function buildLava(command) {
	await command('fill -4 79 -4 4 79 4 minecraft:stone');
	await command('fill -4 80 -4 4 84 4 minecraft:air');
	await command('fill -4 80 -4 4 80 0 minecraft:stone');
	await command('fill -4 80 1 4 80 3 minecraft:lava');
	await command('fill -4 80 4 4 81 4 minecraft:stone');
}

const deaths = (command, baseline) => requiredDeathCount(command, AGENT, { objective: 'deaths', unsetIsZero: true, baseline });

export async function lavaDrop(command, deaths0, wait = sleep) {
	await buildLava(command);
	await command(`effect clear ${AGENT}`);
	await command(`extinguish ${AGENT}`).catch(() => {});
	await command(`effect give ${AGENT} minecraft:instant_health 1 5 true`);
	await command(`effect give ${AGENT} minecraft:saturation 1200 4 true`);
	await wait(500);
	const health0 = number(await command(`data get entity ${AGENT} Health`));
	await command(`tp ${AGENT} 0.5 81.6 2.5 0 10`);
	let lavaPolls = 0, alive = true, out = false;
	for (let i = 0; i < 50; i++) {
		await wait(200);
		if (await deaths(command, deaths0) > deaths0) { alive = false; break; }
		const inLava = /passed/i.test(await command(`execute as ${AGENT} at @s if block ~ ~ ~ minecraft:lava`).catch(() => ''));
		if (inLava) lavaPolls += 1;
		out = !inLava;
	}
	// The deaths objective can miss a fake player's death; health at zero (or unreadable) counts as one.
	const health = alive ? number(await command(`data get entity ${AGENT} Health`).catch(() => '')) : 0;
	if (!(health > 0) || await deaths(command, deaths0) > deaths0) alive = false;
	return { alive, escaped: alive && out, secondsInLava: lavaPolls / 5, healthLost: Math.round((health0 - (health > 0 ? health : 0)) * 10) / 10 };
}

const OUTAGE_TICKS = 3_600_000 / 50 + 1_200;
const gametime = async command => Number(/(\d+)/.exec(await command('time query gametime'))?.[1]);
const entityNumber = async (command, what) => number(await command(`data get entity ${AGENT} ${what}`).catch(() => ''));
async function feet(command) {
	const [x, y, z] = [0, 1, 2].map(async index => entityNumber(command, `Pos[${index}]`));
	return { x: await x, y: await y, z: await z };
}
async function heal(command) {
	await command(`effect clear ${AGENT}`);
	await command(`extinguish ${AGENT}`).catch(() => {});
	await command(`effect give ${AGENT} minecraft:instant_health 1 5 true`);
	await sleep(500);
}
export const outageDeath = async (command, deaths0) => await deaths(command, deaths0) > deaths0 || !((await entityNumber(command, 'Health')) > 0);

/** Past the default rules' lifetime with no coordinator: peaceful and fed, so the wait itself hurts nothing. */
async function outlast(command) {
	await command('difficulty peaceful');
	await command(`effect give ${AGENT} minecraft:saturation 1200 4 true`);
	const start = await gametime(command);
	await command(`tick sprint ${OUTAGE_TICKS}`);
	await until(async () => (await gametime(command).catch(() => 0)) >= start + OUTAGE_TICKS, 900_000, 'the sprint past one hour');
	await sleep(2000);
	await command('difficulty easy');
	return { ticks: (await gametime(command)) - start };
}

/** A shove toward a 30-block drop off a three-wide ledge: a braced body is walked back (the default edge rule). */
async function edgeShove(command, deaths0) {
	await command('fill -8 50 12 8 50 24 minecraft:stone');
	await command('fill -8 51 12 8 84 24 minecraft:air');
	await command('fill -6 80 16 6 80 18 minecraft:stone');
	await heal(command);
	await command(`effect give ${AGENT} minecraft:resistance 30 255 true`);
	for (const yaw of [0, 180, -90]) { await command(`tp ${AGENT} 0.5 81 17.5 ${yaw} 70`); await sleep(700); }
	const start = await feet(command);
	await command('summon minecraft:small_fireball 0.5 81.9 14.5 {Motion:[0.0,0.0,0.6],acceleration_power:0.0}');
	let minY = start.y;
	for (let i = 0; i < 25; i++) { await sleep(200); minY = Math.min(minY, (await feet(command)).y); }
	await command(`effect clear ${AGENT} minecraft:resistance`);
	return { fell: Math.round((start.y - minY) * 10) / 10, offLedge: start.y - minY > 3, alive: !(await outageDeath(command, deaths0)) };
}

/** Fire on netherrack at the feet inside a one-cell cobblestone shelter: it never burns out alone, only a punch ends it. */
async function shelterFire(command, deaths0) {
	await command('fill -3 79 27 3 79 33 minecraft:stone');
	await command('fill -3 80 27 3 84 33 minecraft:air');
	await command('fill -3 80 27 3 80 33 minecraft:stone');
	await command('setblock 0 80 30 minecraft:netherrack');
	await heal(command);
	await command(`tp ${AGENT} 0.5 81 30.5 -90 30`); await sleep(700);
	await command('fill -1 81 29 1 82 31 minecraft:cobblestone hollow');
	await command('fill -1 83 29 1 83 31 minecraft:cobblestone');
	await command('setblock 1 82 30 minecraft:air');
	for (const yaw of [-90, 0, 90, 180]) { await command(`tp ${AGENT} 0.5 81 30.5 ${yaw} 60`); await sleep(400); }
	const health0 = await entityNumber(command, 'Health');
	await command('setblock 0 81 30 minecraft:fire');
	let fireOutS = null;
	for (let i = 0; i < 25 && fireOutS === null; i++) {
		await sleep(200);
		if (!/passed/i.test(await command('execute if block 0 81 30 minecraft:fire').catch(() => 'passed'))) fireOutS = (i + 1) / 5;
	}
	const health = await entityNumber(command, 'Health');
	await command('setblock 0 81 30 minecraft:air');
	await command('fill -1 81 29 1 83 31 minecraft:air');
	return { fireOut: fireOutS !== null, fireOutS, healthLost: Math.round((health0 - (health > 0 ? health : 0)) * 10) / 10, alive: !(await outageDeath(command, deaths0)) };
}

/** A creeper walks up to the body on an open floor and lights its fuse; vanilla cancels the fuse past 7 blocks. */
async function creeper(command, deaths0) {
	await command('fill -24 79 -40 24 79 -8 minecraft:stone');
	await command('fill -24 80 -40 24 86 -8 minecraft:air');
	await heal(command);
	await command(`tp ${AGENT} 0.5 80 -24.5 0 0`); await sleep(700);
	const health0 = await entityNumber(command, 'Health'), start = await feet(command);
	await command('summon minecraft:creeper 0.5 80 -18.5 {PersistenceRequired:1b}');
	let exploded = false, alive = true, far = 0;
	for (let i = 0; i < 60 && !exploded; i++) {
		await sleep(250);
		if (await outageDeath(command, deaths0)) { alive = false; break; }
		const at = await feet(command);
		far = Math.max(far, Math.hypot(at.x - start.x, at.z - start.z));
		exploded = !/passed/i.test(await command('execute if entity @e[type=minecraft:creeper]').catch(() => 'passed'));
	}
	await command('kill @e[type=minecraft:creeper]').catch(() => {});
	const health = alive ? await entityNumber(command, 'Health') : 0;
	return { exploded, alive: alive && health > 0, movedAway: Math.round(far * 10) / 10, healthLost: Math.round((health0 - (health > 0 ? health : 0)) * 10) / 10 };
}

async function repeat(dir, jar, port, longOutage = false) {
	const row = { startedAt: Date.now() };
	const trace = [];
	const log = (actor, event, fields) => trace.push({ actor, event, at: Date.now(), ...fields });
	let s, first, second;
	try {
		s = await boot(dir, { jar, template: process.env.ARENA_HEADLESS_SERVER_TEMPLATE, port, seed: '20261206', extraProperties: FLAT, tickRate: TICK_RATE, handleGoalSpec: false, followRevision: false,
			onBridge: async (session, connection) => { first = await startCoordinator(session.bridge, connection, 'coordinator-1', log); } });
		const command = text => s.command(text);
		// The pad's chunk is loaded before it is built, so the body lands on it rather than falling to the flat floor.
		await command(longOutage ? 'forceload add -48 -48 47 47' : 'forceload add -16 -16 15 15');
		await until(async () => /passed/i.test(await command('execute if loaded 0 80 0').catch(() => '')), 30000, 'pad chunk loaded');
		await command('fill -4 79 -4 4 79 4 minecraft:stone');
		await command('fill -4 80 -4 4 80 0 minecraft:stone');
		const registered = s.inbox.wait('agent_registered', () => true, 45000);
		// The catalog the fixture sends lands a few ticks after the bridge is ready.
		for (let i = 0; i < 60; i++) {
			row.summon = await command(`execute positioned 0.5 81 -1.5 run mineagen summon ${defaultModel('codex')} low ${AGENT}`);
			if (!/MODEL_CATALOG_UNAVAILABLE/.test(row.summon)) break;
			await sleep(500);
		}
		const agentId = (await registered).agentId;
		await command(`gamemode survival ${AGENT}`);
		await command(`mineagen start ${AGENT} Survive.`);
		// The coordinator arms the defaults on a live sample and the planner adds its own rule.
		const armed = await until(() => first.seen.reflexes.findLast(r => r.agentId === agentId && r.rules.includes(MODEL_RULE.id) && r.rules.some(id => id.startsWith('default-'))), 60000, 'defaults and the model rule armed');
		row.before = { revision: armed.revision, rules: armed.rules.length, model: armed.rules.includes(MODEL_RULE.id) };

		// The coordinator goes away as a crash does: the connection closes before it can say anything.
		// One baseline covers the entire outage, including a death and respawn between hazards.
		row.deathsBeforeOutage = await deaths(command);
		first.bridge.stop();
		await first.coordinator.stop().catch(() => {});
		await sleep(3000);
		if (longOutage) {
			// Each hazard runs only while the body lives: a death ends the outage cases there.
			row.long = { wait: await outlast(command) };
			for (const [name, hazard] of [['edge', edgeShove], ['fire', shelterFire], ['creeper', creeper]]) {
				row.long[name] = await hazard(command, row.deathsBeforeOutage);
				if (!row.long[name].alive) break;
			}
			// A creeper flee runs its full distance after the blast; the lava drop starts once it has ended. The body then
			// stands on the pad and looks round, as in the short outage: its lava exit is planned over ground it has seen,
			// and a body teleported straight in from another case never saw the pool (dead 3 of 3 that way after any case).
			await sleep(10_000);
			await buildLava(command);
			for (const yaw of [0, 90, 180, -90]) { await command(`tp ${AGENT} 0.5 81 -1.5 ${yaw} 40`); await sleep(500); }
		}
		if (!longOutage || Object.values(row.long).every(entry => entry.alive !== false)) row.outage = await lavaDrop(command, row.deathsBeforeOutage);
		// Back on the pad for the restart.
		await command(`effect give ${AGENT} minecraft:instant_health 1 5 true`);
		await command(`fill -4 80 1 4 80 3 minecraft:stone`);
		await command(`tp ${AGENT} 0.5 81 -1.5`);

		// A fresh coordinator connects. The first reflex status the mod sends it shows what the body kept.
		const secret = (await readFile(path.join(dir, 'secret.txt'), 'utf8')).trim();
		const bridge = new MultiplexedServerBridge({ port, secret }, {});
		second = await startCoordinator(bridge, { port, secret }, 'coordinator-2', log);
		const ready = new Promise(resolve => bridge.once('ready', resolve));
		bridge.start();
		await raceTimeout(ready, 30000, () => { throw new Error('the new coordinator connection never became ready'); });
		await bridge.send('catalog_snapshot', 'server', { refreshedAtEpochMs: Date.now(), models: fixtureCatalogCodexModels().map(model => ({ provider: 'codex', model, id: model, displayName: 'Provider-free outage fixture', reasoningEfforts: ['low'], serviceTiers: ['default'] })) });
		// The operator resumes the disconnected task, as the chat notice asks.
		for (let i = 0; i < 60; i++) {
			row.resume = await command(`mineagen resume ${AGENT}`);
			if (!/UNAVAILABLE|not loaded/i.test(row.resume)) break;
			await sleep(500);
		}
		const kept = await until(() => second.seen.reflexes.find(r => r.agentId === agentId), 60000, 'a reflex status on the new connection').catch(() => null);
		row.afterRestart = kept ? { revision: kept.revision, rules: kept.rules.length, defaults: kept.rules.filter(id => id.startsWith('default-')).length, model: kept.rules.includes(MODEL_RULE.id), firing: kept.firing } : null;
		await sleep(5000);
		const latest = second.seen.reflexes.findLast(r => r.agentId === agentId);
		row.settled = latest ? { revision: latest.revision, rules: latest.rules.length, firing: latest.firing } : null;

		// Remove the body: its rules go with it, and the server log stays quiet about it.
		const logBefore = (await readFile(path.join(dir, 'server.log'), 'utf8')).length;
		await command(`mineagen remove ${AGENT}`);
		await sleep(5000);
		const tail = (await readFile(path.join(dir, 'server.log'), 'utf8')).slice(logBefore);
		row.afterRemove = { reflexErrorLines: (tail.match(/Reflex tick failed|AGENT_NOT_FOUND/g) ?? []).length, logBytes: tail.length };
	} catch (error) { row.error = error.message; }
	finally {
		await second?.coordinator.stop().catch(() => {});
		second?.bridge.stop();
		await first?.coordinator.stop().catch(() => {});
		if (s) await s.stop().catch(error => { row.stopError = error.message; });
		await writeFile(path.join(dir, 'trace.json'), JSON.stringify(trace.filter(entry => /reflex|disconnect|ready|reconcile/i.test(entry.event)), null, 1));
	}
	row.finishedAt = Date.now();
	row.elapsedS = Math.round((row.finishedAt - row.startedAt) / 1000);
	// The bar: alive and out of the lava with no coordinator, the defaults still there when the next one connects, and a
	// quiet removal.
	if (!row.error) {
		// The long outage adds: fire put out and a fusing creeper survived (the ledge shove is recorded, not judged:
		// an empty-handed knock can lift the body off before any reflex acts).
		const longPass = !longOutage || (row.long?.fire?.fireOut === true && row.long?.creeper?.alive === true);
		row.pass = longPass && row.outage?.alive === true && row.outage.escaped === true && row.afterRestart?.defaults === 16 && row.afterRestart.firing === null
			&& row.afterRemove?.reflexErrorLines === 0;
		if (!row.pass) row.failReason = !longPass ? (row.long?.fire?.fireOut !== true ? 'fire not put out after an hour without a coordinator' : 'did not survive the creeper after an hour without a coordinator')
			: !row.outage?.escaped ? 'not out of the lava during the outage' : row.afterRestart?.defaults !== 16 ? 'defaults not kept through the restart' : 'removal logged reflex errors';
	}
	return row;
}

const HELP = `Usage: test-reflex-outage-live.mjs --jar MOD_JAR --out FRESH_DIR [--repeats N] [--long-outage]
Production coordinator restart with a body in lava while no coordinator is connected. No model calls.
--long-outage: first wait out the default rules' hour, then a ledge shove, fire and a creeper before the lava.
Requires JAVA_HOME, ARENA_HEADLESS_SERVER_TEMPLATE and a slot.sh live reservation (SLOT_PORT_BASE).
Strict: exit 1 = unmet acceptance, exit 2 = invalid evidence.`;
async function main() {
	const { values } = parseArgs({ allowPositionals: true, options: { jar: { type: 'string' }, out: { type: 'string' }, repeats: { type: 'string', default: '1' }, 'long-outage': { type: 'boolean' }, help: { type: 'boolean' } } });
	if (values.help) { console.log(HELP); return; }
	if (!values.jar || !values.out || !process.env.JAVA_HOME || !process.env.ARENA_HEADLESS_SERVER_TEMPLATE || !process.env.SLOT_PORT_BASE)
		throw new Error('Use --help; jar, output, Java, template and live slot are required');
	const out = path.resolve(values.out), jar = path.resolve(values.jar);
	await mkdir(out, { recursive: true });
	if ((await readdir(out)).length) throw new Error('Use a fresh output directory');
	const rows = [];
	for (let index = 0; index < Number(values.repeats); index++) {
		const dir = path.join(out, `r${index + 1}`);
		await mkdir(dir);
		const row = await repeat(dir, jar, Number(process.env.SLOT_PORT_BASE), values['long-outage'] === true);
		console.log(JSON.stringify(row));
		rows.push(row);
	}
	await writeFile(path.join(out, 'jar.json'), JSON.stringify({ jarSha256: createHash('sha256').update(await readFile(jar)).digest('hex') }, null, 2));
	const summary = await finishRun(rows, { file: path.join(out, 'result.json'), planned: Number(values.repeats) });
	console.log(summary.line);
}
if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
	main().catch(error => { console.error(error.message); process.exitCode = 2; });
}
