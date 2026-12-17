import { randomUUID, createHash } from 'node:crypto';
import { open, readdir, stat, unlink } from 'node:fs/promises';
import path from 'node:path';
import { BestEffortDiagnosticQueue } from './best-effort-diagnostic-queue.mjs';
import { sanitizeDiagnosticText, sanitizeDiagnosticTextScanned, sanitizeDiagnosticValue, truncateDiagnosticUtf8 } from './diagnostic-sanitizer.mjs';
import { rememberEnvironmentCredentials } from './provider-key-redaction.mjs';
import { preparePrivateArtifact } from './private-artifact-permissions.mjs';
import { RotatingJsonlSink } from './rotating-jsonl-sink.mjs';

const MiB = 1024 * 1024;
const MAX_ROW_BYTES = MiB;
const MAX_TEXT_BYTES = 512 * 1024;
const MAX_RAW_ACCUMULATED_BYTES = MAX_TEXT_BYTES * 2;
const CLEAN_OPTIONS = Object.freeze({ maxDepth: 32, maxEntries: 4096, maxNodes: 65536, maxStringBytes: Number.MAX_SAFE_INTEGER, redactPaths: false, preserveWhitespace: true, redactPrompts: false });
const TEXT_OPTIONS = Object.freeze({ maxBytes: Number.MAX_SAFE_INTEGER, redactPaths: false, preserveWhitespace: true, redactPrompts: false });
const clean = value => sanitizeDiagnosticValue(value, CLEAN_OPTIONS);
const text = (value) => typeof value !== 'string' ? JSON.stringify(clean(value)) ?? '' : sanitizeDiagnosticText(value, TEXT_OPTIONS);
const textScanned = (value) => typeof value !== 'string' ? JSON.stringify(clean(value)) ?? '' : sanitizeDiagnosticTextScanned(value, TEXT_OPTIONS);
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
// A restart reads action links back from every kept earlier session, newest file first, up to this many bytes in all
// (the default retention keeps at most 3 sessions x 3 files x 4 MiB per bot).
const RESTORE_BUDGET_BYTES = 64 * MiB;
// Today's budget: per bot and session an active file and two rolls of 4 MiB, and the four newest sessions in the folder.
export const DEFAULT_DECISION_LOG_RETENTION = Object.freeze({ maxFileBytes: 4 * MiB, retainedGenerations: 2, keepSessions: 4, maxPending: 64 });
const SESSION_FILE = /^decision-\d+-[a-zA-Z0-9-]+--[a-zA-Z0-9_-]+\.jsonl(?:\.\d+)?$/;

