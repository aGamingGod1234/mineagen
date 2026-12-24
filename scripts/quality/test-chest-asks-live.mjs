// "Get my pickaxe out of the chest called Storage and bring it to me", asked of a bot the real model plays:
//   node scripts/quality/test-chest-asks-live.mjs RUN_DIR OUT_DIR [BOT] [FIRST] [COUNT]
// RUN_DIR is the folder of a room run-ai-room.mjs is playing now (headless-runs/run-*/...), on a server with Carpet. The room
// only has to last: its bot (BOT, Rook) has the job of helping whoever asks. This script builds one staged home after another
// (lib/home-asks.mjs), sets the bot and two Carpet players down in it, lets one of them whisper the sentence, and counts bags
// and chests on the server until the thing is in the asker's bag, or for a thing that is not there until the bot has said so
// and is quiet, or four minutes are over. Then the asker says thanks and the next home begins.
// Writes OUT/rows.jsonl, one row an ask: pass, why, seconds, what everybody held, what the bot said. A row whose start was not
// as staged is INVALID and says why. It never judges by what the bot says, but for the thing that is not there.
import { appendFile, mkdir, open, readFile, readdir, stat } from 'node:fs/promises';
import path from 'node:path';
import { HeadlessRconClient } from '../../coordinator/src/headless-rcon.mjs';
import { PEOPLE, buildCommands, botMark, chestMark, home, isMarked, kitCommands, places, saysMissing, verdict } from './lib/home-asks.mjs';
import { itemsIn } from './lib/chest-scenes.mjs';

const [runDir, outDir, BOT = 'Rook', first = '0', count = '16'] = process.argv.slice(2);
if (!runDir || !outDir) { console.error('Usage: test-chest-asks-live.mjs RUN_DIR OUT_DIR [BOT] [FIRST] [COUNT]'); process.exit(2); }
await mkdir(outDir, { recursive: true });
if ((await readdir(outDir)).includes('rows.jsonl')) { console.error('Use a fresh output directory'); process.exit(2); }
const FLOOR = 200, APART = 200, CAP_MS = 240_000, SETTLE_MS = 6_000, QUIET_MS = 12_000;
const sleep = (ms) => new Promise((done) => setTimeout(done, ms));
const { ports } = JSON.parse(await readFile(path.join(runDir, 'manifest.json'), 'utf8'));
const password = await readFile(path.join(runDir, 'rcon-password.txt'), 'utf8');
let rcon = null;
async function ask(command) {
	for (let tries = 0; ; tries++) {
		try {
			if (rcon === null) { rcon = new HeadlessRconClient({ port: ports.rcon, password, commandLock: path.join(runDir, 'rcon-command.lock') }); await rcon.connect(); }
			const reply = await rcon.command(command);
			return String(reply?.text ?? reply);
		} catch (error) {
			await rcon?.close?.().catch?.(() => {});
			rcon = null;
			if (tries >= 4) throw error;
			await sleep(1_000);
		}
	}
}
const yes = async (test) => /passed/i.test(await ask(`execute if ${test}`));
const held = async (name, id, mark) => Number(/Found (\d+)/i.exec(await ask(`clear ${name} ${isMarked(id, mark)} 0`))?.[1] ?? 0);
const total = (counts) => Object.values(counts).reduce((sum, n) => sum + n, 0);
const position = async (name) => ((await ask(`data get entity ${name} Pos`)).match(/-?\d+(?:\.\d+)?(?=d)/g) ?? []).map(Number);

/** Reads what the bot says and begins from the room's own journal, from now on; a line counts from the moment it is read. */
async function journal() {
	const file = path.join(runDir, 'protocol.jsonl'), said = [], began = [];
	let from = (await stat(file)).size, rest = Buffer.alloc(0);
	return async () => {
		const handle = await open(file);
		try {
			const { size } = await handle.stat();
			if (size > from) {
				const { buffer, bytesRead } = await handle.read(Buffer.alloc(size - from), 0, size - from, from);
				from += bytesRead;
				rest = Buffer.concat([rest, buffer.subarray(0, bytesRead)]);
			}
		} finally { await handle.close(); }
		const end = rest.lastIndexOf(10) + 1, lines = rest.subarray(0, end).toString('utf8').split('\n');
		rest = rest.subarray(end);
		for (const line of lines) {
			if (!line.includes('"type":"action_command"')) continue;
			const payload = JSON.parse(line).envelope?.payload;
			if (payload?.actionType === 'chat') said.push({ at: Date.now(), text: String(payload.arguments?.message ?? '') });
			else if (payload?.actionType) began.push({ at: Date.now(), type: payload.actionType });
		}
		return { said, began };
	};
}

