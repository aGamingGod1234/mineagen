import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync, existsSync } from 'node:fs';
import { createServer } from 'node:http';
import { tmpdir } from 'node:os';
import path from 'node:path';
import test, { describe } from 'node:test';
import { routeGame } from '../../scripts/quality/lib/checkpoint-batch-core.mjs';
import { judgeSignIn, probeSignIn, probeSettings, readAccess } from '../../scripts/quality/lib/signin-health.mjs';
import { check, feed, feedTurns, freshState, parseStopWhen, verdict } from '../../scripts/quality/lib/stop-when.mjs';
import { leftSignIns, posixOnly, runAsync, setup } from './checkpoint-batch-fixture.mjs';

// The sign-in probe (lib/signin-health.mjs, routeGame) and the timed-out-turn start stall (lib/stop-when.mjs). Every model
// endpoint here is a local stub: no test sends a request to a real model.

// A stub of the streamed responses endpoint. Each bearer token picks a behaviour: "fast" answers at once, "slow" sends
// its first token after `slowMs`, "overloaded" answers HTTP 200 and then fails every other response in the stream
// (server_is_overloaded, the 6 Dec shape), "refused" is HTTP 401.
const STUB = `
const http = require('node:http');
const hits = {}; let n = 0;
const server = http.createServer((req, res) => {
	const token = (req.headers.authorization ?? '').replace('Bearer ', '');
	if (req.url === '/hits') { res.end(JSON.stringify(hits)); return; }
	hits[token] = (hits[token] ?? 0) + 1;
	req.resume();
	if (token === 'refused') { res.writeHead(401); res.end('no'); return; }
	// The probe must send the headers Codex sends, as the live probe did.
	if (!/^codex_cli_rs\\/\\S+$/.test(req.headers['user-agent'] ?? '') || !req.headers.version || req.headers.originator !== 'codex_cli_rs') { res.writeHead(400); res.end('headers'); return; }
	res.writeHead(200, { 'content-type': 'text/event-stream' });
	const send = e => res.write('data: ' + JSON.stringify(e) + '\\n\\n');
	send({ type: 'response.created' });
	const answer = () => { send({ type: 'response.output_text.delta', delta: 'ok' }); send({ type: 'response.completed', response: {} }); res.end(); };
	if (token === 'overloaded' && n++ % 2 === 0) { send({ type: 'response.failed', response: { error: { code: 'server_is_overloaded' } } }); res.end(); }
	else if (token === 'slow') setTimeout(answer, Number(process.env.SLOW_MS ?? 300));
	else answer();
});
server.listen(0, '127.0.0.1', () => console.log(server.address().port));
`;
async function startStub() {
	const child = spawn(process.execPath, ['-e', STUB], { stdio: ['ignore', 'pipe', 'inherit'] });
	const port = await new Promise((resolve, reject) => { child.stdout.once('data', d => resolve(Number(String(d).trim()))); child.once('error', reject); child.once('exit', code => reject(new Error(`stub exited ${code}`))); });
	return { url: `http://127.0.0.1:${port}/responses`, hits: async () => (await fetch(`http://127.0.0.1:${port}/hits`)).json(), stop: () => child.kill() };
}
const authWith = (dir, token) => { mkdirSync(dir, { recursive: true }); writeFileSync(path.join(dir, 'auth.json'), JSON.stringify({ tokens: { access_token: token, account_id: 'test-account' } })); return dir; };
const jwt = exp => `x.${Buffer.from(JSON.stringify({ exp })).toString('base64url')}.y`;

