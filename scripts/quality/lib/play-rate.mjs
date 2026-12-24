// The game speed a practice room plays at when its line does not say. A fixture on this list played the same game at 60
// ticks per second as at 20 (the A/B under "Which fixtures run at 60 TPS" in the README), so room-batch.mjs plays its
// rooms at 60: before this, rooms whose author left the rate out ran at 20 and took about twice the machine time.
// FIXTURE_TICK_RATE in the line always wins; FIXTURE_TICK_RATE=20 keeps a room at normal speed. The A/B covered 96 rooms,
// so a new spot of a listed fixture is taken to behave like the ones it played.
import path from 'node:path';

export const PLAY_RATE = '60';

/** test-NAME-live.mjs fixtures shown to play the same game at 60. A fixture that calls unshownTickRate never belongs here. */
export const SAME_GAME_AT_60 = new Set(['bed', 'bed-spawn', 'bow-crystal', 'build', 'caged-crystal', 'controller-contracts', 'cornered', 'crowd', 'defend', 'dig', 'drawn-bow',
	'end-breath', 'enderman', 'end-survive', 'end-void', 'find', 'find-spot', 'fire', 'gather', 'gold-route', 'knockback-edge', 'nether-fight', 'nether-gather', 'portal-walkin',
	'random-places', 'ranged-blaze', 'reflex-failspots', 'route-recovery', 'savepoints', 'shelter', 'shelter-forest', 'shelter-ranged', 'shelter-terrain', 'travel-resume', 'warped-pearl', 'water']);

/** Build spots that missed the A/B's bar at 60. */
export const BUILD_AT_20 = new Set(['cast-obi-3', 'lava-gate-5', 'lava-gate-8']);

/** The rate a room line plays at by default: '60', or null to leave it as it is (20 ticks per second). */
export function defaultPlayRate({ args }) {
	const script = args.map(arg => /^test-(.+)-live\.mjs$/.exec(path.basename(arg))?.[1]).find(Boolean);
	return SAME_GAME_AT_60.has(script) ? PLAY_RATE : null;
}

/**
 * Sets FIXTURE_TICK_RATE on every room whose lines leave it out. A room keeps its lines as they are when any arm names a
 * rate or any arm cannot play at 60. Returns { sped, uneven }: the rooms it sped up, and the rooms whose own lines name
 * different speeds for their arms (an arm that names none plays at 20), which the batch warns about.
 */
export function applyPlayRate(rooms) {
	const sped = [], uneven = [];
	for (const room of rooms) {
		if (room.lines.some(line => line.env.FIXTURE_TICK_RATE !== undefined)) {
			if (new Set(room.lines.map(line => line.env.FIXTURE_TICK_RATE ?? '20')).size > 1) uneven.push(room.room);
			continue;
		}
		if (room.lines.some(line => !defaultPlayRate(line) || slowBuild(line))) continue;
		for (const line of room.lines) line.env.FIXTURE_TICK_RATE = defaultPlayRate(line);
		sped.push(room.room);
	}
	return { sped, uneven };
}

/** A build line that names a spot kept at 20, or names none (it plays every spot of its file). */
function slowBuild({ env, args }) {
	if (!args.some(arg => path.basename(arg) === 'test-build-live.mjs')) return false;
	const spots = (env.BUILD_ONLY ?? '').split(',').map(spot => spot.trim()).filter(Boolean);
	return !spots.length || spots.some(spot => BUILD_AT_20.has(spot));
}
