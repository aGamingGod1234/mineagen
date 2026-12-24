"""live-server.py --from-build starts the server that ./gradlew writeServerLaunch described, without Gradle."""
import importlib.util
import json
import os
import tempfile
import unittest
from pathlib import Path
from unittest import mock

ROOT = Path(__file__).resolve().parents[2]
spec = importlib.util.spec_from_file_location('live_server_from_build', ROOT / 'scripts/live-server.py')
live_server = importlib.util.module_from_spec(spec)
spec.loader.exec_module(live_server)


class FromBuild(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        patch = mock.patch.object(live_server, 'ROOT', str(self.root))
        patch.start()
        self.addCleanup(patch.stop)
        values = mock.patch.object(live_server, 'properties', return_value={'mc_compat': '26.3'})
        values.start()
        self.addCleanup(values.stop)

    def test_the_servers_own_properties_come_after_the_builds(self):
        (self.root / 'build/live-server').mkdir(parents=True)
        (self.root / 'build/live-server/launch-26.2.json').write_text(json.dumps({
            'java': '/jdk/bin/java', 'jvmArgs': ['-Dmineagen.bridgeSecretFile=/dev/secret', '-Dfabric.dli.env=server'],
            'classpath': ['/a b/main', '/c.jar'], 'mainClass': 'launch.Main', 'args': []}))
        server = live_server.LiveServer('26.2', jvm_args=['-Dmineagen.bridgeSecretFile=/own secret'], from_build=True)
        self.assertTrue(server.skip_build, 'no Gradle for the voice add-on either')
        command, directory = server._server_command()
        self.assertEqual(command, ['/jdk/bin/java', '-Dmineagen.bridgeSecretFile=/dev/secret', '-Dfabric.dli.env=server',
                                   '-XX:TieredStopAtLevel=1', '-XX:+UseSerialGC',
                                   '-Dmineagen.bridgeSecretFile=/own secret', '-cp', os.pathsep.join(['/a b/main', '/c.jar']),
                                   'launch.Main', 'nogui'])
        self.assertEqual(directory, server.run_dir)

    def test_a_missing_description_is_an_error(self):
        with self.assertRaisesRegex(FileNotFoundError, 'writeServerLaunch'):
            live_server.LiveServer('26.2', from_build=True)._server_command()

    def test_without_the_flag_gradle_runs_the_server(self):
        command, directory = live_server.LiveServer('26.2')._server_command()
        self.assertIn(':runServer', command)
        self.assertEqual(directory, str(self.root))


if __name__ == '__main__':
    unittest.main()
