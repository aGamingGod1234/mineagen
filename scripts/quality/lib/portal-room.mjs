/**
 * The End portal's room as vanilla builds it, 11 x 8 x 16, its floor at y 0 and its doorway at 5,1,0 with a passage before it:
 * [{ x, y, z, blockId, state }], air left out. lit: how many of the 12 frames already hold an eye.
 */
export function portalRoom({ lit = 0, passage = 4 } = {}) {
	const cells = new Map();
	const set = (x, y, z, name, state) => name === 'air' ? cells.delete(`${x},${y},${z}`) : cells.set(`${x},${y},${z}`, { x, y, z, blockId: `minecraft:${name}`, ...(state ? { state } : {}) });
	const box = ([x1, y1, z1], [x2, y2, z2], name, state) => { for (let x = x1; x <= x2; x++) for (let y = y1; y <= y2; y++) for (let z = z1; z <= z2; z++) set(x, y, z, name, state); };
	if (passage > 0) { box([3, 0, -passage], [7, 4, -1], 'stone_bricks'); box([4, 1, 1 - passage], [6, 3, -1], 'air'); }
	box([0, 0, 0], [10, 7, 15], 'stone_bricks'); box([1, 1, 1], [9, 6, 14], 'air');
	box([4, 1, 0], [6, 3, 0], 'iron_bars'); box([5, 1, 0], [5, 2, 0], 'air');
	for (const [side, wall] of [[1, 2], [9, 8]]) { box([wall, 1, 1], [wall, 1, 4], 'stone_bricks'); set(side, 1, 4, 'stone_bricks'); box([side, 1, 1], [side, 1, 3], 'lava'); }
	box([3, 1, 8], [7, 1, 12], 'stone_bricks'); box([4, 1, 9], [6, 1, 11], 'lava');
	for (let step = 0; step < 3; step++) { box([4, 1 + step, 5 + step], [6, 1 + step, 7], 'stone_bricks'); box([4, 1 + step, 4 + step], [6, 1 + step, 4 + step], 'stone_brick_stairs', { facing: 'south' }); }
	[4, 5, 6].flatMap(i => [[i, 8, 'south'], [i, 12, 'north'], [3, i + 5, 'east'], [7, i + 5, 'west']]).forEach(([x, z, facing], i) => set(x, 3, z, 'end_portal_frame', { facing, eye: String(i < lit) }));
	set(5, 3, 6, 'spawner');
	return [...cells.values()];
}

/** What one sample lists of those blocks for a body at { x, y, z }: within 6 blocks and 3 up or down, nearest first, 8 of a kind at most; perKind Infinity: what the block pages give. */
export function listed(rows, at, perKind = 8) {
	const counts = new Map(), far = b => Math.hypot(b.x + 0.5 - at.x, b.y - at.y, b.z + 0.5 - at.z);
	return rows.filter(b => Math.abs(b.x - Math.floor(at.x)) <= 6 && Math.abs(b.z - Math.floor(at.z)) <= 6 && Math.abs(b.y - at.y) <= 3).sort((a, b) => far(a) - far(b))
		.filter(b => { const n = (counts.get(b.blockId) ?? 0) + 1; counts.set(b.blockId, n); return n <= perKind; });
}
