import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import { privateInputUrl, privateTest } from '../scripts/private-inputs.mjs';
import { emptyKnown, evaluatePlanCheck, rememberPlanFacts, restoreKnown } from '../src/plan-checks.mjs';
import { framesInView, needOptions, netherReadiness, obsidianOptions, portalAtHand, rememberedFrames } from '../src/need-sources.mjs';
import { frameLine } from '../src/wake-body-facts.mjs';
import { LiveTaskViews } from '../src/live-task-view.mjs';

// memory.frameCells (on by default): a remembered portal frame keeps each block; a block out of sight is unknown, not gone.
const ON = {}, OFF = { MINEAGEN_MEMORY_FRAME_CELLS: 'off' };
const T0 = 1_800_000_000_000, OW = 'minecraft:overworld';
// A 2x3 opening along x with its low inside corner at (10, 64, 20): 10 frame blocks.
const CORNER = { x: 10, y: 64, z: 20, axis: 'x', interior: [2, 3] };
const BOTTOM = ['10,63,20', '11,63,20'], TOP = ['10,67,20', '11,67,20'];
const LEFT = ['9,64,20', '9,65,20', '9,66,20'], RIGHT = ['12,64,20', '12,65,20', '12,66,20'];
// In the sight's order: bottom and top pairs along the opening, then the two sides row by row.
const FRAME = [BOTTOM[0], TOP[0], BOTTOM[1], TOP[1], ...LEFT.flatMap((key, j) => [key, RIGHT[j]])];

/**
 * One sighting as PortalFrameSight writes it. `seen` maps a frame block to what is there ('obsidian', 'air', ...);
 * a block left out is out of view. Obsidian in view counts; every other frame block is a missing row.
 */
function look(seen, { lit = false, unseenInterior, corner = CORNER, at = 1 } = {}) {
 const [width, height] = corner.interior, cells = frameOf(corner);
 const obsidian = cells.filter(key => seen[key] === 'obsidian');
 const missing = cells.filter(key => seen[key] !== 'obsidian').map(key => [...key.split(',').map(Number), seen[key] ?? 'unseen']);
 return { ready: true, observedAtEpochMs: T0 + at, world: { worldId: 'w', dimension: OW }, position: { x: 11, y: 64, z: 23 }, inventory: { items: [] },
  sighted: { portalFrames: [{ ...corner, interior: [width, height], obsidian: obsidian.length, needed: cells.length, missing, blocked: [], lit, ...(unseenInterior ? { unseenInterior } : {}) }] } };
}
function frameOf({ x, y, z, axis, interior: [width, height] }) {
 const at = (u, v) => axis === 'x' ? `${u},${v},${z}` : `${x},${v},${u}`, u = axis === 'x' ? x : z, keys = [];
 for (let i = 0; i < width; i++) keys.push(at(u + i, y - 1), at(u + i, y + height));
 for (let j = 0; j < height; j++) keys.push(at(u - 1, y + j), at(u + width, y + j));
 return keys;
}
const all = (id = 'obsidian', keys = FRAME) => Object.fromEntries(keys.map(key => [key, id]));
const frameRow = known => known.frames.find(f => f.x === CORNER.x && f.y === CORNER.y && f.z === CORNER.z && f.axis === CORNER.axis);
const met = (known, o) => evaluatePlanCheck('frame:10', o, known);
const obsidianLine = (o, known, environment) => needOptions({ resources: ['obsidian'], position: o.position, items: o.inventory.items,
 frames: framesInView(o, known, environment), remembered: rememberedFrames(o, known, environment), cap: 4000 });

test('the authored geometry matches the frame the sight reports', () => {
 assert.deepEqual(frameOf(CORNER), FRAME);
 assert.equal(look(all()).sighted.portalFrames[0].obsidian, 10);
});

test('a finished frame stays 10/10 through partial views that see 10, 4, 10 and 7 of it', () => {
 const known = emptyKnown();
 rememberPlanFacts(known, look(all()), ON);
 assert.equal(frameRow(known).obsidian, 10);
 const views = [all(), all('obsidian', [...BOTTOM, ...LEFT.slice(0, 2)]), all(), all('obsidian', [...BOTTOM, ...LEFT, ...RIGHT.slice(0, 2)])];
 for (const [i, seen] of views.entries()) {
  const o = look(seen, { at: 2 + i });
  rememberPlanFacts(known, o, ON);
  assert.equal(frameRow(known).obsidian, 10, `view ${i}`);
  const read = met(known, o);
  assert.equal(read.ok, true, `view ${i}`);
  assert.equal(read.reason, 'frame obsidian 10/10');
 }
 // The same looks without the switch: the last look becomes the frame.
 const old = emptyKnown();
 rememberPlanFacts(old, look(all()), OFF);
 const reads = views.map((seen, i) => { const o = look(seen, { at: 2 + i }); rememberPlanFacts(old, o, OFF); return frameRow(old).obsidian; });
 assert.deepEqual(reads, [10, 4, 10, 7]);
 assert.equal(met(old, look(views[3])).ok, false);
});

test('a frame block seen as air or as another block lowers the count; seen obsidian again raises it', () => {
 const known = emptyKnown();
 rememberPlanFacts(known, look(all()), ON);
 rememberPlanFacts(known, look({ ...all(), [TOP[0]]: 'air' }, { at: 2 }), ON);
 assert.equal(frameRow(known).obsidian, 9);
 assert.equal(met(known, look({}, { at: 3 })).ok, false);
 // A glance that cannot see the gap does not refill it.
 rememberPlanFacts(known, look(all('obsidian', BOTTOM), { at: 4 }), ON);
 assert.equal(frameRow(known).obsidian, 9);
 rememberPlanFacts(known, look({ ...all(), [TOP[0]]: 'air', [RIGHT[1]]: 'lava source' }, { at: 5 }), ON);
 assert.equal(frameRow(known).obsidian, 8);
 assert.deepEqual(frameRow(known).cells, FRAME.filter(key => key !== TOP[0] && key !== RIGHT[1]));
 rememberPlanFacts(known, look(all(), { at: 6 }), ON);
 assert.equal(frameRow(known).obsidian, 10);
});

