// The small checks every message between Minecraft and the coordinator goes through.

import { types as nodeTypes } from 'node:util';
import { markTrustedFrozenData } from './diagnostic-sanitizer.mjs';
import { MAX_IDENTIFIER_LENGTH } from './constants.mjs';

// Only these errors supply a repair that removes schema drift from a private validation copy.
// Missing or mistyped facts, bad numbers/identifiers and oversized arrays never supply a repair.
export const SCHEMA_DRIFT_REPAIRS = new WeakMap();
const EXACT_KEY_SETS = new WeakMap();
const FORBIDDEN_FACT_KEYS = new Set(['__proto__', 'prototype', 'constructor']);

export class ProtocolV2Error extends Error {
	constructor(code, message, options) {
		super(message, options);
		this.name = 'ProtocolV2Error';
		this.code = code;
	}
}

export function observedDetails(value, field, depth = 0) {
	if (depth > 12) throw new ProtocolV2Error('INVALID_PAYLOAD', `${field} exceeds detail depth`);
	if (value === null || typeof value === 'boolean') return value;
	if (typeof value === 'number') return finiteNumber(value, field);
	if (typeof value === 'string') return boundedText(value, field, 8192, 0);
	if (Array.isArray(value)) {
		const arr = boundedArray(value, field, 256);
		const out = new Array(arr.length);
		for (let i = 0; i < arr.length; i += 1) out[i] = observedDetails(arr[i], field, depth + 1);
		return out;
	}
	if (!isPlainObject(value)) throw new ProtocolV2Error('INVALID_PAYLOAD', `${field} must contain bounded JSON facts`);
	const keys = Object.keys(value);
	if (keys.length > 256) throw new ProtocolV2Error('INVALID_PAYLOAD', `${field} must contain bounded JSON facts`);
	const result = {};
	for (let i = 0; i < keys.length; i += 1) {
		const key = keys[i];
		if (FORBIDDEN_FACT_KEYS.has(key) || key.length > 256) throw new ProtocolV2Error('INVALID_PAYLOAD', `${field} contains an invalid fact key`);
		result[key] = observedDetails(value[key], `${field}.${key}`, depth + 1);
	}
	return result;
}

export function deepFreeze(value) {
	if (value === null || typeof value !== 'object' || Object.isFrozen(value)) return value;
	if (Array.isArray(value)) {
		for (let i = 0; i < value.length; i += 1) deepFreeze(value[i]);
	} else {
		const keys = Object.keys(value);
		for (let i = 0; i < keys.length; i += 1) deepFreeze(value[keys[i]]);
	}
	return markTrustedFrozenData(Object.freeze(value));
}

export function schemaDriftError(code, message, discard) {
	const error = new ProtocolV2Error(code, message);
	SCHEMA_DRIFT_REPAIRS.set(error, discard);
	return error;
}

export function exactKeys(value, allowed, required, field) {
	if (!isPlainObject(value)) throw new ProtocolV2Error('INVALID_PAYLOAD', `${field} must be an object`);
	const keys = Object.keys(value);
	let allowedSet = null;
	if (allowed.length > 6) {
		allowedSet = EXACT_KEY_SETS.get(allowed);
		if (allowedSet === undefined) {
			allowedSet = new Set(allowed);
			EXACT_KEY_SETS.set(allowed, allowedSet);
		}
	}
	for (let i = 0; i < keys.length; i += 1) {
		const key = keys[i];
		if (allowedSet !== null ? !allowedSet.has(key) : !allowed.includes(key)) {
			observedDetails({ [key]: value[key] }, field);
			throw schemaDriftError('INVALID_PAYLOAD_FIELD', `Unknown ${field} field '${key}'`, () => { delete value[key]; });
		}
	}
	for (let i = 0; i < required.length; i += 1) {
		const key = required[i];
		if (!Object.hasOwn(value, key)) throw new ProtocolV2Error('MISSING_FIELD', `${field} field '${key}' is required`);
	}
}

export function boundedArray(value, field, maximum) {
	if (!isExactArray(value) || value.length > maximum) throw new ProtocolV2Error('INVALID_PAYLOAD', `${field} must be a dense plain array with at most ${maximum} entries`);
	return value;
}

function isExactArray(value) {
	if (!Array.isArray(value) || nodeTypes.isProxy(value) || Object.getPrototypeOf(value) !== Array.prototype) return false;
	const length = value.length;
	// Every array has own key 'length'; verifying each 0..length-1 is an own plain data element plus ownKeys.length === length + 1
	// proves by pigeonhole that there are no holes, symbol keys, or custom properties.
	if (Reflect.ownKeys(value).length !== length + 1) return false;
	for (let index = 0; index < length; index += 1) {
		const descriptor = Object.getOwnPropertyDescriptor(value, index);
		if (!descriptor || !Object.hasOwn(descriptor, 'value') || !descriptor.enumerable || !descriptor.writable || !descriptor.configurable) return false;
	}
	return true;
}

/** A string cut to `maximum` UTF-16 units with an ellipsis, never splitting a surrogate pair; anything else unchanged. */
export function clipText(value, maximum) {
	if (typeof value !== 'string' || value.length <= maximum) return value;
	let end = maximum - 1;
	if (/[\uD800-\uDBFF]/.test(value[end - 1])) end -= 1;
	return `${value.slice(0, end)}\u2026`;
}

