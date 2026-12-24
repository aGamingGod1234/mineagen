package dev.agaminggod.mineagen.server.bridge;

import static dev.agaminggod.mineagen.verification.Verify.assertEquals;
import static dev.agaminggod.mineagen.verification.Verify.assertFalse;
import static dev.agaminggod.mineagen.verification.Verify.assertTrue;

import com.google.gson.JsonObject;
import dev.agaminggod.mineagen.agent.AgentDomainException;
import dev.agaminggod.mineagen.agent.AgentId;
import dev.agaminggod.mineagen.protocol.ActionType;
import dev.agaminggod.mineagen.server.runtime.ActionProvenance;
import dev.agaminggod.mineagen.server.runtime.ServerActionRequest;
import dev.agaminggod.mineagen.server.runtime.ServerActionResult;
import dev.agaminggod.mineagen.server.runtime.ServerActionState;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The action journal is forced to the disk beside the game, never in a tick, so a power cut can take its last second.
 * Whatever is left of that second, the journal opens again on the state after its last whole frame.
 */
public final class JournalPowerCutVerification {
	private static final AgentId AGENT = AgentId.parse("00000000-0000-4000-8000-000000000771");
	private static final UUID GOAL = UUID.fromString("00000000-0000-4000-8000-000000000772");

	private JournalPowerCutVerification() {
	}

	public static int verify() {
		try {
			Path directory = Files.createTempDirectory("mineagen-journal-power-");
			try {
				return noTickWaitsForTheDisk(directory) + aRefusedForceIsOwedStill(directory) + everyCutOpensAgain(directory)
						+ everyHoleOpensAgain(directory) + damageIsStillRefused(directory);
			} finally {
				dev.agaminggod.mineagen.verification.Verify.deleteTree(directory);
			}
		} catch (IOException | InterruptedException failure) {
			throw new AssertionError(failure);
		}
	}

	private static int noTickWaitsForTheDisk(Path directory) throws IOException, InterruptedException {
		AtomicInteger forces = new AtomicInteger();
		CountDownLatch begun = new CountDownLatch(1), diskReady = new CountDownLatch(1), again = new CountDownLatch(2);
		JournalDiskSync.Force slowDisk = path -> {
			forces.incrementAndGet();
			begun.countDown();
			again.countDown();
			try {
				if (!diskReady.await(20L, TimeUnit.SECONDS)) throw new IOException("the ticks waited for the disk");
			} catch (InterruptedException interrupted) {
				throw new IOException(interrupted);
			}
		};
		DurableActionJournal journal = DurableActionJournal.open(directory.resolve("slow-disk.journal"), 4_096, 16_384, DurableActionJournal.AppendHook.NONE, slowDisk);
		tick(journal, 0);
		tick(journal, 1);
		assertTrue(begun.await(10L, TimeUnit.SECONDS), "what was written is on its way to the disk");
		// If any of these waited for the disk, this thread could never let the disk go on.
		for (int order = 2; order < 200; order++) tick(journal, order);
		journal.worldSaving();
		assertEquals(1, forces.get(), "the ticks go on while the disk is busy");
		assertEquals(200, journal.snapshot().size(), "and every order is recorded");
		diskReady.countDown();
		assertTrue(again.await(10L, TimeUnit.SECONDS), "a world save sends the rest to the disk");
		journal.close();
		assertTrue(forces.get() <= 3, "all those ticks share a few forces, not one each: " + forces.get());
		try (DurableActionJournal reopened = DurableActionJournal.open(directory.resolve("slow-disk.journal"))) {
			assertEquals(200, reopened.snapshot().size(), "closing leaves the whole record");
		}

		// A disk that reports an error costs the game nothing: the record goes on.
		CountDownLatch failed = new CountDownLatch(1);
		try (DurableActionJournal broken = DurableActionJournal.open(directory.resolve("broken-disk.journal"), 16, 64, DurableActionJournal.AppendHook.NONE, path -> {
			failed.countDown();
			throw new IOException("disk error");
		})) {
			tick(broken, 0);
			tick(broken, 1);
			assertTrue(failed.await(10L, TimeUnit.SECONDS), "the disk was asked");
			tick(broken, 2);
			assertEquals(3, broken.snapshot().size(), "orders are recorded while the disk fails");
		}
		return 9;
	}

