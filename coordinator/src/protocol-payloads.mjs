// Checks the contents of every message type, both ways.

import { MAX_REFLEX_RULES } from './reflexes.mjs';
import {
	MAX_COMMAND_ID_LENGTH,
	MAX_CONVERSATION_LENGTH,
	MAX_GOAL_LENGTH,
	MAX_IDENTIFIER_LENGTH,
	MAX_PLANNER_GOAL_LENGTH,
	MAX_REASON_CODE_LENGTH,
	MAX_RESULT_MESSAGE_LENGTH,
	MAX_SUMMARY_LENGTH,
	defaultServiceTier,
} from './constants.mjs';
import { validateAction, validateActionCommandPayload } from './schema.mjs';
import { parseGoalSpec, parseGoalSpecProposal, parseGoalSpecRequest } from './goal-spec.mjs';
import { assertProviderServiceTier, normalizeProviderId } from './provider-identity.mjs';
import { validateRegisteredAgentContract } from './registered-agent-contract.mjs';
import { validateTaskPlan } from './live-task-view.mjs';
import {
	ProtocolV2Error,
	boolean,
	boundedArray,
	boundedCodePointText,
	boundedText,
	deepFreeze,
	exactKeys,
	finiteNumber,
	integer,
	isPlainObject,
	nonnegativeFiniteNumber,
	nonnegativeInteger,
	nullableBoolean,
	nullableBoundedText,
	nullableFiniteNumber,
	nullableIdentifier,
	nullableNonnegativeInteger,
	observedDetails,
	positiveInteger,
	requireIdentifier,
	requireTraceId,
	revision,
} from './protocol-checks.mjs';
import { MAX_MODEL_CAPABILITIES, blockTagDictionary, normalizeActionObservation, normalizeObservation } from './protocol-observation.mjs';

const MAX_COORDINATOR_CIRCUITS = 32;
export const TERMINAL_ACTION_STATES = new Set(['SUCCEEDED', 'FAILED', 'CANCELLED', 'TIMED_OUT']);
// The same blank characters as ConversationEvent.isBlank in Java, so neither side accepts what the other refuses.
const BLANK_CONVERSATION_TEXT = /^[\s\u001c-\u001f]*$/u;
const MAX_CATALOG_MODELS = 512;
/** The task view carries the selected agent's plan and events plus every agent's usage; Minecraft enforces the same bound. */
export const TASK_VIEW_MAX_BYTES = 49_152;
/**
 * planning_state.stepStatus: one line saying what the current step is doing, for the player's display. Minecraft
 * (MultiplexedServerBridge.STEP_STATUS_MAX_LENGTH) applies the same bound in UTF-16 units and the same sanitiser.
 */
export const STEP_STATUS_FIELD = 'stepStatus';
export const STEP_STATUS_MAX_LENGTH = 80;
/**
 * planning_state.waiting and task_view.waiting: what the agent is waiting on instead of thinking, display only. '' is
 * not waiting. Minecraft (MultiplexedServerBridge.WAITING_FIELD) ignores values it does not know.
 */
export const WAITING_FIELD = 'waiting';
export const WAITING_VALUES = Object.freeze(['', 'operator_confirmation']);

function waitingValue(value) {
	if (!WAITING_VALUES.includes(value)) throw new ProtocolV2Error('INVALID_PAYLOAD', `${WAITING_FIELD} must be one of ${WAITING_VALUES.map((entry) => JSON.stringify(entry)).join(', ')}`);
	return value;
}

/** Clipped without ending on a high surrogate; MultiplexedServerBridge.sanitizeStepStatus mirrors this loop exactly. */
export function sanitizeStepStatus(value) {
	const raw = typeof value === 'string' ? value : value == null ? '' : String(value);
	let out = '';
	for (let index = 0; index < raw.length; index++) {
		const code = raw.charCodeAt(index);
		if (code === 0xa7) continue;
		if (code <= 0x20 || (code >= 0x7f && code <= 0x9f) || code === 0x2028 || code === 0x2029) {
			if (out.length > 0 && !out.endsWith(' ')) out += ' ';
			if (out.length > STEP_STATUS_MAX_LENGTH) break;
			continue;
		}
		out += raw[index];
		if (out.length > STEP_STATUS_MAX_LENGTH) break;
	}
	let end = Math.min(out.length, STEP_STATUS_MAX_LENGTH);
	if (end < out.length && end > 0 && isHighSurrogateCode(out.charCodeAt(end - 1))) end -= 1;
	while (end > 0 && out.charCodeAt(end - 1) === 0x20) end -= 1;
	return out.slice(0, end);
}

function isHighSurrogateCode(code) {
	return code >= 0xd800 && code <= 0xdbff;
}
export const MAX_REGISTRY_SNAPSHOT_AGENTS = 1_024;
// Covers 256 queued goals, each with escaped request text, 64 item identifiers and
// 16 predicate leaves with 16 properties of 64+128 chars, plus the current goal and record metadata. No goal is truncated.
export const MAX_REGISTRY_ENTRY_BYTES = 128 * 1024 * 1024;
export const REGISTRY_FRAGMENT_BYTES = 24 * 1024;
const FRAGMENTED_TYPES = new Set(['registry_entry', 'agent_registered', 'goal_control', 'conversation_wake']);
const MAX_COMPLETION_FACTS = 16;
const UUID_PATTERN = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const AUTHENTICATION_TOKEN_PATTERN = /^[A-Za-z0-9_-]{43}$/;
export const MAX_VERBOSE_MESSAGE_LENGTH = 256;
export const AGENT_NOTICE_SEVERITIES = Object.freeze(['error', 'warning', 'info']);
const AGENT_NOTICE_SEVERITY_SET = new Set(AGENT_NOTICE_SEVERITIES);
export const VERBOSE_STAGES = Object.freeze([
	'conversation', 'lifecycle', 'planner', 'provider', 'output', 'decision',
	'action', 'progress', 'result', 'retry', 'error',
]);
const VERBOSE_STAGE_SET = new Set(VERBOSE_STAGES);
const TRUSTED_PAYLOAD_TYPES = new WeakMap();

export function validateProtocolV2Payload(type, value) {
	if (value !== null && typeof value === 'object' && TRUSTED_PAYLOAD_TYPES.get(value) === type) return value;
	const normalized = deepFreeze(normalizeProtocolV2Payload(type, value));
	TRUSTED_PAYLOAD_TYPES.set(normalized, type);
	return normalized;
}

