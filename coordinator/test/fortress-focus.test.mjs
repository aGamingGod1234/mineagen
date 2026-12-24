import test from 'node:test';
import assert from 'node:assert/strict';
import { LiveTaskViews } from '../src/live-task-view.mjs';
import { emptyKnown, evaluatePlanCheck, rememberPlanFacts, restoreKnown } from '../src/plan-checks.mjs';
import { blazeCages } from '../src/spawner-evidence.mjs';
import { item, armor, record, scenarios } from './fixtures/progress/scenarios.mjs';

const player = { ...record, currentGoalSpec: { predicate: { type: 'entity_killed_by_agent', entityType: 'minecraft:ender_dragon' } } };
const step = (id, kind, check, ...dependsOn) => ({ id, label: id, check, dependsOn, kind, status: 'pending', evidence: null, detail: '' });
const plan = { steps: [
	step('visit', 'milestone', 'in:minecraft:the_nether'),
	step('trade', 'inventory', 'has:minecraft:ender_pearl|minecraft:ender_eye*12', 'visit'),
	step('bridge', 'world', 'seen:minecraft:fortress', 'visit'),
	step('cage', 'world', 'seen:minecraft:spawner', 'bridge'),
	step('supply', 'inventory', 'has:minecraft:blaze_rod*7 | has:minecraft:blaze_powder|minecraft:ender_eye*12', 'cage'),
] };
const sight = { structure: 'nether fortress', x: 13, y: 64, z: -8 };
function sample(ms, overrides = {}) {
	const o = structuredClone(scenarios[0].observation);
	o.observedAtEpochMs = ms;
	o.world.gameTime = Math.floor(ms / 50);
	o.world.biome = 'minecraft:warped_forest';
	o.entities = [{ type: 'minecraft:enderman', distance: 7, alive: true }];
	o.inventory.items = [...armor('iron'), { ...item('iron_sword'), slot: 1 }, item('ender_pearl', 2)];
	return Object.assign(o, overrides);
}
async function approach(first = {}) {
	const v = new LiveTaskViews();
	v.suggest(player.agentId, player.currentGoal, plan);
	await v.observe(player, sample(1_000, { sighted: { structures: [sight] }, ...first }));
	return v;
}
test('a local fortress keeps spawner search ahead of partly collected pearls through retreat and a quiet handback', async () => {
	const v = await approach();
	for (const [ms, hurt] of [[1_000, false], [20_000, true], [51_000, false]]) {
		if (ms !== 1_000) {
			const o = sample(ms);
			if (hurt) Object.assign(o.player, { health: 9, threats: [{ type: 'minecraft:blaze', distance: 7, targeting: true }] });
			await v.observe(player, o);
		}
		assert.match(v.goalLine(player), /next: cage/);
		assert.match(v.doingLine(player), /^Doing: cage/);
		assert.match(v.progress(player), /open cage.*open trade/);
		const now = v.continuity(player);
		assert.match(now.route, /fortress.*13,64,-8.*spawner/i);
		if (hurt) assert.match(now.route, /retreat|heal/i);
		assert.doesNotMatch(now.route, /fight_until|hunt here|find a fortress/);
		assert.doesNotMatch(now.options ?? '', /Fortress search|bastion first|ender_pearl:/);
		assert.equal(now.hunt, undefined);
		assert.equal(v.skillLine(player), null);
	}
});
test('sighting the spawner hands the lead to rods, and sufficient rods or powder releases it', async () => {
	const v = await approach();
	await v.observe(player, sample(2_000, { sighted: { blocks: [{ blockId: 'minecraft:spawner', x: 3, y: 64, z: 4 }] } }));
	assert.match(v.goalLine(player), /next: supply/);
	for (const [name, count] of [['blaze_rod', 7], ['blaze_powder', 12], ['ender_eye', 12]]) {
		const other = await approach(), o = sample(2_000);
		o.inventory.items.push({ ...item(name, count), slot: 3 });
		await other.observe(player, o);
		assert.doesNotMatch(other.goalLine(player) ?? '', /next: cage/);
		assert.doesNotMatch(other.continuity(player)?.route ?? '', /13,64,-8/);
	}
});
test('an old, distant, remembered or unverified structure cannot start a local search', async () => {
	for (const first of [
		{ sighted: { structures: [] }, blocks: [{ blockId: 'minecraft:nether_bricks', x: 3, y: 64, z: 4 }] },
		{ continuity: { rememberedSections: ['sighted'] } },
		...[{ x: 120 }, { y: -12 }, { structure: 'bastion' }, { visible: false }, { remembered: true }, { observedAtEpochMs: 500 }].map(fields => ({ sighted: { structures: [{ ...sight, ...fields }] } })),
	]) {
		const v = await approach(first);
		assert.match(v.goalLine(player), /next: trade/, JSON.stringify(first));
	}
});
for (const boundary of ['time', 'distance', 'world', 'dimension', 'death', 'goal', 'inventory', 'clock rollback']) {
	test(`a fortress lead cannot cross a ${boundary} boundary`, async () => {
		const v = await approach();
		const o = sample(3_000), r = { ...player };
		if (boundary === 'time') o.observedAtEpochMs += 180_000;
		if (boundary === 'distance') o.player.x = 160;
		if (boundary === 'world') o.world.worldId = 'another-world';
		if (boundary === 'dimension') o.world.dimension = 'minecraft:overworld';
		if (boundary === 'death') o.player.dead = true;
		if (boundary === 'goal') r.goalRevision++;
		if (boundary === 'inventory') o.inventory.partial = true;
		if (boundary === 'clock rollback') o.world.gameTime = 1;
		await v.observe(r, o);
		if (!['time', 'distance', 'inventory', 'clock rollback'].includes(boundary)) await v.observe(r, sample(4_000));
		assert.doesNotMatch(v.goalLine(r) ?? '', /next: cage/);
		assert.doesNotMatch(v.continuity(r)?.route ?? '', /13,64,-8/);
	});
}

