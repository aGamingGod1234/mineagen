// Plays a batch of practice rooms x arms on cloud machines or Windows PCs, split by room so both arms of a room play side
// by side on one machine, and merges each arm's rows with finishRun.
//   node scripts/quality/room-batch.mjs --commands ROOMS.txt --arm new=NEW.jar --arm old=OLD.jar --pool boat|windows --vms N --out FRESH_DIR
//     [--code REF] [--snapshot NAME] [--type TYPE] [--room-timeout MIN] [--name PREFIX] [--valid N] [--dry-run]
// --valid N replays a room's INVALID or lost copies: rooms ROOM.c1, ROOM.c2... form one repeat group, and while any arm
// of a group has fewer than N valid runs (PASS or FAIL rows) another copy ROOM.cK plays every arm side by side, so the
// arms stay paired, up to 2N planned runs an arm. summary.txt ends with the top-ups and the groups still short.
// --card CARD.json --new ARM --old ARM plays the batch under a test card (scripts/quality/verdict.mjs plan CARD.json
// checks one and prints its cost). It prints the card's plan, plays copies interleaved across rooms (A.c1, B.c1, A.c2, ...),
// judges the pairs in that order as rooms come home (lib/room-card.mjs), and once the card stops (PASS, FAIL, WORSE,
// HOPELESS, or INCONCLUSIVE at its most pairs) starts no more rooms, so idle machines go back at once. Rooms already
// playing finish and are reported apart. OUT/verdict.json and the last line of summary.txt hold the verdict. --card does
// not go with --valid: an INVALID copy is already no pair, and the card's planned copies must cover its most pairs.
// Without --card or --valid, a comparison plays copy 1 of every room first and stops playing a room once its answer is
// clear: the same on every arm in its first 3 valid copies, or cleanly different in its first 7 (lib/settle.mjs).
// --play-all plays every copy listed.
// A batch without --card stops when its first rooms gave some arm no valid run at all (its AI never started, say): at
// least 8 rooms, and all those in play by then. Exit code 5. --play-all plays on.
// ROOMS.txt, one line per room (see parseCommands in lib/room-batch-core.mjs):
//   @carve-hidden-lava BUILD_ONLY=carve-hidden-lava node scripts/quality/test-build-live.mjs scripts/quality/carve-hidden-fluid-spots.json $OUT $JAR --descriptive
// A line without FIXTURE_TICK_RATE plays at 60 where its fixture is known to play the same game (lib/play-rate.mjs).
// The code is the commit REF (default HEAD) as git archive of the paths fixtures use (BUNDLE_PATHS in lib/boat-pool.mjs)
// plus this checkout's coordinator/node_modules. A local file named by absolute path in a line (a private spots file)
// is copied to every machine and the line points at the copy. Code, helper, jars and inputs travel as one bundle.
// --snapshot (or ROOM_BATCH_SNAPSHOT) names the saved image room-image.mjs makes; --type (or ROOM_BATCH_TYPE, default
// "default") the machine size. Boat machines come from this computer's warm pool (lib/boat-warm.mjs; see the pool with
// scripts/quality/boat-pool.mjs status): free running machines of the same image and size are leased with no boat start,
// only a shortfall is created (paced under the sandbox start rate limits), and every healthy machine goes back to the
// pool running when the batch is done with it, for --idle-ttl minutes (ROOM_BATCH_IDLE_TTL_MIN, default 60), and keepalive --warm keeps only the most recent ones.
// --extra-starts (or ROOM_BATCH_EXTRA_STARTS=1) lets new machines start past the plan's hour and day start limits, up to
// the wallet's (startLimitsWithWallet in `boat limits`), each such start billed to the wallet; off by default.
// --machines ID,ID,... (or ROOM_BATCH_MACHINES) uses exactly those running machines instead, made from the image: each is
// leased so no other batch takes it at once, cleaned the same way, and given back running; none is created or deleted.
// --delete-started (or ROOM_BATCH_DELETE_STARTED=1) keeps leasing warm machines but deletes each machine this batch had to
// start when the batch is done with it, instead of leaving it idle in the pool (idle machines bill in full); reused ones
// go back as usual. --ephemeral (or --no-reuse) makes throwaway machines and deletes them, as before. --pool windows plays on the PCs
// ROOM_BATCH_WINDOWS names (<sshHost>:<slots>:<slotBase>[@HH:MM[-HH:MM]],...; see lib/windows-pool.mjs), one room per
// slot; @HH:MM[-HH:MM] is a PC's cutoff (and reopen time) on this machine's clock; --vms defaults to every slot.
// Output: OUT/rooms/ROOM/{ARM/,ARM.log,done.json}, OUT/ARM/result.json and
// result-summary.json from finishRun, OUT/batch.json (identity, outcomes, machine usage, the batch's cost) and OUT/summary.txt.
// A room comes home without the server template copies and Fabric's .fabric cache, and an arm that passed without its
// saved worlds' region files (PACK_EXCLUDES in lib/room-batch-core.mjs, lib/room-worlds.mjs); --keep-worlds
// brings every arm's region files home.
// Every arm's server gets Lithium (a server performance mod that keeps vanilla behaviour; the target's pinned JAR,
// downloaded and checked here, travels as a batch input; lib/room-batch-remote.mjs uses the machine's template when it
// already holds that JAR, else a copy with it); --no-lithium adds nothing and plays on the template as it is, which is
// a run without Lithium only when that template has none.
// AI rooms (the real model plays the room through the production coordinator), instead of --commands and --arm:
//   node scripts/quality/room-batch.mjs --player model --jar JAR --codex-auth AUTH.json [--ai-rooms ROOMS.json]
//     (or --provider claude --claude-auth FILE holding one CLAUDE_CODE_OAUTH_TOKEN=... line, to play the rooms with Claude)
//     [--rooms NAME,...] [--repeats N] [--no-script] [--model M] --pool boat --vms N --out FRESH_DIR
// plays each chosen room of ROOMS.json (default scripts/quality/ai-rooms.json) N times with arm "ai" (run-ai-room.mjs)
// beside arm "script" (the room's practice-room stand-in), both on JAR at 20 ticks per second (lib/ai-room-lines.mjs).
// The sign-in (or ROOM_BATCH_CODEX_AUTH) goes to each machine as a batch input; it is never written to OUT. Several
// sign-ins (FILE,FILE or the flag twice) are taken in turn room by room, spreading the calls across accounts.
// node scripts/quality/ai-room-report.mjs OUT prints pass rate, deaths, damage, minutes and model calls per room.
import { execFileSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import { existsSync, readFileSync, statSync } from 'node:fs';
import { mkdir, mkdtemp, readdir, readFile, rm, writeFile } from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { freezeRoomRules, parseCommands, repeatGroup } from './lib/room-batch-core.mjs';
import { lithiumJar, targetProperties } from '../prepare-server-template.mjs';
import { AI_ARM, SCRIPT_ARM, aiRoomCommands, findRefreshedSignIn, selectAiRooms } from './lib/ai-room-lines.mjs';
import { refuseRetiredArmSwitches } from './lib/retired-switches.mjs';
import { runBatch } from './lib/room-batch-run.mjs';
import { DIFFERENT_AFTER, SAME_AFTER, settlesRooms } from './lib/settle.mjs';
import { cardLine, cardWatch, interleaveCopies, roomCardProblems } from './lib/room-card.mjs';
import { applyPlayRate } from './lib/play-rate.mjs';
import { loadCard, planText } from './verdict.mjs';
import { BUNDLE_PATHS, boatPool, buildBundle } from './lib/boat-pool.mjs';
import { extraStartsWanted, warmBoatPool } from './lib/boat-warm.mjs';
import { parseWindowsHosts, windowsPool } from './lib/windows-pool.mjs';

const root = fileURLToPath(new URL('../..', import.meta.url));
const USAGE = 'Usage: room-batch.mjs --commands ROOMS.txt --arm NAME=JAR [--arm NAME=JAR] --pool boat|windows --vms N --out FRESH_DIR [--code REF] [--snapshot NAME] [--type TYPE] [--room-timeout MIN] [--name PREFIX] [--idle-ttl MIN] [--extra-starts] [--machines ID,...] [--valid N] [--card CARD.json --new ARM --old ARM] [--play-all] [--keep-worlds] [--delete-started] [--ephemeral] [--no-lithium] [--dry-run]\n       room-batch.mjs --player model --jar JAR --codex-auth AUTH.json | --provider claude --claude-auth TOKEN.env [--ai-rooms ROOMS.json] [--rooms NAME,...] [--repeats N] [--no-script] [--model M] --pool boat --vms N --out FRESH_DIR [...]';

function parseFlags(argv) {
	const flags = { arms: [] };
	for (let i = 0; i < argv.length; i++) {
		const flag = argv[i];
		if (flag === '--help') flags.help = true;
		else if (flag === '--dry-run') flags.dryRun = true;
		else if (flag === '--no-script') flags.noScript = true;
		else if (flag === '--keep-worlds') flags.keepWorlds = true;
		else if (flag === '--play-all') flags.playAll = true;
		else if (flag === '--no-lithium') flags.noLithium = true;
		else if (flag === '--extra-starts') flags.extraStarts = true;
		else if (flag === '--delete-started') flags.deleteStarted = true;
		else if (flag === '--codex-auth' && flags.codexAuth) flags.codexAuth += `,${argv[++i]}`;
		else if (flag === '--ephemeral' || flag === '--no-reuse') flags.ephemeral = true;
		else if (flag === '--arm') { const [name, ...jar] = String(argv[++i] ?? '').split('='); flags.arms.push({ name, jar: jar.join('=') }); }
		else if (flag.startsWith('--')) flags[flag.slice(2).replace(/-(\w)/g, (_, ch) => ch.toUpperCase())] = argv[++i];
		else throw new Error(`unexpected argument ${flag}`);
	}
	return flags;
}

const flags = parseFlags(process.argv.slice(2));
if (flags.help) { console.log(USAGE); process.exit(0); }
const fail = message => { console.error(`${message}\n${USAGE}`); process.exit(2); };
let commandsText = null;
if (flags.player !== undefined) {
	if (flags.player !== 'model') fail('--player takes model (the default player is the room\'s own script)');
	if (flags.commands || flags.arms.length) fail('--player model makes its own room lines and arms: give --jar, not --commands or --arm');
	if (!flags.jar || !existsSync(flags.jar)) fail('--player model needs --jar JAR');
	// --provider claude plays the model rooms with Claude, signed in from --claude-auth (one CLAUDE_CODE_OAUTH_TOKEN=... line).
	const provider = flags.provider ?? 'codex';
	if (!['codex', 'claude'].includes(provider)) fail('--provider takes codex or claude');
	// Several sign-ins (comma-separated, or --codex-auth given more than once) are taken in turn, room by room.
	const authFiles = String((provider === 'claude' ? flags.claudeAuth ?? process.env.ROOM_BATCH_CLAUDE_AUTH : flags.codexAuth ?? process.env.ROOM_BATCH_CODEX_AUTH) ?? '').split(',').map(item => item.trim()).filter(Boolean);
	if (!authFiles.length || authFiles.some(file => !existsSync(file))) fail(provider === 'claude' ? '--provider claude needs the Claude sign-in file: --claude-auth FILE or ROOM_BATCH_CLAUDE_AUTH'
		: '--player model needs the Codex sign-in file: --codex-auth FILE[,FILE] or ROOM_BATCH_CODEX_AUTH');
	const roomsFile = path.resolve(flags.aiRooms ?? path.join(root, 'scripts/quality/ai-rooms.json'));
	try {
		const chosen = selectAiRooms(JSON.parse(readFileSync(roomsFile, 'utf8')).scenarios, flags.rooms);
		commandsText = aiRoomCommands({ scenarios: chosen, roomsPath: roomsFile, repeats: Number(flags.repeats ?? 1), script: !flags.noScript, authFiles: authFiles.map(file => path.resolve(file)), model: flags.model ?? null, provider });
	} catch (error) { fail(error.message); }
	flags.arms = [{ name: AI_ARM, jar: flags.jar }, ...(flags.noScript ? [] : [{ name: SCRIPT_ARM, jar: flags.jar }])];
}
if (!(flags.commands || commandsText) || !flags.out || !flags.arms.length) fail('--commands, --out and at least one --arm are required');
const poolName = flags.pool ?? 'boat';
if (!['boat', 'windows'].includes(poolName)) fail('--pool is boat or windows');
let windowsHosts = null;
if (poolName === 'windows') { try { windowsHosts = parseWindowsHosts(process.env.ROOM_BATCH_WINDOWS); } catch (error) { fail(error.message); } }
const slotCount = windowsHosts ? windowsHosts.reduce((total, item) => total + item.slots, 0) : 50;
for (const arm of flags.arms) {
	if (!/^[A-Za-z0-9_-]+$/.test(arm.name) || !arm.jar) fail(`--arm wants NAME=JAR, got ${arm.name}=${arm.jar}`);
	if (!existsSync(arm.jar)) fail(`no jar at ${arm.jar}`);
}
// Compared ignoring case: Windows folders do, so arms A and a would share one jar and one output folder.
if (new Set(flags.arms.map(arm => arm.name.toLowerCase())).size !== flags.arms.length) fail('arm names repeat (ignoring case)');
const machines = String(flags.machines ?? process.env.ROOM_BATCH_MACHINES ?? '').split(',').map(item => item.trim()).filter(Boolean);
if (machines.some(item => !/^[A-Za-z0-9][A-Za-z0-9_-]*$/.test(item))) fail('--machines wants sandbox ids separated by commas');
if (machines.length && (flags.ephemeral || windowsHosts)) fail('--machines goes with neither --ephemeral nor --pool windows');
const vmCap = windowsHosts ? slotCount : 200;
const vms = Number(flags.vms ?? (windowsHosts ? slotCount : machines.length || 1));
if (!Number.isInteger(vms) || vms < 1 || vms > vmCap) fail(`--vms wants 1 to ${vmCap}`);
if (machines.length && vms > machines.length) fail(`--vms ${vms} is more than the ${machines.length} machines named with --machines`);
const warmPool = !windowsHosts && !flags.ephemeral;
const deleteStarted = flags.deleteStarted === true || /^(1|true|yes|on)$/i.test(String(process.env.ROOM_BATCH_DELETE_STARTED ?? '').trim());
if (deleteStarted && (!warmPool || machines.length)) fail('--delete-started goes with the warm boat pool only (not --ephemeral, --machines or --pool windows)');
const snapshot = flags.snapshot ?? process.env.ROOM_BATCH_SNAPSHOT;
const type = flags.type ?? process.env.ROOM_BATCH_TYPE ?? 'default';
const roomTimeoutMs = Number(flags.roomTimeout ?? 40) * 60_000;
const valid = flags.valid === undefined ? null : Number(flags.valid);
if (valid !== null && (!Number.isInteger(valid) || valid < 1)) fail('--valid wants a whole number of 1 or more');
// Replays would be read in the order machines happened to settle them, so timing could choose the pairs after the plan.
if (valid !== null && flags.card !== undefined) fail('--valid and --card do not go together: under a card the copies are read in a fixed order and a replay would land out of place, so list enough copies for the card\'s maxPairs instead of topping up');
const idleTtlMinutes = Number(flags.idleTtl ?? process.env.ROOM_BATCH_IDLE_TTL_MIN ?? 60);
if (!Number.isFinite(idleTtlMinutes) || idleTtlMinutes < 5 || idleTtlMinutes > 30 * 24 * 60) fail('--idle-ttl wants 5 to 43200 minutes');
const startsPerMinute = Number(process.env.ROOM_BATCH_STARTS_PER_MINUTE ?? 20);
if (!Number.isInteger(startsPerMinute) || startsPerMinute < 1) fail('ROOM_BATCH_STARTS_PER_MINUTE wants a whole number of at least 1');
const extraStarts = extraStartsWanted(flags.extraStarts);
commandsText ??= await readFile(flags.commands, 'utf8');
const parsedRooms = parseCommands(commandsText, flags.arms.map(arm => arm.name));
for (const { room, lines } of parsedRooms) for (const { arm, env } of lines) {
	try { refuseRetiredArmSwitches({ env }); } catch (error) { fail(`Room ${room} arm ${arm}: ${error.message}`); }
}
// The real model's rooms play at 20: its timeouts are wall time.
const { sped: spedUp, uneven } = flags.player === undefined ? applyPlayRate(parsedRooms) : { sped: [], uneven: [] };
const out = path.resolve(flags.out);
// --card CARD.json --new ARM --old ARM: the batch plays under a test card (verdict.mjs). Copies play interleaved across
// rooms (A.c1, B.c1, A.c2, ...), the verdict is judged as rooms come home, and once it is reached no room starts.
let card = null;
if (flags.card !== undefined) {
	let cardJson;
	try { cardJson = await loadCard(flags.card); } catch (error) { fail(`--card ${flags.card}: ${error.message}`); }
	const problems = roomCardProblems(cardJson, { arms: flags.arms.map(arm => arm.name), newArm: flags.new, oldArm: flags.old, rooms: parsedRooms });
	if (problems.length) fail(`--card ${flags.card}:\n  ${problems.join('\n  ')}`);
	card = { json: cardJson, newArm: flags.new, oldArm: flags.old };
	console.log(planText(cardJson).text);
} else if (flags.new !== undefined || flags.old !== undefined) fail('--new and --old go with --card');
// Without a card, --valid or --play-all, a comparison stops playing a room's copies once its answer is clear
// (lib/settle.mjs); its copies then play interleaved, so every room is looked at early.
const settle = settlesRooms({ card, valid, playAll: flags.playAll, player: flags.player, jars: flags.arms.map(arm => createHash('sha256').update(readFileSync(arm.jar)).digest('hex')), rooms: parsedRooms });
const rooms = card || settle ? interleaveCopies(parsedRooms) : parsedRooms;

// Local files a line names by absolute path travel with the batch; repository paths resolve inside the code root.
const inputs = [];
for (const room of rooms) for (const line of room.lines) for (const value of [...line.args, ...Object.values(line.env)]) {
	if (path.isAbsolute(value) && existsSync(value) && statSync(value).isFile() && !inputs.some(input => input.local === value)) inputs.push({ local: value, name: `${inputs.length + 1}-${path.basename(value)}` });
}
const rewrite = (value, layout) => layout.inputs[value] ?? value;

const code = execFileSync('git', ['-C', root, 'rev-parse', flags.code ?? 'HEAD'], { encoding: 'utf8' }).trim();
const sha256 = file => createHash('sha256').update(readFileSync(file)).digest('hex');
const batch = { player: flags.player ?? 'script', name: flags.name ?? `room-batch-${new Date().toISOString().slice(0, 16).replace(/[-:T]/g, '')}`, pool: poolName, code, snapshot: windowsHosts ? null : snapshot, type: windowsHosts ? null : type, vms, roomTimeoutMs, warmPool, playRate: Object.fromEntries(spedUp.map(room => [room, 60])), keepWorlds: flags.keepWorlds === true,
	arms: flags.arms.map(arm => ({ name: arm.name, jar: path.basename(arm.jar), sha256: sha256(arm.jar) })), rooms: rooms.map(room => room.room), inputs: inputs.map(input => input.name),
	card: card ? { file: path.basename(flags.card), newArm: card.newArm, oldArm: card.oldArm } : null };
const where = windowsHosts ? `${vms} room slots on ${windowsHosts.length} Windows PCs` : `${vms} ${type} machines from ${snapshot ?? '(no snapshot)'}`;
console.log(`${batch.name}: ${rooms.length} rooms x ${flags.arms.length} arms, ${where}, code ${code.slice(0, 8)}`);
for (const pc of windowsHosts ?? []) if (pc.cutoffAt != null) console.log(pc.cutoffAt <= Date.now() ? `${pc.host}: inside its closed window ${pc.cutoff}, so it plays no room in this batch` : `${pc.host}: no room starts after ${new Date(pc.cutoffAt).toString().slice(0, 21)} (cutoff ${pc.cutoff}, in ${Math.round((pc.cutoffAt - Date.now()) / 60_000)} min); a room still playing there then is stopped and re-queued on another PC`);
if (settle && rooms.length > new Set(rooms.map(room => repeatGroup(room.room))).size) console.log(`a room stops once its answer is clear: ${SAME_AFTER} valid copies the same on every arm, or ${DIFFERENT_AFTER} cleanly different (--play-all plays every copy)`);
if (spedUp.length) console.log(`${spedUp.length} of ${rooms.length} rooms name no speed and play at 60 ticks per second: their fixture was shown to play the same game there (lib/play-rate.mjs); FIXTURE_TICK_RATE=20 in a line keeps it at 20`);
if (uneven.length) console.log(`WARNING: ${uneven.join(', ')}: the arms play at different speeds (one line names FIXTURE_TICK_RATE and another does not, or names another)`);
if (flags.dryRun) { for (const room of rooms) for (const line of room.lines) console.log(`  ${room.room} [${line.arm}] ${Object.entries(line.env).map(([k, v]) => `${k}=${v}`).join(' ')} node ${line.args.join(' ')}`); process.exit(0); }
if (!windowsHosts && !snapshot && !machines.length) fail('--snapshot or ROOM_BATCH_SNAPSHOT names the saved image (make it with room-image.mjs)');
const serverMods = [];
if (!flags.noLithium) {
	const jar = await lithiumJar(targetProperties(root)).catch(error => fail(`Lithium: ${error.message} (or pass --no-lithium)`));
	// Named as is (no number prefix): the machine puts the file into mods/ under this name, and done.json reads the mod
	// id from it.
	inputs.push({ local: jar, name: path.basename(jar) });
	serverMods.push(jar);
}
batch.inputs = inputs.map(input => input.name);
batch.serverMods = serverMods.map(file => path.basename(file));
await mkdir(out, { recursive: true });
if ((await readdir(out)).length) fail(`${out} is not empty: use a fresh output folder`);
// The exit-code rooms' pass rules, as the merge reads them now: a later reading judges by these, not its own checkout's.
batch.roomRules = await freezeRoomRules(out);
await writeFile(path.join(out, 'commands.txt'), commandsText);
// The commit the rooms play, readable while the batch plays (verdict.mjs reads each line's fixture at it).
await writeFile(path.join(out, 'code.txt'), `${code}\n`);
if (card) await writeFile(path.join(out, 'card.json'), `${JSON.stringify(card.json, null, 1)}\n`);

let signInWatch;
const work = await mkdtemp(path.join(os.tmpdir(), 'room-batch-'));
try {
	const jars = Object.fromEntries(flags.arms.map(arm => [arm.name, path.resolve(arm.jar)]));
	const helper = path.join(root, 'scripts/quality/lib/room-batch-remote.mjs');
	let bundle;
	if (windowsHosts) {
		// A Windows PC unpacks with its own tar, which has no zstd: the code goes up as a gzip tar, the helper, jars and inputs
		// as their own files (windows-pool.mjs).
		const codeTar = path.join(work, 'code.tar');
		const present = execFileSync('git', ['-C', root, 'ls-tree', '--name-only', code, '--', ...BUNDLE_PATHS], { encoding: 'utf8' })
			.split('\n').map(line => line.trim()).filter(Boolean);
		execFileSync('git', ['-C', root, 'archive', '--format=tar', '-o', codeTar, code, ...present]);
		execFileSync('tar', ['-C', root, '-rf', codeTar, 'coordinator/node_modules']);
		execFileSync('gzip', ['-1', codeTar]);
		bundle = { codeTar: `${codeTar}.gz`, helper, jars, inputs };
		console.log(`code ${(statSync(bundle.codeTar).size / 2 ** 20).toFixed(1)} MB (gzip)`);
	} else {
		bundle = await buildBundle({ root, ref: code, jars, inputs, helper, work });
		console.log(`bundle ${(statSync(bundle.file).size / 2 ** 20).toFixed(1)} MB (${bundle.unpack.split(' ')[0]})`);
	}

	const controller = new AbortController();
	let stopping = false;
	for (const name of ['SIGINT', 'SIGTERM']) process.on(name, () => {
		if (stopping) return;
		stopping = true;
		console.log(`${name}: stopping, ${windowsHosts ? 'killing every room of this batch' : warmPool ? 'killing every room and giving the machines back to the warm pool' : 'deleting every machine of this batch'}`);
		controller.abort();
	});

	const logFile = path.join(out, 'batch.log');
	// A failed log write (a full disk) must never end the process before the machines are deleted.
	const log = async message => { const line = `${new Date().toISOString()} ${message}`; console.log(line); await writeFile(logFile, line + '\n', { flag: 'a' }).catch(() => {}); };
	const pool = windowsHosts ? windowsPool({ hosts: windowsHosts, batchName: batch.name, bundle, log })
		: warmPool ? warmBoatPool({ snapshot, type, ttlSeconds: 7200, idleTtlSeconds: Math.round(idleTtlMinutes * 60), startsPerMinute, extraStarts, deleteStarted, machines: machines.length ? machines : null, batch: batch.name, bundle, log })
		: boatPool({ snapshot, type, ttlSeconds: 7200, namePrefix: batch.name, bundle, log });
	const began = new Date().toISOString();
	// A model batch stops at the first fetched room whose Codex sign-in was refreshed: the rotation can sign out every other
	// copy, so no further room may play on it. The rooms that had not finished read LOST (batch stopped).
	let signInStop = null;
	signInWatch = flags.player === 'model' ? setInterval(async () => {
		if (signInStop || controller.signal.aborted) return;
		const room = await findRefreshedSignIn(path.join(out, 'rooms'));
		if (!room) return;
		signInStop = room;
		await log(`room ${room}: Codex refreshed its sign-in; stopping the batch`);
		controller.abort();
	}, 5_000) : null;
	// The boat poll waits for the room's end itself; a Windows poll answers at once, so it gets a pause between asks.
	const cardRun = card ? { watch: cardWatch({ card: card.json, newArm: card.newArm, oldArm: card.oldArm, out, log }), line: report => cardLine(report, card.json) } : null;
	const result = await runBatch({ batch, rooms, arms: flags.arms, pool, vms, out, roomTimeoutMs, log, rewrite, signal: controller.signal, valid, keepWorlds: flags.keepWorlds === true, serverMods, card: cardRun, settle, ...(flags.playAll ? { barrenAfter: null } : {}), ...(windowsHosts ? { pollMs: 10_000 } : {}) });
	if (result.verdict) await writeFile(path.join(out, 'verdict.json'), `${JSON.stringify(result.verdict, null, 1)}\n`);
	await writeFile(path.join(out, 'batch.json'), JSON.stringify({ ...batch, began, ended: new Date().toISOString(), wallSeconds: result.wallSeconds,
		switches: Object.fromEntries(Object.entries(result.merged ?? {}).map(([arm, entry]) => [arm, entry.summary?.switches ?? null])), outcomes: result.outcomes, verdict: result.verdict, settled: result.settled, barren: result.barren, topUps: result.topUps, cost: result.cost, machines: result.machines }, null, 2) + '\n');
	await writeFile(path.join(out, 'summary.txt'), result.text + '\n');
	console.log(result.text);
	const leftover = result.machines.filter(vm => !vm.destroyed && !vm.returned);
	const reused = result.machines.filter(vm => vm.reused).length;
	if (warmPool) console.log(`machines: ${reused} reused from the warm pool, ${result.machines.length - reused} started; ${result.machines.filter(vm => vm.returned).length} back in the pool, ${result.machines.filter(vm => vm.destroyed).length} deleted`);
	if (result.barren) process.exitCode = 5;
	if (controller.signal.aborted) process.exitCode = 130;
	if (signInStop) { console.error(`STOPPED: Codex refreshed the sign-in in room ${signInStop}; check the account before another model batch`); process.exitCode = 4; }
	if (leftover.length) { console.error(`NOT DELETED: ${leftover.map(vm => vm.id).join(', ')} (${windowsHosts ? `kill its room and delete C:/aa-runs/batches/${batch.name} on that PC` : 'delete them with boat delete ID --yes'})`); process.exitCode = 3; }
} finally { if (signInWatch) clearInterval(signInWatch); await rm(work, { recursive: true, force: true }); }