function normalizeProtocolV2Payload(type, value) {
	if (!isPlainObject(value)) throw new ProtocolV2Error('INVALID_PAYLOAD', `${type} payload must be an object`);
	switch (type) {
		case 'auth_challenge':
			exactKeys(value, ['clientNonce'], ['clientNonce'], type);
			return { clientNonce: authenticationToken(value.clientNonce, 'clientNonce') };
		case 'auth_response':
			exactKeys(value, ['replyTo', 'clientNonce', 'serverNonce', 'proof'], ['replyTo', 'clientNonce', 'serverNonce', 'proof'], type);
			return {
				replyTo: boundedText(value.replyTo, 'replyTo', MAX_COMMAND_ID_LENGTH),
				clientNonce: authenticationToken(value.clientNonce, 'clientNonce'),
				serverNonce: authenticationToken(value.serverNonce, 'serverNonce'),
				proof: authenticationToken(value.proof, 'proof'),
			};
		case 'hello':
			exactKeys(value, ['replyTo', 'clientNonce', 'serverNonce', 'proof', 'launchId', 'registryFragments', 'actionTiming', 'blockTags', 'planFacts', 'bodyFacts', 'breakExposureFacts', 'breakOutcomeFacts', 'placementFacts', 'dropAheadFacts', 'pausedByFacts', 'actionIssuer', 'killFacts', 'tickClock', 'inventoryMarker'], ['replyTo', 'clientNonce', 'serverNonce', 'proof'], type);
			return {
				replyTo: boundedText(value.replyTo, 'replyTo', MAX_COMMAND_ID_LENGTH),
				clientNonce: authenticationToken(value.clientNonce, 'clientNonce'),
				serverNonce: authenticationToken(value.serverNonce, 'serverNonce'),
				proof: authenticationToken(value.proof, 'proof'),
				...(value.registryFragments === undefined ? {} : { registryFragments: boolean(value.registryFragments, 'registryFragments') }),
				...(value.actionTiming === undefined ? {} : { actionTiming: boolean(value.actionTiming, 'actionTiming') }),
				...(value.blockTags === undefined ? {} : { blockTags: boolean(value.blockTags, 'blockTags') }),
				...(value.planFacts === undefined ? {} : { planFacts: boolean(value.planFacts, 'planFacts') }),
				...(value.bodyFacts === undefined ? {} : { bodyFacts: boolean(value.bodyFacts, 'bodyFacts') }),
				...(value.breakExposureFacts === undefined ? {} : { breakExposureFacts: boolean(value.breakExposureFacts, 'breakExposureFacts') }),
				...(value.placementFacts === undefined ? {} : { placementFacts: boolean(value.placementFacts, 'placementFacts') }),
				...(value.breakOutcomeFacts === undefined ? {} : { breakOutcomeFacts: boolean(value.breakOutcomeFacts, 'breakOutcomeFacts') }),
				...(value.dropAheadFacts === undefined ? {} : { dropAheadFacts: boolean(value.dropAheadFacts, 'dropAheadFacts') }),
				...(value.pausedByFacts === undefined ? {} : { pausedByFacts: boolean(value.pausedByFacts, 'pausedByFacts') }),
				...(value.actionIssuer === undefined ? {} : { actionIssuer: boolean(value.actionIssuer, 'actionIssuer') }),
				...(value.killFacts === undefined ? {} : { killFacts: boolean(value.killFacts, 'killFacts') }),
				...(value.tickClock === undefined ? {} : { tickClock: boolean(value.tickClock, 'tickClock') }),
				...(value.inventoryMarker === undefined ? {} : { inventoryMarker: boolean(value.inventoryMarker, 'inventoryMarker') }),
				...(value.launchId === undefined ? {} : { launchId: launchIdentity(value.launchId) }),
			};
		case 'hello_ack':
			exactKeys(value, ['replyTo', 'authenticated', 'registry', 'launchId', 'registryCount', 'actionIssuer'], ['replyTo', 'authenticated', 'registry'], type);
			if (value.authenticated !== true) throw new ProtocolV2Error('INVALID_PAYLOAD', 'hello_ack authenticated must be true');
			return {
				replyTo: boundedText(value.replyTo, 'replyTo', MAX_COMMAND_ID_LENGTH),
				authenticated: true,
				registry: boundedArray(value.registry, 'registry', MAX_REGISTRY_SNAPSHOT_AGENTS).map((entry) => normalizeRegisteredAgent(entry, 'registry entry')),
				...(value.registryCount === undefined ? {} : { registryCount: nonnegativeInteger(value.registryCount, 'registryCount') }),
				...(value.actionIssuer === undefined ? {} : { actionIssuer: boolean(value.actionIssuer, 'actionIssuer') }),
				...(value.launchId === undefined ? {} : { launchId: launchIdentity(value.launchId) }),
			};
		case 'registry_fragment': {
			exactKeys(value, ['messageId', 'type', 'index', 'totalBytes', 'data'], ['messageId', 'type', 'index', 'totalBytes', 'data'], type);
			if (!FRAGMENTED_TYPES.has(value.type)) throw new ProtocolV2Error('INVALID_FRAGMENT', 'Unsupported fragmented type');
			const totalBytes = nonnegativeInteger(value.totalBytes, 'totalBytes');
			if (totalBytes < 1 || totalBytes > MAX_REGISTRY_ENTRY_BYTES) throw new ProtocolV2Error('INVALID_FRAGMENT', 'Fragmented entry exceeds the schema-derived byte bound');
			const data = boundedText(value.data, 'data', REGISTRY_FRAGMENT_BYTES * 4 / 3);
			if (!/^(?:[A-Za-z0-9+/]{4})*(?:[A-Za-z0-9+/]{2}==|[A-Za-z0-9+/]{3}=)?$/.test(data)) throw new ProtocolV2Error('INVALID_FRAGMENT', 'Fragment data must be canonical base64');
			return { messageId: boundedText(value.messageId, 'messageId', MAX_COMMAND_ID_LENGTH), type: value.type, index: nonnegativeInteger(value.index, 'index'), totalBytes, data };
		}
		case 'registry_complete':
			exactKeys(value, ['replyTo', 'count'], ['replyTo', 'count'], type);
			return { replyTo: boundedText(value.replyTo, 'replyTo', MAX_COMMAND_ID_LENGTH), count: nonnegativeInteger(value.count, 'count') };
		case 'registry_entry':
			return normalizeRegisteredAgent(value, type);
		case 'catalog_request':
			exactKeys(value, [], [], type);
			return {};
		case 'catalog_snapshot':
			return normalizeCatalogSnapshot(value);
		case 'coordinator_status':
			return normalizeCoordinatorStatus(value);
		case 'agent_registered':
			return normalizeRegisteredAgent(value, type);
		case 'agent_removed':
			exactKeys(value, ['goalRevision'], ['goalRevision'], type);
			return { goalRevision: revision(value.goalRevision, 'goalRevision') };
		case 'goal_control':
			return normalizeGoalControl(value);
		case 'observation':
			return normalizeObservation(value);
		case 'conversation_event':
			return normalizeConversationEvent(value);
		case 'conversation_wake':
			return normalizeConversationWake(value);
		case 'action_progress':
			return normalizeActionProgress(value);
		case 'action_result':
			return normalizeActionResult(value);
		case 'action_result_ack':
			exactKeys(value, ['goalRevision', 'actionId'], ['goalRevision', 'actionId'], type);
			return {
				goalRevision: revision(value.goalRevision, 'goalRevision'),
				actionId: requireIdentifier(value.actionId, 'actionId'),
			};
		case 'agent_ready':
			exactKeys(value, ['goalRevision', 'reconciled'], ['goalRevision'], type);
			return value.reconciled === undefined
				? { goalRevision: revision(value.goalRevision, 'goalRevision') }
				: { goalRevision: revision(value.goalRevision, 'goalRevision'), reconciled: boolean(value.reconciled, 'reconciled') };
		case 'planning_state': {
			// stepStatus is optional: absent leaves Minecraft's stored status unchanged, '' clears it.
			// waiting rides only with stepStatus: a planning_state without stepStatus is not display only (it moves STARTING on).
			exactKeys(value, ['goalRevision', 'state', STEP_STATUS_FIELD, WAITING_FIELD], ['goalRevision', 'state'], type);
			const normalized = { goalRevision: revision(value.goalRevision, 'goalRevision'), state: boundedText(value.state, 'state', MAX_REASON_CODE_LENGTH) };
			if (value.waiting !== undefined && value.stepStatus === undefined) throw new ProtocolV2Error('INVALID_PAYLOAD', `${WAITING_FIELD} needs ${STEP_STATUS_FIELD}`);
			if (value.stepStatus === undefined) return normalized;
			const stepStatus = boundedText(value.stepStatus, STEP_STATUS_FIELD, STEP_STATUS_MAX_LENGTH, 0);
			if (sanitizeStepStatus(stepStatus) !== stepStatus) throw new ProtocolV2Error('INVALID_PAYLOAD', `${STEP_STATUS_FIELD} must be sanitised with sanitizeStepStatus`);
			if (value.waiting === undefined) return { ...normalized, stepStatus };
			return { ...normalized, stepStatus, waiting: waitingValue(value.waiting) };
		}
		case 'goal_completed':
			return normalizeGoalCompletionRequest(value);
		case 'goal_completion_result':
			exactKeys(value, ['goalRevision', 'traceId', 'goalFingerprint', 'verified', 'reasonCode', 'facts'], ['goalRevision', 'traceId', 'goalFingerprint', 'verified', 'reasonCode', 'facts'], type);
			return {
				goalRevision: revision(value.goalRevision, 'goalRevision'),
				traceId: requireTraceId(value.traceId),
				goalFingerprint: goalFingerprint(value.goalFingerprint),
				verified: boolean(value.verified, 'verified'),
				reasonCode: boundedText(value.reasonCode, 'reasonCode', MAX_REASON_CODE_LENGTH),
				facts: boundedArray(value.facts, 'facts', MAX_COMPLETION_FACTS).map((fact, index) => normalizeCompletionFact(fact, index)),
			};
		case 'plan_facts': {
			exactKeys(value, ['goalRevision', 'advancements', 'verifiedKills'], ['goalRevision', 'advancements', 'verifiedKills'], type);
			const ids = field => boundedArray(value[field], field, 2048).map(id => {
				if (typeof id !== 'string' || id.length > 128 || !/^[a-z0-9_.-]+:[a-z0-9_./-]+$/.test(id)) throw new ProtocolV2Error('INVALID_PAYLOAD', `${field} requires namespaced IDs`);
				return id;
			});
			return { goalRevision: nonnegativeInteger(value.goalRevision, 'goalRevision'), advancements: ids('advancements'), verifiedKills: ids('verifiedKills') };
		}
		case 'advancement_granted': {
			exactKeys(value, ['goalRevision', 'advancementId'], ['goalRevision', 'advancementId'], type);
			return { goalRevision: nonnegativeInteger(value.goalRevision, 'goalRevision'), advancementId: namespacedId(value.advancementId, 'advancementId') };
		}
		case 'entity_killed': {
			// at: the block the body saw the mob die on, sent only after this coordinator announced killFacts.
			exactKeys(value, ['goalRevision', 'entityType', 'at'], ['goalRevision', 'entityType'], type);
			return {
				goalRevision: nonnegativeInteger(value.goalRevision, 'goalRevision'),
				entityType: namespacedId(value.entityType, 'entityType'),
				...(value.at === undefined ? {} : { at: killPosition(value.at) }),
			};
		}
		case 'goal_spec_request':
			// context is the coordinator's own facts, added after receipt; Minecraft never sends it.
			if (value !== null && typeof value === 'object' && Object.hasOwn(value, 'context')) throw new ProtocolV2Error('INVALID_PAYLOAD', 'goal_spec_request must not include context');
			return parseGoalSpecRequest(value);
		case 'goal_spec_proposal':
			return parseGoalSpecProposal(value);
		case 'goal_spec_result': {
			exactKeys(value, ['requestId', 'status', 'reasonCode'], ['requestId', 'status', 'reasonCode'], type);
			const status = requireIdentifier(value.status, 'status');
			if (!['accepted', 'rejected'].includes(status)) throw new ProtocolV2Error('INVALID_PAYLOAD', 'goal_spec_result status must be accepted or rejected');
			return {
				requestId: requireIdentifier(value.requestId, 'requestId'),
				status,
				reasonCode: requireIdentifier(value.reasonCode, 'reasonCode'),
			};
		}
		case 'task_request':
			// The model chose to adopt a player's conversational request; Minecraft decides whether it may start.
			exactKeys(value, ['requestId', 'goalRevision', 'requesterId', 'conversationSequence', 'request', 'resume'], ['requestId', 'goalRevision', 'requesterId', 'conversationSequence', 'request', 'resume'], type);
			if (typeof value.requesterId !== 'string' || !UUID_PATTERN.test(value.requesterId)) throw new ProtocolV2Error('INVALID_PAYLOAD', 'task_request.requesterId must be a player UUID');
			return {
				requestId: requireIdentifier(value.requestId, 'requestId'),
				goalRevision: revision(value.goalRevision, 'goalRevision'),
				requesterId: value.requesterId,
				conversationSequence: nonnegativeInteger(value.conversationSequence, 'conversationSequence'),
				request: boundedText(value.request, 'request', 512),
				resume: boolean(value.resume, 'resume'),
			};
		case 'task_request_result': {
			exactKeys(value, ['requestId', 'status', 'reasonCode', 'message', 'goalRevision'], ['requestId', 'status', 'reasonCode', 'message', 'goalRevision'], type);
			const status = requireIdentifier(value.status, 'status');
			if (!['accepted', 'pending', 'rejected'].includes(status)) throw new ProtocolV2Error('INVALID_PAYLOAD', 'task_request_result status must be accepted, pending or rejected');
			return {
				requestId: requireIdentifier(value.requestId, 'requestId'),
				status,
				reasonCode: boundedText(value.reasonCode, 'reasonCode', MAX_REASON_CODE_LENGTH),
				message: boundedText(value.message, 'message', MAX_RESULT_MESSAGE_LENGTH),
				goalRevision: revision(value.goalRevision, 'goalRevision'),
			};
		}
		case 'conversation_wake_ack':
			exactKeys(value, ['transactionId', 'goalRevision'], ['transactionId', 'goalRevision'], type);
			return {
				transactionId: requireIdentifier(value.transactionId, 'transactionId'),
				goalRevision: revision(value.goalRevision, 'goalRevision'),
			};
		case 'request_observation':
			// fullInventory goes only to a server that sent an inventory marker; an older server rejects the key.
			// resync: the server announces again what it missed, counting from acceptedEventSequence (its last accepted observation) when given.
			exactKeys(value, ['goalRevision', 'fullInventory', 'resync', 'acceptedEventSequence'], ['goalRevision'], type);
			if (value.resync !== undefined && value.resync !== true) throw new ProtocolV2Error('INVALID_PAYLOAD', 'request_observation resync is only true');
			if (value.acceptedEventSequence !== undefined && value.resync !== true) throw new ProtocolV2Error('INVALID_PAYLOAD', 'request_observation acceptedEventSequence needs resync');
			return {
				goalRevision: revision(value.goalRevision, 'goalRevision'),
				...(value.fullInventory === undefined ? {} : { fullInventory: boolean(value.fullInventory, 'fullInventory') }),
				...(value.resync === undefined ? {} : { resync: true }),
				...(value.acceptedEventSequence === undefined ? {} : { acceptedEventSequence: positiveInteger(value.acceptedEventSequence, 'acceptedEventSequence') }),
			};
		case 'inspection_request':
			exactKeys(value, ['goalRevision', 'requestId', 'query'], ['goalRevision', 'requestId', 'query'], type);
			return { goalRevision: revision(value.goalRevision, 'goalRevision'), requestId: requireIdentifier(value.requestId, 'requestId'), query: normalizeInspectionQuery(value.query) };
		case 'inspection_result': {
			exactKeys(value, ['goalRevision', 'requestId', 'result', 'error'], ['goalRevision', 'requestId'], type);
			if ((value.result === undefined) === (value.error === undefined)) throw new ProtocolV2Error('INVALID_PAYLOAD', 'Inspection needs exactly one result or error');
			return { goalRevision: revision(value.goalRevision, 'goalRevision'), requestId: requireIdentifier(value.requestId, 'requestId'),
				...(value.error === undefined ? { result: expandEmbeddedBlockTags(observedDetails(value.result, 'inspection.result')) } : { error: { code: requireIdentifier(value.error.code, 'error.code'), message: boundedText(value.error.message, 'error.message', 2048) } }) };
		}
		case 'action_command':
			return normalizeActionCommand(value);
		case 'action_cancel':
			exactKeys(value, ['goalRevision', 'actionId'], ['goalRevision', 'actionId'], type);
			return {
				goalRevision: revision(value.goalRevision, 'goalRevision'),
				actionId: requireIdentifier(value.actionId, 'actionId'),
			};
		case 'agent_error':
			exactKeys(value, ['goalRevision', 'code', 'message'], ['goalRevision', 'code', 'message'], type);
			return {
				goalRevision: revision(value.goalRevision, 'goalRevision'),
				code: boundedText(value.code, 'code', MAX_REASON_CODE_LENGTH),
				message: boundedText(value.message, 'message', MAX_RESULT_MESSAGE_LENGTH),
			};
		case 'agent_notice': {
			// Launch-time CLI notices are not revision guarded: an idle agent has no active goal yet.
			const refusal = value.code === 'TASK_NOT_READ';
			const keys = refusal ? ['severity', 'code', 'message', 'requestId'] : ['severity', 'code', 'message'];
			exactKeys(value, keys, keys, type);
			const severity = requireIdentifier(value.severity, 'severity');
			if (!AGENT_NOTICE_SEVERITY_SET.has(severity)) throw new ProtocolV2Error('INVALID_PAYLOAD', `agent_notice severity '${severity}' is not allowed`);
			if (refusal && (severity !== 'warning' || typeof value.requestId !== 'string' || !UUID_PATTERN.test(value.requestId))) {
				throw new ProtocolV2Error('INVALID_PAYLOAD', 'TASK_NOT_READ requires a warning with a goal request UUID');
			}
			return {
				severity,
				...(refusal ? { requestId: value.requestId } : {}),
				code: boundedText(value.code, 'code', MAX_REASON_CODE_LENGTH),
				message: boundedText(value.message, 'message', MAX_RESULT_MESSAGE_LENGTH),
			};
		}
		case 'reflex_update': {
			// reflexes.mjs validated each rule. Not revision guarded: rules outlive goal revisions.
			exactKeys(value, ['revision', 'rules', 'yield'], ['revision', 'rules', 'yield'], type);
			const rules = boundedArray(value.rules, 'rules', MAX_REFLEX_RULES);
			if (!rules.every(isPlainObject) || Buffer.byteLength(JSON.stringify(rules)) > 16_384) throw new ProtocolV2Error('INVALID_PAYLOAD', 'Invalid reflex rules');
			return { revision: nonnegativeInteger(value.revision, 'revision'), rules: structuredClone(rules), yield: boolean(value.yield, 'yield') };
		}
		case 'task_view_request':
			exactKeys(value, ['goalRevision'], ['goalRevision'], type);
			return { goalRevision: revision(value.goalRevision, 'goalRevision') };
		case 'task_view': {
			exactKeys(value, ['goalRevision', 'goal', 'active', 'verified', 'revision', 'plan', 'lastObserved', 'events', 'usage', 'allowance', 'roster', 'decision', WAITING_FIELD, 'generatedAt'], ['goalRevision', 'goal', 'active', 'verified', 'revision', 'plan', 'lastObserved', 'events', 'usage', 'allowance', 'generatedAt'], type);
			boolean(value.active, 'active'); boolean(value.verified, 'verified');
			if (value.waiting !== undefined) waitingValue(value.waiting);
			if (Buffer.byteLength(JSON.stringify(value)) > TASK_VIEW_MAX_BYTES) throw new ProtocolV2Error('INVALID_PAYLOAD', 'Task view exceeds the wire budget');
			if (value.roster !== undefined && value.roster !== null && (!isPlainObject(value.roster) || !Array.isArray(value.roster.agents) || value.roster.agents.length > 16 || !Array.isArray(value.roster.accounts) || value.roster.accounts.length > 16)) throw new ProtocolV2Error('INVALID_PAYLOAD', 'Invalid usage roster');
			revision(value.goalRevision, 'goalRevision'); revision(value.revision, 'revision'); nonnegativeInteger(value.generatedAt, 'generatedAt');
			boundedText(value.goal, 'goal', 512, 0);
			if (value.decision !== undefined && value.decision !== null) {
				const d = value.decision;
				exactKeys(d, ['goalRevision', 'reasoning', 'action', 'purpose'], ['goalRevision', 'reasoning', 'action', 'purpose'], 'decision');
				revision(d.goalRevision, 'decision.goalRevision'); boundedText(d.action, 'decision.action', 400, 0); boundedText(d.purpose, 'decision.purpose', 240, 0);
				if (d.reasoning !== null) boundedText(d.reasoning, 'decision.reasoning', 320, 0);
			}
			if (value.plan !== null) validateTaskPlan(value.plan);
			if (!Array.isArray(value.events) || value.events.length > 256) throw new ProtocolV2Error('INVALID_PAYLOAD', 'Invalid task events');
			for (const event of value.events) { boundedText(event.message, 'event.message', 2048); boundedText(event.stage, 'event.stage', 40); nonnegativeInteger(event.sequence, 'event.sequence'); nonnegativeInteger(event.at, 'event.at'); }
			return structuredClone(value);
		}
		case 'verbose_event': {
			exactKeys(value, ['goalRevision', 'stage', 'message'], ['goalRevision', 'stage', 'message'], type);
			const stage = requireIdentifier(value.stage, 'stage');
			if (!VERBOSE_STAGE_SET.has(stage)) throw new ProtocolV2Error('INVALID_PAYLOAD', `verbose_event stage '${stage}' is not allowed`);
			return {
				goalRevision: revision(value.goalRevision, 'goalRevision'),
				stage,
				message: boundedText(value.message, 'message', MAX_VERBOSE_MESSAGE_LENGTH),
			};
		}
		case 'heartbeat':
			// From a server that saw tickClock in hello: how long ago it last ticked, and whether it is paused.
			exactKeys(value, ['tickAgeMs', 'paused'], [], type);
			return {
				...(value.tickAgeMs === undefined ? {} : { tickAgeMs: nonnegativeInteger(value.tickAgeMs, 'tickAgeMs') }),
				...(value.paused === undefined ? {} : { paused: boolean(value.paused, 'paused') }),
			};
		case 'shutdown':
			exactKeys(value, ['reason'], ['reason'], type);
			return { reason: boundedText(value.reason, 'reason', MAX_REASON_CODE_LENGTH) };
		default:
			throw new ProtocolV2Error('INVALID_MESSAGE_TYPE', `Unsupported protocol v2 payload type '${String(type)}'`);
	}
}

