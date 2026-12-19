import test from 'node:test';
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { mkdtemp, readdir, readFile, rm, writeFile } from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

// Every live fixture that stages its server with stageFlatServer must get as far as copying the server template. A
// fixture that builds its server.properties from the secret stageFlatServer returns reads that secret before it exists
// and dies with a ReferenceError before any server starts, so every room it plays is a crash, not a game.
const quality = path.join(path.dirname(fileURLToPath(import.meta.url)), '../../scripts/quality');

const run = (file, env, out) => new Promise((done) => {
	const child = spawn(process.execPath, [path.join(quality, file), out], { env: { ...process.env, ...env }, stdio: ['ignore', 'pipe', 'pipe'] });
	let text = '';
	child.stdout.on('data', (chunk) => { text += chunk; }); child.stderr.on('data', (chunk) => { text += chunk; });
	const timer = setTimeout(() => child.kill('SIGKILL'), 30000);
	child.on('exit', (code) => { clearTimeout(timer); done({ code, text }); });
});

test('live fixtures that stage a flat server reach the template copy', async () => {
	const files = [];
	for (const name of (await readdir(quality)).filter((entry) => entry.endsWith('-live.mjs')).sort()) {
		if (/await stageFlatServer\(/.test(await readFile(path.join(quality, name), 'utf8'))) files.push(name);
	}
	assert.ok(files.length > 0);
	const dir = await mkdtemp(path.join(os.tmpdir(), 'fixture-secret-'));
	try {
		const jar = path.join(dir, 'mod.jar'); await writeFile(jar, 'not a jar');
		const template = path.join(dir, 'missing-template');
		const queue = files.map((file, index) => ({ file, index }));
		const results = new Array(files.length);
		await Promise.all(Array.from({ length: Math.min(4, queue.length) }, async () => {
			while (queue.length) {
				const { file, index } = queue.shift();
				results[index] = { file, ...await run(file,
					{ ARENA_HEADLESS_SERVER_TEMPLATE: template, SLOT_PORT_BASE: String(29000 + index * 100), ARENA_JAR: jar, ARENA_MOD_JAR: jar, JAVA_HOME: dir },
					path.join(dir, `out-${index}`)) };
			}
		}));
		for (const { file, code, text } of results) {
			assert.doesNotMatch(text, /ReferenceError/, `${file} crashed before staging its server:\n${text.slice(0, 800)}`);
			assert.ok(code !== 0 && text.includes('missing-template'), `${file} should stop at the missing template copy:\n${text.slice(0, 800)}`);
		}
	} finally { await rm(dir, { recursive: true, force: true }); }
});
