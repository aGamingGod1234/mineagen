// Per-game counters for stage-score.mjs (game.counters): model calls our code refused or replaced, minutes of body work
// the model never asked for, and an oddness card per game hour (leaving a lit portal, rebuilding instead of fetching,
// building through the surface, idle waiting on the model, the same failed call repeated, drops left behind).
// The scorer feeds rows from its existing passes; finish() reads only compact rows. An item the records cannot support
// is null, and `unmeasured` names the record it needs: never 0.
const finite = Number.isFinite;
const round1 = (n) => Math.round(n * 10) / 10;
const minutes = (ms) => round1(ms / 60_000);
const OVER = 'minecraft:overworld', NETHER = 'minecraft:the_nether';

// A walk this far from the nearest lit portal, held this long, is a departure (two chunks; a chase comes back in a minute).
export const PORTAL_LEAVE_BLOCKS = 32;
export const PORTAL_LEAVE_MS = 60_000;
// A body this close to where it died has reached its dropped pile.
export const PILE_REACH_BLOCKS = 16;
// A repeat of a failed call counts this long after the failure was shown.
export const REPEAT_WINDOW_MS = 600_000;
// A drop not picked up this long after the kill was left behind.
export const PICKUP_MS = 60_000;
export const SURFACE_Y = 60;

const GATES = { descent: 'Stock food first on the surface', netherKit: 'Nether kit first', portalStock: 'Stock first at the portal' };
const KIT = /^minecraft:((iron|diamond|netherite)_(pickaxe|helmet|chestplate|leggings|boots)|shield|flint_and_steel|(water_|lava_)?bucket)$/;
const family = (id) => /bucket$/.test(id) ? 'minecraft:bucket' : id;
const meat = (name) => [`minecraft:${name}`, `minecraft:cooked_${name}`];
const DROPS = { 'minecraft:blaze': { kind: 'progression', items: ['minecraft:blaze_rod'] }, 'minecraft:enderman': { kind: 'progression', items: ['minecraft:ender_pearl'] },
	'minecraft:cow': { kind: 'food', items: meat('beef') }, 'minecraft:mooshroom': { kind: 'food', items: meat('beef') }, 'minecraft:pig': { kind: 'food', items: meat('porkchop') },
	'minecraft:sheep': { kind: 'food', items: meat('mutton') }, 'minecraft:chicken': { kind: 'food', items: meat('chicken') }, 'minecraft:rabbit': { kind: 'food', items: meat('rabbit') } };
const WATCHED = new Set(Object.values(DROPS).flatMap((d) => d.items));
const TRAVEL = /covered (-?\d+) blocks toward it in (\d+) s \((\d+) blocks\/min, (\d+) walked\); (\d+) legs, bridged (\d+), pillared (\d+), tunnelled (\d+)/;
const TRAVEL_AT = /; at (-?[\d.]+),(-?[\d.]+),(-?[\d.]+);/;
const STILL = /"stoodStillMs":(\d+)/;
const FAILED = new Set(['FAILED', 'TIMED_OUT']);
const KEY_OMIT = new Set(['why', 'after', 'background', 'goalRevision', 'actionId']);
// Tools that only read: their success does not change the situation a failed call met.
const READ_ONLY = new Set(['inspect', 'survey', 'capabilities', 'observe']);

/** Top-level item ids and counts in an inventory or equipment NBT list (nested container contents left out). */
export function heldItems(text, into = new Map()) {
	if (typeof text !== 'string') return into;
	let quoted = false, escaped = false;
	const stack = [];
	for (const c of text) {
		if (!quoted && c === '{') { const parent = stack.at(-1); stack.push({ direct: '', nested: Boolean(parent?.nested) || /\bcomponents:\s*$/.test(parent?.direct ?? '') }); continue; }
		if (!quoted && c === '}') {
			const entry = stack.pop();
			if (!entry) continue;
			const id = entry.direct.match(/\bid:\s*"([^"]+)"/)?.[1];
			if (!entry.nested && stack.length === 0 && id) into.set(id, (into.get(id) ?? 0) + Number(entry.direct.match(/\bcount:\s*(\d+)/)?.[1] ?? 1));
			if (stack.length) stack.at(-1).direct += '{}';
			continue;
		}
		if (stack.length) stack.at(-1).direct += c;
		if (escaped) escaped = false;
		else if (quoted && c === '\\') escaped = true;
		else if (c === '"') quoted = !quoted;
	}
	return into;
}