function normalizeCompletionFact(value, index) {
	const field = `facts[${index}]`;
	if (!isPlainObject(value)) throw new ProtocolV2Error('INVALID_PAYLOAD', `${field} must be an object`);
	exactKeys(value, ['type', 'satisfied', 'expectedValue', 'observedValue'], ['type', 'satisfied', 'expectedValue', 'observedValue'], field);
	return {
		type: boundedText(value.type, `${field}.type`, MAX_REASON_CODE_LENGTH),
		satisfied: boolean(value.satisfied, `${field}.satisfied`),
		expectedValue: boundedText(value.expectedValue, `${field}.expectedValue`, 512),
		observedValue: boundedText(value.observedValue, `${field}.observedValue`, 512, 0),
	};
}

function normalizeCoordinatorStatus(value) {
	const requiredKeys = ['reconciled', 'profiles', 'supportedProfileCount', 'rosterReadyCount', 'rosterCount', 'scheduler', 'circuits'];
	const allowedKeys = [...requiredKeys, 'latencies', 'bridgeSessionEpoch', 'runtimeGeneration', 'components'];
	exactKeys(value, allowedKeys, requiredKeys, 'coordinator_status');
	const profiles = boundedArray(value.profiles, 'coordinator_status.profiles', 16).map((profile, index) => {
		const field = `coordinator_status.profiles[${index}]`;
		exactKeys(profile, ['agentId', 'provider', 'model', 'reasoningEffort', 'serviceTier'], ['agentId', 'provider', 'model', 'reasoningEffort'], field);
		return {
			agentId: requireIdentifier(profile.agentId, `${field}.agentId`),
			provider: requireIdentifier(profile.provider, `${field}.provider`),
			model: boundedText(profile.model, `${field}.model`, MAX_IDENTIFIER_LENGTH),
			reasoningEffort: requireIdentifier(profile.reasoningEffort, `${field}.reasoningEffort`),
			...(profile.serviceTier === undefined ? {} : { serviceTier: requireIdentifier(profile.serviceTier, `${field}.serviceTier`) }),
		};
	});
	const supportedProfileCount = nonnegativeInteger(value.supportedProfileCount, 'coordinator_status.supportedProfileCount');
	const rosterReadyCount = nonnegativeInteger(value.rosterReadyCount, 'coordinator_status.rosterReadyCount');
	const rosterCount = nonnegativeInteger(value.rosterCount, 'coordinator_status.rosterCount');
	if (supportedProfileCount !== profiles.length || rosterReadyCount > rosterCount || rosterCount > 16) {
		throw new ProtocolV2Error('INVALID_PAYLOAD', 'coordinator_status profile and roster counts are inconsistent');
	}
	if (new Set(profiles.map((profile) => profile.agentId)).size !== profiles.length) throw new ProtocolV2Error('INVALID_PAYLOAD', 'coordinator_status profile identities must be unique');
	const schedulerField = 'coordinator_status.scheduler';
	const schedulerOptionalKeys = [
		'mode', 'configuredTarget', 'target', 'minConcurrency', 'maxConcurrency', 'urgentReserve',
		'ordinaryActiveLimit', 'activeOrdinary', 'activeUrgent', 'pendingOrdinary', 'pendingUrgent',
		'growthCount', 'backoffCount', 'lastChangeReason', 'healthyCompletions',
		'ordinaryReservationRejections', 'urgentReservationRejections',
	];
	exactKeys(value.scheduler, ['active', 'pending', 'maxConcurrent', 'maxPending', 'warning', ...schedulerOptionalKeys], ['active', 'pending', 'maxConcurrent', 'maxPending', 'warning'], schedulerField);
	const scheduler = {
		active: nonnegativeInteger(value.scheduler.active, `${schedulerField}.active`),
		pending: nonnegativeInteger(value.scheduler.pending, `${schedulerField}.pending`),
		maxConcurrent: nonnegativeInteger(value.scheduler.maxConcurrent, `${schedulerField}.maxConcurrent`),
		maxPending: nonnegativeInteger(value.scheduler.maxPending, `${schedulerField}.maxPending`),
		warning: boolean(value.scheduler.warning, `${schedulerField}.warning`),
	};
	const schedulerTarget = value.scheduler.target === undefined ? scheduler.maxConcurrent : nonnegativeInteger(value.scheduler.target, `${schedulerField}.target`);
	const schedulerHardConcurrentLimit = value.scheduler.mode === 'adaptive' && value.scheduler.maxConcurrency !== undefined
		? nonnegativeInteger(value.scheduler.maxConcurrency, `${schedulerField}.maxConcurrency`)
		: scheduler.maxConcurrent;
	if (scheduler.active > schedulerHardConcurrentLimit || scheduler.pending > scheduler.maxPending
		|| scheduler.active + scheduler.pending > scheduler.maxConcurrent + scheduler.maxPending) {
		throw new ProtocolV2Error('INVALID_PAYLOAD', 'coordinator_status scheduler counts exceed capacity');
	}
	if (scheduler.maxConcurrent < 1 || scheduler.maxConcurrent + scheduler.maxPending > 16) {
		throw new ProtocolV2Error('INVALID_PAYLOAD', 'coordinator_status scheduler capacity must be in [1, 16]');
	}
	if (value.scheduler.mode !== undefined && !['fixed', 'adaptive'].includes(value.scheduler.mode)) throw new ProtocolV2Error('INVALID_PAYLOAD', `${schedulerField}.mode is invalid`);
	if (value.scheduler.mode !== undefined) scheduler.mode = value.scheduler.mode;
	for (const field of ['configuredTarget', 'minConcurrency', 'maxConcurrency', 'urgentReserve', 'ordinaryActiveLimit', 'activeOrdinary', 'activeUrgent', 'pendingOrdinary', 'pendingUrgent', 'growthCount', 'backoffCount', 'healthyCompletions', 'ordinaryReservationRejections', 'urgentReservationRejections']) {
		if (value.scheduler[field] !== undefined) scheduler[field] = nonnegativeInteger(value.scheduler[field], `${schedulerField}.${field}`);
	}
	if (value.scheduler.target !== undefined) scheduler.target = schedulerTarget;
	if (value.scheduler.lastChangeReason !== undefined) scheduler.lastChangeReason = boundedText(value.scheduler.lastChangeReason, `${schedulerField}.lastChangeReason`, MAX_REASON_CODE_LENGTH);
	if (schedulerTarget < 1 || schedulerTarget > 16) throw new ProtocolV2Error('INVALID_PAYLOAD', `${schedulerField}.target must be in [1, 16]`);
	if (scheduler.mode === 'adaptive') {
		if (scheduler.minConcurrency !== undefined && scheduler.minConcurrency < 4) throw new ProtocolV2Error('INVALID_PAYLOAD', `${schedulerField}.minConcurrency must be at least 4 in adaptive mode`);
		if (scheduler.maxConcurrency !== undefined && scheduler.maxConcurrency > 16) throw new ProtocolV2Error('INVALID_PAYLOAD', `${schedulerField}.maxConcurrency must not exceed 16`);
		if (scheduler.minConcurrency !== undefined && schedulerTarget < scheduler.minConcurrency) throw new ProtocolV2Error('INVALID_PAYLOAD', `${schedulerField}.target is below its adaptive minimum`);
		if (scheduler.maxConcurrency !== undefined && schedulerTarget > scheduler.maxConcurrency) throw new ProtocolV2Error('INVALID_PAYLOAD', `${schedulerField}.target exceeds its adaptive maximum`);
	}
	if (scheduler.urgentReserve !== undefined && scheduler.maxConcurrency !== undefined && scheduler.urgentReserve > scheduler.maxConcurrency) throw new ProtocolV2Error('INVALID_PAYLOAD', `${schedulerField}.urgentReserve exceeds maxConcurrency`);
	if (scheduler.ordinaryActiveLimit !== undefined && scheduler.ordinaryActiveLimit > schedulerTarget) throw new ProtocolV2Error('INVALID_PAYLOAD', `${schedulerField}.ordinaryActiveLimit exceeds target`);
	if (scheduler.activeOrdinary !== undefined && scheduler.activeUrgent !== undefined && scheduler.activeOrdinary + scheduler.activeUrgent !== scheduler.active) throw new ProtocolV2Error('INVALID_PAYLOAD', 'coordinator_status scheduler active priority counts are inconsistent');
	if (scheduler.pendingOrdinary !== undefined && scheduler.pendingUrgent !== undefined && scheduler.pendingOrdinary + scheduler.pendingUrgent !== scheduler.pending) throw new ProtocolV2Error('INVALID_PAYLOAD', 'coordinator_status scheduler pending priority counts are inconsistent');
	const circuits = boundedArray(value.circuits, 'coordinator_status.circuits', MAX_COORDINATOR_CIRCUITS).map((circuit, index) => {
		const field = `coordinator_status.circuits[${index}]`;
		exactKeys(circuit, ['provider', 'model', 'operation', 'count', 'p50Ms', 'p95Ms', 'failureRate', 'circuit'], ['provider', 'model', 'operation', 'count', 'p50Ms', 'p95Ms', 'failureRate', 'circuit'], field);
		const state = requireIdentifier(circuit.circuit, `${field}.circuit`);
		if (!['closed', 'open', 'half_open'].includes(state)) throw new ProtocolV2Error('INVALID_PAYLOAD', `${field}.circuit is invalid`);
		const failureRate = finiteNumber(circuit.failureRate, `${field}.failureRate`);
		if (failureRate < 0 || failureRate > 1) throw new ProtocolV2Error('INVALID_PAYLOAD', `${field}.failureRate must be in [0, 1]`);
		return {
			provider: requireIdentifier(circuit.provider, `${field}.provider`),
			model: boundedText(circuit.model, `${field}.model`, MAX_IDENTIFIER_LENGTH),
			operation: requireIdentifier(circuit.operation, `${field}.operation`),
			count: nonnegativeInteger(circuit.count, `${field}.count`),
			p50Ms: nonnegativeInteger(circuit.p50Ms, `${field}.p50Ms`),
			p95Ms: nonnegativeInteger(circuit.p95Ms, `${field}.p95Ms`),
			failureRate,
			circuit: state,
		};
	});
	if (new Set(circuits.map((circuit) => JSON.stringify([circuit.provider, circuit.model, circuit.operation]))).size !== circuits.length) throw new ProtocolV2Error('INVALID_PAYLOAD', 'coordinator_status circuit identities must be unique');
	const latencies = boundedArray(value.latencies ?? [], 'coordinator_status.latencies', 16).map((latency, index) => {
		const field = `coordinator_status.latencies[${index}]`;
		exactKeys(latency, ['operation', 'count', 'p50Ms', 'p95Ms'], ['operation', 'count', 'p50Ms', 'p95Ms'], field);
		return {
			operation: requireIdentifier(latency.operation, `${field}.operation`),
			count: nonnegativeInteger(latency.count, `${field}.count`),
			p50Ms: nonnegativeFiniteNumber(latency.p50Ms, `${field}.p50Ms`),
			p95Ms: nonnegativeFiniteNumber(latency.p95Ms, `${field}.p95Ms`),
		};
	});
	if (new Set(latencies.map((latency) => latency.operation)).size !== latencies.length) {
		throw new ProtocolV2Error('INVALID_PAYLOAD', 'coordinator_status latency operations must be unique');
	}
	const extendedFields = ['bridgeSessionEpoch', 'runtimeGeneration', 'components'];
	const presentExtendedFields = extendedFields.filter((field) => value[field] !== undefined);
	if (presentExtendedFields.length !== 0 && presentExtendedFields.length !== extendedFields.length) {
		throw new ProtocolV2Error('MISSING_FIELD', 'extended coordinator_status recovery fields must be published together');
	}
	if (presentExtendedFields.length === 0) {
		return { reconciled: boolean(value.reconciled, 'coordinator_status.reconciled'), profiles, supportedProfileCount, rosterReadyCount, rosterCount, scheduler, circuits, latencies };
	}
	const components = boundedArray(value.components, 'coordinator_status.components', 32).map((component, index) => {
		const field = `coordinator_status.components[${index}]`;
		const keys = ['component', 'state', 'fallbackMode', 'boundary', 'failureCode', 'consecutiveFailureCount', 'nextProbeAtEpochMs', 'generation', 'lastRecoveryAtEpochMs'];
		exactKeys(component, [...keys, 'failedOperationCount', 'droppedCount', 'incompleteCapture'], keys, field);
		const state = requireIdentifier(component.state, `${field}.state`);
		if (!['ready', 'degraded', 'backoff', 'blocked_retryable', 'unknown'].includes(state)) throw new ProtocolV2Error('INVALID_PAYLOAD', `${field}.state is invalid`);
		return {
			component: boundedText(component.component, `${field}.component`, 128),
			state,
			fallbackMode: nullableBoundedText(component.fallbackMode, `${field}.fallbackMode`, 128),
			boundary: nullableBoundedText(component.boundary, `${field}.boundary`, 128),
			failureCode: nullableBoundedText(component.failureCode, `${field}.failureCode`, 128),
			consecutiveFailureCount: nonnegativeInteger(component.consecutiveFailureCount, `${field}.consecutiveFailureCount`),
			nextProbeAtEpochMs: nullableNonnegativeInteger(component.nextProbeAtEpochMs, `${field}.nextProbeAtEpochMs`),
			generation: nonnegativeInteger(component.generation, `${field}.generation`),
			lastRecoveryAtEpochMs: nullableNonnegativeInteger(component.lastRecoveryAtEpochMs, `${field}.lastRecoveryAtEpochMs`),
			...(Object.hasOwn(component, 'failedOperationCount') ? { failedOperationCount: nonnegativeInteger(component.failedOperationCount, `${field}.failedOperationCount`) } : {}),
			...(Object.hasOwn(component, 'droppedCount') ? { droppedCount: nonnegativeInteger(component.droppedCount, `${field}.droppedCount`) } : {}),
			...(Object.hasOwn(component, 'incompleteCapture') ? { incompleteCapture: boolean(component.incompleteCapture, `${field}.incompleteCapture`) } : {}),
		};
	});
	if (new Set(components.map((component) => component.component)).size !== components.length) throw new ProtocolV2Error('INVALID_PAYLOAD', 'coordinator_status component identities must be unique');
	const runtimeGeneration = value.runtimeGeneration === null
		? null
		: boundedText(value.runtimeGeneration, 'coordinator_status.runtimeGeneration', 64);
	if (runtimeGeneration !== null && !/^[0-9a-f]{64}$/.test(runtimeGeneration)) throw new ProtocolV2Error('INVALID_PAYLOAD', 'coordinator_status.runtimeGeneration must be a lowercase SHA-256 value');
	return {
		reconciled: boolean(value.reconciled, 'coordinator_status.reconciled'), profiles, supportedProfileCount, rosterReadyCount,
		rosterCount, scheduler, circuits, latencies,
		bridgeSessionEpoch: nonnegativeInteger(value.bridgeSessionEpoch, 'coordinator_status.bridgeSessionEpoch'),
		runtimeGeneration,
		components,
	};
}

