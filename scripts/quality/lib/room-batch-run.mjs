// The batch itself, over any pool of machines with this shape (boat-pool.mjs and windows-pool.mjs are real, tests use a fake):
//   create() -> vm (vm.id)        prepare(vm) -> layout { code, out, jobs, helper, javaHome, template, jars: {arm: path}, inputs,
//                                   and optionally wrapper [cmd...], portBase (default 28000), env {name: value} }
//   start(vm, job, { closed })    poll(vm, room, { signal }) -> 'done' | 'running' (throws when the machine does not answer)
//   alive(vm) -> boolean          fetch(vm, room, roomsDir, { signal }?) puts ROOM/ under roomsDir and returns its done.json
// The boat pool's poll is a long poll that returns as soon as the room ends (up to a minute), so pollMs, the pause
// between polls, defaults to 0; retryMs is the pause after a poll that failed, so a machine that does not answer is not
// asked again in a tight loop.
//   keepAlive(vm, { signal }?)    usage(vm) -> object         destroy(vm)
//   closesAt(vm) -> epoch ms|null  optional: from then on no room starts on vm, and a room still playing is stopped and
//                                  re-queued without spending one of its tries
//   release(vm) -> boolean, optional: gives a machine back to a warm pool (boat-warm.mjs) instead of deleting it;
//                                   false means the pool deleted it itself (the warm pool never does: it sets it aside).
// Rooms start on each machine as soon as it is ready, not once every machine is. A machine leaves the batch when its
// queue is empty, when it is lost or fails a room, and when the batch ends (also on an error or a signal). A pool with
// release() then decides: the warm pool keeps a machine that passes its cleaning check and sets aside, still running,
// one that does not. Without release() every machine is destroyed.
// When this computer's disk is full, a finished room stays on its machine and is copied again until there is space
// (diskFullWaitMs at most): the machine did nothing wrong, and playing the room again elsewhere would end the same way.
import { mkdir, readFile, readdir } from 'node:fs/promises';
import path from 'node:path';
import timers from 'node:timers/promises';
import { fileURLToPath } from 'node:url';
import { BARREN_AFTER, barrenWatch, diskFull, formatSummary, mergeArms, runQueue, topUp } from './room-batch-core.mjs';
import { slimRoom } from './room-worlds.mjs';
import { batchCost, billedShare, costText } from './batch-cost.mjs';
import { settleText, settleWatch } from './settle.mjs';

const sleep = (ms, signal) => timers.setTimeout(ms, undefined, { signal: signal ?? undefined });

function raceAbort(promise, signal) {
	if (!signal) return promise;
	if (signal.aborted) { promise.catch(() => {}); return Promise.reject(new Error('batch stopped')); }
	return new Promise((resolve, reject) => {
		const onAbort = () => reject(new Error('batch stopped'));
		signal.addEventListener('abort', onAbort, { once: true });
		promise.then(
			value => { signal.removeEventListener('abort', onAbort); resolve(value); },
			error => { signal.removeEventListener('abort', onAbort); reject(error); },
		);
	});
}

/**
 * The benchmark room definitions an exit-code room is judged with (its bar "none" or passWhen), by room name: the
 * ones benchmark.mjs saved in plan.json beside this batch folder, else the default room list.
 */
export async function roomMeta(out) {
	const read = file => readFile(file, 'utf8').then(JSON.parse).catch(() => null);
	const plan = await read(path.join(out, '..', 'plan.json'));
	const list = Array.isArray(plan?.roomDefinitions) ? plan.roomDefinitions : (await read(fileURLToPath(new URL('../benchmark-rooms.json', import.meta.url))))?.rooms ?? [];
	return Object.fromEntries(list.filter(room => room && typeof room.room === 'string').map(room => [room.room, room]));
}

