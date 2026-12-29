#!/usr/bin/env node
// Player orders through the real coordinator and Minecraft bridge. Only the model's answers are scripted.
// node scripts/quality/test-busy-task-live.mjs OUT_DIR [JAR] under slot.sh live.
import { mkdir, readdir, readFile } from 'node:fs/promises';
import path from 'node:path';
import { setTimeout as sleep } from 'node:timers/promises';
import { fileURLToPath } from 'node:url';
import { AgentRegistry } from '../../coordinator/src/agent-registry.mjs';
import { ReplayPlanner, idleProvider } from '../../coordinator/src/decision-eval/replay-harness.mjs';
import { defaultModel } from '../../coordinator/src/default-models.mjs';
import { createDynamicCoordinator } from '../../coordinator/src/dynamic-main.mjs';
import { PlanningScheduler } from '../../coordinator/src/planning-scheduler.mjs';
import { boot, surviveTicks, unshownTickRate } from './watch-replay.mjs';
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

const AGENT = 'Probe', FREE = 'beat the game', CURRENT = 'Survive for 1200 seconds.';
const rows = [], requests = [], results = [], proposals = [], notices = [], failures = [];
let s, connection, coordinator, registry, agentId, reject = false;

function audit(_direction, { type, payload }) {
	if (type === 'goal_spec_request') requests.push(payload.requestId);
	if (type === 'goal_spec_result') results.push(payload);
	if (type === 'goal_spec_proposal') proposals.push(payload.requestId);
	if (type === 'agent_notice' && payload.code === 'TASK_NOT_READ') notices.push(payload.requestId);
	if (type === 'agent_error') failures.push(payload.code);
}

class TaskPlanner extends ReplayPlanner {
	async requestGoalSpec({ request }) {
		const ticks = surviveTicks(request.originalRequest);
		if (ticks !== null) return { requestId: request.requestId, summary: request.originalRequest, predicate: { type: 'survive_duration', ticks } };
		// Surviving a minute does not prove the dragon died. Minecraft must reject each such proposal.
		return reject ? { requestId: request.requestId, summary: 'Survive a minute.', predicate: { type: 'survive_duration', ticks: 1200 } }
			: { requestId: request.requestId, summary: 'Kill the Ender Dragon.',
				predicate: { type: 'entity_killed_by_agent', entityType: 'minecraft:ender_dragon', afterGoalStart: true } };
	}
}

async function connect(bridge) {
	registry = new AgentRegistry();
	coordinator = createDynamicCoordinator({ bridge: connection,
		codex: { controlProtocol: 'native_tools', launchProfile: { agentId: 'coordinator', model: defaultModel('codex'), reasoningEffort: 'low', serviceTier: 'default' } } }, {
		bridge, registry, planner: new TaskPlanner(registry), scheduler: new PlanningScheduler(), codexService: idleProvider, memoryDirectory: null,
	});
	await coordinator.start();
}

async function until(condition, label, ms = 20_000) {
	for (const deadline = Date.now() + ms; Date.now() < deadline; await sleep(100)) if (await condition()) return;
	throw new Error(`Missing evidence: ${label}`);
}

const current = () => registry.get(agentId);
const working = () => ['STARTING', 'PLANNING', 'ACTING'].includes(current()?.state) && current().currentGoal === CURRENT;
const serverLog = () => readFile(path.join(out, 'server.log'), 'utf8');
function finish(name, startedAt, pass, evidence) {
	rows.push({ name, startedAt, finishedAt: Date.now(), pass, ...evidence });
	console.log(JSON.stringify(rows.at(-1)));
}

async function refuseTranslation(verb) {
	const startedAt = Date.now(), before = current(), logStart = (await serverLog()).length;
	const count = requests.length, errors = failures.length;
	reject = true;
	const said = await s.command(`mineagen ${verb} ${AGENT} ${FREE}`);
	await until(() => requests.length > count, 'translation request');
	const requestId = requests[count];
	// Wait until the server has handled the notice before closing the connection. Count only correlated wire messages.
	await until(async () => (await serverLog()).slice(logStart).includes('TASK_NOT_READ:'), 'Minecraft received a terminal task notice');
	reject = false;
	const answers = results.filter(result => result.requestId === requestId);
	const attempts = proposals.filter(id => id === requestId).length;
	const refusals = notices.filter(id => id === requestId).length;
	const unchanged = current().goalRevision === before.goalRevision && current().queue.length === before.queue.length &&
		(verb === 'start' ? current().state === 'IDLE' : working() && failures.length === errors);
	finish(`${before.state}, rejected ${verb}`, startedAt, unchanged && attempts === 4 && answers.length === 4 &&
		answers.every(answer => answer.status === 'rejected' && answer.reasonCode === 'GOAL_TRANSLATION_CONSTRAINT_MISMATCH')
		&& refusals === 1, { said, requestId, attempts, answers, refusals, unchanged });
	return requestId;
}

