// One registry for the gameplay switches: the environment variables and Java system properties that turn a behaviour on
// or off for an A/B round. Each entry copies the parsing its reader uses, quirks included (some readers trim and ignore
// case, some compare exactly). Every reader goes through getSwitch; the coordinator logs describeSwitches(resolveSwitches()).line
// at startup and room and game results carry the record. The server-side mirror is
// src/main/java/dev/agaminggod/mineagen/server/Switches.java, and coordinator/test/switches.test.mjs checks the two agree.
// The two languages agree on ASCII values only: Java's trim and equalsIgnoreCase differ from JS trim and toLowerCase on
// some non-ASCII characters, so a server-read env switch set to such a value can describe differently here than the mod reads it.

export const SIDES = Object.freeze(['coordinator', 'server', 'both']);
/** default-on: shipped, with an off arm kept for A/Bs; default-off: held off after a measured loss or until measured; experimental: an arm still being built or tried; diagnostic: measurement only; deprecated: kept for a rollback. */
export const STATUSES = Object.freeze(['default-on', 'default-off', 'experimental', 'diagnostic', 'deprecated']);

export class SwitchValueError extends TypeError {}

/**
 * A temporary rule: a new behaviour that must earn its place by a date. `retireBy` is the date (YYYY-MM-DD, SGT) by
 * which `retireTest` has run; `retireTest` names that test and the result that keeps the rule. Once the date has passed,
 * coordinator/test/switches.test.mjs fails until the entry is removed, made permanent (drop `temporary`, write the
 * result into `reason`), or given a later date with the reason added to `retireTest`. Orthogonal to `status`, so a
 * temporary rule can ship default-off, default-on or experimental.
 */
export function checkTemporary(name, temporary) {
	if (temporary === undefined || temporary === null) return null;
	const { retireBy, retireTest, ...rest } = temporary;
	if (Object.keys(rest).length > 0) throw new TypeError(`${name}: temporary takes only retireBy and retireTest`);
	const day = /^(\d{4})-(\d{2})-(\d{2})$/.exec(retireBy ?? '');
	const parsed = day ? new Date(Date.UTC(+day[1], +day[2] - 1, +day[3])) : null;
	if (!parsed || parsed.toISOString().slice(0, 10) !== retireBy) throw new TypeError(`${name}: temporary.retireBy must be a real date YYYY-MM-DD`);
	if (typeof retireTest !== 'string' || retireTest.trim().length < 20) throw new TypeError(`${name}: temporary.retireTest must name the test and the result that keeps the rule`);
	return Object.freeze({ retireBy, retireTest });
}

/** Today's date in SGT (UTC+8), as YYYY-MM-DD: retire dates are SGT dates. */
export const sgtDate = (epochMs = Date.now()) => new Date(epochMs + 8 * 3_600_000).toISOString().slice(0, 10);

/** The temporary switches whose retire date has passed on `today` (YYYY-MM-DD, default today in SGT). */
export function overdueTemporarySwitches(today = sgtDate(), switches = SWITCHES) {
	return switches.filter((item) => item.temporary !== null && item.temporary.retireBy < today);
}

/**
 * A two-way switch: the raw text matching `token` means `means` (on or off), anything else the opposite. `trim` and
 * `anyCase` copy whether the reader trims and ignores case. Unset is the opposite of `means`.
 */
export function flag({ token, means, trim = false, anyCase = false }) {
	if (means !== 'on' && means !== 'off') throw new TypeError('flag means must be on or off');
	const id = `${means}-if:${token}${trim ? '/trim' : ''}${anyCase ? '/any-case' : ''}`;
	return Object.freeze({ id, kind: 'boolean', unset: means === 'off', parse(raw) {
		let text = String(raw);
		if (trim) text = text.trim();
		const hit = anyCase ? text.toLowerCase() === token.toLowerCase() : text === token;
		return hit === (means === 'on');
	} });
}

/** On when the comma list (items trimmed, exact case) holds `token`; `unset` is the value when the variable is not set. */
export function listHas(token, { unset = false } = {}) {
	return Object.freeze({ id: `list-has:${token}`, kind: 'boolean', unset, parse(raw) {
		return String(raw).split(',').map((word) => word.trim()).includes(token);
	} });
}

/** One of `values`, trimmed and lower-cased; empty is `fallback`; anything else is refused, as the reader refuses it. */
export function oneOf(values, fallback) {
	if (!values.includes(fallback)) throw new TypeError('enum fallback must be one of its values');
	return Object.freeze({ id: `enum:${values.join('|')}`, kind: 'enum', unset: fallback, values: Object.freeze([...values]), parse(raw) {
		const text = String(raw).trim().toLowerCase() || fallback;
		if (!values.includes(text)) throw new SwitchValueError(`must be one of ${values.join(', ')}`);
		return text;
	} });
}

/** A whole number in [min, max]; refused otherwise. */
export function integer({ min = Number.MIN_SAFE_INTEGER, max = Number.MAX_SAFE_INTEGER, fallback }) {
	return Object.freeze({ id: `integer:${min}..${max}`, kind: 'integer', unset: fallback, parse(raw) {
		const text = String(raw).trim();
		const value = Number(text);
		if (!/^-?\d+$/.test(text) || !Number.isSafeInteger(value) || value < min || value > max) throw new SwitchValueError(`must be a whole number from ${min} to ${max}`);
		return value;
	} });
}

/** A finite number in [min, max]; refused otherwise. */
export function number({ min = -Infinity, max = Infinity, fallback }) {
	return Object.freeze({ id: `number:${min}..${max}`, kind: 'number', unset: fallback, parse(raw) {
		const text = String(raw).trim();
		const value = Number(text);
		if (text === '' || !Number.isFinite(value) || value < min || value > max) throw new SwitchValueError(`must be a number from ${min} to ${max}`);
		return value;
	} });
}

/** A comma list, items trimmed, empty items dropped. */
export function list({ fallback = [] } = {}) {
	return Object.freeze({ id: 'list', kind: 'list', unset: Object.freeze([...fallback]), parse(raw) {
		return Object.freeze(String(raw).split(',').map((word) => word.trim()).filter(Boolean));
	} });
}

// Java readers' shapes, named once: Boolean.getBoolean (any case, no trim), "true".equals, !"false".equals.
const JAVA_GET_BOOLEAN = flag({ token: 'true', means: 'on', anyCase: true });
const JAVA_TRUE_EXACT = flag({ token: 'true', means: 'on' });
const JAVA_NOT_FALSE_EXACT = flag({ token: 'false', means: 'off' });
const ON_WORD = flag({ token: 'on', means: 'on', trim: true, anyCase: true });
const ON_EXACT = flag({ token: 'on', means: 'on' });
const OFF_WORD = flag({ token: 'off', means: 'off', trim: true, anyCase: true });
const OFF_EXACT = flag({ token: 'off', means: 'off' });

function entry(fields) {
	const { name, env = null, property = null, side, parser, propertyParser = null, status, reason, readers, temporary } = fields;
	if (!SIDES.includes(side)) throw new TypeError(`${name}: side ${side}`);
	if (!STATUSES.includes(status)) throw new TypeError(`${name}: status ${status}`);
	if (!env && !property) throw new TypeError(`${name}: needs an env var or a property`);
	if (env && property && !propertyParser) throw new TypeError(`${name}: two sources need a property parser`);
	if (property && !env && propertyParser) throw new TypeError(`${name}: a property-only switch uses parser`);
	return Object.freeze({ name, env, property, side, default: fields.default, parser, propertyParser, status, reason, readers: Object.freeze([...readers]),
		temporary: checkTemporary(name, temporary) });
}

/**
 * Every gameplay switch. A two-source entry (env and property) is on when either source says on, as its Java reader does.
 * `readers` names where each is read and when (per call, module load, class load); a reader keeps its timing.
 */
