#!/usr/bin/env node
// Computes a short SHA-256 key for Gradle dependency caches scoped to one Minecraft target (or "all"),
// ignoring mod_version bumps in gradle.properties so releasing a version does not invalidate every cache.
import { createHash } from 'node:crypto';
import { existsSync, readFileSync } from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const COMMON_FILES = [
	'build.gradle',
	'voice-addon/build.gradle',
	'settings.gradle',
	'gradle/wrapper/gradle-wrapper.properties',
	'gradle/verification-metadata.xml',
];

const ALL_TARGETS = ['26.1', '26.2', '26.3', '26.4'];

function targetFiles(target) {
	if (target === '26.3') return ['gradle.lockfile', 'voice-addon/gradle.lockfile'];
	return [
		`gradle/mc/${target}.properties`,
		`gradle/locks/${target}/mineagen.lockfile`,
		`gradle/locks/${target}/voice-addon.lockfile`,
	];
}

export function computeGradleCacheKey(root, target = '26.3') {
	const targets = target === 'all' ? ALL_TARGETS : [target];
	if (!targets.every((item) => ALL_TARGETS.includes(item))) {
		throw new Error(`Unknown Minecraft target for cache key: ${target}`);
	}
	const files = [...COMMON_FILES, ...targets.flatMap(targetFiles)].sort();
	const hash = createHash('sha256');
	hash.update(`target=${target}\n`);

	const propsPath = path.join(root, 'gradle.properties');
	const props = readFileSync(propsPath, 'utf8')
		.replace(/\r\n/g, '\n')
		.split('\n')
		.filter((line) => !/^\s*mod_version\s*=/.test(line))
		.join('\n');
	hash.update('--- gradle.properties ---\n');
	hash.update(props);
	hash.update('\n');

	for (const rel of files) {
		const full = path.join(root, rel);
		if (!existsSync(full)) continue;
		hash.update(`--- ${rel} ---\n`);
		hash.update(readFileSync(full, 'utf8').replace(/\r\n/g, '\n'));
		hash.update('\n');
	}
	return hash.digest('hex').slice(0, 32);
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
	const target = process.argv[2] ?? '26.3';
	const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
	process.stdout.write(`${computeGradleCacheKey(root, target)}\n`);
}
