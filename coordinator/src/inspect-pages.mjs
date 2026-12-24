import { pageRows } from './loot-step.mjs';

// Lists a body reads page by page. inspect: takes { section, offset, limit } and gives one page.

// Slots per menu page obtain's loot step asks for: one chest row.
const MENU_PAGE = 9;

/** Every visible block in the 13x7x13 cube round the body. */
export async function blocksNear(inspect) {
	const rows = [];
	try {
		for (let offset = 0; offset < 160; offset += 32) {
			const page = await inspect({ section: 'blocks', offset, limit: 32 });
			rows.push(...pageRows(page));
			if (page?.coverage?.hasMore !== true) break;
		}
	} catch { /* the sample's own rows still serve */ }
	return rows;
}

/** The open menu's identity and the container's own slots (all before the player's 36), page by page; player: those 36 too. */
export async function openMenu(inspect, { player = false } = {}) {
	const first = await inspect({ section: 'menu', offset: 0, limit: MENU_PAGE });
	const size = first?.menu?.slotCount;
	const end = Number.isSafeInteger(size) ? player ? size : Math.max(0, size - 36) : 0;
	const entries = [...pageRows(first)];
	// The server also caps a page's bytes: follow its nextOffset, never a fixed stride, so no slot is skipped.
	let offset = Number.isSafeInteger(first?.coverage?.nextOffset) ? first.coverage.nextOffset : entries.length;
	for (let pages = 0; offset < end && pages < (player ? 24 : 12); pages++) {
		const page = await inspect({ section: 'menu', offset, limit: Math.min(MENU_PAGE, end - offset) });
		if (page?.menu?.stateId !== first?.menu?.stateId) break;
		const more = pageRows(page);
		if (more.length === 0) break;
		entries.push(...more);
		offset = Number.isSafeInteger(page?.coverage?.nextOffset) ? page.coverage.nextOffset : offset + more.length;
	}
	return { ...first, entries };
}