export function normalizeRegisteredQueue(value, field, recover = false) {
	const queue = boundedArray(value.queue, `${field}.queue`, 256);
	const specs = value.queueGoalSpecs === undefined ? [] : boundedArray(value.queueGoalSpecs, `${field}.queueGoalSpecs`, 256);
	if (specs.length !== 0 && specs.length !== queue.length) {
		if (recover) return queue.map((_, index) => ({ orderLost: true, goalRevision: index + 1 }));
		throw new ProtocolV2Error('INVALID_PAYLOAD', `${field}.queueGoalSpecs must align with queue`);
	}
	return queue.map((goal, index) => {
		try {
			return { goal: boundedText(goal, `${field}.queue[${index}]`, MAX_GOAL_LENGTH), goalRevision: index + 1,
				goalSpec: specs.length === 0 ? null : parseGoalSpec(specs[index]) };
		} catch (error) {
			if (!recover) throw error;
			return { orderLost: true, goalRevision: index + 1 };
		}
	});
}

function normalizeRegisteredAgent(value, field) {
	if (!isPlainObject(value)) throw new ProtocolV2Error('INVALID_PAYLOAD', `${field} must be an object`);
	const keys = ['schemaVersion', 'agentId', 'entityUuid', 'name', 'chatLabel', 'provider', 'model', 'reasoningEffort', 'serviceTier', 'gameMode', 'skinVariant', 'state', 'currentGoal', 'currentGoalSpec', 'goalRevision', 'queue', 'queueGoalSpecs', 'lastSummary', 'death', 'createdAtEpochMs', 'updatedAtEpochMs', 'lastError'];
	const required = ['schemaVersion', 'agentId', 'model', 'reasoningEffort', 'skinVariant', 'state', 'goalRevision', 'queue', 'createdAtEpochMs', 'updatedAtEpochMs'];
	exactKeys(value, keys, required, field);
	const queue = normalizeRegisteredQueue(value, field);
	let lastError = null;
	if (value.lastError !== undefined) {
		exactKeys(value.lastError, ['code', 'message'], ['code', 'message'], `${field}.lastError`);
		lastError = { code: boundedText(value.lastError.code, `${field}.lastError.code`, MAX_REASON_CODE_LENGTH), message: boundedText(value.lastError.message, `${field}.lastError.message`, MAX_RESULT_MESSAGE_LENGTH) };
	}
	const state = boundedText(value.state, `${field}.state`, MAX_REASON_CODE_LENGTH);
	const death = value.death === undefined ? null : normalizeDeath(value.death);
	if (state === 'DEAD' && death === null) throw new ProtocolV2Error('MISSING_FIELD', `${field} DEAD state requires death facts`);
	if (state !== 'DEAD' && death !== null) throw new ProtocolV2Error('INVALID_PAYLOAD', `${field} death facts require DEAD state`);
	const provider = normalizeProvider(value.provider ?? 'codex', `${field}.provider`);
	const serviceTier = requireIdentifier(value.serviceTier ?? defaultServiceTier(provider), `${field}.serviceTier`);
	assertProviderServiceTier(provider, serviceTier, `${field}.serviceTier`, { ErrorType: ProtocolV2Error, code: 'INVALID_PAYLOAD' });
	const record = {
		schemaVersion: nonnegativeInteger(value.schemaVersion, `${field}.schemaVersion`),
		agentId: requireIdentifier(value.agentId, `${field}.agentId`),
		entityUuid: value.entityUuid === undefined ? null : requireIdentifier(value.entityUuid, `${field}.entityUuid`),
		name: value.name === undefined ? null : boundedText(value.name, `${field}.name`, MAX_IDENTIFIER_LENGTH),
		chatLabel: value.chatLabel === undefined ? null : boundedText(value.chatLabel, `${field}.chatLabel`, MAX_IDENTIFIER_LENGTH),
		provider,
		model: requireIdentifier(value.model, `${field}.model`),
		reasoningEffort: requireIdentifier(value.reasoningEffort, `${field}.reasoningEffort`),
		serviceTier,
		gameMode: requireIdentifier(value.gameMode ?? 'survival', `${field}.gameMode`),
		skinVariant: requireIdentifier(value.skinVariant, `${field}.skinVariant`),
		state,
		currentGoal: value.currentGoal === undefined ? null : boundedText(value.currentGoal, `${field}.currentGoal`, MAX_PLANNER_GOAL_LENGTH),
		currentGoalSpec: value.currentGoalSpec === undefined ? null : parseGoalSpec(value.currentGoalSpec),
		goalRevision: revision(value.goalRevision, `${field}.goalRevision`),
		queue,
		lastSummary: value.lastSummary === undefined ? null : boundedText(value.lastSummary, `${field}.lastSummary`, MAX_SUMMARY_LENGTH),
		death,
		respawnPolicy: {},
		createdAtEpochMs: nonnegativeInteger(value.createdAtEpochMs, `${field}.createdAtEpochMs`),
		updatedAtEpochMs: nonnegativeInteger(value.updatedAtEpochMs, `${field}.updatedAtEpochMs`),
		lastError,
	};
	return validateRegisteredAgentContract(record, (message) => new ProtocolV2Error('INVALID_PAYLOAD', `${field} ${message}`));
}

