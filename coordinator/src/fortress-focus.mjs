import { bodyDanger } from './fork-rule.mjs';
import { deadSample, evidenceClock, freshEvidence } from './fact-provenance.mjs';
import { completeInventory } from './order-evidence.mjs';
import { evaluatePlanCheck } from './plan-checks.mjs';
import { threatRows } from './search-danger.mjs';
import { blazeCages, currentLandmark } from './spawner-evidence.mjs';
import { getSwitch } from './switches.mjs';

// Keep one local lead while a shield, retreat or shelter interrupts the search. This is
// deliberately shorter lived than the plan's "seen fortress" fact, which survives death.
const LOCAL_BLOCKS = 64;
const SEARCH_WINDOW_MS = 120_000;
const NETHER = 'minecraft:the_nether';
const focusOn = () => getSwitch('fortress.focus').value;

export function rememberFortress(previous, o) {
	const world = o?.world, at = o?.observedAtEpochMs, here = o?.position ?? o?.player?.position ?? o?.player;
	const carried = o?.continuity?.rememberedSections ?? [];
	if (!focusOn() || !world?.worldId || world.dimension !== NETHER || o.ready !== true || deadSample(o)
		|| carried.some(k => ['world', 'player', 'position'].includes(k))
		|| ![at, here?.x, here?.y, here?.z].every(Number.isFinite)) return null;
	const clock = evidenceClock(null, o);
	const distance = p => Math.hypot(p.x - here.x, p.y - here.y, p.z - here.z);
	const visible = key => carried.includes(key) || !Array.isArray(o[key]) ? [] : o[key];
	const rows = [
		...(carried.includes('sighted') ? [] : o.sighted?.structures ?? []),
		...(carried.includes('survey') ? [] : o.survey?.structures ?? []),
		...visible('landmarks'),
	];
	const seen = rows.filter(r => ['nether fortress', 'minecraft:fortress', 'fortress'].includes(r?.structure)
		&& currentLandmark(o, r) && [r.x, r.y, r.z].every(Number.isSafeInteger)
		&& distance(r) <= LOCAL_BLOCKS).sort((a, b) => distance(a) - distance(b))[0];
	if (seen) return { x: seen.x, y: seen.y, z: seen.z, world: world.worldId, ...clock };
	return previous?.world === world.worldId && freshEvidence(previous, clock)
		&& at - previous.observedAtEpochMs <= SEARCH_WINDOW_MS && distance(previous) <= LOCAL_BLOCKS ? previous : null;
}

// Scope only a fortress-dependent spawner step. A task to visit a dungeon or
// find any cage keeps the ordinary seen:minecraft:spawner semantics.
function needsFortress(step, plan, seen = new Set()) {
	if (!step || seen.has(step.id)) return false;
	seen.add(step.id);
	return step.check?.split(' ').includes('seen:minecraft:fortress') ||
		step.dependsOn?.some(id => needsFortress(plan?.steps.find(s => s.id === id), plan, seen));
}

export function stepCheck(step, state, o = state.observation) {
	const { known, plan, fortress } = state;
	if (!step.check?.split(' ').includes('seen:minecraft:spawner') || !needsFortress(step, plan) || !focusOn())
		return evaluatePlanCheck(step.check, o, known);
	const past = known.structuresSeen.find(r => r.id === 'minecraft:fortress' && r.dimension === NETHER);
	// Only the first fortress is remembered. Once the local lead lapses, a cage identified as a blaze's may belong to
	// another one, so that memory can vouch for an unidentified cage but never rule out an identified one.
	const cages = [...blazeCages(o, known.structuresSeen, fortress ?? past), ...(fortress ? [] : blazeCages(o, known.structuresSeen, null))];
	const structuresSeen = known.structuresSeen.filter(r => r.id !== 'minecraft:spawner' || cages.includes(r));
	return evaluatePlanCheck(step.check, o, { ...known, structuresSeen });
}

// Only the plan's existing, open spawner check can lead. Never add a task, replay a
// cancelled walk or infer that the player can stand at the sighted block.
export function localSpawner(state, facts) {
	const { plan, fortress, observation: o, intent, planFocus } = state;
	if (!fortress || !facts || !completeInventory(o) || !o.ready) return null;
	const step = plan.steps.find(s => s.check === 'seen:minecraft:spawner' && facts.open.includes(s.id) && needsFortress(s, plan));
	if (!step || (intent && intent.step !== step.id) || (planFocus && planFocus !== step.id)) return null;
	const needsRods = plan.steps.some(s => s.status !== 'complete' && !facts.skipped[s.id]
		&& /(?:^| )has:minecraft:blaze_rod\*/.test(s.check ?? '')
		&& evaluatePlanCheck(s.check, o, state.known).ok === false);
	return needsRods ? step.id : null;
}

// At a known blaze spawner a blaze aiming at the body is the fight it came for, not a reason to leave. Nor is the
// shield, dodge or counter-attack reflex its shots set off; health, fire and other mobs are checked on their own.
export function fortressDanger(o, atSpawner = false) {
	return focusOn() && Boolean(bodyDanger(o) || !(o.player?.health >= 16) || (!atSpawner && o.reflexes?.firing?.id)
		|| threatRows(o)?.some(t => t.alive !== false && !(atSpawner && t.type === 'minecraft:blaze') && (t.targeting || t.swelling || t.signals?.includes('attacked'))));
}

export function approachAdvice({ x, y, z }, o) {
	const first = fortressDanger(o) ? 'take cover, retreat or heal first. Once safe, ' : '';
	return `${first}fortress seen at ${x},${y},${z}. Search a covered branch for a blaze spawner before more pearls. Leave if unsafe`;
}
