import test from 'node:test';
import assert from 'node:assert/strict';
import { drawLot, mcnemar, summarize } from '../../scripts/quality/test-place-spots-live.mjs';
import { drawShelter, shell } from '../../scripts/quality/test-shelter-lots-live.mjs';
import { drawPillar, pillarCause } from '../../scripts/quality/test-pillar-lots-live.mjs';

test('a lot is the same for the same seed and another for another', () => {
	assert.deepEqual(drawLot('a', 'platform', 3), drawLot('a', 'platform', 3));
	assert.notDeepEqual(drawLot('a', 'platform', 3).cells, drawLot('b', 'platform', 3).cells);
	const lots = Array.from({ length: 200 }, (_, index) => drawLot('a', 'platform', index)), floor = lots.flatMap(lot => lot.floor);
	const holes = floor.filter(cell => cell.kind === 'hole').length / floor.length;
	assert.ok(holes > 0.31 && holes < 0.37, `a third of the floor is missing: ${holes}`);
	assert.ok(lots.every(lot => lot.floor.find(cell => cell.x === 0 && cell.z === 0).kind === 'floor'), 'the body always has a block to stand on');
});

test('the count takes only lots both sides played, and says what each cause became', () => {
	const side = (placed, extra = {}) => ({ placed, state: placed ? 'SUCCEEDED' : 'FAILED', cause: placed ? null : 'SUPPORT_FACE_HIDDEN', hurt: 0, fallCm: 0, deaths: 0, used: placed ? 1 : 0, ticks: 20, ...extra });
	const row = (off, on, extra = {}) => ({ id: 'x', ground: 'natural', valid: true, off, on, ...extra });
	const seen = summarize([row(side(false), side(true)), row(side(true), side(true, { ticks: 60 })), row(side(false), side(false)), row(side(true), side(false, { fallCm: 400, hurt: 1 })), { valid: false, why: 'the server was slow' }]);
	assert.deepEqual([seen.valid, seen.off.placed, seen.on.placed, seen.onlyOn, seen.onlyOff], [4, 2, 2, 1, 1]);
	assert.deepEqual(seen.causes.SUPPORT_FACE_HIDDEN, { failedOff: 2, placedOn: 1 });
	assert.deepEqual([seen.on.falls, seen.on.hurt, seen.dropped['the server was slow']], [1, 1, 1]);
	assert.deepEqual(seen.medianSecondsBothPlaced, { off: 1, on: 3 });
});

test('McNemar, two-sided and exact', () => {
	assert.equal(mcnemar(0, 0), 1);
	assert.ok(Math.abs(mcnemar(0, 6) - 0.03125) < 1e-12);
	assert.equal(mcnemar(5, 5), 1);
});

test('a pillar lot is the same for the same seed, and its cause is told from the answer', () => {
	assert.deepEqual(drawPillar('a', 'gallery', 5), drawPillar('a', 'gallery', 5));
	const lots = Array.from({ length: 300 }, (_, index) => drawPillar('a', 'gallery', index));
	assert.ok(lots.every(lot => lot.size >= 2 && lot.size <= 8 && Math.abs(lot.off[0]) <= 0.45 && lot.high >= 2));
	assert.ok(lots.some(lot => lot.tool === 'none') && lots.some(lot => lot.tool === 'iron'));
	assert.equal(pillarCause({ reasonCode: 'BUILD_BLOCKED', message: 'minecraft:stone over the head at 1,2,3 stops the pillar' }), 'OVER_HEAD');
	assert.equal(pillarCause({ reasonCode: 'BUILD_BLOCKED', message: 'Could not pillar up at 1,2,3' }), 'STUCK');
	assert.equal(pillarCause({ reasonCode: 'HOSTILE_NEAR', message: '' }), 'HOSTILE_NEAR');
});

test('a shelter lot is the same for the same seed, and its shell has one window', () => {
	assert.deepEqual(drawShelter('a', 'platform', 3), drawShelter('a', 'platform', 3));
	const lots = Array.from({ length: 300 }, (_, index) => drawShelter('a', 'platform', index)), own = lots.filter(lot => lot.ask.every(step => step === 0)).length;
	assert.ok(own > 130 && own < 190, `half ask for the body's own cell: ${own}`);
	const { solid, open } = shell([0, 60, 0], 'east');
	assert.equal(new Set(solid.map(String)).size, 9);
	assert.deepEqual(open, [1, 61, 0]);
	assert.ok(!solid.some(cell => String(cell) === String(open)));
});
