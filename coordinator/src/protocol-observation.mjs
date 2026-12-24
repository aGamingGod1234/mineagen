// Checks what the bot sees and feels, as Minecraft reports it.

import { MAX_REFLEX_RULES } from './reflexes.mjs';
import {
	BLOCK_FACES,
	MAX_BLOCKS,
	MAX_CHAT_LENGTH,
	MAX_EFFECTS,
	MAX_ENTITIES,
	MAX_IDENTIFIER_LENGTH,
	MAX_INVENTORY_SUMMARIES,
	MAX_LANDMARKS,
	MAX_OBSERVATION_TAGS,
	MAX_REASON_CODE_LENGTH,
	MAX_RESULT_MESSAGE_LENGTH,
	MAX_TAG_COUNT_ENTRIES,
} from './constants.mjs';
import {
	ProtocolV2Error,
	boolean,
	boundedArray,
	boundedCodePointText,
	boundedText,
	clipText,
	deepFreeze,
	effectDuration,
	exactKeys,
	finiteNumber,
	integer,
	isPlainObject,
	nonnegativeFiniteNumber,
	nonnegativeInteger,
	observedDetails,
	positiveInteger,
	requireIdentifier,
	revision,
	schemaDriftError,
} from './protocol-checks.mjs';

export const MAX_MODEL_CAPABILITIES = 32;
const MAX_NEARBY_TRANSACTION_TARGETS = 16;
const MAX_CHANGED_FACTS = 256;
const FACTUAL_PLAYER_FIELDS = new Set([
	'health', 'maxHealth', 'armor', 'foodLevel', 'saturation', 'gameMode', 'onGround', 'inWater',
	'onFire', 'air', 'maxAir', 'suffocating', 'fallDistance', 'lastAttacker', 'effects', 'dropAhead', 'clouds',
]);
const FACTUAL_TOP_LEVEL_PATHS = new Set([
	'ready', 'status', 'position', 'velocity', 'view', 'inventory', 'entities', 'blocks', 'landmarks', 'nearbyContainers', 'furnaces', 'routeMemory', 'world', 'currentAction', 'lastResult', 'perception', 'heard', 'sighted',
]);
const PLAYER_DETAIL_FIELDS = ['clouds', 'harm', 'absorption', 'recentDamage', 'fallDamage', 'footing', 'stand', 'pose', 'underWater', 'airSecondsLeft', 'waterMotion', 'waterAbove', 'breathable', 'operatorControlled', 'swimming', 'gliding', 'sprinting', 'crouching', 'onClimbable', 'inLava', 'horizontalCollision', 'verticalCollision', 'passenger', 'vehicle', 'skyOpen', 'teleportTick', 'hazard', 'fireTicks', 'exits', 'hurtBy', 'lavaSeen', 'lavaFlow', 'dropAhead', 'groundAhead', 'brink', 'edges'];
const STACK_DETAIL_FIELDS = ['displayName', 'fingerprint', 'maxStackSize', 'tooltip', 'tooltipTruncated'];
const MENU_STACK_DETAIL_FIELDS = ['damage', 'maxDamage', ...STACK_DETAIL_FIELDS];
const ENTITY_DETAIL_FIELDS = ['velocity', 'yaw', 'pitch', 'pose', 'bounds', 'equipment', 'usingItem', 'onFire', 'pickable', 'parentId', 'partName',
	'alive', 'hostile', 'health', 'maxHealth', 'targetingAgent', 'swelling', 'fuse', 'perceivedBy', 'potentialRisk', 'risk', 'expectedHitDamage', 'blastDamageIfBroken', 'arrowFromHere', 'appearance'];
// Must equal the Java mod's ThreatPerception.SIGNALS and SurvivalPerception.SIGNALS; a contract test in
// test/protocol-v2.test.mjs compares both lists and checks that the Java classes emit nothing outside them.
export const THREAT_SIGNAL_VALUES = Object.freeze(['targeting', 'swelling', 'creeper_close', 'ranged_sight', 'ranged_aiming', 'attacked', 'imminent']);
export const SURVIVAL_SIGNAL_VALUES = Object.freeze(['heal_opportunity', 'low_health_no_food']);
const THREAT_SIGNALS = new Set(THREAT_SIGNAL_VALUES);
const SURVIVAL_SIGNALS = new Set(SURVIVAL_SIGNAL_VALUES);
const THREAT_FACT_PATH = new RegExp(`^threats\\.[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.(?:${THREAT_SIGNAL_VALUES.join('|')})$`, 'i');
const SURVIVAL_FACT_PATH = new RegExp(`^survival\\.(?:${SURVIVAL_SIGNAL_VALUES.join('|')})$`);
const MAX_THREAT_ENTRIES = 8;
const BLOCK_DETAIL_FIELDS = ['state', 'bounds', 'boundsTruncated', 'replaceable', 'fluid', 'appearance'];
const MENU_DETAIL_FIELDS = ['containerId', 'stateId', 'slotCount', 'offset', 'hasMore', 'details'];
const BLOCK_FACE_BITS = new Map(BLOCK_FACES.map((face, index) => [face, 1 << index]));
const OBSERVATION_ALLOWED = ['goalRevision', 'observedAtEpochMs', 'ready', 'status', 'eventSequence', 'attention', 'changedFacts', 'position', 'velocity', 'view', 'player', 'inventory', 'entities', 'blocks', 'landmarks', 'nearbyContainers', 'furnaces', 'routeMemory', 'world', 'currentAction', 'lastResult', 'interaction', 'coverage', 'perception', 'threats', 'survival', 'incomingProjectiles', 'heard', 'sighted', 'blockTags', 'deathScreen', 'sampleOnly', 'reflexes'];
const OBSERVATION_BASE_REQUIRED = ['goalRevision', 'observedAtEpochMs', 'ready', 'status'];
const OBSERVATION_LIVE_FORBIDDEN_WHEN_UNREADY = OBSERVATION_ALLOWED.slice(7).filter((field) => field !== 'deathScreen' && field !== 'sampleOnly');
const OBSERVATION_READY_REQUIRED = OBSERVATION_ALLOWED.slice(4).filter((field) => !['interaction', 'landmarks', 'coverage', 'perception', 'threats', 'survival', 'incomingProjectiles', 'heard', 'sighted', 'blockTags', 'deathScreen', 'sampleOnly', 'furnaces', 'routeMemory', 'reflexes'].includes(field));
const PLAYER_BASE_FIELDS = ['health', 'maxHealth', 'armor', 'foodLevel', 'saturation', 'gameMode', 'onGround', 'inWater', 'onFire', 'air', 'maxAir', 'suffocating', 'fallDistance', 'lastAttacker', 'effects'];
const PLAYER_ALLOWED = [...PLAYER_BASE_FIELDS, ...PLAYER_DETAIL_FIELDS];
const PLAYER_REQUIRED = PLAYER_BASE_FIELDS.filter((field) => field !== 'lastAttacker');
const INVENTORY_ALLOWED = ['items', 'selectedItem', 'selectedSlot', 'tagCounts', 'food'];
const INVENTORY_REQUIRED = ['items', 'selectedItem'];
const INVENTORY_ITEM_ALLOWED = ['itemId', 'count', 'damage', 'maxDamage', 'slot', 'hotbar', 'tags', ...STACK_DETAIL_FIELDS];
const INVENTORY_ITEM_REQUIRED = ['itemId', 'count', 'damage', 'maxDamage', 'slot'];
const ENTITY_ALLOWED = ['uuid', 'type', 'name', 'distance', 'position', 'isPlayer', 'itemId', 'count', 'tags', ...ENTITY_DETAIL_FIELDS];
const ENTITY_REQUIRED = ['uuid', 'type', 'name', 'distance', 'position'];
const BLOCK_ALLOWED = ['x', 'y', 'z', 'blockId', 'placeableFaces', 'tags', 'small', ...BLOCK_DETAIL_FIELDS];
const BLOCK_REQUIRED = ['x', 'y', 'z', 'blockId', 'placeableFaces'];
const LANDMARK_ALLOWED = ['x', 'y', 'z', 'blockId', 'distance', 'bearing', 'elevation', 'tags'];
const LANDMARK_REQUIRED = ['x', 'y', 'z', 'blockId', 'distance', 'bearing', 'elevation'];
const WORLD_ALLOWED = ['dimension', 'biome', 'worldId', 'gameTime', 'dayTime', 'raining', 'thundering', 'difficulty', 'naturalRegeneration', 'reducedDebugInfo', 'sleep', 'simulationDistance'];
const WORLD_REQUIRED = ['dimension', 'gameTime', 'dayTime', 'raining', 'thundering'];
const VECTOR_KEYS = ['x', 'y', 'z'];
const VIEW_KEYS = ['yaw', 'pitch'];
const CURRENT_ACTION_ALLOWED = ['active', 'actionId', 'actionType'];
const CURRENT_ACTION_REQUIRED = ['active'];
const LAST_RESULT_ALLOWED = ['present', 'actionId', 'actionType', 'state', 'reasonCode', 'message'];
const LAST_RESULT_REQUIRED = ['present'];

function optionalObservedDetails(value, fields) {
	const result = {};
	for (let i = 0; i < fields.length; i += 1) {
		const field = fields[i];
		const child = value[field];
		if (child !== undefined) result[field] = observedDetails(child, field);
	}
	return result;
}