describe('checkpoint batch signin', { concurrency: 5 }, () => {
test('a sign-in is slow when 2 of 4 requests fail or its median first token is over 3 s, and unknown without an answer about it', () => {
	const ok = ms => ({ ok: true, firstTokenMs: ms });
	assert.equal(judgeSignIn([ok(1200), ok(1300), ok(900), ok(1100)]).health, 'healthy');
	assert.deepEqual(judgeSignIn([ok(5800), ok(5900), ok(6000), ok(5700)]), { health: 'slow', medianMs: 5850, failures: 0, requests: 4, reasons: [] });
	assert.equal(judgeSignIn([ok(1200), { ok: false, failure: 'server_is_overloaded' }, ok(1100), ok(900)]).health, 'healthy', 'one failure in four is tolerated');
	assert.deepEqual(judgeSignIn([ok(1200), { ok: false, failure: 'server_is_overloaded' }, ok(1100), { ok: false, failure: 'timeout' }]).reasons, ['server_is_overloaded', 'timeout']);
	assert.equal(judgeSignIn([ok(1200), { ok: false, failure: 'timeout' }, { ok: false, failure: 'timeout' }, ok(900)]).health, 'slow');
	assert.equal(judgeSignIn([{ ok: false, auth: true, failure: 'HTTP 401' }]).health, 'unknown');
	assert.equal(probeSettings({ signInProbe: false }), null);
	assert.equal(probeSettings({ signInProbe: { slowMs: 100 } }).slowMs, 100);
});

test('the probe reads only a current access token: none, an expired one or a refused one is unknown and never blocks', async () => {
	const root = mkdtempSync(path.join(tmpdir(), 'probe-'));
	const stub = await startStub();
	try {
		const settings = { ...probeSettings({}), url: stub.url };
		writeFileSync(path.join(root, 'auth.json'), '{"tokens":"fake"}');
		assert.equal(readAccess(path.join(root, 'auth.json')), null);
		assert.deepEqual(await probeSignIn(path.join(root, 'auth.json'), settings), { health: 'unknown', medianMs: null, failures: 0, requests: 0 });
		const expired = authWith(path.join(root, 'old'), jwt(Math.floor(Date.now() / 1000) - 60));
		assert.equal((await probeSignIn(path.join(expired, 'auth.json'), settings)).health, 'unknown');
		assert.ok(readAccess(path.join(authWith(path.join(root, 'new'), jwt(Math.floor(Date.now() / 1000) + 3600)), 'auth.json')));
		const refused = await probeSignIn(path.join(authWith(path.join(root, 'refused'), 'refused'), 'auth.json'), settings);
		assert.equal(refused.health, 'unknown');
		assert.deepEqual(await stub.hits(), { refused: 1 }, 'no request for a missing or expired token, one for a refused one');
	} finally { stub.stop(); rmSync(root, { recursive: true, force: true }); }
});

test('the probe tells a fast sign-in from a slow one and from one whose answers fail as overloaded', async () => {
	const root = mkdtempSync(path.join(tmpdir(), 'probe-'));
	const stub = await startStub();
	try {
		const settings = { ...probeSettings({}), url: stub.url, slowMs: 150 };
		const probe = token => probeSignIn(path.join(authWith(path.join(root, token), token), 'auth.json'), settings);
		const fast = await probe('fast'), slow = await probe('slow'), overloaded = await probe('overloaded');
		assert.equal(fast.health, 'healthy'); assert.equal(fast.failures, 0); assert.equal(fast.requests, 4);
		assert.equal(slow.health, 'slow'); assert.ok(slow.medianMs >= 250, `slow median ${slow.medianMs}`);
		assert.equal(overloaded.health, 'slow'); assert.equal(overloaded.failures, 2); assert.deepEqual(overloaded.reasons, ['server_is_overloaded']);
		const timedOut = await probeSignIn(path.join(root, 'slow/auth.json'), { ...settings, timeoutMs: 50 });
		assert.equal(timedOut.health, 'slow'); assert.equal(timedOut.failures, 4); assert.deepEqual(timedOut.reasons, ['timeout']);
	} finally { stub.stop(); rmSync(root, { recursive: true, force: true }); }
});

test('a game on a slow sign-in moves to one that is not slow and has room, healthy first, else it waits', () => {
	const game = { id: 'g', account: 0, state: 'queued' };
	assert.equal(routeGame(game, [game], ['healthy', 'slow']), 0);
	assert.equal(routeGame(game, [game], [undefined, undefined]), 0, 'no reading yet: as planned');
	assert.equal(routeGame(game, [game], ['slow', 'healthy']), 1);
	assert.equal(routeGame(game, [game], ['slow', 'unknown', 'healthy']), 2, 'healthy before unknown');
	assert.equal(routeGame(game, [game], ['slow', 'unknown']), 1, 'unknown is used');
	assert.equal(routeGame(game, [game], ['slow', 'slow']), null);
	const busy = Array.from({ length: 13 }, (_, i) => ({ id: `r${i}`, account: 1, state: 'running' }));
	assert.equal(routeGame(game, [game, ...busy], ['slow', 'healthy']), null, '13 games on the other sign-in: the game waits');
	assert.equal(routeGame(game, [game, ...busy.slice(1)], ['slow', 'healthy']), 1);
	assert.equal(routeGame(game, [game, ...busy], ['slow', 'healthy', 'healthy']), 2);
	// Once a sign-in is slow, games planned on the healthy one respect the cap too, so moved games cannot push it past 13.
	const own = { id: 'h', account: 1, state: 'queued' };
	assert.equal(routeGame(own, [own, ...busy], ['slow', 'healthy']), null);
	assert.equal(routeGame(own, [own, ...busy], ['healthy', 'healthy']), 1, 'all healthy: as planned, no cap');
});

// Turns of a slow sign-in, from the 6 Dec batch's shape: few turns in the first minutes, most of them timed out.
const turns = (goalAt, list) => list.map(([sec, timeout]) => ({ outcome: timeout ? 'error' : 'success', ...(timeout ? { error: { code: 'PLANNING_TIMEOUT', category: 'timeout' } } : {}), observedAtMs: goalAt + sec * 1000 }));
const goalRow = at => ({ envelope: { type: 'goal_control', agentId: 'a', payload: { operation: 'start', updatedAtEpochMs: at } } });
const actions = (at, n) => Array.from({ length: n }, (_, i) => ({ envelope: { type: 'action_result', agentId: 'a', payload: { actionId: `act-${i}`, state: 'SUCCEEDED' } }, observedAtMs: at + 1000 * (i + 1) }));

test('startStall timeoutShare stops a game whose actions finish but whose model turns mostly time out in the first minutes', () => {
	assert.deepEqual(parseStopWhen({ startStall: { minutes: 12, actions: 15, timeoutShare: 0.2 } }), { startStall: { minutes: 12, actions: 15, timeoutShare: 0.2, timeouts: 1 } });
	assert.deepEqual(parseStopWhen({ startStall: { minutes: 12, actions: 15 } }), { startStall: { minutes: 12, actions: 15, timeoutShare: 0.2, timeouts: 1 } }, 'on by default');
	assert.deepEqual(parseStopWhen({ startStall: { minutes: 12, actions: 15, timeoutShare: false } }), { startStall: { minutes: 12, actions: 15 } }, 'false turns it off');
	assert.throws(() => parseStopWhen({ startStall: { minutes: 12, actions: 15, timeoutShare: 1.5 } }), /timeoutShare/);
	assert.throws(() => parseStopWhen({ startStall: { minutes: 12, actions: 15, timeoutShare: false, timeouts: 2 } }), /goes with timeoutShare/);
	const spec = parseStopWhen({ startStall: { minutes: 12, actions: 15, timeoutShare: 0.2 } });
	const goalAt = 1_000_000;
	const slow = feed(freshState(), [goalRow(goalAt), ...actions(goalAt, 40)], spec);
	// Turns read before the goal start is known wait for it; one after the window does not count.
	feedTurns(slow, turns(goalAt, [[100, true], [250, true]]), spec);
	feedTurns(slow, turns(goalAt, [[400, false], [600, true], [800, false], [900, true]]), spec);
	assert.equal(verdict(slow, spec, goalAt + 11 * 60_000), null, 'nothing before the window ends');
	assert.equal(verdict(slow, spec, goalAt + 12 * 60_000), 'STALLED_START: 3 of 4 model turns timed out in the first 12 min (at least 20%)');
	const early = freshState(); feedTurns(early, turns(goalAt, [[30, true], [60, false]]), spec); feed(early, [goalRow(goalAt), ...actions(goalAt, 40)], spec); feedTurns(early, [], spec);
	assert.match(verdict(early, spec, goalAt + 12 * 60_000), /^STALLED_START: 1 of 2 model turns timed out/);
	const healthy = feed(freshState(), [goalRow(goalAt), ...actions(goalAt, 40)], spec);
	feedTurns(healthy, turns(goalAt, Array.from({ length: 14 }, (_, i) => [30 * (i + 1), false])), spec);
	assert.equal(verdict(healthy, spec, goalAt + 60 * 60_000), null);
	const one = feed(freshState(), [goalRow(goalAt), ...actions(goalAt, 40)], spec);
	feedTurns(one, turns(goalAt, [[60, true], ...Array.from({ length: 9 }, (_, i) => [90 + 30 * i, false])]), spec);
	assert.equal(verdict(one, spec, goalAt + 12 * 60_000), null, '1 of 10 timed out is under 20%');
	const twoNeeded = parseStopWhen({ startStall: { minutes: 12, actions: 15, timeoutShare: 0.2, timeouts: 2 } });
	const lone = feed(freshState(), [goalRow(goalAt), ...actions(goalAt, 40)], twoNeeded); feedTurns(lone, turns(goalAt, [[60, true], [120, false]]), twoNeeded);
	assert.equal(verdict(lone, twoNeeded, goalAt + 12 * 60_000), null, 'timeouts sets the least count');
	// The action rule still comes first, with its message unchanged.
	const idle = feed(freshState(), [goalRow(goalAt)], spec); feedTurns(idle, turns(goalAt, [[60, true]]), spec);
	assert.equal(verdict(idle, spec, goalAt + 12 * 60_000), 'STALLED_START: 0 actions finished in the first 12 min (fewer than 15)');
});

test('the machine-side check reads the usage journal beside the protocol journal, and a run without one plays on', () => {
	const root = mkdtempSync(path.join(tmpdir(), 'stopwhen-'));
	try {
		const raw = path.join(root, 'raw'), game = path.join(root, 'game');
		mkdirSync(raw); mkdirSync(path.join(game, 'report'), { recursive: true });
		writeFileSync(path.join(game, 'run.log'), `Running q: ${raw}\n`);
		const goalAt = Date.now() - 13 * 60_000;
		writeFileSync(path.join(raw, 'quality-protocol.jsonl'), [goalRow(goalAt), ...actions(goalAt, 30)].map(r => JSON.stringify(r)).join('\n') + '\n');
		const spec = parseStopWhen({ startStall: { minutes: 12, actions: 15, timeoutShare: 0.2 } });
		assert.deepEqual(check(game, spec), { stop: false }, 'no usage journal: no verdict');
		writeFileSync(path.join(raw, 'quality-provider-usage.jsonl'), turns(goalAt, [[120, true], [240, true], [360, false]]).map(r => JSON.stringify(r)).join('\n') + '\n');
		const result = check(game, spec);
		assert.equal(result.stop, true);
		assert.equal(result.reason, 'STALLED_START: 2 of 3 model turns timed out in the first 12 min (at least 20%)');
		assert.equal(JSON.parse(readFileSync(path.join(game, 'report/operator-stop.json'), 'utf8')).reason, result.reason);
		// Turns read before the goal start is known flush on the next check even if no newer turn was written yet.
		const raw2 = path.join(root, 'raw2'), game2 = path.join(root, 'game2');
		mkdirSync(raw2); mkdirSync(path.join(game2, 'report'), { recursive: true });
		writeFileSync(path.join(game2, 'run.log'), `Running q: ${raw2}\n`);
		writeFileSync(path.join(raw2, 'quality-provider-usage.jsonl'), turns(goalAt, [[120, true], [240, false]]).map(r => JSON.stringify(r)).join('\n') + '\n');
		assert.deepEqual(check(game2, spec), { stop: false }, 'buffered while goalAt is unknown');
		writeFileSync(path.join(raw2, 'quality-protocol.jsonl'), [goalRow(goalAt), ...actions(goalAt, 30)].map(r => JSON.stringify(r)).join('\n') + '\n');
		const flushed = check(game2, spec);
		assert.equal(flushed.stop, true, 'buffered turns flush once goalAt arrives even with no new usage rows');
		assert.equal(flushed.reason, 'STALLED_START: 1 of 2 model turns timed out in the first 12 min (at least 20%)');
	} finally { rmSync(root, { recursive: true, force: true }); }
});

test('checkpoint batch stops a game whose model turns time out at the start, though its actions finish, and plays it again on the next sign-in', posixOnly, async () => {
	const root = setup({ plan: { startStall: { minutes: 1, actions: 5, timeoutShare: 0.2 } } });
	mkdirSync(path.join(root, 'signin2')); writeFileSync(path.join(root, 'signin2/auth.json'), '{"tokens":"second"}');
	const plan = JSON.parse(readFileSync(path.join(root, 'plan.json'), 'utf8'));
	delete plan.codexHome; plan.codexHomes = [path.join(root, 'signin'), path.join(root, 'signin2')];
	writeFileSync(path.join(root, 'plan.json'), JSON.stringify(plan));
	writeFileSync(path.join(root, 'TIMEOUTS'), '');
	try {
		await runAsync(root);
		const log = readFileSync(path.join(root, 'out/batch.log'), 'utf8');
		assert.equal(log.match(/stalled at the start on sign-in (\d) \(STALLED_START: 3 of 4 model turns timed out in the first 1 min \(at least 20%\)\): played again on sign-in (?!\1)\d/g)?.length, 4);
		const state = JSON.parse(readFileSync(path.join(root, 'out/state.json'), 'utf8'));
		assert.ok(state.games.every(g => g.stalledStarts === 1 && g.state === 'done' && g.score.known), 'every game stopped once and its replay scored');
		assert.equal(leftSignIns(root), '0');
	} finally { rmSync(root, { recursive: true, force: true }); }
});

// run() blocks this process, so the stub runs as its own process.
async function batchWithSignIns(tokens, extra = {}, probe = { slowMs: 1_000 }) {
	const root = setup();
	const stub = await startStub();
	const plan = JSON.parse(readFileSync(path.join(root, 'plan.json'), 'utf8'));
	delete plan.codexHome; plan.codexHomes = tokens.map((token, i) => authWith(path.join(root, `signin-${i + 1}`), token));
	Object.assign(plan, { signInProbe: { url: stub.url, ...probe } }, extra);
	writeFileSync(path.join(root, 'plan.json'), JSON.stringify(plan));
	return { root, stub };
}

test('checkpoint batch probes each sign-in before it starts and moves games off one whose answers fail as overloaded', posixOnly, async () => {
	const { root, stub } = await batchWithSignIns(['overloaded', 'fast']);
	try {
		await runAsync(root);
		const log = readFileSync(path.join(root, 'out/batch.log'), 'utf8');
		assert.match(log, /sign-in probe: sign-in 1 slow \(first token [\d.]+ s, 2\/4 failed: server_is_overloaded\)/);
		assert.match(log, /sign-in probe: sign-in 2 healthy \(first token [\d.]+ s, 0\/4 failed\)/);
		assert.equal(log.match(/: nether-r1-\w+ and its partner nether-r1-\w+ move to sign-in 2/g)?.length, 1, 'the pair planned on sign-in 1 moves together');
		const launches = readFileSync(path.join(root, 'launches.log'), 'utf8').trim().split('\n');
		assert.equal(launches.length, 4);
		assert.ok(launches.every(line => line.includes('"fast"')), 'every game played on the healthy sign-in');
		assert.ok(launches.every(line => /ARENA_BUILD_COMMIT=[0-9a-f]{40}$/.test(line)), 'each arm\'s env names its commit for run-long.mjs');
		const state = JSON.parse(readFileSync(path.join(root, 'out/state.json'), 'utf8'));
		assert.deepEqual(state.signIns.map(s => [s.signIn, s.health, s.failures]), [[1, 'slow', 2], [2, 'healthy', 0]]);
		assert.ok(state.games.every(g => g.state === 'done' && g.account === 1));
		assert.ok(state.games.every(g => /^[0-9a-f]{40}$/.test(g.commit) && g.commit === state.arms[g.arm].commit), 'every game record names the commit its arm played');
		assert.doesNotMatch(readFileSync(path.join(root, 'out/state.json'), 'utf8'), /overloaded"|"fast"|test-account/, 'no token or account in the state');
		assert.deepEqual(await stub.hits(), { overloaded: 4, fast: 4 }, 'one probe of 4 requests per sign-in, cached for the batch');
		assert.equal(leftSignIns(root), '0');
	} finally { stub.stop(); rmSync(root, { recursive: true, force: true }); }
});

test('checkpoint batch starts no game and makes no machine when every sign-in is slow', posixOnly, async () => {
	const { root, stub } = await batchWithSignIns(['overloaded', 'slow'], { vms: [], create: 2, drain: undefined }, { slowMs: 100 });
	try {
		await runAsync(root);
		const log = readFileSync(path.join(root, 'out/batch.log'), 'utf8');
		assert.match(log, /NO HEALTHY SIGN-IN: every sign-in is slow, so no new game starts/);
		assert.equal(existsSync(path.join(root, 'launches.log')), false, 'no game started');
		assert.equal(existsSync(path.join(root, 'new.log')), false, 'no machine made');
		const state = JSON.parse(readFileSync(path.join(root, 'out/state.json'), 'utf8'));
		assert.deepEqual(state.games.map(g => g.state), ['not started', 'not started', 'not started', 'not started'], JSON.stringify(state.games.map(g => g.state)));
	} finally { stub.stop(); rmSync(root, { recursive: true, force: true }); }
});

test('checkpoint batch without the probe (--no-signin-probe) plays games on their planned sign-ins', posixOnly, async () => {
	const { root, stub } = await batchWithSignIns(['overloaded', 'fast']);
	try {
		await runAsync(root, {}, ['--no-signin-probe']);
		assert.deepEqual(await stub.hits(), {}, 'no request sent');
		const launches = readFileSync(path.join(root, 'launches.log'), 'utf8').trim().split('\n');
		assert.equal(launches.filter(line => line.includes('"overloaded"')).length, 2);
	} finally { stub.stop(); rmSync(root, { recursive: true, force: true }); }
});
});