test('obsidian a sighting lists among missing (past the sight cap) counts as there', () => {
 const known = emptyKnown();
 const o = look(all('obsidian', BOTTOM));
 o.sighted.portalFrames[0].missing = o.sighted.portalFrames[0].missing.map(c => [c[0], c[1], c[2], 'obsidian']);
 rememberPlanFacts(known, o, ON);
 assert.equal(frameRow(known).obsidian, 10);
});

test('a lit frame keeps its protection: a look that sees none of its inside keeps it lit', () => {
 const known = emptyKnown();
 const read = o => ['frame:lit', 'frame:10'].map(check => evaluatePlanCheck(check, o, known).ok);
 rememberPlanFacts(known, look(all(), { lit: true }), ON);
 const edgeOn = look(all('obsidian', [...BOTTOM, ...LEFT]), { unseenInterior: 6, at: 2 });
 assert.equal(rememberPlanFacts(known, edgeOn, ON), false);
 assert.deepEqual(read(edgeOn), [true, true]);
 // The inside seen as air: the portal is out, and the frame is still whole.
 const out = look(all(), { unseenInterior: 3, at: 3 });
 assert.equal(rememberPlanFacts(known, out, ON), true);
 assert.deepEqual(read(out), [false, true]);
 assert.equal(frameRow(known).lit, false);
});

test('remembered blocks survive a save and restore, and a partial view after it keeps 10/10', () => {
 let known = emptyKnown();
 rememberPlanFacts(known, look(all()), ON);
 known = restoreKnown(JSON.parse(JSON.stringify(known)));
 assert.deepEqual(frameRow(known).cells, FRAME);
 assert.deepEqual(frameRow(known).interior, [2, 3]);
 rememberPlanFacts(known, look(all('obsidian', BOTTOM), { at: 2 }), ON);
 assert.equal(frameRow(known).obsidian, 10);
 // Blocks that are not this frame's, or a count that disagrees with them, restore as the count alone.
 const bad = restoreKnown({ frames: [{ ...frameRow(known), cells: ['0,0,0'] }] });
 assert.equal(bad.frames[0].cells, undefined);
 assert.equal(bad.frames[0].obsidian, 10);
 const recount = restoreKnown({ frames: [{ ...frameRow(known), cells: FRAME.slice(0, 7), obsidian: 10 }] });
 assert.equal(recount.frames[0].obsidian, 7);
});

test('switch off: rows and the changed flag are what they were before the switch', () => {
 const known = emptyKnown();
 assert.equal(rememberPlanFacts(known, look(all()), OFF), true);
 assert.deepEqual(known.frames, [{ dimension: OW, x: 10, y: 64, z: 20, axis: 'x', obsidian: 10, needed: 10, lit: false }]);
 assert.equal(rememberPlanFacts(known, look(all(), { at: 2 }), OFF), false);
 assert.equal(rememberPlanFacts(known, look(all('obsidian', BOTTOM), { at: 3 }), OFF), true);
 assert.deepEqual(known.frames, [{ dimension: OW, x: 10, y: 64, z: 20, axis: 'x', obsidian: 2, needed: 10, lit: false }]);
 assert.deepEqual(restoreKnown(JSON.parse(JSON.stringify(known))).frames, known.frames);
});

test('a sighting that does not add up keeps the old whole-row reading', () => {
 const known = emptyKnown();
 rememberPlanFacts(known, look(all()), ON);
 const odd = look(all('obsidian', BOTTOM), { at: 2 });
 odd.sighted.portalFrames[0].obsidian = 5;
 rememberPlanFacts(known, odd, ON);
 assert.equal(frameRow(known).obsidian, 5);
 assert.equal(frameRow(known).cells, undefined);
});

test('a frame enlarged over its old top: the old top seen clear inside the new fit leaves the old frame short and unlit', () => {
 const known = emptyKnown();
 rememberPlanFacts(known, look(all(), { lit: true }), ON);
 // The top raised by one: a 2x4 fit at the same corner, whole, its inside (the old top included) clear and in view.
 const tall = { ...CORNER, interior: [2, 4] };
 rememberPlanFacts(known, look(all('obsidian', frameOf(tall)), { corner: tall, at: 2 }), ON);
 // Each block keeps what was last seen there: the old top, seen clear inside the 2x4, leaves the 2x3 short and unlit.
 assert.deepEqual(known.frames.map(f => [String(f.interior), f.obsidian, f.lit]), [['2,3', 8, false], ['2,4', 12, false]]);
 assert.equal(evaluatePlanCheck('frame:lit', look({}, { at: 3 }), known).ok, false);
 // An inside cell out of view says nothing; one seen holding a block does.
 const again = emptyKnown();
 rememberPlanFacts(again, look(all(), { lit: true }), ON);
 const partly = look(all('obsidian', frameOf(tall)), { corner: tall, at: 2, unseenInterior: 7 });
 partly.sighted.portalFrames[0].blocked = [[10, 67, 20, 'dirt']];
 rememberPlanFacts(again, partly, ON);
 assert.equal(frameRow(again).obsidian, 9);
 assert.ok(frameRow(again).cells.includes(TOP[1]) && !frameRow(again).cells.includes(TOP[0]));
});

