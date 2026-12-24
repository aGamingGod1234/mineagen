import { constrainGoalBoundNavigation, constrainNavigationAction } from './goal-bound-navigation.mjs';
export { constrainGoalBoundNavigation };
import { offWay, stepTargetText } from './ore-lead-geometry.mjs';
import { forgetResourceResult, knownResources, newResourceMemory, rememberKnownBlocks, rememberResources } from './seen-resources.mjs';
/** How often the dig-seen ore rows are merged from the observed-memory store, per agent. */
const KNOWN_ORE_MS = 5_000;
const FULL_IRON_TRIP_MS = 900_000;
// kit.ironTripArmour: the least time between two of an agent's chestplate iron top-ups (each capped at 2.5 min).
const IRON_TOPUP_SPACING_MS = 300_000;
const SKY_TOP_NEAR = 8;
const SKY_TOP_SPOTS = 32;
import { createHash, randomUUID } from 'node:crypto';
import { holdCancelRefusal } from './spawner-hold.mjs';
import { validateTraceId } from './control-latency-registry.mjs';
import { ExplorationOccupancy, extractPosition as observationPosition, observationWorldId } from './explore-frontier.mjs';
import { hasDurableObservationFacts, RecoveryProgressStore } from './recovery-progress-wrap.mjs';
import { RepeatedFailureLedger } from './repeated-failure.mjs';
import { failureChange, failureFacts, isFailureResult, triedText } from './failure-schema.mjs';
import { classifyBodyFailure, composeTwoCallView } from './two-call-llm-wrap.mjs';
import { DugStairs, PlacedWorkstations } from './resource-facts.mjs';
import { howto, howtoHoldings } from './howto.mjs';
import { manualTableDrop, recoveredBreak, recoverTable } from './table-recovery.mjs';
import { ConcurrentPlans, mineTarget } from './concurrent-plan.mjs';
import { getSwitch } from './switches.mjs';
import { firstStepWake, noteTold, takesOver } from './newer-order.mjs';
import { Habits } from './system1/habits.mjs';
import { matchesAction, serverTimingTraceFields, modelActionObservation, terminalReceipt } from './action-feedback.mjs';
import { continuationStop } from './travel-continuation.mjs';
import { OrderLedger } from './order-ledger.mjs';
import { minecraftCapabilities, normalizeMinecraftToolCall, toolResultContent, UNSEARCHABLE_BLOCKS } from './native-minecraft-tools.mjs';
import { lootLedger, rememberStructures, runObtain } from './obtain-runner.mjs';
import { gatherBodyAt, gatherInReach, gatherStand, gatherStepTimeout, gatherTarget, gatherSide, refusedGatherFloor } from './gather-targets.mjs';
import { runEnchant } from './enchant-run.mjs';
import { runBrew } from './brew-run.mjs';
import { pageRows } from './loot-step.mjs';
import { isStationOrder } from './station-order.mjs';
import { SkillJobs, mobSteer } from './skill-jobs.mjs';
export { gatherStepTimeout } from './gather-targets.mjs';
// Slots per menu page obtain's loot step asks for: one chest row.
const MENU_PAGE = 9;
import { resolveObtainItem } from './obtain-plan.mjs';
import { IRON_KIT_ITEMS, KIT_CRAFT_TIMEOUT_MS, keepKit, netherKitEnabled, tripOverruleEnabled } from './kit-habit.mjs';
import { runInventoryRepair } from './inventory-repair.mjs';
import { portalNextStage } from './skill-fits.mjs';
import { nativeOperationRejection } from './native-operation-contract.mjs';
import { ReflexBook, STANCE_SETTINGS } from './reflexes.mjs';
import { LeftPools, portalErrand, runErrand, skipsIronTrip } from './portal-bag.mjs';
import { hostileIsDanger, searchFor } from './find-search.mjs';
import { groundOfView, mergeSurveys, sweepKey, sweepSightings, sweepView, wrapDegrees } from './camera-sweep.mjs';
export { groundOfView, mergeSurveys } from './camera-sweep.mjs';
import { ORE_LEAD_STEPS, ORE_LEAD_STOP_CODE, STEP_ACTIONS, oreLeadRows, sameVein, stepOreLead } from './wake-filter.mjs';
import { MINE_REACH, harvestable, oreNeeded } from './need-sources.mjs';
import { keepOre, withOreSeen } from './order-stops.mjs';
import { defaultServiceTier } from './constants.mjs';
import { actionLeaseTimeoutMs, requestedActionTimeoutMs } from './work-lease-supervisor.mjs';
import { PLAN_COUNT_ACTIONS, countSkillDurationMs, planCountDefault } from './plan-count.mjs';
import { WALL_CLOCK, completeClock } from './game-clock.mjs';

const FORGET_REASONS = /agent_removed|server_replaced|coordinator_stopped/;
const TERMINAL_ACTION_STATES = new Set(['SUCCEEDED', 'FAILED', 'CANCELLED', 'TIMED_OUT']);
// The server publishes the new body and the action receipt separately. Bound the wait in wall time even if play pauses.
const RESPAWN_RECEIPT_GRACE_MS = 1_500;
/** Heartbeat retries for one failure whose steers the provider keeps rejecting, before it waits for the next turn. */
const MAX_FAILURE_STEER_ATTEMPTS = 3;
// Standalone calls whose next decision depends on the changed inventory or body get one fresh terminal sample.
// use_item is sampled only when it eats or drinks (see #consumesHeldItem): a shield or bow user must react at once.
// Run-2 action/read joins: fresh views are also needed after turning (8 Sol inspect transitions)
// and raw move_to (2 Opus inspect transitions), alongside the existing mining/navigation facts.
const POST_ACTION_OBSERVATION_TYPES = new Set(['pick_up_item', 'break_block', 'dig_to', 'navigate_to', 'travel_to', 'move_to', 'look_at', 'craft_inventory', 'craft_table', 'use_item']);
const DRINKS = new Set(['minecraft:potion', 'minecraft:honey_bottle', 'minecraft:milk_bucket', 'minecraft:ominous_bottle']);
const TRAVEL_ACTIONS = new Set(['navigate_to', 'move_to', 'travel_to']);
// Survey's clear-air sight range, stated once in the survey tool description.
const SURVEY_FULL_RANGE = 256;
// One heading's compact sightings, each identified by what and where it is so a later heading can supersede it.
// The same coordinates in another dimension are another place, so the dimension is part of the identity.
const SWEEP_REUSE_MS = 60_000, SWEEP_REUSE_BLOCKS = 8;
// Missed places kept per agent: enough for a game's worth of searches, oldest dropped first.
const MISSED_PLACES = 64;
// The server publishes its post-result observation in the same tick as the result. Live, with eight agents on a
// loaded machine, the first one arrived a median 13 ms and p95 34 ms after the result; 40 ms (under one tick)
// held the miss rate at 0.2% of results, and 75 ms did no better. Past it the explicit request takes over, so a
// miss costs at most this much. The wait only starts once an agent's last results were each followed by a
// publication, so a server that does not publish after results (or an agent whose publication was missed)
// keeps requesting at once.
const POST_RESULT_PUBLICATION_GRACE_MS = 40;
const PUBLICATION_EVIDENCE_RESULTS = 2;
// A danger interrupt that lands on a sequence step with steps after it waits this long, in total per call, for quick
// steps to finish. Live (rx113 rooms), Opus answered skeletons and blazes with [equip shield, select sword,
// fight_target]; the arrow steer cut the 0.25 s equip, the fight never started, and three turns in a row repeated it.
// Equip, select and place steps finish in 0.1-0.3 s, so the steer still arrives at the first step that takes time.
const SEQUENCE_STEP_SETTLE_MS = 800;
const EXPIRED = Symbol('expired');
// A direct model body command takes the body from a firing reflex.
// replace_action is one too; it yields in its own branch, once the replacement is accepted and before the old action is cancelled.
const REFLEX_YIELD_KINDS = new Set(['action', 'start_action', 'sequence', 'lookAround', 'gather', 'find', 'obtain', 'repair_inventory']);
const STOOD_STILL_KINDS = new Set(['action', 'start_action', 'sequence', 'lookAround', 'gather', 'find', 'obtain', 'repair_inventory']);
const BODY_SEEN_VERBS = new Set(['travel_to', 'dig_to']);
const STEP_RUNNING_NOTE = 'End your turn: the step runs on its own and you are woken when it ends or the body stops it, or for danger your reflexes did not handle, chat or death.';
// keepGoing: at most this many legs in one chain, so a model that never replies still gets a completion wake.
export const MAX_KEEP_GOING_LEGS = 8;
// The body publishes a position in the tick that ends a walk. A lost push
// must hand control back to the model even on a paused game clock.
const LEASE_RENEW_MS = 5_000;
const LEG_PUBLICATION_MS = 1_500;
// A newly mined item needs ten game ticks before the player can collect it.
const DIG_PICKUP_TICKS = 11;
const RUNNING_ACTION_STATES = new Set(['RUNNING', 'PREPARING', 'CANCELLING', 'CANCELLATION_UNCONFIRMED']);
// Body calls that may carry reflex rules to install before they act.
const REFLEX_CARRIER_KINDS = new Set(['action', 'sequence', 'gather', 'find', 'obtain']);
// Rejections about handles or body ownership carry the current handles so the next call can succeed.
const HANDLE_CONTRACT_CODES = new Set(['STALE_ACTION', 'NATIVE_ACTION_IN_PROGRESS', 'CANCELLATION_IN_PROGRESS']);
// Waiting only stops repeating the finished work; new operator requests stay the model's to act on.
export const AWAITING_CONFIRMATION_MESSAGE = 'The remaining condition requires operator confirmation. Report completion once, then end this turn when safe. Do not repeat the finished work or finish checks while waiting. You still own your body: defend, flee, escape hazards, breathe, eat or equip as needed without operator permission; confirmation stays pending. Only operator:true direct/voice requests may change work; other messages supply facts or invite replies. After handling a new operator request, call finish again.';

// The model's tool behind a blocking walk's action, for the ore lead's resume line.
const BLOCKING_WALK_TOOLS = Object.freeze({ navigate_to: 'moveTo', travel_to: 'travelTo' });
// Blocks from a walk's target within which a vein is the one the walk is going for.
const ORE_LEAD_TARGET = 4;

