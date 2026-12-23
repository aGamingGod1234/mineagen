// Run in the architecture job with a JDK, including on documentation-only changes.
import assert from 'node:assert/strict';
import { mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import test from 'node:test';
import { java } from './source.mjs';

test('Java registration binds a reported class to its own verification method', t => {
	const dir = mkdtempSync(join(tmpdir(), 'architecture-index-'));
	t.after(() => rmSync(dir, { recursive: true, force: true }));
	const file = join(dir, 'VerificationMain.java').replaceAll('\\', '/');
	function inspect(body) {
		writeFileSync(file, `class VerificationMain {
			static void main(String[] args) { verifyAll(); }
			static void verifyAll() {
				// runSuite(Comment.class, Comment::verify);
				String example = "runSuite(StringOnly.class, StringOnly::verify)";
				${body}
			}
			static void unused() { runSuite(Unused.class, Unused::verify); }
		}`);
		return java([file]).get(file);
	}
	const valid = inspect('runSuite(Mining.class, Mining::verify); runSuite(game.Swim.class, game.Swim::verify);');
	assert.deepEqual([...valid.verification], ['Mining', 'Swim']);
	assert.deepEqual([...valid.entry], ['verifyAll']);
	for (const body of [
		'runSuite(Mining.class, Swimming::verify);',
		'runSuite(Mining.class, Mining::ignored);',
		'runSuite(Mining.class, () -> 1);',
		'runSuite(a.Mining.class, b.Mining::verify);',
	]) assert.throws(() => inspect(body), /Invalid Java suite registration/);
	assert.throws(() => inspect('runSuite(Mining.class, Mining::verify); runSuite(Mining.class, Mining::verify);'),
		/Duplicate Java registration/);
});
