import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtemp, rm } from 'node:fs/promises';
import { join } from 'node:path';
import { AtomicAgentStore } from '../src/observed-memory-store.mjs';
import { PendingConversationInbox } from '../src/pending-conversation-inbox.mjs';
import { fixture, event, until, flush } from './fixtures/runtime-inbox-fixture.mjs';
import { bulkTempRoot } from './fixtures/bulk-temp-root.mjs';
const publicEvent = sequence => ({ ...event(sequence, false), kind: 'agent_message', scope: 'public', text: `Public context ${sequence}` });
async function persisted(t, messages) {
  const directory = await mkdtemp(join(bulkTempRoot, 'public-recovery-'));
  t.after(() => rm(directory, { recursive: true, force: true }));
  // The messages are the test's starting point, so they are laid down without a disk sync for each of their pages.
  const inbox = new PendingConversationInbox({ directory, agentId: 'agent-a', storeFactory: options => new AtomicAgentStore({ ...options, sync: false }) });
  for (const message of messages) await inbox.append('r17-server', message);
  await inbox.close();
  return directory;
}
for (const count of [32, 33, 97]) test(`public-only recovery of ${count} messages never wakes`, { timeout: 120_000 }, async t => {
  const memoryDirectory = await persisted(t, Array.from({ length: count }, (_, i) => publicEvent(i + 1)));
  const f = await fixture({ memoryDirectory });
  try {
    await flush();
    assert.equal(f.calls.length, 0);
    assert.deepEqual(f.errors, []);
    await f.bridge.deliver('conversation_event', event(count + 1, false));
    await until(() => f.calls.some(c => c.conversation.entries.some(e => e.sequence === count + 1)), 'DM behind public prefix delivered');
    assert.deepEqual(f.calls[0].conversation.entries.map(e => e.sequence), Array.from({ length: 32 }, (_, i) => count - 30 + i), 'the first turn has the DM and the lines just before it');
    // Any later turn takes the older lines from the front; what is left starts none.
    const later = f.calls.slice(1).flatMap(c => c.conversation.entries).map(e => e.sequence);
    assert.deepEqual(later, Array.from({ length: later.length }, (_, i) => i + 1));
  } finally { await f.coordinator.stop(); }
});
test('recovery finds a DM beyond two pages and leaves public-only suffix for later wakes', { timeout: 120_000 }, async t => {
  const messages = Array.from({ length: 216 }, (_, i) => i === 65 ? event(i + 1, false) : publicEvent(i + 1));
  const memoryDirectory = await persisted(t, messages);
  const f = await fixture({ memoryDirectory });
  try {
    await until(() => f.traces.filter(t => t.event === 'native_turn_completed').length >= 2, 'DM delivery and visible reply correction complete');
    await flush();
    const read = () => f.calls.flatMap(c => c.conversation.entries).map(e => e.sequence);
    const first = Array.from({ length: 32 }, (_, i) => i + 35);
    assert.deepEqual(f.calls[0].conversation.entries.map(e => e.sequence), first, 'the DM goes first, with the lines just before it');
    assert.equal(f.calls.length, 2, 'pagination cannot drain the public suffix with more model turns');
    assert.deepEqual(read(), [...first, ...Array.from({ length: 32 }, (_, i) => i + 1)]);
    await f.bridge.deliver('conversation_event', event(217, false));
    await until(() => f.calls.some(c => c.conversation.entries.some(e => e.sequence === 217)), 'next legitimate wake delivers retained context');
    assert.deepEqual(read().slice(64, 96), Array.from({ length: 32 }, (_, i) => i + 186));
    for (let sequence = 218; new Set(read()).size < sequence - 1; sequence++) {
      await f.bridge.deliver('conversation_event', event(sequence, false));
      await until(() => read().includes(sequence), 'each later wake brings older lines along');
      await flush();
    }
    assert.equal(new Set(read()).size, read().length, 'no line comes twice');
    assert.deepEqual(f.errors, []);
  } finally { await f.coordinator.stop(); }
});

test('next DM delivers more than eight full public player messages interleaved with public notices', { timeout: 120_000 }, async t => {
  const messages = Array.from({ length: 24 }, (_, i) => ({
    ...publicEvent(i + 1),
    kind: i % 2 === 0 ? 'player_message' : 'agent_message',
    text: i % 2 === 0 ? `Player ${i}: ${'x'.repeat(490)}` : `Public notice ${i}`,
  }));
  const memoryDirectory = await persisted(t, messages);
  const f = await fixture({ memoryDirectory });
  try {
    assert.equal(f.calls.length, 0);
    await f.bridge.deliver('conversation_event', event(25, false));
    await until(() => f.calls.some(c => c.conversation.entries.some(e => e.sequence === 25)), 'legitimate DM delivers public context');
    const delivered = f.calls.flatMap(c => c.conversation.entries);
    assert.deepEqual(delivered.slice(0, 24).map(e => e.text), messages.map(e => e.text));
    assert.equal(delivered.filter(e => e.scope === 'public' && e.kind === 'player_message').length, 12);
    assert.deepEqual(f.errors, []);
  } finally { await f.coordinator.stop(); }
});