function normalizeCatalogSnapshot(value) {
	exactKeys(value, ['refreshedAtEpochMs', 'models', 'providers', 'partial'], ['refreshedAtEpochMs', 'models'], 'catalog_snapshot');
	return {
		...(value.partial === undefined ? {} : { partial: boolean(value.partial, 'partial') }),
		...(value.providers === undefined ? {} : { providers: boundedArray(value.providers, 'providers', 16).map(normalizeCatalogProvider) }),
		refreshedAtEpochMs: nonnegativeInteger(value.refreshedAtEpochMs, 'refreshedAtEpochMs'),
		models: boundedArray(value.models, 'models', MAX_CATALOG_MODELS).map((model, index) => {
			if (!isPlainObject(model)) throw new ProtocolV2Error('INVALID_PAYLOAD', `models[${index}] must be an object`);
			exactKeys(model, ['provider', 'id', 'model', 'displayName', 'reasoningEfforts', 'serviceTiers'], ['id', 'model', 'displayName', 'reasoningEfforts', 'serviceTiers'], `models[${index}]`);
			return {
				provider: normalizeProvider(model.provider ?? 'codex', `models[${index}].provider`),
				id: requireIdentifier(model.id, `models[${index}].id`),
				model: requireIdentifier(model.model, `models[${index}].model`),
				displayName: boundedText(model.displayName, `models[${index}].displayName`, MAX_IDENTIFIER_LENGTH),
				reasoningEfforts: boundedArray(model.reasoningEfforts, `models[${index}].reasoningEfforts`, MAX_MODEL_CAPABILITIES)
					.map((effort, effortIndex) => requireIdentifier(effort, `models[${index}].reasoningEfforts[${effortIndex}]`)),
				serviceTiers: boundedArray(model.serviceTiers, `models[${index}].serviceTiers`, MAX_MODEL_CAPABILITIES)
					.map((tier, tierIndex) => requireIdentifier(tier, `models[${index}].serviceTiers[${tierIndex}]`)),
			};
		}),
	};
}

const CATALOG_PROVIDER_KEYS = Object.freeze(['id', 'label', 'color', 'installed', 'version', 'signedIn', 'account', 'plan', 'models', 'defaultModel', 'limitKind', 'limit', 'checkedAt']);
const LIMIT_KIND_SET = new Set(['plan_percent', 'credits', 'requests', 'unknown']);

