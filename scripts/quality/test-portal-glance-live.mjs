#!/usr/bin/env node
// Provider-free check that the plan memory keeps a lit Nether portal lit after a look that cannot see inside it:
//   node scripts/quality/test-portal-glance-live.mjs OUT_DIR [JAR]
// A lit 2x3 portal stands on a stone deck at y150. Each case starts a fresh memory, looks at the portal from the front
// (the memory records it lit), then from one glance side, and reads the plan check frame:lit and the route line from the
// real observations, through this checkout's coordinator code (observation-adapter, plan-checks, skill-fits):
//   west        in the frame's plane on its low-x side, raised on a one-block pillar and looking down at it, so the top
//               row and the near column show while the inside stays hidden (a level look along the plane sees one column
//               only, and the mod reports no frame from one side); spots are tried nearest first until one reports the
//               frame unlit at the same corner. The mod fits that partial view to a 3x3 frame sharing the lit frame's
//               corner, so the unlit row lands on the lit one as in the 6 Dec games. From the high-x side the wider fit
//               grows toward the viewer and moves the corner, so that side never touches the lit row and is not a case.
//   out         control: the portal is put out (inside set to air) and looked at from the front; frame:lit must turn
//               false, so a fix cannot pass by never forgetting
// A glance case passes when frame:lit still holds; it is not exercised (INVALID) when the front look never recorded the
// portal lit or the glance never reported the same frame unlit. No model call is made.
// Launch under slot.sh live with ARENA_HEADLESS_SERVER_TEMPLATE (or the worktree's server-template) and JAVA_HOME set.
import { mkdir, readdir } from 'node:fs/promises';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { boot, unshownTickRate } from './watch-replay.mjs';
import { finishRun, EDIT_LOOP_HELP, FIXTURE_OUTCOME_HELP } from './lib/fixture-run.mjs';
import { MOD_JAR } from './mod-jar.mjs';
import { adaptObservation } from '../../coordinator/src/observation-adapter.mjs';
import { emptyKnown, evaluatePlanCheck, rememberPlanFacts } from '../../coordinator/src/plan-checks.mjs';
import { routeLine } from '../../coordinator/src/skill-fits.mjs';