function optionalMenuStackDetails(value, field) {
	return {
		...optionalObservedDetails(value, STACK_DETAIL_FIELDS),
		...(value.damage === undefined ? {} : { damage: nonnegativeInteger(value.damage, `${field}.damage`) }),
		...(value.maxDamage === undefined ? {} : { maxDamage: nonnegativeInteger(value.maxDamage, `${field}.maxDamage`) }),
	};
}

export function normalizeObservation(value) {
	exactKeys(value, OBSERVATION_ALLOWED, OBSERVATION_BASE_REQUIRED, 'observation');
	const normalized = {
		goalRevision: revision(value.goalRevision, 'goalRevision'),
		observedAtEpochMs: nonnegativeInteger(value.observedAtEpochMs, 'observedAtEpochMs'),
		ready: boolean(value.ready, 'ready'),
		status: boundedText(value.status, 'status', MAX_REASON_CODE_LENGTH),
	};
	if (!normalized.ready) {
		if (value.deathScreen !== undefined) normalized.deathScreen = observedDetails(value.deathScreen, 'deathScreen');
		for (let i = 0; i < OBSERVATION_LIVE_FORBIDDEN_WHEN_UNREADY.length; i += 1) {
			if (Object.hasOwn(value, OBSERVATION_LIVE_FORBIDDEN_WHEN_UNREADY[i])) throw new ProtocolV2Error('INVALID_PAYLOAD', 'Unavailable observation must not contain live entity fields');
		}
		if (Object.hasOwn(value, 'eventSequence')) normalized.eventSequence = positiveInteger(value.eventSequence, 'eventSequence');
		if (Object.hasOwn(value, 'attention')) normalized.attention = boolean(value.attention, 'attention');
		if (normalized.attention === false && Array.isArray(value.changedFacts) && value.changedFacts.length > 0) throw new ProtocolV2Error('INVALID_PAYLOAD', 'Non-attention observation cannot contain changedFacts');
		if (Object.hasOwn(value, 'changedFacts')) normalized.changedFacts = changedFactPaths(value.changedFacts);
		return normalized;
	}
	for (let i = 0; i < OBSERVATION_READY_REQUIRED.length; i += 1) {
		const key = OBSERVATION_READY_REQUIRED[i];
		if (!Object.hasOwn(value, key)) throw new ProtocolV2Error('MISSING_FIELD', `observation field '${key}' is required when ready`);
	}
	normalized.eventSequence = positiveInteger(value.eventSequence, 'eventSequence');
	normalized.attention = boolean(value.attention, 'attention');
	if (!normalized.attention && Array.isArray(value.changedFacts) && value.changedFacts.length > 0) throw new ProtocolV2Error('INVALID_PAYLOAD', 'Non-attention observation cannot contain changedFacts');
	normalized.changedFacts = changedFactPaths(value.changedFacts);
	// Published only so authored orders and watchers see the drop ahead change; it carries no wake reason.
	if (Object.hasOwn(value, 'sampleOnly')) {
		if (boolean(value.sampleOnly, 'sampleOnly') !== true || normalized.attention) throw new ProtocolV2Error('INVALID_PAYLOAD', 'sampleOnly is only true, on a non-attention observation');
		normalized.sampleOnly = true;
	}
	normalized.position = vector(value.position, 'position');
	normalized.velocity = vector(value.velocity, 'velocity');
	normalized.view = numericObject(value.view, 'view', VIEW_KEYS);
	normalized.player = playerObservation(value.player);
	normalized.inventory = inventoryObservation(value.inventory);
	normalized.entities = boundedArray(value.entities, 'entities', MAX_ENTITIES).map(entityObservation);
	const blockTags = blockTagDictionary(value.blockTags);
	normalized.blocks = boundedArray(value.blocks, 'blocks', MAX_BLOCKS).map((row, index) => blockObservation(row, index, blockTags));
	if (Object.hasOwn(value, 'landmarks')) normalized.landmarks = boundedArray(value.landmarks, 'landmarks', MAX_LANDMARKS).map((row, index) => landmarkObservation(row, index, blockTags));
	normalized.nearbyContainers = boundedArray(value.nearbyContainers, 'nearbyContainers', MAX_NEARBY_TRANSACTION_TARGETS).map(nearbyContainerObservation);
	if (value.furnaces !== undefined) normalized.furnaces = boundedArray(value.furnaces, 'furnaces', 256).map(furnaceObservation);
	normalized.world = worldObservation(value.world);
	normalized.currentAction = currentActionObservation(value.currentAction);
	normalized.lastResult = lastResultObservation(value.lastResult);
	if (value.interaction !== undefined) normalized.interaction = interactionObservation(value.interaction);
	if (value.routeMemory !== undefined) normalized.routeMemory = observedDetails(value.routeMemory, 'routeMemory');
	if (value.coverage !== undefined) normalized.coverage = observedDetails(value.coverage, 'coverage');
	if (value.perception !== undefined) normalized.perception = perceptionObservation(value.perception);
	if (value.threats !== undefined) normalized.threats = threatsObservation(value.threats);
	if (value.survival !== undefined) normalized.survival = survivalObservation(value.survival);
	if (value.incomingProjectiles !== undefined) normalized.incomingProjectiles = incomingProjectileObservation(value.incomingProjectiles);
	if (value.heard !== undefined) normalized.heard = heardObservation(value.heard);
	if (value.sighted !== undefined) normalized.sighted = sightedObservation(value.sighted);
	if (value.reflexes !== undefined) normalized.reflexes = reflexStatusObservation(value.reflexes);
	return normalized;
}

/** The agent's reflex rules as the mod runs them: state per rule, the current firing and the last firing reports. */
function reflexStatusObservation(value) {
	if (!isPlainObject(value)) throw new ProtocolV2Error('INVALID_PAYLOAD', 'reflexes must be an object');
	exactKeys(value, ['revision', 'firing', 'rules', 'events', 'error'], ['revision', 'rules', 'events'], 'reflexes');
	// Reflex free text only describes: an over-long one is trimmed, not a reason to refuse the whole observation.
	const text = (row, key, maximum) => row[key] === undefined ? {} : { [key]: boundedText(clipText(row[key], maximum), `reflexes.${key}`, maximum, 0) };
	const result = {
		revision: nonnegativeInteger(value.revision, 'reflexes.revision'),
		rules: boundedArray(value.rules, 'reflexes.rules', MAX_REFLEX_RULES).map((row) => {
			if (!isPlainObject(row)) throw new ProtocolV2Error('INVALID_PAYLOAD', 'reflex rule status must be an object');
			exactKeys(row, ['id', 'kind', 'state', 'fired', 'expiresInS', 'disabled', 'lacks'], ['id', 'kind', 'state', 'fired', 'expiresInS'], 'reflexes.rules');
			return { id: boundedText(row.id, 'reflexes.rules.id', 32), kind: boundedText(row.kind, 'reflexes.rules.kind', 16), state: boundedText(row.state, 'reflexes.rules.state', 16),
				fired: nonnegativeInteger(row.fired, 'reflexes.rules.fired'), expiresInS: nonnegativeInteger(row.expiresInS, 'reflexes.rules.expiresInS'), ...text(row, 'disabled', 240), ...text(row, 'lacks', 240) };
		}),
		events: boundedArray(value.events, 'reflexes.events', 16).map((row) => {
			if (!isPlainObject(row)) throw new ProtocolV2Error('INVALID_PAYLOAD', 'reflex event must be an object');
			exactKeys(row, ['seq', 'id', 'outcome', 'ms', 'detail', 'wake'], ['seq', 'id', 'outcome', 'ms'], 'reflexes.events');
			return { seq: nonnegativeInteger(row.seq, 'reflexes.events.seq'), id: boundedText(row.id, 'reflexes.events.id', 32), outcome: boundedText(row.outcome, 'reflexes.events.outcome', 16),
				ms: nonnegativeInteger(row.ms, 'reflexes.events.ms'), ...text(row, 'detail', 240), ...(row.wake === undefined ? {} : { wake: boolean(row.wake, 'reflexes.events.wake') }) };
		}),
	};
	if (value.firing !== undefined) {
		if (!isPlainObject(value.firing)) throw new ProtocolV2Error('INVALID_PAYLOAD', 'reflexes.firing must be an object');
		exactKeys(value.firing, ['id', 'ms', 'detail'], ['id', 'ms'], 'reflexes.firing');
		result.firing = { id: boundedText(value.firing.id, 'reflexes.firing.id', 32), ms: nonnegativeInteger(value.firing.ms, 'reflexes.firing.ms'), ...text(value.firing, 'detail', 240) };
	}
	if (value.error !== undefined) result.error = boundedText(clipText(value.error, 240), 'reflexes.error', 240);
	return result;
}

/**
 * The server lists each block type's tags once (`blockTags`) and leaves them off the rows of that type. Rows get their
 * tags back here, before anything else reads the observation, so every consumer sees the rows it always saw.
 */
export function blockTagDictionary(value) {
	if (value === undefined) return null;
	if (!isPlainObject(value)) throw new ProtocolV2Error('INVALID_PAYLOAD', 'blockTags must be an object');
	const entries = Object.entries(value);
	if (entries.length > MAX_BLOCKS + MAX_LANDMARKS) throw new ProtocolV2Error('INVALID_PAYLOAD', `blockTags exceeds bound of ${MAX_BLOCKS + MAX_LANDMARKS}`);
	return new Map(entries.map(([blockId, tags]) => [requireIdentifier(blockId, 'blockTags key'), observationTags(tags, `blockTags.${blockId}`)]));
}