export class NativeToolRuntime {
	#bridge;
	#registry;
	#onFinish;
	#trace;
	// When each body last finished an action with nothing dispatched since: a body call arriving later reports how long
	// the body stood still waiting for it (stoodStillMs), the cost of deciding one call at a time.
	#bodyIdleSince = new Map();
	#disposals = new Set();
	#bodyDispatches = new Map();
	#observations = new Map();
	#portalSearches = new Map();
	#lastLive = new Map();
	#holdCancelRefusals = new Map();
	#actions = new Map();
	#pendingRespawns = new Map();
	#plans = new ConcurrentPlans();
	#environment;
	#completions = new Map();
	#staleActions = new Map();
	#occupancy;
	#memoryLoads = new Map();
	#memoryReady = new Set();
	#pendingSpatial = new Map();
	// The generation of each agent's latest spatial observation, drawn from one counter that is never reset or reused,
	// so a delayed forgetting disposal can tell whether any later body already wrote.
	#spatialWrites = new Map();
	#spatialGeneration = 0;
	#recovery = new RecoveryProgressStore();
	#placedWorkstations = new PlacedWorkstations();
	#lastSweeps = new Map();
	// Remembered places a search went to and did not see its target at, or could not reach: later searches skip them.
	#missedPlaces = new Map();
	#leftPools = new Map();
	// The last spot each body stood on under open sky: the way up out of a wet hole or a flooded chamber ends there.
	#openSky = new Map();
	// Open-sky spots stood on near the last one (SKY_TOP_NEAR blocks across): the highest is the ground a stair was cut down from.
	#skyTop = new Map();
	#dugStairs = new DugStairs();
	#decorateObservation;
	#requestObservation;
	#inspectObservation;
	#inspectedTargets = new Map();
	#notebook;
	#executionSettings;
	#memoryOperation;
	#taskContext; #memoryObservation;
	#taskPlan;
	#planVocabulary;
	#knownStations;
	#planNeeds;
	/** System 1 habits that run before the model's order (system1/habits.mjs). */
	#habits;
	#orders = new OrderLedger({ now: () => this.#stepNow() });
	#onRuntimeEvent;
	#onWorkStarted;
	#onModelActionCancelled;
	#sweeps = new Map();
	#sessionId;
	#receipts = new Map();
	// Private request metadata follows the bounded receipt lifetime; actionStatus never exposes it.
	#receiptRequests = new WeakMap();
	#repeatedFailures = new RepeatedFailureLedger();
	// Where the last body action ended, so the next one starts from a sample no older than that end.
	#bodyEnds = new Map();
	// Delivered action identities, bounded to the same 64-entry history as receipts.
	#deliveredFailures = new Map();
	// Independent reservations per agent and action, until each input is consumed or rejected.
	#reservedFailures = new Map();
	// Wake protection for a retained failure: 'inflight' while a steer carrying it awaits the provider, 'settled' once one
	// was accepted. Absent means still owed. Kept apart from #deliveredFailures, which also counts tool results the
	// adapter has not published yet and only dedupes the failure text.
	#failureSteers = new Map();
	// Undelivered requests survive turn cleanup, bounded like the receipt history.
	#failedRequests = new Map();
	#executionEpochs = new Map();
	#postResultSamples = new Map();
	// keepGoing chains by agent: every leg's actionId names the chain, so the model's first handle stays usable.
	#legChains = new Map();
	// The chain the next model body action dispatched for this agent joins (set just before that dispatch).
	#pendingLegChains = new Map();
	#publicationStreaks = new Map();
	#sequenceFinishReservations = new Map();
	#blockingToolRuns = new Map();
	// A do_step that runs to its result (gather, craft, smelt) while it runs; background steps are their running action.
	#steps = new Map();
	// Background obtain and find (skill-jobs.mjs): the call returns RUNNING and the job's end wakes the model.
	#jobs = new SkillJobs({ blockingRun: (record, operation) => this.#withBlockingToolRun(record, operation), epoch: (agentId) => this.#executionEpoch(agentId),
		latest: (agentId) => this.#observations.get(agentId), steps: this.#steps, orders: this.#orders, action: (agentId) => this.#actions.get(agentId),
		cancel: (record, actionId, by) => this.#cancelAction(record, { kind: 'cancel_action', actionId, goalRevision: record.goalRevision }, { by }),
		interrupt: (agentId, options) => this.interruptBlockingTool(agentId, options), disarm: (agentId) => { if (this.#armedDangerInterrupts.get(agentId) === true) this.disarmBlockingInterrupt(agentId); },
		workStarted: (...args) => this.#onWorkStarted(...args), onEvent: (...args) => this.#onRuntimeEvent(...args), now: () => this.#stepNow(), trace: (...args) => this.#trace(...args) });
	// The admitted background do_step per agent: its intent's action id, the leg running now and its until sighting.
	#stepRuns = new Map();
	// Per agent, for the ore sighting wake (stepOreLead): the step it follows and the veins in reach seen during it, and
	// the wake line still to show (oreLeadLine).
	#oreLeads = new Map();
	// Workstations obtain placed and has not picked up yet, per agent, across obtain calls.
	#obtainPlaced = new Map();
	#kitHabit = false;
	// kit.ironTripArmour: when each agent's last chestplate iron top-up started (#stepNow clock).
	#ironTopUps = new Map();
	/** Per agent: every source the body has seen (seen-resources.mjs), fed by each stored observation. */
	#resources = new Map();
	// Agents whose next blocking body tool starts already interrupted: a danger steer is waiting for a tool boundary the
	// model has not reached, so the tool it issues next was chosen without the danger (see interruptBlockingTool).
	#armedDangerInterrupts = new Map();
	#takeovers = new Map();
	#communications = new Map();
	#reflexes;
	#sequence = 0;
	#publicationGraceMs;
	#sequenceStepSettleMs;
	#cancelAckTimeoutMs;
	// Gameplay time (searches, gather, obtain, waits): wall time unless a fixture passes a game clock.
	#clock;
	/** Wall time a single-player pause began, or null (see {@link serverPaused}). */
	#pausedAtEpochMs = null;
	/** Wall time spent in single-player pauses that have ended. */
	#pauseHeldMs = 0;
	/**
	 * The clock a step's own time budget runs on (obtain, gather, find): the gameplay clock without the time spent in
	 * single-player pauses, as the body's game-time limits stood still then. A fixture's game clock already stops.
	 */
	#stepNow = () => (this.#clock !== WALL_CLOCK ? this.#clock.now()
		: this.#clock.now() - this.#pauseHeldMs - (this.#pausedAtEpochMs === null ? 0 : Date.now() - this.#pausedAtEpochMs));

	constructor({
		// { now(), sleep(ms), setTimeout?, clearTimeout?, observe? } (game-clock.mjs); it is fed every stored sample.
		clock = WALL_CLOCK,
		environment = process.env,
		bridge,
		registry = null,
		onFinish = async () => ({ state: 'FINISH_REQUESTED' }),
		trace = () => {},
		decorateObservation = null,
		requestObservation = null,
		inspectObservation = null,
		notebook = null,
		executionSettings = null,
		memoryOperation = null,
		taskContext = null,
		taskPlan = null,
		planVocabulary = null,
		knownStations = null,
		planNeeds = null,
		// The surface stock still asked for at a lit portal (live-task-view.mjs portalStock): {item, count, line, portals, worldId, deaths}.
		portalStock = null,
		// The surface food stock still asked for before going down (live-task-view.mjs descentStock): {item, count, line, y, worldId, deaths}.
		descentStock = null,
		memoryObservation = null,
		onRuntimeEvent = () => {},
		onWorkStarted = () => () => {},
		onModelActionCancelled = () => {},
		sessionId = randomUUID(),
		occupancy = new ExplorationOccupancy(),
		publicationGraceMs = POST_RESULT_PUBLICATION_GRACE_MS,
		sequenceStepSettleMs = SEQUENCE_STEP_SETTLE_MS,
		cancelAckTimeoutMs = 10_000,
		// The coordinator passes a book with the default survival rules; standalone runtimes (probes, tests) hold the model's rules only.
		reflexBook = new ReflexBook({ defaults: [], ...(clock === WALL_CLOCK ? {} : { now: () => clock.now() }) }),
		// After each obtain that succeeds, keep the kit from held items (kit-habit.mjs). Off for bare runtimes and tests.
		kitHabit = false,
	} = {}) {
		if (typeof bridge?.send !== 'function') throw new TypeError('bridge.send must be a function');
		this.#clock = completeClock(clock);
		if (registry !== null && typeof registry?.get !== 'function') throw new TypeError('registry.get must be a function');
		if (typeof onFinish !== 'function') throw new TypeError('onFinish must be a function');
		if (typeof trace !== 'function') throw new TypeError('trace must be a function');
		if (decorateObservation !== null && typeof decorateObservation !== 'function') throw new TypeError('decorateObservation must be a function');
		if (requestObservation !== null && typeof requestObservation !== 'function') throw new TypeError('requestObservation must be a function');
		if (inspectObservation !== null && typeof inspectObservation !== 'function') throw new TypeError('inspectObservation must be a function');
		if (notebook !== null && ['writeNote', 'query', 'recordReceipt'].some((method) => typeof notebook[method] !== 'function')) throw new TypeError('notebook must support writeNote, query, and recordReceipt');
		if (executionSettings !== null && typeof executionSettings !== 'function') throw new TypeError('executionSettings must be a function');
		if (memoryOperation !== null && typeof memoryOperation !== 'function') throw new TypeError('memoryOperation must be a function');
		if (taskContext !== null && typeof taskContext !== 'function') throw new TypeError('taskContext must be a function');
		if (memoryObservation !== null && typeof memoryObservation !== 'function') throw new TypeError('memoryObservation must be a function');
		if (typeof sessionId !== 'string' || !/^[a-zA-Z0-9._-]{1,128}$/.test(sessionId)) throw new TypeError('sessionId must be 1..128 safe identifier characters');
		this.#kitHabit = kitHabit === true;
		if (['ingest', 'candidates', 'load', 'flush', 'clear'].some((method) => typeof occupancy?.[method] !== 'function')) throw new TypeError('occupancy must support observed-memory lifecycle and candidate queries');
		this.#bridge = bridge;
		this.#registry = registry;
		this.#onFinish = onFinish;
		this.#trace = (event, fields) => {
			if (event === 'native_tool_dispatch_started' && fields?.actionType !== 'chat') {
				this.#bodyIdleSince.delete(fields.agentId);
				this.#bodyDispatches.set(fields.actionId, fields.agentId);
				if (this.#bodyDispatches.size > 256) this.#bodyDispatches.delete(this.#bodyDispatches.keys().next().value);
			} else if (event === 'native_tool_action_completed' && this.#bodyDispatches.get(fields?.actionId) === fields.agentId) {
				this.#bodyDispatches.delete(fields.actionId);
				this.#bodyIdleSince.set(fields.agentId, Date.now());
			}
			try {
				const completion = trace(event, fields);
				if (completion !== undefined) Promise.resolve(completion).catch(() => {});
			} catch { /* diagnostics cannot interrupt gameplay */ }
		};
		this.#environment = environment;
		this.#decorateObservation = decorateObservation;
		this.#requestObservation = requestObservation;
		this.#inspectObservation = inspectObservation;
		this.#notebook = notebook;
		this.#executionSettings = executionSettings;
		this.#memoryOperation = memoryOperation;
		this.#taskContext = taskContext;
		this.#taskPlan = taskPlan;
		if (planVocabulary !== null && typeof planVocabulary !== 'function') throw new TypeError('planVocabulary must be a function');
		this.#planVocabulary = planVocabulary;
		this.#knownStations = knownStations;
		if (planNeeds !== null && typeof planNeeds !== 'function') throw new TypeError('planNeeds must be a function');
		this.#planNeeds = planNeeds;
		this.#habits = new Habits({ environment, portalStock, descentStock, body: {
			latest: (agentId) => this.#observations.get(agentId),
			acting: (agentId) => this.#actions.has(agentId),
			blocking: (agentId) => this.#blockingToolRuns.has(agentId),
			reflexFiring: (agentId) => this.#reflexes.firing(agentId),
			now: () => this.#clock.now(),
			instincts: id => this.#reflexes.stance(id) != null && this.#reflexes.isDefault(id, 'default-retreat'),
			epoch: (agentId) => this.#executionEpoch(agentId),
			observe: (record, options) => this.#observe(record, options),
			inspect: (tool, record, options) => this.#inspect(tool, record, options),
			executeAction: (...args) => this.#executeAction(...args),
			withBlockingToolRun: (record, operation) => this.#withBlockingToolRun(record, operation),
			searchBody: (...args) => this.#searchBody(...args),
			knownSources: (agentId, observation, pattern) => this.#occupancy.knownSources?.(agentId, observation, pattern),
			trace: (event, fields) => this.#trace(event, fields),
		} });
		this.#memoryObservation = memoryObservation;
		if (typeof onRuntimeEvent !== 'function') throw new TypeError('onRuntimeEvent must be a function');
		this.#onRuntimeEvent = onRuntimeEvent;
		if (typeof onWorkStarted !== 'function') throw new TypeError('onWorkStarted must be a function');
		this.#onWorkStarted = onWorkStarted;
		if (typeof onModelActionCancelled !== 'function') throw new TypeError('onModelActionCancelled must be a function');
		this.#onModelActionCancelled = onModelActionCancelled;
		this.#sessionId = sessionId.length <= 36 ? sessionId : createHash('sha256').update(sessionId).digest('hex').slice(0, 32);
		this.#occupancy = occupancy;
		if (!Number.isFinite(publicationGraceMs) || publicationGraceMs < 0) throw new TypeError('publicationGraceMs must be a nonnegative number');
		this.#publicationGraceMs = publicationGraceMs;
		if (!Number.isFinite(sequenceStepSettleMs) || sequenceStepSettleMs < 0) throw new TypeError('sequenceStepSettleMs must be a nonnegative number');
		this.#sequenceStepSettleMs = sequenceStepSettleMs;
		if (!Number.isFinite(cancelAckTimeoutMs) || cancelAckTimeoutMs <= 0) throw new TypeError('cancelAckTimeoutMs must be a positive number');
		this.#cancelAckTimeoutMs = cancelAckTimeoutMs;
		this.#reflexes = reflexBook;
	}

	async initializeMemory(agentId) {
		if (this.#memoryReady.has(agentId)) return;
		let pending = this.#memoryLoads.get(agentId);
		if (pending === undefined) {
			pending = Promise.resolve().then(() => this.#occupancy.load(agentId)).then(() => {
				for (const observation of this.#pendingSpatial.get(agentId) ?? []) this.#occupancy.ingest(agentId, observation, { snapshot: false, admitted: true });
				this.#pendingSpatial.delete(agentId);
				this.#memoryReady.add(agentId);
			});
			this.#memoryLoads.set(agentId, pending);
		}
		try { await pending; }
		finally { if (this.#memoryLoads.get(agentId) === pending) this.#memoryLoads.delete(agentId); }
	}

	#rememberSpatial(agentId, observation) {
		this.#spatialWrites.set(agentId, ++this.#spatialGeneration);
		// Only samples admitted in event-sequence order reach here.
		if (this.#memoryReady.has(agentId)) { this.#occupancy.ingest(agentId, observation, { snapshot: false, admitted: true }); return; }
		const queued = this.#pendingSpatial.get(agentId) ?? [];
		queued.push(observation);
		this.#pendingSpatial.set(agentId, queued.slice(-32));
		this.initializeMemory(agentId).catch((error) => this.#trace('native_spatial_memory_failed', { agentId, reasonCode: error?.code ?? 'MEMORY_LOAD_FAILED' }));
	}

	async #flushSpatial(agentId) {
		await this.initializeMemory(agentId);
		await this.#occupancy.flush(agentId);
	}

	/** Per-agent memory obtain keeps across calls: stations placed, furnace loads, flooded approaches, loot. */
	#obtainMemory(agentId, observation = null) {
		if (!this.#obtainPlaced.has(agentId)) this.#obtainPlaced.set(agentId, { placed: [], loads: [], approaches: [] });
		const kept = this.#obtainPlaced.get(agentId);
		// The loot ledger is one world's: a replacement world's chests and villages are new (as #108's resource memory).
		kept.looted = lootLedger(kept.looted, observation ? observationWorldId(observation) ?? null : null);
		return kept;
	}

	#rememberResources(agentId, observation) {
		// One memory per agent and world: a replacement world's blocks are not the old world's sources.
		const worldId = observationWorldId(observation) ?? null;
		if (!this.#resources.has(agentId) || this.#resources.get(agentId).worldId !== worldId) this.#resources.set(agentId, { ...newResourceMemory(), worldId });
		try {
			const memory = this.#resources.get(agentId);
			rememberResources(memory, observation, { now: Date.now() });
			// Ores a dig sighted through rock live in the observed-memory store: rows with enclosed: true. Its scan walks every
			// remembered block, so it runs at most every KNOWN_ORE_MS per agent, not on every sample.
			if (!(Date.now() - (memory.knownOresAt ?? 0) < KNOWN_ORE_MS)) {
				memory.knownOresAt = Date.now();
				const known = this.#occupancy?.knownSources?.(agentId, observation, /_ore$|^minecraft:ancient_debris$/);
				if (known?.blocks?.length) rememberKnownBlocks(memory, observation, known.blocks, { now: Date.now(), tick: known.tick });
			}
		} catch { /* a malformed sample adds nothing */ }
	}

	/** Sources this agent has seen in its current world (seen-resources.mjs rows, nearest first from `observation`). */
	resourcesFor(agentId, query = {}, observation = this.#observations.get(agentId)?.observation ?? {}) {
		return knownResources(this.#resources.get(agentId) ?? newResourceMemory(), observation, query);
	}

	/** The observation a helper reads, with the sources seen so far (seenResources, nearest first) attached. */
	#withResources(agentId, observation) {
		const memory = this.#resources.get(agentId);
		if (!memory || !observation || typeof observation !== 'object') return observation;
		// Read only: the memory is updated once per stored observation (#storeObservation), never again per helper read.
		return { ...observation, seenResources: knownResources(memory, observation) };
	}

	updateObservation(record, observation, options = {}) {
		const stored = this.#storeObservation(record, observation, options);
		if (stored) this.#notePublishedSample(record);
		return stored;
	}

	/**
	 * The server publishes an attention observation after every action result, in
	 * the same tick and after physics. Only pushes delivered in wire order after the
	 * result count, so a requested sample taken before the result cannot satisfy it.
	 */
	#notePublishedSample(record) {
		const pending = this.#postResultSamples.get(record.agentId);
		if (pending === undefined || pending.goalRevision !== record.goalRevision) return;
		// A forced local update (a synthetic death notice) is stored at the last live sequence, which is no newer
		// than the result: it must neither satisfy the barrier nor count as proof that the server published.
		const stored = this.#observations.get(record.agentId);
		if (stored?.goalRevision !== record.goalRevision || stored.eventSequence <= pending.eventSequence) return;
		if (pending.published) {
			this.#legChains.get(record.agentId)?.pickup?.();
			return;
		}
		pending.published = true;
		pending.publishedTick = stored.observation.world?.gameTime;
		this.#publicationStreaks.set(record.agentId, (this.#publicationStreaks.get(record.agentId) ?? 0) + 1);
		pending.wake?.();
	}

	#storeObservation(record, observation, { eventSequence = 0, conversation = undefined, force = false } = {}, reuseWorldFacts = false) {
		validateRecord(record);
		if (!Number.isSafeInteger(eventSequence) || eventSequence < 0) throw new TypeError('eventSequence must be a nonnegative safe integer');
		if (force !== true && force !== false) throw new TypeError('force must be a boolean');
		const latest = this.#observations.get(record.agentId);
		if (!force && latest?.goalRevision === record.goalRevision && eventSequence <= latest.eventSequence) return false;
		const storedSequence = force && latest?.goalRevision === record.goalRevision
			? Math.max(eventSequence, latest.eventSequence)
			: eventSequence;
		const raw = mergeDeathObservation(observation ?? {}, this.#lastLive.get(record.agentId));
		// A structure row shows only for 30 s after it is first seen: keep every one from every sample, so a later obtain
		// still knows the village it started in (loot-sources.mjs).
		if (raw?.sighted?.structures?.length > 0) { try { rememberStructures(this.#obtainMemory(record.agentId, raw).looted, raw); } catch { /* memory cannot stop a sample */ } }
		// Keep one owned raw snapshot for both internal consumers. Public snapshot
		// methods still clone at their boundaries, so sharing here does not expose
		// mutable coordinator state while avoiding a duplicate deep copy per update.
		const storedObservation = structuredClone(raw);
		const dead = storedObservation.death != null || storedObservation.status === 'PLAYER_DEAD' || storedObservation.player?.dead === true;
		if (dead && netherKitEnabled()) this.#ironTopUps.delete(record.agentId);
		if (hasDurableObservationFacts(raw) && raw.ready !== false && raw.death == null && raw.status !== 'PLAYER_DEAD' && raw.player?.dead !== true) {
			this.#lastLive.set(record.agentId, {
				observation: storedObservation,
				eventSequence: storedSequence,
				goalRevision: record.goalRevision,
			});
		}
		const recovery = reuseWorldFacts ? this.#recovery.snapshot(record.agentId, raw) : this.#recovery.remember(record.agentId, record.goalRevision, raw);
		this.#memoryObservation?.(record, storedObservation, { owned: true, recoveryDeath: recovery?.lastDeath ?? null });
		// A quiet heartbeat is a new sighting. Ingest only its supplied spatial
		// facts (without a snapshot), so absent identities/properties keep their age.
		this.#rememberSpatial(record.agentId, storedObservation);
		this.#rememberResources(record.agentId, storedObservation);
		const player = storedObservation.player;
		if (player?.skyOpen === true && player.onGround !== false && [player.x, player.y, player.z].every(Number.isFinite)) {
			const row = { x: player.x, y: player.y, z: player.z, dimension: storedObservation.world?.dimension ?? null };
			this.#openSky.set(record.agentId, row);
			// One spot per block, and the highest always kept: samples while standing at the stair top would otherwise push it out.
			const block = (spot) => `${Math.floor(spot.x)},${Math.floor(spot.y)},${Math.floor(spot.z)}`;
			const spots = [...(this.#skyTop.get(record.agentId) ?? []).filter((spot) => spot.dimension === row.dimension
				&& Math.hypot(spot.x - row.x, spot.z - row.z) <= SKY_TOP_NEAR && block(spot) !== block(row)), row];
			const top = spots.reduce((best, spot) => spot.y > best.y ? spot : best, row);
			this.#skyTop.set(record.agentId, spots.length <= SKY_TOP_SPOTS ? spots : [top, ...spots.filter((spot) => spot !== top).slice(-(SKY_TOP_SPOTS - 1))]);
		}
		this.#observations.set(record.agentId, {
			goalRevision: record.goalRevision,
			eventSequence: storedSequence,
			goal: record.currentGoal ?? null,
			goalSpec: record.currentGoalSpec ?? null,
			observation: storedObservation,
			...(conversation === undefined ? {} : { conversation: structuredClone(conversation) }),
		});
		this.#plans.observe(record.agentId, this.#observations.get(record.agentId), force);
		this.#considerReflexes(record, storedObservation);
		this.#habits.onSample(record.agentId, { dead, observation: storedObservation, goalRevision: record.goalRevision,
			nether: storedObservation.world?.dimension === 'minecraft:the_nether',
			retreatHealth: STANCE_SETTINGS['default-retreat'][this.#reflexes.stance(record.agentId)] });
		this.#clock.observe?.(storedObservation);
		return true;
	}

	/**
	 * Reuses durable facts when the actionable signature matches, but refreshes raw
	 * observations because clocks, effect durations, and cooldowns are excluded from it.
	 */
	refreshObservation(record, observation, { eventSequence = 0, conversation = undefined } = {}) {
		validateRecord(record);
		if (!Number.isSafeInteger(eventSequence) || eventSequence < 0) throw new TypeError('eventSequence must be a nonnegative safe integer');
		const latest = this.#observations.get(record.agentId);
		if (latest === undefined || latest.goalRevision !== record.goalRevision || eventSequence <= latest.eventSequence) return false;
		const stored = this.#storeObservation(record, observation, {
			eventSequence,
			conversation: conversation ?? latest.conversation,
		}, true);
		if (stored) this.#notePublishedSample(record);
		return stored;
	}

	snapshotLive(agentId) {
		const live = this.#lastLive.get(agentId);
		return live === undefined ? null : structuredClone(live);
	}

	/** The wake line for reflexes: installed rules and firing reports since the last wake (consumed here). */
	reflexReport(record) { return this.#reflexes.takeReport(record.agentId); }

	reflexList(record) { return this.#reflexes.list(record.agentId); }

	/** The mod's latest reflex firing reports (not consumed), for the wake filter. */
	reflexEvents(record) { return this.#reflexes.events(record.agentId); }
	/** Water sources this agent's reflexes poured and the observation does not contradict, newest first. */
	reflexPours(record, observation) { return this.#reflexes.pours?.(record.agentId, observation) ?? []; }

	/** Installed rule definitions with their live state, for the danger coverage lines. */
	reflexRules(record) { return this.#reflexes.rules(record.agentId); }

	/** Install, replace or remove reflex rules and send the complete set to the mod. Never moves the body by itself. */
	async #setReflexes(record, entries) {
		this.#assertCurrent(record);
		const { changed } = this.#reflexes.apply(record.agentId, entries);
		if (changed) await this.#sendReflexes(record);
		this.#trace('reflexes_set', { agentId: record.agentId, goalRevision: record.goalRevision, changed,
			entries: entries.map((entry) => entry.remove ? `-${entry.id}` : `${entry.id}:${entry.kind}:${entry.do.type}`) });
		return this.#reflexes.list(record.agentId);
	}

	async #sendReflexes(record, { yieldFiring = false } = {}) {
		await this.#bridge.send('reflex_update', record.agentId, this.#reflexes.payload(record.agentId, { yieldFiring }));
	}

	/** Read the mod's reflex report on a stored sample: re-send a set it lacks, and wake the model when a report asks to. */
	#considerReflexes(record, observation) {
		const { agentId } = record;
		if (observation?.ready === false) {
			// A dead body's sample is never ready, so observeContext never sees it: without this the respawn that follows is
			// not a respawn to the book, and an AI's switch-off of a default (the air reflex) outlives the death.
			if (getSwitch('reflex.respawnRearm').value && (observation.status === 'PLAYER_DEAD' || observation.death != null || observation.player?.dead === true)) this.#reflexes.noteDeath?.(agentId);
			return;
		}
		// Rules scoped to a context (lasts) end with it, and the default rules arm at spawn, respawn and a dimension change;
		// the new set goes to the mod at once.
		const stanceBefore = this.#reflexes.stance(agentId);
		const contextChanged = this.#reflexes.observeContext(agentId, observation);
		// A first stance (spawn) is not a change; a change with every stance rule replaced by the model still is one.
		const stance = this.#reflexes.stance(agentId);
		if (stanceBefore !== null && stance !== null && stance !== stanceBefore) this.#trace('stance_changed', { agentId, goalRevision: record.goalRevision, from: stanceBefore, stance, source: 'auto' });
		if (contextChanged) {
			this.#trace('reflexes_context_changed', { agentId, goalRevision: record.goalRevision, rules: this.#reflexes.list(agentId).map((row) => row.id) });
			void this.#sendReflexes(record).catch((error) => this.#trace('reflexes_send_failed', { agentId, reasonCode: error?.code ?? 'REFLEX_SEND_FAILED' }));
		}
		if (!this.#reflexes.has(agentId) && observation?.reflexes === undefined) return;
		const { events, wake, resend } = this.#reflexes.observe(agentId, observation?.reflexes);
		if (events.length > 0) this.#trace('reflexes_fired', { agentId, goalRevision: record.goalRevision, events: events.map((event) => `${event.id}:${event.outcome}`) });
		if (resend) void this.#sendReflexes(record).catch((error) => this.#trace('reflexes_send_failed', { agentId, reasonCode: error?.code ?? 'REFLEX_SEND_FAILED' }));
		const stop = this.#reflexes.stopFiring(agentId);
		if (stop !== null) void this.#stopForReflex(record, stop).catch((error) => this.#trace('reflex_stop_failed', { agentId, id: stop, reasonCode: error?.code ?? 'REFLEX_STOP_FAILED' }));
		if (!wake) return;
		const latest = this.#observations.get(agentId);
		if (latest?.goalRevision !== record.goalRevision) return;
		try {
			Promise.resolve(this.#onRuntimeEvent(record, { event: 'reflex_report', priority: 'ordinary', goalRevision: record.goalRevision,
				observation: structuredClone(latest.observation), eventSequence: latest.eventSequence }))
				.catch((error) => this.#trace('reflex_wake_failed', { code: error?.code ?? 'REFLEX_WAKE_FAILED' }));
		} catch (error) { this.#trace('reflex_wake_failed', { code: error?.code ?? 'REFLEX_WAKE_FAILED' }); }
	}

	/**
	 * A firing `stop` rule holds the body still; here the running action is cancelled, so the firing ends and
	 * its report wakes the model. Called once per firing.
	 */
	async #stopForReflex(record, ruleId) {
		const { agentId } = record;
		this.#trace('reflex_stop', { agentId, goalRevision: record.goalRevision, id: ruleId });
		const active = this.#actions.get(agentId);
		if (active !== undefined && active.goalRevision === record.goalRevision) {
			active.cancelledBy = `reflex:${ruleId}`;
			await this.#cancelAction(record, { actionId: active.actionId, goalRevision: active.goalRevision }, { newEpoch: false });
		}
	}

	/** The step clock obtain, gather and find budgets run on (see #stepNow). */
	stepClockNow() {
		return this.#stepNow();
	}

	/** A single-player pause stopped the game: step budgets stand still until it resumes (see #stepNow). */
	serverPaused(paused) {
		if (paused) this.#pausedAtEpochMs ??= Date.now();
		else if (this.#pausedAtEpochMs !== null) {
			this.#pauseHeldMs += Math.max(0, Date.now() - this.#pausedAtEpochMs);
			this.#pausedAtEpochMs = null;
		}
	}

	get skillJobs() { return this.#jobs; }

	/** True while an action owns the body. */
	hasModelAction(record) {
		const active = this.#actions.get(record.agentId);
		return active !== undefined && active.goalRevision === record.goalRevision;
	}

	/**
	 * The verb of the step that owns the body, or null: a do_step still running to its result, or the model's own long
	 * body action (however it was started). While one runs only surprises wake the model (wake-filter.mjs stepFolds).
	 */
	runningStep(record) {
		const step = this.#steps.get(record.agentId);
		if (step?.goalRevision === record.goalRevision) return step.verb;
		const run = this.#stepRuns.get(record.agentId);
		if (run?.goalRevision === record.goalRevision && this.#actions.get(record.agentId)?.actionId === run.actionId) return run.verb;
		const active = this.#actions.get(record.agentId);
		return active !== undefined && active.goalRevision === record.goalRevision && STEP_ACTIONS.has(active.actionType) ? active.actionType : null;
	}

	/**
	 * True while a find search (do_step find, or obtain's search for a source) drives the body: it answers the danger it
	 * can itself (search-danger.mjs), so the coordinator holds those steers (dynamic-main.mjs).
	 */
	searching(record) {
		return this.#blockingToolRuns.get(record.agentId)?.searching === true;
	}

	/**
	 * Obtain's low-health recovery state for the running blocking tool: 'armed' while a non-food obtain runs (it will eat
	 * or regenerate at low health itself), 'active' while it recovers, else null. dynamic-main folds the low-health wakes.
	 */
	recovering(record) {
		return this.#blockingToolRuns.get(record.agentId)?.recovering ?? null;
	}

	/** True while the body runs anything this coordinator started for the agent: an action or a blocking step. */
	bodyBusy(agentId) {
		return this.#actions.has(agentId) || this.#blockingToolRuns.has(agentId);
	}

	/** The body action this coordinator started, with the arguments it was authored with, or null. */
	runningAction(record) {
		const active = this.#actions.get(record.agentId);
		if (active === undefined || active.goalRevision !== record.goalRevision) return null;
		return { actionId: active.actionId, actionType: active.actionType, arguments: structuredClone(active.arguments) };
	}

	/**
	 * Stops the running blocking tool for danger, or, given forkStop {reasonCode, message}, for that fork: the run is
	 * interruptedBy 'fork' and obtain ends with the stop's own code and line instead of DANGER.
	 */
	interruptBlockingTool(agentId, { armNext = false, forkStop = null, steer } = {}) {
		this.#plans.interrupted(agentId, forkStop === null);
		if (forkStop === null) {
			// Advice must yield to danger before the asynchronous action interruption marker catches up.
			const action = this.#actions.get(agentId);
			if (action?.actionType === 'cast_obsidian') action.suppressCastResumeAdvice = true;
		}
		const run = this.#blockingToolRuns.get(agentId);
		// A background job whose stops the model owns (skill-jobs.mjs) woke the model for a mob instead: that steer does not cut it.
		const mob = forkStop === null && steer !== undefined && mobSteer(steer);
		if (mob && run?.ownStop !== undefined) return false;
		if (run === undefined) {
			// A non-mob arming (lava, fire) is never turned into a mob's by a later steer: the job must still be cut.
			const swap = forkStop === null ? this.#takeovers.get(agentId) : undefined;
			if (swap !== undefined) {
				swap.wake = { mob: (swap.wake?.mob ?? true) && mob };
				swap.arm ||= armNext;
				return true;
			}
			if (armNext && forkStop === null) this.#armedDangerInterrupts.set(agentId, (this.#armedDangerInterrupts.get(agentId) ?? true) && mob);
			return false;
		}
		if (forkStop === null && run.firstStep !== null) { run.firstStep.wake(mob); return true; }
		// Danger outranks a fork: it replaces an earlier fork stop, and a later fork stop leaves it standing.
		if (forkStop === null) { run.interruptedBy = 'danger'; run.forkStop = null; }
		else if (run.interruptedBy !== 'danger') { run.interruptedBy = 'fork'; run.forkStop = { reasonCode: forkStop.reasonCode, message: forkStop.message ?? null }; }
		run.resolveInterruption();
		return true;
	}

	/** The danger steer that armed the next blocking tool reached the model (or its turn ended). */
	disarmBlockingInterrupt(agentId) {
		this.#armedDangerInterrupts.delete(agentId);
		Object.assign(this.#takeovers.get(agentId) ?? {}, { wake: null, arm: false });
	}

	/**
	 * deliver: true marks a failed lastResult delivered now (tool results); false leaves it pending (internal reads).
	 * reservation: an object that receives the failure this view carries as `failure`, which stays pending until
	 * settleFailureDelivery(reservation.failure, accepted) reports whether the provider accepted the input.
	 */
	decorateObservation(record, observation = {}, { deliver = true, reservation = null } = {}) {
		validateRecord(record);
		const latest = this.#observations.get(record.agentId);
		const cached = latest?.goalRevision === record.goalRevision ? latest.observation : undefined;
		const live = this.#lastLive.get(record.agentId)?.observation;
		const source = resolveDecorateSource(observation, cached, live);
		// Cached and live snapshots share one owned raw object. Give callers an
		// isolated view when decoration falls back to either store (including death
		// merging), while the normal durable-observation path remains allocation-free.
		const ownedSource = source === cached || source === live || isSparseDeathObservation(observation)
			? structuredClone(source)
			: source;
		// Model input can await memory while newer observations arrive. Rendering
		// that older view must not rewind the gain-accounting inventory baseline.
		// Direct sparse death notifications still capture the last live inventory.
		if (isSparseDeathObservation(observation) && hasDurableObservationFacts(source)) {
			this.#recovery.remember(record.agentId, record.goalRevision, source);
		}
		// Exploration facts come from exploreFrontier on request, not from every observation.
		const view = composeTwoCallView(ownedSource, this.#recovery.snapshot(record.agentId, ownedSource), {
			agentId: record.agentId,
			goal: record.currentGoal ?? record.currentGoalSpec?.originalRequest ?? null,
		});
		const leftBehind = this.#placedWorkstations.leftBehind(record.agentId, view);
		const ownStairs = this.#dugStairs.near(record.agentId, view);
		const descent = this.#dugStairs.descent(record.agentId, view);
		// Explicit resource ids and words from the model's own active plan steps also select remembered sightings.
		const vocabulary = this.#planVocabulary?.(record, ownedSource?.world?.worldId ?? null) ?? null;
		const recentlySeen = this.#occupancy.recentlySeen?.(record.agentId, ownedSource, record, vocabulary);
		return this.#withLastFailure(record, deliver, reservation, { ...view, ...(leftBehind.length === 0 ? {} : { leftBehind }), ...(ownStairs.length === 0 ? {} : { ownStairs }), ...(descent === null ? {} : { descent }), ...(recentlySeen == null ? {} : { recentlySeen }), ...this.#orders.view(record.agentId, record.goalRevision) });
	}

	/**
	 * A failed last result reaches the model once in the shared failure format, with the runtime's own facts (changed,
	 * repeat) when it holds the receipt. Once delivered, by a direct tool result or an earlier view, later views keep
	 * only its identity and code instead of resending the same text.
	 */
	#withLastFailure(record, deliver, reservation, view) {
		const last = view?.lastResult;
		// Internal reads (frontier, sweeps, successor handoff) never reach the model, so they deliver nothing.
		if (!deliver || last?.present !== true || !isFailureResult(last)) return view;
		// The model already holds the action's handle; a view names only what ended and how.
		const identity = { actionType: last.actionType, state: last.state, reasonCode: last.reasonCode };
		// An input still in flight already carries it, like the assessment and conversation it travels with.
		const key = JSON.stringify([record.goalRevision, last.actionId]);
		if (reservation !== null && typeof last.actionId === 'string' && this.#failureSteers.get(record.agentId)?.get(key) !== 'settled') {
			let steers = this.#failureSteers.get(record.agentId);
			if (steers === undefined) this.#failureSteers.set(record.agentId, steers = new Map());
			const prior = steers.get(key);
			reservation.steer = { agentId: record.agentId, goalRevision: record.goalRevision, actionId: last.actionId,
				rejections: typeof prior === 'number' ? prior : 0 };
			steers.set(key, 'inflight');
			while (steers.size > 64) steers.delete(steers.keys().next().value);
		}
		if (this.#deliveredFailures.get(record.agentId)?.has(key)
			|| this.#reservedFailures.get(record.agentId)?.has(key)) return { ...view, lastResult: identity };
		if (reservation !== null) {
			reservation.failure = { agentId: record.agentId, goalRevision: record.goalRevision, actionId: last.actionId };
			let pending = this.#reservedFailures.get(record.agentId);
			if (pending === undefined) this.#reservedFailures.set(record.agentId, pending = new Map());
			pending.set(key, reservation.failure);
		}
		const receipt = this.#receipts.get(record.agentId)?.findLast((entry) => entry.actionId === last.actionId && entry.goalRevision === record.goalRevision);
		// The view names the action, so only tried is redundant. Without a receipt the change is unknown, never "nothing".
		const { tried: receiptTried, ...facts } = receipt?.failure ?? failureFacts({ code: last.reasonCode, blockedBy: typeof last.message === 'string' ? last.message : undefined,
			changed: failureChange({ executionStarted: last.executionStarted, physicalAttempted: last.physicalAttempted }) });
		// A wake may follow unrelated events in a fresh context that never saw the failed call.
		const request = this.#failedRequests.get(record.agentId)?.get(last.actionId);
		const tried = reservation === null ? undefined : receiptTried ?? (request?.goalRevision === record.goalRevision ? request.tried : undefined);
		if (reservation === null) this.#markFailureDelivered(record, last.actionId);
		return { ...view, lastResult: { ...identity, failure: tried === undefined ? facts : { tried, ...facts } } };
	}

	/**
	 * Whether a wake must still steer the model about this retained failure: not yet carried by an accepted steer and
	 * not already in flight. A rejected steer leaves it owed again.
	 */
	failureSteerOwed(record, lastResult) {
		if (!isFailureResult(lastResult) || typeof lastResult?.actionId !== 'string') return false;
		const state = this.#failureSteers.get(record.agentId)?.get(JSON.stringify([record.goalRevision, lastResult.actionId]));
		// A failure whose steers keep being rejected stays owed to the next turn's input but stops steering, on
		// changed and unchanged snapshots alike, so a turn that never accepts steers cannot become a steering loop.
		return state === undefined || (typeof state === 'number' && state < MAX_FAILURE_STEER_ATTEMPTS);
	}

	/**
	 * Counts a wake scheduled to steer about this failure. Counted at scheduling, not when its input is built, so an
	 * attempt rejected before the provider ever asked for its input still uses up a retry.
	 */
	noteFailureSteerAttempt(record, lastResult) {
		if (!this.failureSteerOwed(record, lastResult)) return;
		let steers = this.#failureSteers.get(record.agentId);
		if (steers === undefined) this.#failureSteers.set(record.agentId, steers = new Map());
		const key = JSON.stringify([record.goalRevision, lastResult.actionId]);
		const state = steers.get(key);
		steers.set(key, (typeof state === 'number' ? state : 0) + 1);
		while (steers.size > 64) steers.delete(steers.keys().next().value);
	}

	/** True once a steer carrying this failure was accepted by the provider for the current goal. */
	failureSteerSettled(record, actionId) {
		return typeof actionId === 'string'
			&& this.#failureSteers.get(record.agentId)?.get(JSON.stringify([record.goalRevision, actionId])) === 'settled';
	}

	/** Settles a steer token from decorateObservation: accepted settles the failure, rejected leaves it owed. */
	settleFailureSteer(token, accepted) {
		if (token === null || typeof token !== 'object') return;
		const steers = this.#failureSteers.get(token.agentId);
		const key = JSON.stringify([token.goalRevision, token.actionId]);
		if (steers?.get(key) !== 'inflight') return;
		// A rejection keeps the attempts counted at scheduling (at least this one), bounding retries (failureSteerOwed).
		steers.set(key, accepted ? 'settled' : Math.max(1, token.rejections ?? 0));
	}

	/** Settles a failure reserved by decorateObservation: accepted input delivers it; rejected input leaves it owed. */
	settleFailureDelivery(token, accepted) {
		if (token === null || typeof token !== 'object') return;
		const pending = this.#reservedFailures.get(token.agentId);
		const key = JSON.stringify([token.goalRevision, token.actionId]);
		if (pending?.get(key) !== token) return;
		pending.delete(key);
		if (pending.size === 0) this.#reservedFailures.delete(token.agentId);
		if (accepted) this.#markFailureDelivered(token, token.actionId);
	}

	/** A tool result that returns a terminal failed receipt to the model delivers that failure. */
	#noteFailureReturned(record, result) {
		const receipt = result?.state === 'IDLE' ? result.lastResult : result;
		if (isFailureResult(receipt) && typeof receipt.actionId === 'string' && receipt.goalRevision === record.goalRevision) this.#markFailureDelivered(record, receipt.actionId);
	}

	#markFailureDelivered(record, actionId) {
		let delivered = this.#deliveredFailures.get(record.agentId);
		if (delivered === undefined) this.#deliveredFailures.set(record.agentId, delivered = new Set());
		delivered.add(JSON.stringify([record.goalRevision, actionId]));
		while (delivered.size > 64) delivered.delete(delivered.values().next().value);
		const requests = this.#failedRequests.get(record.agentId);
		if (requests?.get(actionId)?.goalRevision === record.goalRevision) requests.delete(actionId);
	}

	hasCurrent(record) {
		const latest = this.#observations.get(record.agentId);
		return latest?.goalRevision === record.goalRevision;
	}

	latestObservation(record) {
		validateRecord(record);
		const latest = this.#observations.get(record.agentId);
		return latest?.goalRevision === record.goalRevision
			? { eventSequence: latest.eventSequence, observation: structuredClone(latest.observation) }
			: null;
	}

	async execute(request, record, { lifecycleGeneration = null } = {}) {
		validateRecord(record);
		validateRequest(request, record);
		if (lifecycleGeneration !== null && (!Number.isSafeInteger(lifecycleGeneration) || lifecycleGeneration < 0)) throw new TypeError('lifecycleGeneration must be a nonnegative safe integer or null');
		// Reserve before any asynchronous gate, habit, intent or order can affect the body.
		// A reply between a leg's receipt and its following push owns the next move.
		const chain = this.#legChains.get(record.agentId);
		if (chain?.goalRevision === record.goalRevision && chain.currentId && !this.#actions.has(record.agentId)
			&& (STOOD_STILL_KINDS.has(request.tool.kind) && request.tool.actionType !== 'chat'
				|| ['cancel_action', 'replace_action'].includes(request.tool.kind) && request.tool.goalRevision === chain.goalRevision && chain.ids.has(request.tool.actionId))) {
			chain.replied = true;
			chain.release?.();
		}
		const plan = this.#plans.claim(request.tool.after === undefined ? request : this.#withLegChainHandle(record, request), this.#actions.get(record.agentId)?.actionId);
		if (plan?.refused) return { state: 'NOT_STARTED', reasonCode: 'PLAN_SLOT_CLOSED', message: plan.refused };
		if (plan) return this.#executePlanned(plan, request, request.tool, record, lifecycleGeneration);
		const idleSince = STOOD_STILL_KINDS.has(request.tool.kind) && request.tool.actionType !== 'chat'
			&& !this.#actions.has(record.agentId) ? this.#bodyIdleSince.get(record.agentId) : undefined;
		const arrivedAt = Date.now();
		const ranBefore = this.#actions.get(record.agentId), written = request.tool;
		try {
			// No await unless a habit moves the body: an extra tick here let a disposed lifecycle's successor slip past its fence.
			// A background job (skill-jobs.mjs) owns the body: reads and chat pass, a stop order stops it first, the rest are refused.
			const gate = this.#jobs.gate(request, record);
			const gated = typeof gate?.then === 'function' ? await gate : gate;
			if (gated?.result !== undefined) return gated.result;
			const before = this.#habits.beforeOrder('order', request, record);
			const { turned, eyeThrow } = typeof before?.then === 'function' ? await before : before;
			// A habit's own obtain stays a blocking call: the habit reads its result.
			if (turned !== null) request = { ...turned.request, habitTurned: true };
			let result = turned?.result ?? await this.#executeTool(request, record, lifecycleGeneration);
			if (gated?.stoppedJob !== undefined && result !== null && typeof result === 'object' && !Array.isArray(result)) result = { ...result, stoppedJob: gated.stoppedJob };
			turned?.onResult?.(result);
			if (eyeThrow !== null) result = await this.#habits.afterOrder(request, record, result, eyeThrow);
			if (turned !== null && result !== null && typeof result === 'object' && !Array.isArray(result)) result = { ...result, stockedFirst: turned.note };
			if (idleSince !== undefined && result !== null && typeof result === 'object' && !Array.isArray(result)) result = { ...result, stoodStillMs: Math.max(0, arrivedAt - idleSince) };
			// Not shown to the model, and set last so no copy drops it: the food hand-back reads the obtain that ran, not the walk.
			if (turned !== null && result !== null && typeof result === 'object' && !Array.isArray(result)) Object.defineProperty(result, 'stockedTool', { value: turned.request.tool, enumerable: false });
			return result;
		} catch (error) {
			if (HANDLE_CONTRACT_CODES.has(error?.code) && error.current === undefined) {
				try { error.current = this.#currentHandles(record, { actionId: request.tool.actionId }); } catch { /* the rejection itself stays authoritative */ }
			}
			if (error !== null && typeof error === 'object' && error.failure === undefined && typeof error.code === 'string') {
				// The ledger makes repeated rejections visible like body failures.
				const latest = this.#observations.get(record.agentId);
				const repeat = this.#repeatedFailures.record(record.agentId, { goalRevision: record.goalRevision, actionType: request.tool.actionType ?? request.tool.kind,
					arguments: request.tool.arguments ?? null, state: 'FAILED', reasonCode: error.code, ...this.#failureStamp(latest?.goalRevision === record.goalRevision ? latest.observation : null) });
				// A publication failure carries the actionId it may already have sent.
				error.failure = failureFacts({ code: error.code, changed: error.actionId === undefined ? 'nothing' : 'unknown', blockedBy: String(error.message ?? '').slice(0, 512), repeat: repeat ?? undefined });
			}
			throw error;
		} finally {
			// This answer tells the AI that its order still runs (see #olderOrder).
			const running = this.#actions.get(record.agentId);
			noteTold(running, { started: running !== ranBefore, tool: written, blocking: this.#blockingToolRuns.has(record.agentId), now: this.#clock.now() });
		}
	}

	/**
	 * Compact current handles after a rejected handle or ownership request: who owns the body, the exact
	 * action handle and the operations it accepts now. Facts only; it chooses nothing.
	 */
	#currentHandles(record, { actionId } = {}) {
		const current = { goalRevision: record.goalRevision, body: 'free' };
		const active = this.#actions.get(record.agentId);
		if (active?.goalRevision === record.goalRevision) {
			const status = this.#actionStatus(record, active.actionId);
			current.body = 'action';
			current.action = { actionId: active.actionId, actionType: active.actionType, state: status.state };
		} else {
			const latest = this.#receipts.get(record.agentId)?.findLast(entry => entry.goalRevision === record.goalRevision && entry.actionType !== 'chat');
			const receipt = typeof actionId === 'string' ? this.#actionStatus(record, actionId) : latest;
			if (receipt !== undefined && receipt.state !== 'UNKNOWN_ACTION') current.action = { actionId: receipt.actionId, ...(receipt.actionType === undefined ? {} : { actionType: receipt.actionType }), state: receipt.state, ...(receipt.reasonCode === undefined ? {} : { reasonCode: receipt.reasonCode }) };
		}
		const next = [];
		const actionHandle = { actionId: current.action?.actionId, goalRevision: record.goalRevision };
		for (const [name, kind] of [['actionStatus', 'action_status'], ['cancelAction', 'cancel_action'], ['replaceAction', 'replace_action']]) {
			if (this.#operationRejection(record, { ...actionHandle, kind, actionType: 'fight_target' }) === null) next.push(name);
		}
		if (next.length > 0) current.next = next;
		return current;
	}

	#operationRejection(record, tool) {
		const { agentId } = record;
		return nativeOperationRejection({ goalRevision: record.goalRevision,
			action: [this.#actions.get(agentId), this.#communications.get(agentId)].find(entry => entry?.actionId === tool.actionId),
			terminal: this.#actions.has(agentId) ? null : this.#terminalActionReceipt(record, tool.actionId, tool.goalRevision),
			finishing: this.#sequenceFinishReservations.has(agentId), sweeping: this.#sweeps.has(agentId),
			blocking: this.#blockingToolRuns.has(agentId), completing: this.#completions.has(agentId),
		}, tool);
	}

	async #executeTool(request, record, lifecycleGeneration) {
		if (request.tool.step !== undefined) return this.#executeStep(request, record, lifecycleGeneration);
		if (request.tool.inspectAfter !== undefined) {
			// The model's follow-up read, taken once the body work has ended. A call still running (interrupted by
			// danger) returns without it: the model decides about the body first.
			const { inspectAfter, ...tool } = request.tool;
			const epoch = this.#executionEpoch(record.agentId);
			const result = await this.#executeTool({ ...request, tool }, record, lifecycleGeneration);
			if (result === null || typeof result !== 'object' || result.state === 'RUNNING' || result.state === 'PREPARING') return result;
			if (record.state === 'DEAD' && this.#executionEpoch(record.agentId) !== epoch) {
				return { ...result, inspected: { state: 'FAILED', reasonCode: 'STALE_NATIVE_TOOL', message: 'The death turn ended before inspection.' } };
			}
			let inspected;
			try { inspected = { state: 'SUCCEEDED', reasonCode: 'INSPECTED', ...await this.#inspect(inspectAfter, record) }; }
			catch (error) { inspected = { state: 'FAILED', reasonCode: error?.code ?? 'INSPECTION_FAILED', message: String(error?.message ?? error).slice(0, 512) }; }
			return { ...result, inspected };
		}
		if (request.tool.reflexes !== undefined && REFLEX_CARRIER_KINDS.has(request.tool.kind)) {
			// Rules first, as a reflexes call followed by this call would: a direct command then yields any firing.
			const { reflexes: entries, ...tool } = request.tool;
			const reflexes = await this.#setReflexes(record, entries);
			let result;
			try { result = await this.#executeTool({ ...request, tool }, record, lifecycleGeneration); }
			catch (error) { throw Object.assign(error, { reflexes }); }
			return result !== null && typeof result === 'object' ? { ...result, reflexes } : result;
		}
		// Every leg's handle names its keepGoing chain, so status, cancel, replace and after reach the leg running now.
		request = this.#withLegChainHandle(record, request);
		// One shot can become a long count fight. Check that effective order before
		// yielding and keep the original tool so single:true survives to dispatch.
		const recovery = this.#habits.protectRetreat({ tool: this.effectiveTool(request.tool, record) }, record);
		if (recovery !== null) return recovery;
		if (REFLEX_YIELD_KINDS.has(request.tool.kind) && request.tool.actionType !== 'chat' && this.#reflexes.firing(record.agentId)) {
			const epoch = this.#executionEpoch(record.agentId);
			await this.#sendReflexes(record, { yieldFiring: true });
			// A death or a new goal during the yield ends this call: nothing may dispatch onto a body that is no longer this one.
			if (this.#executionEpoch(record.agentId) !== epoch) throw codedError('STALE_NATIVE_TOOL', 'Lifecycle changed while the reflex yielded the body');
		}
		// A call with `after` rests once its predecessor resolves (#executeAfter re-enters here), or the rest would stale it.
		const resting = this.#habits.beforeOrder('dispatch', request, record);
		if (resting !== null) {
			const rested = await resting;
			if (rested !== null) {
				if (!rested.goOn) return rested.result;
				const result = await this.#executeTool(request, record, lifecycleGeneration);
				return result !== null && typeof result === 'object' ? { ...result, restedFirst: rested.note, message: `${rested.note}; ${result.message ?? ''}` } : result;
			}
		}
		if (request.tool.kind === 'reflexes') return { state: 'REFLEXES', reflexes: await this.#setReflexes(record, request.tool.reflexes) };
		if (request.tool.kind === 'observe') return this.#observe(record);
		if (request.tool.kind === 'task_plan') {
			if (this.#taskPlan === null) throw codedError('PLAN_UNAVAILABLE', 'Task planning view is unavailable');
			return this.#taskPlan(record, request.tool);
		}
		if (request.tool.kind === 'inspect') return this.#inspect(request.tool, record);
		if (request.tool.kind === 'capabilities') {
			if (request.tool.section === 'howto') {
				const placedStations = [...this.#placedWorkstations.rows(record.agentId), ...(this.#knownStations?.(record) ?? [])];
				return howto(request.tool.topic, howtoHoldings({ observation: this.#observations.get(record.agentId)?.observation ?? null, placedStations }), { offset: request.tool.offset ?? 0 });
			}
			if (['control', 'strategy'].includes(request.tool.section)) return { ...minecraftCapabilities(request.tool), ...await this.#executionMetadata(record) };
			return { ...minecraftCapabilities(), ...await this.#executionMetadata(record), ...await this.#memorySummary(record), runtime: { freshObservations: this.#requestObservation !== null, focusedInspection: this.#inspectObservation !== null, notebook: this.#notebook !== null || this.#memoryOperation !== null, asynchronousActions: true, cancellation: true } };
		}
		if (request.tool.kind === 'action_status') {
			const status = this.#actionStatus(record, request.tool.actionId);
			this.#noteFailureReturned(record, status);
			return status;
		}
		if (request.tool.kind === 'cancel_action') {
			this.#holdCancelGate(record, request.tool);
			return this.#cancelAction(record, request.tool, { by: 'model' });
		}
		if (request.tool.kind === 'notebook' || request.tool.kind === 'query_memory' || request.tool.kind === 'task_memory') return this.#memory(request, record);
		if (request.tool.after !== undefined) return this.#executeAfter(request, record, lifecycleGeneration);
		if (request.tool.kind === 'action' && request.tool.actionType === 'chat') return this.#executeAction(request, record, request.tool);
		if (request.tool.kind === 'replace_action') {
			const rejected = this.#operationRejection(record, request.tool);
			if (rejected !== null) throw codedError(rejected.code, rejected.message);
			this.#holdCancelGate(record, request.tool);
			// Yield before the cancel: otherwise the reflex holding the body keeps it, or default defend takes the body in the
			// idle gap the cancel leaves, and the replacement starts paused under it. Each path yields only once the replace
			// is certain to go on (past every refusal), so a refused replace ends no firing.
			// A failed yield is traced, never thrown: the old action may already be cancelled, and the replacement must still run.
			const yieldFiring = request.tool.actionType === 'chat' ? null
				: () => (this.#reflexes.firing(record.agentId) ? this.#sendReflexes(record, { yieldFiring: true })
					.catch((error) => this.#trace('reflexes_send_failed', { agentId: record.agentId, path: 'replace_action', reasonCode: error?.code ?? 'REFLEX_SEND_FAILED' }))
					: Promise.resolve());
			this.#answerLegChain(record, request.tool.actionId);
			const previous = this.#actions.has(record.agentId) ? null : this.#terminalActionReceipt(record, request.tool.actionId, request.tool.goalRevision);
			if (previous !== null) return this.#startReplacementAsNewAction(request, record, previous, yieldFiring);
			return this.#withBlockingToolRun(record, run => this.#replaceAction(request, record, run, yieldFiring));
		}
		// keepGoing runs until the model's reply: its next body call stops the running leg first, then runs as asked.
		// Only an unanswered leg awaits here, so every other call keeps its exact dispatch timing.
		const endedLeg = this.#legChainOwnsBody(record, request.tool) ? await this.#endLegChainForReply(record, request.tool) : null;
		if (endedLeg !== null) {
			const result = await this.#executeTool(request, record, lifecycleGeneration);
			return result !== null && typeof result === 'object' ? { ...result, replacedAction: endedLeg } : result;
		}
		const older = request.plan ? null : this.#olderOrder(record, request);
		if (older !== null) {
			this.#holdCancelGate(record, { ...request.tool, kind: 'replace_action', actionId: older.actionId });
			const expectedEpoch = this.#executionEpoch(record.agentId) + 1;
			// Danger that comes up while the old order stops must not cost the AI its new one: it is called back once that has been sent.
			const armed = this.#armedDangerInterrupts.get(record.agentId);
			const swap = { wake: armed === undefined ? null : { mob: armed }, arm: armed !== undefined };
			this.#armedDangerInterrupts.delete(record.agentId);
			this.#takeovers.set(record.agentId, swap);
			try {
				const stopped = await this.#cancelAction(record, { actionId: older.actionId, goalRevision: record.goalRevision }, { by: 'model' });
				if (this.#executionEpoch(record.agentId) !== expectedEpoch) throw codedError('STALE_NATIVE_TOOL', 'Lifecycle changed while the newer order took over');
				if (!TERMINAL_ACTION_STATES.has(stopped.state)) throw codedError('CANCEL_ACK_UNCONFIRMED', 'The running order must stop before the newer one starts');
				this.#trace('native_newer_order', { agentId: record.agentId, goalRevision: record.goalRevision, actionId: older.actionId, replaced: older.actionType, by: request.tool.actionType ?? request.tool.kind });
				const replacedAction = replacementReceipt(stopped, older.actionId);
				try {
					const result = await this.#executeTool(request, record, lifecycleGeneration);
					return result !== null && typeof result === 'object' ? { ...result, replacedAction } : result;
				} catch (error) { throw Object.assign(error, { replacedAction }); }
			} finally {
				// Nothing waited on the new order, so the wake is still owed to the next one that does.
				if (this.#takeovers.get(record.agentId) === swap) {
					this.#takeovers.delete(record.agentId);
					if (swap.wake !== null && swap.arm) this.#armedDangerInterrupts.set(record.agentId, swap.wake.mob);
				}
			}
		}
		if (request.tool.keepGoing === true) return this.#executeKeepGoing(request, record, lifecycleGeneration);
		if (this.#sequenceFinishReservations.has(record.agentId)) throw codedError('NATIVE_ACTION_IN_PROGRESS', 'A finishing native sequence owns the player until its fresh sample and goal verification settle');
		if (this.#sweeps.has(record.agentId)) throw codedError('NATIVE_ACTION_IN_PROGRESS', 'A camera sweep owns this player until sampling completes');
		const errand = this.#portalErrand(request.tool, record);
		if (errand !== null) request = { ...request, tool: errand };
		if (request.tool.kind === 'start_action') return this.#executeAction(request, record, { ...request.tool, kind: 'action' }, null, false);
		if (request.tool.kind === 'finish') return this.#finish(request, record, lifecycleGeneration);
		if (request.tool.kind === 'explore_frontier') return this.#exploreFrontier(request, record);
		const tool = constrainGoalBoundNavigation(request.tool, record.currentGoalSpec);
		if (tool.kind === 'sequence') return this.#withBlockingToolRun(record,
			(run) => this.#executeSequence({ ...request, tool }, record, this.#executionEpoch(record.agentId), lifecycleGeneration, run));
		if (tool.kind === 'gather') return this.#withBlockingToolRun(record, (run) => this.#executeGather(request, record, tool, this.#executionEpoch(record.agentId), run));
		if (tool.kind === 'find') return this.#jobs.start(request, record, tool, (run, req) => this.#executeFind(req, record, tool, this.#executionEpoch(record.agentId), run));
		if (tool.kind === 'obtain') return this.#jobs.start(request, record, tool, (run, req) => this.#executeObtain(req, record, tool, this.#executionEpoch(record.agentId), run));
		if (tool.kind === 'repair_inventory') return this.#withBlockingToolRun(record, async run => {
			const epoch = this.#executionEpoch(record.agentId);
			const current = () => this.#executionEpoch(record.agentId) === epoch;
			let ordinal = 0;
			return runInventoryRepair(tool.arguments, {
				stopped: () => !current(), interrupted: () => run.interruptedBy !== null,
				inspect: async query => {
					if (!current()) throw codedError('NATIVE_ACTION_CANCELLED', 'Repair inspection outlived its lifecycle');
					const result = await this.#inspect({ kind: 'inspect', ...query }, record, { withSearch: false });
					if (!current()) throw codedError('NATIVE_ACTION_CANCELLED', 'Repair inspection outlived its lifecycle');
					return result;
				},
				act: async args => {
					if (!current()) throw codedError('NATIVE_ACTION_CANCELLED', 'Repair cancelled before click');
					if (run.interruptedBy !== null) return { state: 'INTERRUPTED', reasonCode: 'DANGER' };
					return this.#executeAction(request, record, normalizeMinecraftToolCall('act', { actionType: 'menu_click', arguments: args }), ++ordinal);
				},
			});
		});
		if (tool.kind === 'lookAround') {
			const reused = this.#recentSweep(record, tool);
			if (reused !== null) return reused;
			return this.#withBlockingToolRun(record, async (run) => {
				const sweep = {};
				this.#sweeps.set(record.agentId, sweep);
				try {
					const result = await this.#executeLookAround(request, record, tool, this.#executionEpoch(record.agentId), run);
					const at = gatherBodyAt(this.#observations.get(record.agentId)?.observation ?? {});
					if (result?.state === 'SUCCEEDED' && at !== null) this.#lastSweeps.set(record.agentId, { goalRevision: record.goalRevision, at: this.#clock.now(), from: at, key: sweepKey(tool), result });
					return result;
				}
				finally { if (this.#sweeps.get(record.agentId) === sweep) this.#sweeps.delete(record.agentId); }
			});
		}
		if (tool.kind !== 'action') throw codedError('INVALID_NATIVE_TOOL', 'Native tool did not normalize to an action');
		if (['fight_target', 'flee_from'].includes(tool.actionType)) {
			const interrupted = this.#actions.get(record.agentId);
			if (interrupted?.interruptedBy === 'danger') {
				return this.#withBlockingToolRun(record, (run) => this.#replaceInterruptedDangerAction(request, record, tool, interrupted, run));
			}
		}
		return tool.actionType === 'chat'
			? this.#executeAction(request, record, tool)
			: this.#withBlockingToolRun(record, () => this.#executeAction(request, record, tool));
	}

	/**
	 * One do_step: carried reflexes are armed first (as on act), then the step's call runs exactly as the model could have
	 * made it. Only an admitted background step (its action running) becomes the current intent, tied to that action id,
	 * and only that id's intent is retired when the step ends (its keepGoing legs included). A rejected step, or one not
	 * started after its predecessor, leaves the running step's intent alone. gather, craft and smelt end inside this call.
	 */
	async #executeStep(request, record, lifecycleGeneration) {
		const { step, reflexes: entries, ...asked } = request.tool;
		const tool = this.#portalErrand(asked, record) ?? asked;
		const originalMine = step.mineOnArrival ? mineTarget(tool.arguments, this.#observations.get(record.agentId)?.observation ?? {}) : undefined;
		const reflexes = entries === undefined ? null : await this.#setReflexes(record, entries);
		const background = tool.kind === 'start_action';
		const entry = { goalRevision: record.goalRevision, verb: step.verb, ...(step.seen === undefined ? {} : { seen: step.seen }), intentId: null, actionId: null, seenWoken: false, orderId: null };
		if (!background) this.#steps.set(record.agentId, entry);
		// An emergency arrives mid-step (drowning under a dig, a skeleton during travel): escape stops the running body
		// action itself instead of being refused as busy, which would cost the model a cancel call first.
		// As replaceAction: the cancel must end the old action, and a lifecycle change during it (death, a new goal) stops
		// the escape from starting on a body that is no longer this one. The dispatch path yields a firing reflex itself.
		const running = step.verb === 'escape' && !this.#legChainOwnsBody(record, tool) ? this.#actions.get(record.agentId) : undefined;
		let replaced = null;
		if (running !== undefined && running.goalRevision === record.goalRevision && running.cancelling !== true) {
			const expectedEpoch = this.#executionEpoch(record.agentId) + 1;
			const cancelled = await this.#cancelAction(record, { kind: 'cancel_action', actionId: running.actionId, goalRevision: running.goalRevision }, { by: 'escape' });
			if (this.#executionEpoch(record.agentId) !== expectedEpoch) throw codedError('STALE_NATIVE_TOOL', 'Lifecycle changed while stopping the step escape replaces');
			if (!TERMINAL_ACTION_STATES.has(cancelled.state)) throw codedError('CANCEL_ACK_UNCONFIRMED', 'escape needs the running step to be stopped first');
			replaced = replacementReceipt(cancelled, running.actionId);
		}
		entry.orderId = this.#orders.beginStep(record.agentId, { goalRevision: record.goalRevision, verb: step.verb, target: asked.arguments ?? null, why: step.why });
		let result;
		try { result = await this.#executeTool({ ...request, tool, planStep: step, originalMine }, record, lifecycleGeneration); }
		catch (error) { this.#orders.end(record.agentId, entry.orderId, { error }); throw reflexes === null ? error : Object.assign(error, { reflexes }); }
		finally { if (this.#steps.get(record.agentId) === entry && !this.#jobs.holds(entry)) this.#steps.delete(record.agentId); }
		// A background job keeps this entry and ends its order itself (skill-jobs.mjs).
		const job = this.#jobs.holds(entry);
		const admitted = this.#orders.called(record.agentId, entry.orderId, result, job || background && RUNNING_ACTION_STATES.has(result?.state) && typeof result?.actionId === 'string', tool.kind === 'action' ? this.#actions.get(record.agentId) : null);
		if (result === null || typeof result !== 'object') return result;
		if (admitted && !job) await this.#beginStep(record, entry, result.actionId, step);
		const { seen: _seen, ...shown } = step;
		const active = this.#actions.get(record.agentId);
		const invitation = admitted && !job && active?.actionId === result.actionId ? this.#plans.invitation(record.agentId, result.actionId) : null;
		const suggestedStep = invitation && this.#plans.suggestedStep(record.agentId, result.actionId);
		if (step.mineOnArrival && suggestedStep) {
			const mine = normalizeMinecraftToolCall('do_step', suggestedStep);
			const plan = this.#plans.claim({ ...request, tool: mine }, result.actionId);
			if (plan && !plan.refused) return this.#executePlanned(plan, request, mine, record, lifecycleGeneration);
		}
		return { ...result, step: { ...shown, ...(suggestedStep ? { suggestedStep } : {}), ...(step.mineOnArrival ? { mineQueued: false } : {}), ...(admitted ? { started: true, next: invitation ?? STEP_RUNNING_NOTE } : {}) }, ...(reflexes === null ? {} : { reflexes }), ...(replaced === null ? {} : { replacedAction: replaced }) };
	}

	async #beginStep(record, entry, actionId, step) {
		entry.intentId = actionId;
		entry.actionId = actionId;
		this.#stepRuns.set(record.agentId, entry);
		if (this.#taskPlan !== null) {
			// No world observation yet or no goal: the step still runs; the intent is only its label.
			try { await this.#taskPlan(record, { kind: 'task_plan', operation: 'intent', actionId, intent: { step: step.verb, why: step.why, ...(step.until === undefined ? {} : { until: step.until }) } }); }
			catch { /* the intent is presentation; the body call decides the result */ }
		}
		this.#watchStepEnd(record, entry);
	}

	/** Follows the step's action (and each keepGoing leg after it) and retires the step when the last one ends. */
	#watchStepEnd(record, entry) {
		const active = this.#actions.get(record.agentId);
		if (active === undefined || active.actionId !== entry.actionId || active.goalRevision !== entry.goalRevision) { void this.#retireStep(record, entry, entry.orderId === null ? {} : { result: this.#actionStatus({ ...record, goalRevision: entry.goalRevision }, entry.actionId) }); return; }
		active.result.then(async (result) => {
			// A keepGoing chain decides its next leg from this leg's result; the step goes on while a leg of its chain runs.
			if (active.legChain !== undefined) await active.legChain.decision;
			const next = this.#actions.get(record.agentId);
			if (active.legChain !== undefined && next?.legChain === active.legChain && next.actionId !== active.actionId) {
				entry.actionId = next.actionId;
				this.#watchStepEnd(record, entry);
				return;
			}
			await this.#retireStep(record, entry, { result });
		}, (error) => this.#retireStep(record, entry, { error }));
	}

	async #retireStep(record, entry, ended = {}) {
		if (this.#stepRuns.get(record.agentId) === entry) this.#stepRuns.delete(record.agentId);
		this.#orders.end(record.agentId, entry.orderId, ended);
		if (this.#taskPlan === null || entry.intentId === null) return;
		try { await this.#taskPlan(record, { kind: 'task_plan', operation: 'retire_intent', actionId: entry.intentId }); }
		catch { /* a changed goal already retired it */ }
	}

	/**
	 * The block a running step's until "seen:<id>" names, the first time a sample shows it, for a verb whose body does not
	 * stop itself on it (travel_to and dig_to do, with TARGET_SEEN). Null otherwise; reports each step's sighting once.
	 */
	stepSighting(record, observation) {
		const entry = this.#stepRuns.get(record.agentId);
		if (entry?.goalRevision !== record.goalRevision || entry.seen === undefined || entry.seenWoken || BODY_SEEN_VERBS.has(entry.verb)) return null;
		if (observation?.continuity?.rememberedSections?.includes('blocks')) return null;
		const shown = [...(observation?.blocks ?? []), ...(observation?.landmarks ?? [])].some((row) => row?.blockId === entry.seen && row.visible !== false && row.remembered !== true);
		if (!shown) return null;
		entry.seenWoken = true;
		return entry.seen;
	}

	/**
	 * Why a running travel_to or dig_to should wake the model for a vein of needed ore in reach (wake-filter.mjs
	 * stepOreLead), once per vein per step, or null. One step is a do_step with its keepGoing legs, or the model's own
	 * action. Veins in reach in the sample the step was chosen from were in the model's view, so they are known; every vein
	 * in reach seen since joins them. neededNames() gives the needed resource names; it is asked only when a new vein is in reach.
	 */
	stepOreLead(record, observation, neededNames) {
		const active = this.#actions.get(record.agentId);
		if (active === undefined || active.goalRevision !== record.goalRevision
			|| active.cancelling === true || active.cancellationUncertain === true) return null;
		const run = this.#stepRuns.get(record.agentId);
		const owned = run?.goalRevision === record.goalRevision && run.actionId === active.actionId;
		const verb = owned ? run.verb : active.actionType;
		if (!ORE_LEAD_STEPS.has(verb)) return null;
		const key = owned ? run : active.actionId;
		const rows = oreLeadRows(observation);
		let state = this.#oreLeads.get(record.agentId);
		if (state?.key !== key) {
			state = { key, goalRevision: record.goalRevision, known: [...(active.startVeins ?? [])], line: state?.goalRevision === record.goalRevision ? state.line : null };
			this.#oreLeads.set(record.agentId, state);
		}
		if (!rows.some((row) => !state.known.some((other) => sameVein(other, row)))) return null;
		const items = observation?.inventory?.items ?? [];
		let needed;
		// The vein this walk is going for (the take: travel_to @ore) is no news to it: a new step, it re-noticed its own vein
		// 0.6 s after the take began in 10 of 10 ore-lead room games. Only that vein: one passed and declined may come up later.
		const args = active.arguments;
		const goingFor = (row) => [args?.x, args?.z].every(Number.isFinite)
			&& Math.hypot(row.x + 0.5 - args.x, Number.isFinite(args.y) ? row.y + 0.5 - args.y : 0, row.z + 0.5 - args.z) <= ORE_LEAD_TARGET;
		const lead = stepOreLead({ step: verb, observation, known: [...state.known, ...rows.filter(goingFor)], needed: (blockId) => (needed ??= oreNeeded(neededNames()))(blockId),
			harvests: (blockId) => harvestable(blockId, items) });
		for (const row of rows) if (!state.known.some((other) => sameVein(other, row))) state.known.push(row);
		state.known = state.known.slice(-64);
		if (lead === null) return null;
		const { row, resource } = lead;
		state.lead = lead;
		const at = `@${row.x},${row.y},${row.z}`;
		const target = stepTargetText(active.arguments);
		const take = `${row.distance > MINE_REACH ? `travel_to ${at} then ` : ''}do_step mine ${at}`;
		// A blocking walk is named by the model's own tool. Round 1 of the ore-lead rooms: a line that ended "let it run only if
		// something matters more", last in the input under the routine header, was let run in 6 of 6 wakes.
		const resume = `${active.awaited === true ? BLOCKING_WALK_TOOLS[active.actionType] ?? verb : verb}${target === null ? '' : ` ${target}`}`;
		const off = Math.round(offWay(row, observation?.player, active.arguments) ?? row.distance);
		state.line = `${row.blockId.replace(/^minecraft:/, '')} x${Number.isFinite(row.visible) ? row.visible : 1} ${off} blocks off your way ${at}, ${Math.round(row.distance)} from you; ${resource} is still needed and your pickaxe mines it. `
			+ `Take it now (rule 5), about ${Math.round(off / 2 + 15)} s: ${take}, then ${resume} again. Your ${resume.split(' ')[0]} runs on until you replace it.`;
		return `${row.blockId.replace(/^minecraft:/, '')} in reach ${Math.round(row.distance)} blocks, ${resource} needed`;
	}

	/** Whether the model's own blocking walk (moveTo, travelTo) runs now, inside its call: no wake reaches it until the call ends. */
	blockingWalk(record) {
		const active = this.#actions.get(record.agentId);
		return active !== undefined && active.goalRevision === record.goalRevision && active.awaited === true
			&& ORE_LEAD_STEPS.has(active.actionType) && this.#blockingToolRuns.has(record.agentId);
	}

	/** The ore sighting wake's line (stepOreLead) for the next input, once; null without one. */
	oreLeadLine(record) {
		const state = this.#oreLeads.get(record.agentId);
		if (state?.goalRevision !== record.goalRevision || state.line === null) return null;
		const line = state.line;
		state.line = null;
		return line;
	}

	/** The call blocking the AI now, as order-stops.mjs reads and marks it, or undefined. */
	orderRun(record) { return this.#blockingToolRuns.get(record.agentId); }

	/** skills.orderKeepsOre: whether the sighting stepOreLead just named waits for the running obtain's result (order-stops.mjs keepOre). */
	keepOreForOrder(record, neededNames) { return keepOre(this.orderRun(record), this.#oreLeads.get(record.agentId)?.lead, neededNames); }

	/** The request with any earlier keepGoing leg handle mapped to the leg running now (or the chain's last leg). */
	#withLegChainHandle(record, request) {
		const chain = this.#legChains.get(record.agentId);
		if (chain === undefined || chain.goalRevision !== record.goalRevision) return request;
		const tool = request.tool;
		const field = tool.after !== undefined ? 'after' : ['action_status', 'cancel_action', 'replace_action'].includes(tool.kind) ? 'actionId' : null;
		if (field === null || !chain.ids.has(tool[field])) return request;
		return tool[field] === chain.currentId ? request : { ...request, tool: { ...tool, [field]: chain.currentId } };
	}

	/** Accepted controls stop continuation before any asynchronous cancellation or predecessor wait. */
	#answerLegChain(record, actionId) {
		const chain = this.#legChains.get(record.agentId);
		if (chain?.goalRevision === record.goalRevision && chain.ids.has(actionId)) chain.replied = true;
	}

	/**
	 * The model's next body call while its keepGoing leg runs: that leg stops (acknowledged) and the call runs as asked.
	 * Returns the stopped leg's receipt, or null when no unanswered keepGoing leg owns the body.
	 */
	#legChainOwnsBody(record, tool) {
		if (!STOOD_STILL_KINDS.has(tool.kind) || tool.actionType === 'chat') return false;
		const active = this.#actions.get(record.agentId);
		const chain = this.#legChains.get(record.agentId);
		return active !== undefined && chain !== undefined && active.legChain === chain && !chain.replied && active.goalRevision === record.goalRevision;
	}

	// The running order that the AI's new one takes over from, or null (newer-order.mjs).
	#olderOrder(record, request) {
		const { agentId } = record, active = this.#actions.get(agentId);
		if (active === undefined || active.goalRevision !== record.goalRevision || !getSwitch('orders.newerTakesOver').value) return null;
		if (this.#blockingToolRuns.has(agentId) || this.#sweeps.has(agentId) || this.#sequenceFinishReservations.has(agentId)) return null;
		return takesOver(active, request, this.#clock.now()) ? active : null;
	}

	async #endLegChainForReply(record, tool) {
		if (!this.#legChainOwnsBody(record, tool)) return null;
		const active = this.#actions.get(record.agentId);
		const chain = this.#legChains.get(record.agentId);
		chain.replied = true;
		const expectedEpoch = this.#executionEpoch(record.agentId) + 1;
		const cancelled = await this.#cancelAction(record, { actionId: active.actionId, goalRevision: record.goalRevision }, { by: 'model' });
		if (this.#executionEpoch(record.agentId) !== expectedEpoch) throw codedError('STALE_NATIVE_TOOL', 'Lifecycle changed while stopping the keepGoing leg');
		if (!TERMINAL_ACTION_STATES.has(cancelled.state)) throw codedError('CANCEL_ACK_UNCONFIRMED', 'The keepGoing leg must stop before this call runs');
		this.#trace('native_keep_going_replied', { agentId: record.agentId, goalRevision: record.goalRevision, actionId: active.actionId, legs: chain.legs, state: cancelled.state });
		return replacementReceipt(cancelled, active.actionId);
	}

	/**
	 * act/startAction with after: wait for that handle to end, then run this action only if it succeeded. The body
	 * works while the model decides the next step; danger during the wait returns before anything starts.
	 */
	async #executeAfter(request, record, lifecycleGeneration) {
		const expectedEpoch = this.#executionEpoch(record.agentId);
		const { after, ...tool } = request.tool;
		const active = this.#actions.get(record.agentId);
		let predecessor;
		let resolved = null;
		if (active?.actionId === after && active.goalRevision === record.goalRevision) {
			this.#answerLegChain(record, after);
			// This call waits for a step with its own time limit: its own time starts once that one has ended.
			const renew = () => { try { request.renewLease?.(); } catch { /* the lease is the planner's */ } };
			const renewing = setInterval(renew, LEASE_RENEW_MS);
			const settled = await this.#awaitPredecessor(record, active).finally(() => { clearInterval(renewing); renew(); });
			if (settled.type === 'error') throw settled.error;
			if (settled.type === 'interruption') {
				const status = this.#actionStatus(record, after);
				if (request.plan && RUNNING_ACTION_STATES.has(status.state)) this.#plans.release(request.plan);
				if (settled.forkStop) return { state: 'NOT_STARTED', ...settled.forkStop, interruptedBy: 'fork', predecessor: status,
					recoveryHint: 'The planned action did not start. Check the predecessor and stop or replace it before changing course.' };
				if (RUNNING_ACTION_STATES.has(status.state)) {
					return { state: 'NOT_STARTED', reasonCode: 'AFTER_INTERRUPTED', interruptedBy: 'danger', predecessor: status,
						recoveryHint: `${tool.actionType} did not start. replaceAction with actionId ${after} and your authored fight_target/flee_from switches now; cancelAction with the same actionId stops it.` };
				}
				predecessor = status;
			} else {
				resolved = settled.value;
				predecessor = { actionId: after, actionType: active.actionType, ...settled.value };
			}
		} else {
			const receipt = this.#terminalActionReceipt(record, after, record.goalRevision);
			if (receipt === null) throw codedError('STALE_ACTION', `after:${after} is neither the running body action nor the latest ended one`);
			this.#answerLegChain(record, after);
			predecessor = structuredClone(receipt);
		}
		if (predecessor.state === 'SUCCEEDED') {
			if (this.#executionEpoch(record.agentId) !== expectedEpoch) throw codedError('STALE_NATIVE_TOOL', 'Lifecycle changed while waiting for the predecessor');
			return this.#executeAfterSuccess({ ...request, tool }, record, lifecycleGeneration, predecessor);
		}
		// The failure reaches the model here, with fresh facts, instead of as a later event.
		if (isFailureResult(predecessor)) this.#markFailureDelivered(record, after);
		this.#trace('native_after_not_started', { agentId: record.agentId, goalRevision: record.goalRevision, after, actionType: tool.actionType, predecessorState: predecessor.state, reasonCode: predecessor.reasonCode ?? null });
		const { source: _source, ...receipt } = predecessor;
		return this.#withPostAction(record, { state: 'NOT_STARTED', reasonCode: 'PREDECESSOR_NOT_SUCCEEDED', predecessor: receipt,
			message: `${tool.actionType} was not started because ${after} ended ${predecessor.state}${predecessor.reasonCode ? ` ${predecessor.reasonCode}` : ''}; decide from these facts.` },
		this.#executionEpoch(record.agentId), resolved);
	}

	async #executePlanned(plan, request, tool, record, lifecycleGeneration) {
		try { return await this.#executeAfter({ ...request, plan, tool: { ...tool, after: plan.after } }, record, lifecycleGeneration); }
		finally { this.#plans.settle(plan); }
	}

	#planReady(plan, record, reserved = undefined) {
		if (plan.sent) return true;
		// A queued chat reserves the communications channel, leaving the body free.
		const body = reserved?.actionType === 'chat' ? undefined : reserved;
		return this.#actions.get(record.agentId) === body && (plan.urgent || !this.#reflexes.firing(record.agentId) && !this.#armedDangerInterrupts.has(record.agentId))
			&& this.#plans.valid(plan, record, this.#executionEpoch(record.agentId), this.#terminalActionReceipt(record, plan.after, plan.goalRevision));
	}

	async #executeAfterSuccess(request, record, lifecycleGeneration, predecessor) {
		if (request.plan) await this.#plans.wait(request.plan);
		const followUpReady = request.plan ? this.#planReady(request.plan, record)
			: !getSwitch('orders.concurrentPlan', this.#environment).value || this.#plans.allowsUnclaimed(record.agentId, predecessor, request.tool);
		if (!followUpReady) return { state: 'NOT_STARTED', reasonCode: 'PLAN_INVALIDATED', predecessor,
			message: `${request.tool.actionType} was not started: ${request.plan ? this.#plans.lost(request.plan) : 'the view that confirmed the step before it is gone'}. Send it without after if it is still right.` };
		const before = this.#habits.beforeOrder('after', request, record);
		const { turned } = typeof before?.then === 'function' ? await before : before;
		if (turned !== null && request.plan) this.#plans.sent(request.plan);
		const result = turned?.result ?? await this.#executeTool(turned === null ? request : { ...turned.request, habitTurned: true }, record, lifecycleGeneration);
		turned?.onResult?.(result);
		if (result === null || typeof result !== 'object') return result;
		const reply = { ...result, predecessor: { actionId: predecessor.actionId, actionType: predecessor.actionType, state: predecessor.state,
			reasonCode: predecessor.reasonCode, ...(predecessor.durationMs === undefined ? {} : { durationMs: predecessor.durationMs }) } };
		if (turned !== null) {
			reply.stockedFirst = turned.note;
			Object.defineProperty(reply, 'stockedTool', { value: turned.request.tool, enumerable: false });
		}
		return reply;
	}

	/** An open turn waiting for this specific body action can receive a stall through the same call. */
	waitingForStep(record) {
		const active = this.#actions.get(record.agentId);
		return active?.goalRevision === record.goalRevision && this.#blockingToolRuns.get(record.agentId)?.waitingFor === active.actionId;
	}

	#awaitPredecessor(record, active) {
		const settle = run => Promise.race([
			active.result.then(value => ({ type: 'result', value }), error => ({ type: 'error', error })),
			run.interruption.then(() => ({ type: 'interruption', forkStop: run.forkStop })),
		]);
		const existing = this.#blockingToolRuns.get(record.agentId);
		if (existing) return settle(existing);
		return this.#withBlockingToolRun(record, run => {
			run.waitingFor = active.actionId;
			return settle(run);
		});
	}

	/**
	 * keepGoing: after progress, repeat the leg while the model reads the result. A counted dig waits for its drops.
	 * The chain ends at the model's next body call, cancelAction,
	 * replaceAction or after; at a leg that sees its requested target, fails, is interrupted or makes no progress;
	 * or after MAX_KEEP_GOING_LEGS.
	 */
	async #executeKeepGoing(request, record, lifecycleGeneration) {
		const { keepGoing: _keepGoing, ...tool } = request.tool;
		const chain = { goalRevision: record.goalRevision, ids: new Set(), currentId: null, legs: 0, replied: false, ended: null, decision: Promise.resolve(),
			record, request: { ...request, tool: { kind: 'action', actionType: tool.actionType, arguments: structuredClone(tool.arguments) } } };
		this.#legChains.set(record.agentId, chain);
		this.#pendingLegChains.set(record.agentId, chain);
		let result;
		try { result = await this.#executeTool({ ...request, tool }, record, lifecycleGeneration); }
		finally { if (this.#pendingLegChains.get(record.agentId) === chain) this.#pendingLegChains.delete(record.agentId); }
		if (chain.legs === 0) {
			if (this.#legChains.get(record.agentId) === chain) this.#legChains.delete(record.agentId);
			return result;
		}
		if (result === null || typeof result !== 'object' || RUNNING_ACTION_STATES.has(result.state)) return result;
		await chain.decision;
		const running = this.#actions.get(record.agentId);
		if (running?.legChain === chain && running.actionId !== chain.firstId) {
			return { ...result, continuing: { actionId: running.actionId, leg: chain.legs, note: 'The body keeps going: your next body call stops this leg and runs; cancelAction stops it.' } };
		}
		return chain.ended === null || ['FAILED', 'CANCELLED', 'TIMED_OUT', 'INTERRUPTED'].includes(chain.ended) ? result : { ...result, keepGoing: { stopped: chain.ended } };
	}

	/** A model body action that was dispatched as the next leg of a keepGoing chain. */
	#joinLegChain(record, active, chain) {
		active.legChain = chain;
		if (chain.legs === 0) chain.firstId = active.actionId;
		chain.ids.add(active.actionId);
		chain.currentId = active.actionId;
		chain.legs += 1;
		active.result.then((outcome) => { chain.decision = this.#nextLeg(record, active, chain, outcome); }, () => {});
	}

	async #nextLeg(record, previous, chain, outcome) {
		const { agentId } = record;
		if (chain.replied || this.#legChains.get(agentId) !== chain) return;
		const stop = (reason) => {
			chain.ended = reason;
			this.#trace('native_keep_going_stopped', { agentId, goalRevision: chain.goalRevision, actionId: previous.actionId, legs: chain.legs, reason });
		};
		if (outcome?.state !== 'SUCCEEDED') return stop(outcome?.state ?? 'UNKNOWN');
		// Seeing the requested landmark completes the whole trip, even when this leg made progress.
		if (['TARGET_SEEN', 'DIMENSION_TRANSITION'].includes(outcome.reasonCode)) return stop(outcome.reasonCode);
		if (previous.interruptedBy !== undefined) return stop('INTERRUPTED');
		if (chain.legs >= MAX_KEEP_GOING_LEGS) return stop('LEG_LIMIT');
		// Real walk and tunnel receipts usually lack position. Never substitute an
		// earlier action's endpoint or an in-flight observation for this leg's end.
		const pending = this.#postResultSamples.get(agentId);
		if (pending?.result !== outcome) return stop('STALE_PLAN');
		const until = chain.request.planStep?.until;
		if (!pending.published && (!observationPosition(outcome.actionObservation) || until?.startsWith('has:'))) {
			pending.publication ??= new Promise(resolve => { pending.wake = resolve; });
			let timer;
			const released = new Promise(resolve => { chain.release = resolve; timer = setTimeout(resolve, LEG_PUBLICATION_MS); });
			try { await Promise.race([pending.publication, released]); }
			finally { clearTimeout(timer); chain.release = null; }
			if (chain.replied || this.#legChains.get(agentId) !== chain) return;
			if (!pending.published) return stop('NO_FRESH_POSITION');
		}
		const checkLeg = () => {
			const latest = this.#observations.get(agentId);
			if (chain.replied || this.#legChains.get(agentId) !== chain || this.#postResultSamples.get(agentId) !== pending
				|| latest?.goalRevision !== chain.goalRevision || record.goalRevision !== chain.goalRevision
				|| pending.published && Number.isFinite(pending.endedAt) && !(latest.observation.observedAtEpochMs >= pending.endedAt))
				return 'STALE_PLAN';
			if (this.#armedDangerInterrupts.has(agentId)) return 'DANGER';
			return continuationStop(previous, outcome, latest.observation, pending.published, until);
		};
		const reason = checkLeg();
		if (reason) return stop(reason);
		// The first post-physics sample can still show a short inventory while
		// the last block's drop is on the ground. Wait in game ticks, never
		// assuming that a wall-clock delay means the game has advanced.
		if (previous.actionType === 'dig_to' && outcome.reasonCode === 'DIG_LIMIT_REACHED' && until?.startsWith('has:')) {
			const start = pending.publishedTick;
			if (!Number.isSafeInteger(start) || start < 0) return stop('COUNT_UNKNOWN');
			const stopped = await new Promise(resolve => {
				const finish = result => {
					clearTimeout(timer);
					chain.release = chain.pickup = null;
					resolve(result);
				};
				const timer = setTimeout(() => finish('COUNT_UNKNOWN'), LEG_PUBLICATION_MS);
				chain.release = () => finish('STALE_PLAN');
				chain.pickup = () => {
					const issue = checkLeg();
					if (issue) return finish(issue);
					const now = this.#observations.get(agentId).observation.world.gameTime;
					if (!Number.isSafeInteger(now) || now < start) return finish('STALE_PLAN');
					if (now - start >= DIG_PICKUP_TICKS) finish(null);
				};
				chain.pickup();
			});
			if (chain.replied || this.#legChains.get(agentId) !== chain) return;
			const issue = stopped ?? checkLeg();
			if (issue) return stop(issue);
		}
		if (this.#actions.has(agentId) || this.#completions.has(agentId) || this.#sequenceFinishReservations.has(agentId) || this.#sweeps.has(agentId)) return stop('BODY_BUSY');
		const current = this.#registry?.get(agentId);
		if (this.#registry !== null && current?.goalRevision !== chain.goalRevision) return stop('STALE_PLAN');
		this.#pendingLegChains.set(agentId, chain);
		try {
			const next = await this.#executeAction({ ...chain.request, callId: `${chain.request.callId ?? 'keep-going'}-leg${chain.legs + 1}` }, chain.record, chain.request.tool, null, false, null, { issuer: 'skill_leg', checkLeg });
			if (chain.currentId === previous.actionId) return stop(next?.reasonCode ?? 'LEG_NOT_STARTED');
			this.#trace('native_keep_going_leg_started', { agentId, goalRevision: chain.goalRevision, actionId: chain.currentId, leg: chain.legs });
		} catch (error) { stop(error?.code ?? 'LEG_NOT_STARTED'); }
		finally { if (this.#pendingLegChains.get(agentId) === chain) this.#pendingLegChains.delete(agentId); }
	}

	/**
	 * Runs cancel, handing it beforeCancel: the yield starts once the cancel passes its own check, its reflex update sent
	 * ahead of the cancel on the bridge, and is awaited once the cancel settles.
	 */
	async #cancelWithYield(record, tool, yieldFiring, options) {
		let yielded = null;
		const beforeCancel = yieldFiring === null ? null : () => { yielded = yieldFiring(); yielded.catch(() => {}); };
		const cancelled = await this.#cancelAction(record, tool, { ...options, beforeCancel });
		if (yielded !== null) await yielded;
		return cancelled;
	}

	async #replaceAction(request, record, blockingRun, yieldFiring = null) {
		const expectedEpoch = this.#executionEpoch(record.agentId) + 1;
		const cancelled = await this.#cancelWithYield(record, request.tool, yieldFiring, { blockingRun, by: 'model' });
		if (cancelled.interruptedBy !== undefined) return cancelled;
		if (this.#executionEpoch(record.agentId) !== expectedEpoch) throw codedError('STALE_NATIVE_TOOL', 'Lifecycle changed while cancelling the replaced action');
		// Any authoritative terminal result releases the old action, even if it beat the cancel to the server.
		if (!TERMINAL_ACTION_STATES.has(cancelled.state)) throw codedError('CANCEL_ACK_UNCONFIRMED', 'Replacement needs the previous action to be terminal');
		try {
			const issued = {};
			const result = await this.#executeAction(request, record, { ...request.tool, kind: 'action' }, null, true, null, { issued });
			// Always return the predecessor's terminal receipt, so the model and handle bookkeeping can close it,
			// and the successor's own ID, which is the handle a later replaceAction must name.
			return { ...withSuccessorId(issued, result), replacedAction: replacementReceipt(cancelled, request.tool.actionId) };
		} catch (error) {
			error.replacedAction = replacementReceipt(cancelled, request.tool.actionId);
			throw error;
		}
	}

	async #replaceInterruptedDangerAction(request, record, tool, interrupted, blockingRun) {
		const expectedEpoch = this.#executionEpoch(record.agentId) + 1;
		const cancelled = await this.#cancelWithYield(record, { actionId: interrupted.actionId, goalRevision: record.goalRevision }, null, { blockingRun });
		if (cancelled.interruptedBy !== undefined) return cancelled;
		if (this.#executionEpoch(record.agentId) !== expectedEpoch) throw codedError('STALE_NATIVE_TOOL', 'Lifecycle changed while replacing the interrupted action');
		if (!TERMINAL_ACTION_STATES.has(cancelled.state)) throw codedError('CANCEL_ACK_UNCONFIRMED', 'Replacement needs the previous action to be terminal');
		try {
			const issued = {};
			const result = await this.#executeAction(request, record, tool, null, true, null, { issued });
			return { ...withSuccessorId(issued, result), replacedAction: replacementReceipt(cancelled, interrupted.actionId) };
		} catch (error) {
			error.replacedAction = replacementReceipt(cancelled, interrupted.actionId);
			throw error;
		}
	}

	async #withBlockingToolRun(record, operation) {
		if (this.#blockingToolRuns.has(record.agentId)) throw codedError('NATIVE_ACTION_IN_PROGRESS', 'A blocking native body tool is already running');
		let resolveInterruption;
		const interruption = new Promise((resolve) => { resolveInterruption = resolve; });
		let releaseWork = null;
		const run = {
			interruption, resolveInterruption, interruptedBy: null, forkStop: null, sequence: null, lookAround: null, searching: false, recovering: null,
			settleBudgetMs: this.#sequenceStepSettleMs, activeActions: 0, finished: false, released: false, firstStep: null,
			retainAction: (timeoutMs) => {
				if (releaseWork === null) releaseWork = this.#onWorkStarted(record, 'action', { timeoutMs });
			},
			trackAction: (result, actionType) => {
				run.activeActions += 1;
				run.firstStep?.sent(actionType);
				const settle = () => {
					run.activeActions -= 1;
					if (releaseWork !== null && run.finished && run.activeActions === 0 && !run.released) { run.released = true; releaseWork(); }
				};
				void result.then(settle, settle);
			},
			finish: () => {
				run.finished = true;
				run.firstStep?.stop();
				if (releaseWork !== null && run.activeActions === 0 && !run.released) { run.released = true; releaseWork(); }
			},
		};
		this.#blockingToolRuns.set(record.agentId, run);
		const swap = this.#takeovers.get(record.agentId);
		if (swap !== undefined) {
			this.#takeovers.delete(record.agentId);
			run.firstStep = firstStepWake(this.#clock, run, () => this.interruptBlockingTool(record.agentId));
			if (swap.wake !== null) run.firstStep.wake(swap.wake.mob);
		}
		if (this.#armedDangerInterrupts.delete(record.agentId)) {
			run.interruptedBy = 'danger';
			run.resolveInterruption();
			this.#trace('native_tool_danger_interrupt_armed', { agentId: record.agentId, goalRevision: record.goalRevision });
		}
		try { return await operation(run); }
		finally {
			run.finish();
			if (this.#blockingToolRuns.get(record.agentId) === run) this.#blockingToolRuns.delete(record.agentId);
		}
	}

	#terminalActionReceipt(record, actionId, goalRevision) {
		if (goalRevision !== record.goalRevision) return null;
		const latest = this.#receipts.get(record.agentId)?.findLast((entry) => entry.goalRevision === goalRevision && entry.actionType !== 'chat');
		return latest !== undefined && latest.actionId === actionId && TERMINAL_ACTION_STATES.has(latest.state) ? latest : null;
	}

	async #startReplacementAsNewAction(request, record, previous, yieldFiring) {
		try {
			// Nothing to cancel: the predecessor already ended, so the yield goes just before the replacement starts.
			if (yieldFiring !== null) await yieldFiring();
			const started = await this.#executeAction(request, record, { ...request.tool, kind: 'action' }, null, false);
			return { ...started, startedAs: 'start_action', replacedAction: replacementReceipt(previous, previous.actionId) };
		} catch (error) {
			error.replacedAction = replacementReceipt(previous, previous.actionId);
			throw error;
		}
	}

	// `lean` returns the stored sample itself (no copy, no model-facing decoration) for internal callers that only read it.
	async #observe(record, { includeMetadata = true, afterResult = null, lean = false, deliver = true } = {}) {
		const epoch = this.#executionEpoch(record.agentId);
		await this.initializeMemory(record.agentId);
		if (this.#executionEpoch(record.agentId) !== epoch) throw codedError('STALE_NATIVE_TOOL', 'Observation request outlived its lifecycle');
		const previous = this.#observations.get(record.agentId);
		const afterEventSequence = previous?.goalRevision === record.goalRevision ? previous.eventSequence : 0;
		let freshness = { fresh: false, reasonCode: 'FRESH_OBSERVATION_UNAVAILABLE' };
		if (this.#requestObservation !== null) {
			const pending = afterResult === null ? undefined : this.#postResultSamples.get(record.agentId);
			if (pending?.result === afterResult && pending.goalRevision === record.goalRevision) {
				await this.#awaitPostResultSample(record, epoch, afterEventSequence, pending);
				// Fresh means a stored sample newer than the one the result was fenced at, whoever delivered it.
				const sampled = this.#observations.get(record.agentId);
				if (sampled?.goalRevision !== record.goalRevision || sampled.eventSequence <= pending.eventSequence) await this.#requestSample(record, epoch, pending.eventSequence);
				freshness = { fresh: true, afterEventSequence: pending.eventSequence };
			} else {
				await this.#requestSample(record, epoch, afterEventSequence);
				freshness = { fresh: true, afterEventSequence };
			}
			this.#assertCurrent(record);
			if (this.#executionEpoch(record.agentId) !== epoch) throw codedError('STALE_NATIVE_TOOL', 'Observation request outlived its lifecycle');
		}
		const latest = this.#observations.get(record.agentId);
		const facts = latest?.goalRevision === record.goalRevision
			? lean ? { eventSequence: latest.eventSequence, observation: latest.observation } : structuredClone(latest)
			: { eventSequence: 0, goal: record.currentGoal ?? null, goalSpec: record.currentGoalSpec ?? null, observation: {} };
		delete facts.goalRevision;
		if (!lean) facts.observation = this.#decorate(record, facts.observation ?? {}, { deliver });
		// Internal continuations need fresh world facts, not model-facing metadata.
		const metadata = includeMetadata ? { ...await this.#executionMetadata(record), ...await this.#memorySummary(record) } : {};
		this.#assertCurrent(record);
		if (this.#executionEpoch(record.agentId) !== epoch) throw codedError('STALE_NATIVE_TOOL', 'Observation request outlived its lifecycle');
		return { ...facts, ...metadata, freshness: { ...freshness, eventSequence: facts.eventSequence, observedAtEpochMs: facts.observation.observedAtEpochMs ?? null, ...(facts.observation.continuity?.rememberedSections === undefined ? {} : { rememberedSections: [...facts.observation.continuity.rememberedSections] }) } };
	}

	async #requestSample(record, epoch, afterEventSequence) {
		const sampled = await this.#requestObservation(record, { afterEventSequence });
		this.#assertCurrent(record);
		if (this.#executionEpoch(record.agentId) !== epoch) throw codedError('STALE_NATIVE_TOOL', 'Observation request outlived its lifecycle');
		if (!Number.isSafeInteger(sampled?.eventSequence) || sampled.eventSequence <= afterEventSequence || sampled.observation === null || typeof sampled.observation !== 'object' || Array.isArray(sampled.observation)) throw codedError('FRESH_OBSERVATION_REQUIRED', 'Observation callback did not return a newer server sample');
		this.#storeObservation(record, sampled.observation, { eventSequence: sampled.eventSequence, conversation: sampled.conversation });
	}

	/**
	 * Uses the server's post-result publication when it is already here or arrives
	 * first. The server publishes it in the same tick as the result, while an explicit
	 * request is only answered a tick later, so the request is held back for a short
	 * grace period: sent at once it cost the server one more observation per action.
	 * The request remains the guarantee when the publication does not come.
	 */
	async #awaitPostResultSample(record, epoch, afterEventSequence, pending) {
		if (pending.published) return;
		pending.publication ??= new Promise((resolve) => { pending.wake = resolve; });
		const published = pending.publication;
		if ((this.#publicationStreaks.get(record.agentId) ?? 0) >= PUBLICATION_EVIDENCE_RESULTS && this.#publicationGraceMs > 0) {
			const startedAt = performance.now();
			let timer;
			const expired = new Promise((resolve) => { timer = setTimeout(resolve, this.#publicationGraceMs, EXPIRED); });
			try { if (await Promise.race([published, expired]) !== EXPIRED) return; }
			finally { clearTimeout(timer); }
			if (pending.published) return;
			// A busy event loop runs an expired timer before it reads the socket, so a publication that already
			// arrived is handled in the poll phase after this timer. One check-phase turn lets it count.
			await new Promise((resolve) => setImmediate(resolve));
			if (pending.published) return;
			if (this.#executionEpoch(record.agentId) !== epoch) throw codedError('STALE_NATIVE_TOOL', 'Observation request outlived its lifecycle');
			this.#trace('native_post_result_publication_missed', { agentId: record.agentId, goalRevision: record.goalRevision, waitedMs: Math.round(performance.now() - startedAt) });
		}
		const requested = this.#requestSample(record, epoch, afterEventSequence);
		// A superseded request still stores its newer sample under the same lifecycle checks.
		requested.catch(() => {});
		try { await Promise.race([published, requested]); }
		catch (error) {
			// An observation already on the wire may still be queued behind the
			// action-result handler. Give that queued publication one event-loop
			// turn to arrive before treating an inspection error as authoritative.
			if (!pending.published) {
				await new Promise((resolve) => setImmediate(resolve));
			}
			if (!pending.published) throw error;
		}
		// The request answered first: the server did not publish in time, so stop waiting for it.
		if (!pending.published) this.#publicationStreaks.set(record.agentId, 0);
	}

	async #memorySummary(record) {
		const taskMemory = await this.#taskContext?.(record);
		const worldId = this.#worldId(record);
		if (worldId === null || typeof this.#notebook?.listUnresolved !== 'function') return taskMemory == null ? {} : { taskMemory };
		const page = await this.#notebook.listUnresolved(record.agentId, { worldId, offset: 0, limit: 4 });
		this.#assertCurrent(record);
		return { ...(taskMemory == null ? {} : { taskMemory }), unresolvedActions: { worldId, total: page.total, nextOffset: page.nextOffset, ...(page.evictedReceipts === undefined ? {} : { evictedReceipts: page.evictedReceipts }), entries: (page.entries ?? []).map(({ actionId, actionType, goalRevision, state, reasonCode }) => ({ actionId, actionType, goalRevision, state, reasonCode })), historical: true, query: { kind: 'unresolved', offset: 0, limit: 20 } } };
	}

	async #executionMetadata(record) {
		if (this.#executionSettings === null) return {};
		const executionSettings = await this.#executionSettings(record);
		this.#assertCurrent(record);
		return { executionSettings: structuredClone(executionSettings) };
	}

	async #inspect(tool, record, { withSearch = true } = {}) {
		if (this.#inspectObservation === null) throw codedError('INSPECTION_UNAVAILABLE', 'Focused server inspection is unavailable; observe returns its explicit coverage limits');
		const epoch = this.#executionEpoch(record.agentId);
		const { kind: _kind, ...query } = tool;
		const result = JSON.parse(toolResultContent(await this.#inspectObservation(record, query)).contentItems[0].text);
		this.#assertCurrent(record);
		if (this.#executionEpoch(record.agentId) !== epoch) throw codedError('STALE_NATIVE_TOOL', 'Inspection request outlived its lifecycle');
		if (Number.isSafeInteger(result?.eventSequence) && result.eventSequence >= 0 && tool.section === 'entities') {
			const targets = this.#inspectedTargets.get(record.agentId) ?? new Map();
			for (const entry of result.entries ?? []) {
				const targetId = entry.uuid ?? entry.stableId;
				if (typeof targetId !== 'string') continue;
				targets.delete(targetId);
				targets.set(targetId, { goalRevision: record.goalRevision, eventSequence: result.eventSequence });
			}
			while (targets.size > 128) targets.delete(targets.keys().next().value);
			this.#inspectedTargets.set(record.agentId, targets);
		}
		if (tool.section === 'survey' && result?.survey !== undefined) this.#rememberSurvey(record, query, result, withSearch);
		return structuredClone(result);
	}

	/** The sample a repeated failure is counted at, with its time on the gameplay clock (the ledger's 60 s window). */
	#failureStamp(observation) {
		return { observation, at: this.#clock.at(observation), now: this.#clock.now() };
	}

	/** Height changes along a finished move, and known footing near a target that had none. Facts only. */
	/**
	 * The body position this action starts from: the newer of the latest observation and where the previous body action
	 * ended. Its age says how stale it is at dispatch, so a reported movement is never the sum of two actions.
	 */
	#startSample(record, latest) {
		// Both sides on the gameplay clock: wall time in production, game time under a fixture's game clock.
		const now = this.#clock.now();
		const seen = latest?.goalRevision === record.goalRevision ? observationPosition(latest.observation) : null;
		const seenAt = this.#clock.at(latest?.observation);
		const ended = this.#bodyEnds.get(record.agentId);
		const endedSample = ended?.goalRevision === record.goalRevision ? ended : null;
		const pick = endedSample !== null && (seen === null || seenAt === null || endedSample.at >= seenAt) ? endedSample : seen === null ? null : { position: seen, at: seenAt };
		return pick === null ? null : { position: pick.position, ageMs: pick.at === null ? null : Math.max(0, now - pick.at) };
	}

	#travelFacts(record, active, reasonCode, actionObservation, message) {
		const facts = {};
		const terminal = actionObservation !== null && typeof actionObservation === 'object' && observationPosition(actionObservation) !== null ? actionObservation : null;
		const travel = this.#occupancy.endTravel?.(record.agentId, terminal) ?? null;
		if (travel !== null && (Math.abs(travel.feetDy) >= 1 || travel.descendedAtLeast > 0 || travel.climbedAtLeast > 0)) facts.travel = travel;
		// A failed move after a recent walk that keeps crossing its own track: the player can see it is circling.
		if (reasonCode !== 'DESTINATION_REACHED') {
			const latest = terminal ?? this.#observations.get(record.agentId)?.observation;
			const recent = latest === undefined ? null : this.#occupancy.recentTravel?.(record.agentId, latest) ?? null;
			if (recent !== null && recent.revisits >= 4 && recent.net * 4 <= recent.walked) facts.recentTravel = recent;
		}
		if (reasonCode === 'NO_STANDABLE_PATH' && !String(message ?? '').startsWith('Start')) {
			const latest = this.#observations.get(record.agentId)?.observation;
			const footing = latest === undefined ? [] : this.#occupancy.knownFooting?.(record.agentId, latest, active.arguments) ?? [];
			if (footing.length > 0) facts.knownFooting = footing;
			if (footing.some((spot) => spot.footing === 'seen_surface')) facts.knownFootingNote = 'seen_surface: only seen; footing, headroom and hazards unverified';
		}
		return facts;
	}

	#actionStatus(record, actionId) {
		const active = actionId === undefined
			? this.#actions.get(record.agentId) ?? this.#communications.get(record.agentId)
			: [this.#actions.get(record.agentId), this.#communications.get(record.agentId)].find((entry) => entry?.actionId === actionId);
		if (active?.goalRevision === record.goalRevision && (actionId === undefined || active.actionId === actionId)) {
			return { actionId: active.actionId, goalRevision: active.goalRevision, actionType: active.actionType, state: !active.dispatched ? 'PREPARING' : active.cancelling ? 'CANCELLING' : active.cancellationUncertain ? 'CANCELLATION_UNCONFIRMED' : 'RUNNING', ...(active.progress === undefined ? {} : { progress: structuredClone(active.progress) }), ...(active.interruptedBy === undefined ? {} : { interruptedBy: active.interruptedBy }) };
		}
		if (actionId !== undefined) {
			const receipt = this.#receipts.get(record.agentId)?.findLast((entry) => entry.actionId === actionId && entry.goalRevision === record.goalRevision);
			return receipt === undefined ? { state: 'UNKNOWN_ACTION', actionId, goalRevision: record.goalRevision } : structuredClone(receipt);
		}
		const lastResult = this.#receipts.get(record.agentId)?.findLast((entry) => entry.goalRevision === record.goalRevision);
		return { state: 'IDLE', goalRevision: record.goalRevision, ...(lastResult === undefined ? {} : { lastResult: structuredClone(lastResult) }) };
	}

	#retainReceipt(record, active, result) {
		const receipts = this.#receipts.get(record.agentId) ?? [];
		const index = receipts.findLastIndex(entry => entry.actionId === active.actionId);
		const existing = receipts[index];
		if (existing?.source === 'server_action_result' && result.source !== 'server_action_result') return existing;
		const receipt = { actionId: active.actionId, goalRevision: active.goalRevision, actionType: active.actionType, ...result };
		if (result.state === 'UNKNOWN') this.#receiptRequests.set(receipt, {
			arguments: structuredClone(active.arguments), startPosition: structuredClone(active.startPosition),
			inSequence: active.inSequence,
		});
		// Correct history in place. A delayed result must never become the
		// latest body action or authorize a follow-up to a superseded trip.
		if (index < 0) receipts.push(receipt);
		else receipts[index] = receipt;
		this.#receipts.set(record.agentId, receipts.slice(-64));
		return receipt;
	}

	async #journal(method, agentId, active, details = {}, options = {}) {
		if (active.worldId == null || typeof this.#notebook?.[method] !== 'function') return;
		// The dimension it was dispatched in, so a result that arrives after a portal still names the right cell.
		return this.#notebook[method](agentId, { worldId: active.worldId, actionId: active.actionId, goalRevision: active.goalRevision, actionType: active.actionType, ...(active.dimension == null ? {} : { dimension: active.dimension }), ...details }, options);
	}

	// An action that never reached the bridge is settled history, not an unknown outcome to reconcile.
	// Notebook adapters without recordNotSent keep the older unknown record.
	#journalUnsent(agentId, active, reasonCode) {
		return this.#journal(typeof this.#notebook?.recordNotSent === 'function' ? 'recordNotSent' : 'recordUnknown', agentId, active, { reasonCode });
	}

	/** Wall breaker rods: the model's own cancel or replace of a blaze spawner hold is confirmed by repeating it (spawner-hold.mjs). */
	#holdCancelGate(record, tool) {
		const active = this.#actions.get(record.agentId);
		if (active?.actionId !== tool.actionId) return;
		const earlier = this.#holdCancelRefusals.get(record.agentId) ?? null;
		const refused = holdCancelRefusal(active, tool, earlier, Date.now());
		if (refused !== null) {
			this.#holdCancelRefusals.set(record.agentId, { actionId: active.actionId, at: Date.now() });
			this.#trace('native_hold_cancel_refused', { agentId: record.agentId, goalRevision: record.goalRevision, actionId: tool.actionId, via: tool.kind });
			throw codedError(refused.code, refused.message);
		}
		if (earlier !== null) {
			this.#holdCancelRefusals.delete(record.agentId);
			this.#trace('native_hold_cancel_confirmed', { agentId: record.agentId, goalRevision: record.goalRevision, actionId: tool.actionId, via: tool.kind });
		}
	}

	async #cancelAction(record, tool, { newEpoch = true, blockingRun = null, beforeCancel = null, by = null } = {}) {
		const actionMap = [this.#actions, this.#communications].find((actions) => actions.get(record.agentId)?.actionId === tool.actionId);
		const active = actionMap?.get(record.agentId);
		const rejected = this.#operationRejection(record, { ...tool, kind: 'cancel_action' });
		if (rejected !== null) throw codedError(rejected.code, rejected.message);
		// The cancel goes on from here, with no await before it is sent: a replace's yield starts now and reaches the bridge first.
		beforeCancel?.();
		this.#orders.cancelling(record.agentId, this.#stepRuns.get(record.agentId), tool.actionId, by);
		this.#answerLegChain(record, tool.actionId);
		active.cancelling = true;
		active.cancellationUncertain = false;
		// cancelAction and replaceAction both end what the model was waiting on; wakes held for it are released.
		try { this.#onModelActionCancelled(record); } catch { /* the hook only releases held wakes */ }
		if (newEpoch) this.#executionEpochs.set(record.agentId, this.#executionEpoch(record.agentId) + 1);
		if (!active.dispatched) {
			active.cancelledBeforeDispatch = true;
			actionMap.delete(record.agentId);
			const result = { state: 'CANCELLED', reasonCode: 'CANCELLED_BEFORE_DISPATCH', executionStarted: false, physicalAttempted: false, source: 'coordinator_before_dispatch' };
			this.#retainReceipt(record, active, result);
			active.resolve(result);
			await this.#journalUnsent(record.agentId, active, 'CANCELLED_BEFORE_DISPATCH');
			return result;
		}
		let publication;
		try { publication = Promise.resolve(this.#bridge.send('action_cancel', record.agentId, { goalRevision: active.goalRevision, actionId: active.actionId })); }
		catch (error) { publication = Promise.reject(error); }
		try {
			// Socket drain may lag the exact server receipt. Publication success alone
			// cannot release physical authority; the deadline includes publication too.
			const cancellation = withDeadline(Promise.race([active.result, publication.then(() => active.result)]), this.#cancelAckTimeoutMs, 'CANCEL_ACK_TIMEOUT', 'Cancellation has no authoritative acknowledgement; the action may still be running').catch((error) => {
				active.cancelling = false;
				active.cancellationUncertain = error?.code === 'CANCEL_ACK_TIMEOUT';
				throw error;
			});
			if (blockingRun === null) return await cancellation;
			const outcome = await Promise.race([
				cancellation.then((value) => ({ type: 'result', value }), (error) => ({ type: 'error', error })),
				blockingRun.interruption.then(() => ({ type: 'interruption' })),
			]);
			if (outcome.type === 'error') throw outcome.error;
			if (outcome.type === 'interruption') {
				const status = this.#actionStatus(record, tool.actionId);
				if (['RUNNING', 'PREPARING', 'CANCELLING', 'CANCELLATION_UNCONFIRMED'].includes(status.state)) {
					return { ...status, interruptedBy: blockingRun.interruptedBy ?? 'danger',
						recoveryHint: `Cancellation for actionId ${tool.actionId} was requested; wait for actionStatus before issuing another body action.` };
				}
				return await active.result;
			}
			return outcome.value;
		} catch (error) {
			active.cancelling = false;
			active.cancellationUncertain = error?.code === 'CANCEL_ACK_TIMEOUT';
			throw error;
		}
	}

	async #memory(request, record) {
		if (request.tool.kind === 'task_memory') {
			if (this.#memoryOperation === null) throw codedError('MEMORY_UNAVAILABLE', 'Task memory is unavailable');
			const { kind, ...argumentsValue } = request.tool;
			return this.#memoryOperation(record, { operation: 'task', arguments: argumentsValue });
		}
		const tool = request.tool;
		if (this.#memoryOperation !== null) {
			const operation = tool.kind === 'notebook' ? 'write' : 'query';
			const args = operation === 'write' ? { key: tool.key, text: tool.text } : { kind: tool.memoryKind, offset: tool.offset ?? 0, limit: tool.limit, ...(tool.text === undefined ? {} : { text: tool.text }) };
			return this.#memoryOperation(record, { operation, arguments: args, provenance: nativeMemoryProvenance(request, record) });
		}
		if (this.#notebook === null) throw codedError('MEMORY_UNAVAILABLE', 'Durable agent memory is unavailable');
		const worldId = this.#worldId(record);
		if (worldId === null) throw codedError('WORLD_ID_REQUIRED', 'A current observed world identity is required for durable memory');
		if (tool.kind === 'notebook') return this.#notebook.writeNote(record.agentId, { worldId, key: tool.key, text: tool.text, goalRevision: record.goalRevision, provenance: nativeMemoryProvenance(request, record) });
		return this.#notebook.query(record.agentId, { worldId, kind: tool.memoryKind, offset: tool.offset ?? 0, limit: tool.limit, ...(tool.text === undefined ? {} : { text: tool.text }) });
	}

	#dimension(record) {
		const latest = this.#observations.get(record.agentId);
		const dimension = latest?.goalRevision === record.goalRevision ? latest.observation?.world?.dimension : null;
		return typeof dimension === 'string' && dimension.length > 0 ? dimension : null;
	}

	#worldId(record) {
		const latest = this.#observations.get(record.agentId);
		const worldId = latest?.goalRevision === record.goalRevision ? observationWorldId(latest.observation) : null;
		return typeof worldId === 'string' && worldId.length > 0 ? worldId : null;
	}

	#assertCurrent(record) {
		const current = this.#registry?.get(record.agentId);
		if (this.#registry !== null && (current == null || current.goalRevision !== record.goalRevision)) throw codedError('STALE_NATIVE_TOOL', 'Agent goal changed while waiting for tool data');
	}

	#decorate(record, observation = {}, options = {}) {
		if (this.#decorateObservation !== null) return this.#decorateObservation(record, observation, options);
		return this.decorateObservation(record, observation, options);
	}

	/**
	 * Records a completed survey attempt at the pose and sight range the server reported, and its structure rows; the
	 * result keeps only coverage facts that vary.
	 */
	#rememberSurvey(record, query, result, withSearch) {
		const observation = this.#observations.get(record.agentId)?.observation;
		if (observation === undefined) return;
		const coverage = result.coverage ?? {};
		// Only an explicit complete finished its scan budget; a missing flag proves nothing.
		const complete = coverage.complete === true;
		const range = Number.isFinite(coverage.rangeBlocks) ? coverage.rangeBlocks : null;
		const coversStructures = (!Array.isArray(query.include) || query.include.length === 0 || query.include.includes('structures'))
			&& !(Array.isArray(query.exclude) && query.exclude.includes('structures'));
		const eye = coverage.eye;
		const attempt = complete && coversStructures && range !== null && [eye?.x, eye?.y, eye?.z, coverage.yaw, coverage.pitch].every(Number.isFinite)
			? { x: eye.x, y: eye.y, z: eye.z, yaw: coverage.yaw, pitch: coverage.pitch, range, ...(Number.isSafeInteger(coverage.gameTime) ? { tick: coverage.gameTime } : {}) } : null;
		this.#occupancy.recordSurvey?.(record.agentId, observation, { attempt, survey: result.survey });
		// The fixed ranges are in the tool description; repeating them in every result costs bytes. A fog-shortened range is a fact.
		if (result.coverage !== undefined) result.coverage = { complete, ...(range !== null && range < SURVEY_FULL_RANGE ? { rangeBlocks: range } : {}) };
		if (withSearch) {
			const search = this.#occupancy.coverage?.(record.agentId, observation);
			if (search != null) result.search = search;
		}
	}

	async #exploreFrontier(request, record) {
		const epoch = this.#executionEpoch(record.agentId);
		const facts = await this.#observe(record, { includeMetadata: false, deliver: false });
		this.#assertCurrent(record);
		if (this.#executionEpoch(record.agentId) !== epoch) throw codedError('STALE_NATIVE_TOOL', 'Frontier request outlived its lifecycle');
		// observe hydrates memory and ingests the new sample before candidates run.
		const result = { ...this.#occupancy.candidates(record.agentId, facts.observation, request.tool.arguments ?? {}), freshness: facts.freshness };
		this.#flushSpatial(record.agentId).catch((error) => this.#trace('native_spatial_memory_failed', { agentId: record.agentId, reasonCode: error?.code ?? 'MEMORY_WRITE_FAILED' }));
		return result;
	}

	async #executeLookAround(request, record, tool, executionEpoch, blockingRun, { ground = false, untilSeen = null } = {}) {
		const source = this.#observations.get(record.agentId)?.observation ?? {};
		const input = source.interaction?.input ?? {};
		const selectedSlot = Number.isSafeInteger(input.selectedSlot) && input.selectedSlot >= 0 && input.selectedSlot <= 8
			? input.selectedSlot : 0;
		const hand = input.hand === 'off_hand' ? 'off' : 'main';
		const results = [];
		const views = [];
		const surveys = [];
		for (let index = 0; index < tool.steps; index += 1) {
			if (this.#executionEpoch(record.agentId) !== executionEpoch) throw codedError('NATIVE_ACTION_CANCELLED', 'Camera sweep cancelled before its next step');
			blockingRun.lookAround = { runningStep: index + 1, completedSteps: results.length, remainingSteps: tool.steps - index - 1 };
			const action = {
				kind: 'action',
				actionType: 'control',
				arguments: {
					forward: 0, strafe: 0, jump: false, sneak: false, sprint: false,
					attack: false, use: false,
					yaw: wrapDegrees(tool.centerYaw + ((index + 1) * 360) / tool.steps),
					pitch: tool.pitch, selectedSlot, hand, ticks: tool.ticksPerStep,
				},
			};
			const result = await this.#executeAction(request, record, action, index);
			results.push({ actionType: action.actionType, ...result });
			if (result.state === 'RUNNING') return { ...result, lookAround: blockingRun.lookAround, results, ...sweepSightings(views) };
			if (result.state !== 'SUCCEEDED') return { state: result.state, completed: results.length, failedAt: index, results, ...sweepSightings(views) };
			const facts = await this.#observe(record, { includeMetadata: false, afterResult: result, deliver: false });
			if (facts.freshness.fresh !== true) throw codedError('FRESH_OBSERVATION_REQUIRED', 'Camera sweep needs a fresh observation at each heading');
			// A search may stop turning at a target. Confirm it in a new sample before
			// giving up the remaining headings; a vanished target costs no extra turn.
			if (index + 1 < tool.steps && untilSeen?.(facts.observation)) {
				const next = await this.#observe(record, { includeMetadata: false, deliver: false });
				if (blockingRun.interruptedBy !== null) return { state: 'INTERRUPTED', completed: results.length };
				const seen = next.freshness.fresh && next.observation.observedAtEpochMs > facts.observation.observedAtEpochMs
					&& untilSeen(next.observation);
				if (seen) return { state: 'SUCCEEDED', completed: results.length, seen };
			}
			views.push(sweepView(facts, action.arguments));
			// Each heading is surveyed only once the body faces it: no free 360.
			if (tool.survey !== undefined) surveys.push({ yaw: action.arguments.yaw, result: await this.#inspect({ kind: 'inspect', ...tool.survey }, record, { withSearch: false }) });
		}
		const finalYaw = views.at(-1)?.yaw ?? tool.centerYaw;
		const search = tool.survey === undefined ? null : this.#occupancy.coverage?.(record.agentId, this.#observations.get(record.agentId)?.observation ?? {});
		// Successful turns carry no facts beyond completed; the sightings are the result.
		return { state: 'SUCCEEDED', completed: results.length, ...sweepSightings(views), ...(tool.survey === undefined ? {} : { survey: { ...mergeSurveys(surveys, finalYaw, tool.survey.limit), ...(search == null ? {} : { search }) } }),
			...(ground ? { ground: views.map(groundOfView) } : {}) };
	}

	/**
	 * obtain: the whole chain to hold an item (obtain-runner.mjs), each move an ordinary body call made here as gather
	 * makes its own: act, mine, moveTo and gather itself, from fresh observations, with no model turn between them.
	 * Danger interrupting the blocking run ends it with what is done so far.
	 */
	async #executeObtain(request, record, tool, executionEpoch, blockingRun) {
		const result = await this.#runObtain(request, record, tool, executionEpoch, blockingRun);
		if (blockingRun.oreSeen === undefined) return result;
		const needed = oreNeeded(blockingRun.oreNeeds());
		return withOreSeen(result, blockingRun, { known: this.resourcesFor(record.agentId, { kinds: ['block'] }), needed: (blockId) => needed(blockId) !== null,
			floods: this.#obtainPlaced.get(record.agentId)?.approaches ?? [], items: this.#observations.get(record.agentId)?.observation?.inventory?.items ?? [] });
	}

	async #runObtain(request, record, tool, executionEpoch, blockingRun) {
		let steps = 0;
		const current = () => this.#executionEpoch(record.agentId) === executionEpoch;
		const interrupted = () => blockingRun.interruptedBy !== null;
		const halted = () => ({ state: 'INTERRUPTED', reasonCode: blockingRun.forkStop?.reasonCode ?? 'DANGER' });
		const run = async (name, args) => {
			if (!current()) throw codedError('NATIVE_ACTION_CANCELLED', 'obtain cancelled before its next step');
			if (interrupted()) return halted();
			steps += 1;
			let normalized;
			try { normalized = normalizeMinecraftToolCall(name, args); }
			catch (error) { return { state: 'FAILED', reasonCode: error?.code ?? 'INVALID_MINECRAFT_TOOL_ARGUMENTS', message: String(error?.message ?? error).slice(0, 300) }; }
			const actions = normalized.kind === 'sequence' ? normalized.actions.map((action) => ({ kind: 'action', ...action })) : [normalized];
			let result = null;
			for (const action of actions) {
				try { result = await this.#executeAction(request, record, action, steps); }
				catch (error) {
					if (!current()) throw error;
					return { state: 'FAILED', reasonCode: error?.code ?? 'ACTION_ERROR', message: String(error?.message ?? error).slice(0, 300) };
				}
				if (result?.state !== 'SUCCEEDED') break;
			}
			lastResult = result;
			return result;
		};
		// The look after a move takes the sample the server publishes with that move's result, not one more collect.
		let lastResult = null;
		const always = async (actionType, args) => {
			if (!current()) return { state: 'CANCELLED', reasonCode: 'NATIVE_ACTION_CANCELLED' };
			try { return await this.#executeAction(request, record, normalizeMinecraftToolCall('act', { actionType, arguments: args }), steps); }
			catch (error) { return { state: 'FAILED', reasonCode: error?.code ?? 'ACTION_ERROR', message: String(error?.message ?? error).slice(0, 300) }; }
		};
		const body = {
			observe: async () => {
				if (!current()) throw codedError('NATIVE_ACTION_CANCELLED', 'obtain cancelled');
				const afterResult = lastResult;
				lastResult = null;
				const facts = await this.#observe(record, { includeMetadata: false, deliver: false, afterResult });
				if (facts.freshness?.fresh !== true) throw codedError('FRESH_OBSERVATION_REQUIRED', 'obtain needs a fresh observation at each step');
				return this.#withResources(record.agentId, facts.observation ?? {});
			},
			resources: (query = {}) => this.resourcesFor(record.agentId, query),
			act: (actionType, args) => run('act', { actionType, arguments: args }),
			// Closing a screen obtain opened (a looted chest) goes out even once danger has latched: run() refuses every other
			// move then, and an open chest screen would be left in front of the reflexes.
			closeMenu: (args) => always('menu_close', args),
			// So does putting back on a piece of armour an enchant order took off: a fight is no time to be without it.
			wearAgain: (args) => always('equip_item', args),
			mine: (args) => run('mine', args),
			moveTo: (args) => run('moveTo', args),
			gather: async ({ itemIds, keep, ...args }) => {
				if (!current()) throw codedError('NATIVE_ACTION_CANCELLED', 'obtain cancelled before its next step');
				if (interrupted()) return halted();
				const normalized = normalizeMinecraftToolCall('gather', { itemId: itemIds[0], ...args });
				try { return await this.#executeGather(request, record, { ...normalized, arguments: { ...normalized.arguments, itemIds, ...(keep === undefined ? {} : { keep }) } }, executionEpoch, blockingRun); }
				catch (error) {
					if (!current()) throw error;
					return { state: 'FAILED', reasonCode: error?.code ?? 'ACTION_ERROR', message: String(error?.message ?? error).slice(0, 300) };
				}
			},
			// A place obtain could not reach (an ore across a cave): kept with the searches' missed places, so find no longer
			// reports it or its vein as a sighting.
			missPlace: (place, why) => { (blockingRun.oreMissed ??= []).push({ ...place, why }); this.#searchBody(request, record, executionEpoch, blockingRun, 'obtain').missPlace(place, why); },
			missedPlaces: () => this.#searchBody(request, record, executionEpoch, blockingRun, 'obtain').missedPlaces(),
			// A look round before deciding where a source is: what it shows joins the seen resources (seen-resources.mjs).
			look: (args) => this.#searchBody(request, record, executionEpoch, blockingRun, 'obtain').look(args),
			// The last open-sky spot the body stood on (kept from every sample): a way out of water it filled in with no dry
			// ground stood on during this obtain.
			openSky: () => this.#searchBody(request, record, executionEpoch, blockingRun, 'obtain').openSky(),
			skyTop: () => this.#searchBody(request, record, executionEpoch, blockingRun, 'obtain').skyTop(),
			// A source obtain cannot see is found by find's own search (find-search.mjs), on the same body and blocking run.
			search: async (target, options) => {
				if (!current()) throw codedError('NATIVE_ACTION_CANCELLED', 'obtain cancelled before its search');
				// find's steps show in obtain's own log (they were invisible: a death inside a search left no trail).
				const searchBody = this.#searchBody(request, record, executionEpoch, blockingRun, 'obtain');
				const progress = searchBody.progress;
				searchBody.progress = (facts) => { progress(facts); this.#trace('native_obtain_step', { agentId: record.agentId, goalRevision: record.goalRevision, step: steps, text: `find: ${facts.label}` }); };
				blockingRun.searching = true;
				try { return await searchFor(target, searchBody, options); }
				catch (error) {
					if (!current()) throw error;
					return { state: 'FAILED', reasonCode: error?.code ?? 'ACTION_ERROR', message: String(error?.message ?? error).slice(0, 300) };
				}
				finally { blockingRun.searching = false; }
			},
			// Every visible block in the 13x7x13 cube round the body (a sample lists at most 8 of a kind): where a station fits.
			blocksNear: async () => {
				const rows = [];
				try {
					for (let offset = 0; offset < 160; offset += 32) {
						const page = await this.#inspect({ kind: 'inspect', section: 'blocks', offset, limit: 32 }, record, { withSearch: false });
						const entries = Array.isArray(page?.entries) ? page.entries : page?.entries?.$rows ? page.entries.$rows.rows.map((row) => Object.fromEntries(page.entries.$rows.columns.map((column, index) => [column, row[index]]))) : [];
						rows.push(...entries);
						if (page?.coverage?.hasMore !== true) break;
					}
				} catch { /* the sample's own rows still serve */ }
				return rows;
			},
			// The open menu (a chest obtain opened to loot): its identity and slots, one page.
			// The open menu's identity and the container's own slots (all before the player's 36), page by page.
			menu: async () => {
				const rows = (page) => Array.isArray(page?.entries) ? page.entries : page?.entries?.$rows ? page.entries.$rows.rows.map((row) => Object.fromEntries(page.entries.$rows.columns.map((column, index) => [column, row[index]]))) : [];
				const first = await this.#inspect({ kind: 'inspect', section: 'menu', offset: 0, limit: MENU_PAGE }, record, { withSearch: false });
				const size = first?.menu?.slotCount;
				const container = Number.isSafeInteger(size) ? Math.max(0, size - 36) : 0;
				const entries = rows(first);
				// The server also caps a page's bytes: follow its nextOffset, never a fixed stride, so no slot is skipped.
				let offset = Number.isSafeInteger(first?.coverage?.nextOffset) ? first.coverage.nextOffset : entries.length;
				for (let pages = 0; offset < container && pages < 12; pages++) {
					const page = await this.#inspect({ kind: 'inspect', section: 'menu', offset, limit: Math.min(MENU_PAGE, container - offset) }, record, { withSearch: false });
					if (page?.menu?.stateId !== first?.menu?.stateId) break;
					const more = rows(page);
					if (more.length === 0) break;
					entries.push(...more);
					offset = Number.isSafeInteger(page?.coverage?.nextOffset) ? page.coverage.nextOffset : offset + more.length;
				}
				return { ...first, entries };
			},
			stopped: () => !current(), ownStop: blockingRun.ownStop,
			interrupted,
			// The fork that stopped this run ({reasonCode, message}), or null for danger: obtain ends with its code.
			forkStop: () => blockingRun.forkStop,
			recovering: (state) => { blockingRun.recovering = state; },
			note: (text) => {
				blockingRun.obtain = { step: steps, label: text };
				this.#trace('native_obtain_step', { agentId: record.agentId, goalRevision: record.goalRevision, step: steps, text });
			},
		};
		// Stations an earlier obtain placed and did not pick up (danger ended it) are this call's to pick up, and the
		// furnace loads it left smelting are this call's to take out. Flooded approaches share this per-agent ledger.
		// Chests opened and structures searched for loot (loot-sources.mjs) are kept the same way, so no call loots twice.
		const kept = this.#obtainMemory(record.agentId, this.#observations.get(record.agentId)?.observation ?? null);
		const stations = { now: this.#stepNow, placed: kept.placed, loads: kept.loads, approaches: kept.approaches, looted: kept.looted };
		// skills.enchant, skills.brew: an obtain that ends at an enchanting table or a brewing stand; no kit trip after it.
		if (isStationOrder(tool)) {
			blockingRun.ownOrder = request.habitTurned !== true;
			const level = async () => { const hud = await this.#inspect({ kind: 'inspect', section: 'hud' }, record, { withSearch: false }); return hud?.vitals?.xpLevel ?? null; };
			// What each bag slot's item is called: a potion's kind shows in its name only. The bag is read on the inventory screen.
			const names = async () => {
				const called = new Map();
				for (let offset = 9; offset < 45;) {
					const page = await this.#inspect({ kind: 'inspect', section: 'menu', offset, limit: MENU_PAGE }, record, { withSearch: false }), rows = pageRows(page);
					if ((page?.menu?.menuId ?? page?.menu?.type) !== 'minecraft:inventory' || rows.length === 0) break;
					for (const row of rows) if (row.count > 0 && row.slot >= 9 && row.slot < 45) called.set(row.slot >= 36 ? row.slot - 36 : row.slot, String(row.tooltip?.[0] ?? ''));
					offset = Number.isSafeInteger(page?.coverage?.nextOffset) ? page.coverage.nextOffset : offset + rows.length;
				}
				return called;
			};
			const errand = { now: this.#stepNow, placed: stations.placed, obtain: (item, count, timeoutMs) => runObtain({ item, count, timeoutMs }, body, stations) };
			return (tool.arguments.brew !== undefined ? runBrew(tool.arguments, body, { ...errand, names }) : runEnchant(tool.arguments, body, { ...errand, level }))
				.finally(() => { blockingRun.ownOrder = false; });
		}
		const held = inventoryKey(this.#observations.get(record.agentId)?.observation);
		// Until the item is in hand the order is the AI's own (order-stops.mjs); the kit trip after it is the habit's.
		blockingRun.ownOrder = request.habitTurned !== true;
		const result = await runObtain(tool.arguments, body, stations).finally(() => { blockingRun.ownOrder = false; });
		// COMBAT-2: a failed obtain that still changed what is held (iron mined before the search gave out) keeps the kit
		// too; a time-out or a stop for danger does not, and a failure that changed nothing has nothing new to keep.
		const changed = result?.state === 'FAILED' && held !== null && inventoryKey(this.#observations.get(record.agentId)?.observation) !== held;
		if (!this.#kitHabit || !(result?.state === 'SUCCEEDED' || changed) || interrupted() || !current()) return result;
		// The kit habit (kit-habit.mjs): from what is held, keep a shield, armour and food in reach before handing back.
		// What this obtain handed back is kept from kit crafts (obtain iron_ingot count 3 keeps its 3 ingots).
		const asked = resolveObtainItem(tool.arguments?.item ?? '');
		const reserved = asked.ids.length > 0 ? { ids: asked.ids, count: Number.isSafeInteger(tool.arguments?.count) && tool.arguments.count > 0 ? tool.arguments.count : 1 } : null;
		let kit;
		const stop = {};
		const kitLoads = [];
		// The kit's own wall time: its crafts and iron trip ran after obtain's reported seconds (6 Dec and 7 Dec games:
		// 160 min of trips across 31 games that no result reported).
		const kitStartedAt = this.#stepNow();
		let skipped = false;
		try {
			// Furnace loads an earlier obtain left are the next obtain's to collect, not a kit craft's walk; loads a kit
			// craft's smelt leaves (danger stopped it) join the agent's ledger after, so the next obtain collects them.
			// kit.ironTripArmour: after an iron kit obtain, the chestplate's iron may be mined now; one top-up per agent in
			// IRON_TOPUP_SPACING_MS, so a seed short of iron loses at most a top-up's cap every few minutes.
			const lastTopUp = this.#ironTopUps.get(record.agentId);
			const item = String(tool.arguments?.item ?? '');
			const fullTrip = netherKitEnabled() && /^(?:minecraft:)?iron_(?:chestplate|leggings|boots|helmet)$/.test(item);
			const eligible = (IRON_KIT_ITEMS.test(item) || fullTrip) && (lastTopUp === undefined || this.#stepNow() - lastTopUp >= IRON_TOPUP_SPACING_MS)
				&& !skipsIronTrip(this.#observations.get(record.agentId)?.observation);
			// kit.tripOverrule: the model's ironTrip:false skips the trip this once (the habit's crafts and equips still run).
			skipped = eligible && tool.arguments?.ironTrip === false && tripOverruleEnabled();
			if (skipped) this.#trace('native_iron_trip_skipped', { agentId: record.agentId, goalRevision: record.goalRevision, after: item });
			const topUp = eligible && !skipped;
			if (topUp && netherKitEnabled()) {
				try { request.extendLease?.((tool.arguments?.timeoutMs ?? 0) + FULL_IRON_TRIP_MS); } catch { /* the lease is the planner's */ }
			}
			kit = await keepKit(body, (item, count = 1, timeoutMs = KIT_CRAFT_TIMEOUT_MS) => runObtain({ item, count, timeoutMs }, body, { ...stations, loads: kitLoads }),
				{ stopped: () => interrupted() || !current(), reserved, stop, pendingStations: stations.placed, topUp, onTopUp: () => {
					this.#ironTopUps.set(record.agentId, this.#stepNow());
					this.#trace('native_iron_topup', { agentId: record.agentId, goalRevision: record.goalRevision, after: String(tool.arguments?.item ?? '') });
				} });
		} catch (error) {
			if (!current()) throw error;
			kit = [`stopped (${error?.code ?? 'error'})`];
		} finally {
			stations.loads.push(...kitLoads);
		}
		const halt = stop.result ?? null;
		const cut = interrupted() || ['INTERRUPTED', 'RUNNING', 'PREPARING'].includes(halt?.state);
		if (skipped) kit.push('iron trip skipped (ironTrip:false)');
		if (kit.length === 0 && !cut) return result;
		this.#trace('native_obtain_step', { agentId: record.agentId, goalRevision: record.goalRevision, step: steps, text: `kit: ${kit.join(', ')}` });
		const kitSeconds = Math.max(0, Math.round((this.#stepNow() - kitStartedAt) / 1000));
		const message = `${result.message ?? 'obtained'}; kit (${kitSeconds} s more): ${kit.join(', ')}`;
		if (!cut) return { ...result, kit, kitSeconds, message };
		// A fork that stopped the kit (needed ore in reach of the iron trip, a stall) is not danger: its own line names what
		// to do (6 Dec and 7 Dec games: the ore line reached the model after 3 of 20 such stops).
		const fork = blockingRun.forkStop?.reasonCode ? blockingRun.forkStop : null;
		const why = fork === null ? 'for danger' : `(${fork.message ?? fork.reasonCode})`;
		const running = halt?.state === 'INTERRUPTED' ? halt.running ?? null
			: typeof halt?.actionId === 'string' ? { actionId: halt.actionId, ...(halt.recoveryHint ? { recoveryHint: halt.recoveryHint } : {}) } : null;
		// After a failed obtain, the failure stays the result (its code is what sends the model to another source); the
		// danger that cut the kit and any action still running ride along.
		if (result.state !== 'SUCCEEDED') return { ...result, ...(running === null ? {} : { running }), kit, kitSeconds,
			message: `${message}; kit upkeep stopped ${why} after the obtain failed; decide, then carry on` };
		// Danger during kit upkeep is handed back as obtain's own interruption: the item is held, the action still running
		// (an equip, a kit craft's leg) is the model's to replace or cancel.
		return { ...result, ...halted(), ...(halt?.state === 'INTERRUPTED' && halt.reasonCode ? { reasonCode: halt.reasonCode } : {}),
			...(running === null ? {} : { running }), kit, kitSeconds,
			message: `${message}; stopped ${why} after the item was obtained; decide, then carry on` };
	}

	/**
	 * gather: break seen blocks of the asked ids, the one nearest the last broken first (a whole tree, then the next),
	 * walking into reach and picking up the drops, until the body holds the asked count. Each step is an ordinary body
	 * action (moveTo, mine, pick_up_item) chosen from a fresh observation; no model turn between them. The recorded Oct 29
	 * Terra game took 6 calls for 4 logs (chop 2, craft, chop 1, craft...) and fiddled with the camera at each tree.
	 */
	async #executeGather(request, record, tool, executionEpoch, blockingRun) {
		const { itemId, count, blockIds, radius, timeoutMs } = tool.arguments;
		// obtain asks for any of several items (any log): each counts toward the count and each drop is picked up.
		const counted = new Set(tool.arguments.itemIds ?? [itemId]);
		const wanted = new Set(blockIds);
		const now = this.#stepNow, startedAt = now();
		const failed = new Set(), triedItems = new Set(), reasons = [];
		let floor = null, steppedAside = false;
		let last = null, broken = 0, picked = 0, misses = 0, steps = 0, held = 0, startHeld = null, lookedUp = null, sweeps = 0, farWalks = 0;
		const step = async (call, label) => {
			if (this.#executionEpoch(record.agentId) !== executionEpoch) throw codedError('NATIVE_ACTION_CANCELLED', 'gather cancelled before its next step');
			steps += 1;
			blockingRun.gather = { step: steps, label, broken, picked, held };
			const normalized = normalizeMinecraftToolCall(call.name, call.arguments);
			const actions = normalized.kind === 'sequence' ? normalized.actions.map((action) => ({ kind: 'action', ...action })) : [normalized];
			let result = null;
			for (const action of actions) {
				result = await this.#executeAction(request, record, action, steps);
				if (result.state !== 'SUCCEEDED') break;
			}
			lastResult = result;
			return result;
		};
		// The look after a step takes the sample the server publishes with that step's result, not one more collect.
		let lastResult = null;
		const lookAfterStep = () => {
			const afterResult = lastResult;
			lastResult = null;
			return this.#observe(record, { includeMetadata: false, deliver: false, afterResult });
		};
		const end = (state, reasonCode, why) => ({ state, reasonCode, held, broken, picked, steps,
			message: `${why}. Holding ${held} ${itemId} (asked ${count}, ${held - (startHeld ?? held)} gained); broke ${broken} block(s), picked up ${picked} drop(s) in ${steps} step(s) over ${Math.round((now() - startedAt) / 1000)} s` });
		while (true) {
			if (this.#executionEpoch(record.agentId) !== executionEpoch) throw codedError('NATIVE_ACTION_CANCELLED', 'gather cancelled before its next step');
			const facts = await lookAfterStep();
			if (facts.freshness?.fresh !== true) throw codedError('FRESH_OBSERVATION_REQUIRED', 'gather needs a fresh observation at each step');
			const o = facts.observation ?? {};
			held = (o.inventory?.items ?? []).filter((item) => counted.has(item?.itemId)).reduce((sum, item) => sum + (item.count ?? 0), 0);
			startHeld ??= held;
			if (held >= count) return end('SUCCEEDED', 'GATHER_DONE', `Gathered: holding ${count} or more ${itemId}`);
			const health = o.player?.health;
			if (Number.isFinite(health) && health <= 8) return end('FAILED', 'LOW_HEALTH', `Health ${health}: stopped gathering`);
			if (now() - startedAt >= timeoutMs) return end('TIMED_OUT', 'GATHER_TIMEOUT', `timeoutMs ${timeoutMs} ran out`);
			if (misses >= 3) return end('FAILED', 'GATHER_STUCK', `3 targets in a row out of reach (${reasons.slice(-3).join('; ')})`);
			const body = gatherBodyAt(o);
			if (body === null) throw codedError('FRESH_OBSERVATION_REQUIRED', 'gather needs the body position');
			// A refused floor block gets at most one ordinary walk per gather. Each action comes back through
			// the fresh sample, inventory and time checks above. Turn back before checking both cells again.
			let retry = null;
			if (floor) {
				const { target, stand } = floor, p = o.player;
				if (blockingRun.interruptedBy) return end('INTERRUPTED', blockingRun.forkStop?.reasonCode ?? 'DANGER', 'Gather interrupted');
				// A different wanted block already in reach needs no walk, whatever is near.
				const other = stand ? null : gatherTarget({ blocks: o.blocks }, wanted, radius, body, last, failed);
				if (other && gatherInReach(body, other)) { floor = null; misses += 1; continue; }
				if (request.goalRevision !== record.goalRevision || !floor.worldId || !floor.dimension || o.world?.worldId !== floor.worldId || o.world.dimension !== floor.dimension
					|| !Array.isArray(o.inventory?.items) || o.continuity?.rememberedSections?.includes('inventory')
					|| p?.onGround !== true || p.dead || !Number.isFinite(health) || !(health >= floor.health)
					|| p.onFire || p.inLava || p.inWater || p.suffocating || p.recentDamage || p.harm || p.clouds?.length
					|| p.hazard || p.heardLava || p.lavaSeen || p.lavaFlow || p.incomingProjectiles?.length || hostileIsDanger(o)) {
					// Not a place for the careful step aside, or no longer one: leave this block and go on.
					floor = null; misses += 1; continue;
				}
				if (now() + 1_000 >= startedAt + timeoutMs) return end('TIMED_OUT', 'GATHER_TIMEOUT', 'No time left to mine from the side');
				if (!stand) {
					const side = gatherSide(o, target);
					if (!side) { floor = null; misses += 1; continue; }
					steppedAside = true;
					floor.stand = side;
					const move = await step({ name: 'moveTo', arguments: { x: side.x + 0.5, y: side.y + 1, z: side.z + 0.5, sprint: false,
						tolerance: 0.15, timeoutMs: gatherStepTimeout(4_000, startedAt + timeoutMs, now()) } }, 'step aside');
					if (move.interruptedBy || RUNNING_ACTION_STATES.has(move.state)) return move;
					// No way onto that block: go on to the next target, as after any other walk that fails.
					if (move.state !== 'SUCCEEDED') { reasons.push(`step aside: ${move.reasonCode ?? 'no move'}`); floor = null; misses += 1; continue; }
					if (move.executionStarted !== true || move.physicalAttempted !== true) return end('FAILED', 'UNSEEN_BELOW', 'No verified step aside');
					continue;
				}
				if (!floor.aimed) {
					const aim = await step({ name: 'act', arguments: { actionType: 'look_at', arguments: { x: target.x + 0.5, y: target.y + 0.5, z: target.z + 0.5 } } }, 'look back');
					if (aim.interruptedBy || RUNNING_ACTION_STATES.has(aim.state)) return aim;
					if (aim.state !== 'SUCCEEDED') { reasons.push(`look back: ${aim.reasonCode ?? 'no turn'}`); floor = null; misses += 1; continue; }
					floor.aimed = true;
					continue;
				}
				if (!gatherSide(o, target, stand)) { reasons.push('UNSEEN_BELOW: could not verify the block and separate footing'); floor = null; misses += 1; continue; }
				retry = target;
				floor = null;
			}
			// Drops first: a broken log's item lies at the trunk until it is walked over.
			const drop = retry ? undefined : (o.items ?? []).filter((row) => counted.has(row?.itemId) && typeof row.stableId === 'string' && !triedItems.has(row.stableId)
				&& [row.x, row.y, row.z].every(Number.isFinite) && Math.hypot(row.x - body.x, row.y - body.y, row.z - body.z) <= 8)
				.sort((a, b) => Math.hypot(a.x - body.x, a.z - body.z) - Math.hypot(b.x - body.x, b.z - body.z))[0];
			if (drop !== undefined) {
				triedItems.add(drop.stableId);
				const result = await step({ name: 'act', arguments: { actionType: 'pick_up_item', arguments: { targetSelector: drop.stableId, ...(tool.arguments.keep === undefined ? {} : { keep: tool.arguments.keep }), timeoutMs: gatherStepTimeout(30_000, startedAt + timeoutMs, now()) } } }, 'pick up');
				if (result?.state === 'SUCCEEDED') picked += 1;
				continue;
			}
			let target = retry ?? gatherTarget(o, wanted, radius, body, last, failed);
			// Nothing within the 6-block observation: as a player, look up the trunk just cut (its next log hides in the
			// leaves), then search what is in view out to 24 blocks, then look round once and search every heading.
			if (target === null && last !== null && lookedUp !== `${last.x},${last.y},${last.z}`) {
				lookedUp = `${last.x},${last.y},${last.z}`;
				await step({ name: 'act', arguments: { actionType: 'look_at', arguments: { x: last.x + 0.5, y: last.y + 1.5, z: last.z + 0.5 } } }, 'look up the trunk');
				continue;
			}
			// Seen before and out of the 6-block observation now (a village's cobblestone obtain chose): walk to the nearest
			// remembered cell of what is wanted, from the agent's one seen-resource memory.
			if (target === null) {
				const known = this.resourcesFor(record.agentId, { ids: [...wanted], kinds: ['block'] }, o)
					.find((row) => row.placed === true && !failed.has(`${row.x},${row.y},${row.z}`) && Math.hypot(row.x + 0.5 - body.x, row.z + 0.5 - body.z) <= radius);
				if (known !== undefined) target = { x: known.x, y: known.y, z: known.z, blockId: known.id, far: true };
			}
			// Bulk terrain (stone, dirt) is not searchable, and one such id makes the server refuse the whole search: only
			// searchable ids go in, and with none there is no search.
			const searchable = [...wanted].filter((id) => !UNSEARCHABLE_BLOCKS.has(id));
			if (target === null && searchable.length > 0) {
				const search = { include: searchable.slice(0, 4).map((id) => `blocks:${id}`), limit: 8 };
				const rowsOf = (result) => (result?.survey?.blocks ?? []).filter((row) => wanted.has(row?.blockId) && [row.x, row.y, row.z].every(Number.isSafeInteger)
					&& !failed.has(`${row.x},${row.y},${row.z}`) && Math.hypot(row.x + 0.5 - body.x, row.z + 0.5 - body.z) <= radius);
				let rows = [];
				try {
					rows = rowsOf(await this.#inspect({ kind: 'inspect', section: 'survey', ...search }, record, { withSearch: false }));
					if (rows.length === 0 && sweeps < 2) {
						sweeps += 1;
						const yaw = Number.isFinite(o.player?.yaw) ? o.player.yaw : 0;
						const sweep = normalizeMinecraftToolCall('lookAround', { centerYaw: ((yaw + 180) % 360 + 360) % 360 - 180, pitch: 10, steps: 4, ticksPerStep: 2, survey: search });
						if (this.#executionEpoch(record.agentId) !== executionEpoch) throw codedError('NATIVE_ACTION_CANCELLED', 'gather cancelled before its next step');
						steps += 1;
						blockingRun.gather = { step: steps, label: 'look around', broken, picked, held };
						rows = rowsOf(await this.#executeLookAround(request, record, sweep, executionEpoch, blockingRun));
					}
				} catch (error) {
					// Bulk terrain (stone, gravel, dirt) is not searchable: gather goes on with what is in view.
					if (!['INSPECTION_UNAVAILABLE', 'INVALID_INSPECTION'].includes(error?.code)) throw error;
				}
				const far = rows.sort((a, b) => Math.hypot(a.x - body.x, a.z - body.z) - Math.hypot(b.x - body.x, b.z - body.z))[0];
				if (far !== undefined) target = { x: far.x, y: far.y, z: far.z, blockId: far.blockId, far: true };
			}
			if (target === null) return end(broken > 0 && (!steppedAside || held > startHeld) ? 'SUCCEEDED' : 'FAILED', 'NO_TARGET', `No seen ${[...wanted].map((id) => id.replace(/^minecraft:/, '')).join('/')} within ${radius} blocks${broken > 0 ? ' any more' : ''}: look around or move closer, then gather again`);
			const key = `${target.x},${target.y},${target.z}`;
			if (!gatherInReach(body, target)) {
				const stand = gatherStand(o, wanted, target, body);
				const moved = await step({ name: 'moveTo', arguments: { x: stand.x, y: stand.y, z: stand.z, tolerance: 1.5, timeoutMs: gatherStepTimeout(20_000, startedAt + timeoutMs, now()) } }, 'walk');
				const after = gatherBodyAt((await lookAfterStep()).observation ?? {});
				// A walk toward a far sighting brings the exact blocks into the 6-block observation; the next step picks them.
				if (target.far && after !== null && !gatherInReach(after, target)) {
					failed.add(key);
					if (++farWalks > 6) return end('FAILED', 'GATHER_STUCK', `6 walks toward far sightings without one in reach (last ${key}: ${moved?.reasonCode ?? 'no move'})`);
					continue;
				}
				if (after === null || !gatherInReach(after, target)) {
					reasons.push(`${key}: ${moved?.state === 'SUCCEEDED' ? 'still out of reach' : moved?.reasonCode ?? 'no move'}`);
					failed.add(key);
					misses += 1;
					continue;
				}
			}
			const result = await step({ name: 'mine', arguments: { x: target.x, y: target.y, z: target.z, expectedBlockId: target.blockId, autoAim: !retry, timeoutMs: gatherStepTimeout(15_000, startedAt + timeoutMs, now()) } }, 'break');
			if (retry && (result.interruptedBy || RUNNING_ACTION_STATES.has(result.state))) return result;
			// Broken but nothing dropped for want of the right tool (a worn-out pickaxe, stone by hand): a player sees nothing
			// fall and stops. Scripted gate seed 1: 22 stone blocks punched by hand, 8 s each, for no cobblestone.
			if (result?.state === 'SUCCEEDED' && /no block drops without correct tool/i.test(String(result?.message ?? '')))
				return end('FAILED', 'NO_TOOL', `${target.blockId.replace(/^minecraft:/, '')} at ${key} broke with no drop: ${String(result.message).match(/needs [^;]+/)?.[0] ?? 'the right tool is not held'}`);
			if (result?.state === 'SUCCEEDED') { broken += 1; last = target; misses = 0; sweeps = 0; continue; }
			reasons.push(`${key}: ${result?.reasonCode ?? 'not broken'}`);
			// Keep the key excluded even on a successful retry. A falling drop can leave stale memory of the block.
			failed.add(key);
			if (!steppedAside && refusedGatherFloor(result, target)) {
				floor = { target, worldId: o.world?.worldId, dimension: o.world?.dimension, health };
				continue;
			}
			misses += 1;
		}
	}

	/** portal.bagReady: build nether_portal with no lava at hand searches for it first, as one job (portal-bag.mjs). */
	#portalErrand(tool, record) {
		const observation = this.#observations.get(record.agentId)?.observation;
		return portalErrand(tool, observation, process.env, this.#leftPools.get(record.agentId)?.left(observation?.world?.dimension));
	}

	/**
	 * find: search for a block, biome, mob or structure as a player does and stop the moment it is seen (find-search.mjs
	 * decides how). Every move is an ordinary body action (lookAround, travel_to, dig_to, fight_target) from a fresh
	 * sample; no model turn between them. A target with no body-side sighting check (a mob, biome or structure) is
	 * watched on samples during each leg, and the leg is cancelled when it shows.
	 */
	async #executeFind(request, record, tool, executionEpoch, blockingRun) {
		const { timeoutMs, within, ...target } = tool.arguments;
		blockingRun.searching = true;
		const body = this.#searchBody(request, record, executionEpoch, blockingRun, 'find');
		let pools;
		if (tool.thenBuild !== undefined) {
			pools = this.#leftPools.get(record.agentId) ?? new LeftPools(() => this.#clock.now());
			this.#leftPools.set(record.agentId, pools);
			const missed = body.missedPlaces;
			body.missedPlaces = () => [...missed(), ...pools.left('minecraft:overworld')];
		}
		try {
			return await runErrand(tool, { find: () => searchFor(target, body, { timeoutMs, within }),
				body, moving: () => { blockingRun.searching = false; },
				interrupted: () => blockingRun.interruptedBy !== null, pools, extendLease: ms => request.extendLease?.(ms) });
		}
		finally { blockingRun.searching = false; }
	}

	/** The body a search drives: fresh samples, a look around, single body actions with a sighting watch, and memory. */
	#searchBody(request, record, executionEpoch, blockingRun, label) {
		const { agentId } = record;
		let steps = 0;
		const world = this.#observations.get(agentId)?.observation?.world;
		const scope = `${record.goalRevision}:${world?.worldId}:${world?.dimension}`;
		if (this.#portalSearches.get(agentId)?.scope !== scope) this.#portalSearches.set(agentId, { scope, state: {} });
		const eyeSearchState = this.#portalSearches.get(agentId).state;
		const live = () => { if (this.#executionEpoch(agentId) !== executionEpoch) throw codedError('NATIVE_ACTION_CANCELLED', `${label} cancelled before its next step`); };
		const latest = () => this.#observations.get(agentId)?.observation ?? {};
		// The look after a leg takes the sample the server publishes with that leg's result, not one more collect.
		let lastResult = null;
		return {
			eyeSearchState, ownStop: blockingRun?.ownStop,
			now: () => this.#stepNow(),
			progress: (facts) => { blockingRun[label] = { step: steps, ...facts }; },
			observe: async () => {
				live();
				const afterResult = lastResult;
				lastResult = null;
				const facts = await this.#observe(record, { includeMetadata: false, deliver: false, afterResult });
				if (facts.freshness?.fresh !== true) throw codedError('FRESH_OBSERVATION_REQUIRED', `${label} needs a fresh observation at each step`);
				return this.#withResources(agentId, facts.observation ?? {});
			},
			resources: (query = {}) => this.resourcesFor(agentId, query, latest()),
			look: async ({ pitch, survey, untilSeen }) => {
				live();
				steps += 1;
				const yaw = Number.isFinite(latest().player?.yaw) ? latest().player.yaw : 0;
				const sweep = normalizeMinecraftToolCall('lookAround', { centerYaw: ((yaw + 180) % 360 + 360) % 360 - 180, pitch, steps: 4, ticksPerStep: 2, survey });
				try { return await this.#executeLookAround(request, record, sweep, executionEpoch, blockingRun, { ground: true, untilSeen }); }
				catch (error) { if (error?.code === 'INSPECTION_UNAVAILABLE') return null; throw error; }
			},
			act: async (actionType, args, { watch = null } = {}) => {
				live();
				steps += 1;
				// escape is a step the model starts with do_step, hidden from its act; a helper (find's wet hole) runs it as the
				// same body action do_step escape starts, with that step's 60 s timeout.
				const action = actionType === 'escape' ? { kind: 'action', actionType, arguments: { timeoutMs: 60_000, ...args } }
					: normalizeMinecraftToolCall('act', { actionType, arguments: args });
				if (action.kind !== 'action') throw codedError('INVALID_NATIVE_TOOL', `${label} expected one body action for ${actionType}`);
				let seen = null, running = true, timer = null, wake = null, release = null;
				// Samples arrive with each published change; a watched leg also asks for one every 2 s. The leg's end wakes the
				// sleep and releases a sample still on its way, so the next leg never waits on the watcher (the sleep cost about
				// 1.5 s after every failed search leg).
				const stopped = new Promise((resolve) => { release = resolve; });
				const stop = () => { running = false; this.#clock.clearTimeout(timer); wake?.(); release(null); };
				const watcher = watch === null ? null : (async () => {
					while (running) {
						await new Promise((resolve) => { wake = resolve; timer = this.#clock.setTimeout(resolve, 2_000); });
						if (!running || this.#executionEpoch(agentId) !== executionEpoch) return;
						let sample = latest();
						try { sample = (await Promise.race([this.#observe(record, { includeMetadata: false, deliver: false }), stopped]))?.observation ?? sample; } catch { /* the latest pushed sample stands */ }
						if (!running) return;
						seen = watch(sample);
						if (seen === null) continue;
						const active = this.#actions.get(agentId);
						if (active !== undefined && active.goalRevision === record.goalRevision) {
							try { await this.#cancelAction(record, { actionId: active.actionId, goalRevision: record.goalRevision }, { newEpoch: false, blockingRun }); } catch { /* it ended on its own */ }
						}
						return;
					}
				})();
				let result;
				try { result = await this.#executeAction(request, record, action, steps); }
				finally { stop(); }
				lastResult = result;
				await watcher;
				return seen === null ? result : { ...result, seen };
			},
			frontier: (observation) => {
				try { return this.#occupancy.candidates(agentId, observation, { radius: 64, limit: 24 }); } catch { return null; }
			},
			known: (observation, blocks = /(^|:)(lava|[a-z_]+_ore|ancient_debris)$/) => {
				try { return this.#occupancy.knownSources?.(agentId, observation, blocks) ?? null; } catch { return null; }
			},
			openSky: () => {
				const row = this.#openSky.get(agentId);
				return row === undefined || row.dimension !== (latest().world?.dimension ?? null) ? null : { x: row.x, y: row.y, z: row.z };
			},
			// The highest open-sky spot stood on near the last one: the top of the body's own stair cut, where the last
			// open-sky spot is only the deepest stair step still open above, a few blocks down the cut.
			skyTop: () => {
				const dimension = latest().world?.dimension ?? null;
				const top = (this.#skyTop.get(agentId) ?? []).filter((spot) => spot.dimension === dimension).reduce((best, spot) => best === null || spot.y > best.y ? spot : best, null);
				return top === null ? null : { x: top.x, y: top.y, z: top.z };
			},
			missedPlaces: () => {
				const dimension = latest().world?.dimension ?? null;
				return (this.#missedPlaces.get(agentId) ?? []).filter((row) => row.dimension === dimension);
			},
			missPlace: (place, why) => {
				const rows = this.#missedPlaces.get(agentId) ?? [];
				rows.push({ x: place.x, y: place.y, z: place.z, dimension: latest().world?.dimension ?? null, why: String(why ?? '').slice(0, 64),
					...(typeof place.blockId === 'string' ? { blockId: place.blockId } : {}) });
				if (rows.length > MISSED_PLACES) rows.shift();
				this.#missedPlaces.set(agentId, rows);
			},
			places: async () => {
				if (this.#memoryOperation === null) return [];
				const page = await this.#memoryOperation(record, { operation: 'task', arguments: { operation: 'query', query: { kind: 'place', limit: 32 } } });
				const rows = [];
				const collect = (value, depth = 0) => {
					if (depth > 4 || value === null || typeof value !== 'object') return;
					if (Array.isArray(value)) { for (const entry of value) collect(entry, depth + 1); return; }
					if (value.position !== undefined && [value.position?.x, value.position?.y, value.position?.z].every(Number.isFinite)) { rows.push(value); return; }
					for (const entry of Object.values(value)) collect(entry, depth + 1);
				};
				collect(page);
				return rows;
			},
		};
	}

	/**
	 * A look-around asking the same as one finished under a minute ago, within 8 blocks of where it ran and with no
	 * threat in view now, returns that sweep without turning the camera again. The recorded Oct 29 Terra game swept 9 times
	 * in 5 minutes, mostly a few blocks apart; the camera spinning was what he saw. A threat in view always sweeps.
	 */
	#recentSweep(record, tool) {
		const last = this.#lastSweeps.get(record.agentId);
		const observation = this.#observations.get(record.agentId)?.observation ?? {};
		const at = gatherBodyAt(observation);
		if (last === undefined || last.goalRevision !== record.goalRevision || at === null || last.key !== sweepKey(tool)) return null;
		const ageMs = this.#clock.now() - last.at, moved = Math.hypot(at.x - last.from.x, at.y - last.from.y, at.z - last.from.z);
		const threats = observation.player?.threats ?? observation.threats?.entries ?? observation.threats ?? [];
		if (ageMs > SWEEP_REUSE_MS || moved > SWEEP_REUSE_BLOCKS || (Array.isArray(threats) && threats.length > 0)) return null;
		return { ...last.result, reused: `same view as ${Math.round(ageMs / 1000)} s ago, ${Math.round(moved)} blocks from here; the camera did not turn` };
	}

	async #executeSequence(request, record, executionEpoch, lifecycleGeneration = null, blockingRun) {
		const finishToken = request.tool.finish === undefined ? null : {};
		if (finishToken !== null) {
			if (this.#sequenceFinishReservations.has(record.agentId)) throw codedError('NATIVE_ACTION_IN_PROGRESS', 'A finishing native sequence already owns this player');
			this.#sequenceFinishReservations.set(record.agentId, finishToken);
		}
		try {
			const startingEventSequence = this.#observations.get(record.agentId)?.goalRevision === record.goalRevision
				? this.#observations.get(record.agentId).eventSequence : 0;
			const results = [];
			let failedAt;
			let stoppedAt;
			let notStarted = [];
			let lastResult = null;
			let hasPostActionFacts = false;
			for (let index = 0; index < request.tool.actions.length; index += 1) {
				if (this.#executionEpoch(record.agentId) !== executionEpoch) throw codedError('NATIVE_ACTION_CANCELLED', 'Native sequence cancelled before its next action');
				const action = request.tool.actions[index];
				const recovery = this.#habits.protectRetreat({ tool: action }, record);
				if (recovery) {
					notStarted = request.tool.actions.slice(index).map(step => ({ actionType: step.actionType, state: 'NOT_STARTED', reasonCode: recovery.reasonCode }));
					const interrupted = { state: recovery.state, reasonCode: recovery.reasonCode, message: recovery.message, completed: results.length, results, notStarted,
						...(finishToken === null ? {} : { finish: { state: 'SKIPPED', reasonCode: 'INTERRUPTED' } }) };
					return hasPostActionFacts ? this.#withPostAction(record, interrupted, executionEpoch, lastResult) : interrupted;
				}
				// Classified before dispatch: eating the last food removes the evidence that it was food.
				// After an earlier step the hand may have changed (select, swap, control) before its observation arrives, so a
				// later use_item takes the sample rather than trusting the cached hand.
				hasPostActionFacts ||= index > 0 && action.actionType === 'use_item' || this.#needsPostActionFacts(record, action);
				blockingRun.sequence = { runningStep: index + 1, completedSteps: results.length, remainingSteps: request.tool.actions.length - index - 1 };
				// The first step is the model's own choice (its response); later steps carry out the plan it already made.
				lastResult = await this.#executeAction(request, record, { kind: 'action', ...action }, index, true, finishToken, index === 0 ? { issuer: 'model' } : undefined);
				if (lastResult.state === 'RUNNING') return { ...lastResult,
					sequence: blockingRun.sequence, ...(results.length === 0 ? {} : { results }) };
				results.push({ actionType: action.actionType, ...lastResult });
				if (lastResult.state !== 'SUCCEEDED') { failedAt = index; break; }
				// A Nether table break can succeed while danger stops its pickup: later steps wait for the model, and a
				// pickup still running is returned as the call's running action so it can be replaced or cancelled.
				if (lastResult.tableRecovery === 'INTERRUPTED') {
					notStarted = request.tool.actions.slice(index + 1).map(step => ({ actionType: step.actionType, state: 'NOT_STARTED', reasonCode: 'AFTER_INTERRUPTED' }));
					const running = lastResult.tableRecoveryStep?.state === 'RUNNING' ? lastResult.tableRecoveryStep : null;
					if (running !== null) return { ...running, interruptedBy: running.interruptedBy ?? lastResult.interruptedBy,
						sequence: { runningStep: index + 1, completedSteps: results.length, remainingSteps: notStarted.length }, results, notStarted };
					stoppedAt = index;
					break;
				}
			}
			const stopped = stoppedAt === undefined ? {} : { stoppedAt, interruptedBy: results.at(-1).interruptedBy, notStarted };
			const outcome = { state: failedAt !== undefined ? results.at(-1).state : stoppedAt !== undefined ? 'INTERRUPTED' : 'SUCCEEDED', completed: results.length, ...(failedAt === undefined ? {} : { failedAt }), ...stopped, results };
			if (finishToken === null) return hasPostActionFacts
				? this.#withPostAction(record, outcome, executionEpoch, lastResult) : outcome;

			if (failedAt !== undefined || stoppedAt !== undefined) {
				const withFacts = hasPostActionFacts ? await this.#withPostAction(record, outcome, executionEpoch, lastResult) : outcome;
				return { ...withFacts, finish: { state: 'SKIPPED', reasonCode: failedAt === undefined ? 'INTERRUPTED' : 'ACTION_FAILED' } };
			}

			const withFreshFacts = await this.#withPostAction(record, outcome, executionEpoch, lastResult);
			const facts = withFreshFacts.postAction;
			if (facts?.freshness?.fresh !== true || !Number.isSafeInteger(facts.eventSequence) || facts.eventSequence <= startingEventSequence) {
				return { ...withFreshFacts, finish: { state: 'SKIPPED', reasonCode: 'FRESH_OBSERVATION_REQUIRED' } };
			}
			try {
				this.#assertCurrent(record);
				if (this.#executionEpoch(record.agentId) !== executionEpoch) throw codedError('STALE_NATIVE_TOOL', 'Sequence lifecycle changed before goal verification');
			} catch (error) {
				return { ...withFreshFacts, finish: { state: 'SKIPPED', reasonCode: error?.code ?? 'STALE_NATIVE_TOOL' } };
			}
			const finishRequest = { ...request, tool: { kind: 'finish', summary: request.tool.finish.summary } };
			const finish = await this.#finish(finishRequest, record, lifecycleGeneration, finishToken);
			return { ...withFreshFacts, finish };
		} finally {
			if (finishToken !== null && this.#sequenceFinishReservations.get(record.agentId) === finishToken) this.#sequenceFinishReservations.delete(record.agentId);
		}
	}

	/**
	 * The direct tool as #executeAction will dispatch it (plan count mode applied); the planner budgets the call's lease
	 * from this. Sequences and other kinds are returned unchanged.
	 */
	effectiveTool(tool, record) {
		if (tool === null || typeof tool !== 'object' || !PLAN_COUNT_ACTIONS.has(tool.actionType)) return tool;
		return this.#planCounted(tool, record, true).tool;
	}

	#planCounted(tool, record, direct) {
		let needs = [];
		if (direct && this.#planNeeds !== null) { try { needs = this.#planNeeds(record) ?? []; } catch { needs = []; } }
		const seen = this.#observations.get(record.agentId);
		const entities = direct && seen?.goalRevision === record.goalRevision ? seen.observation?.entities ?? [] : [];
		return planCountDefault(tool, { needs, entities });
	}

	async #executeAction(request, record, tool, sequenceIndex = null, waitForCompletion = true, sequenceFinishToken = null, { issued = null, issuer = null, checkLeg = null } = {}) {
		if (request.plan && !this.#planReady(request.plan, record)) return { state: 'NOT_STARTED', reasonCode: 'PLAN_INVALIDATED',
			message: `${tool.actionType} was not started: ${this.#plans.lost(request.plan)}. Send it without after if it is still right.` };
		// All native routes, including replacement, meet here.
		tool = constrainNavigationAction(tool, record.currentGoalSpec);
		// A fight the model called directly on a mob whose drop its plan counts runs to that count (plan-count.mjs).
		let planCount = null;
		if (PLAN_COUNT_ACTIONS.has(tool.actionType)) {
			const counted = this.#planCounted(tool, record, sequenceIndex === null);
			tool = counted.tool;
			planCount = counted.note ?? null;
			if (planCount !== null && waitForCompletion) {
				const durationMs = countSkillDurationMs(tool);
				if (durationMs !== null) { try { request.extendLease?.(durationMs); } catch { /* the lease is the planner's */ } }
			}
		}
		// An intervening push during yield, cancellation or rest can start a retreat.
		const recovery = this.#habits.protectRetreat({ tool }, record);
		if (recovery) return recovery;
		// Classified before dispatch: eating the last food removes the evidence that it was food.
		const sampleAfter = sequenceIndex === null && this.#needsPostActionFacts(record, tool);
		const communication = tool.actionType === 'chat';
		const actionMap = communication ? this.#communications : this.#actions;
		const finishReservation = this.#sequenceFinishReservations.get(record.agentId);
		if (!communication && finishReservation !== undefined && finishReservation !== sequenceFinishToken) throw codedError('NATIVE_ACTION_IN_PROGRESS', 'A finishing native sequence owns the player');
		const executionEpoch = this.#executionEpoch(record.agentId);
		const bodyAction = this.#actions.get(record.agentId);
		if (communication && this.#communications.has(record.agentId)) throw codedError('NATIVE_ACTION_IN_PROGRESS', 'A chat is still being delivered; wait for its result before sending another say call');
		if (!communication && bodyAction !== undefined) {
			const message = tool.actionType === 'fight_target' && bodyAction.actionType === 'fight_target'
				? `A fight_target owns the body as actionId ${bodyAction.actionId}; use replaceAction with that actionId and your authored fight_target to switch targets, or cancelAction with the same actionId to stop it.`
				: `Body action ${bodyAction.actionId} is still running; use replaceAction with that actionId and your authored fight_target/flee_from to switch now, cancelAction with the same actionId to stop it, or send this call with after:"${bodyAction.actionId}" to start it once that action succeeds.`;
			throw codedError('NATIVE_ACTION_IN_PROGRESS', message);
		}
		if (!communication && this.#completions.has(record.agentId)) throw codedError('NATIVE_COMPLETION_IN_PROGRESS', 'Goal completion verification is already running');

		const ordinal = ++this.#sequence;
		const identity = `${this.#sessionId}:${ordinal}:${safeSegment(record.agentId).slice(0, 32)}:${record.goalRevision}`;
		// The envelope and authorship must identify the same trace at the wire boundary.
		const traceId = validateTraceId(`native-${identity.replaceAll(':', '-')}`);
		const actionId = `native:${identity}`;
		// Callers that must report this exact action (replacements) read its ID here, not from later receipts.
		if (issued !== null) issued.actionId = actionId;
		const targetId = tool.arguments?.targetId ?? tool.arguments?.targetSelector;
		const latest = this.#observations.get(record.agentId);
		const currentTarget = latest?.goalRevision === record.goalRevision
			&& !latest.observation.continuity?.rememberedSections?.includes('entities')
			&& latest.observation.entities?.some((entry) => (entry.uuid ?? entry.stableId) === targetId) === true;
		const inspected = currentTarget ? undefined : this.#inspectedTargets.get(record.agentId)?.get(targetId);
		const eventSequence = inspected?.goalRevision === record.goalRevision ? inspected.eventSequence : latest?.eventSequence ?? 0;
		const payload = {
			traceId,
			goalRevision: record.goalRevision,
			actionId,
			actionType: tool.actionType,
			arguments: structuredClone(tool.arguments),
			provenance: {
				provider: record.provider,
				model: record.model,
				reasoningEffort: record.reasoningEffort,
				serviceTier: record.serviceTier ?? defaultServiceTier(record.provider),
				traceId,
				programId: `native-${safeSegment(request.turnId)}`.slice(0, 256),
				programVersion: 1,
				sourceStepId: `${safeSegment(request.callId)}${sequenceIndex === null ? '' : `:${sequenceIndex + 1}`}`.slice(0, 256),
				eventSequence,
			},
		};
		// Explicit issuer for audits (C17).
		const commandIssuer = issuer ?? (sequenceIndex !== null ? 'skill_leg' : 'model');
		payload.provenance.issuer = commandIssuer;
		let resolveAction;
		let rejectAction;
		const result = new Promise((resolve, reject) => { resolveAction = resolve; rejectAction = reject; });
		result.catch(() => {});
		const blockingRun = waitForCompletion ? this.#blockingToolRuns.get(record.agentId) ?? null : null;
		const startedFrom = record.goalRevision === this.#observations.get(record.agentId)?.goalRevision ? observationPosition(this.#observations.get(record.agentId)?.observation) : null;
		const active = { actionId, goalRevision: record.goalRevision, actionType: tool.actionType, arguments: structuredClone(tool.arguments), from: startedFrom, worldId: this.#worldId(record), dimension: this.#dimension(record), result, resolve: resolveAction, reject: rejectAction, dispatched: false, dispatchPending: true, startPosition: this.#startSample(record, latest), ...(ORE_LEAD_STEPS.has(tool.actionType) && latest?.goalRevision === record.goalRevision ? { startVeins: oreLeadRows(latest.observation) } : {}), ...(sequenceIndex === null ? {} : { inSequence: sequenceIndex + 1 }), ...(waitForCompletion ? { awaited: true } : {}) };
		if (active.actionType === 'respawn') active.traceId = traceId;
		if (blockingRun !== null) {
			blockingRun.trackAction(result, tool.actionType);
		}
		if (!waitForCompletion) {
			// The action's own timeout ends it; the lease only catches a result that never comes (a fixed 125 s lease
			// cancelled long travel, digging and portal builds mid-way).
			const releaseWork = this.#onWorkStarted(record, 'action', { timeoutMs: actionLeaseTimeoutMs(requestedActionTimeoutMs(tool)) });
			void result.then(releaseWork, releaseWork);
		}
		actionMap.set(record.agentId, active);
		if (!communication && sequenceIndex === null) {
			const chain = this.#pendingLegChains.get(record.agentId);
			if (chain !== undefined && chain.goalRevision === record.goalRevision) {
				this.#pendingLegChains.delete(record.agentId);
				this.#joinLegChain(record, active, chain);
			}
		}
		if (TRAVEL_ACTIONS.has(tool.actionType)) this.#occupancy.beginTravel?.(record.agentId);
		const failPublication = async (error) => {
			// A late socket error cannot put a retired respawn back into the new body's receipts.
			if (active.respawnDelivery) return;
			if (actionMap.get(record.agentId) === active) actionMap.delete(record.agentId);
			const completed = this.#receipts.get(record.agentId)?.findLast((entry) => entry.actionId === actionId && entry.source === 'server_action_result');
			if (completed !== undefined) return;
			const reasonCode = active.dispatched ? 'DISPATCH_RESULT_UNKNOWN' : 'DISPATCH_NOT_SENT';
			this.#retainReceipt(record, active, { state: 'UNKNOWN', reasonCode, source: 'coordinator_uncertain', worldId: active.worldId });
			try { await (active.dispatched ? this.#journal('recordUnknown', record.agentId, active, { reasonCode }) : this.#journalUnsent(record.agentId, active, reasonCode)); }
			catch (journalError) { this.#trace('native_receipt_persistence_failed', { agentId: record.agentId, actionId, reasonCode: journalError?.code ?? 'MEMORY_WRITE_FAILED' }); }
			Object.assign(error, { actionId, goalRevision: record.goalRevision });
			active.publicationError = error;
			rejectAction(error);
		};
		let publication = Promise.resolve();
		const callId = request.callId ?? null;
		const dispatchStartedAt = performance.now();
		active.startedAtMs = dispatchStartedAt;
		this.#trace('native_tool_dispatch_started', { agentId: record.agentId, goalRevision: record.goalRevision, traceId, actionId, actionType: payload.actionType, callId });
		try {
			if (typeof this.#notebook?.recordDispatch === 'function' && active.worldId !== null) {
				const written = Promise.withResolvers(), timing = {};
				const durable = this.#journal('recordDispatch', record.agentId, active, { arguments: active.arguments }, { onWritten: written.resolve, timing });
				// Adapters without a write-ahead callback retain the original durable barrier.
				durable.then(written.resolve, written.reject);
				void durable.then(() => this.#trace('native_tool_journal_synced', { agentId: record.agentId, goalRevision: record.goalRevision, traceId, actionId, callId, ...timing }),
					(error) => this.#trace('native_receipt_persistence_failed', { agentId: record.agentId, actionId, reasonCode: error?.code ?? 'MEMORY_WRITE_FAILED', phase: 'dispatch_sync' }));
				await written.promise;
				this.#trace('native_tool_journal_written', { agentId: record.agentId, goalRevision: record.goalRevision, traceId, actionId, callId, durability: 'write_ahead', ...timing, journalMs: Math.round((performance.now() - dispatchStartedAt) * 10) / 10 });
			}
			if (actionMap.get(record.agentId) !== active) return waitForCompletion ? result : this.#actionStatus(record, actionId);
			const current = this.#registry?.get(record.agentId);
			if (this.#registry !== null && (current === null || current === undefined || current.goalRevision !== record.goalRevision)) {
				throw codedError('STALE_PLAN', 'Native action became stale before bridge send');
			}
			if (request.plan && !this.#planReady(request.plan, record, active)) throw codedError('STALE_PLAN', 'Follow-up invalidated before bridge send');
			if (request.plan) this.#plans.sent(request.plan);
			// A push can change the footing, the count or the dimension while the
			// dispatch is written. Recheck before letting the body move again.
			if (checkLeg) {
				const reason = checkLeg();
				if (reason) throw codedError(reason, 'Continuation stopped before bridge send');
				payload.provenance.eventSequence = this.#observations.get(record.agentId).eventSequence;
			}
			if (latest !== this.#observations.get(record.agentId) && this.#habits.protectRetreat({ tool }, record))
				throw codedError('RETREAT_RECOVERY', 'Retreat started before bridge send');
			// Register the next dependency before the bridge can return a result.
			// A replacement or raw movement has no step wrapper or invitation,
			// but a later mine can still depend on its arrival.
			if (sequenceIndex === null && (request.planStep || TRAVEL_ACTIONS.has(active.actionType) || active.actionType === 'dig_to')
				&& getSwitch('orders.concurrentPlan', this.#environment).value) {
				this.#plans.offer(request, active, this.#observations.get(record.agentId), executionEpoch, request.originalMine);
			}
			active.dispatched = true;
			const sendStartedAt = performance.now();
			publication = Promise.resolve(this.#bridge.send('action_command', record.agentId, payload)).then(() => {
				active.dispatchPending = false;
				this.#trace('native_tool_command_sent', { agentId: record.agentId, goalRevision: record.goalRevision, traceId, actionId, actionType: payload.actionType, callId,
					eventSequence: payload.provenance.eventSequence, programId: payload.provenance.programId, issuer: commandIssuer,
					dispatchMs: Math.round((performance.now() - dispatchStartedAt) * 10) / 10, sendMs: Math.round((performance.now() - sendStartedAt) * 10) / 10 });
			}, failPublication);
		} catch (error) {
			await failPublication(error);
		}
		if (!waitForCompletion) {
			await Promise.race([publication, result]);
			if (active.publicationError !== undefined) throw active.publicationError;
			// startAction can still be publishing when respawn clears the old body's status handles.
			if (active.respawnDelivery) return { actionId, goalRevision: active.goalRevision, actionType: active.actionType,
				...await result, source: 'server_action_result' };
		}
		if (!waitForCompletion) return this.#actionStatus(record, actionId);
		let outcome;
		if (blockingRun === null) outcome = await result;
		else {
			const settledResult = result.then((value) => ({ type: 'result', value }));
			let settled = await Promise.race([settledResult, blockingRun.interruption.then(() => ({ type: 'interruption' }))]);
			if (settled.type === 'interruption' && blockingRun.sequence?.remainingSteps > 0 && blockingRun.settleBudgetMs > 0) {
				// Game time: the steps it waits on (equip, select, place) take a few ticks.
				const settleNow = this.#clock === WALL_CLOCK ? () => performance.now() : this.#clock.now;
				const settleStartedAt = settleNow();
				let timer;
				settled = await Promise.race([settledResult,
					new Promise((resolve) => { timer = this.#clock.setTimeout(resolve, blockingRun.settleBudgetMs, { type: 'interruption' }); })]);
				this.#clock.clearTimeout(timer);
				blockingRun.settleBudgetMs -= settleNow() - settleStartedAt;
			}
			if (settled.type === 'interruption') {
				const status = this.#actionStatus(record, actionId);
				if (status.state === 'RUNNING' || status.state === 'PREPARING') {
					blockingRun?.retainAction(actionLeaseTimeoutMs(requestedActionTimeoutMs(tool)));
					// Needed ore in reach of a blocking walk (dynamic-main.mjs): the call ends with the ore line, the walk runs on.
					if (blockingRun.interruptedBy === 'fork' && blockingRun.forkStop?.reasonCode === ORE_LEAD_STOP_CODE) {
						return { ...status, reasonCode: ORE_LEAD_STOP_CODE, oreLead: blockingRun.forkStop.message,
							...(blockingRun.sequence === null && blockingRun.lookAround === null ? {} : { note: 'Later steps were not started.' }) };
					}
					active.interruptedBy = blockingRun.interruptedBy ?? 'danger';
					return { ...status, interruptedBy: active.interruptedBy,
						recoveryHint: `replaceAction with actionId ${actionId} and your authored fight_target/flee_from switches now; cancelAction with the same actionId stops it.${blockingRun.sequence === null && blockingRun.lookAround === null ? '' : ' Later steps were not started.'}` };
				}
				outcome = await result;
			} else outcome = settled.value;
		}
		if (planCount !== null && outcome !== null && typeof outcome === 'object') outcome = { ...outcome, countMode: planCount };
		if (tool.actionType === 'break_block' && blockingRun && active.dimension === 'minecraft:the_nether') {
			const uuid = manualTableDrop(request.tool, sequenceIndex, outcome);
			if (uuid) {
				const reset = () => this.#executionEpoch(record.agentId) !== executionEpoch;
				const stopped = () => reset() || blockingRun.interruptedBy !== null;
				let step = request.tool.actions?.length ?? 1;
				let recovery = null;
				try {
					request.extendLease?.(8000);
					recovery = await recoverTable(uuid, {
						stopped,
						observe: async () => {
							const facts = await this.#observe(record, { includeMetadata: false, deliver: false, lean: true });
							return facts.freshness?.fresh ? facts.observation : null;
						},
						act: (actionType, args) => this.#executeAction(request, record,
							normalizeMinecraftToolCall('act', { actionType, arguments: args }), step++),
					});
				} catch (error) {
					if (reset()) throw error;
					if (blockingRun.interruptedBy === null) this.#trace('native_table_recovery_failed', { agentId: record.agentId, actionId, reasonCode: error?.code ?? 'ACTION_ERROR' });
				}
				// The break already succeeded. An interruption stops only the recovery, so report it beside the break.
				outcome = recoveredBreak(outcome, recovery, blockingRun.interruptedBy);
			}
		}
		// Intermediate turns/moves in an already authored batch need no decision sample.
		// Sequences sample after their final step.
		if (sampleAfter && ['look_at', 'move_to'].includes(tool.actionType) && request.hasQueuedBodyAction?.() === true) {
			this.#trace('native_tool_post_action_sampled', { agentId: record.agentId, goalRevision: record.goalRevision, traceId, actionId, callId, waitMs: 0, skipped: 'queued_body_action' });
			return outcome;
		}
		if (!sampleAfter) return outcome;
		// Let a continuing walk consume its own server push before a blocking
		// call requests another observation, which can race the publication.
		if (active.legChain?.release) await active.legChain.decision;
		const sampleStartedAt = performance.now();
		const sampled = await this.#withPostAction(record, outcome, executionEpoch, outcome);
		this.#trace('native_tool_post_action_sampled', { agentId: record.agentId, goalRevision: record.goalRevision, traceId, actionId, callId, waitMs: Math.round((performance.now() - sampleStartedAt) * 10) / 10 });
		return sampled;
	}

	#needsPostActionFacts(record, tool) {
		return POST_ACTION_OBSERVATION_TYPES.has(tool.actionType) && (tool.actionType !== 'use_item' || this.#consumesHeldItem(record, tool));
	}

	/** Whether this use_item eats or drinks the held item (food-tagged, potion, milk, honey), from the latest facts. */
	#consumesHeldItem(record, tool) {
		const observation = this.#observations.get(record.agentId)?.observation;
		const offhand = tool.arguments?.hand === 'off';
		const heldId = typeof tool.arguments?.expectedItemId === 'string' ? tool.arguments.expectedItemId
			: offhand ? observation?.interaction?.offHandItemId : observation?.interaction?.mainHandItemId;
		if (typeof heldId !== 'string') return false;
		if (DRINKS.has(heldId)) return true;
		const items = Array.isArray(observation?.inventory?.items) ? observation.inventory.items : [];
		return items.some((item) => item?.itemId === heldId && Array.isArray(item.tags) && item.tags.includes('#c:foods'));
	}

	async #withPostAction(record, outcome, executionEpoch, afterResult = null) {
		if (this.#requestObservation === null) return outcome;
		try {
			this.#assertCurrent(record);
			if (this.#executionEpoch(record.agentId) !== executionEpoch) throw codedError('STALE_NATIVE_TOOL', 'Action lifecycle has ended');
			return { ...outcome, postAction: await this.#observe(record, { afterResult }) };
		} catch (error) {
			return { ...outcome, postAction: { freshness: { fresh: false }, reasonCode: error?.code ?? 'OBSERVATION_UNAVAILABLE',
				message: 'The action result above is authoritative. Fresh follow-up facts are unavailable; observe before choosing a dependent action.' } };
		}
	}

	onActionProgress(record, payload = {}) {
		const active = [this.#actions.get(record.agentId), this.#communications.get(record.agentId)]
			.find((entry) => entry?.actionId === payload.actionId);
		if (!matchesAction(active, record, payload)) return false;
		const observation = payload.actionObservation === undefined ? undefined : structuredClone(payload.actionObservation);
		active.progress = { ...(payload.progress === undefined ? {} : { value: payload.progress }), ...(payload.elapsedMs === undefined ? {} : { elapsedMs: payload.elapsedMs }), ...(observation === undefined ? {} : { actionObservation: modelActionObservation(observation) }) };
		this.#trace('native_tool_action_progress', {
			agentId: record.agentId,
			goalRevision: record.goalRevision,
			actionId: active.actionId,
			...(payload.progress === undefined ? {} : { progress: payload.progress }),
			...(payload.elapsedMs === undefined ? {} : { elapsedMs: payload.elapsedMs }),
			...(payload.serverTick === undefined ? {} : { serverTick: payload.serverTick }),
			...(observation === undefined ? {} : { actionObservation: observation }),
		});
		return true;
	}

	// Reject conflicting evidence before it can reach either the caller or the durable acknowledgement path.
	conflictingRespawnReceipt(agentId, payload) {
		if (payload.commandId !== undefined && payload.commandId !== payload.actionId) return true;
		if (payload.state === 'SUCCEEDED' && payload.reasonCode !== 'VANILLA_RESPAWNED') return true;
		const active = this.#pendingRespawns.get(agentId) ?? this.#actions.get(agentId);
		return active?.actionId === payload.actionId && active?.actionType === 'respawn'
			&& (!active.dispatched || (payload.traceId !== undefined && active.traceId !== payload.traceId));
	}

	// Admission can precede or follow the lifecycle change. Only the original caller may hear a detached result.
	admitRespawnResult(record, payload) {
		const pending = this.#pendingRespawns.get(record.agentId);
		const active = pending ?? (record.state === 'DEAD' ? this.#actions.get(record.agentId) : undefined);
		if (active?.actionType !== 'respawn' || !active.dispatched || !matchesAction(active, record, payload)
			|| !TERMINAL_ACTION_STATES.has(payload.state)) return false;
		active.respawnDelivery = true;
		if (!pending) return this.onActionResult(record, payload);
		this.#pendingRespawns.delete(record.agentId);
		clearTimeout(pending.respawnTimer);
		return this.#settleActionResult(record, pending, payload, { detachedRespawn: true });
	}

	onActionResult(record, payload = {}) {
		if (!TERMINAL_ACTION_STATES.has(payload.state)) return false;
		let historical = false;
		let actionMap = this.#actions;
		let active = actionMap.get(record.agentId);
		if (active?.actionId !== payload.actionId) {
			actionMap = this.#communications;
			active = actionMap.get(record.agentId);
		}
		if (active === undefined || active.actionId !== payload.actionId) {
			const receipts = this.#receipts.get(record.agentId);
			const unresolved = receipts?.findLast(entry => entry.actionId === payload.actionId && entry.goalRevision === record.goalRevision
				&& entry.state === 'UNKNOWN' && entry.reasonCode === 'DISPATCH_RESULT_UNKNOWN');
			active = unresolved === undefined ? undefined : { ...unresolved, ...this.#receiptRequests.get(unresolved), resolve: () => {} };
			historical = active !== undefined && (this.#actions.has(record.agentId) ||
				receipts.findLast(entry => entry.goalRevision === record.goalRevision && entry.actionType !== 'chat') !== unresolved);
		}
		if (!matchesAction(active, record, payload)) return false;
		if (actionMap.get(record.agentId) === active) actionMap.delete(record.agentId);
		return this.#settleActionResult(record, active, payload, { historical });
	}

	#settleActionResult(record, active, payload, { historical = false, detachedRespawn = false }) {
		const observation = payload.actionObservation;
		const recovery = !detachedRespawn && hasAuthoritativeActionObservation(observation)
			? this.#recovery.snapshot(record.agentId, observation)
			: null;
		const state = String(payload.state ?? 'FAILED').slice(0, 64);
		const reasonCode = String(payload.reasonCode ?? '').slice(0, 128);
		const failureClass = classifyBodyFailure(reasonCode, state);
		const travel = !historical && TRAVEL_ACTIONS.has(active.actionType) ? this.#travelFacts(record, active, reasonCode, observation, payload.message) : {};
		const repeatedFailure = historical || detachedRespawn || active.actionType === 'chat' ? null : this.#repeatedFailures.record(record.agentId, {
			goalRevision: record.goalRevision, actionType: active.actionType, arguments: active.arguments, state, reasonCode, ...this.#failureStamp(observation) });
		const rawMessage = payload.message === undefined ? undefined : String(payload.message).slice(0, 2_048);
		let message = state === 'SUCCEEDED' && reasonCode === 'PORTAL_LIT' && (active.actionType === 'build' && active.arguments?.structure === 'nether_portal'
			|| active.actionType === 'cast_obsidian' && active.arguments?.frame === true) && active.dimension === 'minecraft:overworld'
			? `Next stage: ${portalNextStage(this.#environment)}${rawMessage ? ` ${rawMessage}` : ''}`.slice(0, 2_048) : rawMessage;
		const currentBody = this.#observations.get(record.agentId)?.observation;
		const partialFrame = /; frame at (-?\d+),(-?\d+),(-?\d+) axis ([xz]): [1-9]\/10 cells seen cast\b/.exec(rawMessage ?? '');
		if (state === 'FAILED' && ['NO_STAND_SPOT', 'FRAME_CELL_UNSEEN', 'FRAME_CELL_BLOCKED', 'NO_LAVA_IN_REACH'].includes(reasonCode)
			&& active.actionType === 'cast_obsidian' && active.arguments?.frame === true && active.dimension === 'minecraft:overworld'
			&& !active.cancelling && !active.interruptedBy && !active.suppressCastResumeAdvice && partialFrame
			&& !this.#armedDangerInterrupts.has(record.agentId) && this.#blockingToolRuns.get(record.agentId)?.interruptedBy !== 'danger'
			&& observation?.death == null && observation?.status !== 'PLAYER_DEAD' && observation?.player?.dead !== true
			&& !(observation?.player?.health <= 0)
			&& currentBody?.death == null && currentBody?.status !== 'PLAYER_DEAD' && currentBody?.player?.dead !== true
			&& !(currentBody?.player?.health <= 0)) {
			// Only the body's selected geometry can authorize a pinned retry. Keep all native receipt facts.
			const [, x, y, z, axis] = partialFrame;
			const resume = `Partial frame: retry with do_step({verb:"cast_obsidian",target:{frame:true,resume:true,x:${x},y:${y},z:${z},axis:"${axis}"},why:"resume this frame"}). `;
			const cap = reasonCode === 'NO_LAVA_IN_REACH'
				? 'Cooling may cap the used pool with cobblestone. Inspect from dry footing; if a cap is seen, expose one from the side, never the block you stand on. Hidden lava is unconfirmed; otherwise find more source lava or carry obsidian. ' : '';
			if (resume.length + cap.length + rawMessage.length <= 2_048) message = resume + cap + rawMessage;
			else if (resume.length + rawMessage.length <= 2_048) message = resume + rawMessage;
		}
		const failed = isFailureResult({ state, reasonCode });
		const result = {
			state,
			reasonCode,
			durationMs: Math.max(0, Math.round(performance.now() - active.startedAtMs)),
			...(failed ? { failure: failureFacts({
				code: reasonCode,
				...(active.inSequence ? { tried: triedText(active.actionType, active.arguments) } : {}),
				changed: failureChange({ executionStarted: payload.executionStarted, physicalAttempted: payload.physicalAttempted,
					from: active.startPosition?.position, fromAgeMs: active.startPosition?.ageMs, to: observationPosition(observation) }),
				// A cancellation often arrives without server text; the coordinator knows who stopped it.
				blockedBy: message || (active.interruptedBy ? `interrupted by ${active.interruptedBy}` : active.cancelling ? 'your cancelAction or replaceAction' : undefined),
				repeat: repeatedFailure ?? undefined,
			}) } : {}),
			...travel,
			...(message === undefined ? {} : { message }),
			...(payload.executionStarted === undefined ? {} : { executionStarted: payload.executionStarted === true }),
			...(payload.physicalAttempted === undefined ? {} : { physicalAttempted: payload.physicalAttempted === true }),
			...(payload.actionObservation === undefined ? {} : { actionObservation: modelActionObservation(payload.actionObservation) }),
			...(payload.cause === undefined ? {} : { cause: payload.cause }),
			...(recovery === null ? {} : { recovery }),
			...(failureClass === null ? {} : { failureClass }),
			...(active.cancelledBy === undefined ? {} : { cancelledBy: active.cancelledBy }),
		};
		if (detachedRespawn) {
			// The coordinator persists and acknowledges the receipt. No handles, observations or follow-ups cross lives.
			this.#trace('native_tool_action_completed', { agentId: record.agentId, goalRevision: record.goalRevision, actionId: active.actionId, ...result, ...serverTimingTraceFields(payload) });
			active.resolve(result);
			return true;
		}
		// A blocking call returns this failure itself; views need not repeat it.
		if (failed && active.awaited) this.#markFailureDelivered(record, active.actionId);
		if (failed && !active.awaited) {
			let requests = this.#failedRequests.get(record.agentId);
			if (requests === undefined) this.#failedRequests.set(record.agentId, requests = new Map());
			requests.set(active.actionId, { goalRevision: record.goalRevision, tried: triedText(active.actionType, active.arguments) });
			while (requests.size > 64) requests.delete(requests.keys().next().value);
		}
		const endedAt = observationPosition(observation);
		if (!historical && endedAt !== null && active.actionType !== 'chat') this.#bodyEnds.set(record.agentId, { goalRevision: record.goalRevision, position: endedAt,
			at: this.#clock.at(observation) ?? this.#clock.now() });
		this.#plans.ended(record.agentId, payload, this.#observations.get(record.agentId)?.eventSequence);
		this.#retainReceipt(record, active, { ...result, source: 'server_action_result' });
		// The receipt's cell is in the world and dimension the action was dispatched in, even if the body has moved since.
		const latest = this.#observations.get(record.agentId)?.observation;
		const moved = latest !== undefined && (active.worldId != null && latest.world?.worldId !== active.worldId || active.dimension != null && latest.world?.dimension !== active.dimension);
		// Game ticks are per world: after a move, the latest sample's tick is not a clock of the dispatch world, so it is dropped.
		const dispatched = latest === undefined ? undefined : { ...latest, ...(moved ? { worldTick: undefined } : {}), world: { ...(moved ? (({ gameTime, ...world }) => world)(latest.world ?? {}) : latest.world), ...(active.worldId == null ? {} : { worldId: active.worldId }), ...(active.dimension == null ? {} : { dimension: active.dimension }) } };
		// A source the agent broke or mined is gone (air is never a sampled row, so no later sample withdraws it).
		const resourceMemory = this.#resources.get(record.agentId);
		if (resourceMemory !== undefined && dispatched !== undefined && (active.worldId == null || resourceMemory.worldId === active.worldId)) {
			forgetResourceResult(resourceMemory, dispatched, { actionType: active.actionType, arguments: active.arguments, state, reasonCode, message: payload.message ?? null });
		}
		this.#occupancy.recordResourceResult?.(record.agentId, dispatched, { actionType: active.actionType, arguments: active.arguments, state, reasonCode, message: payload.message ?? null, observedAtEpochMs: payload.observedAtEpochMs ?? null });
		this.#placedWorkstations.onActionResult(record.agentId, { actionType: active.actionType, arguments: active.arguments, state, observedAtEpochMs: payload.observedAtEpochMs, actionObservation: payload.actionObservation }, dispatched);
		this.#dugStairs.onActionResult(record.agentId, { actionType: active.actionType, arguments: active.arguments, from: active.from ?? null, to: endedAt ?? observationPosition(latest),
			at: this.#clock.at({ observedAtEpochMs: payload.observedAtEpochMs, world: observation?.world }) ?? this.#clock.now() }, dispatched);
		// The same own receipt reaches every store that remembers the cell, so none keeps a station the agent broke.
		this.#recovery.recordResult?.(record.agentId, dispatched, { actionType: active.actionType, arguments: active.arguments, state, reasonCode, observedAtEpochMs: payload.observedAtEpochMs });
		if (this.#notebook !== null && active.worldId != null) {
			try {
				Promise.resolve(this.#notebook.recordReceipt(record.agentId, terminalReceipt(active, payload))).catch((error) => this.#trace('native_receipt_persistence_failed', { agentId: record.agentId, actionId: active.actionId, reasonCode: error?.code ?? 'MEMORY_WRITE_FAILED' }));
			} catch (error) { this.#trace('native_receipt_persistence_failed', { agentId: record.agentId, actionId: active.actionId, reasonCode: error?.code ?? 'MEMORY_WRITE_FAILED' }); }
		}
		this.#flushSpatial(record.agentId).catch((error) => this.#trace('native_spatial_memory_failed', { agentId: record.agentId, reasonCode: error?.code ?? 'MEMORY_WRITE_FAILED' }));
		this.#trace('native_tool_action_completed', { agentId: record.agentId, goalRevision: record.goalRevision, actionId: active.actionId, ...result, ...serverTimingTraceFields(payload) });
		if (!historical && active.actionType !== 'chat') {
			const latest = this.#observations.get(record.agentId);
			this.#postResultSamples.set(record.agentId, { result, goalRevision: record.goalRevision, endedAt: payload.observedAtEpochMs, published: false, wake: null, publication: null,
				eventSequence: latest?.goalRevision === record.goalRevision ? latest.eventSequence : 0 });
		}
		active.resolve(result);
		return true;
	}

	isActionResultStale(record, payload = {}) {
		const stale = this.#staleActions.get(record.agentId);
		return stale?.has(actionResultKey(payload.goalRevision, payload.actionId)) === true;
	}

	onCompletionResult(record, payload = {}) {
		const active = this.#completions.get(record.agentId);
		if (active === undefined || active.goalRevision !== record.goalRevision) return false;
		if (payload.traceId !== active.traceId || payload.goalFingerprint !== active.goalFingerprint) return false;
		this.#completions.delete(record.agentId);
		const facts = structuredClone(Array.isArray(payload.facts) ? payload.facts : []);
		const unmet = facts.filter((fact) => fact.satisfied === false);
		const awaitingConfirmation = payload.verified !== true && payload.reasonCode === 'PREDICATE_FAILED'
			&& unmet.length > 0 && unmet.every((fact) => fact.type === 'operator_confirmed');
		active.resolve({
			state: payload.verified === true ? 'COMPLETED' : awaitingConfirmation ? 'AWAITING_OPERATOR_CONFIRMATION' : 'ACTIVE',
			verified: payload.verified === true,
			reasonCode: String(payload.reasonCode ?? '').slice(0, 128),
			facts,
			...(awaitingConfirmation ? { message: `${facts.some(fact => fact.type !== 'operator_confirmed' && fact.satisfied === true) ? 'Minecraft verified the factual goal conditions. Only operator confirmation remains. ' : ''}${AWAITING_CONFIRMATION_MESSAGE}` } : {}),
		});
		return true;
	}

	#expireRespawn(agentId, active) {
		if (this.#pendingRespawns.get(agentId) !== active) return;
		this.#pendingRespawns.delete(agentId);
		clearTimeout(active.respawnTimer);
		const error = codedError('NATIVE_ACTION_CANCELLED', 'Respawn lifecycle ended without a matching result');
		error.failure = failureFacts({ code: error.code, changed: 'unknown', blockedBy: error.message });
		active.reject(error);
		void this.#journal('recordUnknown', agentId, active, { reasonCode: 'LIFECYCLE_ENDED_BEFORE_RESULT' })
			.catch(error => this.#trace('native_receipt_persistence_failed', { agentId, actionId: active.actionId, reasonCode: error?.code ?? 'MEMORY_WRITE_FAILED' }));
	}

	async dispose(agentId, reason = 'disposed', next = null) {
		const pending = this.#pendingRespawns.get(agentId);
		if (pending) this.#expireRespawn(agentId, pending);
		// A latch that never rejects, so disposeAll can wait for this run without handling its failure for the caller.
		let settle;
		const settled = new Promise((resolve) => { settle = resolve; });
		this.#disposals.add(settled);
		try { return await this.#disposeOnce(agentId, reason, next); }
		finally { this.#disposals.delete(settled); settle(); }
	}

	async #disposeOnce(agentId, reason, next) {
		this.#plans.forget(agentId);
		this.#jobs.dispose(agentId);
		this.#orders.disposing(agentId, [this.#stepRuns.get(agentId), this.#steps.get(agentId)], reason, FORGET_REASONS.test(String(reason)));
		this.#obtainPlaced.get(agentId)?.approaches.splice(0);
		this.#executionEpochs.set(agentId, this.#executionEpoch(agentId) + 1);
		const spatialWrites = this.#spatialWrites.get(agentId) ?? 0;
		this.#habits.onDispose(agentId, reason);
		// Terminal handles from the previous body cannot authorize work after death or respawn.
		if (['goal_dead', 'goal_respawn', 'dead_registration_replaced'].includes(reason)) {
			this.#receipts.delete(agentId);
			this.#failedRequests.delete(agentId);
			if (netherKitEnabled()) this.#ironTopUps.delete(agentId);
		}
		// A disposed body tool may still be unwinding an observation or metadata
		// read. Remove its interruption slot now so a newer lifecycle can own it;
		// the old call's finally block is identity-checked and cannot clear the new one.
		this.#blockingToolRuns.delete(agentId);
		this.#steps.delete(agentId);
		this.#stepRuns.delete(agentId);
		this.#oreLeads.delete(agentId);
		this.#armedDangerInterrupts.delete(agentId);
		this.#takeovers.delete(agentId);
		this.#sequenceFinishReservations.delete(agentId);
		const chain = this.#legChains.get(agentId);
		chain?.release?.();
		this.#legChains.delete(agentId);
		this.#pendingLegChains.delete(agentId);
		this.#sweeps.delete(agentId);
		// Physical authority is released before waiting on persistence below.
		if (FORGET_REASONS.test(String(reason))) {
			this.#reflexes.clear(agentId);
			this.#recovery.forget(agentId);
			this.#placedWorkstations.clear(agentId);
			this.#lastSweeps.delete(agentId);
			this.#missedPlaces.delete(agentId);
			this.#leftPools.delete(agentId);
			this.#resources.delete(agentId);
			this.#dugStairs.clear(agentId);
			this.#lastLive.delete(agentId);
			this.#receipts.delete(agentId);
			this.#repeatedFailures.forget(agentId);
			this.#bodyEnds.delete(agentId);
			this.#deliveredFailures.delete(agentId);
			this.#failedRequests.delete(agentId);
			this.#publicationStreaks.delete(agentId);
		}
		this.#reservedFailures.delete(agentId);
		this.#failureSteers.delete(agentId);
		this.#observations.delete(agentId);
		this.#inspectedTargets.delete(agentId);
		this.#postResultSamples.delete(agentId);
		const active = this.#actions.get(agentId);
		const communication = this.#communications.get(agentId);
		const completion = this.#completions.get(agentId);
		if (completion !== undefined) {
			this.#completions.delete(agentId);
			completion.reject(codedError('NATIVE_COMPLETION_CANCELLED', `Native completion cancelled: ${String(reason).slice(0, 128)}`));
		}
		for (const running of [active, communication]) {
			if (running === undefined) continue;
			const actionMap = running.actionType === 'chat' ? this.#communications : this.#actions;
			actionMap.delete(agentId);
			this.#rememberStaleAction(agentId, running);
			if (reason === 'goal_respawn' && running.actionType === 'respawn' && running.dispatched
				&& running.goalRevision === next?.goalRevision) {
				// Release all authority now. The remaining promise is neither a running action nor a reusable receipt.
				running.respawnDelivery = true;
				this.#bodyDispatches.delete(running.actionId);
				this.#pendingRespawns.set(agentId, running);
				running.respawnTimer = setTimeout(() => this.#expireRespawn(agentId, running), RESPAWN_RECEIPT_GRACE_MS);
				continue;
			}
			running.reject(codedError('NATIVE_ACTION_CANCELLED', `Native action cancelled: ${String(reason).slice(0, 128)}`));
			if (running.dispatched && !running.cancelling) {
				try { await this.#bridge.send('action_cancel', agentId, { goalRevision: running.goalRevision, actionId: running.actionId }); }
				catch {}
			}
			try { await (running.dispatched ? this.#journal('recordUnknown', agentId, running, { reasonCode: 'LIFECYCLE_ENDED_BEFORE_RESULT' }) : this.#journalUnsent(agentId, running, 'CANCELLED_BEFORE_DISPATCH')); }
			catch (error) { this.#trace('native_receipt_persistence_failed', { agentId, actionId: running.actionId, reasonCode: error?.code ?? 'MEMORY_WRITE_FAILED' }); }
		}
		try { await this.#flushSpatial(agentId); }
		catch (error) { this.#trace('native_spatial_memory_failed', { agentId, reasonCode: error?.code ?? 'MEMORY_WRITE_FAILED' }); }
		// A replacement body (e.g. after server_replaced) may already have observed while this disposal awaited
		// persistence; that spatial state now belongs to it and must not be forgotten with the retiring one.
		if (FORGET_REASONS.test(String(reason)) && (this.#spatialWrites.get(agentId) ?? 0) === spatialWrites) {
			this.#portalSearches.delete(agentId);
			this.#habits.forget(agentId);
			this.#ironTopUps.delete(agentId);
			this.#occupancy.clear(agentId);
			this.#memoryReady.delete(agentId);
			this.#pendingSpatial.delete(agentId);
		}
		return active !== undefined || completion !== undefined;
	}

	#executionEpoch(agentId) { return this.#executionEpochs.get(agentId) ?? 0; }

	#rememberStaleAction(agentId, active) {
		let stale = this.#staleActions.get(agentId);
		if (stale === undefined) {
			stale = new Set();
			this.#staleActions.set(agentId, stale);
		}
		stale.add(actionResultKey(active.goalRevision, active.actionId));
		while (stale.size > 32) stale.delete(stale.values().next().value);
	}

	async disposeAll(reason = 'coordinator_stopped') {
		const agentIds = new Set([
			...this.#observations.keys(),
			...this.#actions.keys(),
			...this.#pendingRespawns.keys(),
			...this.#communications.keys(),
			...this.#completions.keys(),
			...this.#sweeps.keys(),
			...this.#sequenceFinishReservations.keys(),
			...this.#lastLive.keys(),
		]);
		await Promise.allSettled([...agentIds].map((agentId) => this.dispose(agentId, reason)));
		// A dispose started earlier without a waiter (a lease expiry) has already cleared the maps above but may still be
		// writing spatial memory; shutdown must not report done while it writes.
		await Promise.allSettled([...this.#disposals]);
		if (FORGET_REASONS.test(String(reason))) this.#recovery.clear();
	}

	async #finish(request, record, lifecycleGeneration, sequenceFinishToken = null) {
		const finishReservation = this.#sequenceFinishReservations.get(record.agentId);
		if (finishReservation !== undefined && finishReservation !== sequenceFinishToken) throw codedError('NATIVE_COMPLETION_IN_PROGRESS', 'A finishing native sequence owns the player');
		if (this.#actions.has(record.agentId)) throw codedError('NATIVE_ACTION_IN_PROGRESS', 'The Minecraft body is already executing an action');
		if (this.#completions.has(record.agentId)) throw codedError('NATIVE_COMPLETION_IN_PROGRESS', 'Goal completion verification is already running');
		const goalFingerprint = record.currentGoalSpec?.fingerprint;
		if (typeof goalFingerprint !== 'string' || !/^[0-9a-f]{64}$/.test(goalFingerprint)) {
			throw codedError('GOAL_SPEC_REQUIRED', 'Minecraft has not supplied an immutable goal specification');
		}
		const ordinal = ++this.#sequence;
		const traceId = validateTraceId(`native-complete-${this.#sessionId}-${ordinal}-${safeSegment(record.agentId).slice(0, 32)}-${record.goalRevision}`);
		const profile = {
			provider: record.provider,
			model: record.model,
			reasoningEffort: record.reasoningEffort,
			serviceTier: record.serviceTier ?? defaultServiceTier(record.provider),
		};
		let resolveCompletion;
		let rejectCompletion;
		const completion = new Promise((resolve, reject) => { resolveCompletion = resolve; rejectCompletion = reject; });
		const pending = {
			goalRevision: record.goalRevision,
			traceId,
			goalFingerprint,
			resolve: resolveCompletion,
			reject: rejectCompletion,
		};
		this.#completions.set(record.agentId, pending);
		const failPublication = (error) => {
			if (this.#completions.get(record.agentId) === pending) this.#completions.delete(record.agentId);
			rejectCompletion(error);
		};
		try {
			Promise.resolve(this.#bridge.send('goal_completed', record.agentId, {
				goalRevision: record.goalRevision,
				goalFingerprint,
				traceId,
				profile,
			})).catch(failPublication);
		} catch (error) {
			failPublication(error);
		}
		const result = await completion;
		if (result.verified) await this.#onFinish({ record, request, result, lifecycleGeneration });
		return result;
	}
}

function validateRecord(record) {
	if (record === null || typeof record !== 'object') throw new TypeError('record must be an object');
	for (const field of ['agentId', 'provider', 'model', 'reasoningEffort']) {
		if (typeof record[field] !== 'string' || record[field].length === 0) throw new TypeError(`record.${field} must be nonblank`);
	}
	if (!Number.isSafeInteger(record.goalRevision) || record.goalRevision < 0) throw new TypeError('record.goalRevision must be a nonnegative safe integer');
}

function validateRequest(request, record) {
	if (request === null || typeof request !== 'object') throw new TypeError('native tool request must be an object');
	if (request.agentId !== record.agentId || request.goalRevision !== record.goalRevision) throw codedError('STALE_NATIVE_TOOL', 'Native tool request does not match the active agent goal');
	if (typeof request.turnId !== 'string' || request.turnId.length === 0) throw new TypeError('native tool turnId must be nonblank');
	if (typeof request.callId !== 'string' || request.callId.length === 0) throw new TypeError('native tool callId must be nonblank');
	if (request.tool === null || typeof request.tool !== 'object') throw new TypeError('native tool must be normalized');
}

function hasAuthoritativeActionObservation(observation) {
	return observation !== null && typeof observation === 'object'
		&& (observation.inventory !== undefined || observation.death != null);
}

function resolveDecorateSource(observation, cached, live) {
	if (isSparseDeathObservation(observation) && hasDurableObservationFacts(cached ?? {})) return cached;
	if (isSparseDeathObservation(observation) && hasDurableObservationFacts(live ?? {})) {
		return mergeDeathObservation(observation, { observation: live });
	}
	if (hasDurableObservationFacts(observation)) return observation;
	return cached ?? live ?? observation;
}

function isSparseDeathObservation(observation) {
	return observation?.death != null
		&& observation.inventory === undefined
		&& observation.player === undefined
		&& observation.world === undefined;
}

function mergeDeathObservation(observation, lastLive) {
	if (observation?.death == null || lastLive == null) return observation;
	const live = lastLive.observation ?? lastLive;
	if (live === null || typeof live !== 'object') return observation;
	return {
		...live,
		...observation,
		ready: false,
		status: 'PLAYER_DEAD',
		player: {
			...(typeof live.player === 'object' && live.player !== null ? live.player : {}),
			...(typeof observation.player === 'object' && observation.player !== null ? observation.player : {}),
			dead: true,
			health: 0,
			x: observation.death.x,
			y: observation.death.y,
			z: observation.death.z,
		},
		inventory: observation.inventory ?? { items: [] },
		lastLiveInventory: live.inventory ?? null,
		continuity: { sameGoal: true, phase: 'dead', rememberedSections: ['position', 'velocity', 'view', 'blocks', 'landmarks', 'entities', 'nearbyContainers', 'interaction', 'world'].filter((section) => live[section] !== undefined && observation[section] === undefined) },
		death: observation.death,
	};
}

function safeSegment(value) { return String(value).replace(/[^A-Za-z0-9._:-]/g, '_') || 'item'; }
function nativeMemoryProvenance(request, record) { return { provider: record.provider, model: record.model, reasoningEffort: record.reasoningEffort, serviceTier: record.serviceTier ?? defaultServiceTier(record.provider), goalRevision: record.goalRevision, turnId: request.turnId, callId: request.callId }; }
function actionResultKey(goalRevision, actionId) { return `${goalRevision}:${String(actionId ?? '')}`; }
function withSuccessorId(issued, result) {
	return result !== null && typeof result === 'object' && typeof result.actionId !== 'string' && typeof issued.actionId === 'string' && TERMINAL_ACTION_STATES.has(result.state)
		? { actionId: issued.actionId, ...result } : result;
}
function replacementReceipt(previous, actionId) {
	return { actionId, state: previous.state, reasonCode: previous.reasonCode };
}
function codedError(code, message) { return Object.assign(new Error(message), { code }); }

async function withDeadline(promise, timeoutMs, code, message) {
	let timer;
	try {
		return await Promise.race([promise, new Promise((_, reject) => { timer = setTimeout(() => reject(codedError(code, message)), timeoutMs); timer.unref?.(); })]);
	} finally {
		clearTimeout(timer);
	}
}

// What is held, as item counts: two samples with the same key hold the same items (slots and wear aside). Null without
// a readable inventory.
function inventoryKey(observation) {
	const items = observation?.inventory?.items;
	if (!Array.isArray(items)) return null;
	const counts = new Map();
	for (const item of items) if (typeof item?.itemId === 'string' && item.count > 0) counts.set(item.itemId, (counts.get(item.itemId) ?? 0) + item.count);
	return [...counts].sort(([a], [b]) => (a < b ? -1 : a > b ? 1 : 0)).map(([id, n]) => `${id}*${n}`).join(',');
}
