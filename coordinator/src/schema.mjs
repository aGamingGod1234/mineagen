import {
	ACTION_FIELDS,
	OPTIONAL_ACTION_FIELDS,
	OWN_ACTION_FIELDS,
	CONTROL_BRANCH_CONDITIONS,
	CONTROL_THRESHOLD_MAXIMA,
	BLOCK_FACES,
	MAX_CONVERSATION_LENGTH,
	MAX_COMMAND_ID_LENGTH,
	MAX_DESIRED_STATE_LENGTH,
	MAX_DURATION_MS,
	MAX_IDENTIFIER_LENGTH,
	MAX_MOVEMENT_TOLERANCE,
	MAX_PROVENANCE_TEXT_LENGTH,
	MAX_REASON_CODE_LENGTH,
	MAX_TARGET_ID_LENGTH,
	MAX_VOICE_TEXT_LENGTH,
	MIN_DURATION_MS,
	MIN_MOVEMENT_TOLERANCE,
} from './constants.mjs';
import { boxProblem } from './clear-orders.mjs';
import { LIGHT_MAX_RADIUS } from './light-orders.mjs';
import { getSwitch } from './switches.mjs';

const ACTION_TYPES = new Set(Object.keys(ACTION_FIELDS));
const FACES = new Set(BLOCK_FACES);
const TRUSTED_ACTIONS = new WeakSet();
export const MAX_ACTION_ARGUMENT_BYTES = 32_768;
const INTEGER_MIN = -2_147_483_648;
const INTEGER_MAX = 2_147_483_647;

export class ValidationError extends Error {
	constructor(code, message) {
		super(message);
		this.name = 'ValidationError';
		this.code = code;
	}
}

