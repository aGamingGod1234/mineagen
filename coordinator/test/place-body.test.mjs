import test from 'node:test';
import assert from 'node:assert/strict';
import { columnsRound, openLand, placeBody, surfaceTp } from '../../scripts/quality/lib/place-body.mjs';

/** A made-up server: `land` holds the columns with grass on top, everything else is a roof. */
function server({ land = [], health = 20, onGround = true, head = 'air' } = {}) {
	const sent = [];
	return { sent, command: async (text) => {
		sent.push(text);
		const at = /positioned (-?[\d.]+) 0 (-?[\d.]+) .* if block ~ ~-1 ~ (\S+)/.exec(text);
		if (at) return at[3] === 'minecraft:grass_block' && land.some(([x, z]) => x + 0.5 === Number(at[1]) && z + 0.5 === Number(at[2])) ? 'Test passed' : 'Test failed';
		if (/ Pos$/.test(text)) return 'Bot has the following entity data: [4.5d, 70.0d, 0.5d]';
		if (/ Health$/.test(text)) return `Bot has the following entity data: ${health}.0f`;
		if (/OnGround/.test(text)) return onGround ? 'Test passed, count: 1' : 'Test failed';
		if (/if block ~ ~ ~ #minecraft:air/.test(text)) return /anchored eyes/.test(text) && head !== 'air' ? 'Test failed' : 'Test passed';
		if (/if block ~ ~ ~ /.test(text)) return text.endsWith(head) ? 'Test passed' : 'Test failed';
		return '';
	} };
}

test('a body is stood in the middle of one block column, whatever number names it', () => {
	assert.match(surfaceTp('Bot', 12, -7), /positioned 12\.5 0 -6\.5 .*run tp Bot ~ ~ ~$/);
	assert.equal(surfaceTp('Bot', 12.5, -6.5), surfaceTp('Bot', 12, -7));
	assert.equal(surfaceTp('Bot', 12.999, -6.001), surfaceTp('Bot', 12, -7));
});

test('the nearest open land is taken: the wanted column first, then the rings round it', async () => {
	assert.deepEqual([...columnsRound(3.7, 0)][0], [3, 0]);
	assert.equal([...columnsRound(0, 0)].length, 33);
	assert.deepEqual(await openLand(server({ land: [[0, 0], [4, 0]] }).command, 0, 0), [0, 0]);
	assert.deepEqual(await openLand(server({ land: [[8, 8], [0, 4]] }).command, 0, 0), [0, 4]);
	assert.equal(await openLand(server().command, 0, 0), null);
});

test('a start that is not good is refused, never played: no land, hurt, off the ground, leaves at the head', async () => {
	const good = server({ land: [[4, 0]] });
	assert.deepEqual((await placeBody(good.command, 'Bot', 0, 0)).spot, [4, 0]);
	assert.ok(good.sent.includes(surfaceTp('Bot', 4, 0)));
	await assert.rejects(placeBody(server().command, 'Bot', 0, 0), /no open land/);
	await assert.rejects(placeBody(server({ land: [[0, 0]], health: 17 }).command, 'Bot', 0, 0), /health 17/);
	await assert.rejects(placeBody(server({ land: [[0, 0]], onGround: false }).command, 'Bot', 0, 0), /no solid block/);
	await assert.rejects(placeBody(server({ land: [[0, 0]], head: '#minecraft:leaves' }).command, 'Bot', 0, 0), /leaves in the body's head cell/);
});
