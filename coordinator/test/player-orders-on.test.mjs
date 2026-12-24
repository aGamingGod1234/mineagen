import assert from 'node:assert/strict';
import test from 'node:test';

// The tool list is built once, at import: the switch has to be on before it.
process.env.MINEAGEN_PLAYERS_FOLLOW_GIVE = 'on';
const { normalizeMinecraftToolCall } = await import('../src/native-minecraft-tools.mjs');
const { validateAction } = await import('../src/schema.mjs');
const step = (verb, target, more = {}) => normalizeMinecraftToolCall('do_step', { verb, target, why: 'asked', ...more });

test('follow and give become background body actions with their defaults', () => {
	const follow = step('follow', { player: ' Steve ' });
	assert.deepEqual([follow.kind, follow.actionType, follow.arguments], ['start_action', 'follow_entity', { targetSelector: 'Steve', distance: 3, timeoutMs: 600_000 }]);
	const give = step('give', { player: 'Steve', item: 'Iron Ingot', count: 3 });
	assert.deepEqual([give.kind, give.actionType, give.arguments], ['start_action', 'give_item', { targetSelector: 'Steve', itemId: 'minecraft:iron_ingot', count: 3, timeoutMs: 300_000 }]);
	assert.equal(step('give', { player: 'Steve', item: 'bread' }).arguments.count, undefined, 'no count means all of it');
	assert.equal(step('give', { player: 'Steve', item: 'bread' }, { after: 'act-1' }).after, 'act-1');
});

test('a follow or give that names the wrong things is refused with the right ones', () => {
	const refused = (verb, target, pattern) => assert.throws(() => step(verb, target), (error) => error.code === 'INVALID_MINECRAFT_TOOL_ARGUMENTS' && pattern.test(error.message));
	refused('follow', {}, /needs player/);
	refused('follow', { player: 'Steve', item: 'bread' }, /takes player, distance, timeoutMs; not item/);
	refused('give', { player: 'Steve' }, /needs item/);
	refused('give', { player: 'Steve', item: 'bread', slot: 3 }, /not slot/);
	refused('give', { player: 'Steve', item: 'bread', count: 0 }, /count/);
	refused('follow', { player: 'Steve', distance: 100 }, /distance/);
	assert.throws(() => validateAction({ type: 'give_item', targetSelector: 'Steve', itemId: 'minecraft:bread', count: 2.5, timeoutMs: 1000 }), /count/);
});
