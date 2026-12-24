package dev.agaminggod.mineagen.server.bridge;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Forces the action journal's written frames to the disk on a thread of its own, so no server tick waits for the disk.
 *
 * <p>A written frame survives the end of this process whether or not it was forced; only a power cut or a system crash
 * can lose the newest ones. The world goes back to its last save then, which is far older than {@link #SPACING_NANOS}.
 */
final class JournalDiskSync {
	/** The first frame after a pause is forced at once, later ones together, this long after the last force began. */
	static final long SPACING_NANOS = TimeUnit.SECONDS.toNanos(1L);
	private static final Logger LOGGER = LoggerFactory.getLogger(JournalDiskSync.class);
	private static final ScheduledThreadPoolExecutor DISK = disk();

	/** Forces the file at a path; replaced by verification. */
	interface Force {
		void force(Path path) throws IOException;

		// A handle of its own: on Windows a write waits for a force on the same handle.
		Force DISK = path -> {
			try (FileChannel channel = FileChannel.open(path, StandardOpenOption.WRITE)) {
				channel.force(true);
			}
		};
	}

	private final Path path;
	private final Force force;
	/** Held while the file is open here: Windows cannot replace an open file. */
	private final Object file = new Object();
	private boolean owed;
	private boolean closed;
	private long begunAt = System.nanoTime() - SPACING_NANOS;

	JournalDiskSync(Path path, Force force) {
		this.path = path;
		this.force = force;
	}

	/** Never waits for the disk. */
	synchronized void request() {
		if (owed || closed) return;
		owed = true;
		DISK.schedule(this::push, Math.max(0L, begunAt + SPACING_NANOS - System.nanoTime()), TimeUnit.NANOSECONDS);
	}

	/** Forces what is owed now instead of at its time. Never waits for the disk. */
	synchronized void hurry() {
		if (owed && !closed) DISK.execute(this::push);
	}

	/** Replaces the file with one already forced, after any running force has let go of the old one. */
	void replacing(Runnable replacement) {
		synchronized (file) {
			replacement.run();
		}
	}

	/** Waits for a running force. True when written frames have not been forced yet: the caller forces them. */
	boolean close() {
		synchronized (file) {
			synchronized (this) {
				closed = true;
				return owed;
			}
		}
	}

	private void push() {
		synchronized (file) {
			synchronized (this) {
				if (closed || !owed) return;
				owed = false;
				begunAt = System.nanoTime();
			}
			try {
				force.force(path);
			} catch (IOException | RuntimeException failure) {
				LOGGER.warn("Could not force the action journal to the disk; a power cut may lose its newest actions: {}", failure.toString());
			}
		}
	}

	private static ScheduledThreadPoolExecutor disk() {
		ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1, task -> {
			Thread thread = new Thread(task, "mineagen-journal-disk");
			thread.setDaemon(true);
			return thread;
		});
		executor.setKeepAliveTime(10L, TimeUnit.SECONDS);
		executor.allowCoreThreadTimeOut(true);
		return executor;
	}
}
