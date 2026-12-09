import assert from 'node:assert/strict';
import test from 'node:test';
import { canStart, expandPlan, loseGame, moveWithPartners, nextGame, pairSplits, reentry, restartStalled, routeGame, scoreGame, summarize, summaryText } from '../../scripts/quality/lib/checkpoint-batch-core.mjs';

const plan = () => ({
	minutes: 90, deadline: '2026-11-22T01:00:00+08:00', codexHome: '/x',
	arms: { main: { root: '/a', ref: 'HEAD', jar: '/a.jar' }, int: { root: '/b', ref: 'HEAD', jar: '/b.jar', env: { MINEAGEN_X: '1' } } },
	savepoints: { nether: { file: '/n.json', repeats: 2, targets: ['fortress', 'blaze_rod'] }, eyes: { file: '/e.json', repeats: 1, targets: ['stronghold', 'end'] } },
});

test('checkpoint batch pairs both arms of a repeat on one shared salt and alternates which arm goes first', () => {
	let n = 0;
	const games = expandPlan(plan(), { salt: () => ++n });
	assert.deepEqual(games.map(g => `${g.id}:${g.salt}`), ['nether-r1-main:1', 'nether-r1-int:1', 'eyes-r1-int:2', 'eyes-r1-main:2', 'nether-r2-int:3', 'nether-r2-main:3']);
});

test('checkpoint batch alternates the first arm per save point even with an even number of save points', () => {
	const p = plan(); p.savepoints.eyes.repeats = 4; p.savepoints.nether.repeats = 4;
	const games = expandPlan(p, { salt: () => 1 });
	for (const point of ['nether', 'eyes']) {
		const firsts = [1, 2, 3, 4].map(r => games.find(g => g.savepoint === point && g.repeat === r).arm);
		assert.deepEqual(firsts.filter(a => a === 'main').length, 2, `${point} starts main first in half its repeats: ${firsts}`);
	}
});

test('checkpoint batch refuses a plan with a bad arm, save point or deadline', () => {
	const bad = plan();
	bad.deadline = 'tonight'; bad.arms.int.env = { 'bad name': '1' }; delete bad.savepoints.eyes.targets;
	assert.throws(() => expandPlan(bad), /deadline[\s\S]*env name[\s\S]*targets/);
});

test('checkpoint batch starts no game whose window would pass the deadline', () => {
	const p = plan(), deadline = Date.parse(p.deadline);
	assert.equal(canStart(deadline - 100 * 60_000, p), true);
	assert.equal(canStart(deadline - 99 * 60_000, p), false);
});

test('checkpoint batch picks the waiting arm of a started repeat first, then requeues a lost game once', () => {
	const games = expandPlan(plan(), { salt: () => 7 });
	games[0].state = 'running';
	games.push(games.splice(1, 1)[0]);
	assert.equal(nextGame(games).id, 'nether-r1-int');
	const lost = games[0]; lost.attempts = 1;
	loseGame(games, lost.id, 'gone');
	assert.equal(games[0].id, lost.id); assert.equal(lost.state, 'queued');
	lost.attempts = 2; loseGame(games, lost.id, 'gone again');
	assert.equal(lost.state, 'lost'); assert.deepEqual(lost.lostReasons, ['gone', 'gone again']);
});

