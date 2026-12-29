package dev.agaminggod.mineagen.server.bridge;

import static dev.agaminggod.mineagen.verification.Verify.assertEquals;
import static dev.agaminggod.mineagen.verification.Verify.assertTrue;

import com.google.gson.JsonObject;
import dev.agaminggod.mineagen.agent.AgentDomainException;
import dev.agaminggod.mineagen.agent.AgentId;
import dev.agaminggod.mineagen.protocol.ActionType;
import dev.agaminggod.mineagen.server.runtime.ActionProvenance;
import dev.agaminggod.mineagen.server.runtime.BreakOutcomeEvidence;
import dev.agaminggod.mineagen.server.runtime.ServerActionRequest;
import dev.agaminggod.mineagen.server.runtime.ServerActionResult;
import dev.agaminggod.mineagen.server.runtime.ServerActionState;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * The list of what each bot was told to do and how it ended, kept so that a restart neither does a thing twice nor
 * forgets how it ended. Random days with small lists, next to a plain map that follows the same rules by hand: some
 * changes one by one, some a whole game tick at once, the world closed in the middle, the file cut off anywhere.
 */
public final class JournalLifeVerification {
	private static final int LIVES = 30;
	private static final int STEPS = 90;
	private static final int ROOM = 6;
	private static final int REWRITE_AFTER = 12;
	private static final int KINDS = 14;
	private static final int ACCEPTED = 0;
	private static final int ENDED = 1;
	private static final int RECEIVED = 2;

	private JournalLifeVerification() {
	}

	public static int verify() {
		Path directory = null;
		try {
			directory = Files.createTempDirectory("mineagen-journal-life-");
			Counts counts = new Counts();
			for (int seed = 0; seed < LIVES; seed++) new Life(seed, directory, counts).play();
			for (int kind = 0; kind < KINDS; kind++) assertTrue(counts.kinds[kind] > 0, "change kind " + kind + " came up");
			assertTrue(counts.madeRoom > 0, "old finished actions made room for new ones");
			assertTrue(counts.madeRoomInTick > 0, "old finished actions made room within a tick");
			assertTrue(counts.full > 0, "the list was full of unfinished actions");
			assertTrue(counts.rewritten > 0, "the file was written anew");
			assertTrue(counts.lostTicks > 0, "the world closed in the middle of a tick");
			assertTrue(counts.cuts > 0, "the file was cut");
			return counts.checks;
		} catch (IOException exception) {
			throw new AssertionError(exception);
		} finally {
			remove(directory);
		}
	}

	private static void remove(Path directory) {
		if (directory == null) return;
		try (var files = Files.list(directory)) {
			for (Path file : files.toList()) Files.delete(file);
			Files.delete(directory);
		} catch (IOException ignored) {
			// A leftover in the temporary folder proves nothing about the journal.
		}
	}

	private static final class Counts {
		private final int[] kinds = new int[KINDS];
		private int checks;
		private int madeRoom;
		private int madeRoomInTick;
		private int full;
		private int rewritten;
		private int lostTicks;
		private int cuts;
	}

	private record Line(ServerActionRequest request, UUID goal, int phase, ServerActionResult result) { }

	private static final class Life {
		private final Random random;
		/** Of its own: how long the file is depends a little on how fast the disk was. */
		private final Random cutting;
		private final int seed;
		private final Path path;
		private final Path copy;
		private final Counts counts;
		private final AgentId[] bots;
		private final UUID[] goals = { new UUID(1L, 1L), new UUID(1L, 2L), null };
		private DurableActionJournal journal;
		/** What the file holds, and what it will hold once this tick is written. */
		private Map<String, Line> kept = new LinkedHashMap<>();
		private Map<String, Line> tick;
		private final LinkedHashSet<String> receipts = new LinkedHashSet<>();
		/** How long the file was after each change since it was last written anew, and what it held then. */
		private final List<Long> lengths = new ArrayList<>();
		private final List<Map<String, Line>> held = new ArrayList<>();
		private int next;
		private int step;
		private String change = "nothing yet";

		private Life(int seed, Path directory, Counts counts) {
			this.seed = seed;
			this.counts = counts;
			this.random = new Random(seed * 104_729L + 7L);
			this.cutting = new Random(seed);
			this.path = directory.resolve("life-" + seed);
			this.copy = directory.resolve("cut-" + seed);
			this.bots = new AgentId[] { new AgentId(new UUID(seed, 1L)), new AgentId(new UUID(seed, 2L)) };
			open();
		}

