#!/usr/bin/env node
// A free task ("beat the game") given to a bot that is idle, busy, full or dead, on a real server, without an AI:
// node scripts/quality/test-busy-task-live.mjs OUT_DIR [JAR]. Launch under slot.sh live (SLOT_PORT_BASE) with
// ARENA_HEADLESS_SERVER_TEMPLATE and JAVA_HOME set. The fixture stands in for the coordinator: it reads the task, and where
// Minecraft refuses the start it reports what the coordinator of that build reports (OLD=1: an error of the bot, as before).
import { mkdir, readdir } from 'node:fs/promises';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { boot, unshownTickRate } from './watch-replay.mjs';
import { MOD_JAR } from './mod-jar.mjs';
import { finishRun, EDIT_LOOP_HELP, FIXTURE_OUTCOME_HELP } from './lib/fixture-run.mjs';

const USAGE = 'Usage: test-busy-task-live.mjs OUT_DIR [JAR] under slot.sh live with ARENA_HEADLESS_SERVER_TEMPLATE and JAVA_HOME';
if (process.argv.includes('--help')) { console.log(`${USAGE}\n${EDIT_LOOP_HELP}\n${FIXTURE_OUTCOME_HELP}`); process.exit(0); }

const root = fileURLToPath(new URL('../..', import.meta.url)), [outArg, jarArg] = process.argv.slice(2);
const template = process.env.ARENA_HEADLESS_SERVER_TEMPLATE, port = Number(process.env.SLOT_PORT_BASE);
if (!outArg || !template || !port || !process.env.JAVA_HOME) { console.error(USAGE); process.exit(2); }
const out = path.resolve(outArg);
await mkdir(out, { recursive: true });
if ((await readdir(out)).length) throw new Error('Use a fresh output directory');
const AGENT = 'Probe', FREE = 'beat the game', rows = [], startedAt = Date.now();
const planned = process.env.OLD === '1' ? 1 : 4;
const s = await boot(out, { jar: path.resolve(jarArg ?? path.join(root, MOD_JAR)), template, port, world: null, seed: 11, tickRate: unshownTickRate('never played in a 20 vs 60 TPS comparison') });
const none = () => null, soon = (type, match = () => true, ms = 4_000) => s.inbox.wait(type, match, ms).catch(none);
/** Gives the free task and plays the coordinator's part until Minecraft has answered. */
async function give(name, verb, { read, status }) {
	const began = Date.now();
	const asked = soon('goal_spec_request'), said = await s.command(`mineagen ${verb} ${AGENT} ${FREE}`), request = await asked;
	let answer = null;
	if (request) {
		const result = soon('goal_spec_result', (g) => g.payload.requestId === request.payload.requestId);
		await s.bridge.send('goal_spec_proposal', s.record.agentId, { requestId: request.payload.requestId, summary: 'Kill the Ender Dragon.',
			predicate: { type: 'entity_killed_by_agent', entityType: 'minecraft:ender_dragon', afterGoalStart: true } });
		answer = (await result)?.payload ?? null;
		if (process.env.OLD === '1' && answer?.status === 'rejected') {
			await s.bridge.send('agent_error', s.record.agentId, { goalRevision: s.record.goalRevision, code: 'GOAL_SPEC_TRANSLATION_REJECTED', message: 'Minecraft rejected 4 goal translation proposals' });
			await new Promise((done) => setTimeout(done, 500));
		}
	}
	const after = await s.command(`mineagen status ${AGENT}`);
	const faults = [(request !== null) !== read && (read ? 'the task was not read' : 'the player was promised a task the bot cannot take'),
		read && answer?.status !== 'accepted' && `the task was refused: ${answer?.reasonCode}`, !status.test(after) && 'what the bot was doing did not go on'].filter(Boolean);
	rows.push({ name, startedAt: began, finishedAt: Date.now(), pass: faults.length === 0, ...(faults.length ? { failReason: faults.join('; ') } : {}),
		said: said.slice(0, 300), wasRead: request !== null, answer: answer && `${answer.status} ${answer.reasonCode}`, after: after.slice(0, 600) });
	console.log(JSON.stringify(rows.at(-1)));
}
const GOING_ON = /Survive for 1200/i;
try {
	let e = null;
	for (let attempt = 0; attempt < 3 && !e; attempt++) {
		const registered = soon('agent_registered', undefined, 45_000);
		await s.command(`execute positioned 0.5 200 0.5 run mineagen summon gpt-6.1-sol low ${AGENT}`);
		e = await registered;
	}
	if (!e) throw new Error('the bot never came');
	s.record = { ...(e.payload.record ?? e.payload), agentId: e.agentId };
	const ready = () => s.bridge.send('agent_ready', s.record.agentId, { goalRevision: s.record.goalRevision, reconciled: false });
	await ready();
	const started = soon('goal_control', (g) => g.payload.operation === 'start', 20_000);
	await s.command(`mineagen start ${AGENT} Survive for 1200 seconds.`);
	s.record.goalRevision = (await started).payload.goalRevision; await ready();
	await give('busy, start', 'start', { read: false, status: GOING_ON });
	if (process.env.OLD !== '1') {
		await give('busy, queue', 'queue', { read: true, status: GOING_ON });
		for (let i = 0; i < 40; i++) if (/full/.test(await s.command(`mineagen queue ${AGENT} Survive for ${100 + i} seconds.`))) break;
		await give('full list, queue', 'queue', { read: false, status: GOING_ON });
		const dead = soon('goal_control', (g) => g.payload.operation === 'dead', 10_000);
		await s.command(`damage ${AGENT} 1000 minecraft:out_of_world`); await dead;
		await give('dead, start', 'start', { read: false, status: /dead|died/i });
	}
} catch (caught) { rows.push({ name: 'setup', startedAt, finishedAt: Date.now(), error: String(caught?.stack ?? caught) }); console.error(caught); }
finally { await s.stop().catch(none); }
const report = await finishRun(rows, { file: path.join(out, 'result.json'), planned, hits: false });
console.log(report.line);
process.exit(report.exitCode);
