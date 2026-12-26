import test from 'node:test';
import assert from 'node:assert/strict';
import { open, readdir, readFile } from 'node:fs/promises';
import { join } from 'node:path';
import { entry, bulkInbox, drain, DISK_BOUND } from './fixtures/pending-inbox-fixture.mjs';

test('pending inbox: disk pages, exact text/revision, reload and reclamation remain bounded', DISK_BOUND, async (t) => {
	const { directory, inbox, create } = await bulkInbox(t);
	for (let n = 1; n <= 160; n++) await inbox.append('server-one', entry(n));
	const [folder] = await readdir(directory);
	for (const name of await readdir(join(directory, folder))) {
		const data = await readFile(join(directory, folder, name));
		assert.ok(data.length < 4096, 'neither page nor index grows with backlog');
		const value = JSON.parse(data);
		if (value.version === 1) assert.ok(data.length < 1024);
	}
	const pending = await inbox.reserve();
	assert.equal(pending.conversation.entries.length, 32);
	await inbox.close(); // Uncommitted reservation must survive a clean process boundary.
	const reloaded = create(); await reloaded.open('server-one');
	assert.deepEqual(await drain(reloaded), Array.from({ length: 160 }, (_, i) => entry(i + 1)));
	await reloaded.close();
	const final = create(); await final.open('server-one');
	assert.deepEqual(await drain(final), []);
	assert.equal((await readdir(join(directory, folder))).length, 1, 'only bounded metadata remains');
	await final.close();
});

test('only the initial bulk inbox skips flushes and the reopened one syncs its writes', async t => {
	const { directory, inbox, create } = await bulkInbox(t);
	const probe = await open(join(directory, 'probe'), 'w');
	await probe.close();
	await assert.rejects(probe.sync(), { code: 'EBADF' });
	const sync = t.mock.method(Object.getPrototypeOf(probe), 'sync');
	await inbox.append('one', entry(1));
	await inbox.close();
	assert.equal(sync.mock.callCount(), 0);
	const reloaded = create();
	await reloaded.open('one');
	await reloaded.append('one', entry(2));
	assert.ok(sync.mock.callCount() > 0);
	assert.deepEqual(await drain(reloaded), [entry(1), entry(2)]);
	await reloaded.close();
});