		private String at(String text) {
			return text + " (life " + seed + ", change " + step + ": " + change + ")";
		}

		private void open() {
			journal = DurableActionJournal.open(path, ROOM, REWRITE_AFTER, DurableActionJournal.AppendHook.NONE, file -> { });
		}

		private void play() throws IOException {
			for (step = 0; step < STEPS; step++) {
				long rewritten = journal.performanceSnapshotForVerification().compactionCount();
				Map<String, Line> before = kept;
				change();
				boolean anew = journal.performanceSnapshotForVerification().compactionCount() > rewritten;
				if (anew) counts.rewritten++;
				remember(anew, before);
				same();
				if (cutting.nextInt(30) == 0) cut();
				if (random.nextInt(12) == 0) closeAndOpen();
			}
			closeAndOpen();
			journal.close();
		}

		private void change() {
			int kind = random.nextInt(KINDS);
			// Changes one by one and changes by the tick do not mix within a tick.
			boolean byTick = tick != null || random.nextInt(3) > 0;
			change = "kind " + kind + (byTick ? " in a tick" : "");
			AgentId bot = bots[random.nextInt(bots.length)];
			UUID goal = goals[random.nextInt(goals.length)];
			Line some = some();
			switch (kind) {
				case 0, 1, 2, 3 -> accept(request(bot, null), goal, byTick);
				case 4 -> {
					if (some == null) return;
					if (random.nextBoolean()) refused("ACTION_REPLAY", some.request(), some.goal(), byTick);
					else refused("ACTION_PROVENANCE_MISMATCH", some.request(), new UUID(9L, 9L), byTick);
				}
				case 5 -> {
					if (some == null) return;
					refused("ACTION_REPLAY", request(some.request().agentId(), some.request().provenance()), some.goal(), byTick);
				}
				case 6, 7 -> end(some, byTick);
				case 8, 9 -> receive(byTick);
				case 10 -> {
					if (byTick) journal.retainGoalForTick(bot, goal);
					else journal.retainGoal(bot, goal);
					view(byTick).values().removeIf(line -> line.request().agentId().equals(bot) && line.phase() == RECEIVED && !Objects.equals(line.goal(), goal));
				}
				case 11 -> {
					if (random.nextInt(3) > 0) return;
					if (byTick) journal.removeForTick(bot);
					else journal.remove(bot);
					view(byTick).values().removeIf(line -> line.request().agentId().equals(bot));
					receipts.removeIf(id -> id.startsWith(bot.toString()));
				}
				case 12 -> takeBack(some);
				default -> {
					if (tick != null) {
						write();
						return;
					}
					journal.terminalizeAccepted(request -> result(request, true));
					Map<String, Line> after = new LinkedHashMap<>(kept);
					after.replaceAll((id, line) -> line.phase() == ACCEPTED ? new Line(line.request(), line.goal(), ENDED, result(line.request(), true)) : line);
					kept = after;
				}
			}
			counts.kinds[kind]++;
		}

		private Map<String, Line> view(boolean byTick) {
			if (!byTick) return kept = new LinkedHashMap<>(kept);
			if (tick == null) tick = new LinkedHashMap<>(kept);
			return tick;
		}

		private Map<String, Line> seen() {
			return tick == null ? kept : tick;
		}

		private Line some() {
			List<Line> lines = List.copyOf(seen().values());
			return lines.isEmpty() ? null : lines.get(random.nextInt(lines.size()));
		}

		private void accept(ServerActionRequest request, UUID goal, boolean byTick) {
			int over = seen().size() + 1 - ROOM;
			long old = seen().values().stream().filter(line -> line.phase() == RECEIVED).count();
			if (over > old) {
				counts.full++;
				refused("ACTION_JOURNAL_FULL", request, goal, byTick);
				return;
			}
			if (byTick) journal.acceptForTick(request, goal);
			else journal.accept(request, goal);
			view(byTick).put(id(request), new Line(request, goal, ACCEPTED, null));
			if (over <= 0) return;
			// Which of the finished and received ones made room is the journal's choice, but only those, and no more than needed.
			if (byTick) {
				write(over);
				counts.madeRoomInTick++;
			} else {
				madeRoom(kept, over);
				counts.madeRoom++;
			}
		}

		private void madeRoom(Map<String, Line> expected, int over) {
			List<String> there = journal.snapshot().stream().map(entry -> id(entry.request())).toList();
			List<String> gone = expected.keySet().stream().filter(id -> !there.contains(id)).toList();
			assertEquals(over, gone.size(), at("just enough old actions made room"));
			for (String id : gone) assertEquals(RECEIVED, expected.remove(id).phase(), at("only a received action makes room"));
		}

