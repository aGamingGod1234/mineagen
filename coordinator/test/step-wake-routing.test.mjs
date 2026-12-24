import test from 'node:test';
import assert from 'node:assert/strict';
import { ORE_LEAD_STOP_CODE, STALL_STOP_CODE } from '../src/wake-filter.mjs';
import { STEP_ORE_TRIGGER, STEP_STALLED_TRIGGER, STEP_UNTIL_TRIGGER, routeStepWake } from '../src/step-wake-routing.mjs';

// Each branch the coordinator took for an observation while a step runs, now in step-wake-routing.mjs: the outcome and
// every call the routing makes, in order. The coordinator's own tests (step-wake-policy, stalled-obtain-stop, wake-filter,
// search-steer, count-skill-steer, obtain-recovery-wake) drive the same routing through dynamic-main.

const record = { agentId: 'agent-a', goalRevision: 3, currentGoal: 'Get iron.' };
const observation = { player: { x: 0, y: 64, z: 0 } };
const routine = { trigger: 'observation', priority: 'normal' };
// What runtime.reflexEvents returns: fold and stalled must receive this value, each read fresh.
const REFLEXES = Object.freeze([{ kind: 'reflex' }]);

/** Runs the routing with a step world described by `world`, recording each call it makes. */
function route(world, input = {}) {
	const calls = [];
	const note = (name, value) => () => { calls.push([name]); return value; };
	const runtime = {
		runningStep: note('runningStep', world.step ?? null),
		stepSighting: note('stepSighting', world.sighting ?? null),
		blockingWalk: note('blockingWalk', world.blockingWalk ?? false),
		stepOreLead: (agent, seen, needed) => { calls.push(['stepOreLead', needed()]); return world.oreLead ?? null; },
		oreLeadLine: note('oreLeadLine', world.oreLine ?? null),
		interruptBlockingTool: (agentId, request) => { calls.push(['interrupt', request.forkStop.reasonCode, request.forkStop.message]); return world.stopped ?? true; },
		...(world.kept === undefined ? {} : { keepOreForOrder: (agent, needed) => { calls.push(['keepOreForOrder', needed()]); return world.kept; } }),
		searching: note('searching', world.searching ?? false),
		reflexEvents: () => { calls.push(['reflexEvents']); return REFLEXES; },
	};
	const wakeFilter = {
		discovery: note('discovery', world.discovery ?? null),
		fold: (agentId, trigger, seen, reflexes) => { calls.push(['fold', trigger, reflexes === REFLEXES ? 'reflexes' : reflexes]); },
		stalled: (agentId, judged, trigger, seen, reflexes) => { calls.push(['stalled', judged, reflexes === REFLEXES ? 'reflexes' : reflexes]); return world.stall ?? null; },
		noteStall: (agentId, stalledMs) => { calls.push(['noteStall', stalledMs]); },
	};
	const outcome = routeStepWake({ record, attention: routine, observation, forcedContinuation: false, failureSteerOwed: false,
		modelCallOpen: false, runtime, wakeFilter, neededResources: () => ['minecraft:raw_iron'],
		trace: (verdict, reason) => calls.push(['trace', verdict, reason]), ...input });
	return { outcome, calls };
}

test('no running step: nothing is routed here', () => {
	const { outcome, calls } = route({});
	assert.equal(outcome, null);
	assert.deepEqual(calls, [['runningStep'], ['blockingWalk']]);
});

test('a forced continuation is never taken by a step', () => {
	const { outcome, calls } = route({ step: 'travel_to', blockingWalk: true }, { forcedContinuation: true });
	assert.equal(outcome, null);
	assert.deepEqual(calls, []);
});

test("the step's own until-seen sighting wakes the model at once", () => {
	const { outcome, calls } = route({ step: 'fight_until', sighting: 'minecraft:spawner' });
	assert.deepEqual(outcome, { wake: STEP_UNTIL_TRIGGER });
	assert.deepEqual(calls, [['runningStep'], ['stepSighting'], ['trace', 'wake', 'step fight_until until seen:minecraft:spawner']]);
});

test('a needed ore vein in reach of a background step wakes the model once', () => {
	const { outcome, calls } = route({ step: 'dig_to', oreLead: 'iron ore 4 blocks east' });
	assert.deepEqual(outcome, { wake: STEP_ORE_TRIGGER });
	assert.deepEqual(calls, [['runningStep'], ['stepSighting'], ['blockingWalk'], ['stepOreLead', ['minecraft:raw_iron']],
		['trace', 'wake', 'step dig_to: iron ore 4 blocks east']]);
});

test('a needed ore vein in reach of a blocking walk stops the walk with the ore line, then the step folds the sample', () => {
	const { outcome, calls } = route({ step: 'travel_to', blockingWalk: true, oreLead: 'iron ore 4 blocks east', oreLine: 'Iron ore in reach: 4 blocks east.' }, { modelCallOpen: true });
	assert.deepEqual(outcome, { hold: true });
	assert.deepEqual(calls, [['runningStep'], ['stepSighting'], ['blockingWalk'], ['stepOreLead', ['minecraft:raw_iron']], ['oreLeadLine'],
		['interrupt', ORE_LEAD_STOP_CODE, 'Iron ore in reach: 4 blocks east.'], ['trace', 'stop', 'blocking walk: iron ore 4 blocks east'],
		['discovery'], ['reflexEvents'], ['fold', 'observation', 'reflexes'], ['reflexEvents'], ['stalled', null, 'reflexes'], ['trace', 'fold', 'step travel_to running']]);
});