test('checkpoint batch scores earned targets only, keeps inherited and missing ones unknown, and counts deaths', () => {
	const report = { timeline: { startedAt: 1_795_290_758_148, playedMs: 5_400_000, stopReason: 'WALL_CLOCK_BUDGET', milestones: [
		{ id: 'fortress', reached: true, elapsedMs: 1_800_000 }, { id: 'blaze_rod', reached: false, elapsedMs: null }, { id: 'iron_pickaxe', reached: true, elapsedMs: 1000 },
	], deaths: [{ cause: 'lava' }], unexplainedDeaths: 1 } };
	const score = scoreGame(report, ['fortress', 'blaze_rod', 'iron_pickaxe']);
	assert.deepEqual(score.targets, { fortress: 30, blaze_rod: false, iron_pickaxe: null });
	assert.deepEqual(score.inherited, ['iron_pickaxe']);
	assert.equal(score.deaths, 2);
	assert.deepEqual(scoreGame(null, ['fortress']), { known: false, why: 'no report', targets: { fortress: null }, deaths: null, stopReason: null });
	// A game that failed before any gameplay was observed: run-long's fallback timeline has every milestone unreached, no
	// deaths and no start. It is unknown, not a played game with 0 targets and 0 deaths.
	const fallback = { measurementStatus: 'UNAVAILABLE', timeline: { startedAt: null, milestones: [{ id: 'fortress', reached: false, elapsedMs: null }], deaths: [] } };
	assert.equal(scoreGame(fallback, ['fortress']).known, false);
	assert.equal(scoreGame({ ...fallback, measurementStatus: 'INCOMPLETE' }, ['fortress']).known, false);
	const games = [{ savepoint: 'nether', arm: 'main', state: 'done', score }, { savepoint: 'nether', arm: 'main', state: 'lost', score: scoreGame(null, ['fortress', 'blaze_rod']) }];
	const row = summarize(games, plan()).find(r => r.savepoint === 'nether' && r.arm === 'main');
	assert.deepEqual([row.games, row.known, row.lost, row.targets.fortress.reached, row.targets.fortress.of, row.deaths], [2, 1, 1, 1, 1, 2]);
});

test('checkpoint batch scores a game that ended early, or whose journals were damaged, as unknown and counts early ends apart', () => {
	const played = (stopReason, extra = {}) => ({ measurementStatus: 'INCOMPLETE', ...extra, timeline: { startedAt: 1, playedMs: 240_000, stopReason, milestones: [{ id: 'fortress', reached: false, elapsedMs: null }], deaths: [] } });
	// A crash or a kill 4 minutes in did not get its chance: not a miss with 0 deaths.
	const crashed = scoreGame(played('ENDED_EARLY:INTERRUPTED_SIGTERM'), ['fortress']);
	assert.deepEqual([crashed.known, crashed.endedEarly, crashed.targets.fortress, crashed.deaths], [false, true, null, null]);
	// A stall or the spend cap is how the game really went, so it still scores.
	for (const reason of ['ENDED_EARLY:STALL', 'ENDED_EARLY:SPEND_CAP']) assert.equal(scoreGame(played(reason), ['fortress']).known, true, reason);
	// A damaged or missing protocol journal loses deaths and can make first-seen times late; ordinary connection noise does not.
	for (const error of ['quality-protocol.jsonl: 3 malformed records', 'Live observer capture unavailable; using retained rotated protocol and provider input snapshots. First-seen milestone times may be late.', 'quality-samples.json: Unexpected end of JSON input'])
		assert.equal(scoreGame(played('WALL_CLOCK_BUDGET', { observerErrors: ['connect ECONNREFUSED 127.0.0.1:1', error] }), ['fortress']).known, false, error);
	assert.equal(scoreGame(played('WALL_CLOCK_BUDGET', { observerErrors: ['connect ECONNREFUSED 127.0.0.1:1', 'RCON client is closed'] }), ['fortress']).known, true);
	const rows = summarize([{ savepoint: 'nether', arm: 'main', state: 'done', score: crashed }], plan());
	assert.match(summaryText(rows.filter(r => r.savepoint === 'nether' && r.arm === 'main')), /0\/1 games scored, 1 ended early/);
});

test('checkpoint batch scores a game an operator stopped for a stall, and keeps one stopped for another reason unknown', () => {
	// operator-stop.mjs records its reason in report.operatorStop and run-long.mjs in report.stop, while the timeline says
	// the game was killed: the recorded reason wins, as in run-long.mjs stopOf and gate-report.mjs.
	const stopped = (reason, at = 'operatorStop') => ({ measurementStatus: 'INCOMPLETE', operatorStop: { reason }, ...(at === 'stop' ? { stop: { kind: null, reason } } : {}), timeline: { startedAt: 1, playedMs: 240_000, stopReason: 'ENDED_EARLY:INTERRUPTED_SIGTERM', milestones: [{ id: 'fortress', reached: false, elapsedMs: null }], deaths: [{ cause: 'lava' }] } });
	for (const at of ['operatorStop', 'stop']) {
		const stall = scoreGame(stopped('Stalled 40 min at the fortress bridge', at), ['fortress']);
		assert.deepEqual([stall.known, stall.targets.fortress, stall.deaths, stall.stopReason], [true, false, 1, 'Stalled 40 min at the fortress bridge'], at);
		const other = scoreGame(stopped('operator needed the machine back', at), ['fortress']);
		assert.deepEqual([other.known, other.endedEarly], [false, true], at);
	}
});

