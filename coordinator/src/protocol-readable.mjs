import { ORDER_LOST } from './agent-registry.mjs';
import { isPlainObject } from './protocol-checks.mjs';
import { normalizeRegisteredQueue, validateProtocolV2Payload } from './protocol-payloads.mjs';
import { REGISTERED_AGENT_STATES } from './registered-agent-contract.mjs';

function readRecord(value) {
	try { return validateProtocolV2Payload('registry_entry', value); }
	catch { return null; }
}

/**
 * An unreadable saved order comes back on every connection. Keep the bot's identity, revision and death facts intact,
 * and keep a place for each waiting order. A record without a usable identity or lifecycle cannot be admitted at all.
 */
export function readableRegisteredAgent(value) {
	if (!isPlainObject(value) || !REGISTERED_AGENT_STATES.includes(value.state)) return null;
	const whole = readRecord(value);
	if (whole !== null) return whole;
	const fields = ['schemaVersion', 'agentId', 'provider', 'model', 'reasoningEffort', 'serviceTier', 'skinVariant', 'goalRevision',
		'createdAtEpochMs', 'updatedAtEpochMs', 'death'];
	const kept = Object.fromEntries(fields.filter((field) => value[field] !== undefined).map((field) => [field, value[field]]));
	const dead = value.state === 'DEAD';
	let base = { ...kept, state: dead ? 'DEAD' : 'ERROR', queue: [] };
	if (readRecord(base) === null) return null;
	for (const field of ['entityUuid', 'gameMode', 'name', 'chatLabel', 'lastSummary']) {
		if (value[field] === undefined) continue;
		const candidate = { ...base, [field]: value[field] };
		if (readRecord(candidate) !== null) base = candidate;
	}
	const order = { ...base, state: value.state };
	for (const field of ['currentGoal', 'currentGoalSpec']) if (value[field] !== undefined) order[field] = value[field];
	const record = (value.lastError === undefined ? null : readRecord({ ...order, lastError: value.lastError }))
		?? readRecord(order) ?? readRecord({ ...base, lastError: ORDER_LOST });
	try { return { ...record, queue: normalizeRegisteredQueue(value, 'registry entry', true) }; }
	catch { return null; }
}

export function lostOrderNotice(queue = false) {
	return queue
		? { severity: 'error', code: 'QUEUE_UNREADABLE', message: "I can't read all the orders waiting for me. I'll still try each one when its turn comes, and tell you if I can't read it." }
		: { severity: 'error', code: ORDER_LOST.code, message: "I can't read the order I had, so I'm standing still. Give me a new one." };
}
