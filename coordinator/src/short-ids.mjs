// The model reads and writes short handles in place of the ids the runtime uses, on the Codex route only.
// An action id is about 80 letters (45 tokens to write) and a mob's UUID 36; the model copies them out in full in every
// after, cancelAction, replaceAction and fight. With codex.shortIds on, every text the model is sent carries
// `a349` for the action and the UUID's first 8 characters for a mob, and the arguments it sends back get the full id
// again before anything reads them. Everything inside the runtime keeps full ids. A handle nobody issued passes
// through unchanged and is refused like any unknown id.
import { getSwitch } from './switches.mjs';

const UUID = '[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}';
// native:<runtime session>:<ordinal>:<agent>:<goal revision>, as native-tool-runtime.mjs writes it.
const ACTION = `native:${UUID}:\\d+:[A-Za-z0-9._:-]{1,32}:\\d+`;
const LONG_ID = new RegExp(`(?<![0-9A-Za-z])(?:${ACTION}|${UUID})(?![0-9A-Za-z])`, 'gi');
const WHOLE_LONG_ID = new RegExp(`^(?:${ACTION}|(?:observation-)?${UUID}(?:-\\d+)?)$`, 'i');
const SHORT_OBSERVATION = /^observation-([0-9a-z]+)-(\d+)$/;
// Words for people. A word there that happens to equal a handle is still just a word.
const FREE_TEXT = new Set(['message', 'why', 'text', 'note', 'name', 'title', 'description']);
const MAX_IDS = 20_000;

export const shortIdsEnabled = () => getSwitch('codex.shortIds').value;

/** True for a string that shorten() will make short, so sharing it through a values table would only add a lookup. */
export const isLongId = (text) => WHOLE_LONG_ID.test(text);

/** Where a handle stands in words meant for people, or -1; always -1 with the switch off. */
export const shortIdIndex = (text) => shortIdsEnabled() ? text.search(/\b(?:a\d+(?:x\d+)?|m?(?=[a-f]*\d)[0-9a-f]{8,24})\b/) : -1;

export class ShortIds {
	#toShort = new Map();
	#toFull = new Map();
	#max;
	constructor({ max = MAX_IDS } = {}) { this.#max = max; }

	/** The text as the model reads it. Shortening twice changes nothing. */
	shorten(text) { return text.replace(LONG_ID, (full) => this.#shortFor(full)); }

	/** The model's arguments with full ids back; the same object when it named none. */
	lengthen(value, key = null) {
		if (typeof value === 'string') return FREE_TEXT.has(key) ? value : this.#fullFor(value);
		if (value === null || typeof value !== 'object') return value;
		if (Array.isArray(value)) {
			const next = value.map((item) => this.lengthen(item, key));
			return next.some((item, index) => item !== value[index]) ? next : value;
		}
		let changed = false;
		const entries = Object.entries(value).map(([name, item]) => {
			const next = this.lengthen(item, name);
			changed ||= next !== item;
			return [name, next];
		});
		return changed ? Object.fromEntries(entries) : value;
	}

	#fullFor(text) {
		const observation = SHORT_OBSERVATION.exec(text);
		if (observation !== null) {
			const full = this.#toFull.get(observation[1]);
			return full === undefined ? text : `observation-${full}-${observation[2]}`;
		}
		return this.#toFull.get(text) ?? text;
	}

	#shortFor(full) {
		const known = this.#toShort.get(full);
		if (known !== undefined) return known;
		const action = /^native:/i.test(full);
		const digits = full.replaceAll('-', '');
		// Digits alone (or 1234e567) could come back from a script as a number, so those get a letter in front.
		const front = action || !/^\d+(?:e\d+)?$/i.test(digits.slice(0, 8)) ? '' : 'm';
		const stem = action ? `a${full.split(':')[2]}` : front + digits.slice(0, 8);
		let short = stem;
		// Two ids never share a handle: a second mob gets more of its own letters, a second runtime's action a suffix.
		for (let step = 1; this.#toFull.has(short); step += 1) short = action ? `${stem}x${step}` : step <= 24 ? front + digits.slice(0, 8 + step) : `${stem}x${step}`;
		if (this.#toFull.size >= this.#max) {
			const [oldFull, oldShort] = this.#toShort.entries().next().value;
			this.#toShort.delete(oldFull);
			this.#toFull.delete(oldShort);
		}
		this.#toShort.set(full, short);
		this.#toFull.set(short, full);
		return short;
	}
}

// Action ordinals and UUIDs belong to the whole process, so every bot and every fresh thread shares one set of handles.
const processIds = new ShortIds();

/** The process's handles, or null with the switch off. */
export const activeShortIds = () => shortIdsEnabled() ? processIds : null;