/** What discovery found for one provider on this machine; nullable fields are unknown. */
function normalizeCatalogProvider(value, index) {
	const field = `providers[${index}]`;
	exactKeys(value, CATALOG_PROVIDER_KEYS, CATALOG_PROVIDER_KEYS, field);
	const optionalText = (text, name, maximum) => text === null ? null : boundedText(text, `${field}.${name}`, maximum);
	const optionalBoolean = (flag, name) => flag === null ? null : boolean(flag, `${field}.${name}`);
	if (!LIMIT_KIND_SET.has(value.limitKind)) throw new ProtocolV2Error('INVALID_PAYLOAD', `${field}.limitKind is not allowed`);
	if (!Number.isSafeInteger(value.color) || value.color < 0 || value.color > 0xffffff) throw new ProtocolV2Error('INVALID_PAYLOAD', `${field}.color must be an RGB integer`);
	return {
		id: normalizeProvider(value.id, `${field}.id`),
		label: boundedText(value.label, `${field}.label`, 48),
		color: value.color,
		installed: optionalBoolean(value.installed, 'installed'),
		version: optionalText(value.version, 'version', 48),
		signedIn: optionalBoolean(value.signedIn, 'signedIn'),
		account: optionalText(value.account, 'account', 48),
		plan: optionalText(value.plan, 'plan', 32),
		models: boundedArray(value.models, `${field}.models`, 48).map((model, modelIndex) => {
			const modelField = `${field}.models[${modelIndex}]`;
			exactKeys(model, ['id', 'label', 'efforts', 'defaultEffort', 'tiers', 'free'], ['id', 'label', 'efforts', 'defaultEffort', 'tiers', 'free'], modelField);
			return {
				id: requireIdentifier(model.id, `${modelField}.id`),
				label: boundedText(model.label, `${modelField}.label`, MAX_IDENTIFIER_LENGTH),
				efforts: boundedArray(model.efforts, `${modelField}.efforts`, MAX_MODEL_CAPABILITIES).map((effort, effortIndex) => requireIdentifier(effort, `${modelField}.efforts[${effortIndex}]`)),
				defaultEffort: model.defaultEffort === null ? null : requireIdentifier(model.defaultEffort, `${modelField}.defaultEffort`),
				tiers: boundedArray(model.tiers, `${modelField}.tiers`, MAX_MODEL_CAPABILITIES).map((tier, tierIndex) => requireIdentifier(tier, `${modelField}.tiers[${tierIndex}]`)),
				free: boolean(model.free, `${modelField}.free`),
			};
		}),
		defaultModel: value.defaultModel === null ? null : requireIdentifier(value.defaultModel, `${field}.defaultModel`),
		limitKind: value.limitKind,
		limit: optionalText(value.limit, 'limit', 48),
		checkedAt: nonnegativeInteger(value.checkedAt, `${field}.checkedAt`),
	};
}

function normalizeProvider(value, field) {
	return normalizeProviderId(requireIdentifier(value, field), field, { ErrorType: ProtocolV2Error, code: 'INVALID_PAYLOAD' });
}

// Only order content and chat text can be lost. Identity, lifecycle fields and revisions use the normal wire checks.
export function recoverOrderPayload(type, value) {
	if (type === 'goal_control') return normalizeGoalControl(value, true);
	if (type === 'conversation_wake') return normalizeConversationWake(value, true);
	throw new ProtocolV2Error('INVALID_MESSAGE_TYPE', 'Expected an order or conversation wake');
}

function normalizeGoalControl(value, recover = false) {
	exactKeys(value, ['operation', 'goalRevision', 'updatedAtEpochMs', 'goal', 'goalSpec', 'death', 'resumeGoal'], ['operation', 'goalRevision', 'updatedAtEpochMs'], 'goal_control');
	const operation = boundedText(value.operation, 'operation', MAX_REASON_CODE_LENGTH);
	if (!['start', 'replace', 'stop', 'queue', 'dequeue', 'steer', 'resume', 'complete', 'fail', 'disconnect', 'dead', 'respawn'].includes(operation)) throw new ProtocolV2Error('INVALID_PAYLOAD', `Unsupported goal operation '${operation}'`);
	const normalized = { operation, goalRevision: revision(value.goalRevision, 'goalRevision'), updatedAtEpochMs: nonnegativeInteger(value.updatedAtEpochMs, 'updatedAtEpochMs') };
	if (value.death !== undefined) normalized.death = normalizeDeath(value.death);
	const hasOrder = ['start', 'replace', 'steer', 'queue', 'dequeue'].includes(operation);
	if (hasOrder && value.goal === undefined) throw new ProtocolV2Error('MISSING_FIELD', `goal_control ${operation} requires goal`);
	if (!hasOrder && value.goal !== undefined) throw new ProtocolV2Error('INVALID_PAYLOAD', `goal_control ${operation} must not include goal`);
	if (!hasOrder && value.goalSpec !== undefined) throw new ProtocolV2Error('INVALID_PAYLOAD', `goal_control ${operation} must not include goalSpec`);
	if (operation === 'dequeue' && value.goalSpec === undefined) throw new ProtocolV2Error('MISSING_FIELD', 'goal_control dequeue requires goalSpec');
	if (operation === 'dead' && normalized.death === undefined) throw new ProtocolV2Error('MISSING_FIELD', 'goal_control dead requires death facts');
	if (operation !== 'dead' && normalized.death !== undefined) throw new ProtocolV2Error('INVALID_PAYLOAD', `goal_control ${operation} must not include death facts`);
	if (operation === 'respawn') normalized.resumeGoal = value.resumeGoal === undefined ? false : boolean(value.resumeGoal, 'resumeGoal');
	else if (value.resumeGoal !== undefined) throw new ProtocolV2Error('INVALID_PAYLOAD', `goal_control ${operation} must not include resumeGoal`);
	if (hasOrder) {
		try {
			const goal = boundedText(value.goal, 'goal', ['start', 'replace', 'steer'].includes(operation) ? MAX_PLANNER_GOAL_LENGTH : MAX_GOAL_LENGTH);
			const goalSpec = value.goalSpec === undefined ? undefined : parseGoalSpec(value.goalSpec);
			normalized.goal = goal;
			if (goalSpec !== undefined) normalized.goalSpec = goalSpec;
		} catch (error) {
			if (!recover) throw error;
			normalized.orderLost = true;
		}
	}
	return normalized;
}

function normalizeDeath(value) {
	exactKeys(
		value,
		['cause', 'dimensionId', 'x', 'y', 'z', 'respawnDimensionId', 'respawnX', 'respawnY', 'respawnZ', 'respawnYaw', 'respawnPitch', 'respawnForced', 'gameMode', 'diedAtEpochMs', 'score',
			'damageType', 'attacker', 'directAttacker', 'foodLevel', 'saturation', 'armor'],
		['cause', 'dimensionId', 'x', 'y', 'z', 'respawnDimensionId', 'respawnX', 'respawnY', 'respawnZ', 'respawnYaw', 'respawnPitch', 'respawnForced', 'gameMode', 'diedAtEpochMs'],
		'death',
	);
	const respawnDimensionId = nullableIdentifier(value.respawnDimensionId, 'death.respawnDimensionId');
	const respawnX = nullableFiniteNumber(value.respawnX, 'death.respawnX');
	const respawnY = nullableFiniteNumber(value.respawnY, 'death.respawnY');
	const respawnZ = nullableFiniteNumber(value.respawnZ, 'death.respawnZ');
	const respawnYaw = nullableFiniteNumber(value.respawnYaw, 'death.respawnYaw');
	const respawnPitch = nullableFiniteNumber(value.respawnPitch, 'death.respawnPitch');
	const respawnForced = nullableBoolean(value.respawnForced, 'death.respawnForced');
	const respawnFacts = [respawnDimensionId, respawnX, respawnY, respawnZ, respawnYaw, respawnPitch, respawnForced];
	if (respawnFacts.some((fact) => fact === null) && respawnFacts.some((fact) => fact !== null)) {
		throw new ProtocolV2Error('INVALID_PAYLOAD', 'death vanilla respawn facts must be present together or all null');
	}
	const gameMode = requireIdentifier(value.gameMode, 'death.gameMode');
	if (!['survival', 'creative', 'adventure', 'spectator'].includes(gameMode)) {
		throw new ProtocolV2Error('INVALID_PAYLOAD', 'death.gameMode must be a vanilla game mode');
	}
	return Object.freeze({
		cause: boundedText(value.cause, 'death.cause', MAX_RESULT_MESSAGE_LENGTH),
		dimensionId: requireIdentifier(value.dimensionId, 'death.dimensionId'),
		x: finiteNumber(value.x, 'death.x'), y: finiteNumber(value.y, 'death.y'), z: finiteNumber(value.z, 'death.z'),
		respawnDimensionId, respawnX, respawnY, respawnZ, respawnYaw, respawnPitch, respawnForced, gameMode,
		diedAtEpochMs: nonnegativeInteger(value.diedAtEpochMs, 'death.diedAtEpochMs'),
		...(value.score === undefined ? {} : { score: integer(value.score, 'death.score') }),
		// What killed the body and its state then; older servers send none of these.
		...(value.damageType === undefined ? {} : { damageType: requireIdentifier(value.damageType, 'death.damageType') }),
		...(value.attacker === undefined ? {} : { attacker: nullableIdentifier(value.attacker, 'death.attacker') }),
		...(value.directAttacker === undefined ? {} : { directAttacker: nullableIdentifier(value.directAttacker, 'death.directAttacker') }),
		...(value.foodLevel === undefined ? {} : { foodLevel: nonnegativeInteger(value.foodLevel, 'death.foodLevel') }),
		...(value.saturation === undefined ? {} : { saturation: finiteNumber(value.saturation, 'death.saturation') }),
		...(value.armor === undefined ? {} : { armor: nonnegativeInteger(value.armor, 'death.armor') }),
	});
}

