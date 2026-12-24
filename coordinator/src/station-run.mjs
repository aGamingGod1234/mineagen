// Runs do_step enchant, brew and anvil (skills.enchant, skills.brew, skills.anvil) on the body of an obtain: an errand
// that ends at an enchanting table, a brewing stand or an anvil. inspect(query) reads one page of what the body sees or carries.
import { runAnvil } from './anvil-run.mjs';
import { runBrew } from './brew-run.mjs';
import { runEnchant } from './enchant-run.mjs';
import { pageRows } from './loot-step.mjs';
import { runObtain } from './obtain-runner.mjs';

const PAGE = 9;

/** The tooltip of each bag slot's item: a potion's kind shows there only. The bag is read on the inventory screen. */
export async function bagTooltips(inspect) {
	const called = new Map();
	for (let offset = 9; offset < 45;) {
		const page = await inspect({ section: 'menu', offset, limit: PAGE }), rows = pageRows(page);
		if ((page?.menu?.menuId ?? page?.menu?.type) !== 'minecraft:inventory' || rows.length === 0) break;
		for (const row of rows) if (row.count > 0 && row.slot >= 9 && row.slot < 45) called.set(row.slot >= 36 ? row.slot - 36 : row.slot, (row.tooltip ?? []).map(String));
		offset = Number.isSafeInteger(page?.coverage?.nextOffset) ? page.coverage.nextOffset : offset + rows.length;
	}
	return called;
}

/** args: the order's own arguments; stations: obtain's memory of stations set down and stands left with bottles, its clock among it. */
export function runStationOrder(args, body, stations, inspect) {
	const errand = { now: stations.now, placed: stations.placed, obtain: (item, count, timeoutMs) => runObtain({ item, count, timeoutMs }, body, stations) };
	const level = async () => (await inspect({ section: 'hud' }))?.vitals?.xpLevel ?? null, names = () => bagTooltips(inspect);
	if (args.anvil !== undefined) return runAnvil(args, body, { ...errand, level, names });
	return args.brew !== undefined ? runBrew(args, body, { ...errand, brewing: stations.brewing, names })
		: runEnchant(args, body, { ...errand, level });
}
