"""The CI step that runs several lanes at once must fail when any of them does, and show all of them."""

import os
import subprocess
import sys
import tempfile
import unittest

SCRIPT = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), 'side-by-side.py')


def run(*lanes, limit=20):
    arguments = [part for name, command in lanes for part in ('--lane', name, command)]
    return subprocess.run([sys.executable, '-B', SCRIPT, '--limit', str(limit), *arguments], capture_output=True, text=True, timeout=30)


class SideBySideTest(unittest.TestCase):
    def test_all_pass(self):
        done = run(('a', 'echo one'), ('b', 'echo two >&2'))
        self.assertEqual(done.returncode, 0, done.stdout)
        self.assertIn('one', done.stdout)
        self.assertIn('two', done.stdout)

    def test_any_failure_fails_and_the_others_still_finish(self):
        for bad in ('exit 3', 'false && echo never', 'kill -9 $$'):
            done = run(('bad', bad), ('good', 'sleep 0.3; echo finished'))
            self.assertEqual(done.returncode, 1, done.stdout)
            self.assertIn('finished', done.stdout)
            self.assertRegex(done.stdout, r'FAILED with status -?\d+ after 0 s: bad')

    def test_the_lanes_overlap(self):
        # Each waits for a file the other makes, so one after the other would never end well.
        with tempfile.TemporaryDirectory() as folder:
            wait = 'touch {0}/{1}; for i in $(seq 100); do [ -e {0}/{2} ] && exit 0; sleep 0.1; done; exit 1'
            done = run(('a', wait.format(folder, 'a', 'b')), ('b', wait.format(folder, 'b', 'a')))
        self.assertEqual(done.returncode, 0, done.stdout)

    def test_a_lane_that_hangs_is_stopped_and_shown(self):
        done = run(('hangs', 'echo so far; sleep 60 & sleep 60'), ('good', 'echo finished'), limit=1)
        self.assertEqual(done.returncode, 1, done.stdout)
        self.assertIn('so far', done.stdout)
        self.assertIn('finished', done.stdout)
        self.assertIn('FAILED, stopped at its limit after 1 s: hangs', done.stdout)


if __name__ == '__main__':
    unittest.main()
