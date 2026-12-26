/** A disk that fails on order: patches node:fs/promises for every module of this process. */
import fsPromises from 'node:fs/promises';
import { syncBuiltinESMExports } from 'node:module';

const real = Object.fromEntries(['open', 'mkdir', 'readFile', 'readdir', 'opendir', 'rename', 'unlink', 'writeFile', 'appendFile', 'stat', 'copyFile'].map((name) => [name, fsPromises[name]]));
const FOLDER = /rough-disk-[A-Za-z0-9]+/;
export const diskName = (path) => FOLDER.exec(String(path))?.[0];
/**
 * folder name -> { mode, armedAt, writes, hits, every }: the disk under that folder fails from its armedAt-th write on;
 * with `every`, from its armedAt-th call of any kind on; with `only`, a pattern, for matching paths alone.
 * `running` counts the calls the real disk is still working on: at a cut, nothing under the folder rests before it is 0.
 * `unsynced`, if given a Set, holds the files whose bytes were never forced out: a power cut can leave them empty.
 */
export const disks = new Map();
const fault = (code, syscall, path) => Object.assign(new Error(`${code}: disk fault, ${syscall} '${path}'`), { code, syscall, path, errno: -1 });
/** full: no new byte. half: some bytes land first. gone: every call fails. locked: a file cannot be replaced or removed. */
export const MODES = { full: 'ENOSPC', half: 'ENOSPC', gone: 'EIO', locked: 'EPERM', readonly: 'EROFS' };
/** cut: the power goes, and no call ever ends again. Who waits hangs on this one promise, so an open file is not forgotten and closed. */
const CUT = new Promise(() => {});
const stopped = (mode, syscall, path) => { if (mode === 'cut') return CUT; throw fault(MODES[mode], syscall, path); };
async function running(path, call) {
	const disk = disks.get(diskName(path));
	if (!disk) return call();
	disk.running = (disk.running ?? 0) + 1;
	try { return await call(); } finally { disk.running--; }
}
function failing(path, kind) {
	const disk = disks.get(diskName(path));
	if (!disk || disk.mode === null || disk.only?.test(String(path)) === false) return null;
	if (disk.every || kind === 'write') disk.writes++;
	if (disk.writes <= disk.armedAt) return null;
	const hit = disk.mode === 'gone' || disk.mode === 'cut' || (disk.mode === 'locked' ? kind === 'replace' : disk.mode === 'readonly' ? kind !== 'read' : kind === 'write' || kind === 'create');
	if (hit) disk.hits++;
	return hit ? disk.mode : null;
}
function guard(name, kind, syscall = name) {
	return async (path, ...rest) => { const mode = failing(path, kind); if (mode) return stopped(mode, syscall, path); return running(path, () => real[name](path, ...rest)); };
}
export function installDiskFaults() {
	Object.assign(fsPromises, {
		mkdir: guard('mkdir', 'create'), copyFile: guard('copyFile', 'write', 'copyfile'), readFile: guard('readFile', 'read', 'read'), readdir: guard('readdir', 'read', 'scandir'), opendir: guard('opendir', 'read'),
		rename: async (from, to) => {
			const mode = failing(from, 'replace');
			if (mode) return stopped(mode, 'rename', from);
			await running(from, () => real.rename(from, to));
			const unsynced = disks.get(diskName(from))?.unsynced;
			if (unsynced?.delete(String(from))) unsynced.add(String(to)); else unsynced?.delete(String(to));
		}, unlink: guard('unlink', 'replace'), writeFile: guard('writeFile', 'write', 'write'), appendFile: guard('appendFile', 'write', 'write'), stat: guard('stat', 'read'),
		open: async (path, flags = 'r', ...rest) => {
			// On a full disk an existing file still opens; only its next bytes fail.
			const mode = failing(path, flags === 'r' ? 'read' : 'open');
			if (mode) return stopped(mode, 'open', path);
			const file = await running(path, () => real.open(path, flags, ...rest)), write = file.writeFile.bind(file), sync = file.sync.bind(file);
			file.writeFile = async (data, ...options) => {
				const broken = failing(path, 'write');
				if (broken === 'half') { const bytes = Buffer.from(data); await running(path, () => write(bytes.subarray(0, bytes.length >> 1))); }
				if (broken) return stopped(broken, 'write', path);
				disks.get(diskName(path))?.unsynced?.add(String(path));
				return running(path, () => write(data, ...options));
			};
			file.sync = async () => {
				const broken = failing(path, 'sync');
				if (broken) return stopped(broken, 'fsync', path);
				const disk = disks.get(diskName(path));
				// Only the power-cut model owns a list of writes to tear. The restarted inbox is on another disk.
				if (disk?.mode === 'cut' && file.fd !== -1 && (flags === 'w' || flags === 'wx') && disk.unsynced?.delete(String(path))) return;
				await running(path, sync);
				disk?.unsynced?.delete(String(path));
			};
			return file;
		},
	});
	syncBuiltinESMExports();
}
