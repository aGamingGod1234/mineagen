import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

TOOL = Path(__file__).resolve().parents[1] / 'split-big-files'
CORE = 'src/main/java/p/Core.java'
PIECE = 'src/main/java/p/Help.java'

SOURCE = '''package p;

import java.util.List;
import java.util.function.IntSupplier;

/** A small stand-in for the big files. */
public final class Core {
	private static final int LIMIT = 3;
	private int total = 5;
	private int asked;

	Core() {
		total += 1;
	}

	/** Uses {@link #help}. */
	int first(int k) {
		return help(k) + total;
	}

	private int help(int k) {
		asked++; // one more
		return Math.min(k, LIMIT) + total + named(this) + List.of(1).size();
	}

	static int named(Object any) {
		return any.toString().length();
	}

	IntSupplier later() {
		int total = 9;
		return () -> total;
	}
}
'''
# help and what only it uses move out; `later` is on no list, so it stays
SPEC = f'FILE {CORE} core\nKEEP total named\nPIECE Help helper "The helping part."\n help asked LIMIT\n'
OTHER = 'package p;\n\n/** Near {@link Core#LIMIT}. */\nfinal class Other {\n\tint limit() { return Core.LIMIT; }\n}\n'
SWITCH = 'side: server\ndefault: off\nreader: Core.java help (per call)\nreader: Core.java first (per call)\n'


def run(*command, cwd, check=True):
	done = subprocess.run([str(part) for part in command], cwd=cwd, capture_output=True, text=True)
	if check and done.returncode:
		raise AssertionError(done.stdout + done.stderr)
	return done