test('a fit the world contradicts stays in memory but asks for no obsidian once a portal here is lit', () => {
 const tall = { ...CORNER, interior: [2, 4] }, tallCells = frameOf(tall);
 const shape = known => known.frames.map(f => `${f.x},${f.y},${f.z} ${f.interior} ${f.obsidian}/${f.needed}${f.lit ? ' lit' : ''}`);
 // Enlarged: the 2x4 seen whole with a clear inside, then lit; the 2x3 keeps its blocks less the top seen clear.
 let known = emptyKnown();
 rememberPlanFacts(known, look(all()), ON);
 rememberPlanFacts(known, look(all('obsidian', tallCells), { corner: tall, at: 2 }), ON);
 for (const at of [3, 4]) rememberPlanFacts(known, look(all('obsidian', tallCells), { corner: tall, lit: true, at }), ON);
 assert.deepEqual(shape(known), ['10,64,20 2,3 8/10', '10,64,20 2,4 12/12 lit']);
 assert.deepEqual(rememberedFrames(look({}, { at: 5 }), known, ON), []);
 // Moved and rebuilt: a 3-block 2x3 start, then a 3x3 one block west seen with a clear inside; the old start's left side
 // lies in that inside.
 known = emptyKnown();
 const start = { ...CORNER, y: 30 }, wide = { x: 9, y: 30, z: 20, axis: 'x', interior: [3, 3] }, wideCells = frameOf(wide);
 rememberPlanFacts(known, look(all('obsidian', frameOf(start).slice(0, 3)), { corner: start }), ON);
 rememberPlanFacts(known, look({ ...all('obsidian', wideCells.slice(6)), ...Object.fromEntries(wideCells.slice(0, 6).map(k => [k, 'air'])) }, { corner: wide, at: 2 }), ON);
 assert.equal(known.frames.length, 2);
 assert.equal(rememberedFrames(look({}, { at: 3 }), known, ON).length, 2, 'nothing lit yet: both stay options');
 rememberPlanFacts(known, look(all('obsidian', wideCells), { corner: wide, at: 3 }), ON);
 rememberPlanFacts(known, look(all('obsidian', wideCells), { corner: wide, lit: true, at: 4 }), ON);
 assert.equal(known.frames.find(f => String(f.interior) === '3,3').lit, true);
 assert.deepEqual(rememberedFrames(look({}, { at: 5 }), known, ON), []);
 // A wider fit read while one side was out of view: obsidian later seen inside its opening shows it was never a frame.
 known = emptyKnown();
 const wider = { ...CORNER, interior: [3, 3] }, widerCells = frameOf(wider);
 const right = widerCells.filter(k => k.startsWith('13,'));
 rememberPlanFacts(known, look(all('obsidian', widerCells.filter(k => !right.includes(k))), { corner: wider, unseenInterior: 3 }), ON);
 assert.equal(known.frames.find(f => String(f.interior) === '3,3').obsidian, 9);
 rememberPlanFacts(known, look(all(), { at: 2 }), ON);
 rememberPlanFacts(known, look(all(), { lit: true, at: 3 }), ON);
 assert.equal(known.frames.find(f => String(f.interior) === '2,3').lit, true);
 assert.deepEqual(rememberedFrames(look({}, { at: 4 }), known, ON), []);
 // The obsidian already in a frame never reads as a fit's opening the other way round: a whole frame keeps its row.
 known = emptyKnown();
 rememberPlanFacts(known, look(all()), ON);
 rememberPlanFacts(known, look(all('obsidian', BOTTOM), { at: 2 }), ON);
 assert.deepEqual(shape(known), ['10,64,20 2,3 10/10']);
});

test('a lit portal remembered in another dimension does not hide the frames here', () => {
 const known = emptyKnown();
 rememberPlanFacts(known, look(all('obsidian', [...BOTTOM, ...LEFT])), ON);
 known.frames.push({ ...known.frames[0], dimension: 'minecraft:the_nether', x: 2, obsidian: 10, lit: true });
 assert.deepEqual(rememberedFrames(look({}, { at: 2 }), known, ON).map(f => [f.x, f.obsidian]), [[10, 5]]);
});

test('a remembered fit with no obsidian in it is no frame to finish', () => {
 const known = emptyKnown();
 rememberPlanFacts(known, look(all('obsidian', BOTTOM)), ON);
 known.frames[0].obsidian = 0;
 assert.deepEqual(rememberedFrames(look({}, { at: 2 }), known, ON), []);
});

