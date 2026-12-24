// Persistent warm-JVM client for provider-free practice rooms (FixtureServerHost).
// One Fabric + Minecraft + Lithium + Carpet + Mineagen JVM boots once per (template, jar, jvmArgs, switchEnv) key
// and hosts isolated DedicatedServer lifecycles sequentially over an authenticated loopback TCP socket (~0.4-0.8 s
// per server instead of ~9-11 s per cold JVM boot, with pre-warmed C2 JIT).
//
// Two reuse scopes:
//   - In-process (default): one warm host per Node process, reused across every boot() / warmBoots() / stageFlatServer()
//     call and shut down on process exit.
//   - Cross-process (ARENA_FIXTURE_HOST_DIR + optional ARENA_FIXTURE_HOST_SLOT): room-batch-remote.mjs points each
//     arm slot at a shared host directory so consecutive rooms on a worker machine reuse the same warm JVM without
//     rebooting Fabric between rooms. The host auto-exits after its idle timeout or when the machine cleans up.
//
// Opt out with ARENA_FIXTURE_HOST=0. An older mod JAR without FixtureServerHost.class automatically falls back to
// normal cold JVM spawning with zero delay.
import net from 'node:net';
import { StringDecoder } from 'node:string_decoder';
import { createHash, randomBytes } from 'node:crypto';
import { existsSync, openSync, closeSync } from 'node:fs';
import { mkdir, open, readFile, readdir, rename, rm, stat, utimes, writeFile } from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import { spawn } from 'node:child_process';
import { refuseRetiredSwitches } from './lib/retired-switches.mjs';
import { fixtureCacheRoot, stageServer, templateFingerprint } from './fixture-servers.mjs';

const HOST_CLASS_MARKER = Buffer.from('dev/agaminggod/mineagen/server/fixture/FixtureServerHost.class', 'utf8');
const jarSupportCache = new Map();
const processHosts = new Map(); // key -> Set<entry>
let exitHookInstalled = false;
let spawnSeq = 0;

export function fixtureHostEnabled(env = process.env) {
	return !/^(0|false|off|no)$/i.test(String(env.ARENA_FIXTURE_HOST ?? '1').trim());
}

const cacheRootFor = (env = process.env) => env?.ARENA_FIXTURE_CACHE ? path.resolve(env.ARENA_FIXTURE_CACHE) : fixtureCacheRoot();

async function readJarMetadata(jar, env = process.env) {
	const full = path.resolve(jar);
	const info = await stat(full);
	const key = `${full}:${info.size}:${info.mtimeMs}`;
	if (jarSupportCache.has(key)) return jarSupportCache.get(key);
	const cacheFile = path.join(cacheRootFor(env), 'fingerprints', `jar-${createHash('sha256').update(full).digest('hex').slice(0, 24)}.json`);
	const cached = await readFile(cacheFile, 'utf8').then(JSON.parse, () => null);
	if (cached?.size === info.size && cached?.mtimeMs === info.mtimeMs && typeof cached.sha256 === 'string' && typeof cached.supportsHost === 'boolean') {
		jarSupportCache.set(key, cached);
		return cached;
	}
	const data = await readFile(full);
	const meta = {
		size: info.size,
		mtimeMs: info.mtimeMs,
		sha256: createHash('sha256').update(data).digest('hex'),
		supportsHost: data.includes(HOST_CLASS_MARKER),
	};
	jarSupportCache.set(key, meta);
	try {
		await mkdir(path.dirname(cacheFile), { recursive: true });
		const tmp = `${cacheFile}.tmp-${process.pid}-${++spawnSeq}`;
		await writeFile(tmp, JSON.stringify(meta) + '\n');
		await rename(tmp, cacheFile).catch(async () => { await rm(tmp, { force: true }).catch(() => {}); });
	} catch {}
	return meta;
}

/** Fast check of whether the mod JAR includes FixtureServerHost, memoized in memory and on disk by file stat. */
export async function jarSupportsFixtureHost(jar, env = process.env) {
	return (await readJarMetadata(jar, env)).supportsHost;
}

/** Relevant switch env vars that the mod may latch at class load: a different switch set gets its own warm JVM. */
function switchFingerprint(env = process.env) {
	return Object.keys(env)
		.filter(k => k.startsWith('MINEAGEN_') || k === 'ARENA_SWITCHES')
		.sort()
		.map(k => `${k}=${env[k]}`)
		.join('\n');
}