export function validateAction(value) {
	if (value !== null && typeof value === 'object' && TRUSTED_ACTIONS.has(value)) return value;
	const action = structuredClone(requireObject(value, 'action'));
	const type = requireText(action.type, 'action.type', MAX_REASON_CODE_LENGTH);
	if (!ACTION_TYPES.has(type)) throw invalid('UNKNOWN_ACTION', `Unsupported action '${type}'`);
	const optionalFields = OPTIONAL_ACTION_FIELDS[type] ?? [];
	const requiredFields = ACTION_FIELDS[type].filter((field) => !optionalFields.includes(field));
	requireKeys(action, ['type', ...ACTION_FIELDS[type], ...(OWN_ACTION_FIELDS[type] ?? [])], 'action', ['type', ...requiredFields]);

	if (['travel_to', 'dig_to'].includes(type) && ['boundaryX', 'boundaryZ', 'boundaryRadius'].some((key) => action[key] !== undefined)) {
		requireFiniteRange(action.boundaryX, 'action.boundaryX', -30_000_000, 30_000_000);
		requireFiniteRange(action.boundaryZ, 'action.boundaryZ', -30_000_000, 30_000_000);
		requireFiniteRange(action.boundaryRadius, 'action.boundaryRadius', 1, 10_000);
	}
	switch (type) {
		case 'move_to':
			// One default for every caller: sprint is on unless the caller says otherwise.
			if (action.sprint === undefined) action.sprint = true;
			requireCoordinates(action, false, 'action');
			requireFiniteRange(action.tolerance, 'action.tolerance', MIN_MOVEMENT_TOLERANCE, MAX_MOVEMENT_TOLERANCE);
			requireBoolean(action.sprint, 'action.sprint');
			break;
		case 'control':
			requireFiniteRange(action.forward, 'action.forward', -1, 1);
			requireFiniteRange(action.strafe, 'action.strafe', -1, 1);
			for (const field of ['jump', 'sneak', 'sprint', 'attack', 'use']) requireBoolean(action[field], `action.${field}`);
			requireFiniteRange(action.yaw, 'action.yaw', -180, 180);
			requireFiniteRange(action.pitch, 'action.pitch', -90, 90);
			requireIntRange(action.selectedSlot, 'action.selectedSlot', 0, 8);
			requireOneOf(action.hand, 'action.hand', ['main', 'off']);
			requireIntRange(action.ticks, 'action.ticks', 1, 200);
			if (action.instantLook !== undefined) requireBoolean(action.instantLook, 'action.instantLook');
			break;
		case 'control_sequence':
			if (!Array.isArray(action.frames) || action.frames.length < 1 || action.frames.length > 64) throw invalid('INVALID_FIELD', 'action.frames must contain 1 to 64 frames');
			requireIntRange(action.maxTicks, 'action.maxTicks', 1, 2000);
			for (const frame of action.frames) {
				requireObject(frame, 'frame');
				requireKeys(frame, [...ACTION_FIELDS.control, 'branches'], 'frame',
					ACTION_FIELDS.control.filter((field) => !OPTIONAL_ACTION_FIELDS.control.includes(field)));
				const { branches, ...input } = frame;
				validateAction({ type: 'control', ...input });
				if (branches === undefined) continue;
				if (!Array.isArray(branches) || branches.length > 16) throw invalid('INVALID_FIELD', 'frame.branches must contain at most 16 conditions');
				for (const branch of branches) {
					requireObject(branch, 'branch');
					requireKeys(branch, ['condition', 'value', 'nextFrame'], 'branch');
					requireOneOf(branch.condition, 'branch.condition', Object.keys(CONTROL_BRANCH_CONDITIONS));
					if (CONTROL_BRANCH_CONDITIONS[branch.condition] === 'number') requireFiniteRange(branch.value, 'branch.value', 0, CONTROL_THRESHOLD_MAXIMA[branch.condition]);
					else requireBoolean(branch.value, 'branch.value');
					requireIntRange(branch.nextFrame, 'branch.nextFrame', 0, action.frames.length);
				}
			}
			break;
		case 'navigate_to':
			requireCoordinates(action, false, 'action');
			requireFiniteRange(action.tolerance, 'action.tolerance', MIN_MOVEMENT_TOLERANCE, MAX_MOVEMENT_TOLERANCE);
			requireBoolean(action.sprint, 'action.sprint');
			requireDuration(action.timeoutMs, 'action.timeoutMs');
			break;
		case 'travel_to': {
			validateDigContinuation(action);
			const position = action.x !== undefined || action.z !== undefined;
			const heading = action.yaw !== undefined || action.distance !== undefined;
			if (position === heading) throw invalid('INVALID_FIELD', 'travel_to needs either x and z (y optional) or yaw and distance');
			if (position) {
				requireFiniteRange(action.x, 'action.x', -30_000_000, 30_000_000);
				requireFiniteRange(action.z, 'action.z', -30_000_000, 30_000_000);
				if (action.y !== undefined) requireFiniteRange(action.y, 'action.y', -2_048, 2_048);
			} else {
				if (action.y !== undefined) throw invalid('INVALID_FIELD', 'travel_to by heading takes no y');
				requireFiniteRange(action.yaw, 'action.yaw', -180, 180);
				requireFiniteRange(action.distance, 'action.distance', 1, 10_000);
			}
			if (action.tolerance !== undefined) requireFiniteRange(action.tolerance, 'action.tolerance', 1, 64);
			if (action.build !== undefined) requireBoolean(action.build, 'action.build');
   if (action.retrace !== undefined) requireBoolean(action.retrace, 'action.retrace');
   if (action.dimension !== undefined) { requireText(action.dimension, 'action.dimension', MAX_IDENTIFIER_LENGTH); if (action.retrace !== true) throw invalid('INVALID_FIELD', 'dimension requires retrace:true'); }
   if (action.retrace === true) { if (!position) throw invalid('INVALID_FIELD', 'retrace needs x,y,z, not a heading'); requireFiniteRange(action.y, 'action.y', -2_048, 2_048); }
			if (action.stopWhenSeen !== undefined) requireText(action.stopWhenSeen, 'action.stopWhenSeen', MAX_IDENTIFIER_LENGTH);
			if (action.minHealth !== undefined) requireFiniteRange(action.minHealth, 'action.minHealth', 0, 20);
			if (action.fightThrough !== undefined) {
				requireBoolean(action.fightThrough, 'action.fightThrough');
				// travel.retraceFightThrough (default off) lets the walking legs of a retrace fight through.
				if (action.fightThrough && action.retrace === true && !getSwitch('travel.retraceFightThrough').value) throw invalid('INVALID_FIELD', 'fightThrough does not apply to retrace:true');
			}
			if (action.timeoutMs !== undefined) requireDuration(action.timeoutMs, 'action.timeoutMs');
			break;
		}
		case 'look_at':
			requireCoordinates(action, false, 'action');
			break;
		case 'build_shelter':
			requireCoordinates(action, true, 'action');
			requireOneOf(action.opening, 'action.opening', ['north', 'south', 'east', 'west']);
			requireText(action.itemId, 'action.itemId', MAX_IDENTIFIER_LENGTH);
			if (action.roof !== undefined) requireBoolean(action.roof, 'action.roof');
			requireDuration(action.timeoutMs, 'action.timeoutMs');
			break;
		case 'dig_to': {
			// A staircase needs the target y; a tunnel needs a target x/z or a heading.
			const pattern = action.pattern ?? 'stairs_down';
			requireOneOf(pattern, 'action.pattern', ['stairs_down', 'steep_down', 'stairs_up', 'tunnel', 'shaft']);
			if (action.y !== undefined) requireIntRange(action.y, 'action.y', -2_048, 2_048);
			if (action.x !== undefined) requireIntRange(action.x, 'action.x', -30_000_000, 30_000_000);
			if (action.z !== undefined) requireIntRange(action.z, 'action.z', -30_000_000, 30_000_000);
			if (action.heading !== undefined) requireOneOf(action.heading, 'action.heading', ['north', 'south', 'east', 'west']);
			if (action.maxBlocks !== undefined) requireIntRange(action.maxBlocks, 'action.maxBlocks', 1, 4_096);
			validateDigContinuation(action);
			if (action.maxShaftY !== undefined) requireIntRange(action.maxShaftY, 'action.maxShaftY', -2_048, 2_048);
			if (action.stopWhenSeen !== undefined) requireText(action.stopWhenSeen, 'action.stopWhenSeen', MAX_IDENTIFIER_LENGTH);
			if (pattern !== 'tunnel' && action.y === undefined) throw invalid('MISSING_FIELD', `action.y is required for ${pattern}`);
			if (pattern === 'tunnel' && action.x === undefined && action.z === undefined && action.heading === undefined) throw invalid('MISSING_FIELD', 'a tunnel needs action.x, action.z or action.heading');
			requireDuration(action.timeoutMs, 'action.timeoutMs');
			break;
		}
		case 'cast_obsidian':
			requireCoordinates(action, true, 'action');
			if (action.axis !== undefined) requireOneOf(action.axis, 'action.axis', ['x', 'z']);
			if (action.frame !== undefined) requireBoolean(action.frame, 'action.frame');
			if (action.resume !== undefined) requireBoolean(action.resume, 'action.resume');
			if (action.resume === true) {
				if (action.frame !== true) throw invalid('INVALID_FIELD', 'action.resume:true requires frame:true');
				requireOneOf(action.axis, 'action.axis', ['x', 'z']);
			}
			if (action.count !== undefined) requireIntRange(action.count, 'action.count', 1, 64);
			requireDuration(action.timeoutMs, 'action.timeoutMs');
			break;
		case 'mine_vein':
			requireCoordinates(action, true, 'action');
			if (action.maxBlocks !== undefined) requireIntRange(action.maxBlocks, 'action.maxBlocks', 1, 64);
			requireItemIds(action, 'keep');
			requireDuration(action.timeoutMs, 'action.timeoutMs');
			break;
		case 'rest':
		case 'escape':
			requireDuration(action.timeoutMs, 'action.timeoutMs');
			break;
		case 'build':
			requireOneOf(action.structure, 'action.structure', ['nether_portal', 'pillar', 'bridge', 'shelter']);
			if (action.x !== undefined || action.y !== undefined || action.z !== undefined) requireCoordinates(action, true, 'action');
			if (action.itemId !== undefined) requireText(action.itemId, 'action.itemId', MAX_IDENTIFIER_LENGTH);
			if (action.size !== undefined) requireIntRange(action.size, 'action.size', 1, 64);
			requireDuration(action.timeoutMs, 'action.timeoutMs');
			break;
		case 'barter_until':
			requireText(action.itemId, 'action.itemId', MAX_IDENTIFIER_LENGTH);
			requireIntRange(action.count, 'action.count', 1, 64);
			requireDuration(action.timeoutMs, 'action.timeoutMs');
			break;
		case 'attack':
			requireTargetId(action.targetId, 'action.targetId');
			requireDuration(action.timeoutMs, 'action.timeoutMs');
			break;
		case 'fight_until':
			requireText(action.mob, 'action.mob', MAX_IDENTIFIER_LENGTH);
			requireText(action.untilItem, 'action.untilItem', MAX_IDENTIFIER_LENGTH);
			requireIntRange(action.untilCount, 'action.untilCount', 1, 2_304);
			if (action.weapon !== undefined) {
				const weapon = requireText(action.weapon, 'action.weapon', MAX_IDENTIFIER_LENGTH);
				if (/^(?:minecraft:)?(?:wooden|stone|copper|iron|golden|diamond|netherite)_(?:sword|axe)$/.test(weapon) || weapon === 'axe') action.weapon = 'sword';
				else if (weapon === 'minecraft:bow') action.weapon = 'bow';
				requireOneOf(action.weapon, 'action.weapon', ['auto', 'bow', 'sword']);
			}
			if (action.collect !== undefined) requireBoolean(action.collect, 'action.collect');
			if (action.pursue !== undefined) requireBoolean(action.pursue, 'action.pursue');
			if (action.sneak !== undefined) requireBoolean(action.sneak, 'action.sneak');
			if (action.fleeAtHealth !== undefined) requireFiniteRange(action.fleeAtHealth, 'action.fleeAtHealth', 0, 2048);
			if (['x', 'y', 'z'].some((key) => action[key] !== undefined)) requireCoordinates(action, false, 'action');
			if (action.radius !== undefined) requireFiniteRange(action.radius, 'action.radius', 2, 48);
			if (action.roof !== undefined) requireBoolean(action.roof, 'action.roof');
			// 180 s by default, like a player's few minutes at a spawner; the protocol caps durations at 600 s. An enderman pearl
			// hunt gets 540 s (find's default, under the 600 s a provider holds a call): in a warped forest it walks on when quiet.
			if (action.timeoutMs === undefined) action.timeoutMs = action.mob === 'minecraft:enderman' && action.untilItem === 'minecraft:ender_pearl' ? 540_000 : 180_000;
			requireDuration(action.timeoutMs, 'action.timeoutMs');
			break;
		case 'fight_target':
			if (action.pursue !== undefined) requireBoolean(action.pursue, 'action.pursue');
			if (action.sneak !== undefined) requireBoolean(action.sneak, 'action.sneak');
			if (action.shield !== undefined) requireBoolean(action.shield, 'action.shield');
			if (action.collect !== undefined) requireBoolean(action.collect, 'action.collect');
			requireTargetId(action.targetId, 'action.targetId');
			if (action.desiredRange !== undefined) requireFiniteRange(action.desiredRange, 'action.desiredRange', 1, 6);
			if (action.fleeAtHealth !== undefined) requireFiniteRange(action.fleeAtHealth, 'action.fleeAtHealth', 0, 2048);
			if (action.continueWithAttackers !== undefined) requireBoolean(action.continueWithAttackers, 'action.continueWithAttackers');
			// The model picks the policy; Minecraft only applies it. named (default) never switches by itself.
			// Players are never follow-through or policy candidates unless the model opts in.
			if (action.includePlayers !== undefined) requireBoolean(action.includePlayers, 'action.includePlayers');
			if (action.targetPolicy !== undefined) requireOneOf(action.targetPolicy, 'action.targetPolicy', ['named', 'highest_risk', 'nearest_attacker']);
			requireUntilCount(action);
			requireDuration(action.timeoutMs, 'action.timeoutMs');
			break;
		case 'flee_from':
			requireTargetId(action.targetId, 'action.targetId');
			requireFiniteRange(action.distance, 'action.distance', 1, 64);
			requireDuration(action.timeoutMs, 'action.timeoutMs');
			break;
		case 'follow_entity':
			requireText(action.targetSelector, 'action.targetSelector', MAX_IDENTIFIER_LENGTH);
			requireFiniteRange(action.distance, 'action.distance', 1, 64);
			requireDuration(action.timeoutMs, 'action.timeoutMs');
			break;
		case 'give_item':
			requireText(action.targetSelector, 'action.targetSelector', MAX_IDENTIFIER_LENGTH);
			requireText(action.itemId, 'action.itemId', MAX_IDENTIFIER_LENGTH);
			if (action.count !== undefined) requireIntRange(action.count, 'action.count', 1, 2304);
			requireDuration(action.timeoutMs, 'action.timeoutMs');
			break;
		case 'clear_box': {
			requireCoordinates(action, true, 'action');
			requireCoordinates({ x: action.toX, y: action.toY, z: action.toZ }, true, 'action.to');
			const problem = boxProblem([action.x, action.y, action.z], [action.toX, action.toY, action.toZ]);
			if (problem) throw invalid('OUT_OF_RANGE', problem);
			requireItemIds(action, 'only');
			requireDuration(action.timeoutMs, 'action.timeoutMs');
			break;
		}
		case 'fetch_things':
			requireText(action.targetSelector, 'action.targetSelector', MAX_IDENTIFIER_LENGTH);
			requireCoordinates(action, true, 'action');
			requireDuration(action.timeoutMs, 'action.timeoutMs');
			break;
		case 'light_area':
			requireCoordinates(action, true, 'action');
			if (action.radius !== undefined) requireIntRange(action.radius, 'action.radius', 1, LIGHT_MAX_RADIUS);
			requireDuration(action.timeoutMs, 'action.timeoutMs');
			break;
		case 'guard':
			if ((action.targetSelector === undefined) === (action.x === undefined)) throw invalid('INVALID_FIELD', 'guard needs either targetSelector or x, y and z');
			if (action.targetSelector !== undefined) requireText(action.targetSelector, 'action.targetSelector', MAX_IDENTIFIER_LENGTH);
			else requireCoordinates(action, true, 'action');
			requireDuration(action.timeoutMs, 'action.timeoutMs');
			break;
		case 'transfer_container':
			requireCoordinates(action, true, 'action');
			requireOneOf(action.sourceKind, 'action.sourceKind', ['player', 'container']);
			requireIntRange(action.sourceSlot, 'action.sourceSlot', 0, INTEGER_MAX);
			requireOneOf(action.destinationKind, 'action.destinationKind', ['player', 'container']);
			requireIntRange(action.destinationSlot, 'action.destinationSlot', 0, INTEGER_MAX);
			requireIntRange(action.count, 'action.count', 1, 64);
			requireText(action.expectedItemId, 'action.expectedItemId', MAX_IDENTIFIER_LENGTH);
			requireDuration(action.timeoutMs, 'action.timeoutMs');
			break;
		case 'craft_inventory':
			requireText(action.recipeId, 'action.recipeId', MAX_IDENTIFIER_LENGTH);
			requireIntRange(action.count, 'action.count', 1, 64);
			requireDuration(action.timeoutMs, 'action.timeoutMs');
			break;
		case 'craft_table':
			requireText(action.recipeId, 'action.recipeId', MAX_IDENTIFIER_LENGTH);
			requireCoordinates(action, true, 'action');
			requireIntRange(action.count, 'action.count', 1, 64);
			requireDuration(action.timeoutMs, 'action.timeoutMs');
			break;
		case 'furnace_transaction':
			requireCoordinates(action, true, 'action');
			requireOneOf(action.operation, 'action.operation', ['load', 'insert_input', 'insert_fuel', 'take_output']);
			if (action.operation !== 'take_output' || action.inventorySlot !== undefined) {
				requireIntRange(action.inventorySlot, 'action.inventorySlot', 0, 35);
				requireIntRange(action.count, 'action.count', 1, 64);
				requireText(action.expectedItemId, 'action.expectedItemId', MAX_IDENTIFIER_LENGTH);
			} else if (action.count !== undefined || action.expectedItemId !== undefined) {
				throw new ValidationError('INVALID_ACTION', 'take_output needs either no stack fields (take all) or inventorySlot, count and expectedItemId together');
			}
			if (action.operation === 'load') {
				requireIntRange(action.fuelSlot, 'action.fuelSlot', 0, 35);
				requireIntRange(action.fuelCount, 'action.fuelCount', 1, 64);
				requireText(action.expectedFuelItemId, 'action.expectedFuelItemId', MAX_IDENTIFIER_LENGTH);
				if (action.fuelSlot === action.inventorySlot) throw new ValidationError('INVALID_ACTION', 'Input and fuel must use different inventory slots');
			} else if (['fuelSlot', 'fuelCount', 'expectedFuelItemId'].some(field => action[field] !== undefined)) {
				throw new ValidationError('INVALID_ACTION', 'Fuel fields require operation load');
			}
			requireDuration(action.timeoutMs, 'action.timeoutMs');
			break;
		case 'equip_item':
			requireIntRange(action.sourceSlot, 'action.sourceSlot', 0, 35);
			requireOneOf(action.targetSlot, 'action.targetSlot', ['head', 'chest', 'legs', 'feet', 'offhand']);
			requireText(action.expectedItemId, 'action.expectedItemId', MAX_IDENTIFIER_LENGTH);
			break;
		case 'select_tool':
			requireIntRange(action.sourceSlot, 'action.sourceSlot', 0, 35);
			requireIntRange(action.hotbarSlot, 'action.hotbarSlot', 0, 8);
			requireText(action.expectedItemId, 'action.expectedItemId', MAX_IDENTIFIER_LENGTH);
			requireIntRange(action.minRemainingDurability, 'action.minRemainingDurability', 0, INTEGER_MAX);
			break;
		case 'block_with_shield':
			requireDuration(action.durationMs, 'action.durationMs');
			break;
		case 'use_ranged':
			requireTargetId(action.targetId, 'action.targetId');
			requireDuration(action.drawDurationMs, 'action.drawDurationMs');
			if (action.untilDead !== undefined) requireBoolean(action.untilDead, 'action.untilDead');
			// Count mode is the fight_until engine with the bow: its timeout is the run's (default 180 s, max 600 s).
			if (requireUntilCount(action)) {
				if (action.timeoutMs !== undefined) requireDuration(action.timeoutMs, 'action.timeoutMs');
				if (action.fleeAtHealth !== undefined) requireFiniteRange(action.fleeAtHealth, 'action.fleeAtHealth', 0, 2048);
				if (action.collect !== undefined) requireBoolean(action.collect, 'action.collect');
			} else if (action.untilDead === true) {
				if (action.timeoutMs === undefined) action.timeoutMs = 20_000;
				requireFiniteRange(action.timeoutMs, 'action.timeoutMs', 1, 60_000);
				if (!Number.isInteger(action.timeoutMs)) throw invalid('INVALID_FIELD', 'action.timeoutMs must be an integer');
				if (action.fleeAtHealth !== undefined) requireFiniteRange(action.fleeAtHealth, 'action.fleeAtHealth', 0, 2048);
				if (action.collect !== undefined) requireBoolean(action.collect, 'action.collect');
			} else {
				requireDuration(action.timeoutMs, 'action.timeoutMs');
				for (const field of ['fleeAtHealth', 'collect']) {
					if (action[field] !== undefined) throw invalid('INVALID_FIELD', `action.${field} applies only with untilDead:true`);
				}
			}
			if (action.trackTarget !== undefined) requireBoolean(action.trackTarget, 'action.trackTarget');
			if (['aimX', 'aimY', 'aimZ'].some((key) => action[key] !== undefined)) {
				for (const field of ['aimX', 'aimY', 'aimZ']) requireFiniteRange(action[field], `action.${field}`, -30_000_000, 30_000_000);
				if (action.trackTarget === true) throw invalid('INVALID_FIELD', 'Fixed aim and target tracking are mutually exclusive');
			}
			break;
		case 'select_item':
			requireText(action.itemId, 'action.itemId', MAX_IDENTIFIER_LENGTH);
			break;
		case 'use_item':
			if (['aimX', 'aimY', 'aimZ'].some(key => action[key] !== undefined)) {
				for (const field of ['aimX', 'aimY', 'aimZ']) requireFiniteRange(action[field], `action.${field}`, -30_000_000, 30_000_000);
			}
			if (action.mode !== undefined) requireOneOf(action.mode, 'action.mode', ['once', 'hold', 'inspect']);
			if (action.hand !== undefined) requireOneOf(action.hand, 'action.hand', ['main', 'off']);
			if (action.expectedItemId !== undefined) requireText(action.expectedItemId, 'action.expectedItemId', MAX_IDENTIFIER_LENGTH);
			if (action.acceptLavaRisk !== undefined) requireBoolean(action.acceptLavaRisk, 'action.acceptLavaRisk');
			requireDuration(action.durationMs, 'action.durationMs');
			break;
		case 'wait':
			requireDuration(action.durationMs, 'action.durationMs');
			break;
		case 'break_block':
			requireCoordinates(action, true, 'action');
			if (action.expectedBlockId !== undefined) {
				requireText(action.expectedBlockId, 'action.expectedBlockId', MAX_IDENTIFIER_LENGTH);
				if (action.expectedBlockId.endsWith(':air') || action.expectedBlockId === 'minecraft:cave_air' || action.expectedBlockId === 'minecraft:void_air') {
					throw invalid('INVALID_FIELD', 'action.expectedBlockId must identify a non-air block');
				}
			}
			requireDuration(action.timeoutMs, 'action.timeoutMs');
			if (action.acceptLavaRisk !== undefined) requireBoolean(action.acceptLavaRisk, 'action.acceptLavaRisk');
			break;
		case 'pick_up_item':
			requireTargetId(action.targetSelector, 'action.targetSelector', 'item');
			requireItemIds(action, 'keep');
			if (action.timeoutMs !== undefined) requireDuration(action.timeoutMs, 'action.timeoutMs');
			break;
		case 'place_block':
			if (action.faceMode !== undefined) requireOneOf(action.faceMode, 'action.faceMode', ['preferred', 'strict']);
			requireCoordinates(action, true, 'action');
			if (!FACES.has(action.face)) throw invalid('INVALID_FIELD', `action.face must be one of ${BLOCK_FACES.join(', ')}`);
			requireText(action.itemId, 'action.itemId', MAX_IDENTIFIER_LENGTH);
			if (action.desiredState !== undefined && action.desiredState !== null) {
				requireText(action.desiredState, 'action.desiredState', MAX_DESIRED_STATE_LENGTH);
			}
			break;
		case 'chat':
			requireCodePointText(action.message, 'action.message', MAX_CONVERSATION_LENGTH);
			{
				const audience = action.audience ?? 'public';
				requireOneOf(audience, 'action.audience', ['public', 'direct', 'proximity']);
				if (audience === 'proximity') requireCodePointText(action.message, 'action.message', MAX_VOICE_TEXT_LENGTH);
				if (audience === 'direct') requireTargetId(action.recipientId, 'action.recipientId', 'player');
				else if (action.recipientId !== undefined && action.recipientId !== null) {
					throw invalid('INVALID_FIELD', 'action.recipientId is only valid for direct chat');
				}
			}
			break;
		case 'interact_block':
			validateHitOffsets(action, 0, 1);
			requireCoordinates(action, true, 'action');
			if (!FACES.has(action.face)) throw invalid('INVALID_FIELD', `action.face must be one of ${BLOCK_FACES.join(', ')}`);
			requireOneOf(action.hand, 'action.hand', ['main', 'off']);
			requireText(action.expectedItemId, 'action.expectedItemId', MAX_IDENTIFIER_LENGTH);
			if (action.acceptLavaRisk !== undefined) requireBoolean(action.acceptLavaRisk, 'action.acceptLavaRisk');
			break;
		case 'interact_entity':
			validateHitOffsets(action, -16, 16);
			requireTargetId(action.targetId, 'action.targetId');
			requireOneOf(action.hand, 'action.hand', ['main', 'off']);
			requireText(action.expectedItemId, 'action.expectedItemId', MAX_IDENTIFIER_LENGTH);
			break;
		case 'dismount':
		case 'start_fall_flying':
		case 'wake_up':
			break;
		case 'set_flight':
			requireBoolean(action.enabled, 'action.enabled');
			break;
		case 'write_sign':
			requireCoordinates(action, true, 'action');
			requireBoolean(action.front, 'action.front');
			for (const field of ['lines', 'expectedLines']) {
				if (!Array.isArray(action[field]) || action[field].length !== 4 || action[field].some((line) => typeof line !== 'string' || line.length > 384)) throw invalid('INVALID_FIELD', `${field} requires four lines of at most 384 characters`);
			}
			break;
		case 'edit_book':
			if (![0, 1, 2, 3, 4, 5, 6, 7, 8, 40].includes(action.slot)) throw invalid('INVALID_FIELD', 'Book must be in hotbar or offhand');
			if (!Array.isArray(action.pages) || action.pages.length > 100 || action.pages.some((page) => typeof page !== 'string' || page.length > 1024)) throw invalid('INVALID_FIELD', 'Book supports at most 100 pages of 1024 characters');
			if (action.title !== undefined) requireText(action.title, 'action.title', 32);
			requireText(action.expectedFingerprint, 'action.expectedFingerprint', 256);
			break;
		case 'menu_click':
		case 'menu_close':
		case 'beacon_effects':
			requireText(action.menuId, 'action.menuId', MAX_IDENTIFIER_LENGTH);
			requireIntRange(action.containerId, 'action.containerId', 0, INTEGER_MAX);
			requireIntRange(action.stateId, 'action.stateId', 0, INTEGER_MAX);
			if (type === 'beacon_effects') {
				requireText(action.primaryEffectId, 'action.primaryEffectId', MAX_IDENTIFIER_LENGTH);
				requireText(action.secondaryEffectId, 'action.secondaryEffectId', MAX_IDENTIFIER_LENGTH);
			}
			if (type === 'menu_click') {
				requireIntRange(action.slot, 'action.slot', -999, 255);
				if (action.slot < 0 && action.slot !== -999) throw invalid('INVALID_FIELD', 'action.slot must be -999 or a nonnegative slot');
				requireIntRange(action.button, 'action.button', 0, 40);
				requireOneOf(action.clickType, 'action.clickType', ['PICKUP', 'QUICK_MOVE', 'SWAP', 'CLONE', 'THROW', 'QUICK_CRAFT', 'PICKUP_ALL']);
				requireText(action.expectedItemId, 'action.expectedItemId', MAX_IDENTIFIER_LENGTH);
				requireIntRange(action.expectedCount, 'action.expectedCount', 0, INTEGER_MAX);
				if (action.expectedFingerprint !== undefined && (typeof action.expectedFingerprint !== 'string' || action.expectedFingerprint.length > 256)) throw invalid('INVALID_FIELD', 'Invalid stack fingerprint');
			}
			break;
		case 'menu_transfer':
			validateOptionalMenuSession(action);
			requireText(action.menuId, 'action.menuId', MAX_IDENTIFIER_LENGTH);
			requireIntRange(action.sourceSlot, 'action.sourceSlot', 0, 255);
			requireIntRange(action.destinationSlot, 'action.destinationSlot', 0, 255);
			requireIntRange(action.count, 'action.count', 1, 64);
			requireText(action.expectedItemId, 'action.expectedItemId', MAX_IDENTIFIER_LENGTH);
			requireDuration(action.timeoutMs, 'action.timeoutMs');
			break;
		case 'menu_button':
			validateOptionalMenuSession(action);
			requireText(action.menuId, 'action.menuId', MAX_IDENTIFIER_LENGTH);
			requireIntRange(action.buttonId, 'action.buttonId', 0, 255);
			requireDuration(action.timeoutMs, 'action.timeoutMs');
			break;
		case 'anvil_rename':
			validateOptionalMenuSession(action);
			requireText(action.menuId, 'action.menuId', MAX_IDENTIFIER_LENGTH);
			requireText(action.name, 'action.name', 50);
			requireDuration(action.timeoutMs, 'action.timeoutMs');
			break;
		case 'set_door':
			requireCoordinates(action, true, 'action');
			requireBoolean(action.open, 'action.open');
			break;
		case 'drop_item':
			requireInt32(action.slot, 'action.slot');
			requireInt32(action.count, 'action.count');
			if (action.slot < 0 || action.slot > 35) throw invalid('INVALID_FIELD', 'action.slot must be between 0 and 35');
			if (action.count < 1 || action.count > 64) throw invalid('INVALID_FIELD', 'action.count must be between 1 and 64');
			break;
	}
	const { type: ignoredType, ...argumentsOnly } = action;
	const encodedArguments = JSON.stringify(argumentsOnly).replace(/\u2028/g, '\\u2028').replace(/\u2029/g, '\\u2029');
	if (Buffer.byteLength(encodedArguments, 'utf8') > MAX_ACTION_ARGUMENT_BYTES) {
		throw invalid('ACTION_ARGUMENTS_TOO_LARGE', `Action arguments exceed ${MAX_ACTION_ARGUMENT_BYTES} serialized UTF-8 bytes`);
	}
	const normalized = deepFreeze(action);
	TRUSTED_ACTIONS.add(normalized);
	return normalized;
}

