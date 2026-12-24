#!/usr/bin/env node
// Provider-free check of the farm order (switch work.farm) on natural ground nobody picked: node scripts/quality/test-farm-live.mjs OUT_DIR [--places N] [--seed S]
// One server, one body, N places drawn from the seed (a draw on water, lava, ice or a tree top is thrown again and counted). At
// each place, in this order: a new wheat field of 8 from a hoe, 8 seeds and a water bucket; a second visit once it is ripe; one
// herd job (breed sheep, cows, chickens or pigs, shear, milk, by turns) with four animals put down within 9 blocks; and, where
// the biome is woods, two trees felled and replanted. Results are read from the world and the bag, not from the order's words:
// wheat standing, animals counted, wool, milk and saplings. Peaceful by day: it tests the work, not fights.
// Needs ARENA_JAR, ARENA_HEADLESS_SERVER_TEMPLATE, JAVA_HOME, SLOT_PORT_BASE. FIXTURE_TICK_RATE runs the orders faster.
// Exit: 0 every order did its work, 1 one did not, 2 something could not be measured.
import { mkdir, writeFile } from 'node:fs/promises';
import { join, resolve } from 'node:path';

process.env.MINEAGEN_WORK_FARM ??= 'on';
const { boot, fixtureTickRate } = await import('./watch-replay.mjs');
const { damageCounter } = await import('./lib/damage-counter.mjs');