export async function hostFingerprint({ template, jar, jvmArgs = [], slot = '', env = process.env }) {
	const jMeta = await readJarMetadata(jar, env);
	const jHash = jMeta.sha256.slice(0, 16);
	const resolvedTemplate = path.resolve(template);
	const templateId = await templateFingerprint(resolvedTemplate, { cacheRoot: cacheRootFor(env) }).catch(() => resolvedTemplate);
	const filteredJvm = jvmArgs.filter(a => !a.startsWith('-Dmineagen.bridgePort=') && !a.startsWith('-Dmineagen.bridgeSecretFile=') && !a.startsWith('-Dmineagen.watch='));
	return createHash('sha256')
		.update(JSON.stringify({ template: resolvedTemplate, templateId, jar: jHash, jarSize: jMeta.size, jvm: filteredJvm, switches: switchFingerprint(env), slot }))
		.digest('hex')
		.slice(0, 20);
}

function isPidAlive(pid) {
	if (!Number.isInteger(pid) || pid <= 0) return false;
	try { process.kill(pid, 0); return true; } catch (error) { return error?.code === 'EPERM'; }
}

/** Persistent newline-delimited JSON RPC client for one FixtureServerHost JVM. */
export class FixtureHostConnection {
	constructor({ port, secret, pid = null }) {
		this.port = port;
		this.secret = secret;
		this.pid = pid;
		this.socket = null;
		this.buffer = '';
		this.decoder = new StringDecoder('utf8');
		this.queue = Promise.resolve();
		this.pending = null;
	}

	async _ensureSocket(connectTimeoutMs = 3000) {
		if (this.socket && !this.socket.destroyed) return this.socket;
		return new Promise((resolve, reject) => {
			const socket = net.createConnection({ host: '127.0.0.1', port: this.port });
			socket.setNoDelay(true);
			let settled = false;
			const timer = setTimeout(() => {
				if (settled) return;
				settled = true;
				socket.destroy();
				reject(new Error('Fixture host connect timed out'));
			}, connectTimeoutMs);
			socket.once('connect', () => {
				if (settled) return;
				settled = true;
				clearTimeout(timer);
				this.socket = socket;
				this.buffer = '';
				this.decoder = new StringDecoder('utf8');
				socket.unref();
				socket.on('data', chunk => this._onData(chunk));
				socket.on('error', err => this._onClose(err));
				socket.on('close', () => this._onClose(new Error('Fixture host socket closed')));
				resolve(socket);
			});
			socket.once('error', err => {
				if (settled) return;
				settled = true;
				clearTimeout(timer);
				reject(err);
			});
		});
	}

	_onData(chunk) {
		this.buffer += this.decoder.write(chunk);
		let nl;
		while ((nl = this.buffer.indexOf('\n')) >= 0) {
			const line = this.buffer.slice(0, nl);
			this.buffer = this.buffer.slice(nl + 1);
			if (!line.trim()) continue;
			const pending = this.pending;
			this.pending = null;
			this.socket?.unref();
			if (!pending) continue;
			clearTimeout(pending.timer);
			try {
				const payload = JSON.parse(line);
				if (payload.ok === false) pending.reject(new Error(payload.error || payload.code || 'Fixture host error'));
				else pending.resolve(payload);
			} catch (error) {
				pending.reject(new Error(`Invalid fixture host JSON: ${error.message}`));
			}
		}
	}

	_onClose(error) {
		const pending = this.pending;
		this.pending = null;
		this.socket = null;
		this.buffer = '';
		this.decoder = new StringDecoder('utf8');
		if (pending) {
			clearTimeout(pending.timer);
			pending.reject(error);
		}
	}

	request(payload, timeoutMs = 60_000) {
		const run = this.queue.then(async () => {
			const socket = await this._ensureSocket();
			socket.ref();
			return new Promise((resolve, reject) => {
				const timer = setTimeout(() => {
					if (this.pending?.reject === reject) this.pending = null;
					this.close();
					reject(new Error(`Fixture host ${payload.op} timed out after ${timeoutMs} ms`));
				}, timeoutMs);
				this.pending = { resolve, reject, timer };
				socket.write(JSON.stringify({ ...payload, secret: this.secret }) + '\n');
			});
		});
		this.queue = run.catch(() => {});
		return run;
	}

