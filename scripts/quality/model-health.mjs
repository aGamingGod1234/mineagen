#!/usr/bin/env node
// Judges the model health of copied games (rule in scripts/quality/README.md#model-health-rule):
//   node scripts/quality/model-health.mjs [--json] [--rule model-health-v1] GAME_DIR...
// GAME_DIR is a checkpoint-batch game folder (report/ and game.tgz). Prints one line per game; --json prints the blocks.
// --rule judges by an older rule version (default: the current one, HEALTH_RULE).
import path from 'node:path';
import { HEALTH_RULE, RULES, gameFolderHealth, healthText } from './lib/model-health.mjs';

const args = process.argv.slice(2), json = args.includes('--json');
const ruleAt = args.indexOf('--rule'), rule = ruleAt >= 0 ? args[ruleAt + 1] : HEALTH_RULE;
if (!RULES[rule]) { console.error(`unknown rule ${rule} (known: ${Object.keys(RULES).join(', ')})`); process.exit(2); }
const out = {};
for (const dir of args.filter((a, i) => a !== '--json' && (ruleAt < 0 || (i !== ruleAt && i !== ruleAt + 1)))) {
	const health = await gameFolderHealth(dir, { rule }).catch(error => ({ error: error.message }));
	out[path.basename(dir)] = health;
	if (!json) console.log(`${path.basename(dir)}: ${health?.error ?? healthText(health)}`);
}
if (json) console.log(JSON.stringify(out, null, 2));