test('a misread look beside a lit portal asks for no obsidian: the misread fit is remembered but not named', () => {
 const shape = known => known.frames.map(f => `${f.x},${f.y},${f.z} ${f.interior} ${f.obsidian}/${f.needed}${f.lit ? ' lit' : ''}`);
 const tall = { ...CORNER, interior: [2, 4] }, tallCells = frameOf(tall);
 const litTall = () => {
  const known = emptyKnown();
  rememberPlanFacts(known, look(all('obsidian', tallCells), { corner: tall, lit: true }), ON);
  return known;
 };
 // The bottom pair and the lower three blocks of each side, the rest out of view: a 2x3 at 8/10 fits better than the 2x4.
 let known = litTall();
 const low = tallCells.filter(k => Number(k.split(',')[1]) <= 66);
 rememberPlanFacts(known, look(all('obsidian', low), { at: 2, unseenInterior: 6 }), ON);
 assert.deepEqual(shape(known), ['10,64,20 2,4 12/12 lit', '10,64,20 2,3 8/10']);
 assert.deepEqual(rememberedFrames(look({}, { at: 3 }), known, ON), []);
 assert.equal(evaluatePlanCheck('frame:lit', look({}, { at: 3 }), known).ok, true);
 // The top and the upper two blocks of each side: a 2x3 one block higher, whose bottom lies in the lit opening.
 known = litTall();
 const high = { ...CORNER, y: 65 };
 rememberPlanFacts(known, look(all('obsidian', tallCells.filter(k => Number(k.split(',')[1]) >= 66)), { corner: high, at: 2, unseenInterior: 6 }), ON);
 assert.deepEqual(shape(known), ['10,64,20 2,4 12/12 lit', '10,65,20 2,3 6/10']);
 assert.deepEqual(rememberedFrames(look({}, { at: 3 }), known, ON), []);
 // A 3x3 fit read at a lit 2x3 while its right side and the inside are out of view.
 known = emptyKnown();
 rememberPlanFacts(known, look(all(), { lit: true }), ON);
 const wider = { ...CORNER, interior: [3, 3] }, widerCells = frameOf(wider);
 rememberPlanFacts(known, look(all('obsidian', widerCells.filter(k => !k.startsWith('13,'))), { corner: wider, at: 2, unseenInterior: 9 }), ON);
 assert.deepEqual(shape(known), ['10,64,20 2,3 10/10 lit', '10,64,20 3,3 9/12']);
 assert.deepEqual(rememberedFrames(look({}, { at: 3 }), known, ON), []);
 assert.equal(evaluatePlanCheck('frame:lit', look({}, { at: 3 }), known).ok, true);
 // A misread stored before the portal was lit is no longer named once the portal is seen lit, even with the frame never
 // seen whole.
 known = emptyKnown();
 const noTop = tallCells.filter(k => Number(k.split(',')[1]) !== 68);
 rememberPlanFacts(known, look(all('obsidian', noTop), { corner: tall, unseenInterior: 2 }), ON);
 rememberPlanFacts(known, look(all('obsidian', low), { at: 2, unseenInterior: 6 }), ON);
 assert.deepEqual(shape(known), ['10,64,20 2,4 10/12', '10,64,20 2,3 8/10']);
 assert.equal(rememberedFrames(look({}, { at: 3 }), known, ON).length, 2, 'unlit, both are options');
 rememberPlanFacts(known, look(all('obsidian', noTop), { corner: tall, lit: true, at: 3, unseenInterior: 2 }), ON);
 assert.deepEqual(shape(known), ['10,64,20 2,3 8/10', '10,64,20 2,4 10/12 lit']);
 assert.deepEqual(rememberedFrames(look({}, { at: 4 }), known, ON), []);
 // A fit read across a lit portal reads lit too: one a block lower, with the real frame's bottom unseen inside its
 // opening. The portal reads lit.
 known = emptyKnown();
 rememberPlanFacts(known, look(all()), ON);
 const lower = { ...CORNER, y: 63, interior: [2, 4] };
 rememberPlanFacts(known, look(all('obsidian', frameOf(lower).filter(k => FRAME.includes(k))), { corner: lower, lit: true, at: 2, unseenInterior: 2 }), ON);
 assert.deepEqual(shape(known), ['10,64,20 2,3 10/10', '10,63,20 2,4 8/12 lit']);
 assert.equal(evaluatePlanCheck('frame:lit', look({}, { at: 3 }), known).ok, true);
 assert.deepEqual(rememberedFrames(look({}, { at: 3 }), known, ON), []);
 // A second frame built beside a lit portal, sharing no block with it, is a frame of its own: remembered and named.
 known = emptyKnown();
 rememberPlanFacts(known, look(all(), { lit: true }), ON);
 const next = { ...CORNER, x: 14 }, nextCells = frameOf(next);
 rememberPlanFacts(known, look(all('obsidian', nextCells.slice(0, 4)), { corner: next, at: 2, unseenInterior: 6 }), ON);
 assert.deepEqual(shape(known), ['10,64,20 2,3 10/10 lit', '14,64,20 2,3 4/10']);
 assert.deepEqual(rememberedFrames(look({}, { at: 3 }), known, ON).map(f => `${f.x} ${f.obsidian}`), ['14 4']);
 // Put out (a frame block seen gone), the portal's own frame is one to finish again.
 rememberPlanFacts(known, look({ ...all(), [TOP[0]]: 'air' }, { at: 4 }), ON);
 assert.equal(known.frames[0].lit, false);
 assert.deepEqual(rememberedFrames(look({}, { at: 5 }), known, ON).map(f => `${f.x} ${f.obsidian}`).sort(), ['10 9', '14 4']);
});

test('a frame block seen gone puts a lit portal out even when memory never saw that block', () => {
 const known = emptyKnown();
 // First seen lit with only the bottom and one block of the left side in view.
 rememberPlanFacts(known, look(all('obsidian', [...BOTTOM, LEFT[0]]), { lit: true }), ON);
 assert.equal(frameRow(known).obsidian, 3);
 assert.equal(frameRow(known).lit, true);
 // A 2x4 fit on the same bottom row sees a side block, never seen before, as air; its inside is out of view.
 const tall = { ...CORNER, interior: [2, 4] };
 rememberPlanFacts(known, look({ ...all('obsidian', [...BOTTOM, LEFT[0]]), [LEFT[1]]: 'air' }, { corner: tall, at: 2, unseenInterior: 8 }), ON);
 assert.equal(frameRow(known).lit, false);
 assert.equal(evaluatePlanCheck('frame:lit', look({}, { at: 3 }), known).ok, false);
});

test('a finished frame enlarged and lit, seen with its old top out of view, reads lit; a full look leaves the old frame short', () => {
 const known = emptyKnown();
 rememberPlanFacts(known, look(all()), ON);
 const tall = { ...CORNER, interior: [2, 4] }, tallCells = frameOf(tall);
 const seen = all('obsidian', tallCells.filter(k => !['9,67,20', '12,67,20'].includes(k)));
 rememberPlanFacts(known, look(seen, { corner: tall, lit: true, at: 2, unseenInterior: 2 }), ON);
 assert.equal(evaluatePlanCheck('frame:lit', look({}, { at: 3 }), known).ok, true);
 // The old top was mined: a look that sees the whole inside lit takes it out of the old frame.
 rememberPlanFacts(known, look(all('obsidian', tallCells), { corner: tall, lit: true, at: 4 }), ON);
 const shape = k => k.frames.map(f => `${f.x},${f.y},${f.z} ${f.interior} ${f.obsidian}/${f.needed}${f.lit ? ' lit' : ''}`);
 assert.deepEqual(shape(known), ['10,64,20 2,3 8/10', '10,64,20 2,4 12/12 lit']);
 assert.deepEqual(rememberedFrames(look({}, { at: 5 }), known, ON), []);
});

