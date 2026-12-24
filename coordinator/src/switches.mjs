// One registry for the gameplay switches: the environment variables and Java system properties that turn a behaviour on
// or off for an A/B round. Each switch is one file in switches/ (switches/README.md says how to add one), read here and by
// the mod. It copies the parsing its reader uses, quirks included (some readers trim and ignore case, some compare exactly). Every reader goes through getSwitch; the coordinator logs describeSwitches(resolveSwitches()).line
// at startup and room and game results carry the record. The mod reads the same files in
// src/main/java/dev/agaminggod/mineagen/server/Switches.java, and coordinator/test/switches.test.mjs checks the two agree.
// The two languages agree on ASCII values only: Java's trim and equalsIgnoreCase differ from JS trim and toLowerCase on
// some non-ASCII characters, so a server-read env switch set to such a value can describe differently here than the mod reads it.

import { readFileSync, readdirSync } from 'node:fs';

export const SIDES = Object.freeze(['coordinator', 'server', 'both']);
/** default-on: shipped, with an off arm kept for A/Bs; default-off: held off after a measured loss or until measured; experimental: an arm still being built or tried; diagnostic: measurement only; deprecated: kept for a rollback. */
export const STATUSES = Object.freeze(['default-on', 'default-off', 'experimental', 'diagnostic', 'deprecated']);

export class SwitchValueError extends TypeError {}

/**
 * A temporary rule: a new behaviour that must earn its place by a date. `retireBy` is the date (YYYY-MM-DD, SGT) by
 * which `retireTest` has run; `retireTest` names that test and the result that keeps the rule. Once the date has passed,
 * coordinator/test/switches.test.mjs fails until the entry is removed, made permanent (drop `temporary`, write the
 * result into `reason`), or given a later date with the reason added to `retireTest`. Orthogonal to `status`, so a
 * temporary rule can ship default-off, default-on or experimental.
 */
export function checkTemporary(name, temporary) {
	if (temporary === undefined || temporary === null) return null;
	const { retireBy, retireTest, ...rest } = temporary;
	if (Object.keys(rest).length > 0) throw new TypeError(`${name}: temporary takes only retireBy and retireTest`);
	const day = /^(\d{4})-(\d{2})-(\d{2})$/.exec(retireBy ?? '');
	const parsed = day ? new Date(Date.UTC(+day[1], +day[2] - 1, +day[3])) : null;
	if (!parsed || parsed.toISOString().slice(0, 10) !== retireBy) throw new TypeError(`${name}: temporary.retireBy must be a real date YYYY-MM-DD`);
	if (typeof retireTest !== 'string' || retireTest.trim().length < 20) throw new TypeError(`${name}: temporary.retireTest must name the test and the result that keeps the rule`);
	return Object.freeze({ retireBy, retireTest });
}

/** Today's date in SGT (UTC+8), as YYYY-MM-DD: retire dates are SGT dates. */
export const sgtDate = (epochMs = Date.now()) => new Date(epochMs + 8 * 3_600_000).toISOString().slice(0, 10);

/** The temporary switches whose retire date has passed on `today` (YYYY-MM-DD, default today in SGT). */
export function overdueTemporarySwitches(today = sgtDate(), switches = SWITCHES) {
	return switches.filter((item) => item.temporary !== null && item.temporary.retireBy < today);
}

/**
 * A two-way switch: the raw text matching `token` means `means` (on or off), anything else the opposite. `trim` and
 * `anyCase` copy whether the reader trims and ignores case. Unset is the opposite of `means`.
 */
export function flag({ token, means, trim = false, anyCase = false }) {
	if (means !== 'on' && means !== 'off') throw new TypeError('flag means must be on or off');
	const id = `${means}-if:${token}${trim ? '/trim' : ''}${anyCase ? '/any-case' : ''}`;
	return Object.freeze({ id, kind: 'boolean', unset: means === 'off', parse(raw) {
		let text = String(raw);
		if (trim) text = text.trim();
		const hit = anyCase ? text.toLowerCase() === token.toLowerCase() : text === token;
		return hit === (means === 'on');
	} });
}

