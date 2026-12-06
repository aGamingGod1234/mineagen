import { randomUUID, createHash } from 'node:crypto';
import { open, readdir, stat, unlink } from 'node:fs/promises';
import path from 'node:path';
import { BestEffortDiagnosticQueue } from './best-effort-diagnostic-queue.mjs';
import { sanitizeDiagnosticText, sanitizeDiagnosticValue, truncateDiagnosticUtf8 } from './diagnostic-sanitizer.mjs';
import { preparePrivateArtifact } from './private-artifact-permissions.mjs';
import { RotatingJsonlSink } from './rotating-jsonl-sink.mjs';

const MiB = 1024 * 1024;
const MAX_ROW_BYTES = MiB;
const MAX_TEXT_BYTES = 512 * 1024;
const clean = value => sanitizeDiagnosticValue(value, { maxDepth: 32, maxEntries: 4096, maxNodes: 65536, maxStringBytes: Number.MAX_SAFE_INTEGER, redactPaths: false, preserveWhitespace: true, redactPrompts: false });
const text = (value) => typeof value !== 'string' ? JSON.stringify(clean(value)) ?? '' : sanitizeDiagnosticText(value, {
 maxBytes: Number.MAX_SAFE_INTEGER, redactPaths: false, preserveWhitespace: true, redactPrompts: false,
});
const short = (value, maxBytes = 240) => sanitizeDiagnosticText(value, { maxBytes, redactPaths: false });
const parsed = (value) => { try { return JSON.parse(value); } catch { return value; } };
function actionText(name, args) {
 if (args === null || typeof args !== 'object') return short(`${name} ${args ?? ''}`, 400);
 const keys = [...new Set(['x','y','z','target','position','item','itemId','block','blockId','count','quantity','mode','dimension','durationTicks','purpose', ...Object.keys(args)])];
 const compact = Object.fromEntries(keys.filter(key => Object.hasOwn(args,key) && !['source','program','code'].includes(key)).slice(0, 10).map(key => [key, args[key]]));
 return short(`${name} ${JSON.stringify(compact)}`, 400);
}
const limitMap = (map, size) => { while (map.size > size) map.delete(map.keys().next().value); return map; };
const LINK_LIMIT = 4096;
// A restart restores action links from the end of the previous session's newest file and roll, this much of each.
const RESTORE_TAIL_BYTES = 2 * MiB;
// Today's budget: per bot and session an active file and two rolls of 4 MiB, and the four newest sessions in the folder.
export const DEFAULT_DECISION_LOG_RETENTION = Object.freeze({ maxFileBytes: 4 * MiB, retainedGenerations: 2, keepSessions: 4, maxPending: 64 });
const SESSION_FILE = /^decision-\d+-[a-zA-Z0-9-]+--[a-zA-Z0-9_-]+\.jsonl(?:\.\d+)?$/;

/**
 * Local diagnostics. No writes are on the provider/action critical path.
 * Every loss is written into the log itself, so a reader can tell each gap's cause: session_start names the sessions
 * pruned at startup (repeated in each rotated and coverage row, since the first file can rotate away), rotated (first row of each new file) the rows the dropped oldest roll held, gap the rows a full
 * queue dropped or a failed write lost before it, and coverage (at close) the totals. Live action-to-decision links are
 * kept in memory; action_link and tool_result rows carry them on disk. A new session (a coordinator restart) first reads
 * the previous session's links back, so a result of an action the old coordinator started still names its decision.
 */
