package dev.agaminggod.mineagen.server;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The one thread on which the control menu's small files are read and written: saved keys, the boat page's settings, and
 * where the AI side is installed. One thread, so what a player did first is done and answered first. Give it work with
 * {@code thread().execute(...)}, and hand what touches the world back with {@code server.execute(...)}.
 */
final class MenuFiles {
	private static final ExecutorService THREAD = Executors.newSingleThreadExecutor(task -> {
		Thread thread = new Thread(task, "mineagen-menu-files");
		thread.setDaemon(true);
		return thread;
	});

	private MenuFiles() { }

	static ExecutorService thread() { return THREAD; }
}
