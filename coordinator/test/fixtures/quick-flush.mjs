/**
 * Preloaded into every test process by scripts/run-public-suite.mjs: forcing a file to the physical disk does nothing.
 * Only a power cut could show the difference, and no test can cut the power, but a flush takes 5 to 40 ms on a CI disk and
 * the saved-memory tests make thousands. Every write, rename and failure stays real, and a test that checks that a flush
 * is asked for, holds one or fails one puts its own over this one, on the file or on the class.
 */
import fsPromises from 'node:fs/promises';
import { syncBuiltinESMExports } from 'node:module';
import { fileURLToPath } from 'node:url';

const { open } = fsPromises;
const sample = await open(fileURLToPath(import.meta.url));
const files = Object.getPrototypeOf(sample), { sync } = files;
await sample.close();

// Windows refuses to flush a file open for reading only, and the code must meet that refusal in a test.
const readOnly = new WeakSet();
fsPromises.open = async (path, flags = 'r', ...rest) => {
	const file = await open(path, flags, ...rest);
	if (flags === 'r') readOnly.add(file);
	return file;
};
files.sync = async function () { if (readOnly.has(this)) await sync.call(this); };
syncBuiltinESMExports();
