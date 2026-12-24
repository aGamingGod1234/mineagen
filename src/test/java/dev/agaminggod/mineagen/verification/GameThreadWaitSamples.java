package dev.agaminggod.mineagen.verification;

import java.io.IOException;
import java.net.Socket;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Predicate;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.Util;
import net.minecraft.world.level.Level;

/** A mod that is only read, never run: one of each thing GameThreadWaitVerification must name, and what it must leave alone. */
final class GameThreadWaitSamples {
	static final List<String> EXPECTED = List.of(
			"GameThreadWaitSamples.Disk.close > Files.delete",
			"GameThreadWaitSamples.Disk.store > Files.writeString",
			"GameThreadWaitSamples.FirstUse.<clinit> > Files.readString",
			"GameThreadWaitSamples.Old.drop > Files.deleteIfExists",
			"GameThreadWaitSamples.Store.clear > Files.newOutputStream",
			"GameThreadWaitSamples.force > FileChannel.force",
			"GameThreadWaitSamples.fromElsewhere > Files.copy",
			"GameThreadWaitSamples.fromElsewhere > Files.move",
			"GameThreadWaitSamples.fromElsewhere > Files.probeContentType",
			"GameThreadWaitSamples.fromElsewhere > Files.readAllBytes",
			"GameThreadWaitSamples.look > Level.hasChunkAt",
			"GameThreadWaitSamples.report > lock GameThreadWaitSamples.Disk, which another thread holds during GameThreadWaitSamples.Disk.hold > LockSupport.parkNanos",
			"GameThreadWaitSamples.report > lock GameThreadWaitSamples.left, which another thread holds during GameThreadWaitSamples.slowly > TimeUnit.sleep",
			"GameThreadWaitSamples.report > lock GameThreadWaitSamples.lent, which another thread holds during GameThreadWaitSamples.slowly > GameThreadWaitSamples.slowly > Files.size",
			"GameThreadWaitSamples.report > lock GameThreadWaitSamples.shared, which another thread holds during GameThreadWaitSamples.slowly > Thread.sleep",
			"GameThreadWaitSamples.static > Files.notExists",
			"GameThreadWaitSamples.static > OutputStream.write",
			"GameThreadWaitSamples.tick > CompletableFuture.join",
			"GameThreadWaitSamples.tick > Files.createDirectory",
			"GameThreadWaitSamples.tick > Files.createLink",
			"GameThreadWaitSamples.tick > Files.createTempFile",
			"GameThreadWaitSamples.tick > Files.getOwner",
			"GameThreadWaitSamples.tick > Level.isLoaded",
			"GameThreadWaitSamples.tick > Thread.sleep"
	);

	interface Store {
		void store(String text) throws IOException;

		default void clear() throws IOException { Files.newOutputStream(Path.of("sample")); }
	}

	/** Knows nothing of the interface its method serves. */
	static class Old { public void drop() throws IOException { Files.deleteIfExists(Path.of("sample")); } }

	interface Drops { void drop() throws IOException; }

	static final class OldDisk extends Old implements Drops { }

	static final class Disk implements Store, AutoCloseable {
		synchronized void hold() { LockSupport.parkNanos(1L); }

		@Override
		public void store(String text) throws IOException { Files.writeString(Path.of("sample"), text); }

		@Override
		public void close() throws IOException { Files.delete(Path.of("sample")); }
	}

	/** Read the first time somebody uses the class, on the thread of that somebody. */
	static final class FirstUse {
		static final String TEXT;

		static {
			try { TEXT = Files.readString(Path.of("sample")); } catch (IOException unreadable) { throw new ExceptionInInitializerError(unreadable); }
		}
	}

	private final Object shared = new Object();
	private final Object quiet = new Object();
	private final Object lent = new Object();
	private final Object left = new Object();
	private final ArrayDeque<Runnable> forTheTick = new ArrayDeque<>();
	private final Disk disk = new Disk();
	private Drops drops;
	private Runnable unrelated;
	private AutoCloseable open;
	private ExecutorService worker;
	private Store store;
	private FileChannel channel;
	private CompletableFuture<String> answer;

	void register() {
		ServerTickEvents.END_SERVER_TICK.register(this::tick);
		install(server -> KEPT.run());
	}

	private static Socket socket;
	private static final Runnable KEPT = () -> { try { Files.notExists(Path.of("sample")); socket.getOutputStream().write(1); } catch (IOException ignored) { } };

	private static void install(ServerTickEvents.EndTick each) { ServerTickEvents.END_SERVER_TICK.register(each); }

