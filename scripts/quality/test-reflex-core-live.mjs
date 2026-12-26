#!/usr/bin/env node
// Provider-free check of the reflex core in a real server: this script stands in for the coordinator, installs reflex
// rules over the bridge (as a model's reflexes call would), and verifies what the mod does with them:
//   1. a shield stance raised toward a blaze blocks its fireballs;
//   2. a shield trigger on an incoming skeleton arrow;
//   3. a pickaxe that breaks mid-mining triggers a hotbar swap to the other pickaxe, and the next break uses it;
//   4. low air underwater triggers swim up; 4b. (swimBack) air 10 blocks back along a flooded tunnel is swum back to;
//   5. a running action pauses under a firing (eat) and resumes to success instead of being cancelled;
//   6. a worn pickaxe (tool_low) is swapped for a fresh one from the main inventory through the inventory screen;
//   7. mined drops in view are walked to and picked up between and during break actions;
//   8. a full inventory fires a stop rule mid-walk: the body holds, the walk is cancelled (as the coordinator does), and
//      the report asks to wake the model.
//   9. a meal that starts facing a crafting table (mid bread craft at it) turns away and eats, and the craft finishes.
//  10. (eatBerries, eatCarrots, eatBread) a hungry body that looks at ground its food grows on eats it and plants nothing.
// Always launch under slot.sh live; ports come from SLOT_PORT_BASE. Operator commands build fixtures and spawn mobs only.
// FIXTURE_TICK_RATE (test only): each check's setup (building, items, rules) runs at 20 TPS; its play, from the summon,
// teleport into water or first action to its last read, runs at the fixture rate with its windows in game time (now,
// rate.clock.sleep). results[name].tick holds the rates.
import { writeFile } from 'node:fs/promises';
import { resolve, join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { spawn } from 'node:child_process';
import { MultiplexedServerBridge } from '../../coordinator/src/protocol-v2.mjs';
import { HeadlessRconClient } from '../../coordinator/src/headless-rcon.mjs';
import { normalizeReflexEntries } from '../../coordinator/src/reflexes.mjs';
import { MOD_JAR } from './mod-jar.mjs';
import { Inbox, connectRcon, handRolledTickRate, stageFlatServer, waitChildExit } from './lib/fixture-play.mjs';
import { requiredDeathCount } from './lib/damage-counter.mjs';
import { unshownTickRate } from './watch-replay.mjs';

const root = fileURLToPath(new URL('../..', import.meta.url));
const out = resolve(process.argv[2] ?? 'runtime/reflex-core-live');
const template = process.env.ARENA_HEADLESS_SERVER_TEMPLATE;
if (!template || !process.env.SLOT_PORT_BASE) throw new Error('Set ARENA_HEADLESS_SERVER_TEMPLATE and launch under slot.sh live');
const jar = resolve(process.env.ARENA_JAR ?? join(root, MOD_JAR));
const port = Number(process.env.SLOT_PORT_BASE), server = join(out, 'server');
const { secret, log, child } = await stageFlatServer({ out, template, jar: jar, port, properties: (port, secret) => `online-mode=false\nserver-ip=127.0.0.1\nserver-port=${port + 2}\nenable-rcon=true\nrcon.ip=127.0.0.1\nrcon.port=${port + 1}\nrcon.password=${secret}\nlevel-name=world\nlevel-seed=20261018\nlevel-type=minecraft:flat\ngenerator-settings={"layers":[{"block":"minecraft:bedrock","height":1},{"block":"minecraft:stone","height":3}],"biome":"minecraft:plains"}\nspawn-protection=0\nview-distance=5\nsimulation-distance=5\npause-when-empty-seconds=-1\nmax-players=4\nspawn-monsters=false\n` });
const sleep = (ms) => new Promise((done) => setTimeout(done, ms));


let rcon, bridge, record, observation, inbox, revision = 0, ordinal = 0, rate;
const now = () => rate.clock.now();
const agent = 'Reflex';
const timeline = [];
const command = async (text) => {
	if (rcon.state === 'closed') { rcon = new HeadlessRconClient({ host: '127.0.0.1', port: port + 1, password: secret, commandTimeoutMs: 5000 }); await rcon.connect(); }
	return (await rcon.command(text)).text;
};
async function observe() {
	const sequence = observation?.eventSequence ?? 0;
	const next = inbox.wait('observation', (event) => event.agentId === record.agentId && event.payload.ready && event.payload.eventSequence > sequence);
	await bridge.send('request_observation', record.agentId, { goalRevision: record.goalRevision });
	return (await next).payload;
}
/** As the coordinator sends a model's rules: normalized by reflexes.mjs, the complete set, a new revision. */
async function setReflexes(rules) {
	revision += 1;
	await bridge.send('reflex_update', record.agentId, { revision, rules: normalizeReflexEntries(rules), yield: false });
	for (let index = 0; index < 40; index += 1) { const o = await observe(); if (o.reflexes?.revision === revision) return o; await sleep(100); }
	throw new Error(`reflex revision ${revision} never echoed`);
}
function startAction(type, args) {
	const id = `reflex-${++ordinal}`;
	const payload = { actionId: id, traceId: id, goalRevision: record.goalRevision, actionType: type, arguments: args,
		provenance: { provider: record.provider, model: record.model, reasoningEffort: record.reasoningEffort, serviceTier: record.serviceTier, traceId: id, programId: 'reflex-fixture', programVersion: 1, sourceStepId: id, eventSequence: observation?.eventSequence ?? 0 } };
	const result = inbox.wait('action_result', (event) => event.payload.actionId === id && ['SUCCEEDED', 'FAILED', 'CANCELLED', 'TIMED_OUT'].includes(event.payload.state), 90000)
		.then(async (event) => { await bridge.send('action_result_ack', record.agentId, { actionId: id, goalRevision: record.goalRevision }); return event.payload; });
	return bridge.send('action_command', record.agentId, payload).then(() => ({ id, result }));
}
const events = (o, id) => (o.reflexes?.events ?? []).filter((event) => event.id === id);
const health = (o) => o.player?.health;

const results = {};
const only = (process.env.REFLEX_ONLY ?? '').split(',').filter(Boolean);
let o;
try {
	rcon = await connectRcon(port + 1, secret);
	bridge = new MultiplexedServerBridge({ port, secret }, {}); inbox = new Inbox(bridge);
	rate = handRolledTickRate(text => command(text), bridge, agent, { tickRate: unshownTickRate('it already fails at 20 TPS, so an A/B cannot show the same game at 60') });
	bridge.on('observation', (event) => {
		if (event.agentId !== record?.agentId || !event.payload.ready) return;
		observation = event.payload;
		const firing = event.payload.reflexes?.firing;
		timeline.push({ at: now(), firing: firing?.id ?? null, action: event.payload.currentAction?.active ? event.payload.currentAction.actionId ?? true : false, health: event.payload.player?.health, incoming: (event.payload.incomingProjectiles ?? []).map((row) => `${row.type}@${row.etaSeconds}`), yaw: event.payload.view?.yaw, air: event.payload.player?.air, y: event.payload.position?.y });
	});
	// Follow goal revisions (the accepted goal spec bumps it); reflex rules are not tied to a revision.
	bridge.on('message', (event) => {
		if (!['observation', 'action_progress', 'heartbeat'].includes(event.type)) console.log(`[in] ${event.type} ${JSON.stringify(event.payload).slice(0, 160)}`);
		const registered = ['agent_registered', 'registry_entry'].includes(event.type) ? { goalRevision: event.payload.goalRevision ?? event.payload.record?.goalRevision, operation: 'registered' } : null;
		const control = registered ?? (event.type === 'goal_control' ? event.payload : event.type === 'conversation_wake' ? event.payload.control : null);
		if (control == null || event.agentId !== record?.agentId || !Number.isSafeInteger(control.goalRevision) || control.goalRevision <= record.goalRevision) return;
		if (['queue', 'dequeue'].includes(control.operation)) return;
		record.goalRevision = control.goalRevision;
		bridge.send('agent_ready', record.agentId, { goalRevision: record.goalRevision, reconciled: false }).catch(() => {});
	});
	bridge.on('goal_spec_request', (event) => { bridge.send('goal_spec_proposal', event.agentId, { requestId: event.payload.requestId, summary: 'Controlled live reflex fixture', predicate: { type: 'survive_duration', ticks: 24000 } }).catch(() => {}); });
	const ready = inbox.wait('ready'); bridge.start(); await ready;
	await bridge.send('catalog_snapshot', 'server', { refreshedAtEpochMs: Date.now(), models: [{ provider: 'codex', model: 'gpt-6.1-sol', id: 'gpt-6.1-sol', displayName: 'Provider-free reflex fixture', reasoningEfforts: ['low'], serviceTiers: ['default'] }] });
	await command('difficulty normal'); await command('gamerule minecraft:send_command_feedback false'); await command('gamerule minecraft:spawn_mobs false');
	await command('time set noon'); await command('forceload add -32 -32 48 48'); await rate.idleSleep(2000);
	await command('fill -24 75 -24 40 95 40 minecraft:air'); await command('fill -24 79 -24 40 79 40 minecraft:stone');
	const registered = inbox.wait('agent_registered'); console.log(await command(`execute positioned 0.5 80 0.5 run mineagen summon gpt-6.1-sol low ${agent}`));
	const summoned = await registered; record = { ...(summoned.payload.record ?? summoned.payload), agentId: summoned.agentId };
	await bridge.send('agent_ready', record.agentId, { goalRevision: record.goalRevision, reconciled: false });
	const started = inbox.wait('goal_control', (event) => event.payload.operation === 'start'); await command(`mineagen start ${agent} Survive for 1200 seconds.`); record.goalRevision = (await started).payload.goalRevision;
	await bridge.send('agent_ready', record.agentId, { goalRevision: record.goalRevision, reconciled: false });
	await rate.idleSleep(2000); await observe();
	await command(`gamemode survival ${agent}`); await command(`clear ${agent}`);
	await command(`effect give ${agent} minecraft:saturation 5 10 true`);

	// 1. Shield stance toward a blaze: the shield is raised while the blaze is near and wears with each blocked fireball.
	if (only.length === 0 || only.includes('blazeShield')) {
		await command(`tp ${agent} 0.5 80 0.5 0 0`); await command(`item replace entity ${agent} weapon.offhand with minecraft:shield`);
		await observe();
		o = await setReflexes([{ id: 'blaze-shield', kind: 'stance', priority: 7, when: { type: 'hostile_near', within: 16, mobs: ['blaze'] }, do: { type: 'shield' }, maxS: 20 }]);
		const healthBefore = health(o);
		const played = await rate.play();
		// 6.5 blocks off: at 9.5 a whole 15 s window of volleys could miss the body (vanilla fireball spread grows with
		// distance), leaving nothing to block and the room failed with no damage taken (main's benchmark: 1 of 10).
		await command('summon minecraft:blaze 0.5 81 6.5');
		await rate.clock.sleep(15000);
		o = await observe();
		const tick = await played();
		const shieldRows = events(o, 'blaze-shield');
		results.blazeShield = { firingNow: o.reflexes?.firing ?? null, events: shieldRows, healthBefore, healthAfter: health(o), tick };
		await command('kill @e[type=minecraft:blaze]'); await command('kill @e[type=minecraft:small_fireball]'); await rate.idleSleep(1500);
		o = await observe();
		const blazeReports = [...events(o, 'blaze-shield'), ...(o.reflexes?.firing?.id === 'blaze-shield' ? [o.reflexes.firing] : [])];
		results.blazeShield.after = events(o, 'blaze-shield');
		results.blazeShield.pass = blazeReports.some((row) => /blocked [1-9]/.test(row.detail ?? '')) || results.blazeShield.firingNow?.detail?.startsWith('blocked');
		// No hit blocked and none taken: the blaze never shot at the body in its window, so the room measured nothing.
		if (!results.blazeShield.pass && tick?.damageTaken === 0) results.blazeShield.notExercised = 'the blaze never hit or was blocked in its 15 s';
		await command(`effect give ${agent} minecraft:instant_health 1 3 true`); await command('fill -24 80 -24 40 95 40 minecraft:air');

	}
	// 1b. The nearest blaze in front does not shoot; another behind does. The raised shield turns to each incoming fireball
	// (as a player does) instead of staying on the nearest mob, so the shots from behind are blocked.
	if (only.length === 0 || only.includes('blazeBehindShield')) {
		await command(`tp ${agent} 0.5 80 0.5 0 0`); await command(`item replace entity ${agent} weapon.offhand with minecraft:shield`);
		await observe();
		o = await setReflexes([{ id: 'blaze-shield', kind: 'stance', priority: 7, when: { type: 'hostile_near', within: 16, mobs: ['blaze'] }, do: { type: 'shield' }, maxS: 20 }]);
		const healthBefore = health(o);
		const from = timeline.length;
		const lastSeq = Math.max(0, ...(o.reflexes?.events ?? []).map((row) => row.seq ?? 0));
		const played = await rate.play();
		await command('summon minecraft:blaze 0.5 81 6.5 {NoAI:1b}');
		// 7.5 blocks behind, not 11.5: there every shot of the window missed in 2 of 10 benchmark runs (no damage, nothing blocked).
		await command('summon minecraft:blaze 0.5 81 -7.5');
		// Prove the rear blaze fired: sample live fireballs north of the body (the side it shoots from).
		let shotSamples = 0;
		for (const end = now() + 15000; now() < end; await rate.clock.sleep(250)) {
			if (/passed/i.test(await command('execute if entity @e[type=minecraft:small_fireball,z=-16,dz=16.4,x=-8,dx=16,y=72,dy=16]'))) shotSamples += 1;
		}
		o = await observe();
		const tick = await played();
		const lowest = Math.min(healthBefore, ...timeline.slice(from).map((row) => row.health).filter(Number.isFinite));
		const rows = [...events(o, 'blaze-shield').filter((row) => row.seq > lastSeq), ...(o.reflexes?.firing?.id === 'blaze-shield' ? [o.reflexes.firing] : [])];
		const blocked = rows.reduce((sum, row) => sum + Number(/blocked (\d+)/.exec(row.detail ?? '')?.[1] ?? 0), 0);
		results.blazeBehindShield = { rows, blocked, shotSamples, healthBefore, lowest, healthAfter: health(o), tick };
		results.blazeBehindShield.pass = shotSamples > 0 && blocked > 0 && lowest >= healthBefore;
		await command('kill @e[type=minecraft:blaze]'); await command('kill @e[type=minecraft:small_fireball]'); await rate.idleSleep(1500);
		await command(`effect give ${agent} minecraft:instant_health 1 3 true`);
		await setReflexes([]);
	}
	// 2. Skeleton: a shield stance while it is near (an arrow from 14 blocks lands about 6 ticks after release, and a vanilla
	// shield needs 5 ticks to come up, so a player raises it beforehand), with an arrow trigger installed beside it.
	if (only.length === 0 || only.includes('arrowShield')) {
		await command('time set midnight');
		await command(`tp ${agent} 0.5 80 0.5 0 0`); await command(`item replace entity ${agent} weapon.offhand with minecraft:shield`);
		o = await setReflexes([
			{ id: 'skeleton-shield', kind: 'stance', priority: 6, when: { type: 'hostile_near', within: 16, mobs: ['skeleton'] }, do: { type: 'shield' }, maxS: 20 },
			{ id: 'arrow-shield', priority: 8, when: { type: 'incoming_projectile', withinS: 2, projectiles: ['arrow'] }, do: { type: 'shield' }, maxS: 3 },
		]);
		const before = health(o);
		const played = await rate.play();
		await command('summon minecraft:skeleton 0.5 80 14.5');
		await rate.clock.sleep(15000);
		o = await observe();
		const tick = await played();
		const current = o.reflexes?.firing;
		results.arrowShield = { firingNow: current ?? null, events: [...events(o, 'skeleton-shield'), ...events(o, 'arrow-shield')], healthBefore: before, health: health(o), tick };
		await command('kill @e[type=minecraft:skeleton]'); await command('kill @e[type=minecraft:arrow]'); await rate.idleSleep(1000);
		o = await observe();
		const rows = [...events(o, 'skeleton-shield'), ...events(o, 'arrow-shield'), ...(current ? [current] : [])];
		results.arrowShield.after = rows;
		results.arrowShield.pass = rows.some((row) => /blocked [1-9]/.test(row.detail ?? ''));
		await command('time set noon');
		await command(`effect give ${agent} minecraft:instant_health 1 3 true`);
		await command(`item replace entity ${agent} weapon.offhand with minecraft:air`);
	}

	// 3. A pickaxe with one use left breaks mid-mining; the trigger swaps to the other pickaxe and the next break uses it.
	if (only.length === 0 || only.includes('toolSwap')) {
		await command(`tp ${agent} 0.5 80 0.5 0 30`);
		// break_block picks the best unworn pick itself; an enchanted held pick is the model's own choice and stays in
		// hand, so the worn pick is the one that breaks (here) or runs low (toolWear) and the reflex gets its turn.
		await command(`item replace entity ${agent} hotbar.0 with minecraft:wooden_pickaxe[damage=58,enchantments={"minecraft:efficiency":1}]`);
		await command(`item replace entity ${agent} hotbar.3 with minecraft:stone_pickaxe`);
		await command(`item replace entity ${agent} hotbar.1 with minecraft:dirt 4`);
		await command('setblock 0 80 2 minecraft:stone'); await command('setblock 0 81 2 minecraft:stone');
		o = await setReflexes([{ id: 'tool-swap', when: { type: 'tool_broke', tool: 'pickaxe' }, do: { type: 'select', tool: 'pickaxe' } }]);
		if (o.inventory?.selectedSlot !== 0) throw new Error(`expected hotbar 0 selected, got ${o.inventory?.selectedSlot}`);
		const played = await rate.play();
		const first = await (await startAction('break_block', { x: 0, y: 81, z: 2, timeoutMs: 15000 })).result;
		await rate.clock.sleep(400);
		o = await observe();
		const afterBreak = o.inventory?.selectedSlot;
		const second = await (await startAction('break_block', { x: 0, y: 80, z: 2, timeoutMs: 15000 })).result;
		o = await observe();
		const tick = await played();
		results.toolSwap = { firstBreak: first.state, selectedAfterBreak: afterBreak, secondBreak: second.state, events: events(o, 'tool-swap'), held: o.inventory?.selectedItem, tick };
		results.toolSwap.pass = first.state === 'SUCCEEDED' && afterBreak === 3 && second.state === 'SUCCEEDED' && events(o, 'tool-swap').some((row) => row.outcome === 'done');

	}
	if (only.length === 0 || only.includes('swimUp')) {
		await command('fill 6 76 6 8 79 8 minecraft:air'); await command('fill 5 75 5 9 75 9 minecraft:stone');
		await command('fill 5 76 5 9 80 5 minecraft:stone'); await command('fill 5 76 9 9 80 9 minecraft:stone'); await command('fill 5 76 5 5 80 9 minecraft:stone'); await command('fill 9 76 5 9 80 9 minecraft:stone');
		await command('fill 6 76 6 8 80 8 minecraft:water');
		o = await setReflexes([{ id: 'air', priority: 9, when: { type: 'air_below', bubbles: 4 }, do: { type: 'swim_up' }, maxS: 8 }]);
		const played = await rate.play();
		await command(`tp ${agent} 7.5 76 7.5 0 0`);
		const deadline = now() + 25000;
		let lowestAir = 300;
		while (now() < deadline) {
			o = await observe();
			lowestAir = Math.min(lowestAir, o.player?.air ?? 300);
			if (events(o, 'air').some((row) => row.outcome === 'done')) break;
			await rate.clock.sleep(500);
		}
		await rate.clock.sleep(1500); o = await observe();
		const tick = await played();
		results.swimUp = { events: events(o, 'air'), lowestAir, y: o.position?.y, air: o.player?.air, health: health(o), tick };
		results.swimUp.pass = events(o, 'air').some((row) => row.outcome === 'done' && /surfaced/.test(row.detail ?? '')) && (o.player?.air ?? 0) > lowestAir;
		await command(`tp ${agent} 0.5 80 0.5 0 0`); await command(`effect give ${agent} minecraft:instant_health 1 3 true`);

	}
	// 4b. Swim back: the body swims down a flooded shaft and 10 blocks along a one-wide, two-high flooded tunnel under a
	// stone roof, so the air it breathed is past the 8-block seen-air search. The production default-air rule (the
	// coordinator's, as a hazard floor) must get it out alive. Copies 5 of 30 Overworld drownings in 8 fresh games (25 Nov):
	// each ended rising blind into a roof with "no breathable cell seen".
	if (only.length === 0 || only.includes('swimBack')) {
		await command('fill 18 60 18 34 74 22 minecraft:stone');
		await command('fill 19 66 19 21 73 21 minecraft:water'); await command('fill 19 74 19 21 76 21 minecraft:air');
		await command('fill 22 66 20 32 67 20 minecraft:water');
		revision += 1;
		const air = { id: 'default-air', kind: 'trigger', priority: 8, when: [{ type: 'air_below', bubbles: 3 }], do: { type: 'swim_up' }, ttlMs: 3_600_000, coordinatorDefault: true };
		await bridge.send('reflex_update', record.agentId, { revision, rules: [air], yield: false });
		for (let index = 0; index < 40; index += 1) { o = await observe(); if (o.reflexes?.revision === revision) break; await sleep(100); }
		await command(`effect give ${agent} minecraft:instant_health 1 10 true`);
		await command(`tp ${agent} 20.5 74 20.5 90 0`); await rate.idleSleep(3000);
		const before = health(await observe());
		const deaths = baseline => requiredDeathCount(command, agent, { objective: 'sbDeaths', unsetIsZero: true, baseline });
		await command('scoreboard objectives add sbDeaths deathCount').catch(() => {});
		const deathsBefore = await deaths();
		const played = await rate.play();
		// One block a step, as a swim moves the eyes (a longer jump reads as a teleport and drops the way back).
		for (let y = 73; y >= 66; y -= 1) { await command(`tp ${agent} 20.5 ${y} 20.5 -90 0`); await sleep(120); }
		for (let x = 21; x <= 31; x += 1) { await command(`tp ${agent} ${x}.5 66 20.5 -90 0`); await sleep(120); }
		const deadline = now() + 40000;
		let lowestAir = 300, lowest = before, died = false, surfaced = false;
		while (now() < deadline) {
			// A dead body sends no ready observation: the vanilla death counter says whether it died.
			const seen = await observe().catch(() => null);
			if (seen === null) { died = await deaths(deathsBefore) > deathsBefore; if (died) break; continue; }
			o = seen;
			lowestAir = Math.min(lowestAir, o.player?.air ?? 300);
			const h = health(o); if (Number.isFinite(h)) lowest = Math.min(lowest, h);
			if (o.player?.dead === true || h <= 0) { died = true; break; }
			// Out: the eyes back in the shaft's air (air refilling there), the tunnel left behind.
			if ((o.position?.x ?? 99) < 22 && (o.player?.air ?? 0) >= 250 && lowestAir < 90) { surfaced = true; break; }
			await rate.clock.sleep(250);
		}
		if (!died) died = await deaths(deathsBefore) > deathsBefore;
		if (died) lowest = 0;
		else o = await observe();
		const tick = await played();
		results.swimBack = { events: events(o, 'default-air'), lowestAir, y: o.position?.y, x: o.position?.x, air: o.player?.air, healthBefore: before, lowest, healthLost: Math.max(0, before - lowest), died, surfaced, tick };
		results.swimBack.pass = !died && surfaced;
		if (died) { await command(`mineagen respawn ${agent}`).catch(() => {}); await rate.idleSleep(3000); }
		await setReflexes([]);
		await command(`tp ${agent} 0.5 80 0.5 0 0`); await command(`effect give ${agent} minecraft:instant_health 1 3 true`);
	}
	// 5. A running action pauses under a firing and resumes: walk 30 blocks; hunger drops mid-walk and the eat trigger fires.
	if (only.length === 0 || only.includes('resume')) {
		await command('fill -2 80 -2 2 82 34 minecraft:air'); await command('fill -2 79 -2 2 79 34 minecraft:stone');
		await command(`item replace entity ${agent} hotbar.2 with minecraft:bread 4`);
		o = await setReflexes([{ id: 'snack', priority: 4, when: { type: 'hunger_below', value: 17 }, do: { type: 'eat' }, maxS: 4 }]);
		await command(`tp ${agent} 0.5 80 0.5 0 0`); await rate.idleSleep(500); await observe();
		const played = await rate.play();
		const walk = await startAction('move_to', { x: 0.5, y: 80, z: 32.5, tolerance: 0.8, sprint: false });
		await rate.clock.sleep(1500);
		await command(`effect give ${agent} minecraft:hunger 6 255 true`);
		const walked = await walk.result;
		o = await observe();
		const tick = await played();
		const firingSamples = timeline.filter((row) => row.firing === 'snack');
		results.resume = { moveResult: walked.state, reasonCode: walked.reasonCode, events: events(o, 'snack'), z: o.position?.z,
			firingSamples: firingSamples.length, actionActiveWhileFiring: firingSamples.every((row) => row.action !== false) && firingSamples.length > 0, tick };
		results.resume.pass = walked.state === 'SUCCEEDED' && events(o, 'snack').some((row) => row.outcome === 'done' && /ate minecraft:bread/.test(row.detail ?? '')) && results.resume.actionActiveWhileFiring;

	}
	const slotItem = (o, slot) => (o.inventory?.items ?? []).find((row) => row.slot === slot);
	const countOf = (o, itemId) => (o.inventory?.items ?? []).filter((row) => row.itemId === itemId).reduce((sum, row) => sum + (row.count ?? 0), 0);
	// 6. Tool wear: a wooden pickaxe with 4 uses left in the hand, a stone pickaxe only in the main inventory (slot 20).
	if (only.length === 0 || only.includes('toolWear')) {
		await command(`clear ${agent}`); await command('time set noon');
		await command('fill 9 80 1 12 82 4 minecraft:air');
		for (const [x, y] of [[10, 81], [10, 80], [11, 81], [11, 80]]) await command(`setblock ${x} ${y} 2 minecraft:stone`);
		await command(`tp ${agent} 10.5 80 0.5 0 30`);
		// Earlier checks leave another hotbar slot selected; the worn pickaxe goes into whichever slot is held.
		const held = (await observe()).inventory?.selectedSlot ?? 0;
		await command(`item replace entity ${agent} hotbar.${held} with minecraft:wooden_pickaxe[damage=55,enchantments={"minecraft:efficiency":1}]`);
		await command(`item replace entity ${agent} inventory.11 with minecraft:stone_pickaxe`);
		o = await setReflexes([{ id: 'fresh-pick', priority: 4, when: { type: 'tool_low', uses: 3, tool: 'pickaxe' }, do: { type: 'select', tool: 'pickaxe' } }]);
		const breaks = [];
		const played = await rate.play();
		for (const [x, y] of [[10, 81], [10, 80], [11, 81], [11, 80]]) breaks.push((await (await startAction('break_block', { x, y, z: 2, timeoutMs: 15000 })).result).state);
		await rate.clock.sleep(500); o = await observe();
		const tick = await played();
		const wooden = (o.inventory?.items ?? []).find((row) => row.itemId === 'minecraft:wooden_pickaxe');
		results.toolWear = { breaks, events: events(o, 'fresh-pick'), selectedSlot: o.inventory?.selectedSlot, held: o.inventory?.selectedItem, wooden, slot20: slotItem(o, 20), tick };
		results.toolWear.pass = breaks.every((state) => state === 'SUCCEEDED') && o.inventory?.selectedItem === 'minecraft:stone_pickaxe'
			&& wooden !== undefined && events(o, 'fresh-pick').some((row) => row.outcome === 'done' && /from inventory slot 20/.test(row.detail ?? ''));
	}
	// 7. Drops: each mined block's drop lands about 3 blocks away; an item_nearby trigger walks to it, also while the next
	// break action is already waiting (it pauses and resumes).
	if (only.length === 0 || only.includes('dropPickup')) {
		await command(`clear ${agent}`);
		await command('fill -12 80 -1 -8 82 5 minecraft:air');
		await command('setblock -10 80 3 minecraft:stone'); await command('setblock -9 80 3 minecraft:stone');
		await command(`tp ${agent} -9.5 80 0.5 0 20`);
		await command(`item replace entity ${agent} hotbar.${(await observe()).inventory?.selectedSlot ?? 0} with minecraft:stone_pickaxe`);
		o = await setReflexes([{ id: 'loot', priority: 3, when: { type: 'item_nearby', within: 5, items: ['cobblestone'] }, do: { type: 'pickup', within: 5 }, cooldownS: 0.5 }]);
		const played = await rate.play();
		const first = await (await startAction('break_block', { x: -10, y: 80, z: 3, timeoutMs: 15000 })).result;
		const second = await (await startAction('break_block', { x: -9, y: 80, z: 3, timeoutMs: 15000 })).result;
		const deadline = now() + 10000;
		while (now() < deadline) { o = await observe(); if (countOf(o, 'minecraft:cobblestone') >= 2 && !o.reflexes?.firing) break; await rate.clock.sleep(300); }
		const tick = await played();
		results.dropPickup = { first: first.state, second: second.state, cobblestone: countOf(o, 'minecraft:cobblestone'), events: events(o, 'loot'), position: o.position, tick };
		results.dropPickup.pass = first.state === 'SUCCEEDED' && second.state === 'SUCCEEDED' && countOf(o, 'minecraft:cobblestone') >= 2
			&& events(o, 'loot').some((row) => row.outcome === 'done' && /picked up/.test(row.detail ?? ''));
	}
	// 8. Inventory full: 35 slots hold dirt; mid-walk one more item fills the last slot and the stop rule fires.
	if (only.length === 0 || only.includes('inventoryFull')) {
		await command(`clear ${agent}`);
		await command('fill -2 80 -2 2 82 34 minecraft:air'); await command('fill -2 79 -2 2 79 34 minecraft:stone');
		for (let slot = 0; slot < 35; slot += 1) await command(`item replace entity ${agent} ${slot < 9 ? `hotbar.${slot}` : `inventory.${slot - 9}`} with minecraft:dirt 64`);
		o = await setReflexes([{ id: 'full-stop', priority: 6, when: { type: 'inventory_full' }, do: { type: 'stop' } }]);
		await command(`tp ${agent} 0.5 80 0.5 0 0`); await rate.idleSleep(500); await observe();
		const played = await rate.play();
		const walk = await startAction('move_to', { x: 0.5, y: 80, z: 32.5, tolerance: 0.8, sprint: false });
		await rate.clock.sleep(1500);
		await command(`give ${agent} minecraft:cobblestone 1`);
		// As the coordinator does for a firing stop rule: cancel the running action while the mod holds the body.
		let cancelled = false;
		const deadline = now() + 8000;
		while (now() < deadline && !cancelled) {
			o = await observe();
			if (o.reflexes?.firing?.id === 'full-stop') { await bridge.send('action_cancel', record.agentId, { goalRevision: record.goalRevision, actionId: walk.id }); cancelled = true; }
			else await rate.clock.sleep(100);
		}
		const walked = await walk.result;
		await rate.clock.sleep(800); o = await observe();
		const tick = await played();
		results.inventoryFull = { cancelSent: cancelled, moveResult: walked.state, reasonCode: walked.reasonCode, z: o.position?.z, events: events(o, 'full-stop'), tick };
		results.inventoryFull.pass = cancelled && walked.state === 'CANCELLED' && (o.position?.z ?? 99) < 30
			&& events(o, 'full-stop').some((row) => row.outcome === 'done' && row.wake === true && /stopped the running action/.test(row.detail ?? ''));
		await command(`clear ${agent}`);
	}
	// 9. Eating at a crafting table (a live playtest): the body crafts bread at the table it faces; hunger drops mid-craft
	// and the default-shaped eat stance fires. Use goes to what the crosshair is on first, so a meal eaten facing the table
	// reopened it every few ticks, never ate, and kept the craft paused for minutes. Pass: it eats and the craft finishes.
	if (only.length === 0 || only.includes('eatAtTable')) {
		await command(`clear ${agent}`); await command(`effect clear ${agent}`); await command('time set noon');
		await command('fill -3 80 -3 3 82 4 minecraft:air'); await command('fill -3 79 -3 3 79 4 minecraft:stone');
		await command('setblock 0 80 2 minecraft:crafting_table');
		await command(`tp ${agent} 0.5 80 0.5 0 35`);
		await command(`item replace entity ${agent} inventory.5 with minecraft:wheat 24`);
		o = await setReflexes([]);
		// Hungry before the craft with no food in reach. The coordinator's own eat rule sleeps without food; a fixture rule
		// would fire, fail "no food" and sit out its cooldown, so the rule goes in only once bread reaches the hotbar
		// mid-craft, with the body facing the table, as in the playtest.
		let foodStart = o.player?.foodLevel ?? 20;
		for (let tries = 0; tries < 20 && foodStart >= 16; tries += 1) {
			await command(`effect give ${agent} minecraft:hunger 1 255 true`); await rate.idleSleep(1200);
			foodStart = (await observe()).player?.foodLevel ?? 20;
		}
		await command(`effect clear ${agent}`);
		const played = await rate.play();
		const craft = await startAction('craft_table', { recipeId: 'minecraft:bread', x: 0, y: 80, z: 2, count: 8, timeoutMs: 30000 });
		await rate.clock.sleep(600);
		const craftActive = (await observe()).currentAction?.active === true;
		await command(`item replace entity ${agent} hotbar.2 with minecraft:bread 1`);
		await setReflexes([{ id: 'table-eat', kind: 'stance', priority: 3, when: [{ type: 'hunger_below', value: 18 }, { type: 'hostile_near', within: 8, not: true }], do: { type: 'eat' }, cooldownS: 20 }]);
		const craftStillActive = (await observe()).currentAction?.active === true;
		// Well past the craft's own 30 s: a craft held paused by a meal that never starts has no result in this window.
		const craftWait = new AbortController();
		const crafted = await Promise.race([craft.result, rate.clock.sleep(60000, { signal: craftWait.signal }).then(() => null)]).finally(() => craftWait.abort());
		await rate.clock.sleep(500); o = await observe();
		const tick = await played();
		const rows = events(o, 'table-eat');
		results.eatAtTable = { craft: crafted?.state ?? 'NO_RESULT', reasonCode: crafted?.reasonCode ?? null, message: crafted?.message ?? null,
			events: rows, bread: countOf(o, 'minecraft:bread'), foodStart, craftActiveWhenBreadCame: craftActive, food: o.player?.foodLevel, tick };
		// The room is valid only when the meal came mid-craft from a hungry start.
		results.eatAtTable.craftActiveWhenRuleCame = craftStillActive;
		results.eatAtTable.valid = foodStart < 16 && craftActive && craftStillActive;
		results.eatAtTable.pass = results.eatAtTable.valid && crafted?.state === 'SUCCEEDED' && rows.some((row) => row.outcome === 'done' && /ate minecraft:bread/.test(row.detail ?? ''));
		await setReflexes([]); await command(`clear ${agent}`); await command('setblock 0 80 2 minecraft:air');
	}
	// 10. A meal that starts facing ground the food can be planted on (24 recorded games: 4 meals planted a berry bush and
	// were reported as eaten). Pass: the report says it ate, hunger rose, and nothing was planted. Bread has nowhere to grow.
	for (const [name, food, ground, crop] of [['eatBerries', 'sweet_berries', 'grass_block', 'sweet_berry_bush'],
		['eatCarrots', 'carrot', 'farmland[moisture=7]', 'carrots'], ['eatBread', 'bread', 'grass_block', null]]) {
		if (only.length > 0 && !only.includes(name)) continue;
		await setReflexes([]); await command(`clear ${agent}`); await command(`effect clear ${agent}`);
		await command('fill -3 80 -3 3 82 4 minecraft:air'); await command('fill -3 79 -3 3 79 4 minecraft:stone');
		await command(`fill -3 79 1 3 79 4 minecraft:${ground}`);
		await command(`tp ${agent} 0.5 80 0.5 0 50`);
		let foodStart = (await observe()).player?.foodLevel ?? 20;
		for (let tries = 0; tries < 20 && foodStart >= 14; tries += 1) {
			await command(`effect give ${agent} minecraft:hunger 1 255 true`); await rate.idleSleep(1200);
			foodStart = (await observe()).player?.foodLevel ?? 20;
		}
		await command(`effect clear ${agent}`);
		await command(`item replace entity ${agent} hotbar.2 with minecraft:${food} 3`);
		await command(`tp ${agent} 0.5 80 0.5 0 50`); o = await observe();
		foodStart = o.player?.foodLevel ?? 20;
		const pitchStart = o.view?.pitch ?? null, held = countOf(o, `minecraft:${food}`);
		const played = await rate.play();
		await setReflexes([{ id: name, kind: 'stance', priority: 3, when: { type: 'hunger_below', value: 18 }, do: { type: 'eat' }, cooldownS: 20 }]);
		await rate.clock.sleep(5000); o = await observe();
		const tick = await played();
		const planted = crop !== null && /successfully filled/i.test(await command(`fill -3 80 -3 3 82 4 minecraft:air replace minecraft:${crop}`));
		const rows = events(o, name);
		results[name] = { events: rows, foodStart, food: o.player?.foodLevel, held, left: countOf(o, `minecraft:${food}`), pitchStart, planted, tick };
		results[name].valid = foodStart < 18 && held === 3 && Math.abs(pitchStart - 50) < 1;
		results[name].notExercised = !results[name].valid;
		results[name].pass = results[name].valid && !planted && o.player?.foodLevel > foodStart && results[name].left === held - 1
			&& rows.some((row) => row.outcome === 'done' && row.detail === `ate minecraft:${food}`);
		await setReflexes([]); await command(`clear ${agent}`);
	}
	results.status = o?.reflexes;
	await writeFile(join(out, 'tick.json'), JSON.stringify(await rate.report(), null, 2));
	await writeFile(join(out, 'results.json'), JSON.stringify(results, null, 2));
	await writeFile(join(out, 'timeline.json'), JSON.stringify(timeline, null, 1));
	console.log(JSON.stringify(Object.fromEntries(Object.entries(results).filter(([key]) => key !== 'status').map(([key, value]) => [key, value.pass]))));
	const failed = Object.entries(results).filter(([key, value]) => key !== 'status' && !value.pass && !value.notExercised).map(([key]) => key);
	const unmeasured = Object.entries(results).filter(([key, value]) => key !== 'status' && !value.pass && value.notExercised).map(([key]) => key);
	if (failed.length > 0) { console.log(JSON.stringify(results, null, 2)); process.exitCode = 1; }
	else if (unmeasured.length > 0) { console.log(`INVALID (not exercised): ${unmeasured.join(', ')}`); process.exitCode = 2; }
	else console.log('Reflex core mechanics verified');
} finally {
	if (rcon) await command('stop').catch(() => {});
	bridge?.stop(); await rcon?.close();
	await waitChildExit(child, 10000); if (child.exitCode === null) child.kill('SIGTERM'); await log.close();
}
