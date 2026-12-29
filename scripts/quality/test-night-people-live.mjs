#!/usr/bin/env node
// Who keeps the night: a bot at work beside people who go to bed, on a real server, without an AI. The people are plain
// Carpet bodies the mod knows nothing of. node scripts/quality/test-night-people-live.mjs OUT_DIR [JAR] under slot.sh live
// (SLOT_PORT_BASE) with ARENA_HEADLESS_SERVER_TEMPLATE and JAVA_HOME set; MINEAGEN_PLAYERS_NIGHT_IS_PEOPLES=off shows the old game.
import { mkdir, readdir } from 'node:fs/promises';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { boot, unshownTickRate } from './watch-replay.mjs';
import { MOD_JAR } from './mod-jar.mjs';
import { finishRun, EDIT_LOOP_HELP, FIXTURE_OUTCOME_HELP } from './lib/fixture-run.mjs';

const USAGE = 'Usage: test-night-people-live.mjs OUT_DIR [JAR] under slot.sh live with ARENA_HEADLESS_SERVER_TEMPLATE and JAVA_HOME';
if (process.argv.includes('--help')) { console.log(`${USAGE}\n${EDIT_LOOP_HELP}\n${FIXTURE_OUTCOME_HELP}`); process.exit(0); }
const root = fileURLToPath(new URL('../..', import.meta.url)), [outArg, jarArg] = process.argv.slice(2);
const template = process.env.ARENA_HEADLESS_SERVER_TEMPLATE, port = Number(process.env.SLOT_PORT_BASE);
if (!outArg || !template || !port || !process.env.JAVA_HOME) { console.error(USAGE); process.exit(2); }
const out = path.resolve(outArg);
await mkdir(out, { recursive: true });
if ((await readdir(out)).length) throw new Error('Use a fresh output directory');
const sleep = (ms) => new Promise((done) => setTimeout(done, ms));
const BOT = 'Probe', PEOPLE = ['Ann', 'Ben'], Y = 200, rows = [], startedAt = Date.now();
// Each scene: who is there, who lies down, the share of players that must sleep, and whether the night should pass.
const SCENES = [
	{ name: 'a person sleeps, the bot works', people: 1, asleep: ['Ann'], share: 100, passes: true },
	{ name: 'one of two people sleeps, the bot works', people: 2, asleep: ['Ann'], share: 100, passes: false },
	{ name: 'one of two people sleeps, half is enough here', people: 2, asleep: ['Ann'], share: 50, passes: true },
	{ name: 'both people sleep, the bot works', people: 2, asleep: ['Ann', 'Ben'], share: 100, passes: true },
	{ name: 'a person is awake, the bot sleeps', people: 1, asleep: [BOT], share: 100, passes: false },
	{ name: 'the bot is alone and sleeps', people: 0, asleep: [BOT], share: 100, passes: true },
];
const s = await boot(out, { jar: path.resolve(jarArg ?? path.join(root, MOD_JAR)), template, port, world: null, seed: 11, tickRate: unshownTickRate('never played in a 20 vs 60 TPS comparison') });
const PLACE = { Ann: 2, Ben: 5, [BOT]: 8 };
async function inBed(who) {
	const reply = await s.command(`data get entity ${who} sleeping_pos`);
	if (/has the following entity data/.test(reply)) return true;
	if (/Found no elements matching sleeping_pos/.test(reply)) return false;
	throw new Error(`Cannot tell whether ${who} is in bed: ${reply}`);
}
async function dayTime() {
	const reply = await s.command('time query time');
	const tick = /is at (\d+) tick/.exec(reply);
	if (!tick) throw new Error(`Cannot read the world clock: ${reply}`);
	return Number(tick[1]) % 24000;
}
async function verifyPlayers(expected) {
	const reply = await s.command('list');
	const roster = /players online: (.*)/.exec(reply)?.[1].trim().split(/,\s*/);
	if (roster?.length !== expected.length || !expected.every(name => roster.includes(name))) {
		throw new Error(`Expected ${expected.join(', ')} on the server: ${reply}`);
	}
}
try {
	await s.command('gamerule minecraft:send_command_feedback true');
	await s.command('gamerule minecraft:advance_time true');
	await s.command('difficulty peaceful');
	await s.command('forceload add -16 -16 16 16');
	await sleep(2_000);
	await s.command(`fill -2 ${Y - 1} -2 12 ${Y - 1} 6 minecraft:stone`);
	let e = null;
	for (let attempt = 0; attempt < 3 && !e; attempt++) {
		const registered = s.inbox.wait('agent_registered', () => true, 45_000).catch(() => null);
		await s.command(`execute positioned 0.5 ${Y} 0.5 run mineagen summon gpt-6.1-sol low ${BOT}`);
		e = await registered;
	}
	if (!e) throw new Error('the bot never came');
	s.record = { ...(e.payload.record ?? e.payload), agentId: e.agentId };
	await s.bridge.send('agent_ready', e.agentId, { goalRevision: s.record.goalRevision, reconciled: false });
	for (const x of Object.values(PLACE)) {
		await s.command(`setblock ${x} ${Y} 2 minecraft:red_bed[facing=south,part=foot]`);
		await s.command(`setblock ${x} ${Y} 3 minecraft:red_bed[facing=south,part=head]`);
	}
	for (const scene of SCENES) {
		const began = Date.now(), row = { name: scene.name, startedAt: began };
		try {
			for (const [i, name] of PEOPLE.entries()) {
				const there = /has the following/.test(await s.command(`data get entity ${name} Health`));
				if (i < scene.people && !there) await s.command(`player ${name} spawn at ${PLACE[name] + 0.5} ${Y} 0.5 facing 0 60 in minecraft:overworld in survival`);
				if (i >= scene.people && there) await s.command(`player ${name} kill`);
			}
			await sleep(1_500);
			const players = [...PEOPLE.slice(0, scene.people), BOT];
			await verifyPlayers(players);
			const rule = 'gamerule minecraft:players_sleeping_percentage';
			await s.command(`${rule} ${scene.share}`);
			row.rule = await s.command(rule);
			if (Number(/set to (\d+)/.exec(row.rule)?.[1]) !== scene.share) throw new Error(`Wrong sleep rule: ${row.rule}`);
			for (const name of players) await s.command(`tp ${name} ${PLACE[name] + 0.5} ${Y} 0.9 0 50`);
			await s.command('time set 14000');
			await sleep(1_000);
			row.startTime = await dayTime();
			if (row.startTime < 14000 || row.startTime >= 15000) throw new Error('night did not start');
			for (const name of scene.asleep) { await s.command(`player ${name} look at ${PLACE[name] + 0.5} ${Y + 0.4} 2.5`); await s.command(`player ${name} use once`); }
			await sleep(1_500);
			row.lay = await Promise.all(players.map(inBed));
			if (row.lay.some((asleep, i) => asleep !== scene.asleep.includes(players[i]))) throw new Error('wrong players in bed');
			await sleep(7_000);
			await verifyPlayers(players);
			row.stillInBed = await Promise.all(scene.asleep.map(inBed));
			row.time = await dayTime();
			row.passed = row.time < 1000;
			if (!row.passed && (row.time < row.startTime + 100 || row.time >= 16000)) throw new Error('night timing was invalid');
			if (row.stillInBed.some(asleep => asleep === row.passed)) throw new Error('beds disagree with the world clock');
			row.pass = row.passed === scene.passes;
			if (!row.pass) row.failReason = scene.passes ? 'the night did not pass' : 'the night passed although a person was awake';
		} catch (error) { row.error = String(error?.stack ?? error); }
		await s.command('time set day');
		rows.push({ ...row, finishedAt: Date.now() });
		console.log(JSON.stringify(rows.at(-1)));
		await sleep(1_000);
	}
} catch (caught) { rows.push({ name: 'setup', startedAt, finishedAt: Date.now(), error: String(caught?.stack ?? caught) }); console.error(caught); }
finally { await s.stop().catch(() => null); }
const report = await finishRun(rows, { file: path.join(out, 'result.json'), planned: SCENES.length, hits: false });
console.log(report.line);
process.exit(report.exitCode);