/** A row's own tags, or its block type's tags from the dictionary (already validated; each row gets its own copy). */
function rowTags(value, field, dictionary) {
	if (value.tags !== undefined) return observationTags(value.tags, `${field}.tags`);
	const shared = dictionary === null ? undefined : dictionary.get(value.blockId);
	return shared === undefined ? undefined : [...shared];
}

function sightedBlockIds(value, field) {
	const ids = boundedArray(value, field, 4).map((id, index) => requireIdentifier(id, `${field}[${index}]`));
	if (ids.length === 0) throw new ProtocolV2Error('INVALID_PAYLOAD', `${field} must name at least one block`);
	return ids;
}

// Far-sight rows (structures, built, biomes, poi, blocks) appear in passive updates only while newly sighted. A near
// structure is named (structure); a far one gives clues (blocks seen, size) instead.
const SIGHTED_ROWS = Object.freeze({
	structures: { maximum: 4, required: {}, optional: { structure: requireIdentifier, blocks: sightedBlockIds, size: positiveInteger, new: boolean }, oneOf: ['structure', 'blocks'] },
	caves: { maximum: 3, required: { air: positiveInteger }, optional: {} },
	veins: { maximum: 4, required: { blockId: requireIdentifier, visible: positiveInteger }, optional: {} },
	built: { maximum: 3, required: { blocks: sightedBlockIds, size: positiveInteger }, optional: { new: boolean } },
	biomes: { maximum: 4, required: { biome: requireIdentifier }, optional: { new: boolean } },
	poi: { maximum: 4, required: { blockId: requireIdentifier }, optional: { new: boolean } },
	// flowing: a fluid row with no source in sight (a fall or spill); small: a lava pool too small for a portal cast.
	blocks: { maximum: 4, required: { blockId: requireIdentifier }, optional: { count: positiveInteger, new: boolean, flowing: boolean, small: boolean } },
	// Placed blocks, doors and containers as sources (FarSight resources rows, seen-resources.mjs): count is the id's placed
	// candidates near the eye; opened on a chest or barrel once its loot was rolled.
	resources: { maximum: 24, required: { blockId: requireIdentifier, count: positiveInteger }, optional: { opened: boolean, new: boolean } },
	// The visible frame nearest completion; x/y/z is its interior's low corner.
	portalFrames: { maximum: 1, required: { axis: portalAxis, interior: portalInterior, obsidian: nonnegativeInteger, needed: positiveInteger, missing: portalCells, blocked: portalCells, lit: boolean }, optional: { unseenInterior: positiveInteger } },
});

function portalAxis(value, field) {
	if (value !== 'x' && value !== 'z') throw new ProtocolV2Error('INVALID_PAYLOAD', `${field} must be x or z`);
	return value;
}

function portalInterior(value, field) {
	const size = boundedArray(value, field, 2).map((entry, index) => positiveInteger(entry, `${field}[${index}]`));
	if (size.length !== 2) throw new ProtocolV2Error('INVALID_PAYLOAD', `${field} must be [width, height]`);
	return size;
}

/** [x, y, z, seen] rows; seen is a short block id, "air" or "unseen". */
function portalCells(value, field) {
	return boundedArray(value, field, 32).map((entry, index) => {
		const cell = `${field}[${index}]`;
		if (!Array.isArray(entry) || entry.length !== 4) throw new ProtocolV2Error('INVALID_PAYLOAD', `${cell} must be [x, y, z, seen]`);
		return [integer(entry[0], `${cell}[0]`), integer(entry[1], `${cell}[1]`), integer(entry[2], `${cell}[2]`), boundedText(entry[3], `${cell}[3]`, 96)];
	});
}

/** What the agent currently sees (structures, built clusters, biomes, points of interest, blocks, caves, veins); never unseen things. */
function sightedObservation(value) {
	exactKeys(value, Object.keys(SIGHTED_ROWS), [], 'sighted');
	const normalized = {};
	for (const [kind, { maximum, required, optional, oneOf }] of Object.entries(SIGHTED_ROWS)) {
		if (value[kind] === undefined) continue;
		normalized[kind] = boundedArray(value[kind], `sighted.${kind}`, maximum).map((entry, index) => {
			const field = `sighted.${kind}[${index}]`;
			const place = ['x', 'y', 'z', 'distance', 'bearing'];
			exactKeys(entry, [...place, ...Object.keys(required), ...Object.keys(optional)], [...place, ...Object.keys(required)], field);
			if (oneOf !== undefined && oneOf.filter((key) => entry[key] !== undefined).length !== 1) {
				throw new ProtocolV2Error('INVALID_PAYLOAD', `${field} needs exactly one of ${oneOf.join(' or ')}`);
			}
			const bearing = finiteNumber(entry.bearing, `${field}.bearing`);
			if (bearing < -180 || bearing > 180) throw new ProtocolV2Error('INVALID_PAYLOAD', `${field}.bearing must be in [-180, 180]`);
			const checks = { ...required, ...optional };
			return {
				...Object.fromEntries(Object.entries(checks).filter(([key]) => entry[key] !== undefined).map(([key, check]) => [key, check(entry[key], `${field}.${key}`)])),
				x: integer(entry.x, `${field}.x`), y: integer(entry.y, `${field}.y`), z: integer(entry.z, `${field}.z`),
				distance: nonnegativeFiniteNumber(entry.distance, `${field}.distance`), bearing,
			};
		});
	}
	return normalized;
}

const HEARD_DIRECTIONS = new Set(['front', 'front_right', 'right', 'back_right', 'back', 'back_left', 'left', 'front_left', 'here']);
const HEARD_ELEVATIONS = new Set(['above', 'below', 'level']);
const MAX_HEARD_ENTRIES = 6;

/** Sounds the player hears (packets plus client-only ambience), most salient first; relative direction only. */
function heardObservation(value) {
	return boundedArray(value, 'heard', MAX_HEARD_ENTRIES).map((entry, index) => {
		const field = `heard[${index}]`;
		exactKeys(entry, ['sound', 'source', 'direction', 'elevation', 'distance', 'count', 'secondsAgo'], ['sound', 'direction', 'elevation', 'distance'], field);
		if (!HEARD_DIRECTIONS.has(entry.direction)) throw new ProtocolV2Error('INVALID_PAYLOAD', `${field}.direction is invalid`);
		if (!HEARD_ELEVATIONS.has(entry.elevation)) throw new ProtocolV2Error('INVALID_PAYLOAD', `${field}.elevation is invalid`);
		return {
			sound: boundedText(entry.sound, `${field}.sound`, 128),
			...(entry.source === undefined ? {} : { source: requireIdentifier(entry.source, `${field}.source`) }),
			direction: entry.direction,
			elevation: entry.elevation,
			distance: nonnegativeInteger(entry.distance, `${field}.distance`),
			...(entry.count === undefined ? {} : { count: positiveInteger(entry.count, `${field}.count`) }),
			...(entry.secondsAgo === undefined ? {} : { secondsAgo: nonnegativeInteger(entry.secondsAgo, `${field}.secondsAgo`) }),
		};
	});
}

/** Visible incoming flight, omitted when no projectile is on a short collision course. */
function incomingProjectileObservation(value) {
	return boundedArray(value, 'incomingProjectiles', 8).map((row, index) => {
		const field = `incomingProjectiles[${index}]`;
		exactKeys(row, ['uuid', 'type', 'bearing', 'etaSeconds', 'damaging', 'shieldBlockable', 'new', 'imminentNew'], ['uuid', 'type', 'bearing', 'etaSeconds', 'damaging'], field);
		return { uuid: requireIdentifier(row.uuid, `${field}.uuid`), type: requireIdentifier(row.type, `${field}.type`), bearing: finiteNumber(row.bearing, `${field}.bearing`), etaSeconds: finiteNumber(row.etaSeconds, `${field}.etaSeconds`), damaging: boolean(row.damaging, `${field}.damaging`), ...(row.shieldBlockable === undefined ? {} : { shieldBlockable: boolean(row.shieldBlockable, `${field}.shieldBlockable`) }), ...(row.new === undefined ? {} : { new: boolean(row.new, `${field}.new`) }), ...(row.imminentNew === undefined ? {} : { imminentNew: boolean(row.imminentNew, `${field}.imminentNew`) }) };
	});
}

/**
 * Healing facts (present while hurt or signalling): safe, canHealNow, canEat, bestFood, healFood (the best safe food edible
 * now, sent only when it differs from bestFood) and debounced signals.
 */
function survivalObservation(value) {
	exactKeys(value, ['safe', 'canHealNow', 'canEat', 'bestFood', 'healFood', 'signals'], ['safe', 'canHealNow', 'signals'], 'survival');
	const normalized = {
		safe: boolean(value.safe, 'survival.safe'),
		canHealNow: boolean(value.canHealNow, 'survival.canHealNow'),
		...(value.canEat === undefined ? {} : { canEat: boolean(value.canEat, 'survival.canEat') }),
		signals: boundedArray(value.signals, 'survival.signals', SURVIVAL_SIGNALS.size).map((signal, index) => {
			if (!SURVIVAL_SIGNALS.has(signal)) {
				boundedText(signal, 'survival.signals', MAX_IDENTIFIER_LENGTH);
				throw schemaDriftError('INVALID_PAYLOAD', 'survival.signals contains an unknown signal', () => value.signals.splice(index, 1));
			}
			return signal;
		}),
	};
	for (const key of ['bestFood', 'healFood']) {
		const food = value[key];
		if (food === undefined) continue;
		exactKeys(food, ['slot', 'itemId', 'nutrition', 'alwaysEdible'], ['slot', 'itemId', 'nutrition'], `survival.${key}`);
		normalized[key] = {
			slot: nonnegativeInteger(food.slot, `survival.${key}.slot`),
			itemId: requireIdentifier(food.itemId, `survival.${key}.itemId`),
			nutrition: nonnegativeInteger(food.nutrition, `survival.${key}.nutrition`),
			...(food.alwaysEdible === undefined ? {} : { alwaysEdible: boolean(food.alwaysEdible, `survival.${key}.alwaysEdible`) }),
		};
	}
	return normalized;
}