function validateHitOffsets(action, minimum, maximum) {
	const present = ['hitX', 'hitY', 'hitZ'].filter((field) => action[field] !== undefined);
	if (present.length !== 0 && present.length !== 3) throw invalid('INVALID_FIELD', 'hitX, hitY and hitZ must be supplied together');
	for (const field of present) requireFiniteRange(action[field], `action.${field}`, minimum, maximum);
}

function validateOptionalMenuSession(action) {
	if ((action.containerId === undefined) !== (action.stateId === undefined)) throw invalid('INVALID_FIELD', 'containerId and stateId must be supplied together');
	if (action.containerId === undefined) return;
	for (const field of ['containerId', 'stateId']) requireIntRange(action[field], field, 0, INTEGER_MAX);
}

function requireCoordinates(value, integral, path) {
	for (const field of ['x', 'y', 'z']) {
		if (integral) requireInt32(value[field], `${path}.${field}`);
		else requireFinite(value[field], `${path}.${field}`);
	}
}

function requireDuration(value, path) {
	if (!Number.isSafeInteger(value) || value < MIN_DURATION_MS || value > MAX_DURATION_MS) throw invalid('OUT_OF_RANGE', `${path} must be an integer between ${MIN_DURATION_MS} and ${MAX_DURATION_MS}`);
}

