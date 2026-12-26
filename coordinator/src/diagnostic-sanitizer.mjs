import { types as nodeTypes } from 'node:util';
import { redactCredentialText, redactRememberedCredentials, rememberEnvironmentCredentials } from './provider-key-redaction.mjs';

export const DIAGNOSTIC_REDACTED = '[REDACTED]';
export const DIAGNOSTIC_UNSAFE = '[UNSAFE_OBJECT]';

const CREDENTIAL_KEY = '[A-Za-z0-9_-]{0,64}(?:authorization|api[_-]?key|access[_-]?token|refresh[_-]?token|client[_-]?secret|secret|password|token|credential|oauth|launcher[_-]?account|account[_-]?data)[A-Za-z0-9_-]{0,64}';
const ASSIGNMENT_VALUE = '("(?:\\\\.|[^"\\\\])*"|\'(?:\\\\.|[^\'\\\\])*\'|[^\\s,;)}\\]]+)';
const QUOTED_ASSIGNMENT = new RegExp(`(["'])(${CREDENTIAL_KEY})\\1(\\s*[:=]\\s*)${ASSIGNMENT_VALUE}`, 'gi');
const BARE_ASSIGNMENT = new RegExp(`\\b(${CREDENTIAL_KEY})(\\s*[:=]\\s*)${ASSIGNMENT_VALUE}`, 'gi');
const AUTHORIZATION = /\b(authorization\s*[:=]\s*)(Basic|Bearer)\s+("(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*'|[A-Za-z0-9._~+/=-]+)/gi;
const BEARER = /\b(Bearer)\s+("(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*'|[A-Za-z0-9._~+/=-]+)/gi;
const RAW_PROMPT = /(?:raw\s+)?prompt\s*[:=]\s*[^\r\n]*/gi;
const QUOTED_FILE_URI = /(["'])file:\/\/(?=\/|[^\/\s"']+\/)[^"'\r\n]+\1/gi;
const FILE_URI = /(^|[\s(=\[])file:\/\/(?:\/(?:[A-Za-z]:[\\/])?|[^\/\s,;)}\]"']+[\\/])[^\s,;)}\]"']+/gi;
const QUOTED_ABSOLUTE_PATH = /(["'])((?:[A-Za-z]:[\\/]|\\\\[^\\/\r\n"']+[\\/][^\\/\r\n"']+[\\/]|\/(?!\/))[^"'\r\n]+)\1/g;
const WINDOWS_PATH = /\b[A-Za-z]:[\\/][^\s,;)}\]"']+/g;
// An account name may have spaces ("C:\\Users\\First Last\\file"): everything up to the next separator belongs to the path.
const WINDOWS_HOME = /\b[A-Za-z]:[\\/]Users[\\/][^\\/\r\n"'<>|:*?]{1,64}[\\/][^\s,;)}\]"']*/gi;
const UNC_PATH = /\\\\[^\\/\s]+[\\/][^\s,;)}\]"']+/g;
const POSIX_PATH = /(^|[\s(=\[])(\/(?!\/)[^\s,;)}\]"']+)/g;
// Necessary-condition pre-filters avoid running full backtracking patterns on ordinary game identifiers.
const CREDENTIAL_OR_PROMPT_HINT = /(?:authorization|api[_-]?key|access[_-]?token|refresh[_-]?token|client[_-]?secret|secret|password|token|credential|oauth|launcher[_-]?account|account[_-]?data|bearer|prompt)/i;
const CONTROL_CHARS = /[\u0000-\u001f\u007f]/;
const SENSITIVE_KEY_REGEX = /(?:^|_)(?:authorization|api_key|access_token|refresh_token|client_secret|secret|password|token|credentials?|oauth)(?:_|$)/;
const OPERATIONAL_TOKEN_INT_REGEX = /^(?:(?:input|output|prompt|completion|cached|reasoning|total)_tokens?(?:_count)?|tokens?_count|token_(?:bucket|budget|limit|usage|remaining))$/;
const TOKEN_CATEGORIES = new Set(['input', 'output', 'reasoning', 'cached', 'cacheWrite']);
const MAX_KEY_CACHE = 4_096;
const SENSITIVE_KEY_CACHE = new Map();
const OPERATIONAL_KIND_CACHE = new Map();
/**
 * The mark of data the protocol check itself built: plain data, frozen all the way down, so no Proxy, getter or symbol key.
 * The mark is a private field on the object. Only freezeTrustedData can set it: text, copies, clones, wrappers and objects
 * that inherit from a marked one never carry it. A collection of marked objects would hold the event loop each time it had
 * to grow: with 16 bots, one WeakSet of every object in every message held it for 70 to 270 ms at a time.
 */
class TrustedMark extends class { constructor(value) { return value; } } {
	#trusted;
	static on(value) { return #trusted in value; }
}

/** Freezes `value`, whose children are already frozen and trusted, and marks it. Marked first: a frozen object may refuse new fields. */
export function freezeTrustedData(value) {
	if (!TrustedMark.on(value)) new TrustedMark(value);
	return Object.freeze(value);
}

export function isTrustedFrozenData(value) {
	return value !== null && typeof value === 'object' && TrustedMark.on(value);
}

function isAllDigits(value) {
	const len = value.length;
	if (len === 0) return false;
	for (let i = 0; i < len; i += 1) {
		const code = value.charCodeAt(i);
		if (code < 48 || code > 57) return false;
	}
	return true;
}

export function isSensitiveDiagnosticKey(value) {
	if (typeof value !== 'string') return false;
	if (isAllDigits(value)) return false;
	const cached = SENSITIVE_KEY_CACHE.get(value);
	if (cached !== undefined) return cached;
	const normalized = normalizeDiagnosticKey(value);
	const result = operationalTokenMetricKindNormalized(normalized) !== null
		|| SENSITIVE_KEY_REGEX.test(normalized)
		|| normalized === 'tokens'
		|| normalized === 'launcher_account'
		|| normalized === 'launcheraccount'
		|| normalized === 'account_data'
		|| normalized === 'accountdata';
	if (SENSITIVE_KEY_CACHE.size >= MAX_KEY_CACHE) SENSITIVE_KEY_CACHE.clear();
	SENSITIVE_KEY_CACHE.set(value, result);
	return result;
}

export function sanitizeDiagnosticText(value, options = {}) {
	return sanitizeText(value, options, { rescan: true });
}

/** Same as sanitizeDiagnosticText when the caller already ran rememberEnvironmentCredentials() for this batch. */
export function sanitizeDiagnosticTextScanned(value, options = {}) {
	return sanitizeText(value, options, { rescan: false });
}

/** sanitizeDiagnosticText; without rescan, the caller has already remembered the environment's credentials. */
function sanitizeText(value, { maxBytes = 2_048, redactPaths = true, preserveWhitespace = false, redactPrompts = true } = {}, { rescan = false } = {}) {
	if (!Number.isSafeInteger(maxBytes) || maxBytes < 0) throw new TypeError('maxBytes must be a nonnegative safe integer');
	let text;
	try { text = typeof value === 'string' ? value : String(value ?? ''); } catch { text = '[unavailable]'; }
	// Scan after the conversion: a value's own toString can still change the environment.
	if (rescan) rememberEnvironmentCredentials();
	text = redactRememberedCredentials(text);
	if (text.length >= 7 && CREDENTIAL_OR_PROMPT_HINT.test(text)) {
		text = text
			.replace(AUTHORIZATION, (_match, prefix, scheme) => `${prefix}${scheme} ${DIAGNOSTIC_REDACTED}`)
			.replace(BEARER, (_match, scheme) => `${scheme} ${DIAGNOSTIC_REDACTED}`)
			.replace(QUOTED_ASSIGNMENT, redactQuotedSensitiveAssignment)
			.replace(BARE_ASSIGNMENT, redactBareSensitiveAssignment);
		if (redactPrompts) text = text.replace(RAW_PROMPT, DIAGNOSTIC_REDACTED);
	}
	if (redactPaths) {
		const hasSlash = text.indexOf('/') !== -1;
		const hasBackslash = text.indexOf('\\') !== -1;
		if (hasSlash || hasBackslash) {
			if (hasSlash && text.includes('://')) {
				text = text
					.replace(QUOTED_FILE_URI, '[location redacted]')
					.replace(FILE_URI, (_match, prefix) => `${prefix}[location redacted]`);
			}
			if (text.indexOf('"') !== -1 || text.indexOf("'") !== -1) {
				text = text.replace(QUOTED_ABSOLUTE_PATH, '[location redacted]');
			}
			if (hasBackslash) text = text.replace(UNC_PATH, '[location redacted]');
			if (text.indexOf(':') !== -1) text = text.replace(WINDOWS_HOME, '[location redacted]').replace(WINDOWS_PATH, '[location redacted]');
			if (hasSlash) text = text.replace(POSIX_PATH, (_match, prefix) => `${prefix}[location redacted]`);
		}
	}
	if (!preserveWhitespace) {
		if (CONTROL_CHARS.test(text)) text = text.replace(/[\u0000-\u001f\u007f]+/g, ' ').trim();
		else if (text.length > 0 && (text.charCodeAt(0) <= 0x20 || text.charCodeAt(text.length - 1) <= 0x20 || text.charCodeAt(0) >= 0xa0 || text.charCodeAt(text.length - 1) >= 0xa0)) text = text.trim();
	}
	return truncateDiagnosticUtf8(text, maxBytes);
}

export function sanitizeDiagnosticValue(value, {
	maxDepth = 8,
	maxEntries = 64,
	maxNodes = 512,
	maxStringBytes = 2_048,
	redactPaths = true,
	preserveWhitespace = false,
	redactPrompts = true,
	rescanEnv = true,
} = {}) {
	// The environment cannot change during this walk, so scan it once rather than once per string.
	if (rescanEnv) rememberEnvironmentCredentials();
	const textOptions = { maxBytes: maxStringBytes, redactPaths, preserveWhitespace, redactPrompts };
	const noRescan = { rescan: false };
	const seen = new WeakSet();
	let nodes = 0;
	const visit = (input, depth, key = null, trusted = false) => {
		if (key !== null && isSensitiveDiagnosticKey(key) && !isOperationalTokenMetric(key, input)) return DIAGNOSTIC_REDACTED;
		const type = typeof input;
		if (type === 'string') return sanitizeText(input, textOptions, noRescan);
		if (input === null || type === 'boolean' || type === 'number') return input;
		if (type !== 'object') return DIAGNOSTIC_UNSAFE;
		if (depth > maxDepth || nodes >= maxNodes) return '[BOUNDED]';
		nodes += 1;
		const isTrusted = trusted || isTrustedFrozenData(input);
		if (isTrusted) {
			if (seen.has(input)) return '[CIRCULAR]';
			seen.add(input);
			if (Array.isArray(input)) {
				const limit = input.length < maxEntries ? input.length : maxEntries;
				const output = new Array(limit);
				for (let i = 0; i < limit; i += 1) {
					output[i] = visit(input[i], depth + 1, null, true);
				}
				return output;
			}
			const keys = Object.keys(input);
			const limit = keys.length < maxEntries ? keys.length : maxEntries;
			const output = Object.create(null);
			for (let i = 0; i < limit; i += 1) {
				const property = keys[i];
				output[property] = visit(input[property], depth + 1, property, true);
			}
			return output;
		}
		if (nodeTypes.isProxy(input)) return DIAGNOSTIC_UNSAFE;
		if (seen.has(input)) return '[CIRCULAR]';
		seen.add(input);
		let keys;
		try { keys = Reflect.ownKeys(input); } catch { return DIAGNOSTIC_UNSAFE; }
		const output = Array.isArray(input) ? [] : Object.create(null);
		let entries = 0;
		for (let i = 0; i < keys.length; i += 1) {
			const property = keys[i];
			if (typeof property !== 'string') continue;
			if (entries >= maxEntries) break;
			let descriptor;
			try { descriptor = Object.getOwnPropertyDescriptor(input, property); } catch { continue; }
			if (!descriptor?.enumerable || !Object.hasOwn(descriptor, 'value')) continue;
			entries += 1;
			output[property] = visit(descriptor.value, depth + 1, property, false);
		}
		return output;
	};
	return visit(value, 0, null, false);
}

export function sanitizeDiagnosticErrorMessage(error, {
	fallback = 'unknown error',
	maxBytes = 2_048,
	redactPaths = true,
} = {}) {
	const direct = typeof error === 'string' || typeof error === 'number' || typeof error === 'boolean'
		? error
		: ownDataProperty(error, 'message');
	return sanitizeDiagnosticText(direct ?? fallback, { maxBytes, redactPaths });
}

export function sanitizeDiagnosticErrorStack(error, {
	fallback = 'unknown error',
	maxBytes = 4_096,
	redactPaths = true,
} = {}) {
	const stack = ownDataProperty(error, 'stack');
	if (typeof stack === 'string') return sanitizeDiagnosticText(stack, { maxBytes, redactPaths });
	return sanitizeDiagnosticErrorMessage(error, { fallback, maxBytes, redactPaths });
}

export function sanitizeDiagnosticErrorCode(error, { fallback = 'UNKNOWN', maxBytes = 128 } = {}) {
	return sanitizeDiagnosticCode(ownDataProperty(error, 'code'), { fallback, maxBytes });
}

export function sanitizeDiagnosticCode(value, { fallback = 'UNKNOWN', maxBytes = 128 } = {}) {
	if (typeof fallback !== 'string' || !/^[A-Z][A-Z0-9_:-]*$/.test(fallback)) throw new TypeError('diagnostic error code fallback must be an uppercase code');
	if (!Number.isSafeInteger(maxBytes) || maxBytes < 1) throw new TypeError('diagnostic error code maxBytes must be a positive safe integer');
	if (typeof value !== 'string' || redactCredentialText(value) !== value || !/^[A-Z][A-Z0-9_:-]*$/.test(value) || Buffer.byteLength(value, 'utf8') > maxBytes) return fallback;
	return value;
}

function ownDataProperty(value, property) {
	if (value === null || (typeof value !== 'object' && typeof value !== 'function') || nodeTypes.isProxy(value)) return undefined;
	let descriptor;
	try { descriptor = Object.getOwnPropertyDescriptor(value, property); } catch { return undefined; }
	return descriptor !== undefined && Object.hasOwn(descriptor, 'value') ? descriptor.value : undefined;
}

export function isOperationalTokenMetric(key, value) {
	const kind = operationalTokenMetricKind(key);
	if (kind === null) return false;
	if (kind === 'latency') return typeof value === 'number' && Number.isFinite(value) && value >= 0 && value <= Number.MAX_SAFE_INTEGER;
	if (kind === 'integer') return Number.isSafeInteger(value) && value >= 0;
	if (value === null || typeof value !== 'object' || Array.isArray(value) || nodeTypes.isProxy(value)) return false;
	let keys;
	try { keys = Reflect.ownKeys(value); } catch { return false; }
	const categories = TOKEN_CATEGORIES;
	for (const category of keys) {
		if (typeof category !== 'string' || !categories.has(category)) return false;
		let descriptor;
		try { descriptor = Object.getOwnPropertyDescriptor(value, category); } catch { return false; }
		if (!descriptor?.enumerable || !Object.hasOwn(descriptor, 'value')) return false;
		const count = descriptor.value;
		if (count !== null && !(Number.isSafeInteger(count) && count >= 0)) return false;
	}
	return true;
}

function operationalTokenMetricKindNormalized(normalized) {
	if (normalized === 'tokens') return 'object';
	if (normalized === 'token_latency_ms') return 'latency';
	if (OPERATIONAL_TOKEN_INT_REGEX.test(normalized)) return 'integer';
	return null;
}

function operationalTokenMetricKind(key) {
	if (typeof key !== 'string') return null;
	const cached = OPERATIONAL_KIND_CACHE.get(key);
	if (cached !== undefined) return cached;
	const kind = operationalTokenMetricKindNormalized(normalizeDiagnosticKey(key));
	if (OPERATIONAL_KIND_CACHE.size >= MAX_KEY_CACHE) OPERATIONAL_KIND_CACHE.clear();
	OPERATIONAL_KIND_CACHE.set(key, kind);
	return kind;
}

function normalizeDiagnosticKey(value) {
	return value
		.replace(/([a-z0-9])([A-Z])/g, '$1_$2')
		.replace(/[\s-]+/g, '_')
		.toLowerCase();
}

export function truncateDiagnosticUtf8(value, maxBytes) {
	if (value.length * 3 <= maxBytes) return value;
	if (Buffer.byteLength(value, 'utf8') <= maxBytes) return value;
	return Buffer.from(value, 'utf8').subarray(0, maxBytes).toString('utf8').replace(/\uFFFD$/u, '');
}

function redactQuotedSensitiveAssignment(match, quote, key, separator, rawValue) {
	if (!isSensitiveDiagnosticKey(key)) return match;
	if (isOperationalTokenTextMetric(key, rawValue)) return match;
	const valueQuote = rawValue[0] === '"' || rawValue[0] === "'" ? rawValue[0] : '';
	return `${quote}${key}${quote}${separator}${valueQuote}${DIAGNOSTIC_REDACTED}${valueQuote}`;
}

function redactBareSensitiveAssignment(match, key, separator, rawValue) {
	if (!isSensitiveDiagnosticKey(key)) return match;
	if (isOperationalTokenTextMetric(key, rawValue)) return match;
	const valueQuote = rawValue[0] === '"' || rawValue[0] === "'" ? rawValue[0] : '';
	return `${key}${separator}${valueQuote}${DIAGNOSTIC_REDACTED}${valueQuote}`;
}

function isOperationalTokenTextMetric(key, rawValue) {
	if (typeof rawValue !== 'string' || /^['"]/.test(rawValue)) return false;
	const kind = operationalTokenMetricKind(key);
	if (kind === 'integer') {
		if (!/^(?:0|[1-9]\d*)$/.test(rawValue)) return false;
		return isOperationalTokenMetric(key, Number(rawValue));
	}
	if (kind === 'latency') {
		if (!/^(?:0|[1-9]\d*)(?:\.\d+)?$/.test(rawValue)) return false;
		return isOperationalTokenMetric(key, Number(rawValue));
	}
	return false;
}
