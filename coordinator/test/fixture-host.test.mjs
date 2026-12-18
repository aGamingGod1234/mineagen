import assert from 'node:assert/strict';
import { EventEmitter } from 'node:events';
import { mkdtemp, rm, writeFile } from 'node:fs/promises';
import net from 'node:net';
import os from 'node:os';
import path from 'node:path';
import test from 'node:test';

import {
	FixtureHostConnection,
	fixtureHostEnabled,
	hostFingerprint,
	jarSupportsFixtureHost,
} from '../../scripts/quality/fixture-host.mjs';
import { fixtureClock, fixtureTickRate, installTickRate } from '../../scripts/quality/watch-replay.mjs';
import { waitChildExit } from '../../scripts/quality/lib/fixture-play.mjs';
import { planBenchmark } from '../../scripts/quality/lib/benchmark-score.mjs';
import { gameClockFromObservations } from '../src/game-clock.mjs';

test('fixtureHostEnabled defaults on and disables on 0/false/off/no', () => {
	assert.equal(fixtureHostEnabled({}), true);
	assert.equal(fixtureHostEnabled({ ARENA_FIXTURE_HOST: '1' }), true);
	for (const off of ['0', 'false', 'FALSE', 'off', 'no']) {
		assert.equal(fixtureHostEnabled({ ARENA_FIXTURE_HOST: off }), false, off);
	}
});

test('jarSupportsFixtureHost detects the host class marker and ignores older jars', async (t) => {
	const dir = await mkdtemp(path.join(os.tmpdir(), 'fixture-host-jar-'));
	t.after(() => rm(dir, { recursive: true, force: true }));
	const withHost = path.join(dir, 'new.jar');
	const withoutHost = path.join(dir, 'old.jar');
	await writeFile(withHost, Buffer.concat([Buffer.from('PK\x03\x04'), Buffer.from('dev/agaminggod/mineagen/server/fixture/FixtureServerHost.class')]));
	await writeFile(withoutHost, Buffer.from('PK\x03\x04some/other/Class.class'));
	assert.equal(await jarSupportsFixtureHost(withHost), true);
	assert.equal(await jarSupportsFixtureHost(withoutHost), false);
});

test('hostFingerprint keys on jar, template, switches and slot while ignoring per-run bridge flags', async (t) => {
	const dir = await mkdtemp(path.join(os.tmpdir(), 'fixture-host-fp-'));
	t.after(() => rm(dir, { recursive: true, force: true }));
	const jar = path.join(dir, 'mod.jar');
	await writeFile(jar, 'jar-bytes-v1');
	const template = path.join(dir, 'template');
	const a = await hostFingerprint({
		template, jar,
		jvmArgs: ['-Dmineagen.bridgePort=28000', '-Dmineagen.bridgeSecretFile=/a', '-Dmineagen.watch=true', '-Dfoo=bar'],
		slot: '0',
		env: { MINEAGEN_INSTINCTS: 'on' },
	});
	const b = await hostFingerprint({
		template, jar,
		jvmArgs: ['-Dmineagen.bridgePort=28004', '-Dmineagen.bridgeSecretFile=/b', '-Dmineagen.watch=false', '-Dfoo=bar'],
		slot: '0',
		env: { MINEAGEN_INSTINCTS: 'on' },
	});
	assert.equal(a, b, 'per-run bridge/watch flags must reuse the same warm host');
	const diffSwitch = await hostFingerprint({ template, jar, jvmArgs: ['-Dfoo=bar'], slot: '0', env: { MINEAGEN_INSTINCTS: 'off' } });
	const diffSlot = await hostFingerprint({ template, jar, jvmArgs: ['-Dfoo=bar'], slot: '1', env: { MINEAGEN_INSTINCTS: 'on' } });
	assert.notEqual(a, diffSwitch);
	assert.notEqual(a, diffSlot);
});

test('FixtureHostConnection authenticates, queues requests and rejects host errors', async (t) => {
	const secret = 's'.repeat(64);
	const seen = [];
	const server = net.createServer((socket) => {
		let buf = '';
		socket.on('data', (chunk) => {
			buf += chunk.toString('utf8');
			let nl;
			while ((nl = buf.indexOf('\n')) >= 0) {
				const line = buf.slice(0, nl);
				buf = buf.slice(nl + 1);
				if (!line.trim()) continue;
				const req = JSON.parse(line);
				seen.push(req.op);
				if (req.secret !== secret) {
					socket.write(JSON.stringify({ ok: false, code: 'UNAUTHORIZED', error: 'bad secret' }) + '\n');
					continue;
				}
				if (req.op === 'ping') socket.write(JSON.stringify({ ok: true, pid: 123, runs: 2, active: false }) + '\n');
				else if (req.op === 'command') socket.write(JSON.stringify({ ok: true, text: `ran:${req.cmd}` }) + '\n');
				else if (req.op === 'commands') socket.write(JSON.stringify({ ok: true, replies: req.cmds.map(c => `ok:${c}`) }) + '\n');
				else if (req.op === 'probe') socket.write(JSON.stringify({ ok: true, present: true, gameTime: 420, health: 20, pos: [1, 64, 2], air: 300, fire: -20, lavaFeet: false, lavaHead: false, fireFeet: false, fireHead: false }) + '\n');
				else if (req.op === 'waitCatalog') socket.write(JSON.stringify({ ok: true, ready: true }) + '\n');
				else if (req.op === 'waitStop') socket.write(JSON.stringify({ ok: true, stopped: true }) + '\n');
				else socket.write(JSON.stringify({ ok: false, error: `unsupported ${req.op}` }) + '\n');
			}
		});
	});
	await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
	t.after(() => {
		server.closeAllConnections?.();
		return new Promise((resolve) => server.close(resolve));
	});
	const { port } = server.address();

	const conn = new FixtureHostConnection({ port, secret, pid: 123 });
	const bad = new FixtureHostConnection({ port, secret: 'x'.repeat(64), pid: 123 });
	try {
		const [pong, cmd, batch, pr, cat, stopped] = await Promise.all([
			conn.ping(),
			conn.command('time query gametime'),
			conn.commands(['a', 'b']),
			conn.probe('Probe'),
			conn.waitCatalog(1000),
			conn.waitStop(1000),
		]);
		assert.equal(pong.runs, 2);
		assert.equal(cmd, 'ran:time query gametime');
		assert.deepEqual(batch, ['ok:a', 'ok:b']);
		assert.equal(pr.gameTime, 420);
		assert.equal(cat.ready, true);
		assert.equal(stopped.stopped, true);
		assert.deepEqual(seen, ['ping', 'command', 'commands', 'probe', 'waitCatalog', 'waitStop']);

		await assert.rejects(() => bad.ping(), /bad secret/);
	} finally {
		conn.close();
		bad.close();
	}
});

