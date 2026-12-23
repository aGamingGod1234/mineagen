import { readFileSync } from 'node:fs';
import { inspect } from 'node:util';
import { resolve, relative } from 'node:path';
import { run } from 'node:test';
import { parseModule, root } from './source.mjs';

// A literal return value, even false, cannot fail a node:test callback. Only
// reject obvious placeholders. Calls to helpers can perform checks or throw.
function inert(value) {
	if (!value || value.type === 'Literal') return true;
	if (value.type === 'Identifier') return value.name === 'undefined';
	if (value.type === 'TemplateLiteral') return value.expressions.every(inert);
	if (value.type === 'ArrayExpression') return value.elements.every(inert);
	if (value.type === 'ObjectExpression') return value.properties.length === 0;
	if (value.type === 'AwaitExpression' || value.type === 'UnaryExpression') return inert(value.argument);
	return false;
}

function emptyCallback(callback) {
	if (!callback || ['Literal', 'TemplateLiteral', 'ObjectExpression'].includes(callback.type)) return true;
	if (!['ArrowFunctionExpression', 'FunctionExpression'].includes(callback.type)) return false;
	if (callback.body.type !== 'BlockStatement') return inert(callback.body);
	for (const statement of callback.body.body) {
		if (statement.type === 'EmptyStatement') continue;
		if (statement.type === 'ExpressionStatement' && inert(statement.expression)) continue;
		if (statement.type === 'ReturnStatement') return inert(statement.argument);
		return false;
	}
	return true;
}

export function checkBodies(source, file) {
	const program = parseModule(source);
	const names = new Set();
	for (const node of program.body) {
		if (node.type !== 'ImportDeclaration' || node.source.value !== 'node:test') continue;
		for (const item of node.specifiers) {
			if (item.type === 'ImportDefaultSpecifier' || ['test', 'it'].includes(item.imported?.name))
				names.add(item.local.name);
		}
	}
	function visit(node) {
		if (!node?.type) return;
		if (node.type === 'CallExpression' && names.has(node.callee.name)) {
			if (emptyCallback(node.arguments.at(-1)))
				throw new Error('Empty test in ' + relative(root, file) + ' at ' + source.slice(0, node.start).split('\n').length);
		}
		for (const value of Object.values(node)) {
			if (Array.isArray(value)) value.forEach(visit);
			else if (value?.type) visit(value);
		}
	}
	visit(program);
}

const flagged = flag => flag === true || typeof flag === 'string';

export async function behavior(files, events) {
	if (!events) {
		for (const file of files.keys()) checkBodies(readFileSync(file, 'utf8'), file);
		events = run({ files: [...files.keys()], concurrency: 3, timeout: 120_000 });
	}
	const counts = new Map(), missing = new Set(files.keys());
	const problems = [];
	let passed = 0, summary;
	for await (const { type, data } of events) {
		if (type === 'test:summary' && !data.file) {
			if (summary) problems.push('Repeated final test summary');
			summary = data;
			continue;
		}
		if (type === 'test:fail') {
			problems.push(data.name + '\n' + inspect(data.details?.error, { depth: 3, maxStringLength: 2000 }));
			continue;
		}
		if (type !== 'test:pass') continue;
		if (flagged(data.skip) || flagged(data.todo)) {
			problems.push('Required test skipped or marked TODO: ' + data.name);
			continue;
		}
		// Node treats an empty file as a successful test named after that file.
		if (!data.file || data.details?.type === 'suite' || resolve(data.name) === resolve(data.file)) continue;
		const file = resolve(data.file);
		if (files.has(file)) {
			missing.delete(file);
			const area = files.get(file);
			counts.set(area, 1 + (counts.get(area) ?? 0));
		}
		passed++;
	}
	for (const file of missing) problems.push('No passing tests in ' + relative(root, file));
	const total = summary?.counts;
	if (summary?.success !== true || !passed || total?.tests !== passed || total.passed !== passed ||
		['failed', 'cancelled', 'skipped', 'todo'].some(key => total[key] !== 0))
		problems.push('Incomplete or inconsistent test summary ' + inspect(total));
	if (problems.length) throw new Error(problems.join('\n'));
	return { counts, passed };
}