/** Server-sensed threats (latched signals) plus the best hotbar weapon, present only while something threatens. */
function threatsObservation(value) {
	exactKeys(value, ['entries', 'bestWeapon'], ['entries'], 'threats');
	const entries = boundedArray(value.entries, 'threats.entries', MAX_THREAT_ENTRIES).map((entry, index) => {
		const field = `threats.entries[${index}]`;
		const keys = ['uuid', 'type', 'distance', 'bearing', 'targeting', 'swelling', 'lineOfSight', 'signals'];
		exactKeys(entry, [...keys, 'visible', 'targetable', 'dy', 'holding', 'shot', 'risk', 'riskFactors', 'expectedHitDamage', 'closingSpeed', 'approaching', 'etaSeconds', 'contactRisk'], keys, field);
		const signals = boundedArray(entry.signals, `${field}.signals`, THREAT_SIGNALS.size).map((signal, signalIndex) => {
			if (!THREAT_SIGNALS.has(signal)) {
				boundedText(signal, `${field}.signals`, MAX_IDENTIFIER_LENGTH);
				throw schemaDriftError('INVALID_PAYLOAD', `${field}.signals contains an unknown signal`, () => entry.signals.splice(signalIndex, 1));
			}
			return signal;
		});
		return {
			uuid: requireIdentifier(entry.uuid, `${field}.uuid`), type: requireIdentifier(entry.type, `${field}.type`),
			distance: finiteNumber(entry.distance, `${field}.distance`), bearing: finiteNumber(entry.bearing, `${field}.bearing`),
			targeting: boolean(entry.targeting, `${field}.targeting`), swelling: boolean(entry.swelling, `${field}.swelling`),
			lineOfSight: boolean(entry.lineOfSight, `${field}.lineOfSight`), signals,
			...(entry.visible === undefined ? {} : { visible: boolean(entry.visible, `${field}.visible`) }),
			...(entry.targetable === undefined ? {} : { targetable: boolean(entry.targetable, `${field}.targetable`) }),
			...(entry.dy === undefined ? {} : { dy: finiteNumber(entry.dy, `${field}.dy`) }),
			...(entry.holding === undefined ? {} : { holding: requireIdentifier(entry.holding, `${field}.holding`) }),
			// Seen threats only: 'clear', or the block id a straight line from the eye to the threat's middle meets first.
			...(entry.shot === undefined ? {} : { shot: requireIdentifier(entry.shot, `${field}.shot`) }),
			// Open-ended risk (no upper bound) with its factors, and the expected hit after the agent's armour.
			...(entry.risk === undefined ? {} : { risk: finiteNumber(entry.risk, `${field}.risk`) }),
			...(entry.riskFactors === undefined ? {} : { riskFactors: observedDetails(entry.riskFactors, `${field}.riskFactors`) }),
			...(entry.expectedHitDamage === undefined ? {} : { expectedHitDamage: finiteNumber(entry.expectedHitDamage, `${field}.expectedHitDamage`) }),
			// Trend: blocks per second closing in (negative recedes), seconds to contact range, and the risk it carries there.
			...(entry.closingSpeed === undefined ? {} : { closingSpeed: finiteNumber(entry.closingSpeed, `${field}.closingSpeed`) }),
			...(entry.approaching === undefined ? {} : { approaching: boolean(entry.approaching, `${field}.approaching`) }),
			...(entry.etaSeconds === undefined ? {} : { etaSeconds: finiteNumber(entry.etaSeconds, `${field}.etaSeconds`) }),
			...(entry.contactRisk === undefined ? {} : { contactRisk: finiteNumber(entry.contactRisk, `${field}.contactRisk`) }),
		};
	});
	if (value.bestWeapon === undefined) return { entries };
	exactKeys(value.bestWeapon, ['slot', 'itemId'], ['slot', 'itemId'], 'threats.bestWeapon');
	const slot = nonnegativeInteger(value.bestWeapon.slot, 'threats.bestWeapon.slot');
	if (slot > 8) throw new ProtocolV2Error('INVALID_PAYLOAD', 'threats.bestWeapon.slot must be a hotbar slot');
	return { entries, bestWeapon: { slot, itemId: requireIdentifier(value.bestWeapon.itemId, 'threats.bestWeapon.itemId') } };
}

function perceptionObservation(value) {
	exactKeys(value, ['latestSequence', 'earliestSequence', 'events', 'bossBars'], ['latestSequence', 'earliestSequence', 'events', 'bossBars'], 'perception');
	const latestSequence = nonnegativeInteger(value.latestSequence, 'perception.latestSequence');
	const earliestSequence = positiveInteger(value.earliestSequence, 'perception.earliestSequence');
	if (earliestSequence > latestSequence + 1) throw new ProtocolV2Error('INVALID_PAYLOAD', 'Invalid event retention range');
	const events = boundedArray(value.events, 'perception.events', 8).map(perceptionEvent);
	let previousSequence = earliestSequence - 1;
	for (const event of events) {
		if (event.sequence <= previousSequence || event.sequence > latestSequence) throw new ProtocolV2Error('INVALID_PAYLOAD', 'Perception events must have retained increasing sequence numbers');
		previousSequence = event.sequence;
	}
	const bossBars = boundedArray(value.bossBars, 'perception.bossBars', 16).map((bar) => {
		exactKeys(bar, ['barId', 'name', 'progress', 'nameTruncated', 'color', 'overlay'], ['barId'], 'bossBar');
		return { barId: requireIdentifier(bar.barId, 'bossBar.barId'),
			...(bar.name === undefined ? {} : { name: boundedText(bar.name, 'bossBar.name', 256, 0) }),
			...(bar.progress === undefined ? {} : { progress: visibleProgress(bar.progress) }),
			...optionalObservedDetails(bar, ['color', 'overlay']),
			...(bar.nameTruncated === undefined ? {} : { nameTruncated: boolean(bar.nameTruncated, 'bossBar.nameTruncated') }),
		};
	});
	return { latestSequence, earliestSequence, events, bossBars };
}

function perceptionEvent(value) {
	const base = ['type', 'sequence', 'gameTime', 'dimension', 'observedAtEpochMs'];
	const type = value?.type;
	let detail;
	if (type === 'sound') detail = ['soundId', 'direction', 'range', 'elevation'];
	else if (type === 'boss_bar') detail = ['barId', 'name', 'progress', 'color', 'overlay'];
	else if (type === 'boss_bar_removed') detail = ['barId'];
	else if (['system_message', 'player_chat', 'advancement_toast', 'action_bar', 'title', 'subtitle'].includes(type)) detail = ['text', 'textTruncated'];
	else if (type === 'eye_of_ender_flight') detail = ['flightId', 'from', 'to', 'droppedAt', 'yaw', 'heading', 'flewBlocks', 'lostFromView', 'vertical', 'outcome', 'cross', 'crossBlocks', 'crossFlightId'];
	else throw new ProtocolV2Error('INVALID_PAYLOAD', 'Unknown player perception event');
	exactKeys(value, [...base, ...detail], base, 'perception.event');
	const result = { type, sequence: positiveInteger(value.sequence, 'event.sequence'), gameTime: nonnegativeInteger(value.gameTime, 'event.gameTime'),
		dimension: requireIdentifier(value.dimension, 'event.dimension'), observedAtEpochMs: nonnegativeInteger(value.observedAtEpochMs, 'event.observedAtEpochMs') };
	if (type === 'sound') {
		result.soundId = boundedText(value.soundId, 'event.soundId', 256);
		for (const [field, allowed] of Object.entries({ direction: ['front', 'front_right', 'right', 'back_right', 'back', 'back_left', 'left', 'front_left'], range: ['near', 'medium', 'far'], elevation: ['above', 'below', 'level'] })) {
			if (!allowed.includes(value[field])) throw new ProtocolV2Error('INVALID_PAYLOAD', `Invalid sound ${field}`);
			result[field] = value[field];
		}
	} else if (type === 'eye_of_ender_flight') {
		// Positions the thrower saw of its own eye; the eye's hidden destination is never part of it.
		if (value.flightId !== undefined) result.flightId = nonnegativeInteger(value.flightId, 'event.flightId');
		result.from = vector(value.from, 'event.from');
		if (value.droppedAt !== undefined) {
			if (value.outcome !== 'dropped') throw new ProtocolV2Error('INVALID_PAYLOAD', 'Only a visible drop has an item position');
			result.droppedAt = vector(value.droppedAt, 'event.droppedAt');
		}
		if (value.to !== undefined) result.to = vector(value.to, 'event.to');
		if (value.yaw !== undefined) result.yaw = finiteNumber(value.yaw, 'event.yaw');
		if (value.heading !== undefined) {
			if (!['south', 'southwest', 'west', 'northwest', 'north', 'northeast', 'east', 'southeast'].includes(value.heading)) throw new ProtocolV2Error('INVALID_PAYLOAD', 'Invalid eye flight heading');
			result.heading = value.heading;
		}
		if (value.flewBlocks !== undefined) result.flewBlocks = finiteNumber(value.flewBlocks, 'event.flewBlocks');
		if (value.lostFromView !== undefined) {
			if (value.lostFromView !== true || value.flewBlocks !== undefined) throw new ProtocolV2Error('INVALID_PAYLOAD', 'A flight lost from view has no travel length');
			result.lostFromView = true;
		}
		if (value.cross !== undefined) {
			// Where this throw's seen bearing meets an earlier one: arithmetic on seen positions, not the eye's hidden target.
			if (typeof value.cross !== 'object' || value.cross === null || Object.keys(value.cross).sort().join() !== 'x,z') throw new ProtocolV2Error('INVALID_PAYLOAD', 'Invalid eye line crossing');
			result.cross = { x: finiteNumber(value.cross.x, 'event.cross.x'), z: finiteNumber(value.cross.z, 'event.cross.z') };
			result.crossBlocks = nonnegativeInteger(value.crossBlocks, 'event.crossBlocks');
			result.crossFlightId = nonnegativeInteger(value.crossFlightId, 'event.crossFlightId');
		} else if (value.crossBlocks !== undefined || value.crossFlightId !== undefined) throw new ProtocolV2Error('INVALID_PAYLOAD', 'Eye crossing details need a crossing');
		if (value.vertical !== undefined) {
			if (!['rose', 'sank', 'level'].includes(value.vertical)) throw new ProtocolV2Error('INVALID_PAYLOAD', 'Invalid eye flight vertical');
			result.vertical = value.vertical;
		}
		if (!['dropped', 'shattered', 'unseen'].includes(value.outcome)) throw new ProtocolV2Error('INVALID_PAYLOAD', 'Invalid eye flight outcome');
		result.outcome = value.outcome;
	} else if (type.startsWith('boss_bar')) {
		result.barId = requireIdentifier(value.barId, 'event.barId');
		Object.assign(result, optionalObservedDetails(value, ['color', 'overlay']));
		// The server bounds boss names by Unicode code points, as it does entity names.
		if (value.name !== undefined) result.name = boundedCodePointText(value.name, 'event.name', 256, true);
		if (value.progress !== undefined) result.progress = visibleProgress(value.progress);
	} else {
		result.text = boundedText(value.text, 'event.text', 512, 0);
		if (value.textTruncated !== undefined) result.textTruncated = boolean(value.textTruncated, 'event.textTruncated');
	}
	return result;
}

