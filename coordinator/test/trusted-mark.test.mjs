import test from 'node:test';
import assert from 'node:assert/strict';
import { validateProtocolV2Envelope } from '../src/protocol-v2.mjs';
import { deepFreeze } from '../src/protocol-checks.mjs';
import { adaptObservation } from '../src/observation-adapter.mjs';
import { DIAGNOSTIC_REDACTED, DIAGNOSTIC_UNSAFE, isTrustedFrozenData, sanitizeDiagnosticValue } from '../src/diagnostic-sanitizer.mjs';

/** What the bot sees, as Minecraft sends it, with `count` blocks around it. */
const seen = (count = 3) => ({ protocolVersion: 2, serverInstanceId: 'server-instance', agentId: 'agent-a', type: 'observation', messageId: `look-${count}`, payload: {
	goalRevision: 4, observedAtEpochMs: 20, eventSequence: 7, attention: false, changedFacts: [], ready: true, status: 'PLANNING',
	position: { x: 10.5, y: 64, z: -3.5 }, velocity: { x: 0, y: 0, z: 0 }, view: { yaw: 90, pitch: 0 },
	player: { health: 18, maxHealth: 20, armor: 6, foodLevel: 14, saturation: 2.5, gameMode: 'survival', onGround: true, inWater: false, onFire: false, air: 300, maxAir: 300, suffocating: false, fallDistance: 0, effects: [] },
	world: { dimension: 'minecraft:overworld', gameTime: 200, dayTime: 200, raining: false, thundering: false }, currentAction: { active: false }, lastResult: { present: false }, entities: [], landmarks: [], nearbyContainers: [],
	inventory: { items: [{ itemId: 'minecraft:bread', count: 4, damage: 0, maxDamage: 0, slot: 2, hotbar: true, tags: ['#minecraft:food'] }], tagCounts: { '#minecraft:food': 4 }, selectedItem: 'minecraft:bread' },
	interaction: { mainHandItemId: 'minecraft:bread', offHandItemId: 'minecraft:shield', usingItem: false, activeHand: 'none', useRemainingTicks: 0, attackCooldown: 1, rayTarget: { type: 'block', x: 11, y: 64, z: -3, face: 'north', blockId: 'minecraft:oak_log' },
		input: { active: true, forward: 1, strafe: 0, jump: false, sneak: false, sprint: true, attack: false, use: false, yaw: 90, pitch: 0, selectedSlot: 2, hand: 'main_hand' },
		menu: { type: 'minecraft:inventory', cursor: { itemId: 'minecraft:air', count: 0 }, slots: [{ slot: 0, itemId: 'minecraft:air', count: 0 }], capabilities: [] } },
	blocks: Array.from({ length: count }, (_, x) => ({ x, y: 63, z: 0, blockId: 'minecraft:stone', placeableFaces: ['up'], tags: ['#minecraft:stone'] })) } });
const checked = count => validateProtocolV2Envelope(seen(count));
const inside = value => value === null || typeof value !== 'object' ? [] : [value, ...Object.values(value).flatMap(inside)];

test('every part of a checked message is trusted, and stays trusted however many messages follow', () => {
	const message = checked(), parts = inside(message);
	assert.ok(parts.length > 10);
	for (let later = 0; later < 300; later += 1) checked(100);
	for (const part of parts) { assert.ok(isTrustedFrozenData(part)); assert.ok(Object.isFrozen(part)); }
	assert.doesNotThrow(() => deepFreeze(message), 'checked again');
});

test('nothing made outside the check counts as trusted, not even from a trusted message', () => {
	const { payload } = checked();
	const outside = {
		'as text and back': JSON.parse(JSON.stringify(payload)), 'a spread copy': { ...payload }, 'an assigned copy': Object.assign({}, payload), 'a clone': structuredClone(payload),
		'a list copy': [...payload.blocks], 'a slice': payload.blocks.slice(), 'a wrapper': new Proxy(payload, {}), 'a frozen wrapper': new Proxy(Object.freeze({ ...payload }), {}),
		'a child of it': Object.create(payload), 'a frozen child of it': Object.freeze(Object.create(payload)), 'an object holding it': { payload }, 'a frozen object holding it': Object.freeze({ payload }),
		'all its properties': Object.create(Object.getPrototypeOf(payload), Object.getOwnPropertyDescriptors(payload)), 'a lookalike': Object.freeze({ trusted: true, '#trusted': true, [Symbol.for('trusted')]: true }), 'an instance': new (class { trusted = true; })(),
	};
	for (const [what, value] of Object.entries(outside)) assert.equal(isTrustedFrozenData(value), false, what);
	for (const value of [null, undefined, 1, 'text', true, Symbol('x'), () => {}]) assert.equal(isTrustedFrozenData(value), false);
	assert.deepEqual(Reflect.ownKeys(payload), Object.keys(payload), 'the mark is not a property anyone can read or copy');
});

test('outside objects still get the full check before they are used or written to a log', () => {
	const { payload } = checked();
	let ran = 0;
	const trap = Object.freeze({ ...payload, get player() { ran += 1; return payload.player; } });
	assert.throws(() => adaptObservation(trap), TypeError);
	assert.throws(() => adaptObservation(new Proxy(payload, {})), TypeError);
	const written = sanitizeDiagnosticValue({ trap, wrapper: new Proxy(payload, { get() { ran += 1; return 'leak'; } }), note: Object.freeze({ password: 'hunter2', text: 'Authorization: Bearer abc.def' }) });
	assert.equal(ran, 0, 'nothing of theirs ran');
	assert.equal(Object.hasOwn(written.trap, 'player'), false);
	assert.equal(written.wrapper, DIAGNOSTIC_UNSAFE);
	assert.equal(written.note.password, DIAGNOSTIC_REDACTED);
	assert.equal(JSON.stringify(written).includes('abc.def'), false);
	// A trusted object skips the look for getters and wrappers, never the one for secrets.
	const own = deepFreeze({ password: 'hunter2', text: 'Authorization: Bearer abc.def' });
	assert.ok(isTrustedFrozenData(own));
	assert.equal(/hunter2|abc\.def/.test(JSON.stringify(sanitizeDiagnosticValue(own))), false);
});

test('a message adds the same few entries to the lasting collections whatever its size', () => {
	const added = (count) => {
		const text = JSON.stringify(seen(count)), { add } = WeakSet.prototype, { set } = WeakMap.prototype;
		let entries = 0;
		WeakSet.prototype.add = function (value) { entries += 1; return add.call(this, value); };
		WeakMap.prototype.set = function (key, value) { entries += 1; return set.call(this, key, value); };
		try { validateProtocolV2Envelope(JSON.parse(text)); } finally { WeakSet.prototype.add = add; WeakMap.prototype.set = set; }
		return entries;
	};
	assert.equal(added(100), added(5));
	assert.ok(added(100) < 10);
});
