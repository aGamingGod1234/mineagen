#!/usr/bin/env node
import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { javaSuites } from './coverage.mjs';

const expected = new Set(javaSuites);

// Read one --console=plain Gradle invocation. Parallel suites can finish in any
// order, but every result must precede the total printed after the workers join.
export function javaResults(log) {
	const missing = new Set(expected);
	let started = false, built = false, assertions = 0, core = 0;
	for (const line of log.split(/\r?\n/)) {
		if (/^> Task :verifyCore(?: |$)/.test(line)) {
			if (started || line !== '> Task :verifyCore') throw new Error('Expected one executed verifyCore task');
			started = true;
		} else if (line.startsWith('PASS: Java suite ')) {
			const result = /^PASS: Java suite (\w+) ([1-9]\d*)$/.exec(line);
			if (!started || core || !result || Number(result[2]) > 2147483647) throw new Error('Invalid suite result: ' + line);
			const [, name, count] = result;
			if (!missing.delete(name)) throw new Error('Unexpected or repeated Java suite: ' + name);
			assertions += Number(count);
		} else if (/^PASS: .*protocol and core assertions/.test(line)) {
			const result = /^PASS: ([1-9]\d*) protocol and core assertions$/.exec(line);
			if (!started || core || !result || Number(result[1]) > 2147483647) throw new Error('Invalid core result: ' + line);
			core = Number(result[1]);
		} else if (/^BUILD (SUCCESSFUL|FAILED)\b/.test(line)) {
			if (built || !core || !line.startsWith('BUILD SUCCESSFUL')) throw new Error('Expected one successful build after verifyCore');
			built = true;
		}
	}
	if (!built) throw new Error('Missing successful Gradle build and verifyCore result');
	if (missing.size) throw new Error('Missing Java suite results: ' + [...missing].join(', '));
	if (!assertions || assertions > core) throw new Error('Java suite counts inconsistent with core total');
	return { suites: expected.size, assertions, core };
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
	if (process.argv.length !== 3) throw new Error('Usage: node scripts/architecture/java-results.mjs <gradle-log>');
	const { suites, assertions, core } = javaResults(readFileSync(process.argv[2], 'utf8'));
	console.log(`${suites} Java gameplay suites passed and reported ${assertions} of ${core} core checks.`);
	console.log('PASS: Java architecture checks');
}