/** The JSON value at the start of a text (a tool result string can carry newer events after it), or null. */
export function jsonPrefix(text) {
	if (typeof text !== 'string') return text && typeof text === 'object' ? text : null;
	const s = text.trimStart();
	if (s[0] !== '{' && s[0] !== '[') return null;
	let depth = 0, quoted = false, escaped = false;
	for (let i = 0; i < s.length; i++) {
		const c = s[i];
		if (escaped) { escaped = false; continue; }
		if (quoted) { if (c === '\\') escaped = true; else if (c === '"') quoted = false; continue; }
		if (c === '"') quoted = true;
		else if (c === '{' || c === '[') depth++;
		else if ((c === '}' || c === ']') && --depth === 0) { try { return JSON.parse(s.slice(0, i + 1)); } catch { return null; } }
	}
	return null;
}

const dataOf = (result) => result?.format === 'minecraft-facts-v1' && result.data && typeof result.data === 'object' ? result.data : result;
const canonical = (value) => Array.isArray(value) ? `[${value.map(canonical).join(',')}]`
	: value && typeof value === 'object' ? `{${Object.keys(value).sort().map((k) => `${JSON.stringify(k)}:${canonical(value[k])}`).join(',')}}` : JSON.stringify(value);
const parseArgs = (args) => { if (typeof args !== 'string') return args; try { return JSON.parse(args); } catch { return args; } };
const callKey = (name, args) => {
	const a = parseArgs(args);
	const kept = a && typeof a === 'object' && !Array.isArray(a) ? Object.fromEntries(Object.entries(a).filter(([k]) => !KEY_OMIT.has(k))) : a;
	return `${name} ${canonical(kept ?? null)}`;
};
const dist = (a, b) => Math.hypot(a.x - b.x, a.y - b.y, a.z - b.z);

/** What a tool result says, reduced to the fields the counters read. */
function readResult(row) {
	const text = typeof row.result === 'string' ? row.result : JSON.stringify(row.result ?? null);
	const top = jsonPrefix(row.result) ?? {}, d = dataOf(top) ?? {};
	const note = typeof top.stockedFirst === 'string' ? top.stockedFirst : typeof d.stockedFirst === 'string' ? d.stockedFirst : null;
	const obtain = Array.isArray(d.steps) || ('held' in d && 'asked' in d);
	return { time: row.time, success: row.success, state: d.state ?? top.state ?? null, reasonCode: d.reasonCode ?? top.reasonCode ?? null, actionId: d.actionId ?? top.actionId ?? null,
		note, obtain, kit: obtain && Array.isArray(d.kit) && d.kit.length > 0,
		tripSkipped: obtain && Array.isArray(d.kit) && d.kit.some((step) => typeof step === 'string' && step.startsWith('iron trip skipped')), seconds: finite(d.seconds) ? d.seconds : null,
		find: (d.find && typeof d.find === 'object') || String(d.reasonCode ?? '').startsWith('FIND_'), restFirst: text.includes('so rest ran first') };
}

