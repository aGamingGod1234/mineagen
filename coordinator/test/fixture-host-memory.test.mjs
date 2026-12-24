import test from 'node:test';
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { existsSync } from 'node:fs';
import { mkdir, mkdtemp, readFile, rm, utimes, writeFile } from 'node:fs/promises';
import net from 'node:net';
import os from 'node:os';
import path from 'node:path';
import { FixtureHostConnection, endStuckHosts, hostHeapMb, makeRoomForHost } from '../../scripts/quality/fixture-host.mjs';

// A stand-in for a warm server JVM: its own process, answering ping and leaving on shutdown.
const HOST = `const net = require('node:net');
const server = net.createServer(socket => socket.on('data', data => { const { op } = JSON.parse(data);
	if (op === 'ping') socket.write(JSON.stringify({ ok: true, active: process.argv[1] === 'playing' }) + '\\n');
	if (op === 'start') { const game = net.createServer(); game.listen(Number(process.argv[2]), '127.0.0.1', () => socket.write('{"ok":true}\\n')); }
	if (op === 'shutdown') { socket.write('{"ok":true}\\n'); setTimeout(() => process.exit(0), 20); } }));
server.listen(0, '127.0.0.1', () => console.log(server.address().port));`;

test('short of memory, a slot\'s idle servers for other switches are shut down, longest unused first', async t => {
	const dir = await mkdtemp(path.join(os.tmpdir(), 'fixture-memory-'));
	const children = [];
	t.after(async () => { for (const child of children) child.kill('SIGKILL'); await rm(dir, { recursive: true, force: true }); });
	const host = async (key, slot, usedSecondsAgo, state = 'idle') => {
		const child = spawn(process.execPath, ['-e', HOST, state], { stdio: ['ignore', 'pipe', 'inherit'] });
		children.push(child);
		const port = Number(await new Promise(done => child.stdout.once('data', done)));
		const file = path.join(dir, `host-${key}.json`), used = new Date(Date.now() - usedSecondsAgo * 1000);
		await writeFile(file, JSON.stringify({ port, secret: 's', pid: child.pid, key, slot }));
		await utimes(file, used, used);
		return child;
	};
	const oldest = await host('oldest', 'new', 90), older = await host('older', 'new', 60), recent = await host('recent', 'new', 5);
	await host('playing', 'new', 120, 'playing');
	await host('other-arm', 'old', 200);
	await host('wanted', 'new', 300);
	const alive = child => child.exitCode === null && child.signalCode === null;
	const ended = child => alive(child) ? new Promise(done => child.once('exit', done)) : undefined;
	const freed = () => 1000 + ['oldest', 'older', 'recent'].filter(key => !existsSync(path.join(dir, `host-${key}.json`))).length * 1100;

	assert.deepEqual(await makeRoomForHost({ sharedDir: dir, slot: 'new', key: 'wanted', wantedMb: 3000, freeMb: () => 3000 }), [], 'enough memory: every server stays warm');
	assert.deepEqual(await makeRoomForHost({ sharedDir: dir, slot: 'new', key: 'wanted', wantedMb: 3000, freeMb: freed }), ['oldest', 'older']);
	// The two processes are gone by now, but Node may not have told this test yet.
	await Promise.all([oldest, older].map(ended));
	assert.ok(alive(recent), 'the server used last stays warm');
	assert.deepEqual(await makeRoomForHost({ sharedDir: dir, slot: 'new', key: 'wanted', wantedMb: 3000, freeMb: () => 0 }), ['recent'], 'a playing server, the other arm\'s and the wanted one stay');
	for (const key of ['playing', 'other-arm', 'wanted']) {
		const { pid } = JSON.parse(await readFile(path.join(dir, `host-${key}.json`), 'utf8'));
		assert.ok(alive(children.find(child => child.pid === pid)), key);
	}
});

test('a warm server still holding its last game port is shut down before its slot plays on, and only that one', async t => {
	const dir = await mkdtemp(path.join(os.tmpdir(), 'fixture-stuck-'));
	const children = [];
	t.after(async () => { for (const child of children) child.kill('SIGKILL'); await rm(dir, { recursive: true, force: true }); });
	const freePort = () => new Promise(done => { const probe = net.createServer().listen(0, '127.0.0.1', () => { const { port } = probe.address(); probe.close(() => done(port)); }); });
	// Starts a game server through the real connection; the stand-in never lets go of its port, `holds: false` binds another.
	const host = async (key, slot, { state = 'idle', holds = true } = {}) => {
		const gamePort = await freePort();
		const child = spawn(process.execPath, ['-e', HOST, state, String(holds ? gamePort : await freePort())], { stdio: ['ignore', 'pipe', 'inherit'] });
		children.push(child);
		const port = Number(await new Promise(done => child.stdout.once('data', done)));
		const descriptorPath = path.join(dir, `host-${key}.json`), serverDir = path.join(dir, key);
		await writeFile(descriptorPath, JSON.stringify({ port, secret: 's', pid: child.pid, key, slot }));
		await mkdir(serverDir);
		await writeFile(path.join(serverDir, 'server.properties'), `online-mode=false\nserver-port=${gamePort}\nrcon.port=1\n`);
		const conn = Object.assign(new FixtureHostConnection({ port, secret: 's', pid: child.pid }), { descriptorPath });
		await conn.startServer({ serverDir });
		conn.close();
		assert.equal(JSON.parse(await readFile(descriptorPath, 'utf8')).gamePort, gamePort, 'the next process can see the port');
	};
	await host('stuck', 'new');
	await host('healthy', 'new', { holds: false });
	await host('playing', 'new', { state: 'playing' });
	await host('other-arm', 'old');
	assert.deepEqual(await endStuckHosts({ sharedDir: dir, slot: 'new' }), ['stuck']);
	assert.equal(existsSync(path.join(dir, 'host-stuck.json')), false);
	for (const key of ['healthy', 'playing', 'other-arm']) assert.ok(existsSync(path.join(dir, `host-${key}.json`)), key);
	assert.deepEqual(await endStuckHosts({ sharedDir: dir, slot: 'new' }), []);
});

test('two arms\' servers fit the machine: half the heap under 6 GB', () => {
	assert.equal(hostHeapMb(3900), 1024);
	assert.equal(hostHeapMb(7900), 2048);
});
