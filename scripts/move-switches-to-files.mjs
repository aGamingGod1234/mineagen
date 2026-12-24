#!/usr/bin/env node
// For a branch from before each switch was a file of its own: after `git merge origin/main` (stopped on conflicts, or
// just committed), writes the branch's new, changed and removed switches to coordinator/src/switches/ and takes main's
// version of the three files that held the old lists. Prints every line of the branch it does not carry over, comments
// aside, and exits with 1 when something is left to do by hand. Delete this script once no open branch has the old lists.
import { execFileSync } from 'node:child_process';
import { existsSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { pathToFileURL } from 'node:url';

const FOLDER = 'coordinator/src/switches/', OLD_LIST = 'coordinator/src/switches.mjs';
const LIST_FILES = [OLD_LIST, 'src/main/java/dev/agaminggod/mineagen/server/Switches.java', 'coordinator/test/switches.test.mjs'];
const git = (...args) => execFileSync('git', args, { encoding: 'utf8', maxBuffer: 1 << 28, stdio: ['ignore', 'pipe', 'pipe'] });
const quiet = (...args) => { try { return git(...args).trim(); } catch { return null; } };
const envOf = (name) => `MINEAGEN_${name.replace(/([A-Z])/g, '_$1').replace(/\./g, '_').toUpperCase()}`;

/** The file for one entry of an old list. */
export function switchFileText(item) {
	const rows = [['side', item.side], ['default', item.default === true ? 'on' : item.default === false ? 'off' : item.default], ['status', item.status]];
	if (item.env !== envOf(item.name)) rows.push(['env', item.env ?? 'none']);
	if (item.side !== 'coordinator' && !item.property) rows.push(['property', 'none']);
	if (item.side === 'coordinator' && item.property) throw new Error(`${item.name}: a coordinator switch with a property`);
	if (item.property && item.property !== `mineagen.${item.name}`) throw new Error(`${item.name}: the property ${item.property} does not follow the name`);
	if (item.parser.id !== 'on-if:on/trim/any-case') rows.push(['reads', item.parser.id]);
	if (item.propertyParser && item.propertyParser.id !== 'on-if:true/any-case') rows.push(['property reads', item.propertyParser.id]);
	rows.push(['why', item.reason], ...item.readers.map((reader) => ['reader', reader]));
	if (item.temporary) rows.push(['retire by', item.temporary.retireBy], ['retire test', item.temporary.retireTest]);
	for (const [key, value] of rows) if (/[\r\n]/.test(value) || String(value) !== String(value).trim()) throw new Error(`${item.name}: ${key} has a line break or outer space`);
	return rows.map(([key, value]) => `${key}: ${value}\n`).join('');
}

const hasFolder = (rev) => quiet('cat-file', '-e', `${rev}:${FOLDER}README.md`) !== null;

async function filesAt(rev, temporary) {
	if (hasFolder(rev)) {
		const names = git('ls-tree', '--name-only', rev, FOLDER).split('\n').filter((file) => file.endsWith('.txt'));
		return new Map(names.map((file) => [path.basename(file, '.txt'), git('show', `${rev}:${file}`)]));
	}
	const copy = path.join(temporary, `${rev}.mjs`);
	writeFileSync(copy, git('show', `${rev}:${OLD_LIST}`));
	return new Map((await import(pathToFileURL(copy).href)).SWITCHES.map((item) => [item.name, switchFileText(item)]));
}

/** What the old side did to each switch since the base, against what the new side has now. */
export function plan(base, old, current) {
	const write = new Map(), remove = [], clash = [];
	for (const name of [...new Set([...base.keys(), ...old.keys()])].sort()) {
		const was = base.get(name), mine = old.get(name), now = current.get(name);
		if (mine === was || mine === now) continue;
		if (now !== was) clash.push(name);
		else if (mine === undefined) remove.push(name);
		else write.set(name, mine);
	}
	return { write, remove, clash };
}

/** Lines the branch changed in the old list files, but for comments and the list rows of a switch it added or removed. */
export function leftOver(diff, names) {
	const bare = (line) => line.slice(1).trim().replace(/(,| \};?)$/, '');
	const lines = diff.split('\n').filter((line) => /^[+-](?![+-]{2} )/.test(line) && line.slice(1).trim());
	const kept = (line) => lines.some((other) => other[0] !== line[0] && other.includes(bare(line)));
	// The shapes a row had in the old lists; any other line that names the switch does something of its own.
	const row = (line) => names.some((name) => (/^(entry\(\{ name: |\['|'[\w.]+': \{|new Switch\()/.test(line)
			&& [`name: '${name}'`, `['${name}', `, `'${name}': {`, `new Switch("${name}"`].some((word) => line.includes(word)))
		|| (/^!?"\w+"\.equals/.test(line) && line.includes(`"mineagen.${name}"`)));
	const nameList = (line) => /^(String\[\] names = \{ )?("[\w.]+", ){5,}/.test(line);
	return lines.filter((line) => !kept(line)
		&& !/^(\/\/|parser:|propertyParser:|status:|reason:|readers:|temporary:|properties: \[\[)/.test(bare(line))
		&& !nameList(bare(line)) && !row(bare(line)));
}

let wrote = false;

async function main() {
	process.chdir(git('rev-parse', '--show-toplevel').trim());
	const stopped = quiet('rev-parse', '-q', '--verify', 'MERGE_HEAD');
	const sides = stopped ? [git('rev-parse', 'HEAD').trim(), stopped] : [quiet('rev-parse', '-q', '--verify', 'HEAD^1'), quiet('rev-parse', '-q', '--verify', 'HEAD^2')];
	if (sides.includes(null)) throw new Error('run `git merge origin/main` first, then this');
	const olds = sides.filter((rev) => !hasFolder(rev)), news = sides.filter(hasFolder);
	if (olds.length === 0) return console.log('Nothing to move: both sides of the merge have one file per switch.');
	if (news.length === 0) throw new Error('neither side of the merge has one file per switch yet');
	const [oldSide] = olds, [newSide] = news, base = git('merge-base', oldSide, newSide).trim();
	const temporary = mkdtempSync(path.join(tmpdir(), 'move-switches-'));
	let result, left;
	try {
		result = plan(await filesAt(base, temporary), await filesAt(oldSide, temporary), await filesAt(newSide, temporary));
		const names = [...result.write.keys(), ...result.remove, ...result.clash];
		const known = new Set([...(await filesAt(base, temporary)).keys()]);
		const fresh = names.filter((name) => !known.has(name) || result.remove.includes(name));
		const others = [...(await filesAt(oldSide, temporary)).keys()].filter((name) => !known.has(name));
		left = LIST_FILES.map((file) => [file, leftOver(git('diff', '-U0', base, oldSide, '--', file), [...fresh, ...others])]).filter(([, lines]) => lines.length);
	} finally {
		rmSync(temporary, { recursive: true, force: true });
	}
	wrote = true;
	for (const [name, text] of result.write) writeFileSync(`${FOLDER}${name}.txt`, text);
	for (const name of result.remove) rmSync(`${FOLDER}${name}.txt`, { force: true });
	const touched = [...result.write.keys(), ...result.remove].map((name) => `${FOLDER}${name}.txt`);
	if (touched.length) git('add', '--all', '--', ...touched);
	const byHand = [];
	if (stopped) git('checkout', newSide, '--', ...LIST_FILES);
	else for (const file of LIST_FILES) if (!existsSync(file) || readFileSync(file, 'utf8') !== git('show', `${newSide}:${file}`)) byHand.push(`${file} is not main's version. If that is an old list row: git checkout ${newSide.slice(0, 10)} -- ${file}`);
	console.log(`Written: ${[...result.write.keys()].join(' ') || 'none'}`);
	if (result.remove.length) console.log(`Removed: ${result.remove.join(' ')}`);
	for (const name of result.clash) byHand.push(`${name}: this branch and main both changed it; main's file is kept. Yours is in ${oldSide.slice(0, 10)}:${OLD_LIST}`);
	for (const name of result.remove) byHand.push(`${name}: also delete its rows in coordinator/test/switches.test.mjs, if it has any`);
	for (const [file, lines] of left) byHand.push(`${file}: these lines of the branch are not carried over:\n${lines.map((line) => `    ${line.length > 220 ? `${line.slice(0, 220)}...` : line}`).join('\n')}`);
	if (byHand.length) { console.log(`\nLEFT FOR YOU:\n${byHand.map((line) => `- ${line}`).join('\n')}`); process.exitCode = 1; }
	console.log('\nThen: node --test coordinator/test/switches.test.mjs');
}

if (process.argv[1] && import.meta.url === pathToFileURL(path.resolve(process.argv[1])).href) {
	main().catch((error) => { console.error(`${wrote ? 'Stopped partway, files are already changed (see git status)' : 'Nothing was changed'}: ${error.message}`); process.exitCode = 1; });
}