/** The counters collector. Feed it rows, then call finish() once. */
export function gameCounters() {
	const calls = new Map(), results = new Map(), actionEnds = new Map(), travels = new Map(), still = new Map();
	const samples = [], spots = [], kills = [];
	let logRows = 0, logFrom = null, logTo = null, travelClause = false, killRowsMeasured = false, dangerRows = 0, observations = 0;
	return {
		/** One row of the play agent's decision log (any file, rotated ones included, any order). */
		decisionRow(row) {
			if (!row || !finite(row.time)) return;
			logRows++;
			logFrom = logFrom === null ? row.time : Math.min(logFrom, row.time); logTo = logTo === null ? row.time : Math.max(logTo, row.time);
			if (row.type === 'decision') {
				for (const call of Array.isArray(row.toolCalls) ? row.toolCalls : []) {
					if (!call?.callId || calls.has(call.callId)) continue;
					calls.set(call.callId, { at: finite(call.at) ? call.at : row.time, name: call.name, key: callKey(call.name, call.arguments), revision: row.goalRevision ?? null });
				}
				for (const input of Array.isArray(row.inputs) ? row.inputs : []) {
					if (input?.kind !== 'tool_result' || !input.callId) continue;
					const m = STILL.exec(typeof input.text === 'string' ? input.text : '');
					if (m) still.set(input.callId, Number(m[1]));
				}
			} else if (row.type === 'tool_result' && row.callId && !results.has(row.callId)) results.set(row.callId, readResult(row));
			else if (row.type === 'action_result') {
				const r = row.result ?? {}, actionId = r.actionId ?? row.actionId;
				if (row.callId && actionId && !actionEnds.has(`${row.callId} ${actionId}`)) actionEnds.set(`${row.callId} ${actionId}`, { time: row.time, state: r.state ?? null, reasonCode: r.reasonCode ?? null });
				if (r.actionType === 'travel_to' && actionId && !travels.has(actionId) && typeof r.message === 'string') {
					if (/covered -?\d+ blocks toward it/.test(r.message)) travelClause = true;
					const m = TRAVEL.exec(r.message), at = TRAVEL_AT.exec(r.message);
					travels.set(actionId, m && at ? { time: row.time, seconds: Number(m[2]), bridged: Number(m[6]), pillared: Number(m[7]), tunnelled: Number(m[8]), y: Number(at[2]) } : null);
				}
			}
		},
		/** A quality sample after the scorer's own filters. */
		sample(s) {
			if (!finite(s?.at)) return;
			const items = heldItems(s.equipmentNbt, heldItems(s.inventoryNbt));
			const kit = [...items.keys()].filter((id) => KIT.test(id));
			const watched = Object.fromEntries([...items].filter(([id]) => WATCHED.has(id)));
			const p = s.position;
			samples.push({ at: s.at, alive: s.health > 0, deathCounter: s.deathCounter ?? null, dimension: s.dimension ?? null, pos: finite(p?.x) && finite(p?.y) && finite(p?.z) ? { x: p.x, y: p.y, z: p.z } : null, kit, watched });
		},
		/** An in-window observation payload: a lit portal spot is the centre of its nether_portal blocks in the Overworld. */
		observation(at, payload) {
			if (!finite(at)) return;
			observations++;
			if ((payload?.dimension ?? payload?.world?.dimension) !== OVER || !Array.isArray(payload?.blocks)) return;
			const portal = payload.blocks.filter((b) => b?.blockId === 'minecraft:nether_portal' && finite(b.x) && finite(b.y) && finite(b.z));
			if (!portal.length) return;
			const centre = { x: portal.reduce((n, b) => n + b.x, 0) / portal.length, y: portal.reduce((n, b) => n + b.y, 0) / portal.length, z: portal.reduce((n, b) => n + b.z, 0) / portal.length };
			const same = spots.find((spot) => dist(spot, centre) <= 8);
			if (same) { if (at < same.at) same.at = at; } else spots.push({ ...centre, at });
		},
		/** A Watcher danger row (kill rows are kills the body made). */
		danger(row) {
			if (!row) return;
			dangerRows++;
			if ((row.schema ?? 0) >= 2) killRowsMeasured = true;
			if (row.type === 'kill' && finite(row.atMs) && typeof row.entityType === 'string') kills.push({ at: row.atMs, type: row.entityType, drops: (row.dropsSeen ?? 0) + (row.dropsUnseen ?? 0) });
		},
		/**
		 * startedAt: the goal start; endAt: the end of the scored window (or the last observation); inWindow(at); deaths: the
		 * game facts' described deaths (time, dimension, position).
		 */
		finish({ startedAt, endAt, inWindow = () => true, deaths = [] }) {
			const unmeasured = {};
			const playedMin = finite(startedAt) && finite(endAt) && endAt > startedAt ? minutes(endAt - startedAt) : null;
			const inSamples = samples.filter((s) => inWindow(s.at)).sort((a, b) => a.at - b.at);
			const rate = (value, mins) => finite(value) && finite(mins) && mins > 0 ? round1(value * 60 / mins) : null;

			// Decision-log items: per hour over the minutes the log covers in the window.
			const windowCalls = [...calls.entries()].filter(([, c]) => inWindow(c.at)).sort(([, a], [, b]) => a.at - b.at);
			const inLog = [...results.values()].map((r) => r.time).concat(windowCalls.map(([, c]) => c.at)).filter((t) => inWindow(t));
			const logMin = inLog.length ? minutes(Math.max(...inLog) - Math.min(...inLog)) : null;
			const log = logRows && windowCalls.length ? { fromMinute: finite(startedAt) ? minutes(Math.min(...inLog) - startedAt) : null, toMinute: finite(startedAt) ? minutes(Math.max(...inLog) - startedAt) : null, minutes: logMin } : null;
			let refused = null, unasked = null, idle = null, repeats = null;
			if (!log) for (const key of ['refused', 'unasked', 'idleStoodStill', 'repeatedFailedCalls']) unmeasured[key] = 'decision log (decision-*.jsonl of the play agent) with model calls in the window';
			else {
				const gate = { replaced: 0, refused: 0, byGate: { descent: 0, netherKit: 0, portalStock: 0, other: 0 }, minutes: 0 };
				const night = { obtainCalls: 0, obtainMinutes: 0, findCalls: 0, findMinutes: 0 };
				const kit = { calls: 0, minutes: 0 }, kitInGates = { calls: 0, minutes: 0 };
				let restFirst = 0, wording = 0, tripSkipped = 0;
				for (const [callId, call] of windowCalls) {
					const r = results.get(callId);
					if (!r) continue;
					const dur = Math.max(0, (r.time - call.at) / 60_000);
					if (r.note) {
						if (r.reasonCode === 'NETHER_KIT_REQUIRED') gate.refused++; else gate.replaced++;
						gate.byGate[Object.entries(GATES).find(([, text]) => r.note.includes(text))?.[0] ?? 'other']++;
						gate.minutes += dur;
					}
					if (r.restFirst) restFirst++;
					if (r.tripSkipped) tripSkipped++;
					if (r.reasonCode === 'INVALID_MINECRAFT_TOOL_ARGUMENTS') wording++;
					if (r.obtain && r.reasonCode === 'NIGHT') { night.obtainCalls++; night.obtainMinutes += dur; }
					if (r.find && r.reasonCode === 'FIND_NIGHT') { night.findCalls++; night.findMinutes += dur; }
					if (r.kit) {
						const extra = r.seconds === null ? 0 : Math.max(0, dur - r.seconds / 60);
						kit.calls++; kit.minutes += extra;
						if (r.note) { kitInGates.calls++; kitInGates.minutes += extra; }
					}
				}
				for (const o of [gate, night, kit, kitInGates]) for (const k of Object.keys(o)) if (/inutes$/.test(k)) o[k] = round1(o[k]);
				refused = { modelCalls: windowCalls.length, stockGates: gate, restFirst: { calls: restFirst }, nightStops: night,
					wordingRefusals: { calls: wording, share: windowCalls.length ? Math.round(wording / windowCalls.length * 1000) / 1000 : null },
					perHour: { replacedOrRefused: rate(gate.replaced + gate.refused + restFirst, logMin), nightStops: rate(night.obtainCalls + night.findCalls, logMin), wordingRefusals: rate(wording, logMin) },
					basis: 'model calls (decision toolCalls, one per callId) whose tool result has stockedFirst (stock gates; NETHER_KIT_REQUIRED is a refusal), says "so rest ran first", ends an obtain with NIGHT or a find with FIND_NIGHT (cut short, not replaced), or is INVALID_MINECRAFT_TOOL_ARGUMENTS (wording)' };
				const total = round1(gate.minutes + kit.minutes - kitInGates.minutes);
				// kit.tripOverrule: habits the model overruled, per game (an obtain with ironTrip:false whose trip was due).
				unasked = { kitHabit: kit, gateErrands: { calls: gate.replaced + gate.refused, minutes: gate.minutes }, kitInsideGates: kitInGates, totalMinutes: total,
					overrules: { ironTripSkipped: tripSkipped },
					perHour: { minutes: rate(total, logMin) },
					basis: 'kit habit: obtain results with a kit list, call time minus the result\'s own seconds; gate errands: the whole time of stock-gate calls; total counts kit time inside a gate call once' };
				// Idle: the body stood still before each model call, one value per call.
				const idleCalls = windowCalls.filter(([id]) => still.has(id)).map(([id]) => still.get(id));
				const idleMs = idleCalls.reduce((n, v) => n + v, 0), longMs = idleCalls.filter((v) => v >= 10_000).reduce((n, v) => n + v, 0);
				idle = { calls: idleCalls.length, minutes: minutes(idleMs), stopsOver10s: idleCalls.filter((v) => v >= 10_000).length, minutesOver10s: minutes(longMs),
					perHour: { minutes: rate(minutes(idleMs), logMin) }, basis: 'stoodStillMs in the tool result shown with each model call (decision inputs), one per callId' };
				// The same failed call repeated: same tool and arguments (without why/after), same goal, within 10 min of the failure.
				const outcome = (callId) => { const r = results.get(callId); return r?.state === 'RUNNING' ? actionEnds.get(`${callId} ${r.actionId}`) ?? null : r ?? null; };
				// Blind: no other body call ended SUCCEEDED between the failure and the repeat, and the body was not merely busy.
				const bodySuccess = windowCalls.filter(([id, c]) => !READ_ONLY.has(c.name) && outcome(id)?.state === 'SUCCEEDED').map(([id]) => outcome(id).time);
				const open = new Map(), byReason = {}, examples = [];
				let repeated = 0, blind = 0, chains = 0, failedCalls = 0;
				for (const [callId, call] of windowCalls) {
					const prior = open.get(call.key);
					const isRepeat = Boolean(prior && prior.revision === call.revision && call.at >= prior.at && call.at - prior.at <= REPEAT_WINDOW_MS);
					if (isRepeat) {
						repeated++; byReason[prior.reasonCode ?? 'none'] = (byReason[prior.reasonCode ?? 'none'] ?? 0) + 1;
						if (!prior.repeated) { prior.repeated = true; chains++; }
						const isBlind = prior.reasonCode !== 'NATIVE_ACTION_IN_PROGRESS' && !bodySuccess.some((t) => t > prior.at && t < call.at);
						if (isBlind) blind++;
						if (examples.length < 5) examples.push({ minute: finite(startedAt) ? minutes(call.at - startedAt) : null, tool: call.name, reasonCode: prior.reasonCode ?? null, minutesAfterFailure: minutes(call.at - prior.at), blind: isBlind });
					}
					const end = outcome(callId);
					if (end && FAILED.has(end.state)) {
						failedCalls++;
						// A failure outside the window or goal of the last one starts a new chain.
						open.set(call.key, { at: end.time, revision: call.revision, reasonCode: end.reasonCode, repeated: isRepeat });
					} else if (end?.state === 'SUCCEEDED') open.delete(call.key);
				}
				repeats = { repeats: repeated, blindRepeats: blind, chains, failedCalls,
					byReason: Object.fromEntries(Object.entries(byReason).sort((a, b) => b[1] - a[1]).slice(0, 5)), examples, perHour: { repeats: rate(repeated, logMin), blindRepeats: rate(blind, logMin) },
					basis: 'a model call with the same tool and arguments (why, after, background, goalRevision, actionId left out) as a call whose final outcome was FAILED or TIMED_OUT, in the same goal revision, within 10 min of that outcome, with no success of the same call between; chains = failed calls repeated at least once, a run of the same failure counted once; blindRepeats = repeats with no other body call (read-only inspect, survey, capabilities, observe left out) ending SUCCEEDED between the failure and the repeat, NATIVE_ACTION_IN_PROGRESS (body busy) left out' };
			}

			// Leaving a lit portal: Overworld body farther than 32 blocks from the nearest lit portal for 60 s, before the Nether.
			let portal = null;
			if (!observations || !inSamples.length) unmeasured.portalWalkAway = 'protocol observations (lit portal blocks) and quality samples';
			else {
				const lit = spots.filter((s) => inWindow(s.at)).sort((a, b) => a.at - b.at);
				const netherAt = inSamples.find((s) => s.dimension === NETHER)?.at ?? null;
				if (!lit.length) portal = { lit: false, departures: 0, minutesAway: 0, litToNetherMin: null };
				else {
					const litAt = lit[0].at;
					const span = inSamples.filter((s) => s.at >= litAt && (netherAt === null || s.at < netherAt));
					const far = (s) => { const near = lit.filter((p) => p.at <= s.at); return s.alive && s.dimension === OVER && s.pos && near.length && Math.min(...near.map((p) => dist(p, s.pos))) > PORTAL_LEAVE_BLOCKS; };
					const near = (s) => s.alive && s.dimension === OVER && s.pos && !far(s);
					let departures = 0, firstAt = null, awayMs = 0;
					for (let i = 1; i < span.length; i++) {
						const a = span[i - 1], b = span[i];
						if (firstAt !== null && far(a)) awayMs += b.at - a.at;
						if (!(near(a) && far(b) && a.deathCounter === b.deathCounter)) continue;
						let j = i;
						while (j + 1 < span.length && !near(span[j + 1])) j++;
						const until = j + 1 < span.length ? span[j + 1].at : (netherAt ?? endAt ?? span[j].at);
						if (until - b.at < PORTAL_LEAVE_MS) continue;
						departures++;
						if (firstAt === null) firstAt = b.at;
					}
					portal = { lit: true, litMinute: finite(startedAt) ? minutes(litAt - startedAt) : null, departures, firstDepartureMinute: firstAt !== null && finite(startedAt) ? minutes(firstAt - startedAt) : null,
						minutesAway: minutes(awayMs), litToNetherMin: netherAt !== null ? minutes(netherAt - litAt) : null };
				}
				portal.perHour = { departures: rate(portal.departures, playedMin), minutesAway: rate(portal.minutesAway, playedMin) };
				portal.basis = `the Overworld body more than ${PORTAL_LEAVE_BLOCKS} blocks (3D) from the nearest lit portal seen (centre of its nether_portal blocks) for ${PORTAL_LEAVE_MS / 1000} s or more, walked there (no death between), after lighting and before the first Nether sample; minutes away count from the first departure`;
			}

			// Rebuilding instead of fetching: after a death that dropped kit, the body reaches the pile or holds a lost item again.
			let recovery = null;
			if (!inSamples.length) unmeasured.deathRecovery = 'quality samples (inventory before death, body after respawn)';
			else {
				const sorted = deaths.filter((d) => finite(d.at) && inWindow(d.at)).sort((a, b) => a.at - b.at);
				const rows = [];
				sorted.forEach((death, i) => {
					const before = inSamples.filter((s) => s.at < death.at && s.alive).at(-1);
					const lost = [...new Set((before?.kit ?? []).map(family))];
					if (!lost.length) return;
					const row = { minute: finite(startedAt) ? minutes(death.at - startedAt) : null, lost, outcome: null, minutesToOutcome: null };
					rows.push(row);
					if (!death.position || !finite(death.position.x)) { row.outcome = 'unknown'; return; }
					const nextAt = sorted[i + 1]?.at ?? Infinity;
					const after = inSamples.filter((s) => s.at > death.at && s.alive && s.at < nextAt && (!finite(death.respawn?.at) || s.at >= death.respawn.at));
					for (const s of after) {
						if (s.pos && s.dimension === death.dimension && dist(s.pos, death.position) <= PILE_REACH_BLOCKS) { row.outcome = 'fetched'; row.minutesToOutcome = minutes(s.at - death.at); break; }
						if (s.kit.some((id) => lost.includes(family(id)))) { row.outcome = 'rebuilt'; row.minutesToOutcome = minutes(s.at - death.at); break; }
					}
					row.outcome ??= finite(nextAt) ? 'diedAgain' : 'windowEnded';
				});
				const count = (o) => rows.filter((r) => r.outcome === o).length;
				recovery = { kitDeaths: rows.length, fetched: count('fetched'), rebuilt: count('rebuilt'), diedAgain: count('diedAgain'), windowEnded: count('windowEnded'), unknown: count('unknown'), deaths: rows,
					perHour: { rebuilt: rate(count('rebuilt'), playedMin) },
					basis: `deaths whose last living sample held iron-or-better pickaxe or armour, a shield, a bucket or flint and steel; fetched = body within ${PILE_REACH_BLOCKS} blocks of the death spot first, rebuilt = a lost item held again first, else died again or window ended` };
			}

			// Building through the surface: Overworld travel trips at y >= 60 that tunnelled, bridged or pillared.
			let surface = null;
			if (!travelClause) unmeasured.surfaceBuildTrips = 'travel_to action results with the "covered N blocks toward it ... tunnelled T" clause (decision log)';
			else {
				const dimAt = (t) => { let d = null; for (const s of inSamples) { if (s.at > t) break; d = s.dimension; } return d; };
				const trips = [...travels.values()].filter((t) => t && inWindow(t.time) && t.bridged + t.pillared + t.tunnelled > 0 && t.y >= SURFACE_Y && (dimAt(t.time) ?? OVER) === OVER);
				const mins = round1(trips.reduce((n, t) => n + t.seconds, 0) / 60);
				surface = { trips: trips.length, minutes: mins, tunnelled: trips.reduce((n, t) => n + t.tunnelled, 0), bridgedOrPillared: trips.reduce((n, t) => n + t.bridged + t.pillared, 0),
					tripsThatTunnelled: trips.filter((t) => t.tunnelled > 0).length, perHour: { minutes: rate(mins, logMin) },
					basis: `travel_to results (one per actionId) that built (tunnelled, bridged or pillared) and ended at y >= ${SURFACE_Y} in the Overworld: a proxy for building where a walk existed; the records do not show the walk` };
			}

			// Drops left behind: a kill that dropped its item, and the held count does not rise within 60 s.
			let drops = null;
			if (!killRowsMeasured) unmeasured.dropsLeft = 'Watcher danger rows with schema 2 kill rows (arena-watch/<agent>-danger.jsonl)';
			else if (!inSamples.length) unmeasured.dropsLeft = 'quality samples (held counts after each kill)';
			else {
				const out = { progression: { kills: 0, left: 0, pickedUp: 0, unknown: 0 }, food: { kills: 0, left: 0, pickedUp: 0, unknown: 0 } };
				const held = (s, items) => items.reduce((n, id) => n + (s.watched[id] ?? 0), 0);
				for (const kill of kills.filter((k) => inWindow(k.at) && k.drops > 0 && DROPS[k.type])) {
					const { kind, items } = DROPS[kill.type], row = out[kind];
					row.kills++;
					const base = inSamples.filter((s) => s.at <= kill.at).at(-1), next = inSamples.filter((s) => s.at > kill.at && s.at <= kill.at + PICKUP_MS);
					if (!base || !next.length || next.some((s) => !s.alive || finite(s.deathCounter) && finite(base.deathCounter) && s.deathCounter > base.deathCounter)) { row.unknown++; continue; }
					if (next.some((s) => held(s, items) > held(base, items))) row.pickedUp++; else row.left++;
				}
				drops = { ...out, perHour: { progressionLeft: rate(out.progression.left, playedMin), foodLeft: rate(out.food.left, playedMin) },
					basis: `Watcher kill rows with drops of blaze (rod), enderman (pearl) and food animals (meat, raw or cooked); left = the held count of that item does not rise within ${PICKUP_MS / 1000} s; a death in that time is unknown` };
			}

			return { version: 'counters-v1', playedMin, log, refused, unasked,
				card: { portalWalkAway: portal, deathRecovery: recovery, surfaceBuildTrips: surface, idleStoodStill: idle, repeatedFailedCalls: repeats, dropsLeft: drops },
				unmeasured, basis: 'per hour: decision-log items over the minutes the log covers in the window (a rotated log can lose its start), body items over minutes played' };
		},
	};
}

