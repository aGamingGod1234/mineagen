#!/usr/bin/env node
// Provider-free check of the farm order (switch work.farm) on natural ground nobody picked: node scripts/quality/test-farm-live.mjs OUT_DIR [--places N] [--seed S] [--no-fields]
// One server, one body, N places drawn from the seed (a draw on water, lava, ice or a tree top is thrown again and counted). At
// each place, in this order: a new wheat field of 8 from a hoe, 8 seeds and a water bucket; a second visit once it is ripe; one
// herd job (breed sheep, cows, chickens or pigs, shear, milk, by turns) with four animals put down within 9 blocks; and, where
// the biome is woods, two trees felled and replanted with carried saplings. --rooms first plays five built rooms: a fenced
// pen with a gate (--room NAME plays one of them, --rounds N the acacias N times), a fenced field beside a melon stem, a raised bed, leaning acacias, an oak beside a hedge. Results are read from the world and the bag, not from the order's words:
// wheat standing, animals counted, wool, milk and saplings. Peaceful by day: it tests the work, not fights.
// --picks N plays the pick job (switch work.farmPick) at N natural places instead: a biome where the plant grows wild is looked up
// from a drawn point, every plant within 12 blocks of one of them is read from the world, and the order asks for what
// a player could gather there without digging up roots, at most 12; every third place asks for a cane patch of 8 on a river bank.
// Needs ARENA_JAR, ARENA_HEADLESS_SERVER_TEMPLATE, JAVA_HOME, SLOT_PORT_BASE. FIXTURE_TICK_RATE runs the orders faster.
// Exit: 0 every order did its work, 1 one did not, 2 something could not be measured.
import { mkdir, writeFile } from 'node:fs/promises';
import { join, resolve } from 'node:path';
import { finishRun, EDIT_LOOP_HELP, FIXTURE_OUTCOME_HELP } from './lib/fixture-run.mjs';

const args = process.argv.slice(2);
if (args.includes('--help')) { console.log('Usage: test-farm-live.mjs OUT_DIR [--rooms] [--room NAME] [--rounds N] [--places N] [--picks N] [--seed S] [--no-fields]\n' + EDIT_LOOP_HELP + '\n' + FIXTURE_OUTCOME_HELP); process.exit(0); }
if (!args[0] || !process.env.ARENA_JAR || !process.env.ARENA_HEADLESS_SERVER_TEMPLATE || !process.env.SLOT_PORT_BASE) {
	console.error('needs OUT_DIR, ARENA_JAR, ARENA_HEADLESS_SERVER_TEMPLATE and SLOT_PORT_BASE: nothing can be measured');
	process.exit(2);
}
process.env.MINEAGEN_WORK_FARM ??= 'on';
process.env.MINEAGEN_WORK_FARM_PICK ??= 'on';
const { boot, fixtureTickRate } = await import('./watch-replay.mjs');
const { damageCounter, deathCounter } = await import('./lib/damage-counter.mjs');

