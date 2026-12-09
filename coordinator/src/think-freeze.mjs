// clock.thinkFreeze (default off, a measurement arm): freezes the world with vanilla `/tick freeze` while the model is
// thinking and the body stands idle, and unfreezes it the moment a tool runs, the turn ends, or the freeze has lasted
// maxFreezeMs. It answers "is the bot slow because of its brain, or because the game runs on while the model thinks?":
// in 31 audited games the body stood waiting on the model for 12.5% of play in 180-minute games and 17.6% in 55-minute
// ones, and no death landed in such a window. Only idle waits freeze: vanilla freeze keeps players ticking, so a freeze
// during a running step would let the body work on among frozen mobs.
// Commands go over the server's RCON. The port and password come from MINEAGEN_RCON_PORT and MINEAGEN_RCON_PASSWORD
// (or MINEAGEN_RCON_PASSWORD_FILE); else, in a headless run (scripts/run-headless-provider-matrix.mjs starts the
// coordinator beside the server, not under it), ARENA_HEADLESS_RCON_PORT with the run's one secret, which that runner
// writes as both rcon.password and the bridge secret; else server.properties in the working folder of the server
// process that launched this coordinator (Linux /proc).
import { readFile, readlink } from 'node:fs/promises';
import path from 'node:path';
import { HeadlessRconClient } from './headless-rcon.mjs';
import { getSwitch } from './switches.mjs';

/** clock.thinkFreeze: off unless MINEAGEN_THINK_FREEZE turns it on. */
export const thinkFreezeEnabled = (environment = process.env) => getSwitch('clock.thinkFreeze', environment).value === true;

const DEFAULT_MAX_FREEZE_MS = 180_000;
const DEFAULT_POLL_MS = 500;

/** RCON host, port and password for the server that runs this coordinator, or null when none can be found. */
export async function findServerRcon({ environment = process.env, pid = process.ppid, readText = (file) => readFile(file, 'utf8'), cwdOf = (id) => readlink(`/proc/${id}/cwd`), parentOf = parentPid } = {}) {
	const port = Number(environment.MINEAGEN_RCON_PORT);
	if (Number.isInteger(port) && port > 0) {
		const password = environment.MINEAGEN_RCON_PASSWORD ?? (environment.MINEAGEN_RCON_PASSWORD_FILE ? (await readText(environment.MINEAGEN_RCON_PASSWORD_FILE)).trim() : null);
		if (typeof password === 'string' && password !== '') return { host: environment.MINEAGEN_RCON_HOST || '127.0.0.1', port, password, source: 'environment' };
	}
	const headlessPort = Number(environment.ARENA_HEADLESS_RCON_PORT);
	if (Number.isInteger(headlessPort) && headlessPort > 0 && typeof environment.ARENA_AGENT_BRIDGE_SECRET === 'string' && environment.ARENA_AGENT_BRIDGE_SECRET !== '') {
		// The run's own RCON clients take this lock around each command (the server shares one response buffer across
		// RCON clients), so a freeze sent without it could swap replies with the runner's sample reads.
		const trace = environment.ARENA_HEADLESS_TRACE_PATH;
		return { host: '127.0.0.1', port: headlessPort, password: environment.ARENA_AGENT_BRIDGE_SECRET, source: 'headless run', ...(trace ? { commandLock: path.join(path.dirname(trace), 'rcon-command.lock') } : {}) };
	}
	// The server may launch the coordinator through a wrapper, so look a few processes up for a folder with server.properties.
	for (let id = pid, hops = 0; Number.isInteger(id) && id > 1 && hops < 4; hops++) {
		try {
			const dir = await cwdOf(id);
			const found = parseRcon(await readText(path.join(dir, 'server.properties')));
			if (found !== null) return { ...found, source: `server.properties of process ${id}` };
		} catch { /* not this process */ }
		try { id = await parentOf(id, readText); } catch { break; }
	}
	return null;
}

