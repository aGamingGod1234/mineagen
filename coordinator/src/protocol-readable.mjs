import { MAX_IDENTIFIER_LENGTH, MAX_SUMMARY_LENGTH } from './constants.mjs';
import { boundedText, isPlainObject, nonnegativeInteger, requireIdentifier, revision } from './protocol-checks.mjs';
import { validateProtocolV2Payload } from './protocol-payloads.mjs';

/**
 * Minecraft sends every bot's record again on each new link, so refusing one for a detail would close the link for ever,
 * for all bots. What can be read of the bot is kept. Its order is kept whole or not at all: a bot whose order cannot be
 * read stands still with an error until it gets a new one, and never works on half an order.
 */

const ORDER_LOST = Object.freeze({ code: 'ORDER_UNREADABLE', message: 'The order this bot had cannot be read. Give it a new one.' });
const AT_REST = new Set(['IDLE', 'COMPLETED', 'ERROR']);

const usable = (read, otherwise) => { try { return read(); } catch { return otherwise; } };
const reads = (type, payload) => usable(() => { validateProtocolV2Payload(type, payload); return true; }, false);

/** The record without what cannot be read, and what that cost: 'details', 'queue' or 'order'. Null when it is not even clear which bot it is. */
export function readableRegisteredAgent(value) {
	if (!isPlainObject(value)) return null;
	const usually = (field) => (value[field] === undefined ? {} : { [field]: value[field] });
	const kept = Object.fromEntries(['schemaVersion', 'agentId', 'provider', 'model', 'reasoningEffort', 'skinVariant', 'goalRevision', 'createdAtEpochMs', 'updatedAtEpochMs']
		.filter((field) => value[field] !== undefined).map((field) => [field, value[field]]));
	let record = { ...kept, state: 'ERROR', queue: [], lastError: ORDER_LOST };
	if (!reads('registry_entry', record)) return null;
	for (const [field, read] of [
		['entityUuid', requireIdentifier], ['gameMode', requireIdentifier], ['serviceTier', requireIdentifier],
		['name', (text, name) => boundedText(text, name, MAX_IDENTIFIER_LENGTH)], ['chatLabel', (text, name) => boundedText(text, name, MAX_IDENTIFIER_LENGTH)],
		['lastSummary', (text, name) => boundedText(text, name, MAX_SUMMARY_LENGTH)],
	]) {
		if (value[field] === undefined || !usable(() => { read(value[field], field); return true; }, false)) continue;
		if (reads('registry_entry', { ...record, [field]: value[field] })) record = { ...record, [field]: value[field] };
	}
	const { lastError: _lost, ...rest } = record;
	const order = { ...rest, state: value.state, ...usually('currentGoal'), ...usually('currentGoalSpec'), ...usually('death') };
	const queue = { queue: value.queue, ...usually('queueGoalSpecs') };
	for (const [lost, candidate] of [
		['details', { ...order, ...queue, ...usually('lastError') }], ['details', { ...order, ...queue }],
		['queue', { ...order, ...usually('lastError') }], ['queue', order],
	]) if (reads('registry_entry', candidate)) return { payload: candidate, lost };
	return { payload: record, lost: AT_REST.has(value.state) ? 'details' : 'order' };
}

/** A new order that cannot be read still ends the old one, as in Minecraft. Null when its place in the order of things is not clear. */
export function readableGoalControl(value) {
	if (!isPlainObject(value)) return null;
	const { operation } = value;
	const kept = usable(() => ({
		operation, goalRevision: revision(value.goalRevision, 'goalRevision'),
		updatedAtEpochMs: usable(() => nonnegativeInteger(value.updatedAtEpochMs, 'updatedAtEpochMs'), Date.now()),
	}), null);
	if (kept === null) return null;
	const fields = ['goal', 'goalSpec', 'death', 'resumeGoal'].filter((field) => value[field] !== undefined);
	const candidate = { ...kept, ...Object.fromEntries(fields.map((field) => [field, value[field]])) };
	if (reads('goal_control', candidate)) return { payload: candidate, lost: 'details' };
	if (['start', 'replace', 'steer'].includes(operation)) return { payload: { ...kept, operation: 'fail' }, lost: 'order' };
	// The bot goes on with what it has. Minecraft keeps the waiting order and gives it out when its turn comes.
	if (operation === 'queue' || operation === 'dequeue') return { payload: null, lost: operation === 'queue' ? 'queue' : 'details' };
	return null;
}

/** The order inside a wake says what the message said, so it is enough without the message. */
export function readableConversationWake(value) {
	if (!isPlainObject(value)) return null;
	const control = readableGoalControl(value.control);
	if (control?.payload == null) return null;
	const transactionId = usable(() => requireIdentifier(value.transactionId, 'transactionId'), null);
	return { ...control, transactionId };
}