	/** One refusal is not the end of it: what was written is tried again without another order, and at a close. */
	private static int aRefusedForceIsOwedStill(Path directory) throws IOException, InterruptedException {
		Path path = directory.resolve("hiccup-disk.journal");
		CountDownLatch retried = new CountDownLatch(2);
		try (DurableActionJournal hiccup = DurableActionJournal.open(path, 16, 64, DurableActionJournal.AppendHook.NONE, file -> {
			retried.countDown();
			if (retried.getCount() > 0L) throw new IOException("disk error");
		})) {
			tick(hiccup, 0); // makes the file, forced as a whole
			tick(hiccup, 1);
			assertTrue(retried.await(10L, TimeUnit.SECONDS), "a refused force is tried again");
			// The disk may have dropped the refused bytes for good, so no later order may call them confirmed.
			hiccup.worldSaving();
			tick(hiccup, 2);
			tick(hiccup, 3);
		}
		byte[] dropped = Files.readAllBytes(path);
		int second = 8 + 8 + java.nio.ByteBuffer.wrap(dropped, 8, 4).getInt();
		Arrays.fill(dropped, second, second + 64, (byte) 0);
		Path left = directory.resolve("hiccup-dropped.journal");
		Files.write(left, dropped);
		try (DurableActionJournal reopened = DurableActionJournal.open(left)) {
			assertEquals(1, reopened.snapshot().size(), "bytes the disk once refused and then lost end the record there");
		}

		AtomicInteger refused = new AtomicInteger();
		CountDownLatch once = new CountDownLatch(1);
		DurableActionJournal closing = DurableActionJournal.open(path, 16, 64, DurableActionJournal.AppendHook.NONE, file -> {
			refused.incrementAndGet();
			once.countDown();
			throw new IOException("disk error");
		});
		assertTrue(once.await(10L, TimeUnit.SECONDS), "what an earlier process left without a confirmed force goes to the disk at the start");
		int before = refused.get();
		closing.close();
		assertTrue(refused.get() > before, "a close tries once more what the disk refused, and ends all the same");
		return 4;
	}

	/** Orders in every phase, cut after every byte of the last second, with the rest missing or left as zeros. */
	private static int everyCutOpensAgain(Path directory) throws IOException {
		Path whole = directory.resolve("whole.journal");
		List<Integer> ends = new ArrayList<>();
		List<List<DurableActionJournal.Entry>> states = new ArrayList<>();
		try (DurableActionJournal journal = DurableActionJournal.open(whole)) {
			tick(journal, 0);
			mark(whole, journal, ends, states); // forced to the disk; everything below is the last second
			tick(journal, 1);
			mark(whole, journal, ends, states);
			journal.terminalIfAcceptedForTick(done(1));
			journal.flushTickGroup();
			mark(whole, journal, ends, states);
			journal.queueAcknowledgement(AGENT, 7L, "order-1");
			journal.acceptForTick(order(2), GOAL);
			journal.flushTickGroup();
			mark(whole, journal, ends, states);
			journal.terminalIfAcceptedForTick(done(0));
			journal.flushTickGroup();
			mark(whole, journal, ends, states);
		}
		byte[] bytes = Files.readAllBytes(whole);
		assertEquals(ends.getLast(), bytes.length, "the last mark is the end of the record");
		Path cut = directory.resolve("cut.journal");
		int cuts = 0;
		for (int length = ends.getFirst(); length <= bytes.length; length++) {
			for (boolean zeros : new boolean[]{false, true}) {
				byte[] left = Arrays.copyOf(Arrays.copyOf(bytes, length), zeros ? bytes.length + 512 : length);
				Files.write(cut, left);
				int frames = 0;
				// Trailing zero bytes of a cut frame may equal what stood there: judge by content, not by where the cut was.
				while (frames + 1 < ends.size() && ends.get(frames + 1) <= left.length
						&& Arrays.equals(bytes, 0, ends.get(frames + 1), left, 0, ends.get(frames + 1))) frames++;
				List<DurableActionJournal.Entry> expected = states.get(frames);
				try (DurableActionJournal journal = DurableActionJournal.open(cut)) {
					if (!journal.snapshot().equals(expected)) throw new AssertionError("cut at " + length + (zeros ? " (zeros)" : "") + " did not open on its last whole frame");
					// What a restart does: orders left open end as uncertain and never run again; new ones are taken.
					journal.terminalizeAccepted(MultiplexedServerBridge::recoveryUncertainResult);
					for (DurableActionJournal.Entry known : expected) {
						try {
							journal.acceptForTick(known.request(), GOAL);
							throw new AssertionError("cut at " + length + ": a recorded order was taken again");
						} catch (AgentDomainException replay) {
							if (!"ACTION_REPLAY".equals(replay.code())) throw replay;
						}
					}
					tick(journal, 9);
				}
				try (DurableActionJournal journal = DurableActionJournal.open(cut)) {
					if (journal.snapshot().size() != expected.size() + 1) throw new AssertionError("cut at " + length + ": the record did not go on after the repair");
				}
				cuts++;
			}
		}
		assertTrue(cuts > 1_000, "every byte of the last second was a cut");
		return cuts;
	}