export async function runBatch({ batch, rooms, arms, pool, vms, out, roomTimeoutMs = 40 * 60_000, pollMs = 0, retryMs = 15_000, lostAfterMs = 5 * 60_000,
	keepAliveMs = 15 * 60_000, prepareGraceMs = 120_000, diskFullWaitMs = 20 * 60_000, replacements = vms, log = console.log, rewrite = (value) => value, signal = null, valid = null, keepWorlds = false, serverMods = [], card = null, settle = false, barrenAfter = BARREN_AFTER }) {
	// Top-ups under a card would be read in the order they settled (room-batch.mjs refuses --valid with --card).
	if (card && valid) throw new Error('a batch under a test card makes no top-ups: --valid and --card do not go together');
	if (settle && (card || valid)) throw new Error('a batch under a test card or topped up to N valid runs does not settle rooms one by one');
	await mkdir(path.join(out, 'rooms'), { recursive: true });
	if ((await readdir(path.join(out, 'rooms'))).length) throw new Error(`${out} already holds rooms: use a fresh output folder`);
	const began = Date.now(), machines = [], layouts = new Map();
	let replaced = 0;
	// Machines a room was lost on in this batch: a replacement never leases one of them again, since the queue would not
	// give it the room it is replacing (a room is retried on a different machine).
	const lostOn = new Set();
	const bringUp = async () => {
		if (signal?.aborted) throw new Error('batch stopped');
		const leasedAt = Date.now();
		const vm = await pool.create({ signal, avoid: [...lostOn] });
		vm.leasedAt = leasedAt;
		machines.push(vm);
		log(`machine ${vm.id} created`);
		if (signal?.aborted) { await retire(vm, 'batch stopped'); throw new Error('batch stopped'); }
		const prep = Promise.resolve().then(() => pool.prepare(vm, { signal }));
		prep.catch(() => {});
		try { layouts.set(vm.id, await raceAbort(prep, signal)); }
		catch (error) {
			// A stop does not end the prepare still uploading into ~/batch; a machine going back to a pool waits for it
			// (2 min at most), so the next batch's cleaning never races this batch's upload.
			if (signal?.aborted && pool.release) {
				let timer, settled = false;
				await Promise.race([prep.catch(() => {}).then(() => { settled = true; }), new Promise(done => { timer = setTimeout(done, prepareGraceMs); })]);
				clearTimeout(timer);
				// Still uploading after that: the machine may not go back to a pool, where another batch would lease it.
				if (!settled) vm.unsafe = true;
			}
			await retire(vm, signal?.aborted ? 'batch stopped' : `prepare failed: ${error.message}`);
			throw error;
		}
		if (signal?.aborted) { await retire(vm, 'batch stopped'); throw new Error('batch stopped'); }
		vm.keptAliveAt = Date.now();
		log(`machine ${vm.id} ready`);
		return vm;
	};
	// Retiring is marked on the lease (the vm object), not the id: a warm pool can hand the same machine back to this
	// batch as a new lease after an earlier one was released, and that lease must be retired on its own.
	const retire = async (vm, why) => {
		if (vm.retired) return;
		vm.retired = true;
		vm.usage = await Promise.resolve().then(() => pool.usage(vm)).catch(error => ({ error: error.message }));
		vm.billed = billedShare(vm.usage, vm.leasedAt);
		if (pool.release && !vm.unsafe) {
			try {
				if (await pool.release(vm)) { vm.returned = true; log(`machine ${vm.id} returned to the pool (${why})`); }
				else { vm.destroyed = true; log(`machine ${vm.id} deleted by the pool (${why})`); }
				return;
			} catch (error) { log(`could not return ${vm.id} to the pool (${why}): ${error.message}`); }
		}
		await destroy(vm, why);
	};
	// Deleting is tracked apart from retiring: a delete that failed is tried again when the batch ends.
	const destroy = async (vm, why) => {
		if (vm.destroyed) return;
		try { await pool.destroy(vm); vm.destroyed = true; vm.destroyError = null; log(`machine ${vm.id} deleted (${why})`); }
		catch (error) { vm.destroyError = error.message; log(`could not delete ${vm.id} (${why}): ${error.message}`); }
	};
	let outcomes = [];
	// --valid N: an INVALID or lost copy is replayed (both arms together) until each arm has N valid runs, at most 2N.
	const meta = await roomMeta(out);
	const topUps = valid ? topUp({ rooms, arms: arms.map(arm => arm.name), valid, out, meta, code: batch.code }) : null;
	const settler = settle ? settleWatch({ rooms, arms: arms.map(arm => arm.name), out, meta, code: batch.code, log }) : null;
	// A batch whose first rooms gave some arm no valid run at all stops there (barrenAfter null: never). A card has its own stop.
	const barren = barrenAfter && !card ? barrenWatch({ rooms, arms: arms.map(arm => arm.name), out, after: barrenAfter, meta, code: batch.code, log }) : null;
	const over = () => Boolean(card?.watch.reached() || barren?.reached());
	// --card: card.watch (lib/room-card.mjs) judges the rooms in play order as they settle; once it stops, no room starts.
	const settled = new Map();
	const planned = () => [...rooms, ...(topUps?.added ?? [])];
	try {
		// Each machine joins the queue as soon as it is ready; a late one no longer holds the others' rooms back.
		const arrivals = Array.from({ length: vms }, () => bringUp().catch(error => { log(`a machine did not come up: ${error.message}`); return null; }));
		const fetchRoom = async (vm, name, closesAt) => {
			const dir = path.join(out, 'rooms'), giveUpAt = Date.now() + diskFullWaitMs;
			const remaining = () => Math.min(giveUpAt, closesAt() ?? Infinity) - Date.now();
			// A first copy can still come home during a stop. Only retries share the disk wait deadline.
			let failure;
			try { return await pool.fetch(vm, name, dir); }
			catch (error) { failure = error; }
			while (diskFull(failure) && !signal?.aborted && remaining() > 0) {
				log(`the disk here is full: room ${name} waits on ${vm.id} and is copied again (free some space)`);
				const wait = Math.min(retryMs, remaining());
				await sleep(wait, signal);
				const left = remaining();
				if (signal?.aborted || left <= 0 || wait < retryMs) break;

				// Interrupt slow renewals and transfers too. Await the copy's staging cleanup before retiring the machine.
				const deadline = new AbortController();
				const retry = signal ? AbortSignal.any([signal, deadline.signal]) : deadline.signal;
				let timer = setTimeout(() => deadline.abort(), left);
				try {
					if (Date.now() - vm.keptAliveAt > keepAliveMs) {
						try {
							await raceAbort(Promise.resolve(pool.keepAlive(vm, { signal: retry })), retry);
							vm.keptAliveAt = Date.now();
						} catch { /* A failed renewal alone does not lose the room. */ }
						// A pool can move its cutoff while it renews the machine.
						clearTimeout(timer);
						const timeForCopy = remaining();
						if (retry.aborted || timeForCopy <= 0) break;
						timer = setTimeout(() => deadline.abort(), timeForCopy);
					}
					if (retry.aborted || remaining() <= 0) break;
					// The pool checks before publishing. Once it succeeds, a stop during cleanup cannot lose the room.
					return await pool.fetch(vm, name, dir, { signal: retry });
				} catch (error) {
					if (retry.aborted) break;
					failure = error;
				} finally { clearTimeout(timer); }
			}
			throw failure;
		};
		const attempt = async (vm, room, tries) => {
			if (signal?.aborted) return { lost: true, reason: 'batch stopped' };
			// Read each time: a pool may move a machine's cutoff while a room plays.
			const closesAt = () => pool.closesAt?.(vm) ?? null;
			const closed = () => closesAt() !== null && Date.now() >= closesAt();
			if (closed()) { await retire(vm, 'past its cutoff'); return { lost: true, requeue: true, reason: 'its machine is past its cutoff' }; }
			barren?.started(room);
			const layout = layouts.get(vm.id);
			const job = { room: room.room, code: layout.code, outDir: path.posix.join(layout.out, room.room), javaHome: layout.javaHome, template: layout.template, serverMods: serverMods.map(file => rewrite(file, layout)), timeoutMs: roomTimeoutMs, wrapper: layout.wrapper ?? [],
				portBase: layout.portBase ?? 28000, env: layout.env ?? {},
				lines: room.lines.map(line => ({ arm: line.arm, jar: layout.jars[line.arm], env: Object.fromEntries(Object.entries(line.env).map(([key, value]) => [key, rewrite(value, layout)])), args: line.args.map(arg => rewrite(arg, layout)) })) };
			log(`room ${room.room} -> ${vm.id} (try ${tries})`);
			// A machine that cannot start a room leaves the batch now, not at its end (deleted, or checked and kept by a warm pool); the room is re-queued.
			// The pool checks the cutoff again just before it launches, after uploads that may outlast it.
			try { await pool.start(vm, job, { closed, signal }); }
			catch (error) {
				if (closed()) { await retire(vm, 'cutoff'); return { lost: true, requeue: true, reason: 'its machine reached its cutoff while the room started' }; }
				await retire(vm, 'start failed'); return { lost: true, reason: `start failed: ${error.message}` };
			}
			if (closed()) { await retire(vm, 'cutoff'); return { lost: true, requeue: true, reason: 'stopped at its machine\'s cutoff' }; }
			const deadline = Date.now() + roomTimeoutMs + 10 * 60_000;
			let silentSince = null;
			while (true) {
				if (signal?.aborted) return { lost: true, reason: 'batch stopped' };
				// A machine with a cutoff is checked at the cutoff itself, not up to one poll later.
				const wait = closesAt() === null ? pollMs : Math.max(0, Math.min(pollMs, closesAt() - Date.now()));
				if (wait) await sleep(wait);
				if (Date.now() - vm.keptAliveAt > keepAliveMs) { await Promise.resolve().then(() => pool.keepAlive(vm)).then(() => { vm.keptAliveAt = Date.now(); }, () => {}); }
				let state;
				try { state = await pool.poll(vm, room.room, { signal }); silentSince = null; }
				catch (error) {
					if (signal?.aborted) return { lost: true, reason: 'batch stopped' };
					if (closed()) { await retire(vm, 'cutoff'); return { lost: true, requeue: true, reason: 'stopped at its machine\'s cutoff' }; }
					silentSince ??= Date.now();
					// Only boat saying the machine is gone skips the grace period; a failed lookup is unknown.
					const alive = await Promise.resolve().then(() => pool.alive(vm)).catch(() => null);
					if (alive === false || Date.now() - silentSince > lostAfterMs) { await retire(vm, 'lost'); return { lost: true, reason: alive !== false ? `no answer for ${Math.round(lostAfterMs / 60_000)} min` : 'machine gone' }; }
					await sleep(retryMs);
					continue;
				}
				if (state === 'done') break;
				if (closed()) { await retire(vm, 'cutoff'); return { lost: true, requeue: true, reason: 'stopped at its machine\'s cutoff' }; }
				if (Date.now() > deadline) { await retire(vm, 'room never finished'); return { lost: true, reason: 'room never wrote done.json' }; }
			}
			try {
				const done = await fetchRoom(vm, room.room, closesAt);
				// The machine could not set up the room's server template (lib/room-batch-remote.mjs): nothing played, and the
				// next room would fail the same way there, so the machine leaves and the room is tried on another one.
				if (done?.error) { log(`room ${room.room} could not start on ${vm.id}: ${done.error}`); await retire(vm, 'server template'); return { lost: true, reason: done.error }; }
				log(`room ${room.room} done on ${vm.id} in ${done.seconds}s`);
				// A passing arm's world region files go as soon as the room is home (lib/room-worlds.mjs); what each arm
				// kept or dropped is recorded with its outcome in batch.json.
				const worlds = await slimRoom({ roomDir: path.join(out, 'rooms', room.room), done, lines: room.lines, keepWorlds });
				const arms = Object.fromEntries(Object.entries(done.arms ?? {}).map(([arm, value]) => [arm, worlds[arm] ? { ...value, worlds: worlds[arm] } : value]));
				return { lost: false, arms, seconds: done.seconds, machine: done.machine };
			} catch (error) { await retire(vm, 'copy failed'); return { lost: true, reason: `copy failed: ${error.message}` }; }
		};
		const replace = async (lostVm, outcome) => {
			// A stopped batch, or one whose card reached its verdict, plays nothing more: no machine comes up for it.
			if (signal?.aborted || over()) return null;
			lostOn.add(lostVm.id);
			// A cutoff is planned, not a fault: its room always asks for a machine elsewhere (the pool refuses when none is
			// open), and spends none of the replacement budget.
			if (!outcome?.requeue) { if (replaced >= replacements) return null; replaced++; }
			log(`bringing up a machine in place of ${lostVm.id}`);
			return bringUp();
		};
		outcomes = await runQueue({ rooms, workers: [], arrivals, attempt, replace, release: vm => retire(vm, 'no rooms left'), log,
			// A stopped batch plays nothing more, so it makes no top-ups either.
			more: topUps || card || settler || barren ? async (room, outcome) => {
				// A copy that came home during the stop is played, so the early-stop rule reads it too.
				if (settler && !(signal?.aborted && outcome.lost)) await settler.update(room, outcome);
				if (signal?.aborted) return [];
				await barren?.update(room, outcome);
				settled.set(room.room, outcome);
				if (card) await card.watch.update(planned(), settled);
				if (!topUps || over()) return [];
				const extra = await topUps.more(room, outcome);
				for (const copy of extra) log(`top-up ${copy.room}: ${copy.topUpOf} is short of ${valid} valid runs`);
				return extra;
			} : null,
			skip: settler?.done ?? null,
			maxTopUps: topUps || card || settler || barren ? () => (signal?.aborted || over() || !topUps ? 0 : topUps.maxPotentialMore()) : null,
			stop: card || barren ? Object.assign(over, { reason: () => (barren?.reached() ? barren.reason() : 'the test card reached its verdict') }) : null });
		if (!layouts.size && !signal?.aborted) throw new Error('no machine came up');
		// A stopped batch leaves its unfinished rooms lost for that reason, not for want of a machine. Under a card, a copy
		// the reading already settled lost (both tries failed before the stop) keeps its own reason: it stays one unknown pair.
		if (signal?.aborted) outcomes = outcomes.map(outcome => outcome?.lost && !(card && settled.has(outcome.room)) ? { ...outcome, reason: 'batch stopped' } : outcome);
	} finally {
		await Promise.all(machines.map(vm => retire(vm, 'batch over')));
		await Promise.all(machines.filter(vm => !vm.destroyed && !vm.returned).map(vm => destroy(vm, 'retry at batch end')));
	}
	const wallSeconds = Math.round((Date.now() - began) / 1000);
	const armNames = arms.map(arm => arm.name);
	// Rooms a card's verdict left unplayed are no runs at all: they stay out of the merge and the summary.
	const all = planned();
	const played = all.filter((room, i) => !outcomes[i]?.skipped);
	const playedOutcomes = outcomes.filter(outcome => !outcome?.skipped);
	const merged = await mergeArms({ out, rooms: played, arms: armNames, outcomes: playedOutcomes, meta, code: batch.code });
	let text = formatSummary({ batch, merged, arms: armNames, wallSeconds, vms: machines.length, rooms: played });
	const short = topUps?.report().filter(group => group.short.length) ?? [];
	const named = groups => groups.map(group => `${group.group} (${Object.entries(group.valid).map(([arm, n]) => `${arm} ${n}`).join(', ')})`).join('; ');
	const capped = short.filter(group => group.planned + group.perCopy > 2 * valid), early = short.filter(group => !capped.includes(group));
	if (topUps) text += `\n--valid ${valid}: ${topUps.added.length} top-up copies; ${short.length ? [capped.length ? `short at the ${2 * valid}-run cap: ${named(capped)}` : null,
		early.length ? `short with copies left (batch stopped or out of machines): ${named(early)}` : null].filter(Boolean).join('; ') : 'every group reached it'}`;
	const settledRooms = settler?.report(outcomes) ?? null;
	if (settledRooms) text += `\n${settleText(settledRooms)}`;
	const mods = serverModsLine(outcomes);
	if (mods) text += `\n${mods}`;
	const killed = memoryKillsLine(outcomes);
	if (killed) text += `\n${killed}`;
	const cost = batchCost({ machines, outcomes, merged });
	if (cost) text += `\n${costText(cost)}`;
	if (barren?.reached()) text += `\nSTOPPED, NO ANSWER: ${barren.reason()}. Find out why before playing on (${outcomes.filter(outcome => outcome?.skipped).length} rooms not played; --play-all plays every room)`;
	let verdict = null;
	if (card) {
		// The last room's update may still be reading; the verdict waits for it. Copies the queue left lost at its end
		// (no machine left to retry them) never passed through more(): they settle here, as unknown pairs. A copy a user's
		// stop cut short ('batch stopped') stays unsettled and ends the reading, as in `verdict.mjs judge`: which copies
		// were still playing at the stop never chooses a verdict. Copies that came home after the stop settle as played.
		for (const outcome of outcomes) if (outcome?.room && !outcome.skipped && !settled.has(outcome.room) && !(outcome.lost && outcome.reason === 'batch stopped')) settled.set(outcome.room, outcome);
		await card.watch.update(all, settled);
		verdict = card.watch.report({ skipped: outcomes.filter(outcome => outcome?.skipped).length, userStopped: Boolean(signal?.aborted) });
		text += `\n${card.line(verdict)}`;
	}
	return { outcomes, verdict, settled: settledRooms, barren: barren?.report() ?? null, topUps: topUps?.report() ?? null, cost, merged, wallSeconds, text, machines: machines.map(vm => ({ id: vm.id, reused: !!vm.reused, returned: !!vm.returned, destroyed: !!vm.destroyed, destroyError: vm.destroyError ?? null, usage: vm.usage ?? null, billed: vm.billed ?? null })) };
}

