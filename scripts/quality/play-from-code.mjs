#!/usr/bin/env node
// play-from-code.mjs CODE.tgz SCRIPT ARGS...: runs a live test from another commit's code on a room machine, beside the
// batch's own checkout and with its node_modules. compare-places.mjs packs the code.
import { execFileSync, spawn } from 'node:child_process';
import { mkdirSync, mkdtempSync, rmSync } from 'node:fs';
import path from 'node:path';

const [code, script, ...args] = process.argv.slice(2);
if (!code || !script) { console.error('Usage: play-from-code.mjs CODE.tgz SCRIPT ARGS...'); process.exit(2); }
// Beside the checkout, so its node_modules can be hard-linked: same file system, no copy.
const root = mkdtempSync(path.join(path.dirname(process.cwd()), 'code-'));
execFileSync('tar', ['xzf', code, '-C', root]);
mkdirSync(path.join(root, 'coordinator'), { recursive: true });
execFileSync('cp', ['-al', path.resolve('coordinator/node_modules'), path.join(root, 'coordinator/node_modules')]);
const child = spawn(process.execPath, [path.join(root, script), ...args], { cwd: root, stdio: 'inherit' });
for (const signal of ['SIGTERM', 'SIGINT']) process.on(signal, () => child.kill(signal));
child.on('exit', status => { rmSync(root, { recursive: true, force: true }); process.exit(status ?? 1); });
