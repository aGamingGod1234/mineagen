// The connection to Minecraft: handshake, queues, heartbeat and replayed results.

import { createHash, createHmac, randomBytes, timingSafeEqual } from 'node:crypto';
import { EventEmitter } from 'node:events';
import net from 'node:net';
import {
	DEFAULT_AGENT_MESSAGE_QUEUE_CAP,
	DEFAULT_CONNECTION_QUEUE_CAP,
	DEFAULT_INBOUND_AGENT_MESSAGE_QUEUE_CAP,
	LOOPBACK_HOST,
	MAX_BRIDGE_SECRET_LENGTH,
	MAX_LINE_BYTES,
	MAX_REASON_CODE_LENGTH,
	MAX_RESULT_MESSAGE_LENGTH,
} from './constants.mjs';
import { JsonlDecoder, encodeJsonLine } from './jsonl.mjs';
import { MessageIdGenerator } from './message-id.mjs';
import {
	ProtocolV2Error,
	SCHEMA_DRIFT_REPAIRS,
	boundedText,
	isPlainObject,
	nonnegativeInteger,
	positiveInteger,
	requireIdentifier,
	requireTraceId,
	revision,
	withInboundEnvelopeContext,
} from './protocol-checks.mjs';
import { createProtocolV2Envelope, validateEnvelopeHeader, validateProtocolV2Envelope } from './protocol-envelope.mjs';
import { KEPT_INVENTORIES } from './protocol-observation.mjs';
import {
	MAX_REGISTRY_ENTRY_BYTES,
	MAX_REGISTRY_SNAPSHOT_AGENTS,
	REGISTRY_FRAGMENT_BYTES,
	TERMINAL_ACTION_STATES,
	authenticationToken,
	launchIdentity,
	normalizeActionResult,
	validateProtocolV2Payload,
} from './protocol-payloads.mjs';
import { readableConversationWake, readableGoalControl, readableRegisteredAgent } from './protocol-readable.mjs';

const REVISION_GUARDED_INBOUND_TYPES = new Set(['plan_facts', 'advancement_granted', 'entity_killed', 'observation', 'inspection_result', 'conversation_event', 'action_progress', 'action_result', 'goal_completion_result']);
const REVISION_GUARDED_OUTBOUND_TYPES = new Set(['agent_ready', 'planning_state', 'goal_completed', 'conversation_wake_ack', 'request_observation', 'inspection_request', 'action_command', 'action_cancel', 'agent_error', 'verbose_event']);
// Snapshots that the next message of the same type supersedes. Once ready, a payload of one of these that fails validation
// is dropped and reported instead of closing the session: a reconnect cannot cure an emitter and schema that disagree.
const SUPERSEDED_INBOUND_TYPES = new Set(['observation', 'action_progress']);
const MAX_CONSECUTIVE_SNAPSHOT_REJECTIONS = 8;
// Their content comes from whoever is talking or typed the goal, so a refused payload costs only itself, however many are
// refused in a row, and the link every agent shares stays up. A goal_spec_request moves nothing: it only asks for a goal to be
// worked out. A goal_control or conversation_wake moves the goal revision in Minecraft, so it is never just dropped: see
// #acceptReadablePart.
const COSTS_ONLY_ITSELF = new Set(['conversation_event', 'goal_spec_request']);
const REGISTRY_TYPES = new Set(['hello_ack', 'registry_entry', 'agent_registered']);
// Messages waiting for one agent: enough for thirty people in one second while its inbox waits for a busy disk. Without a share
// of their own, enough people talking at once would fill the queue that results and observations need, and a full queue closes
// the link. An operator's message may use more, so a crowd cannot keep an operator from being heard.
const WAITING_CONVERSATIONS = Object.freeze({ perAgent: 16, agentShare: 0.5, linkShare: 0.5 });
const WAITING_OPERATOR_CONVERSATIONS = Object.freeze({ perAgent: 24, agentShare: 0.75, linkShare: 0.625 });
const MAX_TRACKED_PAYLOAD_REJECTIONS = 64;
const MAX_TRACKED_MESSAGE_IDS = 4_096;
const MAX_TRACKED_TERMINAL_ACTION_IDS = 4_096;
const DEFAULT_INBOUND_DISPATCH_BATCH = 32;
const INSPECTION_OUTBOUND_TYPES = new Set(['inspection_request', 'request_observation']);
const RESERVED_OUTBOUND_TYPES = new Set(['agent_ready', 'goal_completed', 'conversation_wake_ack', 'action_command', 'action_cancel', 'action_result_ack', 'agent_error', 'heartbeat']);
// Bounded room for readiness, command, cancellation and acknowledgement even when inspections occupy every ordinary slot.
const AGENT_CONTROL_RESERVE = 4;
const CONNECTION_CONTROL_RESERVE = 64;
const OUTBOUND_CONTROL_BURST = 4;
const DEFAULT_HANDSHAKE_TIMEOUT_MS = 5_000;
const DEFAULT_HEARTBEAT_INTERVAL_MS = 5_000;
const DEFAULT_HEARTBEAT_TIMEOUT_MS = 15_000;
const PENDING_SERVER_INSTANCE_ID = 'pending';
const AUTHENTICATION_CONTEXT = 'mineagen-v2';
const ACTION_RESULT_REPLAY_CONTEXT = 'mineagen-v2-action-result-replay';

export class MultiplexedServerBridge extends EventEmitter {
	#host;
	#port;
	#secret;
	#launchId;
	#expectedServerInstanceId;
	#serverInstanceId;
	#socketFactory;
	#schedule;
	#cancelSchedule;
	#scheduleDeadline;
	#monotonicNow;
	#cancelDeadline;
	#currentRevision;
	#handshakeTimeoutMs;
	#heartbeatIntervalMs;
	#heartbeatTimeoutMs;
	#initialReconnectDelayMs;
	#maxReconnectDelayMs;
	#reconnectDelayMs;
	#connectionQueueCap;
	#agentQueueCap;
	#inboundConnectionQueueCap;
	#inboundAgentQueueCap;
	#inboundDispatchBatch;
	#trackedTerminalActionIdCap;
	#messageIds;
	#audit;
	#randomNonce;
	#scheduleInbound;
	#socket = null;
	#decoder = null;
	#registryTransfer = null;
	/** Bots of whose record nothing can be read: what comes for them is passed over, and the link stays up for the others. */
	#unreadableAgentIds = new Set();
	#lostOrders = new Map();
	#registryFragment = null;
	#running = false;
	#ready = false;
	#actionIssuer = false;
	#recovering = false;
	#challengeMessageId = null;
	#helloMessageId = null;
	#clientNonce = null;
	#serverNonce = null;
	#reconnectHandle = null;
	#handshakeDeadlineHandle = null;
	#handshakeDeadlineToken = 0;
	#heartbeatDeadlineHandle = null;
	#serverPaused = false;
	#heartbeatDeadlineToken = 0;
	#heartbeatProbeHandle = null;
	#heartbeatProbeToken = 0;
	#connectionEpoch = 0;
	#outboundQueue = [];
	#outboundAgentOrder = [[], []];
	#outboundControlBurst = 0;
	#queuedByAgent = new Map();
	#writeBlocked = false;
	#blockedWriteEntry = null;
	#inboundQueue = [];
	#waitingConversations = new Map();
	#waitingConversationCount = 0;
	#inboundEntries = new Set();
	#inboundQueuedByAgent = new Map();
	#inboundDispatchScheduled = false;
	#inboundReadPaused = false;
	#receivingData = false;
	#inboundMessageIds = new Set();
	#terminalActionIds = new Set();
	#issuedActionIds = new Set();
	#terminalActionsByGoal = new Map();
	#terminalResultsByKey = new Map();
	#acknowledgedTerminalActionIds = new Set();
	#retiredTerminalActionIds = new Set();
	#retiredTerminalResultsByKey = new Map();
	#knownAgentIds = new Set();
	#retiredAgentIds = new Set();
	#observedRevisions = new Map();
	#payloadRejections = new Map();
	// Per connection: the last full inventory each agent's observations carried, by hash, and agents owed a full one.
	#inventoryBaselines = new Map();
	#inventoryResendRequested = new Set();
	#inventoryMisses = 0;
	#snapshotRejectionStreaks = new Map();
	/** Agents asked to re-announce what they missed: the last observation accepted before the drops, and drops since asking. */
	#resyncRequested = new Map();
	/** The event sequence of each agent's last accepted observation: a resync counts the server's changes from it. */
	#acceptedObservationSequence = new Map();

