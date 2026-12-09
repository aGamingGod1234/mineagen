#!/usr/bin/env node
// Judges the model health of copied games (rule in scripts/quality/README.md#model-health-rule):
//   node scripts/quality/model-health.mjs [--json] GAME_DIR...
// GAME_DIR is a checkpoint-batch game folder (report/ and game.tgz). Prints one line per game; --json prints the blocks.
import path from 'node:path';
import { gameFolderHealth, healthText } from './lib/model-health.mjs';

const args = process.argv.slice(2), json = args.includes('--json');
const out = {};
for (const dir of args.filter(a => a !== '--json')) {
	const health = await gameFolderHealth(dir).catch(error => ({ error: error.message }));
	out[path.basename(dir)] = health;
	if (!json) console.log(`${path.basename(dir)}: ${health?.error ?? healthText(health)}`);
}
if (json) console.log(JSON.stringify(out, null, 2));
