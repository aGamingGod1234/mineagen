import assert from 'node:assert/strict';
import test from 'node:test';
import {readFileSync} from 'node:fs';
import {minecraftCapabilities,normalizeMinecraftToolCall} from '../src/native-minecraft-tools.mjs';

const reference=readFileSync(new URL('../config/minecraft-agent/.codex/skills/minecraft-control/references/routine-examples.md',import.meta.url),'utf8');
test('mechanics topic is fully retrievable and holds facts, not programs',()=>{
  let actual='',offset=0;
  do {const args={section:'control',topic:'routines',offset};assert.deepEqual(normalizeMinecraftToolCall('capabilities',args),{kind:'capabilities',...args});const page=minecraftCapabilities(args);assert.ok(Buffer.byteLength(JSON.stringify(page))<=15000);actual+=page.reference;offset=page.nextOffset;}while(offset!==undefined);
  assert.equal(actual,reference);
  assert.doesNotMatch(actual,/```|[pP]rogram/);
  assert.match(actual,/10 obsidian/);
});