function requireObject(value, path) {
	if (value === null || typeof value !== 'object' || Array.isArray(value)
			|| ![Object.prototype, null].includes(Object.getPrototypeOf(value))) throw invalid('INVALID_FIELD', `${path} must be an object`);
	return value;
}

/** Names like nearest_item are not targets; the message says what is (kind: entity, item or player). */
function requireTargetId(value, path, kind = 'entity') {
	requireText(value, path, MAX_TARGET_ID_LENGTH);
	if (!/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(value)) {
		throw invalid('INVALID_FIELD', `${path} must be a seen ${kind}'s stableId (a UUID), not ${JSON.stringify(value.slice(0, 48))}`);
	}
}

function requireKeys(value, expected, path, required = expected) {
	const allowed = new Set(expected);
	for (const key of Object.keys(value)) if (!allowed.has(key)) throw invalid('UNKNOWN_FIELD', `Unknown field '${path === 'message' || path === 'action' ? key : `${path}.${key}`}'`);
	for (const key of required) if (!Object.hasOwn(value, key)) throw invalid('MISSING_FIELD', `Required field '${path}.${key}' is missing`);
}

export function validateActionCommandPayload(value) {
	const command = requireObject(value, 'action_command');
	requireKeys(
		command,
		['goalRevision', 'actionId', 'action', 'provenance'],
		'action_command',
		['goalRevision', 'actionId', 'action', 'provenance'],
	);
	requireNonNegativeSafeInteger(command.goalRevision, 'goalRevision');
	const normalized = {
		goalRevision: command.goalRevision,
		actionId: requireText(command.actionId, 'actionId', MAX_COMMAND_ID_LENGTH),
		action: validateAction(command.action),
		provenance: validateActionProvenance(command.provenance),
	};
	return deepFreeze(normalized);
}

