import assert from 'node:assert/strict';
import { randomBytes } from 'node:crypto';
import { once } from 'node:events';
import { mkdtempSync, rmSync } from 'node:fs';
import http from 'node:http';
import net from 'node:net';
import os from 'node:os';
import path from 'node:path';
import test from 'node:test';
import { setFlagsFromString } from 'node:v8';
import { runInNewContext } from 'node:vm';
import { acceptKey, dialRelay, encodeFrame, RELAY_PROTOCOL_PREFIX, serveRelay } from '../src/boat-relay.mjs';

setFlagsFromString('--expose-gc');
const collect = runInNewContext('gc');
const KEY = 'k'.repeat(40);
const MB = 1024 * 1024;
const wait = ms => new Promise(resolve => setTimeout(resolve, ms));
// The limit only ends a run that hangs: no check depends on how long anything took.
async function until(check, what) {
	const deadline = Date.now() + 30_000;
	for (;;) {
		const value = check();
		if (value) return value;
		if (Date.now() > deadline) throw new Error(`timed out waiting for ${what}`);
		await wait(10);
	}
}
async function listen(server) {
	await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
	return server.address().port;
}
function received(socket) {
	const chunks = [];
	const state = { bytes: 0, text: () => Buffer.concat(chunks).toString() };
	socket.on('data', chunk => { state.bytes += chunk.length; if (state.bytes < 8 * MB) chunks.push(chunk); });
	return state;
}
/** The events both ends log, while the test runs. */
function relayLog(t) {
	const events = [];
	const write = process.stdout.write.bind(process.stdout);
	t.mock.method(process.stdout, 'write', (data, ...rest) => {
		if (typeof data === 'string' && data.startsWith('{"at":')) { events.push(JSON.parse(data)); return true; }
		return write(data, ...rest);
	});
	return events;
}

/**
 * The game's bridge on "the PC", and the machine's relay. dial() starts the PC's end, through a proxy that counts and can
 * change bytes. With hangUp it is like Boat's: bytes are on their way for a while, and when one end hangs up both ends are
 * cut off and what was still on its way is lost.
 */
async function setup(t, { change = data => data, hangUp = false } = {}) {
	const log = relayLog(t);
	const root = mkdtempSync(path.join(os.tmpdir(), 'boat-relay-'));
	const relay = await serveRelay({ key: KEY, bridgePort: 0, wsPort: 0, sessionRoot: path.join(root, 's') });
	const games = [], sockets = new Set(), wire = { up: 0, down: 0 };
	const game = net.createServer(socket => { sockets.add(socket); socket.on('error', () => {}); games.push(socket); });
	const gamePort = await listen(game);
	const proxy = net.createServer(pc => {
		const machine = net.connect(relay.wsPort, '127.0.0.1');
		for (const [from, to, way] of [[pc, machine, 'up'], [machine, pc, 'down']]) {
			sockets.add(from);
			from.on('data', data => {
				wire[way] += data.length;
				if (hangUp) setTimeout(() => { if (!to.destroyed) to.write(data); }, 100);
				else to.write(change(data, way));
			});
			from.on('end', () => { if (hangUp) { from.destroy(); to.destroy(); } else to.end(); });
			from.on('error', () => to.destroy());
		}
	});
	const proxyPort = await listen(proxy);
	let dialer = null;
	t.after(async () => {
		dialer?.close();
		for (const socket of sockets) socket.destroy();
		await relay.close();
		game.close(); proxy.close();
		rmSync(root, { recursive: true, force: true });
	});
	const dial = () => { dialer = dialRelay({ url: `ws://127.0.0.1:${proxyPort}/bridge`, key: KEY, bridgePort: gamePort }); };
	const coordinate = () => {
		const socket = net.connect(relay.bridgePort, '127.0.0.1');
		sockets.add(socket);
		socket.on('error', () => {});
		return socket;
	};
	/** One bridge connection: the game's end on the PC and the coordinator's end on the machine. */
	const join = async () => {
		const count = games.length, coordinator = coordinate();
		return { coordinator, game: await until(() => games[count], 'the game connection') };
	};
	return { relay, log, wire, games, dial, coordinate, join };
}
const look = (bot, i, body) => `${JSON.stringify({ bot, i, body })}\n`;

