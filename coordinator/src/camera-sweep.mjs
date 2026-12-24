export function wrapDegrees(value) {
	const wrapped = ((value + 180) % 360 + 360) % 360 - 180;
	return wrapped === -180 ? 180 : wrapped;
}

/**
 * Merges the surveys of a camera sweep: one row per thing (the nearest sighting kept), at most limit per section,
 * nearest first, with bearings turned relative to the final heading so they stay right after the sweep. Far-sight rows
 * are matched by the stable id Minecraft gives each thing; caves and veins (no id) by kind within 8 blocks. Threats are
 * the union over every heading, each at its latest sighting; the biome comes from the last heading.
 */
export function mergeSurveys(surveys, finalYaw, limit = 4) {
	const sections = new Map();
	const threats = new Map();
	let complete = true;
	const turn = (row, yaw) => Number.isFinite(row?.bearing) ? { ...row, bearing: Math.round(wrapDegrees(yaw + row.bearing - finalYaw)) } : { ...row };
	for (const { yaw, result } of surveys) {
		if (result?.coverage?.complete === false) complete = false;
		for (const entry of Array.isArray(result?.threats?.entries) ? result.threats.entries : []) {
			const key = typeof entry?.uuid === 'string' ? entry.uuid : JSON.stringify(entry);
			threats.delete(key);
			threats.set(key, turn(entry, yaw));
		}
		for (const [section, rows] of Object.entries(result?.survey ?? {})) {
			if (!Array.isArray(rows)) continue;
			const merged = sections.get(section) ?? [];
			sections.set(section, merged);
			for (const row of rows) {
				const turned = turn(row, yaw);
				const index = merged.findIndex((other) => typeof row.id === 'string' ? other.id === row.id
					: (other.blockId ?? null) === (row.blockId ?? null) && Math.hypot(other.x - row.x, other.y - row.y, other.z - row.z) <= 8);
				if (index < 0) merged.push(turned);
				else if ((turned.distance ?? Infinity) < (merged[index].distance ?? Infinity)) merged[index] = turned;
			}
		}
	}
	const last = surveys.at(-1)?.result ?? {};
	return {
		...Object.fromEntries([...sections].map(([section, rows]) => [section, [...rows].sort((left, right) => (left.distance ?? 0) - (right.distance ?? 0)).slice(0, limit)])
			.filter(([, rows]) => rows.length > 0)),
		...(last.standingIn === undefined ? {} : { standingIn: last.standingIn }),
		...(threats.size === 0 && last.threats?.bestWeapon === undefined ? {} : { threats: {
			entries: [...threats.values()].sort((left, right) => (left.distance ?? 0) - (right.distance ?? 0)),
			...(last.threats?.bestWeapon === undefined ? {} : { bestWeapon: last.threats.bestWeapon }),
		} }),
		headings: surveys.length,
		complete,
	};
}

// Additional sightings share this budget; baseline-listed sightings are retained even when it binds.
const SWEEP_SAMPLE_BYTES = 1000;
const SWEEP_HEADING_BYTES = 1400;
const SWEEP_SECTIONS = ['entities', 'blocks', 'items', 'landmarks'];
const SWEEP_REPRESENTATIVE_FIELDS = {
	entities: ['entityType', 'type', 'kind', 'stableId', 'uuid'],
	blocks: ['blockId', 'type', 'kind', 'stableId', 'uuid'],
	items: ['itemId', 'type', 'kind', 'stableId', 'uuid'],
	landmarks: ['blockId', 'itemId', 'type', 'kind', 'stableId', 'uuid'],
};

/** What a look-around asks: pitch and survey, and for a part turn its heading; where a full turn starts does not change what it sees. */
export function sweepKey(tool) {
	return JSON.stringify([Math.round(tool.pitch / 15), tool.steps >= 4 ? 'full' : Math.round(tool.centerYaw / 45), tool.survey ?? null]);
}

/**
 * What one heading of a sweep showed of the ground ahead, from its surface samples (landmarks) past the ground at the
 * body's feet (GROUND_AHEAD blocks): how many were open water and how many anything else, and the farthest of those. A
 * search reads it as a player reads the view: all sea that way, or land.
 */
const GROUND_AHEAD = 12;
export function groundOfView(view) {
	const landmarks = view.sections[SWEEP_SECTIONS.indexOf('landmarks')] ?? [];
	let water = 0, land = 0, farthestLand = 0;
	for (const { compact } of landmarks) {
		if (typeof compact.blockId !== 'string' || !(compact.distance >= GROUND_AHEAD)) continue;
		if (/(^|:)(water|bubble_column|kelp|kelp_plant|seagrass|tall_seagrass)$/.test(compact.blockId)) water += 1;
		else { land += 1; if (Number.isFinite(compact.distance)) farthestLand = Math.max(farthestLand, compact.distance); }
	}
	return { yaw: view.yaw, water, land, farthestLand: Math.round(farthestLand) };
}

