#!/usr/bin/env node
// Breaks one spot of coordinator/src at a time and reports which test file notices.
//   plan OUT SEED PER_FILE FILE_REGEX            which test runs which code, then the list of breaks
//   work OUT WORKER WORKERS DEADLINE COPY        this worker's share, in its own copy of the repository
//   blunt OUT WORKER WORKERS DEADLINE COPY       for each test file, breaks in code it runs until it notices one
import { spawn } from 'node:child_process';
import { appendFileSync, existsSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, rmSync, writeFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../../..');
const acorn = createRequire(path.join(root, 'coordinator/package.json'))('acorn');
const [mode, outArg, ...rest] = process.argv.slice(2);
const out = path.resolve(outArg);
mkdirSync(out, { recursive: true });

function random(seed) {
	let state = seed >>> 0;
	return () => {
		state = (state + 0x6D2B79F5) >>> 0;
		let t = state;
		t = Math.imul(t ^ (t >>> 15), t | 1);
		t ^= t + Math.imul(t ^ (t >>> 7), t | 61);
		return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
	};
}
function shuffle(list, next) {
	for (let i = list.length - 1; i > 0; i -= 1) {
		const j = Math.floor(next() * (i + 1));
		[list[i], list[j]] = [list[j], list[i]];
	}
	return list;
}

const OPPOSITE = { '===': '!==', '!==': '===', '==': '!=', '!=': '==', '<': '>=', '>=': '<', '>': '<=', '<=': '>' };
function breaksOf(file, source) {
	const tree = acorn.parse(source, { ecmaVersion: 'latest', sourceType: 'module', allowHashBang: true, locations: true });
	const found = [];
	const add = (node, start, end, text, op, detail) => found.push({ file, line: node.loc.start.line, at: node.start, start, end, text, op, detail });
	const walk = (node, inFunction) => {
		if (!node || typeof node.type !== 'string') return;
		const inner = inFunction || /Function/.test(node.type);
		if (inFunction) {
			if (node.type === 'BinaryExpression' && OPPOSITE[node.operator]) {
				const gap = source.slice(node.left.end, node.right.start);
				const where = node.left.end + gap.indexOf(node.operator);
				add(node, where, where + node.operator.length, OPPOSITE[node.operator], 'opposite', `${node.operator} turned round`);
			} else if (node.type === 'BinaryExpression' && '-*/'.includes(node.operator)) {
				const where = node.left.end + source.slice(node.left.end, node.right.start).indexOf(node.operator);
				add(node, where, where + 1, { '-': '+', '*': '/', '/': '*' }[node.operator], 'math', `${node.operator} replaced`);
			} else if (node.type === 'LogicalExpression' && node.operator !== '??') {
				const where = node.left.end + source.slice(node.left.end, node.right.start).indexOf(node.operator);
				// "a && b || c" and "a || b && c" keep their meaning of brackets with these two swapped only when bracketed.
				add(node, node.start, node.end, `((${source.slice(node.start, node.left.end)}${source.slice(node.left.end, where)})${node.operator === '&&' ? '||' : '&&'}(${source.slice(where + 2, node.end)}))`, 'and-or', `${node.operator} swapped`);
			} else if (node.type === 'IfStatement' && node.test.type !== 'BinaryExpression') {
				add(node, node.test.start, node.test.end, `!(${source.slice(node.test.start, node.test.end)})`, 'opposite', 'if turned round');
			} else if (node.type === 'Literal' && typeof node.value === 'number' && node.value > 2) {
				add(node, node.start, node.end, `(${node.raw}*2)`, 'number', `${node.raw} doubled`);
			} else if (node.type === 'ReturnStatement' && node.argument?.type === 'Literal' && typeof node.argument.value === 'boolean') {
				add(node, node.argument.start, node.argument.end, String(!node.argument.value), 'answer', `returns ${!node.argument.value}`);
			} else if (node.type === 'ExpressionStatement' && (node.expression.type === 'CallExpression' || node.expression.type === 'AwaitExpression')) {
				add(node, node.start, node.end, ';', 'skip', `left out: ${source.slice(node.start, node.end).replace(/\s+/g, ' ').slice(0, 60)}`);
			}
		}
		for (const [key, value] of Object.entries(node)) {
			if (key === 'loc' || (key === 'key' && !node.computed)) continue;
			if (Array.isArray(value)) value.forEach(child => walk(child, inner));
			else if (value && typeof value.type === 'string') walk(value, inner);
		}
	};
	walk(tree, false);
	return found;
}

// The same selections run-public-suite.mjs leaves out without the private recordings.
const manifest = JSON.parse(readFileSync(path.join(root, 'coordinator/test/private-inputs.json'), 'utf8')).tests;
const titles = manifest.filter(e => e.test !== '*').map(e => e.test.replace(/[.*+?^${}()|[\]\\]/g, '\\$&'));
const skip = titles.length ? ['--test-skip-pattern', `^(?:${titles.join('|')})$`] : [];
const leftOut = new Set(manifest.filter(e => e.test === '*').map(e => path.basename(e.file)));

function run(cwd, testFile, limitMs, env = {}) {
	return new Promise(resolve => {
		const started = Date.now();
		const child = spawn(process.execPath, ['--test', '--test-reporter=tap', '--test-timeout=60000', ...skip, testFile], {
			cwd, detached: true, stdio: ['ignore', 'pipe', 'ignore'],
			env: { ...process.env, ARENA_PRIVATE_INPUTS: '', ...env },
		});
		let said = '';
		let late = false, failed = false;
		const stop = () => { try { process.kill(-child.pid, 'SIGKILL'); } catch { /* gone */ } };
		child.stdout.on('data', chunk => {
			if (said.length < 400_000) said += chunk;
			// The first failure is enough to know; the rest of the file need not play.
			if (!env.NODE_V8_COVERAGE && !failed && /^\s*not ok \d+ - .*\n/m.test(said.slice(-4000 - chunk.length))) { failed = true; stop(); }
		});
		const timer = setTimeout(() => { late = true; stop(); }, limitMs);
		child.on('exit', code => {
			clearTimeout(timer);
			stop();
			const first = /not ok \d+ - (.*)/.exec(said)?.[1] ?? '';
			resolve({ ok: code === 0 && !late && !failed, late, ms: Date.now() - started, first: first.slice(0, 140) });
		});
	});
}
async function pool(items, size, job) {
	let next = 0;
	await Promise.all(Array.from({ length: size }, async () => {
		while (next < items.length) { const i = next++; await job(items[i], i); }
	}));
}

if (mode === 'plan') {
	const [seed, perFile, wanted, onlyTests, again] = [Number(rest[0]), Number(rest[1]), new RegExp(rest[2]), new RegExp(rest[3] || '.'), rest[4]];
	// AGAIN: a list of earlier breaks (file, start, text) to play once more, instead of a fresh draw.
	const key = b => `${b.file}|${b.start}|${b.text.slice(0, 120)}`;
	const repeat = again && new Set(readFileSync(path.join(root, again), 'utf8').trim().split('\n'));
	const coordinator = path.join(root, 'coordinator');
	const src = path.join(coordinator, 'src');
	const all = [];
	for (const name of readdirSync(src, { recursive: true }).filter(n => n.endsWith('.mjs')).sort())
		all.push(...breaksOf(name, readFileSync(path.join(src, name), 'utf8')));
	const byFile = Map.groupBy(all.map((b, i) => ({ ...b, i })), b => b.file);
	const tests = readdirSync(path.join(coordinator, 'test')).filter(n => n.endsWith('.test.mjs') && !leftOut.has(n) && onlyTests.test(n)).sort();
	const covered = all.map(() => []);
	const rows = [];
	await pool(tests, 4, async (name, t) => {
		const dir = mkdtempSync(path.join(os.tmpdir(), 'cover-'));
		const first = await run(coordinator, `test/${name}`, 180_000, { NODE_V8_COVERAGE: dir });
		const seen = new Set();
		for (const file of existsSync(dir) ? readdirSync(dir) : []) {
			let report;
			try { report = JSON.parse(readFileSync(path.join(dir, file), 'utf8')); } catch { continue; }
			for (const script of report.result ?? []) {
				if (!script.url.startsWith('file:')) continue;
				const relative = path.relative(src, fileURLToPath(script.url.split('?')[0]));
				const breaks = byFile.get(relative);
				if (!breaks) continue;
				const ranges = script.functions.flatMap(f => f.ranges).sort((a, b) => a.startOffset - b.startOffset || b.endOffset - a.endOffset);
				const size = Math.max(...ranges.map(r => r.endOffset));
				const paint = new Uint8Array(size + 1);
				for (const r of ranges) paint.fill(r.count > 0 ? 1 : 0, r.startOffset, r.endOffset);
				for (const b of breaks) if (paint[b.at]) seen.add(b.i);
			}
		}
		rmSync(dir, { recursive: true, force: true });
		// Only a test that runs chosen code needs its plain second run (does it pass by itself, how long does it take).
		const needed = [...seen].some(i => wanted.test(all[i].file));
		const second = needed ? await run(coordinator, `test/${name}`, 180_000) : first;
		for (const i of seen) covered[i].push(t);
		rows[t] = { t, name, ok: first.ok && second.ok, ms: second.ms, first: first.first || second.first };
		if (!rows[t].ok) console.log(`UNUSABLE ${name} ${first.first || second.first}`);
	});
	writeFileSync(path.join(out, 'tests.json'), JSON.stringify(rows));
	const next = random(seed);
	const chosen = [];
	const summary = [];
	for (const [file, breaks] of byFile) {
		const touched = breaks.filter(b => covered[b.i].length);
		summary.push({ file, breaks: breaks.length, untouched: breaks.length - touched.length, lines: breaks.filter(b => !covered[b.i].length).map(b => b.line) });
		if (repeat) chosen.push(...breaks.filter(b => repeat.has(key(b))));
		else if (wanted.test(file)) chosen.push(...shuffle(touched, next).slice(0, perFile));
	}
	writeFileSync(path.join(out, 'files.json'), JSON.stringify(summary));
	writeFileSync(path.join(out, 'all.json'), JSON.stringify(all.map((b, i) => ({ ...b, tests: covered[i] }))));
	const controls = shuffle([...chosen], next).slice(0, Math.min(80, Math.floor(chosen.length / 10))).map(b => ({ ...b, op: 'control', start: 0, end: 0, text: '' }));
	const list = shuffle([...chosen, ...controls], next).map((b, id) => ({ ...b, id, tests: covered[b.i] }));
	writeFileSync(path.join(out, 'breaks.json'), JSON.stringify(list));
	console.log(`possible breaks ${all.length}, in code no test runs ${all.length - covered.filter(c => c.length).length}, chosen ${list.length}`);
} else {
	const [worker, workers, deadline, copy] = [Number(rest[0]), Number(rest[1]), Number(rest[2]) * 1000, path.resolve(rest[3])];
	const tests = JSON.parse(readFileSync(path.join(out, 'tests.json'), 'utf8'));
	const cwd = path.join(copy, 'coordinator');
	const results = path.join(out, `${mode === 'blunt' ? 'blunt' : 'results'}-${worker}.jsonl`);
	const done = new Set(existsSync(results) ? readFileSync(results, 'utf8').trim().split('\n').filter(Boolean).map(l => JSON.parse(l).id) : []);
	const during = async (b, job) => {
		const file = path.join(cwd, 'src', b.file);
		const source = readFileSync(file, 'utf8');
		writeFileSync(file, source.slice(0, b.start) + b.text + source.slice(b.end));
		try { return await job(); } finally { writeFileSync(file, source); }
	};
	if (mode === 'work') {
		for (const b of JSON.parse(readFileSync(path.join(out, 'breaks.json'), 'utf8'))) {
			if (b.id % workers !== worker || done.has(b.id)) continue;
			if (Date.now() > deadline) break;
			const stem = path.basename(b.file, '.mjs');
			const usable = b.tests.map(t => tests[t]).filter(t => t.ok)
				.sort((x, y) => y.name.startsWith(stem) - x.name.startsWith(stem) || x.ms - y.ms);
			const verdict = await during(b, async () => {
				const until = Date.now() + 150_000;
				let played = 0;
				for (const t of usable) {
					if (Date.now() > until) return { verdict: 'UNSURE', played, left: usable.length - played };
					const result = await run(cwd, `test/${t.name}`, t.ms * 5 + 8_000);
					played += 1;
					if (!result.ok) return { verdict: 'NOTICED', by: t.name, said: result.late ? 'TIMEOUT' : result.first, played };
				}
				return { verdict: usable.length < b.tests.length ? 'UNSURE' : 'SURVIVED', played };
			});
			const { tests: _tests, ...row } = b;
			appendFileSync(results, `${JSON.stringify({ ...row, text: row.text.slice(0, 120), covering: b.tests.length, ...verdict })}\n`);
		}
	} else {
		const perTest = new Map();
		for (const b of JSON.parse(readFileSync(path.join(out, 'all.json'), 'utf8')))
			for (const t of b.tests) (perTest.get(t) ?? perTest.set(t, []).get(t)).push(b);
		for (const t of tests) {
			if (t.t % workers !== worker || done.has(t.t) || !t.ok) continue;
			if (Date.now() > deadline) break;
			const breaks = shuffle(perTest.get(t.t) ?? [], random(t.t));
			// Code whose name the test carries comes first: that is what it claims to check.
			breaks.sort((x, y) => t.name.startsWith(path.basename(y.file, '.mjs')) - t.name.startsWith(path.basename(x.file, '.mjs')));
			const until = Date.now() + 90_000;
			let tried = 0, noticed = 0, example = '';
			for (const b of breaks) {
				if (tried >= 60 || noticed >= 2 || Date.now() > until) break;
				tried += 1;
				const result = await during(b, () => run(cwd, `test/${t.name}`, t.ms * 5 + 8_000));
				if (!result.ok) { noticed += 1; example = `${b.file}:${b.line} ${b.detail} -> ${result.first}`; }
			}
			appendFileSync(results, `${JSON.stringify({ id: t.t, name: t.name, ms: t.ms, code: breaks.length, tried, noticed, example })}\n`);
		}
	}
}
