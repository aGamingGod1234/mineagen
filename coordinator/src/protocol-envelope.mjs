// The wrapper around every message: who sent it, for whom, and which type it is.

import { MAX_COMMAND_ID_LENGTH, MULTIPLEXED_PROTOCOL_VERSION } from './constants.mjs';
import { ProtocolV2Error, deepFreeze, isPlainObject, requireIdentifier, requireText } from './protocol-checks.mjs';
import { validateProtocolV2Payload } from './protocol-payloads.mjs';

export const COORDINATOR_TO_SERVER_TYPES = Object.freeze([
	'auth_challenge',
	'hello',
	'catalog_snapshot',
	'coordinator_status',
	'agent_ready',
	'planning_state',
	'goal_completed',
	'goal_spec_proposal',
	'task_request',
	'conversation_wake_ack',
	'request_observation',
	'inspection_request',
	'action_command',
	'action_cancel',
	'action_result_ack',
	'agent_error',
	'agent_notice',
	'verbose_event',
	'task_view',
	'reflex_update',
	'heartbeat',
]);

export const SERVER_TO_COORDINATOR_TYPES = Object.freeze([
	'auth_response',
	'hello_ack',
	'registry_entry',
	'registry_complete',
	'registry_fragment',
	'catalog_request',
	'agent_registered',
	'agent_removed',
	'goal_control',
	'observation',
	'inspection_result',
	'conversation_event',
	'conversation_wake',
	'action_progress',
	'action_result',
	'goal_completion_result',
	'goal_spec_request',
	'plan_facts',
	'advancement_granted',
	'entity_killed',
	'goal_spec_result',
	'task_request_result',
	'task_view_request',
	'heartbeat',
	'shutdown',
]);

const COORDINATOR_TYPES = new Set(COORDINATOR_TO_SERVER_TYPES);
const SERVER_TYPES = new Set(SERVER_TO_COORDINATOR_TYPES);
const TRUSTED_ENVELOPES = new WeakSet();
const ENVELOPE_EXPECTED_KEYS = ['protocolVersion', 'serverInstanceId', 'agentId', 'type', 'messageId', 'payload'];
const ENVELOPE_EXPECTED_SET = new Set(ENVELOPE_EXPECTED_KEYS);

export function createProtocolV2Envelope({ serverInstanceId, agentId, type, messageId, payload }) {
	return validateProtocolV2Envelope({
		protocolVersion: MULTIPLEXED_PROTOCOL_VERSION,
		serverInstanceId,
		agentId,
		type,
		messageId,
		payload,
	});
}

export function validateProtocolV2Envelope(value, { direction } = {}) {
	if (value !== null && typeof value === 'object' && TRUSTED_ENVELOPES.has(value)) {
		validateDirection(value.type, direction);
		return value;
	}
	const { serverInstanceId, agentId, type, messageId } = validateEnvelopeHeader(value, direction);
	const payload = validateProtocolV2Payload(type, value.payload);
	if (type === 'conversation_event' && payload.recipientId !== agentId) {
		throw new ProtocolV2Error('INVALID_AGENT_SCOPE', 'conversation_event recipientId must match the envelope agentId');
	}
	const normalized = deepFreeze({ protocolVersion: MULTIPLEXED_PROTOCOL_VERSION, serverInstanceId, agentId, type, messageId, payload });
	TRUSTED_ENVELOPES.add(normalized);
	return normalized;
}

/** Everything about an envelope except its payload contents, so a payload-only failure can be told apart. */
export function validateEnvelopeHeader(value, direction) {
	if (!isPlainObject(value)) throw new ProtocolV2Error('INVALID_ENVELOPE', 'Protocol v2 envelope must be an object');
	const keys = Object.keys(value);
	for (let i = 0; i < ENVELOPE_EXPECTED_KEYS.length; i += 1) {
		const key = ENVELOPE_EXPECTED_KEYS[i];
		if (!Object.hasOwn(value, key)) throw new ProtocolV2Error('MISSING_FIELD', `Protocol v2 envelope field '${key}' is required`);
	}
	for (let i = 0; i < keys.length; i += 1) {
		const key = keys[i];
		if (!ENVELOPE_EXPECTED_SET.has(key)) throw new ProtocolV2Error('INVALID_FIELD', `Unknown protocol v2 envelope field '${key}'`);
	}
	if (value.protocolVersion !== MULTIPLEXED_PROTOCOL_VERSION) throw new ProtocolV2Error('UNSUPPORTED_VERSION', `Expected protocol version ${MULTIPLEXED_PROTOCOL_VERSION}`);
	const serverInstanceId = requireIdentifier(value.serverInstanceId, 'serverInstanceId');
	const agentId = requireIdentifier(value.agentId, 'agentId');
	const type = requireIdentifier(value.type, 'type');
	const messageId = requireText(value.messageId, 'messageId', MAX_COMMAND_ID_LENGTH);
	if (!isPlainObject(value.payload)) throw new ProtocolV2Error('INVALID_PAYLOAD', 'Protocol v2 payload must be an object');
	validateDirection(type, direction);
	// Recovery can discard unreadable content, never the identity it belongs to.
	if (type === 'conversation_wake' && value.payload.event?.recipientId !== agentId) {
		throw new ProtocolV2Error('INVALID_AGENT_SCOPE', 'conversation_wake event recipientId must match the envelope agentId');
	}
	if ((type === 'agent_registered' || type === 'registry_entry') && value.payload.agentId !== agentId) {
		throw new ProtocolV2Error('INVALID_AGENT_SCOPE', 'Registered agent must match the envelope agentId');
	}
	if ((type === 'auth_challenge' || type === 'auth_response' || type === 'hello' || type === 'hello_ack' || type === 'registry_complete' || type === 'catalog_request' || type === 'catalog_snapshot' || type === 'coordinator_status' || type === 'heartbeat' || type === 'shutdown') && agentId !== 'server') {
		throw new ProtocolV2Error('INVALID_AGENT_SCOPE', `Message type '${type}' must use agentId 'server'`);
	}
	if ((type === 'verbose_event' || type === 'agent_notice' || type === 'action_result_ack') && agentId === 'server') {
		throw new ProtocolV2Error('INVALID_AGENT_SCOPE', `Message type '${type}' must use an agent ID`);
	}
	return { serverInstanceId, agentId, type, messageId };
}

function validateDirection(type, direction) {
	if (direction === 'coordinator_to_server' && !COORDINATOR_TYPES.has(type)) throw new ProtocolV2Error('INVALID_MESSAGE_TYPE', `Message type '${type}' is not coordinator-to-server`);
	if (direction === 'server_to_coordinator' && !SERVER_TYPES.has(type)) throw new ProtocolV2Error('INVALID_MESSAGE_TYPE', `Message type '${type}' is not server-to-coordinator`);
}