test('the last message before a close arrives, both ways', async t => {
	const { dial, join } = await setup(t);
	dial();
	for (let i = 0; i < 5; i++) for (const way of ['up', 'down']) {
		const { game, coordinator } = await join();
		const [from, to] = way === 'up' ? [game, coordinator] : [coordinator, game];
		const got = received(to), message = look(0, i, randomBytes(6000).toString('hex') + 'look'.repeat(3000));
		const closed = once(to, 'close');
		from.end(message);
		await closed;
		assert.equal(got.text() === message, true, `${way} ${i}: ${got.bytes} of ${message.length} bytes arrived`);
	}
});

test('a proxy that drops what it carries when one end hangs up loses nothing', async t => {
	const { dial, coordinate, games, log } = await setup(t, { hangUp: true });
	dial();
	for (let i = 0; i < 4; i++) {
		// The machine says everything and closes before the PC has even confirmed the format.
		const coordinator = coordinate();
		let sent = '';
		for (let ack = 0; ack < 20; ack++) sent += look(0, ack, 'ok');
		coordinator.end(sent);
		const game = await until(() => games[i], 'the game connection'), got = received(game);
		await once(game, 'close');
		assert.equal(got.text() === sent, true, `${i}: ${got.bytes} of ${sent.length} bytes arrived`);
	}
	await until(() => log.filter(entry => entry.event === 'bridge-close').length === 4, 'every close');
	assert.equal(log.some(entry => entry.event === 'bridge-format-unconfirmed'), false);
});

test('a lone small message arrives with nothing after it, both ways', async t => {
	const { dial, join } = await setup(t);
	dial();
	const { game, coordinator } = await join();
	const atMachine = received(coordinator), atGame = received(game);
	game.write('{"type":"heartbeat"}\n');
	await until(() => atMachine.text() === '{"type":"heartbeat"}\n', 'the message at the machine');
	coordinator.write('{"type":"ok"}\n');
	await until(() => atGame.text() === '{"type":"ok"}\n', 'the message at the PC');
});

test('eight bots share one packed stream, byte for byte, and their repeats are sent once', async t => {
	const { dial, join, wire } = await setup(t);
	dial();
	const { game, coordinator } = await join();
	const atMachine = received(coordinator), atGame = received(game);
	// Together the bots' looks are far past the 32 KB that deflate remembers.
	const scenes = Array.from({ length: 8 }, () => randomBytes(12_000).toString('base64'));
	const before = { ...wire };
	let sent = '';
	for (let i = 0; i < 20; i++) for (const [bot, scene] of scenes.entries()) {
		const line = look(bot, i, scene);
		sent += line;
		game.write(line); coordinator.write(line);
		if (bot === 7) await until(() => atMachine.bytes === sent.length && atGame.bytes === sent.length, 'every look so far');
	}
	assert.equal(atMachine.text() === sent, true);
	assert.equal(atGame.text() === sent, true);
	for (const way of ['up', 'down']) assert.ok(wire[way] - before[way] < sent.length * 0.1, `${way}: ${wire[way] - before[way]} of ${sent.length} bytes on the wire`);
});

test('unreadable bytes from the machine end that connection only', async t => {
	let spoil = false;
	const { dial, join, log } = await setup(t, { change: (data, way) => {
		if (!spoil || way !== 'down' || data[0] !== 0x82) return data;
		return Buffer.concat([data.subarray(0, 4), Buffer.alloc(data.length - 4, 0xff)]);
	} });
	dial();
	const { game, coordinator } = await join();
	const closed = Promise.all([once(game, 'close'), once(coordinator, 'close')]);
	spoil = true;
	coordinator.write(randomBytes(300));
	game.resume(); coordinator.resume();
	await closed;
	spoil = false;
	assert.ok(log.some(entry => entry.event === 'bridge-stream-failed'));
	const next = await join(), got = received(next.game);
	next.coordinator.write('still here');
	await until(() => got.text() === 'still here', 'the next connection');
});

test('unreadable bytes from the PC end that connection only', async t => {
	const { relay, dial, coordinate, join, log } = await setup(t);
	const bad = new WebSocket(`ws://127.0.0.1:${relay.wsPort}/bridge`, [`${RELAY_PROTOCOL_PREFIX}${KEY}`]);
	bad.onmessage = event => { if (String(event.data).startsWith('open')) bad.send(Buffer.alloc(300, 0xff)); };
	const coordinator = coordinate();
	coordinator.resume();
	await once(coordinator, 'close');
	assert.ok(log.some(entry => entry.event === 'bridge-stream-failed'));
	dial();
	const next = await join(), got = received(next.coordinator);
	next.game.write('still here');
	await until(() => got.text() === 'still here', 'the next connection');
});