const USAGE = 'Usage: test-portal-glance-live.mjs OUT_DIR [JAR] under slot.sh live with JAVA_HOME';
if (process.argv.includes('--help')) { console.log(`${USAGE}\n${EDIT_LOOP_HELP}\n${FIXTURE_OUTCOME_HELP}`); process.exit(0); }
const root = fileURLToPath(new URL('../..', import.meta.url));
const [outArg, jarArg] = process.argv.slice(2);
const template = process.env.ARENA_HEADLESS_SERVER_TEMPLATE ?? path.join(root, 'server-template'), port = Number(process.env.SLOT_PORT_BASE);
if (!outArg || !port || !process.env.JAVA_HOME) { console.error(USAGE); process.exit(2); }
const out = path.resolve(outArg);
await mkdir(out, { recursive: true });
if ((await readdir(out)).length) throw new Error('Use a fresh output directory');
const AGENT = 'Glance';
const ow = 'execute in minecraft:overworld run';
// The frame: obsidian x 0..3, y 150..154 at z 20; the portal fills x 1..2, y 151..153.
const FRAME = { x0: 0, x1: 3, y0: 150, y1: 154, z: 20 };
const FRONT = [1.5, 150, 25.5, 180, 0];
// Feet positions in the frame's plane; the body stands on a stone pillar under the feet and looks at the frame's middle.
const facing = (x, y, z) => {
	const dx = 2 - x, dy = 152.5 - (y + 1.62), dz = 20.5 - z;
	return [x, y, z, Math.round(Math.atan2(-dx, dz) * 180 / Math.PI), Math.round(-Math.atan2(dy, Math.hypot(dx, dz)) * 180 / Math.PI)];
};
const SPOTS = {
	west: [[-1.5, 155], [-1.5, 156], [-2.5, 155], [-2.5, 156], [-3.5, 157], [-1.5, 157], [-0.5, 156], [-4.5, 158]].map(([x, y]) => facing(x, y, 20.5)),
};
const rows = [];
let s = null;
const brief = (o) => (o?.sighted?.portalFrames ?? []).map((f) => ({ x: f.x, y: f.y, z: f.z, axis: f.axis, obsidian: f.obsidian, lit: f.lit, unseenInterior: f.unseenInterior ?? 0, missingSeen: (f.missing ?? []).map((c) => c?.[3]) }));
const ourFrame = (f) => f.axis === 'x' && f.z === FRAME.z && f.y >= FRAME.y0 && f.y <= FRAME.y1 && f.x >= FRAME.x0 && f.x <= FRAME.x1;
async function look([x, y, z, yaw, pitch]) {
	await s.command(`${ow} fill ${Math.floor(x)} 150 ${Math.floor(z)} ${Math.floor(x)} ${y - 1} ${Math.floor(z)} minecraft:stone`);
	await s.command(`${ow} tp ${AGENT} ${x} ${y} ${z} ${yaw} ${pitch}`);
	await s.idleSleep(1200);
}
async function clearPillars() { await s.command(`${ow} fill -8 150 20 -1 160 20 minecraft:air`); await s.command(`${ow} fill 4 150 20 12 160 20 minecraft:air`); }
// Up to `tries` fresh observations from where the body stands, each remembered as the coordinator does; stops at the first
// whose frame rows satisfy `until`.
async function observeInto(known, tries, until) {
	const seen = [];
	for (let i = 0; i < tries; i++) {
		const o = adaptObservation(await s.observe());
		rememberPlanFacts(known, o);
		const frames = brief(o);
		seen.push(frames);
		if (until(frames)) return { o, seen, hit: true };
		await s.idleSleep(400);
	}
	return { o: null, seen, hit: false };
}
async function lightPortal() {
	await s.command(`${ow} fill ${FRAME.x0} ${FRAME.y0} ${FRAME.z} ${FRAME.x1} ${FRAME.y1} ${FRAME.z} minecraft:obsidian`);
	await s.command(`${ow} fill 1 151 ${FRAME.z} 2 153 ${FRAME.z} minecraft:nether_portal[axis=x]`);
}
async function runCase(name) {
	const startedAt = Date.now();
	const row = { name, startedAt };
	try {
		await lightPortal();
		const known = emptyKnown();
		await clearPillars();
		await look(FRONT);
		const front = await observeInto(known, 6, (frames) => frames.some((f) => ourFrame(f) && f.lit));
		row.front = front.seen.at(-1);
		if (!front.hit) { row.notExercised = 'the front look never reported the portal lit'; return; }
		// The memory keys a frame by its corner and axis. A look that fits the seen obsidian to another corner (a wider
		// frame one block over) makes a second row and never touches the lit one, so only a same-corner unlit row exercises
		// the merge; the 6 Dec flips were all same-corner.
		const lit = front.seen.at(-1).find((f) => ourFrame(f) && f.lit);
		const same = (f) => f.x === lit.x && f.y === lit.y && f.z === lit.z && f.axis === lit.axis;
		if (name === 'out') await s.command(`${ow} fill 1 151 ${FRAME.z} 2 153 ${FRAME.z} minecraft:air`);
		row.tried = [];
		let glance = null;
		for (const spot of name === 'out' ? [FRONT] : SPOTS[name]) {
			await look(spot);
			glance = await observeInto(known, 3, (frames) => frames.some((f) => same(f) && !f.lit));
			row.tried.push({ spot, seen: glance.seen });
			if (glance.hit) { row.spot = spot; break; }
		}
		if (!glance?.hit) { row.notExercised = `no ${name} look reported the same frame unlit`; return; }
		const o = glance.o;
		row.frameLit = evaluatePlanCheck('frame:lit', o, known).ok;
		row.known = known.frames;
		row.route = routeLine({ observation: o, known, evaluate: evaluatePlanCheck });
		row.pass = name === 'out' ? row.frameLit === false : row.frameLit === true;
		if (!row.pass) row.failReason = name === 'out' ? 'a portal put out still read as lit' : `after the ${name} look the memory read the lit portal as unlit`;
	} catch (error) {
		row.error = String(error?.stack ?? error);
	} finally {
		row.finishedAt = Date.now();
		rows.push(row);
	}
}
try {
	s = await boot(out, { jar: path.resolve(jarArg ?? path.join(root, MOD_JAR)), template, port, world: null, seed: '20261024', tickRate: unshownTickRate('it stands still and reads observations; no A/B has shown it at 60 TPS') });
	await s.command(`${ow} forceload add -48 -48 48 48`);
	await s.command(`${ow} fill -2 149 -2 2 149 2 minecraft:stone`); await s.command(`${ow} fill -2 150 -2 2 152 2 minecraft:air`);
	let e = null;
	for (let attempt = 0; attempt < 3 && !e; attempt++) {
		const registered = s.inbox.wait('agent_registered', () => true, 45000).catch(() => null);
		await s.command(`execute positioned 0.5 150 0.5 run mineagen summon gpt-6.1-sol low ${AGENT}`);
		e = await registered;
	}
	if (!e) throw new Error('agent never registered');
	s.record = { ...(e.payload.record ?? e.payload), agentId: e.agentId };
	await s.bridge.send('agent_ready', s.record.agentId, { goalRevision: s.record.goalRevision, reconciled: false });
	const started = s.inbox.wait('goal_control', (g) => g.payload.operation === 'start');
	await s.command(`mineagen start ${AGENT} Survive for 1200 seconds.`);
	s.record.goalRevision = (await started).payload.goalRevision;
	await s.bridge.send('agent_ready', s.record.agentId, { goalRevision: s.record.goalRevision, reconciled: false });
	await s.command('time set 1000'); await s.command('gamerule minecraft:advance_time false'); await s.command('difficulty peaceful');
	await s.command(`gamemode survival ${AGENT}`); await s.command(`clear ${AGENT}`);
	await s.command(`effect give ${AGENT} minecraft:resistance 1200 4 true`);
	await s.command(`${ow} fill -8 149 12 12 149 30 minecraft:stone`); await s.command(`${ow} fill -8 150 12 12 160 30 minecraft:air`);
	await s.idleSleep(2000);
	for (const name of ['west', 'out']) await runCase(name);
} catch (error) {
	rows.push({ name: 'setup', startedAt: Date.now(), finishedAt: Date.now(), error: String(error?.stack ?? error) });
} finally {
	await s?.stop().catch(() => {});
}
const report = await finishRun(rows, { file: path.join(out, 'result.json'), planned: 2, hits: false });
console.log(report.line ?? '');
process.exit(report.exitCode);
