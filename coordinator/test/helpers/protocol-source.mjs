import { readFileSync, readdirSync } from 'node:fs';

const SRC = new URL('../../src/', import.meta.url);

/** The files the protocol's code is in: protocol-v2.mjs only passes their names on. */
export const PROTOCOL_FILES = Object.freeze(readdirSync(SRC).filter((name) => /^protocol-[a-z0-9]+\.mjs$/.test(name)).sort());

/** All of the protocol's code as one module's text, for tests that read the code itself. */
export function protocolSource() {
	return PROTOCOL_FILES.map((name) => readFileSync(new URL(name, SRC), 'utf8')
		.replace(/^(?:import|export) (?:[^;'{}]*|[^;'{}]*\{[^}]*\}) from '[^']+';$/gm, '')
		.replace(/^import '[^']+';$/gm, '')).join('\n');
}