export const SWITCHES = Object.freeze([
	// coordinator/src/find-search.mjs dryStart(environment): per call.
	entry({ name: 'find.dryStart', env: 'MINEAGEN_FIND_DRY_START', side: 'coordinator', default: true, parser: OFF_EXACT, status: 'default-on',
		reason: 'A lava search from the surface walks off seen water before its first dig down (kit gates on main: 55 of 79 first digs met water, 3 lit); off is the A/B off arm.',
		readers: ['coordinator/src/find-search.mjs dryStart (per call)'] }),
	// coordinator/src/find-search.mjs dryFlood(environment): per call.
	entry({ name: 'find.dryFlood', env: 'MINEAGEN_FIND_DRY_FLOOD', side: 'coordinator', default: true, parser: OFF_EXACT, status: 'default-on',
		reason: 'Water that ran into an opened tunnel and stopped short of the body is a shut way the search turns from, not danger that ends it; off is the A/B off arm.',
		readers: ['coordinator/src/find-search.mjs dryFlood (per call)'] }),
	// coordinator/src/find-portal-room.mjs skipFailed(): per call.
	entry({ name: 'find.portalSkipFailed', env: 'MINEAGEN_PORTAL_SKIP_FAILED', side: 'coordinator', default: true, parser: OFF_WORD, status: 'default-on',
		reason: 'The portal-room search remembers a passage spot it could not walk to and tries the next one instead of handing back the same spot: a 27 Nov twelve-eyes game spent 87 min inside a stronghold, handed back the same unreachable spots 3-5 times each and never came within 40 blocks of the portal room; off is the A/B off arm.',
		readers: ['coordinator/src/find-portal-room.mjs skipFailed (per call)'] }),
	// coordinator/src/find-eyes.mjs longLegs(): per call.
	entry({ name: 'find.eyeLongLegs', env: 'MINEAGEN_EYE_LONG_LEGS', side: 'coordinator', default: true, parser: OFF_WORD, status: 'default-on',
		reason: 'The eye search walks up to 300 blocks between throws while the eye keeps its bearing or the throw\'s crossing puts the stronghold far ahead, counts its search circle from the last throw, and walks on instead of throwing over the sea: a 27 Nov twelve-eyes game threw 8 eyes 60 blocks apart on one bearing over an ocean, lost 7 and never reached a stronghold about 1,000 blocks off; off is the A/B off arm.',
		readers: ['coordinator/src/find-eyes.mjs longLegs (per call)'] }),
	// coordinator/src/find-eyes.mjs unseenHeading(): per call.
	entry({ name: 'find.unseenHeading', env: 'MINEAGEN_FIND_UNSEEN_HEADING', side: 'coordinator', default: true, parser: OFF_WORD, status: 'default-on',
		reason: 'An eye whose flight came back with no heading (thrown from a walled nook or from water, lost from view at once) no longer ends every later find at "Eye heading not observed": the walk goes on along the last heading an eye did show; when none did, the body leaves the water, walks 8 blocks off the spot that hid the eye and throws once more. A second hidden eye ends that find; the next one throws again only from dry ground 4 blocks off every spot that hid one, and after four hidden eyes no more are thrown. Room thrown from a walled nook, 22 Dec: stuck on that refusal 11 of 11 runs off (95 to 218 times, never moved), 0 of 13 on (walked 98 to 318 blocks); eyes spent 2 against 1. off is the A/B off arm.',
		readers: ['coordinator/src/find-eyes.mjs unseenHeading (per call)'] }),
	// coordinator/src/find-eyes.mjs swimDrop(): per call.
	entry({ name: 'find.swimDrop', env: 'MINEAGEN_FIND_SWIM_DROP', side: 'coordinator', default: false, parser: ON_WORD, status: 'experimental',
		reason: 'The eye search\'s swim hops from a bank aim up to 8 blocks below the feet, not 2, so a body stopped on its own bridge high over a lake with no blocks drops into the water and swims on. In eye room g6 main stalled at that gap in 6 of 10 runs (about 650 refusals in 15 min).',
		readers: ['coordinator/src/find-eyes.mjs swimDrop (per call)'],
		temporary: { retireBy: '2027-01-15', retireTest: 'Eye room g6, 10 runs a arm: runs that stall at a lake gap main 6/10 v branch 0/10, room passes no worse, and two water rooms no worse; then default on.' } }),
	// coordinator/src/skill-fits.mjs routeLine and coordinator/src/live-task-view.mjs openOrder: per call.
	entry({ name: 'route.eyesHold', env: 'MINEAGEN_EYES_HOLD', side: 'coordinator', default: true,
		parser: Object.freeze({ id: 'off-if:0|off', kind: 'boolean', unset: true, parse: (raw) => !['0', 'off'].includes(String(raw)) }), status: 'default-on',
		reason: 'With an eye in hand the route and the plan lead to the stronghold and its portal before any trip back to the Nether (8 eyes-to-dragon games: 4 went back with 9-11 eyes, 3 died there); 0 or off is the A/B off arm.',
		readers: ['coordinator/src/skill-fits.mjs routeLine (per call)', 'coordinator/src/live-task-view.mjs openOrder (per call)'] }),
	// coordinator/src/obtain-runner.mjs OBTAIN_COSTS: read once at module load.
	entry({ name: 'obtain.costs', env: 'MINEAGEN_OBTAIN_COSTS', side: 'coordinator', default: true, parser: OFF_EXACT, status: 'default-on',
		reason: 'Off plans as before chest looting, the seen-source cost model and the one-trip kit iron, for A/B rooms (#115).',
		readers: ['coordinator/src/obtain-runner.mjs OBTAIN_COSTS (module load, process.env only)'] }),
	// coordinator/src/obtain-runner.mjs cleanup: per call.
	entry({ name: 'obtain.cleanupGoOn', env: 'MINEAGEN_OBTAIN_CLEANUP_GO_ON', side: 'coordinator', default: false, parser: ON_WORD, status: 'experimental',
		reason: 'A broken station whose drop is not seen coming to hand no longer ends the whole station cleanup: the other placed stations are still picked up, and the drop is looked for once more after them. In a kit room of 11 Dec the furnace dropped out of sight and the crafting table was left standing.',
		readers: ['coordinator/src/obtain-runner.mjs cleanup (per call)'],
		temporary: { retireBy: '2027-01-15', retireTest: 'Decision test plus kit rooms: no obtain leaves a placed station standing after a drop it could not confirm, and stations left no worse than main; then default on.' } }),
	// coordinator/src/obtain-runner.mjs FILL_LEGS: read once at module load.
	entry({ name: 'obtain.fillLegs', env: 'MINEAGEN_OBTAIN_FILL_LEGS', side: 'coordinator', default: true, parser: OFF_EXACT, status: 'default-on',
		reason: 'A walk to water goes in 10 s legs and fills at the first source in reach; off is the one 90 s walk to the sighting, for A/B rooms.',
		readers: ['coordinator/src/obtain-runner.mjs FILL_LEGS (module load, process.env only)'] }),
	// coordinator/src/skill-fits.mjs routeLine: per route line.
	entry({ name: 'route.forestPearls', env: 'MINEAGEN_ROUTE_FOREST_PEARLS', side: 'coordinator', default: true, parser: OFF_EXACT, status: 'default-on',
		reason: 'In the Nether, standing in a warped forest with pearls short, the route line names the enderman hunt there before the fortress.',
		readers: ['coordinator/src/skill-fits.mjs routeLine (per call, process.env)'] }),
	// coordinator/src/fortress-focus.mjs focusOn: per call.
	entry({ name: 'fortress.focus', env: 'MINEAGEN_FORTRESS_FOCUS', side: 'coordinator', default: true, parser: OFF_WORD, status: 'default-on',
		reason: 'With a fortress seen nearby and blaze rods still short, the search for its spawner leads the plan and the route for two minutes, through a retreat or a rest, and advice to fight waits while the body is in danger. Off leads as before.',
		readers: ['coordinator/src/fortress-focus.mjs focusOn (per call)'] }),
	// coordinator/src/obtain-runner.mjs FILL_EDGE: read once at module load.
	entry({ name: 'obtain.fillEdge', env: 'MINEAGEN_OBTAIN_FILL_EDGE', side: 'coordinator', default: true, parser: OFF_EXACT, status: 'default-on',
		reason: 'A walk to water that ends at an edge over water 3-8 blocks below digs down beside the drop and fills there (room kit-gate-6); off is the A/B off arm.',
		readers: ['coordinator/src/obtain-runner.mjs FILL_EDGE (module load, process.env only)'] }),
	// coordinator/src/skill-fits.mjs foodFloorOn(environment): per call (routeLine).
	// coordinator/src/obtain-runner.mjs gatherNeed: per call.
	entry({ name: 'stock.foodFloor', env: 'MINEAGEN_FOOD_FLOOR', side: 'coordinator', default: true, parser: OFF_WORD, status: 'default-on',
		reason: 'Surface stock once: 8 fresh games of 25 Nov left the Nether for food in 3 of 5 saves and entered it with no food 14 of 20 times; the route now holds a food-points and wood minimum before the descent and the portal; off is the A/B off arm.',
		readers: ['coordinator/src/skill-fits.mjs foodFloorOn (per call)', 'coordinator/src/obtain-runner.mjs gatherNeed (per call)'] }),
	// coordinator/src/system1/habits.mjs #portalStockGate: per call.
	entry({ name: 'stock.portalGate', env: 'MINEAGEN_PORTAL_STOCK_GATE', side: 'coordinator', default: true, parser: OFF_WORD, status: 'default-on',
		reason: 'A walk into a lit Overworld portal while the route still asks for the surface food or wood minimum runs that obtain instead (twice per life at most); a refusal the model could repeat was walked past 16 of 17 times (#268); off leaves the minimum as route advice.',
		readers: ['coordinator/src/system1/habits.mjs #portalStockGate (per call)'] }),
	entry({ name: 'kit.netherEntry', env: 'MINEAGEN_NETHER_KIT', side: 'coordinator', default: true, parser: OFF_WORD, status: 'default-on',
		reason: 'Mine the full armour set on the iron trip and stock or equip the required shield, armour and cooked food before each Overworld portal crossing.',
		readers: ['coordinator/src/kit-habit.mjs netherKitEnabled (per call)', 'coordinator/src/system1/habits.mjs #netherKitGate (per call)', 'coordinator/src/skill-fits.mjs routeLine (per call)'] }),
	// coordinator/src/system1/habits.mjs #descentStockGate: per call.
	entry({ name: 'stock.descentGate', env: 'MINEAGEN_DESCENT_STOCK_GATE', side: 'coordinator', default: true, parser: OFF_WORD, status: 'default-on',
		reason: 'A call that leaves the Overworld surface for the mine (dig or walk below y 48, an obtain of kit iron, obsidian or lava, a find for lava or ore) while the route still asks for the food minimum before going down runs that obtain instead (twice per life at most, with a stone pickaxe held); 6 of 7 fresh games of 27 Nov went down with 1-8 food and built the portal underground, where stock.portalGate is off; off leaves the minimum as route advice.',
		readers: ['coordinator/src/system1/habits.mjs #descentStockGate (per call)'] }),
	// coordinator/src/system1/habits.mjs #descentStockGate: per call.
	entry({ name: 'stock.descentDayOnly', env: 'MINEAGEN_DESCENT_STOCK_DAY_ONLY', side: 'coordinator', default: false, parser: ON_WORD, status: 'default-off',
		reason: 'From dusk to dawn, while night.cover keeps a lightly armoured body off open ground, stock.descentGate lets the descent go ahead and keeps its turns for daylight: the night hunt is refused as soon as it walks (22 night turns in 24 fresh games of 20-22 Dec: 19 ended within 8 s, none brought food). Off, descents are turned into the food obtain at night too.',
		readers: ['coordinator/src/system1/habits.mjs #descentStockGate (per call)'],
		temporary: { retireBy: '2027-01-31', retireTest: 'Off after the scripted night room of 22 Dec (bare bot, food bar 16, no food in the bag, 20 runs each way at 2 places): on, the dig began after 3 to 6 s in 20 of 20 against 21 to 29 s, but 3 of 20 runs were hurt (4 to 8 health, no deaths) against 0 of 20, all three by a skeleton at the same block of one cave the stairs cut into. With a food bar of 5 both ways are the same: the dig itself refuses. Default on once a night room at 5 or more other places shows no more hurt runs than off; else drop it.' } }),
	entry({ name: 'portal.readyCrossing', env: 'MINEAGEN_READY_CROSSING', side: 'coordinator', default: true, parser: OFF_WORD, status: 'default-on',
		reason: 'At a nearby lit portal keep a healthy, protected player on the route when food or outer armour is short. Require extra food with partial armour.',
		readers: ['coordinator/src/skill-fits.mjs routeLine and portalNextStage (per call)', 'coordinator/src/system1/habits.mjs #prepareNetherKit (per walk)', 'coordinator/src/minecraft-agent-workspace.mjs agentInstructions (per workspace)'] }),
	// coordinator/src/skill-fits.mjs doorOn(environment): per call (routeLine, the PORTAL_LIT hint).
	// coordinator/src/system1/habits.mjs #netherKitGate, #portalStockGate: per call.
	// coordinator/src/minecraft-agent-workspace.mjs and goal-spec-translator.mjs: per workspace and per goal.
	entry({ name: 'portal.door', env: 'MINEAGEN_PORTAL_DOOR', side: 'coordinator', default: false, parser: ON_WORD, status: 'experimental',
		reason: 'At a lit Overworld portal the bot crosses with the food it carries: it cooks raw meat it holds when a furnace is at hand, takes one capped try at meat animals in view only when it carries no food, and keeps the full iron and shield check, which lets go after one failed errand. 14 of 14 first frames on 6 Dec were left within 18 minutes for the food floors.',
		readers: ['coordinator/src/skill-fits.mjs doorOn (per call)', 'coordinator/src/system1/habits.mjs #prepareNetherKit, #portalStockGate (per call)', 'coordinator/src/minecraft-agent-workspace.mjs #prepare (per workspace)', 'coordinator/src/goal-spec-translator.mjs (per goal)'] }),
	// Read inside resolveOne for each PREP_RULES member, and by coordinator/src/minecraft-agent-workspace.mjs #prepare.
	entry({ name: 'prep.rulesOff', env: 'MINEAGEN_PREP_RULES_OFF', side: 'coordinator', default: false, parser: ON_WORD, status: 'experimental',
		reason: 'Turns the Nether preparation rules off as one group (stock.foodFloor, stock.portalGate, stock.descentGate, kit.netherEntry, kit.ironTripArmour) and drops the kit sentence from the in-game instructions, for an A/B of the rules together.',
		readers: ['coordinator/src/switches.mjs resolveOne (per call)', 'coordinator/src/minecraft-agent-workspace.mjs #prepare (per workspace)'] }),
	// coordinator/src/kit-habit.mjs kitHabitEnabled(environment): per call.
	entry({ name: 'kit.habit', env: 'MINEAGEN_KIT_HABIT', side: 'coordinator', default: true, parser: OFF_WORD, status: 'default-on',
		reason: 'Keeps a shield, iron armour and food in reach after each obtain; off is the A/B off arm (#32).',
		readers: ['coordinator/src/kit-habit.mjs kitHabitEnabled (per call)'] }),
	// coordinator/src/kit-habit.mjs rekitEnabled(environment): per call. coordinator/src/reflexes.mjs materializeDefault: per call.
	entry({ name: 'kit.rekit', env: 'MINEAGEN_REKIT', side: 'coordinator', default: true, parser: OFF_WORD, status: 'default-on',
		reason: 'Armour from carried iron before a second bucket, armour put on when hurt, and eating with a mob 4+ blocks off when hurt (cautious stance). 40 of 42 deaths in 8 fresh games on main 069e471 had no armour, one with 13 iron carried; off is the A/B off arm.',
		readers: ['coordinator/src/kit-habit.mjs rekitEnabled (per call)', 'coordinator/src/reflexes.mjs materializeDefault (per call)'] }),
	// coordinator/src/kit-habit.mjs ironTripArmourEnabled(environment): per call.
	entry({ name: 'kit.ironTripArmour', env: 'MINEAGEN_IRON_TRIP_ARMOUR', side: 'coordinator', default: true, parser: OFF_WORD, status: 'default-on',
		reason: 'After an iron kit obtain down a mine with no chestplate, the kit habit mines the chestplate\'s 8 iron with the kit\'s own (2.5 min cap, at most one top-up per 5 min) and counts raw iron for armour; in 10 fresh games of 27 Nov, 7 never wore iron and the route\'s chestplate advice was taken 0 of 93 times. off is the A/B off arm.',
		readers: ['coordinator/src/kit-habit.mjs ironTripArmourEnabled (per call)'] }),
	// coordinator/src/kit-habit.mjs tripOverruleEnabled(environment) and native-minecraft-tools.mjs normalizeObtain: per call.
	entry({ name: 'kit.tripOverrule', env: 'MINEAGEN_KIT_TRIP_OVERRULE', side: 'coordinator', default: false, parser: ON_WORD, status: 'experimental',
		reason: 'The iron trip the kit habit runs after an iron kit obtain is named with its price on the route line, and the model can skip it with ironTrip:false on that obtain. In 31 games of 6 and 7 Dec the trip ran after 86 calls (160 min no result reported); 49 of them mined no iron. Off: skipping saves time and costs the chestplate. Practice room (19 Dec, scripted player that always skips when it can, 10 runs a side): the bucket call took 6 s against 31 s, a chestplate was worn at the end in 0 of 10 against 10 of 10, deaths 0 on both sides.',
		readers: ['coordinator/src/kit-habit.mjs tripOverruleEnabled (per call)', 'coordinator/src/native-minecraft-tools.mjs normalizeObtain (per call)'],
		temporary: { retireBy: '2027-01-31', retireTest: 'Decision test on iron-kit obtain wakes down a mine (b2 line C1): the branch skips the trip in at most 10% of answers and abandons the iron work no more often than main plus 6 points; then a paired game batch counts skips and trip minutes per game. The decision test passed in #413 (1 skip in 41 answers, iron work dropped 8 v 8); moved from 31 Dec because the paired games have not been played.' } }),
	// coordinator/src/reflexes.mjs materializeDefault: per call.
	entry({ name: 'reflex.unarmouredFloor', env: 'MINEAGEN_UNARMOURED_FLOOR', side: 'coordinator', default: true, parser: OFF_WORD, status: 'default-on',
		reason: 'A fight with under 6 armour keeps the steady retreat (7) and cover (6) floors instead of the fight 4; in 8 fresh games on main 069e471, 40 of 42 deaths had no armour on. off is the A/B off arm.',
		readers: ['coordinator/src/reflexes.mjs materializeDefault (per call)'] }),
	// coordinator/src/retreat-recovery.mjs finishFirst: per call.
	entry({ name: 'retreat.finishFirst', env: 'MINEAGEN_RETREAT_FINISH', side: 'coordinator', default: true, parser: OFF_WORD, status: 'default-on',
		reason: 'A body chased at low health that can still heal finishes its escape or meal first: for up to 8 s a new fight, a rod hunt or a walk straight into the chaser is refused, and it uses the careful retreat and meal lines at once. Off is as before.',
		readers: ['coordinator/src/retreat-recovery.mjs finishFirst (per call)'] }),
	// coordinator/src/night-cover.mjs nightMoveStop(..., { environment }): per call.
	entry({ name: 'night.cover', env: 'MINEAGEN_NIGHT_COVER', side: 'coordinator', default: true, parser: OFF_WORD, status: 'default-on',
		reason: 'Keeps an unarmoured bot under cover on its first night; off restores the old climb-out for room A/Bs (#117).',
		readers: ['coordinator/src/night-cover.mjs nightMoveStop (per call)'] }),
	// coordinator/src/night-cover.mjs restsFirst(..., { environment }): per call.
	entry({ name: 'respawn.restFirst', env: 'MINEAGEN_RESPAWN_REST', side: 'coordinator', default: true, parser: OFF_WORD, status: 'default-on',
		reason: 'A night respawn with no armour on open ground rests before its first errand; in 8 fresh games on main 069e471, 5 of 42 deaths came from going straight back out after a night respawn. off is the A/B off arm.',
		readers: ['coordinator/src/night-cover.mjs restsFirst (per call)'] }),
	// coordinator/src/think-freeze.mjs thinkFreezeEnabled(environment): once at coordinator start.
	entry({ name: 'clock.thinkFreeze', env: 'MINEAGEN_THINK_FREEZE', side: 'coordinator', default: false, parser: ON_WORD, status: 'diagnostic',
		reason: 'Measurement arm: freezes the world (/tick freeze over RCON) while the model thinks and the body stands idle, to see how much play the model\'s thinking costs. In 31 audited games the body waited on the model for 12.5% of play (180 min) and 17.6% (55 min). Kept as a measuring tool. Its test ran on 10 Dec from a lit-portal save: in 4 games and 5 matched pairs the body stood idle for 0.4 to 1.4% of game time with it on, no freeze lasted over 8.5 s and no game ended frozen. The Nether was reached in 1 of 5 with it and 2 of 5 without, too few to show a difference.',
		readers: ['coordinator/src/think-freeze.mjs thinkFreezeEnabled (once at start)'] }),
	entry({ name: 'turns.paceEmpty', env: 'MINEAGEN_PACE_EMPTY_TURNS', side: 'coordinator', default: false, parser: ON_EXACT, status: 'default-off',
		reason: 'Repeated silence near lava used hundreds of idle turns. Check for delayed orders before enabling slower retries.',
		readers: ['coordinator/src/dynamic-main.mjs createDynamicCoordinator (at startup)'] }),
	// coordinator/src/experience-store.mjs experienceSettings(environment): at startup; an unknown value refuses to start.
	entry({ name: 'experience', env: 'MINEAGEN_EXPERIENCE', side: 'coordinator', default: 'off', parser: oneOf(['off', 'lessons'], 'off'), status: 'experimental',
		reason: 'Lessons from earlier games and this game\'s death review (issue #2 Step 4, #17).',
		readers: ['coordinator/src/experience-store.mjs experienceSettings (startup, throws on an unknown mode)'] }),
	// coordinator/src/experience-store.mjs experienceSettings(environment): at startup, only when experience is on.
	entry({ name: 'experience.frozen', env: 'MINEAGEN_EXPERIENCE_FROZEN', side: 'coordinator', default: false, parser: flag({ token: '1', means: 'on' }), status: 'default-off',
		reason: 'Makes the lesson store read-only, for evaluation rounds (#17).',
		readers: ['coordinator/src/experience-store.mjs experienceSettings (startup)'] }),
	// coordinator/src/reflexes.mjs instinctsEnabled(environment): per call. Instincts.java enabled(): per call.
	// MINEAGEN_INSTINCTS=off (any list without `instincts`) turns both halves off, unless -Dmineagen.instincts=true turns the
	// mod's half back on (either source on is on); -Dmineagen.instincts=false with the variable unset turns only the mod's
	// half off, since the coordinator cannot see the server's -D flags.
	entry({ name: 'instincts', env: 'MINEAGEN_INSTINCTS', property: 'mineagen.instincts', side: 'both', default: true, parser: listHas('instincts', { unset: true }),
		propertyParser: JAVA_GET_BOOLEAN, status: 'default-on',
		reason: 'Issue 2 Step 2 instincts arm: stance, heal, pace, fight-through, weapon and food (#24). All 300 practice rooms x10, 23 Nov: passes 2,786 of 3,203 off against 2,811 of 3,218 on, deaths 75 against 63; one room changed: travel fights through a zombie instead of stopping (#185).',
		readers: ['coordinator/src/reflexes.mjs instinctsEnabled (per call; env only)', 'Instincts.java enabled (per call; property or env)'] }),
	// coordinator/src/system1/habits.mjs #endBucketFirst: per call.
	entry({ name: 'end.bucketHotbar', env: 'MINEAGEN_END_BUCKET_HOTBAR', side: 'coordinator', default: true, parser: OFF_WORD, status: 'default-on',
		reason: 'In the End, a body command from an idle body first swaps a water bucket stored in slots 9-35 onto the hotbar, where the fall catch can place it. off leaves the bucket where it is.',
		readers: ['coordinator/src/system1/habits.mjs #endBucketFirst (per call)'] }),
	// coordinator/src/dragon-fight-facts.mjs endCrystalFact(..., environment): per call.
	entry({ name: 'end.highDescent', env: 'MINEAGEN_END_HIGH_DESCENT', side: 'coordinator', default: true, parser: OFF_WORD, status: 'default-on',
		reason: 'Feet above y75 in the End, the crystal fact adds how to come down a built column: dig_to shaft to the ground, no water poured on the top. In End games, 5 of 6 descents from y95+ died, each after a pour on the top or a sideways dig. off leaves the advice out.',
		readers: ['coordinator/src/dragon-fight-facts.mjs endCrystalFact (per call)'] }),
	// coordinator/src/dragon-fight-facts.mjs rememberEndCrystals(..., environment): per call.
	entry({ name: 'end.crystalGone', env: 'MINEAGEN_END_CRYSTAL_GONE', side: 'coordinator', default: true, parser: OFF_WORD, status: 'default-on',
		reason: 'The mod reports an End crystal it saw blow up, or whose spot it saw empty, as an alive:false row, and the crystal memory counts it destroyed. Before, only the bot\'s own shot results cleared one: in 8 of 16 End games that broke all ten, the fact kept 1-3 crystals standing for the rest of the fight. off ignores those rows.',
		readers: ['coordinator/src/dragon-fight-facts.mjs rememberEndCrystals (per call)'] }),
	// coordinator/src/dragon-fight-facts.mjs dragonFinishFacts(environment): per call.
	entry({ name: 'end.closeWait', env: 'MINEAGEN_END_CLOSE_WAIT', side: 'coordinator', default: true, parser: OFF_WORD, status: 'default-on',
		reason: 'The dragon fight facts advise waiting 7-10 blocks from the fountain, off any breath cloud, instead of 10-15. In 26 Nov End games, landings with the player 6-10 blocks out were hit 30 of 41 times, 10-20 out 3 of 81. off keeps the 10-15 advice.',
		readers: ['coordinator/src/dragon-fight-facts.mjs dragonFinishFacts (per call)'] }),
	// coordinator/src/need-sources.mjs pearlTarget(text, environment): per call.
	entry({ name: 'route.pearlPlan', env: 'MINEAGEN_ROUTE_PEARL_PLAN', side: 'coordinator', default: true, parser: OFF_WORD, status: 'default-on',
		reason: 'Pearl lines count toward the eye plan (15 pearls) or a larger step count, instead of the step\'s own count or 12. A check naming the frame\'s 12 eyes stopped the pearl hunt at 12 while the route asked for 15, and 1 in 5 thrown eyes breaks. off keeps the step count.',
		readers: ['coordinator/src/need-sources.mjs pearlTarget (per call)'] }),
	// ServerTravelController.java shallowShoreEnabled(): per call; property or env.
	entry({ name: 'travel.shallowShore', env: 'MINEAGEN_TRAVEL_SHALLOW_SHORE', property: 'mineagen.travel.shallowShore', side: 'server', default: true,
		parser: flag({ token: 'false', means: 'off', trim: true, anyCase: true }), propertyParser: JAVA_NOT_FALSE_EXACT, status: 'default-on',
		reason: 'In one-deep water the body stands and walks on the bed instead of holding jump and bobbing: the swim out stops over a shallow bank, and navigation jumps only at a step up or against the bank. In 8 fresh games 40 of 47 travel water timeouts (NO_ROUTE, about 39 min) ended bobbing over such a bank; false keeps the held jump.',
		readers: ['ServerTravelController.java shallowShoreEnabled (per call)', 'ServerNavigationController.java jumpPending via shallowShoreEnabled (per call)'] }),
	// ServerRetraceController.java skipBuriedEnabled(): per call; property only.
	entry({ name: 'travel.skipBuried', property: 'mineagen.travel.skipBuried', side: 'server', default: true, parser: JAVA_NOT_FALSE_EXACT, status: 'default-on',
		reason: 'Retrace passes a remembered footstep that is now filled with solid blocks (often its own stair steps placed over an old tunnel) and heads for the next open one. In 8 fresh games 32 of 37 one-minute retrace stalls (about 39 min) had the body 1-6 blocks above a nearby footstep; false keeps aiming at them.',
		readers: ['ServerRetraceController.java skipBuriedEnabled (per call)'] }),
	// ServerTravelController.java GAZE_GUARD: read once at class load.
	entry({ name: 'travel.gazeGuard', property: 'mineagen.travel.gazeGuard', side: 'server', default: true, parser: JAVA_NOT_FALSE_EXACT, status: 'default-on',
		reason: 'travel_to scans, peeks and bridges with its own looks, which skipped the calm-enderman gaze guard its walking legs already have; in a warped forest a scan can meet an enderman\'s eyes and provoke it mid-walk.',
		readers: ['ServerTravelController.java GAZE_GUARD (class load)'] }),
	// ServerTravelController.java ENDERMAN_FIGHT: read once at class load.
	entry({ name: 'travel.endermanFight', property: 'mineagen.travel.endermanFight', side: 'server', default: true, parser: JAVA_NOT_FALSE_EXACT, status: 'default-on',
		reason: 'An angry enderman that hits or closes on the body during travel_to is fought there (sword or axe, health above minHealth and one of its hits) instead of stopping the trip, so the body does not stand still through the next model turn while it keeps hitting.',
		readers: ['ServerTravelController.java ENDERMAN_FIGHT (class load)'] }),
	// ServerFightUntilController.java CHARGE_GUARD: static final, class load.
	entry({ name: 'fight.chargeGuard', property: 'mineagen.fight.chargeGuard', side: 'server', default: true, parser: JAVA_NOT_FALSE_EXACT, status: 'default-on',
		reason: 'Raises the shield before a charged blaze\'s volley; false is the fixture A/B off arm.',
		readers: ['ServerFightUntilController.java CHARGE_GUARD (class load)'] }),
	// ServerFightUntilController.java RECOVER: static final, class load.
	entry({ name: 'fight.recover', property: 'mineagen.fight.recover', side: 'server', default: true, parser: JAVA_NOT_FALSE_EXACT, status: 'default-on',
		reason: 'Backs off to heal during a fight; false is the fixture A/B off arm.',
		readers: ['ServerFightUntilController.java RECOVER (class load)'] }),
	// ServerActionExecutor.java FLOOR_LAVA_GUARD: static (tests reassign it), class load.
	entry({ name: 'dig.floorLavaGuard', property: 'mineagen.dig.floorLavaGuard', side: 'server', default: true, parser: JAVA_NOT_FALSE_EXACT, status: 'default-on',
		reason: 'break_block never breaks the floor under the feet with lava heard or seen at it, even with acceptLavaRisk; 1 of 7 lava deaths in 8 fresh games dropped into a pool that way.',
		readers: ['ServerActionExecutor.java FLOOR_LAVA_GUARD (class load)'] }),
	// ReflexActions.java LeaveFire.PLUG_INFLOW: static (tests reassign it), class load.
	entry({ name: 'reflex.plugInflow', property: 'mineagen.reflex.plugInflow', side: 'server', default: true, parser: JAVA_NOT_FALSE_EXACT, status: 'default-on',
		reason: 'Before stepping back from lava seen coming, the lava reflex puts one block in the cell it flows in through; 1 of 7 lava deaths in 8 fresh games backed off a dug-into flow that then followed it.',
		readers: ['ReflexActions.java LeaveFire.PLUG_INFLOW (class load)'] }),
	// FarSight.java SPAWNER_PLATFORM: static final, class load.
	entry({ name: 'perception.spawnerPlatform', property: 'mineagen.perception.spawnerPlatform', side: 'server', default: true, parser: JAVA_NOT_FALSE_EXACT, status: 'default-on',
		reason: 'Far sight names a fortress\'s raised spawner platform (structure "nether fortress spawner platform") when a clear line reaches one of its generated blocks within 64 blocks, and the spawner search walks to it. In 26 fortress-entry games 13 never saw the spawner (closest 9.5-34 m) and the rest saw it only at 3-7 m: the platform floor hides it from the bridges below. false drops the rows.',
		readers: ['FarSight.java SPAWNER_PLATFORM (class load)'] }),
	// SpawnerHold.java ENABLED: static final, class load.
	entry({ name: 'fight.spawnerHold', property: 'mineagen.fight.spawnerHold', side: 'server', default: true, parser: JAVA_NOT_FALSE_EXACT, status: 'default-on',
		reason: 'Holds a blaze spawner from a roofed cell; staged fortress runs lost 12 of 28 deaths to wither skeletons on open decks (#89).',
		readers: ['SpawnerHold.java ENABLED (class load)'] }),
	// SpawnerHold.java OPEN_FIGHT: static final, class load.
	entry({ name: 'fight.spawnerHoldOpen', property: 'mineagen.fight.spawnerHoldOpen', side: 'server', default: true, parser: JAVA_NOT_FALSE_EXACT, status: 'default-on',
		reason: 'Fights in the open and walls in only to heal; real fortress room: the open fight kept 39 rods in 9 runs, the cell fight 7 (#89).',
		readers: ['SpawnerHold.java OPEN_FIGHT (class load)'] }),
	entry({ name: 'fight.spawnerKillBox', property: 'mineagen.fight.spawnerKillBox', side: 'server', default: true, parser: JAVA_NOT_FALSE_EXACT, status: 'default-on',
		reason: 'Lures blazes to a two-high spawner shelter, kills them in melee from the doorway, and waits in cover for the next wave.',
		readers: ['SpawnerHold.java KILL_BOX (class load)'] }),
	entry({ name: 'fight.blazeSurvival', env: 'MINEAGEN_BLAZE_SURVIVAL', property: 'mineagen.fight.blazeSurvival', side: 'both', default: true,
		parser: flag({ token: 'false', means: 'off', trim: true, anyCase: true }), propertyParser: JAVA_NOT_FALSE_EXACT, status: 'default-on',
		reason: 'Blaze fights use cover before a low-health hand-back and step away from the spawner after securing the rod quota.',
		readers: ['ServerFightUntilController.java BLAZE_SURVIVAL (class load)', 'ServerSpawnerHoldController.java tick (per tick)', 'coordinator/src/skill-fits.mjs routeLine (per call)'] }),
	// WarpedForestHunt.java enabled: static (tests reassign it), class load.
	entry({ name: 'fight.forestHunt', property: 'mineagen.fight.forestHunt', side: 'server', default: false, parser: JAVA_GET_BOOLEAN, status: 'default-off',
		reason: 'Forest-walking pearl hunt: ended 22 of 40 forest hunts with a pearl against 13, but died in 9 against 4 (#78).',
		readers: ['WarpedForestHunt.java enabled (class load)'] }),
	// ServerFightUntilController.java SHELTER_STARE: static, class load (tests reassign it).
	entry({ name: 'fight.shelterStare', property: 'mineagen.fight.shelterStare', side: 'server', default: false, parser: JAVA_GET_BOOLEAN, status: 'default-off',
		reason: 'A roofed enderman hunt provokes calm endermen up to 64 blocks off, one at a time, from just outside its shelter and kills them at the doorway, instead of waiting 30 s for one to wander within 24 blocks. On the five warped-forest save points main built the shelter and handed back NO_TARGET_SEEN with 0 kills in 5 (9 Dec smoke). Stays off with the five hop switches below. Tested with them as one set in warped-forest pearl rooms with a scripted player (#427, five batches, 250 games a side): an enderman killed without dying in 111 of 250 on against 27 of 250 off, pearls held 127 against 18, deaths 10 against 11. The one long game with the AI playing (17 Dec, no off side) gave 22 roofed hunts, 4 endermen killed, 1 pearl and 1 death to an enderman. Turn the set on only after paired games with the AI playing show more pearls and no more deaths.',
		readers: ['ServerFightUntilController.java SHELTER_STARE (class load)'] }),
	// ServerFightUntilController.java HUNT_HOP: static, class load (tests reassign it).
	entry({ name: 'fight.huntHop', property: 'mineagen.fight.huntHop', side: 'server', default: false, parser: JAVA_GET_BOOLEAN, status: 'default-off',
		reason: 'A roof-asked enderman hunt with no enderman seen for 30 s hops up to 6 times to ground it already walked or saw standable, toward the last enderman seen or heard, and hunts from there, instead of handing back NO_TARGET_SEEN. On the warped-forest save points 55% of hunting time was standing with no enderman seen or heard (10 Dec cause look). Stays off: see fight.shelterStare for the numbers of the whole set.',
		readers: ['ServerFightUntilController.java HUNT_HOP (class load)'] }),
	// ServerFightUntilController.java HUNT_HOP_WIDE: static, class load (tests reassign it).
	entry({ name: 'fight.huntHopWide', property: 'mineagen.fight.huntHopWide', side: 'server', default: false, parser: JAVA_GET_BOOLEAN, status: 'default-off',
		reason: 'With fight.huntHop: hops that moved under 2 blocks do not count against the 6-hop cap (12 tries in all), and with no new ground left the spots already hunted from are fair again. In the first hop rooms 91 of 157 hop calls ended with no known ground to hop to. Stays off: see fight.shelterStare for the numbers of the whole set.',
		readers: ['ServerFightUntilController.java HUNT_HOP_WIDE (class load)'] }),
	// ServerFightUntilController.java HUNT_HOP_SOUND: static, class load (tests reassign it).
	entry({ name: 'fight.huntHopSound', property: 'mineagen.fight.huntHopSound', side: 'server', default: false, parser: JAVA_GET_BOOLEAN, status: 'default-off',
		reason: 'With fight.huntHop: sound hops read enderman sounds by their sound id (minecraft:entity.enderman.*, not hurt or death, not within 6 blocks). Mob sounds mostly arrive with no entity attached, so the first hop rooms made 0 sound hops of 405. Stays off: see fight.shelterStare for the numbers of the whole set.',
		readers: ['ServerFightUntilController.java HUNT_HOP_SOUND (class load)'] }),
	// ServerFightUntilController.java HOP_SHELTER_RETURN: static, class load (tests reassign it).
	entry({ name: 'fight.hopShelterReturn', property: 'mineagen.fight.hopShelterReturn', side: 'server', default: false, parser: JAVA_GET_BOOLEAN, status: 'default-off',
		reason: 'With fight.huntHop: a hop cut short by an enderman goes back into the standing shelter it left (within 16 blocks) or builds one where it stands, and a shelter that fails to build hops on instead of the open-ground fight. In the first hop rooms 3 of 5 enderman deaths fought on open ground after a roof failed or a hop was cut short. Stays off: see fight.shelterStare for the numbers of the whole set.',
		readers: ['ServerFightUntilController.java HOP_SHELTER_RETURN (class load)'] }),
	// ServerFightUntilController.java HOP_FIRM_SITE: static, class load (tests reassign it).
	entry({ name: 'fight.hopFirmSite', property: 'mineagen.fight.hopFirmSite', side: 'server', default: false, parser: JAVA_GET_BOOLEAN, status: 'default-off',
		reason: 'With fight.huntHop: a hop-hunt with no firm shelter site near (walls on seen ground, doorway and the cell past it walkable) hops to new ground before building instead of walling itself in where it stands. In the fifth hop rooms 85 of 92 hops that never left their cell started inside a half-built shelter whose walls covered the way in and whose doorway faced a drop. Stays off: see fight.shelterStare for the numbers of the whole set.',
		readers: ['ServerFightUntilController.java HOP_FIRM_SITE (class load)'] }),
	// ServerFightUntilController.java fullIds(): per fight call.
	entry({ name: 'fight.fullIds', property: 'mineagen.fight.fullIds', side: 'server', default: true, parser: JAVA_NOT_FALSE_EXACT, status: 'default-on',
		reason: 'fight_until keeps the mob and item ids it was given in full ("ender_pearl" -> "minecraft:ender_pearl"), so forest mode and drop pickup match bare ids from the model.',
		readers: ['ServerFightUntilController.java fullIds (per call)'] }),
	// UnreachableTargets.java fromProperty(): per fight call.
	entry({ name: 'fight.skipUnreachable', property: 'mineagen.fight.skipUnreachable', side: 'server', default: true, parser: JAVA_NOT_FALSE_EXACT, status: 'default-on',
		reason: '21 Nov room benchmark: the unreachable-enderman room passed 0 of 10 off and 10 of 10 on (added off in #39).',
		readers: ['UnreachableTargets.java fromProperty (per call)'] }),
	// KillSighting.java enabled(): per call.
	entry({ name: 'killPosition', property: 'mineagen.killPosition', side: 'server', default: true, parser: flag({ token: 'false', means: 'off', trim: true, anyCase: true }), status: 'default-on',
		reason: 'Sends where a seen kill died; false withholds it from the wire as an A/B arm (#25).',
		readers: ['KillSighting.java enabled (per call)'] }),
	// CombatBailout.java holdRetreat: static, class load (tests reassign it).
	entry({ name: 'fight.holdBailRetreat', env: 'MINEAGEN_HOLD_BAIL_RETREAT', side: 'server', default: true, parser: OFF_WORD, status: 'default-on',
		reason: 'A hold-ground fight (pursue:false) that bails out at low health backs away on open ground outside the End instead of standing still in reach until the next model turn (why-deaths report on 8 fresh games). off is the A/B off arm.',
		readers: ['CombatBailout.java holdRetreat (class load)'] }),
	// ServerRestController.java softGround: static, class load (tests reassign it); ServerActionExecutor.java shelterBlock reads it.
	entry({ name: 'rest.softGround', env: 'MINEAGEN_REST_SOFT_GROUND', side: 'server', default: true, parser: OFF_WORD, status: 'default-on',
		reason: 'rest digs its hole through mud, sand and gravel and roofs with mud; in 8 fresh games on main 069e471 a swamp respawn failed rest 3 times on mud and sand at night, then died. off is the A/B off arm.',
		readers: ['ServerRestController.java softGround (class load)'] }),
	// ReflexActions.java SprintAway.creeperGuard: static, class load (tests reassign it).
	entry({ name: 'creeper.guard', env: 'MINEAGEN_CREEPER_GUARD', side: 'server', default: true, parser: OFF_WORD, status: 'default-on',
		reason: 'Cornered by a lit creeper with no safe heading, the creeper run raises a shield toward it, or hits it back with none, instead of failing; fresh game g6 died to one blast in a dead-end tunnel with a shield carried. off is the A/B off arm.',
		readers: ['ReflexActions.java creeperGuard (class load)'] }),
	// ReflexEngine.java holdRun: static, class load (tests reassign it).
	entry({ name: 'reflex.holdRun', env: 'MINEAGEN_REFLEX_HOLD_RUN', side: 'server', default: true, parser: OFF_WORD, status: 'default-on',
		reason: 'Retreat, cover and defend finish their run (10 s at most) before any model command takes the body, as lava, air and creeper do. In 21 of 42 deaths of 8 fresh games on main 069e471 the next command ended one mid-run; off is the A/B off arm.',
		readers: ['ReflexEngine.java holdRun (class load)'] }),
	// ReflexScheduler.java eatThrough: static, class load (tests reassign it).
	entry({ name: 'reflex.eatThrough', env: 'MINEAGEN_EAT_THROUGH', side: 'server', default: true, parser: OFF_WORD, status: 'default-on',
		reason: 'The eat stance keeps eating under a model command instead of sleeping through it; in 8 fresh games on main 069e471 about 19 of 31 deaths read had no food eaten, several with food carried. off is the A/B off arm.',
		readers: ['ReflexScheduler.java eatThrough (class load)'] }),
	// ReflexActions.java Defend.throwRoom: static, class load (tests reassign it).
	entry({ name: 'reflex.throwRoom', env: 'MINEAGEN_THROW_ROOM', side: 'server', default: true, parser: OFF_WORD, status: 'default-on',
		reason: 'In a melee fight a run from melee, or a walk back, stops with 4 cells of floor ahead of a lethal edge (a hit\'s measured 2.7-block throw, rounded up, and one) instead of running to a dead end; the step in off an edge keeps the 1.4-block melee shove. Traced Nether fight rooms: all 15 falls into lava came within 1.5 s of a hit, 11 after a run to the walkway\'s end. off is the A/B off arm.',
		readers: ['ReflexActions.java Defend.throwRoom (class load)'] }),
	// ServerActionExecutor.java LANDING_CHECK: static, class load.
	entry({ name: 'dig.landingCheck', env: 'MINEAGEN_DIG_LANDING_CHECK', side: 'server', default: true, parser: OFF_WORD, status: 'default-on',
		reason: 'Breaking the only block under the feet needs a landing that is seen and survivable, in every dimension; off asks only where water evaporates, as main did before.',
		readers: ['ServerActionExecutor.java LANDING_CHECK (class load)'] }),
	// ReflexActions.java RETREAT_SHIELD: static, class load.
	entry({ name: 'reflex.retreatShield', env: 'MINEAGEN_RETREAT_SHIELD', side: 'server', default: true, parser: OFF_WORD, status: 'default-on',
		reason: 'The low-health retreat opens behind a held shield while an archer can hit it, then runs; off turns and runs at once, as main did before.',
		readers: ['ReflexActions.java RETREAT_SHIELD (class load)'] }),
	// ServerTravelController.java DIRECT_PILLAR: static, class load.
	entry({ name: 'travel.directPillar', env: 'MINEAGEN_TRAVEL_DIRECT_PILLAR', side: 'server', default: true, parser: OFF_WORD, status: 'default-on',
		reason: 'A travel_to goal straight overhead pillars or digs a staircase up on the spot; off picks a horizontal build direction first, as main did before.',
		readers: ['ServerTravelController.java DIRECT_PILLAR (class load)'] }),
	// ServerItemPickupController.java ROD_STEP: static, class load.
	entry({ name: 'pickup.rodStep', env: 'MINEAGEN_ROD_STEP', side: 'server', default: true, parser: OFF_WORD, status: 'default-on',
		reason: 'pick_up_item takes one seen, safe block step down to a landed blaze rod; off never leaves the deck level for a rod, as main did before.',
		readers: ['ServerItemPickupController.java ROD_STEP (class load)'] }),
	// Watcher.java enabled(): per call.
	entry({ name: 'watch', property: 'mineagen.watch', side: 'server', default: false, parser: flag({ token: 'true', means: 'on', trim: true, anyCase: true }), status: 'diagnostic',
		reason: 'Writes the arena-watch progress and danger logs the quality reports read; off on players\' servers because it scans the world every few ticks.',
		readers: ['Watcher.java enabled (per call)'] }),
	// ReflexScheduler.java rearmTicks(): per disable; property or env.
	entry({ name: 'end.strikeRearm', env: 'MINEAGEN_END_STRIKE_REARM', property: 'mineagen.end.strikeRearm', side: 'server', default: true,
		parser: flag({ token: 'false', means: 'off', trim: true, anyCase: true }), propertyParser: JAVA_NOT_FALSE_EXACT, status: 'default-on',
		reason: 'The dragon head strike rests 10 s after four failed tries in a row instead of staying off for the game; 10 of 20 End games lost it, 3 from the start.',
		readers: ['ReflexScheduler.java rearmTicks (per disable)'] }),
	// ReflexScheduler.java rearmTicks(): per disable; property or env.
	entry({ name: 'reflex.defaultRearm', env: 'MINEAGEN_REFLEX_DEFAULT_REARM', property: 'mineagen.reflex.defaultRearm', side: 'server', default: true,
		parser: flag({ token: 'false', means: 'off', trim: true, anyCase: true }), propertyParser: JAVA_NOT_FALSE_EXACT, status: 'default-on',
		reason: 'A coordinator default reflex rests 60 s after the loop limits switch it off instead of staying off for the game; the End edge step-away was lost in 14 of 24 End games.',
		readers: ['ReflexScheduler.java rearmTicks (per disable)'] }),
	// coordinator/src/native-tool-runtime.mjs #considerReflexes: per sample.
	entry({ name: 'reflex.respawnRearm', env: 'MINEAGEN_REFLEX_RESPAWN_REARM', side: 'coordinator', default: true, parser: OFF_EXACT, status: 'default-on',
		reason: 'The book never saw a dead sample (not ready), so an AI switch-off of a default reflex outlived the death: 2 of 7 recorded drownings had the air reflex off in a later life. On by default: it restores the re-arm the book already does after a death.',
		readers: ['coordinator/src/native-tool-runtime.mjs #considerReflexes (per sample)'] }),
	// coordinator/src/reflexes.mjs ReflexBook #syncLastBreath: per rule change and per sample.
	entry({ name: 'reflex.airLastBreath', env: 'MINEAGEN_REFLEX_AIR_LAST_BREATH', side: 'coordinator', default: false, parser: ON_EXACT, status: 'default-off',
		reason: 'The model could only keep the air reflex or switch it off, and off meant no rise at all: 4 of 7 recorded drownings had it switched off. On, a switch-off quiets only the early rise; a last-breath rise at 1 bubble stays.',
		readers: ['coordinator/src/reflexes.mjs ReflexBook #lastBreathOn (per rule change and per sample)'] }),
	// ReflexActions.java SwimUp: per call, property or env.
	entry({ name: 'reflex.airCeiling', env: 'MINEAGEN_REFLEX_AIR_CEILING', property: 'mineagen.reflex.airCeiling', side: 'server', default: true,
		// Keep the tested interpretation of every explicit value. Only an absent setting changes.
		parser: Object.freeze({ ...ON_WORD, unset: true }),
		propertyParser: JAVA_GET_BOOLEAN, status: 'default-on',
		reason: 'When low on air under a flooded roof, the bot can swim down through a known dry doorway or search sideways for air instead of diving back to a submerged breath.',
		readers: ['ReflexActions.java SwimUp (per call)'],
		temporary: { retireBy: '2027-01-31', retireTest: 'Keep it if paired air-rise rooms show fewer drownings under flooded ceilings and no loss of successful rises in open water.' } }),
	// coordinator/src/schema.mjs validateAction travel_to, ProtocolCodec.java travel_to and ServerActionExecutor.java
	// retrace: per call; property or env.
	entry({ name: 'travel.retraceFightThrough', env: 'MINEAGEN_TRAVEL_RETRACE_FIGHT_THROUGH', property: 'mineagen.travel.retraceFightThrough', side: 'both', default: false,
		parser: ON_WORD, propertyParser: JAVA_GET_BOOLEAN, status: 'default-off',
		reason: 'The walking legs of a retrace take fightThrough as a plain trip does (and fight beatable mobs when it is unset and instincts are on); off keeps the schema and codec refusal and legs that stop for any hostile. Stays off: nothing yet shows it helps with the AI playing. Scripted walk rooms with a zombie on the trail (19 Dec, two courses, 10 runs a side each): arrived 10 of 10 on against 0 of 10 off in both, deaths 0 of 20 on both sides, with damage resistance on. The AI has only played a narrower version (one ordinary zombie, Overworld only), in 10 matched pairs: home in 5 of 10 on and 5 of 10 off, deaths 0 on both sides. The Nether and groups of mobs were never tested.',
		readers: ['coordinator/src/schema.mjs validateAction (per call; env only)', 'ProtocolCodec.java validate travel_to (per call; property or env)', 'ServerActionExecutor.java retrace (per call; property or env)'] }),
	// ServerTravelController.java cutBambooEnabled(): per call; property or env.
	entry({ name: 'travel.cutBamboo', env: 'MINEAGEN_TRAVEL_CUT_BAMBOO', property: 'mineagen.travel.cutBamboo', side: 'server', default: true,
		parser: Object.freeze({ ...ON_WORD, unset: true }),
		propertyParser: JAVA_GET_BOOLEAN, status: 'default-on',
		reason: 'A walk that has stalled (feet moved under a block in 10 s, nothing placed or mined) with bamboo stalks on its path breaks those stalks at their base one at a time, aiming at the stalk itself, then plans again, as a player cuts through a bamboo jungle; nothing else about the walk changes. A stalk stands off the middle of its block, and the tunnel step aimed at the block middle and never swung. Bamboo crossing room (10 Dec, 10 runs each): main stood still in 9 of 10, on crossed 10 of 10, deaths 0 v 0. Again on 22 Dec against that day\'s main: 10 of 10 stood still, 10 of 10 crossed, deaths 0 v 0.',
		readers: ['ServerTravelController.java cutBambooEnabled (per call)'],
		temporary: { retireBy: '2027-01-10', retireTest: 'On by default since 22 Dec on the crossing room alone. Keep it if paired fresh games show no drop in progress or rise in deaths, then remove the switch.' } }),
	// ServerTravelController.java handPassageEnabled() reads the property or environment on each call.
	entry({ name: 'travel.handPassage', env: 'MINEAGEN_TRAVEL_HAND_PASSAGE', property: 'mineagen.travel.handPassage', side: 'server', default: true,
		// Keep the tested interpretation of every explicit value. Only an absent setting changes.
		parser: Object.freeze({ ...ON_WORD, unset: true }),
		propertyParser: JAVA_GET_BOOLEAN, status: 'default-on',
		reason: 'After losing its last pickaxe in the Nether, the bot can clear a short netherrack or basalt wall by hand to keep travelling. No-pick wall rooms (one build, off v on, 10 pairs each): crossed 0/20 off v 20/20 on, deaths 0 v 0.',
		readers: ['ServerTravelController.java handPassageEnabled (per call)'],
		temporary: { retireBy: '2027-01-10', retireTest: 'Compare paired Nether trips without a pickaxe. Keep the rule if more trips reach the far side of the wall without increasing lava contact or deaths.' } }),
	// ServerDigController.java heardLavaEnabled(): per call.
	entry({ name: 'search.heardLava', env: 'MINEAGEN_SEARCH_HEARD_LAVA', property: 'mineagen.search.heardLava', side: 'server', default: true,
		parser: flag({ token: 'false', means: 'off', trim: true, anyCase: true }), propertyParser: JAVA_NOT_FALSE_EXACT, status: 'default-on',
		reason: 'A dig_to that stops on seeing lava turns toward lava it has heard within 24 blocks, level with or below the feet: level, it tunnels; lower, it takes stairs down. It drops a heard source once it stands within 2 blocks of it or stops closing on it. In 6 of 12 fresh games of 6 Dec the pool the bot later used was heard first, 1.5 to 28 min before it was found, while the dig went another way. Heard-lava rooms (11 Dec, 10 runs each, five recorded spots): lava reached 0 of 50 off v 30 of 50 on (three spots 0/10 v 10/10), deaths 0 v 0, lava contact 0 v 0. Three spots again on 18 Dec, twice: 0 of 30 off v 30 of 30 and 0 of 30 v 29 of 30 on; one death on (lava flowed into the search tunnel while it stood for a zombie, and the lava reflex saw no dry footing to step to). Six-switch check (18-19 Dec, all six on v off, same code both arms, practice rooms with no model): stage rooms portal-lava 562/740 v 560/740, iron-kit 347/370 v 341/370, travel 155/158 v 157/159; no stage lower. false is the A/B off arm.',
		readers: ['ServerDigController.java heardLavaEnabled (per call)'],
		temporary: { retireBy: '2027-01-31', retireTest: 'On by default since 19 Dec. Keep it if a paired fresh-game check shows no rise in lava deaths and the heard-lava rooms stay at 1 death or fewer in 40; then drop this label.' } }),
	// ServerDigController.java heardLavaOpenEnabled(): per call.
	entry({ name: 'dig.heardLavaOpen', env: 'MINEAGEN_DIG_HEARD_LAVA_OPEN', property: 'mineagen.dig.heardLavaOpen', side: 'server', default: true,
		parser: flag({ token: 'false', means: 'off', trim: true, anyCase: true }), propertyParser: JAVA_NOT_FALSE_EXACT, status: 'default-on',
		reason: 'A level dig_to tunnel that is not a lava search, carrying a block to plug with, breaks a block whose only lava is heard beside it (not above it, not below the feet) instead of ending LAVA_AHEAD; the lava the opening shows is plugged as before, and the dig then goes on; a level tunnel that plugs lava it sees goes on the same way. Lava seen on three or more sides of the plug is a lake and still ends the leg. Lava heard above, stairs and shafts down (they plug and stop) and lava searches are unchanged; until 18 Dec stairs and shafts also dug on after a plug, wider than this text said. Stronghold wall room (18 Dec, twice 10 a side): reached 0 of 10 off v 10 of 10 on both times, deaths 0 v 0, lava contact 0 v 0; level-tunnel dig rooms plug and dig on with 0 deaths, 0 lava contact, 0 damage, and the shaft and stairs rooms stop as before. Six-switch check (18-19 Dec, all six on v off, same code both arms, practice rooms with no model): stage rooms portal-lava 562/740 v 560/740, iron-kit 347/370 v 341/370, travel 155/158 v 157/159; no stage lower. false is the A/B off arm.',
		readers: ['ServerDigController.java heardLavaOpenEnabled (per call)'],
		temporary: { retireBy: '2027-01-31', retireTest: 'On by default since 19 Dec. Keep it if a paired fresh-game check shows no rise in lava deaths or burns; then drop this label.' } }),
	// PoolMemory.java enabled(): per call.
	entry({ name: 'pool.sharedMemory', env: 'MINEAGEN_POOL_SHARED_MEMORY', property: 'mineagen.pool.sharedMemory', side: 'server', default: true,
		parser: Object.freeze({ ...ON_WORD, unset: true }), propertyParser: JAVA_GET_BOOLEAN, status: 'default-on',
		reason: 'build, cast_obsidian and dig_to write the lava sources they see to one memory (60 min), and build nether_portal and cast_obsidian look at the nearest again (turn, walk nearer, open the blocks in the way) before they end with no lava. Lava is taken only once it is in view; a spot seen without lava is dropped. In 24 recorded games (22 Dec) 15 orders in 8 games ended with no lava while lava seen earlier was still there; it may have cost the portal in 1 of them. Practice rooms with the pool shut behind rock (22 Dec, no AI calls): frame or portal made in 17 of 24 with it on, 0 of 24 off, no damage in either. off is the A/B off arm.',
		readers: ['PoolMemory.java enabled (per call)'],
		temporary: { retireBy: '2027-01-31', retireTest: 'On by default since 22 Dec. Keep it if a paired fresh-game check shows no rise in lava deaths or burns; then drop this label.' } }),
	// ReflexActions.java LeaveFire.cutStepEnabled(): per call.
	entry({ name: 'reflex.lavaCutStep', env: 'MINEAGEN_REFLEX_LAVA_CUT_STEP', property: 'mineagen.reflex.lavaCutStep', side: 'server', default: true,
		parser: flag({ token: 'false', means: 'off', trim: true, anyCase: true }), propertyParser: JAVA_NOT_FALSE_EXACT, status: 'default-on',
		reason: 'In lava with no landing it can climb to (the only one seen is two up, none is seen, or half a second of swimming closes no distance), the lava reflex makes one: it puts a held block into the lava beside it and climbs onto it, or with no block or no face to place on mines a two-high step into the wall beside it; then it walks off clear of the pool, and it keeps the body from the model until it is out. Portal-pool practice rooms from recorded deaths: 0 of 30 died with it on against 11 of 30 on main, all of the gap in one pool shape (one deep under a landing two up). false is the A/B off arm.',
		readers: ['ReflexActions.java LeaveFire.cutStepEnabled (per call)'],
		temporary: { retireBy: '2027-01-31', retireTest: 'The one-mob portal-pool rooms (a magma cube or ghast beside the pool): no more deaths with it on than off; then make it permanent.' } }),
	// KillDropCollector.java junkRoom(): per call.
	entry({ name: 'body.junkRoom', env: 'MINEAGEN_JUNK_ROOM', property: 'mineagen.body.junkRoom', side: 'both', default: true,
		parser: Object.freeze({ ...ON_WORD, unset: true }), propertyParser: JAVA_GET_BOOLEAN, status: 'default-on',
		reason: 'With a full bag, dig_to and travel_to without a discard list leave dug stone, dirt and gravel on the ground, and dig_to, travel_to, mine_vein and pick_up_item throw up to two stacks of those for a drop worth having, as loot pickup already does; an ore vein throws them on its walk to the drops. 16 building blocks, 64 cobblestone or cobbled deepslate, and 16 gravel until there is flint always stay, and so does the stone an obtain order is collecting (its keep list), also on the searches inside the order. One spare stack is promised to one drop only, and a dig that ends beside a promised drop waits up to 2 s for it. In 24 full games on main (18 to 22 Dec) 180 orders ended on a full bag, about 7 a game, while the bag held stacks of plain stone.',
		readers: ['KillDropCollector.java junkRoom (per call)', 'coordinator/src/obtain-runner.mjs (per obtain: names the stone its order collects)', 'coordinator/src/find-search.mjs (per dig or walk of a search: leaves the choice to the body)'],
		temporary: { retireBy: '2027-01-31', retireTest: 'On by default since 22 Dec. Keep it if full games end fewer orders on a full bag than the 7 a game before, with none short of stone it threw; then drop the switch.' } }),
	// coordinator/src/observation-facts.mjs mergePlannerRequest: per merge.
	entry({ name: 'wake.respawnLead', env: 'MINEAGEN_WAKE_RESPAWN_LEAD', side: 'coordinator', default: false, parser: ON_WORD, status: 'experimental',
		reason: 'A queued respawn wake keeps its name over a later routine wake of the same priority, as a dimension change does, so the next turn opens with the respawn lead (where the drops lie, their compass heading and the ground round them out of sight). The model presses respawn inside its own turn, so the respawn wake waits for that turn to end; in the 20 Dec games a routine wake replaced it after 8 of 8 such respawns and 0 of 17 respawns showed the lead. The death spot, distance and lost items still arrived through the pending re-read.',
		readers: ['coordinator/src/observation-facts.mjs mergePlannerRequest (per merge)'],
		temporary: { retireBy: '2027-01-31', retireTest: 'Death-recovery rooms with it on against off: walk-backs reaching the drops no lower, and the first turn after a respawn shows the lead; then default on.' } }),
	// coordinator/src/dynamic-main.mjs codexLaunchSwitches(): once per coordinator start; the launch profile carries it to Codex.
	entry({ name: 'codex.longExecYield', env: 'MINEAGEN_CODEX_LONG_EXEC_YIELD', side: 'coordinator', default: false, parser: ON_WORD, status: 'default-off',
		reason: 'Sol reaches our tools through a Codex exec script, which hands back "Script running" after 30 s and then the model pays a wait call every 10 s until the step ends. On, Codex launches with a yield longer than the longest step limit, so a step result comes back in one reply; a steer still interrupts the script at once. 10 full games of 20 Dec: 826 such hand-backs, after which the model waited 486 times, ended its turn 244 times (about 223 step results were then dropped) and made some other reply 96 times (2 of them a tool call the coordinator saw); up to 14% of model calls.',
		readers: ['coordinator/src/dynamic-main.mjs codexLaunchSwitches (once per coordinator start)'],
		temporary: { retireBy: '2027-01-31', retireTest: 'Paired full games, on against off: model calls per game-minute fall and progress and deaths do not get worse; then default on.' } }),
	entry({ name: 'orders.ledger', env: 'MINEAGEN_ORDERS_LEDGER', side: 'coordinator', default: false, parser: ON_WORD, status: 'experimental',
		reason: 'The order ledger keeps each do_step the model began and files every one something else stopped (danger, night, an ore lead, a stall stop, an escape, a death or a failed turn) with who stopped it, why and how far it got; it outlives a failed turn, a session refresh and a death. The view then carries stoppedOrder, the oldest one the model has not named again, once it has begun 2 other steps without it (at most 5 minutes old, before a third; a walk refused at water or lava is a plain failure). In the 20 Dec games 387 plan orders were cut and 80 never picked up again, about 21 really dropped by a hand read of 15; a stopped order was echoed once and forgotten.',
		readers: ['coordinator/src/order-ledger.mjs beginStep (per step), view (per view)'],
		temporary: { retireBy: '2027-01-31', retireTest: 'Interrupt rooms or a paired from-scratch set with it on against off: fewer stopped orders never picked up again and walk-backs to the drops no lower; then default on.' } }),
	// coordinator/src/skill-jobs.mjs SkillJobs.start: per obtain or find call.
	entry({ name: 'skills.backgroundJobs', env: 'MINEAGEN_SKILLS_BACKGROUND_JOBS', side: 'coordinator', default: false, parser: ON_WORD, status: 'default-off',
		reason: 'An obtain or find step returns RUNNING at once and runs on as a background job; its end wakes the model with the result the call would have returned, as a background step\'s end does. Off, the call holds the model until the job ends. 10 recorded games: these calls ran a median 86 s (up to 15 min), the model sat inside one for 589 of about 1,798 game-minutes and only 3 inputs reached it then, and 181 results of jobs past 30 s were dropped once the exec yield had ended the turn.',
		readers: ['coordinator/src/skill-jobs.mjs SkillJobs.start (per obtain or find call)'],
		temporary: { retireBy: '2027-01-31', retireTest: 'Paired full games, on against off: fewer dropped step results and more inputs reaching the model during obtain and find, with progress and deaths no worse; then default on.' } }),
	// coordinator/src/skill-jobs.mjs SkillJobs.start: per obtain or find call, read with skills.backgroundJobs.
	entry({ name: 'skills.modelOwnsJobStops', env: 'MINEAGEN_SKILLS_MODEL_OWNS_JOB_STOPS', side: 'coordinator', default: false, parser: ON_WORD, status: 'default-off',
		reason: 'With skills.backgroundJobs on, a background obtain or find no longer ends itself for a mob or for night (and the danger steer for a mob no longer cuts it): the model is woken once per episode with what happened (danger urgent, night ordinary) and decides whether to stop it, fight, flee or let it run. Lava, fire, air, falls, clouds, low-health and reflex-hold stops, and their steers, still end it. 10 recorded games: obtain and find stopped themselves 80 times for danger and 61 times for night, choices the model never made.',
		readers: ['coordinator/src/skill-jobs.mjs SkillJobs.start (per obtain or find call)'],
		temporary: { retireBy: '2027-01-31', retireTest: 'Paired full games with skills.backgroundJobs on, this on against off: deaths to mobs and at night no higher and obtain and find time per item no worse; then default on.' } }),
	// coordinator/src/order-stops.mjs, read on each sample while a get-item order runs.
	entry({ name: 'skills.orderKeepsOre', env: 'MINEAGEN_SKILLS_ORDER_KEEPS_ORE', side: 'coordinator', default: false, parser: ON_WORD, status: 'default-off',
		reason: 'Useful ore seen while an obtain works toward the item the AI asked for no longer ends it: obtain runs on, free to mine that ore if it is after the metal, and the ore line comes with its result. The kit trip after the item is in hand, and the AI\'s own walks, are still ended by it. 24 recorded games: useful ore ended 166 of 1,198 obtain runs. 111 of those came while the order still worked toward its item, 61 of them already after that metal, and are the ones this keeps running (by the phase recorded, not a replay of the samples); the 55 in the kit trip still end it. Staged AI test, 22 Dec, 32 pairs with both order switches on against off (bar p < 0.05): the item was in hand within 5 minutes in 21 of 32 against 14 of 32 (p = 0.13); 15 of 23 against 12 of 23 where ore was the stop. Not passed, so it stays off.',
		readers: ['coordinator/src/order-stops.mjs keepOre (per ore sighting in an obtain)'],
		temporary: { retireBy: '2027-01-31', retireTest: 'Paired full games, on against off: more obtain runs finish and the item comes sooner, with deaths no higher; then default on.' } }),
	entry({ name: 'skills.orderKeepsDip', env: 'MINEAGEN_SKILLS_ORDER_KEEPS_DIP', side: 'coordinator', default: false, parser: ON_WORD, status: 'default-off',
		reason: 'Going under water with plenty of breath no longer ends an obtain that works toward the item the AI asked for: the body rises by itself, and the AI is called once air is down to what its answer and the swim to seen air need before the body\'s own last rise (order-stops.mjs dipCallAir, 11 s and the swim). Lava, fire, mob and low-health stops are untouched. 24 recorded games: 46 obtain runs were ended the moment the head went under, all with over 14 of 15 s of air; 39 run on in a replay with this on, and all 148 other danger stops still come. Staged AI test, 22 Dec, 32 pairs with both order switches on against off (bar p < 0.05): the item was in hand within 5 minutes in 21 of 32 against 14 of 32 (p = 0.13); 6 of 9 against 2 of 9 where water was the stop, too few to tell. Not passed, so it stays off.',
		readers: ['coordinator/src/order-stops.mjs orderDip (per sample in an obtain)'],
		temporary: { retireBy: '2027-01-31', retireTest: 'Paired full games, on against off: more obtain runs finish and the item comes sooner, with drownings and deaths no higher; then default on.' } }),
	// coordinator/src/plan-checks.mjs rememberPlanFacts: per observation that carries a portal frame sighting.
	entry({ name: 'memory.frameCells', env: 'MINEAGEN_MEMORY_FRAME_CELLS', side: 'coordinator', default: true, parser: OFF_WORD, status: 'default-on',
		reason: 'Remembered portal frames keep each frame block: a block out of sight keeps what was last seen there, and only a block seen as air or another block lowers the count. Off, each sighting replaces the remembered frame, and a sighting counts only the obsidian in view. In 24 recorded full games 16 completed a frame, 8 of them unlit at the time; 6 of those 8 later read short (3 to 8 of 10) after a partial look, and in 1 the bot spent its last 40 minutes fetching obsidian for a frame it had finished, and never lit it.',
		readers: ['coordinator/src/plan-checks.mjs rememberPlanFacts (per observation)', 'coordinator/src/need-sources.mjs framesInView (portalAtHand, netherReadiness, the obsidian options and the wake frame line, per view)', 'coordinator/src/need-sources.mjs rememberedFrames (the obsidian options, per view)'],
		temporary: { retireBy: '2027-01-31', retireTest: 'On by default since 22 Dec, after the recorded replay card (a finished frame stayed whole on 9 of 9 later looks, 0 of 60 sightings disagreed) and replay of every recorded game with a finished unlit frame. Make permanent once nightly games with it on show no frame read short while the bot held flint and steel by it, and no broken frame read whole.' } }),
	// ServerTravelController.java digNearBelow(): per call.
	entry({ name: 'travel.digNearBelow', env: 'MINEAGEN_TRAVEL_DIG_NEAR_BELOW', property: 'mineagen.travel.digNearBelow', side: 'server', default: false, parser: ON_WORD,
		propertyParser: JAVA_GET_BOOLEAN, status: 'experimental',
		reason: 'A trip with a loose arrival band (3 blocks or more) digs a staircase as soon as the target is below that band. Before, 3 to 4 blocks above it the trip had not arrived and did not dig either, so it circled until the stall. In 24 full games on main (18 to 22 Dec) 7 trips in 4 games stalled 3 to 5 blocks above the target, 10 minutes in all; how many had this cause is not known.',
		readers: ['ServerTravelController.java digNearBelow (per call)'],
		temporary: { retireBy: '2027-01-31', retireTest: 'The near-below room (scripts/quality/trip-stop-spots.json), on against off on one build: the trip arrives; then default on and drop the switch.' } }),
	// ServerTravelController.java wayOnEnabled(): per stop of a trip.
	entry({ name: 'travel.wayOn', env: 'MINEAGEN_TRAVEL_WAY_ON', property: 'mineagen.travel.wayOn', side: 'server', default: false, parser: ON_WORD,
		propertyParser: JAVA_GET_BOOLEAN, status: 'experimental',
		reason: 'A trip with no seen spot closer to its target looks for a way round, on foot or swimming, over all the ground it has seen on this trip, before it stops; it digs and places nothing. Before, a walk only ever took legs that ended closer, so a lake, a cliff or a cave bend ended it.',
		readers: ['ServerTravelController.java wayOnEnabled (per stop of a trip)'],
		temporary: { retireBy: '2027-01-31', retireTest: 'The random-places round (test-random-places-live.mjs), on against off on one build: more orders finished, no more deaths and no more game time per finished order; then default on.' } }),
	// ServerTravelController.java mayTakeLonger(): per travel_to.
	entry({ name: 'travel.overtime', env: 'MINEAGEN_TRAVEL_OVERTIME', property: 'mineagen.travel.overtime', side: 'server', default: false, parser: ON_WORD,
		propertyParser: JAVA_GET_BOOLEAN, status: 'experimental',
		reason: 'A travel_to whose timeoutMs runs out goes on for 20 to 40 s more, only while its pace of the last 15 s gets it to the target inside that time, or while it is within 6 blocks and came closer in those 15 s. A retrace, and a walk inside a rest, an escape, a cast or a hunt, keeps to its limit. In 24 full games on main 124 trips ran out of time with their distance known; 62 would have arrived within the same time again.',
		readers: ['ServerTravelController.java overtimeEnabled (per travel_to)'],
		temporary: { retireBy: '2027-01-31', retireTest: 'The random-places round (test-random-places-live.mjs), on against off on one build: more orders finished, no more deaths and no more game time per finished order; then default on.' } }),
	// ServerBuildController.java castsInstead() and ServerActionExecutor.java CAST_OBSIDIAN: per call.
	entry({ name: 'build.castInstead', env: 'MINEAGEN_BUILD_CAST_INSTEAD', property: 'mineagen.build.castInstead', side: 'server', default: true, parser: Object.freeze({ ...ON_WORD, unset: true }),
		propertyParser: JAVA_GET_BOOLEAN, status: 'default-on',
		reason: 'A portal build that finds no site, or nowhere to work from, beside a pool big enough for the frame casts it as cast_obsidian does, at up to four spots round that pool, before it gives up; cast_obsidian lights the frame it finishes. Before, build stopped with the lava in view at 8 pools in 7 of 24 full games on main (18 to 22 Dec). Four of those pools rebuilt: portal lit in 11 of 16 plays with it on, 0 of 16 with it off, 0 damage.',
		readers: ['ServerBuildController.java castsInstead (per call)', 'ServerActionExecutor.java CAST_OBSIDIAN (per call)'],
		temporary: { retireBy: '2027-01-31', retireTest: 'On by default since 22 Dec. Keep it if the refused-pool rooms (scripts/quality/refused-pool-spots.json) still light at least half and a paired fresh-game check shows no more lava deaths or burns; then drop this label.' } }),
	// ServerTravelController.java toolBeforeOre(): per call.
	entry({ name: 'travel.toolBeforeOre', env: 'MINEAGEN_TRAVEL_TOOL_BEFORE_ORE', property: 'mineagen.travel.toolBeforeOre', side: 'server', default: true,
		parser: Object.freeze({ ...ON_WORD, unset: true }), propertyParser: JAVA_GET_BOOLEAN, status: 'default-on',
		reason: 'A trip that mines through an ore takes the right pickaxe from the bag first and stops for ORE_TOOL_REQUIRED only when none harvests it. Before, it judged the item in the hand. In 24 full games on main (18 to 22 Dec) 5 trips in 4 games stopped at an ore with the right pickaxe in the bag.',
		readers: ['ServerTravelController.java toolBeforeOre (per call)'],
		temporary: { retireBy: '2027-01-31', retireTest: 'On by default since 22 Dec. Keep it if no trip in the full games stops at an ore with the right pickaxe in the bag (5 trips in 24 games before) and no trip gets worse; then drop the switch.' } }),
	// ClearLine.java enabled(): per look at an unseen frame cell.
	entry({ name: 'frame.clearLine', env: 'MINEAGEN_FRAME_CLEAR_LINE', property: 'mineagen.frame.clearLine', side: 'server', default: false, parser: ON_WORD,
		propertyParser: JAVA_GET_BOOLEAN, status: 'experimental',
		reason: 'build nether_portal and cast_obsidian look at an unseen frame cell only from a spot with a clear line to it, and with no such spot dig out one block in the way. Before, they picked spots by distance alone, also behind a wall, and gave up when those ran out. In 24 full games on main (18 to 22 Dec) 4 portal orders in 3 games stopped on a cell they never saw.',
		readers: ['ClearLine.java enabled (ServerBuildController.java observe, ServerCastObsidianController.java observe and digNext, per look)'],
		temporary: { retireBy: '2027-01-31', retireTest: 'The pool-behind-rock portal room (behind-rock-build in scripts/quality/pool-memory-spots.json): lit in 9 of 12 or more with no damage; then default on and drop the switch.' } }),
	// coordinator/src/concurrent-plan.mjs: per order.
	entry({ name: 'orders.concurrentPlan', env: 'MINEAGEN_CONCURRENT_PLAN', side: 'coordinator', default: true, parser: OFF_WORD, status: 'default-on',
		reason: 'Use the current turn during a long step to prepare one conditional successor and reduce time standing still.',
		readers: ['coordinator/src/native-tool-runtime.mjs #executeAfterSuccess and #executeAction (per order)'],
		temporary: { retireBy: '2027-01-31', retireTest: 'In paired games reduce median idle time after long steps without more deaths or duplicate starts.' } }),
	// coordinator/src/native-tool-runtime.mjs #olderOrder(): per body order.
	entry({ name: 'orders.newerTakesOver', env: 'MINEAGEN_ORDERS_NEWER_TAKES_OVER', side: 'coordinator', default: false, parser: ON_WORD, status: 'experimental',
		reason: 'A new order takes over from the one still running when the AI already knew that one was running (told at least a second before). Before, the new order was thrown back and the AI had to cancel first. In 24 full games on main (18 to 22 Dec) that happened 112 times, in every game, and 93 times the AI sent the same kind of order again (median 5 s later). Orders written together, the same order again, and hand or eye steps leave the running order alone.',
		readers: ['coordinator/src/native-tool-runtime.mjs #olderOrder (per body order)'],
		temporary: { retireBy: '2027-01-31', retireTest: 'Full games with it on: no body order thrown back a second or more after the AI was told the last one runs, and no order cut that the AI goes back to (read 30 swaps); then default on and drop the switch.' } }),
	// coordinator/src/dynamic-main.mjs #keepRunningOrder(): read once when the coordinator starts.
	entry({ name: 'orders.clockFollowsGame', env: 'MINEAGEN_ORDERS_CLOCK_FOLLOWS_GAME', side: 'coordinator', default: false, parser: ON_WORD, status: 'experimental',
		reason: 'While Minecraft still names the running order (it does so twice a second, also while a reflex holds the body), the coordinator\'s own clocks do not end it. They end 15 seconds after Minecraft last named it, or at their own time if that is later. An AI turn is kept for 30 minutes at most, and an order left running after its turn for 30 minutes of its own. Off, a clock could run out and cancel an order Minecraft still named: 9 times in 5 of the 14 recorded full games on main that kept a full log (7 running, 2 held by a reflex).',
		readers: ['coordinator/src/dynamic-main.mjs createDynamicCoordinator (at start)'],
		temporary: { retireBy: '2027-01-31', retireTest: 'Full games with it on: no PLANNING_LEASE_EXPIRED within 1 second of a look that names the running order (9 on main), and no call open for minutes after its order ended; then default on and drop the switch.' } }),
	// coordinator/src/native-minecraft-tools.mjs keepsBody(): per result that is too big.
	entry({ name: 'results.keepBody', env: 'MINEAGEN_RESULTS_KEEP_BODY', side: 'coordinator', default: false, parser: ON_WORD, status: 'experimental',
		reason: 'An answer too big for the AI drops the least needed parts first and always keeps how the order ended, the health, the place, the running order and the nearest hostile mobs. Before, a full bag could push all of those out. In 24 full games on main (18 to 22 Dec) 341 answers with a picture were cut and at least 257 of them held no health; 5 came at health 10 or less.',
		readers: ['coordinator/src/native-minecraft-tools.mjs keepsBody (per result that is too big)'],
		temporary: { retireBy: '2027-01-31', retireTest: 'Full games with it on: no cut answer with a picture is without health, place and outcome (257 or more of 341 on main had no health), and no more invalid orders than off; then default on and drop the switch.' } }),
	// coordinator/src/goal-spec-translator.mjs onGoal: read once when the coordinator starts.
	entry({ name: 'goal.startBeforePlan', env: 'MINEAGEN_GOAL_START_BEFORE_PLAN', side: 'coordinator', default: true, parser: OFF_WORD, status: 'default-on',
		reason: 'A new request starts as soon as its goal is written, and the route plan written behind it joins the game when it is done. Off, the bot stands still until the whole answer is there: 47 to 48 seconds in 4 of 4 recorded full games, of which the goal itself is the first twentieth of the text (24 of 24 recorded answers). A plan the bot writes for itself in the meantime stays. A plan cut off by a pause, a lost connection or a coordinator restart (it takes most of the first minute to arrive) is asked for once more when the goal goes on.',
		readers: ['coordinator/src/dynamic-main.mjs createDynamicCoordinator (at start)'],
		temporary: { retireBy: '2027-01-31', retireTest: 'On by default since 22 Dec, after 6 paired fresh starts of 10 minutes each: first move 10 to 12 s after the request against 37 to 51 s, sooner in 6 of 6; stone pickaxe sooner in 4, 6 s later in 1, none in either run of the sixth (too few to prove a difference); no death in either. Make permanent once nightly full games with it on start this fast and every plan still arrives.' } }),
	// ServerSpawnerHoldController.java backToOwnShelter(): per call.
	entry({ name: 'fight.ownShelter', env: 'MINEAGEN_FIGHT_OWN_SHELTER', property: 'mineagen.fight.ownShelter', side: 'server', default: false, parser: ON_WORD,
		propertyParser: JAVA_GET_BOOLEAN, status: 'experimental',
		reason: 'Asked to fight at a blaze spawner again, the bot goes back into the shelter it finished there (within 8 blocks), after mining what blocks the way in or its cell; in the fight it mines a blocked way out open, and clears a block that turns up in its cell. Before, it only used that shelter when it still stood in it or at an open doorway, never looked at the way out, and with a block in its cell stood in the doorway for the whole fight. An emergency wall-in never replaces the finished shelter. Not gone back to: one whose last fight ended quiet, breached or failed, or where it died. The end message says why it did not go back. In 24 full games on main (18 to 22 Dec) 14 blaze fights ended with no safe site, 8 of them (3 games) near a shelter used before; those rules leave out 7 of the 8. Two more fights sat 90 s in a shelter whose way out was blocked; it can open one of the two.',
		readers: ['ServerSpawnerHoldController.java ownShelterOn (chooseSite, backToOwnShelter, mouthShut, hold and reopen, per call)'],
		temporary: { retireBy: '2027-01-31', retireTest: 'Rooms with it on against off on one build: more rods or less health lost, no spawner or shelter wall mined, no body stuck outside its own shelter. Then full games with it on: no blaze fight ends with no safe site near a shelter it can use, and none sits out a fight behind a blocked way out; then default on and drop the switch.' } }),
	// DigWaterExit.java enabled(): per dig.
	entry({ name: 'dig.leaveWater', env: 'MINEAGEN_DIG_LEAVE_WATER', property: 'mineagen.dig.leaveWater', side: 'server', default: false, parser: ON_WORD,
		propertyParser: JAVA_GET_BOOLEAN, status: 'experimental',
		reason: 'A dig whose eyes go under water gets the body out with the moves of escape and digs on to the same goal from dry footing, at most 4 times a dig. Before, it ended WATER_AHEAD at once, also when the order began with the head under water.',
		readers: ['DigWaterExit.java enabled (per dig)'],
		temporary: { retireBy: '2027-01-31', retireTest: 'The same random places with it on against off: more orders finished, no more deaths or drownings, no more game-minutes per finished order; then default on and drop the switch.' } }),
	// DigRoundWater.java enabled(): per dig.
	entry({ name: 'dig.roundWater', env: 'MINEAGEN_DIG_ROUND_WATER', property: 'mineagen.dig.roundWater', side: 'server', default: false, parser: ON_WORD,
		propertyParser: JAVA_GET_BOOLEAN, status: 'experimental',
		reason: 'A dig that opens onto a body of water (water on three or more sides) closes the opened cell and digs on along another heading; a climb goes four steps level first, and with every side wet it goes back up to six steps and round from there. Before, it ended WATER_AHEAD without trying another side.',
		readers: ['DigRoundWater.java enabled (per dig)'],
		temporary: { retireBy: '2027-01-31', retireTest: 'The same random places with it on against off: more orders finished, no more deaths or drownings, no more game-minutes per finished order; then default on and drop the switch.' } }),
	// DigLayFloor.java enabled(): per dig.
	entry({ name: 'dig.layFloor', env: 'MINEAGEN_DIG_LAY_FLOOR', property: 'mineagen.dig.layFloor', side: 'server', default: false, parser: ON_WORD,
		propertyParser: JAVA_GET_BOOLEAN, status: 'experimental',
		reason: 'A level tunnel that comes out over a gap lays floor across it at its own height, up to 12 steps, also with throughCaves false, over water, and when its goal is over the gap; never over lava seen below. Before, it ended CAVE_OPENING at the edge.',
		readers: ['DigLayFloor.java enabled (per dig)'],
		temporary: { retireBy: '2027-01-31', retireTest: 'The same random places with it on against off: more orders finished, no more deaths or drownings, no more game-minutes per finished order; then default on and drop the switch.' } }),
	// DigRoundOre.java enabled(): per dig.
	entry({ name: 'dig.roundOre', env: 'MINEAGEN_DIG_ROUND_ORE', property: 'mineagen.dig.roundOre', side: 'server', default: false, parser: ON_WORD,
		propertyParser: JAVA_GET_BOOLEAN, status: 'experimental',
		reason: 'A dig that meets an ore no carried tool can harvest leaves it in the wall, notes it and digs round it. Before, it ended ORE_TOOL_REQUIRED there. The ore the order looks for still ends it.',
		readers: ['DigRoundOre.java enabled (per dig)'],
		temporary: { retireBy: '2027-01-31', retireTest: 'The same random places with it on against off: more orders finished, no more deaths or drownings, no more game-minutes per finished order; then default on and drop the switch.' } }),
	// ServerActionExecutor.java carriesOn(): per walk or dig.
	entry({ name: 'body.carryOnTool', env: 'MINEAGEN_CARRY_ON_TOOL', property: 'mineagen.body.carryOnTool', side: 'server', default: false, parser: ON_WORD,
		propertyParser: JAVA_GET_BOOLEAN, status: 'experimental',
		reason: 'A travel_to or dig_to that stops for want of a pickaxe makes one from the bag where it stands (planks, sticks, a table put down and taken back, then a stone pickaxe, else a wooden one) and goes on with the same order, its own time and block limit still counting; at most three an order. It hands the stop back as before when the bag cannot make one, when the body is hurt while making it, or when no table fits. In 24 full games on main (18 to 22 Dec) 109 walks and digs ended with no usable pickaxe and the bag held the materials for one in 77.',
		readers: ['ServerActionExecutor.java carriesOn (per travel_to and dig_to)'],
		temporary: { retireBy: '2027-01-31', retireTest: 'A shared round of about 400 new places finishes more orders with it on (p below 0.05) with no more deaths, and games with the real AI end fewer orders for want of a pickaxe; then default on and drop the switch.' } }),
	// ServerActionExecutor.java carriesOn(): per walk or dig.
	entry({ name: 'body.carryOnMob', env: 'MINEAGEN_CARRY_ON_MOB', property: 'mineagen.body.carryOnMob', side: 'server', default: false, parser: ON_WORD,
		propertyParser: JAVA_GET_BOOLEAN, status: 'experimental',
		reason: 'A travel_to or dig_to that stops for a mob near or a hit from one fights it and goes on with the same order (a dig walks back to where it stopped first), its own time still counting; at most four fights an order. It fights only with a sword or axe in the bag, 12 health, health for three hits from every mob near, and up to three mobs near that it can all beat on foot (zombies, skeletons, spiders, drowned, silverfish, slimes); it stays within 10 blocks of where it stopped and breaks off at 9 health. On a walk with room to run it lets a lone creeper come and steps out of the blast. A walk goes on past a walking mob more than 12 blocks off (20 when it holds a bow or trident) and stops for it only up close (176 of 435 recorded mob stops were for a mob that far). Witches, endermen and flyers still stop the order, and so does fightThrough:false. A mob it cannot get at is passed once, and fought if it comes within 3.5 blocks. In 24 full games on main (18 to 22 Dec) 308 walks and digs ended for a mob near.',
		readers: ['ServerActionExecutor.java carriesOn (per travel_to and dig_to)'],
		temporary: { retireBy: '2027-01-31', retireTest: 'A shared round of about 400 new places finishes more orders with it on (p below 0.05) with no more deaths and no more health lost for each finished order; then default on and drop the switch.' } }),
	// player-orders.mjs playerVerbs() at start; ServerActionExecutor.java followController() per order.
	entry({ name: 'players.followGive', env: 'MINEAGEN_PLAYERS_FOLLOW_GIVE', property: 'mineagen.players.followGive', side: 'both', default: false, parser: ON_WORD,
		propertyParser: JAVA_GET_BOOLEAN, status: 'experimental',
		reason: 'Two more do_step verbs: follow walks after a named player and stays beside them, give walks to a player or bot and throws them the asked items, watching that they took them. Before, the AI steered both by hand, one short walk a thought.',
		readers: ['player-orders.mjs playerVerbs (per process start)', 'ServerActionExecutor.java followController (per order)'],
		temporary: { retireBy: '2027-01-31', retireTest: 'At 40 places nobody picked, with a player who walks on, more items handed over and more time beside the player than the AI manages without it, and no more deaths; then default on and drop the switch.' } }),
	// clear-orders.mjs clearOffered() at start; ServerActionExecutor.java clearController() per order.
	entry({ name: 'work.clear', env: 'MINEAGEN_WORK_CLEAR', property: 'mineagen.work.clear', side: 'both', default: false, parser: ON_WORD,
		propertyParser: JAVA_GET_BOOLEAN, status: 'experimental',
		reason: 'One more do_step verb: clear takes away every block in a box (a hole to dig, a wall or hut to tear down, a hill to flatten), top first, steps up a pillar of its own where the arm is too short, takes that away and climbs out of the hole. Before, no order did it: the AI broke blocks one call at a time.',
		readers: ['clear-orders.mjs clearOffered (per process start)', 'ServerActionExecutor.java clearController (per order)'],
		temporary: { retireBy: '2027-01-31', retireTest: 'At 40 boxes nobody picked (holes, walls, huts, hills) at least nine in ten are cleared with the body out and unhurt, and more blocks a minute than single breaks; then default on and drop the switch.' } }),
	// guard-orders.mjs guardOffered() at start; ServerActionExecutor.java guardController() per order.
	entry({ name: 'players.guard', env: 'MINEAGEN_PLAYERS_GUARD', property: 'mineagen.players.guard', side: 'both', default: false, parser: ON_WORD,
		propertyParser: JAVA_GET_BOOLEAN, status: 'experimental',
		reason: 'One more do_step verb: guard stays beside a named player, or at a place, meets the mobs that come for them with the ordinary fight and goes back. It hands back when outmatched, hurt or without a sword or axe. Before, no order did it: the bot defended only itself.',
		readers: ['guard-orders.mjs guardOffered (per process start)', 'ServerActionExecutor.java guardController (per order)'],
		temporary: { retireBy: '2027-01-31', retireTest: 'On 40 night walks nobody picked, the guarded player takes at most half the damage they take with a follower that does not guard, and the guard dies no more often; then default on and drop the switch.' } }),
	// fetch-orders.mjs fetchOffered() at start; ServerActionExecutor.java fetchController() per order.
	entry({ name: 'players.fetchThings', env: 'MINEAGEN_PLAYERS_FETCH_THINGS', property: 'mineagen.players.fetchThings', side: 'both', default: false, parser: ON_WORD,
		propertyParser: JAVA_GET_BOOLEAN, status: 'experimental',
		reason: 'One more do_step verb: fetch goes to where a player died, picks up what lies there, comes back and hands all of it over, keeping its own things apart. Before, the AI did it as one walk, a pickup a thing and a drop a stack, while the things vanish after five minutes.',
		readers: ['fetch-orders.mjs fetchOffered (per process start)', 'ServerActionExecutor.java fetchController (per order)'],
		temporary: { retireBy: '2027-01-31', retireTest: 'On 40 deaths nobody picked, the player gets at least nine tenths of their things back in at least 30, with at most 2 deaths; then default on and drop the switch.' } }),
	// light-orders.mjs lightOffered() at start; ServerActionExecutor.java lightController() per order.
	entry({ name: 'work.light', env: 'MINEAGEN_WORK_LIGHT', property: 'mineagen.work.light', side: 'both', default: false, parser: ON_WORD,
		propertyParser: JAVA_GET_BOOLEAN, status: 'experimental',
		reason: 'One more do_step verb: light goes over a round area, or along the way to a place, and sets torches on ground it sees that no lamp lights, so nothing spawns there. Before, no order did it: the AI placed torches one call at a time and nothing told it which ground was dark.',
		readers: ['light-orders.mjs lightOffered (per process start)', 'ServerActionExecutor.java lightController (per order)'],
		temporary: { retireBy: '2027-01-31', retireTest: 'On 40 areas nobody picked, at most a tenth of the ground a mob can spawn on stays dark in at least 32, with no more deaths; then default on and drop the switch.' } }),
	// HeldDigKey.java enabled(): per tick, while a pause runs.
	entry({ name: 'body.fasterHands', env: 'MINEAGEN_BODY_FASTER_HANDS', property: 'mineagen.body.fasterHands', side: 'server', default: false, parser: ON_WORD,
		propertyParser: JAVA_GET_BOOLEAN, status: 'experimental',
		reason: 'The pause of a quarter second after each broken block runs while the body turns to the next block or steps on, as for a player who keeps the attack key held. Before, it began only once the crosshair was on the next block. The pause itself and the mining speed stay the ones of the game.',
		readers: ['HeldDigKey.java enabled (per tick while a pause runs)'],
		temporary: { retireBy: '2027-01-31', retireTest: 'The same random places with it on against off: more orders finished, no more deaths, no more game-minutes per finished order; then default on and drop the switch.' } }),
	// TunnelPace.java enabled(): per tunnel step.
	entry({ name: 'travel.tunnelPace', env: 'MINEAGEN_TRAVEL_TUNNEL_PACE', property: 'mineagen.travel.tunnelPace', side: 'server', default: false, parser: ON_WORD,
		propertyParser: JAVA_GET_BOOLEAN, status: 'experimental',
		reason: 'A walk that tunnels goes straight into the cut when every block around it is in view, dry, whole and not loose (sand and gravel wait), and mines the next block while it walks up to it. Before, it always stood 12 ticks looking in and walked with the pick at rest.',
		readers: ['TunnelPace.java enabled (per tunnel step)'],
		temporary: { retireBy: '2027-01-31', retireTest: 'The same random places with it on against off: more orders finished, no more deaths, no more game-minutes per finished order; then default on and drop the switch.' } }),
	// DigPause.java enabled(): per block a break action or an operator's click starts on.
	entry({ name: 'body.digPauseKept', env: 'MINEAGEN_BODY_DIG_PAUSE_KEPT', property: 'mineagen.body.digPauseKept', side: 'server', default: false, parser: ON_WORD,
		propertyParser: JAVA_GET_BOOLEAN, status: 'experimental',
		reason: 'A break action and an operator click wait out the pause of a quarter second after the last broken block, as a player has to. A block that breaks at the first touch still breaks inside it. Before, both dropped the pause, which no player can do.',
		readers: ['DigPause.java enabled (per block started)'],
		temporary: { retireBy: '2027-01-31', retireTest: 'The same random places with it on against off: no fewer orders finished and no more deaths; it takes away an unfair gain, so it need not win; then default on and drop the switch.' } }),
	// DigPace.java enabled(): per tick of a dig's walk into the next step.
	entry({ name: 'dig.stepPace', env: 'MINEAGEN_DIG_STEP_PACE', property: 'mineagen.dig.stepPace', side: 'server', default: false, parser: ON_WORD,
		propertyParser: JAVA_GET_BOOLEAN, status: 'experimental',
		reason: 'A dig walks right off the lip of its next step, and mines on as it comes to rest, when uncut rock in view behind that step stops it. Before, it let go of forward before the lip, stopped, and pressed again.',
		readers: ['DigPace.java enabled (per tick of a step)'],
		temporary: { retireBy: '2027-01-31', retireTest: 'The same random places with it on against off: more orders finished, no more deaths, no more game-minutes per finished order; then default on and drop the switch.' } }),
	// DigOvertime.java enabled(): per dig order.
	entry({ name: 'dig.longTime', env: 'MINEAGEN_DIG_LONG_TIME', property: 'mineagen.dig.longTime', side: 'both', default: false, parser: ON_WORD,
		propertyParser: JAVA_GET_BOOLEAN, status: 'experimental',
		reason: 'A dig_to whose timeoutMs runs out goes on for up to 90 s more, and never more than three times that limit, only while the pace of its last 45 s of digging gets it to its goal inside that time, give or take 20 s; a dig that slowed or is too far off stops at its limit as before, and so does a tunnel that only looks for a block. The clocks of the coordinator follow the game for it as with orders.clockFollowsGame. In the third look at 151 practice places 8 digs ran out of time, 6 of them digging at full pace with 8 to 23 levels or 10 blocks left.',
		readers: ['DigOvertime.java enabled (per dig_to)', 'coordinator/src/dynamic-main.mjs createDynamicCoordinator (at start)'],
		temporary: { retireBy: '2027-01-31', retireTest: 'A shared round of about 400 new places finishes more orders with it on (p below 0.05) with no more deaths and no more game time per finished order; then default on and drop the switch.' } }),
	// TravelStops.java passes(): per mob, at every look of a walk or dig.
	entry({ name: 'body.passMob', env: 'MINEAGEN_PASS_MOB', property: 'mineagen.body.passMob', side: 'server', default: false, parser: ON_WORD,
		propertyParser: JAVA_GET_BOOLEAN, status: 'experimental',
		reason: 'A travel_to or dig_to goes on past a mob that cannot get at the body from where it is: one that comes on foot (zombies, creepers, piglins, hoglins, vindicators) and whose own path search finds no way here, on any level, and on a walk any walker more than 12 blocks off. It still stops for a mob within 4 blocks (a creeper within 5 at a dig and 7 on a walk), a creeper below a dig that goes down, a shooter, one that hit the body in the last 10 s, more than three mobs after the body, health under 10, and every flyer, spider near by, enderman and warden. A melee mob at least 2 blocks above or below with no way here was passed before this switch, whatever the health. Looked at again every few ticks, so a mob that finds a way stops the order then. In the third look at 151 practice places a near mob ended 37 orders a player would have gone on with.',
		readers: ['TravelStops.java passes (per mob a walk, dig or carried-on order looks at)'],
		temporary: { retireBy: '2027-01-31', retireTest: 'A shared round of about 400 new places finishes more orders with it on (p below 0.05) with no more deaths; then default on and drop the switch.' } }),
	// ServerActionExecutor.java carriesOn() and TravelStops.java lone(): per walk or dig, per mob.
	entry({ name: 'body.loneMob', env: 'MINEAGEN_LONE_MOB', property: 'mineagen.body.loneMob', side: 'server', default: false, parser: ON_WORD,
		propertyParser: JAVA_GET_BOOLEAN, status: 'experimental',
		reason: 'One weak melee mob (a zombie, a spider and their kin) no longer ends a dig_to: the dig goes on until the mob is within 4 blocks, the body fights it there and goes on with the same order. A travel_to does the same for one within 6 blocks when the sword or axe is not on the hotbar. Only with nobody else near who can get at the body, a sword or axe in the bag, 12 health and three of its hits to spare, out of water; a second mob joining hands the stop back, and so does fightThrough:false. At most four fights an order, broken off at 9 health, and only within 3 blocks of where the order stopped. When the defence meets the mob first, what that costs does not end the dig. Never chased: in the third look at 151 practice places most fights that went out to a mob ended unable to get at it, and 2 of 14 such orders finished.',
		readers: ['ServerActionExecutor.java carriesOn (per travel_to and dig_to)', 'TravelStops.java lone (per mob near a dig or a carried-on order)'],
		temporary: { retireBy: '2027-01-31', retireTest: 'A shared round of about 400 new places finishes more orders with it on (p below 0.05) with no more deaths; then default on and drop the switch.' } }),
	// TimeBack.java enabled(): per walk or dig.
	entry({ name: 'body.timeBack', env: 'MINEAGEN_TIME_BACK', property: 'mineagen.body.timeBack', side: 'both', default: false, parser: ON_WORD,
		propertyParser: JAVA_GET_BOOLEAN, status: 'experimental',
		reason: 'What a travel_to or dig_to spends on a fight, a new pickaxe or the way back to its work no longer counts against its timeoutMs, up to 60 s an order. Needs body.carryOnTool, body.carryOnMob or body.loneMob. Together with a switch that gives an order more time the order still ends no later than those alone allow, or 60 s past its limit. The clocks of the coordinator follow the game for it as with orders.clockFollowsGame. In the third look at 151 practice places 6 of 37 orders that ran out of time did so right after the body had dealt with a stop.',
		readers: ['TimeBack.java enabled (per travel_to and dig_to)', 'coordinator/src/dynamic-main.mjs createDynamicCoordinator (at start)'],
		temporary: { retireBy: '2027-01-31', retireTest: 'A shared round of about 400 new places finishes more orders with it on (p below 0.05) with no more deaths and no more game time per finished order; then default on and drop the switch.' } }),
	// AirFirst.java call(): every reflex tick in water.
	entry({ name: 'reflex.airFirst', env: 'MINEAGEN_AIR_FIRST', property: 'mineagen.reflex.airFirst', side: 'server', default: false, parser: ON_WORD,
		propertyParser: JAVA_GET_BOOLEAN, status: 'experimental',
		reason: 'In water, air and the way out come before the stand against a mob. Attacked under water with less than 10 s of air left and a way to air known, the body swims up at once, whatever the order is (default-air alone waits for 3 bubbles). On a walk that swims, default-defend and the arrow dodge leave the walk running while no mob is in sword reach, and a hit does not end that walk above its minHealth. On practice place 0131 a drowned held a swimming body 31 times for 50 s while its air ran down, and it died; the same place had 33 pauses in an earlier look.',
		readers: ['AirFirst.java on (per reflex tick, and per hit on a walk)'],
		temporary: { retireBy: '2027-01-31', retireTest: 'The swimming places with a drowned near, on against off: fewer deaths and less time held in water, and no more health lost on the shared round; then default on and drop the switch.' } }),
	// HotbarWeapons.java takeFromBag(): when a fight picks its weapon, and each tick of the defence.
	entry({ name: 'fight.bagSword', env: 'MINEAGEN_BAG_SWORD', property: 'mineagen.fight.bagSword', side: 'server', default: false, parser: ON_WORD,
		propertyParser: JAVA_GET_BOOLEAN, status: 'experimental',
		reason: 'A fight and the defence only looked for a weapon on the hotbar. With neither sword, axe nor spear there, the best one in the backpack now takes an empty slot, else plain material, else a stack of blocks (never food, tools, buckets or pearls). In 26 recorded full games 13 fights away from blaze spawners ran 3 s or more with a pickaxe or an empty hand while a stone sword lay in the bag, in 5 games, and 2 of 9 deaths in a fight were among them.',
		readers: ['HotbarWeapons.java takeFromBag (per fight, and per tick of the defence)'],
		temporary: { retireBy: '2027-01-31', retireTest: 'Fights that start with the sword in the backpack, on against off: more mobs killed and no more health lost; then default on and drop the switch.' } }),
	// coordinator/src/clear-wording-repairs.mjs: per order with a slip it knows.
	entry({ name: 'orders.clearWording', env: 'MINEAGEN_ORDERS_CLEAR_WORDING', side: 'coordinator', default: false, parser: ON_WORD, status: 'experimental',
		reason: 'An order with one wrong word whose meaning is clear runs, and the answer says how it was read. Before, it was thrown back and the AI had to write it again. Each reading is clear from the order and its stated reason: mineOnArrival inside target counts as the step\'s own, build itemId is materials, find radius and blockId are within and block when a time limit is given, a dig to half a block goes to that block, a dig with no y is a tunnel. In 29 recorded full games (21 to 24 Dec) these slips cost 62 orders, and no other of the 11,329 recorded calls is read differently.',
		readers: ['coordinator/src/clear-wording-repairs.mjs repairClearAction and repairClearStep (per order)'],
		temporary: { retireBy: '2027-01-31', retireTest: 'Full games with it on: none of these slips thrown back, and in 30 repaired orders read by hand none did something the AI did not mean; then default on and drop the switch.' } }),
	// SpareMates.java on(): per press of the attack key, per blow taken and per server tick.
	entry({ name: 'players.spareMates', env: 'MINEAGEN_PLAYERS_SPARE_MATES', property: 'mineagen.players.spareMates', side: 'server', default: false, parser: ON_WORD,
		propertyParser: JAVA_GET_BOOLEAN, status: 'experimental',
		reason: 'A press of the attack key meant for digging no longer hits a player, villager, golem, owned animal or calm neutral mob standing in the crosshair, and one blow from a player or bot is not an attack: the second aimed one within 100 ticks is. A bot on exactly the same point as another player or bot takes a small step aside. Before, two bots digging in one place killed each other.',
		readers: ['SpareMates.java on (per press, per blow and per server tick)'],
		temporary: { retireBy: '2027-01-31', retireTest: 'Pairs of bots on the same order at the same places: no bot killed by its mate with it on, no fewer orders finished; then default on and drop the switch.' } }),
	// LowRoofSwim.java enabled(): per tick of a walk or swim in water.
	entry({ name: 'travel.lowRoofSwim', env: 'MINEAGEN_TRAVEL_LOW_ROOF_SWIM', property: 'mineagen.travel.lowRoofSwim', side: 'server', default: false, parser: ON_WORD,
		propertyParser: JAVA_GET_BOOLEAN, status: 'experimental',
		reason: 'A swimmer inside a walk lets go of space to pass under a roof two blocks over the floor of the next cell. Before, space held its head against the rock until the walk ended with STALLED_IN_PLACE.',
		readers: ['LowRoofSwim.java enabled (per tick in water)'],
		temporary: { retireBy: '2027-01-31', retireTest: 'The random-places round (test-random-places-live.mjs), on against off on one build: fewer STALLED_IN_PLACE stops in water, more orders finished and no more deaths; then default on.' } }),
	// coordinator/src/meal-rule.mjs anyMeatOn(environment): per call.
	entry({ name: 'food.anyMeat', env: 'MINEAGEN_FOOD_ANY_MEAT', side: 'coordinator', default: false, parser: ON_WORD, status: 'experimental',
		reason: 'An order for one land meat takes any grown cow, pig, sheep or chicken on its way and ends with a trip\'s food: four steaks\' worth, eight while one is in view. Not hungry, it looks four minutes at most. In 36 recorded games food orders took 18.8 min a game, 81 of 375 finished and 258 began with a full hunger bar.',
		readers: ['coordinator/src/meal-rule.mjs anyMeatOn (per call)'],
		temporary: { retireBy: '2027-01-31', retireTest: 'Default on once at least 40 recorded food moments nobody picked, played from the same place each way, bring a trip\'s food more often and no more deaths than off; else drop it.' } }),
	// coordinator/src/portal-bag.mjs bagReadyOn(environment): per call (routeLine, build orders) and per workspace.
	entry({ name: 'portal.bagReady', env: 'MINEAGEN_PORTAL_BAG_READY', side: 'coordinator', default: false, parser: ON_WORD, status: 'experimental',
		reason: 'Once the bag can build a portal (flint and steel, two buckets, a pickaxe) the next step is the portal: food, wood, iron and armour only as quick steps where the body stands, and build nether_portal finds its own lava. In 29 recorded games the bag was ready a median 12 minutes after flint and steel, and the next step named the portal in 42 of the about 630 minutes it stayed ready.',
		readers: ['coordinator/src/portal-bag.mjs bagReadyStep, portalErrand, errandOrder, skipsIronTrip (per call)', 'coordinator/src/portal-bag.mjs bagReadyInstructions (per workspace)'],
		temporary: { retireBy: '2027-01-31', retireTest: 'One AI decision at each of the 62 recorded ready-bag moments, then staged plays from saved moments, both ways: default on when the portal is lit within 30 minutes clearly more often and no more bots die within 15 minutes of entering the Nether; else delete.' } }),
	entry({ name: 'chat.hearsName', env: 'MINEAGEN_CHAT_HEARS_NAME', property: 'mineagen.chat.hearsName', side: 'server', default: false, parser: ON_WORD,
		propertyParser: JAVA_GET_BOOLEAN, status: 'experimental',
		reason: "A player's line in ordinary chat wakes the bot it is meant for: it says the bot's name, that player spoke to the bot in the last minute, or the bot is the one beside them (nearest within 16 blocks, or the only bot with the only player). The AI answers in ordinary chat or stays silent. An operator's line can become a task; everyone else's is talk, under the same limit as whispers. Off, ordinary chat is read only when something else wakes the bot: of 160 written player lines 97 were not heard when said, and 90 of those expected an answer.",
		readers: ['HeardName.java on (per message)'],
		temporary: { retireBy: '2027-01-31', retireTest: 'With it on, at least 80 of 84 written ordinary lines that expect an answer get one within 30 seconds in a live room, at most 2 of 7 that do not get one, and a game with nobody talking plays the same; then default on and drop the switch.' } }),
	entry({ name: 'chat.sideJobs', env: 'MINEAGEN_CHAT_SIDE_JOBS', property: 'mineagen.chat.sideJobs', side: 'both', default: false, parser: ON_WORD,
		propertyParser: JAVA_GET_BOOLEAN, status: 'experimental',
		reason: "While the bot has a task, an operator's request goes to the AI instead of replacing the task when its first word is on a list (get, make, bring). The AI does it first and goes back, or calls takeTask with change after, correct, instead or stop. Off, 'bring me my stuff' ends the task it was on and nothing keeps that task.",
		readers: ['chat-lines.mjs sideJobs (per call; the takeTask field when the process starts)', 'ServerAgentConversationRouter.java routePlayerGoal (per message)', 'ModelTaskRequestHandler.java change (per request)'],
		temporary: { retireBy: '2027-01-31', retireTest: 'On the written lines said to a working bot the AI keeps, queues or ends the task as the writer marked it in at least 9 of 10, against the word list, and no task is lost that the line did not call off; then default on and drop the switch.' } }),
	// find-search.mjs skipClimb(): per search.
	entry({ name: 'find.skipClimb', env: 'MINEAGEN_FIND_SKIP_CLIMB', side: 'coordinator', default: false, parser: ON_WORD, status: 'experimental',
		reason: 'A surface search whose highest footing in sight is 12 blocks up or more goes straight to its walks; that climb is tried once, later, when every heading is shut. Lower hills are climbed first, as before. In 36 recorded games 91 climbs of 12 and more arrived 6 times and found no way up 53 times (the rest were broken off or got stuck), and those searches saw their target within a minute no more often than ones that began with a walk (36 of 88 against 138 of 307); lower climbs did at least as well as a walk (85 of 146).',
		readers: ['find-search.mjs skipClimb (per search)'],
		temporary: { retireBy: '2027-01-31', retireTest: 'Full games on against off on one build: surface searches see their target no later and no less often; then the climb is deleted.' } }),
	// ServerTravelController.java boatEnabled(): per tick of a trip.
	entry({ name: 'travel.boat', env: 'MINEAGEN_TRAVEL_BOAT', property: 'mineagen.travel.boat', side: 'server', default: false, parser: ON_WORD,
		propertyParser: JAVA_GET_BOOLEAN, status: 'experimental',
		reason: 'A trip with a boat in the bag puts it down at wide water where that saves time, rows, gets out at the best landing and takes the boat along; a trip ordered from a boat rows on. Before, no order could ride a boat: travel_to refused as soon as the body was seated. A job players ask for; in 29 recorded games it would have saved at most about 0.2 minutes a game.',
		readers: ['ServerTravelController.java boatEnabled (per tick of a trip)'],
		temporary: { retireBy: '2027-01-31', retireTest: 'Sea crossings on places nobody picked, on against off on one build: more crossings finished, faster, no more deaths, boat still in the bag; then default on and drop the switch.' } }),
	// WaterCrossing.java enabled(): per walk or dig.
	entry({ name: 'dig.throughWater', env: 'MINEAGEN_DIG_THROUGH_WATER', property: 'mineagen.dig.throughWater', side: 'server', default: false, parser: ON_WORD,
		propertyParser: JAVA_GET_BOOLEAN, status: 'experimental',
		reason: 'Where water would end a walk or dig (WATER_AHEAD, or TUNNEL_FLOODED by water), the body plans the quickest way past it over the ground it has seen and takes it: it fills what leaks with blocks from the bag, digs those out again where the way goes, wades, swims up, or begins again some way off; at most six times and two minutes an order. It never opens a cell beside seen lava, and with little breath left it goes for air (needs dig.leaveWater). Before, the order ended there.',
		readers: ['WaterCrossing.java enabled (per walk and dig)'],
		temporary: { retireBy: '2027-01-31', retireTest: 'The same random places with it on against off: more orders finished, no more deaths or drownings, no more game-minutes per finished order; then default on and drop the switch.' } }),
]);