function visibleProgress(value) {
	const progress = finiteNumber(value, 'bossBar.progress');
	if (progress < 0 || progress > 1) throw new ProtocolV2Error('INVALID_PAYLOAD', 'Boss bar progress must be between 0 and 1');
	return progress;
}

function interactionObservation(value) {
	exactKeys(
		value,
		['mainHandItemId', 'offHandItemId', 'usingItem', 'activeHand', 'useRemainingTicks', 'attackCooldown', 'input', 'menu', 'rayTarget'],
		['mainHandItemId', 'offHandItemId', 'usingItem', 'activeHand', 'useRemainingTicks', 'attackCooldown', 'input', 'menu', 'rayTarget'],
		'interaction',
	);
	const activeHand = requireIdentifier(value.activeHand, 'interaction.activeHand');
	if (!['none', 'main_hand', 'off_hand'].includes(activeHand)) throw new ProtocolV2Error('INVALID_PAYLOAD', 'interaction.activeHand is invalid');
	exactKeys(
		value.input,
		['active', 'forward', 'strafe', 'jump', 'sneak', 'sprint', 'attack', 'use', 'yaw', 'pitch', 'selectedSlot', 'hand'],
		['active', 'forward', 'strafe', 'jump', 'sneak', 'sprint', 'attack', 'use', 'yaw', 'pitch', 'selectedSlot', 'hand'],
		'interaction.input',
	);
	const hand = requireIdentifier(value.input.hand, 'interaction.input.hand');
	if (!['main_hand', 'off_hand'].includes(hand)) throw new ProtocolV2Error('INVALID_PAYLOAD', 'interaction.input.hand is invalid');
	const selectedSlot = nonnegativeInteger(value.input.selectedSlot, 'interaction.input.selectedSlot');
	if (selectedSlot > 8) throw new ProtocolV2Error('INVALID_PAYLOAD', 'interaction.input.selectedSlot must be in [0, 8]');
	exactKeys(value.menu, ['type', 'cursor', 'slots', 'capabilities', ...MENU_DETAIL_FIELDS], ['type', 'cursor', 'slots', 'capabilities'], 'interaction.menu');
	exactKeys(value.menu.cursor, ['itemId', 'count', ...MENU_STACK_DETAIL_FIELDS], ['itemId', 'count'], 'interaction.menu.cursor');
	const menuSlots = boundedArray(value.menu.slots, 'interaction.menu.slots', 64).map((slot, index) => {
		exactKeys(slot, ['slot', 'itemId', 'count', 'x', 'y', 'slotLimit', 'pickupAllowed', ...MENU_STACK_DETAIL_FIELDS], ['slot', 'itemId', 'count'], `interaction.menu.slots[${index}]`);
		const slotIndex = nonnegativeInteger(slot.slot, `interaction.menu.slots[${index}].slot`);
		if (slotIndex > 255) throw new ProtocolV2Error('INVALID_PAYLOAD', `interaction.menu.slots[${index}].slot must be at most 255`);
		return {
			slot: slotIndex,
			...optionalObservedDetails(slot, ['x', 'y', 'slotLimit', 'pickupAllowed']),
			...optionalMenuStackDetails(slot, `interaction.menu.slots[${index}]`),
			itemId: requireIdentifier(slot.itemId, `interaction.menu.slots[${index}].itemId`),
			count: nonnegativeInteger(slot.count, `interaction.menu.slots[${index}].count`),
		};
	});
	const menuCapabilities = boundedArray(value.menu.capabilities, 'interaction.menu.capabilities', 32)
		.map((capability, index) => requireIdentifier(capability, `interaction.menu.capabilities[${index}]`));
	const rayAllowed = ['type', 'x', 'y', 'z', 'face', 'blockId', 'uuid', 'entityType'];
	exactKeys(value.rayTarget, rayAllowed, ['type'], 'interaction.rayTarget');
	const rayType = requireIdentifier(value.rayTarget.type, 'interaction.rayTarget.type');
	if (!['miss', 'block', 'entity'].includes(rayType)) throw new ProtocolV2Error('INVALID_PAYLOAD', 'interaction.rayTarget.type is invalid');
	if (rayType === 'block') {
		for (const field of ['x', 'y', 'z', 'face', 'blockId']) if (!Object.hasOwn(value.rayTarget, field)) throw new ProtocolV2Error('MISSING_FIELD', `interaction.rayTarget.${field} is required for a block`);
	} else if (rayType === 'entity') {
		exactKeys(value.rayTarget, ['type', 'uuid', 'entityType'], ['type', 'uuid', 'entityType'], 'interaction.rayTarget');
	} else if (Object.keys(value.rayTarget).length !== 1) {
		throw new ProtocolV2Error('INVALID_PAYLOAD', 'non-block ray targets must not contain block fields');
	}
	return {
		mainHandItemId: requireIdentifier(value.mainHandItemId, 'interaction.mainHandItemId'),
		offHandItemId: requireIdentifier(value.offHandItemId, 'interaction.offHandItemId'),
		usingItem: boolean(value.usingItem, 'interaction.usingItem'),
		activeHand,
		useRemainingTicks: nonnegativeInteger(value.useRemainingTicks, 'interaction.useRemainingTicks'),
		attackCooldown: finiteNumber(value.attackCooldown, 'interaction.attackCooldown'),
		input: {
			active: boolean(value.input.active, 'interaction.input.active'),
			forward: finiteNumber(value.input.forward, 'interaction.input.forward'),
			strafe: finiteNumber(value.input.strafe, 'interaction.input.strafe'),
			jump: boolean(value.input.jump, 'interaction.input.jump'),
			sneak: boolean(value.input.sneak, 'interaction.input.sneak'),
			sprint: boolean(value.input.sprint, 'interaction.input.sprint'),
			attack: boolean(value.input.attack, 'interaction.input.attack'),
			use: boolean(value.input.use, 'interaction.input.use'),
			yaw: finiteNumber(value.input.yaw, 'interaction.input.yaw'),
			pitch: finiteNumber(value.input.pitch, 'interaction.input.pitch'),
			selectedSlot,
			hand,
		},
		menu: {
			...optionalObservedDetails(value.menu, MENU_DETAIL_FIELDS),
			type: requireIdentifier(value.menu.type, 'interaction.menu.type'),
			cursor: {
				...optionalMenuStackDetails(value.menu.cursor, 'interaction.menu.cursor'),
				itemId: requireIdentifier(value.menu.cursor.itemId, 'interaction.menu.cursor.itemId'),
				count: nonnegativeInteger(value.menu.cursor.count, 'interaction.menu.cursor.count'),
			},
			slots: menuSlots,
			capabilities: menuCapabilities,
		},
		rayTarget: rayType === 'block' ? {
			type: rayType,
			x: integer(value.rayTarget.x, 'interaction.rayTarget.x'),
			y: integer(value.rayTarget.y, 'interaction.rayTarget.y'),
			z: integer(value.rayTarget.z, 'interaction.rayTarget.z'),
			face: requireIdentifier(value.rayTarget.face, 'interaction.rayTarget.face'),
			blockId: requireIdentifier(value.rayTarget.blockId, 'interaction.rayTarget.blockId'),
		} : rayType === 'entity' ? { type: rayType, uuid: requireIdentifier(value.rayTarget.uuid, 'interaction.rayTarget.uuid'), entityType: requireIdentifier(value.rayTarget.entityType, 'interaction.rayTarget.entityType') } : { type: rayType },
	};
}

