#!/usr/bin/env python3
"""Run shell commands at the same time: --limit SECONDS, then --lane NAME COMMAND, given twice or more.

Each lane's output is printed in one piece when it ends, with its time. Every lane runs to its end, so one run shows
every failure. A lane still running at the limit is stopped and counts as failed, so its output is shown too. The exit
status is 1 when any lane failed.
"""

import argparse
import concurrent.futures
import os
import signal
import subprocess
import tempfile
import time


def run(name, command, limit):
    started = time.monotonic()
    # A file, not a pipe: a process the lane leaves behind would hold a pipe open and the end would never come.
    with tempfile.TemporaryFile() as output:
        lane = subprocess.Popen(['bash', '-c', command], stdout=output, stderr=subprocess.STDOUT, stdin=subprocess.DEVNULL,
                                start_new_session=True)
        try:
            lane.wait(limit)
            result = 'ok' if lane.returncode == 0 else f'FAILED with status {lane.returncode}'
        except subprocess.TimeoutExpired:
            os.killpg(lane.pid, signal.SIGKILL)
            lane.wait()
            result = 'FAILED, stopped at its limit'
        output.seek(0)
        return name, result, time.monotonic() - started, output.read().decode('utf-8', 'replace')


def main(arguments=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('--lane', nargs=2, action='append', required=True, metavar=('NAME', 'COMMAND'))
    parser.add_argument('--limit', type=float, required=True, metavar='SECONDS')
    options = parser.parse_args(arguments)
    results = []
    with concurrent.futures.ThreadPoolExecutor(len(options.lane)) as pool:
        for lane in concurrent.futures.as_completed([pool.submit(run, *lane, options.limit) for lane in options.lane]):
            name, result, seconds, output = lane.result()
            print(f'===== {name}', output.rstrip('\n'), sep='\n', flush=True)
            results.append(f'{result} after {seconds:.0f} s: {name}')
            print(f'===== {results[-1]}', flush=True)
    print(*results, sep='\n')
    return 1 if any(not result.startswith('ok') for result in results) else 0


if __name__ == '__main__':
    raise SystemExit(main())