/** On when the comma list (items trimmed, exact case) holds `token`; `unset` is the value when the variable is not set. */
export function listHas(token, { unset = false } = {}) {
	return Object.freeze({ id: `list-has:${token}`, kind: 'boolean', unset, parse(raw) {
		return String(raw).split(',').map((word) => word.trim()).includes(token);
	} });
}

/** One of `values`, trimmed and lower-cased; empty is `fallback`; anything else is refused, as the reader refuses it. */
export function oneOf(values, fallback) {
	if (!values.includes(fallback)) throw new TypeError('enum fallback must be one of its values');
	return Object.freeze({ id: `enum:${values.join('|')}`, kind: 'enum', unset: fallback, values: Object.freeze([...values]), parse(raw) {
		const text = String(raw).trim().toLowerCase() || fallback;
		if (!values.includes(text)) throw new SwitchValueError(`must be one of ${values.join(', ')}`);
		return text;
	} });
}

/** A whole number in [min, max]; refused otherwise. */
export function integer({ min = Number.MIN_SAFE_INTEGER, max = Number.MAX_SAFE_INTEGER, fallback }) {
	return Object.freeze({ id: `integer:${min}..${max}`, kind: 'integer', unset: fallback, parse(raw) {
		const text = String(raw).trim();
		const value = Number(text);
		if (!/^-?\d+$/.test(text) || !Number.isSafeInteger(value) || value < min || value > max) throw new SwitchValueError(`must be a whole number from ${min} to ${max}`);
		return value;
	} });
}

/** A finite number in [min, max]; refused otherwise. */
export function number({ min = -Infinity, max = Infinity, fallback }) {
	return Object.freeze({ id: `number:${min}..${max}`, kind: 'number', unset: fallback, parse(raw) {
		const text = String(raw).trim();
		const value = Number(text);
		if (text === '' || !Number.isFinite(value) || value < min || value > max) throw new SwitchValueError(`must be a number from ${min} to ${max}`);
		return value;
	} });
}

/** A comma list, items trimmed, empty items dropped. */
export function list({ fallback = [] } = {}) {
	return Object.freeze({ id: 'list', kind: 'list', unset: Object.freeze([...fallback]), parse(raw) {
		return Object.freeze(String(raw).split(',').map((word) => word.trim()).filter(Boolean));
	} });
}

function entry(fields) {
	const { name, env = null, property = null, side, parser, propertyParser = null, status, reason, readers, temporary } = fields;
	if (!SIDES.includes(side)) throw new TypeError(`${name}: side ${side}`);
	if (!STATUSES.includes(status)) throw new TypeError(`${name}: status ${status}`);
	if (!env && !property) throw new TypeError(`${name}: needs an env var or a property`);
	if (env && property && !propertyParser) throw new TypeError(`${name}: two sources need a property parser`);
	if (property && !env && propertyParser) throw new TypeError(`${name}: a property-only switch uses parser`);
	return Object.freeze({ name, env, property, side, default: fields.default, parser, propertyParser, status, reason, readers: Object.freeze([...readers]),
		temporary: checkTemporary(name, temporary) });
}

const ON_WORD = 'on-if:on/trim/any-case';
const GET_BOOLEAN = 'on-if:true/any-case';

/** A parser from the id its switch file gives (`reads` and `property reads`); `unset` is the switch's default. */
function parserOf(id, unset) {
	const twoWay = /^(on|off)-if:([^|/]+)(\/trim)?(\/any-case)?$/.exec(id);
	if (twoWay) return Object.freeze({ ...flag({ means: twoWay[1], token: twoWay[2], trim: Boolean(twoWay[3]), anyCase: Boolean(twoWay[4]) }), unset });
	const offWords = /^off-if:([^/]+)$/.exec(id)?.[1].split('|');
	if (offWords) return Object.freeze({ id, kind: 'boolean', unset, parse: (raw) => !offWords.includes(String(raw)) });
	const listed = /^list-has:(.+)$/.exec(id);
	if (listed) return listHas(listed[1], { unset });
	const words = /^enum:(.+)$/.exec(id);
	if (words) return oneOf(words[1].split('|'), unset);
	throw new TypeError(`unknown parser ${id}`);
}