export function sweepView(facts, { yaw, pitch }) {
	const observation = facts.observation;
	const dimension = observation.world?.dimension ?? null;
	const sources = SWEEP_SECTIONS.map((section) => observation.continuity?.rememberedSections?.includes(section) ? []
		: (section === 'landmarks' ? observation.world?.landmarks ?? observation.landmarks : observation[section]) ?? []);
	// The compact history has no perception field. Do not turn a warning about a
	// hidden mob into a visual sighting at an exact position.
	sources[0] = sources[0].filter(row => row?.perceivedBy !== 'sound' && row?.visible !== false
		&& row?.alive !== false && !row?.remembered && !row?.stale);
	const sections = sources.map((entries, sectionIndex) => entries.filter(Boolean).map((entry, index) => {
			const section = SWEEP_SECTIONS[sectionIndex];
			const compact = Object.fromEntries(['uuid', 'stableId', 'type', 'entityType', 'itemId', 'blockId', 'kind', 'position', 'x', 'y', 'z', 'distance', 'parentId', 'partName']
				.filter((field) => entry[field] !== undefined).map((field) => [field, entry[field]]));
			const baselineBytes = Buffer.byteLength(JSON.stringify(compact), 'utf8');
			const baselineField = SWEEP_REPRESENTATIVE_FIELDS[section].find((name) => compact[name] !== undefined);
			const baselineType = baselineField === undefined ? null : `${baselineField}:${JSON.stringify(compact[baselineField])}`;
			const at = compact.position ?? { x: compact.x, y: compact.y, z: compact.z };
			const key = compact.uuid ?? compact.stableId ?? (at.x === undefined ? `entry:${index}`
				: JSON.stringify([compact.entityType ?? compact.type ?? compact.itemId ?? compact.blockId ?? compact.kind, at.x, at.y, at.z]));
			// A block's stableId is its "x,y,z", which its coordinates already state.
			if (compact.stableId !== undefined && compact.stableId === `${compact.x},${compact.y},${compact.z}`) delete compact.stableId;
			// Tenths are finer than a historical sighting needs.
			for (const field of ['x', 'y', 'z', 'distance']) if (Number.isFinite(compact[field])) compact[field] = Math.round(compact[field] * 10) / 10;
			if (compact.position !== null && typeof compact.position === 'object') compact.position = Object.fromEntries(Object.entries(compact.position).map(([axis, value]) => [axis, Number.isFinite(value) ? Math.round(value * 10) / 10 : value]));
			const field = SWEEP_REPRESENTATIVE_FIELDS[section].find((name) => compact[name] !== undefined);
			return { id: `${dimension}|${section}:${key}`, type: field === undefined ? null : `${section}:${field}:${JSON.stringify(compact[field])}`, compact, baselineBytes, baselineType };
		}));
	return { yaw, pitch, eventSequence: facts.eventSequence, observedAtEpochMs: observation.observedAtEpochMs ?? null, dimension, sections,
		sourceCounts: sources.map((entries) => entries.length) };
}

// Reproduce the former per-heading admission order and byte accounting before compacting. Keeping its selected
// identities also preserves repeated terrain that can support a model-chosen destination, not just mobs/types.
function baselineSweepSightings(view) {
	const counts = [...view.sourceCounts];
	let size = Buffer.byteLength(JSON.stringify({ historical: true, yaw: view.yaw, pitch: view.pitch, eventSequence: view.eventSequence,
		observedAtEpochMs: view.observedAtEpochMs, dimension: view.dimension, ...Object.fromEntries(SWEEP_SECTIONS.map((section) => [section, []])),
		omitted: Object.fromEntries(SWEEP_SECTIONS.map((section, index) => [section, counts[index]])) }), 'utf8');
	const passes = [0, 1].map(() => SWEEP_SECTIONS.map(() => []));
	view.sections.forEach((entries, sectionIndex) => {
		const seen = new Set();
		for (const entry of entries) {
			const pass = entry.baselineType !== null && seen.has(entry.baselineType) ? 1 : 0;
			if (entry.baselineType !== null) seen.add(entry.baselineType);
			passes[pass][sectionIndex].push(entry);
		}
	});
	const retained = [];
	for (const pass of passes) {
		for (let index = 0; index < Math.max(0, ...pass.map((entries) => entries.length)); index += 1) {
			for (const [sectionIndex, entries] of pass.entries()) {
				const entry = entries[index];
				if (entry === undefined) continue;
				const omitted = counts[sectionIndex];
				const grown = size + entry.baselineBytes + (omitted < view.sourceCounts[sectionIndex] ? 1 : 0)
					+ String(omitted - 1).length - String(omitted).length;
				if (grown > SWEEP_HEADING_BYTES) continue;
				size = grown;
				counts[sectionIndex] -= 1;
				retained.push(entry.id);
			}
		}
	}
	return retained;
}

