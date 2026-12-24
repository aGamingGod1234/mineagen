import { sampleRetreat, retreatInterruption } from '../retreat-recovery.mjs';
import { observationWorldId } from '../explore-frontier.mjs';
import { getSwitch } from '../switches.mjs';
import { usesItem, flightKeys, pickUpThrownEye, eyePickupLine, EYE_PICKUP_MS } from '../eye-pickup.mjs';
import { eyesHeld } from '../find-eyes.mjs';
import { bucketHotbarMove } from '../end-readiness.mjs';
import { normalizeMinecraftToolCall } from '../native-minecraft-tools.mjs';
import { missingNetherEquipment, netherKitEnabled } from '../kit-habit.mjs';
import { nightFor, restsFirst } from '../night-cover.mjs';
import { crossingEnabled, leavingPortal } from '../portal-readiness.mjs';
import { completeInventory } from '../order-evidence.mjs';
import { crossingPlan, doorOn, foodPoints, NETHER_FOOD_POINTS, netherFoodNeed } from '../skill-fits.mjs';
import { anyMeatOn, huntFirst } from '../meal-rule.mjs';
import { eyeTarget } from '../eye-plan.mjs';
import { haulChestOn } from '../haul-facts.mjs';
import { BED_MS, bedByPortalOn, bedNote, bedStep, runBed } from '../end-bed.mjs';
import { HAUL_MS, haulNote, haulStep, runHaul, shortHunt } from '../haul-chest.mjs';

/**
 * Habits: the steps System 1 adds before the model's order runs, as a player checks the kit before a portal or rests
 * after a night respawn. They used to sit inside the tool runtime's dispatch; the runtime now asks beforeOrder at three
 * points and maps what it returns onto the result fields the model already sees (stockedFirst, restedFirst, eyePickup).
 *
 * beforeOrder(stage, request, record):
 * - 'order': the model's call as it arrives. End bucket move, or by the End portal the bed, or in the Nether the haul chest, then the Nether kit check, then the portal or descent
 *   stock turn, then the eye-throw watch. Returns { request, turned, eyeThrow } synchronously when no habit has
 *   to move the body (no extra tick: one once let a disposed lifecycle's successor slip past its fence), else a promise of it.
 * - 'after': a call whose `after` predecessor succeeded. Kit check and stock turns only.
 * - 'dispatch': at body dispatch, after the step, inspectAfter and reflex wrappers are unwrapped. Rest-first after a
 *   night respawn. Returns null synchronously when it cannot apply, else a promise of null or
 *   { goOn, note, result? }. Each habit that acts traces itself.
 *
 * The body port is the runtime's: latest sample entry, who holds the body, the lifecycle epoch, and the calls a habit
 * makes (observe, inspect, executeAction, withBlockingToolRun, searchBody, knownSources, trace).
 */

// stock.portalGate: walks into the portal turned into the stock's obtain, per life in a world.
const PORTAL_STOCK_TURNS = 2;
const PORTAL_STOCK_MS = 360_000;
const NETHER_KIT_ATTEMPTS = 2;
const NETHER_KIT_OBTAIN_MS = 360_000;
const EYE_PICKUP_AFTER = new Set(['SUCCEEDED', 'FAILED', 'TIMED_OUT', 'INTERRUPTED']);
// #prepareNetherKit's answer for a portal walk whose kit check passed (or let a shortage go after its tries): the walk goes
// on, and stock.portalGate does not turn it again for food (#336: the kit passed at 128 points, then the stock gate sent
// the bot out for 256).
const KEEP_WALK = Symbol('ready crossing');
const KIT_READY = Object.freeze({ kitReady: true });
// The kit check let the walk go after its food hunts failed, still short: the walk goes on, but the portal stock gate
// still checks food (a later animal in view re-arms it), unlike a met check.
const KIT_RELEASED_SHORT = Object.freeze({ kitReady: false, released: true });
// stock.descentGate: calls that leave the surface for the mine turned into the food stock's obtain, per life in a world.
// Its own count, so a life can see up to 2 turns here and 2 more at a surface portal.
const DESCENT_STOCK_TURNS = 2;
// Below this a dig_to or a walk is going down a mine (skill-fits.mjs MINE_Y is 50 for "below ground").
const DESCENT_Y = 48;
// Obtains that mine underground: the kit's iron, the frame's obsidian and lava, diamonds.
const DESCENT_ITEMS = /^(?:minecraft:)?(?:obsidian|crying_obsidian|lava_bucket|raw_iron|iron_ingot|iron_pickaxe|diamond|diamond_pickaxe)$/;
const DESCENT_FINDS = /^(?:minecraft:)?(?:lava|obsidian|[a-z_]*_ore)$/;
/** A night's wait in a hole: about 575 s from dusk to dawn at 20 ticks a second. */
const REST_FIRST_MS = 600_000;
// end.bucketHotbar: body calls that may wait for the End bucket move first, the inventory actions that never do, and
// the most moves that do not succeed per goal before it stops trying.
const END_BUCKET_KINDS = new Set(['gather', 'find', 'obtain', 'lookAround']);
const INVENTORY_ACTIONS = new Set(['select_tool', 'select_item', 'equip_item', 'drop_item', 'menu_click', 'chat', 'craft', 'furnace_transaction', 'use_item']);
const END_BUCKET_TRIES = 3;
// plan.haulChest: chest visits in a row that got nowhere, and orders turned into making a chest, per life in a world.
const HAUL_TRIES = 3;
const HAUL_CHEST_TURNS = 2;
const HAUL_CHEST_MS = 120_000;
// end.bedByPortal: tries at a bed beside the End portal per life in a world.
const END_BED_TRIES = 2;
// Stands in that room looked over for a place; each costs a few block pages.
const END_BED_LOOKS = 8;
const TRAVEL_ACTIONS = new Set(['navigate_to', 'move_to', 'travel_to']);
const BODY_PORTS = ['latest', 'acting', 'blocking', 'reflexFiring', 'epoch', 'observe', 'inspect', 'executeAction', 'withBlockingToolRun', 'searchBody', 'chestBody', 'knownSources', 'trace'];

