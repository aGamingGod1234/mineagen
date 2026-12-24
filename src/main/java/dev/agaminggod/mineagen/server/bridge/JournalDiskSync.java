package dev.agaminggod.mineagen.server.bridge;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Forces the action journal's written frames to the disk on a thread of its own, so appending one waits for no disk.
 * Rewriting the journal smaller still does, once in thousands of orders.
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
	private boolean failing;
	/** After a refused force a later one can report success without the refused bytes: nothing more counts as confirmed in this file. */
	private boolean doubtful;
	private long writtenBytes;
	private long forcedBytes;
	private long begunAt = System.nanoTime() - SPACING_NANOS;

	JournalDiskSync(Path path, Force force, long forcedBytes) {
		this.path = path;
		this.force = force;
		this.forcedBytes = forcedBytes;
	}

	/** Everything before this position is on the disk for certain. */
	synchronized long forcedBytes() {
		return forcedBytes;
	}

	/** The file has been written up to here. Never waits for the disk. */
	synchronized void request(long writtenBytes) {
		this.writtenBytes = writtenBytes;
		schedule();
	}

	private synchronized void schedule() {
		if (owed || closed) return;
		owed = true;
		DISK.schedule(this::push, Math.max(0L, begunAt + SPACING_NANOS - System.nanoTime()), TimeUnit.NANOSECONDS);
	}

	/** Forces what is owed now instead of at its time. Never waits for the disk. */
	synchronized void hurry() {
		if (owed && !closed) DISK.execute(this::push);
	}

	/** Replaces the file with one already forced, after any running force has let go of the old one; gives the new length. */
	void replacing(LongSupplier replacement) {
		synchronized (file) {
			long length = replacement.getAsLong();
			synchronized (this) {
				writtenBytes = forcedBytes = length;
				owed = false;
				doubtful = false;
			}
		}
	}

	/** Waits for a running force, then forces what is still owed. A disk error is logged, so the caller's own closing goes on. */
	void close() {
		synchronized (file) {
			synchronized (this) {
				if (closed) return;
			}
			push();
			synchronized (this) {
				closed = true;
			}
		}
	}

	private void push() {
		synchronized (file) {
			long written;
			synchronized (this) {
				if (closed || !owed) return;
				owed = false;
				begunAt = System.nanoTime();
				written = writtenBytes;
			}
			try {
				force.force(path);
				failing = false;
				synchronized (this) {
					if (!doubtful) forcedBytes = Math.max(forcedBytes, written);
				}
			} catch (IOException | RuntimeException failure) {
				if (!failing) LOGGER.warn("Could not force the action journal to the disk, trying again every second; a power cut may lose its newest actions: {}", failure.toString());
				failing = true;
				doubtful = true;
				schedule();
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
