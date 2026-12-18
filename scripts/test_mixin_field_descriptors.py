"""F21 regressions against compiled fields and the real checker CLI (stdlib only)."""
import importlib.util
import json
import pathlib
import shutil
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch
import zipfile


SPEC = importlib.util.spec_from_file_location(
    'field_mixin_checker', pathlib.Path(__file__).with_name('check-mixin-targets.py'))
checker = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(checker)


class FieldDescriptorsTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.temporary = tempfile.TemporaryDirectory()
        cls.addClassCleanup(cls.temporary.cleanup)
        cls.root = pathlib.Path(cls.temporary.name)
        java = cls.root / 'Target.java'
        java.write_text('''package fixture;
interface Fields { String LABEL = "label"; }
class Parent implements Fields { public float inherited; public float hidden; }
public class Target extends Parent {
    public float xBobO;
    public int hidden;
    public String[] names;
    public void draw() {}
}
''')
        classes = cls.root / 'classes'
        subprocess.run(['javac', '-J-XX:TieredStopAtLevel=1', '-J-Xmx128m', '-d', str(classes), str(java)],
                       check=True, capture_output=True)
        cls.jar = cls.root / 'fixture.jar'
        with zipfile.ZipFile(cls.jar, 'w') as zf:
            for item in sorted(classes.rglob('*')):
                if item.is_file():
                    zf.write(item, item.relative_to(classes))
        cls.fixture_jar = checker.Jar([str(cls.jar)], 'javap')
        (cls.root / 'scripts').mkdir()
        cls.script = cls.root / 'scripts/check-mixin-targets.py'
        shutil.copyfile(SPEC.origin, cls.script)
        resources = cls.root / 'src/main/resources'
        resources.mkdir(parents=True)
        (resources / 'mineagen.mixins.json').write_text(
            json.dumps({'package': 'fixture', 'mixins': ['Hands']}))
        cls.source = cls.root / 'src/main/java/fixture/Hands.java'
        cls.source.parent.mkdir(parents=True)

    def write_source(self, field, descriptor):
        self.source.write_text('@Mixin(targets = "fixture.Target") class Hands { '
            '@Inject(method = "draw", at = @At(value = "FIELD", target = '
            '"Lfixture/Target;' + field + ':' + descriptor + '")) void hook() {} '
            '@Accessor("xBobO") abstract float bob(); }')

    def run_cli(self, field, descriptor):
        self.write_source(field, descriptor)
        return subprocess.run([sys.executable, str(self.script), 'fixture', str(self.jar)],
                              text=True, capture_output=True)

    def check_in_process(self, field, descriptor):
        self.write_source(field, descriptor)
        with patch.object(checker, 'configs', return_value=['fixture.Hands']), \
                patch.object(checker, 'source_for', return_value=str(self.source)):
            return checker.check(self.fixture_jar, 'fixture')

    def test_same_name_wrong_primitive_descriptor_fails_cli(self):
        valid = self.run_cli('xBobO', 'F')
        self.assertEqual(valid.returncode, 0, valid.stdout + valid.stderr)
        invalid = self.run_cli('xBobO', 'I')
        self.assertEqual(invalid.returncode, 1, invalid.stdout + invalid.stderr)
        self.assertIn('@At field fixture.Target.xBobO:I has no matching descriptor', invalid.stdout)

    def test_inherited_field_descriptors_are_checked(self):
        for name, descriptor in [('inherited', 'F'), ('LABEL', 'Ljava/lang/String;'),
                                 ('hidden', 'F'), ('hidden', 'I'), ('names', '[Ljava/lang/String;')]:
            with self.subTest(name=name, descriptor=descriptor):
                _, problems = self.check_in_process(name, descriptor)
                self.assertEqual(problems, [])
        for name, descriptor in [('inherited', 'I'), ('LABEL', 'I'),
                                 ('hidden', 'J'), ('names', 'Ljava/lang/String;')]:
            with self.subTest(name=name, descriptor=descriptor):
                _, problems = self.check_in_process(name, descriptor)
                self.assertTrue(any('has no matching descriptor' in p for p in problems), problems)

    def test_members_preserve_descriptors_through_inheritance(self):
        _, fields = self.fixture_jar.members('fixture.Target')
        self.assertEqual(set(fields['hidden']), {'I', 'F'})
        self.assertEqual(fields['inherited'], ['F'])
        self.assertEqual(fields['LABEL'], ['Ljava/lang/String;'])
        self.assertEqual(fields['names'], ['[Ljava/lang/String;'])
        _, parent_fields = self.fixture_jar.members('fixture.Parent')
        self.assertEqual(parent_fields['hidden'], ['F'])

    def test_missing_field_keeps_existing_diagnostic(self):
        _, problems = self.check_in_process('missing', 'F')
        self.assertTrue(any('@At field fixture.Target.missing does not exist' in p for p in problems), problems)


if __name__ == '__main__':
    unittest.main()
