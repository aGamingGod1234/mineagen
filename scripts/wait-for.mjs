#!/usr/bin/env node
// Waits for a job and returns within about a second of its end, where a fixed `sleep` returns when the sleep is over.
//
//   node scripts/wait-for.mjs FILE --match REGEX [--fail REGEX] [--pid PID] [--boat ID] [--timeout SECONDS] [--tail LINES]
//
//   --match    the job is done when a line of FILE matches (grep -E); FILE may not exist yet
//   --fail     the job has failed when a line matches; looked for before --match
//   --pid      the job has failed when this process is gone and no line matched, so a crash does not wait for the timeout
//   --boat     FILE and PID are on this boat machine; one connection waits there instead of one for each look
//   --timeout  default 540, under the 10 minutes an agent's command may take; call again to go on waiting
//   --tail     how many of the last lines to print at the end (default 20)
//
// Exit: 0 done, 1 failed, 2 wrong arguments, 3 still running at the timeout, 4 the connection to the machine was lost.
import { spawnSync } from 'node:child_process';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { parseArgs } from 'node:util';

const quote = value => `'${String(value).replaceAll("'", `'\\''`)}'`;

const ANSWER = /(?:^|\n)wait-for-answer (\d)\s*$/;

/**
 * The wait as one POSIX shell script. The process is looked at before the file, so what it wrote last is still read. The
 * answer is the last line printed, because `boat ssh` ends with 1 whatever the exit code on the machine was.
 */
export function waitScript({ file, match, fail = '', pid = '', timeout = 540, tail = 20 }) {
	return `f=${quote(file)}; end=$(( $(date +%s) + ${timeout} )); r=
while [ -z "$r" ]; do
	gone=; ${pid ? `[ -d /proc/${pid} ] || kill -0 ${pid} 2>/dev/null || gone=1` : ':'}
	if [ -f "$f" ]; then
		${fail ? `if grep -qE -e ${quote(fail)} -- "$f"; then r=1; fi` : ':'}
		if [ -z "$r" ] && grep -qE -e ${quote(match)} -- "$f"; then r=0; fi
	fi
	if [ -z "$r" ] && [ -n "$gone" ]; then r=1; echo "wait-for: process ${pid} is gone and no line matched"; fi
	if [ -z "$r" ] && [ "$(date +%s)" -ge "$end" ]; then r=3; echo "wait-for: still running after ${timeout} s"; fi
	[ -n "$r" ] || sleep 0.5
done
if [ -f "$f" ]; then tail -n ${tail} -- "$f"; else echo "wait-for: $f does not exist"; fi
printf "\\nwait-for-answer %s\\n" "$r"`;
}

export function parseWait(argv) {
	const { values, positionals } = parseArgs({ args: argv, allowPositionals: true, options: Object.fromEntries(['match', 'fail', 'pid', 'boat', 'timeout', 'tail'].map(name => [name, { type: 'string' }])) });
	const { boat, pid, timeout = '540', tail = '20', ...patterns } = values;
	if (positionals.length !== 1 || !patterns.match) throw new Error('needs one FILE and --match REGEX');
	for (const [name, value] of Object.entries({ pid, timeout, tail })) if (value !== undefined && !/^[1-9]\d*$/.test(value)) throw new Error(`--${name} wants a whole number above 0`);
	// grep answers a pattern it cannot read with an error at every look, which would read as "not yet" until the timeout.
	for (const [name, value] of Object.entries(patterns)) if (spawnSync('grep', ['-qE', '-e', value], { input: '' }).status === 2) throw new Error(`--${name} is not a pattern grep -E can read: ${value}`);
	return { file: positionals[0], ...patterns, boat, pid, timeout: Number(timeout), tail: Number(tail) };
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
	let job;
	try { job = parseWait(process.argv.slice(2)); }
	catch (error) { console.error(`wait-for: ${error.message}\nUsage: node scripts/wait-for.mjs FILE --match REGEX [--fail REGEX] [--pid PID] [--boat ID] [--timeout SECONDS] [--tail LINES]`); process.exit(2); }
	const script = waitScript(job);
	const [command, args] = job.boat ? ['boat', ['ssh', '--no-update', job.boat, '--', script]] : ['sh', ['-c', script]];
	const { stdout, status, error } = spawnSync(command, args, { stdio: ['ignore', 'pipe', 'inherit'], encoding: 'utf8', maxBuffer: 2 ** 28 });
	const answer = ANSWER.exec(stdout ?? '')?.[1];
	process.stdout.write((stdout ?? '').replace(ANSWER, ''));
	if (error) console.error(`wait-for: ${error.message}`);
	if (!answer) console.error(`wait-for: ${job.boat ? `the connection to ${job.boat} was lost` : 'the wait itself broke'} (exit ${status}); this says nothing about the job`);
	process.exitCode = answer ? Number(answer) : 4;
}