const args = process.argv.slice(2), option = (name, fallback) => args.includes(name) ? Number(args[args.indexOf(name) + 1]) : fallback;
const out = resolve(args[0]), places = option('--places', 10), seed = option('--seed', 24122026);
const jar = resolve(process.env.ARENA_JAR), template = process.env.ARENA_HEADLESS_SERVER_TEMPLATE;
await mkdir(out, { recursive: true });
let state = seed >>> 0;
const random = () => { state = state + 0x6D2B79F5 >>> 0; let t = state; t = Math.imul(t ^ t >>> 15, t | 1); t ^= t + Math.imul(t ^ t >>> 7, t | 61); return ((t ^ t >>> 14) >>> 0) / 4294967296; };
const between = (low, high) => low + Math.floor(random() * (high - low + 1));
const sleep = ms => new Promise(done => setTimeout(done, ms));
const HERDS = [
	{ job: 'breed', what: 'sheep', kit: ['wheat 4'], count: 2 }, { job: 'shear', what: 'sheep', kit: ['shears 1'], count: 3 },
	{ job: 'breed', what: 'cow', kit: ['wheat 4'], count: 2 }, { job: 'milk', what: 'cow', kit: ['bucket 2'], count: 2 },
	{ job: 'breed', what: 'chicken', kit: ['wheat_seeds 4'], count: 2 }, { job: 'breed', what: 'pig', kit: ['carrot 4'], count: 2 },
];
const SAPLINGS = ['oak', 'birch', 'spruce', 'jungle', 'acacia', 'cherry', 'dark_oak'];
const results = { kind: 'provider-free farm orders on natural ground', seed, tickRate: fixtureTickRate(), thrownAgain: 0, rows: [] };
const save = () => writeFile(join(out, 'farm.json'), JSON.stringify(results, null, 1));
let s;
try {
	s = await boot(out, { jar, template, port: Number(process.env.SLOT_PORT_BASE), seed, tickRate: fixtureTickRate(), readyTimeoutMs: 180_000 });
	const run = text => s.command(text).then(String);
	const passed = async text => /passed|count/i.test(await run(`execute if ${text}`));
	const number = text => Number((/(\d+)/.exec(text) ?? [])[1] ?? 0);
	const changed = async text => { const reply = await run(text); return /no blocks/i.test(reply) ? 0 : /filled/i.test(reply) ? number(reply) : Promise.reject(new Error(`fill: ${reply}`)); };
	const held = async item => { const reply = await run(`clear Probe minecraft:${item} 0`); return /no items/i.test(reply) ? 0 : number(reply); };
	for (const rule of ['difficulty peaceful', 'gamerule minecraft:spawn_mobs false', 'gamerule minecraft:advance_time false', 'gamerule minecraft:advance_weather false', 'time set 1000', 'weather clear']) await run(rule);
	const surface = (x, z, command) => run(`execute positioned ${x} 0 ${z} positioned over motion_blocking_no_leaves run ${command}`);
	const load = async (x, z) => {
		await run(`forceload add ${x - 32} ${z - 32} ${x + 32} ${z + 32}`);
		for (let i = 0; i < 2400 && !/time is/i.test(await run(`execute if loaded ${x - 32} 0 ${z - 32} if loaded ${x + 32} 0 ${z + 32} run time query gametime`)); i++) await sleep(50);
	};
	const BAD = ['minecraft:water', 'minecraft:lava', '#minecraft:ice', '#minecraft:logs', '#minecraft:leaves', 'minecraft:kelp', 'minecraft:kelp_plant', 'minecraft:seagrass', 'minecraft:tall_seagrass', 'minecraft:bamboo'];
	const place = async () => {
		for (;;) {
			const x = between(-6000, 6000), z = between(-6000, 6000);
			await load(x, z);
			let bad = false;
			for (const block of BAD) if (/time is/i.test(await surface(x, z, `execute if block ~ ~-1 ~ ${block} run time query gametime`))) { bad = true; break; }
			if (!bad) return { x, z };
			results.thrownAgain++;
			await run('forceload remove all');
		}
	};
	let agent = false, readDamage = null;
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
		agent = true;
	};
	const kit = async items => { await run('clear Probe'); for (const item of items) await run(`give Probe minecraft:${item}`); await run('effect give Probe minecraft:saturation 1 20 true'); };
	const order = async (row, call) => {
		const damage = await readDamage(), timer = await s.gameTimer(), wall = Date.now();
		await s.fastRate();
		let result;
		try { result = await s.act('farm', { timeoutMs: 600_000, ...call }, 660_000); } finally { await s.normalRate(); }
		Object.assign(row, { call, state: result.state, code: result.reasonCode, message: String(result.message ?? ''), seconds: Math.round(await timer.elapsed() / 1000), wallSeconds: Math.round((Date.now() - wall) / 1000), hurt: await readDamage() - damage });
		return row;
	};
	const push = async (row, pass) => {
		row.pass = pass; results.rows.push(row); await save();
		console.log(`${row.place} ${row.order} ${pass ? 'DONE' : 'MISSED'} ${row.code} ${row.seconds}s hurt ${row.hurt} ${JSON.stringify(row.world)} | ${row.message.slice(0, 330)}`);
	};
	for (let index = 0; index < places; index++) {
		const { x, z } = await place(), id = `p${String(index).padStart(2, '0')}`;
		if (!agent) await join1(x, z);
		const back = async () => { await surface(x, z, 'tp Probe ~0.5 ~ ~0.5 0 20'); await run('execute as Probe at @s run tp @s ~ ~ ~'); await run('kill @e[type=item]'); await sleep(1000); };
		const y = async () => Math.floor(Number(/\[\s*[-\d.]+d?,\s*([-\d.]+)/.exec(await run('data get entity Probe Pos'))[1]));
		const guarded = async (name, work) => {
			const row = { place: id, x, z, order: name };
			try { await work(row); } catch (error) { row.error = String(error?.stack ?? error).slice(0, 600); results.rows.push(row); await save(); console.log(`${id} ${name} INVALID ${row.error.split('\n')[0]}`); }
		};
		await back();
		const feet = await y();
		const box = (up = 10) => `${x - 20} ${feet - 9} ${z - 20} ${x + 20} ${feet + up - 1} ${z + 20}`;
		let wheat = 0;
		await guarded('new-field', async row => {
			await kit(['stone_hoe 1', 'wheat_seeds 8', 'water_bucket 1']);
			// Wheat that stood here before (a village's) is taken out, so every plant counted afterwards is the order's.
			const old = await changed(`fill ${box()} minecraft:air replace minecraft:wheat`);
			await run('kill @e[type=item]');
			await order(row, { job: 'crops', what: 'wheat', count: 8 });
			wheat = await changed(`fill ${box()} minecraft:wheat[age=7] replace minecraft:wheat`);
			row.world = { old, wheat };
			await push(row, wheat >= 8);
		});
		if (wheat > 0) await guarded('ripe-field', async row => {
			await back(); await kit(['stone_hoe 1']);
			await order(row, { job: 'crops' });
			row.world = { ripe: wheat, bagWheat: await held('wheat'), replanted: await changed(`fill ${box()} minecraft:wheat[age=7] replace minecraft:wheat`) };
			await push(row, row.world.bagWheat >= wheat && row.world.replanted >= wheat);
		});
		const herd = HERDS[index % HERDS.length];
		await guarded(`${herd.job}-${herd.what}`, async row => {
			await back(); await run(`kill @e[type=!player,x=${x},y=${feet},z=${z},distance=..48]`);
			await run('kill @e[type=item]');
			for (let i = 0; i < 4; i++) {
				const angle = random() * Math.PI * 2, far = 3 + random() * 6;
				await surface(Math.round(x + Math.cos(angle) * far), Math.round(z + Math.sin(angle) * far), `summon minecraft:${herd.what} ~ ~ ~`);
			}
			await sleep(1000); await kit(herd.kit);
			const count = async () => number(await run(`execute if entity @e[type=minecraft:${herd.what}]`));
			const before = await count();
			await order(row, { job: herd.job, what: herd.what, count: herd.count });
			await sleep(4000);
			row.world = { before, after: await count(), wool: herd.job === 'shear' ? await held('white_wool') + await held('black_wool') + await held('gray_wool') + await held('light_gray_wool') + await held('brown_wool') + await held('pink_wool') : undefined, milk: herd.job === 'milk' ? await held('milk_bucket') : undefined };
			await push(row, before === 4 && (herd.job === 'breed' ? row.world.after >= before + herd.count : herd.job === 'shear' ? row.world.wool >= herd.count : row.world.milk >= herd.count));
		});
		let woods = false;
		for (const tag of ['is_forest', 'is_taiga', 'is_jungle']) woods ||= /time is/i.test(await run(`execute if biome ${x} ${feet} ${z} #minecraft:${tag} run time query gametime`));
		if (woods) await guarded('two-trees', async row => {
			await back(); await kit(['stone_axe 1']);
			await order(row, { job: 'trees', count: 2 });
			let saplings = 0;
			for (const kind of SAPLINGS) saplings += await changed(`fill ${box()} minecraft:${kind}_sapling[stage=1] replace minecraft:${kind}_sapling`);
			let logs = 0;
			for (const kind of SAPLINGS) logs += await held(`${kind}_log`);
			row.world = { logs, saplings };
			await push(row, row.state === 'SUCCEEDED' && logs >= 6 && saplings >= 2);
		});
		await run('forceload remove all');
	}
	results.finished = true;
} finally {
	await save();
	await s?.stop().catch(() => {});
}
const tally = {};
for (const row of results.rows) { const t = tally[row.order] ??= { orders: 0, done: 0, invalid: 0 }; t.orders++; if (row.error) t.invalid++; else if (row.pass) t.done++; }
console.log(JSON.stringify({ thrownAgain: results.thrownAgain, tally }));
process.exitCode = !results.finished || results.rows.some(row => row.error) ? 2 : results.rows.every(row => row.pass) ? 0 : 1;