async function refusedBeforeReading(name, verb, expected) {
	const startedAt = Date.now(), count = requests.length, revision = current().goalRevision;
	const said = await s.command(`mineagen ${verb} ${AGENT} ${FREE}`);
	await sleep(500);
	const after = await s.command(`mineagen status ${AGENT}`);
	const unchanged = current().goalRevision === revision && (name === 'dead' ? current().state === 'DEAD' : working());
	finish(name, startedAt, expected.test(said) && requests.length === count && unchanged, { said, after, unchanged });
}

try {
	s = await boot(out, { jar: path.resolve(jarArg ?? path.join(root, MOD_JAR)), template, port, seed: 11,
		tickRate: unshownTickRate('player orders use wall time'), handleGoalSpec: false, followRevision: false,
		bridgeAudit: audit, onBridge: async (session, options) => { connection = options; await connect(session.bridge); } });
	await s.commands(['difficulty peaceful', 'forceload add 0 0']);
	await until(async () => /passed/i.test(await s.command('execute if loaded 0 200 0')), 'spawn chunk');
	await s.command('fill 0 199 0 5 199 5 minecraft:stone');
	const registered = s.inbox.wait('agent_registered', () => true, 45_000);
	await until(async () => !/MODEL_CATALOG_UNAVAILABLE/.test(await s.command(`execute positioned 2.5 200 2.5 run mineagen summon ${defaultModel('codex')} low ${AGENT}`)), 'catalog');
	agentId = (await registered).agentId;
	await until(() => current()?.state === 'IDLE', 'idle bot');

	// An idle bot keeps its revision on disconnect. Start a fresh coordinator so its cache cannot hide a saved draft.
	const refused = await refuseTranslation('start');
	const startedAt = Date.now(), revision = current().goalRevision;
	await coordinator.stop();
	const ready = s.inbox.wait('ready');
	await connect(s.bridge);
	await ready;
	await until(() => current()?.state === 'IDLE', 'idle bot after reconnect');
	const sameRevision = current().goalRevision === revision;
	await s.command(`mineagen start ${AGENT} ${CURRENT}`);
	await until(working, 'original survival order');
	const replays = requests.filter(id => id === refused).length - 1;
	finish('fresh coordinator', startedAt, sameRevision && replays === 0, { sameRevision, replays });

	await refusedBeforeReading('busy', 'start', /busy|INVALID_TRANSITION/i);
	await refuseTranslation('queue');
	const began = Date.now(), count = requests.length;
	const said = await s.command(`mineagen queue ${AGENT} ${FREE}`);
	await until(() => requests.length > count && results.some(result => result.requestId === requests[count]), 'queue result');
	const answers = results.filter(result => result.requestId === requests[count]);
	finish('busy, valid queue', began, proposals.filter(id => id === requests[count]).length === 1 &&
		answers.length === 1 && answers[0].status === 'accepted' && working()
		&& current().queue.length === 1, { said, answers, queued: current().queue.length });
	for (let i = 0; i < 40; i++) {
		const queued = current().queue.length;
		if (/full/i.test(await s.command(`mineagen queue ${AGENT} Survive for ${100 + i} seconds.`))) break;
		await until(() => current().queue.length === queued + 1, 'queue addition');
	}
	await refusedBeforeReading('full list', 'queue', /full/i);
	await s.command(`damage ${AGENT} 1000 minecraft:out_of_world`);
	await until(() => current()?.state === 'DEAD', 'death');
	await refusedBeforeReading('dead', 'start', /dead|INVALID_TRANSITION/i);
} catch (caught) {
	rows.push({ name: 'fixture', startedAt: Date.now(), finishedAt: Date.now(), error: String(caught?.stack ?? caught) });
	console.error(caught);
} finally {
	await coordinator?.stop();
	await s?.stop();
}
const report = await finishRun(rows, { file: path.join(out, 'result.json'), planned: 7, hits: false });
console.log(report.line);
process.exit(report.exitCode);
