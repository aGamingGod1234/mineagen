import { lstat, mkdir, readdir, unlink } from 'node:fs/promises';
import path from 'node:path';

// Only the owner of a newly created copy gets its finalizer. Keep the exact
// mods, configs, world and evidence in the run directory. Unlinking a
// hardlink leaves the original intact. Never follow a link into a different tree.
export async function createServerDirectory(target) {
	await mkdir(target, { mode: 0o700 });
	const original = await lstat(target);
	return async () => {
		const current = await lstat(target);
		if (!current.isDirectory() || current.dev !== original.dev || current.ino !== original.ino) {
			throw new Error('Server copy changed before cleanup');
		}
		async function removeJars(dir) {
			for (const entry of await readdir(dir, { withFileTypes: true })) {
				const file = path.join(dir, entry.name);
				if (entry.isDirectory() && (dir !== target || ['libraries', 'versions', '.fabric'].includes(entry.name))) {
					await removeJars(file);
				} else if (entry.isFile() && (dir === target
					? ['server.jar', 'fabric-server-launch.jar'].includes(entry.name)
					: entry.name.endsWith('.jar'))) {
					await unlink(file);
				}
			}
		}
		await removeJars(target);
	};
}
