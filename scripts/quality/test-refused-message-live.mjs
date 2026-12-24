#!/usr/bin/env node
// A refused message costs only itself: a player without operator rights sends messages the coordinator does not accept,
// while one of two bots is on a walk. The link to the AI must stay up, the walk must finish, and the player's next
// ordinary message must arrive. Ordinary chat carries the sender's name in front, so there nothing is refused: those rows
// check that it still reaches both bots. No model call.
import { resolve, join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { MultiplexedServerBridge } from '../../coordinator/src/protocol-v2.mjs';
import { MOD_JAR } from './mod-jar.mjs';
import { finishRun, EDIT_LOOP_HELP, FIXTURE_OUTCOME_HELP } from './lib/fixture-run.mjs';
import { Inbox, connectRcon, sleep, stageFlatServer, waitChildExit } from './lib/fixture-play.mjs';

const USAGE = 'Usage: test-refused-message-live.mjs OUT_DIR under slot.sh live (ARENA_JAR names the mod jar)';
if (process.argv.includes('--help')) { console.log(`${USAGE}\n${EDIT_LOOP_HELP}\n${FIXTURE_OUTCOME_HELP}`); process.exit(0); }
if (!process.argv[2] || !process.env.ARENA_HEADLESS_SERVER_TEMPLATE || !process.env.SLOT_PORT_BASE) { console.error(USAGE); process.exit(2); }

const root = fileURLToPath(new URL('../..', import.meta.url));
const out = resolve(process.argv[2]);
const port = Number(process.env.SLOT_PORT_BASE);
const WALKER = 'Walker', LISTENER = 'Listener', GUEST = 'Guest';
const ACTION_ENDS = ['SUCCEEDED', 'FAILED', 'CANCELLED', 'TIMED_OUT'];
const WAYS = [
	['direct message', (text) => `execute as ${GUEST} run mineagen dm ${LISTENER} ${text}`],
	['whisper', (text) => `execute as ${GUEST} run msg ${LISTENER} ${text}`],
	['ordinary chat', (text) => `execute as ${GUEST} run say ${text}`],
];
const REFUSED = ['\ufeff', '\u00a0'];
const planned = WAYS.length * REFUSED.length;

const { secret, log, child } = await stageFlatServer({ out, template: process.env.ARENA_HEADLESS_SERVER_TEMPLATE,
	jar: resolve(process.env.ARENA_JAR ?? join(root, MOD_JAR)), port,
	properties: (base, password) => `online-mode=false\nserver-ip=127.0.0.1\nserver-port=${base + 2}\nenable-rcon=true\nrcon.ip=127.0.0.1\nrcon.port=${base + 1}\nrcon.password=${password}\nlevel-name=world\nlevel-seed=20261224\nlevel-type=minecraft:flat\ngenerator-settings={"layers":[{"block":"minecraft:bedrock","height":1},{"block":"minecraft:stone","height":3}],"biome":"minecraft:plains"}\nspawn-protection=0\nview-distance=5\nsimulation-distance=5\npause-when-empty-seconds=-1\nmax-players=6\nspawn-monsters=false\n` });

const rows = [], bots = new Map();
let rcon, bridge, inbox, ordinal = 0, linkClosed = 0;
const command = async (text) => {
	if (rcon.state === 'closed') rcon = await connectRcon(port + 1, secret, 10);
	return (await rcon.command(text)).text;
};
const announceReady = (bot) => bridge.send('agent_ready', bot.agentId, { goalRevision: bot.goalRevision, reconciled: false });

async function summon(name, x) {
	const registered = inbox.wait('agent_registered');
	await command(`execute positioned ${x} 80 0.5 run mineagen summon gpt-6.1-sol low ${name}`);
	const event = await registered;
	const bot = { ...(event.payload.record ?? event.payload), agentId: event.agentId };
	bots.set(name, bot);
	await announceReady(bot);
	const started = inbox.wait('goal_control', (e) => e.agentId === bot.agentId && e.payload.operation === 'start');
	await command(`mineagen start ${name} Survive for 1200 seconds.`);
	await started;
	await command(`gamemode survival ${name}`);
	return bot;
}

async function walk(bot, z) {
	const id = `walk-${++ordinal}`;
	const ended = inbox.wait('action_result', (e) => e.payload.actionId === id && ACTION_ENDS.includes(e.payload.state), 25_000)
		.catch((error) => ({ payload: { state: 'NO_RESULT', reasonCode: error.message } }));
	await bridge.send('action_command', bot.agentId, { actionId: id, traceId: id, goalRevision: bot.goalRevision, actionType: 'travel_to',
		arguments: { x: 0.5, y: 80, z, tolerance: 2, build: false, timeoutMs: 20_000 },
		provenance: { provider: bot.provider, model: bot.model, reasoningEffort: bot.reasoningEffort, serviceTier: bot.serviceTier,
			traceId: id, programId: 'refused-message-fixture', programVersion: 1, sourceStepId: id, eventSequence: 0 } });
	return ended.then(async ({ payload }) => {
		await bridge.send('action_result_ack', bot.agentId, { actionId: id, goalRevision: bot.goalRevision }).catch(() => {});
		return payload;
	});
}

try {
	rcon = await connectRcon(port + 1, secret);
	bridge = new MultiplexedServerBridge({ port, secret }, {});
	inbox = new Inbox(bridge);
	bridge.on('protocolError', () => { linkClosed += 1; });
	bridge.on('goal_spec_request', (event) => { bridge.send('goal_spec_proposal', event.agentId, { requestId: event.payload.requestId,
		summary: 'Controlled live mechanics fixture', predicate: { type: 'survive_duration', ticks: 24_000 } }).catch(() => {}); });
	const ready = inbox.wait('ready');
	bridge.start();
	await ready;
	// After a lost link Minecraft gives every bot a new goal revision and waits for someone to resume it, as in a game.
	bridge.on('ready', ({ registry }) => {
		for (const record of registry) {
			const bot = [...bots.values()].find(({ agentId }) => agentId === record.agentId);
			if (!bot) continue;
			bot.goalRevision = record.goalRevision;
			announceReady(bot).catch(() => {});
		}
	});
	bridge.on('goal_control', ({ agentId, payload }) => {
		const bot = [...bots.values()].find((candidate) => candidate.agentId === agentId);
		if (!bot || ['queue', 'dequeue'].includes(payload.operation) || payload.goalRevision <= bot.goalRevision) return;
		bot.goalRevision = payload.goalRevision;
		announceReady(bot).catch(() => {});
	});
	await bridge.send('catalog_snapshot', 'server', { refreshedAtEpochMs: Date.now(), models: [{ provider: 'codex', model: 'gpt-6.1-sol', id: 'gpt-6.1-sol',
		displayName: 'Provider-free fixture', reasoningEfforts: ['low'], serviceTiers: ['default'] }] });
	await command('difficulty peaceful');
	await command('forceload add -16 -16 16 64');
	await sleep(2000);
	await command('fill -8 79 -8 8 79 56 minecraft:stone');
	const walker = await summon(WALKER, 0.5);
	const listener = await summon(LISTENER, 5.5);
	await command(`player ${GUEST} spawn at 3.5 80 0.5 facing 0 0 in minecraft:overworld in survival`);
	await sleep(2000);
	if (!/\d/.test(await command(`data get entity ${GUEST} Health`))) throw new Error(`${GUEST} did not join`);

	for (const [way, say] of WAYS) {
		for (const text of REFUSED) {
			const name = `${way} U+${text.codePointAt(0).toString(16).toUpperCase().padStart(4, '0')}`, startedAt = Date.now();
			try {
				await command(`tp ${WALKER} 0.5 80 0.5 0 0`);
				await sleep(500);
				const closedBefore = linkClosed;
				const walked = walk(walker, 24.5);
				await sleep(1000);
				const answer = await command(say(text));
				await sleep(1000);
				const ordinary = `hello from message ${++ordinal}`;
				const arrives = (bot) => inbox.wait('conversation_event', (e) => e.agentId === bot.agentId && e.payload.text.endsWith(ordinary), 6_000)
					.then((e) => e.payload, () => null);
				const heard = [listener, ...(way === 'ordinary chat' ? [walker] : [])].map(arrives);
				await command(say(ordinary));
				const [messages, walkEnd] = await Promise.all([Promise.all(heard), walked]);
				const closed = linkClosed - closedBefore;
				if (messages.some((message) => message?.operator)) throw new Error(`${GUEST} has operator rights`);
				const missed = messages.filter((message) => message === null).length;
				const faults = [closed > 0 && `the link closed ${closed} time(s)`,
					walkEnd.state !== 'SUCCEEDED' && `the other bot's walk ended ${walkEnd.state} ${walkEnd.reasonCode ?? ''}`,
					missed > 0 && `the next message did not reach ${missed} bot(s)`].filter(Boolean);
				rows.push({ name, startedAt, finishedAt: Date.now(), pass: faults.length === 0, ...(faults.length ? { failReason: faults.join('; ') } : {}),
					linkClosed: closed, walk: { state: walkEnd.state, reasonCode: walkEnd.reasonCode }, missed, answer: answer.slice(0, 200) });
			} catch (error) { rows.push({ name, startedAt, finishedAt: Date.now(), error: String(error?.stack ?? error) }); }
			console.log(JSON.stringify(rows.at(-1)));
			// The bots are back with the coordinator before the next message, so each row starts from the same place.
			for (let i = 0; i < 40 && !bridge.ready; i++) await sleep(250);
			await sleep(500);
			if (rows.at(-1).linkClosed > 0 || rows.at(-1).error) {
				for (const bot of bots.keys()) await command(`mineagen resume ${bot}`);
				await sleep(1500);
			}
		}
	}
} catch (error) {
	console.error(error);
	rows.push({ name: 'setup', startedAt: Date.now(), finishedAt: Date.now(), error: String(error?.stack ?? error) });
} finally {
	if (rcon) await command('stop').catch(() => {});
	bridge?.stop();
	await rcon?.close();
	await waitChildExit(child, 10_000);
	if (child.exitCode === null) child.kill('SIGTERM');
	await log.close();
}
const report = await finishRun(rows, { file: join(out, 'result.json'), planned, hits: false });
console.log(report.line);
process.exit(report.exitCode);
