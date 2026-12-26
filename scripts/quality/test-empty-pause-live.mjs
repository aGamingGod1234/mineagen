#!/usr/bin/env node
// A server with nobody on it pauses after 60 seconds (Minecraft's default pause-when-empty-seconds, which every other
// fixture turns off). The link to the AI must stay up through the pause, an agent made from the console must reach the
// coordinator, and a server that hangs during the pause must still be noticed. About four minutes; no model call.
import { mkdir, readFile, writeFile } from 'node:fs/promises';
import { resolve, join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { MultiplexedServerBridge } from '../../coordinator/src/protocol-v2.mjs';
import { MOD_JAR } from './mod-jar.mjs';
import { finishRun, EDIT_LOOP_HELP, FIXTURE_OUTCOME_HELP } from './lib/fixture-run.mjs';
import { Inbox, connectRcon, sleep, stageFlatServer, waitChildExit } from './lib/fixture-play.mjs';

const USAGE = 'Usage: test-empty-pause-live.mjs OUT_DIR under slot.sh live (ARENA_JAR names the mod jar)';
if (process.argv.includes('--help')) { console.log(`${USAGE}\n${EDIT_LOOP_HELP}\n${FIXTURE_OUTCOME_HELP}`); process.exit(0); }
if (!process.argv[2] || !process.env.ARENA_HEADLESS_SERVER_TEMPLATE || !process.env.SLOT_PORT_BASE) { console.error(USAGE); process.exit(2); }

const root = fileURLToPath(new URL('../..', import.meta.url));
const out = resolve(process.argv[2]);
const port = Number(process.env.SLOT_PORT_BASE);
const AGENT = 'Sleeper';
// Past the coordinator's 15 s silence limit and its first reconnects.
const HOLD_MS = 40_000, HANG_MS = 35_000;

const { server, secret, log, child } = await stageFlatServer({ out, template: process.env.ARENA_HEADLESS_SERVER_TEMPLATE,
	jar: resolve(process.env.ARENA_JAR ?? join(root, MOD_JAR)), port,
	// No pause-when-empty-seconds line: Minecraft's own default is what this fixture plays.
	properties: (base, password) => `online-mode=false\nserver-ip=127.0.0.1\nserver-port=${base + 2}\nenable-rcon=true\nrcon.ip=127.0.0.1\nrcon.port=${base + 1}\nrcon.password=${password}\nlevel-name=world\nlevel-seed=20261226\nlevel-type=minecraft:flat\ngenerator-settings={"layers":[{"block":"minecraft:bedrock","height":1},{"block":"minecraft:stone","height":3}],"biome":"minecraft:plains"}\nspawn-protection=0\nview-distance=5\nsimulation-distance=5\nmax-players=6\nspawn-monsters=false\nmax-tick-time=-1\n` });

const rows = [], links = [], pauses = [];
let rcon, bridge, inbox;
const command = async (text) => {
	if (rcon.state === 'closed') rcon = await connectRcon(port + 1, secret, 10);
	return (await rcon.command(text)).text;
};
const closes = (since) => links.filter((link) => link.state === 'closed' && link.at >= since).length;
const paused = () => pauses.at(-1)?.paused === true;
const pausedCount = async () => (await readFile(join(out, 'server.log'), 'utf8').catch(() => '')).split('Server empty for 60 seconds, pausing').length - 1;

async function until(check, ms, what) {
	for (const end = Date.now() + ms; Date.now() < end; await sleep(100)) if (await check()) return Date.now();
	throw new Error(`TIMEOUT ${what}`);
}
async function untilEmptyPause(count) {
	await until(async () => await pausedCount() >= count, 90_000, `Minecraft's pause number ${count}`);
	return Date.now();
}
/** One row: the check returns its faults, empty when it passed, and the numbers to keep. */
async function row(name, check) {
	const startedAt = Date.now();
	try {
		const { faults, ...facts } = await check(startedAt), found = faults.filter(Boolean);
		rows.push({ name, startedAt, finishedAt: Date.now(), pass: found.length === 0, ...(found.length ? { failReason: found.join('; ') } : {}), ...facts });
	} catch (error) { rows.push({ name, startedAt, finishedAt: Date.now(), error: String(error?.stack ?? error) }); }
	console.log(JSON.stringify(rows.at(-1)));
}

try {
	rcon = await connectRcon(port + 1, secret);
	bridge = new MultiplexedServerBridge({ port, secret }, {});
	inbox = new Inbox(bridge);
	bridge.on('ready', () => links.push({ state: 'ready', at: Date.now() }));
	bridge.on('disconnected', () => links.push({ state: 'closed', at: Date.now() }));
	bridge.on('serverPause', (event) => pauses.push({ paused: event.paused, at: Date.now() }));
	const ready = inbox.wait('ready');
	bridge.start();
	await ready;
	await bridge.send('catalog_snapshot', 'server', { refreshedAtEpochMs: Date.now(), models: [{ provider: 'codex', model: 'gpt-6.1-sol', id: 'gpt-6.1-sol',
		displayName: 'Provider-free fixture', reasoningEfforts: ['low'], serviceTiers: ['default'] }] });
	// A function that calls itself holds the server thread for as long as the command limit lets it.
	const pack = join(server, 'world', 'datapacks', 'hang');
	await mkdir(join(pack, 'data', 'hang', 'function'), { recursive: true });
	await writeFile(join(pack, 'pack.mcmeta'), JSON.stringify({ pack: { description: 'hang', min_format: 94, max_format: 9999 } }));
	await writeFile(join(pack, 'data', 'hang', 'function', 'go.mcfunction'), 'function hang:go\n');
	await command('reload');
	await sleep(3000);
	const TRIAL = 3_000_000;
	await command(`gamerule max_command_sequence_length ${TRIAL}`);
	await command('function hang:go');
	const trialStart = Date.now();
	await command('function hang:go');
	const trialMs = Date.now() - trialStart;
	if (trialMs < 50) throw new Error(`the hang function ran only ${trialMs} ms`);

	await row('the link stays up while nobody is on', async () => {
		const at = await untilEmptyPause(1);
		await until(paused, 3000, 'the coordinator hearing of the pause').catch(() => {});
		const heardMs = paused() ? pauses.at(-1).at - at : null;
		await sleep(HOLD_MS);
		return { faults: [heardMs === null && 'the coordinator was not told of the pause', closes(at) > 0 && `the link closed ${closes(at)} time(s)`, !bridge.ready && 'the link is down'],
			heardMs, linkClosed: closes(at) };
	});
	await row('an agent made from the console reaches the coordinator', async (at) => {
		const registered = inbox.wait('agent_registered', () => true, 10_000).then(() => Date.now() - at, () => null);
		const answer = await command(`execute positioned 0.5 80 0.5 run mineagen summon gpt-6.1-sol low ${AGENT}`);
		const registeredMs = await registered;
		await until(() => !paused(), 3000, 'the pause ending').catch(() => {});
		return { faults: [registeredMs === null && 'the coordinator never heard of the agent', paused() && 'the pause did not end', closes(at) > 0 && 'the link closed'],
			registeredMs, answer: answer.slice(0, 200) };
	});
	await row('a server that hangs during the pause is noticed', async () => {
		await command(`mineagen remove ${AGENT}`);
		await untilEmptyPause(2);
		await sleep(5000);
		await command(`gamerule max_command_sequence_length ${Math.min(2_147_483_647, Math.round(TRIAL * HANG_MS / trialMs))}`);
		const at = Date.now();
		await rcon.command('function hang:go').catch(() => null); // its reply outlasts the client's wait
		const closedAt = await until(() => closes(at) > 0, HANG_MS + 10_000, 'the link closing').catch(() => null);
		// The next answered command shows the server thread is back.
		await until(() => command('list').then(() => true, () => false), HANG_MS * 2, 'the server coming back');
		const hungMs = Date.now() - at;
		return { faults: [closedAt === null && 'the link never closed', hungMs < 25_000 && `the server hung for only ${hungMs} ms`], noticedMs: closedAt === null ? null : closedAt - at, hungMs };
	});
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
const report = await finishRun(rows, { file: join(out, 'result.json'), planned: 3, hits: false });
console.log(report.line);
process.exit(report.exitCode);