export function validateActionProvenance(value) {
	const provenance = requireObject(value, 'provenance');
	if (provenance.watcherId !== undefined && provenance.traceId === undefined) {
		throw invalid('MISSING_FIELD', 'Required field provenance.traceId is missing for watcher provenance');
	}
	requireKeys(
		provenance,
		['provider', 'model', 'reasoningEffort', 'serviceTier', 'programId', 'programVersion', 'sourceStepId', 'eventSequence', 'traceId', 'watcherId', 'issuer'],
		'provenance',
		['provider', 'model', 'reasoningEffort', 'serviceTier', 'programId', 'programVersion', 'sourceStepId', 'eventSequence'],
	);
	requirePositiveSafeInteger(provenance.programVersion, 'provenance.programVersion');
	requireNonNegativeSafeInteger(provenance.eventSequence, 'provenance.eventSequence');
	return deepFreeze({
		provider: requireText(provenance.provider, 'provenance.provider', MAX_PROVENANCE_TEXT_LENGTH),
		model: requireText(provenance.model, 'provenance.model', MAX_PROVENANCE_TEXT_LENGTH),
		reasoningEffort: requireText(provenance.reasoningEffort, 'provenance.reasoningEffort', MAX_PROVENANCE_TEXT_LENGTH),
		serviceTier: requireText(provenance.serviceTier, 'provenance.serviceTier', MAX_PROVENANCE_TEXT_LENGTH),
		programId: requireText(provenance.programId, 'provenance.programId', MAX_PROVENANCE_TEXT_LENGTH),
		programVersion: provenance.programVersion,
		sourceStepId: requireText(provenance.sourceStepId, 'provenance.sourceStepId', MAX_PROVENANCE_TEXT_LENGTH),
		eventSequence: provenance.eventSequence,
		...(provenance.traceId === undefined ? {} : { traceId: requireTraceId(provenance.traceId) }),
		...(provenance.watcherId === undefined ? {} : { watcherId: requireText(provenance.watcherId, 'provenance.watcherId', 128) }),
		...(provenance.issuer === undefined ? {} : { issuer: requireIssuer(provenance.issuer) }),
	});
}

