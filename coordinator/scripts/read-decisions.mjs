#!/usr/bin/env node
import { readFile, readdir, stat } from 'node:fs/promises';
import path from 'node:path';
import { pathToFileURL } from 'node:url';
import { sanitizeDiagnosticText } from '../src/diagnostic-sanitizer.mjs';

export function timeline(rows) {
 const calls = new Map(), links = new Map(), results = new Map();
 for (const row of rows) {
  if (row.type === 'decision' || row.type === 'decision_update') calls.set(row.decisionId, row);
  if (['tool_result', 'action_link'].includes(row.type) && row.actionId && row.callId) links.set(row.actionId, row.callId);
 }
 for (const row of rows) if (['tool_result', 'action_result'].includes(row.type)) {
  const id = row.callId ?? links.get(row.actionId) ?? row.actionId;
  const list = results.get(id) ?? []; list.push(row.result); results.set(id, list);
 }
 const safe = value => sanitizeDiagnosticText(value, { maxBytes: 1024 * 1024, redactPaths: false, redactPrompts: false });
 const at = time => Number.isFinite(time) ? new Date(time).toISOString() : '?';
 // Rows the log wrote about its own losses, so a missing stretch reads as rotated away, pruned or dropped.
 const losses = rows.filter(row => row.type === 'gap' || row.type === 'rotated' && row.droppedRows > 0 || row.type === 'session_start' && row.prunedSessions?.length
  || row.type === 'coverage' && (row.droppedRows || row.failedWrites || row.rotatedAwayRows || row.unlinkedResults));
 const loss = row => {
  if (row.type === 'gap') return `${at(row.time)} ${row.agentId} [gap] ${row.droppedRows} row(s) dropped by a full queue, ${row.failedWrites} lost to failed writes, ${at(row.from)} to ${at(row.to)}`;
  if (row.type === 'rotated') return `${at(row.time)} ${row.agentId} [rotated] oldest roll deleted: ${row.droppedRows} row(s) from ${at(row.droppedFrom)} to ${at(row.droppedTo)}`;
  if (row.type === 'session_start') return `${at(row.time)} ${row.agentId} [session start] pruned earlier sessions: ${row.prunedSessions.map(p => `${p.session} (${p.files} file(s))`).join(', ')}`;
  return `${at(row.time)} ${row.agentId} [coverage] ${row.rowsWritten} rows written; ${row.rotatedAwayRows} rotated away, ${row.droppedRows} dropped, ${row.failedWrites} failed writes, ${row.unlinkedResults} action results with no live decision link`;
 };
 return [...calls.values(), ...losses].sort((a,b) => a.time - b.time).map(row => {
  if (!['decision', 'decision_update'].includes(row.type)) return loss(row);
  const lines = [`${new Date(row.time).toISOString()} ${row.agentId} ${row.provider}/${row.model} ${row.effort ?? ''}`];
  if (row.truncated) lines.push('  [oversized record omitted; see raw JSONL]');
  if (row.reasoning) lines.push(`  Thinking: ${safe(row.reasoning)}`);
  for (const tool of row.toolCalls ?? []) {
   lines.push(`  ${safe(tool.name)} ${safe(JSON.stringify(tool.arguments))} [${tool.callId ?? 'no callId'}]`);
   for (const result of results.get(tool.callId) ?? []) lines.push(`    Result: ${safe(JSON.stringify(result))}`);
  }
  if (row.assistant) lines.push(`  Assistant: ${safe(row.assistant)}`);
  return lines.join('\n');
 }).join('\n\n');
}

/** A log's rolls (file.jsonl.N), oldest first. */
async function rolls(file) {
 const base = path.basename(file);
 const names = await readdir(path.dirname(file)).catch(() => []);
 return names.filter(name => name.startsWith(`${base}.`) && /^\d+$/.test(name.slice(base.length + 1)))
  .sort((a, b) => Number(b.slice(base.length + 1)) - Number(a.slice(base.length + 1))).map(name => path.join(path.dirname(file), name));
}

async function main() {
 const args = process.argv.slice(2);
 if (!args.length) { process.stderr.write('Usage: node coordinator/scripts/read-decisions.mjs <decision-...jsonl | folder> [more]\nRolls (.1, .2, ...) of a file are included automatically; a folder reads the logs of every session in it.\n'); process.exitCode = 2; return; }
 const files = new Set();
 for (const arg of args) {
  // A folder reads every session's decision log in it, so results after a restart join their decisions in earlier sessions.
  const logs = (await stat(arg).catch(() => null))?.isDirectory()
   ? (await readdir(arg)).filter(name => /^decision-.*\.jsonl$/.test(name) && !name.includes('--goal-spec-')).sort().map(name => path.join(arg, name)) : [arg];
  for (const file of logs) for (const candidate of file.endsWith('.jsonl') ? [...await rolls(file), file] : [file]) files.add(candidate);
 }
 const rows = []; let malformed = 0;
 for (const file of files) {
  let source; try { source = await readFile(file, 'utf8'); } catch (error) { if (error.code === 'ENOENT' && /\.jsonl\.\d+$/.test(file)) continue; throw error; }
  for (const line of source.split('\n').filter(Boolean)) { try { rows.push(JSON.parse(line)); } catch { malformed++; } }
 }
 process.stdout.write(`${timeline(rows)}\n`);
 if (malformed) process.stderr.write(`Skipped ${malformed} incomplete JSONL row(s).\n`);
}
if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) main().catch(error => { process.stderr.write(`${error.code ?? 'READER_ERROR'}\n`); process.exitCode = 1; });
