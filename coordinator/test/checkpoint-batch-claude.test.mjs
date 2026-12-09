import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { readFileSync, rmSync } from 'node:fs';
import path from 'node:path';
import test from 'node:test';
import { assertProviderServiceTier } from '../src/provider-identity.mjs';
import { setup, run, posixOnly, leftSignIns } from './checkpoint-batch-fixture.mjs';

// A batch where a Claude arm and a GPT arm play the same save points: each game starts with its own provider and sign-in,
// and no sign-in of either kind is left on a machine or packed into a game.
const claudeArm = root => ({ main: { root: path.join(root, 'arm'), ref: 'HEAD', jar: path.join(root, 'mod.jar') },
	claude: { root: path.join(root, 'arm'), ref: 'HEAD', jar: path.join(root, 'mod.jar'), provider: 'claude', model: 'claude-opus-5-5', effort: 'medium' } });

test('checkpoint batch plays a Claude arm beside a GPT arm on the same salts, each with its own sign-in', posixOnly, () => {
	const root = setup();
	try {
		const plan = JSON.parse(readFileSync(path.join(root, 'plan.json'), 'utf8'));
		Object.assign(plan, { arms: claudeArm(root), claudeSignIn: path.join(root, 'claude-signin.env'), maxCostUsd: 250 });
		execFileSync('bash', ['-c', `cat > ${path.join(root, 'plan.json')}`], { input: JSON.stringify(plan) });
		run(root);
		const state = JSON.parse(readFileSync(path.join(root, 'out/state.json'), 'utf8'));
		assert.deepEqual(state.games.map(g => g.state), ['done', 'done', 'done', 'done']);
		assert.deepEqual(state.games.map(g => `${g.arm}:${g.provider}`).sort(), ['claude:claude', 'claude:claude', 'main:codex', 'main:codex']);
		assert.equal(state.plan.claudeSignIn, '(private)');
		assert.equal(state.claudeVersion, '2.1.0');
		const launches = readFileSync(path.join(root, 'launches.log'), 'utf8').trim().split('\n');
		for (const line of launches.filter(l => / claude /.test(l))) assert.match(line, /model=claude-opus-5-5 effort=medium .* provider=claude claude=CLAUDE_CODE_OAUTH_TOKEN=fake-claude-toke/);
		for (const line of launches.filter(l => / main /.test(l))) assert.match(line, /model=gpt-6\.2-sol effort=low auth=\{"tokens":"fake"\} provider=codex /);
		// The salt is shared by both arms of a repeat.
		for (const repeat of [1, 2]) assert.equal(new Set(state.games.filter(g => g.repeat === repeat).map(g => g.salt)).size, 1);
		const script = readFileSync(path.join(root, 'out/pkg/game.sh'), 'utf8');
		assert.match(script, /--max-total-cost-usd 250/);
		const claudeTier = script.match(/play=\(--provider claude --model "\$model" --effort "\$effort" --service-tier (\w+)\)/)?.[1];
		assert.equal(assertProviderServiceTier('claude', claudeTier), 'priority', 'the coordinator rejects any other tier for Claude at game start');
		for (const g of state.games) assert.doesNotMatch(execFileSync('tar', ['-tzf', path.join(root, 'out/games', g.id, 'game.tgz')], { encoding: 'utf8' }), /auth\.json|claude-home/);
		assert.equal(leftSignIns(root), '0');
		assert.doesNotMatch(readFileSync(path.join(root, 'out/batch.log'), 'utf8'), /SIGN-IN REFRESHED/);
	} finally { rmSync(root, { recursive: true, force: true }); }
});

test('checkpoint batch with only Claude games needs no Codex sign-in on the machines', posixOnly, () => {
	const root = setup();
	try {
		const plan = JSON.parse(readFileSync(path.join(root, 'plan.json'), 'utf8'));
		Object.assign(plan, { provider: 'claude', model: 'claude-opus-5-5', claudeSignIn: path.join(root, 'claude-signin.env') });
		execFileSync('bash', ['-c', `cat > ${path.join(root, 'plan.json')}`], { input: JSON.stringify(plan) });
		run(root);
		const state = JSON.parse(readFileSync(path.join(root, 'out/state.json'), 'utf8'));
		assert.deepEqual(state.games.map(g => g.state), ['done', 'done', 'done', 'done']);
		assert.equal(state.codexVersion, null);
		assert.match(readFileSync(path.join(root, 'out/batch.log'), 'utf8'), /started nether-r1-main on bx_\w+ \(salt -?\d+, the Claude sign-in, claude-opus-5-5 at low effort/);
		assert.doesNotMatch(readFileSync(path.join(root, 'launches.log'), 'utf8'), /auth=\{/);
		assert.equal(leftSignIns(root), '0');
	} finally { rmSync(root, { recursive: true, force: true }); }
});

test('checkpoint batch refuses a Claude arm without a Claude model or sign-in', posixOnly, () => {
	for (const [extra, message] of [[{ provider: 'claude' }, /needs a Claude model/], [{ provider: 'claude', model: 'claude-opus-5-5' }, /need claudeSignIn/]]) {
		const root = setup({ plan: extra });
		try { assert.throws(() => run(root, {}, ['--dry-run']), error => message.test(String(error.stderr))); }
		finally { rmSync(root, { recursive: true, force: true }); }
	}
});