test('a stray block mined out of view does not hide the frame finished around it', () => {
 const known = emptyKnown();
 const wide = { ...CORNER, interior: [3, 3] }, wideCells = frameOf(wide);
 // The bottom row, the left side and a stray block at 12,64 (inside the coming 3x3) read as a 2x3 at 6/10.
 rememberPlanFacts(known, look(all('obsidian', [...BOTTOM, ...LEFT, RIGHT[0]])), ON);
 assert.equal(frameRow(known).obsidian, 6);
 // The stray is mined while part of the inside is out of view, so memory still holds it; the 3x3 is finished around it.
 rememberPlanFacts(known, look(all('obsidian', wideCells), { corner: wide, at: 2, unseenInterior: 3 }), ON);
 const row = known.frames.find(f => String(f.interior) === '3,3');
 assert.equal(row?.obsidian, 12);
 const away = { ...look({}, { at: 3 }), position: { x: 40, y: 64, z: 60 }, sighted: { portalFrames: [] } };
 assert.match(obsidianLine(away, known, ON), /^obsidian: none more needed for the remembered frame .*\(12\/12;/);
});

test('a frame still looked at stays in memory however many other fits are seen meanwhile', () => {
 const known = emptyKnown();
 rememberPlanFacts(known, look(all()), ON);
 const half = all('obsidian', [...BOTTOM, ...LEFT]);
 for (let i = 0; i < 16; i++) {
  rememberPlanFacts(known, look(half, { at: 2 + 2 * i }), ON);
  const elsewhere = { ...CORNER, x: 100 + 10 * i };
  rememberPlanFacts(known, look(all('obsidian', frameOf(elsewhere).slice(0, 3)), { corner: elsewhere, at: 3 + 2 * i }), ON);
 }
 const last = look(half, { at: 40 });
 rememberPlanFacts(known, last, ON);
 assert.equal(frameRow(known).obsidian, 10);
 assert.equal(met(known, last).reason, 'frame obsidian 10/10');
});

test('water seen inside a remembered portal, while the frame is read under another fit, puts that portal out', () => {
 const known = emptyKnown();
 rememberPlanFacts(known, look(all(), { lit: true }), ON);
 // A 2x4 fit at the same corner: its frame whole where shared, the old top (inside it) out of view, water at the bottom.
 const tall = { ...CORNER, interior: [2, 4] }, tallCells = frameOf(tall);
 const o = look(Object.fromEntries(tallCells.filter(key => FRAME.includes(key)).map(key => [key, 'obsidian'])), { corner: tall, at: 2, unseenInterior: 2 });
 o.sighted.portalFrames[0].blocked = [[10, 64, 20, 'water source']];
 rememberPlanFacts(known, o, ON);
 assert.equal(frameRow(known).obsidian, 10);
 assert.equal(frameRow(known).lit, false);
 assert.equal(evaluatePlanCheck('frame:lit', look({}, { at: 3 }), known).ok, false);
});

// Two misreads from recorded games, moved to CORNER: a portal along z, lit, and an earlier fit along x read at one of its sides.
const ALONG_Z = { ...CORNER, axis: 'z' };
function litBesideMisread(corner, seen, options = {}) {
 const known = emptyKnown(), early = look(seen, { corner, ...options });
 early.sighted.portalFrames[0].blocked = options.blocked ?? [];
 rememberPlanFacts(known, early, ON);
 const before = rememberedFrames(look({}, { at: 2 }), known, ON).length;
 rememberPlanFacts(known, look(all('obsidian', frameOf(ALONG_Z)), { corner: ALONG_Z, lit: true, at: 3 }), ON);
 const away = look({}, { at: 4 });
 away.sighted.portalFrames = [];
 return { known, before, away, line: obsidianLine(away, known, ON) };
}

test('a recorded 3x3 misread at the side of a portal is not named once the portal is seen lit', () => {
 // Six of twelve: the bottom row and the side it shares with the portal; stone inside, the top out of view.
 const corner = { x: 11, y: 64, z: 22, axis: 'x', interior: [3, 3] };
 const seen = { ...all('obsidian', ['11,63,22', '12,63,22', '13,63,22', '10,64,22', '10,65,22', '10,66,22']), '14,64,22': 'air' };
 const { known, before, away, line } = litBesideMisread(corner, seen, { unseenInterior: 1, blocked: [[13, 65, 22, 'deepslate'], [11, 66, 22, 'deepslate'], [12, 66, 22, 'deepslate']] });
 assert.equal(before, 1, 'named while no portal is lit');
 assert.equal(known.frames.find(f => f.x === 11).obsidian, 6, 'still remembered');
 assert.deepEqual(rememberedFrames(away, known, ON), []);
 assert.doesNotMatch(line, /remembered frame/);
});

test('a recorded 2x3 misread at the side of a portal is not named once the portal is seen lit', () => {
 // Five of ten: the bottom pair and the side it shares with the portal; air above, stone beyond.
 const corner = { x: 11, y: 64, z: 19, axis: 'x', interior: [2, 3] };
 const seen = { ...all('obsidian', ['11,63,19', '12,63,19', '10,64,19', '10,65,19', '10,66,19']), '11,67,19': 'air', '12,67,19': 'air', '13,64,19': 'deepslate', '13,65,19': 'air', '13,66,19': 'air' };
 const { known, before, away, line } = litBesideMisread(corner, seen);
 assert.equal(before, 1, 'named while no portal is lit');
 assert.equal(known.frames.find(f => f.x === 11).obsidian, 5, 'still remembered');
 assert.deepEqual(rememberedFrames(away, known, ON), []);
 assert.doesNotMatch(line, /remembered frame/);
});

test('a finished second frame stays named while a lit portal is far away', () => {
 const known = emptyKnown();
 rememberPlanFacts(known, look(all()), ON);
 // The recorded case: the lit portal lies hundreds of blocks off, and the bot stands by the finished frame.
 const portal = { ...CORNER, x: 510, interior: [2, 3] };
 const o = { ...look(all('obsidian', frameOf(portal)), { corner: portal, lit: true, at: 2 }), position: { x: 511, y: 64, z: 21 } };
 rememberPlanFacts(known, o, ON);
 const home = look({}, { at: 3 });
 home.sighted.portalFrames = [];
 assert.deepEqual(rememberedFrames(home, known, ON).map(f => `${f.x} ${f.obsidian}/${f.needed}`), ['10 10/10']);
 assert.match(obsidianLine(home, known, ON), /none more needed for the remembered frame .*@10,64,20 \(10\/10/);
});

test('beside a lit portal, the line lists that portal first, and still names the finished frame elsewhere', () => {
 const known = emptyKnown();
 rememberPlanFacts(known, look(all()), ON);
 const portal = { ...CORNER, x: 510, interior: [2, 3] };
 const o = { ...look(all('obsidian', frameOf(portal)), { corner: portal, lit: true, at: 2 }), position: { x: 511, y: 64, z: 21 } };
 rememberPlanFacts(known, o, ON);
 const line = obsidianOptions({ position: o.position, items: [], frames: framesInView(o, known, ON), remembered: rememberedFrames(o, known, ON), cap: 4000 });
 assert.match(line, /remembered frame [^@]*@10,64,20 \(10\/10/);
 assert.match(line, /cheapest first: lit portal in view 1m NW ~<1;/);
 assert.equal(known.frames.find(f => f.x === 10).obsidian, 10, 'the finished frame is still remembered');
});

test('a lit frame keeps its light through an unseen inside even when a smaller fit at its corner is remembered first', () => {
 const known = emptyKnown();
 // An unfinished 2x3 fit first, then the lit 2x4 at the same corner, then a look at the 2x4 that sees none of its inside.
 const tall = { ...CORNER, interior: [2, 4] }, tallCells = frameOf(tall);
 rememberPlanFacts(known, look(all('obsidian', BOTTOM), { at: 1 }), ON);
 rememberPlanFacts(known, look(all('obsidian', tallCells), { corner: tall, lit: true, at: 2 }), ON);
 rememberPlanFacts(known, look(all('obsidian', tallCells.slice(0, 4)), { corner: tall, at: 3, unseenInterior: 8 }), ON);
 const lit = known.frames.find(f => String(f.interior) === '2,4');
 assert.equal(lit.lit, true);
 assert.equal(evaluatePlanCheck('frame:lit', look({}, { at: 4 }), known).ok, true);
});

test('an unlit look that sees part of a remembered portal\'s inside clear puts it out; one that sees none of it keeps it lit', () => {
 const tall = { ...CORNER, interior: [2, 4] }, tallCells = frameOf(tall);
 const lit2x3 = () => known.frames.find(f => String(f.interior) === '2,3');
 let known = emptyKnown();
 rememberPlanFacts(known, look(all(), { lit: true }), ON);
 // A 2x4 fit at the same corner, all 12 blocks in view, 2 of its 8 inside cells unseen: at least 4 of the portal's 6 are seen clear.
 rememberPlanFacts(known, look(all('obsidian', tallCells), { corner: tall, at: 2, unseenInterior: 2 }), ON);
 assert.equal(lit2x3().lit, false);
 assert.equal(evaluatePlanCheck('frame:lit', look({}, { at: 3 }), known).ok, false);
 // The same fit seeing none of its inside says nothing about the portal.
 known = emptyKnown();
 rememberPlanFacts(known, look(all(), { lit: true }), ON);
 rememberPlanFacts(known, look(all('obsidian', tallCells), { corner: tall, at: 2, unseenInterior: 8 }), ON);
 assert.equal(lit2x3().lit, true);
});

test('a far part-built frame that only marks where to dig a new one is dropped: a near lava pool stays cheapest', () => {
 const known = emptyKnown();
 const far = { ...CORNER, x: 700 }, cells = frameOf(far);
 rememberPlanFacts(known, look(all('obsidian', cells.slice(0, 3)), { corner: far }), ON);
 const o = { ...look({}, { at: 2 }), position: { x: 0, y: 40, z: 0 }, sighted: { portalFrames: [] } };
 const remembered = rememberedFrames(o, known, ON);
 assert.deepEqual(remembered.map(row => row.obsidian), [3]);
 const memory = { sightings: [{ what: 'minecraft:lava', kind: 'lava', x: 8, y: 30, z: 0 }], blocks: [] };
 const line = obsidianOptions({ position: o.position, known: memory, items: [], frames: framesInView(o, known, ON), remembered, cap: 4000 });
 assert.match(line, /^obsidian: est\. minutes to 10 more frame obsidian from here.*cheapest first: lava 8m E /);
 assert.doesNotMatch(line, /remembered frame/);
});

test('a part-built frame beside a deep pool costs no more than a new frame at that pool, less the blocks it has', () => {
 const known = emptyKnown();
 const deep = { ...CORNER, y: -54 };
 rememberPlanFacts(known, look(all('obsidian', frameOf(deep).slice(0, 3)), { corner: deep }), ON);
 const o = { ...look({}, { at: 2 }), position: { x: 11, y: -54, z: 23 }, sighted: { portalFrames: [] } };
 // Three still sources seen of a floor pool: a new frame there is priced at ~14 on the deep floors' usable prior.
 const lava = [14, 15, 16].map(x => ({ blockId: 'minecraft:lava', blockState: '{"level":"0"}', x, y: -55, z: 20 }));
 const memory = { sightings: [{ what: 'minecraft:lava', kind: 'lava', x: 15, y: -55, z: 20 }], blocks: lava };
 const line = obsidianOptions({ position: o.position, known: memory, items: [], frames: [], remembered: rememberedFrames(o, known, ON), cap: 4000 });
 const pool = obsidianOptions({ position: o.position, known: memory, items: [], frames: [], cap: 4000 });
 const at = (text, name) => Number(new RegExp(`${name} [^~]*~(\\d+)`).exec(text)?.[1]);
 assert.match(line, /^obsidian: est\. minutes to 7 more obsidian for the remembered frame [^@]*@10,-54,20 \(3\/10;.*cheapest first: remembered frame [^~]*~\d+ \(walk <1, frame 3\/10, 3 lava sources beside; pool beside usable ~95%\)/);
 assert.ok(at(line, 'remembered frame') < at(pool, 'lava'), `${at(line, 'remembered frame')} < ${at(pool, 'lava')}`);
});

test('the line heads with the remembered frame cheapest to finish, walk included, not the one with the fewest blocks missing', () => {
 // A 7/10 frame 700 m away with no lava beside it, and a 3/10 frame here beside a pool with enough still sources.
 const known = emptyKnown();
 const far = { ...CORNER, x: 700 };
 rememberPlanFacts(known, look(all('obsidian', frameOf(far).slice(0, 7)), { corner: far }), ON);
 rememberPlanFacts(known, look(all('obsidian', FRAME.slice(0, 3)), { at: 2 }), ON);
 const o = { ...look({}, { at: 3 }), sighted: { portalFrames: [] } };
 const remembered = rememberedFrames(o, known, ON);
 assert.deepEqual(remembered.map(row => row.obsidian).sort(), [3, 7]);
 const lava = Array.from({ length: 8 }, (_, i) => ({ blockId: 'minecraft:lava', blockState: '{"level":"0"}', x: 14 + (i % 4), y: 63, z: 20 + Math.floor(i / 4) }));
 const memory = { sightings: [{ what: 'minecraft:lava', kind: 'lava', x: 15, y: 63, z: 20 }], blocks: lava };
 const line = obsidianOptions({ position: o.position, known: memory, items: [], frames: [], remembered, cap: 4000 });
 assert.match(line, /^obsidian: est\. minutes to 7 more obsidian for the remembered frame [^@]*@10,64,20 \(3\/10; a new frame elsewhere needs 10\) from here/);
 assert.match(line, /cheapest first: remembered frame [^~]*~\d+ \(walk <1, frame 3\/10, 8 lava sources beside\)/);
 // The far frame alone still heads the line: it is the only frame left to finish.
 const alone = obsidianOptions({ position: o.position, known: memory, items: [], frames: [], remembered: remembered.filter(row => row.x === 700), cap: 4000 });
 assert.match(alone, /^obsidian: est\. minutes to 3 more obsidian for the remembered frame 6\d\dm /);
});

test('the remembered frame keeps its own option when a frame of another opening size is in view at its corner', () => {
 const known = emptyKnown();
 rememberPlanFacts(known, look(all()), ON);
 const tall = { ...CORNER, interior: [2, 4] }, tallCells = frameOf(tall);
 const seen = Object.fromEntries(tallCells.filter(key => FRAME.includes(key)).map(key => [key, 'obsidian']));
 seen[BOTTOM[1]] = 'air';
 const o = look(seen, { corner: tall, at: 2, unseenInterior: 8 });
 rememberPlanFacts(known, o, ON);
 const remembered = rememberedFrames(o, known, ON);
 assert.ok(remembered.some(row => row.obsidian === 9 && String(row.interior) === '2,3'));
 const line = obsidianOptions({ position: o.position, items: [], frames: framesInView(o, known, ON), remembered, cap: 4000 });
 assert.match(line, /cheapest first: remembered frame .*frame 9\/10.*frame in view .*frame 7\/12/);
});

test('a block seen gone while the frame is read under another fit still leaves the remembered frame', () => {
 for (const lit of [false, true]) {
 const known = emptyKnown();
 rememberPlanFacts(known, look(all(), { lit }), ON);
 // A 2x4 fit on the same bottom row shares the bottom and the lower sides; it sees a bottom block as air.
 const tall = { ...CORNER, interior: [2, 4] }, tallCells = frameOf(tall);
 const seen = Object.fromEntries(tallCells.filter(key => FRAME.includes(key)).map(key => [key, 'obsidian']));
 seen[BOTTOM[1]] = 'air';
 rememberPlanFacts(known, look(seen, { corner: tall, at: 2, unseenInterior: 8 }), ON);
 assert.equal(frameRow(known).obsidian, 9);
 assert.ok(!frameRow(known).cells.includes(BOTTOM[1]));
 // The 2x4 fit is kept too: the 2x3, now 9/10 and unlit, is no longer proven a frame, so it rules nothing out.
 assert.equal(known.frames.length, 2);
 // A broken block puts a lit portal out: the frame no longer passes as lit or as 10 obsidian.
 assert.equal(frameRow(known).lit, false, `lit ${lit}`);
 assert.equal(evaluatePlanCheck('frame:lit', look({}, { at: 3 }), known).ok, false);
 assert.equal(met(known, look({}, { at: 3 })).ok, false);
 }
});

// A recorded game (private archive): the bot finished a 2x3 frame, then looked at it from beside and above until it left.
privateTest('recorded frame sightings: from the first full view the finished frame reads met, and every full view agrees', () => {
 const rows = JSON.parse(fs.readFileSync(privateInputUrl('coordinator/test/fixtures/frame-memory/r4-sightings.json')));
 const replay = env => {
  let known = emptyKnown(), full = false, after = 0, unmet = 0, disagree = 0;
  for (const o of rows) {
   rememberPlanFacts(known, o, env);
   known = restoreKnown(JSON.parse(JSON.stringify(known)));
   const f = o.sighted.portalFrames[0], row = known.frames.find(v => v.x === f.x && v.y === f.y && v.z === f.z && v.axis === f.axis);
   if (!f.missing.some(c => c[3] === 'unseen') && row.obsidian !== f.obsidian) disagree++;
   if (full) { after++; if (!evaluatePlanCheck('frame:10', { ...o, inventory: { items: [] } }, known).ok) unmet++; }
   full ||= f.obsidian === f.needed;
  }
  return { after, unmet, disagree };
 };
 assert.ok(rows.length >= 50);
 const on = replay(ON), off = replay(OFF);
 assert.ok(on.after >= 5);
 assert.deepEqual(on, { after: on.after, unmet: 0, disagree: 0 });
 // Without the switch the same game reads the finished frame short: the fault this switch removes.
 assert.ok(off.unmet > 0);
});

test('a portal at hand reads the remembered frame: a partial look at a finished frame with nothing held still completes it', () => {
 for (const [environment, atHand] of [[ON, true], [OFF, false]]) {
  const known = emptyKnown();
  rememberPlanFacts(known, look(all()), environment);
  const o = look(all('obsidian', [...BOTTOM, ...LEFT, ...RIGHT.slice(0, 2)]), { at: 2 });
  o.inventory.items = [{ itemId: 'minecraft:flint_and_steel', count: 1 }];
  rememberPlanFacts(known, o, environment);
  assert.equal(portalAtHand(o, known, environment), atHand, JSON.stringify(environment));
  // Nether facts follow the same reading: they come only once a portal is at hand.
  assert.equal(netherReadiness(o, known, environment) !== null, atHand);
  const site = obsidianOptions({ position: o.position, items: o.inventory.items, frames: framesInView(o, known, environment), cap: 4000 });
  assert.match(site, atHand ? /frame 10\/10/ : /frame 7\/10/);
  // The wake's frame line: the blocks out of view are the remembered obsidian, not missing ones.
  const line = frameLine(o, framesInView(o, known, environment));
  assert.match(line, atHand ? /obsidian 10\/10; complete, interior clear/ : /obsidian 7\/10; missing .* unseen/);
 }
});

test('the frames in view keep a block seen gone short, and a remembered lit frame stays lit', () => {
 const known = emptyKnown();
 rememberPlanFacts(known, look(all()), ON);
 rememberPlanFacts(known, look({ ...all(), [TOP[0]]: 'air' }, { at: 2 }), ON);
 const glance = look(all('obsidian', BOTTOM), { at: 3 });
 rememberPlanFacts(known, glance, ON);
 assert.equal(framesInView(glance, known, ON)[0].obsidian, 9);
 assert.equal(portalAtHand(glance, known, ON), false);
 const lit = emptyKnown();
 rememberPlanFacts(lit, look(all(), { lit: true }), ON);
 const behind = look(all('obsidian', BOTTOM), { at: 2, unseenInterior: 6 });
 rememberPlanFacts(lit, behind, ON);
 assert.equal(framesInView(behind, lit, ON)[0].lit, true);
 assert.equal(portalAtHand(behind, lit, ON), true);
 // Off, or with no memory, the frames are this look's own rows.
 assert.equal(framesInView(behind, lit, OFF), behind.sighted.portalFrames);
 assert.equal(framesInView(behind, null, ON), behind.sighted.portalFrames);
});

test('the obsidian options count what the remembered frame still needs; off, the line is the new-frame line it was', () => {
 const options = (o, known, environment) => needOptions({ resources: ['obsidian'], position: o.position, items: o.inventory.items,
  frames: framesInView(o, known, environment), remembered: rememberedFrames(o, known, environment), cap: 4000 });
 const known = emptyKnown();
 rememberPlanFacts(known, look(all()), ON);
 // Walked away: no frame in view at all.
 const away = { ...look({}, { at: 2 }), position: { x: 40, y: 64, z: 60 }, sighted: { portalFrames: [] } };
 assert.match(options(away, known, ON), /^obsidian: none more needed for the remembered frame .*@10,64,20 \(10\/10;.*cheapest first: remembered frame /);
 assert.doesNotMatch(options(away, known, ON), /more frame obsidian/);
 // One block seen gone: one more, for that frame, which ranks first here on its estimate.
 rememberPlanFacts(known, look({ ...all(), [TOP[0]]: 'air' }, { at: 3 }), ON);
 const short = options(away, known, ON);
 assert.match(short, /^obsidian: est\. minutes to 1 more obsidian for the remembered frame .*@10,64,20 \(9\/10; a new frame elsewhere needs 10\) from here/);
 assert.match(short, /cheapest first: remembered frame /);
 // One obsidian held fills it.
 const holding = { ...away, inventory: { items: [{ itemId: 'minecraft:obsidian', count: 1 }] } };
 assert.match(options(holding, known, ON), /^obsidian: none more needed for the remembered frame .*\(9\/10, the 1 held complete it;/);
 // A lit frame is not one the obsidian goes to.
 const lit = emptyKnown();
 rememberPlanFacts(lit, look(all(), { lit: true }), ON);
 assert.deepEqual(rememberedFrames(away, lit, ON), []);
 // Off: no remembered frame, and the line is exactly the line without one.
 const old = emptyKnown();
 rememberPlanFacts(old, look(all()), OFF);
 assert.equal(rememberedFrames(away, old, OFF), null);
 assert.match(options(away, old, OFF), /^obsidian: est\. minutes to 10 more frame obsidian from here/);
});

test('in the wake options, only Nether access goes into the remembered frame; obsidian to carry keeps its sources', async () => {
 const step = (check, id = 'need', dependsOn = []) => ({ id, label: id, kind: 'milestone', status: 'pending', dependsOn, detail: '', evidence: null, check });
 const record = { agentId: 'f1', currentGoal: 'beat the game.', goalRevision: 1 };
 const seen = (o) => ({ ...o, player: { dead: false } });
 // The live views read the process environment: hold the switch on (its default) for this test.
 const before = process.env.MINEAGEN_MEMORY_FRAME_CELLS;
 process.env.MINEAGEN_MEMORY_FRAME_CELLS = 'on';
 try {
 // Carried obsidian: a finished frame nearby does not put any in the inventory.
 const carry = new LiveTaskViews();
 carry.suggest(record.agentId, record.currentGoal, { steps: [step('has:minecraft:obsidian*10')] });
 await carry.observe(record, seen(look(all())));
 assert.match(carry.continuity(record).options ?? '', /^obsidian: est\. minutes to 10 more frame obsidian from here/);
 // A frame step with one block seen gone: one more, for that frame.
 const frame = new LiveTaskViews();
 frame.suggest(record.agentId, record.currentGoal, { steps: [step('frame:10'), step('in:minecraft:the_nether', 'nether', ['need'])] });
 await frame.observe(record, seen(look({ ...all(), [TOP[0]]: 'air' })));
 assert.match(frame.continuity(record).options ?? '', /^\(step nether: Nether access[^)]*\) obsidian: est\. minutes to 1 more obsidian for the remembered frame .*cheapest first: frame in view /);
 } finally {
  if (before === undefined) delete process.env.MINEAGEN_MEMORY_FRAME_CELLS; else process.env.MINEAGEN_MEMORY_FRAME_CELLS = before;
 }
});