export function boundedText(value, field, maximum, minimum = 1) {
	if (typeof value !== 'string' || value.length < minimum || value.length > maximum || (minimum > 0 && value.trim().length === 0)) throw new ProtocolV2Error('INVALID_PAYLOAD', `${field} must contain ${minimum} to ${maximum} characters`);
	return value;
}

export function boundedCodePointText(value, field, maximum, allowBlank = false) {
	if (typeof value !== 'string') throw new ProtocolV2Error('INVALID_PAYLOAD', `${field} must be a string`);
	// A code point is at most two UTF-16 units, so a longer string cannot fit and is not spread into an array.
	if (value.length > maximum * 2) throw new ProtocolV2Error('INVALID_PAYLOAD', `${field} must contain at most ${maximum} code points`);
	if (!allowBlank && value.trim().length === 0) throw new ProtocolV2Error('INVALID_PAYLOAD', `${field} must not be blank`);
	if (value.length > maximum && [...value].length > maximum) throw new ProtocolV2Error('INVALID_PAYLOAD', `${field} must contain at most ${maximum} code points`);
	return value;
}


export function boolean(value, field) {
	if (typeof value !== 'boolean') throw new ProtocolV2Error('INVALID_PAYLOAD', `${field} must be a boolean`);
	return value;
}

export function nullableIdentifier(value, field) {
	return value === null ? null : requireIdentifier(value, field);
}

export function nullableBoundedText(value, field, maximum) {
	return value === null ? null : boundedText(value, field, maximum);
}

export function nullableNonnegativeInteger(value, field) {
	return value === null ? null : nonnegativeInteger(value, field);
}

export function nullableBoolean(value, field) {
	return value === null ? null : boolean(value, field);
}

export function finiteNumber(value, field) {
	if (typeof value !== 'number' || !Number.isFinite(value)) throw new ProtocolV2Error('INVALID_PAYLOAD', `${field} must be a finite number`);
	return value;
}

export function nullableFiniteNumber(value, field) {
	return value === null ? null : finiteNumber(value, field);
}

export function integer(value, field) {
	if (!Number.isSafeInteger(value)) throw new ProtocolV2Error('INVALID_PAYLOAD', `${field} must be a safe integer`);
	return value;
}

export function nonnegativeInteger(value, field) {
	if (!Number.isSafeInteger(value) || value < 0) throw new ProtocolV2Error('INVALID_PAYLOAD', `${field} must be a nonnegative safe integer`);
	return value;
}

export function effectDuration(value, field) {
	// Vanilla MobEffectInstance uses -1 for infinite effects; finite durations remain ticks.
	return value === -1 ? -1 : nonnegativeInteger(value, field);
}

export function nonnegativeFiniteNumber(value, field) {
	if (!Number.isFinite(value) || value < 0) throw new ProtocolV2Error('INVALID_FIELD', `${field} must be a non-negative finite number`);
	return value;
}

export function withInboundEnvelopeContext(error, value) {
	const original = error instanceof Error
		? error
		: new ProtocolV2Error('PROTOCOL_ERROR', String(error));
	const type = typeof value?.type === 'string' ? boundedDiagnostic(value.type) : typeof value?.type;
	const revisionValue = isPlainObject(value?.payload) ? value.payload.goalRevision : undefined;
	const revision = revisionValue === undefined
		? 'absent'
		: `${typeof revisionValue}:${boundedDiagnostic(JSON.stringify(revisionValue))}`;
	const contextual = new ProtocolV2Error(
		original.code ?? 'PROTOCOL_ERROR',
		`${original.message} [inbound type=${type}, goalRevision=${revision}]`
	);
	contextual.cause = original;
	return contextual;
}

function boundedDiagnostic(value) {
	return String(value).replace(/[\u0000-\u001f\u007f]/g, '?').slice(0, 96);
}

export function revision(value, field) {
	return nonnegativeInteger(value, field);
}

export function requireIdentifier(value, field) {
	return requireText(value, field, MAX_IDENTIFIER_LENGTH);
}

export function requireText(value, field, maximum) {
	if (typeof value !== 'string' || value.length === 0 || value.length > maximum) throw new ProtocolV2Error('INVALID_FIELD', `${field} must be nonblank and at most ${maximum} characters`);
	const first = value.charCodeAt(0);
	if ((first <= 0x20 || first >= 0xa0) && value.trim().length === 0) throw new ProtocolV2Error('INVALID_FIELD', `${field} must be nonblank and at most ${maximum} characters`);
	return value;
}

export function requireTraceId(value) {
	if (typeof value !== 'string' || value.trim().length === 0) throw new ProtocolV2Error('INVALID_FIELD', 'traceId must be nonblank');
	if (Buffer.byteLength(value, 'utf8') > 128) throw new ProtocolV2Error('INVALID_FIELD', 'traceId must be at most 128 UTF-8 bytes');
	if (/[\u0000-\u001f\u007f]/.test(value)) throw new ProtocolV2Error('INVALID_FIELD', 'traceId contains control characters');
	return value;
}

export function positiveInteger(value, field) {
	if (!Number.isSafeInteger(value) || value <= 0) throw new TypeError(`${field} must be a positive safe integer`);
	return value;
}

export function isPlainObject(value) {
	if (value === null || typeof value !== 'object' || Array.isArray(value)) return false;
	const prototype = Object.getPrototypeOf(value);
	return prototype === Object.prototype || prototype === null;
}
