#!/usr/bin/env node
import { writeFile, open } from 'node:fs/promises';
import { resolve, join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { MultiplexedServerBridge } from '../../coordinator/src/protocol-v2.mjs';
import { HeadlessRconClient } from '../../coordinator/src/headless-rcon.mjs';
import { MOD_JAR } from './mod-jar.mjs';
import { Inbox, connectRcon, handRolledTickRate, stageFlatServer } from './lib/fixture-play.mjs';

const root = fileURLToPath(new URL('../..', import.meta.url));
const jarPath = resolve(process.env.ARENA_JAR ?? join(root, MOD_JAR));
const out = resolve(process.argv[2] ?? 'runtime/knockback-edge-live');
const template = process.env.ARENA_HEADLESS_SERVER_TEMPLATE;
if (!template || !process.env.SLOT_PORT_BASE) throw new Error('Set ARENA_HEADLESS_SERVER_TEMPLATE and launch under slot.sh live');
const port = Number(process.env.SLOT_PORT_BASE), server = join(out, 'server');
const { secret, log, child } = await stageFlatServer({ out, template, jar: jarPath, port, properties: (port, secret) => `online-mode=false\nserver-ip=127.0.0.1\nserver-port=${port + 2}\nenable-rcon=true\nrcon.ip=127.0.0.1\nrcon.port=${port + 1}\nrcon.password=${secret}\nlevel-name=world\nlevel-seed=20261021\nlevel-type=minecraft:flat\ngenerator-settings={"layers":[{"block":"minecraft:bedrock","height":1},{"block":"minecraft:stone","height":3}],"biome":"minecraft:plains"}\nspawn-protection=0\nview-distance=6\nsimulation-distance=6\npause-when-empty-seconds=-1\nmax-players=4\ndifficulty=normal\n` });
const sleep = ms => new Promise(r => setTimeout(r, ms));
let rcon, bridge, record, observation, inbox, ordinal = 0;
// FIXTURE_TICK_RATE (test only): setup (reset, tp, settle) runs at 20 TPS; each shot, cancelled walk and the footing move
// run at the fixture rate with their waits in game time (rate.clock.sleep). Each row's tick holds the rates it ran at.
// The cancel lands cancelAfterMs of game time after the frame starts, plus one position read and the cancel message:
// about one tick at 60 TPS against a third of one at 20, a few centimetres of sneak-walk.
let rate;
const agent = 'Bridger';
const footings = [];
const command = async s => {
	if (rcon.state === 'closed') { rcon = new HeadlessRconClient({ host: '127.0.0.1', port: port + 1, password: secret, commandTimeoutMs: 5000 }); await rcon.connect(); }
	return (await rcon.command(s)).text;
};
async function observe() { const seq = observation?.eventSequence ?? 0; const next = inbox.wait('observation', e => e.agentId === record.agentId && e.payload.ready && e.payload.eventSequence > seq); await bridge.send('request_observation', record.agentId, { goalRevision: record.goalRevision }); return (await next).payload; }
function command_(type, args) {
	const id = `kb-${++ordinal}`;
	const payload = { actionId: id, traceId: id, goalRevision: record.goalRevision, actionType: type, arguments: args,
		provenance: { provider: record.provider, model: record.model, reasoningEffort: record.reasoningEffort, serviceTier: record.serviceTier, traceId: id, programId: 'kb-fixture', programVersion: 1, sourceStepId: id, eventSequence: observation?.eventSequence ?? 0 } };
	const done = inbox.wait('action_result', e => e.payload.actionId === id && ['SUCCEEDED', 'FAILED', 'CANCELLED', 'TIMED_OUT'].includes(e.payload.state), 65000)
		.then(async e => { await bridge.send('action_result_ack', record.agentId, { actionId: id, goalRevision: record.goalRevision }); return e.payload; });
	return { id, sent: bridge.send('action_command', record.agentId, payload), done };
}
async function act(type, args) { const c = command_(type, args); await c.sent; return c.done; }
const numbers = text => (/\[([^\]]*)\]/.exec(text)?.[1] ?? '').split(',').map(v => Number(v.trim().replace(/[a-z]$/i, '')));
const pos = async () => { const [x, y, z] = numbers(await command(`data get entity ${agent} Pos`)); return { x, y, z }; };
const round = v => Math.round(v * 100) / 100;
const reset = async () => {
	await command(`fill -8 81 -3 8 83 3 minecraft:air`); await command(`fill -8 80 -3 8 80 3 minecraft:air`);
	await command(`fill -6 80 0 6 80 0 minecraft:stone`);
	await command(`kill @e[type=minecraft:small_fireball]`);
	await command(`extinguish ${agent}`).catch(() => {});
	await command(`effect give ${agent} minecraft:instant_health 1 5 true`);
};
/** Fires a small fireball from 3 blocks on the -z side at the body; returns how far the hit carried it and whether it fell. */
async function shot(label, { sneak = false, wall = false } = {}) {
	await rate.normalRate();
	await reset();
	if (wall) await command(`setblock 0 81 1 minecraft:stone`);
	await command(`tp ${agent} 0.5 81 0.5 -90 10`); await rate.idleSleep(1500);
	const played = await rate.play();
	const hold = sneak ? command_('control', { forward: 0, strafe: 0, jump: false, sneak: true, sprint: false, attack: false, use: false, yaw: -90, pitch: 10, selectedSlot: 0, hand: 'main', ticks: 70 }) : null;
	if (hold) { await hold.sent; await rate.clock.sleep(400); }
	const start = await pos();
	await command(`summon minecraft:small_fireball 0.5 81.9 -2.5 {Motion:[0.0,0.0,0.6],acceleration_power:0.0}`);
	let minY = start.y, far = 0, last = start;
	for (let i = 0; i < 30; i++) { await rate.clock.sleep(100); last = await pos(); minY = Math.min(minY, last.y); far = Math.max(far, Math.hypot(last.x - start.x, last.z - start.z)); }
	if (hold) await hold.done.catch(() => null);
	const tick = await played();
	const result = { label, sneak, wall, start, end: { x: round(last.x), y: round(last.y), z: round(last.z) }, horizontal: round(far), fell: round(start.y - minY), tick };
	// Resistance keeps the body alive, so the room is judged on falls: a block on the open side must hold it on the bridge.
	// Standing and sneaking shots are knockback physics (vanilla pushes either off a one-wide bridge) and are only recorded.
	if (wall) result.pass = result.fell === 0;
	console.log(JSON.stringify(result));
	return result;
}
/** Sneak-walks toward the bridge end (x=7 edge) and cancels the frame mid-way; returns whether the body stayed up. */
async function cancelledSneak(cancelAfterMs) {
	await rate.normalRate();
	await reset();
	await command(`tp ${agent} 4.5 81 0.5 -90 70`); await rate.idleSleep(1500);
	const played = await rate.play();
	const frame = command_('control', { forward: 1, strafe: 0, jump: false, sneak: true, sprint: false, attack: false, use: false, yaw: -90, pitch: 70, selectedSlot: 0, hand: 'main', ticks: 80 });
	await frame.sent;
	// KB_TRACE=1: the body's position every 100 ms of game time through the walk and 2 s after the cancel.
	const trace = process.env.KB_TRACE === '1' ? [] : null;
	const sample = async (phase) => { const p = await pos(); trace.push({ phase, at: Math.round(rate.clock.now()), x: round(p.x), y: round(p.y), sneak: observation?.player?.crouching ?? null, brink: observation?.player?.brink ?? null }); };
	if (trace) { const until = rate.clock.now() + cancelAfterMs; while (rate.clock.now() < until) { await sample('walk'); await rate.clock.sleep(100); } }
	else await rate.clock.sleep(cancelAfterMs);
	const before = await pos();
	await bridge.send('action_cancel', record.agentId, { goalRevision: record.goalRevision, actionId: frame.id });
	const result = await frame.done.catch(e => ({ state: String(e) }));
	if (trace) for (let i = 0; i < 20; i++) { await sample('after'); await rate.clock.sleep(100); }
	else await rate.clock.sleep(2000);
	const after = await pos();
	const tick = await played();
	const row = { cancelAfterMs, xAtCancel: round(before.x), after: { x: round(after.x), y: round(after.y) }, stayed: after.y > 80.5, pass: after.y > 80.5, state: result.state, message: String(result.message ?? '').slice(0, 200), tick, ...(trace ? { trace } : {}) };
	console.log(JSON.stringify(row));
	return row;
}
const results = { footing: {}, shots: [], cancel: [] };
try {
	rcon = await connectRcon(port + 1, secret);
	bridge = new MultiplexedServerBridge({ port, secret }, {}); inbox = new Inbox(bridge);
	rate = handRolledTickRate(text => command(text), bridge, agent);
	bridge.on('observation', e => { if (e.agentId === record?.agentId && e.payload.ready) { observation = e.payload; if (e.payload.player?.footing) footings.push({ attention: e.payload.attention === true, footing: e.payload.player.footing }); } });
	bridge.on('goal_spec_request', e => { bridge.send('goal_spec_proposal', e.agentId, { requestId: e.payload.requestId, summary: 'Controlled live mechanics fixture', predicate: { type: 'survive_duration', ticks: 24000 } }).catch(() => {}); });
	const ready = inbox.wait('ready'); bridge.start(); await ready;
	await bridge.send('catalog_snapshot', 'server', { refreshedAtEpochMs: Date.now(), models: [{ provider: 'codex', model: 'gpt-6.1-sol', id: 'gpt-6.1-sol', displayName: 'Provider-free knockback fixture', reasoningEfforts: ['low'], serviceTiers: ['priority'] }] });
	await command('gamerule minecraft:send_command_feedback false'); await command('time set noon');
	await command('forceload add -32 -32 32 32'); await rate.idleSleep(2000);
	// Floor 22 blocks under the bridge's walking surface, like the fortress bridge the runs fell from.
	await command('fill -16 58 -16 16 58 16 minecraft:stone'); await command('fill -16 59 -16 16 100 16 minecraft:air');
	await command('fill -6 80 0 6 80 0 minecraft:stone');
	const registered = inbox.wait('agent_registered'); console.log(await command(`execute positioned 0.5 81 0.5 run mineagen summon gpt-6.1-sol low ${agent}`));
	const e = await registered; record = { ...(e.payload.record ?? e.payload), agentId: e.agentId };
	await bridge.send('agent_ready', record.agentId, { goalRevision: record.goalRevision, reconciled: false });
	const started = inbox.wait('goal_control', e => e.payload.operation === 'start'); await command(`mineagen start ${agent} Survive for 1200 seconds.`); record.goalRevision = (await started).payload.goalRevision;
	await bridge.send('agent_ready', record.agentId, { goalRevision: record.goalRevision, reconciled: false });
	await command(`gamemode survival ${agent}`);
	await command(`effect give ${agent} minecraft:saturation 1200 4 true`);
	// Resistance 255 absorbs every hit and landing; knockback is applied before damage, so the push is unchanged.
	await command(`effect give ${agent} minecraft:resistance 1200 255 true`);
	await command(`item replace entity ${agent} hotbar.0 with minecraft:cobblestone 64`);

	// 1. Footing beside the bridge, as a terminal move result reports it (looking along the bridge, not down).
	await command(`tp ${agent} -1.5 81 0.5 -90 10`); await rate.idleSleep(1500);
	const moving = await rate.play();
	const moved = await act('move_to', { x: 0.5, y: 81, z: 0.5, tolerance: 0.3, sprint: false });
	results.footing.tick = await moving();
	results.footing.moveResult = /footing \{[^}]*\}/.exec(moved.message ?? '')?.[0] ?? null;

	results.shots.push(await shot('standing'));
	results.shots.push(await shot('sneaking', { sneak: true }));
	results.shots.push(await shot('block on the open side', { wall: true }));
	results.footing.afterHits = footings.filter(f => f.attention).map(f => f.footing).slice(0, 4);

	for (const ms of [2500, 3000, 3500]) results.cancel.push(await cancelledSneak(ms));

	results.summary = {
		moveFooting: results.footing.moveResult,
		attentionFooting: results.footing.afterHits[0] ?? null,
		shots: results.shots.map(s => `${s.label}: pushed ${s.horizontal}, fell ${s.fell}`),
		cancelStayed: `${results.cancel.filter(c => c.stayed).length}/${results.cancel.length}`,
		jar: jarPath,
	};
	results.tick = await rate.report();
	console.log(JSON.stringify(results.summary, null, 2));
} finally {
	await writeFile(join(out, 'knockback-edge.json'), JSON.stringify(results, null, 2)).catch(() => {});
	if (rcon) await command('stop').catch(() => {});
	bridge?.stop(); await rcon?.close();
	await Promise.race([new Promise(r => child.once('exit', r)), sleep(10000)]); if (child.exitCode === null) child.kill('SIGTERM'); await log.close();
}