/**
 * Local diagnostics. No writes are on the provider/action critical path.
 * Every loss is written into the log itself, so a reader can tell each gap's cause: session_start names the sessions
 * pruned at startup (repeated in each rotated and coverage row, since the first file can rotate away), rotated (first row of each new file) the rows the dropped oldest roll held, gap the rows a full
 * queue dropped or a failed write lost before it, and coverage (at close) the totals. Live action-to-decision links are
 * kept in memory; action_link and tool_result rows carry them on disk. A new session (a coordinator restart) first reads
 * the kept earlier sessions' links back, so a result of an action an old coordinator started still names its decision.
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
  if (view?.goalRevision !== goalRevision) return null;
  let reasoning = view.reasoning;
  if (view.reasoningTexts !== null) {
   reasoning = this.#reasoningPreview(view.reasoningTexts);
   view.reasoning = reasoning;
   view.reasoningTexts = null;
  }
  const current = { goalRevision: view.goalRevision, reasoning, action: view.action, purpose: view.purpose };
  if (!runningAction) return current;
  return { ...current, action: actionText(runningAction.actionType, runningAction.arguments) };
 }
 #view(record, change, reasoningTexts = undefined) {
  const existing = this.#latest.get(record.agentId);
  const sameRev = existing?.goalRevision === record.goalRevision;
  const next = {
   goalRevision: record.goalRevision,
   reasoning: sameRev ? existing.reasoning : null,
   reasoningTexts: sameRev ? existing.reasoningTexts : null,
   action: sameRev ? existing.action : '',
   purpose: sameRev ? existing.purpose : '',
  };
  if (change.reasoning !== undefined) { next.reasoning = change.reasoning; next.reasoningTexts = null; }
  if (reasoningTexts !== undefined) { next.reasoningTexts = reasoningTexts; }
  if (change.action !== undefined) next.action = change.action;
  if (change.purpose !== undefined) next.purpose = change.purpose;
  this.#latest.set(record.agentId, next); limitMap(this.#latest, 16);
 }
 #resolveEntry(entry, envScanned = false) {
  if (entry.rawChunks !== null) {
   const combined = entry.rawChunks.length === 1 ? entry.rawChunks[0] : entry.rawChunks.join('');
   entry.text = this.#bounded(combined, envScanned);
   entry.rawChunks = null;
   entry.rawBytes = 0;
  }
  return entry.text;
 }
 #reasoningPreview(texts) {
  rememberEnvironmentCredentials();
  const parts = [];
  for (const entry of texts.values()) {
   if (entry.kind === 'reasoning') parts.push(this.#resolveEntry(entry, true));
  }
  return sanitizeDiagnosticTextScanned(parts.join(' '), { maxBytes: 320, redactPaths: false }) || null;
 }
 begin(record, { traceId = null } = {}) {
  const turnId = `${this.#session}:${++this.#sequence}`;
  const calls = new Map(); let inputs = []; let finished = false;
  this.#view(record, { reasoning: null, action: '' });
  const save = (call, type = 'decision') => {
   call.saved = true;
   if (!this.#enabled || this.#closed) return;
   rememberEnvironmentCredentials();
   const { texts, saved, ...row } = call;
   const reasoningParts = [];
   const assistantParts = [];
   for (const entry of texts.values()) {
    const resolved = this.#resolveEntry(entry, true);
    if (entry.kind === 'reasoning') reasoningParts.push(resolved);
    else if (entry.kind === 'output') assistantParts.push(resolved);
   }
   row.reasoning = reasoningParts.join('\n') || null;
   row.assistant = assistantParts.join('\n');
   row.endedAt = this.#now();
   this.#write(record.agentId, { type, ...row });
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
    let entry = call.texts.get(key);
    if (entry === undefined && call.texts.size >= 64) return;
    if (event.delta && typeof event.text === 'string') {
     if (event.text.length === 0) return;
     if (entry === undefined) {
      entry = { kind: event.kind, text: '', rawChunks: [event.text], rawBytes: event.text.length };
      call.texts.set(key, entry);
     } else if (entry.rawChunks !== null) {
      if (entry.rawBytes < MAX_RAW_ACCUMULATED_BYTES) {
       entry.rawChunks.push(event.text);
       entry.rawBytes += event.text.length;
      }
     } else {
      entry.rawChunks = entry.text.length > 0 ? [entry.text, event.text] : [event.text];
      entry.rawBytes = entry.text.length + event.text.length;
     }
     if (event.kind === 'reasoning') this.#view(record, {}, call.texts);
    } else {
     const previous = entry === undefined ? '' : this.#resolveEntry(entry);
     const value = this.#bounded(event.delta ? previous + event.text : event.text);
     if (previous === value) return;
     call.texts.set(key, { kind: event.kind, text: value, rawChunks: null, rawBytes: 0 });
     if (event.kind === 'reasoning') this.#view(record, {}, call.texts);
    }
   } else if (event.type === 'tool') {
    const args = clean(typeof event.arguments === 'string' ? parsed(event.arguments) : event.arguments);
    call.toolCalls.push({ callId: event.callId, name: event.name, arguments: args, at: event.at });
    this.#link(`${record.agentId}:call:${event.callId}`, { decisionId: call.decisionId, callId: event.callId });
    const prevPurpose = this.#latest.get(record.agentId)?.goalRevision === record.goalRevision ? this.#latest.get(record.agentId).purpose : '';
    this.#view(record, { action: actionText(event.name, args), purpose: short(args?.purpose ?? args?.intent?.why ?? args?.reason ?? prevPurpose ?? '') });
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
 #bounded(value, envScanned = false) {
  const safe = envScanned ? textScanned(value) : text(value);
  if (safe.length * 3 <= MAX_TEXT_BYTES) return safe;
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
  if (!accepted) {
   this.#lose(stats, 'droppedRows', time, lost ? gap : null);
   // A dropped result still counts as unlinked when it has no link, once restored links are in.
   if (resolveLink !== null) void this.#ready.then(resolveLink);
  }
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
 /**
  * Reads the action links of the kept earlier sessions back into memory, newest session and file first; a newer row wins
  * over an older one, and links this session already made win over all of them.
  */
 async #restoreLinks() {
  let names; try { names = await readdir(this.#directory); } catch (error) { if (error.code === 'ENOENT') return; throw error; }
  const sessionOf = name => name.slice(9, name.indexOf('--'));
  const generation = name => Number(/\.jsonl\.(\d+)$/.exec(name)?.[1] ?? 0);
  // The sessions pruning keeps: an action can outlive more than one restart.
  const sessions = [...new Set(names.filter(n => SESSION_FILE.test(n)).map(sessionOf))].filter(s => s !== this.#session)
   .sort((a, b) => Number(b.split('-')[0]) - Number(a.split('-')[0])).slice(0, Math.max(1, this.#keepSessions - 1));
  const restored = new Map();
  let budget = RESTORE_BUDGET_BYTES;
  for (const session of sessions) {
   const files = names.filter(n => SESSION_FILE.test(n) && sessionOf(n) === session).sort((a, b) => generation(a) - generation(b));
   for (const name of files) {
    if (budget <= 0 || restored.size >= LINK_LIMIT) break;
    const { lines, bytes } = await tailLines(path.join(this.#directory, name), budget);
    budget -= bytes;
    for (let index = lines.length - 1; index >= 0; index--) {
     const line = lines[index];
     if (!line.includes('"action_link"') && !line.includes('"tool_result"')) continue;
     let row; try { row = JSON.parse(line); } catch { continue; }
     if ((row?.type !== 'action_link' && row?.type !== 'tool_result') || typeof row.decisionId !== 'string' || row.actionId == null || row.agentId == null) continue;
     const key = `${row.agentId}:action:${row.actionId}`;
     if (!restored.has(key)) restored.set(key, { decisionId: row.decisionId, callId: row.callId ?? null });
    }
   }
  }
  // Oldest first, so the newest links are the last the link limit evicts.
  for (const [key, value] of [...restored].slice(0, LINK_LIMIT).reverse()) if (!this.#links.has(key)) this.#link(key, value);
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

/** The complete lines in the last maxBytes of a file (a cut first line is dropped), and the bytes read. */
async function tailLines(file, maxBytes) {
 const handle = await open(file, 'r');
 try {
  const { size } = await handle.stat();
  const start = Math.max(0, size - maxBytes);
  const buffer = Buffer.alloc(size - start);
  await handle.read(buffer, 0, buffer.length, start);
  const lines = buffer.toString('utf8').split('\n');
  return { lines: start > 0 ? lines.slice(1) : lines, bytes: buffer.length };
 } finally { await handle.close(); }
}
