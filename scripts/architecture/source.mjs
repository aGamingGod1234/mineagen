import { execFileSync } from 'node:child_process';
import { readFileSync, readdirSync } from 'node:fs';
import { createRequire } from 'node:module';
import { basename, posix, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { COORDINATOR_RUNTIME_INCLUDES } from '../ci-changes.mjs';

export const root = fileURLToPath(new URL('../../', import.meta.url));
const { parse } = createRequire(new URL('../../coordinator/package.json', import.meta.url))('acorn');
const verificationMain = 'src/test/java/dev/agaminggod/mineagen/verification/VerificationMain.java';

export function sources() {
	const result = new Set();
	function walk(dir) {
		for (const entry of readdirSync(resolve(root, dir), { withFileTypes: true })) {
			const file = dir + '/' + entry.name;
			if (entry.isDirectory()) {
				if (dir.endsWith('/resources') && ['assets', 'META-INF'].includes(entry.name)) continue;
				walk(file);
			} else if (!entry.isFile()) throw new Error('Expected regular source file ' + file);
			else if (!file.endsWith('.pyc')) result.add(file);
		}
	}
	for (const dir of ['coordinator/src', 'coordinator/config', 'src/main/java', 'src/client/java', 'src/compat',
		'voice-addon/src/main/java', 'src/main/resources', 'src/client/resources', 'voice-addon/src/main/resources']) walk(dir);
	// The ship list also contains the command-line reader and package manifests.
	for (const item of COORDINATOR_RUNTIME_INCLUDES) {
		if (!item.includes('*')) result.add('coordinator/' + item);
	}
	return result;
}

const identifier = node => node?.type === 'PrivateIdentifier' ? '#' + node.name : node?.name ?? node?.value;
const literal = node => node?.type === 'Literal' && typeof node.value === 'string' ? node.value : undefined;

// Only declarations and executable syntax count. Mentions in comments, examples
// and trace messages cannot stand in for a handler.
export function parseModule(source) {
	return parse(source, { sourceType: 'module', ecmaVersion: 'latest' });
}

export function javascript(source) {
	const program = parseModule(source);
	const declared = new Set(), imports = new Set(), send = new Set(), receive = new Set(), calls = new Set();
	const mark = (group, method, type) => {
		if (method && type) group.add(method + ':' + type);
	};
	function visit(node, method = null, loop = null) {
		if (!node?.type) return;
		if (node.type === 'ImportDeclaration' || node.type.startsWith('Export') && node.source)
			imports.add(node.source.value);
		if (!method) {
			if (node.type === 'MethodDefinition') method = identifier(node.key);
			else if (node.type === 'FunctionDeclaration') method = identifier(node.id);
			else if (node.type === 'VariableDeclarator' && ['ArrowFunctionExpression', 'FunctionExpression'].includes(node.init?.type))
				method = identifier(node.id);
			if (method) declared.add(method);
		}
		if (node.type === 'ForOfStatement' && node.right.type === 'ArrayExpression')
			loop = { variable: node.left.declarations?.[0]?.id.name, values: node.right.elements.map(literal) };
		if (node.type === 'CallExpression') {
			const call = identifier(node.callee.property ?? node.callee);
			const [first, second] = node.arguments;
			mark(calls, method, call);
			const receiver = node.callee.object;
			if (call === 'send' && (receiver?.type === 'ThisExpression' || ['#bridge', 'bridge'].includes(identifier(receiver?.property))))
				mark(send, method, literal(first));
			if (call === '#sendForEpoch' || call === '#send') mark(send, method, literal(second));
			if (call === 'createProtocolV2Envelope' && first?.type === 'ObjectExpression') {
				const type = first.properties.find(prop => identifier(prop.key) === 'type');
				mark(send, method, literal(type?.value));
			}
			if (call === '#listen' && ['ArrowFunctionExpression', 'FunctionExpression'].includes(second?.type)) {
				mark(receive, method, literal(first));
				if (loop?.variable && first.name === loop.variable)
					for (const key of loop.values) mark(receive, method, key);
			}
		}
		// The challenge/hello exchange and registry are handled before the normal listener loop.
		if (node.type === 'BinaryExpression' && ['===', '!=='].includes(node.operator)
			&& identifier(node.left.property) === 'type' && identifier(node.left.object) === 'envelope')
			mark(receive, method, literal(node.right));
		for (const value of Object.values(node)) {
			if (Array.isArray(value)) for (const child of value) visit(child, method, loop);
			else if (value?.type) visit(value, method, loop);
		}
	}
	visit(program);
	return { declared, imports, send, receive, calls };
}

export function java(files) {
	const index = new Map(files.map(file => [file, { declared: new Set(), send: new Set(), receive: new Set(), allowed: new Set(),
		verification: new Set(), entry: new Set() }]));
	const result = execFileSync('java', ['-Xmx384m', 'scripts/architecture/ArchitectureIndex.java', ...files],
		{ cwd: root, encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'], maxBuffer: 8 * 1024 * 1024 });
	for (const row of result.trimEnd().split(/\r?\n/)) {
		const [kind, file, method, name] = row.split('\t');
		if (!index.get(file)?.[kind] || !name) throw new Error('Invalid compiler output ' + row);
		if (kind === 'verification' && index.get(file).verification.has(name)) throw new Error('Duplicate Java registration ' + name);
		index.get(file)[kind].add(kind === 'send' || kind === 'receive' ? method + ':' + name : name);
	}
	return index;
}

export function readIndex(files, split) {
	// Parse the Java sites used by the graph. verifyCore compiles the production sources.
	const javaSites = ['MultiplexedServerBridge.java', 'BridgeEnvelopeCodec.java', 'AgentServerRuntime.java'];
	const selected = [...files].filter(f => f.endsWith('.java') && (split.has(f) || javaSites.includes(basename(f))));
	const index = java([...selected, verificationMain]);
	for (const file of files) {
		if (!file.endsWith('.mjs')) continue;
		try { index.set(file, javascript(readFileSync(resolve(root, file), 'utf8'))); }
		catch (error) { throw new Error(file + ' failed to parse: ' + error.message, { cause: error }); }
	}
	return index;
}

export function reachable(index, entry = 'coordinator/src/dynamic-main.mjs') {
	const seen = new Set([entry]);
	for (const file of seen) {
		const unit = index.get(file);
		if (!unit) throw new Error('Missing runtime module ' + file);
		for (const source of unit.imports) {
			if (source.startsWith('.') && source.endsWith('.mjs')) seen.add(posix.join(posix.dirname(file), source));
		}
	}
	return seen;
}

export function verification(index) {
	const unit = index.get(verificationMain);
	if (!unit?.entry.has('verifyAll')) throw new Error('VerificationMain must run verifyAll');
	return unit.verification;
}
