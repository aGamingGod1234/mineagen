#!/usr/bin/env node
/**
 * Default reflexes through a coordinator restart (issues 326 and 338), on the production coordinator path: a real
 * dynamic coordinator with its real bridge arms the default rules and one model rule, then stops. While no coordinator
 * is connected the body is dropped into lava; a fresh coordinator then connects, and the body is removed.
 *
 *   node scripts/quality/test-reflex-outage-live.mjs --jar MOD_JAR --out FRESH_DIR [--repeats 3]
 *
 * Needs JAVA_HOME, ARENA_HEADLESS_SERVER_TEMPLATE and SLOT_PORT_BASE. No model calls. Prints one JSON row per repeat.
 */
import { readFile, writeFile, mkdir, readdir } from 'node:fs/promises';
import { createHash } from 'node:crypto';
import path from 'node:path';
import { parseArgs } from 'node:util';
import { createDynamicCoordinator } from '../../coordinator/src/dynamic-main.mjs';
import { AgentRegistry } from '../../coordinator/src/agent-registry.mjs';
import { PlanningScheduler } from '../../coordinator/src/planning-scheduler.mjs';
import { MultiplexedServerBridge } from '../../coordinator/src/protocol-v2.mjs';
import { ReplayPlanner, idleProvider } from '../../coordinator/src/decision-eval/replay-harness.mjs';
import { normalizeMinecraftToolCall } from '../../coordinator/src/native-minecraft-tools.mjs';
import { defaultModel, fixtureCatalogCodexModels } from '../../coordinator/src/default-models.mjs';
import { boot, unshownTickRate } from './watch-replay.mjs';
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
				tool: normalizeMinecraftToolCall('runProgram', { reflexes: [MODEL_RULE] }) }).catch(error => { this.error = error; });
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

async function lavaDrop(command) {
	await buildLava(command);
	await command(`effect clear ${AGENT}`);
	await command(`extinguish ${AGENT}`).catch(() => {});
	await command(`effect give ${AGENT} minecraft:instant_health 1 5 true`);
	await command(`effect give ${AGENT} minecraft:saturation 1200 4 true`);
	await sleep(500);
	const deaths0 = number(await command(`scoreboard players get ${AGENT} deaths`)) || 0, health0 = number(await command(`data get entity ${AGENT} Health`));
	await command(`tp ${AGENT} 0.5 81.6 2.5 0 10`);
	let lavaPolls = 0, alive = true, out = false;
	for (let i = 0; i < 50; i++) {
		await sleep(200);
		const deaths = number(await command(`scoreboard players get ${AGENT} deaths`)) || 0;
		if (deaths > deaths0) { alive = false; break; }
		const inLava = /passed/i.test(await command(`execute as ${AGENT} at @s if block ~ ~ ~ minecraft:lava`).catch(() => ''));
		if (inLava) lavaPolls += 1;
		out = !inLava;
	}
	// The deaths objective can miss a fake player's death; health at zero (or unreadable) counts as one.
	const health = alive ? number(await command(`data get entity ${AGENT} Health`).catch(() => '')) : 0;
	if (!(health > 0)) alive = false;
	return { alive, escaped: alive && out, secondsInLava: lavaPolls / 5, healthLost: Math.round((health0 - (health > 0 ? health : 0)) * 10) / 10 };
}

async function repeat(dir, jar, port) {
	const row = { startedAt: Date.now() };
	const trace = [];
	const log = (actor, event, fields) => trace.push({ actor, event, at: Date.now(), ...fields });
	let s, first, second;
	try {
		s = await boot(dir, { jar, template: process.env.ARENA_HEADLESS_SERVER_TEMPLATE, port, seed: '20261206', extraProperties: FLAT, tickRate: TICK_RATE, handleGoalSpec: false, followRevision: false,
			onBridge: async (session, connection) => { first = await startCoordinator(session.bridge, connection, 'coordinator-1', log); } });
		const command = text => s.command(text);
		// The pad's chunk is loaded before it is built, so the body lands on it rather than falling to the flat floor.
		await command('forceload add -16 -16 15 15');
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
		first.bridge.stop();
		await first.coordinator.stop().catch(() => {});
		await sleep(3000);
		row.deathsBeforeOutage = number(await command(`scoreboard players get ${AGENT} deaths`)) || 0;
		row.outage = await lavaDrop(command);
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
		await Promise.race([ready, sleep(30000).then(() => { throw new Error('the new coordinator connection never became ready'); })]);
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
		row.pass = row.outage?.alive === true && row.outage.escaped === true && row.afterRestart?.defaults === 16 && row.afterRestart.firing === null
			&& row.afterRemove?.reflexErrorLines === 0;
		if (!row.pass) row.failReason = !row.outage?.escaped ? 'not out of the lava during the outage' : row.afterRestart?.defaults !== 16 ? 'defaults not kept through the restart' : 'removal logged reflex errors';
	}
	return row;
}

const HELP = `Usage: test-reflex-outage-live.mjs --jar MOD_JAR --out FRESH_DIR [--repeats N]
Production coordinator restart with a body in lava while no coordinator is connected. No model calls.
Requires JAVA_HOME, ARENA_HEADLESS_SERVER_TEMPLATE and a slot.sh live reservation (SLOT_PORT_BASE).
Strict: exit 1 = unmet acceptance, exit 2 = invalid evidence.`;
async function main() {
	const { values } = parseArgs({ allowPositionals: true, options: { jar: { type: 'string' }, out: { type: 'string' }, repeats: { type: 'string', default: '1' }, help: { type: 'boolean' } } });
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
		const row = await repeat(dir, jar, Number(process.env.SLOT_PORT_BASE));
		console.log(JSON.stringify(row));
		rows.push(row);
	}
	await writeFile(path.join(out, 'jar.json'), JSON.stringify({ jarSha256: createHash('sha256').update(await readFile(jar)).digest('hex') }, null, 2));
	const summary = await finishRun(rows, { file: path.join(out, 'result.json'), planned: Number(values.repeats) });
	console.log(summary.line);
}
main().catch(error => { console.error(error.message); process.exitCode = 2; });
