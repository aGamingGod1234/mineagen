package dev.agaminggod.mineagen.verification;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.Level;

/** A mod that is only read, never run: one of each thing GameThreadWaitVerification must name, and what it must leave alone. */
final class GameThreadWaitSamples {
	static final List<String> EXPECTED = List.of(
			"GameThreadWaitSamples.Disk.store > Files.writeString",
			"GameThreadWaitSamples.force > FileChannel.force",
			"GameThreadWaitSamples.look > Level.hasChunkAt",
			"GameThreadWaitSamples.report > lock GameThreadWaitSamples.shared, which another thread holds during GameThreadWaitSamples.slowly > Thread.sleep",
			"GameThreadWaitSamples.tick > CompletableFuture.join",
			"GameThreadWaitSamples.tick > Thread.sleep"
	);

	interface Store { void store(String text) throws IOException; }

	static final class Disk implements Store {
		@Override
		public void store(String text) throws IOException { Files.writeString(Path.of("sample"), text); }
	}

	private final Object shared = new Object();
	private final Object quiet = new Object();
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
		} catch (IOException | InterruptedException ignored) { }
		answer.join();
		look(server.overworld());
		report();
		// Work for another thread may wait, also when a method of the mod passes it on.
		worker.execute(this::slowly);
		later(() -> { try { Files.delete(Path.of("sample")); } catch (IOException ignored) { } });
	}

	private void later(Runnable task) { worker.submit(task); }

	private void append() throws IOException { force(); }

	private void force() throws IOException { channel.force(true); }

	private void allowed() throws IOException { Files.size(Path.of("sample")); }

	private boolean look(Level level) { return level.hasChunkAt(BlockPos.ZERO); }

	private void report() {
		synchronized (quiet) { store = null; }
		synchronized (shared) { store = new Disk(); }
	}

	private void slowly() {
		synchronized (quiet) { answer = null; }
		synchronized (shared) {
			try { Thread.sleep(1_000L); } catch (InterruptedException ignored) { }
		}
	}

	private void neverCalled() throws IOException { Files.createFile(Path.of("sample")); }
}