function normalizeConversationEvent(value, recover = false) {
	exactKeys(
		value,
		['sequence', 'kind', 'sourceId', 'sourceName', 'operator', 'recipientId', 'scope', 'text', 'goalRevision', 'observedAtEpochMs', 'wakes'],
		['sequence', 'kind', 'sourceId', 'recipientId', 'scope', 'text', 'goalRevision', 'observedAtEpochMs'],
		'conversation_event',
	);
	if (value.operator !== undefined && typeof value.operator !== 'boolean') {
		throw new ProtocolV2Error('INVALID_PAYLOAD', 'conversation_event.operator must be boolean');
	}
	if (value.wakes !== undefined && typeof value.wakes !== 'boolean') {
		throw new ProtocolV2Error('INVALID_PAYLOAD', 'conversation_event.wakes must be boolean');
	}
	const kind = requireIdentifier(value.kind, 'conversation_event.kind');
	if (!['agent_message', 'player_message', 'player_steer', 'proximity_speech'].includes(kind)) {
		throw new ProtocolV2Error('INVALID_PAYLOAD', 'conversation_event.kind is invalid');
	}
	const scope = requireIdentifier(value.scope, 'conversation_event.scope');
	if (!['public', 'direct', 'proximity'].includes(scope)) {
		throw new ProtocolV2Error('INVALID_PAYLOAD', 'conversation_event.scope is invalid');
	}
	let text;
	try {
		text = boundedCodePointText(value.text, 'conversation_event.text', MAX_CONVERSATION_LENGTH);
		if (BLANK_CONVERSATION_TEXT.test(text)) throw new ProtocolV2Error('INVALID_PAYLOAD', 'conversation_event.text must not be blank');
	} catch (error) {
		if (!recover) throw error;
		text = null;
	}
	return {
		sequence: nonnegativeInteger(value.sequence, 'conversation_event.sequence'),
		kind,
		sourceId: boundedText(value.sourceId, 'conversation_event.sourceId', MAX_IDENTIFIER_LENGTH),
		...(value.sourceName === undefined ? {} : { sourceName: boundedText(value.sourceName, 'conversation_event.sourceName', MAX_IDENTIFIER_LENGTH) }),
		...(value.operator === true ? { operator: true } : {}),
		recipientId: boundedText(value.recipientId, 'conversation_event.recipientId', MAX_IDENTIFIER_LENGTH),
		scope,
		text,
		goalRevision: revision(value.goalRevision, 'conversation_event.goalRevision'),
		observedAtEpochMs: nonnegativeInteger(value.observedAtEpochMs, 'conversation_event.observedAtEpochMs'),
		...(value.wakes === undefined ? {} : { wakes: value.wakes }),
	};
}

function normalizeConversationWake(value, recover = false) {
	exactKeys(value, ['transactionId', 'event', 'control'], ['transactionId', 'event', 'control'], 'conversation_wake');
	const event = normalizeConversationEvent(value.event, recover);
	const control = normalizeGoalControl(value.control, recover);
	if (!['start', 'replace'].includes(control.operation)) {
		throw new ProtocolV2Error('INVALID_PAYLOAD', 'conversation_wake control must be start or replace');
	}
	if (event.goalRevision === Number.MAX_SAFE_INTEGER || control.goalRevision !== event.goalRevision + 1) {
		throw new ProtocolV2Error('INVALID_PAYLOAD', 'conversation_wake control revision must immediately follow the event revision');
	}
	return {
		transactionId: requireIdentifier(value.transactionId, 'transactionId'),
		event,
		control,
	};
}

const SURVEY_SECTIONS = Object.freeze(['structures', 'poi', 'biomes', 'built', 'blocks', 'caves', 'veins']);

/** Survey include/exclude: section names, plus blocks:<namespaced id> searches in include only; at most 8 entries. */
function surveySections(value, field, allowSearch) {
	return boundedArray(value, `query.${field}`, 8).map((entry, index) => {
		const text = boundedText(entry, `query.${field}[${index}]`, 263);
		if (SURVEY_SECTIONS.includes(text) || (allowSearch && /^blocks:[a-z0-9_.-]+:[a-z0-9_./-]+$/.test(text))) return text;
		throw new ProtocolV2Error('INVALID_PAYLOAD', `Unknown survey section: ${text}`);
	});
}

export function normalizeInspectionQuery(value) {
	exactKeys(value, ['section', 'offset', 'limit', 'slot', 'x', 'y', 'z', 'afterSequence', 'recipeId', 'entityType', 'outputItemId', 'include', 'exclude'], ['section'], 'inspection.query');
	if (value.section === 'survey') {
		exactKeys(value, ['section', 'limit', 'include', 'exclude'], ['section'], 'inspection.query');
		const limit = positiveInteger(value.limit === undefined ? 4 : value.limit, 'query.limit');
		if (limit > 8) throw new ProtocolV2Error('INVALID_PAYLOAD', 'Survey rows per section must be 1 to 8');
		return { section: 'survey', limit, ...(value.include === undefined ? {} : { include: surveySections(value.include, 'include', true) }), ...(value.exclude === undefined ? {} : { exclude: surveySections(value.exclude, 'exclude', false) }) };
	}
	if (!['observation', 'inventory', 'menu', 'entities', 'blocks', 'item', 'block', 'events', 'landmarks', 'nearby_containers', 'recipes', 'mechanics', 'hud'].includes(value.section)) throw new ProtocolV2Error('INVALID_PAYLOAD', 'Unknown inspection section');
	const sectionFields = { item: ['slot'], block: ['x', 'y', 'z'], events: ['afterSequence'], recipes: ['recipeId', 'outputItemId'], entities: ['entityType'] };
	exactKeys(value, ['section', 'offset', 'limit', ...(sectionFields[value.section] ?? [])], ['section'], 'inspection.query');
	const result = { section: value.section, offset: nonnegativeInteger(value.offset === undefined ? 0 : value.offset, 'query.offset'), limit: positiveInteger(value.limit === undefined ? 16 : value.limit, 'query.limit') };
	if (result.offset > 4096 || result.limit > 32) throw new ProtocolV2Error('INVALID_PAYLOAD', 'Inspection page exceeds bounds');
	for (const field of ['slot', 'x', 'y', 'z']) if (value[field] !== undefined) {
		if (!Number.isSafeInteger(value[field]) || Math.abs(value[field]) > (field === 'y' ? 2048 : 30_000_000)) throw new ProtocolV2Error('INVALID_PAYLOAD', `Invalid inspection ${field}`);
		result[field] = value[field];
	}
	if (value.section === 'item' && (!Number.isSafeInteger(result.slot) || result.slot < 0 || result.slot > 255)) throw new ProtocolV2Error('INVALID_PAYLOAD', 'Item inspection requires an inventory slot');
	if (value.section === 'block' && ['x', 'y', 'z'].some((field) => result[field] === undefined)) throw new ProtocolV2Error('INVALID_PAYLOAD', 'Block inspection requires x/y/z');
	if (value.afterSequence !== undefined && value.section !== 'events') throw new ProtocolV2Error('INVALID_PAYLOAD', 'afterSequence is only valid for event inspection');
	if (value.section === 'events') {
		result.afterSequence = value.afterSequence === undefined ? -1 : value.afterSequence;
		if (!Number.isSafeInteger(result.afterSequence) || result.afterSequence < -1) throw new ProtocolV2Error('INVALID_PAYLOAD', 'afterSequence must be -1 or a nonnegative safe integer');
	}
	if (value.recipeId !== undefined && value.outputItemId !== undefined) throw new ProtocolV2Error('INVALID_PAYLOAD', 'Choose recipeId or outputItemId');
	for (const field of ['recipeId', 'entityType', 'outputItemId']) if (value[field] !== undefined) {
		if (typeof value[field] !== 'string' || value[field].length > 256 || !/^[a-z0-9_.-]+:[a-z0-9_./-]+$/.test(value[field])) throw new ProtocolV2Error('INVALID_PAYLOAD', `${field} must be a namespaced identifier of at most 256 characters`);
		result[field] = value[field];
	}
	return result;
}

function withBlockTags(row, dictionary) {
	if (dictionary === null || !isPlainObject(row) || row.tags !== undefined || typeof row.blockId !== 'string') return row;
	const tags = dictionary.get(row.blockId);
	return tags === undefined ? row : { ...row, tags: [...tags] };
}

/** The same expansion for an observation embedded in an inspection result, which is kept as bounded JSON facts. */
function expandEmbeddedBlockTags(result) {
	const observation = result?.observation;
	if (!isPlainObject(observation) || observation.blockTags === undefined) return result;
	const dictionary = blockTagDictionary(observation.blockTags);
	const { blockTags: _omitted, ...rest } = observation;
	for (const section of ['blocks', 'landmarks']) {
		if (Array.isArray(rest[section])) rest[section] = rest[section].map((row) => withBlockTags(row, dictionary));
	}
	return { ...result, observation: rest };
}

function normalizeActionProgress(value) {
	const allowed = ['traceId', 'goalRevision', 'actionId', 'commandId', 'actionType', 'state', 'message', 'progress', 'elapsedMs', 'observedAtEpochMs', 'serverTick', 'actionObservation'];
	exactKeys(value, allowed, ['traceId', 'goalRevision', 'actionId'], 'action_progress');
	const actionId = requireIdentifier(value.actionId, 'actionId');
	if (value.commandId !== undefined && value.commandId !== actionId) throw new ProtocolV2Error('INVALID_PAYLOAD', 'commandId must match actionId');
	const normalized = { traceId: requireTraceId(value.traceId), goalRevision: revision(value.goalRevision, 'goalRevision'), actionId };
	if (value.commandId !== undefined) normalized.commandId = actionId;
	if (value.actionType !== undefined) normalized.actionType = requireIdentifier(value.actionType, 'actionType');
	if (value.state !== undefined) normalized.state = boundedText(value.state, 'state', MAX_REASON_CODE_LENGTH);
	if (value.message !== undefined) normalized.message = boundedText(value.message, 'message', MAX_RESULT_MESSAGE_LENGTH, 0);
	if (value.progress !== undefined) {
		normalized.progress = finiteNumber(value.progress, 'progress');
		if (normalized.progress < 0 || normalized.progress > 1) throw new ProtocolV2Error('INVALID_PAYLOAD', 'progress must be in [0, 1]');
	}
	if (value.elapsedMs !== undefined) normalized.elapsedMs = nonnegativeInteger(value.elapsedMs, 'elapsedMs');
	if (value.observedAtEpochMs !== undefined) normalized.observedAtEpochMs = nonnegativeInteger(value.observedAtEpochMs, 'observedAtEpochMs');
	if (value.serverTick !== undefined) normalized.serverTick = nonnegativeInteger(value.serverTick, 'serverTick');
	if (value.actionObservation !== undefined) {
		normalized.actionObservation = normalizeActionObservation(value.actionObservation);
		if (normalized.actionObservation.revealedBlocks !== undefined) throw new ProtocolV2Error('INVALID_PAYLOAD', 'revealedBlocks requires a successful break result');
		if (normalized.progress !== undefined && normalized.actionObservation.progress !== undefined
				&& normalized.progress !== normalized.actionObservation.progress.value) {
			throw new ProtocolV2Error('INVALID_PAYLOAD', 'progress must equal actionObservation.progress.value');
		}
	}
	return normalized;
}

