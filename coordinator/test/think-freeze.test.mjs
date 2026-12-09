import test from 'node:test';
import assert from 'node:assert/strict';
import { ThinkFreeze, findServerRcon, parseRcon, thinkFreezeEnabled } from '../src/think-freeze.mjs';

function harness({ maxFreezeMs = 180_000 } = {}) {
	const sent = [];
	let now = 0, want = false, tick = null;
	const freeze = new ThinkFreeze({
		send: async (command) => { sent.push(command); },
		wanted: () => want,
		now: () => now,
		maxFreezeMs,
		setIntervalFn: (fn) => { tick = fn; return 1; },
		clearIntervalFn: () => { tick = null; },
	});
	return { freeze, sent, set: (value) => { want = value; }, advance: (ms) => { now += ms; }, poll: () => tick?.() };
}

test('freezes while wanted, unfreezes when not, and sends each change once', async () => {
	const h = harness();
	await h.freeze.start();
	assert.deepEqual(h.sent, ['tick unfreeze'], 'start unfreezes a world a previous coordinator may have left frozen');
	h.set(true);
	await h.freeze.update(); await h.freeze.update();
	assert.deepEqual(h.sent.slice(1), ['tick freeze']);
	assert.equal(h.freeze.frozen, true);
	h.advance(4_000); h.set(false);
	await h.freeze.update();
	assert.deepEqual(h.sent.slice(1), ['tick freeze', 'tick unfreeze']);
	assert.equal(h.freeze.totals.frozenMs, 4_000);
	assert.equal(h.freeze.totals.freezes, 1);
});

test('release unfreezes before the body acts, and the cap holds the world running until the model acts', async () => {
	const h = harness({ maxFreezeMs: 10_000 });
	await h.freeze.start();
	h.set(true); await h.freeze.update();
	await h.freeze.release('tool');
	assert.equal(h.freeze.frozen, false);
	await h.freeze.update();
	assert.equal(h.freeze.frozen, true, 'still wanted after the tool: frozen again');
	h.advance(10_000); await h.freeze.update();
	assert.equal(h.freeze.frozen, false);
	assert.equal(h.freeze.totals.capped, 1);
	await h.freeze.update();
	assert.equal(h.freeze.frozen, false, 'a capped freeze does not come back while the same wait goes on');
	h.set(false); await h.freeze.update(); h.set(true); await h.freeze.update();
	assert.equal(h.freeze.frozen, true, 'a new thinking wait may freeze again');
});

test('stop always leaves the world running, and a send error keeps the old state', async () => {
	const h = harness();
	await h.freeze.start();
	h.set(true); await h.freeze.update();
	await h.freeze.stop();
	assert.equal(h.sent.at(-1), 'tick unfreeze');
	assert.equal(h.freeze.frozen, false);
	await h.freeze.update();
	assert.equal(h.sent.at(-1), 'tick unfreeze', 'no command after stop');

	const errors = [];
	const failing = new ThinkFreeze({ send: async () => { throw new Error('closed'); }, wanted: () => true, trace: (event) => errors.push(event), setIntervalFn: () => 1, clearIntervalFn: () => {} });
	await failing.update();
	assert.equal(failing.frozen, false);
	assert.deepEqual(errors, ['think_freeze_error']);
});

test('RCON settings come from the environment, else from server.properties of a launching process', async () => {
	assert.deepEqual(parseRcon('enable-rcon=true\nrcon.port=25575\nrcon.password=abc\nrcon.ip=0.0.0.0\n'), { host: '127.0.0.1', port: 25575, password: 'abc' });
	assert.equal(parseRcon('enable-rcon=false\nrcon.port=25575\nrcon.password=abc\n'), null);
	assert.equal(parseRcon('enable-rcon=true\nrcon.port=25575\n'), null);

	const fromEnv = await findServerRcon({ environment: { MINEAGEN_RCON_PORT: '30001', MINEAGEN_RCON_PASSWORD: 'pw' }, pid: 0 });
	assert.deepEqual(fromEnv, { host: '127.0.0.1', port: 30001, password: 'pw', source: 'environment' });

	const headless = await findServerRcon({ environment: { ARENA_HEADLESS_RCON_PORT: '30002', ARENA_AGENT_BRIDGE_SECRET: 'run-secret' }, pid: 0 });
	assert.deepEqual(headless, { host: '127.0.0.1', port: 30002, password: 'run-secret', source: 'headless run' });

	// Coordinator (pid 10) <- wrapper (pid 9, no properties) <- server (pid 8, run folder).
	const files = { '/run/server.properties': 'enable-rcon=true\nrcon.port=29001\nrcon.password=secret\n' };
	const found = await findServerRcon({
		environment: {}, pid: 9,
		cwdOf: async (id) => (id === 8 ? '/run' : '/elsewhere'),
		parentOf: async (id) => id - 1,
		readText: async (file) => { if (file in files) return files[file]; throw new Error('ENOENT'); },
	});
	assert.equal(found.port, 29001);
	assert.equal(found.password, 'secret');
	assert.equal(await findServerRcon({ environment: {}, pid: 9, cwdOf: async () => '/none', parentOf: async (id) => id - 1, readText: async () => { throw new Error('ENOENT'); } }), null);
});

test('clock.thinkFreeze is off unless set on', () => {
	assert.equal(thinkFreezeEnabled({}), false);
	assert.equal(thinkFreezeEnabled({ MINEAGEN_THINK_FREEZE: 'on' }), true);
	assert.equal(thinkFreezeEnabled({ MINEAGEN_THINK_FREEZE: 'off' }), false);
});