/** The Nether preparation rules prep.rulesOff turns off together. */
export const PREP_RULES = Object.freeze(['stock.foodFloor', 'stock.portalGate', 'stock.descentGate', 'kit.netherEntry', 'kit.ironTripArmour']);

const BY_NAME = new Map(SWITCHES.map((item) => [item.name, item]));
if (BY_NAME.size !== SWITCHES.length) throw new Error('switch names must be unique');

function parseOrRefuse(item, parser, raw, label) {
	try { return parser.parse(raw); } catch (error) {
		if (error instanceof SwitchValueError) throw new SwitchValueError(`${label} ${error.message}`);
		throw error;
	}
}

/**
 * One switch's value and where it came from: `default`, `env`, `property`, or `unseen` when the value could depend on a
 * Java property this process cannot read (the coordinator never sees the server's -D flags; pass `properties` to say).
 */
function resolveOne(item, env, properties) {
	// prep.rulesOff set: each member reads off, whatever its own variable says (the value came from the environment).
	if (PREP_RULES.includes(item.name) && resolveOne(BY_NAME.get('prep.rulesOff'), env, properties).value === true) return { value: false, source: 'env' };
	const raw = item.env ? env?.[item.env] : undefined;
	const fromEnv = raw == null ? null : parseOrRefuse(item, item.parser, raw, item.env);
	if (!item.property) return fromEnv === null ? { value: item.default, source: 'default' } : { value: fromEnv, source: 'env' };
	// Two sources are on when either is (the readers OR them): a true env value settles it without the property.
	if (fromEnv === true) return { value: true, source: 'env' };
	if (properties == null) return { value: fromEnv ?? item.default, source: 'unseen' };
	const propertyRaw = properties[item.property];
	const fromProperty = propertyRaw === undefined || propertyRaw === null ? null
		: parseOrRefuse(item, item.env ? item.propertyParser : item.parser, propertyRaw, `-D${item.property}`);
	if (!item.env) return fromProperty === null ? { value: item.default, source: 'default' } : { value: fromProperty, source: 'property' };
	if (fromProperty === true) return { value: true, source: 'property' };
	if (fromEnv !== null) return { value: false, source: 'env' };
	if (fromProperty !== null) return { value: false, source: 'property' };
	return { value: item.default, source: 'default' };
}