export function normalizeActionResult(value) {
	const allowed = ['traceId', 'goalRevision', 'actionId', 'commandId', 'actionType', 'state', 'reasonCode', 'message', 'elapsedMs', 'observedAtEpochMs', 'executionStarted', 'physicalAttempted', 'timing', 'actionObservation', 'breakOutcome', 'cause', 'replayProof', 'pausedBy'];
	exactKeys(value, allowed, ['traceId', 'goalRevision', 'actionId', 'commandId', 'actionType', 'state', 'reasonCode', 'message', 'elapsedMs', 'observedAtEpochMs'], 'action_result');
	const actionId = requireIdentifier(value.actionId, 'actionId');
	if (value.commandId !== actionId) throw new ProtocolV2Error('INVALID_PAYLOAD', 'commandId must match actionId');
	const state = boundedText(value.state, 'state', MAX_REASON_CODE_LENGTH);
	if (!TERMINAL_ACTION_STATES.has(state)) throw new ProtocolV2Error('INVALID_PAYLOAD', `Unsupported terminal action state '${state}'`);
	const normalized = {
		traceId: requireTraceId(value.traceId),
		goalRevision: revision(value.goalRevision, 'goalRevision'),
		actionId,
		commandId: actionId,
		actionType: requireIdentifier(value.actionType, 'actionType'),
		state,
		reasonCode: boundedText(value.reasonCode, 'reasonCode', MAX_REASON_CODE_LENGTH),
		message: boundedText(value.message, 'message', MAX_RESULT_MESSAGE_LENGTH, 0),
		elapsedMs: nonnegativeInteger(value.elapsedMs, 'elapsedMs'),
		observedAtEpochMs: nonnegativeInteger(value.observedAtEpochMs, 'observedAtEpochMs'),
	};
	if (value.executionStarted !== undefined) {
		if (typeof value.executionStarted !== 'boolean') throw new ProtocolV2Error('INVALID_PAYLOAD', 'executionStarted must be a boolean');
		normalized.executionStarted = value.executionStarted;
	}
	if (value.physicalAttempted !== undefined) {
		if (typeof value.physicalAttempted !== 'boolean') throw new ProtocolV2Error('INVALID_PAYLOAD', 'physicalAttempted must be a boolean');
		normalized.physicalAttempted = value.physicalAttempted;
	}
	if (value.timing !== undefined) normalized.timing = normalizeActionTiming(value.timing);
	if (value.actionObservation !== undefined) {
		normalized.actionObservation = normalizeActionObservation(value.actionObservation);
		if (normalized.actionObservation.revealedBlocks !== undefined && (normalized.state !== 'SUCCEEDED' || normalized.actionType !== 'break_block')) {
			throw new ProtocolV2Error('INVALID_PAYLOAD', 'revealedBlocks requires a successful break result');
		}
	}
	if (value.cause !== undefined) {
		if (normalized.actionType !== 'place_block' || normalized.state === 'SUCCEEDED') throw new ProtocolV2Error('INVALID_PAYLOAD', 'cause requires an unsuccessful place_block result');
		normalized.cause = boundedText(value.cause, 'cause', MAX_REASON_CODE_LENGTH);
	}
	if (value.breakOutcome !== undefined) normalized.breakOutcome = normalizeBreakOutcome(value.breakOutcome);
	if (value.pausedBy !== undefined) normalized.pausedBy = normalizePausedBy(value.pausedBy);
	if (value.replayProof !== undefined) normalized.replayProof = authenticationToken(value.replayProof, 'replayProof');
	if (normalized.physicalAttempted === true && normalized.executionStarted !== true) throw new ProtocolV2Error('INVALID_PAYLOAD', 'physicalAttempted requires executionStarted');
	return normalized;
}

/** Reflex firings that paused the action: each rule and how often, paused ms, resumes, and whether it ended paused. */
function normalizePausedBy(value) {
	exactKeys(value, ['rules', 'ms', 'resumes', 'endedPaused'], ['rules', 'ms', 'resumes', 'endedPaused'], 'action_result.pausedBy');
	const rules = boundedArray(value.rules, 'pausedBy.rules', 32).map((rule, index) => {
		exactKeys(rule, ['id', 'times'], ['id', 'times'], `action_result.pausedBy.rules[${index}]`);
		const times = nonnegativeInteger(rule.times, `pausedBy.rules[${index}].times`);
		if (times < 1) throw new ProtocolV2Error('INVALID_PAYLOAD', 'pausedBy rule times must be at least 1');
		return { id: boundedText(rule.id, `pausedBy.rules[${index}].id`, 128), times };
	});
	if (rules.length === 0) throw new ProtocolV2Error('INVALID_PAYLOAD', 'pausedBy needs at least one rule');
	return { rules, ms: nonnegativeInteger(value.ms, 'pausedBy.ms'), resumes: nonnegativeInteger(value.resumes, 'pausedBy.resumes'), endedPaused: boolean(value.endedPaused, 'pausedBy.endedPaused') };
}

/**
 * Blocks one action broke, the hand of the latest break or attempt (absent for an empty hand), whether any lacked the correct
 * tool or showed no drops, and whether the hand differed between breaks or changed before the result (a tool used up or swapped).
 */
function normalizeBreakOutcome(value) {
	exactKeys(value, ['blocks', 'held', 'correctTool', 'noDropsSeen', 'handChanged'], ['blocks', 'correctTool', 'noDropsSeen'], 'action_result.breakOutcome');
	const normalized = { blocks: nonnegativeInteger(value.blocks, 'breakOutcome.blocks') };
	if (value.held !== undefined) normalized.held = requireIdentifier(value.held, 'breakOutcome.held');
	normalized.correctTool = boolean(value.correctTool, 'breakOutcome.correctTool');
	normalized.noDropsSeen = boolean(value.noDropsSeen, 'breakOutcome.noDropsSeen');
	if (value.handChanged !== undefined) normalized.handChanged = boolean(value.handChanged, 'breakOutcome.handChanged');
	if (normalized.noDropsSeen && normalized.blocks === 0) throw new ProtocolV2Error('INVALID_PAYLOAD', 'breakOutcome.noDropsSeen requires a broken block');
	return normalized;
}

/** Java-side clocks for latency traces. Informational only: a replayed result may lack them, so they stay out of the fingerprint. */
function normalizeActionTiming(value) {
	const keys = ['acceptedAtEpochMs', 'startedAtEpochMs', 'startedTick', 'endedTick'];
	exactKeys(value, keys, [], 'action_result.timing');
	return Object.fromEntries(keys.filter((key) => value[key] !== undefined).map((key) => [key, nonnegativeInteger(value[key], `timing.${key}`)]));
}

function normalizeGoalCompletionRequest(value) {
	const allowed = ['goalRevision', 'goalFingerprint', 'traceId', 'profile'];
	exactKeys(value, allowed, allowed, 'goal_completed');
	const goalRevision = revision(value.goalRevision, 'goalRevision');
	const traceId = requireTraceId(value.traceId);
	if (!isPlainObject(value.profile)) throw new ProtocolV2Error('INVALID_PAYLOAD', 'goal_completed.profile must be an object');
	const profileFields = ['provider', 'model', 'reasoningEffort', 'serviceTier'];
	exactKeys(value.profile, profileFields, profileFields, 'goal_completed.profile');
	const profile = Object.fromEntries(profileFields.map((field) => [field, boundedText(value.profile[field], `profile.${field}`, MAX_IDENTIFIER_LENGTH)]));
	return { goalRevision, goalFingerprint: goalFingerprint(value.goalFingerprint), traceId, profile };
}

function goalFingerprint(value) {
	const fingerprint = boundedText(value, 'goalFingerprint', 64);
	if (!/^[0-9a-f]{64}$/.test(fingerprint)) throw new ProtocolV2Error('INVALID_PAYLOAD', 'goalFingerprint must be 64 lowercase hexadecimal characters');
	return fingerprint;
}

function normalizeActionCommand(value) {
	const allowed = ['traceId', 'goalRevision', 'actionId', 'actionType', 'arguments', 'provenance'];
	exactKeys(value, allowed, ['traceId', 'goalRevision', 'actionId', 'arguments', 'provenance'], 'action_command');
	const actionId = requireIdentifier(value.actionId, 'actionId');
	const traceId = requireTraceId(value.traceId);
	const type = requireIdentifier(value.actionType, 'actionType');
	if (!isPlainObject(value.arguments)) throw new ProtocolV2Error('INVALID_PAYLOAD', 'action_command arguments must be an object');
	for (const key of Reflect.ownKeys(value.arguments)) {
		if (typeof key !== 'string' || key === 'type' || allowed.includes(key)) {
			throw new ProtocolV2Error('INVALID_PAYLOAD_FIELD', `Reserved action_command argument field '${String(key)}'`);
		}
	}
	const action = protocolAction({ ...value.arguments, type });
	const command = validateActionCommandPayload({
		goalRevision: value.goalRevision,
		actionId,
		action,
		provenance: value.provenance,
	});
	if (command.provenance.traceId !== undefined && command.provenance.traceId !== traceId) {
		throw new ProtocolV2Error('INVALID_PAYLOAD', 'provenance.traceId must match traceId');
	}
	const { type: actionType, ...argumentsValue } = action;
	const normalized = { traceId, goalRevision: command.goalRevision, actionId, actionType, arguments: argumentsValue, provenance: command.provenance };
	return deepFreeze(normalized);
}

function protocolAction(value) {
	try { return validateAction(value); } catch (error) { throw new ProtocolV2Error('INVALID_ACTION', error.message, { cause: error }); }
}

function namespacedId(value, field) {
	const id = boundedText(value, field, 128);
	if (!/^[a-z0-9_.-]+:[a-z0-9_./-]+$/.test(id)) throw new ProtocolV2Error('INVALID_PAYLOAD', `${field} must be namespaced`);
	return id;
}

const KILL_COORDINATE = 30_000_000;

function killPosition(value) {
	exactKeys(value, ['x', 'y', 'z'], ['x', 'y', 'z'], 'entity_killed.at');
	const axis = (name) => {
		const n = integer(value[name], `at.${name}`);
		if (Math.abs(n) > KILL_COORDINATE) throw new ProtocolV2Error('INVALID_PAYLOAD', `at.${name} must be within ${KILL_COORDINATE}`);
		return n;
	};
	return { x: axis('x'), y: axis('y'), z: axis('z') };
}

export function launchIdentity(value) {
	const launchId = boundedText(value, 'launchId', 36);
	if (!UUID_PATTERN.test(launchId)) throw new ProtocolV2Error('INVALID_PAYLOAD', 'launchId must be a UUID');
	return launchId.toLowerCase();
}

export function authenticationToken(value, field) {
	if (typeof value !== 'string' || !AUTHENTICATION_TOKEN_PATTERN.test(value)) {
		throw new ProtocolV2Error('INVALID_AUTHENTICATION_TOKEN', `${field} must be a 32-byte base64url value`);
	}
	return value;
}
