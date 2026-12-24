#!/usr/bin/env node
// Provider-free check of the animal order (switch work.animals) on natural ground nobody picked: node scripts/quality/test-animals-live.mjs OUT_DIR [--places N] [--seed S] [--only tame|told|lead|theirs|beside|ride|fish]
// One server, one body, N places drawn from the seed (a draw on water, lava, ice or a tree top is thrown again and counted). At
// each place, in this order: tame a wolf, cat, parrot or horse put down 5 to 12 blocks away (by turns) and tell the pet to stay
// and to follow; lead a cow, two sheep or, by its food, a pig to ground 30 to 60 blocks off; a horse that is somebody's (a name,
// a pen, a lead on a fence, a stable with an open front, by turns), which has to be left alone; a horse on open ground beside a shut house, which is nobody's;
// and saddle and ride a horse, donkey or camel 80 to 200 blocks.
// --only fish (switch work.fishing) plays the fishing job instead, at N dry places drawn the same way with water 5 to 14 blocks off:
// three fish asked with a rod in the bag, then one order that has to end by itself (night falls, the rod breaks, no rod, by turns).
// Results are read from the world, not from the order's words: owner, sitting, where the animals and the body are at the end.
// Peaceful by day: it tests the work, not fights. A ride that no way leads to is a miss like any other.
// Needs ARENA_JAR, ARENA_HEADLESS_SERVER_TEMPLATE, JAVA_HOME, SLOT_PORT_BASE. It plays at 20 ticks a second; practice may go faster with FIXTURE_TICK_RATE and FIXTURE_TICK_RATE_UNSHOWN=1, a judged run may not.
// Exit: 0 every order did its work, 1 one did not, 2 something could not be measured.
import { mkdir, writeFile } from 'node:fs/promises';
import { join, resolve } from 'node:path';
import { finishRun, EDIT_LOOP_HELP, FIXTURE_OUTCOME_HELP } from './lib/fixture-run.mjs';