// Priority order of one heading's sightings, as three passes: the first sighting of each type (interleaved across
// sections so one dense section cannot crowd out another), then further mobs, then repeated terrain. The type set
// is the caller's, so the passes can be ranked per heading or across the sweep.
function sweepPasses(sections, seenTypes) {
	const bySection = [0, 1, 2].map(() => SWEEP_SECTIONS.map(() => []));
	sections.forEach((entries, sectionIndex) => entries.forEach((entry) => {
		const pass = entry.type === null || !seenTypes.has(entry.type) ? 0 : SWEEP_SECTIONS[sectionIndex] === 'entities' ? 1 : 2;
		if (entry.type !== null) seenTypes.add(entry.type);
		bySection[pass][sectionIndex].push({ sectionIndex, entry });
	}));
	return bySection.map((lists) => Array.from({ length: Math.max(0, ...lists.map((list) => list.length)) }, (_, index) => lists.map((list) => list[index]).filter(Boolean)).flat());
}

// A heading as the model reads it: empty sections and zero omissions left out, so an absent section means
// nothing new was seen there.
function presentSweepHeading(sample, omittedCounts) {
	const omitted = Object.fromEntries(SWEEP_SECTIONS.map((section, index) => [section, omittedCounts[index]]).filter(([, count]) => count > 0));
	return { ...Object.fromEntries(Object.entries(sample).filter(([, value]) => !Array.isArray(value) || value.length > 0)),
		...(Object.keys(omitted).length === 0 ? {} : { omitted }) };
}

/**
 * Historical sightings preserve each heading without presenting earlier targets as current facts. Neighbouring
 * headings overlap, so each sighting is listed once, under the last heading that saw it (its newest facts); the
 * same coordinates in another dimension are another place. Every sighting admitted by the former per-heading
 * budget stays listed; additional sightings share one budget across the sweep, so a crowded heading
 * can use room a bare one left, and omitted counts only what that budget left out.
 */
export function sweepSightings(views) {
	const dimension = views[0]?.dimension ?? null;
	const lastSeen = new Map();
	views.forEach((view, heading) => view.sections.forEach((entries) => entries.forEach(({ id }) => lastSeen.set(id, heading))));
	const sources = views.map((view, heading) => {
		const listed = new Set();
		return view.sections.map((entries) => entries.filter(({ id }) => {
			if (lastSeen.get(id) !== heading || listed.has(id)) return false;
			listed.add(id);
			return true;
		}));
	});
	const frame = (view) => ({ yaw: view.yaw, pitch: view.pitch, eventSequence: view.eventSequence, observedAtEpochMs: view.observedAtEpochMs,
		...(view.dimension === dimension ? {} : { dimension: view.dimension }), ...Object.fromEntries(SWEEP_SECTIONS.map((section) => [section, []])) });
	const measure = (sample, omittedCounts) => Buffer.byteLength(JSON.stringify(presentSweepHeading(sample, omittedCounts)), 'utf8');
	const guaranteed = new Set(views.flatMap(baselineSweepSightings));
	// The guaranteed sightings are listed first; then the shared budget admits more in the same priority order,
	// interleaved across headings. These remain historical sightings, not chosen targets.
	const seenTypes = new Set();
	const passes = sources.map((sections) => sweepPasses(sections, seenTypes));
	const samples = views.map(frame);
	const omittedCounts = (heading) => sources[heading].map((entries, sectionIndex) => entries.length - samples[heading][SWEEP_SECTIONS[sectionIndex]].length);
	// The presented sweep is a fixed frame plus comma-joined samples, so only the changed heading is re-measured.
	const sizes = samples.map((_, heading) => measure(samples[heading], omittedCounts(heading)));
	let total = Buffer.byteLength(JSON.stringify({ historical: true, dimension, samples: [] }), 'utf8') + Math.max(0, samples.length - 1) + sizes.reduce((sum, size) => sum + size, 0);
	const budget = SWEEP_SAMPLE_BYTES * views.length;
	for (const tier of ['guaranteed', 'shared']) {
		for (const pass of [0, 1, 2]) {
			const longest = Math.max(0, ...passes.map((headingPasses) => headingPasses[pass].length));
			for (let index = 0; index < longest; index += 1) {
				for (const [heading, headingPasses] of passes.entries()) {
					const item = headingPasses[pass][index];
					if (item === undefined || guaranteed.has(item.entry.id) !== (tier === 'guaranteed')) continue;
					const section = SWEEP_SECTIONS[item.sectionIndex];
					// Listing an entry adds its bytes and a comma; its omitted count loses at most a digit, or its whole key
					// (with the omitted object) when it is the last one left out.
					const lastOmitted = omittedCounts(heading)[item.sectionIndex] === 1;
					if (tier === 'shared' && total + Buffer.byteLength(JSON.stringify(item.entry.compact), 'utf8') - (lastOmitted ? 48 : 0) > budget) continue;
					samples[heading][section].push(item.entry.compact);
					const size = measure(samples[heading], omittedCounts(heading));
					if (tier === 'shared' && total - sizes[heading] + size > budget) samples[heading][section].pop();
					else { total += size - sizes[heading]; sizes[heading] = size; }
				}
			}
		}
	}
	return { historical: true, dimension, samples: samples.map((sample, heading) => presentSweepHeading(sample, omittedCounts(heading))) };
}