/** enable-rcon, rcon.port and rcon.password from server.properties text, or null when RCON is off or incomplete. */
export function parseRcon(text) {
	const props = new Map();
	for (const line of String(text).split(/\r?\n/)) {
		const match = /^\s*([^#!=:\s][^=:]*?)\s*[=:]\s*(.*)$/.exec(line);
		if (match) props.set(match[1], match[2].trim());
	}
	const port = Number(props.get('rcon.port'));
	const password = props.get('rcon.password') ?? '';
	if (props.get('enable-rcon') !== 'true' || !Number.isInteger(port) || port < 1 || password === '') return null;
	const ip = props.get('rcon.ip');
	return { host: ip && ip !== '0.0.0.0' ? ip : '127.0.0.1', port, password };
}

async function parentPid(id, readText) {
	const stat = await readText(`/proc/${id}/stat`);
	// Field 4 follows the command name, which is in parentheses and may hold spaces.
	return Number(stat.slice(stat.lastIndexOf(')') + 2).split(' ')[1]);
}

/**
 * Keeps the world frozen exactly while wanted() holds. Commands are serialized and only the newest wish is sent, so a
 * burst of changes costs at most one freeze and one unfreeze. release() unfreezes and resolves once the server has the
 * command, so a tool can wait for it before the body moves. A freeze longer than maxFreezeMs unfreezes and stays off
 * until wanted() has turned false once (the model acted or its turn ended), so a stuck turn never stops the world.
 */
export class ThinkFreeze {
	#send; #wanted; #now; #trace; #maxFreezeMs; #pollMs; #setInterval; #clearInterval;
	#frozen = false; #frozenAt = null; #timedOut = false; #chain = Promise.resolve(); #timer = null; #stopped = false;
	#totals = { freezes: 0, frozenMs: 0, longest: 0, capped: 0, errors: 0 };

	constructor({ send, wanted, now = Date.now, trace = () => {}, maxFreezeMs = DEFAULT_MAX_FREEZE_MS, pollMs = DEFAULT_POLL_MS, setIntervalFn = setInterval, clearIntervalFn = clearInterval }) {
		if (typeof send !== 'function' || typeof wanted !== 'function') throw new TypeError('ThinkFreeze needs send and wanted functions');
		this.#send = send; this.#wanted = wanted; this.#now = now; this.#trace = trace;
		this.#maxFreezeMs = maxFreezeMs; this.#pollMs = pollMs; this.#setInterval = setIntervalFn; this.#clearInterval = clearIntervalFn;
	}

	get frozen() { return this.#frozen; }
	get totals() { return { ...this.#totals, ...(this.#frozen ? { frozenNowMs: this.#now() - this.#frozenAt } : {}) }; }

	/** Starts the poll that follows wanted(); unfreezes first in case a previous coordinator left the world frozen. */
	start() {
		this.#queue(false, 'start', { force: true });
		this.#timer = this.#setInterval(() => this.update(), this.#pollMs);
		this.#timer?.unref?.();
		return this.#chain;
	}

	/** Re-reads wanted() now (call it at every change the poll would otherwise see late). */
	update() {
		if (this.#stopped) return this.#chain;
		const want = this.#wanted() === true;
		if (!want) this.#timedOut = false;
		if (this.#frozen && this.#now() - this.#frozenAt >= this.#maxFreezeMs) {
			this.#timedOut = true;
			this.#totals.capped++;
			return this.#queue(false, 'cap');
		}
		return this.#queue(want && !this.#timedOut, 'update');
	}

	/** Unfreezes (if frozen) and resolves once sent: call before the body acts. */
	release(reason = 'tool') { return this.#queue(false, reason); }

	/** Stops following and leaves the world running. */
	async stop() {
		this.#stopped = true;
		if (this.#timer !== null) this.#clearInterval(this.#timer);
		this.#timer = null;
		await this.#queue(false, 'stop', { force: true });
	}

	#queue(freeze, reason, { force = false } = {}) {
		this.#chain = this.#chain.then(async () => {
			if (!force && freeze === this.#frozen) return;
			if (this.#stopped && freeze) return;
			try {
				await this.#send(freeze ? 'tick freeze' : 'tick unfreeze');
			} catch (error) {
				this.#totals.errors++;
				this.#trace('think_freeze_error', { freeze, reason, error: String(error?.message ?? error).slice(0, 200) });
				return;
			}
			const at = this.#now();
			if (freeze) {
				this.#frozen = true; this.#frozenAt = at; this.#totals.freezes++;
				this.#trace('think_freeze', { reason });
			} else if (this.#frozen) {
				const ms = at - this.#frozenAt;
				this.#frozen = false; this.#frozenAt = null;
				this.#totals.frozenMs += ms; this.#totals.longest = Math.max(this.#totals.longest, ms);
				this.#trace('think_unfreeze', { reason, frozenMs: ms });
			}
		});
		return this.#chain;
	}
}

/** A ThinkFreeze that talks to this coordinator's server over RCON, or null (with the reason traced) when none is found. */
export async function createServerThinkFreeze({ wanted, trace = () => {}, environment = process.env, find = findServerRcon, Client = HeadlessRconClient, ...options }) {
	const rcon = await find({ environment });
	if (rcon === null) { trace('think_freeze_unavailable', { reason: 'no RCON settings found' }); return null; }
	// Log in before the first command, and again after the server drops the socket: a closed client stays closed.
	let client = null;
	const connected = async () => {
		if (client === null || client.state === 'closed') client = new Client({ host: rcon.host, port: rcon.port, password: rcon.password, commandTimeoutMs: 5_000, ...(rcon.commandLock ? { commandLock: rcon.commandLock } : {}) });
		return client.connect();
	};
	const freeze = new ThinkFreeze({ send: async (command) => (await connected()).command(command), wanted, trace, ...options });
	trace('think_freeze_ready', { source: rcon.source, port: rcon.port });
	const stop = freeze.stop.bind(freeze);
	freeze.stop = async () => { try { await stop(); } finally { await client?.close().catch(() => {}); } };
	return freeze;
}