/** Who issued a command, recorded for audits (never inferred from the programId prefix). */
export const ACTION_ISSUERS = Object.freeze(['model', 'skill_leg', 'guard']);

function requireIssuer(value) {
	if (!ACTION_ISSUERS.includes(value)) throw invalid('INVALID_FIELD', `provenance.issuer must be one of ${ACTION_ISSUERS.join(', ')}`);
	return value;
}

function requireTraceId(value) {
	const traceId = requireText(value, 'provenance.traceId', MAX_PROVENANCE_TEXT_LENGTH);
	if (Buffer.byteLength(traceId, 'utf8') > 128) throw invalid('OUT_OF_RANGE', 'provenance.traceId must contain at most 128 UTF-8 bytes');
	if ([...traceId].some((character) => /[\u0000-\u001f\u007f]/u.test(character))) throw invalid('INVALID_FIELD', 'provenance.traceId contains control characters');
	return traceId;
}

function requireText(value, path, maximum, emptyAllowed = false) {
	if (typeof value !== 'string') throw invalid('INVALID_FIELD', `${path} must be a string`);
	if (!emptyAllowed && isProtocolBlank(value)) throw invalid('INVALID_FIELD', `${path} must not be blank`);
	if (value.length > maximum) throw invalid('OUT_OF_RANGE', `${path} must contain at most ${maximum} characters`);
	return value;
}

