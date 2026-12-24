import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { existsSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import test from 'node:test';
import {
	SIDES, STATUSES, SWITCHES, SwitchValueError, describeSwitches, flag, getSwitch, integer, list, listHas, number, oneOf,
	checkTemporary, overdueTemporarySwitches, resolveSwitches, sgtDate, switchEntry,
} from '../src/switches.mjs';
import { nightMoveStop } from '../src/night-cover.mjs';
import { kitHabitEnabled } from '../src/kit-habit.mjs';
import { instinctsEnabled } from '../src/reflexes.mjs';
import { experienceSettings } from '../src/experience-store.mjs';

const ROOT = new URL('../../', import.meta.url);
const source = (path) => readFileSync(new URL(path, ROOT), 'utf8');
// Values a launcher or a person might type, with the spellings the readers treat differently.
const VALUES = [undefined, '', 'on', 'ON', ' on ', 'On', 'off', 'OFF', ' off ', 'true', 'TRUE', ' true ', 'false', 'FALSE', ' false ', '1', '0',
	'yes', 'instincts', 'a, instincts', 'instincts,b', 'Instincts', ' instincts ', 'lessons'];

test('every entry has a side, status, parser, reason and reader, and names are unique', () => {
	assert.equal(new Set(SWITCHES.map((item) => item.name)).size, SWITCHES.length);
	for (const item of SWITCHES) {
		assert.ok(SIDES.includes(item.side), item.name);
		assert.ok(STATUSES.includes(item.status), item.name);
		assert.ok(item.reason.length > 10 && item.readers.length > 0, item.name);
		assert.equal(item.parser.unset, item.default, `${item.name}: unset parses to the default`);
		if (item.env) assert.match(item.env, /^MINEAGEN_[A-Z0-9_]+$/);
		// Server switch names are the property without its prefix, so a -D flag and a result line read alike.
		if (item.property) assert.equal(item.property, `mineagen.${item.name}`);
		assert.equal(switchEntry(item.name), item);
	}
	// A status of default-on means the default is on, and the reverse.
	for (const item of SWITCHES.filter((entry) => entry.status === 'default-on')) assert.equal(item.default, true, item.name);
	for (const item of SWITCHES.filter((entry) => entry.status === 'default-off')) assert.equal(item.default, false, item.name);
});

// Plan v2 rule for rules: a new rule ships labelled temporary, with a retire test and a date, checked here. Main goes red
// the day after a retire date until the rule is retired, made permanent, or given a later date with its reason.
test('no temporary switch is past its retire date', () => {
	const overdue = overdueTemporarySwitches();
	assert.deepEqual(overdue.map((item) => `${item.name}: retire by ${item.temporary.retireBy} (SGT) after ${item.temporary.retireTest}`), [],
		'run each retire test, then remove the switch and its readers, make it permanent (drop temporary, put the result in reason), or move retireBy with the reason in retireTest');
});

test('a temporary label needs a real retire date and a named retire test', () => {
	const ok = { retireBy: '2026-12-24', retireTest: 'decision test on the T set: 80%+ acceptable, then 12 games no worse in deaths' };
	assert.deepEqual(checkTemporary('a', ok), ok);
	assert.equal(checkTemporary('a', undefined), null);
	assert.throws(() => checkTemporary('a', { ...ok, retireBy: '2026-02-30' }), /real date/);
	assert.throws(() => checkTemporary('a', { ...ok, retireBy: '24 Dec' }), /real date/);
	assert.throws(() => checkTemporary('a', { ...ok, retireTest: 'later' }), /retireTest/);
	assert.throws(() => checkTemporary('a', { ...ok, owner: 'b2' }), /only retireBy and retireTest/);
	for (const item of SWITCHES) if (item.temporary !== null) assert.deepEqual(checkTemporary(item.name, item.temporary), item.temporary, item.name);
	// Retire dates are SGT dates: 4pm UTC is already the next day in Singapore.
	assert.equal(sgtDate(Date.UTC(2026, 11, 23, 16)), '2026-12-24');
	const rows = [{ name: 'old', temporary: { retireBy: '2026-12-23' } }, { name: 'due', temporary: { retireBy: '2026-12-24' } }, { name: 'kept', temporary: null }];
	assert.deepEqual(overdueTemporarySwitches('2026-12-24', rows).map((item) => item.name), ['old']);
});

test('flag parsers copy exact, trimmed and any-case comparisons', () => {
	const exactOn = flag({ token: 'on', means: 'on' });
	assert.deepEqual(['on', 'ON', ' on ', 'off', ''].map((value) => exactOn.parse(value)), [true, false, false, false, false]);
	const wordOn = flag({ token: 'on', means: 'on', trim: true, anyCase: true });
	assert.deepEqual(['on', 'ON', ' on ', 'off', 'true'].map((value) => wordOn.parse(value)), [true, true, true, false, false]);
	const exactNotFalse = flag({ token: 'false', means: 'off' });
	assert.deepEqual(['false', 'FALSE', ' false', 'true', ''].map((value) => exactNotFalse.parse(value)), [false, true, true, true, true]);
	const getBoolean = flag({ token: 'true', means: 'on', anyCase: true });
	assert.deepEqual(['true', 'TRUE', ' true', '1'].map((value) => getBoolean.parse(value)), [true, true, false, false]);
	assert.equal(exactOn.id, 'on-if:on');
	assert.equal(wordOn.id, 'on-if:on/trim/any-case');
	assert.equal(exactNotFalse.unset, true);
	assert.throws(() => flag({ token: 'x', means: 'maybe' }), TypeError);
	const has = listHas('instincts');
	assert.deepEqual(['instincts', 'a, instincts ', 'Instincts', 'instinctsx', ''].map((value) => has.parse(value)), [true, true, false, false, false]);
});

test('enum, integer, number and list parsers validate', () => {
	const mode = oneOf(['off', 'lessons'], 'off');
	assert.equal(mode.parse(' LESSONS '), 'lessons');
	assert.equal(mode.parse('  '), 'off');
	assert.throws(() => mode.parse('on'), SwitchValueError);
	const whole = integer({ min: 1, max: 10, fallback: 5 });
	assert.equal(whole.parse(' 7 '), 7);
	for (const bad of ['0', '11', '1.5', '', 'seven', '1e2']) assert.throws(() => whole.parse(bad), SwitchValueError, bad);
	const ratio = number({ min: 0, max: 1, fallback: 0.5 });
	assert.equal(ratio.parse('0.25'), 0.25);
	for (const bad of ['', '2', 'NaN', 'Infinity', '-0.1']) assert.throws(() => ratio.parse(bad), SwitchValueError, bad);
	assert.deepEqual(list().parse(' a, ,b ,'), ['a', 'b']);
	assert.deepEqual(list().unset, []);
});

// The coordinator readers as they read before they moved onto the registry, copied here so the move is checked against
// them: each reader now calls getSwitch and must answer exactly as its old expression did.
const OLD_READERS = {
	'obtain.costs': (env) => env.MINEAGEN_OBTAIN_COSTS !== 'off',
	'kit.habit': (env) => String(env?.MINEAGEN_KIT_HABIT ?? '').trim().toLowerCase() !== 'off',
	'night.cover': (env) => String(env?.MINEAGEN_NIGHT_COVER ?? '').trim().toLowerCase() !== 'off',
	// On by default since the default flip; set, it reads as before (a comma list holding `instincts`).
	'instincts': (env) => env?.MINEAGEN_INSTINCTS == null || String(env.MINEAGEN_INSTINCTS).split(',').map((word) => word.trim()).includes('instincts'),
	'experience.frozen': (env) => env.MINEAGEN_EXPERIENCE_FROZEN === '1',
};
const ENV_OF = Object.fromEntries(SWITCHES.filter((item) => item.env).map((item) => [item.name, item.env]));

// Night cover off returns null before anything else; the probe is an unarmoured climb out from under cover at dusk, which
// cover refuses (night-cover.test.mjs) and off lets through.
const NIGHT = { world: { dimension: 'minecraft:overworld', dayTime: 11_500 }, player: { x: 0.5, y: 30, z: 0.5, yaw: 0, health: 20, armor: 0, skyOpen: false } };

test('every coordinator reader answers as its old expression did, through the registry', () => {
	for (const value of VALUES) {
		for (const [name, old] of Object.entries(OLD_READERS)) {
			const env = value === undefined ? {} : { [ENV_OF[name]]: value };
			assert.equal(getSwitch(name, env).value, old(env), `${name} ${JSON.stringify(value)}`);
		}
		const env = value === undefined ? {} : { MINEAGEN_KIT_HABIT: value, MINEAGEN_INSTINCTS: value };
		assert.equal(kitHabitEnabled(env), OLD_READERS['kit.habit'](env), `kit habit ${JSON.stringify(value)}`);
		assert.equal(instinctsEnabled(env), OLD_READERS.instincts(env), `instincts ${JSON.stringify(value)}`);
		const cover = value === undefined ? {} : { MINEAGEN_NIGHT_COVER: value };
		const offStops = OLD_READERS['night.cover'](cover) ? 'not null' : null;
		assert.equal(nightMoveStop(NIGHT, 'dig_to', { pattern: 'stairs_up', y: 54 }, { environment: cover }) === null ? null : 'not null', offStops, `night cover ${JSON.stringify(value)}`);
		const frozen = { MINEAGEN_EXPERIENCE: 'lessons', MINEAGEN_EXPERIENCE_DIR: tmpdir(), ...(value === undefined ? {} : { MINEAGEN_EXPERIENCE_FROZEN: value }) };
		assert.equal(experienceSettings(frozen).frozen, OLD_READERS['experience.frozen'](frozen), `frozen ${JSON.stringify(value)}`);
	}
	// A null value is unset, as the old `?? ''` read it.
	for (const name of ['kit.habit', 'night.cover', 'instincts']) {
		assert.equal(getSwitch(name, { [ENV_OF[name]]: null }).value, OLD_READERS[name]({ [ENV_OF[name]]: null }), `${name} null`);
	}
	// experienceSettings: off is null, lessons needs a folder outside the checkout, an unknown mode refuses to start with
	// the same message as before.
	for (const value of [undefined, '', ' off ', 'OFF', 'lessons', ' Lessons ']) {
		const env = { MINEAGEN_EXPERIENCE_DIR: tmpdir(), ...(value === undefined ? {} : { MINEAGEN_EXPERIENCE: value }) };
		const settings = experienceSettings(env);
		const old = (env.MINEAGEN_EXPERIENCE ?? 'off').trim().toLowerCase() || 'off';
		assert.equal(settings === null ? 'off' : settings.mode, old, JSON.stringify(value));
	}
	for (const value of ['on', 'true', 'lesson']) {
		assert.throws(() => experienceSettings({ MINEAGEN_EXPERIENCE: value, MINEAGEN_EXPERIENCE_DIR: tmpdir() }), (error) => error instanceof TypeError && error.message === 'MINEAGEN_EXPERIENCE must be one of off, lessons');
		assert.throws(() => getSwitch('experience', { MINEAGEN_EXPERIENCE: value }), SwitchValueError);
	}
});

// Each reader reads through the registry (no file parses its switch itself any more), at the time it read before.
const READS = [
	['turns.paceEmpty', 'coordinator/src/dynamic-main.mjs', "getSwitch('turns.paceEmpty', coordinatorEnvironment)"],
	['find.dryStart', 'coordinator/src/find-search.mjs', "getSwitch('find.dryStart', environment)"],
	['find.dryFlood', 'coordinator/src/find-search.mjs', "getSwitch('find.dryFlood', environment)"],
	['find.portalSkipFailed', 'coordinator/src/find-portal-room.mjs', "getSwitch('find.portalSkipFailed', environment)"],
	['find.eyeLongLegs', 'coordinator/src/find-eyes.mjs', "getSwitch('find.eyeLongLegs', environment)"],
	['route.eyesHold', 'coordinator/src/skill-fits.mjs', "getSwitch('route.eyesHold')"],
	['route.eyesHold', 'coordinator/src/live-task-view.mjs', "getSwitch('route.eyesHold')"],
	['obtain.costs', 'coordinator/src/obtain-runner.mjs', "const OBTAIN_COSTS = getSwitch('obtain.costs').value;"],
	['obtain.fillLegs', 'coordinator/src/obtain-runner.mjs', "const FILL_LEGS = getSwitch('obtain.fillLegs').value;"],
	['obtain.cleanupGoOn', 'coordinator/src/obtain-runner.mjs', "getSwitch('obtain.cleanupGoOn', process.env)"],
	['obtain.fillEdge', 'coordinator/src/obtain-runner.mjs', "const FILL_EDGE = getSwitch('obtain.fillEdge').value;"],
	['route.forestPearls', 'coordinator/src/skill-fits.mjs', "getSwitch('route.forestPearls').value"],
	['retreat.finishFirst', 'coordinator/src/retreat-recovery.mjs', "getSwitch('retreat.finishFirst').value"],
	['fortress.focus', 'coordinator/src/fortress-focus.mjs', "getSwitch('fortress.focus').value"],
	['kit.habit', 'coordinator/src/kit-habit.mjs', "getSwitch('kit.habit', environment)"],
	['kit.netherEntry', 'coordinator/src/kit-habit.mjs', "getSwitch('kit.netherEntry', environment)"],
	['fight.blazeSurvival', 'coordinator/src/skill-fits.mjs', "getSwitch('fight.blazeSurvival', environment)"],
	['night.cover', 'coordinator/src/night-cover.mjs', "getSwitch('night.cover', environment)"],
	['experience', 'coordinator/src/experience-store.mjs', "getSwitch('experience', environment)"],
	['experience.frozen', 'coordinator/src/experience-store.mjs', "getSwitch('experience.frozen', environment)"],
	['instincts', 'coordinator/src/reflexes.mjs', "getSwitch('instincts', environment)"],
	['end.highDescent', 'coordinator/src/dragon-fight-facts.mjs', "getSwitch('end.highDescent', environment)"],
	['stock.foodFloor', 'coordinator/src/skill-fits.mjs', "getSwitch('stock.foodFloor', environment)"],
	['stock.foodFloor', 'coordinator/src/obtain-runner.mjs', "getSwitch('stock.foodFloor').value"],
	['stock.portalGate', 'coordinator/src/system1/habits.mjs', "getSwitch('stock.portalGate', this.#environment).value"],
	['stock.descentGate', 'coordinator/src/system1/habits.mjs', "getSwitch('stock.descentGate', this.#environment).value"],
	['stock.descentDayOnly', 'coordinator/src/system1/habits.mjs', "getSwitch('stock.descentDayOnly').value"],
	['end.bucketHotbar', 'coordinator/src/system1/habits.mjs', "getSwitch('end.bucketHotbar').value"],
	['end.crystalGone', 'coordinator/src/dragon-fight-facts.mjs', "getSwitch('end.crystalGone', environment)"],
	['end.closeWait', 'coordinator/src/dragon-fight-facts.mjs', "getSwitch('end.closeWait', environment)"],
	['route.pearlPlan', 'coordinator/src/need-sources.mjs', "getSwitch('route.pearlPlan', environment)"],
	['instincts', 'src/main/java/dev/agaminggod/mineagen/server/runtime/reflex/Instincts.java', 'Switches.get("instincts")'],
	['travel.shallowShore', 'src/main/java/dev/agaminggod/mineagen/server/runtime/controller/ServerTravelController.java', 'Switches.get("travel.shallowShore")'],
	['travel.skipBuried', 'src/main/java/dev/agaminggod/mineagen/server/runtime/controller/ServerRetraceController.java', 'Switches.get("travel.skipBuried")'],
	['travel.gazeGuard', 'src/main/java/dev/agaminggod/mineagen/server/runtime/controller/ServerTravelController.java', 'static final boolean GAZE_GUARD = dev.agaminggod.mineagen.server.Switches.get("travel.gazeGuard");'],
	['travel.endermanFight', 'src/main/java/dev/agaminggod/mineagen/server/runtime/controller/ServerTravelController.java', 'static final boolean ENDERMAN_FIGHT = dev.agaminggod.mineagen.server.Switches.get("travel.endermanFight");'],
	['fight.chargeGuard', 'src/main/java/dev/agaminggod/mineagen/server/runtime/controller/ServerFightUntilController.java', 'static final boolean CHARGE_GUARD = dev.agaminggod.mineagen.server.Switches.get("fight.chargeGuard");'],
	['fight.recover', 'src/main/java/dev/agaminggod/mineagen/server/runtime/controller/ServerFightUntilController.java', 'static final boolean RECOVER = dev.agaminggod.mineagen.server.Switches.get("fight.recover");'],
	['fight.blazeSurvival', 'src/main/java/dev/agaminggod/mineagen/server/runtime/controller/ServerFightUntilController.java', 'Switches.get("fight.blazeSurvival")'],
	['dig.floorLavaGuard', 'src/main/java/dev/agaminggod/mineagen/server/runtime/ServerActionExecutor.java', 'static boolean FLOOR_LAVA_GUARD = dev.agaminggod.mineagen.server.Switches.get("dig.floorLavaGuard");'],
	['reflex.plugInflow', 'src/main/java/dev/agaminggod/mineagen/server/runtime/reflex/ReflexActions.java', 'static boolean PLUG_INFLOW = dev.agaminggod.mineagen.server.Switches.get("reflex.plugInflow");'],
	['fight.spawnerHold', 'src/main/java/dev/agaminggod/mineagen/server/runtime/controller/SpawnerHold.java', 'public static final boolean ENABLED = dev.agaminggod.mineagen.server.Switches.get("fight.spawnerHold");'],
	['fight.spawnerHoldOpen', 'src/main/java/dev/agaminggod/mineagen/server/runtime/controller/SpawnerHold.java', 'public static final boolean OPEN_FIGHT = dev.agaminggod.mineagen.server.Switches.get("fight.spawnerHoldOpen");'],
	['fight.spawnerKillBox', 'src/main/java/dev/agaminggod/mineagen/server/runtime/controller/SpawnerHold.java', 'public static final boolean KILL_BOX = dev.agaminggod.mineagen.server.Switches.get("fight.spawnerKillBox");'],
	['fight.forestHunt', 'src/main/java/dev/agaminggod/mineagen/server/runtime/controller/WarpedForestHunt.java', 'static boolean enabled = dev.agaminggod.mineagen.server.Switches.get("fight.forestHunt");'],
	['fight.shelterStare', 'src/main/java/dev/agaminggod/mineagen/server/runtime/controller/ServerFightUntilController.java', 'static boolean SHELTER_STARE = dev.agaminggod.mineagen.server.Switches.get("fight.shelterStare");'],
	['fight.huntHop', 'src/main/java/dev/agaminggod/mineagen/server/runtime/controller/ServerFightUntilController.java', 'static boolean HUNT_HOP = dev.agaminggod.mineagen.server.Switches.get("fight.huntHop");'],
	['fight.huntHopWide', 'src/main/java/dev/agaminggod/mineagen/server/runtime/controller/ServerFightUntilController.java', 'static boolean HUNT_HOP_WIDE = dev.agaminggod.mineagen.server.Switches.get("fight.huntHopWide");'],
	['fight.huntHopSound', 'src/main/java/dev/agaminggod/mineagen/server/runtime/controller/ServerFightUntilController.java', 'static boolean HUNT_HOP_SOUND = dev.agaminggod.mineagen.server.Switches.get("fight.huntHopSound");'],
	['fight.hopShelterReturn', 'src/main/java/dev/agaminggod/mineagen/server/runtime/controller/ServerFightUntilController.java', 'static boolean HOP_SHELTER_RETURN = dev.agaminggod.mineagen.server.Switches.get("fight.hopShelterReturn");'],
	['fight.hopFirmSite', 'src/main/java/dev/agaminggod/mineagen/server/runtime/controller/ServerFightUntilController.java', 'static boolean HOP_FIRM_SITE = dev.agaminggod.mineagen.server.Switches.get("fight.hopFirmSite");'],
	['fight.fullIds', 'src/main/java/dev/agaminggod/mineagen/server/runtime/controller/ServerFightUntilController.java', 'Switches.get("fight.fullIds")'],
	['fight.skipUnreachable', 'src/main/java/dev/agaminggod/mineagen/server/runtime/controller/UnreachableTargets.java', 'Switches.get("fight.skipUnreachable")'],
	['killPosition', 'src/main/java/dev/agaminggod/mineagen/server/perception/KillSighting.java', 'Switches.get("killPosition")'],
	['watch', 'src/main/java/dev/agaminggod/mineagen/server/watch/Watcher.java', 'Switches.get("watch")'],
	['fight.holdBailRetreat', 'src/main/java/dev/agaminggod/mineagen/server/runtime/controller/CombatBailout.java', 'Switches.get("fight.holdBailRetreat")'],
	['rest.softGround', 'src/main/java/dev/agaminggod/mineagen/server/runtime/controller/ServerRestController.java', 'Switches.get("rest.softGround")'],
	['creeper.guard', 'src/main/java/dev/agaminggod/mineagen/server/runtime/reflex/ReflexActions.java', 'Switches.get("creeper.guard")'],
	['reflex.holdRun', 'src/main/java/dev/agaminggod/mineagen/server/runtime/reflex/ReflexEngine.java', 'Switches.get("reflex.holdRun")'],
	['reflex.eatThrough', 'src/main/java/dev/agaminggod/mineagen/server/runtime/reflex/ReflexScheduler.java', 'Switches.get("reflex.eatThrough")'],
	['reflex.throwRoom', 'src/main/java/dev/agaminggod/mineagen/server/runtime/reflex/ReflexActions.java', 'Switches.get("reflex.throwRoom")'],
	['dig.landingCheck', 'src/main/java/dev/agaminggod/mineagen/server/runtime/ServerActionExecutor.java', 'Switches.get("dig.landingCheck")'],
	['reflex.retreatShield', 'src/main/java/dev/agaminggod/mineagen/server/runtime/reflex/ReflexActions.java', 'Switches.get("reflex.retreatShield")'],
	['travel.directPillar', 'src/main/java/dev/agaminggod/mineagen/server/runtime/controller/ServerTravelController.java', 'Switches.get("travel.directPillar")'],
	['pickup.rodStep', 'src/main/java/dev/agaminggod/mineagen/server/runtime/controller/ServerItemPickupController.java', 'Switches.get("pickup.rodStep")'],
	['kit.rekit', 'coordinator/src/kit-habit.mjs', "getSwitch('kit.rekit', environment)"],
	['kit.ironTripArmour', 'coordinator/src/kit-habit.mjs', "getSwitch('kit.ironTripArmour', environment)"],
	['kit.tripOverrule', 'coordinator/src/kit-habit.mjs', "getSwitch('kit.tripOverrule', environment)"],
	['portal.readyCrossing', 'coordinator/src/portal-readiness.mjs', "getSwitch('portal.readyCrossing', environment)"],
	['portal.door', 'coordinator/src/skill-fits.mjs', "getSwitch('portal.door', environment)"],
	['prep.rulesOff', 'coordinator/src/minecraft-agent-workspace.mjs', "getSwitch('prep.rulesOff', environment)"],
	['reflex.unarmouredFloor', 'coordinator/src/reflexes.mjs', "getSwitch('reflex.unarmouredFloor')"],
	['end.strikeRearm', 'src/main/java/dev/agaminggod/mineagen/server/runtime/reflex/ReflexScheduler.java', 'Switches.get("end.strikeRearm")'],
	['reflex.defaultRearm', 'src/main/java/dev/agaminggod/mineagen/server/runtime/reflex/ReflexScheduler.java', 'Switches.get("reflex.defaultRearm")'],
	['kit.habit', 'scripts/quality/test-iron-kit-live.mjs', "getSwitch('kit.habit')"],
	['night.cover', 'scripts/quality/test-obtain-live.mjs', "getSwitch('night.cover')"],
	['respawn.restFirst', 'coordinator/src/night-cover.mjs', "getSwitch('respawn.restFirst', environment)"],
	['clock.thinkFreeze', 'coordinator/src/think-freeze.mjs', "getSwitch('clock.thinkFreeze', environment)"],
	['perception.spawnerPlatform', 'src/main/java/dev/agaminggod/mineagen/server/perception/FarSight.java', 'Switches.get("perception.spawnerPlatform")'],
	['travel.retraceFightThrough', 'coordinator/src/schema.mjs', "getSwitch('travel.retraceFightThrough')"],
	['travel.retraceFightThrough', 'src/main/java/dev/agaminggod/mineagen/protocol/ProtocolCodec.java', 'Switches.get("travel.retraceFightThrough")'],
	['travel.retraceFightThrough', 'src/main/java/dev/agaminggod/mineagen/server/runtime/ServerActionExecutor.java', 'Switches.get("travel.retraceFightThrough")'],
	['travel.cutBamboo', 'src/main/java/dev/agaminggod/mineagen/server/runtime/controller/ServerTravelController.java', 'Switches.get("travel.cutBamboo")'],
	['travel.handPassage', 'src/main/java/dev/agaminggod/mineagen/server/runtime/controller/ServerTravelController.java', 'Switches.get("travel.handPassage")'],
	['search.heardLava', 'src/main/java/dev/agaminggod/mineagen/server/runtime/controller/ServerDigController.java', 'Switches.get("search.heardLava")'],
	['dig.heardLavaOpen', 'src/main/java/dev/agaminggod/mineagen/server/runtime/controller/ServerDigController.java', 'Switches.get("dig.heardLavaOpen")'],
	['pool.sharedMemory', 'src/main/java/dev/agaminggod/mineagen/server/perception/PoolMemory.java', 'Switches.get("pool.sharedMemory")'],
	['reflex.lavaCutStep', 'src/main/java/dev/agaminggod/mineagen/server/runtime/reflex/ReflexActions.java', 'Switches.get("reflex.lavaCutStep")'],
	['body.junkRoom', 'src/main/java/dev/agaminggod/mineagen/server/runtime/controller/KillDropCollector.java', 'Switches.get("body.junkRoom")'],
	['orders.clockFollowsGame', 'coordinator/src/dynamic-main.mjs', "getSwitch('orders.clockFollowsGame', coordinatorEnvironment)"],
	['orders.concurrentPlan', 'coordinator/src/native-tool-runtime.mjs', "getSwitch('orders.concurrentPlan', this.#environment)"],
	['orders.newerTakesOver', 'coordinator/src/native-tool-runtime.mjs', "getSwitch('orders.newerTakesOver')"],
	['reflex.respawnRearm', 'coordinator/src/native-tool-runtime.mjs', "getSwitch('reflex.respawnRearm')"],
	['reflex.airLastBreath', 'coordinator/src/reflexes.mjs', "getSwitch('reflex.airLastBreath')"],
	['reflex.airCeiling', 'src/main/java/dev/agaminggod/mineagen/server/runtime/reflex/ReflexActions.java', 'Switches.get("reflex.airCeiling")'],
	['results.keepBody', 'coordinator/src/native-minecraft-tools.mjs', "getSwitch('results.keepBody')"],
	['find.swimDrop', 'coordinator/src/find-eyes.mjs', "getSwitch('find.swimDrop', environment)"],
	['find.unseenHeading', 'coordinator/src/find-eyes.mjs', "getSwitch('find.unseenHeading', environment)"],
	['wake.respawnLead', 'coordinator/src/observation-facts.mjs', "getSwitch('wake.respawnLead', process.env)"],
	['codex.longExecYield', 'coordinator/src/dynamic-main.mjs', "getSwitch('codex.longExecYield', coordinatorEnvironment)"],
	['orders.ledger', 'coordinator/src/order-ledger.mjs', "getSwitch('orders.ledger').value"],
	['skills.backgroundJobs', 'coordinator/src/skill-jobs.mjs', "getSwitch('skills.backgroundJobs').value"],
	['skills.modelOwnsJobStops', 'coordinator/src/skill-jobs.mjs', "getSwitch('skills.modelOwnsJobStops').value"],
	['skills.orderKeepsOre', 'coordinator/src/order-stops.mjs', "getSwitch('skills.orderKeepsOre').value"],
	['skills.orderKeepsDip', 'coordinator/src/order-stops.mjs', "getSwitch('skills.orderKeepsDip').value"],
	['memory.frameCells', 'coordinator/src/plan-checks.mjs', "getSwitch('memory.frameCells', environment).value"],
	['memory.frameCells', 'coordinator/src/need-sources.mjs', "getSwitch('memory.frameCells', environment).value"],
	['travel.digNearBelow', 'src/main/java/dev/agaminggod/mineagen/server/runtime/controller/ServerTravelController.java', 'Switches.get("travel.digNearBelow")'],
	['travel.wayOn', 'src/main/java/dev/agaminggod/mineagen/server/runtime/controller/ServerTravelController.java', 'Switches.get("travel.wayOn")'],
	['travel.overtime', 'src/main/java/dev/agaminggod/mineagen/server/runtime/controller/ServerTravelController.java', 'Switches.get("travel.overtime")'],
	['build.castInstead', 'src/main/java/dev/agaminggod/mineagen/server/runtime/controller/ServerBuildController.java', 'Switches.get("build.castInstead")'],
	['build.castInstead', 'src/main/java/dev/agaminggod/mineagen/server/runtime/ServerActionExecutor.java', 'Switches.get("build.castInstead")'],
	['travel.toolBeforeOre', 'src/main/java/dev/agaminggod/mineagen/server/runtime/controller/ServerTravelController.java', 'Switches.get("travel.toolBeforeOre")'],
	['frame.clearLine', 'src/main/java/dev/agaminggod/mineagen/server/runtime/controller/ClearLine.java', 'Switches.get("frame.clearLine")'],
	['goal.startBeforePlan', 'coordinator/src/dynamic-main.mjs', "getSwitch('goal.startBeforePlan', coordinatorEnvironment).value"],
	['fight.ownShelter', 'src/main/java/dev/agaminggod/mineagen/server/runtime/controller/ServerSpawnerHoldController.java', 'Switches.get("fight.ownShelter")'],	['dig.leaveWater', 'src/main/java/dev/agaminggod/mineagen/server/runtime/controller/DigWaterExit.java', 'Switches.get("dig.leaveWater")'],
	['dig.roundWater', 'src/main/java/dev/agaminggod/mineagen/server/runtime/controller/DigRoundWater.java', 'Switches.get("dig.roundWater")'],
	['dig.layFloor', 'src/main/java/dev/agaminggod/mineagen/server/runtime/controller/DigLayFloor.java', 'Switches.get("dig.layFloor")'],
	['dig.roundOre', 'src/main/java/dev/agaminggod/mineagen/server/runtime/controller/DigRoundOre.java', 'Switches.get("dig.roundOre")'],
	['body.carryOnTool', 'src/main/java/dev/agaminggod/mineagen/server/runtime/ServerActionExecutor.java', 'Switches.get("body.carryOnTool")'],
	['body.carryOnMob', 'src/main/java/dev/agaminggod/mineagen/server/runtime/ServerActionExecutor.java', 'Switches.get("body.carryOnMob")'],
	['players.followGive', 'coordinator/src/player-orders.mjs', "getSwitch('players.followGive').value"],
	['players.followGive', 'src/main/java/dev/agaminggod/mineagen/server/runtime/ServerActionExecutor.java', 'Switches.get("players.followGive")'],
	['work.clear', 'coordinator/src/clear-orders.mjs', "getSwitch('work.clear').value"],
	['work.clear', 'src/main/java/dev/agaminggod/mineagen/server/runtime/ServerActionExecutor.java', 'Switches.get("work.clear")'],
	['players.guard', 'coordinator/src/guard-orders.mjs', "getSwitch('players.guard').value"],
	['players.guard', 'src/main/java/dev/agaminggod/mineagen/server/runtime/ServerActionExecutor.java', 'Switches.get("players.guard")'],
	['players.fetchThings', 'coordinator/src/fetch-orders.mjs', "getSwitch('players.fetchThings').value"],
	['players.fetchThings', 'src/main/java/dev/agaminggod/mineagen/server/runtime/ServerActionExecutor.java', 'Switches.get("players.fetchThings")'],
	['work.light', 'coordinator/src/light-orders.mjs', "getSwitch('work.light').value"],
	['work.light', 'src/main/java/dev/agaminggod/mineagen/server/runtime/ServerActionExecutor.java', 'Switches.get("work.light")'],
	['body.fasterHands', 'src/main/java/dev/agaminggod/mineagen/server/runtime/input/HeldDigKey.java', 'Switches.get("body.fasterHands")'],
	['travel.tunnelPace', 'src/main/java/dev/agaminggod/mineagen/server/runtime/controller/TunnelPace.java', 'Switches.get("travel.tunnelPace")'],
	['body.digPauseKept', 'src/main/java/dev/agaminggod/mineagen/server/runtime/input/DigPause.java', 'Switches.get("body.digPauseKept")'],
	['dig.stepPace', 'src/main/java/dev/agaminggod/mineagen/server/runtime/controller/DigPace.java', 'Switches.get("dig.stepPace")'],
	['dig.longTime', 'src/main/java/dev/agaminggod/mineagen/server/runtime/controller/DigOvertime.java', 'Switches.get("dig.longTime")'],
	['dig.longTime', 'coordinator/src/dynamic-main.mjs', "getSwitch('dig.longTime', coordinatorEnvironment)"],
	['body.passMob', 'src/main/java/dev/agaminggod/mineagen/server/runtime/controller/TravelStops.java', 'Switches.get("body.passMob")'],
	['body.loneMob', 'src/main/java/dev/agaminggod/mineagen/server/runtime/ServerActionExecutor.java', 'Switches.get("body.loneMob")'],
	['body.loneMob', 'src/main/java/dev/agaminggod/mineagen/server/runtime/controller/TravelStops.java', 'Switches.get("body.loneMob")'],
	['body.timeBack', 'src/main/java/dev/agaminggod/mineagen/server/runtime/controller/TimeBack.java', 'Switches.get("body.timeBack")'],
	['body.timeBack', 'coordinator/src/dynamic-main.mjs', "getSwitch('body.timeBack', coordinatorEnvironment)"],
	['reflex.airFirst', 'src/main/java/dev/agaminggod/mineagen/server/runtime/reflex/AirFirst.java', 'Switches.get("reflex.airFirst")'],
	['fight.bagSword', 'src/main/java/dev/agaminggod/mineagen/server/runtime/controller/HotbarWeapons.java', 'Switches.get("fight.bagSword")'],
	['orders.clearWording', 'coordinator/src/clear-wording-repairs.mjs', "getSwitch('orders.clearWording').value"],
	['players.spareMates', 'src/main/java/dev/agaminggod/mineagen/server/runtime/input/SpareMates.java', 'Switches.get("players.spareMates")'],
	['travel.lowRoofSwim', 'src/main/java/dev/agaminggod/mineagen/server/runtime/controller/LowRoofSwim.java', 'Switches.get("travel.lowRoofSwim")'],
	['food.anyMeat', 'coordinator/src/meal-rule.mjs', "getSwitch('food.anyMeat', environment)"],
	['portal.bagReady', 'coordinator/src/portal-bag.mjs', "getSwitch('portal.bagReady', environment)"],
	['chat.hearsName', 'src/main/java/dev/agaminggod/mineagen/server/conversation/HeardName.java', 'Switches.get("chat.hearsName")'],
	['chat.sideJobs', 'coordinator/src/chat-lines.mjs', "getSwitch('chat.sideJobs', environment).value"],
	['chat.sideJobs', 'src/main/java/dev/agaminggod/mineagen/server/conversation/ServerAgentConversationRouter.java', 'Switches.get("chat.sideJobs")'],
	['chat.sideJobs', 'src/main/java/dev/agaminggod/mineagen/server/bridge/ModelTaskRequestHandler.java', 'Switches.get("chat.sideJobs")'],
	['find.skipClimb', 'coordinator/src/find-search.mjs', "getSwitch('find.skipClimb', environment)"],
	['travel.boat', 'src/main/java/dev/agaminggod/mineagen/server/runtime/controller/ServerTravelController.java', 'Switches.get("travel.boat")'],
	['dig.throughWater', 'src/main/java/dev/agaminggod/mineagen/server/runtime/controller/WaterCrossing.java', 'Switches.get("dig.throughWater")'],
];

test('every reader reads its switch through the registry, and no switch variable is parsed anywhere else', () => {
	for (const [name, path, expression] of READS) {
		assert.ok(switchEntry(name), name);
		assert.ok(source(path).includes(expression), `${path} should read ${name} as \`${expression}\``);
	}
	assert.deepEqual(SWITCHES.map((item) => item.name).filter((name) => !READS.some(([read]) => read === name)), [], 'every switch has a reader');
	// No other source names a switch's variable or property in a read (the registry and its tests aside).
	const names = SWITCHES.flatMap((item) => [item.env, item.property].filter(Boolean));
	const reads = /(?:process\.env|environment\??|env)\??\.?\[?['"]?(MINEAGEN_[A-Z_]+)|System\.(?:getenv|getProperty)\("([^"]+)"|Boolean\.getBoolean\("([^"]+)"/g;
	for (const path of new Set(READS.map(([, file]) => file))) {
		for (const match of source(path).matchAll(reads)) {
			const found = match[1] ?? match[2] ?? match[3];
			assert.ok(!names.includes(found), `${path} still reads ${found} itself`);
		}
	}
	// What the server parsers mean, through the registry.
	const cases = {
		'reflex.airCeiling': { env: 'MINEAGEN_REFLEX_AIR_CEILING', property: 'mineagen.reflex.airCeiling', table: [[undefined, true], ['off', false], [' ON ', true], ['true', false]],
			properties: [[undefined, true], ['false', false], ['TRUE', true], [' true', false], ['on', false]] },
		'travel.cutBamboo': { env: 'MINEAGEN_TRAVEL_CUT_BAMBOO', property: 'mineagen.travel.cutBamboo', table: [[undefined, true], ['off', false], [' ON ', true], ['true', false]],
			properties: [[undefined, true], ['false', false], ['TRUE', true], [' true', false], ['on', false]] },
		'travel.handPassage': { env: 'MINEAGEN_TRAVEL_HAND_PASSAGE', property: 'mineagen.travel.handPassage', table: [[undefined, true], ['off', false], [' ON ', true], ['true', false]],
			properties: [[undefined, true], ['false', false], ['TRUE', true], [' true', false], ['on', false]] },
		'search.heardLava': { env: 'MINEAGEN_SEARCH_HEARD_LAVA', property: 'mineagen.search.heardLava', table: [[undefined, true], [' FALSE ', false], ['off', true]],
			properties: [[undefined, true], ['false', false], ['FALSE', true]] },
		'dig.heardLavaOpen': { env: 'MINEAGEN_DIG_HEARD_LAVA_OPEN', property: 'mineagen.dig.heardLavaOpen', table: [[undefined, true], [' FALSE ', false], ['off', true]],
			properties: [[undefined, true], ['false', false], ['FALSE', true]] },
		'pool.sharedMemory': { env: 'MINEAGEN_POOL_SHARED_MEMORY', property: 'mineagen.pool.sharedMemory', table: [[undefined, true], ['off', false], [' ON ', true], ['true', false]],
			properties: [[undefined, true], ['false', false], ['TRUE', true], [' true', false], ['on', false]] },
		'reflex.lavaCutStep': { env: 'MINEAGEN_REFLEX_LAVA_CUT_STEP', property: 'mineagen.reflex.lavaCutStep', table: [[undefined, true], [' FALSE ', false], ['off', true]],
			properties: [[undefined, true], ['false', false], ['FALSE', true]] },
		'body.junkRoom': { env: 'MINEAGEN_JUNK_ROOM', property: 'mineagen.body.junkRoom', table: [[undefined, true], ['off', false], [' ON ', true], ['true', false]],
			properties: [[undefined, true], ['false', false], ['TRUE', true], ['on', false]] },
		'travel.shallowShore': { env: 'MINEAGEN_TRAVEL_SHALLOW_SHORE', property: 'mineagen.travel.shallowShore', table: [[undefined, true], [' FALSE ', false], ['off', true]],
			properties: [[undefined, true], ['false', false], ['FALSE', true]] },
		'travel.skipBuried': { property: 'mineagen.travel.skipBuried', properties: [[undefined, true], ['false', false], ['FALSE', true], ['no', true]] },
		'instincts': { env: 'MINEAGEN_INSTINCTS', property: 'mineagen.instincts', table: [[undefined, true], ['instincts', true], ['x, instincts', true], ['Instincts', false], ['off', false], ['', false]],
			properties: [[undefined, true], ['True', true], ['false', false], ['1', false]] },
		'travel.gazeGuard': { property: 'mineagen.travel.gazeGuard', properties: [[undefined, true], ['false', false], ['FALSE', true]] },
		'travel.endermanFight': { property: 'mineagen.travel.endermanFight', properties: [[undefined, true], ['false', false], ['FALSE', true]] },
		'fight.chargeGuard': { property: 'mineagen.fight.chargeGuard', properties: [[undefined, true], ['false', false], ['FALSE', true], ['no', true]] },
		'fight.recover': { property: 'mineagen.fight.recover', properties: [[undefined, true], ['false', false], ['False', true]] },
		'dig.floorLavaGuard': { property: 'mineagen.dig.floorLavaGuard', properties: [[undefined, true], ['false', false], ['FALSE', true]] },
		'reflex.plugInflow': { property: 'mineagen.reflex.plugInflow', properties: [[undefined, true], ['false', false], ['FALSE', true]] },
		'perception.spawnerPlatform': { property: 'mineagen.perception.spawnerPlatform', properties: [[undefined, true], ['false', false], [' false', true]] },
		'fight.spawnerHold': { property: 'mineagen.fight.spawnerHold', properties: [[undefined, true], ['false', false], [' false', true]] },
		'fight.spawnerHoldOpen': { property: 'mineagen.fight.spawnerHoldOpen', properties: [[undefined, true], ['false', false], ['0', true]] },
		'fight.spawnerKillBox': { property: 'mineagen.fight.spawnerKillBox', properties: [[undefined, true], ['false', false], ['0', true]] },
		'fight.forestHunt': { property: 'mineagen.fight.forestHunt', properties: [[undefined, false], ['true', true], ['TRUE', true], [' true', false]] },
		'fight.shelterStare': { property: 'mineagen.fight.shelterStare', properties: [[undefined, false], ['true', true], ['TRUE', true], [' true', false]] },
		'fight.huntHop': { property: 'mineagen.fight.huntHop', properties: [[undefined, false], ['true', true], ['TRUE', true], [' true', false]] },
		'fight.huntHopWide': { property: 'mineagen.fight.huntHopWide', properties: [[undefined, false], ['true', true], ['TRUE', true], [' true', false]] },
		'fight.huntHopSound': { property: 'mineagen.fight.huntHopSound', properties: [[undefined, false], ['true', true], ['TRUE', true], [' true', false]] },
		'fight.hopShelterReturn': { property: 'mineagen.fight.hopShelterReturn', properties: [[undefined, false], ['true', true], ['TRUE', true], [' true', false]] },
		'fight.hopFirmSite': { property: 'mineagen.fight.hopFirmSite', properties: [[undefined, false], ['true', true], ['TRUE', true], [' true', false]] },
		'fight.fullIds': { property: 'mineagen.fight.fullIds', properties: [[undefined, true], ['false', false], ['FALSE', true]] },
		'fight.skipUnreachable': { property: 'mineagen.fight.skipUnreachable', properties: [[undefined, true], ['false', false], ['FALSE', true]] },
		'killPosition': { property: 'mineagen.killPosition', properties: [[undefined, true], ['false', false], [' FALSE ', false], ['no', true]] },
		'watch': { property: 'mineagen.watch', properties: [[undefined, false], ['true', true], [' TRUE ', true], ['1', false]] },
		'end.strikeRearm': { env: 'MINEAGEN_END_STRIKE_REARM', property: 'mineagen.end.strikeRearm', table: [[undefined, true], [' FALSE ', false], ['off', true]],
			properties: [[undefined, true], ['false', false], ['FALSE', true]] },
		'fight.ownShelter': { env: 'MINEAGEN_FIGHT_OWN_SHELTER', property: 'mineagen.fight.ownShelter', table: [[undefined, false], [' ON ', true], ['true', false]],
			properties: [[undefined, false], ['true', true], ['on', false]] },
		'dig.leaveWater': { env: 'MINEAGEN_DIG_LEAVE_WATER', property: 'mineagen.dig.leaveWater', table: [[undefined, false], [' ON ', true], ['true', false]],
			properties: [[undefined, false], ['true', true], ['on', false]] },
		'dig.roundWater': { env: 'MINEAGEN_DIG_ROUND_WATER', property: 'mineagen.dig.roundWater', table: [[undefined, false], [' ON ', true], ['true', false]],
			properties: [[undefined, false], ['true', true], ['on', false]] },
		'dig.layFloor': { env: 'MINEAGEN_DIG_LAY_FLOOR', property: 'mineagen.dig.layFloor', table: [[undefined, false], [' ON ', true], ['true', false]],
			properties: [[undefined, false], ['true', true], ['on', false]] },
		'dig.roundOre': { env: 'MINEAGEN_DIG_ROUND_ORE', property: 'mineagen.dig.roundOre', table: [[undefined, false], [' ON ', true], ['true', false]],
			properties: [[undefined, false], ['true', true], ['on', false]] },
		'body.carryOnTool': { env: 'MINEAGEN_CARRY_ON_TOOL', property: 'mineagen.body.carryOnTool', table: [[undefined, false], [' ON ', true], ['true', false]],
			properties: [[undefined, false], ['true', true], ['on', false]] },
		'body.carryOnMob': { env: 'MINEAGEN_CARRY_ON_MOB', property: 'mineagen.body.carryOnMob', table: [[undefined, false], [' ON ', true], ['true', false]],
			properties: [[undefined, false], ['true', true], ['on', false]] },
		'players.followGive': { env: 'MINEAGEN_PLAYERS_FOLLOW_GIVE', property: 'mineagen.players.followGive', table: [[undefined, false], [' ON ', true], ['true', false]],
			properties: [[undefined, false], ['true', true], ['on', false]] },
		'players.fetchThings': { env: 'MINEAGEN_PLAYERS_FETCH_THINGS', property: 'mineagen.players.fetchThings', table: [[undefined, false], [' ON ', true], ['true', false]],
			properties: [[undefined, false], ['true', true], ['on', false]] },
		'work.light': { env: 'MINEAGEN_WORK_LIGHT', property: 'mineagen.work.light', table: [[undefined, false], [' ON ', true], ['true', false]],
			properties: [[undefined, false], ['true', true], ['on', false]] },
		'players.guard': { env: 'MINEAGEN_PLAYERS_GUARD', property: 'mineagen.players.guard', table: [[undefined, false], [' ON ', true], ['true', false]],
			properties: [[undefined, false], ['true', true], ['on', false]] },
		'work.clear': { env: 'MINEAGEN_WORK_CLEAR', property: 'mineagen.work.clear', table: [[undefined, false], [' ON ', true], ['true', false]],
			properties: [[undefined, false], ['true', true], ['on', false]] },
		'reflex.defaultRearm': { env: 'MINEAGEN_REFLEX_DEFAULT_REARM', property: 'mineagen.reflex.defaultRearm', table: [[undefined, true], [' FALSE ', false], ['off', true]],
			properties: [[undefined, true], ['false', false], ['FALSE', true]] },
		'travel.digNearBelow': { env: 'MINEAGEN_TRAVEL_DIG_NEAR_BELOW', property: 'mineagen.travel.digNearBelow', table: [[undefined, false], [' ON ', true], ['true', false]],
			properties: [[undefined, false], ['TRUE', true], ['on', false]] },
		'travel.wayOn': { env: 'MINEAGEN_TRAVEL_WAY_ON', property: 'mineagen.travel.wayOn', table: [[undefined, false], [' ON ', true], ['true', false]],
			properties: [[undefined, false], ['TRUE', true], ['on', false]] },
		'travel.overtime': { env: 'MINEAGEN_TRAVEL_OVERTIME', property: 'mineagen.travel.overtime', table: [[undefined, false], [' ON ', true], ['true', false]],
			properties: [[undefined, false], ['TRUE', true], ['on', false]] },
		'build.castInstead': { env: 'MINEAGEN_BUILD_CAST_INSTEAD', property: 'mineagen.build.castInstead', table: [[undefined, true], ['off', false], [' ON ', true], ['true', false]],
			properties: [[undefined, true], ['false', false], ['TRUE', true], ['on', false]] },
		'travel.toolBeforeOre': { env: 'MINEAGEN_TRAVEL_TOOL_BEFORE_ORE', property: 'mineagen.travel.toolBeforeOre', table: [[undefined, true], ['off', false], [' ON ', true], ['true', false]],
			properties: [[undefined, true], ['false', false], ['TRUE', true], ['on', false]] },
		'frame.clearLine': { env: 'MINEAGEN_FRAME_CLEAR_LINE', property: 'mineagen.frame.clearLine', table: [[undefined, false], [' ON ', true], ['true', false]],
			properties: [[undefined, false], ['TRUE', true], ['on', false]] },
		'body.fasterHands': { env: 'MINEAGEN_BODY_FASTER_HANDS', property: 'mineagen.body.fasterHands', table: [[undefined, false], [' ON ', true], ['true', false]],
			properties: [[undefined, false], ['true', true], ['on', false]] },
		'travel.tunnelPace': { env: 'MINEAGEN_TRAVEL_TUNNEL_PACE', property: 'mineagen.travel.tunnelPace', table: [[undefined, false], [' ON ', true], ['true', false]],
			properties: [[undefined, false], ['true', true], ['on', false]] },
		'body.digPauseKept': { env: 'MINEAGEN_BODY_DIG_PAUSE_KEPT', property: 'mineagen.body.digPauseKept', table: [[undefined, false], [' ON ', true], ['true', false]],
			properties: [[undefined, false], ['true', true], ['on', false]] },
		'dig.stepPace': { env: 'MINEAGEN_DIG_STEP_PACE', property: 'mineagen.dig.stepPace', table: [[undefined, false], [' ON ', true], ['true', false]],
			properties: [[undefined, false], ['true', true], ['on', false]] },
		'dig.longTime': { env: 'MINEAGEN_DIG_LONG_TIME', property: 'mineagen.dig.longTime', table: [[undefined, false], [' ON ', true], ['true', false]],
			properties: [[undefined, false], ['true', true], ['on', false]] },
		'body.passMob': { env: 'MINEAGEN_PASS_MOB', property: 'mineagen.body.passMob', table: [[undefined, false], [' ON ', true], ['true', false]],
			properties: [[undefined, false], ['true', true], ['on', false]] },
		'body.loneMob': { env: 'MINEAGEN_LONE_MOB', property: 'mineagen.body.loneMob', table: [[undefined, false], [' ON ', true], ['true', false]],
			properties: [[undefined, false], ['true', true], ['on', false]] },
		'body.timeBack': { env: 'MINEAGEN_TIME_BACK', property: 'mineagen.body.timeBack', table: [[undefined, false], [' ON ', true], ['true', false]],
			properties: [[undefined, false], ['true', true], ['on', false]] },
		'reflex.airFirst': { env: 'MINEAGEN_AIR_FIRST', property: 'mineagen.reflex.airFirst', table: [[undefined, false], [' ON ', true], ['true', false]],
			properties: [[undefined, false], ['true', true], ['on', false]] },
		'fight.bagSword': { env: 'MINEAGEN_BAG_SWORD', property: 'mineagen.fight.bagSword', table: [[undefined, false], [' ON ', true], ['true', false]],
			properties: [[undefined, false], ['true', true], ['on', false]] },
		'players.spareMates': { env: 'MINEAGEN_PLAYERS_SPARE_MATES', property: 'mineagen.players.spareMates', table: [[undefined, false], [' ON ', true], ['true', false]],
			properties: [[undefined, false], ['true', true], ['on', false]] },
		'travel.lowRoofSwim': { env: 'MINEAGEN_TRAVEL_LOW_ROOF_SWIM', property: 'mineagen.travel.lowRoofSwim', table: [[undefined, false], [' ON ', true], ['true', false]],
			properties: [[undefined, false], ['TRUE', true], ['on', false]] },
		'chat.hearsName': { env: 'MINEAGEN_CHAT_HEARS_NAME', property: 'mineagen.chat.hearsName', table: [[undefined, false], [' ON ', true], ['true', false]],
			properties: [[undefined, false], ['true', true], ['on', false]] },
		'chat.sideJobs': { env: 'MINEAGEN_CHAT_SIDE_JOBS', property: 'mineagen.chat.sideJobs', table: [[undefined, false], [' ON ', true], ['true', false]],
			properties: [[undefined, false], ['true', true], ['on', false]] },
		'travel.boat': { env: 'MINEAGEN_TRAVEL_BOAT', property: 'mineagen.travel.boat', table: [[undefined, false], [' ON ', true], ['true', false]],
			properties: [[undefined, false], ['TRUE', true], ['on', false]] },
		'dig.throughWater': { env: 'MINEAGEN_DIG_THROUGH_WATER', property: 'mineagen.dig.throughWater', table: [[undefined, false], [' ON ', true], ['true', false]],
			properties: [[undefined, false], ['true', true], ['on', false]] },
	};
	for (const [name, { env, property, table = [], properties = [] }] of Object.entries(cases)) {
		for (const [value, expected] of table) {
			assert.equal(getSwitch(name, value === undefined ? {} : { [env]: value }, { properties: {} }).value, expected, `${name} env ${JSON.stringify(value)}`);
		}
		for (const [value, expected] of properties) {
			assert.equal(getSwitch(name, {}, { properties: value === undefined ? {} : { [property]: value } }).value, expected, `${name} -D ${JSON.stringify(value)}`);
		}
	}
	// The dropped switches stay gone.
	for (const name of ['find.lavaShaft', 'find.lavaStairs', 'find.caveFirst', 'find.heardLava', 'nether.tableRecovery', 'eyes.pickup', 'kit.shieldPlanks', 'end.fallCatch']) assert.equal(switchEntry(name), null);
	assert.equal(switchEntry('fight.cover'), null);
});

test('sources: default, env, property, and unseen when the property cannot be read', () => {
	assert.deepEqual({ ...getSwitch('find.dryStart', {}) }, { value: true, source: 'default' });
	assert.deepEqual({ ...getSwitch('find.dryStart', { MINEAGEN_FIND_DRY_START: 'off' }) }, { value: false, source: 'env' });
	assert.deepEqual({ ...getSwitch('fight.forestHunt', {}) }, { value: false, source: 'unseen' });
	assert.deepEqual({ ...getSwitch('fight.forestHunt', {}, { properties: {} }) }, { value: false, source: 'default' });
	assert.deepEqual({ ...getSwitch('fight.forestHunt', {}, { properties: { 'mineagen.fight.forestHunt': 'true' } }) }, { value: true, source: 'property' });
	// Two sources: a true env value settles it even when the property is unseen; otherwise either can turn it on.
	assert.deepEqual({ ...getSwitch('instincts', { MINEAGEN_INSTINCTS: 'instincts' }) }, { value: true, source: 'env' });
	assert.deepEqual({ ...getSwitch('instincts', {}) }, { value: true, source: 'unseen' });
	assert.deepEqual({ ...getSwitch('instincts', {}, { properties: {} }) }, { value: true, source: 'default' });
	assert.deepEqual({ ...getSwitch('instincts', { MINEAGEN_INSTINCTS: 'off' }) }, { value: false, source: 'unseen' });
	assert.deepEqual({ ...getSwitch('instincts', { MINEAGEN_INSTINCTS: 'x' }, { properties: { 'mineagen.instincts': 'true' } }) }, { value: true, source: 'property' });
	assert.deepEqual({ ...getSwitch('instincts', { MINEAGEN_INSTINCTS: 'x' }, { properties: { 'mineagen.instincts': 'false' } }) }, { value: false, source: 'env' });
	assert.deepEqual({ ...getSwitch('instincts', {}, { properties: { 'mineagen.instincts': 'false' } }) }, { value: false, source: 'property' });
	// A null value is unset, as the readers' `?? ''` treats it.
	assert.deepEqual({ ...getSwitch('experience', { MINEAGEN_EXPERIENCE: null }) }, { value: 'off', source: 'default' });
	assert.equal(experienceSettings({ MINEAGEN_EXPERIENCE: null }), null);
	assert.equal(getSwitch('kit.habit', { MINEAGEN_KIT_HABIT: null }).value, kitHabitEnabled({ MINEAGEN_KIT_HABIT: null }));
	assert.throws(() => getSwitch('no.such'), TypeError);
	assert.throws(() => resolveSwitches({ MINEAGEN_EXPERIENCE: 'maybe' }), SwitchValueError);
});

test('describeSwitches gives one log line and a JSON-safe record', () => {
	const resolved = resolveSwitches({ MINEAGEN_FIND_DRY_START: 'off', MINEAGEN_KIT_HABIT: 'off' });
	assert.equal(resolved.size, SWITCHES.length);
	const { line, record } = describeSwitches(resolved);
	assert.match(line, /^switches find\.dryStart=off@env /);
	assert.match(line, / kit\.habit=off@env /);
	assert.match(line, / obtain\.costs=on /);
	assert.match(line, / experience=off /);
	assert.match(line, / fight\.forestHunt=off\? /);
	assert.equal(line.includes('\n'), false);
	assert.deepEqual(record['find.dryStart'], { value: false, source: 'env' });
	assert.deepEqual(JSON.parse(JSON.stringify(record)), record);
	// The coordinator side alone has no property switch, so nothing is unseen.
	const coordinator = describeSwitches(resolveSwitches({}, { sides: ['coordinator'] }));
	assert.equal(coordinator.line.includes('?'), false);
	assert.equal(Object.keys(coordinator.record).length, SWITCHES.filter((item) => item.side === 'coordinator').length);
});

// Switches.java mirrors every server and both-side entry; parse its source as java-wire-schema.test.mjs does.
test('the Java Switches mirror has the same server entries, sources, defaults, parsers and statuses', () => {
	const java = source('src/main/java/dev/agaminggod/mineagen/server/Switches.java');
	const flags = new Map();
	for (const match of java.matchAll(/static final Flag (\w+) = new Flag\("([^"]*)", (true|false), (true|false), (true|false), (true|false)\);/g)) {
		const [, constant, token, meansOn, trim, anyCase, isList] = match;
		flags.set(constant, isList === 'true' ? listHas(token).id
			: flag({ token, means: meansOn === 'true' ? 'on' : 'off', trim: trim === 'true', anyCase: anyCase === 'true' }).id);
	}
	assert.ok(flags.size >= 5, 'Flag constants found');
	const text = (value) => (value === 'null' ? null : value.slice(1, -1));
	const entries = [...java.matchAll(/new Switch\("([^"]+)", (null|"[^"]+"), (null|"[^"]+"), "(\w+)", (true|false), (\w+), (\w+), "([^"]+)"\)/g)]
		.map(([, name, env, property, side, defaultValue, parser, propertyParser, status]) => ({
			name, env: text(env), property: text(property), side, default: defaultValue === 'true',
			parser: flags.get(parser), propertyParser: propertyParser === 'null' ? null : flags.get(propertyParser), status,
		}));
	const expected = SWITCHES.filter((item) => item.side !== 'coordinator').map((item) => ({
		name: item.name, env: item.env, property: item.property, side: item.side, default: item.default,
		parser: item.parser.id, propertyParser: item.propertyParser?.id ?? null, status: item.status,
	}));
	assert.deepEqual(entries, expected);
	assert.equal((java.match(/new Switch\(/g) ?? []).length, expected.length, 'every Java entry parsed');
	// The Java describe() writes the same `switches name=value@source` line.
	assert.ok(java.includes('new StringBuilder("switches")'));
});

// Runs the Java mirror itself: compiles Switches.java with a small harness and feeds the same typed values to Java
// resolve()/describe() and to the coordinator's describe line. Skips when this machine has no JDK. ASCII values only:
// the two languages trim and fold case differently for some non-ASCII text (see coordinator/src/switches.mjs).
const HARNESS = `import dev.agaminggod.mineagen.server.Switches;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;

public class SwitchesParity {
	// The server readers as they read before they moved onto Switches.get, on given maps instead of the JVM's: the
	// registry must answer each exactly as before. Boolean.getBoolean(name) is "true".equalsIgnoreCase(property).
	static String old(Map<String, String> env, Map<String, String> p) {
		String listed = env.get("MINEAGEN_INSTINCTS");
		// Instincts: on by default since the default flip (neither source set); a set source reads as before.
		boolean instincts = "true".equalsIgnoreCase(p.get("mineagen.instincts"))
				|| (listed != null && Arrays.stream(listed.split(",")).map(String::trim).anyMatch("instincts"::equals))
				|| (listed == null && p.get("mineagen.instincts") == null);
		String shoreEnv = env.get("MINEAGEN_TRAVEL_SHALLOW_SHORE"), shoreProperty = p.get("mineagen.travel.shallowShore");
		Boolean shoreFromEnv = shoreEnv == null ? null : !"false".equalsIgnoreCase(shoreEnv.trim());
		Boolean shoreFromProperty = shoreProperty == null ? null : !"false".equals(shoreProperty);
		boolean shallowShore = Boolean.TRUE.equals(shoreFromEnv) || Boolean.TRUE.equals(shoreFromProperty) || shoreFromEnv == null && shoreFromProperty == null;
		String rearmEnv = env.get("MINEAGEN_END_STRIKE_REARM"), rearmProperty = p.get("mineagen.end.strikeRearm");
		Boolean rearmFromEnv = rearmEnv == null ? null : !"false".equalsIgnoreCase(rearmEnv.trim());
		Boolean rearmFromProperty = rearmProperty == null ? null : !"false".equals(rearmProperty);
		boolean strikeRearm = Boolean.TRUE.equals(rearmFromEnv) || Boolean.TRUE.equals(rearmFromProperty) || rearmFromEnv == null && rearmFromProperty == null;
		String defaultEnv = env.get("MINEAGEN_REFLEX_DEFAULT_REARM"), defaultProperty = p.get("mineagen.reflex.defaultRearm");
		Boolean defaultFromEnv = defaultEnv == null ? null : !"false".equalsIgnoreCase(defaultEnv.trim());
		Boolean defaultFromProperty = defaultProperty == null ? null : !"false".equals(defaultProperty);
		boolean defaultRearm = Boolean.TRUE.equals(defaultFromEnv) || Boolean.TRUE.equals(defaultFromProperty) || defaultFromEnv == null && defaultFromProperty == null;
		String heardEnv = env.get("MINEAGEN_SEARCH_HEARD_LAVA"), heardProperty = p.get("mineagen.search.heardLava");
		Boolean heardFromEnv = heardEnv == null ? null : !"false".equalsIgnoreCase(heardEnv.trim());
		Boolean heardFromProperty = heardProperty == null ? null : !"false".equals(heardProperty);
		boolean heardLava = Boolean.TRUE.equals(heardFromEnv) || Boolean.TRUE.equals(heardFromProperty) || heardFromEnv == null && heardFromProperty == null;
		String openEnv = env.get("MINEAGEN_DIG_HEARD_LAVA_OPEN"), openProperty = p.get("mineagen.dig.heardLavaOpen");
		Boolean openFromEnv = openEnv == null ? null : !"false".equalsIgnoreCase(openEnv.trim());
		Boolean openFromProperty = openProperty == null ? null : !"false".equals(openProperty);
		boolean heardLavaOpen = Boolean.TRUE.equals(openFromEnv) || Boolean.TRUE.equals(openFromProperty) || openFromEnv == null && openFromProperty == null;
		String cutEnv = env.get("MINEAGEN_REFLEX_LAVA_CUT_STEP"), cutProperty = p.get("mineagen.reflex.lavaCutStep");
		Boolean cutFromEnv = cutEnv == null ? null : !"false".equalsIgnoreCase(cutEnv.trim());
		Boolean cutFromProperty = cutProperty == null ? null : !"false".equals(cutProperty);
		boolean cutStep = Boolean.TRUE.equals(cutFromEnv) || Boolean.TRUE.equals(cutFromProperty) || cutFromEnv == null && cutFromProperty == null;
		boolean[] values = { instincts, shallowShore, !"false".equals(p.get("mineagen.travel.skipBuried")),
				!"false".equals(p.get("mineagen.travel.gazeGuard")),
				!"false".equals(p.get("mineagen.travel.endermanFight")),
				!"false".equals(p.get("mineagen.fight.chargeGuard")),
				!"false".equals(p.get("mineagen.fight.recover")),
				!"false".equals(p.get("mineagen.dig.floorLavaGuard")),
				!"false".equals(p.get("mineagen.reflex.plugInflow")),
				!"false".equals(p.get("mineagen.perception.spawnerPlatform")),
				!"false".equals(p.get("mineagen.fight.spawnerHold")),
				!"false".equals(p.get("mineagen.fight.spawnerHoldOpen")),
				!"false".equals(p.get("mineagen.fight.spawnerKillBox")),
				"true".equalsIgnoreCase(p.get("mineagen.fight.forestHunt")),
				"true".equalsIgnoreCase(p.get("mineagen.fight.shelterStare")),
				"true".equalsIgnoreCase(p.get("mineagen.fight.huntHop")),
				"true".equalsIgnoreCase(p.get("mineagen.fight.huntHopWide")),
				"true".equalsIgnoreCase(p.get("mineagen.fight.huntHopSound")),
				"true".equalsIgnoreCase(p.get("mineagen.fight.hopShelterReturn")),
				"true".equalsIgnoreCase(p.get("mineagen.fight.hopFirmSite")),
				!"false".equals(p.get("mineagen.fight.fullIds")),
				!"false".equals(p.get("mineagen.fight.skipUnreachable")),
				!"false".equalsIgnoreCase(p.getOrDefault("mineagen.killPosition", "true").trim()),
				!"off".equalsIgnoreCase(String.valueOf(env.get("MINEAGEN_HOLD_BAIL_RETREAT")).trim()),
				!"off".equalsIgnoreCase(String.valueOf(env.get("MINEAGEN_REST_SOFT_GROUND")).trim()),
				!"off".equalsIgnoreCase(String.valueOf(env.get("MINEAGEN_CREEPER_GUARD")).trim()),
				!"off".equalsIgnoreCase(String.valueOf(env.get("MINEAGEN_REFLEX_HOLD_RUN")).trim()),
				!"off".equalsIgnoreCase(String.valueOf(env.get("MINEAGEN_EAT_THROUGH")).trim()),
				!"off".equalsIgnoreCase(String.valueOf(env.get("MINEAGEN_THROW_ROOM")).trim()),
				!"off".equalsIgnoreCase(String.valueOf(env.get("MINEAGEN_DIG_LANDING_CHECK")).trim()),
				!"off".equalsIgnoreCase(String.valueOf(env.get("MINEAGEN_RETREAT_SHIELD")).trim()),
				!"off".equalsIgnoreCase(String.valueOf(env.get("MINEAGEN_TRAVEL_DIRECT_PILLAR")).trim()),
				!"off".equalsIgnoreCase(String.valueOf(env.get("MINEAGEN_ROD_STEP")).trim()),
				"true".equalsIgnoreCase(p.getOrDefault("mineagen.watch", "false").trim()), strikeRearm, defaultRearm,
				(!p.containsKey("mineagen.reflex.airCeiling") && !env.containsKey("MINEAGEN_REFLEX_AIR_CEILING"))
						|| "true".equalsIgnoreCase(p.get("mineagen.reflex.airCeiling"))
						|| "on".equalsIgnoreCase(String.valueOf(env.get("MINEAGEN_REFLEX_AIR_CEILING")).trim()),
				// travel.retraceFightThrough is new (no old reader): what its parsers mean, property true or env on.
				"true".equalsIgnoreCase(p.get("mineagen.travel.retraceFightThrough")) || "on".equalsIgnoreCase(String.valueOf(env.get("MINEAGEN_TRAVEL_RETRACE_FIGHT_THROUGH")).trim()),
				// travel.cutBamboo (no old reader; on by default since 22 Dec): on when neither is set, property true or env on.
				(!p.containsKey("mineagen.travel.cutBamboo") && !env.containsKey("MINEAGEN_TRAVEL_CUT_BAMBOO"))
						|| "true".equalsIgnoreCase(p.get("mineagen.travel.cutBamboo"))
						|| "on".equalsIgnoreCase(String.valueOf(env.get("MINEAGEN_TRAVEL_CUT_BAMBOO")).trim()),
				(!p.containsKey("mineagen.travel.handPassage") && !env.containsKey("MINEAGEN_TRAVEL_HAND_PASSAGE"))
						|| "true".equalsIgnoreCase(p.get("mineagen.travel.handPassage"))
						|| "on".equalsIgnoreCase(String.valueOf(env.get("MINEAGEN_TRAVEL_HAND_PASSAGE")).trim()),
				// search.heardLava (no old reader; on by default since 19 Dec): on unless env or property says false.
				heardLava,
				// dig.heardLavaOpen (no old reader; on by default since 19 Dec): on unless env or property says false.
				heardLavaOpen,
				// pool.sharedMemory (no old reader; on by default since 22 Dec): with neither set it is on, else property true or env on.
				(!p.containsKey("mineagen.pool.sharedMemory") && !env.containsKey("MINEAGEN_POOL_SHARED_MEMORY"))
						|| "true".equalsIgnoreCase(p.get("mineagen.pool.sharedMemory")) || "on".equalsIgnoreCase(String.valueOf(env.get("MINEAGEN_POOL_SHARED_MEMORY")).trim()),
				// reflex.lavaCutStep is new (no old reader): on unless env or property says false.
				cutStep,
				// body.junkRoom (no old reader; on by default since 22 Dec): with neither set it is on, else property true or env on.
				(!p.containsKey("mineagen.body.junkRoom") && !env.containsKey("MINEAGEN_JUNK_ROOM"))
						|| "true".equalsIgnoreCase(p.get("mineagen.body.junkRoom")) || "on".equalsIgnoreCase(String.valueOf(env.get("MINEAGEN_JUNK_ROOM")).trim()),
				// travel.digNearBelow is new (no old reader): property true or env on.
				"true".equalsIgnoreCase(p.get("mineagen.travel.digNearBelow")) || "on".equalsIgnoreCase(String.valueOf(env.get("MINEAGEN_TRAVEL_DIG_NEAR_BELOW")).trim()),
				// travel.wayOn is new (no old reader): property true or env on.
				"true".equalsIgnoreCase(p.get("mineagen.travel.wayOn")) || "on".equalsIgnoreCase(String.valueOf(env.get("MINEAGEN_TRAVEL_WAY_ON")).trim()),
				// travel.overtime is new (no old reader): property true or env on.
				"true".equalsIgnoreCase(p.get("mineagen.travel.overtime")) || "on".equalsIgnoreCase(String.valueOf(env.get("MINEAGEN_TRAVEL_OVERTIME")).trim()),
				// build.castInstead (no old reader; on by default): with neither set it is on, else property true or env on.
				(!p.containsKey("mineagen.build.castInstead") && !env.containsKey("MINEAGEN_BUILD_CAST_INSTEAD"))
						|| "true".equalsIgnoreCase(p.get("mineagen.build.castInstead")) || "on".equalsIgnoreCase(String.valueOf(env.get("MINEAGEN_BUILD_CAST_INSTEAD")).trim()),
				// travel.toolBeforeOre (no old reader; on by default since 22 Dec): with neither set it is on, else property true or env on.
				(!p.containsKey("mineagen.travel.toolBeforeOre") && !env.containsKey("MINEAGEN_TRAVEL_TOOL_BEFORE_ORE"))
						|| "true".equalsIgnoreCase(p.get("mineagen.travel.toolBeforeOre")) || "on".equalsIgnoreCase(String.valueOf(env.get("MINEAGEN_TRAVEL_TOOL_BEFORE_ORE")).trim()),
				// frame.clearLine is new (no old reader): property true or env on.
				"true".equalsIgnoreCase(p.get("mineagen.frame.clearLine")) || "on".equalsIgnoreCase(String.valueOf(env.get("MINEAGEN_FRAME_CLEAR_LINE")).trim()),
				// fight.ownShelter is new (no old reader): property true or env on.
				"true".equalsIgnoreCase(p.get("mineagen.fight.ownShelter")) || "on".equalsIgnoreCase(String.valueOf(env.get("MINEAGEN_FIGHT_OWN_SHELTER")).trim()),
				// The four dig switches are new (no old reader): property true or env on.
				"true".equalsIgnoreCase(p.get("mineagen.dig.leaveWater")) || "on".equalsIgnoreCase(String.valueOf(env.get("MINEAGEN_DIG_LEAVE_WATER")).trim()),
				"true".equalsIgnoreCase(p.get("mineagen.dig.roundWater")) || "on".equalsIgnoreCase(String.valueOf(env.get("MINEAGEN_DIG_ROUND_WATER")).trim()),
				"true".equalsIgnoreCase(p.get("mineagen.dig.layFloor")) || "on".equalsIgnoreCase(String.valueOf(env.get("MINEAGEN_DIG_LAY_FLOOR")).trim()),
				"true".equalsIgnoreCase(p.get("mineagen.dig.roundOre")) || "on".equalsIgnoreCase(String.valueOf(env.get("MINEAGEN_DIG_ROUND_ORE")).trim()),
				// body.carryOnTool and body.carryOnMob are new (no old reader): property true or env on.
				"true".equalsIgnoreCase(p.get("mineagen.body.carryOnTool")) || "on".equalsIgnoreCase(String.valueOf(env.get("MINEAGEN_CARRY_ON_TOOL")).trim()),
				"true".equalsIgnoreCase(p.get("mineagen.body.carryOnMob")) || "on".equalsIgnoreCase(String.valueOf(env.get("MINEAGEN_CARRY_ON_MOB")).trim()),
				// players.followGive is new (no old reader): property true or env on.
				"true".equalsIgnoreCase(p.get("mineagen.players.followGive")) || "on".equalsIgnoreCase(String.valueOf(env.get("MINEAGEN_PLAYERS_FOLLOW_GIVE")).trim()),
				// work.clear is new (no old reader): property true or env on.
				"true".equalsIgnoreCase(p.get("mineagen.work.clear")) || "on".equalsIgnoreCase(String.valueOf(env.get("MINEAGEN_WORK_CLEAR")).trim()),
				// players.guard is new (no old reader): property true or env on.
				"true".equalsIgnoreCase(p.get("mineagen.players.guard")) || "on".equalsIgnoreCase(String.valueOf(env.get("MINEAGEN_PLAYERS_GUARD")).trim()),
				// players.fetchThings is new (no old reader): property true or env on.
				"true".equalsIgnoreCase(p.get("mineagen.players.fetchThings")) || "on".equalsIgnoreCase(String.valueOf(env.get("MINEAGEN_PLAYERS_FETCH_THINGS")).trim()),
				// work.light is new (no old reader): property true or env on.
				"true".equalsIgnoreCase(p.get("mineagen.work.light")) || "on".equalsIgnoreCase(String.valueOf(env.get("MINEAGEN_WORK_LIGHT")).trim()),
				// body.fasterHands is new (no old reader): property true or env on.
				"true".equalsIgnoreCase(p.get("mineagen.body.fasterHands")) || "on".equalsIgnoreCase(String.valueOf(env.get("MINEAGEN_BODY_FASTER_HANDS")).trim()),
				// travel.tunnelPace is new (no old reader): property true or env on.
				"true".equalsIgnoreCase(p.get("mineagen.travel.tunnelPace")) || "on".equalsIgnoreCase(String.valueOf(env.get("MINEAGEN_TRAVEL_TUNNEL_PACE")).trim()),
				// body.digPauseKept is new (no old reader): property true or env on.
				"true".equalsIgnoreCase(p.get("mineagen.body.digPauseKept")) || "on".equalsIgnoreCase(String.valueOf(env.get("MINEAGEN_BODY_DIG_PAUSE_KEPT")).trim()),
				// dig.stepPace is new (no old reader): property true or env on.
				"true".equalsIgnoreCase(p.get("mineagen.dig.stepPace")) || "on".equalsIgnoreCase(String.valueOf(env.get("MINEAGEN_DIG_STEP_PACE")).trim()),
				// dig.longTime is new (no old reader): property true or env on.
				"true".equalsIgnoreCase(p.get("mineagen.dig.longTime")) || "on".equalsIgnoreCase(String.valueOf(env.get("MINEAGEN_DIG_LONG_TIME")).trim()),
				// body.passMob is new (no old reader): property true or env on.
				"true".equalsIgnoreCase(p.get("mineagen.body.passMob")) || "on".equalsIgnoreCase(String.valueOf(env.get("MINEAGEN_PASS_MOB")).trim()),
				// body.loneMob is new (no old reader): property true or env on.
				"true".equalsIgnoreCase(p.get("mineagen.body.loneMob")) || "on".equalsIgnoreCase(String.valueOf(env.get("MINEAGEN_LONE_MOB")).trim()),
				// body.timeBack is new (no old reader): property true or env on.
				"true".equalsIgnoreCase(p.get("mineagen.body.timeBack")) || "on".equalsIgnoreCase(String.valueOf(env.get("MINEAGEN_TIME_BACK")).trim()),
				// reflex.airFirst is new (no old reader): property true or env on.
				"true".equalsIgnoreCase(p.get("mineagen.reflex.airFirst")) || "on".equalsIgnoreCase(String.valueOf(env.get("MINEAGEN_AIR_FIRST")).trim()),
				// fight.bagSword is new (no old reader): property true or env on.
				"true".equalsIgnoreCase(p.get("mineagen.fight.bagSword")) || "on".equalsIgnoreCase(String.valueOf(env.get("MINEAGEN_BAG_SWORD")).trim()),
				// players.spareMates is new (no old reader): property true or env on.
				"true".equalsIgnoreCase(p.get("mineagen.players.spareMates")) || "on".equalsIgnoreCase(String.valueOf(env.get("MINEAGEN_PLAYERS_SPARE_MATES")).trim()),
				// travel.lowRoofSwim is new (no old reader): property true or env on.
				"true".equalsIgnoreCase(p.get("mineagen.travel.lowRoofSwim")) || "on".equalsIgnoreCase(String.valueOf(env.get("MINEAGEN_TRAVEL_LOW_ROOF_SWIM")).trim()),
				// chat.hearsName is new (no old reader): property true or env on.
				"true".equalsIgnoreCase(p.get("mineagen.chat.hearsName")) || "on".equalsIgnoreCase(String.valueOf(env.get("MINEAGEN_CHAT_HEARS_NAME")).trim()),
				// chat.sideJobs is new (no old reader): property true or env on.
				"true".equalsIgnoreCase(p.get("mineagen.chat.sideJobs")) || "on".equalsIgnoreCase(String.valueOf(env.get("MINEAGEN_CHAT_SIDE_JOBS")).trim()),
				// travel.boat is new (no old reader): property true or env on.
				"true".equalsIgnoreCase(p.get("mineagen.travel.boat")) || "on".equalsIgnoreCase(String.valueOf(env.get("MINEAGEN_TRAVEL_BOAT")).trim()),
				// dig.throughWater is new (no old reader): property true or env on.
				"true".equalsIgnoreCase(p.get("mineagen.dig.throughWater")) || "on".equalsIgnoreCase(String.valueOf(env.get("MINEAGEN_DIG_THROUGH_WATER")).trim()) };
		String[] names = { "instincts", "travel.shallowShore", "travel.skipBuried", "travel.gazeGuard", "travel.endermanFight", "fight.chargeGuard", "fight.recover", "dig.floorLavaGuard", "reflex.plugInflow", "perception.spawnerPlatform", "fight.spawnerHold", "fight.spawnerHoldOpen", "fight.spawnerKillBox",
				"fight.forestHunt", "fight.shelterStare", "fight.huntHop", "fight.huntHopWide", "fight.huntHopSound", "fight.hopShelterReturn", "fight.hopFirmSite", "fight.fullIds", "fight.skipUnreachable", "killPosition", "fight.holdBailRetreat", "rest.softGround", "creeper.guard", "reflex.holdRun", "reflex.eatThrough", "reflex.throwRoom", "dig.landingCheck", "reflex.retreatShield", "travel.directPillar", "pickup.rodStep", "watch", "end.strikeRearm", "reflex.defaultRearm", "reflex.airCeiling", "travel.retraceFightThrough", "travel.cutBamboo", "travel.handPassage", "search.heardLava", "dig.heardLavaOpen", "pool.sharedMemory", "reflex.lavaCutStep", "body.junkRoom", "travel.digNearBelow", "travel.wayOn", "travel.overtime", "build.castInstead", "travel.toolBeforeOre", "frame.clearLine", "fight.ownShelter", "dig.leaveWater", "dig.roundWater", "dig.layFloor", "dig.roundOre", "body.carryOnTool", "body.carryOnMob", "players.followGive", "work.clear", "players.guard", "players.fetchThings", "work.light", "body.fasterHands", "travel.tunnelPace", "body.digPauseKept", "dig.stepPace", "dig.longTime", "body.passMob", "body.loneMob", "body.timeBack", "reflex.airFirst", "fight.bagSword", "players.spareMates", "travel.lowRoofSwim", "chat.hearsName", "chat.sideJobs", "travel.boat", "dig.throughWater" };
		StringBuilder line = new StringBuilder("switches");
		for (int i = 0; i < names.length; i++) line.append(' ').append(names[i]).append('=').append(values[i] ? "on" : "off");
		return line.toString();
	}

	public static void main(String[] args) throws Exception {
		BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
		Base64.Decoder decoder = Base64.getDecoder();
		for (String line; (line = in.readLine()) != null; ) {
			Map<String, String> env = new HashMap<>();
			Map<String, String> properties = new HashMap<>();
			for (String token : line.isEmpty() ? new String[0] : line.split(" ")) {
				String[] parts = token.split(",", -1);
				String key = new String(decoder.decode(parts[1]), StandardCharsets.UTF_8);
				String value = new String(decoder.decode(parts[2]), StandardCharsets.UTF_8);
				(parts[0].equals("E") ? env : properties).put(key, value);
			}
			System.out.print(Switches.describe(Switches.resolve(env, properties)) + '\\t' + old(env, properties) + '\\n');
		}
	}
}
`;

function jdkTool(name) {
	const ext = process.platform === 'win32' ? '.exe' : '';
	const home = process.env.JAVA_HOME;
	if (home) {
		const candidate = join(home, 'bin', `${name}${ext}`);
		if (existsSync(candidate)) return candidate;
	}
	return spawnSync(name, ['-version'], { stdio: 'ignore' }).status === 0 ? name : null;
}

test('the Java Switches mirror resolves and describes the same values as the coordinator registry', (t) => {
	const javac = jdkTool('javac');
	const java = jdkTool('java');
	if (!javac || !java) return t.skip('no JDK on this machine');
	const server = SWITCHES.filter((item) => item.side !== 'coordinator');
	// Every switch meets every pair of values, unset included, but all switches share each case: one line then checks
	// them all, and a new switch adds no cases. Neighbours get different pairs, so reading another switch's source shows.
	const pairs = VALUES.flatMap((env) => VALUES.map((property) => [env, property]));
	const cases = [{ env: {}, properties: {} }, ...pairs.map((_, start) => {
		const env = {}, properties = {};
		server.forEach((item, index) => {
			const [envValue, propertyValue] = pairs[(start + index * 31) % pairs.length];
			if (item.env && envValue !== undefined) env[item.env] = envValue;
			if (item.property && propertyValue !== undefined) properties[item.property] = propertyValue;
		});
		return { env, properties };
	})];
	const b64 = (text) => Buffer.from(text, 'utf8').toString('base64');
	const input = cases.map(({ env, properties }) => [
		...Object.entries(env).map(([key, value]) => `E,${b64(key)},${b64(value)}`),
		...Object.entries(properties).map(([key, value]) => `P,${b64(key)},${b64(value)}`),
	].join(' ')).join('\n');
	const work = mkdtempSync(join(tmpdir(), 'switches-parity-'));
	try {
		writeFileSync(join(work, 'SwitchesParity.java'), HARNESS);
		const switchesJava = fileURLToPath(new URL('src/main/java/dev/agaminggod/mineagen/server/Switches.java', ROOT));
		const compiled = spawnSync(javac, ['-J-XX:TieredStopAtLevel=1', '-d', join(work, 'classes'), switchesJava, join(work, 'SwitchesParity.java')], { encoding: 'utf8' });
		assert.equal(compiled.status, 0, compiled.stderr);
		const ran = spawnSync(java, ['-XX:TieredStopAtLevel=1', '-Xms16m', '-Xmx64m', '-cp', join(work, 'classes'), 'SwitchesParity'], { input: `${input}\n`, encoding: 'utf8', maxBuffer: 64 * 1024 * 1024 });
		assert.equal(ran.status, 0, ran.stderr);
		const lines = ran.stdout.split(/\r?\n/).filter(Boolean);
		assert.equal(lines.length, cases.length, 'one Java line per case');
		cases.forEach(({ env, properties }, index) => {
			const [line, old] = lines[index].split('\t');
			const expected = describeSwitches(resolveSwitches(env, { properties, sides: ['server', 'both'] })).line;
			assert.equal(line, expected, `env ${JSON.stringify(env)} -D ${JSON.stringify(properties)}`);
			// And each value is what the old Java reader gave for the same environment and properties.
			assert.equal(line.replace(/ fight\.blazeSurvival=\S+/, '').replace(/@\w+/g, ''), old, `old readers: env ${JSON.stringify(env)} -D ${JSON.stringify(properties)}`);
		});
	} finally {
		rmSync(work, { recursive: true, force: true });
	}
});

test('normal play enables planning and portal readiness with independent rollback', () => {
	const settings = {
		'orders.concurrentPlan': 'MINEAGEN_CONCURRENT_PLAN',
		'portal.readyCrossing': 'MINEAGEN_READY_CROSSING',
	};
	const defaults = resolveSwitches({});
	for (const [name, variable] of Object.entries(settings)) {
		assert.deepEqual(defaults.get(name), { value: true, source: 'default' });
		const restored = resolveSwitches({ [variable]: 'off' });
		assert.deepEqual(restored.get(name), { value: false, source: 'env' });
		for (const other of Object.keys(settings)) if (other !== name) assert.deepEqual(restored.get(other), defaults.get(other));
	}
});