const FILE_KEYS = new Set(['side', 'default', 'status', 'env', 'property', 'reads', 'property reads', 'why', 'reader', 'retire by', 'retire test']);

/** The environment variable a switch gets when its file names none: dig.layFloor is MINEAGEN_DIG_LAY_FLOOR. */
export const envNameOf = (name) => `MINEAGEN_${name.replace(/([A-Z])/g, '_$1').replace(/\./g, '_').toUpperCase()}`;

/** One switch from the text of its file. An unknown, repeated or missing line is refused, so a typing mistake never passes as a default. */
export function parseSwitchFile(name, text) {
	if (!/^[a-z][a-zA-Z0-9]*(?:\.[a-z][a-zA-Z0-9]*)*$/.test(name)) throw new TypeError(`${name}: not a switch name`);
	const lines = new Map(), readers = [];
	for (const line of text.split(/\r?\n/)) {
		if (line.trim() === '' || line.startsWith('#')) continue;
		const [, key, value] = /^([a-z ]+): (.*\S)\s*$/.exec(line) ?? [];
		if (!FILE_KEYS.has(key)) throw new TypeError(`${name}: cannot read the line "${line.slice(0, 80)}"`);
		if (key === 'reader') readers.push(value);
		else if (lines.has(key)) throw new TypeError(`${name}: two lines for ${key}`);
		else lines.set(key, value);
	}
	for (const key of ['side', 'default', 'status', 'why']) if (!lines.has(key)) throw new TypeError(`${name}: no line for ${key}`);
	if (readers.length === 0) throw new TypeError(`${name}: no line for reader`);
	if (lines.has('retire by') !== lines.has('retire test')) throw new TypeError(`${name}: retire by and retire test go together`);
	const side = lines.get('side'), given = lines.get('default');
	const value = given === 'on' ? true : given === 'off' && !lines.get('reads')?.startsWith('enum:') ? false : given;
	const env = lines.get('env') === 'none' ? null : lines.get('env') ?? envNameOf(name);
	const property = side === 'coordinator' || lines.get('property') === 'none' ? null : lines.get('property') ?? `mineagen.${name}`;
	const parser = parserOf(lines.get('reads') ?? (env ? ON_WORD : GET_BOOLEAN), value);
	if (parser.kind === 'boolean' && typeof value !== 'boolean') throw new TypeError(`${name}: default must be on or off`);
	return entry({ name, env, property, side, default: value, parser,
		propertyParser: env && property ? parserOf(lines.get('property reads') ?? GET_BOOLEAN, value) : null,
		status: lines.get('status'), reason: lines.get('why'), readers,
		temporary: lines.has('retire by') ? { retireBy: lines.get('retire by'), retireTest: lines.get('retire test') } : undefined });
}

const SWITCH_FOLDER = new URL('./switches/', import.meta.url);

/** The name and text of every switch file, by name. The mod's build joins the same files in the same order. */
export function switchFiles(folder = SWITCH_FOLDER) {
	return readdirSync(folder).filter((file) => file.endsWith('.txt')).map((file) => file.slice(0, -4)).sort()
		.map((name) => ({ name, text: readFileSync(new URL(`${name}.txt`, folder), 'utf8') }));
}

/**
 * Every gameplay switch, one file each in switches/. A two-source entry (env and property) is on when either source says
 * on, as its Java reader does. `readers` names where each is read and when (per call, module load, class load).
 */
export const SWITCHES = Object.freeze(switchFiles().map(({ name, text }) => parseSwitchFile(name, text)));

/** The Nether preparation rules prep.rulesOff turns off together. */
export const PREP_RULES = Object.freeze(['stock.foodFloor', 'stock.portalGate', 'stock.descentGate', 'kit.netherEntry', 'kit.ironTripArmour']);

