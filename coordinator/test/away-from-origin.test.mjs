import test from 'node:test';
import assert from 'node:assert/strict';
import { offWay } from '../src/ore-lead-geometry.mjs';
import { witherOnLeg, corridorFloor } from '../src/fortress-approach.mjs';
import { goldSourceFact } from '../src/gold-source-facts.mjs';
import { gatherInReach, gatherStand, gatherTarget } from '../src/gather-targets.mjs';
import { intersectEyes, trustedCross } from '../src/find-eyes.mjs';
import { lootSources } from '../src/loot-sources.mjs';
import { blazeCages } from '../src/spawner-evidence.mjs';
import { portalInView } from '../src/respawn-recovery.mjs';
import { sameVein } from '../src/wake-filter.mjs';
import { DugStairs } from '../src/resource-facts.mjs';
import { yawCompass } from '../src/danger-glance.mjs';

// A test world built around 0,0 cannot tell "a - b" from "a + b". Each scene here is laid out by hand near 0,0, with a
// known answer, and then played again in places far away from it on both sides of zero: the answer must not change.
const PLACES = [[0, 0, 0], [1200, -40, 3400], [-917, 23, 1501], [2048, 11, -733], [-3000, -7, -4100]];

function everywhere(name, scene) {
	test(name, () => {
		for (const [px, py, pz] of PLACES) scene((x, y, z, rest = {}) => ({ ...rest, x: x + px, y: y + py, z: z + pz }), (p) => p && { x: p.x - px, y: p.y - py, z: p.z - pz }, `at ${px},${py},${pz}`);
	});
}

const near = (told, expected, where) => assert.ok(Math.abs(told - expected) < 1e-6, `${told} should be ${expected} ${where}`);

everywhere('how far ore lies off the walk is measured from the walked line', (at, _, where) => {
	const player = at(0.5, 64, 0.5), args = at(30.5, 64, 40.5);
	// The walk is 50 long, 3 east for each 4 south.
	near(offWay(at(15, 60, 20), player, args), 0, where);
	near(offWay(at(19, 60, 17), player, args), 5, where);
	near(offWay(at(-3, 60, -4), player, args), 5, where);
	near(offWay(at(36, 60, 48), player, args), 10, where);
	near(offWay(at(3, 60, 4), player, player), 5, where);
});

everywhere('a wither skeleton counts when it is near the leg or the floor', (at, back, where) => {
	const from = at(0, 64, 0), floor = at(60, 70, 30);
	const on = witherOnLeg(from, floor, [at(20, 67, 13)]);
	near(on.distance, Math.hypot(20, 3, 13), where);
	near(on.toFloor, Math.hypot(40, 3, 17), where);
	// The foot of the perpendicular is t of the way along the leg.
	const t = (20 * 60 + 3 * 6 + 13 * 30) / (60 ** 2 + 6 ** 2 + 30 ** 2);
	near(on.toPath, Math.hypot(20 - 60 * t, 3 - 6 * t, 13 - 30 * t), where);
	assert.equal(witherOnLeg(from, floor, [at(20, 67, 25), at(-7, 64, 0), at(30, 85, 15)]), null, where);
	near(witherOnLeg(from, floor, [at(70, 70, 42)]).toPath, Math.hypot(10, 12), where);
	assert.deepEqual(back(witherOnLeg(from, floor, [at(58, 69, 28), at(3, 64, 2), at(31, 67, 15)])), { x: 3, y: 64, z: 2 }, where);
	const bricks = (...rows) => new Set(rows.map((row) => { const p = at(...row); return `${p.x},${p.y},${p.z}`; }));
	assert.equal(corridorFloor(at(5.5, 64, 6.5), bricks([4, 64, 6], [6, 65, 6])), true, where);
	assert.equal(corridorFloor(at(5.5, 64, 6.5), bricks([5, 64, 5], [5, 64, 7])), true, where);
	assert.equal(corridorFloor(at(5.5, 64, 6.5), bricks([4, 64, 6], [5, 64, 7])), false, where);
});