function requireCodePointText(value, path, maximum) {
	if (typeof value !== 'string') throw invalid('INVALID_FIELD', `${path} must be a string`);
	if (isProtocolBlank(value)) throw invalid('INVALID_FIELD', `${path} must not be blank`);
	if ([...value].length > maximum) throw invalid('OUT_OF_RANGE', `${path} must contain at most ${maximum} code points`);
	return value;
}

function isProtocolBlank(value) {
	return [...value].every((character) => isProtocolWhitespace(character.codePointAt(0)));
}

function isProtocolWhitespace(codePoint) {
	return (codePoint >= 0x0009 && codePoint <= 0x000d)
		|| (codePoint >= 0x001c && codePoint <= 0x0020)
		|| codePoint === 0x00a0
		|| codePoint === 0x1680
		|| (codePoint >= 0x2000 && codePoint <= 0x200a)
		|| codePoint === 0x2028
		|| codePoint === 0x2029
		|| codePoint === 0x202f
		|| codePoint === 0x205f
		|| codePoint === 0x3000
		|| codePoint === 0xfeff;
}

function deepFreeze(value) {
	if (value === null || typeof value !== 'object' || Object.isFrozen(value)) return value;
	for (const child of Object.values(value)) deepFreeze(child);
	return Object.freeze(value);
}