const option = (name, fallback) => args.includes(name) ? Number(args[args.indexOf(name) + 1]) : fallback;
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
	/** How many blocks of a kind stand in a box: copied high into the sky, counted, and taken away again. */
	const cloned = async (from, tx, tz, kind) => {
		const [ax, ay, az, bx, by, bz] = from.split(' ').map(Number);
		const reply = await run(`clone ${from} ${tx} 290 ${tz} filtered ${kind}`);
		await run(`fill ${tx} 290 ${tz} ${tx + bx - ax} ${290 + by - ay} ${tz + bz - az} minecraft:air`);
		return /no blocks/i.test(reply) ? 0 : /cloned/i.test(reply) ? number(reply) : Promise.reject(new Error(`clone: ${reply}`));
	};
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
	const kit = async items => { await run('clear Probe'); for (const item of items) await run(`give Probe minecraft:${item}`); await run('effect give Probe minecraft:saturation 1 20 true'); };
	const order = async (row, call) => {
		const damage = await readDamage(), timer = await s.gameTimer(), wall = Date.now();
		await s.fastRate();
		let result;
		try { result = await s.act('farm', { timeoutMs: 600_000, ...call }, 660_000); } finally { await s.normalRate(); }
		Object.assign(row, { call, state: result.state, code: result.reasonCode, message: String(result.message ?? ''), seconds: Math.round(await timer.elapsed() / 1000), wallSeconds: Math.round((Date.now() - wall) / 1000), hurt: damage === null ? null : await readDamage().then(after => after === null ? null : after - damage) });
		if (row.hurt === null) throw new Error('the damage counter could not be read');
		return row;
	};
	const push = async (row, pass) => {
		// Counted from the first join on, so a death between two orders shows too.
		row.deathsSoFar = await readDeaths();
		if (row.deathsSoFar === null) throw new Error('the death counter could not be read');
		row.pass = pass; results.rows.push(row); results.deaths = row.deathsSoFar; await save();
		console.log(`${row.place} ${row.order} ${pass ? 'DONE' : 'MISSED'} ${row.code} ${row.seconds}s hurt ${row.hurt} ${JSON.stringify(row.world)} | ${row.message.slice(0, 330)}`);
	};
	const SOILS = ['grass_block', 'dirt', 'podzol', 'coarse_dirt', 'rooted_dirt', 'moss_block', 'mud', 'mycelium'];
	/** Groups of logs round a felled tree's place that no log joins to the ground: what a careless cut leaves in the air. A group that goes on past the box is not judged. */
	const floating = async (x, y, z) => {
		const logs = new Map(), far = 4;
		for (let up = -2; up <= 18; up++) {
			if (!await cloned(`${x - far} ${y + up} ${z - far} ${x + far} ${y + up} ${z + far}`, x - far, z - far, '#minecraft:logs')) continue;
			const cells = [];
			for (let dx = -far; dx <= far; dx++) for (let dz = -far; dz <= far; dz++) cells.push([dx, up, dz]);
			await Promise.all(cells.map(async cell => { if (await passed(`block ${x + cell[0]} ${y + up} ${z + cell[2]} #minecraft:logs`)) logs.set(cell.join(), cell); }));
		}
		let groups = 0;
		while (logs.size) {
			const [first] = logs.values(), group = [first];
			logs.delete(first.join());
			for (const [cx, cy, cz] of group) for (let dx = -1; dx <= 1; dx++) for (let dy = -1; dy <= 1; dy++) for (let dz = -1; dz <= 1; dz++) {
				const next = logs.get([cx + dx, cy + dy, cz + dz].join());
				if (next) { logs.delete(next.join()); group.push(next); }
			}
			if (group.some(([dx, dy, dz]) => Math.max(Math.abs(dx), Math.abs(dz)) === far || dy === -2)) continue;
			const stands = await Promise.all(group.flatMap(([dx, dy, dz]) => SOILS.map(soil => passed(`block ${x + dx} ${y + dy - 1} ${z + dz} minecraft:${soil}`))));
			if (!stands.includes(true)) groups++;
		}
		return groups;
	};
	/** The places the bot says it felled a tree, each with the log groups left hanging there. */
	const felledPlaces = async message => {
		const places = [.../felled \d+ tree\(s\) at ([^;]*?)(?:, planted|, in| in |;|$)/.exec(message)?.[1].matchAll(/(-?\d+),(-?\d+),(-?\d+)/g) ?? []].map(found => found.slice(1).map(Number));
		let hanging = 0;
		// A tree it owns up to having cut only in part is still a miss.
		if (/cut only in part|not seen to the top/.test(message)) hanging++;
		for (const [tx, ty, tz] of places) hanging += await floating(tx, ty, tz);
		return { trees: places.length, hanging };
	};
	if (args.includes('--rooms')) {
		const { x, z } = await place();
		await join1(x, z);
		const y = 200, at = (dx, dy, dz) => `${x + dx} ${y + dy} ${z + dz}`, holds = async (cell, block) => /time is/i.test(await run(`execute if block ${cell} minecraft:${block} run time query gametime`));
		// Nothing grows meanwhile, so what stands at age 0 afterwards is what was planted.
		await run('gamerule minecraft:random_tick_speed 0');
		const only = args.includes('--room') ? args[args.indexOf('--room') + 1] : null;
		const room = async (name, build, work) => {
			if (only && only !== name) return;
			const row = { place: 'room', order: `room-${name}` };
			try {
				await run('kill @e[type=!player]');
				await run(`fill ${at(-12, 0, -12)} ${at(12, 18, 12)} minecraft:air`);
				await run(`fill ${at(-12, -3, -12)} ${at(12, -2, 12)} minecraft:dirt`);
				await run(`fill ${at(-12, -1, -12)} ${at(12, -1, 12)} minecraft:grass_block`);
				await run(`tp Probe ${x + 0.5} ${y} ${z - 7.5} 0 20`);
				await build(); await sleep(1500); await work(row);
			} catch (error) { row.error = String(error?.stack ?? error).slice(0, 600); results.rows.push(row); await save(); console.log(`${row.order} INVALID ${row.error.split('\n')[0]}`); }
		};
		const fence = async () => {
			await run(`fill ${at(-5, 0, -5)} ${at(5, 0, 5)} minecraft:oak_fence`); await run(`fill ${at(-4, 0, -4)} ${at(4, 0, 4)} minecraft:air`);
			await run(`setblock ${at(0, 0, -5)} minecraft:oak_fence_gate[facing=south]`);
		};
		await room('pen', async () => {
			await fence();
			for (const [dx, dz] of [[-2, 0], [2, 0], [-1, 2], [1, 2]]) await run(`summon minecraft:sheep ${at(dx, 0, dz)}`);
			await kit(['wheat 4']);
		}, async row => {
			await order(row, { job: 'breed', what: 'sheep', count: 2 });
			await sleep(3000);
			const inside = number(await run(`execute if entity @e[type=minecraft:sheep,x=${x - 5},y=${y - 1},z=${z - 5},dx=10,dy=3,dz=10]`));
			row.world = { inside, gateShut: await holds(at(0, 0, -5), 'oak_fence_gate[open=false]') };
			await push(row, inside >= 6 && row.world.gateShut && row.state === 'SUCCEEDED');
		});
		const field = async up => {
			await run(`fill ${at(-4, up - 1, -4)} ${at(4, up - 1, 4)} minecraft:farmland[moisture=7]`); await run(`fill ${at(-4, up, -4)} ${at(4, up, 4)} minecraft:wheat[age=7]`);
			await run(`setblock ${at(0, up, 0)} minecraft:air`); await run(`setblock ${at(0, up - 1, 0)} minecraft:water`);
			await kit(['stone_hoe 1']);
		};
		const tended = async (row, up, plants) => {
			await order(row, { job: 'crops', radius: 12 });
			const wheat = await held('wheat'), again = await changed(`fill ${at(-4, up, -4)} ${at(4, up, 4)} minecraft:wheat[age=7] replace minecraft:wheat[age=0]`);
			const soil = await changed(`fill ${at(-4, up - 1, -4)} ${at(4, up - 1, 4)} minecraft:stone replace minecraft:farmland`);
			row.world = { wheat, again, soil };
			return wheat >= plants * 0.95 && again >= plants * 0.95 && row.state === 'SUCCEEDED';
		};
		await room('field', async () => {
			await fence(); await field(0);
			await run(`setblock ${at(2, 0, 2)} minecraft:melon_stem[age=7]`); await run(`setblock ${at(-2, 0, 2)} minecraft:melon_stem[age=7]`);
		}, async row => {
			const done = await tended(row, 0, 78);
			row.world.gateShut = await holds(at(0, 0, -5), 'oak_fence_gate[open=false]');
			await push(row, done && row.world.gateShut);
		});
		await room('raised', async () => { await run(`fill ${at(-5, 0, -5)} ${at(5, 0, 5)} minecraft:dirt`); await field(1); }, async row => push(row, await tended(row, 1, 80)));
		// "Make a wheat farm here, 9x9 with water in the middle."
		await room('nine-by-nine', async () => { await kit(['stone_hoe 1', 'wheat_seeds 64', 'wheat_seeds 16', 'water_bucket 1']); }, async row => {
			await order(row, { job: 'crops', what: 'wheat', count: 80 });
			row.world = { wheat: await changed(`fill ${at(-12, 0, -12)} ${at(12, 0, 12)} minecraft:wheat[age=7] replace minecraft:wheat`), water: await changed(`fill ${at(-12, -1, -12)} ${at(12, -1, 12)} minecraft:stone replace minecraft:water`) };
			await push(row, row.state === 'SUCCEEDED' && row.world.wheat === 80 && row.world.water === 1);
		});
		const grown = async (kind, spots) => {
			for (const [dx, dz] of spots) {
				for (let i = 0; i < 20 && !await holds(at(dx, 0, dz), `${kind}_log`); i++) await run(`place feature minecraft:${kind} ${at(dx, 0, dz)}`);
				if (!await holds(at(dx, 0, dz), `${kind}_log`)) throw new Error(`no ${kind} tree could be placed`);
			}
		};
		// Acacia trunks lean over: their tops hang beside the shaft.
		for (let round = option('--rounds', 1); round > 0; round--) await room('acacias', async () => { await grown('acacia', [[-7, -3], [7, -3], [-7, 7], [7, 7], [0, 2]]); await kit(['stone_axe 1', 'acacia_sapling 5']); }, async row => {
			await order(row, { job: 'trees', what: 'acacia', count: 3, x, y, z, radius: 12 });
			row.world = { logs: await held('acacia_log'), ...await felledPlaces(row.message) };
			await push(row, row.state === 'SUCCEEDED' && row.world.trees >= 3 && row.world.hanging === 0);
		});
		// A hedge somebody set beside the tree is not cut for a sapling.
		const hedge = `${at(-3, 0, 2)} ${at(3, 1, 2)}`;
		await room('hedge', async () => { await grown('oak', [[0, 0]]); await run(`fill ${hedge} minecraft:oak_leaves[persistent=true]`); await kit(['stone_axe 1']); }, async row => {
			await order(row, { job: 'trees', what: 'oak', count: 1 });
			row.world = { hedge: await changed(`fill ${hedge} minecraft:stone replace minecraft:oak_leaves[persistent=true]`), ...await felledPlaces(row.message) };
			await push(row, row.world.hedge === 14 && row.world.trees === 1 && row.world.hanging === 0);
		});
		const canal = () => run(`fill ${at(-8, -1, 0)} ${at(8, -1, 0)} minecraft:water`);
		await room('cane', async () => {
			await canal();
			await run(`fill ${at(-5, 0, 1)} ${at(4, 2, 1)} minecraft:sugar_cane`); await kit([]);
		}, async row => {
			await order(row, { job: 'pick', what: 'sugar_cane', count: 12 });
			row.world = { bag: await held('sugar_cane'), roots: await changed(`fill ${at(-5, 0, 1)} ${at(4, 0, 1)} minecraft:stone replace minecraft:sugar_cane`) };
			await push(row, row.state === 'SUCCEEDED' && row.world.bag >= 12 && row.world.roots === 10);
		});
		await room('cane-patch', async () => { await canal(); await kit(['sugar_cane 12']); }, async row => {
			await order(row, { job: 'crops', what: 'sugar_cane', count: 10 });
			row.world = { standing: await changed(`fill ${at(-9, 0, -2)} ${at(9, 0, 2)} minecraft:stone replace minecraft:sugar_cane`) };
			await push(row, row.state === 'SUCCEEDED' && row.world.standing >= 10);
		});
		const BUSHES = [[0, 0], [1, 0], [0, 1], [1, 1], [4, 3], [-4, 2]];
		await room('berries', async () => { for (const [dx, dz] of BUSHES) await run(`setblock ${at(dx, 0, dz)} minecraft:sweet_berry_bush[age=3]`); await kit(['bone_meal 3']); }, async row => {
			await order(row, { job: 'pick', what: 'berries', count: 8 });
			let bushes = 0;
			for (const [dx, dz] of BUSHES) if (await holds(at(dx, 0, dz), 'sweet_berry_bush')) bushes++;
			row.world = { bag: await held('sweet_berries'), bushes, boneMeal: await held('bone_meal') };
			await push(row, row.state === 'SUCCEEDED' && row.world.bag >= 8 && bushes === BUSHES.length && row.world.boneMeal === 3 && row.hurt === 0);
		});
		await room('pumpkins', async () => {
			for (const [dx, dz] of [[-3, 0], [2, 1], [5, 4]]) await run(`setblock ${at(dx, 0, dz)} minecraft:pumpkin`);
			await run(`fill ${at(-1, 0, 5)} ${at(1, 0, 5)} minecraft:oak_planks`); await run(`fill ${at(-1, 1, 5)} ${at(1, 1, 5)} minecraft:pumpkin`);
			await kit([]);
		}, async row => {
			await order(row, { job: 'pick', what: 'pumpkins' });
			row.world = { bag: await held('pumpkin'), decoration: await changed(`fill ${at(-1, 1, 5)} ${at(1, 1, 5)} minecraft:stone replace minecraft:pumpkin`) };
			await push(row, row.state === 'SUCCEEDED' && row.world.bag === 3 && row.world.decoration === 3);
		});
		const STALKS = [[-3, 0], [0, 1], [3, 0], [1, 4]];
		await room('bamboo', async () => { for (const [dx, dz] of STALKS) await run(`fill ${at(dx, 0, dz)} ${at(dx, 7, dz)} minecraft:bamboo`); await kit([]); }, async row => {
			await order(row, { job: 'pick', what: 'bamboo', count: 16 });
			let roots = 0;
			for (const [dx, dz] of STALKS) if (await holds(at(dx, 0, dz), 'bamboo')) roots++;
			row.world = { bag: await held('bamboo'), roots };
			await push(row, row.state === 'SUCCEEDED' && row.world.bag >= 16 && roots === STALKS.length);
		});
		await run('gamerule minecraft:random_tick_speed 3');
		await run('forceload remove all');
	}
	const WILD = [
		{ what: 'sugar_cane', biomes: ['river', 'swamp', 'beach'] }, { patch: true, what: 'sugar_cane', biomes: ['river'] }, { what: 'sweet_berries', block: 'sweet_berry_bush', biomes: ['taiga', 'old_growth_spruce_taiga'] },
		{ what: 'sugar_cane', biomes: ['swamp', 'river', 'desert'] }, { patch: true, what: 'sugar_cane', biomes: ['river'] }, { what: 'pumpkin', biomes: ['plains', 'forest', 'taiga'] },
		{ what: 'sugar_cane', biomes: ['river', 'beach', 'swamp'] }, { patch: true, what: 'sugar_cane', biomes: ['swamp', 'river'] }, { what: 'melon', biomes: ['jungle', 'sparse_jungle'] },
		{ what: 'sugar_cane', biomes: ['desert', 'river'] }, { patch: true, what: 'sugar_cane', biomes: ['river'] }, { what: 'bamboo', biomes: ['bamboo_jungle'] },
	];
	/** Every cell of a kind in a box, by halving it wherever some stand. */
	const cells = async ([ax, ay, az, bx, by, bz], kind) => {
		const n = await cloned(`${ax} ${ay} ${az} ${bx} ${by} ${bz}`, ax, az, kind);
		if (n === 0) return [];
		if (n === (bx - ax + 1) * (by - ay + 1) * (bz - az + 1)) {
			const all = [];
			for (let x = ax; x <= bx; x++) for (let y = ay; y <= by; y++) for (let z = az; z <= bz; z++) all.push([x, y, z]);
			return all;
		}
		const size = [bx - ax, by - ay, bz - az], long = size.indexOf(Math.max(...size));
		const mid = [ax, ay, az][long] + Math.floor(size[long] / 2), left = [ax, ay, az, bx, by, bz], right = [...left];
		left[3 + long] = mid; right[long] = mid + 1;
		return [...await cells(left, kind), ...await cells(right, kind)];
	};
	const picks = option('--picks', 0);
	for (let index = 0; index < picks; index++) {
		const wild = WILD[index % WILD.length], id = `w${String(index).padStart(2, '0')}`, row = { place: id, order: wild.patch ? 'cane-patch' : `pick-${wild.what}` }, kind = `minecraft:${wild.block ?? wild.what}`;
		try {
			let spot = null;
			for (let draw = 0; !spot && draw < 40; draw++) {
				const near = /\[(-?\d+), (?:~|-?\d+), (-?\d+)\]/.exec(await run(`execute positioned ${between(-9000, 9000)} 64 ${between(-9000, 9000)} run locate biome minecraft:${wild.biomes[draw % wild.biomes.length]}`));
				if (!near) continue;
				await run('forceload remove all');
				const [x, z] = near.slice(1).map(Number);
				await load(x, z);
				const found = await cells([x - 15, 60, z - 15, x + 16, 88, z + 16], wild.patch ? 'minecraft:water' : kind).catch(() => []);
				const at = wild.patch ? found.find(cell => cell[1] === 62) : found[Math.floor(random() * found.length)];
				// The body starts on dry ground a short walk off, never in the water or in a tree.
				for (let step = 0; at && !spot && step < 24; step++) {
					const angle = random() * Math.PI * 2, far = 4 + random() * 6, sx = Math.round(at[0] + Math.cos(angle) * far), sz = Math.round(at[2] + Math.sin(angle) * far);
					const ground = await Promise.all(['grass_block', 'dirt', 'sand', 'podzol', 'coarse_dirt'].map(block => surface(sx, sz, `execute if block ~ ~-1 ~ minecraft:${block} if block ~ ~ ~ #minecraft:air run time query gametime`)));
					if (ground.some(reply => /time is/i.test(reply))) spot = { x: sx, z: sz, at };
				}
				if (!spot) results.thrownAgain++;
			}
			if (!spot) throw new Error(`no wild ${wild.what} found in 40 draws`);
			const { x, z } = spot;
			Object.assign(row, { x, z });
			if (!agent) await join1(x, z);
			await run(`kill @e[type=!player,x=${x},y=64,z=${z},distance=..64]`);
			await surface(x, z, 'tp Probe ~ ~ ~ 0 20'); await run('execute as Probe at @s run tp @s ~ ~ ~');
			await sleep(1500);
			const feet = Math.floor(Number(/\[\s*[-\d.]+d?,\s*([-\d.]+)/.exec(await run('data get entity Probe Pos'))[1]));
			const box = [x - 12, feet - 5, z - 12, x + 12, feet + 6, z + 12];
			if (wild.patch) {
				await kit(['sugar_cane 8']);
				const before = await cells(box, kind);
				// A bank: soil level with water beside it, open above. Read before the order; too few, or cane there already, is no place for a new patch.
				const water = new Set((await cells([x - 12, feet - 5, z - 12, x + 12, feet, z + 12], 'minecraft:water')).map(cell => cell.join())), beside = new Set();
				for (const cell of water) {
					const [wx, wy, wz] = cell.split(',').map(Number);
					for (const [cx, cz] of [[wx + 1, wz], [wx - 1, wz], [wx, wz + 1], [wx, wz - 1]])
						if (!water.has([cx, wy, cz].join()) && Math.abs(cx - x) <= 12 && Math.abs(cz - z) <= 12) beside.add([cx, wy, cz].join());
				}
				let banks = 0;
				for (const cell of beside) {
					const [cx, cy, cz] = cell.split(',').map(Number);
					if (!await passed(`block ${cx} ${cy + 1} ${cz} #minecraft:air`)) continue;
					for (const soil of ['grass_block', 'dirt', 'sand', 'mud', 'podzol', 'coarse_dirt']) if (await passed(`block ${cx} ${cy} ${cz} minecraft:${soil}`)) { banks++; break; }
				}
				if (banks < 8 || before.length) { results.thrownAgain++; index--; console.log(`${id} ${banks} bank cells, ${before.length} cane here, drawn again`); continue; }
				await order(row, { job: 'crops', what: 'sugar_cane', count: 8, radius: 12 });
				const roots = list => list.filter(([cx, cy, cz]) => !list.some(cell => cell[0] === cx && cell[1] === cy - 1 && cell[2] === cz)).length;
				row.world = { rootsBefore: roots(before), banks, roots: roots(await cells(box, kind)) };
				await push(row, row.state === 'SUCCEEDED' && row.world.roots >= 8 && row.world.roots >= row.world.rootsBefore);
			} else {
				await kit([]);
				const grown = await cells(box, kind), has = (cx, cy, cz) => grown.some(cell => cell[0] === cx && cell[1] === cy && cell[2] === cz);
				let able = 0;
				for (const [cx, cy, cz] of grown) {
					if (wild.what === 'sweet_berries') able += /time is/i.test(await run(`execute if block ${cx} ${cy} ${cz} ${kind}[age=3] run time query gametime`)) ? 2 : /time is/i.test(await run(`execute if block ${cx} ${cy} ${cz} ${kind}[age=2] run time query gametime`)) ? 1 : 0;
					else if (wild.what === 'melon') able += 3;
					else if (wild.what === 'pumpkin') able += 1;
					else if (has(cx, cy - 1, cz)) able += 1;
				}
				const count = Math.min(12, Math.ceil(able * 2 / 3));
				Object.assign(row, { able, count });
				if (count === 0) { results.thrownAgain++; index--; console.log(`${id} nothing grown here, drawn again`); continue; }
				await order(row, { job: 'pick', what: wild.what, count, radius: 12 });
				const after = await cells(box, kind);
				const roots = grown.filter(([cx, cy, cz]) => !has(cx, cy - 1, cz)), left = roots.filter(root => after.some(cell => cell.join() === root.join())).length;
				row.world = { able, bag: await held(wild.what === 'melon' ? 'melon_slice' : wild.what), roots: roots.length, rootsLeft: left };
				await push(row, row.state === 'SUCCEEDED' && row.world.bag >= count && (['melon', 'pumpkin'].includes(wild.what) || left === roots.length));
			}
		} catch (error) { row.error = String(error?.stack ?? error).slice(0, 600); results.rows.push(row); await save(); console.log(`${id} ${row.order} INVALID ${row.error.split('\n')[0]}`); }
	}
	for (let index = 0; index < (picks ? 0 : places); index++) {
		const { x, z } = await place(), id = `p${String(index).padStart(2, '0')}`;
		if (!agent) await join1(x, z);
		const back = async () => { await surface(x, z, 'tp Probe ~ ~ ~ 0 20'); await run('execute as Probe at @s run tp @s ~ ~ ~'); await run('kill @e[type=item]'); await sleep(1000); };
		const y = async () => Math.floor(Number(/\[\s*[-\d.]+d?,\s*([-\d.]+)/.exec(await run('data get entity Probe Pos'))[1]));
		const guarded = async (name, work) => {
			if (args.includes('--no-fields') && /field/.test(name)) return;
			const row = { place: id, x, z, order: name };
			try { await work(row); } catch (error) { row.error = String(error?.stack ?? error).slice(0, 600); results.rows.push(row); await save(); console.log(`${id} ${name} INVALID ${row.error.split('\n')[0]}`); }
		};
		await back();
		const feet = await y();
		const box = (up = 10) => `${x - 20} ${feet - 9} ${z - 20} ${x + 20} ${feet + up - 1} ${z + 20}`;
		// The world's own count, never the bot's word: no order is asked where no player could do it.
		const land = { biome: '', ground: 0, logs: 0 };
		const columns = [];
		for (let dx = -9; dx <= 9; dx += 3) for (let dz = -9; dz <= 9; dz += 3) for (const block of ['grass_block', 'dirt'])
			columns.push(surface(x + dx, z + dz, `execute if block ~ ~-1 ~ minecraft:${block} run time query gametime`));
		land.ground = (await Promise.all(columns)).filter(reply => /time is/i.test(reply)).length;
		land.logs = await cloned(`${x - 10} ${feet - 4} ${z - 10} ${x + 10} ${feet + 9} ${z + 10}`, x - 10, z - 10, '#minecraft:logs');
		for (const biome of ['desert', 'beach', 'snowy_beach', 'stony_shore', 'stony_peaks', 'jagged_peaks', 'frozen_peaks', 'snowy_slopes', 'badlands', 'wooded_badlands', 'eroded_badlands', 'mangrove_swamp', 'mushroom_fields', 'grove', 'windswept_gravelly_hills'])
			if (/time is/i.test(await run(`execute if biome ${x} ${feet} ${z} minecraft:${biome} run time query gametime`))) land.biome = biome;
		(results.land ??= []).push({ place: id, x, z, ...land });
		console.log(`${id} ${x} ${feet} ${z} ${land.biome || 'other biome'}: open grass or dirt at ${land.ground} of 49 columns, ${land.logs} logs`);
		let wheat = 0;
		if (land.ground >= 10) await guarded('new-field', async row => {
			await kit(['stone_hoe 1', 'wheat_seeds 8', 'water_bucket 1']);
			// Wheat that stood here before (a village's) is taken out, so every plant counted afterwards is the order's.
			const old = await changed(`fill ${box()} minecraft:air replace minecraft:wheat`);
			await run('kill @e[type=item]');
			await order(row, { job: 'crops', what: 'wheat', count: 8 });
			wheat = await changed(`fill ${box()} minecraft:wheat[age=7] replace minecraft:wheat`);
			row.world = { old, wheat };
			await push(row, wheat >= 8 && row.state === 'SUCCEEDED');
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
			const count = async () => number(await run(`execute if entity @e[type=minecraft:${herd.what},x=${x},y=${feet},z=${z},distance=..48]`));
			const before = await count();
			if (before !== 4) throw new Error(`${before} animals stand there instead of 4`);
			await order(row, { job: herd.job, what: herd.what, count: herd.count });
			await sleep(4000);
			row.world = { before, after: await count(), wool: herd.job === 'shear' ? await held('white_wool') + await held('black_wool') + await held('gray_wool') + await held('light_gray_wool') + await held('brown_wool') + await held('pink_wool') : undefined, milk: herd.job === 'milk' ? await held('milk_bucket') : undefined };
			await push(row, row.state === 'SUCCEEDED' && (herd.job === 'breed' ? row.world.after >= before + herd.count : herd.job === 'shear' ? row.world.wool >= herd.count : row.world.milk >= herd.count));
		});
		let woods = false;
		const pale = /time is/i.test(await run(`execute if biome ${x} ${feet} ${z} minecraft:dark_forest run time query gametime`)) || /time is/i.test(await run(`execute if biome ${x} ${feet} ${z} minecraft:pale_garden run time query gametime`));
		for (const tag of ['is_forest', 'is_taiga', 'is_jungle', 'is_savanna']) woods ||= /time is/i.test(await run(`execute if biome ${x} ${feet} ${z} #minecraft:${tag} run time query gametime`));
		if (woods && !pale && land.logs >= 12) await guarded('two-trees', async row => {
			await back(); await kit(['stone_axe 1', ...SAPLINGS.slice(0, 6).map(kind => `${kind}_sapling 2`)]);
			await order(row, { job: 'trees', count: 2 });
			let saplings = 0;
			for (const kind of SAPLINGS) saplings += await changed(`fill ${box()} minecraft:${kind}_sapling[stage=1] replace minecraft:${kind}_sapling`);
			let logs = 0;
			for (const kind of SAPLINGS) logs += await held(`${kind}_log`);
			// Each tree it says it felled: no log may still hang in the air there.
			const { trees, hanging } = await felledPlaces(row.message);
			row.world = { logs, saplings, trees, hanging };
			await push(row, row.state === 'SUCCEEDED' && logs >= 6 && saplings >= 2 && trees >= 2 && hanging === 0);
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