	private void tick(MinecraftServer server) {
		try {
			store.store("through an interface");
			append();
			Thread.sleep(1L);
			allowed();
			open.close();
			disk.clear();
			drops.drop();
			store.store(FirstUse.TEXT);
		} catch (Exception ignored) { }
		answer.join();
		look(server.overworld());
		ask(server.overworld()::isLoaded, new ArrayList<>());
		report();
		Runnable here = () -> { try { Files.createTempFile("sample", ""); } catch (IOException ignored) { } };
		worker.execute(unrelated);
		here.run();
		Runnable chosen;
		if (unrelated == null) chosen = () -> { try { Files.createDirectory(Path.of("sample")); } catch (IOException ignored) { } };
		else chosen = () -> { };
		chosen.run();
		Runnable one = unrelated == null ? () -> { try { Files.getOwner(Path.of("sample")); } catch (IOException ignored) { } } : () -> { };
		Runnable same = one;
		same.run();
		both(() -> { try { Files.createLink(Path.of("sample"), Path.of("other")); } catch (IOException ignored) { } });
		first(null);
		Runnable there;
		if (unrelated == null) there = () -> Files.isReadable(Path.of("sample"));
		else there = () -> Files.isWritable(Path.of("sample"));
		worker.execute(there);
		Runnable maybe = unrelated == null ? () -> Files.isExecutable(Path.of("sample")) : null;
		if (maybe != null) worker.execute(maybe);
		// Work for another thread may wait, also when a method of the mod passes it on.
		worker.execute(this::slowly);
		worker.execute(disk::hold);
		worker.execute(store == null ? this::slowly : unrelated);
		Util.ioPool().execute(this::slowly);
		CompletableFuture.runAsync(this::slowly, Util.ioPool());
		worker.execute(() -> fromElsewhere(server));
		for (Runnable task = forTheTick.poll(); task != null; task = forTheTick.poll()) task.run();
		later(() -> { try { Files.delete(Path.of("sample")); } catch (IOException ignored) { } });
	}

	private void later(Runnable task) { worker.submit(task); }

	private void both(Runnable task) {
		worker.execute(task);
		task.run();
	}

	private void first(Runnable task) {
		if (task == null) task = () -> { try { Files.isHidden(Path.of("sample")); } catch (IOException ignored) { } };
		worker.execute(task);
	}

	/** Another thread leaves work for the tick: that work may not wait, and this thread does not do it with the lock in its hand. */
	private void fromElsewhere(MinecraftServer server) {
		synchronized (quiet) {
			leave(() -> { try { Files.copy(Path.of("sample"), Path.of("other")); } catch (IOException ignored) { } });
			server.execute(() -> { try { Files.move(Path.of("sample"), Path.of("other")); } catch (IOException ignored) { } });
			server.execute(store == null ? () -> { try { Files.probeContentType(Path.of("sample")); } catch (IOException ignored) { } } : unrelated);
			answer.whenCompleteAsync((text, failure) -> { try { Files.readAllBytes(Path.of("sample")); } catch (IOException ignored) { } }, server);
		}
	}

	private void leave(Runnable task) { forTheTick.addLast(task); }

	/** Asks at once, though a list is filled beside it. */
	private void ask(Predicate<BlockPos> ready, List<String> names) {
		if (ready.test(BlockPos.ZERO)) names.add("here");
	}

	private void append() throws IOException { force(); }

	private void force() throws IOException { channel.force(true); }

	private void allowed() throws IOException { Files.size(Path.of("sample")); }

	private boolean look(Level level) { return level.hasChunkAt(BlockPos.ZERO); }

	private void report() {
		synchronized (quiet) { store = null; }
		synchronized (shared) { store = new Disk(); }
		synchronized (lent) { store = null; }
		Object copy = left;
		synchronized (copy) { store = null; }
		synchronized (disk) { store = null; }
	}

	private void slowly() {
		try {
			synchronized (quiet) {
				if (answer == null) return;
				answer = null;
			}
		} finally {
			LockSupport.parkNanos(1L);
		}
		synchronized (shared) {
			try { Thread.sleep(1_000L); } catch (InterruptedException ignored) { }
		}
		synchronized (left) {
			if (store == null) return;
			try { TimeUnit.SECONDS.sleep(1L); } catch (InterruptedException ignored) { }
		}
		synchronized (lent) {
			List.of("sample").forEach(name -> { try { Files.size(Path.of(name)); } catch (IOException ignored) { } });
		}
	}

	private void neverCalled() throws IOException { Files.createFile(Path.of("sample")); }
}
