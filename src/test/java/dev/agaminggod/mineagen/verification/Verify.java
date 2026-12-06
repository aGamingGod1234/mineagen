package dev.agaminggod.mineagen.verification;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Objects;

public final class Verify {
	private Verify() {}

	public static void check(boolean condition, String message) {
		if (!condition) throw new AssertionError(message);
	}

	public static void assertTrue(boolean condition, String message) {
		if (!condition) throw new AssertionError(message);
	}

	public static void assertFalse(boolean condition, String message) {
		if (condition) throw new AssertionError(message);
	}

	public static void assertEquals(Object expected, Object actual, String label) {
		if (!Objects.equals(expected, actual)) throw new AssertionError(label + ": expected=" + expected + " actual=" + actual);
	}

	public static void assertThrows(Runnable action, String label) {
		try { action.run(); } catch (RuntimeException | AssertionError expected) { return; }
		throw new AssertionError("Expected failure: " + label);
	}

	public static void assertThrows(Class<? extends Throwable> type, Runnable action, String label) {
		try { action.run(); } catch (Throwable thrown) { if (type.isInstance(thrown)) return; throw new AssertionError(label + ": unexpected " + thrown, thrown); }
		throw new AssertionError("Expected " + type.getSimpleName() + ": " + label);
	}

	public static void restoreProperty(String name, String value) {
		if (value == null) System.clearProperty(name); else System.setProperty(name, value);
	}

	public static void deleteTree(Path root) throws IOException {
		if (!Files.exists(root)) return;
		try (var stream = Files.walk(root)) {
			for (Path entry : stream.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(entry);
		}
	}
}