	constructor(config, { audit = null, ...dependencies } = {}) {
		super();
		if (!isPlainObject(config)) throw new TypeError('multiplexed bridge config must be an object');
		this.#host = config.host ?? LOOPBACK_HOST;
		if (this.#host !== LOOPBACK_HOST) throw new ProtocolV2Error('LOOPBACK_REQUIRED', `Multiplexed bridge host must be ${LOOPBACK_HOST}`);
		this.#port = requirePort(config.port);
		this.#secret = requireSecret(config.secret);
		const configuredLaunchId = config.launchId ?? process.env.ARENA_AGENT_COORDINATOR_LAUNCH_ID;
		this.#launchId = configuredLaunchId === undefined || configuredLaunchId === null || configuredLaunchId === ''
			? null
			: launchIdentity(configuredLaunchId);
		this.#expectedServerInstanceId = config.serverInstanceId === undefined ? null : requireIdentifier(config.serverInstanceId, 'serverInstanceId');
		this.#serverInstanceId = this.#expectedServerInstanceId ?? PENDING_SERVER_INSTANCE_ID;
		this.#socketFactory = dependencies.socketFactory ?? (() => net.createConnection({ host: this.#host, port: this.#port }));
		this.#schedule = dependencies.schedule ?? ((callback, delay) => setTimeout(callback, delay));
		this.#cancelSchedule = dependencies.cancelSchedule ?? clearTimeout;
		this.#scheduleDeadline = dependencies.scheduleDeadline ?? defaultDeadlineSchedule;
		this.#cancelDeadline = dependencies.cancelDeadline ?? clearTimeout;
		this.#monotonicNow = dependencies.monotonicNow ?? (() => performance.now());
		this.#currentRevision = dependencies.currentRevision ?? (() => null);
		this.#handshakeTimeoutMs = positiveInteger(config.handshakeTimeoutMs ?? DEFAULT_HANDSHAKE_TIMEOUT_MS, 'handshakeTimeoutMs');
		this.#heartbeatIntervalMs = positiveInteger(config.heartbeatIntervalMs ?? DEFAULT_HEARTBEAT_INTERVAL_MS, 'heartbeatIntervalMs');
		this.#heartbeatTimeoutMs = positiveInteger(config.heartbeatTimeoutMs ?? DEFAULT_HEARTBEAT_TIMEOUT_MS, 'heartbeatTimeoutMs');
		if (this.#heartbeatTimeoutMs <= this.#heartbeatIntervalMs) throw new TypeError('heartbeatTimeoutMs must be greater than heartbeatIntervalMs');
		this.#initialReconnectDelayMs = positiveInteger(config.reconnectDelayMs ?? 500, 'reconnectDelayMs');
		this.#maxReconnectDelayMs = positiveInteger(config.maxReconnectDelayMs ?? 5_000, 'maxReconnectDelayMs');
		if (this.#maxReconnectDelayMs < this.#initialReconnectDelayMs) throw new TypeError('maxReconnectDelayMs must be at least reconnectDelayMs');
		this.#reconnectDelayMs = this.#initialReconnectDelayMs;
		this.#connectionQueueCap = positiveInteger(config.connectionQueueCap ?? DEFAULT_CONNECTION_QUEUE_CAP, 'connectionQueueCap');
		this.#agentQueueCap = positiveInteger(config.agentQueueCap ?? DEFAULT_AGENT_MESSAGE_QUEUE_CAP, 'agentQueueCap');
		this.#inboundConnectionQueueCap = positiveInteger(config.inboundConnectionQueueCap ?? DEFAULT_CONNECTION_QUEUE_CAP, 'inboundConnectionQueueCap');
		this.#inboundAgentQueueCap = positiveInteger(config.inboundAgentQueueCap ?? DEFAULT_INBOUND_AGENT_MESSAGE_QUEUE_CAP, 'inboundAgentQueueCap');
		this.#inboundDispatchBatch = positiveInteger(config.inboundDispatchBatch ?? DEFAULT_INBOUND_DISPATCH_BATCH, 'inboundDispatchBatch');
		this.#trackedTerminalActionIdCap = positiveInteger(config.trackedTerminalActionIdCap ?? MAX_TRACKED_TERMINAL_ACTION_IDS, 'trackedTerminalActionIdCap');
		this.#messageIds = dependencies.messageIds ?? new MessageIdGenerator('coordinator-v2');
		this.#randomNonce = dependencies.randomNonce ?? (() => randomBytes(32).toString('base64url'));
		this.#scheduleInbound = dependencies.scheduleInbound ?? queueMicrotask;
		if (audit !== null && typeof audit !== 'function') throw new TypeError('audit must be a function or null');
		this.#audit = audit;
	}

	get ready() { return this.#ready; }
	get connectionEpoch() { return this.#connectionEpoch; }
	get serverInstanceId() { return this.#ready ? this.#serverInstanceId : null; }
	get knownAgentIds() { return [...this.#knownAgentIds]; }

	start() {
		if (this.#running) return;
		this.#running = true;
		this.#connect();
	}

	stop() {
		if (!this.#running) return;
		this.#running = false;
		this.#ready = false;
		this.#recovering = false;
		this.#clearConnectionDeadlines();
		if (this.#reconnectHandle !== null) {
			this.#cancelSchedule(this.#reconnectHandle);
			this.#reconnectHandle = null;
		}
		this.#clearOutboundQueue(new ProtocolV2Error('BRIDGE_STOPPED', 'Multiplexed bridge stopped'));
		this.#clearInboundQueue();
		this.#socket?.destroy();
		this.#socket = null;
	}

	async send(type, agentId, payload, { connectionEpoch = this.#connectionEpoch } = {}) {
		if (!this.#ready) return Promise.reject(new ProtocolV2Error('BRIDGE_NOT_READY', 'Multiplexed bridge handshake is incomplete'));
		if (connectionEpoch !== this.#connectionEpoch) return Promise.reject(new ProtocolV2Error('STALE_CONNECTION_EPOCH', `Bridge connection epoch ${connectionEpoch} is no longer active`));
		if (agentId !== 'server' && !this.#knownAgentIds.has(agentId)
				&& !this.#canAcknowledgeRetiredResult(type, agentId, payload)) {
			throw new ProtocolV2Error('UNKNOWN_AGENT', `Cannot send a message for unknown agent '${agentId}'`);
		}
		const envelope = createProtocolV2Envelope({
			serverInstanceId: this.#serverInstanceId,
			agentId,
			type,
			messageId: this.#messageIds.next(),
			payload: type === 'action_command' && !this.#actionIssuer ? withoutIssuer(payload) : payload,
		});
		validateProtocolV2Envelope(envelope, { direction: 'coordinator_to_server' });
		this.#assertRevision(envelope, REVISION_GUARDED_OUTBOUND_TYPES);
		if (type === 'verbose_event') return this.#sendLossy(envelope);
		return this.#enqueue(envelope);
	}

	#connect() {
		if (!this.#running) return;
		const connectionEpoch = ++this.#connectionEpoch;
		const socket = this.#socketFactory();
		this.#socket = socket;
		this.#decoder = new JsonlDecoder({ maxBytes: MAX_LINE_BYTES });
		socket.setNoDelay?.(true);
		socket.on('connect', () => this.#onConnect(socket, connectionEpoch));
		socket.on('data', (chunk) => this.#onData(socket, connectionEpoch, chunk));
		socket.on('drain', () => this.#onDrain(socket, connectionEpoch));
		socket.on('error', (error) => {
			if (this.#isCurrentConnection(socket, connectionEpoch)) this.#emitSafely('transportError', error);
		});
		socket.on('close', () => this.#onClose(socket, connectionEpoch));
	}

	#onConnect(socket, connectionEpoch) {
		if (!this.#isCurrentConnection(socket, connectionEpoch)) return;
		this.#inboundMessageIds.clear();
		this.#unreadableAgentIds.clear();
		this.#lostOrders.clear();
		this.#snapshotRejectionStreaks.clear();
		this.#resyncRequested.clear();
		this.#acceptedObservationSequence.clear();
		this.#observedRevisions.clear();
		this.#inventoryBaselines.clear();
		this.#inventoryResendRequested.clear();
		this.#clearInboundQueue();
		this.#clientNonce = authenticationToken(this.#randomNonce(), 'clientNonce');
		this.#serverNonce = null;
		const messageId = this.#messageIds.next();
		this.#challengeMessageId = messageId;
		this.#helloMessageId = null;
		const challenge = createProtocolV2Envelope({
			serverInstanceId: this.#serverInstanceId,
			agentId: 'server',
			type: 'auth_challenge',
			messageId,
			payload: { clientNonce: this.#clientNonce },
		});
		const encoded = encodeJsonLine(challenge);
		this.#invokeAudit('coordinator_to_server', challenge);
		try {
			socket.write(encoded);
			this.#scheduleHandshakeDeadline(socket, connectionEpoch);
		} catch (error) {
			this.#fail(error, socket, connectionEpoch);
		}
	}

	async #onData(socket, connectionEpoch, chunk) {
		if (!this.#isCurrentConnection(socket, connectionEpoch)) return;
		let messages;
		try {
			messages = this.#decoder.push(chunk);
		} catch (error) {
			const readable = this.#linesAround(error);
			this.#fail(error, socket, connectionEpoch);
			this.#dropConversations(readable, connectionEpoch);
			return;
		}
		this.#receivingData = connectionEpoch;
		try {
			for (const [at, value] of messages.entries()) {
				try {
					if (!this.#isCurrentConnection(socket, connectionEpoch)) { this.#dropConversations(messages.slice(at), connectionEpoch); return; }
					if (this.#inboundFull(value)) {
						this.#drainInbound();
						if (this.#inboundFull(value)) {
							// Let already-resolved waitUntil work finish while reads are paused before applying the hard cap.
							socket.pause?.();
							this.#inboundReadPaused = true;
							await new Promise((resolve) => setImmediate(resolve));
							if (!this.#isCurrentConnection(socket, connectionEpoch)) { this.#dropConversations(messages.slice(at), connectionEpoch); return; }
						}
					}
					if (this.#expandInventoryMarker(value, connectionEpoch)) this.#accept(value, socket, connectionEpoch);
				} catch (error) {
					this.#fail(withInboundEnvelopeContext(error, value), socket, connectionEpoch);
					this.#dropConversations(messages.slice(at), connectionEpoch);
					return;
				}
			}
		} finally {
			if (this.#receivingData === connectionEpoch) this.#receivingData = false;
		}
		if (this.#inboundQueue.length > 0) this.#drainInbound();
		this.#resumeInboundReads(socket, connectionEpoch);
	}

	#accept(value, socket, connectionEpoch) {
		let envelope;
		let payloadError = null;
		let resultError = null;
		let corruptSnapshot = false;
		try {
			envelope = validateProtocolV2Envelope(value, { direction: 'server_to_coordinator' });
		} catch (error) {
			const header = validateEnvelopeHeader(value, 'server_to_coordinator');
			if (this.#acceptReadablePart(header, value, error, socket, connectionEpoch)) return;
			if (!this.#ready) throw error;
			const readable = header.type === 'action_result' ? readableActionResult(value.payload) : null;
			if (readable === null && !SUPERSEDED_INBOUND_TYPES.has(header.type) && !COSTS_ONLY_ITSELF.has(header.type)) throw error;
			if (readable !== null) {
				envelope = validateProtocolV2Envelope({ ...value, payload: readable }, { direction: 'server_to_coordinator' });
				resultError = error;
			} else payloadError = error;
			if (readable === null && SCHEMA_DRIFT_REPAIRS.has(error)) {
				// This copy is never delivered: the whole snapshot is rejected below.
				const payload = structuredClone(value.payload);
				for (;;) {
					try {
						envelope = { ...header, payload: validateProtocolV2Payload(header.type, payload) };
						break;
					} catch (knownError) {
						const discard = SCHEMA_DRIFT_REPAIRS.get(knownError);
						if (discard !== undefined) { discard(); continue; }
						payloadError = knownError;
						break;
					}
				}
			}
			if (envelope === undefined) {
				// The guards below still need a valid goal revision, so a snapshot's missing or bad revision stays fatal.
				corruptSnapshot = !COSTS_ONLY_ITSELF.has(header.type);
				envelope = { ...header, payload: { goalRevision: value.payload.goalRevision } };
			}
		}
		if (payloadError === null) this.#invokeAudit('server_to_coordinator', envelope.type === 'auth_response'
			? { ...envelope, payload: { ...envelope.payload, proof: '[REDACTED]' } }
			: envelope);
		if (this.#inboundMessageIds.has(envelope.messageId)) throw new ProtocolV2Error('DUPLICATE_MESSAGE', `Duplicate message ID '${envelope.messageId}'`);
		rememberBounded(this.#inboundMessageIds, envelope.messageId, MAX_TRACKED_MESSAGE_IDS);
		if (this.#serverNonce !== null && envelope.serverInstanceId !== this.#serverInstanceId) throw new ProtocolV2Error('SERVER_INSTANCE_MISMATCH', 'Server instance changed during authentication or registry delivery');
		if (envelope.type === 'registry_fragment') {
			this.#acceptRegistryFragment(envelope, socket, connectionEpoch);
			return;
		}
		if (this.#registryFragment !== null) throw new ProtocolV2Error('INVALID_FRAGMENT', 'Fragmented message was interrupted');
		if (this.#registryTransfer !== null) {
			this.#acceptRegistryEntry(envelope, socket, connectionEpoch);
			return;
		}
		if (envelope.type === 'registry_entry' || envelope.type === 'registry_complete') throw new ProtocolV2Error('INVALID_REGISTRY_SNAPSHOT', 'Registry transfer has not started');
		if (!this.#ready) {
			if (this.#serverNonce === null) this.#acceptAuthResponse(envelope, socket, connectionEpoch);
			else this.#acceptHelloAck(envelope, socket, connectionEpoch);
			return;
		}
		if (envelope.serverInstanceId !== this.#serverInstanceId) throw new ProtocolV2Error('SERVER_INSTANCE_MISMATCH', 'Server instance changed during an authenticated session');
		this.#trackInboundRevision(envelope);
		try {
			this.#assertRevision(envelope, REVISION_GUARDED_INBOUND_TYPES);
		} catch (error) {
			if (!COSTS_ONLY_ITSELF.has(envelope.type)) throw error;
			payloadError ??= error;
		}
		let known;
		try { known = this.#trackTerminalResult(envelope); }
		catch (error) { throw resultError ?? error; }
		if (known) {
			void this.acknowledgeActionResult(envelope.agentId, envelope.payload, { connectionEpoch }).catch(() => {});
			return;
		}
		if (envelope.type === 'agent_registered') {
			this.#retiredAgentIds.delete(envelope.agentId);
			if (!this.#knownAgentIds.has(envelope.agentId)) {
				if (this.#knownAgentIds.size >= MAX_REGISTRY_SNAPSHOT_AGENTS) {
					throw new ProtocolV2Error('REGISTRY_CAP_EXCEEDED', 'Live agent registry exceeds the bounded protocol capacity');
				}
				this.#knownAgentIds.add(envelope.agentId);
			}
		}
		if (this.#unreadableAgentIds.has(envelope.agentId)) {
			if (envelope.type !== 'agent_registered') return;
			this.#unreadableAgentIds.delete(envelope.agentId);
		}
		const retainedRetiredResult = envelope.type === 'action_result'
			&& TERMINAL_ACTION_STATES.has(envelope.payload.state)
			&& this.#retiredAgentIds.has(envelope.agentId);
		if (envelope.agentId !== 'server' && !this.#knownAgentIds.has(envelope.agentId)
				&& envelope.type !== 'agent_registered' && !retainedRetiredResult) {
			throw new ProtocolV2Error('UNKNOWN_AGENT', `Message references unknown agent '${envelope.agentId}'`);
		}
		const streak = `${envelope.agentId}\0${envelope.type}`;
		if (payloadError !== null) {
			if (corruptSnapshot) {
				const inARow = (this.#snapshotRejectionStreaks.get(streak) ?? 0) + 1;
				if (inARow >= MAX_CONSECUTIVE_SNAPSHOT_REJECTIONS) {
					// The server keeps sending snapshots this agent can never use: reconnect rather than run blind.
					throw new ProtocolV2Error('REPEATED_SNAPSHOT_REJECTION',
						`${inARow} ${envelope.type} snapshots in a row for '${envelope.agentId}' failed validation; last: ${payloadError.code ?? 'PROTOCOL_ERROR'} ${payloadError.message}`,
						{ cause: payloadError });
				}
				this.#snapshotRejectionStreaks.delete(streak);
				if (this.#snapshotRejectionStreaks.size >= MAX_TRACKED_PAYLOAD_REJECTIONS) this.#snapshotRejectionStreaks.delete(this.#snapshotRejectionStreaks.keys().next().value);
				this.#snapshotRejectionStreaks.set(streak, inARow);
				// The server counted the dropped observation as delivered, so a wake it carried (a creeper starting to swell) would never come again.
				if (envelope.type === 'observation') {
					const pending = this.#resyncRequested.get(envelope.agentId);
					if (pending === undefined) {
						this.#requestResync(envelope.agentId, envelope.payload.goalRevision, this.#acceptedObservationSequence.get(envelope.agentId), connectionEpoch);
					} else pending.dropped += 1;
				}
			}
			this.#reportRejectedPayload(envelope, value, payloadError, connectionEpoch);
			return;
		}
		if (resultError !== null) this.#reportRejectedPayload(envelope, value, resultError, connectionEpoch, 'Kept only the outcome of');
		this.#snapshotRejectionStreaks.delete(streak);
		if (envelope.type === 'observation' && envelope.payload.eventSequence !== undefined) {
			this.#acceptedObservationSequence.delete(envelope.agentId);
			this.#acceptedObservationSequence.set(envelope.agentId, envelope.payload.eventSequence);
			if (this.#acceptedObservationSequence.size > MAX_REGISTRY_SNAPSHOT_AGENTS) this.#acceptedObservationSequence.delete(this.#acceptedObservationSequence.keys().next().value);
		}
		if (envelope.type === 'observation' && this.#resyncRequested.has(envelope.agentId)) {
			// Still counted from the last observation accepted before the drops: later ones were changes against dropped ones.
			// The server forces attention on its answer, so a quiet observation already on its way is not taken for it.
			const pending = this.#resyncRequested.get(envelope.agentId);
			if (pending.dropped > 0) this.#requestResync(envelope.agentId, envelope.payload.goalRevision, pending.from, connectionEpoch);
			else if (envelope.payload.attention === true) this.#resyncRequested.delete(envelope.agentId);
		}
		if (envelope.type === 'agent_registered' || envelope.type === 'agent_removed') {
			this.#resyncRequested.delete(envelope.agentId);
			this.#acceptedObservationSequence.delete(envelope.agentId);
			for (const type of SUPERSEDED_INBOUND_TYPES) this.#snapshotRejectionStreaks.delete(`${envelope.agentId}\0${type}`);
		}
		if (envelope.type === 'agent_removed') {
			rememberBounded(this.#retiredAgentIds, envelope.agentId, MAX_TRACKED_TERMINAL_ACTION_IDS);
			this.#knownAgentIds.delete(envelope.agentId);
			this.#observedRevisions.delete(envelope.agentId);
			this.#terminalActionsByGoal.delete(envelope.agentId);
		}
		if (envelope.type === 'heartbeat' && !this.#acceptHeartbeat(envelope.payload, socket, connectionEpoch)) return;
		const event = { ...envelope, connectionEpoch };
		this.#enqueueInbound(event, socket, connectionEpoch);
	}

	/**
	 * A bot's record, a new order or a wake with something in it that cannot be read. Minecraft sends these again on every new
	 * link, so refusing one would keep all bots cut off. It costs at most that one bot its order, and the players are told.
	 * True when the message has been dealt with.
	 */
	#acceptReadablePart(header, value, error, socket, connectionEpoch) {
		const { type, agentId } = header;
		if (REGISTRY_TYPES.has(type) ? this.#serverNonce === null || (type === 'agent_registered' && !this.#ready) : !this.#ready) return false;
		const kept = (payload, otherType = type) => {
			this.#accept(validateProtocolV2Envelope({ ...value, type: otherType, payload }, { direction: 'server_to_coordinator' }), socket, connectionEpoch);
			return true;
		};
		if (type === 'hello_ack') {
			if (!Array.isArray(value.payload.registry)) return false;
			const lost = new Map(), unreadable = [];
			const registry = value.payload.registry.flatMap((entry) => {
				const readable = readableRegisteredAgent(entry);
				if (readable === null) { if (typeof entry?.agentId === 'string') unreadable.push(entry.agentId); return []; }
				if (readable.lost !== 'details') lost.set(entry.agentId, readable.lost);
				return [readable.payload];
			});
			let envelope;
			// Something else in the greeting may be what cannot be read.
			try { envelope = validateProtocolV2Envelope({ ...value, payload: { ...value.payload, registry } }, { direction: 'server_to_coordinator' }); }
			catch { return false; }
			this.#lostOrders = lost;
			this.#unreadableAgentIds = new Set(unreadable);
			this.#reportRejectedPayload(header, value, error, connectionEpoch, 'Kept what can be read of');
			this.#accept(envelope, socket, connectionEpoch);
			return true;
		}
		if (type === 'registry_entry' || type === 'agent_registered') {
			if (type === 'registry_entry' && this.#registryTransfer === null) return false;
			const readable = readableRegisteredAgent(value.payload);
			this.#reportRejectedPayload(header, value, error, connectionEpoch, readable === null ? 'Dropped' : 'Kept what can be read of');
			if (readable === null) {
				if (type === 'registry_entry') {
					if (this.#registryTransfer.ids.has(agentId)) return false;
					this.#registryTransfer.ids.add(agentId);
					this.#registryTransfer.unreadable += 1;
				}
				if (!this.#knownAgentIds.has(agentId)) this.#unreadableAgentIds.add(agentId);
				return true;
			}
			if (readable.lost !== 'details') this.#lostOrders.set(agentId, readable.lost);
			kept(readable.payload);
			if (type === 'agent_registered') {
				this.#lostOrders.delete(agentId);
				if (readable.lost !== 'details') this.#tellLostOrder(agentId, readable.lost, connectionEpoch);
			}
			return true;
		}
		if (type !== 'goal_control' && type !== 'conversation_wake') return false;
		const readable = type === 'goal_control' ? readableGoalControl(value.payload) : readableConversationWake(value.payload);
		if (readable === null) return false;
		this.#reportRejectedPayload(header, value, error, connectionEpoch, readable.lost === 'details' ? 'Kept what can be read of' : 'Dropped the order in');
		if (this.#unreadableAgentIds.has(agentId)) return true;
		if (!this.#knownAgentIds.has(agentId)) return false;
		// A wake comes again on every new link until it is answered; the bot's record then already has its order.
		const already = type === 'conversation_wake' && this.#trackedRevision(agentId) >= readable.payload.goalRevision;
		if (readable.payload !== null && !already) kept(readable.payload, 'goal_control');
		if (type === 'conversation_wake' && readable.transactionId !== null) {
			void this.send('conversation_wake_ack', agentId, { transactionId: readable.transactionId, goalRevision: this.#trackedRevision(agentId) }, { connectionEpoch }).catch(() => {});
		}
		if (readable.lost !== 'details' && !already) this.#tellLostOrder(agentId, readable.lost, connectionEpoch);
		return true;
	}

	#tellLostOrder(agentId, lost, connectionEpoch) {
		const payload = lost === 'queue'
			? { severity: 'error', code: 'QUEUE_UNREADABLE', message: "I can't read all the orders waiting for me. I'll still try each one when its turn comes, and tell you if I can't read it." }
			: { severity: 'error', code: 'ORDER_UNREADABLE', message: "I can't read the order I had, so I'm standing still. Give me a new one." };
		void this.send('agent_notice', agentId, payload, { connectionEpoch }).catch(() => {});
	}

	#requestResync(agentId, goalRevision, from, connectionEpoch) {
		this.#resyncRequested.set(agentId, { dropped: 0, from });
		void this.send('request_observation', agentId, { goalRevision, resync: true, ...(from === undefined ? {} : { acceptedEventSequence: from }) },
			{ connectionEpoch }).catch(() => {});
	}

	/** Report drift only after the normal delivery, identity and revision guards have passed. */
	#reportRejectedPayload(header, value, error, connectionEpoch, what = 'Dropped') {
		// Each one, unlike the report below: the players are told of every message that is lost.
		if (header.type === 'conversation_event') this.#emitSafely('conversationDropped', { agentId: header.agentId, payload: value.payload, error, connectionEpoch });
		const key = `${header.type}\0${error.message}`;
		const count = (this.#payloadRejections.get(key) ?? 0) + 1;
		this.#payloadRejections.delete(key);
		if (this.#payloadRejections.size >= MAX_TRACKED_PAYLOAD_REJECTIONS) this.#payloadRejections.delete(this.#payloadRejections.keys().next().value);
		this.#payloadRejections.set(key, count);
		// Report the 1st, 2nd, 4th, 8th... repeat: a persistent mismatch stays visible without one line per message.
		if ((count & (count - 1)) !== 0) return;
		const contextual = withInboundEnvelopeContext(error, value);
		const rejected = new ProtocolV2Error('INBOUND_MESSAGE_REJECTED',
			`${what} one ${header.type}, connection kept (${count} so far with this error): ${error.code ?? 'PROTOCOL_ERROR'} ${contextual.message}`,
			{ cause: error });
		this.#emitSafely('messageRejected', { error: rejected, type: header.type, agentId: header.agentId, messageId: header.messageId, count, connectionEpoch });
	}

	#acceptRegistryFragment(envelope, socket, connectionEpoch) {
		const part = envelope.payload;
		if (this.#serverNonce === null || (!this.#ready && this.#registryTransfer === null)
				|| (part.type === 'registry_entry') !== (this.#registryTransfer !== null)) {
			throw new ProtocolV2Error('INVALID_FRAGMENT', 'Fragment is outside its authenticated delivery phase');
		}
		let pending = this.#registryFragment;
		if (pending === null) {
			if (part.index !== 0) throw new ProtocolV2Error('INVALID_FRAGMENT', 'Fragment sequence must start at zero');
			pending = this.#registryFragment = { messageId: part.messageId, type: part.type, agentId: envelope.agentId, totalBytes: part.totalBytes, index: 0, bytes: 0, chunks: [] };
		}
		if (part.index !== pending.index || part.messageId !== pending.messageId || part.type !== pending.type
				|| envelope.agentId !== pending.agentId || part.totalBytes !== pending.totalBytes) throw new ProtocolV2Error('INVALID_FRAGMENT', 'Fragment identity or sequence changed');
		const bytes = Buffer.from(part.data, 'base64');
		const remaining = pending.totalBytes - pending.bytes;
		if (bytes.toString('base64') !== part.data || bytes.length !== Math.min(REGISTRY_FRAGMENT_BYTES, remaining)) throw new ProtocolV2Error('INVALID_FRAGMENT', 'Fragment length does not match the declared message');
		pending.chunks.push(bytes);
		pending.bytes += bytes.length;
		pending.index++;
		if (pending.bytes !== pending.totalBytes) return;
		this.#registryFragment = null;
		// Use the real strict JSONL parser: duplicate fields and invalid UTF-8 stay errors.
		const decoder = new JsonlDecoder({ maxBytes: MAX_REGISTRY_ENTRY_BYTES });
		const messages = decoder.push(Buffer.concat([...pending.chunks, Buffer.from('\n')]));
		if (messages.length !== 1) throw new ProtocolV2Error('INVALID_FRAGMENT', 'Fragmented payload must contain exactly one object');
		const [payload] = messages;
		decoder.finish();
		const reassembled = { protocolVersion: 2, serverInstanceId: envelope.serverInstanceId, agentId: pending.agentId, type: pending.type, messageId: pending.messageId, payload };
		if (this.#expandInventoryMarker(reassembled, connectionEpoch)) this.#accept(reassembled, socket, connectionEpoch);
	}

	/**
	 * Runs on the raw message before #accept, so validation, audit and delivery all see the full inventory. False drops the
	 * message: a marker whose inventory this connection never received is never delivered stale or empty.
	 */
	#expandInventoryMarker(value, connectionEpoch) {
		if (!this.#ready || !isPlainObject(value) || typeof value.agentId !== 'string') return true;
		if (value.type === 'agent_registered' || value.type === 'agent_removed') {
			this.#inventoryBaselines.delete(value.agentId);
			this.#inventoryResendRequested.delete(value.agentId);
			return true;
		}
		if (value.type !== 'observation' || !isPlainObject(value.payload) || !this.#knownAgentIds.has(value.agentId)) return true;
		const expanded = expandInventoryMarker(this.#inventoryBaselines, value.agentId, value.payload);
		if (expanded !== null) {
			if (Object.hasOwn(value.payload, 'inventoryHash')) this.#inventoryResendRequested.delete(value.agentId);
			value.payload = expanded;
			return true;
		}
		this.#inventoryMisses += 1;
		const count = this.#inventoryMisses;
		if ((count & (count - 1)) === 0) {
			const error = new ProtocolV2Error('INBOUND_MESSAGE_REJECTED',
				`Dropped one observation, connection kept (${count} so far with this error): INVENTORY_BASELINE_UNKNOWN agent '${value.agentId}' inventory marker has no full inventory on this connection`);
			this.#emitSafely('messageRejected', { error, type: 'observation', agentId: value.agentId, messageId: value.messageId, count, connectionEpoch });
		}
		if (!this.#inventoryResendRequested.has(value.agentId)) {
			this.#inventoryResendRequested.add(value.agentId);
			// The server counted the dropped observation as delivered: also ask it to announce again what that one carried.
			const accepted = this.#resyncRequested.get(value.agentId)?.from ?? this.#acceptedObservationSequence.get(value.agentId);
			const request = { goalRevision: value.payload.goalRevision, fullInventory: true, resync: true, ...(accepted === undefined ? {} : { acceptedEventSequence: accepted }) };
			Promise.resolve().then(() => this.send('request_observation', value.agentId, request, { connectionEpoch }))
				.catch(() => this.#inventoryResendRequested.delete(value.agentId));
		}
		return false;
	}

	#acceptRegistryEntry(envelope, socket, connectionEpoch) {
		const transfer = this.#registryTransfer;
		if (envelope.type === 'registry_entry') {
			if (transfer.entries.length + transfer.unreadable >= transfer.ack.payload.registryCount || envelope.agentId !== envelope.payload.agentId
					|| transfer.ids.has(envelope.agentId)) throw new ProtocolV2Error('INVALID_REGISTRY_SNAPSHOT', 'Registry entry count or identity is invalid');
			transfer.ids.add(envelope.agentId);
			transfer.entries.push(envelope.payload);
			return;
		}
		if (envelope.type !== 'registry_complete' || envelope.payload.replyTo !== transfer.ack.messageId
				|| envelope.payload.count !== transfer.entries.length + transfer.unreadable || envelope.payload.count !== transfer.ack.payload.registryCount) throw new ProtocolV2Error('INVALID_REGISTRY_SNAPSHOT', 'Registry completion does not match its snapshot');
		this.#registryTransfer = null;
		const { registryCount, ...payload } = transfer.ack.payload;
		this.#acceptHelloAck({ ...transfer.ack, payload: { ...payload, registry: transfer.entries } }, socket, connectionEpoch);
	}

	#acceptAuthResponse(envelope, socket, connectionEpoch) {
		if (envelope.type !== 'auth_response' || envelope.agentId !== 'server') {
			throw new ProtocolV2Error('HANDSHAKE_REQUIRED', 'auth_response must be the first server message');
		}
		if (envelope.payload.replyTo !== this.#challengeMessageId || envelope.payload.clientNonce !== this.#clientNonce) {
			throw new ProtocolV2Error('HANDSHAKE_MISMATCH', 'auth_response does not match the active coordinator challenge');
		}
		if (this.#expectedServerInstanceId !== null && envelope.serverInstanceId !== this.#expectedServerInstanceId) {
			throw new ProtocolV2Error('SERVER_INSTANCE_MISMATCH', 'Connected server instance does not match configuration');
		}
		const expectedProof = createBridgeAuthenticationProof(this.#secret, 'server', {
			clientNonce: this.#clientNonce,
			serverNonce: envelope.payload.serverNonce,
			serverInstanceId: envelope.serverInstanceId,
		});
		if (!secretsEqual(envelope.payload.proof, expectedProof)) {
			throw new ProtocolV2Error('SERVER_AUTHENTICATION_FAILED', 'Bridge server did not prove possession of the configured secret');
		}
		this.#serverInstanceId = envelope.serverInstanceId;
		this.#serverNonce = envelope.payload.serverNonce;
		const messageId = this.#messageIds.next();
		this.#helloMessageId = messageId;
		const hello = createProtocolV2Envelope({
			serverInstanceId: this.#serverInstanceId,
			agentId: 'server',
			type: 'hello',
			messageId,
			payload: {
				replyTo: envelope.messageId,
				clientNonce: this.#clientNonce,
				serverNonce: this.#serverNonce,
				proof: createBridgeAuthenticationProof(this.#secret, 'coordinator', {
					clientNonce: this.#clientNonce,
					serverNonce: this.#serverNonce,
					serverInstanceId: this.#serverInstanceId,
					launchId: this.#launchId,
				}),
				registryFragments: true,
				actionTiming: true,
				// Tells the server it may list each block type's tags once; a server that predates this ignores the field.
				blockTags: true,
				planFacts: true,
				// Lets the server add player.teleportTick and actionObservation onGround/teleportTick; an older coordinator rejects them.
				bodyFacts: true,
				breakExposureFacts: true,
				// Lets the server add action_result.breakOutcome (held item, correct tool, drops seen).
				breakOutcomeFacts: true,
				placementFacts: true,
				// Lets the server add player.dropAhead and its attention path; an older coordinator rejects both.
				dropAheadFacts: true,
				// Lets the server add action_result.pausedBy (the reflex firings that paused the action).
				pausedByFacts: true,
				// Asks the server to echo actionIssuer in hello_ack; only then is provenance.issuer sent (an older server rejects it).
				actionIssuer: true,
				// Lets the server add entity_killed.at (where the body saw the mob die); an older coordinator rejects the key.
				killFacts: true,
				// Asks the server for heartbeat tickAgeMs and paused, answered off its game thread (an older coordinator rejects them).
				tickClock: true,
				// Lets the server send an unchanged inventory as {unchanged: hash}; expandInventoryMarker restores it on arrival.
				inventoryMarker: true,
				...(this.#launchId === null ? {} : { launchId: this.#launchId }),
			},
		});
		this.#invokeAudit('coordinator_to_server', { ...hello, payload: { ...hello.payload, proof: '[REDACTED]' } });
		try {
			socket.write(encodeJsonLine(hello));
		} catch (error) {
			this.#fail(error, socket, connectionEpoch);
		}
	}

	#acceptHelloAck(envelope, socket, connectionEpoch) {
		if (envelope.type !== 'hello_ack' || envelope.agentId !== 'server') throw new ProtocolV2Error('HANDSHAKE_REQUIRED', 'hello_ack must be the first server message');
		if (envelope.payload.replyTo !== this.#helloMessageId) throw new ProtocolV2Error('HANDSHAKE_MISMATCH', 'hello_ack does not match the active hello');
		if (envelope.payload.authenticated !== true) throw new ProtocolV2Error('AUTHENTICATION_FAILED', 'Server rejected bridge authentication');
		if (this.#launchId !== null && envelope.payload.launchId !== this.#launchId) {
			throw new ProtocolV2Error('LAUNCH_ID_MISMATCH', 'Server acknowledgement does not match this coordinator launch');
		}
		if (this.#expectedServerInstanceId !== null && envelope.serverInstanceId !== this.#expectedServerInstanceId) throw new ProtocolV2Error('SERVER_INSTANCE_MISMATCH', 'Connected server instance does not match configuration');
		if (envelope.payload.registryCount !== undefined) {
			if (envelope.payload.registry.length !== 0 || envelope.payload.registryCount > MAX_REGISTRY_SNAPSHOT_AGENTS) throw new ProtocolV2Error('INVALID_REGISTRY_SNAPSHOT', 'Registry begin must declare a bounded, empty snapshot');
			this.#registryTransfer = { ack: envelope, entries: [], ids: new Set(), unreadable: 0 };
			return;
		}
		const registry = envelope.payload.registry ?? [];
		if (!Array.isArray(registry)) throw new ProtocolV2Error('INVALID_REGISTRY_SNAPSHOT', 'hello_ack registry must be an array');
		this.#serverInstanceId = envelope.serverInstanceId;
		this.#actionIssuer = envelope.payload.actionIssuer === true;
		this.#knownAgentIds = new Set(registry.map((entry) => requireIdentifier(entry?.agentId, 'registry agentId')));
		for (const agentId of this.#knownAgentIds) this.#retiredAgentIds.delete(agentId);
		this.#observedRevisions = new Map(registry.map((entry) => [
			requireIdentifier(entry?.agentId, 'registry agentId'),
			revision(entry?.goalRevision, 'registry goalRevision'),
		]));
		if (this.#knownAgentIds.size !== registry.length) throw new ProtocolV2Error('DUPLICATE_AGENT', 'hello_ack registry contains duplicate agents');
		this.#synchronizeTerminalGoals(registry);
		const recovered = this.#recovering;
		this.#recovering = false;
		this.#ready = true;
		this.#reconnectDelayMs = this.#initialReconnectDelayMs;
		this.#clearHandshakeDeadline();
		this.#refreshHeartbeatDeadline(socket, connectionEpoch);
		this.#scheduleHeartbeatProbe(socket, connectionEpoch);
		const connection = {
			connectionEpoch,
			serverInstanceId: this.#serverInstanceId,
			registry: structuredClone(registry),
			...(this.#launchId === null ? {} : { launchId: this.#launchId }),
		};
		this.#emitSafely('ready', connection);
		if (recovered) this.#emitSafely('recovered', { ...connection, registry: structuredClone(registry) });
		for (const [agentId, lost] of this.#lostOrders) this.#tellLostOrder(agentId, lost, connectionEpoch);
		this.#lostOrders.clear();
	}

	#enqueueInbound(event, socket, connectionEpoch) {
		if (event.type === 'observation' && event.payload.ready === true) {
			// Only replace an adjacent quiet snapshot. Attention and unavailable observations carry evidence that a later
			// snapshot cannot reconstruct; intervening results/lifecycle events must keep their wire position.
			const queued = this.#inboundQueue.at(-1);
			if (queued !== undefined && !queued.dispatched
				&& queued.event.type === 'observation'
				&& queued.event.payload.ready === true
				&& queued.event.payload.attention === false
				&& queued.event.agentId === event.agentId
				&& queued.event.payload.goalRevision === event.payload.goalRevision) {
				queued.event = event;
				return;
			}
		}
		if (this.#conversationsFull(event)) {
			this.#reportRejectedPayload(event, event, new ProtocolV2Error('CONVERSATION_BACKPRESSURE', 'Too many messages are already waiting'), connectionEpoch);
			return;
		}
		if (this.#inboundEntries.size >= this.#inboundConnectionQueueCap
				|| (this.#inboundQueuedByAgent.get(event.agentId) ?? 0) >= this.#inboundAgentQueueCap) {
			this.#drainInbound();
			if (!this.#isCurrentConnection(socket, connectionEpoch)) { this.#dropConversations([event], connectionEpoch); return; }
		}
		if (this.#inboundEntries.size >= this.#inboundConnectionQueueCap) {
			throw new ProtocolV2Error('CONNECTION_INBOUND_BACKPRESSURE', 'Connection inbound work queue is full');
		}
		const agentCount = this.#inboundQueuedByAgent.get(event.agentId) ?? 0;
		if (agentCount >= this.#inboundAgentQueueCap) {
			throw new ProtocolV2Error('AGENT_INBOUND_BACKPRESSURE', `Inbound work queue for agent '${event.agentId}' is full`);
		}
		const entry = { event, socket, connectionEpoch, dispatched: false, released: false };
		this.#inboundQueue.push(entry);
		this.#inboundEntries.add(entry);
		this.#inboundQueuedByAgent.set(event.agentId, agentCount + 1);
		if (event.type === 'conversation_event') {
			this.#waitingConversations.set(event.agentId, (this.#waitingConversations.get(event.agentId) ?? 0) + 1);
			this.#waitingConversationCount++;
		}
		if (!this.#inboundReadPaused && this.#inboundEntries.size >= Math.max(1, Math.floor(this.#inboundConnectionQueueCap * 0.75))) {
			socket.pause?.();
			this.#inboundReadPaused = true;
		}
		if (!this.#receivingData) this.#scheduleInboundDrain();
	}

	/** Read before validation too, so nothing about the message is certain here. */
	#inboundFull(message) {
		return this.#inboundEntries.size >= this.#inboundConnectionQueueCap
			|| (this.#inboundQueuedByAgent.get(message?.agentId) ?? 0) >= this.#inboundAgentQueueCap
			|| this.#conversationsFull(message);
	}

	/** Whether the messages waiting for this agent, or for all agents together, already use their share of the room. */
	#conversationsFull(message) {
		if (message?.type !== 'conversation_event') return false;
		const limit = message.payload?.operator === true ? WAITING_OPERATOR_CONVERSATIONS : WAITING_CONVERSATIONS;
		return (this.#waitingConversations.get(message.agentId) ?? 0) >= Math.min(limit.perAgent, Math.ceil(this.#inboundAgentQueueCap * limit.agentShare))
			|| this.#waitingConversationCount >= Math.ceil(this.#inboundConnectionQueueCap * limit.linkShare);
	}

	#scheduleInboundDrain() {
		if (this.#inboundDispatchScheduled) return;
		this.#inboundDispatchScheduled = true;
		this.#scheduleInbound(() => this.#drainInbound());
	}

	#drainInbound() {
		this.#inboundDispatchScheduled = false;
		let dispatched = 0;
		while (dispatched < this.#inboundDispatchBatch && this.#inboundQueue.length > 0) {
			const entry = this.#inboundQueue.shift();
			if (entry.released) continue;
			if (!this.#isCurrentConnection(entry.socket, entry.connectionEpoch) || !this.#ready) {
				this.#releaseInbound(entry);
				continue;
			}
			entry.dispatched = true;
			const waits = [];
			Object.defineProperty(entry.event, 'waitUntil', {
				enumerable: false,
				value: (operation) => waits.push(Promise.resolve(operation)),
			});
			this.#emitSafely(entry.event.type, entry.event);
			this.#emitSafely('message', entry.event);
			if (waits.length === 0) this.#releaseInbound(entry);
			else void Promise.allSettled(waits).finally(() => this.#releaseInbound(entry));
			dispatched++;
		}
		if (this.#inboundQueue.length > 0) this.#scheduleInboundDrain();
	}

	#releaseInbound(entry) {
		if (entry.released) return;
		entry.released = true;
		this.#inboundEntries.delete(entry);
		const count = this.#inboundQueuedByAgent.get(entry.event.agentId) ?? 0;
		if (count <= 1) this.#inboundQueuedByAgent.delete(entry.event.agentId);
		else this.#inboundQueuedByAgent.set(entry.event.agentId, count - 1);
		if (entry.event.type === 'conversation_event') {
			const waiting = this.#waitingConversations.get(entry.event.agentId) ?? 0;
			if (waiting <= 1) this.#waitingConversations.delete(entry.event.agentId);
			else this.#waitingConversations.set(entry.event.agentId, waiting - 1);
			this.#waitingConversationCount--;
		}
		this.#resumeInboundReads(entry.socket, entry.connectionEpoch);
	}

	/** Waiting messages have their own limit, so they alone never keep the link unread: everything else on it comes the same way. */
	#resumeInboundReads(socket, connectionEpoch) {
		if (this.#inboundReadPaused && !this.#receivingData
				&& this.#isCurrentConnection(socket, connectionEpoch)
				&& this.#inboundEntries.size < Math.max(1, Math.floor(this.#inboundConnectionQueueCap * 0.75))
				&& this.#inboundEntries.size - this.#waitingConversationCount <= Math.floor(this.#inboundConnectionQueueCap * 0.5)) {
			this.#inboundReadPaused = false;
			socket.resume?.();
		}
	}

	/** Messages read but not handed on go with their link: the game does not say them again. */
	#dropConversations(messages, connectionEpoch) {
		for (const message of messages) if (message?.type === 'conversation_event') this.#emitSafely('conversationDropped', { agentId: message.agentId, payload: message.payload, error: null, connectionEpoch });
	}

	/** Everything readable that arrived together with a line that is not, before and behind it. */
	#linesAround(error) {
		const messages = [...(error.decoded ?? [])];
		// Each try starts behind the line that failed the one before.
		while (true) {
			try { return [...messages, ...this.#decoder.push('')]; }
			catch (next) {
				if (next.decoded === undefined) return messages;
				messages.push(...next.decoded);
			}
		}
	}

	#clearInboundQueue() {
		this.#registryTransfer = null;
		this.#registryFragment = null;
		for (const entry of this.#inboundEntries) {
			entry.released = true;
			if (!entry.dispatched) this.#dropConversations([entry.event], entry.connectionEpoch);
		}
		this.#inboundQueue = [];
		this.#inboundEntries.clear();
		this.#inboundQueuedByAgent.clear();
		this.#waitingConversations.clear();
		this.#waitingConversationCount = 0;
		this.#inboundDispatchScheduled = false;
		this.#inboundReadPaused = false;
	}

	#assertRevision(envelope, guardedTypes) {
		if (!guardedTypes.has(envelope.type)) return;
		const revision = envelope.payload.goalRevision;
		if (!Number.isSafeInteger(revision) || revision < 0) throw new ProtocolV2Error('INVALID_GOAL_REVISION', `${envelope.type} requires a nonnegative goalRevision`);
		const current = this.#trackedRevision(envelope.agentId);
		if (envelope.type === 'action_result' && current !== null && current !== undefined && revision < current) return;
		if (current !== null && current !== undefined && revision !== current) throw new ProtocolV2Error('STALE_GOAL_REVISION', `Message revision ${revision} does not match current revision ${current}`);
	}

	#trackInboundRevision(envelope) {
		if (envelope.type === 'agent_registered') {
			this.#observedRevisions.set(envelope.agentId, envelope.payload.goalRevision);
			this.#ensureTerminalGoal(envelope.agentId, envelope.payload.goalRevision);
			return;
		}
		if (envelope.type !== 'goal_control' && envelope.type !== 'conversation_wake') return;
		const control = envelope.type === 'conversation_wake' ? envelope.payload.control : envelope.payload;
		const next = control.goalRevision;
		const current = this.#trackedRevision(envelope.agentId);
		if (current !== null && current !== undefined) {
			if (['queue', 'dequeue'].includes(control.operation) && next !== current) {
				throw new ProtocolV2Error('STALE_GOAL_REVISION', `Queued goal revision ${next} does not match current revision ${current}`);
			}
			if (!['queue', 'dequeue'].includes(control.operation) && next < current) {
				throw new ProtocolV2Error('STALE_GOAL_REVISION', `Goal revision ${next} moved backwards from ${current}`);
			}
		}
		this.#observedRevisions.set(envelope.agentId, next);
		this.#ensureTerminalGoal(envelope.agentId, next);
		if (!['queue', 'dequeue'].includes(control.operation) && (current === null || current === undefined || next > current)) {
			this.#dropSupersededQueuedMessages(envelope.agentId, next);
		}
	}

	#dropSupersededQueuedMessages(agentId, goalRevision) {
		const retained = [];
		for (const entry of this.#outboundQueue) {
			if (entry.envelope.agentId !== agentId
					|| !REVISION_GUARDED_OUTBOUND_TYPES.has(entry.envelope.type)
					|| entry.envelope.payload.goalRevision === goalRevision) {
				retained.push(entry);
				continue;
			}
			this.#decrementQueued(agentId);
			entry.reject(new ProtocolV2Error(
				'STALE_GOAL_REVISION',
				`Queued ${entry.envelope.type} revision ${entry.envelope.payload.goalRevision} was superseded by lifecycle revision ${goalRevision}`,
			));
		}
		this.#outboundQueue = retained;
		this.#outboundAgentOrder = this.#outboundAgentOrder.map((agents, lane) =>
			agents.filter((id) => retained.some((entry) => entry.lane === lane && entry.envelope.agentId === id)));
	}

	#trackedRevision(agentId) {
		const observed = this.#observedRevisions.get(agentId);
		const applied = this.#currentRevision(agentId);
		if (observed === undefined || observed === null) return applied;
		if (applied === undefined || applied === null) return observed;
		return Math.max(observed, applied);
	}

	#trackTerminalResult(envelope) {
		if (envelope.type !== 'action_result' || !TERMINAL_ACTION_STATES.has(envelope.payload.state)) return;
		const actionId = requireIdentifier(envelope.payload.actionId ?? envelope.payload.commandId, 'actionId');
		const key = `${envelope.agentId}:${envelope.payload.goalRevision}:${actionId}`;
		const fingerprint = terminalResultFingerprint(envelope.payload);
		const previous = this.#terminalResultsByKey.get(key);
		if (previous !== undefined) {
			if (previous !== fingerprint) throw new ProtocolV2Error('DUPLICATE_TERMINAL_RESULT', `Action '${actionId}' changed its terminal result`);
			return this.#acknowledgedTerminalActionIds.has(key);
		}
		const retired = this.#retiredTerminalResultsByKey.get(key);
		if (retired !== undefined) {
			if (retired.fingerprint !== fingerprint) throw new ProtocolV2Error('DUPLICATE_TERMINAL_RESULT', `Action '${actionId}' changed its terminal result`);
			if (retired.acknowledged) return true;
			this.#retiredTerminalResultsByKey.delete(key);
			this.#retiredTerminalActionIds.delete(key);
			this.#rememberTerminalResult(key, fingerprint);
			return false;
		}
		if (!this.#issuedActionIds.has(key)) {
			const expectedProof = this.#clientNonce === null || this.#serverNonce === null
				? null
				: createActionResultReplayProof(this.#secret, {
					clientNonce: this.#clientNonce,
					serverNonce: this.#serverNonce,
					serverInstanceId: this.#serverInstanceId,
					agentId: envelope.agentId,
					goalRevision: envelope.payload.goalRevision,
					actionId,
				});
			if (expectedProof === null || envelope.payload.replayProof === undefined
					|| !secretsEqual(envelope.payload.replayProof, expectedProof)) {
				throw new ProtocolV2Error('UNISSUED_ACTION_RESULT', `Action '${actionId}' was not issued by this coordinator`);
			}
			this.#rememberIssuedActionKey(key);
		}
		this.#ensureTerminalGoal(envelope.agentId, envelope.payload.goalRevision);
		this.#rememberTerminalResult(key, fingerprint);
		return false;
	}

	#rememberTerminalResult(key, fingerprint) {
		this.#terminalResultsByKey.set(key, fingerprint);
		const evicted = rememberBounded(this.#terminalActionIds, key, this.#trackedTerminalActionIdCap);
		if (evicted !== undefined) this.#retireTerminalResult(evicted);
	}

	#retireTerminalResult(key) {
		const fingerprint = this.#terminalResultsByKey.get(key);
		if (fingerprint === undefined) return;
		const proof = { fingerprint, acknowledged: this.#acknowledgedTerminalActionIds.has(key) };
		this.#terminalResultsByKey.delete(key);
		this.#acknowledgedTerminalActionIds.delete(key);
		this.#retiredTerminalResultsByKey.set(key, proof);
		const evicted = rememberBounded(this.#retiredTerminalActionIds, key, this.#trackedTerminalActionIdCap);
		if (evicted !== undefined) this.#retiredTerminalResultsByKey.delete(evicted);
	}

	/** Acknowledges a result after the application has accepted or safely ignored it. */
	acknowledgeActionResult(agentId, payload, { connectionEpoch = this.#connectionEpoch } = {}) {
		const goalRevision = revision(payload?.goalRevision, 'goalRevision');
		const actionId = requireIdentifier(payload?.actionId ?? payload?.commandId, 'actionId');
		const key = `${agentId}:${goalRevision}:${actionId}`;
		const fingerprint = terminalResultFingerprint(payload);
		const tracked = this.#terminalResultsByKey.get(key);
		const retired = this.#retiredTerminalResultsByKey.get(key);
		if ((tracked === undefined || tracked !== fingerprint)
				&& (retired === undefined || retired.fingerprint !== fingerprint)) {
			return Promise.reject(new ProtocolV2Error('UNTRACKED_ACTION_RESULT', `Action '${actionId}' has no matching delivered terminal result`));
		}
		return Promise.resolve(this.send('action_result_ack', agentId, { goalRevision, actionId }, { connectionEpoch }))
			.then((value) => {
				if (this.#terminalResultsByKey.has(key)) this.#acknowledgedTerminalActionIds.add(key);
				const retiredProof = this.#retiredTerminalResultsByKey.get(key);
				if (retiredProof !== undefined) retiredProof.acknowledged = true;
				return value;
			});
	}

	#canAcknowledgeRetiredResult(type, agentId, payload) {
		if (type !== 'action_result_ack' || !this.#retiredAgentIds.has(agentId)) return false;
		if (!Number.isSafeInteger(payload?.goalRevision) || payload.goalRevision < 0) return false;
		const actionId = payload?.actionId ?? payload?.commandId;
		return typeof actionId === 'string'
			&& (this.#terminalResultsByKey.has(`${agentId}:${payload.goalRevision}:${actionId}`)
				|| this.#retiredTerminalResultsByKey.has(`${agentId}:${payload.goalRevision}:${actionId}`));
	}

	#synchronizeTerminalGoals(registry) {
		const visible = new Set();
		for (const record of registry) {
			visible.add(record.agentId);
			this.#ensureTerminalGoal(record.agentId, record.goalRevision);
		}
		for (const agentId of this.#terminalActionsByGoal.keys()) {
			if (!visible.has(agentId)) {
				this.#terminalActionsByGoal.delete(agentId);
				if (!this.#retiredAgentIds.has(agentId)) this.#dropTerminalResultKeys(agentId);
			}
		}
	}

	#ensureTerminalGoal(agentId, goalRevision) {
		let goal = this.#terminalActionsByGoal.get(agentId);
		if (goal?.goalRevision !== goalRevision) {
			if (goal !== undefined) this.#dropTerminalResultKeys(agentId, goal.goalRevision);
			goal = { goalRevision };
			this.#terminalActionsByGoal.set(agentId, goal);
		}
		return goal;
	}

	#dropTerminalResultKeys(agentId, goalRevision = null) {
		const prefix = goalRevision === null ? `${agentId}:` : `${agentId}:${goalRevision}:`;
		for (const key of this.#issuedActionIds) {
			if (key.startsWith(prefix)) this.#issuedActionIds.delete(key);
		}
	}

	#enqueue(envelope) {
		const reserved = RESERVED_OUTBOUND_TYPES.has(envelope.type);
		const connectionLimit = this.#connectionQueueCap + (reserved ? Math.min(this.#connectionQueueCap, CONNECTION_CONTROL_RESERVE) : 0);
		const agentLimit = this.#agentQueueCap + (reserved ? Math.min(this.#agentQueueCap, AGENT_CONTROL_RESERVE) : 0);
		if (this.#outboundQueue.length >= connectionLimit) return Promise.reject(new ProtocolV2Error('CONNECTION_BACKPRESSURE', 'Connection outbound queue is full'));
		const agentCount = this.#queuedByAgent.get(envelope.agentId) ?? 0;
		if (agentCount >= agentLimit) return Promise.reject(new ProtocolV2Error('AGENT_BACKPRESSURE', `Outbound queue for agent '${envelope.agentId}' is full`));
		if (envelope.type === 'action_command') this.#rememberIssuedAction(envelope);
		return new Promise((resolve, reject) => {
			const lane = INSPECTION_OUTBOUND_TYPES.has(envelope.type) ? 1 : 0;
			this.#outboundQueue.push({ envelope, encoded: encodeJsonLine(envelope), resolve, reject, lane });
			if (!this.#outboundAgentOrder[lane].includes(envelope.agentId)) this.#outboundAgentOrder[lane].push(envelope.agentId);
			this.#queuedByAgent.set(envelope.agentId, agentCount + 1);
			this.#flush();
		});
	}

	#takeNextOutbound() {
		// Within an agent, only unwritten inspections can be overtaken; other messages retain per-agent FIFO order.
		// Yield after a bounded control burst so fresh inspections also make progress under sustained control traffic.
		const lane = this.#outboundAgentOrder[1].length > 0
			&& (this.#outboundAgentOrder[0].length === 0 || this.#outboundControlBurst >= OUTBOUND_CONTROL_BURST) ? 1 : 0;
		const agents = this.#outboundAgentOrder[lane];
		const agentId = agents.shift();
		const index = this.#outboundQueue.findIndex((entry) => entry.lane === lane && entry.envelope.agentId === agentId);
		const [entry] = this.#outboundQueue.splice(index, 1);
		if (this.#outboundQueue.some((queued) => queued.lane === lane && queued.envelope.agentId === agentId)) agents.push(agentId);
		this.#outboundControlBurst = lane === 1 ? 0 : Math.min(this.#outboundControlBurst + 1, OUTBOUND_CONTROL_BURST);
		if (this.#outboundQueue.length === 0) this.#outboundControlBurst = 0;
		return entry;
	}

	#rememberIssuedAction(envelope) {
		const actionId = requireIdentifier(envelope.payload.actionId, 'actionId');
		this.#ensureTerminalGoal(envelope.agentId, envelope.payload.goalRevision);
		const key = `${envelope.agentId}:${envelope.payload.goalRevision}:${actionId}`;
		this.#rememberIssuedActionKey(key);
	}

	#rememberIssuedActionKey(key) {
		rememberBounded(this.#issuedActionIds, key, this.#trackedTerminalActionIdCap);
	}

	#sendLossy(envelope) {
		const socket = this.#socket;
		if (this.#writeBlocked || this.#outboundQueue.length > 0 || socket === null || socket.destroyed) return Promise.resolve(null);
		try {
			this.#invokeAudit('coordinator_to_server', envelope);
			if (!socket.write(encodeJsonLine(envelope))) this.#writeBlocked = true;
			return Promise.resolve(envelope.messageId);
		} catch (error) {
			this.#fail(error);
			return Promise.reject(error);
		}
	}

	#flush() {
		const socket = this.#socket;
		if (!this.#ready || this.#writeBlocked || socket === null || socket.destroyed) return;
		while (this.#outboundQueue.length > 0) {
			const entry = this.#takeNextOutbound();
			this.#decrementQueued(entry.envelope.agentId);
			let writable;
			try {
				this.#invokeAudit('coordinator_to_server', entry.envelope);
				writable = socket.write(entry.encoded);
			} catch (error) { entry.reject(error); this.#fail(error); return; }
			if (!writable) {
				this.#writeBlocked = true;
				this.#blockedWriteEntry = entry;
				return;
			}
			entry.resolve(entry.envelope.messageId);
		}
	}

	#onDrain(socket, connectionEpoch) {
		if (!this.#isCurrentConnection(socket, connectionEpoch)) return;
		this.#writeBlocked = false;
		const blocked = this.#blockedWriteEntry;
		this.#blockedWriteEntry = null;
		blocked?.resolve(blocked.envelope.messageId);
		this.#flush();
	}

	#emitSafely(eventName, ...arguments_) {
		for (const listener of this.rawListeners(eventName)) {
			try { Reflect.apply(listener, this, arguments_); }
			catch (error) {
				if (eventName !== 'listenerError') this.#emitSafely('listenerError', error, { eventName });
			}
		}
	}

	#invokeAudit(direction, envelope) {
		if (this.#audit === null) return;
		let result;
		try { result = this.#audit(direction, structuredClone(envelope)); }
		catch (error) { this.#reportAuditError(error); return; }
		if (result !== null && result !== undefined && typeof result.then === 'function') {
			Promise.resolve(result).catch((error) => this.#reportAuditError(error));
		}
	}

	#reportAuditError(error) {
		try { this.emit('auditError', error); } catch {}
	}

	#decrementQueued(agentId) {
		const count = this.#queuedByAgent.get(agentId) ?? 0;
		if (count <= 1) this.#queuedByAgent.delete(agentId);
		else this.#queuedByAgent.set(agentId, count - 1);
	}

	#clearOutboundQueue(error) {
		this.#blockedWriteEntry?.reject(error);
		this.#blockedWriteEntry = null;
		for (const entry of this.#outboundQueue.splice(0)) entry.reject(error);
		this.#outboundAgentOrder = [[], []];
		this.#outboundControlBurst = 0;
		this.#queuedByAgent.clear();
	}

	#fail(error, socket = this.#socket, connectionEpoch = this.#connectionEpoch) {
		if (!this.#isCurrentConnection(socket, connectionEpoch)) return;
		this.#emitSafely('protocolError', error instanceof Error ? error : new ProtocolV2Error('PROTOCOL_ERROR', String(error)));
		socket.destroy();
	}

	#onClose(socket, connectionEpoch) {
		if (!this.#isCurrentConnection(socket, connectionEpoch, { requireRunning: false })) return;
		this.#clearConnectionDeadlines();
		if (this.#running) this.#recovering = true;
		const wasReady = this.#ready;
		// A dropped link ends any pause it reported; the next link reports its own.
		if (this.#serverPaused) {
			this.#serverPaused = false;
			this.#emitSafely('serverPause', { paused: false, tickAgeMs: null, connectionEpoch });
		}
		this.#socket = null;
		this.#ready = false;
		this.#writeBlocked = false;
		this.#challengeMessageId = null;
		this.#helloMessageId = null;
		for (const agentId of this.#knownAgentIds) {
			rememberBounded(this.#retiredAgentIds, agentId, MAX_TRACKED_TERMINAL_ACTION_IDS);
		}
		this.#clientNonce = null;
		this.#serverNonce = null;
		this.#knownAgentIds.clear();
		this.#clearInboundQueue();
		this.#clearOutboundQueue(new ProtocolV2Error('BRIDGE_DISCONNECTED', 'Multiplexed bridge disconnected'));
		if (wasReady) this.#emitSafely('disconnected', { connectionEpoch, serverInstanceId: this.#serverInstanceId });
		if (!this.#running || this.#reconnectHandle !== null) return;
		const delay = this.#reconnectDelayMs;
		this.#reconnectDelayMs = Math.min(this.#maxReconnectDelayMs, this.#reconnectDelayMs * 2);
		this.#reconnectHandle = this.#schedule(() => {
			this.#reconnectHandle = null;
			if (this.#running && this.#socket === null) this.#connect();
		}, delay);
	}

	#scheduleHandshakeDeadline(socket, connectionEpoch) {
		this.#clearHandshakeDeadline();
		const token = this.#handshakeDeadlineToken;
		this.#handshakeDeadlineHandle = this.#scheduleDeadline(() => {
			if (token !== this.#handshakeDeadlineToken || this.#ready || !this.#isCurrentConnection(socket, connectionEpoch)) return;
			this.#fail(new ProtocolV2Error('HANDSHAKE_TIMEOUT', 'Multiplexed bridge handshake timed out'), socket, connectionEpoch);
		}, this.#handshakeTimeoutMs);
		this.#handshakeDeadlineHandle?.unref?.();
	}

	/** Inbound messages accepted but not yet released by their handlers (reads pause at three quarters of the cap). */
	get inboundQueued() { return this.#inboundEntries.size; }

	/**
	 * A heartbeat keeps the link alive unless it says the server has stopped ticking without being paused: the reply comes
	 * from the server's network thread, so a hung game would otherwise look alive forever. False when the link failed.
	 */
	#acceptHeartbeat(value, socket, connectionEpoch) {
		const paused = value?.paused === true;
		// The first heartbeat after a pause still counts back to the last tick before it: the game has just resumed, not
		// hung. A server that really is hung shows a growing tick age again on the next heartbeat, and drops then.
		const resuming = this.#serverPaused && !paused;
		if (Number.isSafeInteger(value?.tickAgeMs) && !paused && !resuming && value.tickAgeMs > this.#heartbeatTimeoutMs) {
			this.#fail(new ProtocolV2Error('HEARTBEAT_TIMEOUT', `Minecraft server stopped ticking ${value.tickAgeMs} ms ago without a pause`), socket, connectionEpoch);
			return false;
		}
		if (paused !== this.#serverPaused) {
			this.#serverPaused = paused;
			this.#emitSafely('serverPause', { paused, tickAgeMs: value?.tickAgeMs ?? null, connectionEpoch });
		}
		this.#refreshHeartbeatDeadline(socket, connectionEpoch);
		return true;
	}

	/** Whether the server's last heartbeat said it is paused (false before any, and after the link ends). */
	get serverPaused() { return this.#serverPaused; }

	#refreshHeartbeatDeadline(socket, connectionEpoch, { allowLateGrace = true } = {}) {
		this.#clearHeartbeatDeadline();
		const token = this.#heartbeatDeadlineToken;
		const scheduledAt = this.#monotonicNow();
		this.#heartbeatDeadlineHandle = this.#scheduleDeadline(() => {
			if (token !== this.#heartbeatDeadlineToken || !this.#ready || !this.#isCurrentConnection(socket, connectionEpoch)) return;
			const lateMs = Math.round(this.#monotonicNow() - scheduledAt - this.#heartbeatTimeoutMs);
			// A deadline that runs a probe interval late means this process stalled, so the silence is ours. Probe now and give the
			// server one full window, with no second grace, so repeated stalls cannot keep a dead bridge marked ready.
			if (allowLateGrace && lateMs > this.#heartbeatIntervalMs) {
				this.#refreshHeartbeatDeadline(socket, connectionEpoch, { allowLateGrace: false });
				void this.send('heartbeat', 'server', {}, { connectionEpoch }).catch(() => {});
				this.#emitSafely('heartbeatLate', { lateMs, connectionEpoch });
				return;
			}
			this.#fail(new ProtocolV2Error('HEARTBEAT_TIMEOUT', 'Authenticated Minecraft bridge became silent'), socket, connectionEpoch);
		}, this.#heartbeatTimeoutMs);
		this.#heartbeatDeadlineHandle?.unref?.();
	}

	#scheduleHeartbeatProbe(socket, connectionEpoch) {
		this.#clearHeartbeatProbe();
		const token = this.#heartbeatProbeToken;
		this.#heartbeatProbeHandle = this.#scheduleDeadline(() => {
			if (token !== this.#heartbeatProbeToken || !this.#ready || !this.#isCurrentConnection(socket, connectionEpoch)) return;
			void this.send('heartbeat', 'server', {}, { connectionEpoch }).catch(() => {});
			this.#scheduleHeartbeatProbe(socket, connectionEpoch);
		}, this.#heartbeatIntervalMs);
		this.#heartbeatProbeHandle?.unref?.();
	}

	#clearConnectionDeadlines() {
		this.#clearHandshakeDeadline();
		this.#clearHeartbeatDeadline();
		this.#clearHeartbeatProbe();
	}

	#clearHandshakeDeadline() {
		this.#handshakeDeadlineToken += 1;
		if (this.#handshakeDeadlineHandle !== null) this.#cancelDeadline(this.#handshakeDeadlineHandle);
		this.#handshakeDeadlineHandle = null;
	}

	#clearHeartbeatDeadline() {
		this.#heartbeatDeadlineToken += 1;
		if (this.#heartbeatDeadlineHandle !== null) this.#cancelDeadline(this.#heartbeatDeadlineHandle);
		this.#heartbeatDeadlineHandle = null;
	}

	#clearHeartbeatProbe() {
		this.#heartbeatProbeToken += 1;
		if (this.#heartbeatProbeHandle !== null) this.#cancelDeadline(this.#heartbeatProbeHandle);
		this.#heartbeatProbeHandle = null;
	}

	#isCurrentConnection(socket, connectionEpoch, { requireRunning = true } = {}) {
		return socket !== null && socket === this.#socket && connectionEpoch === this.#connectionEpoch && (!requireRunning || this.#running);
	}
}

export function secretsEqual(left, right) {
	if (typeof left !== 'string' || typeof right !== 'string') return false;
	const leftBytes = Buffer.from(left, 'utf8');
	const rightBytes = Buffer.from(right, 'utf8');
	return leftBytes.length === rightBytes.length && timingSafeEqual(leftBytes, rightBytes);
}

export function createBridgeAuthenticationProof(secret, role, {
	clientNonce,
	serverNonce,
	serverInstanceId,
	launchId = null,
}) {
	const key = requireSecret(secret);
	if (!['server', 'coordinator'].includes(role)) throw new TypeError('authentication proof role must be server or coordinator');
	const fields = [
		AUTHENTICATION_CONTEXT,
		role,
		authenticationToken(clientNonce, 'clientNonce'),
		authenticationToken(serverNonce, 'serverNonce'),
		requireIdentifier(serverInstanceId, 'serverInstanceId'),
	];
	if (role === 'coordinator') fields.push(launchId === null ? '' : launchIdentity(launchId));
	return createHmac('sha256', key).update(fields.join('\0'), 'utf8').digest('base64url');
}

export function createActionResultReplayProof(secret, {
	clientNonce,
	serverNonce,
	serverInstanceId,
	agentId,
	goalRevision,
	actionId,
}) {
	const fields = [
		ACTION_RESULT_REPLAY_CONTEXT,
		authenticationToken(clientNonce, 'clientNonce'),
		authenticationToken(serverNonce, 'serverNonce'),
		requireIdentifier(serverInstanceId, 'serverInstanceId'),
		requireIdentifier(agentId, 'agentId'),
		String(revision(goalRevision, 'goalRevision')),
		requireIdentifier(actionId, 'actionId'),
	];
	return createHmac('sha256', requireSecret(secret)).update(fields.join('\0'), 'utf8').digest('base64url');
}

function defaultDeadlineSchedule(callback, delay) {
	const handle = setTimeout(callback, delay);
	handle.unref?.();
	return handle;
}

/** A server that did not echo actionIssuer predates provenance.issuer and rejects it; the trace keeps the issuer. */
function withoutIssuer(payload) {
	if (payload?.provenance?.issuer === undefined) return payload;
	const { issuer: _issuer, ...provenance } = payload.provenance;
	return { ...payload, provenance };
}

/**
 * What can still be used of a terminal result that fails validation, or null. The server sends a result again on every
 * connection until it is acknowledged, so refusing one for a detail would close the link for ever. Which action it is, how
 * it ended and the proof must be right; of the rest, each fact that can be read stays. The same result always reads the
 * same, also when the server has dropped its timing meanwhile.
 */
function readableActionResult(value) {
	const { goalRevision, actionId, commandId, actionType, state, replayProof } = value;
	const usable = (read, otherwise) => { try { return read(); } catch { return otherwise; } };
	let kept = usable(() => normalizeActionResult({
		goalRevision, actionId, commandId, actionType, state, ...(replayProof === undefined ? {} : { replayProof }),
		traceId: usable(() => requireTraceId(value.traceId), actionId),
		reasonCode: usable(() => boundedText(value.reasonCode, 'reasonCode', MAX_REASON_CODE_LENGTH), 'RESULT_UNREADABLE'),
		message: usable(() => boundedText(value.message, 'message', MAX_RESULT_MESSAGE_LENGTH, 0), ''),
		elapsedMs: usable(() => nonnegativeInteger(value.elapsedMs, 'elapsedMs'), 0),
		observedAtEpochMs: usable(() => nonnegativeInteger(value.observedAtEpochMs, 'observedAtEpochMs'), 0),
	}), null);
	if (kept === null) return null;
	// "Never started" beside "did something" is no evidence for either: saying nothing leaves the bot to look for itself.
	const started = value.physicalAttempted === true && value.executionStarted !== true ? [] : ['executionStarted', 'physicalAttempted'];
	for (const fact of [...started, 'timing', 'actionObservation', 'breakOutcome', 'cause', 'pausedBy']) {
		if (value[fact] !== undefined) kept = usable(() => normalizeActionResult({ ...kept, [fact]: value[fact] }), kept);
	}
	return kept;
}

function terminalResultFingerprint(payload) {
	const { replayProof: _replayProof, timing: _timing, ...result } = payload;
	return createHash('sha256').update(JSON.stringify(result)).digest('hex');
}

function isInventoryMarker(value) {
	return isPlainObject(value) && Object.keys(value).length === 1 && typeof value.unchanged === 'string';
}

/**
 * Expands an observation's {unchanged: hash} inventory from the last full one kept for the agent. Returns null when the
 * marker names an inventory not kept; malformed values pass through so the strict observation schema rejects them.
 */
export function expandInventoryMarker(baselines, agentId, payload) {
	if (Object.hasOwn(payload, 'inventoryHash')) {
		const { inventoryHash, ...rest } = payload;
		if (typeof inventoryHash !== 'string' || !isPlainObject(rest.inventory) || isInventoryMarker(rest.inventory)) return payload;
		baselines.delete(agentId);
		if (baselines.size >= MAX_REGISTRY_SNAPSHOT_AGENTS) baselines.delete(baselines.keys().next().value);
		KEPT_INVENTORIES.set(rest.inventory, null);
		baselines.set(agentId, { hash: inventoryHash, inventory: rest.inventory });
		return rest;
	}
	if (!isInventoryMarker(payload.inventory)) return payload;
	const baseline = baselines.get(agentId);
	if (baseline?.hash !== payload.inventory.unchanged) return null;
	return { ...payload, inventory: baseline.inventory };
}

function requireSecret(value) {
	if (typeof value !== 'string' || value.length < 32 || value.length > MAX_BRIDGE_SECRET_LENGTH) throw new TypeError(`bridge secret must contain 32 to ${MAX_BRIDGE_SECRET_LENGTH} characters`);
	return value;
}

function requirePort(value) {
	if (!Number.isInteger(value) || value < 1_024 || value > 65_535) throw new TypeError('bridge port must be an integer between 1024 and 65535');
	return value;
}

function rememberBounded(set, value, maximum) {
	set.add(value);
	if (set.size <= maximum) return undefined;
	const evicted = set.values().next().value;
	set.delete(evicted);
	return evicted;
}