		private void refused(String code, ServerActionRequest request, UUID goal, boolean byTick) {
			try {
				if (byTick) journal.acceptForTick(request, goal);
				else journal.accept(request, goal);
			} catch (AgentDomainException exception) {
				assertEquals(code, exception.code(), at("why the action was refused"));
				return;
			}
			throw new AssertionError(at("the action is refused: " + code));
		}

		private void end(Line line, boolean byTick) {
			if (line == null) {
				assertEquals(false, journal.terminalIfAcceptedForTick(result(request(bots[0], null), false)), at("an unknown action cannot end"));
				return;
			}
			ServerActionResult result = line.phase() == ACCEPTED || random.nextBoolean() ? result(line.request(), false) : line.result();
			boolean other = line.phase() != ACCEPTED && !result.equals(line.result());
			try {
				assertEquals(true, byTick ? journal.terminalIfAcceptedForTick(result) : journal.terminalIfAccepted(result), at("a known action ends"));
				assertTrue(!other, at("an action ends only one way"));
			} catch (AgentDomainException exception) {
				assertTrue(other, at("the end of an action is taken: " + exception.getMessage()));
				return;
			}
			if (line.phase() == ACCEPTED) view(byTick).put(id(line.request()), new Line(line.request(), line.goal(), ENDED, result));
		}

		/** The AI side says it has the result. Within a tick only what the file already holds can be received. */
		private void receive(boolean byTick) {
			List<Line> lines = List.copyOf(kept.values());
			if (lines.isEmpty()) return;
			Line line = lines.get(random.nextInt(lines.size()));
			ServerActionRequest request = line.request();
			boolean known = line.phase() != ACCEPTED;
			if (byTick) {
				assertEquals(known, journal.queueAcknowledgement(request.agentId(), request.goalRevision(), request.actionId()), at("a receipt for an ended action"));
				view(true);
				if (known) receipts.add(id(request));
				return;
			}
			assertEquals(known, journal.acknowledge(request.agentId(), request.goalRevision(), request.actionId()), at("a receipt for an ended action"));
			if (known) view(false).put(id(request), new Line(request, line.goal(), RECEIVED, line.result()));
		}

		private void takeBack(Line line) {
			if (line == null) return;
			boolean waiting = line.phase() == ACCEPTED;
			// Only an action of this very tick is taken back within a tick.
			if (tick != null && kept.containsKey(id(line.request()))) return;
			assertEquals(waiting, journal.rollbackAccepted(line.request()), at("only a waiting action is taken back"));
			if (waiting) view(tick != null).remove(id(line.request()));
		}

		private void write() {
			write(0);
		}

		private void write(int over) {
			journal.flushTickGroup();
			for (String id : receipts) tick.computeIfPresent(id, (key, line) -> line.phase() == ENDED ? new Line(line.request(), line.goal(), RECEIVED, line.result()) : line);
			receipts.clear();
			if (over > 0) madeRoom(tick, over);
			kept = tick;
			tick = null;
		}

		private void same() {
			assertEquals(plain(kept), written(journal), at("the list is what the changes make of it"));
			for (AgentId bot : bots) {
				boolean open = kept.values().stream().anyMatch(line -> line.request().agentId().equals(bot) && line.phase() != RECEIVED)
						|| seen().values().stream().anyMatch(line -> line.request().agentId().equals(bot) && line.phase() != RECEIVED && !line.equals(kept.get(id(line.request()))));
				assertEquals(open, journal.hasPendingReceipts(bot), at("whether a bot still has something open"));
			}
			List<ServerActionRequest> begun = tick == null ? List.of() : tick.values().stream()
					.filter(line -> line.phase() == ACCEPTED && !kept.containsKey(id(line.request()))).map(Line::request).toList();
			assertEquals(begun, journal.stagedAcceptances(), at("what this tick will start"));
			counts.checks += 4;
		}

		private void remember(boolean anew, Map<String, Line> before) throws IOException {
			if (!Files.exists(path)) return;
			long length = Files.size(path);
			if (anew) {
				lengths.clear();
				held.clear();
				// A change made one by one goes behind the new file; a tick is part of it.
				if (!plain(before).equals(plain(kept))) return;
			}
			if (lengths.isEmpty() || lengths.getLast() != length) {
				lengths.add(length);
				held.add(kept);
			}
		}