function nearPortal(p, target) {
	return [target.x, target.z].every(Number.isFinite) && Math.abs(p.x - target.x) <= 3 && Math.abs(p.z - target.z) <= 3
		&& (!Number.isFinite(target.y) || !Number.isFinite(p.y) || Math.abs(p.y - target.y) <= 4);
}

// Keep the requested landing when both ends of a single walk stay on the same side
// of every nearby portal. Portal memory never supplies a destination or proves readiness.
function sameSideApproach(tool, o, portals, environment) {
	if (!crossingEnabled(environment)) return false;
	const target = tool.arguments;
	if (tool.actionType !== 'travel_to' || !Number.isFinite(target?.y) || (target.dimension && target.dimension !== 'minecraft:overworld')
		|| o?.ready !== true || o.world?.dimension !== 'minecraft:overworld' || ![o.position?.x, o.position?.z].every(Number.isFinite)
		|| o.continuity?.rememberedSections?.some(key => ['position', 'world', 'blocks', 'landmarks', 'sighted'].includes(key))) return false;
	const nearby = portals.filter(p => nearPortal(p, target));
	return nearby.length > 0 && nearby.every(p => {
		if (p.stale || p.remembered || p.visible === false || (p.dimension && p.dimension !== o.world.dimension)) return false;
		// A point of interest can repeat the same observed block without its axis.
		if (p.what) return nearby.some(b => !b.what && b.blockId === 'minecraft:nether_portal' && b.x === p.x && b.y === p.y && b.z === p.z);
		let axis = p.axis ?? p.state?.axis;
		// Spatial memory stores the observed block properties as sorted JSON.
		if (!axis && p.blockState) {
			try { axis = JSON.parse(p.blockState)?.axis; } catch { return false; }
		}
		if ((axis !== 'x' && axis !== 'z') || ![p.x, p.y, p.z].every(Number.isSafeInteger)) return false;
		const side = axis === 'x' ? 'z' : 'x';
		const direction = Math.sign(Math.floor(target[side]) - p[side]);
		return direction !== 0 && direction === Math.sign(Math.floor(o.position[side]) - p[side]);
	});
}

function codedError(code, message) { return Object.assign(new Error(message), { code }); }

export class Habits {
	#body;
	#environment;
	#portalStock;
	#descentStock;
	#haulMemory;
	#haulTries = new Map();
	#portalStockTurns = new Map();
	#netherKitAttempts = new Map();
	#endBucketTries = new Map();
	#descentStockTurns = new Map();
	/** Agents that respawned and have not rested or seen day since (night-cover.mjs restsFirst). */
	#nightRespawns = new Set();
	#retreats = new Map();

	#bedMemory;
	#bedTries = new Map();

	constructor({ body, environment = process.env, portalStock = null, descentStock = null, haulMemory = null, bedMemory = null }) {
		for (const port of BODY_PORTS) if (typeof body?.[port] !== 'function') throw new TypeError(`habits body.${port} must be a function`);
		this.#body = body;
		this.#environment = environment;
		this.#portalStock = typeof portalStock === 'function' ? portalStock : null;
		this.#descentStock = typeof descentStock === 'function' ? descentStock : null;
		this.#bedMemory = typeof bedMemory === 'function' ? bedMemory : null;
		this.#haulMemory = typeof haulMemory?.view === 'function' && typeof haulMemory.note === 'function' ? haulMemory : null;
	}

