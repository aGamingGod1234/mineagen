import assert from 'node:assert/strict';
import test from 'node:test';
import { cp, mkdir, mkdtemp, readFile, readdir, rm, stat, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { ObservedMemoryStore } from '../src/observed-memory-store.mjs';
import { SeenSave } from '../src/seen-save.mjs';

async function folder(t) {
	const directory = await mkdtemp(join(tmpdir(), 'seen-save-'));
	t.after(() => rm(directory, { recursive: true, force: true }));
	return directory;
}
const changesFile = async (directory) => join(directory, (await readdir(directory)).find((name) => name.startsWith('observed-changes-')));
/** What a new start would find, with every tag list written out: a list's place in the table is no part of the memory. */
async function found(directory, reports = []) {
	const { value } = await new SeenSave({ directory, onDamaged: (damage) => reports.push(damage) }).recover('a', (saved) => saved);
	const { scopes, tagSets } = value;
	return JSON.parse(JSON.stringify(scopes.map((scope) => ({ ...scope, blocks: scope.blocks.map((block) => block.tags === undefined ? block : { ...block, tags: tagSets[block.tags] }) }))));
}
const KINDS = [['minecraft:stone', ['#minecraft:mineable/pickaxe']], ['minecraft:oak_log', ['#minecraft:logs', '#minecraft:mineable/axe']], ['minecraft:iron_ore', ['#minecraft:iron_ores']], ['minecraft:lava', undefined], ['minecraft:grass_block', []]];
/** A walk with everything that touches the memory: new and known blocks, changed blocks, looks, two dimensions, a world set back. */
function walk(seed) {
	let state = seed, tick = 100, x = 0, dimension = 'minecraft:overworld';
	const random = () => (state = (state * 1_103_515_245 + 12_345) % 2_147_483_648) / 2_147_483_648;
	return () => {
		tick += random() < 0.02 ? -50 : 1 + Math.floor(random() * 20); x += Math.floor(random() * 5) - 1;
		if (random() < 0.04) dimension = dimension.endsWith('overworld') ? 'minecraft:the_nether' : 'minecraft:overworld';
		const blocks = Array.from({ length: Math.floor(random() * 5) }, () => { const [blockId, tags] = KINDS[Math.floor(random() * KINDS.length)];
			return { x: x + Math.floor(random() * 6), y: 60 + Math.floor(random() * 4), z: Math.floor(random() * 6), blockId, ...(tags ? { tags } : {}) }; });
		return { observedAtEpochMs: tick * 50, position: { x, y: 64, z: 2 }, player: { x, y: 64, z: 2, yaw: random() * 360, pitch: 0, onGround: true }, world: { worldId: 'w', dimension, gameTime: tick }, blocks,
			sighted: { ores: [{ blockId: 'minecraft:coal_ore', x: x + 9, y: 60, z: 3 }] } };
	};
}

test('after every save a new start finds exactly what one whole file would have held', async (t) => {
	for (const seed of [1, 2]) {
		const directory = await folder(t), whole = await folder(t), next = walk(seed);
		// Small bounds make rows go as well as come; a small limit makes whole files happen on the way.
		const bounds = { maximumCells: 12, maximumBlocks: 30 }, waiting = [];
		const memory = new ObservedMemoryStore({ directory, ...bounds, changesBytes: 12_000 }), reference = new ObservedMemoryStore({ directory: whole, ...bounds, changesBytes: 0 });
		for (let save = 0; save < 181; save++) {
			for (let samples = 0; samples < 3; samples++) { const seen = next(); for (const store of [memory, reference]) store.ingest('a', seen, { snapshot: false, admitted: true }); }
			const saves = [memory.flush('a'), reference.flush('a')];
			// Two in three saves are asked for while the one before is still being written.
			if (save % 3 !== 0) { waiting.push(...saves); await Promise.resolve(); continue; }
			await Promise.all([...waiting.splice(0), ...saves]);
			assert.deepEqual(await found(directory), await found(whole), `seed ${seed}, save ${save}`);
		}
		assert.equal((await readdir(whole)).length, 1, 'the reference writes only whole files');
		assert.equal((await readdir(directory)).length, 2);
	}
});

test('a crash in the middle of a save leaves the save before it, wherever it cuts', async (t) => {
	const directory = await folder(t), memory = new ObservedMemoryStore({ directory }), next = walk(5), saves = [];
	for (let save = 0; save < 3; save++) { memory.ingest('a', next(), { snapshot: false, admitted: true }); await memory.flush('a'); saves.push(await found(directory)); }
	const file = await changesFile(directory), bytes = await readFile(file), first = bytes.indexOf(10) + 1;
	const near = (length) => [0, 65, first, first + 65, bytes.length].some((edge) => Math.abs(length - edge) < 4);
	for (let length = 0; length <= bytes.length; length++) {
		if (length % 23 !== 0 && !near(length)) continue;
		await writeFile(file, bytes.subarray(0, length));
		const reports = [];
		assert.deepEqual(await found(directory, reports), saves[length < first ? 0 : length < bytes.length ? 1 : 2], `${length} of ${bytes.length} bytes`);
		assert.deepEqual(reports, []);
	}
});

test('changes from before a newer whole file count for nothing', async (t) => {
	const directory = await folder(t), next = walk(6);
	const memory = new ObservedMemoryStore({ directory });
	for (let save = 0; save < 4; save++) { memory.ingest('a', next(), { snapshot: false, admitted: true }); await memory.flush('a'); }
	// A crash right after the new whole file, before the first new change: the old changes are still there.
	const later = new ObservedMemoryStore({ directory });
	await later.load('a');
	later.ingest('a', next(), { snapshot: false, admitted: true });
	const before = await readFile(await changesFile(directory));
	await later.flush('a');
	assert.deepEqual(await readFile(await changesFile(directory)), before);
	const reports = [], alone = await folder(t);
	await cp(directory, alone, { recursive: true });
	await rm(await changesFile(alone));
	assert.deepEqual(await found(directory, reports), await found(alone));
	assert.deepEqual(reports, []);
});

test('saves asked for while a whole one is still waiting keep every block its own tags', async (t) => {
	const tagTable = () => { const sets = []; return { sets, pack: (block) => { const known = sets.findIndex(([tag]) => tag === block.tags[0]); return { ...block, tags: known < 0 ? sets.push(block.tags) - 1 : known }; } }; };
	const blocks = (count) => Array.from({ length: count }, (_, n) => ({ key: `${n}`, blockId: `test:kind_${n}`, tags: [`#test:kind_${n}`] }));
	const cell = { key: '0,0', seen: true };
	for (const changesBytes of [undefined, 1]) {
		const directory = await folder(t), save = new SeenSave({ directory, changesBytes }), saves = [];
		for (let count = 1; count <= 6; count++) {
			// The first whole file is written here, after two more saves were asked for; three new tag lists follow it.
			if (count === 4) await saves[0];
			// The bot moves on at once: its cells are changed in place while the saves wait.
			cell.lastSeenTick = count;
			saves.push(save.write('a', [{ worldId: 'w', dimension: 'd', cells: [cell], blocks: blocks(count), search: {} }], tagTable));
		}
		cell.lastSeenTick = 99;
		await Promise.all(saves);
		const [scope] = await found(directory);
		assert.deepEqual(scope.blocks, blocks(6));
		assert.deepEqual(scope.cells, [{ key: '0,0', seen: true, lastSeenTick: 6 }]);
	}
});

test('after a damaged line is read past, the next saves are found again', async (t) => {
	const directory = await folder(t), save = new SeenSave({ directory }), tagTable = () => ({ sets: [], pack: (block) => block });
	const write = (tick) => save.write('a', [{ worldId: 'w', dimension: 'd', tick, cells: [], blocks: [], search: {} }], tagTable);
	await write(1); await write(2); await write(3);
	const file = await changesFile(directory), [first, second] = (await readFile(file, 'utf8')).split('\n');
	await writeFile(file, `${first}\n${second.replace('"tick":3', '"tick":7')}\n`);
	assert.equal((await save.recover('a', (saved) => saved)).value.scopes[0].tick, 2);
	await write(4); await write(5);
	assert.equal((await found(directory))[0].tick, 5);
});

test('a save the disk refused is made good by the next one', async (t) => {
	const directory = await folder(t), whole = await folder(t), next = walk(7);
	const memory = new ObservedMemoryStore({ directory }), reference = new ObservedMemoryStore({ directory: whole, changesBytes: 0 });
	const see = () => { const seen = next(); for (const store of [memory, reference]) store.ingest('a', seen, { snapshot: false, admitted: true }); };
	see(); await memory.flush('a'); see(); await memory.flush('a');
	const file = await changesFile(directory);
	await rm(file); await mkdir(file);
	see();
	const refused = memory.flush('a');
	see();
	// Asked for before the first one failed, so it was to be a line after it.
	const second = memory.flush('a');
	await assert.rejects(refused, { code: 'EISDIR' });
	await second; await reference.flush('a');
	await rm(file, { recursive: true });
	assert.deepEqual(await found(directory), await found(whole));
	see(); await memory.flush('a'); see(); await memory.flush('a'); await reference.flush('a');
	assert.deepEqual(await found(directory), await found(whole));
});

test('a save after a small change writes little', async (t) => {
	const directory = await folder(t), memory = new ObservedMemoryStore({ directory });
	const at = (tick, blocks) => ({ observedAtEpochMs: tick * 50, position: { x: 0, y: 64, z: 0 }, world: { worldId: 'w', dimension: 'minecraft:overworld', gameTime: tick }, blocks });
	memory.ingest('a', at(1, Array.from({ length: 800 }, (_, n) => ({ x: n % 40, y: 60, z: Math.floor(n / 40), blockId: 'minecraft:stone', tags: ['#minecraft:mineable/pickaxe'] }))));
	await memory.flush('a');
	memory.ingest('a', at(2, [{ x: 1, y: 61, z: 1, blockId: 'minecraft:dirt' }]));
	await memory.flush('a');
	const whole = (await stat(join(directory, (await readdir(directory)).find((name) => name.endsWith('.json'))))).size, change = (await stat(await changesFile(directory))).size;
	assert.ok(change * 50 < whole, `${change} against ${whole}`);
});
