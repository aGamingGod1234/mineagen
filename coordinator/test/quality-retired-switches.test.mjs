import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import path from 'node:path';
import test from 'node:test';
import { fileURLToPath } from 'node:url';
import { refuseRetiredSwitches, RETIRED_ARM_VARIABLES } from '../../scripts/quality/lib/retired-switches.mjs';
import { acquireFixtureHost } from '../../scripts/quality/fixture-host.mjs';
import { armFlags } from '../../scripts/quality/run-scenarios.mjs';
import { runMatrix } from '../../scripts/run-headless-provider-matrix.mjs';
import { SWITCHES } from '../src/switches.mjs';

const quality = fileURLToPath(new URL('../../scripts/quality/', import.meta.url));
const notWindows = process.platform === 'win32' ? 'the stand-in java is a shell script' : false;

test('paired arms refuse obsolete environment controls and keep the real air switch', () => {
	for (const key of RETIRED_ARM_VARIABLES) {
		assert.ok(!SWITCHES.some(item => item.env === key), `${key} is live again`);
		for (const value of ['on', 'off']) assert.throws(() => armFlags({ env: { [key]: value } }, 'B'), new RegExp(`Arm B: ${key}.*does nothing`));
	}
	const env = { MINEAGEN_REFLEX_AIR_CEILING: 'off' };
	assert.deepEqual(armFlags({ env }, 'B').env, env);
});

test('a flag that asks for a retired switch\'s old behaviour is refused, one that names today\'s is not', () => {
	for (const flag of ['fight.forestHunt=true', 'fight.skipUnreachable=false', 'fight.spawnerHoldOpen=false', 'fight.spawnerHoldOpen=0', 'frame.clearLine=true', 'frame.clearLine=TRUE']) {
		assert.throws(() => refuseRetiredSwitches({ env: {}, jvmArgs: [`-Dmineagen.${flag}`] }), /switch is retired/, flag);
		assert.throws(() => refuseRetiredSwitches({ env: { REPLAY_JAVA_OPTS: `-Xss2M -Dmineagen.${flag}` } }), /switch is retired/, flag);
		assert.throws(() => armFlags({ jvmArgs: [`-Dmineagen.${flag}`] }, 'B'), /Arm B: .*switch is retired/, flag);
	}
	assert.throws(() => refuseRetiredSwitches({ env: { MINEAGEN_FRAME_CLEAR_LINE: 'on' } }), /frame\.clearLine switch is retired \(removed\)/);
	assert.throws(() => armFlags({ env: { MINEAGEN_FRAME_CLEAR_LINE: 'on' } }, 'A'), /Arm A: /);
	for (const key of ['MINEAGEN_ORDERS_LEDGER', 'MINEAGEN_WAKE_RESPAWN_LEAD']) assert.throws(() => refuseRetiredSwitches({ env: { [key]: 'on' } }), new RegExp(`${key}=on does nothing`));
	refuseRetiredSwitches({ env: { MINEAGEN_FRAME_CLEAR_LINE: 'off', REPLAY_JAVA_OPTS: '' }, jvmArgs: ['-Dmineagen.fight.skipUnreachable=true', '-Dmineagen.frame.clearLine=false'] });
	// Live switches with a like name still reach the server, both ways.
	const live = ['-Dmineagen.fight.spawnerHold=false', '-Dmineagen.fight.spawnerKillBox=false', '-Dmineagen.fight.huntHop=true'];
	assert.deepEqual(armFlags({ jvmArgs: live }, 'B').jvmArgs, live);
	for (const name of ['fight.forestHunt', 'fight.skipUnreachable', 'fight.spawnerHoldOpen', 'frame.clearLine', 'orders.ledger', 'wake.respawnLead']) assert.ok(!SWITCHES.some((item) => item.name === name), `${name} is live again: take it off the retired list`);
});

test('a full game refuses a retired switch before it makes a run folder', { skip: process.platform === 'win32' && 'scored games run on Linux' }, async () => {
	const saved = process.env.ARENA_HEADLESS_SERVER_JVM_ARGS;
	process.env.ARENA_HEADLESS_SERVER_JVM_ARGS = JSON.stringify(['-Dmineagen.fight.spawnerHoldOpen=false']);
	try { await assert.rejects(runMatrix({}), /fight\.spawnerHoldOpen switch is retired/); }
	finally { if (saved === undefined) delete process.env.ARENA_HEADLESS_SERVER_JVM_ARGS; else process.env.ARENA_HEADLESS_SERVER_JVM_ARGS = saved; }
});