test('a needed ore vein kept for an obtain does not stop it; one it does not keep stops it as before', () => {
	const world = { step: 'obtain', blockingWalk: true, oreLead: 'iron ore 4 blocks east', oreLine: 'Iron ore in reach: 4 blocks east.' };
	const kept = route({ ...world, kept: true }, { modelCallOpen: true });
	assert.deepEqual(kept.outcome, { hold: true });
	assert.ok(!kept.calls.some(([name]) => name === 'interrupt'));
	assert.deepEqual(kept.calls.find(([name, verdict]) => name === 'trace' && verdict === 'fold'), ['trace', 'fold', 'obtain runs on: iron ore 4 blocks east']);
	assert.ok(kept.calls.some(([name]) => name === 'oreLeadLine'), 'the line is taken out, so no later wake shows it');
	const stopped = route({ ...world, kept: false }, { modelCallOpen: true });
	assert.deepEqual(stopped.calls.find(([name]) => name === 'interrupt'), ['interrupt', ORE_LEAD_STOP_CODE, 'Iron ore in reach: 4 blocks east.']);
});

test('with no ore line ready, the blocking walk is stopped with the lead itself', () => {
	const { calls } = route({ step: 'travel_to', blockingWalk: true, oreLead: 'iron ore 4 blocks east', oreLine: null }, { modelCallOpen: true });
	assert.deepEqual(calls.find(([name]) => name === 'interrupt'), ['interrupt', ORE_LEAD_STOP_CODE, 'iron ore 4 blocks east']);
});

test('a blocking walk that cannot be stopped is traced as folded', () => {
	const { calls } = route({ step: 'travel_to', blockingWalk: true, oreLead: 'iron ore', stopped: false }, { modelCallOpen: true });
	assert.deepEqual(calls.filter(([name]) => name === 'trace')[0], ['trace', 'fold', 'blocking walk: iron ore']);
});

test('a running step folds a routine sample and the wake is held', () => {
	const { outcome, calls } = route({ step: 'dig_to' });
	assert.deepEqual(outcome, { hold: true });
	assert.deepEqual(calls, [['runningStep'], ['stepSighting'], ['blockingWalk'], ['stepOreLead', ['minecraft:raw_iron']], ['discovery'],
		['reflexEvents'], ['fold', 'observation', 'reflexes'], ['reflexEvents'], ['stalled', 'dig_to', 'reflexes'], ['trace', 'fold', 'step dig_to running']]);
});

test('a background step is not judged stalled while the model call is open', () => {
	const { calls } = route({ step: 'dig_to' }, { modelCallOpen: true });
	assert.deepEqual(calls.find(([name]) => name === 'stalled'), ['stalled', null, 'reflexes']);
});

test('a background step stalled for minutes wakes the model while it runs on', () => {
	const { outcome, calls } = route({ step: 'dig_to', stall: { stop: false, stalledMs: 190_000, notes: 6 } });
	assert.deepEqual(outcome, { wake: STEP_STALLED_TRIGGER });
	assert.deepEqual(calls.slice(-4), [['reflexEvents'], ['stalled', 'dig_to', 'reflexes'], ['noteStall', 190_000], ['trace', 'wake', 'step dig_to stalled 190 s']]);
});

test('obtain is judged only while its own search drives the body, and a stall stops it with its own code', () => {
	assert.deepEqual(route({ step: 'obtain', searching: false }).calls.find(([name]) => name === 'stalled'), ['stalled', null, 'reflexes']);
	const { outcome, calls } = route({ step: 'obtain', searching: true, stall: { stop: true, stalledMs: 200_000, notes: 7 } });
	assert.deepEqual(outcome, { hold: true });
	assert.deepEqual(calls.slice(-5), [['searching'], ['reflexEvents'], ['stalled', 'obtain', 'reflexes'],
		['interrupt', STALL_STOP_CODE, 'Searched 3 min without progress (no item gained; 7 loop or stall notes)'], ['trace', 'stop', 'step obtain stalled 200 s']]);
});

test('a major discovery, a failure still owed and a trigger the step does not fold are left to the later wake rules', () => {
	const discovered = route({ step: 'dig_to', discovery: { kind: 'diamond' } });
	assert.equal(discovered.outcome, null);
	assert.deepEqual(discovered.calls.at(-1), ['discovery']);
	const owed = route({ step: 'dig_to', oreLead: 'iron ore' }, { failureSteerOwed: true });
	assert.equal(owed.outcome, null);
	assert.deepEqual(owed.calls, [['runningStep'], ['stepSighting'], ['blockingWalk']]);
	const danger = route({ step: 'dig_to', oreLead: 'iron ore' }, { attention: { trigger: 'threat', priority: 'urgent' } });
	assert.equal(danger.outcome, null);
	assert.deepEqual(danger.calls, [['runningStep'], ['stepSighting'], ['blockingWalk']]);
});