test('checkpoint batch plays a save point only with the arms it lists', () => {
	const p = plan(); p.savepoints.eyes.arms = ['main'];
	const games = expandPlan(p, { salt: () => 1 });
	assert.deepEqual(games.filter(g => g.savepoint === 'eyes').map(g => g.arm), ['main']);
	assert.deepEqual(summarize(games, p).filter(r => r.savepoint === 'eyes').map(r => r.arm), ['main']);
	p.savepoints.eyes.arms = ['nope'];
	assert.throws(() => expandPlan(p), /arms must list arms of the plan/);
});

test('checkpoint batch puts both arms of a repeat on one world and one sign-in, and rotates repeats over the sign-ins', () => {
	const p = plan(); p.codexHomes = ['/one', '/two']; delete p.codexHome; p.savepoints.nether.repeats = 4;
	const games = expandPlan(p, { salt: () => 1 });
	for (const arm of ['main', 'int']) {
		const mine = games.filter(g => g.arm === arm && g.savepoint === 'nether').map(g => g.account);
		assert.equal(mine.filter(a => a === 0).length, mine.filter(a => a === 1).length, arm);
	}
	for (const repeat of [1, 2, 3, 4]) assert.equal(new Set(games.filter(g => g.savepoint === 'nether' && g.repeat === repeat).map(g => g.account)).size, 1, `nether r${repeat} on one sign-in`);
	assert.deepEqual(games.filter(g => g.savepoint === 'nether').map(g => `${g.id}:${g.account + 1}`),
		['nether-r1-main:1', 'nether-r1-int:1', 'nether-r2-int:2', 'nether-r2-main:2', 'nether-r3-main:1', 'nether-r3-int:1', 'nether-r4-int:2', 'nether-r4-main:2'],
		'A then B on one world, B then A on the next, sign-ins alternating by repeat');
	assert.deepEqual(pairSplits(games.map(g => ({ ...g, state: 'done' }))), []);
	assert.ok(expandPlan(plan(), { salt: () => 1 }).every(g => g.account === 0));
});

test('checkpoint batch keeps three arms, odd repeats and a save point with fewer arms paired on one world and sign-in', () => {
	const p = plan(); p.codexHomes = ['/one', '/two']; delete p.codexHome;
	p.arms.third = { root: '/c', ref: 'HEAD', jar: '/c.jar' };
	p.savepoints.nether.repeats = 3; p.savepoints.eyes.repeats = 3; p.savepoints.eyes.arms = ['main', 'third'];
	let n = 0;
	const games = expandPlan(p, { salt: () => ++n });
	for (const point of ['nether', 'eyes']) for (const repeat of [1, 2, 3]) {
		const mine = games.filter(g => g.savepoint === point && g.repeat === repeat);
		assert.equal(mine.length, point === 'nether' ? 3 : 2);
		assert.equal(new Set(mine.map(g => g.salt)).size, 1, `${point} r${repeat}: one world`);
		assert.equal(new Set(mine.map(g => g.account)).size, 1, `${point} r${repeat}: one sign-in`);
	}
	// The two save points start on different sign-ins, so with odd repeats neither sign-in carries every extra game.
	assert.notEqual(games.find(g => g.savepoint === 'nether' && g.repeat === 1).account, games.find(g => g.savepoint === 'eyes' && g.repeat === 1).account);
	assert.deepEqual(games.filter(g => g.savepoint === 'nether' && g.repeat === 2).map(g => g.arm), ['third', 'int', 'main'], 'the order flips each repeat');
});