	ping(timeoutMs = 2000) { return this.request({ op: 'ping' }, timeoutMs); }
	async startServer(opts, timeoutMs = 90_000) {
		await this._noteGamePort(opts.serverDir);
		return this.request({ op: 'start', ...opts }, timeoutMs);
	}
	/** Remembers the game port the next server binds, here and in the shared descriptor, so a later lease can tell a JVM that never let go of it (stuckOnPort). */
	async _noteGamePort(serverDir) {
		const properties = await readFile(path.join(serverDir ?? '', 'server.properties'), 'utf8').catch(() => '');
		this.gamePort = Number(/^server-port=(\d+)/m.exec(properties)?.[1]) || null;
		if (!this.gamePort || !this.descriptorPath) return;
		try {
			const info = JSON.parse(await readFile(this.descriptorPath, 'utf8'));
			if (info.pid !== this.pid) return;
			const temp = `${this.descriptorPath}.port-${process.pid}`;
			await writeFile(temp, JSON.stringify({ ...info, gamePort: this.gamePort }) + '\n', { mode: 0o600 });
			await rename(temp, this.descriptorPath);
		} catch {}
	}
	stopServer({ discard = true } = {}, timeoutMs = 30_000) { return this.request({ op: 'stop', discard }, timeoutMs); }
	waitStop(timeoutMs = 15_000) { return this.request({ op: 'waitStop', timeoutMs }, timeoutMs + 5_000); }
	waitCatalog(timeoutMs = 5_000) { return this.request({ op: 'waitCatalog', timeoutMs }, timeoutMs + 2_000); }
	command(cmd, timeoutMs = 30_000) { return this.request({ op: 'command', cmd }, timeoutMs).then(r => r.text); }
	commands(cmds, timeoutMs = 60_000) { return this.request({ op: 'commands', cmds }, timeoutMs).then(r => r.replies); }
	probe(agent, timeoutMs = 15_000) { return this.request({ op: 'probe', agent }, timeoutMs); }
	shutdown(timeoutMs = 5000) { return this.request({ op: 'shutdown' }, timeoutMs).catch(() => {}); }

	close() {
		if (this.socket) {
			this.socket.destroy();
			this.socket = null;
		}
	}
}

function installExitCleanup() {
	if (exitHookInstalled) return;
	exitHookInstalled = true;
	process.once('exit', () => {
		for (const pool of processHosts.values()) {
			for (const entry of pool) {
				if (entry.local && entry.pid && isPidAlive(entry.pid)) {
					try { process.kill(entry.pid, 'SIGKILL'); } catch {}
				}
			}
		}
	});
}

function poolFor(key) {
	let pool = processHosts.get(key);
	if (!pool) {
		pool = new Set();
		processHosts.set(key, pool);
	}
	return pool;
}

function leaseHandle(pool, entry, reused) {
	let released = false;
	return {
		...entry,
		reused,
		release() {
			if (released) return;
			released = true;
			entry.busy = false;
		},
		drop() {
			released = true;
			entry.busy = false;
			pool.delete(entry);
			entry.conn.close();
		},
	};
}

async function descriptorInfo(descriptorPath) {
	if (!existsSync(descriptorPath)) return null;
	try {
		const info = JSON.parse(await readFile(descriptorPath, 'utf8'));
		if (info?.port && info?.secret && isPidAlive(info.pid)) return info;
	} catch {}
	return null;
}

async function tryAttachDescriptor(descriptorPath, busyPids = null) {
	const info = await descriptorInfo(descriptorPath);
	if (!info || busyPids?.has(info.pid)) return null;
	try {
		const conn = new FixtureHostConnection({ port: info.port, secret: info.secret, pid: info.pid });
		for (let attempt = 0; attempt < 8; attempt++) {
			const pong = await conn.ping(1500);
			if (pong?.ok && !pong.active) { conn.descriptorPath = descriptorPath; return { conn, pid: info.pid, reused: true, descriptorPath }; }
			if (!pong?.ok) break;
			await new Promise(done => setTimeout(done, 250));
		}
		conn.close();
	} catch {}
	return null;
}

/**
 * A warm JVM's largest heap. Two arms play side by side, so on a machine under 6 GB two full 2 GB heaps do not fit: the
 * system killed servers in the middle of a room there. A room plays in well under 1 GB.
 */
