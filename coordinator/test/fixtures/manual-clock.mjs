/** Lets every callback that is already due run. */
export const flush = async () => { for (let i = 0; i < 20; i++) await new Promise((resolve) => setImmediate(resolve)); };

/** A clock that moves only when the test advances it, so how fast the machine is decides nothing. */
export function manualClock() {
	let now = 0, ids = 0;
	const timers = new Map();
	const clock = {
		now: () => now,
		setTimeout: (callback, ms, ...args) => { const handle = { id: ++ids, at: now + Math.max(0, ms || 0), callback, args, unref() { return handle; }, ref() { return handle; } }; timers.set(handle.id, handle); return handle; },
		clearTimeout: handle => { if (handle != null) timers.delete(handle.id); },
		sleep: ms => new Promise(resolve => clock.setTimeout(resolve, ms)),
		async advance(ms) {
			const until = now + ms;
			for (;;) {
				const due = [...timers.values()].filter(timer => timer.at <= until).sort((a, b) => a.at - b.at || a.id - b.id)[0];
				if (!due) break;
				timers.delete(due.id); now = due.at; due.callback(...due.args); await flush();
			}
			now = until; await flush();
		},
	};
	return clock;
}