test('checkpoint batch moves a pair together off a slow sign-in and reports a pair whose arms played apart', () => {
	const p = plan(); p.codexHomes = ['/one', '/two']; delete p.codexHome;
	const games = expandPlan(p, { salt: () => 1 });
	const [first, second] = games.filter(g => g.savepoint === 'nether' && g.repeat === 1);
	const to = routeGame(first, games, ['slow', 'healthy']);
	assert.equal(to, 1);
	assert.deepEqual(moveWithPartners(games, first, to), [second.id]);
	assert.equal(second.account, 1, 'the queued partner follows');
	assert.deepEqual(second.movedFrom, [1]);
	assert.equal(routeGame(second, games, ['slow', 'healthy']), 1);
	// A partner that already started stays where it played, and the summary lists the pair as split.
	const [a, b] = games.filter(g => g.savepoint === 'nether' && g.repeat === 2);
	Object.assign(a, { state: 'done' });
	assert.deepEqual(moveWithPartners(games, b, 0), []);
	b.state = 'running';
	assert.deepEqual(pairSplits(games), [{ savepoint: 'nether', repeat: 2, signIns: { int: 2, main: 1 } }]);
});

test('checkpoint batch plays a fresh world (fresh: true, no file) and allows windows up to the launcher limit of 6 hours', () => {
	const p = plan(); p.minutes = 355; p.savepoints = { fresh: { fresh: true, repeats: 2, targets: ['nether', 'dragon'] } };
	assert.deepEqual(expandPlan(p, { salt: () => 1 }).map(g => `${g.savepoint}-${g.repeat}`), ['fresh-1', 'fresh-1', 'fresh-2', 'fresh-2']);
	p.savepoints.fresh.file = '/f.json';
	assert.throws(() => expandPlan(p), /fresh: true for a new world \(not both\)/);
	delete p.savepoints.fresh.file; p.minutes = 356;
	assert.throws(() => expandPlan(p), /minutes must be an integer 1\.\.355/);
});

test('checkpoint batch counts a target a fresh world earned in its first 30 seconds', () => {
	const report = { timeline: { startedAt: 1, stopReason: 'WALL_CLOCK_BUDGET', milestones: [{ id: 'wood', reached: true, elapsedMs: 20_000 }], deaths: [] } };
	assert.equal(scoreGame(report, ['wood']).targets.wood, null);
	assert.equal(scoreGame(report, ['wood'], { inheritedMs: -1 }).targets.wood, 0.33);
});

test('checkpoint batch crosses model and effort per arm on one shared salt per repeat', () => {
	const p = plan();
	p.model = 'gpt-6.2-sol'; p.effort = 'low';
	p.arms = { old: { root: '/a', ref: 'OLD', jar: '/a.jar' }, now: { root: '/a', ref: 'HEAD', jar: '/b.jar' }, think: { root: '/a', ref: 'HEAD', jar: '/b.jar', effort: 'medium' }, other: { root: '/a', ref: 'HEAD', jar: '/b.jar', model: 'gpt-x', effort: 'high' } };
	let n = 0;
	const games = expandPlan(p, { salt: () => ++n });
	for (const point of ['nether', 'eyes']) for (const repeat of [1, 2]) {
		const mine = games.filter(g => g.savepoint === point && g.repeat === repeat);
		if (!mine.length) continue;
		assert.equal(mine.length, 4); assert.equal(new Set(mine.map(g => g.salt)).size, 1, `${point} r${repeat} shares one salt over all four arms`);
	}
	const byArm = Object.fromEntries(games.filter(g => g.repeat === 1 && g.savepoint === 'nether').map(g => [g.arm, `${g.model} ${g.effort}`]));
	assert.deepEqual(byArm, { old: 'gpt-6.2-sol low', now: 'gpt-6.2-sol low', think: 'gpt-6.2-sol medium', other: 'gpt-x high' });
	assert.ok(games.every(g => g.provider === 'codex'), 'codex unless an arm names its provider');
	p.arms.other.provider = 'claude';
	assert.deepEqual(expandPlan(p, { salt: () => 1 }).filter(g => g.repeat === 1 && g.savepoint === 'nether').map(g => `${g.arm} ${g.provider}`).sort(), ['now codex', 'old codex', 'other claude', 'think codex']);
	assert.equal(summarize(expandPlan(p, { salt: () => 1 }), p).find(r => r.arm === 'other').provider, 'claude');
	p.arms.other.provider = 'gemini';
	assert.throws(() => expandPlan(p), /arm other: provider must be codex or claude/);
	// Without plan values the defaults of the launch line before per-arm settings stay.
	const bare = plan();
	assert.deepEqual([...new Set(expandPlan(bare, { salt: () => 1 }).map(g => `${g.model} ${g.effort}`))], ['gpt-6.2-sol low']);
	bare.arms.int.effort = 'very high';
	assert.throws(() => expandPlan(bare), /arm int: effort must be a plain name/);
});