class SplitBigFilesTest(unittest.TestCase):
	def setUp(self):
		self.folder = Path(tempfile.mkdtemp())
		self.addCleanup(shutil.rmtree, self.folder)
		self.spec = self.folder / 'small.cut'
		self.spec.write_text(SPEC)
		self.repo = self.folder / 'repo'
		self.put(self.repo, CORE, SOURCE)
		self.put(self.repo, 'src/main/java/p/Other.java', OTHER)
		self.put(self.repo, 'coordinator/src/switches/help.big.txt', SWITCH)
		self.put(self.repo, 'scripts/keep.txt', 'x\n')

	def put(self, root, name, text):
		path = root / name
		path.parent.mkdir(parents=True, exist_ok=True)
		path.write_text(text)

	def text(self, name):
		return (self.repo / name).read_text()

	def split(self, *before, check=True):
		return run(sys.executable, '-B', TOOL / 'split.py', *before, self.repo, self.spec, cwd=self.folder, check=check)

	def files(self):
		return {str(path.relative_to(self.repo)): path.read_text() for path in self.repo.rglob('*') if path.is_file() and '.git' not in path.parts}

	def git(self, *arguments, check=True):
		return run('git', '-c', 'user.name=t', '-c', 'user.email=t@users.noreply.github.com', '-c', 'core.hooksPath=/dev/null', *arguments, cwd=self.repo, check=check).stdout.strip()

	def carry(self, commit):
		# carry.sh commits for the lane, so the identity has to be the checkout's own
		return run('bash', TOOL / 'carry.sh', commit, self.spec, cwd=self.repo, check=False)

	def start(self):
		self.git('init', '-q', '-b', 'main')
		self.git('config', 'user.name', 't')
		self.git('config', 'user.email', 't@users.noreply.github.com')
		self.git('config', 'core.hooksPath', '/dev/null')
		self.git('config', 'rerere.enabled', 'true')
		self.git('add', '-A')
		self.git('commit', '-qm', 'before')
		self.git('branch', 'lane')
		self.split()
		self.git('add', '-A')
		self.git('commit', '-qm', 'split')
		cut = self.git('rev-parse', 'HEAD')
		self.git('checkout', '-q', 'lane')
		return cut

	def test_moves_the_listed_lines_and_mends_every_address(self):
		self.split()
		core, piece = self.text(CORE), self.text(PIECE)
		self.assertIn('final Help helper = new Help(this);', core)
		self.assertIn('return helper.help(k) + total;', core)
		self.assertIn('{@link Help#help}', core)
		self.assertNotIn('LIMIT', core)
		self.assertIn('asked++; // one more', piece)
		self.assertIn('return Math.min(k, LIMIT) + core.total + named(core) + List.of(1).size();', piece)
		self.assertIn('return () -> total;', core)
		self.assertIn('return Help.LIMIT;', self.text('src/main/java/p/Other.java'))
		self.assertEqual(SWITCH.replace('Core.java help', 'Help.java help'), self.text('coordinator/src/switches/help.big.txt'))

	def test_the_same_commit_gives_the_same_files_and_a_second_run_changes_nothing(self):
		self.split()
		once = self.files()
		self.assertIn('nothing to do', self.split().stdout)
		self.assertEqual(once, self.files())
		shutil.rmtree(self.repo / 'src')
		self.put(self.repo, CORE, SOURCE)
		self.put(self.repo, 'src/main/java/p/Other.java', OTHER)
		self.put(self.repo, 'coordinator/src/switches/help.big.txt', SWITCH)
		self.split()
		self.assertEqual(once, self.files())

	def test_a_file_with_the_name_of_a_new_one_is_not_written_over(self):
		self.put(self.repo, PIECE, 'package p;\nfinal class Help {}\n')
		before = self.files()
		done = self.split(check=False)
		self.assertNotEqual(0, done.returncode)
		self.assertIn('Help', done.stderr)
		self.assertEqual(before, self.files())

	def test_a_line_that_does_not_come_through_is_named_and_nothing_is_written(self):
		sys.path.insert(0, str(TOOL))
		self.addCleanup(sys.path.remove, str(TOOL))
		sys.dont_write_bytecode = True
		import split
		self.addCleanup(split.written.clear)
		sp = split.spec(str(self.spec))
		split.cut(str(self.repo), sp)
		new, piece = split.written[str(self.repo / CORE)], split.written[str(self.repo / PIECE)]
		self.assertEqual(([], []), split.unplaced(sp, 'Core', SOURCE, new, {'Help': piece}))
		self.assertEqual(['asked++; // one more'], split.unplaced(sp, 'Core', SOURCE, new, {'Help': piece.replace('\t\tasked++; // one more\n', '')})[0])
		self.assertEqual((['total += 1;'], ['total += 2;']), split.unplaced(sp, 'Core', SOURCE, new.replace('+= 1', '+= 2'), {'Help': piece}))
		self.assertEqual(([], ['asked++; // one more']), split.unplaced(sp, 'Core', SOURCE, new, {'Help': piece.replace('\t\tasked++; // one more\n', '\t\tasked++; // one more\n' * 2)}))

	def test_a_branch_keeps_its_own_changes_in_the_file_their_code_moved_to(self):
		cut = self.start()
		theirs = SOURCE.replace('asked++; // one more', 'asked += 2; // two more').replace('int first(int k) {', 'int fresh() { return LIMIT; }\n\n\tint first(int k) {').replace('return any.toString()', 'return any.toString().trim()')
		self.put(self.repo, CORE, theirs)
		self.git('commit', '-qam', 'the lane\'s own work')
		done = self.carry(cut)
		self.assertEqual(0, done.returncode, done.stdout + done.stderr)
		self.assertIn('asked += 2; // two more', self.text(PIECE))
		self.assertIn('int fresh() { return LIMIT; }', self.text(CORE))
		self.assertIn('import static p.Help.LIMIT;', self.text(CORE))
		self.assertIn('toString().trim()', self.text(CORE))
		self.assertRegex(done.stdout, r'on no list[^\n]*\n  Core fresh\n')
		self.assertNotIn('Core later', done.stdout)
		self.assertEqual('', self.git('status', '--porcelain'))
		self.assertEqual(cut, self.git('rev-parse', 'HEAD^2'))
		cache = self.repo / '.git/rr-cache'
		self.assertEqual([], list(cache.iterdir()) if cache.exists() else [])
		again = self.carry(cut)
		self.assertIn('already past', again.stdout)

	def test_a_branch_the_split_does_not_fit_is_left_as_it_was(self):
		cut = self.start()
		self.put(self.repo, PIECE, 'package p;\nfinal class Help {}\n')
		self.git('add', '-A')
		self.git('commit', '-qm', 'a file of that name')
		before = self.git('rev-parse', 'HEAD')
		done = self.carry(cut)
		self.assertNotEqual(0, done.returncode)
		self.assertIn('STOP', done.stdout)
		self.assertEqual((before, ''), (self.git('rev-parse', 'HEAD'), self.git('status', '--porcelain')))


if __name__ == '__main__':
	unittest.main()