function changedFactPaths(value) {
	boundedArray(value, 'changedFacts', MAX_CHANGED_FACTS);
	if (new Set(value).size !== value.length) throw new ProtocolV2Error('INVALID_PAYLOAD', 'changedFacts must not contain duplicates');
	const paths = value.map((path, index) => {
		const factual = typeof path === 'string' && isFactualChangedPath(path);
		if (!factual && typeof path === 'string'
				&& /^(?:threats\.[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}|survival)\.[a-z_]{1,128}$/.test(path)) {
			throw schemaDriftError('INVALID_PAYLOAD', `changedFacts[${index}] must be a factual observation path`, () => value.splice(index, 1));
		}
		if (!factual) {
			throw new ProtocolV2Error('INVALID_PAYLOAD', `changedFacts[${index}] must be a factual observation path`);
		}
		return path;
	});
	return paths;
}

function isFactualChangedPath(path) {
	if (FACTUAL_TOP_LEVEL_PATHS.has(path)) return true;
	if (path === 'world.dimension' || path === 'projectile') return true;
	if (path.startsWith('player.')) return FACTUAL_PLAYER_FIELDS.has(path.slice('player.'.length));
	if (/^entities\.[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(path)) return true;
	if (THREAT_FACT_PATH.test(path) || SURVIVAL_FACT_PATH.test(path)) return true;
	return /^blocks\.-?\d+,-?\d+,-?\d+$/.test(path);
}

export function normalizeActionObservation(value) {
	const field = 'actionObservation';
	exactKeys(value, ['worldTick', 'observedAtEpochMs', 'position', 'velocity', 'yaw', 'pitch', 'collision', 'lookedAt', 'reach', 'target', 'progress', 'onGround', 'teleportTick', 'revealedBlocks'], ['observedAtEpochMs'], field);
	const normalized = {
		observedAtEpochMs: nonnegativeInteger(value.observedAtEpochMs, `${field}.observedAtEpochMs`),
	};
	if (value.worldTick !== undefined) normalized.worldTick = nonnegativeInteger(value.worldTick, `${field}.worldTick`);
	if (value.position !== undefined) normalized.position = vector(value.position, `${field}.position`);
	if (value.velocity !== undefined) normalized.velocity = vector(value.velocity, `${field}.velocity`);
	if (value.yaw !== undefined) normalized.yaw = finiteNumber(value.yaw, `${field}.yaw`);
	if (value.pitch !== undefined) normalized.pitch = finiteNumber(value.pitch, `${field}.pitch`);
	if (value.collision !== undefined) {
		exactKeys(value.collision, ['horizontal', 'vertical', 'inWall'], ['horizontal', 'vertical', 'inWall'], `${field}.collision`);
		normalized.collision = {
			horizontal: boolean(value.collision.horizontal, `${field}.collision.horizontal`),
			vertical: boolean(value.collision.vertical, `${field}.collision.vertical`),
			inWall: boolean(value.collision.inWall, `${field}.collision.inWall`),
		};
	}
	if (value.lookedAt !== undefined) normalized.lookedAt = normalizeActionLookTarget(value.lookedAt, `${field}.lookedAt`);
	if (value.reach !== undefined) {
		exactKeys(value.reach, ['distance', 'max', 'within'], ['distance', 'max', 'within'], `${field}.reach`);
		normalized.reach = {
			distance: nonnegativeFiniteNumber(value.reach.distance, `${field}.reach.distance`),
			max: nonnegativeFiniteNumber(value.reach.max, `${field}.reach.max`),
			within: boolean(value.reach.within, `${field}.reach.within`),
		};
	}
	if (value.revealedBlocks !== undefined) {
		if (!Array.isArray(value.revealedBlocks) || value.revealedBlocks.length > 6) throw new ProtocolV2Error('INVALID_PAYLOAD', `${field}.revealedBlocks must contain at most six faces`);
		normalized.revealedBlocks = value.revealedBlocks.map((block, index) => {
			const name = `${field}.revealedBlocks.${index}`;
			exactKeys(block, ['position', 'blockId', 'face'], ['position', 'blockId', 'face'], name);
			const position = vector(block.position, `${name}.position`);
			if (!Object.values(position).every(Number.isSafeInteger)) throw new ProtocolV2Error('INVALID_PAYLOAD', `${name}.position must be a block cell`);
			const face = requireIdentifier(block.face, `${name}.face`);
			if (!['up', 'down', 'north', 'south', 'east', 'west'].includes(face)) throw new ProtocolV2Error('INVALID_PAYLOAD', `${name}.face is invalid`);
			return { position, blockId: requireIdentifier(block.blockId, `${name}.blockId`), face };
		});
	}
	if (value.target !== undefined) normalized.target = normalizeActionTarget(value.target, `${field}.target`);
	if (value.onGround !== undefined) normalized.onGround = boolean(value.onGround, `${field}.onGround`);
	if (value.teleportTick !== undefined) normalized.teleportTick = nonnegativeInteger(value.teleportTick, `${field}.teleportTick`);
	if (value.progress !== undefined) {
		exactKeys(value.progress, ['value', 'basis', 'verified'], ['value', 'basis', 'verified'], `${field}.progress`);
		const basis = requireIdentifier(value.progress.basis, `${field}.progress.basis`);
		if (!['world_position', 'block_damage', 'world_mutation', 'none'].includes(basis)) throw new ProtocolV2Error('INVALID_PAYLOAD', `${field}.progress.basis is invalid`);
		const progress = finiteNumber(value.progress.value, `${field}.progress.value`);
		if (progress < 0 || progress > 1) throw new ProtocolV2Error('INVALID_PAYLOAD', `${field}.progress.value must be in [0, 1]`);
		normalized.progress = { value: progress, basis, verified: boolean(value.progress.verified, `${field}.progress.verified`) };
	}
	return normalized;
}

function normalizeActionLookTarget(value, field) {
	exactKeys(value, ['type', 'position', 'id', 'face', 'hitDistance'], ['type', 'hitDistance'], field);
	const type = requireIdentifier(value.type, `${field}.type`);
	if (!['miss', 'block', 'entity', 'item'].includes(type)) throw new ProtocolV2Error('INVALID_PAYLOAD', `${field}.type is invalid`);
	const normalized = { type, hitDistance: nonnegativeFiniteNumber(value.hitDistance, `${field}.hitDistance`) };
	if (value.position !== undefined) normalized.position = vector(value.position, `${field}.position`);
	if (value.id !== undefined) normalized.id = requireIdentifier(value.id, `${field}.id`);
	if (value.face !== undefined) normalized.face = requireIdentifier(value.face, `${field}.face`);
	return normalized;
}

function normalizeActionTarget(value, field) {
	exactKeys(value, ['kind', 'position', 'expectedId', 'currentId', 'beforeId', 'afterId', 'worldChanged', 'distanceRemaining', 'tolerance', 'standable'], ['kind', 'position'], field);
	const normalized = { kind: requireIdentifier(value.kind, `${field}.kind`), position: vector(value.position, `${field}.position`) };
	for (const key of ['expectedId', 'currentId', 'beforeId', 'afterId']) {
		if (value[key] !== undefined) normalized[key] = requireIdentifier(value[key], `${field}.${key}`);
	}
	if (value.worldChanged !== undefined) normalized.worldChanged = boolean(value.worldChanged, `${field}.worldChanged`);
	if (value.distanceRemaining !== undefined) normalized.distanceRemaining = nonnegativeFiniteNumber(value.distanceRemaining, `${field}.distanceRemaining`);
	if (value.tolerance !== undefined) normalized.tolerance = nonnegativeFiniteNumber(value.tolerance, `${field}.tolerance`);
	if (value.standable !== undefined) normalized.standable = boolean(value.standable, `${field}.standable`);
	return normalized;
}

function playerObservation(value) {
	if (!isPlainObject(value)) throw new ProtocolV2Error('INVALID_PAYLOAD', 'player must be an object');
	exactKeys(value, PLAYER_ALLOWED, PLAYER_REQUIRED, 'player');
	const normalized = {
		...optionalObservedDetails(value, PLAYER_DETAIL_FIELDS),
		health: finiteNumber(value.health, 'player.health'),
		maxHealth: finiteNumber(value.maxHealth, 'player.maxHealth'),
		armor: nonnegativeInteger(value.armor, 'player.armor'),
		foodLevel: nonnegativeInteger(value.foodLevel, 'player.foodLevel'),
		saturation: finiteNumber(value.saturation, 'player.saturation'),
		gameMode: requireIdentifier(value.gameMode, 'player.gameMode'),
		onGround: boolean(value.onGround, 'player.onGround'),
		inWater: boolean(value.inWater, 'player.inWater'),
		onFire: boolean(value.onFire, 'player.onFire'),
		air: nonnegativeInteger(value.air, 'player.air'),
		maxAir: nonnegativeInteger(value.maxAir, 'player.maxAir'),
		suffocating: boolean(value.suffocating, 'player.suffocating'),
		fallDistance: finiteNumber(value.fallDistance, 'player.fallDistance'),
		effects: boundedArray(value.effects, 'player.effects', MAX_EFFECTS).map((effect, index) => {
			exactKeys(effect, ['effectId', 'amplifier', 'duration'], ['effectId', 'amplifier', 'duration'], `effects[${index}]`);
			return {
				effectId: requireIdentifier(effect.effectId, `effects[${index}].effectId`),
				amplifier: nonnegativeInteger(effect.amplifier, `effects[${index}].amplifier`),
				duration: effectDuration(effect.duration, `effects[${index}].duration`),
			};
		}),
	};
	if (value.lastAttacker !== undefined) {
		exactKeys(
			value.lastAttacker,
			['uuid', 'type', 'distance'],
			['uuid', 'type', 'distance'],
			'player.lastAttacker',
		);
		normalized.lastAttacker = {
			uuid: requireIdentifier(value.lastAttacker.uuid, 'player.lastAttacker.uuid'),
			type: requireIdentifier(value.lastAttacker.type, 'player.lastAttacker.type'),
			distance: finiteNumber(value.lastAttacker.distance, 'player.lastAttacker.distance'),
		};
	}
	return normalized;
}

function hotbarSlot(value, field) {
	const slot = nonnegativeInteger(value, field);
	if (slot > 8) throw new ProtocolV2Error('INVALID_PAYLOAD', `${field} must be in [0, 8]`);
	return slot;
}

// The inventories kept for markers, each with its checked, frozen form once it has one. They come from the wire and nothing writes to them.
export const KEPT_INVENTORIES = new WeakMap();

function inventoryObservation(value) {
	const kept = KEPT_INVENTORIES.get(value);
	if (kept) return kept;
	if (!isPlainObject(value)) throw new ProtocolV2Error('INVALID_PAYLOAD', 'inventory must be an object');
	exactKeys(value, INVENTORY_ALLOWED, INVENTORY_REQUIRED, 'inventory');
	const normalizedInventory = {
		items: boundedArray(value.items, 'inventory.items', MAX_INVENTORY_SUMMARIES).map((item, index) => {
			exactKeys(item, INVENTORY_ITEM_ALLOWED, INVENTORY_ITEM_REQUIRED, `inventory.items[${index}]`);
			const slot = Number.isSafeInteger(item.slot)
				? nonnegativeInteger(item.slot, `inventory.items[${index}].slot`)
				: requireIdentifier(item.slot, `inventory.items[${index}].slot`);
			const normalized = {
				...optionalObservedDetails(item, STACK_DETAIL_FIELDS),
				itemId: requireIdentifier(item.itemId, `inventory.items[${index}].itemId`),
				count: nonnegativeInteger(item.count, `inventory.items[${index}].count`),
				damage: nonnegativeInteger(item.damage, `inventory.items[${index}].damage`),
				maxDamage: nonnegativeInteger(item.maxDamage, `inventory.items[${index}].maxDamage`),
				slot,
			};
			if (item.hotbar !== undefined) normalized.hotbar = boolean(item.hotbar, `inventory.items[${index}].hotbar`);
			if (item.tags !== undefined) normalized.tags = observationTags(item.tags, `inventory.items[${index}].tags`);
			return normalized;
		}),
		selectedItem: requireIdentifier(value.selectedItem, 'inventory.selectedItem'),
		...(value.selectedSlot === undefined ? {} : { selectedSlot: hotbarSlot(value.selectedSlot, 'inventory.selectedSlot') }),
	};
	if (value.tagCounts !== undefined) normalizedInventory.tagCounts = observationTagCounts(value.tagCounts, 'inventory.tagCounts');
	if (value.food !== undefined) normalizedInventory.food = inventoryFoodObservation(value.food);
	if (kept === null) KEPT_INVENTORIES.set(value, deepFreeze(normalizedInventory));
	return normalizedInventory;
}

function inventoryFoodObservation(value) {
	if (!isPlainObject(value)) throw new ProtocolV2Error('INVALID_PAYLOAD', 'inventory.food must be an object');
	exactKeys(value, ['items', 'nutrition', 'risky'], ['items', 'nutrition'], 'inventory.food');
	return {
		items: nonnegativeInteger(value.items, 'inventory.food.items'),
		nutrition: nonnegativeInteger(value.nutrition, 'inventory.food.nutrition'),
		...(value.risky === undefined ? {} : { risky: boundedArray(value.risky, 'inventory.food.risky', MAX_INVENTORY_SUMMARIES).map((row, index) => {
			exactKeys(row, ['itemId', 'count', 'nutrition'], ['itemId', 'count', 'nutrition'], `inventory.food.risky[${index}]`);
			return { itemId: requireIdentifier(row.itemId, `inventory.food.risky[${index}].itemId`), count: nonnegativeInteger(row.count, `inventory.food.risky[${index}].count`),
				nutrition: nonnegativeInteger(row.nutrition, `inventory.food.risky[${index}].nutrition`) };
		}) }),
	};
}

function entityObservation(value, index) {
	if (!isPlainObject(value)) throw new ProtocolV2Error('INVALID_PAYLOAD', `entities[${index}] must be an object`);
	const field = `entities[${index}]`;
	exactKeys(value, ENTITY_ALLOWED, ENTITY_REQUIRED, field);
	const type = requireIdentifier(value.type, `${field}.type`);
	const normalized = {
		...optionalObservedDetails(value, ENTITY_DETAIL_FIELDS),
		uuid: requireIdentifier(value.uuid, `${field}.uuid`),
		type,
		// Java preserves empty custom display names; they are text, not entity identifiers.
		name: boundedCodePointText(value.name, `${field}.name`, MAX_CHAT_LENGTH, true),
		distance: finiteNumber(value.distance, `${field}.distance`),
		position: vector(value.position, `${field}.position`),
	};
	if (value.tags !== undefined) normalized.tags = observationTags(value.tags, `${field}.tags`);
	if (value.isPlayer !== undefined) normalized.isPlayer = boolean(value.isPlayer, `${field}.isPlayer`);
	if (type === 'minecraft:item') {
		if (value.itemId === undefined || value.count === undefined) {
			throw new ProtocolV2Error('MISSING_FIELD', `${field} item entities require itemId and count`);
		}
		normalized.itemId = requireIdentifier(value.itemId, `${field}.itemId`);
		normalized.count = nonnegativeInteger(value.count, `${field}.count`);
		if (normalized.count < 1) throw new ProtocolV2Error('INVALID_PAYLOAD', `${field}.count must be positive`);
	} else if (value.itemId !== undefined || value.count !== undefined) {
		throw new ProtocolV2Error('INVALID_PAYLOAD', `${field} itemId and count are only valid for item entities`);
	}
	return normalized;
}

function blockObservation(value, index, blockTags = null) {
	if (!isPlainObject(value)) throw new ProtocolV2Error('INVALID_PAYLOAD', `blocks[${index}] must be an object`);
	const field = `blocks[${index}]`;
	exactKeys(value, BLOCK_ALLOWED, BLOCK_REQUIRED, field);
	const rawFaces = boundedArray(value.placeableFaces, `${field}.placeableFaces`, BLOCK_FACES.length);
	const faceCount = rawFaces.length;
	const placeableFaces = new Array(faceCount);
	let faceMask = 0;
	for (let faceIndex = 0; faceIndex < faceCount; faceIndex += 1) {
		const normalized = requireIdentifier(rawFaces[faceIndex], `${field}.placeableFaces[${faceIndex}]`);
		const bit = BLOCK_FACE_BITS.get(normalized);
		if (bit === undefined) throw new ProtocolV2Error('INVALID_PAYLOAD', `${field}.placeableFaces contains unsupported face '${normalized}'`);
		if ((faceMask & bit) !== 0) throw new ProtocolV2Error('INVALID_PAYLOAD', `${field}.placeableFaces must be unique`);
		faceMask |= bit;
		placeableFaces[faceIndex] = normalized;
	}
	const normalized = {
		...optionalObservedDetails(value, BLOCK_DETAIL_FIELDS),
		x: integer(value.x, `${field}.x`),
		y: integer(value.y, `${field}.y`),
		z: integer(value.z, `${field}.z`),
		blockId: requireIdentifier(value.blockId, `${field}.blockId`),
		placeableFaces,
	};
	const tags = rowTags(value, field, blockTags);
	if (tags !== undefined) normalized.tags = tags;
	// A lava source whose pool is too small for a portal cast (the mod's CastLava rule).
	if (value.small !== undefined) {
		if (value.small !== true) throw new ProtocolV2Error('INVALID_PAYLOAD', `${field}.small must be true when present`);
		normalized.small = true;
	}
	return normalized;
}

function landmarkObservation(value, index, blockTags = null) {
	const field = `landmarks[${index}]`;
	if (!isPlainObject(value)) throw new ProtocolV2Error('INVALID_PAYLOAD', `${field} must be an object`);
	exactKeys(value, LANDMARK_ALLOWED, LANDMARK_REQUIRED, field);
	const normalized = {
		x: integer(value.x, `${field}.x`),
		y: integer(value.y, `${field}.y`),
		z: integer(value.z, `${field}.z`),
		blockId: requireIdentifier(value.blockId, `${field}.blockId`),
		distance: nonnegativeFiniteNumber(value.distance, `${field}.distance`),
		bearing: finiteNumber(value.bearing, `${field}.bearing`),
		elevation: finiteNumber(value.elevation, `${field}.elevation`),
	};
	if (normalized.bearing < -180 || normalized.bearing > 180) throw new ProtocolV2Error('INVALID_PAYLOAD', `${field}.bearing must be in [-180, 180]`);
	if (normalized.elevation < -90 || normalized.elevation > 90) throw new ProtocolV2Error('INVALID_PAYLOAD', `${field}.elevation must be in [-90, 90]`);
	const tags = rowTags(value, field, blockTags);
	if (tags !== undefined) normalized.tags = tags;
	return normalized;
}

function observationTags(value, field) {
	const raw = boundedArray(value, field, MAX_OBSERVATION_TAGS);
	const len = raw.length;
	const tags = new Array(len);
	for (let index = 0; index < len; index += 1) {
		const tag = raw[index];
		if (typeof tag !== 'string' || !tag.startsWith('#') || tag.length < 2 || tag.length > MAX_IDENTIFIER_LENGTH) throw new ProtocolV2Error('INVALID_PAYLOAD', `${field}[${index}] must be a tag identifier`);
		tags[index] = tag;
	}
	if (len > 1) {
		if (len <= 8) {
			for (let i = 0; i < len - 1; i += 1) {
				const tag = tags[i];
				for (let j = i + 1; j < len; j += 1) {
					if (tags[j] === tag) throw new ProtocolV2Error('INVALID_PAYLOAD', `${field} must be unique`);
				}
			}
		} else if (new Set(tags).size !== len) {
			throw new ProtocolV2Error('INVALID_PAYLOAD', `${field} must be unique`);
		}
	}
	return tags;
}

function observationTagCounts(value, field) {
	if (!isPlainObject(value)) throw new ProtocolV2Error('INVALID_PAYLOAD', `${field} must be an object`);
	const keys = Object.keys(value);
	if (keys.length > MAX_TAG_COUNT_ENTRIES) throw new ProtocolV2Error('INVALID_PAYLOAD', `${field} exceeds bound of ${MAX_TAG_COUNT_ENTRIES}`);
	const result = {};
	for (const key of keys) {
		if (!key.startsWith('#')) throw new ProtocolV2Error('INVALID_PAYLOAD', `${field} keys must be tag identifiers`);
		result[key] = nonnegativeInteger(value[key], `${field}.${key}`);
	}
	return result;
}

function furnaceObservation(value) {
	const required = ['dimension', 'x', 'y', 'z', 'state', 'input', 'fuel', 'output', 'observedAtEpochMs'];
	exactKeys(value, [...required, 'estimatedReadyAtEpochMs', 'estimatedReadyCount', 'estimate', 'readySequence', 'stalledSequence', 'message'], required, 'furnace');
	if (!['loaded', 'estimate', 'missing'].includes(value.state)) throw new ProtocolV2Error('INVALID_PAYLOAD', 'Invalid furnace state');
	const row = { dimension: requireIdentifier(value.dimension, 'furnace.dimension'), x: integer(value.x, 'furnace.x'), y: integer(value.y, 'furnace.y'), z: integer(value.z, 'furnace.z'), state: value.state,
		observedAtEpochMs: nonnegativeInteger(value.observedAtEpochMs, 'furnace.observedAtEpochMs') };
	for (const key of ['input', 'fuel', 'output']) {
		exactKeys(value[key], ['itemId', 'count'], ['itemId', 'count'], `furnace.${key}`);
		row[key] = { itemId: requireIdentifier(value[key].itemId, `furnace.${key}.itemId`), count: nonnegativeInteger(value[key].count, `furnace.${key}.count`) };
	}
	for (const key of ['estimatedReadyAtEpochMs', 'estimatedReadyCount', 'readySequence', 'stalledSequence']) if (value[key] !== undefined) row[key] = nonnegativeInteger(value[key], `furnace.${key}`);
	for (const key of ['estimate', 'message']) if (value[key] !== undefined) row[key] = boundedText(value[key], `furnace.${key}`, 256);
	return row;
}

function nearbyContainerObservation(value, index) {
	const field = `nearbyContainers[${index}]`;
	if (!isPlainObject(value)) throw new ProtocolV2Error('INVALID_PAYLOAD', `${field} must be an object`);
	exactKeys(
		value,
		['x', 'y', 'z', 'blockId', 'distance', 'withinInteractionRange', 'capabilities'],
		['x', 'y', 'z', 'blockId', 'distance', 'withinInteractionRange', 'capabilities'],
		field,
	);
	return {
		x: integer(value.x, `${field}.x`),
		y: integer(value.y, `${field}.y`),
		z: integer(value.z, `${field}.z`),
		blockId: requireIdentifier(value.blockId, `${field}.blockId`),
		distance: finiteNumber(value.distance, `${field}.distance`),
		withinInteractionRange: boolean(value.withinInteractionRange, `${field}.withinInteractionRange`),
		capabilities: boundedArray(value.capabilities, `${field}.capabilities`, MAX_MODEL_CAPABILITIES)
			.map((capability, capabilityIndex) => requireIdentifier(capability, `${field}.capabilities[${capabilityIndex}]`)),
	};
}

const WORLD_DIFFICULTIES = new Set(['peaceful', 'easy', 'normal', 'hard']);

function worldObservation(value) {
	if (!isPlainObject(value)) throw new ProtocolV2Error('INVALID_PAYLOAD', 'world must be an object');
	exactKeys(value, WORLD_ALLOWED, WORLD_REQUIRED, 'world');
	if (value.difficulty !== undefined && !WORLD_DIFFICULTIES.has(value.difficulty)) throw new ProtocolV2Error('INVALID_PAYLOAD', 'world.difficulty is invalid');
	return { ...optionalObservedDetails(value, ['worldId', 'reducedDebugInfo']), dimension: requireIdentifier(value.dimension, 'world.dimension'),
		...(value.biome === undefined ? {} : { biome: requireIdentifier(value.biome, 'world.biome') }), gameTime: nonnegativeInteger(value.gameTime, 'world.gameTime'), dayTime: nonnegativeInteger(value.dayTime, 'world.dayTime'), raining: boolean(value.raining, 'world.raining'), thundering: boolean(value.thundering, 'world.thundering'),
		...(value.sleep === undefined ? {} : { sleep: sleepRules(value.sleep) }),
		...(value.difficulty === undefined ? {} : { difficulty: value.difficulty }),
		...(value.naturalRegeneration === undefined ? {} : { naturalRegeneration: boolean(value.naturalRegeneration, 'world.naturalRegeneration') }),
		...(value.simulationDistance === undefined ? {} : { simulationDistance: positiveInteger(value.simulationDistance, 'world.simulationDistance') }) };
}

function sleepRules(value) {
	if (!isPlainObject(value)) throw new ProtocolV2Error('INVALID_PAYLOAD', 'world.sleep must be an object');
	exactKeys(value, ['bedExplodes', 'timeAllowsSleep'], ['bedExplodes', 'timeAllowsSleep'], 'world.sleep');
	return { bedExplodes: boolean(value.bedExplodes, 'world.sleep.bedExplodes'), timeAllowsSleep: boolean(value.timeAllowsSleep, 'world.sleep.timeAllowsSleep') };
}

function currentActionObservation(value) {
	if (!isPlainObject(value)) throw new ProtocolV2Error('INVALID_PAYLOAD', 'currentAction must be an object');
	exactKeys(value, CURRENT_ACTION_ALLOWED, CURRENT_ACTION_REQUIRED, 'currentAction');
	const active = boolean(value.active, 'currentAction.active');
	if (!active && Object.keys(value).length !== 1) throw new ProtocolV2Error('INVALID_PAYLOAD', 'Inactive currentAction cannot contain action fields');
	return active ? { active, actionId: requireIdentifier(value.actionId, 'currentAction.actionId'), actionType: requireIdentifier(value.actionType, 'currentAction.actionType') } : { active };
}

function lastResultObservation(value) {
	if (!isPlainObject(value)) throw new ProtocolV2Error('INVALID_PAYLOAD', 'lastResult must be an object');
	exactKeys(value, LAST_RESULT_ALLOWED, LAST_RESULT_REQUIRED, 'lastResult');
	const present = boolean(value.present, 'lastResult.present');
	if (!present && Object.keys(value).length !== 1) throw new ProtocolV2Error('INVALID_PAYLOAD', 'Empty lastResult cannot contain result fields');
	return present ? { present, actionId: requireIdentifier(value.actionId, 'lastResult.actionId'), actionType: requireIdentifier(value.actionType, 'lastResult.actionType'), state: boundedText(value.state, 'lastResult.state', MAX_REASON_CODE_LENGTH), reasonCode: boundedText(value.reasonCode, 'lastResult.reasonCode', MAX_REASON_CODE_LENGTH), message: boundedText(value.message, 'lastResult.message', MAX_RESULT_MESSAGE_LENGTH, 0) } : { present };
}

function vector(value, field) {
	return numericObject(value, field, VECTOR_KEYS);
}

function numericObject(value, field, keys) {
	if (!isPlainObject(value)) throw new ProtocolV2Error('INVALID_PAYLOAD', `${field} must be an object`);
	exactKeys(value, keys, keys, field);
	const result = {};
	for (let i = 0; i < keys.length; i += 1) {
		const key = keys[i];
		result[key] = finiteNumber(value[key], `${field}.${key}`);
	}
	return result;
}
