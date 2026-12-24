#!/usr/bin/env node
// Runs one group of plan-ai.json: plan, then four workers in their own copies.
import { execFileSync, spawn } from 'node:child_process';
import { readFileSync } from 'node:fs';
const g = JSON.parse(readFileSync('scripts/quality/break-lines/plan-ai.json', 'utf8'))[process.argv[2]];
const tool = 'scripts/quality/break-lines/break-lines.mjs', out = 'break-out/node';
execFileSync('node', [tool, 'plan', out, '24', String(g.perFile), g.files, g.tests ?? '', g.again ?? ''], { stdio: 'inherit' });
const deadline = String(Math.floor(Date.now() / 1000) + g.minutes * 60);
await Promise.all([0, 1, 2, 3].map(w => {
	execFileSync('bash', ['-c', `rm -rf ../copy-${w}; mkdir ../copy-${w}; tar -c --exclude=./break-out --exclude=./.git . | tar -x -C ../copy-${w}`]);
	return new Promise(r => spawn('node', [tool, 'work', out, String(w), '4', deadline, `../copy-${w}`], { stdio: 'inherit' }).on('exit', r));
}));