/** The rooms during which the system killed a program for lack of memory: such a room may have lost its server. */
export function memoryKillsLine(outcomes) {
	const rooms = (outcomes ?? []).filter(outcome => outcome?.machine?.memoryKills > 0);
	return rooms.length ? `out of memory: the system killed ${rooms.reduce((sum, outcome) => sum + outcome.machine.memoryKills, 0)} programs, during ${rooms.map(outcome => outcome.room).join(', ')}` : null;
}

/** Per added server mod (Lithium), in how many arms' server logs it was listed; arms short of it are named. */
export function serverModsLine(outcomes) {
	const counts = new Map();
	for (const outcome of outcomes ?? []) for (const [arm, value] of Object.entries(outcome?.arms ?? {})) {
		if (!value?.serverMods) continue;
		for (const [id, listed] of Object.entries(value.serverMods.listed ?? {})) {
			const entry = counts.get(id) ?? { arms: 0, listed: 0, short: [] };
			entry.arms++;
			if (listed > 0 && listed >= value.serverMods.logs) entry.listed++;
			else entry.short.push(`${outcome.room ?? '?'}/${arm}`);
			counts.set(id, entry);
		}
	}
	if (!counts.size) return null;
	return `server mods: ${[...counts].map(([id, entry]) => `${id} listed in every server log of ${entry.listed} of ${entry.arms} arms${entry.short.length ? ` (not in ${entry.short.slice(0, 5).join(', ')}${entry.short.length > 5 ? ', ...' : ''})` : ''}`).join('; ')}`;
}
