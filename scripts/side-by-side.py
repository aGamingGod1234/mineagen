#!/usr/bin/env python3
"""Run shell commands at the same time: --lane NAME COMMAND, given twice or more.

Each lane's output is printed in one piece when it ends, with its time. Every lane runs to its end, so one run shows
every failure. The exit status is 1 when any lane failed.
"""

import argparse
import concurrent.futures
import subprocess
import time


def run(name, command):
    started = time.monotonic()
    done = subprocess.run(['bash', '-c', command], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, stdin=subprocess.DEVNULL)
    return name, done.returncode, time.monotonic() - started, done.stdout.decode('utf-8', 'replace')


def main(arguments=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('--lane', nargs=2, action='append', required=True, metavar=('NAME', 'COMMAND'))
    lanes = parser.parse_args(arguments).lane
    results = []
    with concurrent.futures.ThreadPoolExecutor(len(lanes)) as pool:
        for lane in concurrent.futures.as_completed([pool.submit(run, *lane) for lane in lanes]):
            name, status, seconds, output = lane.result()
            print(f'===== {name}', output.rstrip('\n'), sep='\n', flush=True)
            results.append(f"{'ok' if status == 0 else f'FAILED with status {status}'} after {seconds:.0f} s: {name}")
            print(f'===== {results[-1]}', flush=True)
    print(*results, sep='\n')
    return 1 if any(not result.startswith('ok') for result in results) else 0


if __name__ == '__main__':
    raise SystemExit(main())
