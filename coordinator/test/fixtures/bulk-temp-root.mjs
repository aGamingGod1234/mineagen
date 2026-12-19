import { existsSync, readFileSync } from 'node:fs';
import { tmpdir } from 'node:os';

// Journal and inbox writes wait for fsync. A test that makes hundreds of them to check paging or bounds, not
// durability, can pass CI's 2-minute budget for its file on a host where one fsync takes 70 ms. Such tests keep their
// files in RAM-backed storage where the host mounts /dev/shm writable and executable; tests of sync ordering and crash
// recovery keep the real disk.
function shmSupportsExec() {
	if (!existsSync('/dev/shm')) return false;
	try {
		const line = readFileSync('/proc/mounts', 'utf8').split('\n').find((entry) => entry.split(' ')[1] === '/dev/shm');
		if (!line) return false;
		const options = (line.split(' ')[3] ?? '').split(',');
		return !options.includes('noexec') && !options.includes('ro');
	} catch {
		return false;
	}
}

export const bulkTempRoot = shmSupportsExec() ? '/dev/shm' : tmpdir();