		/** The computer dies while writing: the file ends anywhere. What was written whole before that is there. */
		private void cut() throws IOException {
			if (lengths.size() < 2) return;
			byte[] file = Files.readAllBytes(path);
			long from = lengths.getFirst();
			int end = (int) (from + cutting.nextInt((int) (file.length - from) + 1));
			Files.write(copy, Arrays.copyOf(file, end));
			int whole = 0;
			while (whole + 1 < lengths.size() && lengths.get(whole + 1) <= end) whole++;
			try (DurableActionJournal opened = DurableActionJournal.open(copy, ROOM, REWRITE_AFTER, DurableActionJournal.AppendHook.NONE, disk -> { })) {
				assertEquals(plain(held.get(whole)), written(opened), at("a file cut at " + end + " of " + file.length + " keeps every whole change"));
			}
			assertEquals(lengths.get(whole), Files.size(copy), at("the broken end is taken off"));
			Files.delete(copy);
			counts.cuts++;
			counts.checks += 2;
		}

		private void closeAndOpen() throws IOException {
			change = "close the world and open it again";
			journal.close();
			if (tick != null) counts.lostTicks++;
			tick = null;
			receipts.clear();
			open();
			same();
		}

		private static String id(ServerActionRequest request) {
			return request.agentId() + " " + request.goalRevision() + " " + request.actionId();
		}

		private static Map<String, Line> plain(Map<String, Line> lines) {
			return Map.copyOf(lines);
		}

		private static Map<String, Line> written(DurableActionJournal journal) {
			return journal.snapshot().stream().collect(Collectors.toMap(entry -> id(entry.request()),
					entry -> new Line(entry.request(), entry.logicalGoalId(), entry.phase().ordinal(), entry.result())));
		}

		private ServerActionRequest request(AgentId bot, ActionProvenance step) {
			next++;
			JsonObject arguments = new JsonObject();
			boolean place = random.nextBoolean();
			if (place) {
				arguments.addProperty("x", random.nextInt(900) - 450);
				arguments.addProperty("y", random.nextInt(300) - 60);
				arguments.addProperty("z", random.nextInt(900) - 450);
				arguments.addProperty("face", "up");
				arguments.addProperty("itemId", "minecraft:cobblestone");
			} else {
				arguments.addProperty("durationMs", 25 + random.nextInt(900));
			}
			String trace = step != null ? step.traceId() : random.nextBoolean() ? null : "trace-" + next;
			ActionProvenance provenance = step != null ? step : new ActionProvenance("codex", "gpt-6.1-sol", "low", "priority", "program",
					1L + random.nextInt(3), "step \"近く\" \uD83D\uDC09 " + next, next, trace, trace == null || random.nextBoolean() ? null : "watcher");
			return new ServerActionRequest(bot, random.nextInt(5), "action-" + next,
					place ? ActionType.PLACE_BLOCK : ActionType.WAIT, arguments, provenance, trace);
		}

		/** {@code uncertain}: how an action ends that a restart found under way; always the same for one action. */
		private ServerActionResult result(ServerActionRequest request, boolean uncertain) {
			if (uncertain) {
				return new ServerActionResult(request.agentId(), request.goalRevision(), request.actionId(), request.type(), request.traceId(),
						ServerActionState.FAILED, "RECOVERY_UNCERTAIN", "nobody knows", 0L, 1L, true, true);
			}
			boolean failed = random.nextBoolean();
			return new ServerActionResult(request.agentId(), request.goalRevision(), request.actionId(), request.type(), request.traceId(),
					failed ? ServerActionState.FAILED : ServerActionState.SUCCEEDED, "REASON", "it said\n\"no\" " + random.nextInt(1_000_000), random.nextInt(999), 5L, true,
					random.nextBoolean(), null,
					random.nextBoolean() ? null : new BreakOutcomeEvidence.Summary(1 + random.nextInt(4), random.nextBoolean() ? null : "minecraft:stick",
							random.nextBoolean(), random.nextBoolean(), random.nextBoolean() ? null : random.nextBoolean()),
					failed && request.type() == ActionType.PLACE_BLOCK && random.nextBoolean() ? "blocked by a pig" : null,
					random.nextBoolean() ? null : new ServerActionResult.PausedBy(List.of(new ServerActionResult.PausedBy.Rule("lava", 1 + random.nextInt(3))),
							random.nextInt(500), random.nextInt(3), random.nextBoolean()));
		}
	}
}