	/** The disk may keep a later page of the last second and lose an earlier one, or leave old bytes where frames were written. */
	private static int everyHoleOpensAgain(Path directory) throws IOException {
		Path whole = directory.resolve("holes.journal");
		List<Integer> ends = new ArrayList<>();
		List<List<DurableActionJournal.Entry>> states = new ArrayList<>();
		try (DurableActionJournal journal = DurableActionJournal.open(whole, 16, 64, DurableActionJournal.AppendHook.NONE, path -> {
			throw new IOException("the power goes before the disk confirms anything");
		})) {
			for (int order = 0; order < 8; order++) {
				tick(journal, order);
				mark(whole, journal, ends, states);
			}
		}
		byte[] bytes = Files.readAllBytes(whole);
		int holes = 0;
		java.util.Random old = new java.util.Random(12L);
		for (int start = ends.getFirst(); start < bytes.length; start += 23) for (int size : new int[] { 1, 700 }) for (boolean zeros : new boolean[] { true, false }) {
			byte[] left = bytes.clone();
			byte[] lost = new byte[Math.min(size, bytes.length - start)];
			if (!zeros) old.nextBytes(lost);
			System.arraycopy(lost, 0, left, start, lost.length);
			int same = 0;
			while (same + 1 < ends.size() && Arrays.equals(bytes, 0, ends.get(same + 1), left, 0, ends.get(same + 1))) same++;
			Path cut = directory.resolve("hole.journal");
			Files.write(cut, left);
			try (DurableActionJournal journal = DurableActionJournal.open(cut)) {
				if (!journal.snapshot().equals(states.get(same))) throw new AssertionError("hole of " + size + " at " + start + " did not open on the frame before it");
				tick(journal, 9);
			}
			try (DurableActionJournal journal = DurableActionJournal.open(cut)) {
				if (journal.snapshot().size() != states.get(same).size() + 1) throw new AssertionError("hole at " + start + ": the record did not go on after the repair");
			}
			holes++;
		}
		assertTrue(holes > 300, "holes all over the last second: " + holes);
		return holes;
	}

	private static int damageIsStillRefused(Path directory) throws IOException {
		Path path = directory.resolve("damaged.journal");
		try (DurableActionJournal journal = DurableActionJournal.open(path)) {
			for (int order = 0; order < 3; order++) tick(journal, order);
		}
		byte[] bytes = Files.readAllBytes(path);
		byte[] zeroed = bytes.clone();
		Arrays.fill(zeroed, 8, 24, (byte) 0);
		byte[] flipped = bytes.clone();
		flipped[40] ^= 1;
		byte[] length = bytes.clone();
		length[9] ^= 1; // the first order now seems longer than the file
		for (byte[] damaged : List.of(zeroed, flipped, length)) {
			Files.write(path, damaged);
			boolean refused = false;
			try {
				DurableActionJournal.open(path).close();
			} catch (AgentDomainException corrupt) {
				refused = "ACTION_JOURNAL_CORRUPT".equals(corrupt.code());
			}
			assertTrue(refused, "damage in what the disk had confirmed is no power cut");
		}
		assertFalse(Arrays.equals(zeroed, bytes), "the damage was real");
		return 4;
	}

	private static void mark(Path path, DurableActionJournal journal, List<Integer> ends, List<List<DurableActionJournal.Entry>> states) throws IOException {
		ends.add((int) Files.size(path));
		states.add(journal.snapshot());
	}

	private static void tick(DurableActionJournal journal, int order) {
		journal.acceptForTick(order(order), GOAL);
		journal.flushTickGroup();
	}

	private static ServerActionRequest order(int number) {
		JsonObject arguments = new JsonObject();
		arguments.addProperty("durationMs", 25L);
		return new ServerActionRequest(AGENT, 7L, "order-" + number, ActionType.WAIT, arguments,
				new ActionProvenance("codex", "gpt-5.6-sol", "high", "priority", "program", 1L, "step-" + number, number + 1L));
	}

	private static ServerActionResult done(int number) {
		ServerActionRequest request = order(number);
		return new ServerActionResult(request.agentId(), request.goalRevision(), request.actionId(), request.type(), request.traceId(),
				ServerActionState.SUCCEEDED, "DONE", "Done", 1L, 1L, true, true);
	}
}