// A room script with a stand-in java that writes down its flags and stops, so no Minecraft server starts.
function runRoom(script, env) {
	const dir = mkdtempSync(path.join(tmpdir(), 'retired-switch-'));
	try {
		const at = (...parts) => path.join(dir, ...parts);
		mkdirSync(at('jdk', 'bin'), { recursive: true });
		mkdirSync(at('template', 'mods'), { recursive: true });
		writeFileSync(at('template', 'eula.txt'), 'eula=true\n');
		writeFileSync(at('template', 'server.jar'), 'stand-in');
		writeFileSync(at('mod.jar'), 'stand-in');
		writeFileSync(at('jdk', 'bin', 'java'), `#!/bin/sh\necho "$@" >> '${at('java.txt')}'\nexit 1\n`, { mode: 0o755 });
		const clean = Object.fromEntries(Object.entries(process.env).filter(([key]) => !/^(MINEAGEN_|REPLAY_|FIXTURE_|ARENA_|NODE_TEST_CONTEXT$)/.test(key)));
		const run = spawnSync(process.execPath, [path.join(quality, script), at('out')], { encoding: 'utf8', timeout: 60_000,
			env: { ...clean, JAVA_HOME: at('jdk'), ARENA_HEADLESS_SERVER_TEMPLATE: at('template'), ARENA_JAR: at('mod.jar'), ARENA_FIXTURE_CACHE: at('cache'), ARENA_FIXTURE_HOST: '0', ARENA_FIXTURE_AHEAD: '0', SLOT_PORT_BASE: '39400', ...env } });
		return { status: run.status, output: run.stdout + run.stderr, java: existsSync(at('java.txt')) ? readFileSync(at('java.txt'), 'utf8') : null, made: existsSync(at('out')),
			verdict: existsSync(at('out', 'result-summary.json')) ? JSON.parse(readFileSync(at('out', 'result-summary.json'), 'utf8')).status : null };
	} finally { rmSync(dir, { recursive: true, force: true, maxRetries: 10, retryDelay: 100 }); }
}

for (const [room, variable] of [['flee-forest', 'JAVA_TOOL_OPTIONS'], ['progress', '_JAVA_OPTIONS'], ['reflex-failspots', 'JDK_JAVA_OPTIONS']]) {
	test(`${room} refuses retired JVM options before staging a server`, { skip: notWindows }, () => {
		const result = runRoom(`test-${room}-live.mjs`, { [variable]: '-Dmineagen.fight.skipUnreachable=false', FLEE_WORLD: 'unused' });
		assert.match(result.output, /fight\.skipUnreachable switch is retired/);
		assert.deepEqual([result.status, result.java, result.made], [1, null, false]);
	});
}

test('the fixture host checks its supplied environment and arguments before lookup or reuse', async () => {
	await assert.rejects(acquireFixtureHost({ env: { JAVA_TOOL_OPTIONS: '-Dmineagen.frame.clearLine=true' } }), /frame\.clearLine switch is retired/);
	await assert.rejects(acquireFixtureHost({ env: {}, jvmArgs: ['-Dmineagen.fight.spawnerHoldOpen=false'] }), /fight\.spawnerHoldOpen switch is retired/);
});

for (const [command, script, args] of [
	['python3', 'validate-reflex-rooms.py', ['missing.jar', 'missing-template']],
	['pwsh', 'validate-ladder.ps1', ['-Java', 'missing-java', '-ServerTemplate', 'missing-template', '-Jar', 'missing.jar', '-Out']],
]) {
	test(`${script} checks inherited JVM options before preparing the world`, (t) => {
		const dir = mkdtempSync(path.join(tmpdir(), 'validate-switch-'));
		try {
			const out = path.join(dir, 'out');
			const run = spawnSync(command, [path.join(quality, script), ...args, out], { cwd: dir, encoding: 'utf8', timeout: 60_000,
				env: { ...process.env, SLOT_PORT_BASE: '39400', JAVA_TOOL_OPTIONS: '-Dmineagen.frame.clearLine=true' } });
			if (run.error?.code === 'ENOENT') return t.skip(`${command} unavailable`);
			assert.ifError(run.error);
			assert.match(run.stderr + run.stdout, /frame\.clearLine switch is retired/);
			assert.notEqual(run.status, 0);
			assert.equal(existsSync(out), false);
		} finally { rmSync(dir, { recursive: true, force: true }); }
	});
}

test('the unreachable-enderman room refuses its old off arm before it starts anything', { skip: notWindows, timeout: 120_000 }, () => {
	const off = runRoom('test-unreachable-enderman-live.mjs', { SKIP_UNREACHABLE: '0' });
	assert.deepEqual([off.status, off.java, off.made], [2, null, false], off.output);
	assert.match(off.output, /SKIP_UNREACHABLE=0 is refused/);
	// Without it the room goes on to start its server, with no word of the switch.
	const plain = runRoom('test-unreachable-enderman-live.mjs', {});
	assert.match(plain.java ?? plain.output, /-Dmineagen\.bridgePort=39400/);
	assert.doesNotMatch(plain.java, /skipUnreachable/);
});

test('the blaze spawner room still turns the hold off with ARM=old, and refuses a retired switch with no server started', { skip: notWindows, timeout: 120_000 }, () => {
	for (const [ARM, value] of [['old', 'false'], ['new', 'true']]) {
		const room = runRoom('test-spawner-hold-live.mjs', { ARM, SEEDS: '1', VARIANTS: 'plain' });
		assert.match(room.java ?? room.output, new RegExp(`-Dmineagen\\.fight\\.spawnerHold=${value}( |$)`, 'm'), ARM);
	}
	const open = runRoom('test-spawner-hold-live.mjs', { SEEDS: '1', VARIANTS: 'plain', REPLAY_JAVA_OPTS: '-Dmineagen.fight.spawnerHoldOpen=false' });
	assert.equal(open.java, null, open.output);
	assert.equal(open.verdict, 'INVALID', open.output);
	assert.match(open.output, /fight\.spawnerHoldOpen switch is retired/);
});
