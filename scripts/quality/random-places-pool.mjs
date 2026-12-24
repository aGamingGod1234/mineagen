#!/usr/bin/env node
// Collects the orders that random places draws from: every walk and dig order of recorded full games, with the body's
// state when it was given and how it ended. Reads recordings only; no server, no model call.
//   node scripts/quality/random-places-pool.mjs --out ORDERS.jsonl GAME=RECORDING/quality-protocol.jsonl.gz ...
// The result holds game records, so it stays in the private archive (default place: $ARENA_PRIVATE_INPUTS/random-places/pool.jsonl).
import { createReadStream, existsSync } from 'node:fs';
import { writeFile } from 'node:fs/promises';
import readline from 'node:readline';
import { createGunzip } from 'node:zlib';

const argv = process.argv.slice(2), at = argv.indexOf('--out'), out = at < 0 ? null : argv.splice(at, 2)[1];
const games = argv.map(arg => [arg.slice(0, arg.indexOf('=')), arg.slice(arg.indexOf('=') + 1)]);
if (out && existsSync(out)) { console.error(`${out} exists: a new pool draws other places for the same batch name, so write it beside the old one`); process.exit(2); }
if (!out || !games.length || games.some(([name, file]) => !name || !file)) { console.error('Usage: random-places-pool.mjs --out ORDERS.jsonl GAME=quality-protocol.jsonl.gz ...'); process.exit(2); }

const FINAL = ['SUCCEEDED', 'FAILED', 'CANCELLED', 'TIMED_OUT'];
const point = p => p ? [+p.x.toFixed(2), +p.y.toFixed(2), +p.z.toFixed(2)] : null;
const hostile = e => e.hostile === true || /monster|hostile/i.test(JSON.stringify([e.category, e.kind, e.hostile, e.disposition]));
const state = ({ position, world, player, inventory, entities, routeMemory }) => ({
	at: point(position), dim: world?.dimension, biome: world?.biome, day: world?.dayTime == null ? null : world.dayTime % 24000, days: Math.floor((world?.dayTime ?? 0) / 24000),
	sky: player?.skyOpen, hp: player?.health, food: player?.foodLevel, water: player?.inWater, under: player?.underWater, fire: player?.onFire, ground: player?.onGround, armor: player?.armor, air: player?.air,
	cells: routeMemory?.walkedCells, mobs: (entities ?? []).filter(hostile).map(e => [e.entityType ?? e.typeId ?? e.type, +(e.distance ?? 0).toFixed(1)]),
	bag: (inventory?.items ?? []).map(i => [i.slot, i.itemId?.replace('minecraft:', ''), i.count, i.damage ?? 0]), sel: inventory?.selectedSlot, rain: world?.raining,
});

async function ordersOf(game, file) {
	const rows = [], open = new Map();
	let seen = null, startedAt = null;
	for await (const line of readline.createInterface({ input: createReadStream(file).pipe(createGunzip()), crlfDelay: Infinity })) {
		const head = line.slice(0, 700);
		if (head.includes('"type":"observation"')) {
			if (!line.includes('"inventory":{"items":')) continue; // a partial sample, without the bag
			const body = JSON.parse(line).envelope.payload;
			if (body.ready) { startedAt ??= body.observedAtEpochMs; seen = body; }
		} else if (head.includes('"type":"action_command"') && /"actionType":"(travel_to|dig_to)"/.test(line)) {
			const { envelope: { payload: order }, observedAtMs } = JSON.parse(line);
			const row = { game, id: order.actionId, type: order.actionType, args: order.arguments, issuer: order.provenance?.issuer ?? null, call: order.provenance?.sourceStepId,
				min: +((observedAtMs - startedAt) / 6e4).toFixed(2), start: seen && state(seen), stale: seen ? observedAtMs - seen.observedAtEpochMs : null };
			open.set(order.actionId, row); rows.push(row);
		} else if (head.includes('"type":"action_result"')) {
			const row = open.get(/"actionId":"([^"]+)"/.exec(line)?.[1]);
			if (!row) continue;
			const end = JSON.parse(line).envelope.payload;
			if (!FINAL.includes(end.state)) continue;
			Object.assign(row, { state: end.state, code: end.reasonCode, ms: end.elapsedMs, msg: (end.message ?? '').slice(0, 700), endAt: point(seen?.position) });
			open.delete(row.id);
		}
	}
	console.error(`${game}: ${rows.length} orders, ${open.size} without an end`);
	return rows;
}

const rows = [];
for (const [game, file] of games) rows.push(...await ordersOf(game, file));
await writeFile(out, rows.map(row => JSON.stringify(row) + '\n').join(''));