export const hostHeapMb = (totalMb = os.totalmem() / 2 ** 20) => totalMb < 6144 ? 1024 : 2048;

/** Free memory to have before a new warm JVM starts: two of them, since a room's arms start theirs side by side and do not see each other's. */
const HOST_ROOM_MB = 4096;

const leasedHere = pid => [...processHosts.values()].some(pool => [...pool].some(entry => entry.pid === pid && entry.busy));

/**
 * Makes room for a slot's next warm JVM. A slot plays one room at a time, so when its next room has another switch set or
 * JAR, the JVM of its last one sits idle with its memory until it times out; a few such rooms in a row filled the
 * machine and the kernel killed servers mid-room. While free memory is short, this shuts the slot's idle JVMs for other
 * keys down, longest unused first. A JVM that is playing, or belongs to another slot, is left alone. A slot has one user
 * at a time (room-batch-remote.mjs gives every arm its own): a second process in it could lose the host it just took.
 */
export async function makeRoomForHost({ sharedDir, slot, key, wantedMb = HOST_ROOM_MB, freeMb = () => os.freemem() / 2 ** 20 }) {
	const closed = [];
	if (freeMb() >= wantedMb) return closed;
	const idle = [];
	for (const name of await readdir(sharedDir).catch(() => [])) {
		if (!/^host-.+\.json$/.test(name)) continue;
		const file = path.join(sharedDir, name), info = await descriptorInfo(file);
		if (info?.slot === slot && info.key !== key && !leasedHere(info.pid)) idle.push({ file, info, usedAt: await stat(file).then(found => found.mtimeMs, () => 0) });
	}
	idle.sort((a, b) => a.usedAt - b.usedAt);
	for (const { file, info } of idle) {
		if (freeMb() >= wantedMb) break;
		const conn = new FixtureHostConnection({ port: info.port, secret: info.secret, pid: info.pid });
		const pong = await conn.ping(1500).catch(() => null);
		if (!pong?.ok || pong.active) { conn.close(); continue; }
		await endHost(conn, info.pid);
		await rm(file, { force: true }).catch(() => {});
		closed.push(info.key);
	}
	return closed;
}

/** Shuts a warm JVM down and waits until its process, and so every port it held, is gone. */
async function endHost(conn, pid) {
	const gone = async ms => { for (let waited = 0; waited < ms && isPidAlive(pid); waited += 50) await new Promise(done => setTimeout(done, 50)); };
	await conn.shutdown(2000);
	conn.close();
	await gone(3000);
	if (!isPidAlive(pid)) return;
	try { process.kill(pid, 'SIGKILL'); } catch {}
	await gone(3000);
}

/** Whether something still listens on a game port, looked at twice: a server that has just ended may be closing it. */
async function stuckOnPort(port) {
	const listens = () => new Promise(resolve => {
		const socket = net.createConnection({ host: '127.0.0.1', port });
		const answer = value => { socket.destroy(); resolve(value); };
		socket.setTimeout(1000, () => answer(true));
		socket.once('connect', () => answer(true));
		socket.once('error', () => answer(false));
	});
	if (!port || !await listens()) return false;
	await new Promise(done => setTimeout(done, 500));
	return listens();
}

/**
 * Shuts down a slot's idle JVMs that still hold the game port of their last server. A server whose shutdown threw (the
 * mod's "Exception stopping the server") ends without closing its port, and every later server of the slot, whatever its
 * switches, then failed to start: "Failed to bind to port", room after room, on that arm only.
 */
export async function endStuckHosts({ sharedDir, slot }) {
	const ended = [];
	for (const name of await readdir(sharedDir).catch(() => [])) {
		if (!/^host-.+\.json$/.test(name)) continue;
		const file = path.join(sharedDir, name), info = await descriptorInfo(file);
		if (info?.slot !== slot || leasedHere(info.pid) || !await stuckOnPort(info.gamePort)) continue;
		const conn = new FixtureHostConnection({ port: info.port, secret: info.secret, pid: info.pid });
		const pong = await conn.ping(1500).catch(() => null);
		if (!pong?.ok || pong.active) { conn.close(); continue; }
		await endHost(conn, info.pid);
		await rm(file, { force: true }).catch(() => {});
		ended.push(info.key);
	}
	return ended;
}

