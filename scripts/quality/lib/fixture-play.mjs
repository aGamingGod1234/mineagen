import { readFile, writeFile, mkdir, cp, readdir, unlink, open } from 'node:fs/promises';
import { join } from 'node:path';
import { spawn } from 'node:child_process';
import { randomBytes, createHash } from 'node:crypto';
import { HeadlessRconClient } from '../../../coordinator/src/headless-rcon.mjs';
import { installTickRate, fixtureTickRate } from '../watch-replay.mjs';
import { damageCounter, deathCounter, recordDamageEvidence, recordDeathEvidence } from './damage-counter.mjs';

export const sleep = (ms) => new Promise((done) => setTimeout(done, ms));

export class Inbox {
	events = []; waiters = [];
	constructor(bridge) { bridge.on('message', (e) => this.accept(e)); bridge.on('ready', (e) => this.accept({ type: 'ready', ...e })); }
	accept(e) { const i = this.waiters.findIndex((w) => w.type === e.type && w.match(e)); if (i >= 0) this.waiters.splice(i, 1)[0].done(e); else { this.events.push(e); if (this.events.length > 1024) this.events.shift(); } }
	wait(type, match = () => true, ms = 30000) {
		const i = this.events.findIndex((e) => e.type === type && match(e));
		if (i >= 0) return Promise.resolve(this.events.splice(i, 1)[0]);
		return new Promise((res, rej) => { const w = { type, match, done: (e) => { clearTimeout(t); res(e); } }; const t = setTimeout(() => { this.waiters = this.waiters.filter((x) => x !== w); rej(new Error(`TIMEOUT ${type}`)); }, ms); this.waiters.push(w); });
	}
}

export async function stageFlatServer({ out, template, jar, port, properties, jvmArgs = [], manifestExtra = {} }) {
	const server = join(out, 'server');
	await mkdir(out, { recursive: true });
	if ((await readdir(out)).length) throw new Error('Use a fresh output directory');
	await writeFile(join(out, 'manifest.json'), JSON.stringify({ kind: 'provider-free live mechanics', aiPerformanceMeasured: false, fixtureSetupUsesOperatorCommands: true,
		jarSha256: createHash('sha256').update(await readFile(jar)).digest('hex'), node: process.version, ...manifestExtra }, null, 2));
	await cp(template, server, { recursive: true });
	for (const name of await readdir(join(server, 'mods'))) if (name.startsWith('mineagen-')) await unlink(join(server, 'mods', name));
	await cp(jar, join(server, 'mods/mineagen-0.2.0.jar'));
	const secret = randomBytes(32).toString('hex');
	await writeFile(join(out, 'secret.txt'), secret, { mode: 0o600 });
	await writeFile(join(server, 'server.properties'), typeof properties === 'function' ? properties(port, secret) : properties);
	const log = await open(join(out, 'server.log'), 'a');
	const child = spawn(`${process.env.JAVA_HOME}/bin/java`, [`-Dmineagen.bridgePort=${port}`, '-Dmineagen.coordinatorAutoStart=false', `-Dmineagen.bridgeSecretFile=${join(out, 'secret.txt')}`, ...jvmArgs, '-Xms512M', '-Xmx2G', '-jar', 'fabric-server-launch.jar', 'nogui'], { cwd: server, stdio: ['ignore', log.fd, log.fd] });
	await writeFile(join(out, 'server.pid'), String(child.pid));
	return { server, secret, log, child };
}

export async function connectRcon(port, secret, attempts = 150) {
	let rcon;
	for (let i = 0; i < attempts; i++) {
		try { rcon = new HeadlessRconClient({ host: '127.0.0.1', port, password: secret, connectTimeoutMs: 500, commandTimeoutMs: 5000 }); await rcon.connect(); return rcon; }
		catch (e) { await rcon?.close(); if (i === attempts - 1) throw e; await sleep(1000); }
	}
}

export function createRconCommand(getRcon, setRcon, port, secret) {
	return async (text) => {
		if (getRcon().state === 'closed') { const r = new HeadlessRconClient({ host: '127.0.0.1', port, password: secret, commandTimeoutMs: 5000 }); await r.connect(); setRcon(r); }
		return (await getRcon().command(text)).text;
	};
}

/**
 * FIXTURE_TICK_RATE for a hand-rolled live fixture (one that starts java itself with its own RCON client and bridge):
 * installTickRate on a bare object around the fixture's reconnecting command, with its clock fed from the bridge's
 * observations. Setup stays at 20 TPS; rate.play() raises the rate for a case's play and returns end(), which records
 * what the play ran at and goes back to 20. At the default 20 every wait is the plain wall-clock one, as before.
 * Call it once RCON is up and the bridge exists (before bridge.start()).
 */
export function handRolledTickRate(command, bridge, agent, { tickRate = fixtureTickRate() } = {}) {
	const rate = installTickRate({ command }, tickRate);
	bridge.on('observation', e => rate.clock.observe(e.payload?.world?.gameTime));
	let counters = null;
	// Vanilla's cumulative damage and death counts, so healing during play cannot hide a hit.
	const read = async () => {
		counters ??= Promise.all([
			damageCounter(command, agent),
			command('scoreboard objectives add fixture_deaths deathCount').then(() => () => deathCounter(command, agent, { objective: 'fixture_deaths', unsetIsZero: true })),
		]).catch(() => null);
		const pair = await counters;
		if (!pair) return { damage: null, deaths: null };
		return { damage: await pair[0](), deaths: await pair[1]().catch(() => null) };
	};
	/** Raises the rate for one case's play; end() records timing and counter evidence and goes back to 20. */
	rate.play = async () => {
		const before = await read();
		await rate.fastRate();
		const t0 = rate.clock.now(), wall0 = Date.now(), timer = await rate.gameTimer();
		return async () => {
			const tick = { tickRate: rate.tickRate, rates: await timer.rates().catch(() => null), seconds: Math.round((rate.clock.now() - t0) / 1000),
				gameSeconds: Math.round((await timer.elapsed()) / 1000), wallSeconds: Math.round((Date.now() - wall0) / 1000) };
			await rate.normalRate();
			const after = await read();
			recordDamageEvidence(tick, before.damage, after.damage);
			recordDeathEvidence(tick, before.deaths, after.deaths);
			return tick;
		};
	};
	/** What the server held (tick query), for the run's output. */
	rate.report = async () => ({ tickRate: rate.tickRate, held: await rate.tickReport() });
	return rate;
}

/** Sample for a game-time window. Each observation has a wall-time deadline because losing the bridge can stop the clock. */
export async function* watchObservations(clock, observe, durationMs, stopped) {
	const end = clock.now() + durationMs;
	while (clock.now() < end && !stopped()) {
		let observation;
		try {
			observation = await observe(3000);
		} catch (error) {
			if (stopped()) return;
			throw error;
		}
		yield observation;
		if (!stopped()) await clock.sleep(250);
	}
}
