#!/usr/bin/env node
//   --job ID   after PID exits, require the wrapper's last line to be "wait-for-exit ID 0" (see AGENTS.md)
//   --match    watch for a line matching a grep -E pattern. With PID, check only the last line after exit.
//   --signal   with --match and --pid, return on a matching line even while PID runs (e.g. server ready)
//   --fail     a matching line anywhere in the file takes priority over --match
//   --pid      fail if this process ends without the requested evidence. PID alone cannot tell us its exit code.
//   --boat     FILE and PID are on this boat machine. One connection waits there.
//   --timeout  default 540 seconds. Call again to go on waiting.
//   --tail     how many of the last lines to print at the end (default 20)
//
// Exit: 0 requested result seen, 1 failure or missing result, 2 wrong arguments, 3 timeout, 4 wait or connection lost.
import { spawnSync } from 'node:child_process';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { parseArgs } from 'node:util';

const USAGE = 'node scripts/wait-for.mjs FILE (--job ID --pid PID | --match REGEX [--fail REGEX] [--pid PID [--signal]]) [--boat ID] [--timeout SECONDS] [--tail LINES]';
const quote = value => `'${String(value).replaceAll("'", `'\\''`)}'`;

const ANSWER = /(?:^|\n)wait-for-answer (\d)\s*$/;

// A zombie still has a PID and accepts kill -0. Stopped processes (T/t) can resume and are still alive.
function checkProcess(pid) {
	if (!pid) return ':';
	return `if grep -qE '^State:[[:space:]]+[ZXx]' /proc/${pid}/status 2>/dev/null; then gone=1
	elif [ ! -d /proc/${pid} ] && ! kill -0 ${pid} 2>/dev/null; then gone=1; fi`;
}

/**
 * The wait as one POSIX shell script. Check the process before the file so we still read its last write.
 * The answer is the last line printed, because `boat ssh` ends with 1 whatever the exit code on the machine was.
 */
export function waitScript({ file, job, match, fail, pid, signal, timeout = 540, tail = 20 }) {
	const onExit = pid && !signal;
	const pattern = job ? `-Fx -e ${quote(`wait-for-exit ${job} 0`)}` : `-E -e ${quote(match)}`;
	const success = onExit
		? `[ -n "$gone" ] && tail -n 1 -- "$f" | grep -q ${pattern}`
		: `grep -q ${pattern} -- "$f"`;
	return `f=${quote(file)}; end=$(( $(date +%s) + ${timeout} )); r=
while [ -z "$r" ]; do
	gone=; ${checkProcess(pid)}
	if [ -f "$f" ]; then
		${fail ? `if grep -qE -e ${quote(fail)} -- "$f"; then r=1; fi` : ':'}
		if [ -z "$r" ] && ${success}; then r=0; fi
	fi
	if [ -z "$r" ] && [ -n "$gone" ]; then r=1; echo "wait-for: process ${pid} is gone and ${job ? 'no successful final status matched' : 'no line matched'}"; fi
	if [ -z "$r" ] && [ "$(date +%s)" -ge "$end" ]; then r=3; echo "wait-for: still running after ${timeout} s"; fi
	[ -n "$r" ] || sleep 0.5
done
if [ -f "$f" ]; then tail -n ${tail} -- "$f"; else echo "wait-for: $f does not exist"; fi
printf "\\nwait-for-answer %s\\n" "$r"`;
}

export function parseWait(argv) {
	const options = Object.fromEntries(['job', 'match', 'fail', 'pid', 'boat', 'timeout', 'tail'].map(name => [name, { type: 'string' }]));
	options.signal = { type: 'boolean' };
	const { values, positionals } = parseArgs({ args: argv, allowPositionals: true, options });
	const { boat, pid, job, signal, timeout = '540', tail = '20', ...patterns } = values;
	if (positionals.length !== 1) throw new Error('needs one FILE');
	if (job !== undefined) {
		if (!pid || signal || patterns.match !== undefined || patterns.fail !== undefined) throw new Error('--job needs --pid and cannot use log patterns');
		if (!/^[a-zA-Z0-9_.-]+$/.test(job)) throw new Error('use only letters, digits, dots, underscores and dashes in a job ID');
	} else {
		if (!patterns.match) throw new Error('needs --job ID or --match REGEX');
		if (signal && !pid) throw new Error('--signal needs --pid');
	}
	for (const [name, value] of Object.entries({ pid, timeout, tail })) if (value !== undefined && !/^[1-9]\d*$/.test(value)) throw new Error(`--${name} wants a whole number above 0`);
	// grep answers a pattern it cannot read with an error at every look, which would read as "not yet" until the timeout.
	for (const [name, value] of Object.entries(patterns)) if (spawnSync('grep', ['-qE', '-e', value], { input: '' }).status === 2) throw new Error(`--${name} is not a pattern grep -E can read: ${value}`);
	return { file: positionals[0], ...patterns, job, signal, boat, pid, timeout: Number(timeout), tail: Number(tail) };
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
	let job;
	try { job = parseWait(process.argv.slice(2)); }
	catch (error) { console.error(`wait-for: ${error.message}\nUsage: ${USAGE}`); process.exit(2); }
	const script = waitScript(job);
	const [command, args] = job.boat ? ['boat', ['ssh', '--no-update', job.boat, '--', script]] : ['sh', ['-c', script]];
	const { stdout, status, error } = spawnSync(command, args, { stdio: ['ignore', 'pipe', 'inherit'], encoding: 'utf8', maxBuffer: 2 ** 28 });
	const answer = ANSWER.exec(stdout ?? '')?.[1];
	process.stdout.write((stdout ?? '').replace(ANSWER, ''));
	if (error) console.error(`wait-for: ${error.message}`);
	if (!answer) console.error(`wait-for: ${job.boat ? `the connection to ${job.boat} was lost` : 'the wait itself broke'} (exit ${status}); this says nothing about the job`);
	process.exitCode = answer ? Number(answer) : 4;
}
