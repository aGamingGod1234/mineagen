"""The live gate needs both a successful coordinator run and a clean Minecraft stop."""
from contextlib import redirect_stdout
import importlib.util
import io
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest import mock


spec = importlib.util.spec_from_file_location('architecture_server', Path(__file__).resolve().parents[1] / 'live-server.py')
live = importlib.util.module_from_spec(spec)
spec.loader.exec_module(live)


class SurvivalCheck(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.folder = Path(tmp.name)
        self.server = live.LiveServer('26.3', run_dir=str(self.folder / 'run'))
        self.server.start = mock.Mock()
        self.server.stop = mock.Mock(return_value=0)
        self.server.read_log = mock.Mock(return_value='Stopping server')
        self.output = io.StringIO()

    def play(self, text='PASS: safe gathering, ore visibility and respawn\n', failed=None):
        def run(argv, **options):
            self.assertEqual(argv, ['node', 'scripts/architecture/live.mjs'])
            self.assertTrue(options['check'])
            self.assertGreater(options['timeout'], 0)
            self.assertNotIn('SURVIVAL_PRIVATE_SETTING', options['env'])
            details = json.loads(options['input'])
            self.assertEqual(details['rconPassword'], self.server.password)
            secret = Path(self.server.jvm_args[-1].split('=', 1)[1])
            self.assertEqual(secret.read_text(), details['bridgeSecret'])
            if failed:
                raise failed
            return subprocess.CompletedProcess(argv, 0, stdout=text)

        with mock.patch.object(live, 'LiveServer', return_value=self.server), \
                mock.patch.dict(os.environ, SURVIVAL_PRIVATE_SETTING='test'), \
                mock.patch.object(live.subprocess, 'run', side_effect=run), redirect_stdout(self.output):
            try:
                live.bridge_session('26.3', architecture=True, skip_build=True)
            finally:
                self.server.stop.assert_called_once_with()
                self.assertFalse(list(self.folder.iterdir()))
                self.assertNotIn(self.server.password, self.output.getvalue())

    def test_only_the_completion_marker_is_public(self):
        self.play()
        self.assertEqual(self.output.getvalue(), 'PASS: live Survival architecture\n')

    def test_exit_zero_alone_is_insufficient(self):
        with self.assertRaisesRegex(RuntimeError, 'Missing Survival'):
            self.play('')

    def test_gather_only_cannot_pass_the_lifecycle_check(self):
        with self.assertRaisesRegex(RuntimeError, 'Missing Survival'):
            self.play('PASS: gathered one log safely\n')

    def test_mining_must_also_complete(self):
        with self.assertRaisesRegex(RuntimeError, 'Missing Survival'):
            self.play('PASS: gathered one log safely and verified respawn\n')

    def test_dead_planner_stops_server_and_fails(self):
        with self.assertRaises(subprocess.TimeoutExpired):
            self.play(failed=subprocess.TimeoutExpired('node', 120))
        self.assertEqual(self.output.getvalue(), '')

    def test_tick_failure_even_when_the_player_succeeded(self):
        self.server.read_log.return_value = 'Exception in server tick loop\nStopping server'
        with self.assertRaisesRegex(RuntimeError, 'Unclean'):
            self.play()

    def test_missing_clean_shutdown(self):
        self.server.stop.return_value = 1
        with self.assertRaisesRegex(RuntimeError, 'Unclean'):
            self.play()

    def test_existing_hold_mode_still_hands_a_client_the_connection(self):
        with mock.patch.object(live, 'LiveServer', return_value=self.server), \
                mock.patch.object(live.sys, 'stdin', io.StringIO()), redirect_stdout(self.output):
            live.bridge_session('26.3')
        self.server.stop.assert_called_once_with()
        self.assertFalse(list(self.folder.iterdir()))
        self.assertEqual(json.loads(self.output.getvalue())['rconPassword'], self.server.password)