everywhere('the nearest seen gold is the one named', (at, _, where) => {
	const gold = (x, y, z) => at(x, y, z, { blockId: 'minecraft:gold_block' });
	for (const [x, y, z] of [[4, 64, 0], [0, 64, -4], [0, 69, 0], [-4, 63, 1]]) {
		const rows = [gold(-9, 64, 0), gold(x, y, z), gold(0, 64, 9), gold(9, 64, 9), gold(0, 55, -1)];
		const named = at(x, y, z);
		const fact = goldSourceFact({ world: { dimension: 'minecraft:the_nether' } }, { blocks: rows }, at(0.5, 64.5, 0.5));
		assert.ok(fact.includes(`nearest @${named.x},${named.y},${named.z} `), `${fact} should name ${x},${y},${z} ${where}`);
	}
});

everywhere('gathering takes the nearest log in reach of the radius and stands on the body\'s side', (at, back, where) => {
	const LOG = 'minecraft:oak_log', wanted = new Set([LOG]), log = (x, y, z) => at(x, y, z, { blockId: LOG });
	const body = at(0.5, 64, 0.5);
	const pick = (rows, last = null) => back(gatherTarget({ blocks: rows }, wanted, 12, body, last, new Set()));
	for (const [x, z] of [[5, 1], [-5, 1], [1, 5], [1, -5]]) {
		assert.deepEqual(pick([log(8, 65, 0), log(x, 65, z), log(0, 65, -8), log(-8, 65, 0), log(0, 65, 8)]), { x, y: 65, z }, where);
		const stand = back(gatherStand({ blocks: [log(x, 65, z), log(x, 64, z), log(x + 1, 60, z)] }, wanted, at(x, 65, z), body));
		assert.deepEqual(stand, { x: x + 0.5 - (Math.abs(x) === 5 ? Math.sign(x) : 0), y: 64, z: z + 0.5 - (Math.abs(z) === 5 ? Math.sign(z) : 0) }, where);
	}
	assert.equal(pick([log(9, 65, 9), log(-9, 65, 9), log(9, 65, -9), log(-13, 65, 0)]) ?? null, null, where);
	assert.deepEqual(pick([log(1, 65, 0), log(8, 68, 7)], at(7, 65, 7)), { x: 8, y: 68, z: 7 }, `the same tree first ${where}`);
	assert.equal(gatherInReach(body, at(4, 65, 0)), true, where);
	assert.equal(gatherInReach(body, at(0, 65, -5)), false, where);
	assert.equal(gatherInReach(body, at(0, 59, 0)), false, where);
});

everywhere('two eye throws cross where the stronghold is', (at, back, where) => {
	const hold = at(300, 0, -500);
	const thrown = (x, z) => { const from = at(x, 64, z); return { from, yaw: Math.atan2(-(hold.x - from.x), hold.z - from.z) * 180 / Math.PI }; };
	const throws = [thrown(0, 0), thrown(100, 40), thrown(-60, -900), thrown(700, -450), thrown(320, 200)];
	for (const a of throws) for (const b of throws) {
		if (a === b) continue;
		const cross = intersectEyes(a, b);
		assert.ok(cross && Math.abs(cross.x - hold.x) <= 1 && Math.abs(cross.z - hold.z) <= 1, `${JSON.stringify(cross)} should be the stronghold ${where}`);
		assert.equal(trustedCross(a, b), true, where);
	}
	const away = { ...throws[1], yaw: throws[1].yaw + 180 };
	assert.equal(intersectEyes(throws[0], away), null, `the stronghold is never behind a throw ${where}`);
	assert.equal(intersectEyes(throws[0], thrown(4, 3)), null, `throws from one spot do not cross ${where}`);
});