export class DecisionLog {
 #directory; #session; #enabled; #now; #rotation; #keepSessions; #queue; #sinks = new Map(); #latest = new Map();
 #links = new Map(); #turns = new Set(); #sequence = 0; #ready; #closed = false;
 #stats = new Map(); #pruned = []; #linkEvictions = 0; #unlinkedResults = 0; #closing = null; #closeTimeoutMs;
 constructor({ directory, enabled = true, now = Date.now, sessionId = randomUUID(), rotation = {}, keepSessions = DEFAULT_DECISION_LOG_RETENTION.keepSessions,
  maxPending = DEFAULT_DECISION_LOG_RETENTION.maxPending, ...queueOptions } = {}) {
  this.#directory = directory; this.#enabled = enabled; this.#now = now;
  this.#rotation = { maxFileBytes: DEFAULT_DECISION_LOG_RETENTION.maxFileBytes, retainedGenerations: DEFAULT_DECISION_LOG_RETENTION.retainedGenerations, ...rotation };
  if (!Number.isSafeInteger(keepSessions) || keepSessions < 1) throw new TypeError('keepSessions must be a positive integer');
  this.#keepSessions = keepSessions;
  this.#session = `${now()}-${sessionId.replace(/[^a-zA-Z0-9-]/g, '').slice(0, 64)}`;
  // Links are restored before pruning, which may delete the previous session's files.
  this.#ready = enabled ? this.#restoreLinks().catch(() => {}).then(() => this.#prune()).catch(() => {}) : Promise.resolve();
  this.#closeTimeoutMs = queueOptions.closeTimeoutMs ?? 1_000;
  this.#queue = new BestEffortDiagnosticQueue({ ...queueOptions, ready: this.#ready, maxPending, retainTimedOutOperation: true });
 }
 #link(key, value) {
  this.#links.set(key, value);
  if (this.#links.size > LINK_LIMIT) { this.#links.delete(this.#links.keys().next().value); this.#linkEvictions++; }
 }
 #stat(agentId) {
  let stats = this.#stats.get(agentId);
  if (!stats) {
   stats = { rows: 0, bytes: 0, rotations: 0, rotatedAwayRows: 0, rotatedAwayFrom: null, rotatedAwayTo: null, droppedRows: 0, failedWrites: 0,
    // Losses not yet reported in a gap row, and rows per file: [active, .1, .2, ...].
    gap: { droppedRows: 0, failedWrites: 0, from: null, to: null }, files: [{ rows: 0, from: null, to: null }] };
   this.#stats.set(agentId, stats); limitMap(this.#stats, 64);
  }
  return stats;
 }
 pathFor(agentId) {
  const safe = String(agentId).replace(/[^a-zA-Z0-9_-]/g, '_').slice(0, 64);
  const hash = createHash('sha256').update(String(agentId)).digest('hex').slice(0, 8);
  return path.join(this.#directory, `decision-${this.#session}--${safe}-${hash}.jsonl`);
 }
 latest(agentId, goalRevision, runningAction = null) {
  const view = this.#latest.get(agentId);
  const current = view?.goalRevision === goalRevision ? { ...view } : null;
  if (!runningAction || !current) return current;
  return { ...current, action: actionText(runningAction.actionType, runningAction.arguments) };
 }
 #view(record, change) {
  const previous = this.latest(record.agentId, record.goalRevision) ?? { goalRevision: record.goalRevision, reasoning: null, action: '', purpose: '' };
  this.#latest.set(record.agentId, { ...previous, ...change }); limitMap(this.#latest, 16);
 }
 begin(record, { traceId = null } = {}) {
  const turnId = `${this.#session}:${++this.#sequence}`;
  const calls = new Map(); let inputs = []; let finished = false;
  this.#view(record, { reasoning: null, action: '' });
  const save = (call, type = 'decision') => {
   const { texts, saved, ...row } = call;
   row.reasoning = [...texts.values()].filter(e => e.kind === 'reasoning').map(e => e.text).join('\n') || null;
   row.assistant = [...texts.values()].filter(e => e.kind === 'output').map(e => e.text).join('\n');
   row.endedAt = this.#now();
   this.#write(record.agentId, { type, ...row }); call.saved = true;
  };
  const observe = (event) => {
   if (finished) return;
   if (event.type === 'input') {
    if (event.kind === 'tool_result') this.toolResult(record, event.callId, event.text, event.success);
    if (inputs.length < 64) inputs.push({ kind: event.kind, at: event.at, callId: event.callId ?? null, text: this.#bounded(event.text) });
    return;
   }
   if (event.type === 'call') {
    calls.set(event.index, { decisionId: `${turnId}:${event.index}`, time: inputs[0]?.at ?? event.at, agentId: record.agentId,
     provider: record.provider, model: record.model, effort: record.reasoningEffort, serviceTier: record.serviceTier,
     goalRevision: record.goalRevision, traceId, turnId, messageId: event.messageId ?? null,
     inputs, toolCalls: [], texts: new Map(), saved: false }); inputs = [];
    limitMap(calls, 4); return;
   }
   const call = calls.get(event.index); if (!call) return;
   if (event.type === 'call_end') { if (!call.saved) save(call); return; }
   if (event.type === 'text') {
    const key = `${event.kind}:${event.itemId ?? 'message'}`;
    if (!call.texts.has(key) && call.texts.size >= 64) return;
    const previous = call.texts.get(key)?.text ?? '';
    const value = this.#bounded(event.delta ? previous + event.text : event.text);
    if (previous === value) return;
    call.texts.set(key, { kind: event.kind, text: value });
    if (event.kind === 'reasoning') this.#view(record, { reasoning: short([...call.texts.values()].filter(e => e.kind === 'reasoning').map(e => e.text).join(' '), 320) || null });
   } else if (event.type === 'tool') {
    const args = clean(typeof event.arguments === 'string' ? parsed(event.arguments) : event.arguments);
    call.toolCalls.push({ callId: event.callId, name: event.name, arguments: args, at: event.at });
    this.#link(`${record.agentId}:call:${event.callId}`, { decisionId: call.decisionId, callId: event.callId });
    this.#view(record, { action: actionText(event.name, args), purpose: short(args?.purpose ?? args?.intent?.why ?? args?.reason ?? this.latest(record.agentId, record.goalRevision)?.purpose ?? '') });
   }
   // Late authoritative item text replaces a streamed fallback after a tool-result boundary.
   if (call.saved && !event.delta) save(call, 'decision_update');
   else if (event.type === 'tool') save(call);
  };
  const finish = () => {
   if (finished) return;
   for (const call of calls.values()) if (!call.saved) save(call);
   finished = true; this.#turns.delete(finish);
  };
  this.#turns.add(finish);
  return { onEvent: observe, finish };
 }
 #bounded(value) {
  const safe = text(value);
  return Buffer.byteLength(safe) > MAX_TEXT_BYTES ? `${truncateDiagnosticUtf8(safe, MAX_TEXT_BYTES)}...[truncated]` : safe;
 }
 toolResult(record, callId, content, success) {
  const link = this.#links.get(`${record.agentId}:call:${callId}`) ?? { decisionId: null, callId };
  const result = clean(parsed(content));
  // Native tool responses can wrap a receipt in a result or action object.
  const actionId = result?.actionId ?? result?.action?.actionId ?? result?.result?.actionId ?? null;
  if (actionId) this.#link(`${record.agentId}:action:${actionId}`, link);
  this.#write(record.agentId, { type: 'tool_result', time: this.#now(), agentId: record.agentId, ...link, actionId, success, result });
 }
 linkAction({ agentId, callId, actionId }) {
  const link = this.#links.get(`${agentId}:call:${callId}`) ?? { decisionId: null, callId };
  this.#link(`${agentId}:action:${actionId}`, link);
  this.#write(agentId, { type: 'action_link', time: this.#now(), agentId, ...link, actionId });
 }
 actionResult(agentId, result) {
  const actionId = result?.actionId ?? null;
  // The link is looked up when the row is written, after the previous session's links were restored.
  this.#write(agentId, { type: 'action_result', time: this.#now(), agentId, decisionId: null, callId: null, actionId, result: clean(result) }, () => {
   const link = this.#links.get(`${agentId}:action:${actionId}`) ?? { decisionId: null, callId: null };
   if (link.decisionId === null) this.#unlinkedResults++;
   return link;
  });
 }
 /** ArenaScript providers return a single structured decision rather than native tool items. */
 record(fields) {
  if (fields.capture || fields.agentId == null) return;
  const turn = this.begin({ ...fields, serviceTier: fields.serviceTier ?? fields.executionSettings?.requested?.serviceTier, reasoningEffort: fields.reasoningEffort }, { traceId: fields.traceId });
  turn.onEvent({ type: 'input', kind: 'turn_input', text: fields.input, at: this.#now() });
  turn.onEvent({ type: 'call', index: 0, at: this.#now() });
  if (fields.reasoning) turn.onEvent({ type: 'text', index: 0, kind: 'reasoning', itemId: 'summary', text: fields.reasoning, delta: false });
  turn.onEvent({ type: 'text', index: 0, kind: 'output', text: fields.output, delta: false });
  const decision = parsed(fields.output);
  if (decision?.action) turn.onEvent({ type: 'tool', index: 0, name: decision.action.type ?? decision.action.kind ?? 'action', arguments: decision.action, callId: null, at: this.#now() });
  turn.finish();
 }
 #encode(agentId, row) {
  const encoded = JSON.stringify(clean(row));
  if (Buffer.byteLength(encoded) <= MAX_ROW_BYTES) return encoded;
  // Explicit omission preserves valid JSON and correlation even for a pathological provider payload.
  return JSON.stringify({ type: row.type, time: row.time, agentId, decisionId: row.decisionId, callId: row.callId,
   actionId: row.actionId, truncated: true, content: truncateDiagnosticUtf8(encoded, MAX_ROW_BYTES / 2) });
 }
 /** resolveLink, when given, fills the row's link fields at write time, once restored links are in. */
 #write(agentId, row, resolveLink = null) {
  if (!this.#enabled || this.#closed) return;
  let encoded = resolveLink === null ? this.#encode(agentId, row) : null;
  const stats = this.#stat(agentId), time = Number.isFinite(row.time) ? row.time : this.#now();
  // Losses before this row are reported in a gap row written just ahead of it.
  const gap = stats.gap; stats.gap = { droppedRows: 0, failedWrites: 0, from: null, to: null };
  const lost = gap.droppedRows + gap.failedWrites > 0;
  const accepted = this.#queue.submit(async () => {
   encoded ??= this.#encode(agentId, { ...row, ...resolveLink() });
   const lines = lost ? `${JSON.stringify({ type: 'gap', time: this.#now(), agentId, session: this.#session, ...gap })}\n${encoded}\n` : `${encoded}\n`;
   try { await (await this.#sink(agentId)).append(lines, { encoding: 'utf8', mode: 0o600 }); }
   catch (error) { this.#lose(stats, 'failedWrites', time, lost ? gap : null); throw error; }
   this.#count(stats, (lost ? 2 : 1), Buffer.byteLength(lines), time);
  });
  if (!accepted) this.#lose(stats, 'droppedRows', time, lost ? gap : null);
 }
 #lose(stats, field, time, earlier) {
  const gap = stats.gap;
  const widen = at => { if (!Number.isFinite(at)) return; if (gap.from === null || at < gap.from) gap.from = at; if (gap.to === null || at > gap.to) gap.to = at; };
  // A gap row that could not be written goes back into the next one.
  if (earlier) { gap.droppedRows += earlier.droppedRows; gap.failedWrites += earlier.failedWrites; widen(earlier.from); widen(earlier.to); }
  gap[field]++; stats[field]++; widen(time);
 }
 #count(stats, rows, bytes, time) {
  const file = stats.files[0];
  stats.rows += rows; stats.bytes += bytes; file.rows += rows; file.from ??= time; file.to = time;
 }
 async #sink(agentId) {
  let sink = this.#sinks.get(agentId);
  if (sink) return sink;
  if (this.#sinks.size >= 16) throw new Error('Decision agent limit reached');
  const file = this.pathFor(agentId); await preparePrivateArtifact(file);
  const stats = this.#stat(agentId);
  sink = new RotatingJsonlSink(file, { ...this.#rotation, onRotate: ({ droppedGeneration }) => {
   stats.rotations++;
   stats.files.unshift({ rows: 0, from: null, to: null });
   const dropped = stats.files.length > this.#rotation.retainedGenerations + 1 ? stats.files.pop() : null;
   if (dropped) { stats.rotatedAwayRows += dropped.rows; stats.rotatedAwayFrom ??= dropped.from; stats.rotatedAwayTo = dropped.to; }
   const header = JSON.stringify({ type: 'rotated', time: this.#now(), agentId, session: this.#session, rotation: stats.rotations,
    droppedGeneration, droppedRows: dropped?.rows ?? 0, droppedFrom: dropped?.from ?? null, droppedTo: dropped?.to ?? null,
    rotatedAwayRows: stats.rotatedAwayRows, rowsWritten: stats.rows, retention: this.#retention(), prunedSessions: this.#pruned });
   this.#count(stats, 1, Buffer.byteLength(header) + 1, this.#now());
   return `${header}\n`;
  } });
  this.#sinks.set(agentId, sink);
  const start = JSON.stringify({ type: 'session_start', time: this.#now(), agentId, session: this.#session, retention: this.#retention(), prunedSessions: this.#pruned });
  await sink.append(`${start}\n`, { encoding: 'utf8', mode: 0o600 });
  this.#count(stats, 1, Buffer.byteLength(start) + 1, this.#now());
  return sink;
 }
 #retention() { return { maxFileBytes: this.#rotation.maxFileBytes, retainedGenerations: this.#rotation.retainedGenerations, keepSessions: this.#keepSessions }; }
 #coverage(agentId) {
  const stats = this.#stat(agentId);
  return { type: 'coverage', time: this.#now(), agentId, session: this.#session, rowsWritten: stats.rows, bytesWritten: stats.bytes,
   rotations: stats.rotations, rotatedAwayRows: stats.rotatedAwayRows, rotatedAwayFrom: stats.rotatedAwayFrom, rotatedAwayTo: stats.rotatedAwayTo,
   droppedRows: stats.droppedRows, failedWrites: stats.failedWrites, unreportedGap: stats.gap.droppedRows + stats.gap.failedWrites > 0 ? { ...stats.gap } : null,
   linkEvictions: this.#linkEvictions, unlinkedResults: this.#unlinkedResults, queueDropped: this.#queue.droppedCount, retention: this.#retention(), prunedSessions: this.#pruned };
 }
 /** Reads the action links of the newest earlier session back into memory; links this session already made win. */
 async #restoreLinks() {
  let names; try { names = await readdir(this.#directory); } catch (error) { if (error.code === 'ENOENT') return; throw error; }
  const sessionOf = name => name.slice(9, name.indexOf('--'));
  const previous = [...new Set(names.filter(n => SESSION_FILE.test(n)).map(sessionOf))].filter(s => s !== this.#session)
   .sort((a, b) => Number(b.split('-')[0]) - Number(a.split('-')[0]))[0];
  if (previous === undefined) return;
  const files = names.filter(n => SESSION_FILE.test(n) && sessionOf(n) === previous && /\.jsonl(?:\.1)?$/.test(n))
   .sort((a, b) => (a.endsWith('.1') ? 0 : 1) - (b.endsWith('.1') ? 0 : 1));
  const restored = new Map();
  for (const name of files) {
   for (const line of await tailLines(path.join(this.#directory, name), RESTORE_TAIL_BYTES)) {
    let row; try { row = JSON.parse(line); } catch { continue; }
    if ((row?.type !== 'action_link' && row?.type !== 'tool_result') || typeof row.decisionId !== 'string' || row.actionId == null || row.agentId == null) continue;
    restored.set(`${row.agentId}:action:${row.actionId}`, { decisionId: row.decisionId, callId: row.callId ?? null });
   }
  }
  for (const [key, value] of [...restored].slice(-LINK_LIMIT)) if (!this.#links.has(key)) this.#link(key, value);
 }
 async #prune() {
  let names; try { names = await readdir(this.#directory); } catch (error) { if (error.code === 'ENOENT') return; throw error; }
  const files = names.filter(n => SESSION_FILE.test(n));
  const sessions = [...new Set(files.map(n => n.slice(9, n.indexOf('--'))))].sort((a,b) => Number(b.split('-')[0]) - Number(a.split('-')[0]));
  const keep = new Set([this.#session, ...sessions.filter(s => s !== this.#session).slice(0, this.#keepSessions - 1)]);
  const pruned = new Map();
  for (const name of files) if (!keep.has(name.slice(9, name.indexOf('--')))) {
   const file = path.join(this.#directory, name);
   // Only old session artifacts owned by this feature; never gameplay traces.
   const info = await stat(file);
   if (!info.isFile()) continue;
   await unlink(file);
   const session = name.slice(9, name.indexOf('--')), entry = pruned.get(session) ?? { session, files: 0, bytes: 0 };
   entry.files++; entry.bytes += info.size; pruned.set(session, entry);
  }
  this.#pruned = [...pruned.values()];
 }
 statusSnapshot() { return this.#queue.statusSnapshot('decision_log'); }
 async close() {
  if (this.#closing) return this.#closing;
  for (const finish of this.#turns) finish();
  this.#closed = true;
  this.#closing = (async () => {
   await this.#queue.close();
   if (!this.#enabled) return;
   // Every bot that logged anything gets a coverage row naming its gaps, the last row of its session. It is written after
   // the queue drained, so a full queue cannot drop it, and within the queue's close bound.
   let timer;
   const bound = new Promise(resolve => { timer = setTimeout(resolve, this.#closeTimeoutMs); });
   const write = async agentId => (await this.#sink(agentId)).append(`${JSON.stringify(this.#coverage(agentId))}\n`, { encoding: 'utf8', mode: 0o600 }, { waitForIdle: true });
   await Promise.race([Promise.allSettled([...this.#stats.keys()].map(write)), bound]);
   clearTimeout(timer);
  })();
  return this.#closing;
 }
}

/** The complete lines in the last maxBytes of a file (a cut first line is dropped). */
async function tailLines(file, maxBytes) {
 const handle = await open(file, 'r');
 try {
  const { size } = await handle.stat();
  const start = Math.max(0, size - maxBytes);
  const buffer = Buffer.alloc(size - start);
  await handle.read(buffer, 0, buffer.length, start);
  const lines = buffer.toString('utf8').split('\n');
  return start > 0 ? lines.slice(1) : lines;
 } finally { await handle.close(); }
}
