import assert from 'node:assert/strict';
import test from 'node:test';
import { FrameClicks, frameCredit, frameHeld, rememberFrameEyes, restoreFrames } from '../src/frame-count.mjs';
import { emptyKnown, evaluatePlanCheck, rememberPlanFacts, restoreKnown } from '../src/plan-checks.mjs';
import { routeLine } from '../src/skill-fits.mjs';

const ON = { MINEAGEN_END_FRAME_COUNT: 'on' }, CENTRE = [980, -36, -1381];
const CELLS = [-1, 0, 1].flatMap(i => [[-2, i], [2, i], [i, -2], [i, 2]]).map(([dx, dz]) => ({ x: CENTRE[0] + dx, y: CENTRE[1], z: CENTRE[2] + dz }));
const frameRow = (cell, eye) => ({ blockId: 'minecraft:end_portal_frame', ...cell, state: { eye: String(eye) } });
const KIT = [['iron_pickaxe', 1], ['cooked_beef', 16]];
const sample = (items = [], blocks = [], { dimension = 'minecraft:overworld', at = 1000, ...rest } = {}) => ({ ready: true, observedAtEpochMs: at, world: { dimension, dayTime: 1000 }, player: { health: 20, foodLevel: 20, x: 0, y: 70, z: 0 },
	position: { x: 0, y: 70, z: 0 }, blocks, inventory: { items: items.map(([id, count], slot) => ({ itemId: `minecraft:${id}`, count, slot })) }, ...rest });
const seen = (known, cells, eye, options) => rememberFrameEyes(known, sample([], cells.map(c => frameRow(c, eye)), options), ON);
const visited = () => { const known = emptyKnown(); known.visitedDimensions.push('minecraft:the_nether'); return known; };
function route(items, known, options, environment = ON) {
	const saved = process.env.MINEAGEN_END_FRAME_COUNT;
	if (environment.MINEAGEN_END_FRAME_COUNT) process.env.MINEAGEN_END_FRAME_COUNT = 'on'; else delete process.env.MINEAGEN_END_FRAME_COUNT;
	try { return routeLine({ observation: sample([...KIT, ...items], options?.blocks, options), known, evaluate: evaluatePlanCheck, environment }); }
	finally { if (saved === undefined) delete process.env.MINEAGEN_END_FRAME_COUNT; else process.env.MINEAGEN_END_FRAME_COUNT = saved; }
}
const lookedAt = (set, known = visited()) => { seen(known, CELLS.slice(0, set).slice(0, 8), true); seen(known, CELLS.slice(8, set), true); seen(known, CELLS.slice(set), false); return known; };

test('eight frame blocks a look add up to the whole frame, and an eye once seen stays', () => {
	const known = emptyKnown();
	seen(known, CELLS.slice(0, 8), true);
	assert.deepEqual([frameHeld(known, ON).set, frameHeld(known, ON).unseen], [8, 4]);
	seen(known, CELLS.slice(8, 11), true); seen(known, CELLS.slice(11), false);
	const held = frameHeld(known, ON);
	assert.deepEqual([held.x, held.y, held.z, held.set, held.unseen, held.open], [...CENTRE, 11, 0, false]);
	assert.deepEqual(held.empty, [`${CELLS[11].x},${CELLS[11].y},${CELLS[11].z}`]);
	assert.equal(seen(known, CELLS.slice(0, 3), false), false, 'an older look never takes an eye out');
	seen(known, CELLS.slice(11), true);
	assert.equal(frameHeld(known, ON).open, true);
});

test('another stronghold is another frame, and the last one looked at counts', () => {
	const known = lookedAt(11), far = CELLS.map(c => ({ ...c, x: c.x + 900 }));
	seen(known, far.slice(0, 5), false);
	assert.deepEqual([known.endFrames.length, frameHeld(known, ON).set], [2, 0]);
});

test('off, dead, remembered or hidden blocks change nothing', () => {
	const known = emptyKnown(), row = [frameRow(CELLS[0], true)];
	assert.equal(rememberFrameEyes(known, sample([], row), {}), false);
	assert.equal(rememberFrameEyes(known, sample([], row, { continuity: { rememberedSections: ['blocks'] } }), ON), false);
	assert.equal(rememberFrameEyes(known, sample([], [{ ...row[0], visible: false }]), ON), false);
	assert.equal(rememberFrameEyes(known, sample([], row, { dimension: 'minecraft:the_nether' }), ON), false);
	assert.deepEqual(known, emptyKnown());
	seen(known, CELLS, true);
	assert.equal(frameHeld(known, {}), null);
	assert.equal(frameCredit(known, ['minecraft:ender_eye'], 12, { eyes: 0, powder: 0 }, {}), 0);
});