test('checkpoint batch scores a Nether re-entry from the dimension track when the save point holds the advancement', () => {
	const startedAt = 1_000_000, min = 60_000;
	// enter_the_nether came back with the save point at setup (100 ms in), while the body stood in the Overworld.
	const report = { timeline: { startedAt, playedMs: 60 * min, stopReason: 'WALL_CLOCK_BUDGET', milestones: [{ id: 'nether', reached: true, elapsedMs: 100 }, { id: 'fortress', reached: true, elapsedMs: 100 }], deaths: [] } };
	const track = [{ atMs: startedAt - 5000, dim: 'minecraft:the_nether' }, { atMs: startedAt + 5000, dim: 'minecraft:overworld' }, { atMs: startedAt + 11.4 * min, dim: 'minecraft:the_nether' }];
	const back = scoreGame(report, ['nether', 'fortress'], { track });
	assert.deepEqual(back.targets, { nether: 11.4, fortress: null }, 'the re-entry counts; an inherited fortress stays inherited');
	assert.deepEqual(back.inherited, ['fortress']);
	assert.equal(scoreGame(report, ['nether'], { track: track.slice(0, 2) }).targets.nether, false, 'never back in the Nether is a miss');
	assert.equal(scoreGame(report, ['nether'], { track: [{ atMs: startedAt + 1000, dim: 'minecraft:the_nether' }] }).targets.nether, null, 'a start in the Nether inherits it');
	assert.equal(scoreGame(report, ['nether']).targets.nether, null, 'with no track it stays unknown');
	assert.equal(reentry('fortress', track, startedAt), undefined);
});

test('checkpoint batch plays a stalled start again on the next sign-in, at most the retries allowed', () => {
	const games = expandPlan(plan(), { salt: () => 7 });
	const game = games.find(g => g.id === 'eyes-r1-main');
	Object.assign(game, { state: 'done', account: 0, stoppedEarly: 'STALLED_START: 1 actions', score: { known: false } });
	assert.equal(restartStalled(games, game.id, { retries: 1, accounts: 2 }), true);
	assert.equal(games[0], game); assert.equal(game.state, 'queued'); assert.equal(game.account, 1);
	assert.equal(games.find(g => g.id === 'eyes-r1-int').account, 1, 'its partner that had not started moves with it');
	assert.equal(game.stoppedEarly, undefined, 'the next attempt is checked again');
	assert.equal(restartStalled(games, game.id, { retries: 1, accounts: 2 }), false);
	assert.equal(game.stalledStarts, 2);
	const rows = summarize(games, plan());
	assert.equal(rows.find(r => r.savepoint === 'eyes' && r.arm === 'main').stalledStarts, 2);
});

test('checkpoint batch reports output tokens and decision time per arm', () => {
	const timeline = (output, calls) => ({ startedAt: 1, playedMs: 60_000, stopReason: 'WALL_CLOCK_BUDGET', milestones: [{ id: 'fortress', reached: false }], deaths: [], totals: { calls, tokens: { input: 100, cacheRead: 900, cacheWrite: 0, output } } });
	const score = scoreGame({ timeline: timeline(2000, 40), stageScore: { timing: { decisionP50Ms: 2995.8 } } }, ['fortress']);
	assert.deepEqual(score.tokens, { input: 1000, output: 2000 }); assert.equal(score.decisionP50Ms, 2996);
	const p = plan(); delete p.savepoints.eyes; p.savepoints.nether.repeats = 1;
	const games = expandPlan(p, { salt: () => 1 }).map(g => ({ ...g, state: 'done' }));
	games[0].score = score; games[1].score = scoreGame({ timeline: timeline(4000, 40) }, ['fortress']);
	const rows = summarize(games, p);
	assert.deepEqual(rows.map(r => [r.arm, r.outputTokensPerGame, r.decisionP50Ms]), [['main', 2000, 2996], ['int', 4000, null]]);
	assert.match(summaryText(rows), /main: .*2000 output tokens a game, decision 3\.0 s/);
});
