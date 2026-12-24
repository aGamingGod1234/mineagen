import fs from 'node:fs';
import path from 'node:path';
import { parse } from 'acorn';

const BLOCKING_MODULE = /^(?:node:)?(?:fs|child_process|zlib|crypto)$/;
const FUNCTION = new Set(['FunctionDeclaration', 'FunctionExpression', 'ArrowFunctionExpression']);

/**
 * Every place in one source text that names a call which holds the whole thread until it is done: a `…Sync` function of
 * Node's own modules, however it is imported, renamed or handed on, `Atomics.wait` and `process.getBuiltinModule`.
 * Answers "function > call", the function being the outermost named one, `(load)` for code that runs when the file loads.
 */
export function syncCalls(source) {
	const found = new Set();
	const locals = new Map(); // what a file calls it -> its own name
	const modules = new Set(); // names that stand for a whole module
	const tree = parse(source, { ecmaVersion: 'latest', sourceType: 'module', allowHashBang: true });
	for (const node of tree.body) {
		if (node.type !== 'ImportDeclaration' || !BLOCKING_MODULE.test(node.source.value)) continue;
		for (const each of node.specifiers) {
			if (each.type !== 'ImportSpecifier') modules.add(each.local.name);
			else if (/Sync$/.test(each.imported.name)) locals.set(each.local.name, each.imported.name);
		}
	}
	const visit = (node, place, parent, key) => {
		if (node === null || typeof node !== 'object') return;
		if (Array.isArray(node)) { for (const each of node) visit(each, place, parent, key); return; }
		if (typeof node.type !== 'string' || node.type === 'ImportDeclaration') return;
		if (node.type === 'Identifier' && locals.has(node.name)) {
			const names = parent.type === 'MemberExpression' && key === 'property' && !parent.computed
				|| parent.type === 'Property' && key === 'key' && !parent.computed && !parent.shorthand;
			if (!names) found.add(`${place} > ${locals.get(node.name)}`);
		}
		if (node.type === 'MemberExpression') {
			const name = node.computed ? node.property.value : node.property.name;
			if (node.object.type === 'Identifier') {
				if (modules.has(node.object.name) && (typeof name !== 'string' || /Sync$/.test(name))) found.add(`${place} > ${name ?? '[any]'}`);
				if (node.object.name === 'Atomics' && name === 'wait') found.add(`${place} > Atomics.wait`);
				if (node.object.name === 'process' && name === 'getBuiltinModule') found.add(`${place} > getBuiltinModule`);
			}
		}
		if (node.type === 'VariableDeclarator' && node.init?.type === 'Identifier' && modules.has(node.init.name)) {
			for (const each of node.id.properties ?? []) if (/Sync$/.test(each.key?.name)) found.add(`${place} > ${each.key.name}`);
		}
		let inside = place;
		if (place === '(load)') {
			const named = node.type === 'FunctionDeclaration' ? node.id?.name
				: node.type === 'MethodDefinition' ? (node.key.type === 'PrivateIdentifier' ? `#${node.key.name}` : node.key.name)
				: node.type === 'Property' && FUNCTION.has(node.value.type) ? node.key.name
				: node.type === 'VariableDeclarator' && FUNCTION.has(node.init?.type) ? node.id.name
				: undefined;
			if (named !== undefined) inside = named;
			else if (FUNCTION.has(node.type)) inside = '(unnamed)';
		}
		for (const [each, child] of Object.entries(node)) if (child !== null && typeof child === 'object') visit(child, inside, node, each);
	};
	visit(tree, '(load)', null, null);
	return [...found];
}

/** The same for a source file and every file it can load, from the folder it stands in, each answer led by its file. */
export function syncCallsFrom(entry) {
	const found = [];
	const directory = path.dirname(entry);
	const files = [entry];
	for (const file of files) {
		const source = fs.readFileSync(file, 'utf8');
		for (const call of syncCalls(source)) found.push(`${path.relative(directory, file).split(path.sep).join('/')}: ${call}`);
		for (const loaded of loads(source)) {
			const next = path.resolve(path.dirname(file), loaded);
			if (!files.includes(next)) files.push(next);
		}
	}
	return { files: files.length, calls: found.sort() };
}

function loads(source) {
	const found = [];
	const visit = (node) => {
		if (node === null || typeof node !== 'object') return;
		if (Array.isArray(node)) { node.forEach(visit); return; }
		if (/^(?:Import|ExportNamed|ExportAll)(?:Declaration|Expression)$/.test(node.type) && /^\..*\.mjs$/.test(node.source?.value)) found.push(node.source.value);
		Object.values(node).forEach(visit);
	};
	visit(parse(source, { ecmaVersion: 'latest', sourceType: 'module', allowHashBang: true }));
	return found;
}