/**
 * Acquires (or launches once) an idle warm JVM host for (template, jar, jvmArgs).
 * Concurrent callers (such as ARENA_FIXTURE_AHEAD>=1) never share an occupied host; each caller gets its own
 * idle host lease and calls host.release() once its server stops.
 * Returns null if disabled, unsupported by the JAR, or if launch fails (caller falls back to cold JVM).
 */
export async function acquireFixtureHost({ template, jar, jvmArgs = [], env = process.env, idleMs = 180_000 } = {}) {
	if (!fixtureHostEnabled(env)) return null;
	refuseRetiredSwitches({ env, jvmArgs });
	if (!await jarSupportsFixtureHost(jar, env).catch(() => false)) return null;
	const sharedDir = env.ARENA_FIXTURE_HOST_DIR ? path.resolve(env.ARENA_FIXTURE_HOST_DIR) : null;
	const slot = env.ARENA_FIXTURE_HOST_SLOT ?? '';
	const key = await hostFingerprint({ template, jar, jvmArgs, slot, env });
	const pool = poolFor(key);

	// 1. Check idle in-process handles first, reserving synchronously before awaiting ping.
	const busyPids = new Set();
	for (const existing of [...pool]) {
		if (!isPidAlive(existing.pid)) {
			existing.conn.close();
			pool.delete(existing);
			continue;
		}
		if (existing.busy) {
			busyPids.add(existing.pid);
			continue;
		}
		existing.busy = true;
		try {
			const pong = await existing.conn.ping(1500);
			if (pong?.ok && !pong.active) {
				if (!await stuckOnPort(existing.conn.gamePort)) return leaseHandle(pool, existing, true);
				pool.delete(existing);
				await endHost(existing.conn, existing.pid);
				continue;
			}
			existing.busy = false;
			if (!pong?.ok) {
				existing.conn.close();
				pool.delete(existing);
			} else {
				busyPids.add(existing.pid);
			}
		} catch {
			existing.busy = false;
			existing.conn.close();
			pool.delete(existing);
		}
	}

	// 2. Check cross-process descriptor (used across consecutive rooms in room-batch-remote.mjs).
	const baseDir = sharedDir ?? path.join(fixtureCacheRoot(), 'hosts');
	const descriptorPath = path.join(baseDir, `host-${key}.json`);
	let primaryAlive = false;
	if (sharedDir) {
		await endStuckHosts({ sharedDir, slot });
		const liveDesc = await descriptorInfo(descriptorPath);
		primaryAlive = Boolean(liveDesc);
		const attached = await tryAttachDescriptor(descriptorPath, busyPids);
		if (attached) {
			// The descriptor's time says when its JVM was last used (makeRoomForHost).
			await utimes(descriptorPath, new Date(), new Date()).catch(() => {});
			const entry = { key, ...attached, local: false, busy: true };
			pool.add(entry);
			return leaseHandle(pool, entry, true);
		}
	}

	// 3. Spawn a new warm JVM host for this key (overflow hosts beside an active shared primary stay local).
	await mkdir(baseDir, { recursive: true });
	if (sharedDir) await makeRoomForHost({ sharedDir, slot, key });
	const stageDir = path.join(baseDir, `stage-${key}`);
	if (!existsSync(path.join(stageDir, 'fabric-server-launch.jar'))) {
		const tempStage = `${stageDir}.tmp-${process.pid}-${++spawnSeq}`;
		try {
			await stageServer(template, tempStage, jar);
			await rename(tempStage, stageDir).catch(() => {});
		} finally {
			await rm(tempStage, { recursive: true, force: true }).catch(() => {});
		}
	}
	const seq = ++spawnSeq;
	const overflow = Boolean(sharedDir && primaryAlive);
	const secret = randomBytes(32).toString('hex');
	const secretFile = path.join(baseDir, `secret-${key}-${process.pid}-${seq}.txt`);
	const readyFile = path.join(baseDir, `ready-${key}-${process.pid}-${seq}.json`);
	const logPath = path.join(baseDir, `host-${key}${sharedDir && !overflow ? '' : `-${process.pid}-${seq}`}.log`);
	await writeFile(secretFile, secret, { mode: 0o600 });
	await rm(readyFile, { force: true }).catch(() => {});

	const filteredJvm = jvmArgs.filter(a => !a.startsWith('-Dmineagen.bridgePort=') && !a.startsWith('-Dmineagen.bridgeSecretFile=') && !a.startsWith('-Dmineagen.watch='));
	const java = path.join(env.JAVA_HOME ?? process.env.JAVA_HOME, 'bin', process.platform === 'win32' ? 'java.exe' : 'java');
	const args = [
		'-Dmineagen.fixtureHostPort=0',
		`-Dmineagen.fixtureHostSecretFile=${secretFile}`,
		`-Dmineagen.fixtureHostReadyFile=${readyFile}`,
		`-Dmineagen.fixtureHostIdleMs=${sharedDir && !overflow ? idleMs : 300_000}`,
		'-Dmineagen.coordinatorAutoStart=false',
		'-Xms512M',
		`-Xmx${hostHeapMb()}M`,
		...filteredJvm,
		'-jar', 'fabric-server-launch.jar', 'nogui',
	];
	const logFd = openSync(logPath, 'a');
	let child;
	try {
		child = spawn(java, args, {
			cwd: stageDir,
			env,
			detached: Boolean(sharedDir && !overflow),
			stdio: ['ignore', logFd, logFd],
			windowsHide: true,
		});
	} finally {
		closeSync(logFd);
	}
	child.unref();
	let exited = false;
	child.once('exit', () => { exited = true; });
	child.once('error', () => { exited = true; });
	installExitCleanup();

	// Wait for readyFile (poll every 50 ms, up to 60 s).
	const deadline = Date.now() + 60_000;
	let ready = null;
	while (Date.now() < deadline) {
		if (exited) break;
		if (existsSync(readyFile)) {
			try {
				ready = JSON.parse(await readFile(readyFile, 'utf8'));
				if (ready?.port > 0) break;
			} catch {}
		}
		await new Promise(done => setTimeout(done, 50));
	}
	await rm(readyFile, { force: true }).catch(() => {});
	await rm(secretFile, { force: true }).catch(() => {});
	if (!ready?.port) {
		try { child.kill('SIGKILL'); } catch {}
		return null;
	}
	if (sharedDir && !overflow) {
		const tmpDesc = `${descriptorPath}.tmp-${process.pid}-${seq}`;
		await writeFile(tmpDesc, JSON.stringify({ port: ready.port, secret, pid: child.pid, key, slot, createdAt: Date.now() }) + '\n', { mode: 0o600 });
		await rename(tmpDesc, descriptorPath).catch(() => {});
	}
	const conn = new FixtureHostConnection({ port: ready.port, secret, pid: child.pid });
	if (sharedDir && !overflow) conn.descriptorPath = descriptorPath;
	const entry = { key, conn, pid: child.pid, reused: false, local: !sharedDir || overflow, busy: true, descriptorPath: sharedDir && !overflow ? descriptorPath : null };
	pool.add(entry);
	return leaseHandle(pool, entry, false);
}

