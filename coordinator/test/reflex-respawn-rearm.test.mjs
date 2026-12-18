import assert from 'node:assert/strict';
import test from 'node:test';

import { normalizeMinecraftToolCall } from '../src/native-minecraft-tools.mjs';
import { NativeToolRuntime } from '../src/native-tool-runtime.mjs';
import { adaptObservation } from '../src/observation-adapter.mjs';
import { ReflexBook } from '../src/reflexes.mjs';

function wire(extra = {}) {
	return { ready: true, position: { x: 0.5, y: 64, z: 0.5 }, velocity: { x: 0, y: 0, z: 0 }, view: { yaw: 0, pitch: 0 },
		player: { health: 20, maxHealth: 20, armor: 0, foodLevel: 20, saturation: 5, gameMode: 'survival', onGround: true, inWater: false, onFire: false,
			air: 300, maxAir: 300, suffocating: false, fallDistance: 0, effects: [] },
		inventory: { items: [], selectedItem: 'minecraft:air' }, entities: [], blocks: [], nearbyContainers: [],
		world: { dimension: 'minecraft:overworld', gameTime: 1, dayTime: 1, raining: false, thundering: false },
		currentAction: { active: false }, lastResult: { present: false }, ...extra };
}
const record = () => ({ agentId: 'agent-a', provider: 'claude', model: 'claude-opus-5-5', reasoningEffort: 'low', serviceTier: 'standard', goalRevision: 3, currentGoal: 'beat the game' });

// Recorded (6 Dec game 7): the AI switched the air reflex off, drowned 23 s later, and drowned twice more in later
// lives with no air reflex; every rule set sent after the switch-off lacked it. A switch-off lasts until the next respawn.
async function lifeAfterSwitchOff() {
	const sent = [];
	let sequence = 1;
	const runtime = new NativeToolRuntime({
		reflexBook: new ReflexBook({ instincts: false }),
		bridge: { send: async (type, agentId, payload) => { sent.push({ type, payload }); } },
		requestObservation: async () => ({ observation: adaptObservation(wire()), eventSequence: ++sequence }),
	});
	const observe = (raw) => runtime.updateObservation(record(), adaptObservation(raw), { eventSequence: ++sequence });
	const armed = () => runtime.reflexList(record()).map((row) => row.id);
	observe(wire());
	assert.ok(armed().includes('default-air'), 'armed at spawn');
	await runtime.execute({ agentId: 'agent-a', goalRevision: 3, turnId: 't', callId: 'c1', tool: normalizeMinecraftToolCall('reflexes', { reflexes: [{ id: 'default-air', remove: true }] }) }, record());
	assert.ok(!armed().includes('default-air'), 'the AI switched it off');
	observe(wire());
	assert.ok(!armed().includes('default-air'), 'it stays off in the same life');
	// The mod's sample for a dead body: not ready, status PLAYER_DEAD.
	observe({ ready: false, status: 'PLAYER_DEAD' });
	observe(wire());
	const last = sent.filter((entry) => entry.type === 'reflex_update').at(-1);
	return { armed: armed().includes('default-air'), sent: last.payload.rules.some((rule) => rule.id === 'default-air') };
}

const withSwitch = async (value, body) => {
	const before = process.env.MINEAGEN_REFLEX_RESPAWN_REARM;
	if (value === undefined) delete process.env.MINEAGEN_REFLEX_RESPAWN_REARM; else process.env.MINEAGEN_REFLEX_RESPAWN_REARM = value;
	try { return await body(); } finally { if (before === undefined) delete process.env.MINEAGEN_REFLEX_RESPAWN_REARM; else process.env.MINEAGEN_REFLEX_RESPAWN_REARM = before; }
};

test('reflex.respawnRearm on (the default): the AI\'s switch-off of a default reflex ends at the respawn that follows a death sample', async () => {
	const after = await withSwitch(undefined, lifeAfterSwitchOff);
	assert.deepEqual(after, { armed: true, sent: true }, 'the respawn arms the air reflex again and the mod is sent the set with it');
});

test('reflex.respawnRearm off (the old behaviour): the switch-off outlives the death', async () => {
	const after = await withSwitch('off', lifeAfterSwitchOff);
	assert.deepEqual(after, { armed: false, sent: false });
});
