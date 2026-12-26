/**
 * Preloaded into every test process by scripts/run-public-suite.mjs: forcing a file to the physical disk does nothing.
 * Only a power cut could show the difference, and no test can cut the power, but a flush takes 5 to 40 ms on a CI disk and
 * the saved-memory tests make thousands. Every write, rename and failure stays real, and a test that checks that a flush
 * is asked for, or fails one on purpose, puts its own sync over this one.
 */
import fsPromises from 'node:fs/promises';
import { syncBuiltinESMExports } from 'node:module';

const open = fsPromises.open;
fsPromises.open = async (path, flags = 'r', ...rest) => {
	const file = await open(path, flags, ...rest);
	// Left alone for reading: Windows refuses to flush such a file, and the code must meet that refusal in a test.
	if (flags !== 'r') file.sync = async () => {};
	return file;
};
syncBuiltinESMExports();