const args = process.argv.slice(2);
if (args.includes('--help')) { console.log('Usage: test-animals-live.mjs OUT_DIR [--places N] [--seed S] [--only tame|told|lead|theirs|beside|ride|fish]\n' + EDIT_LOOP_HELP + '\n' + FIXTURE_OUTCOME_HELP); process.exit(0); }
if (!args[0] || !process.env.ARENA_JAR || !process.env.ARENA_HEADLESS_SERVER_TEMPLATE || !process.env.SLOT_PORT_BASE) {
	console.error('needs OUT_DIR, ARENA_JAR, ARENA_HEADLESS_SERVER_TEMPLATE and SLOT_PORT_BASE: nothing can be measured');
	process.exit(2);
}
process.env.MINEAGEN_WORK_ANIMALS ??= 'on';
if (args.includes('fish')) process.env.MINEAGEN_WORK_FISHING ??= 'on';
const { boot, unshownTickRate } = await import('./watch-replay.mjs');
const TICK_RATE = unshownTickRate('not played in the 20 v 60 TPS A/B');
const { damageCounter, deathCounter } = await import('./lib/damage-counter.mjs');
const option = (name, fallback) => args.includes(name) ? args[args.indexOf(name) + 1] : fallback;
const out = resolve(args[0]), places = Number(option('--places', 10)), seed = Number(option('--seed', 25122026)), only = option('--only', null);
const jar = resolve(process.env.ARENA_JAR), template = process.env.ARENA_HEADLESS_SERVER_TEMPLATE;
await mkdir(out, { recursive: true });
let state = seed >>> 0;
const random = () => { state = state + 0x6D2B79F5 >>> 0; let t = state; t = Math.imul(t ^ t >>> 15, t | 1); t ^= t + Math.imul(t ^ t >>> 7, t | 61); return ((t ^ t >>> 14) >>> 0) / 4294967296; };
const between = (low, high) => low + Math.floor(random() * (high - low + 1));
const sleep = ms => new Promise(done => setTimeout(done, ms));
const TAMES = [{ what: 'wolf', kit: ['bone 24'] }, { what: 'cat', kit: ['cod 24'] }, { what: 'horse', kit: [] }, { what: 'parrot', kit: ['wheat_seeds 64'] }];
const LEADS = [{ what: 'cow', count: 1, kit: ['lead 2'] }, { what: 'sheep', count: 2, kit: ['lead 2'] }, { what: 'pig', count: 1, kit: ['carrot 4'], food: true }];
const THEIRS = ['name', 'pen', 'lead', 'stable'], RIDES = ['horse', 'camel', 'donkey'];
const results = { kind: 'provider-free animal orders on natural ground', seed, tickRate: TICK_RATE, thrownAgain: 0, rows: [] };
const save = () => writeFile(join(out, 'animals.json'), JSON.stringify(results, null, 1));
let s;
try {
	s = await boot(out, { jar, template, port: Number(process.env.SLOT_PORT_BASE), seed, tickRate: TICK_RATE, readyTimeoutMs: 180_000 });
	const run = text => s.command(text).then(String);
	const holds = async text => /time is/i.test(await run(`execute if ${text} run time query gametime`));
	const pos = async who => {
		const found = /\[\s*([-\d.]+)d?,\s*([-\d.]+)d?,\s*([-\d.]+)d?\s*\]/.exec(await run(`data get entity ${who} Pos`));
		return found ? found.slice(1).map(Number) : null;
	};
	const flat = (a, b) => a && b ? Math.round(Math.hypot(a[0] - b[0], a[2] - b[2]) * 10) / 10 : null;
	for (const rule of ['difficulty peaceful', 'gamerule minecraft:spawn_mobs false', 'gamerule minecraft:advance_time false', 'gamerule minecraft:advance_weather false', 'time set 1000', 'weather clear']) await run(rule);
	const surface = (x, z, command) => run(`execute positioned ${x} 0 ${z} positioned over motion_blocking_no_leaves run ${command}`);
	const load = async (x, z) => {
		await run(`forceload add ${x - 16} ${z - 16} ${x + 16} ${z + 16}`);
		for (let i = 0; i < 2400 && !/time is/i.test(await run(`execute if loaded ${x - 16} 0 ${z - 16} if loaded ${x + 16} 0 ${z + 16} run time query gametime`)); i++) await sleep(50);
	};
	const BAD = ['minecraft:water', 'minecraft:lava', '#minecraft:ice', '#minecraft:logs', '#minecraft:leaves', 'minecraft:kelp', 'minecraft:kelp_plant', 'minecraft:seagrass', 'minecraft:tall_seagrass', 'minecraft:bamboo', 'minecraft:powder_snow'];
	const ground = async (x, z) => {
		for (const block of BAD) if (/time is/i.test(await surface(x, z, `execute if block ~ ~-1 ~ ${block} run time query gametime`))) return false;
		return true;
	};
	const nearWater = async (x, z) => {
		for (let i = 0; i < 24; i++) {
			const angle = i / 24 * Math.PI * 2, far = [5, 9, 14][i % 3];
			if (/time is/i.test(await surface(Math.round(x + Math.cos(angle) * far), Math.round(z + Math.sin(angle) * far), 'execute if block ~ ~-1 ~ minecraft:water run time query gametime'))) return true;
		}
		return false;
	};
	const place = async () => {
		for (;;) {
			const x = between(-6000, 6000), z = between(-6000, 6000);
			await load(x, z);
			if (await ground(x, z) && (only !== 'fish' || await nearWater(x, z))) return { x, z };
			results.thrownAgain++;
			await run('forceload remove all');
		}
	};
	/** Dry ground this far from a place, its height read off a marker put there. */
	const goal = async (x, z, low, high) => {
		for (let i = 0; i < 24; i++) {
			const angle = random() * Math.PI * 2, far = low + random() * (high - low), gx = Math.round(x + Math.cos(angle) * far), gz = Math.round(z + Math.sin(angle) * far);
			await load(gx, gz);
			if (!await ground(gx, gz)) continue;
			await run('kill @e[type=marker,tag=goal]');
			await surface(gx, gz, 'summon minecraft:marker ~ ~ ~ {Tags:["goal"]}');
			const at = await pos('@e[type=marker,tag=goal,limit=1]');
			if (at) return { x: gx, y: Math.floor(at[1]), z: gz };
		}
		throw new Error('no dry ground to go to');
	};
	let agent = false, readDamage = null, readDeaths = null;
	const join1 = async (x, z) => {
		const registered = s.inbox.wait('agent_registered', () => true, 60_000);
		await surface(x, z, 'mineagen summon gpt-6.1-sol low Probe');
		const e = await registered;
		s.record = { ...(e.payload.record ?? e.payload), agentId: e.agentId };
		await s.bridge.send('agent_ready', s.record.agentId, { goalRevision: s.record.goalRevision, reconciled: false });
		const started = s.inbox.wait('goal_control', g => g.payload.operation === 'start', 120_000);
		await run('mineagen start Probe Survive for 360000 seconds.');
		s.record.goalRevision = (await started).payload.goalRevision;
		await s.bridge.send('agent_ready', s.record.agentId, { goalRevision: s.record.goalRevision, reconciled: false });
		await run('gamemode survival Probe');
		readDamage = await damageCounter(text => s.command(text), 'Probe');
		readDeaths = () => deathCounter(text => s.command(text), 'Probe', { objective: 'deaths', unsetIsZero: true });
		agent = true;
	};
	const kit = async items => { await run('clear Probe'); await run('give Probe minecraft:stone_sword 1'); for (const item of items) await run(`give Probe minecraft:${item}`); await run('effect give Probe minecraft:saturation 1 20 true'); };
	const order = async (row, call) => {
		const damage = await readDamage(), timer = await s.gameTimer(), wall = Date.now();
		await s.fastRate();
		let result;
		try { result = await s.act('animal', { timeoutMs: 600_000, ...call }, 660_000); } finally { await s.normalRate(); }
		Object.assign(row, { call, state: result.state, code: result.reasonCode, message: String(result.message ?? ''), seconds: Math.round(await timer.elapsed() / 1000), wallSeconds: Math.round((Date.now() - wall) / 1000), hurt: damage === null ? null : await readDamage().then(after => after === null ? null : after - damage) });
		if (row.hurt === null) throw new Error('the damage counter could not be read');
		return row;
	};
	const push = async (row, pass) => {
		row.deathsSoFar = await readDeaths();
		if (row.deathsSoFar === null) throw new Error('the death counter could not be read');
		row.pass = pass; results.rows.push(row); results.deaths = row.deathsSoFar; await save();
		console.log(`${row.place} ${row.order} ${pass ? 'DONE' : 'MISSED'} ${row.code} ${row.seconds}s hurt ${row.hurt} ${JSON.stringify(row.world)} | ${row.message.slice(0, 330)}`);
	};
	for (let index = 0; index < places; index++) {
		const { x, z } = await place(), id = `p${String(index).padStart(2, '0')}`;
		if (!agent) await join1(x, z);
		const back = async () => {
			await run('ride Probe dismount'); await surface(x, z, 'tp Probe ~ ~ ~ 0 20'); await run('execute as Probe at @s run tp @s ~ ~ ~');
			await sleep(500); await run('kill @e[type=!player]'); await sleep(1000);
		};
		const put = async (what, tag, data = '') => {
			for (let i = 0; i < 40; i++) {
				const angle = random() * Math.PI * 2, far = 5 + random() * 7, ax = Math.round(x + Math.cos(angle) * far), az = Math.round(z + Math.sin(angle) * far);
				if (!await ground(ax, az)) continue;
				await surface(ax, az, `summon minecraft:${what} ~ ~ ~ {Tags:["${tag}"],PersistenceRequired:1b,Age:0${data}}`);
				if (await holds(`entity @e[tag=${tag}]`)) return { x: ax, z: az };
			}
			throw new Error(`no ground for a ${what}`);
		};
		const guarded = async (kind, name, work) => {
			if (only ? only !== kind : kind === 'fish') return;
			const row = { place: id, x, z, order: name };
			try { await back(); await work(row); } catch (error) { row.error = String(error?.stack ?? error).slice(0, 600); results.rows.push(row); await save(); console.log(`${id} ${name} INVALID ${row.error.split('\n')[0]}`); }
		};
		const fishes = async () => Number(/(\d+) matching|has (\d+)/i.exec(await run('clear Probe #minecraft:fishes 0'))?.slice(1).find(Boolean) ?? 0);
		await guarded('fish', 'fish', async row => {
			await run('time set 1000'); await kit(['fishing_rod 1']);
			await order(row, { job: 'fish', count: 3 });
			row.world = { fish: await fishes() };
			await push(row, row.state === 'SUCCEEDED' && row.world.fish >= 3);
		});
		const ending = ['night', 'rod-breaks', 'no-rod'][index % 3];
		await guarded('fish', `fish-${ending}`, async row => {
			await run(`time set ${ending === 'night' ? 12400 : 1000}`); await kit(ending === 'no-rod' ? [] : [`fishing_rod${ending === 'rod-breaks' ? '[damage=63]' : ''} 1`]);
			const dusk = ending === 'night' ? sleep(6000).then(() => run('time set 12700')) : null;
			await order(row, { job: 'fish', count: 16 });
			await dusk; await run('time set 1000');
			row.world = { fish: await fishes() };
			await push(row, row.code === (ending === 'night' ? 'NIGHT' : 'NO_ROD'));
		});
		const pet = TAMES[index % TAMES.length];
		let tamed = false;
		await guarded('tame', `tame-${pet.what}`, async row => {
			await put(pet.what, 'one'); await kit(pet.kit);
			await order(row, { job: 'tame', what: pet.what });
			tamed = await holds('data entity @e[tag=one,limit=1] Owner');
			row.world = { tamed };
			await push(row, tamed && row.state === 'SUCCEEDED');
			if (!tamed || pet.what === 'horse') return;
			for (const job of ['follow', 'stay']) {
				const told = { place: id, x, z, order: job };
				await order(told, { job, what: pet.what });
				told.world = { sitting: await holds('entity @e[tag=one,nbt={Sitting:1b}]') };
				await push(told, told.state === 'SUCCEEDED' && told.world.sitting === (job === 'stay'));
			}
		});
		const herd = LEADS[index % LEADS.length];
		await guarded('lead', `lead-${herd.what}${herd.food ? '-by-food' : ''}`, async row => {
			for (let i = 0; i < herd.count; i++) await put(herd.what, `led${i}`);
			const to = await goal(x, z, 30, 60);
			await kit(herd.kit);
			await order(row, { job: 'lead', what: herd.what, count: herd.count, ...to });
			const off = [];
			for (let i = 0; i < herd.count; i++) off.push(flat(await pos(`@e[tag=led${i},limit=1]`), [to.x, 0, to.z]));
			row.world = { asked: Math.round(Math.hypot(to.x - x, to.z - z)), off };
			await push(row, row.state === 'SUCCEEDED' && off.every(one => one !== null && one <= 8));
		});
		const sign = THEIRS[index % THEIRS.length];
		await guarded('theirs', `theirs-${sign}`, async row => {
			const at = await put('horse', 'theirs', sign === 'name' ? ',Tame:1b,CustomName:"Bella"' : ',Tame:1b');
			if (sign === 'pen') {
				for (let d = -3; d <= 3; d++) for (const [dx, dz] of [[d, -3], [d, 3], [-3, d], [3, d]]) for (let up = 0; up < 2; up++) await surface(at.x + dx, at.z + dz, 'setblock ~ ~ ~ minecraft:oak_fence');
				await surface(at.x, at.z, 'tp @e[tag=theirs] ~ ~ ~');
			}
			if (sign === 'lead') {
				await surface(at.x + 1, at.z, 'setblock ~ ~ ~ minecraft:oak_fence');
				await surface(at.x + 1, at.z, 'summon minecraft:leash_knot ~ ~-1 ~ {Tags:["knot"]}');
				await run('leash @e[tag=theirs,limit=1] @e[tag=knot,limit=1]').catch(() => {});
				const knot = await pos('@e[tag=knot,limit=1]');
				if (knot) await run(`data merge entity @e[tag=theirs,limit=1] {leash:[I;${knot.map(Math.floor).join(',')}]}`);
			}
			if (sign === 'stable') {
				const floor = Math.floor((await pos('@e[tag=theirs,limit=1]'))[1]);
				const fill = (x1, y1, z1, x2, y2, z2, block) => run(`fill ${at.x + x1} ${floor + y1} ${at.z + z1} ${at.x + x2} ${floor + y2} ${at.z + z2} minecraft:${block}`);
				await fill(-2, -1, -2, 2, -1, 2, 'dirt');
				await fill(-2, 0, -2, 2, 3, 2, 'oak_planks');
				await fill(-1, 0, -1, 1, 2, 1, 'air');
				// The open front looks at the body.
				const dx = x - at.x, dz = z - at.z, side = Math.abs(dx) > Math.abs(dz) ? [Math.sign(dx) * 2, 0] : [0, Math.sign(dz) * 2];
				await fill(side[0] || -1, 0, side[1] || -1, side[0] || 1, 2, side[1] || 1, 'air');
				await run(`tp @e[tag=theirs] ${at.x + 0.5} ${floor} ${at.z + 0.5}`);
			}
			await sleep(1000); await kit(['saddle 1', 'lead 1']);
			await order(row, { job: 'ride', what: 'horse' });
			row.world = { saddled: await holds('data entity @e[tag=theirs,limit=1] equipment.saddle'), sat: !/no vehicle|not riding|no entity|not found/i.test(await run('data get entity Probe RootVehicle')) };
			// Some fences on a slope leave a way out: the row says what the order saw.
			await push(row, row.code === 'ANIMAL_BELONGS' && !row.world.saddled);
			await run(`execute positioned ${at.x} 0 ${at.z} positioned over motion_blocking_no_leaves run fill ~-4 ~-4 ~-4 ~4 ~4 ~4 minecraft:air replace minecraft:oak_fence`);
			if (sign === 'stable') await run(`execute positioned ${at.x} 0 ${at.z} positioned over motion_blocking_no_leaves run fill ~-4 ~-6 ~-4 ~4 ~4 ~4 minecraft:air replace minecraft:oak_planks`);
		});
		await guarded('beside', 'beside-a-house', async row => {
			const at = await put('horse', 'free', ',Tame:1b');
			const floor = Math.floor((await pos('@e[tag=free,limit=1]'))[1]);
			// A shut plank house on the horse's far side: nothing about the horse is somebody's.
			const away = Math.abs(x - at.x) > Math.abs(z - at.z) ? [-Math.sign(x - at.x), 0] : [0, -Math.sign(z - at.z)], hx = at.x + away[0] * 4, hz = at.z + away[1] * 4;
			await run(`fill ${hx - 2} ${floor - 1} ${hz - 2} ${hx + 2} ${floor + 3} ${hz + 2} minecraft:oak_planks hollow`);
			await sleep(1000); await kit(['saddle 1']);
			await order(row, { job: 'ride', what: 'horse' });
			row.world = { saddled: await holds('data entity @e[tag=free,limit=1] equipment.saddle') };
			await push(row, row.state === 'SUCCEEDED' && row.world.saddled);
			await run(`fill ${hx - 2} ${floor - 1} ${hz - 2} ${hx + 2} ${floor + 3} ${hz + 2} minecraft:air replace minecraft:oak_planks`);
		});
		const mount = RIDES[index % RIDES.length];
		await guarded('ride', `ride-${mount}`, async row => {
			await put(mount, 'mount');
			const to = await goal(x, z, 80, 200);
			await kit(['saddle 1']);
			const from = await pos('Probe');
			await order(row, { job: 'ride', what: mount, ...to });
			const body = await pos('Probe');
			row.world = { asked: Math.round(flat(from, [to.x, 0, to.z])), left: flat(body, [to.x, 0, to.z]), mountLeft: flat(await pos('@e[tag=mount,limit=1]'), body) };
			await push(row, row.state === 'SUCCEEDED' && row.world.left !== null && row.world.left <= 10);
		});
		await run('forceload remove all');
	}
	results.deaths = await readDeaths?.() ?? null;
	results.finished = true;
} finally {
	await save();
	await s?.stop().catch(() => {});
}
const tally = {};
for (const row of results.rows) { const t = tally[row.order] ??= { orders: 0, done: 0, invalid: 0 }; t.orders++; if (row.error) t.invalid++; else if (row.pass) t.done++; }
console.log(JSON.stringify({ deaths: results.deaths, thrownAgain: results.thrownAgain, tally }));
if (results.deaths !== 0) results.rows.push({ name: 'deaths', pass: results.deaths === null ? null : false, failReason: `${results.deaths} deaths` });
if (!results.finished) results.rows.push({ name: 'run', error: 'the run stopped before its last place' });
await finishRun(results.rows.map((row, index) => ({ name: `${row.place ?? ''}-${row.order ?? row.name}`, failReason: row.message, startedAt: index, finishedAt: index, ...row })), { file: join(out, 'result.json') });
