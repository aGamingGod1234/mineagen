import assert from 'node:assert/strict';
import test from 'node:test';
import { runJavascriptSandbox } from '../src/javascript-sandbox.mjs';

const facts = {
	position: { x: 1, y: 64, z: 3 }, player: { foodLevel: 13 }, inventory: [{ itemId: 'bread', count: 2 }],
	entities: [{ uuid: 'visible' }], sounds: [], blocks: [], survey: {}, currentAction: {}, coverage: null,
};
const run = (source, options) => runJavascriptSandbox({ source, facts, ...options });

test('all eight calls wait for replies and publish a new frozen view on globals and bot', async () => {
	const block = { x: 2, y: 64, z: 3, blockId: 'dirt' };
	const requests = [];
	const value = await run(`
		const bag = inventory;
		const [block] = await bot.findBlocks("dirt", 6, 1);
		const found = coverage.count;
		for (const key of Object.keys(bot)) {
			if (bot[key] !== globalThis[key] || !Object.isFrozen(bot[key])) throw new Error(key);
		}
		if (!Object.isFrozen(bot) || !Object.isFrozen(inventory[0])) throw new Error("mutable facts");
		await lookAt(block);
		await bot.walkTo(position, { sprint: false });
		await dig(block);
		await place(block, "up", "dirt");
		await attack(entities[0]);
		await bot.equip(bag[0], "mainhand");
		const result = await eat(bot.inventory[0]);
		return [found, result.reasonCode, bag[0].count, inventory[0].count, bot.player.foodLevel];
	`, {
		call: async request => {
			requests.push(request);
			const ate = request.name === 'eat';
			return {
				result: request.name === 'findBlocks' ? [block] : { reasonCode: 'DONE' },
				facts: { ...facts, coverage: { count: 1 }, ...(ate ? { inventory: [{ count: 1 }], player: { foodLevel: 18 } } : {}) },
			};
		},
	});
	assert.deepEqual(value, [1, 'DONE', 2, 1, 18]);
	assert.deepEqual(requests, [
		{ name: 'findBlocks', args: ['dirt', 6, 1] }, { name: 'lookAt', args: [block] },
		{ name: 'walkTo', args: [facts.position, { sprint: false }] }, { name: 'dig', args: [block] },
		{ name: 'place', args: [block, 'up', 'dirt'] }, { name: 'attack', args: facts.entities },
		{ name: 'equip', args: [facts.inventory[0], 'mainhand'] }, { name: 'eat', args: facts.inventory },
	]);
	assert.equal(facts.inventory[0].count, 2);
});

test('a failed move returns its reason and fresh facts, a thrown callback stops the program', async () => {
	assert.deepEqual(await run('const r = await dig(position); return [r.reasonCode, position.x]', {
		call: () => ({ result: { state: 'FAILED', reasonCode: 'OUT_OF_REACH' }, facts: { position: { x: 4 } } }),
	}), ['OUT_OF_REACH', 4]);
	let count = 0;
	await assert.rejects(run('try { await dig(position) } catch {} await eat("bread")', {
		call: async () => {
			count++;
			throw Object.assign(new Error('danger'.repeat(100)), { code: 'HAND_BACK' });
		},
	}), error => error.code === 'HAND_BACK' && error.message.length === 256);
	assert.equal(count, 1);
});

test('guests have no host bindings, imports, shared state or mutable bridge globals', async () => {
	assert.equal(await run(`
		for (const key of ['process','require','fetch','WebSocket','__record','__source','console','setTimeout']) {
			if (key in globalThis) throw new Error(key);
		}
		globalThis.marker = 1;
	`), null);
	assert.equal(await run('return typeof marker'), 'undefined');
	await assert.rejects(run('await import("node:fs")'), { code: 'JAVASCRIPT_RUNTIME' });
	const requests = [];
	const result = await run(`
		let blocked = 0;
		try { inventory[0].count = 5; } catch { blocked++; }
		try { bot.eat = attack; } catch { blocked++; }
		try { globalThis.eat = attack; } catch { blocked++; }
		JSON.stringify = JSON.parse = () => null;
		Object.freeze = Object.values = () => null;
		await eat(inventory[0]);
		return [blocked, Object.isFrozen(inventory[0])];
	`, { call: request => { requests.push(request); return { result: null, facts }; } });
	assert.deepEqual(result, [3, true]);
	assert.deepEqual(requests, [{ name: 'eat', args: facts.inventory }]);
});