const click = (cell, start, end) => ({ state: 'SUCCEEDED', actionType: 'interact_block', observedAtEpochMs: end, timing: { startedAtEpochMs: start }, arguments: { ...cell, expectedItemId: 'minecraft:ender_eye' } });
const place = 'minecraft:overworld';
test('own clicks count once the bag holds that many eyes fewer, whichever comes first, the click or the bag', () => {
	const known = emptyKnown(), clicks = new FrameClicks();
	seen(known, CELLS.slice(0, 8), false);
	clicks.sample(known, sample([['ender_eye', 5]], [], { at: 100 }), ON);
	clicks.click(known, click(CELLS[0], 200, 210), place, ON); clicks.click(known, click(CELLS[9], 220, 230), place, ON);
	assert.equal(frameHeld(known, ON).set, 0);
	assert.equal(clicks.sample(known, sample([['ender_eye', 3]], [], { at: 300 }), ON), true);
	assert.equal(frameHeld(known, ON).set, 2, 'one of them never seen before');
	clicks.sample(known, sample([['ender_eye', 2]], [], { at: 500 }), ON);
	assert.equal(clicks.click(known, click(CELLS[1], 400, 410), place, ON), true);
	assert.equal(frameHeld(known, ON).set, 3);
});

test('a click that took no eye counts for nothing', () => {
	const known = emptyKnown(), clicks = new FrameClicks();
	seen(known, CELLS.slice(0, 8), false);
	clicks.sample(known, sample([['ender_eye', 5]], [], { at: 100 }), ON);
	clicks.click(known, click(CELLS[0], 200, 210), place, ON); clicks.click(known, click(CELLS[1], 220, 230), place, ON);
	clicks.sample(known, sample([['ender_eye', 4]], [], { at: 300 }), ON);
	assert.equal(frameHeld(known, ON).set, 0, 'one eye gone for two clicks: which frame is unknown');
	assert.equal(clicks.click(known, click({ x: 0, y: 5, z: 0 }, 400, 410), place, ON), false, 'no frame there');
	clicks.click(known, { ...click(CELLS[0], 400, 410), state: 'FAILED' }, place, ON);
	clicks.sample(known, sample([['ender_eye', 3]], [], { at: 500 }), ON);
	assert.equal(frameHeld(known, ON).set, 0);
});

test('an eye counted from a click goes again once its cell is seen empty, and an open portal with it', () => {
	const known = lookedAt(11), clicks = new FrameClicks();
	clicks.sample(known, sample([['ender_eye', 1]], [], { at: 100 }), ON);
	clicks.click(known, click(CELLS[11], 200, 210), place, ON);
	clicks.sample(known, sample([], [], { at: 300 }), ON);
	assert.equal(frameHeld(known, ON).open, true);
	const back = restoreKnown(JSON.parse(JSON.stringify(known)));
	for (const kept of [known, back]) {
		assert.equal(seen(kept, CELLS.slice(11), false), true);
		assert.deepEqual([frameHeld(kept, ON).set, frameHeld(kept, ON).open], [11, false]);
	}
	clicks.sample(known, sample([['ender_eye', 1]], [], { at: 400 }), ON);
	clicks.click(known, click(CELLS[11], 500, 510), place, ON);
	clicks.sample(known, sample([], [], { at: 600 }), ON);
	seen(known, CELLS.slice(11), true);
	assert.equal(seen(known, CELLS.slice(11), false), false, 'seen set since: it stays');
	assert.equal(frameHeld(known, ON).open, true);
});

test('tools and food come before the way back to the portal; at an open frame it says enter, never set', () => {
	const known = lookedAt(12), hurt = { player: { health: 6, foodLevel: 5, x: 0, y: 70, z: 0 } };
	const bag = (items, extra) => { process.env.MINEAGEN_END_FRAME_COUNT = 'on'; try { return routeLine({ observation: { ...sample(items), ...extra }, known, evaluate: evaluatePlanCheck, environment: ON }); } finally { delete process.env.MINEAGEN_END_FRAME_COUNT; } };
	assert.match(bag([['iron_pickaxe', 1]], hurt), /obtain cooked_beef/);
	assert.match(bag([]), /obtain wooden_pickaxe/);
	for (const eyes of [[], [['ender_eye', 2]]]) assert.match(route(eyes, known, { blocks: [frameRow(CELLS[0], true)] }), /next step: enter the End portal at 980,-36,-1381/);
	const far = CELLS.map(c => ({ ...c, x: c.x + 900 }));
	seen(known, far.slice(0, 5), false); seen(known, CELLS.slice(0, 3), true);
	assert.equal(frameHeld(known, ON).x, CENTRE[0], 'the frame looked at last counts, also when nothing in it is new');
});

