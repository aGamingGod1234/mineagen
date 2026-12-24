import { performance } from 'node:perf_hooks';

// Taken when the file loads, so a test that replaces the timers or the clock later still waits in real time.
const sleep = globalThis.setTimeout;

/**
 * Waits until `condition` gives a true value, then returns it.
 *
 * Use this instead of a fixed sleep or a count of tries. The limit is only there so a broken test ends with a message:
 * a passing test never waits for it, so it is long enough for a busy machine with a slow disk. Raising or lowering it
 * per test is not needed.
 */
export async function waitUntil(condition, what = 'the expected state', limitMs = 20_000) {
	const started = performance.now();
	for (;;) {
		const result = await condition();
		if (result) return result;
		if (performance.now() - started > limitMs) throw new Error(`waited ${limitMs / 1_000} s without reaching ${what}`);
		await new Promise((resolve) => sleep(resolve, 5));
	}
}