export async function shutdownLocalFixtureHosts() {
	for (const [key, pool] of [...processHosts]) {
		for (const entry of [...pool]) {
			if (!entry.local) { entry.conn.close(); pool.delete(entry); continue; }
			await entry.conn.shutdown(2000).catch(() => {});
			entry.conn.close();
			if (entry.pid && isPidAlive(entry.pid)) { try { process.kill(entry.pid, 'SIGKILL'); } catch {} }
			pool.delete(entry);
		}
		if (pool.size === 0) processHosts.delete(key);
	}
}

/** Kills any persistent host JVM spawned by this batch directory (e.g. during teardown). */
export async function killHostDescriptorsIn(dir) {
	if (!dir || !existsSync(dir)) return;
	for (const name of await readdir(dir).catch(() => [])) {
		if (!name.startsWith('host-') || !name.endsWith('.json')) continue;
		try {
			const info = JSON.parse(await readFile(path.join(dir, name), 'utf8'));
			if (info?.port && info?.secret) {
				const conn = new FixtureHostConnection({ port: info.port, secret: info.secret, pid: info.pid });
				await conn.shutdown(2000).catch(() => {});
				conn.close();
			}
			if (info?.pid && isPidAlive(info.pid)) { try { process.kill(info.pid, 'SIGKILL'); } catch {} }
		} catch {}
	}
}