test('concurrent, unawaited and reentrant calls never dispatch', async () => {
	let count = 0;
	for (const source of [
		'await Promise.all([findBlocks("dirt"), dig(position)])',
		'eat("bread")',
		'try { eat("bread"); await attack(entities[0]) } catch {}',
		'await lookAt({ toJSON() { eat("bread"); return position } })',
	]) {
		await assert.rejects(run(source, { call() { count++; return { facts }; } }), { code: 'JAVASCRIPT_CALL' });
	}
	assert.equal(count, 0);
});

test('cancellation stops before launch and while a callback never settles', { timeout: 5_000 }, async () => {
	await assert.rejects(run('return 1', { signal: AbortSignal.abort() }), { code: 'JAVASCRIPT_CANCELLED' });
	const controller = new AbortController();
	let count = 0;
	await assert.rejects(run('await lookAt(position); await dig(position)', {
		signal: controller.signal,
		call() {
			count++;
			setImmediate(() => controller.abort());
			return new Promise(() => {});
		},
	}), { code: 'JAVASCRIPT_CANCELLED' });
	assert.equal(count, 1);
});

test('the wall limit includes a stalled callback and a late reply cannot issue a new move', async () => {
	let count = 0;
	const { promise, resolve } = Promise.withResolvers();
	await assert.rejects(run('await lookAt(position); await dig(position)', {
		timeoutMs: 1_500,
		call() { count++; return promise; },
	}), { code: 'JAVASCRIPT_TIMEOUT' });
	resolve({ facts });
	await new Promise(done => setImmediate(done));
	assert.equal(count, 1);
});

test('syntax errors, stalled promises, endless CPU and memory exhaustion are bounded', async () => {
	await assert.rejects(run('let ='), { code: 'JAVASCRIPT_RUNTIME', message: /SyntaxError/ });
	await assert.rejects(run('throw Error("x".repeat(10000))'), error => error.message.length === 256);
	await assert.rejects(run('await new Promise(() => {})'), { code: 'JAVASCRIPT_STALLED' });
	await assert.rejects(run('while (true) {}'), { code: 'JAVASCRIPT_CPU' });
	await assert.rejects(run('for (;;) await null'), { code: 'JAVASCRIPT_CPU' });
	await assert.rejects(run('return new Uint8Array(64 * 1024 * 1024).length'), { code: 'JAVASCRIPT_RUNTIME' });
});

test('source, host updates, arguments, return data and call counts are bounded independently', async () => {
	await assert.rejects(run('é'.repeat(32_769)), { code: 'JAVASCRIPT_SOURCE' });
	const huge = { text: 'x'.repeat(1_048_576) };
	await assert.rejects(run('return 1', { facts: huge }), { code: 'JAVASCRIPT_INPUT' });
	await assert.rejects(run('await eat("bread")', { call: () => ({ facts, result: huge }) }), { code: 'JAVASCRIPT_INPUT' });
	await assert.rejects(run('await eat("é".repeat(8200))'), { code: 'JAVASCRIPT_OUTPUT' });
	await assert.rejects(run('return "x".repeat(16385)'), { code: 'JAVASCRIPT_OUTPUT' });
	await assert.rejects(run('return [Promise.resolve(1)]'), { code: 'JAVASCRIPT_RUNTIME' });
	await assert.rejects(run('return {constructor:{}}'), { code: 'JAVASCRIPT_OUTPUT' });
	await assert.rejects(run('let v = []; for(let i=0;i<35;i++) v = [v]; return v'), { code: 'JAVASCRIPT_OUTPUT' });
	let count = 0;
	await assert.rejects(run('for (;;) await findBlocks("dirt")', {
		call() { count++; return { result: [], facts }; },
	}), { code: 'JAVASCRIPT_CALL_LIMIT' });
	assert.equal(count, 64);
});