	beforeOrder(stage, request, record) {
		if (stage === 'dispatch') {
			if (!this.#nightRespawns.has(record.agentId) || request.tool.after !== undefined) return null;
			return this.#restFirst(request, record);
		}
		if (stage !== 'order' && stage !== 'after') throw new TypeError(`unknown habit stage ${stage}`);
		const bucketFirst = stage === 'order' ? this.#endBucketFirst(request, record) : null;
		if (bucketFirst !== null) return this.#orderAfterMove(stage, request, record, bucketFirst);
		const bed = stage === 'order' ? this.#endBedFirst(request, record) : null;
		if (bed !== null) return bed;
		const haul = stage === 'order' ? this.#haulFirst(request, record) : null;
		if (haul !== null) return haul;
		const checkingKit = this.#netherKitGate(record, request);
		if (checkingKit !== null) return checkingKit.then(netherKit => this.#settleOrder(stage, request, record, netherKit));
		return this.#settleOrder(stage, request, record, null);
	}

	/** The eye pickup after an order that beforeOrder watched (its eyeThrow); returns the result, with eyePickup when it ran. */
	afterOrder(request, record, result, eyeThrow) {
		return eyeThrow === null ? result : this.#eyePickupAfter(request, record, result, eyeThrow);
	}

	/** A sample: a death or the Nether ends the kit check's tries for this life. */
	onSample(agentId, { dead, nether, observation, goalRevision, retreatHealth }) {
		if (dead) this.#retreats.delete(agentId);
		else if (observation && this.#body.now) {
			const next = sampleRetreat(this.#retreats.get(agentId), observation, goalRevision, this.#body.now(), retreatHealth);
			if (next) this.#retreats.set(agentId, next);
			else this.#retreats.delete(agentId);
		}
		if (dead || nether) this.#netherKitAttempts.delete(agentId);
	}

	/** Before a new order can make the mod yield its ongoing sprint, cover or meal. */
	protectRetreat(request, record) {
		const { agentId, goalRevision } = record;
		const episode = this.#retreats.get(agentId);
		if (!episode || episode.goalRevision !== goalRevision || !this.#body.instincts?.(agentId)) return null;
		const latest = this.#body.latest(agentId);
		if (latest?.goalRevision !== goalRevision) return null;
		const result = retreatInterruption(episode, latest.observation, request.tool, this.#body.now());
		if (result) this.#body.trace('native_retreat_recovery', { agentId, goalRevision, pressured: episode.pressured, kind: request.tool.kind });
		return result;
	}

	/** The runtime disposed the agent's lifecycle for reason. */
	onDispose(agentId, reason) {
		// Other disposals (a conversation wake, a failed turn) keep the flag: the body is still the fresh one.
		if (reason === 'goal_respawn') this.#nightRespawns.add(agentId);
		else if (reason === 'agent_removed') this.#nightRespawns.delete(agentId);
		if (['goal_dead', 'goal_respawn', 'dead_registration_replaced', 'agent_removed'].includes(reason)) this.forget(agentId);
	}

	/** The agent's body and its spatial memory are forgotten. */
	forget(agentId) {
		this.#retreats.delete(agentId);
		this.#netherKitAttempts.delete(agentId);
	}

	async #orderAfterMove(stage, request, record, bucketFirst) {
		await bucketFirst;
		const checkingKit = this.#netherKitGate(record, request);
		const netherKit = checkingKit === null ? null : await checkingKit;
		return this.#settleOrder(stage, request, record, netherKit);
	}

	#settleOrder(stage, request, record, netherKit) {
		// A crossing or a step out of the portal must not become a second supply trip at the stock or descent gate.
		if (netherKit === KEEP_WALK) return { request, turned: null, eyeThrow: null };
		const kitReady = netherKit === KIT_READY;
		const gated = stage === 'after' || request.tool.after === undefined;
		const turned = gated ? (kitReady || netherKit === KIT_RELEASED_SHORT ? null : netherKit) ?? this.#portalStockGate(record, request, { kitReady }) ?? this.#descentStockGate(record, request) : null;
		const next = turned === null ? request : turned.request;
		const eyeThrow = stage === 'order' && turned === null ? this.#eyeThrowBefore(next, record) : null;
		return { request: next, turned, eyeThrow };
	}

	/** What an eye throw by the model's own act or sequence starts from (eyes held, flight receipts seen). */
	#eyeThrowBefore(request, record) {
		if (!usesItem(request.tool)) return null;
		const latest = this.#body.latest(record.agentId);
		const o = latest?.goalRevision === record.goalRevision ? latest.observation : null;
		const eyesBefore = o ? eyesHeld(o) : 0;
		return eyesBefore > 0 ? { eyesBefore, flightsBefore: flightKeys(o) } : null;
	}

	/**
	 * After the model's own eye throw (find recovers its own), watch the eye and pick it up where it drops,
	 * inside a blocking run so danger stops it, capped at EYE_PICKUP_MS. The result gains eyePickup and a message line.
	 */
	async #eyePickupAfter(request, record, result, { eyesBefore, flightsBefore }) {
		// A sequence can throw and then fail or time out on a later step: the eye is gone all the same. pickUpThrownEye
		// itself proves the throw (fewer eyes held and a flight seen), so only a cancelled call or a busy body skips it.
		if (result === null || typeof result !== 'object' || Array.isArray(result) || !EYE_PICKUP_AFTER.has(result.state)) return result;
		if (this.#body.acting(record.agentId) || this.#body.blocking(record.agentId) || this.#body.reflexFiring(record.agentId)) return result;
		const epoch = this.#body.epoch(record.agentId);
		let summary;
		try {
			try { request.extendLease?.(EYE_PICKUP_MS + 5_000); } catch { /* the lease is the planner's */ }
			summary = await this.#body.withBlockingToolRun(record, (run) => pickUpThrownEye(this.#body.searchBody(request, record, epoch, run, 'eyePickup'), { eyesBefore, flightsBefore }));
		} catch (error) {
			if (this.#body.epoch(record.agentId) !== epoch) throw error;
			summary = { outcome: 'stopped', stoppedBy: error?.code ?? 'error', seconds: null, eyesHeld: null };
		}
		if (summary === null) return result;
		this.#body.trace('native_eye_pickup', { agentId: record.agentId, goalRevision: record.goalRevision, ...summary });
		return { ...result, eyePickup: summary, message: `${result.message ?? 'used'}; ${eyePickupLine(summary)}` };
	}

	/**
	 * end.bucketHotbar: in the End, a body command from an idle body first moves a water bucket stored in slots 9-35 to
	 * the hotbar, where the fall catch (default-end-fall) and the enderman pour can use it, as a player keeps it there.
	 * It runs on the latest sample, so End entry, the return after a death and pickups are all covered by the next
	 * command; a move that does not succeed is tried at most END_BUCKET_TRIES times per goal.
	 */
	#endBucketFirst(request, record) {
		if (request.tool.after !== undefined || !getSwitch('end.bucketHotbar').value) return null;
		const tool = request.tool;
		const actions = tool.kind === 'sequence' ? tool.actions ?? [] : ['action', 'start_action'].includes(tool.kind) ? [tool] : END_BUCKET_KINDS.has(tool.kind) ? [] : null;
		if (actions === null || actions.some(action => INVENTORY_ACTIONS.has(action?.actionType))) return null;
		if (this.#body.acting(record.agentId) || this.#body.reflexFiring(record.agentId)) return null;
		const latest = this.#body.latest(record.agentId);
		const o = latest?.goalRevision === record.goalRevision ? latest.observation : null;
		// The player's own inventory menu (container 0) is always reported while no screen is open; any other menu is a screen.
		const screen = o?.interaction?.menu;
		const screenOpen = screen != null && (screen.containerId !== 0 || (screen.type ?? screen.menuId) !== 'minecraft:inventory');
		if (o?.ready !== true || o.world?.dimension !== 'minecraft:the_end' || o.player?.dead === true || o.death != null || screenOpen) return null;
		const move = bucketHotbarMove(o);
		if (move === null) return null;
		const tries = this.#endBucketTries.get(record.agentId);
		const used = tries?.goalRevision === record.goalRevision ? tries.count : 0;
		if (used >= END_BUCKET_TRIES) return null;
		return this.#endBucketMove(request, record, move, used);
	}

	async #endBucketMove(request, record, move, used) {
		// A number-key swap in the inventory screen, not select_tool: the held item stays the one the command expects (a
		// bucket selected under a model's use:true pours it, as one 26 Nov End game did on its column top).
		const epoch = this.#body.epoch(record.agentId);
		let result;
		try {
			const { menu } = await this.#body.inspect({ kind: 'inspect', section: 'menu', offset: move.sourceSlot, limit: 1 }, record, { withSearch: false });
			if (this.#body.epoch(record.agentId) !== epoch) throw codedError('STALE_NATIVE_TOOL', 'End bucket move outlived its lifecycle');
			const menuId = menu?.menuId ?? menu?.type;
			if (menuId !== 'minecraft:inventory' || menu.cursor?.count > 0) result = { state: 'FAILED', reasonCode: 'MENU_NOT_INVENTORY' };
			else {
				const next = normalizeMinecraftToolCall('act', { actionType: 'menu_click', arguments: {
					menuId, containerId: menu.containerId, stateId: menu.stateId, slot: move.sourceSlot, button: move.hotbarSlot, clickType: 'SWAP',
					expectedItemId: move.expectedItemId, expectedCount: 1,
				} });
				result = await this.#body.executeAction({ ...request, callId: `${request.callId}-end-bucket` }, record, next, null, true, null, { issuer: 'guard' });
			}
		} catch (error) {
			if (error?.code === 'STALE_NATIVE_TOOL') throw error;
			result = { state: 'FAILED', reasonCode: error?.code ?? 'ERROR' };
		}
		const ok = result?.state === 'SUCCEEDED';
		this.#endBucketTries.set(record.agentId, { goalRevision: record.goalRevision, count: ok ? 0 : used + 1 });
		this.#body.trace('native_end_bucket_hotbar', { agentId: record.agentId, goalRevision: record.goalRevision, sourceSlot: move.sourceSlot,
			hotbarSlot: move.hotbarSlot, state: result?.state ?? null, reasonCode: result?.reasonCode ?? null });
	}

	/**
	 * plan.haulChest: before a pearl hunt the body puts rods, powder, pearls and eyes in a chest and hunts for a few pearls;
	 * once bag and chest hold the set, the next order given beside the chest takes them out first. A hunt with no chest near
	 * or held becomes the making of one where the wood is at hand. Null synchronously when nothing is to be done.
	 */
	#haulFirst(request, record) {
		if (this.#haulMemory === null || !haulChestOn(this.#environment)) return null;
		if (this.#body.acting(record.agentId) || this.#body.blocking(record.agentId) || this.#body.reflexFiring(record.agentId)) return null;
		const latest = this.#body.latest(record.agentId);
		const o = latest?.goalRevision === record.goalRevision ? latest.observation : null;
		const view = o ? this.#haulMemory.view(record) : null;
		if (!view) return null;
		const plan = haulStep(request.tool, o, { hauls: view.hauls, target: eyeTarget(this.#environment) }, this.#environment);
		if (plan === null) return null;
		const life = `${record.agentId}|${view.worldId}|${view.deaths}`;
		const tries = this.#haulTries.get(life) ?? { failed: 0, chests: 0 };
		this.#haulTries.set(life, tries);
		const goOn = (tool, haul = null) => ({ request: tool === request.tool ? request : { ...request, tool }, turned: null, eyeThrow: null, ...(haul === null ? {} : { haul }) });
		if (plan.step === 'chest') {
			if (tries.chests >= HAUL_CHEST_TURNS) return null;
			tries.chests += 1;
			const obtain = normalizeMinecraftToolCall('do_step', { verb: 'obtain', target: { item: 'chest', count: 1 }, why: 'a chest for the rods before the pearl hunt' });
			this.#body.trace('native_haul_chest_turned', { agentId: record.agentId, goalRevision: record.goalRevision, turn: tries.chests });
			try { request.extendLease?.(HAUL_CHEST_MS); } catch { /* the lease is the planner's */ }
			return Promise.resolve({ request, eyeThrow: null, turned: { request: { ...request, tool: { ...obtain, arguments: { ...obtain.arguments, timeoutMs: HAUL_CHEST_MS } } },
				note: 'A chest first: the rods and pearls held go into it, so a death in the hunt does not lose them. Order the hunt again when this ends.' } });
		}
		if (plan.step === 'store' && !plan.put) return Promise.resolve(goOn(shortHunt(request.tool, o, plan.most)));
		if (tries.failed >= HAUL_TRIES) return null;
		return this.#haulRun(request, record, plan, tries, goOn);
	}

	/** end.bedByPortal: in the End portal's room with the eyes to open it, the bed goes down and is used before the order. Null synchronously when nothing is to be done. */
	#endBedFirst(request, record) {
		if (this.#bedMemory === null || !bedByPortalOn(this.#environment)) return null;
		if (this.#body.acting(record.agentId) || this.#body.blocking(record.agentId) || this.#body.reflexFiring(record.agentId)) return null;
		const latest = this.#body.latest(record.agentId);
		const view = latest?.goalRevision === record.goalRevision ? this.#bedMemory(record) : null;
		if (!view) return null;
		const plan = bedStep(request.tool, latest.observation, view, this.#environment);
		if (plan === null) return null;
		const life = `${record.agentId}|${view.worldId}|${view.deaths}`, tried = this.#bedTries.get(life) ?? { moves: 0, stands: new Set() };
		if (tried.moves >= END_BED_TRIES || tried.stands.size >= END_BED_LOOKS || tried.stands.has(plan.stand)) return null;
		this.#bedTries.set(life, tried);
		return this.#endBedRun(request, record, plan, tried);
	}

	async #endBedRun(request, record, plan, tried) {
		const epoch = this.#body.epoch(record.agentId);
		let done;
		try {
			try { request.extendLease?.(BED_MS); } catch { /* the lease is the planner's */ }
			done = await this.#body.withBlockingToolRun(record, run => runBed(plan, this.#body.chestBody(request, record, epoch, run, 'endBed')));
		} catch (error) {
			if (this.#body.epoch(record.agentId) !== epoch) throw error;
			done = { ok: false, at: null, why: error?.code ?? 'error' };
		}
		// A stand with no room for the bed costs no try: the next one may have it.
		if (done.moved === false) tried.stands.add(plan.stand); else tried.moves += 1;
		if (this.#body.epoch(record.agentId) !== epoch) throw codedError('STALE_NATIVE_TOOL', 'The bed by the End portal outlived its lifecycle');
		this.#body.trace('native_end_bed', { agentId: record.agentId, goalRevision: record.goalRevision, ok: done.ok, at: done.at, why: done.why });
		const note = bedNote(done);
		return { request, turned: null, eyeThrow: null, ...(note === null ? {} : { endBed: note }) };
	}

	async #haulRun(request, record, plan, tries, goOn) {
		const epoch = this.#body.epoch(record.agentId);
		let done;
		try {
			try { request.extendLease?.(HAUL_MS); } catch { /* the lease is the planner's */ }
			done = await this.#body.withBlockingToolRun(record, run => runHaul(plan, this.#body.chestBody(request, record, epoch, run, 'haul'), (row, gone) => this.#haulMemory.note(record, row, gone)));
		} catch (error) {
			if (this.#body.epoch(record.agentId) !== epoch) throw error;
			done = { ok: false, row: null, moved: null, why: error?.code ?? 'error' };
		}
		if (this.#body.epoch(record.agentId) !== epoch) throw codedError('STALE_NATIVE_TOOL', 'Haul chest visit outlived its lifecycle');
		tries.failed = done.ok ? 0 : tries.failed + 1;
		const { row, moved, why } = done;
		this.#body.trace('native_haul_chest', { agentId: record.agentId, goalRevision: record.goalRevision, step: plan.step, why, moved,
			chest: row === null ? null : { x: row.x, y: row.y, z: row.z, rods: row.rods, powder: row.powder, pearls: row.pearls, eyes: row.eyes } });
		const note = moved === null ? null : haulNote(plan.step, done);
		// Untouched pearls in the bag would count towards a short hunt, so the order is cut from what the bag holds now.
		const held = this.#body.latest(record.agentId)?.observation;
		return goOn(plan.step === 'store' && row !== null ? shortHunt(request.tool, held, plan.most) : request.tool, note);
	}

	#netherKitGate(record, request) {
		if (!netherKitEnabled(this.#environment) || request.tool.after !== undefined) return null;
		const latest = this.#body.latest(record.agentId);
		const o = latest?.goalRevision === record.goalRevision ? latest.observation : null;
		const dimension = o?.world?.dimension;
		if (dimension && dimension !== 'minecraft:overworld') return null;
		const tool = request.tool;
		const moves = (tool.kind === 'sequence' ? tool.actions : ['action', 'start_action', 'replace_action'].includes(tool.kind) ? [tool] : [])
			.filter(action => TRAVEL_ACTIONS.has(action.actionType));
		if (moves.length === 0) return null;
		const explicit = moves.find(action => action.arguments?.dimension === 'minecraft:the_nether');
		if (explicit) return this.#prepareNetherKit(record, request, explicit);
		if (!o) return null;
		const portals = this.#knownPortals(record, o);
		const crossing = moves.find(({ arguments: target = {} }) => portals.some(p => nearPortal(p, target)));
		if (!crossing) return null;
		return this.#prepareNetherKit(record, request, crossing);
	}

	#knownPortals(record, o) {
		const known = this.#body.knownSources(record.agentId, o, /^minecraft:nether_portal$/);
		return [...(o.sighted?.portalFrames ?? []).filter(frame => frame.lit === true),
			...[...(o.blocks ?? []), ...(o.landmarks ?? []), ...(known?.blocks ?? [])].filter(row => row.blockId === 'minecraft:nether_portal'),
			...(known?.sightings ?? []).filter(row => /^(minecraft:)?nether_portal$/.test(row.what))];
	}

	async #prepareNetherKit(record, request, crossing) {
		const tool = request.tool;
		const epoch = this.#body.epoch(record.agentId);
		const facts = await this.#body.observe(record, { includeMetadata: false, lean: true });
		if (this.#body.epoch(record.agentId) !== epoch) throw codedError('STALE_NATIVE_TOOL', 'Nether kit check outlived its lifecycle');
		const sample = facts.observation;
		const blocked = (reasonCode, note) => ({ request, note, result: { state: 'FAILED', reasonCode, message: note } });
		if (sample?.ready !== true || facts.freshness?.fresh !== true || !completeInventory(sample))
			return blocked('NETHER_KIT_UNVERIFIED', 'Observe the live inventory before crossing into the Nether.');
		if (sample.world?.dimension !== 'minecraft:overworld') return null;
		const moves = tool.kind === 'sequence' ? tool.actions : [tool];
		if (leavingPortal(sample, moves, this.#environment)) return KEEP_WALK;
		if (tool.actionType === 'travel_to' && sameSideApproach(tool, sample, this.#knownPortals(record, sample), this.#environment)) return null;
		const plan = crossingPlan(sample, this.#environment);
		if (plan?.ready && plan.targets(crossing.arguments)) {
			this.#body.trace('native_portal_ready', { agentId: record.agentId, goalRevision: record.goalRevision, reason: plan.reason });
			return KEEP_WALK;
		}
		const scope = `${record.goalRevision}|${observationWorldId(sample)}`;
		let life = this.#netherKitAttempts.get(record.agentId);
		if (life?.scope !== scope) this.#netherKitAttempts.set(record.agentId, life = { scope, failures: new Map() });
		const missing = missingNetherEquipment(sample.inventory);
		const iron = sample.inventory.items.filter(item => /^minecraft:(raw_iron|iron_ingot)$/.test(item.itemId)).reduce((sum, item) => sum + item.count, 0);
		// portal.door: the food at the frame is the route's (stock.portalGate turns one walk for it), never this check's,
		// and each errand here counts as it starts: the first one that does not succeed lets the crossing through.
		const door = doorOn(this.#environment);
		const attempts = door ? 1 : NETHER_KIT_ATTEMPTS;
		const food = door ? null : netherFoodNeed(sample, 0, this.#environment);
		const equip = missing.find(piece => piece.carried);
		const ironWork = missing.find(piece => !piece.carried);
		const deficit = (key, progress) => {
			const previous = life.failures.get(key);
			if (previous && progress <= previous.progress) return previous.count;
			life.failures.delete(key);
			return 0;
		};
		const ironProgress = iron - missing.reduce((n, piece) => n + (piece.carried ? 0 : piece.iron), 0);
		const foodProgress = food?.points ?? Infinity;
		const ironTries = deficit('iron', ironProgress);
		const foodTries = deficit('food', foodProgress);
		if (!equip && (!ironWork || ironTries >= attempts) && (!food || foodTries >= attempts)) {
			if (missing.length > 0 || food) this.#body.trace('native_nether_kit_shortage_release', { agentId: record.agentId,
				goalRevision: record.goalRevision, missing: missing.map(piece => piece.slot), food: food?.portions ?? null });
			return food ? KIT_RELEASED_SHORT : KIT_READY;
		}
		if (tool.kind === 'replace_action' && this.#body.acting(record.agentId))
			return blocked('NETHER_KIT_REQUIRED', 'Cancel the running action and prepare the Nether kit before entering.');
		let next, target, onResult;
		if (equip) {
			const { sourceSlot, slot: targetSlot, carried: { itemId: expectedItemId } } = equip;
			target = `equip ${expectedItemId.slice(10)} in ${targetSlot}`;
			if (!equip.worn) {
				next = normalizeMinecraftToolCall('act', { actionType: 'equip_item', arguments: { sourceSlot, targetSlot, expectedItemId } });
			} else if (sourceSlot > 8) {
				next = normalizeMinecraftToolCall('act', { actionType: 'select_tool', arguments: {
					sourceSlot, hotbarSlot: sample.inventory.selectedSlot ?? 0, expectedItemId, minRemainingDurability: 0,
				} });
				target = `move ${expectedItemId.slice(10)} to the hotbar for equipping`;
			} else {
				const slot = { head: 5, chest: 6, legs: 7, feet: 8, offhand: 45 }[targetSlot];
				const { menu } = await this.#body.inspect({ kind: 'inspect', section: 'menu', offset: slot, limit: 1 }, record, { withSearch: false });
				if (this.#body.epoch(record.agentId) !== epoch) throw codedError('STALE_NATIVE_TOOL', 'Nether kit check outlived its lifecycle');
				const menuId = menu?.menuId ?? menu?.type;
				if (menuId !== 'minecraft:inventory' || menu.cursor?.count > 0)
					return blocked('NETHER_KIT_REQUIRED', `Close the open menu and ${target} before entering the Nether.`);
				next = normalizeMinecraftToolCall('act', { actionType: 'menu_click', arguments: {
					menuId, containerId: menu.containerId, stateId: menu.stateId, slot, button: sourceSlot, clickType: 'SWAP',
					expectedItemId: equip.worn.itemId, expectedCount: equip.worn.count,
				} });
			}
		} else {
			const gettingIron = ironWork && ironTries < attempts;
			const { item, count } = gettingIron ? { item: ironWork.itemId, count: 1 } : netherFoodNeed(sample, foodTries, this.#environment);
			target = `obtain ${count} ${item.replace(/^minecraft:/, '')}`;
			const obtain = normalizeMinecraftToolCall('do_step', { verb: 'obtain', target: { item, count }, why: 'Nether kit before crossing' });
			next = { ...obtain, arguments: { ...obtain.arguments, timeoutMs: NETHER_KIT_OBTAIN_MS } };
			const key = gettingIron ? 'iron' : 'food';
			const progress = gettingIron ? ironProgress : foodProgress;
			const tries = gettingIron ? ironTries : foodTries;
			if (door) life.failures.set(key, { progress, count: tries + 1 });
			onResult = result => {
				if (door) {
					if (result?.state === 'SUCCEEDED') life.failures.delete(key);
					return;
				}
				if (['NO_SOURCE', 'OBTAIN_TIMEOUT'].includes(result?.reasonCode))
					life.failures.set(key, { progress, count: tries + 1 });
			};
		}
		const note = `Nether kit first: ${target}. Retry the portal walk after the kit is ready.`;
		this.#body.trace('native_nether_kit_turned', { agentId: record.agentId, goalRevision: record.goalRevision, actionType: crossing.actionType, target });
		if (next.kind === 'obtain') {
			try { request.extendLease?.(NETHER_KIT_OBTAIN_MS); } catch { /* the lease is the planner's */ }
		}
		return { request: { ...request, tool: { ...next, ...(tool.reflexes === undefined ? {} : { reflexes: tool.reflexes }) } }, note, onResult };
	}

	/**
	 * stock.portalGate: a walk into a lit Overworld portal while the route still asks for the surface food or wood
	 * minimum runs that obtain instead, as a player stops at the frame to take the herd beside it. A refusal the model
	 * could repeat (#268) was walked past 16 of 17 times, so this sends the obtain itself. It lets go where the route
	 * does (minimum met, underground, a failed hunt with nothing in view) and turns at most PORTAL_STOCK_TURNS walks
	 * per life in a world, so an obtain that cannot finish never keeps the bot out of the portal.
	 */
	#portalStockGate(record, request, { kitReady = false } = {}) {
		if (this.#portalStock === null || !getSwitch('stock.portalGate', this.#environment).value) return null;
		const tool = request.tool;
		const walks = tool?.kind === 'sequence' && Array.isArray(tool.actions) ? tool.actions
			: ['action', 'start_action', 'replace_action'].includes(tool?.kind) ? [tool] : [];
		const moves = walks.filter(a => ['travel_to', 'move_to', 'navigate_to'].includes(a?.actionType));
		if (moves.length === 0) return null;
		let stock = null;
		try { stock = this.#portalStock(record); } catch { return null; }
		if (stock === null || typeof stock?.item !== 'string' || !Number.isSafeInteger(stock.count) || !Array.isArray(stock.portals)) return null;
		// After a death or on a return trip the route asks for the kit's own food amount, and the Nether kit check just
		// passed this walk with it: one food check at the frame, not two. Wood still turns, and the first trip's 256 stays.
		if (kitReady && stock.floor !== undefined && stock.floor !== null && stock.floor <= NETHER_FOOD_POINTS
			&& !/^(?:minecraft:)?(?:[a-z_]+_)?(?:log|logs|planks|stem)$/.test(stock.item)) return null;
		const intoPortal = ({ actionType, arguments: target = {} }) => (actionType === 'travel_to' && target.dimension === 'minecraft:the_nether')
			|| stock.portals.some(p => nearPortal(p, target));
		const move = moves.find(intoPortal);
		if (!move) return null;
		const latest = this.#body.latest(record.agentId);
		if (latest?.goalRevision === record.goalRevision && stock.worldId === observationWorldId(latest.observation)
			&& sameSideApproach(tool, latest.observation, stock.portals, this.#environment)) return null;
		const life = `${record.agentId}|${stock.worldId}|${stock.deaths}`;
		const turns = this.#portalStockTurns.get(life) ?? 0;
		// portal.door: one turned walk per life, then the crossing.
		if (turns >= (doorOn(this.#environment) ? 1 : PORTAL_STOCK_TURNS)) return null;
		let obtain;
		try { obtain = normalizeMinecraftToolCall('do_step', { verb: 'obtain', target: { item: stock.item, count: stock.count }, why: 'surface stock before the portal' }); } catch { return null; }
		// A hunt and a cook take about 3 minutes for a herd at hand; the cap keeps a slow one from holding the portal.
		obtain = { ...obtain, arguments: { ...obtain.arguments, timeoutMs: Math.min(obtain.arguments?.timeoutMs ?? PORTAL_STOCK_MS, PORTAL_STOCK_MS) } };
		this.#portalStockTurns.set(life, turns + 1);
		const note = `Stock first at the portal: ${stock.line.replace(/^usual next step: /, '')}. The walk into the portal became this obtain; walk in again when it ends.`;
		this.#body.trace('native_portal_stock_turned', { agentId: record.agentId, goalRevision: record.goalRevision, actionType: move.actionType, item: stock.item, count: stock.count, turn: turns + 1 });
		// The planner sized this call's lease from the walk (about 20 s), and in room ai-stock-portal its expiry cancelled
		// both turned obtains about 20 s into the hunt (PLANNING_LEASE_EXPIRED): the lease now covers the obtain.
		try { request.extendLease?.(obtain.arguments.timeoutMs); } catch { /* the lease is the planner's */ }
		return { request: { ...request, tool: obtain }, note };
	}

	/**
	 * stock.descentGate: a call that leaves the Overworld surface for the mine (a dig_to or walk below DESCENT_Y, an
	 * obtain of the kit's iron or the frame's obsidian or lava, a find for lava, obsidian or ore) while the route still
	 * asks for the surface food minimum "before going down" runs that obtain first. In 6 of 7 fresh games of 27 Nov the
	 * model walked past that line, went down with 1 to 8 food and built its portal underground, where stock.portalGate
	 * is off. Same release and caps as the portal gate: the route lets go (minimum met, underground, a hunt that found
	 * nothing with no animal in view), each obtain is capped at PORTAL_STOCK_MS, and at most DESCENT_STOCK_TURNS calls
	 * are turned per life in a world, so a seed with no animals never keeps the bot on the surface.
	 *
	 * stock.descentDayOnly (off by default): not from dusk to dawn while night.cover keeps a lightly armoured body off open ground: the hunt it would run is
	 * refused as soon as it walks (22 night turns in 24 fresh games: 19 ended within 8 s, none brought food), and going
	 * down is cover. The turn is not used up, so the next daylight descent still stocks.
	 */
	#descentStockGate(record, request) {
		if (this.#descentStock === null || !getSwitch('stock.descentGate', this.#environment).value) return null;
		const tool = request.tool;
		const latest = this.#body.latest(record.agentId)?.observation;
		// Not while something is attacking: a turned call would send the bot hunting under fire.
		const threats = [latest?.player?.threats, latest?.threats?.entries, latest?.threats].flatMap(rows => Array.isArray(rows) ? rows : []);
		if (threats.some(threat => threat?.targeting === true)) return null;
		const actions = tool?.kind === 'sequence' && Array.isArray(tool.actions) ? tool.actions
			: ['action', 'start_action', 'replace_action'].includes(tool?.kind) ? [tool] : [];
		const here = latest?.position?.y ?? latest?.player?.y;
		const down = actions.find(({ actionType, arguments: target = {} }) => Number.isFinite(target.y) && target.y < DESCENT_Y
			&& (!Number.isFinite(here) || target.y < here - 2)
			&& (actionType === 'dig_to' || (['travel_to', 'move_to', 'navigate_to', 'cast_obsidian'].includes(actionType)
				&& (target.dimension === undefined || target.dimension === 'minecraft:overworld'))));
		const mines = tool?.kind === 'obtain' && DESCENT_ITEMS.test(String(tool.arguments?.item ?? ''));
		const seeks = tool?.kind === 'find' && DESCENT_FINDS.test(String(tool.arguments?.block ?? ''));
		if (!down && !mines && !seeks) return null;
		if (getSwitch('stock.descentDayOnly').value && getSwitch('night.cover').value && nightFor(latest) !== null) return null;
		// food.anyMeat: the hunt takes the order's place only by day, for a hungry bag, with a grown animal in view. Of 67
		// recorded hunts put here 40 ended because it was night and one brought food.
		if (anyMeatOn(this.#environment) && !huntFirst(latest, foodPoints(latest?.inventory?.items ?? []))) return null;
		let stock = null;
		try { stock = this.#descentStock(record); } catch { return null; }
		if (stock === null || typeof stock?.item !== 'string' || !Number.isSafeInteger(stock.count)) return null;
		const life = `${record.agentId}|${stock.worldId}|${stock.deaths}`;
		const turns = this.#descentStockTurns.get(life) ?? 0;
		if (turns >= DESCENT_STOCK_TURNS) return null;
		let obtain;
		try { obtain = normalizeMinecraftToolCall('do_step', { verb: 'obtain', target: { item: stock.item, count: stock.count }, why: 'surface food stock before going down' }); } catch { return null; }
		obtain = { ...obtain, arguments: { ...obtain.arguments, timeoutMs: Math.min(obtain.arguments?.timeoutMs ?? PORTAL_STOCK_MS, PORTAL_STOCK_MS) } };
		this.#descentStockTurns.set(life, turns + 1);
		const what = down ? down.actionType : tool.kind;
		const note = `Stock food first on the surface: ${stock.line.replace(/^usual next step: /, '')}. The ${what} call that went down became this obtain; go down again when it ends.`;
		this.#body.trace('native_descent_stock_turned', { agentId: record.agentId, goalRevision: record.goalRevision, kind: what, item: stock.item, count: stock.count, turn: turns + 1 });
		try { request.extendLease?.(obtain.arguments.timeoutMs); } catch { /* the lease is the planner's */ }
		return { request: { ...request, tool: obtain }, note };
	}

	/**
	 * respawn.restFirst (night-cover.mjs): after a night respawn the first errand rests first. Null when it does not
	 * apply; otherwise the rest's note and whether the errand goes on (rest done or stuck) or rest's result goes back (cut
	 * by danger). The flag clears once rest has run, the model rests itself, or day or armour ends the night.
	 */
	async #restFirst(request, record) {
		const agentId = record.agentId;
		const observation = this.#body.latest(agentId)?.observation ?? null;
		const tool = request.tool;
		if (['action', 'start_action'].includes(tool?.kind) && tool.actionType === 'rest' || observation?.player != null && observation.player.dead !== true && nightFor(observation) === null) {
			this.#nightRespawns.delete(agentId);
			return null;
		}
		if (!restsFirst(observation, tool)) return null;
		this.#nightRespawns.delete(agentId);
		const epoch = this.#body.epoch(agentId);
		try { request.extendLease?.(REST_FIRST_MS); } catch { /* the lease is the planner's */ }
		let result;
		// A blocking run like a rest the model calls, so danger hands the body back to the model early (interruptBlockingTool).
		try { result = await this.#body.withBlockingToolRun(record, () => this.#body.executeAction(request, record, { kind: 'action', actionType: 'rest', arguments: { timeoutMs: REST_FIRST_MS } }, null, true)); }
		catch (error) {
			if (this.#body.epoch(agentId) !== epoch) throw error;
			return null;
		}
		if (this.#body.epoch(agentId) !== epoch) throw codedError('STALE_NATIVE_TOOL', 'Lifecycle changed while resting after the night respawn');
		this.#body.trace('native_rest_first', { agentId, goalRevision: record.goalRevision, kind: tool.kind, state: result?.state, reasonCode: result?.reasonCode });
		const note = `respawned at night with no armour, so rest ran first: ${result?.reasonCode ?? result?.state}`;
		if (['SUCCEEDED', 'FAILED', 'TIMED_OUT'].includes(result?.state) && result?.reasonCode !== 'AGENT_DEAD') {
			// The rest may have spent the lease; the errand starts now with its own.
			try { request.renewLease?.(); } catch { /* the lease is the planner's */ }
			return { goOn: true, note };
		}
		return { goOn: false, note, result: result !== null && typeof result === 'object'
			? { ...result, message: `${note}; ${result.message ?? ''}; your ${tool.kind === 'action' ? tool.actionType : tool.kind} did not start: decide, then carry on` } : result };
	}
}
