/** The keys the goal itself needs; the translator writes them before the optional plan. */
const GOAL_KEYS = ['requestId', 'summary', 'predicate'];
const MAX_GOAL_CHARS = 65_536;

/**
 * Reads the translator's answer as it is written and hands back the goal (request id, summary, completion check) once
 * those are complete, while the plan behind them is still being written. `push` returns it once, else null; an answer
 * that puts the plan first, or is not the expected JSON, never yields an early goal and the whole answer decides.
 */
export class EarlyGoalReader {
	#text = '';
	#at = 0;
	#depth = 0;
	#inString = false;
	#escaped = false;
	#closed = false;

	push(delta) {
		if (this.#closed || typeof delta !== 'string') return null;
		this.#text += delta;
		for (; this.#at < this.#text.length; this.#at++) {
			const char = this.#text[this.#at];
			if (this.#inString) {
				if (this.#escaped) this.#escaped = false;
				else if (char === '\\') this.#escaped = true;
				else if (char === '"') this.#inString = false;
				continue;
			}
			if (char === '"') this.#inString = true;
			else if (char === '{' || char === '[') this.#depth++;
			else if (char === '}' || char === ']') { if (--this.#depth === 0) return this.#close(); }
			else if (char === ',' && this.#depth === 1) {
				const goal = this.#goalSoFar();
				if (goal === undefined) return this.#close();
				if (goal !== null) { this.#close(); return goal; }
			}
		}
		return this.#text.length > MAX_GOAL_CHARS ? this.#close() : null;
	}

	/** The goal when all its keys are written, null while one is missing, undefined when this answer cannot give one early. */
	#goalSoFar() {
		let value;
		try { value = JSON.parse(`${this.#text.slice(0, this.#at)}}`); } catch { return undefined; }
		if (Object.keys(value).some((key) => !GOAL_KEYS.includes(key))) return undefined;
		return GOAL_KEYS.every((key) => Object.hasOwn(value, key)) ? value : null;
	}

	#close() {
		this.#closed = true;
		this.#text = '';
		return null;
	}
}