const BY_NAME = new Map(SWITCHES.map((item) => [item.name, item]));
if (BY_NAME.size !== SWITCHES.length) throw new Error('switch names must be unique');

function parseOrRefuse(item, parser, raw, label) {
	try { return parser.parse(raw); } catch (error) {
		if (error instanceof SwitchValueError) throw new SwitchValueError(`${label} ${error.message}`);
		throw error;
	}
}

/**
 * One switch's value and where it came from: `default`, `env`, `property`, or `unseen` when the value could depend on a
 * Java property this process cannot read (the coordinator never sees the server's -D flags; pass `properties` to say).
 */
function resolveOne(item, env, properties) {
	// prep.rulesOff set: each member reads off, whatever its own variable says (the value came from the environment).
	if (PREP_RULES.includes(item.name) && resolveOne(BY_NAME.get('prep.rulesOff'), env, properties).value === true) return { value: false, source: 'env' };
	const raw = item.env ? env?.[item.env] : undefined;
	const fromEnv = raw == null ? null : parseOrRefuse(item, item.parser, raw, item.env);
	if (!item.property) return fromEnv === null ? { value: item.default, source: 'default' } : { value: fromEnv, source: 'env' };
	// Two sources are on when either is (the readers OR them): a true env value settles it without the property.
	if (fromEnv === true) return { value: true, source: 'env' };
	if (properties == null) return { value: fromEnv ?? item.default, source: 'unseen' };
	const propertyRaw = properties[item.property];
	const fromProperty = propertyRaw === undefined || propertyRaw === null ? null
		: parseOrRefuse(item, item.env ? item.propertyParser : item.parser, propertyRaw, `-D${item.property}`);
	if (!item.env) return fromProperty === null ? { value: item.default, source: 'default' } : { value: fromProperty, source: 'property' };
	if (fromProperty === true) return { value: true, source: 'property' };
	if (fromEnv !== null) return { value: false, source: 'env' };
	if (fromProperty !== null) return { value: false, source: 'property' };
	return { value: item.default, source: 'default' };
}

/**
 * Every switch resolved: Map name -> { value, source }. `properties` is the server's Java properties when known (a
 * launcher that sets -D flags can pass them); without it, property switches report `unseen`. A value its reader would
 * refuse (an unknown experience mode) throws SwitchValueError, as the reader does.
 */
export function resolveSwitches(env = process.env, { properties = null, sides = SIDES } = {}) {
	const resolved = new Map();
	for (const item of SWITCHES) if (sides.includes(item.side)) resolved.set(item.name, Object.freeze(resolveOne(item, env, properties)));
	return resolved;
}

/** One switch by name, resolved: { value, source }. */
export function getSwitch(name, env = process.env, options = {}) {
	const item = BY_NAME.get(name);
	if (!item) throw new TypeError(`unknown switch ${name}`);
	return Object.freeze(resolveOne(item, env, options.properties ?? null));
}

export const switchEntry = (name) => BY_NAME.get(name) ?? null;

function shown(value) {
	if (value === true) return 'on';
	if (value === false) return 'off';
	if (Array.isArray(value)) return value.length ? value.join(',') : '-';
	return String(value);
}

/**
 * The resolved set for a startup log line and a result record. `line` is `switches name=value ...` with `@env` or
 * `@property` after a value that was set and `?` after one the process could not see; `record` is JSON-safe
 * { name: { value, source } }. The Java mirror's describe() writes the same line for its switches (for ASCII values).
 */
export function describeSwitches(resolved) {
	const words = [];
	const record = {};
	for (const [name, { value, source }] of resolved) {
		words.push(`${name}=${shown(value)}${source === 'default' ? '' : source === 'unseen' ? '?' : `@${source}`}`);
		record[name] = { value: Array.isArray(value) ? [...value] : value, source };
	}
	return Object.freeze({ line: `switches ${words.join(' ')}`, record });
}
