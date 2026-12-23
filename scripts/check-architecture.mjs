#!/usr/bin/env node
// Run from a clean checkout with the coordinator dependencies installed and JDK 25 on PATH.
import systems from '../docs/architecture/systems.json' with { type: 'json' };
import routes from './architecture/messages.json' with { type: 'json' };
import { readIndex, sources } from './architecture/source.mjs';
import { connected, handoffs, messages, owners, suites } from './architecture/checks.mjs';
import { behavior } from './architecture/behavior.mjs';
import { coverage } from './architecture/coverage.mjs';

const files = sources();
const graph = owners(systems, files);
const index = readIndex(files, graph.split);
const active = connected(graph, index);
console.log(`Mapped ${files.size} files to ${systems.length} systems. ${active} modules reachable from the coordinator.`);
console.log(`Checked ${messages(index, routes)} directed message types, ${routes.length} paths and ${handoffs(index)} internal calls.`);
const selected = suites(index);
const result = await behavior(selected.files);
for (const [area, { question, systems }] of Object.entries(coverage)) {
	console.log(area + ' | ' + question);
	for (const [key, { node = [], java = [] }] of Object.entries(systems)) {
		const id = area + '.' + key;
		const passed = result.counts.get(id) ?? 0;
		if (node.length && !passed) throw new Error('No behavioral evidence for ' + id);
		console.log(`  ${id} | ${passed} Node tests passed | ${java.length} Java suites registered`);
	}
}
console.log(`${result.passed} tests passed in ${selected.files.size} files. ${selected.java.size} Java suites registered for verifyCore.`);
console.log('PASS: architecture checks');