/** fight_target / use_ranged count mode: untilItem and untilCount together (roof needs them); true when present. */
function requireUntilCount(action) {
	// single:true keeps a call on a plan-counted mob to one target (no count mode from the plan); the coordinator strips it.
	if (action.single !== undefined) {
		requireBoolean(action.single, 'action.single');
		if (action.single && action.untilItem !== undefined) throw invalid('INVALID_FIELD', 'action.single and untilItem/untilCount exclude each other');
	}
	if ((action.untilItem === undefined) !== (action.untilCount === undefined)) throw invalid('INVALID_FIELD', 'action.untilItem and action.untilCount go together');
	if (action.roof !== undefined) {
		requireBoolean(action.roof, 'action.roof');
		// roof:false on a single-target fight keeps the open fight (no spawner hold wall-in for a blaze at a spawner).
		if (action.untilItem === undefined && action.roof) throw invalid('INVALID_FIELD', 'action.roof:true applies only with untilItem and untilCount');
	}
	if (action.untilItem === undefined) return false;
	requireText(action.untilItem, 'action.untilItem', MAX_IDENTIFIER_LENGTH);
	requireIntRange(action.untilCount, 'action.untilCount', 1, 2_304);
	return true;
}

function requireBoolean(value, path) {
	if (typeof value !== 'boolean') throw invalid('INVALID_FIELD', `${path} must be a boolean`);
}

function requireFinite(value, path) {
	if (typeof value !== 'number' || !Number.isFinite(value)) throw invalid('OUT_OF_RANGE', `${path} must be a finite number`);
}

function requireFiniteRange(value, path, minimum, maximum) {
	requireFinite(value, path);
	if (value < minimum || value > maximum) throw invalid('OUT_OF_RANGE', `${path} must be between ${minimum} and ${maximum}`);
}

function requireInt32(value, path) {
	if (!Number.isInteger(value) || value < INTEGER_MIN || value > INTEGER_MAX) throw invalid('OUT_OF_RANGE', `${path} must be a 32-bit integer`);
}

function requireIntRange(value, path, minimum, maximum) {
	requireInt32(value, path);
	if (value < minimum || value > maximum) throw invalid('OUT_OF_RANGE', `${path} must be between ${minimum} and ${maximum}`);
}

function requireOneOf(value, path, allowed) {
	if (typeof value !== 'string' || !allowed.includes(value)) throw invalid('INVALID_FIELD', `${path} must be one of ${allowed.join(', ')}`);
}

function requireSafeInteger(value, path) {
	if (!Number.isSafeInteger(value)) throw invalid('OUT_OF_RANGE', `${path} must be a safe integer`);
}

function requireNonNegativeSafeInteger(value, path) {
	requireSafeInteger(value, path);
	if (value < 0) throw invalid('OUT_OF_RANGE', `${path} must not be negative`);
}

function requirePositiveSafeInteger(value, path) {
	requireSafeInteger(value, path);
	if (value <= 0) throw invalid('OUT_OF_RANGE', `${path} must be positive`);
}

function invalid(code, message) {
	return new ValidationError(code, message);
}

function validateDigContinuation(action) {
	if (action.throughCaves !== undefined && ![true, false, 'small'].includes(action.throughCaves)) throw invalid('INVALID_FIELD', 'action.throughCaves must be false, true or small');
	if (action.sealFluids !== undefined) requireBoolean(action.sealFluids, 'action.sealFluids');
	requireItemIds(action, 'discard');
	requireItemIds(action, 'keep');
}

function requireItemIds(action, field) {
	const ids = action[field];
	if (ids === undefined) return;
	if (!Array.isArray(ids) || ids.length > 36) throw invalid('INVALID_FIELD', `action.${field} must be at most 36 item ids`);
	for (const id of ids) {
		requireText(id, `action.${field} item`, MAX_IDENTIFIER_LENGTH);
		if (!/^(?:[a-z0-9_.-]+:)?[a-z0-9_./-]+$/.test(id)) throw invalid('INVALID_FIELD', `${field} items must be item ids`);
	}
}