// Summary keys for gate-report: decision-log values are pooled per hour of log, body values per hour played.
const LOG_KEYS = ['replacedOrRefused', 'nightStops', 'wordingRefusals', 'unaskedMin', 'idleMin', 'surfaceBuildMin', 'repeats', 'blindRepeats'];
const BODY_KEYS = ['portalDepartures', 'portalMinutesAway', 'kitDeathsRebuilt', 'kitDeathsFetched', 'dropsLeft'];

/** One game's counters reduced to the numbers a cohort table shows; null where the game could not measure them. */
export function countersSummary(counters) {
	if (!counters) return null;
	const { refused: r, unasked: u, card = {} } = counters;
	return { playedMin: counters.playedMin ?? null, logMin: counters.log?.minutes ?? null,
		replacedOrRefused: r ? r.stockGates.replaced + r.stockGates.refused + r.restFirst.calls : null, nightStops: r ? r.nightStops.obtainCalls + r.nightStops.findCalls : null,
		wordingRefusals: r?.wordingRefusals.calls ?? null, unaskedMin: u?.totalMinutes ?? null, idleMin: card.idleStoodStill?.minutes ?? null,
		surfaceBuildMin: card.surfaceBuildTrips?.minutes ?? null, repeats: card.repeatedFailedCalls?.repeats ?? null, blindRepeats: card.repeatedFailedCalls?.blindRepeats ?? null,
		portalDepartures: card.portalWalkAway?.departures ?? null, portalMinutesAway: card.portalWalkAway?.minutesAway ?? null,
		kitDeathsRebuilt: card.deathRecovery?.rebuilt ?? null, kitDeathsFetched: card.deathRecovery?.fetched ?? null,
		dropsLeft: card.dropsLeft ? card.dropsLeft.progression.left + card.dropsLeft.food.left : null };
}

/** A cohort's counters: per key, the games that measured it, the total and the pooled rate per hour. Null when no game has counters. */
export function poolCounters(summaries) {
	const measured = summaries.filter(Boolean);
	if (!measured.length) return null;
	const pool = (key, hoursKey) => {
		const games = measured.filter((s) => finite(s[key]) && finite(s[hoursKey]) && s[hoursKey] > 0);
		const total = round1(games.reduce((n, s) => n + s[key], 0)), mins = games.reduce((n, s) => n + s[hoursKey], 0);
		return { games: games.length, total: games.length ? total : null, perHour: mins > 0 ? round1(total * 60 / mins) : null };
	};
	return { games: measured.length, ...Object.fromEntries([...LOG_KEYS.map((k) => [k, pool(k, 'logMin')]), ...BODY_KEYS.map((k) => [k, pool(k, 'playedMin')])]),
		basis: 'stage-score game.counters (counters-v1): decision-log values per hour of decision log, body values per hour played' };
}