async function stage(scene, corner) {
	const [x, y, z] = corner, spots = places(scene, corner);
	await ask(`forceload add ${x - 8} ${z - 8} ${x + 24} ${z + 28}`);
	for (let wait = 0; !(await yes(`loaded ${x} ${y} ${z}`)) || !(await yes(`loaded ${x + 16} ${y} ${z + 20}`)); wait++) { if (wait > 600) throw new Error('the place never loaded'); await sleep(200); }
	for (const command of buildCommands(scene, corner)) {
		const reply = await ask(command);
		if (/unknown|incorrect|expected|error|invalid|not loaded|too many/i.test(reply)) throw new Error(`${command.slice(0, 120)}: ${reply.slice(0, 200)}`);
	}
	for (const name of PEOPLE) if (!new RegExp(`\\b${name}\\b`).test(await ask('list'))) {
		await ask(`player ${name} spawn at ${spots.other.join(' ')} facing 0 0 in minecraft:overworld in survival`);
		for (let wait = 0; !new RegExp(`\\b${name}\\b`).test(await ask('list')); wait++) { if (wait > 20) throw new Error(`${name} did not join`); await sleep(500); }
		await ask(`op @a[name=${name},limit=1]`);
	}
	await ask(`tp ${BOT} ${spots.bot.join(' ')} 180 0`);
	await ask(`tp ${scene.asker} ${spots.asker.join(' ')} 180 0`);
	await ask(`tp ${scene.other} ${spots.other.join(' ')} 180 0`);
	await ask('kill @e[type=item]');
	for (const name of [BOT, ...PEOPLE]) await ask(`clear ${name}`);
	for (const command of kitCommands(scene, BOT)) await ask(command);
	await ask(`effect give ${BOT} minecraft:saturation 2 10 true`);
	await sleep(3_000);
	const at = await position(BOT);
	if (at.length !== 3 || Math.hypot(at[0] - spots.bot[0], at[2] - spots.bot[2]) > 4) throw new Error(`the bot stands at ${at.map((n) => n.toFixed(1))}, not at its start`);
	for (const name of PEOPLE) if ((await position(name)).length !== 3) throw new Error(`${name} is not on the server`);
	if (await held(BOT, '*', botMark(scene.index)) !== 42) throw new Error('the bot does not hold its kit');
}

async function counted(scene, [x, y, z]) {
	const chests = [];
	for (const { cell: [dx, dy, dz] } of scene.chests) chests.push(total(itemsIn(await ask(`data get block ${x + dx} ${y + dy} ${z + dz} Items`))));
	const any = async (name) => { let n = 0; for (const index of scene.chests.keys()) n += await held(name, '*', chestMark(scene.index, index)); return n; };
	const right = chestMark(scene.index, scene.right);
	return { asker: await held(scene.asker, scene.thing.id, right), askerAny: await any(scene.asker), other: await any(scene.other), botHas: await held(BOT, scene.thing.id, right), botAny: await any(BOT),
		own: await held(scene.asker, '*', botMark(scene.index)) + await held(scene.other, '*', botMark(scene.index)), chests };
}

const rows = [];
for (let index = Number(first); index < Number(first) + Number(count); index++) {
	const scene = home(index), corner = [(index + 1) * APART, FLOOR, 0];
	const row = { index, kind: scene.kind, sign: scene.sign, asker: scene.asker, text: scene.text };
	try {
		await stage(scene, corner);
		const full = (await counted(scene, corner)).chests, wanted = scene.chests.map((chest) => chest.items.reduce((sum, [, , n]) => sum + n, 0));
		if (full.join() !== wanted.join()) throw new Error(`the chests hold ${full}, not ${wanted}`);
		const heard = await journal();
		row.askedAt = Date.now();
		row.reply = (await ask(`execute as ${scene.asker} at @s run msg ${BOT} ${scene.text}`)).slice(0, 200);
		let now = null, doneAt = null, said = [], began = [];
		for (;;) {
			await sleep(1_000);
			now = await counted(scene, corner);
			({ said, began } = await heard());
			const there = scene.kind !== 'missing' && now.asker >= scene.thing.count;
			const told = scene.kind === 'missing' && said.some((line) => saysMissing(line.text));
			if ((there || told) && doneAt === null) doneAt = Date.now();
			const last = Math.max(doneAt ?? 0, said.at(-1)?.at ?? 0, began.at(-1)?.at ?? 0);
			if (there && Date.now() - doneAt > SETTLE_MS || told && Date.now() - last > QUIET_MS || Date.now() - row.askedAt > CAP_MS) break;
		}
		Object.assign(row, { seconds: Math.round(((doneAt ?? Date.now()) - row.askedAt) / 1000), over: doneAt === null, held: { ...now, full }, said: said.map((line) => line.text), began: began.map((step) => step.type) }, verdict(scene, { ...now, full, said: said.map((line) => line.text) }));
		if (!new RegExp(`\\b${BOT}\\b`).test(await ask('list'))) row.error = 'the bot left the server';
		await ask(`execute as ${scene.asker} at @s run msg ${BOT} ${row.pass ? 'thanks, that is all for now' : 'never mind, leave it for now'}`);
		await sleep(12_000);
		await ask(`forceload remove ${corner[0] - 8} ${corner[2] - 8} ${corner[0] + 24} ${corner[2] + 28}`);
	} catch (error) { row.error = String(error?.stack ?? error).slice(0, 500); }
	rows.push(row);
	await appendFile(path.join(outDir, 'rows.jsonl'), `${JSON.stringify(row)}\n`);
	console.log(`${index} ${scene.kind}/${scene.sign}: ${row.error ? `INVALID ${row.error.split('\n')[0]}` : `${row.pass ? 'done' : `NOT done, ${row.why}`} in ${row.seconds}s`}`);
}
await rcon?.close?.();
const valid = rows.filter((row) => !row.error);
console.log(`${valid.filter((row) => row.pass).length} of ${valid.length} done, ${rows.length - valid.length} invalid`);
process.exit(rows.length === valid.length ? 0 : 1);