/**
 * Every switch resolved: Map name -> { value, source }. `properties` is the server's Java properties when known (a
 * launcher that sets -D flags can pass them); without it, property switches report `unseen`. A value its reader would
 * refuse (an unknown experience mode) throws SwitchValueError, as the reader does.
 */
export function resolveSwitches(env = process.env, { properties = null, sides = SIDES } = {}) {
	const resolved = new Map();
	for (const item of SWITCHES) if (sides.includes(item.side)) resolved.set(item.name, Object.freeze(resolveOne(item, env, properties)));
	return resolved;
}

/** One switch by name, resolved: { value, source }. */
export function getSwitch(name, env = process.env, options = {}) {
	const item = BY_NAME.get(name);
	if (!item) throw new TypeError(`unknown switch ${name}`);
	return Object.freeze(resolveOne(item, env, options.properties ?? null));
}

export const switchEntry = (name) => BY_NAME.get(name) ?? null;

function shown(value) {
	if (value === true) return 'on';
	if (value === false) return 'off';
	if (Array.isArray(value)) return value.length ? value.join(',') : '-';
	return String(value);
}

/**
 * The resolved set for a startup log line and a result record. `line` is `switches name=value ...` with `@env` or
 * `@property` after a value that was set and `?` after one the process could not see; `record` is JSON-safe
 * { name: { value, source } }. The Java mirror's describe() writes the same line for its switches (for ASCII values).
 */
export function describeSwitches(resolved) {
	const words = [];
	const record = {};
	for (const [name, { value, source }] of resolved) {
		words.push(`${name}=${shown(value)}${source === 'default' ? '' : source === 'unseen' ? '?' : `@${source}`}`);
		record[name] = { value: Array.isArray(value) ? [...value] : value, source };
	}
	return Object.freeze({ line: `switches ${words.join(' ')}`, record });
}
