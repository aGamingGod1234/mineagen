export const CONTROL_PROTOCOLS = new Set(['arena_script', 'native_tools', 'goal_spec']);

export function validateControlProtocol(value) {
	if (!CONTROL_PROTOCOLS.has(value)) throw new TypeError("controlProtocol must be 'arena_script', 'native_tools', or 'goal_spec'");
	return value;
}

export async function resolveSteerInput(input) {
	const resolved = typeof input === 'function' ? await input() : input;
	if (typeof resolved !== 'string' || resolved.trim().length === 0) throw new TypeError('native steer builder must return nonblank text');
	return resolved;
}

export function nativeToken(value) { return Number.isSafeInteger(value) && value >= 0 ? value : null; }

export function createSilenceDeadline(timeoutMs, schedule, cancelSchedule, createError, { refCounted = false } = {}) {
	let handle = null, generation = 0, disposed = false, paused = 0, rejectDeadline;
	const promise = new Promise((_, reject) => { rejectDeadline = reject; });
	if (refCounted) void promise.catch(() => {});
	const clear = () => { generation += 1; if (handle !== null) cancelSchedule(handle); handle = null; };
	const restart = () => {
		if (disposed) return;
		clear();
		if (paused > 0) return;
		const expected = generation;
		handle = schedule(() => {
			if (disposed || generation !== expected) return;
			handle = null;
			rejectDeadline(createError());
		}, timeoutMs);
	};
	return {
		promise,
		restart,
		pause() { paused = refCounted ? paused + 1 : 1; clear(); },
		resume() { paused = refCounted ? Math.max(0, paused - 1) : 0; restart(); },
		dispose() { if (disposed) return; disposed = true; clear(); },
	};
}

export function withDeadline(promise, timeoutMs, schedule, cancelSchedule, createError) {
	let handle;
	const timeout = new Promise((_, reject) => {
		handle = schedule(() => reject(createError()), timeoutMs);
		handle?.unref?.();
	});
	return Promise.race([promise, timeout]).finally(() => cancelSchedule(handle));
}
