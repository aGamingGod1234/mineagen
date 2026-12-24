import assert from 'node:assert/strict';
import { mkdtemp, readFile, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import test from 'node:test';
import { AgentRegistry } from '../src/agent-registry.mjs';
import { validateProtocolV2Envelope } from '../src/protocol-v2.mjs';
import { countWorkUnder } from './helpers/count-work.mjs';
import { FakePlanner, start } from './fixtures/dynamic-main-fixture.mjs';

const SOURCE = new URL('../src/', import.meta.url);
const { snapshot: { envelope: RECORDED } } = JSON.parse(await readFile(new URL('./fixtures/round2-water-worn.json', import.meta.url), 'utf8'));
const WORTH_REMEMBERING = ['oak_log', 'spruce_log', 'birch_log', 'coal_ore', 'iron_ore', 'deepslate_iron_ore', 'copper_ore', 'gold_ore', 'redstone_ore', 'lapis_ore',
	'diamond_ore', 'deepslate_diamond_ore', 'chest', 'barrel', 'furnace', 'crafting_table', 'hay_block', 'white_bed', 'smithing_table', 'blast_furnace'];
const filled = (rows, count, change) => Array.from({ length: count }, (_, index) => change(structuredClone(rows[index % rows.length]), index));

/** A sample of a recorded game as the link carries it, its lists filled up to what the protocol allows, a few blocks further on each time. */
function sample(step) {
	const envelope = structuredClone(RECORDED);
	const { payload } = envelope;
	const [x, y, z] = [Math.floor(payload.position.x) + step * 12, payload.position.y, Math.floor(payload.position.z)];
	Object.assign(envelope, { agentId: 'agent-a', messageId: `sample-${step}` });
	Object.assign(payload, { position: { x, y, z }, eventSequence: payload.eventSequence + step, observedAtEpochMs: payload.observedAtEpochMs + step * 500 });
	payload.world.gameTime += step * 10;
	payload.blocks = filled(payload.blocks, 128, (block, index) => ({ ...block, x: x + index % 11 - 5, y: y + Math.floor(index / 121), z: z + Math.floor(index / 11) % 11 - 5,
		...(index < 100 ? {} : { blockId: `minecraft:${WORTH_REMEMBERING[index % WORTH_REMEMBERING.length]}` }) }));
	payload.landmarks = Array.from({ length: 32 }, (_, index) => ({ blockId: `minecraft:${WORTH_REMEMBERING[(step + index) % WORTH_REMEMBERING.length]}`,
		x: x + 20 + index, y: y + step % 5, z: z - 20, distance: 30 + index, bearing: 0, elevation: 0 }));
	payload.entities = filled(payload.entities, 64, (entity, index) => ({ ...entity, uuid: `00000000-0000-4000-8000-${String(step * 8 + index).padStart(12, '0')}` }));
	payload.inventory.items = filled(payload.inventory.items, 36, (item, index) => ({ ...item, slot: index }));
	return envelope;
}

const writing = () => process.getActiveResourcesInfo().some((kind) => kind.startsWith('FSReq'));
async function settled() {
	for (let quiet = 0; quiet < 20; quiet = writing() ? 0 : quiet + 1) await new Promise((resolve) => setImmediate(resolve));
}

// Nothing else on the AI side runs while one message is worked on, and about three samples a second arrive for each bot. The
// numbers in brackets are from when this was written. Above a limit: do less for each message, before raising it.
const MOST_IN_ONE_FILE = 180_000; // 121,205
const MOST_CODE = 900_000; // 592,585
const MOST_COPIED = 2_700_000; // 1,864,923, the first sample

test('one sample with everything in it, which wakes the AI, costs a set amount of work, also when the memory is full', async () => {
	const registry = new AgentRegistry();
	const planner = new FakePlanner(registry);
	planner.requestNativeTurn = async (request) => {
		planner.requests.push(request);
		if (typeof request.input === 'function') await request.input();
		return { status: 'completed', toolCalls: 1 };
	};
	const memoryDirectory = await mkdtemp(join(tmpdir(), 'message-loop-'));
	const run = await start({ registry, planner, memoryDirectory });
	const errors = [];
	run.coordinator.on('runtimeError', (error) => errors.push(error));
	const receive = async (text) => {
		const { agentId, type, payload } = validateProtocolV2Envelope(JSON.parse(text), { direction: 'server_to_coordinator' });
		run.bridge.emit(type, { agentId, payload });
		await settled();
	};
	try {
		run.bridge.emit('goal_control', { agentId: 'agent-a', payload: { operation: 'start', goalRevision: 1, goal: 'Get a diamond pickaxe.' } });
		await settled();
		const SAMPLES = 24;
		for (let step = 1; step <= SAMPLES; step++) {
			const text = JSON.stringify(sample(step));
			const { copied, code, files } = await countWorkUnder(SOURCE, () => receive(text));
			const told = `sample ${step}: ${files.slice(0, 5).map(([file, work]) => `${file} ${work}`).join(', ')}; ${copied} copied or searched`;
			assert.ok(files[0][1] <= MOST_IN_ONE_FILE, told);
			assert.ok(code <= MOST_CODE, `${code} in all; ${told}`);
			assert.ok(copied <= MOST_COPIED, told);
		}
		assert.deepEqual(errors, []);
		assert.equal(planner.requests.length, SAMPLES, 'every sample woke the AI');
	} finally {
		await run.coordinator.stop();
		await rm(memoryDirectory, { recursive: true });
	}
});
