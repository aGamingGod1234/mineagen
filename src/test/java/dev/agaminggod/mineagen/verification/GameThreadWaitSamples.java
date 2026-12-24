package dev.agaminggod.mineagen.verification;

import java.io.IOException;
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
			"GameThreadWaitSamples.Store.clear > Files.newOutputStream",
			"GameThreadWaitSamples.force > FileChannel.force",
			"GameThreadWaitSamples.fromElsewhere > Files.copy",
			"GameThreadWaitSamples.fromElsewhere > Files.move",
			"GameThreadWaitSamples.fromElsewhere > Files.readAllBytes",
			"GameThreadWaitSamples.look > Level.hasChunkAt",
			"GameThreadWaitSamples.report > lock GameThreadWaitSamples.Disk, which another thread holds during GameThreadWaitSamples.Disk.hold > LockSupport.parkNanos",
			"GameThreadWaitSamples.report > lock GameThreadWaitSamples.left, which another thread holds during GameThreadWaitSamples.slowly > TimeUnit.sleep",
			"GameThreadWaitSamples.report > lock GameThreadWaitSamples.lent, which another thread holds during GameThreadWaitSamples.slowly > GameThreadWaitSamples.slowly > Files.size",
			"GameThreadWaitSamples.report > lock GameThreadWaitSamples.shared, which another thread holds during GameThreadWaitSamples.slowly > Thread.sleep",
			"GameThreadWaitSamples.tick > CompletableFuture.join",
			"GameThreadWaitSamples.tick > Files.createTempFile",
			"GameThreadWaitSamples.tick > Level.isLoaded",
			"GameThreadWaitSamples.tick > Thread.sleep"
	);

	interface Store {
		void store(String text) throws IOException;

		default void clear() throws IOException { Files.newOutputStream(Path.of("sample")); }
	}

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
	private Runnable unrelated;
	private AutoCloseable open;
	private ExecutorService worker;
	private Store store;
	private FileChannel channel;
	private CompletableFuture<String> answer;

	void register() {
		ServerTickEvents.END_SERVER_TICK.register(this::tick);
	}

	private void tick(MinecraftServer server) {
		try {
			store.store("through an interface");
			append();
			Thread.sleep(1L);
			allowed();
			open.close();
			disk.clear();
			store.store(FirstUse.TEXT);
		} catch (Exception ignored) { }
		answer.join();
		look(server.overworld());
		ask(server.overworld()::isLoaded, new ArrayList<>());
		report();
		Runnable here = () -> { try { Files.createTempFile("sample", ""); } catch (IOException ignored) { } };
		worker.execute(unrelated);
		here.run();
		// Work for another thread may wait, also when a method of the mod passes it on.
		worker.execute(this::slowly);
		worker.execute(disk::hold);
		Util.ioPool().execute(this::slowly);
		CompletableFuture.runAsync(this::slowly, Util.ioPool());
		worker.execute(() -> fromElsewhere(server));
		for (Runnable task = forTheTick.poll(); task != null; task = forTheTick.poll()) task.run();
		later(() -> { try { Files.delete(Path.of("sample")); } catch (IOException ignored) { } });
	}

	private void later(Runnable task) { worker.submit(task); }

	/** Another thread leaves work for the tick: that work may not wait, and this thread does not do it with the lock in its hand. */
	private void fromElsewhere(MinecraftServer server) {
		synchronized (quiet) {
			leave(() -> { try { Files.copy(Path.of("sample"), Path.of("other")); } catch (IOException ignored) { } });
			server.execute(() -> { try { Files.move(Path.of("sample"), Path.of("other")); } catch (IOException ignored) { } });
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
		synchronized (left) { store = null; }
		synchronized (disk) { store = null; }
	}

	private void slowly() {
		synchronized (quiet) { answer = null; }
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