test('one eye short: the line asks for one eye, in the Overworld and in the Nether, and off for a full set again', () => {
	const known = lookedAt(11);
	assert.match(route([], known), /go back to the Nether for 1 blaze_rods and 1 ender_pearls \(rods 0\/1, pearls 0\/1, eyes 0 held \+ 11 set of 12 at 980,-36,-1381/);
	assert.match(route([], known, undefined, {}), /for 7 blaze_rods and 12 ender_pearls/);
	assert.match(route([], known, { dimension: 'minecraft:the_nether' }), /fight_until 1 blaze_rods .*rods 0\/1, pearls 0\/1/);
	assert.match(route([['blaze_rod', 1], ['ender_pearl', 1]], known, { dimension: 'minecraft:the_nether' }), /return home through the portal/);
	assert.match(route([['blaze_rod', 1], ['ender_pearl', 1]], known), /craft 1 ender_eyes/);
	assert.match(route([['ender_eye', 1]], known), /go back to the End portal at 980,-36,-1381 and set 1 ender_eyes in its empty frames/);
	assert.match(route([['ender_eye', 1]], known, { blocks: [frameRow(CELLS[11], false)] }), /set the ender_eyes in the empty End portal frames at /);
	assert.match(route([], known, { blocks: [{ blockId: 'minecraft:stone_bricks', x: 1, y: 1, z: 1 }] }), /go back to the Nether for 1 blaze_rods/, 'not told to look for the frame it stands at');
});

test('eyes in the bag but too few for a frame seen whole: for the rest first; with cells unseen: to the frame', () => {
	assert.match(route([['ender_eye', 1]], lookedAt(9)), /go back to the Nether for 1 blaze_rods and 2 ender_pearls/);
	const part = visited(); seen(part, CELLS.slice(0, 6), true);
	assert.match(route([['ender_eye', 3]], part), /end_portal_frame/);
});

test('an open portal stays known: after a death in the End the line leads back in, not to the Nether', () => {
	const known = lookedAt(11);
	assert.equal(rememberFrameEyes(known, sample([], [], { dimension: 'minecraft:the_end' }), ON), true);
	assert.match(route([], known), /go back to the End portal at 980,-36,-1381 and enter it/);
	assert.match(route([], known, { dimension: 'minecraft:the_nether' }), /return home/);
	const inside = lookedAt(11);
	rememberFrameEyes(inside, sample([], [{ blockId: 'minecraft:end_portal', x: 980, y: -36, z: -1380 }]), ON);
	assert.equal(frameHeld(inside, ON).open, true);
});

test('plan checks for eyes, pearls and rods stay met by what the frame holds', () => {
	const known = lookedAt(11), was = process.env.MINEAGEN_END_FRAME_COUNT; process.env.MINEAGEN_END_FRAME_COUNT = 'on';
	const check = (text, items) => evaluatePlanCheck(text, sample(items), known);
	try {
		assert.equal(check('has:minecraft:ender_eye*12', []).ok, false);
		assert.match(check('has:minecraft:ender_pearl|minecraft:ender_eye*15', []).reason, /14\/15/);
		assert.equal(check('has:minecraft:ender_eye*12', [['ender_eye', 1]]).ok, true);
		assert.match(check('has:minecraft:blaze_rod*7', []).reason, /6\/7/);
		assert.match(check('has:minecraft:obsidian*10', []).reason, /0\/10/);
		delete process.env.MINEAGEN_END_FRAME_COUNT;
		assert.match(check('has:minecraft:ender_eye*12', []).reason, /0\/12/);
	} finally { if (was === undefined) delete process.env.MINEAGEN_END_FRAME_COUNT; else process.env.MINEAGEN_END_FRAME_COUNT = was; }
});

test('kept across a restart; broken rows are dropped; with the switch off nothing is written', () => {
	const known = lookedAt(11), back = restoreKnown(JSON.parse(JSON.stringify(known)));
	assert.deepEqual(back.endFrames, known.endFrames);
	assert.deepEqual(restoreFrames([null, { y: 1, set: ['a'], empty: [] }, { y: 1, set: [], empty: [] }, { y: 1, set: ['0,0', '50,0'], empty: [] }]), []);
	assert.equal('endFrames' in restoreKnown({}), false);
	const off = emptyKnown(); rememberPlanFacts(off, sample([], CELLS.slice(0, 8).map(c => frameRow(c, true))), {});
	assert.equal('endFrames' in off, false);
});