test('sprint tick rate switches cleanly, reports askedTps, and works in planBenchmark', async () => {
	assert.equal(fixtureTickRate('sprint'), 'sprint');
	assert.equal(fixtureTickRate('SPRINT'), 'sprint');
	assert.equal(fixtureTickRate('500'), 500);
	assert.equal(fixtureTickRate('2000'), 2000);
	assert.throws(() => fixtureTickRate('2001'), /FIXTURE_TICK_RATE must be/);
	assert.throws(() => fixtureTickRate('fast'), /FIXTURE_TICK_RATE must be/);

	const sent = [];
	let ticks = 100;
	const s = installTickRate({
		command: async (text) => {
			sent.push(text);
			return text === 'time query gametime' ? `The time is ${ticks}` : '';
		},
	}, 'sprint');
	await s.fastRate();
	const timer = await s.gameTimer();
	ticks += 400;
	await new Promise((r) => setTimeout(r, 20));
	const rates = await timer.rates();
	assert.equal(rates.askedTps, 'sprint');
	assert.equal(rates.gameTicks, 400);
	await s.setRate(60);
	await s.normalRate();
	assert.deepEqual(sent.filter(c => c.startsWith('tick ')), ['tick sprint 1000000t', 'tick sprint stop', 'tick rate 60', 'tick rate 20']);

	// Bounded sprint idleSleep uses exact tick count so load spikes cannot overshoot the wait.
	sent.length = 0;
	let idleTicks = 200;
	const idleSrv = installTickRate({
		command: async (text) => {
			sent.push(text);
			const m = /^tick sprint (\d+)t$/.exec(text);
			if (m) idleTicks += Number(m[1]);
			return text === 'time query gametime' ? `The time is ${idleTicks}` : '';
		},
	}, 'sprint', { wait: async () => {} });
	await idleSrv.idleSleep(2000);
	assert.deepEqual(sent.filter(c => c.startsWith('tick ')), ['tick sprint 40t']);
	assert.equal(idleSrv.rate, 20);

	const plan = planBenchmark([
		{ room: 'r-sprint', line: 'node scripts/quality/test-water-live.mjs $OUT $JAR', tickRate: 'sprint' },
		{ room: 'r-normal', line: 'node scripts/quality/test-rest-live.mjs $OUT $JAR', tickRate: 20 },
	], { repeats: 1, slots: 1 });
	assert.match(plan.commands, /@r-sprint\.c1 FIXTURE_TICK_RATE=sprint node/);
	assert.doesNotMatch(plan.commands, /@r-normal\.c1 FIXTURE_TICK_RATE=/);
});

test('fixtureClock high-rate sleep syncs promptly without a 100 ms wall stall', async () => {
	let ticks = 1000, syncs = 0;
	const clock = fixtureClock('sprint', () => 400, (ms) => new Promise((r) => setTimeout(r, ms)), async () => {
		syncs++;
		ticks += 10;
		clock.observe(ticks);
	});
	clock.observe(ticks);
	const t0 = Date.now();
	await clock.sleep(500);
	const elapsed = Date.now() - t0;
	assert.ok(syncs >= 1, 'synced when extrapolated time reached due');
	assert.ok(elapsed < 80, `high-rate sleep should not stall 100 ms (took ${elapsed} ms)`);
});

test('waitChildExit resolves immediately on exit and does not wait for timeout', async () => {
	const child = new EventEmitter();
	child.exitCode = null;
	child.signalCode = null;
	const t0 = Date.now();
	setTimeout(() => { child.exitCode = 0; child.emit('exit', 0, null); }, 15);
	await waitChildExit(child, 10_000);
	assert.ok(Date.now() - t0 < 500, 'resolved right after exit event');
});

test('gameClockFromObservations supports sprint rate with tight timer polling', async () => {
	const clock = gameClockFromObservations({ tickRate: 'sprint' });
	clock.observe({ world: { gameTime: 100 } });
	const t0 = Date.now();
	const fired = new Promise((resolve) => clock.setTimeout(() => resolve(Date.now() - t0), 200));
	setTimeout(() => clock.observe({ world: { gameTime: 105 } }), 10);
	const elapsed = await fired;
	assert.ok(elapsed < 120, `sprint game clock timer fired promptly (${elapsed} ms)`);
});