const cage = { blockId: 'minecraft:spawner', x: 3, y: 64, z: 4 };
const blaze = { ...cage, appearance: { mob: 'minecraft:blaze' } };
const magma = { ...cage, appearance: { mob: 'minecraft:magma_cube' } };

for (const earlier of ['dungeon', 'bastion', 'other fortress', 'far unidentified cage']) {
	test(`a spawner at a ${earlier} cannot finish this fortress search`, async () => {
		const v = new LiveTaskViews();
		v.suggest(player.agentId, player.currentGoal, plan);
		const o = sample(1_000);
		if (earlier === 'dungeon') {
			o.world.dimension = 'minecraft:overworld';
			o.blocks = [{ ...cage, appearance: { mob: 'minecraft:zombie' } }];
		} else if (earlier === 'bastion') {
			o.sighted.structures = [{ ...sight, structure: 'bastion' }];
			o.blocks = [magma];
		} else {
			o.player.x = 480;
			o.blocks = [{ ...(earlier === 'other fortress' ? blaze : cage), x: 481 }];
			if (earlier === 'other fortress') o.sighted.structures = [{ ...sight, x: 475 }];
		}
		await v.observe(player, o);
		if (earlier !== 'other fortress') {
			assert.doesNotMatch(v.skillLine(player) ?? '', /minecraft:blaze/);
			assert.doesNotMatch(v.continuity(player)?.route ?? '', /hold the spawner/);
		}
		await v.observe(player, sample(5_000, { sighted: { structures: [sight] } }));
		assert.match(v.progress(player), /^open cage\[unmet:seen spawner/);
		assert.match(v.goalLine(player), /next: cage/);
		assert.match(v.continuity(player).route, /Search a covered branch/);
		assert.equal(v.skillLine(player), null);
	});
}

test('a close look corrects an ambiguous cage and a later distant look preserves that correction', async () => {
	const v = await approach({ blocks: [cage] });
	assert.match(v.goalLine(player), /next: supply/);
	for (const [time, blocks] of [[2_000, [magma]], [3_000, [cage]], [4_000, []]]) {
		await v.observe(player, sample(time, { blocks }));
		assert.match(v.goalLine(player), /next: cage/);
		assert.equal(v.skillLine(player), null);
	}
	await v.observe(player, sample(5_000, { blocks: [magma, { ...blaze, y: 68 }] }));
	assert.match(v.goalLine(player), /next: supply/);
	assert.match(v.skillLine(player), /minecraft:blaze .*spawner 6 m/);
});

test('a hidden blaze cage remains a lead, while an injury never suggests an attack or an alternate hunt', async () => {
	const v = await approach({ blocks: [blaze] });
	for (const [ms, hp] of [[1_500, 20], [2_000, 9], [3_000, 20]]) {
		const o = sample(ms);
		o.player.health = hp;
		await v.observe(player, o);
		const now = v.continuity(player);
		assert.match(v.goalLine(player), /next: supply/);
		assert.equal(now.hunt, undefined);
		assert.doesNotMatch(now.options ?? '', /ender_pearl:|Fortress search/);
		if (hp < 16) {
			assert.match(now.route, /cover.*heal/i);
			assert.doesNotMatch(now.route, /fight_until/);
			assert.equal(v.skillLine(player), null);
		} else {
			assert.match(now.route, /hold the spawner/);
			assert.match(v.skillLine(player), /mob:minecraft:blaze/);
		}
	}
});

test('a stale, unseen or remembered cage cannot complete a fortress step', async () => {
	for (const bad of [
		{ blocks: [blaze], continuity: { rememberedSections: ['blocks'] } },
		{ landmarks: [blaze], continuity: { rememberedSections: ['landmarks'] } },
		{ sighted: { blocks: [blaze] }, continuity: { rememberedSections: ['sighted'] } },
		...[{ remembered: true }, { visible: false }, { observedAtEpochMs: 1_500 }, { lastSeenTick: 1 },
			{ dimension: 'minecraft:overworld' }].map(extra => ({ blocks: [{ ...blaze, ...extra }] })),
	]) {
		const v = await approach();
		await v.observe(player, sample(2_000, bad));
		assert.match(v.goalLine(player), /next: cage/, JSON.stringify(bad));
		assert.equal(v.skillLine(player), null);
	}
});

test('a short local lead keeps an explicit choice of the pearl step intact', async () => {
	const v = await approach();
	await v.operate(player, { operation: 'intent', intent: { step: 'trade', why: 'Gather the remaining pearls here' }, actionId: 'chosen' });
	await v.observe(player, sample(2_000));
	assert.match(v.goalLine(player), /next: trade/);
	await v.operate(player, { operation: 'retire_intent', actionId: 'chosen' });
	assert.match(v.goalLine(player), /next: cage/);
});

test('a blaze cage seen replaced by another block stays forgotten after looking away, and a new cage there counts again', async () => {
	const v = await approach({ blocks: [blaze] });
	assert.match(v.skillLine(player), /minecraft:blaze .*spawner/);
	for (const [time, blocks] of [[2_000, [{ ...cage, blockId: 'minecraft:cobblestone' }]], [3_000, []], [4_000, []]]) {
		await v.observe(player, sample(time, { blocks }));
		assert.equal(v.skillLine(player), null, `at ${time}`);
		assert.doesNotMatch(v.continuity(player)?.route ?? '', /hold the spawner/);
	}
	await v.observe(player, sample(5_000, { blocks: [blaze] }));
	await v.observe(player, sample(6_000, { blocks: [] }));
	assert.match(v.skillLine(player), /minecraft:blaze .*spawner/);
});

test('a blaze cage the bot breaks itself is no place to wait for blazes, and breaking another block changes nothing', async () => {
	for (const [x, waits] of [[cage.x, false], [cage.x + 1, true]]) {
		const v = await approach({ blocks: [blaze] });
		await v.observe(player, sample(2_000, { blocks: [] }));
		await v.actionReceipt(player, { actionId: 'break-1', actionType: 'break_block', goalRevision: player.goalRevision, state: 'SUCCEEDED',
			reasonCode: 'BLOCK_BROKEN', arguments: { x, y: cage.y, z: cage.z }, observedAtEpochMs: 2_500 });
		await v.observe(player, sample(3_000, { blocks: [] }));
		assert.equal(/minecraft:blaze .*spawner/.test(v.skillLine(player) ?? ''), waits, `x ${x}`);
		assert.equal(/hold the spawner/.test(v.continuity(player)?.route ?? ''), waits, `x ${x}`);
	}
});

test('a broken cage stays broken through a save, and still counts as seen', () => {
	const known = emptyKnown();
	const nether = (blocks) => sample(1_000, { blocks });
	rememberPlanFacts(known, nether([blaze]));
	rememberPlanFacts(known, nether([{ ...cage, blockId: 'minecraft:cobblestone' }]));
	const restored = restoreKnown(JSON.parse(JSON.stringify(known)));
	const [row] = restored.structuresSeen.filter((r) => r.id === 'minecraft:spawner');
	assert.equal(row.gone, true);
	assert.deepEqual(blazeCages(nether([]), restored.structuresSeen, null), []);
	assert.equal(evaluatePlanCheck('seen:minecraft:spawner', nether([]), restored).ok, true);
});

test('a blaze spawner found at a second fortress stays found after two minutes in cover', async () => {
	const v = new LiveTaskViews();
	v.suggest(player.agentId, player.currentGoal, plan);
	const y = 64, at = (ms, x, seen = {}) => { const o = sample(ms, seen); o.position = { x, y, z: 0 }; Object.assign(o.player, o.position); return o; };
	await v.observe(player, at(1_000, 0, { sighted: { structures: [{ ...sight, y }] } }));
	const cage = { blockId: 'minecraft:spawner', x: 603, y, z: 4, appearance: { mob: 'minecraft:blaze' } };
	await v.observe(player, at(200_000, 600, { sighted: { structures: [{ ...sight, x: 610, y }], blocks: [cage] } }));
	assert.match(v.goalLine(player), /next: supply/);
	await v.observe(player, at(330_000, 600));
	assert.match(v.goalLine(player), /next: supply/, 'the far first fortress cannot reopen the spawner step');
});

test('at a known blaze spawner a blaze taking aim is the fight, while a low health bar, fire or another mob still means cover', async () => {
	const aim = (type) => ({ threats: [{ type: `minecraft:${type}`, distance: 9, targeting: true }] });
	for (const [state, fights] of [[{}, true], [aim('blaze'), true], [{ health: 15 }, false], [{ health: 9, ...aim('blaze') }, false],
		[{ onFire: true, ...aim('blaze') }, false], [aim('wither_skeleton'), false], [{ threats: [...aim('blaze').threats, ...aim('ghast').threats] }, false]]) {
		const v = await approach({ blocks: [blaze] }), o = sample(2_000, { blocks: [blaze] });
		Object.assign(o.player, { health: 20 }, state);
		await v.observe(player, o);
		assert.match(v.continuity(player).route, fights ? /hold the spawner/ : /take cover, retreat or heal/, JSON.stringify(state));
		assert.equal(/mob:minecraft:blaze/.test(v.skillLine(player) ?? ''), fights, JSON.stringify(state));
	}
});

test('at a known blaze spawner the reflex a blaze shot sets off does not end the fight; on the way there it still does', async () => {
	for (const id of ['default-defend', 'default-fireball', 'default-arrow', 'default-arrow-dodge', 'default-edge']) {
		const v = await approach({ blocks: [blaze] }), firing = { reflexes: { firing: { id } } };
		await v.observe(player, sample(2_000, { blocks: [blaze], ...firing }));
		assert.match(v.continuity(player).route, /hold the spawner/, id);
		assert.match(v.skillLine(player) ?? '', /mob:minecraft:blaze/, id);
		const hurt = sample(3_000, { blocks: [blaze], ...firing });
		hurt.player.health = 9;
		await v.observe(player, hurt);
		assert.match(v.continuity(player).route, /take cover, retreat or heal/, id);
		const searching = await approach();
		await searching.observe(player, sample(2_000, firing));
		assert.match(searching.continuity(player).route, /take cover, retreat or heal/, id);
	}
});

test('an identified blaze cage over 64 blocks along the same fortress keeps its step done; an unidentified one there does not count', () => {
	const at = (x, mob) => ({ id: 'minecraft:spawner', dimension: 'minecraft:the_nether', x, y: 64, z: -8, ...(mob ? { mob } : {}) });
	const o = sample(1_000), lead = { x: 13, y: 64, z: -8 };
	const found = (row) => blazeCages(o, [row], lead).length === 1;
	assert.deepEqual([at(70), at(110), at(110, 'minecraft:blaze'), at(200, 'minecraft:blaze'), at(110, 'minecraft:magma_cube'), at(490, 'minecraft:blaze')].map(found),
		[true, false, true, true, false, false]);
});

test('with fortress.focus off no fortress leads the plan or holds back the fight', async (t) => {
	process.env.MINEAGEN_FORTRESS_FOCUS = 'off';
	t.after(() => { delete process.env.MINEAGEN_FORTRESS_FOCUS; });
	const v = await approach();
	assert.match(v.goalLine(player), /next: trade/);
	assert.doesNotMatch(v.continuity(player).route, /fortress seen at/);
	const o = sample(2_000, { blocks: [blaze] });
	Object.assign(o.player, { health: 9 });
	await v.observe(player, o);
	assert.match(v.continuity(player).route, /hold the spawner/);
});