for (const way of ['up', 'down']) test(`a tiny message that unpacks to 40 MB waits for a stopped reader (${way})`, async t => {
	const { dial, join, wire } = await setup(t);
	dial();
	const { game, coordinator } = await join();
	const [from, to] = way === 'up' ? [game, coordinator] : [coordinator, game];
	to.pause();
	const held = () => { collect(); return process.memoryUsage().arrayBuffers; };
	const before = held(), wireBefore = wire[way], block = Buffer.alloc(MB, 'a');
	for (let i = 0; i < 40; i++) if (!from.write(block)) await once(from, 'drain');
	// Everything was accepted. Look until what is held stops changing.
	let last = 0, same = 0;
	while (same < 10) {
		await wait(50);
		const now = held() - before;
		same = Math.abs(now - last) < MB ? same + 1 : 0;
		last = now;
	}
	assert.ok(wire[way] - wireBefore < MB, `${wire[way] - wireBefore} bytes on the wire`);
	assert.ok(last < 5 * MB, `${Math.round(last / MB)} MB held for a reader that stopped`);
	let got = 0;
	to.on('data', chunk => { got += chunk.length; });
	to.resume();
	await until(() => got === 40 * MB, 'the rest once the reader is back');
});

test('a game that never reads does not fill the PC with packed bytes', async t => {
	const { dial, join, log } = await setup(t);
	dial();
	const { game, coordinator } = await join();
	game.pause();
	const closed = once(coordinator, 'close');
	coordinator.resume();
	for (let i = 0; i < 32; i++) coordinator.write(randomBytes(MB));
	await closed;
	assert.ok(log.some(entry => entry.event === 'bridge-stream-failed' && entry.message === 'the bridge is not reading'));
});

test('a machine that offers another format gets no game connection, and the PC says why', async t => {
	const { games, log } = await setup(t);
	const ended = [];
	const machine = http.createServer();
	machine.on('upgrade', (request, socket) => {
		socket.write(`HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: ${acceptKey(request.headers['sec-websocket-key'])}\r\nSec-WebSocket-Protocol: ${request.headers['sec-websocket-protocol']}\r\n\r\n`);
		socket.on('error', () => {});
		// The close frame: opcode 8.
		socket.on('data', data => { if ((data[0] & 0x0f) === 8) { ended.push(offer); socket.end(encodeFrame(Buffer.alloc(0), 8)); } });
		const offer = ['open', 'open:zstd'][ended.length % 2];
		socket.write(encodeFrame(offer, 1));
	});
	const port = await listen(machine);
	const gamePort = net.createServer(socket => { games.push(socket); socket.destroy(); });
	const dialer = dialRelay({ url: `ws://127.0.0.1:${port}/bridge`, key: KEY, bridgePort: await listen(gamePort) });
	t.after(() => { dialer.close(); machine.closeAllConnections(); machine.close(); gamePort.close(); });
	await until(() => ended.length >= 2, 'both offers to be turned down');
	assert.deepEqual(ended.slice(0, 2), ['open', 'open:zstd']);
	assert.deepEqual(log.filter(entry => entry.event === 'bridge-format-mismatch').slice(0, 2).map(({ offered, expected }) => ({ offered, expected })),
		[{ offered: 'plain', expected: 'brotli' }, { offered: 'zstd', expected: 'brotli' }]);
	assert.equal(games.length, 0);
});

test('a PC that never confirms the format is named in the machine log', async t => {
	const { relay, coordinate, log } = await setup(t);
	// An older PC only knows "open", so it ignores the offer.
	const old = new WebSocket(`ws://127.0.0.1:${relay.wsPort}/bridge`, [`${RELAY_PROTOCOL_PREFIX}${KEY}`]);
	const offers = [];
	old.onmessage = event => offers.push(event.data);
	const coordinator = coordinate();
	await until(() => offers.length, 'the offer');
	assert.equal(offers[0], 'open:brotli');
	coordinator.destroy();
	await until(() => log.some(entry => entry.event === 'bridge-format-unconfirmed' && entry.offered === 'brotli'), 'the reason');
	old.close();
});