everywhere('a chest belongs to the structure around it', (at, back, where) => {
	const structures = [at(0, 64, 0, { structure: 'shipwreck' }), at(400, 64, 300, { structure: 'desert_pyramid' })];
	const chests = [[410, 60, 308], [-10, 60, -8], [200, 60, 150]].map((p) => at(...p, { blockId: 'minecraft:chest' }));
	// Remembered: the same wreck seen from elsewhere, which is one structure, and a second wreck far off.
	const known = [at(20, 64, -30, { structure: 'shipwreck' }), at(-250, 64, 90, { structure: 'shipwreck' })];
	const found = lootSources({ player: at(100.5, 64, 80.5), sighted: { structures }, blocks: chests }, { structures: known });
	assert.deepEqual(found.filter((row) => row.kind === 'structure' && row.name === 'shipwreck').map(back), [{ x: 0, y: 64, z: 0 }, { x: -250, y: 64, z: 90 }], where);
	const by = (name) => found.filter((row) => row.kind === 'chest' && row.structure === name).map(back);
	assert.deepEqual(by('shipwreck'), [{ x: -10, y: 60, z: -8 }], where);
	assert.deepEqual(by('desert pyramid'), [{ x: 410, y: 60, z: 308 }], where);
	near(found.find((row) => row.structure === 'shipwreck' && row.kind === 'chest').distance, Math.hypot(110, 3.5, 88), where);
});

everywhere('an unnamed cage is a blaze cage only beside the seen fortress', (at, back, where) => {
	const cage = (x, y, z) => at(x, y, z, { id: 'minecraft:spawner', dimension: 'minecraft:the_nether' });
	const fortress = at(0, 64, 0);
	const near1 = [[20, 70, -10], [-15, 60, 20]], far = [[400, 64, 0], [0, 64, -400], [-300, 64, 300]];
	assert.deepEqual(blazeCages({}, [...near1, ...far].map((p) => cage(...p)), fortress).map(back), near1.map(([x, y, z]) => ({ x, y, z })), where);
});

everywhere('the nearest portal block in view is the one measured', (at, _, where) => {
	const portal = (x, y, z) => at(x, y, z, { blockId: 'minecraft:nether_portal' });
	const seen = portalInView({ player: at(0.5, 64, 0.5), blocks: [portal(-20, 64, 0), portal(6, 72, 0), portal(0, 64, 30)] }, 'minecraft:nether_portal');
	assert.equal(seen.distance, 10, where);
});

everywhere('ore a block apart is one vein, ore far apart is not', (at, _, where) => {
	const iron = (x, y, z) => at(x, y, z, { blockId: 'minecraft:iron_ore' });
	assert.equal(sameVein(iron(5, 12, 7), iron(6, 13, 7)), true, where);
	for (const far of [[45, 12, 7], [5, 60, 7], [5, 12, -40]]) assert.equal(sameVein(iron(5, 12, 7), iron(...far)), false, where);
});

everywhere('its own stairs are found again at the top and at the bottom only', (at, back, where) => {
	const stairs = new DugStairs();
	stairs.onActionResult('a', { actionType: 'dig_to', arguments: { pattern: 'stairs_down' }, from: at(0.5, 64, 0.5), to: at(20.5, 44, 3.5), at: 5 });
	const top = stairs.near('a', { player: at(2.5, 64, 1.5) });
	assert.deepEqual(top.map((row) => [back(row), row.levels]), [[{ x: 20, y: 44, z: 3 }, 20]], where);
	const bottom = stairs.descent('a', { player: at(19.5, 44, 3.5) });
	assert.deepEqual(bottom, { topY: at(0, 64, 0).y, levels: 20 }, where);
	for (const [x, y, z] of [[8.5, 64, 0.5], [0.5, 64, -7.5], [0.5, 72, 0.5]]) {
		assert.deepEqual(stairs.near('a', { player: at(x, y, z) }), [], where);
		assert.equal(stairs.descent('a', { player: at(x, y, z) }), null, where);
	}
	stairs.clear('a');
	assert.deepEqual(stairs.near('a', { player: at(2.5, 64, 1.5) }), [], where);
});

test('the compass names the side the bot faces, all the way round and past a full turn', () => {
	const names = ['S', 'SW', 'W', 'NW', 'N', 'NE', 'E', 'SE'];
	for (let turn = -2; turn <= 2; turn++) names.forEach((name, i) => { for (const off of [-22, 0, 22]) assert.equal(yawCompass(i * 45 + off + turn * 360), name); });
	assert.equal(yawCompass(NaN), null);
});
