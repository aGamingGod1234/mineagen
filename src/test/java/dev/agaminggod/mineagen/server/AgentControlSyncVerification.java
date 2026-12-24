package dev.agaminggod.mineagen.server;

import dev.agaminggod.mineagen.agent.AgentEntityLocation;
import dev.agaminggod.mineagen.agent.AgentRegistry;
import dev.agaminggod.mineagen.control.AgentControlActions;
import dev.agaminggod.mineagen.control.AgentControlCatalog;
import dev.agaminggod.mineagen.control.AgentControlPresentation;
import dev.agaminggod.mineagen.control.AgentNowCard;
import dev.agaminggod.mineagen.control.AgentControlProvider;
import dev.agaminggod.mineagen.control.AgentControlRedaction;
import dev.agaminggod.mineagen.control.AgentControlResult;
import dev.agaminggod.mineagen.control.AgentControlSnapshot;
import dev.agaminggod.mineagen.control.AgentControlSnapshotPayload;
import java.util.UUID;
import java.util.List;
import java.util.Optional;
import net.minecraft.server.level.ServerPlayer;

public final class AgentControlSyncVerification {
	private AgentControlSyncVerification() {
	}

	public static void main(String[] args) {
		var out = System.out;
		var err = System.err;
		net.minecraft.SharedConstants.tryDetectVersion();
		net.minecraft.server.Bootstrap.bootStrap();
		System.setOut(out);
		System.setErr(err);
		System.out.println("PASS: " + verify() + " control sync assertions");
		System.out.println("PASS: " + AgentRecoverySpawnPolicyVerification.verify() + " recovery policy assertions");
	}

	public static int verify() {
		return  verifyObservedPresence() + verifySnapshotRequestLimit() + verifySnapshotRedaction() + verifyAccountDetails() + verifyCommandResults()
				+ verifyRosterTileWhileAwaitingConfirmation() + verifyMenuFilesKeepTheirOrder();
	}

	/** The client pairs each snapshot with its oldest request, so the menu's file work must be done in the order it was asked for, and never by the asker. */
	private static int verifyMenuFilesKeepTheirOrder() {
		Thread asker = Thread.currentThread();
		List<Integer> done = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
		java.util.Set<Thread> workers = java.util.concurrent.ConcurrentHashMap.newKeySet();
		List<Integer> asked = java.util.stream.IntStream.range(0, 200).boxed().toList();
		for (int each : asked) MenuFiles.thread().execute(() -> {
			if (each % 50 == 0) java.util.concurrent.locks.LockSupport.parkNanos(2_000_000L);
			workers.add(Thread.currentThread());
			done.add(each);
		});
		try { MenuFiles.thread().submit(() -> { }).get(10, java.util.concurrent.TimeUnit.SECONDS); }
		catch (Exception failure) { throw new AssertionError("the menu's file work did not finish", failure); }
		assertEquals(asked, done, "the menu's file work is done in the order it was asked for");
		assertTrue(!workers.contains(asker), "and never on the thread that asked");
		return 2;
	}

	/** One roster label for every view: an agent whose finished goal awaits confirmation says so, not "Thinking...", after the codec. */
	private static int verifyRosterTileWhileAwaitingConfirmation() {
		AgentRegistry registry = AgentRegistry.createDefault(() -> { }, ignored -> { });
		var waiting = registry.create("gpt-6.1-sol", "low", Optional.empty(), 100L);
		var deciding = registry.create("gpt-6.1-sol", "low", Optional.empty(), 101L);
		registry.start(waiting.agentId(), "Collect three blaze rods", 102L);
		registry.start(deciding.agentId(), "Collect wood", 103L);
		var catalog = AgentControlCatalog.currentOptions();
		int assertions = 0;
		for (boolean canControl : List.of(true, false)) {
			var snapshot = AgentControlSync.controlSnapshot(canControl, true, "Automation ready", 104L, registry.records(), catalog,
					ignored -> Optional.empty(), id -> id.equals(waiting.agentId()));
			var decoded = new AgentControlSnapshotPayload(AgentControlSnapshotPayload.fromSnapshot(snapshot).encodedSnapshot()).snapshot();
			assertEquals(snapshot, decoded, "the confirmation wait survives the payload codec");
			var waitingTile = decoded.agents().stream().filter(agent -> agent.agentId().equals(waiting.agentId().toString())).findFirst().orElseThrow();
			var decidingTile = decoded.agents().stream().filter(agent -> agent.agentId().equals(deciding.agentId().toString())).findFirst().orElseThrow();
			assertTrue(List.of("STARTING", "PLANNING").contains(waitingTile.state()), "the waiting agent's lifecycle still reads as deciding: " + waitingTile.state());
			assertEquals(AgentNowCard.WAITING_FOR_CONFIRMATION, AgentControlPresentation.stateLabel(waitingTile),
					"the tile of an agent waiting for confirmation says so, not \"Thinking...\"");
			assertEquals(AgentControlPresentation.stateLabel(decidingTile.state()), AgentControlPresentation.stateLabel(decidingTile),
					"an agent that is really deciding keeps its own label");
			assertions += 4;
		}
		return assertions;
	}

	/** A refused Control Center command is stored for that player with its plain reason, newest first. */
	private static int verifyCommandResults() {
		UUID player = UUID.fromString("00000000-0000-4000-8000-0000000000c1");
		UUID other = UUID.fromString("00000000-0000-4000-8000-0000000000c2");
		String reason = "Automation is offline: Node.js was not found on the server machine.";
		var refused = AgentControlSync.storeResult(player, false, reason);
		assertTrue(!refused.accepted(), "a refused command is stored as a refusal");
		assertEquals(reason, AgentControlSync.latestResult(player).orElseThrow().message(),
				"the player's snapshot result carries the refusal's plain reason");
		var accepted = AgentControlSync.storeResult(player, true, "Removed Brick.");
		assertTrue(accepted.sequence() > refused.sequence(), "each new result gets a higher sequence so the screen shows it once");
		assertEquals(accepted, AgentControlSync.latestResult(player).orElseThrow(), "only the newest result is kept");
		assertTrue(AgentControlSync.latestResult(other).isEmpty(), "another player never sees this player's result");
		return 5;
	}

	private static int verifySnapshotRequestLimit() {
		UUID spammer = UUID.fromString("00000000-0000-4000-8000-00000000000a");
		UUID console = UUID.fromString("00000000-0000-4000-8000-00000000000b");
		SnapshotRequestLimiter limiter = new SnapshotRequestLimiter();
		int sent = 0, deferred = 0, dropped = 0;
		for (int request = 0; request < 1000; request++) {
			switch (limiter.request(spammer, 10_000L)) {
				case SEND -> sent++;
				case DEFERRED -> deferred++;
				case DROPPED -> dropped++;
			}
		}
		assertEquals(SnapshotRequestLimiter.BURST, sent, "a burst is answered at once");
		assertEquals(SnapshotRequestLimiter.MAX_DEFERRED, deferred, "a bounded number wait for tokens");
		assertEquals(1000 - SnapshotRequestLimiter.BURST - SnapshotRequestLimiter.MAX_DEFERRED, dropped, "the rest are dropped");
		assertEquals(dropped, (int) limiter.dropped(spammer), "drops are counted per requester");
		int builtInFirstSecond = sent;
		for (long now = 10_000L; now <= 11_000L; now += 50L) builtInFirstSecond += limiter.due(now).getOrDefault(spammer, 0);
		assertEquals(SnapshotRequestLimiter.BURST + 4, builtInFirstSecond, "1000 requests build 8 snapshots in their first second");
		int lateAnswers = 0;
		for (long now = 11_050L; now <= 13_000L; now += 50L) lateAnswers += limiter.due(now).getOrDefault(spammer, 0);
		assertEquals(SnapshotRequestLimiter.MAX_DEFERRED - 4, lateAnswers, "every deferred request is answered once");

		// The control center (one request a second, a few more after a command) is never deferred.
		for (long now = 20_000L; now < 80_000L; now += 1_000L) {
			assertEquals(SnapshotRequestLimiter.Decision.SEND, limiter.request(console, now), "periodic refresh is answered at once");
			if (now % 10_000L == 0L) {
				assertEquals(SnapshotRequestLimiter.Decision.SEND, limiter.request(console, now + 5L), "post-command refresh is answered at once");
				assertEquals(SnapshotRequestLimiter.Decision.SEND, limiter.request(console, now + 10L), "command result refresh is answered at once");
			}
			assertEquals(0, (int) limiter.due(now + 20L).getOrDefault(console, 0), "nothing was deferred");
		}
		// A burst above the bucket is answered one for one, so the console's request/response pairing holds.
		int answered = 0;
		for (int request = 0; request < 6; request++) if (limiter.request(console, 90_000L) == SnapshotRequestLimiter.Decision.SEND) answered++;
		for (long now = 90_000L; now <= 91_000L; now += 50L) answered += limiter.due(now).getOrDefault(console, 0);
		assertEquals(6, answered, "an over-burst request is deferred, not lost");
		assertEquals(0, (int) limiter.dropped(console), "the console never loses a request");
		limiter.request(spammer, 100_000L);
		limiter.retain(java.util.Set.of(console));
		assertEquals(0, (int) limiter.dropped(spammer), "a disconnected requester is forgotten");
		limiter.due(200_000L);
		assertEquals(0, limiter.tracked(), "idle full buckets are forgotten");
		return 6 + 60 * 2 + 6 * 2 + 4;
	}

	private static int verifySnapshotRedaction() {
		int assertions = 0;
		String secrets = "Run with OPENAI_API_KEY=sk-proj-abcdefghijklmnopqrstuvwx and Authorization: Bearer abcdefgh12345678"
				+ " from /home/exampleplayer/.codex/config.toml or C:\\Users\\Player\\AppData\\Roaming\\npm (token=hunter2xyz, AIzaSyA1234567890abcdefghijklmnopqrstuv)";
		String redacted = AgentControlRedaction.redactText(secrets, 512);
		for (String leaked : List.of("sk-proj", "abcdefgh12345678", "exampleplayer", "Player", "hunter2", "AIzaSy")) {
			assertTrue(!redacted.contains(leaked), "redacted text drops " + leaked + ": " + redacted);
			assertions++;
		}
		for (String kept : List.of("OPENAI_API_KEY=[REDACTED]", "Bearer [REDACTED]", "~/.codex/config.toml", "~\\AppData\\Roaming\\npm", "token=[REDACTED]")) {
			assertTrue(redacted.contains(kept), "redacted text keeps " + kept + ": " + redacted);
			assertions++;
		}
		for (String ordinary : List.of("Mine 12 oak logs near 120 64 -30, then craft a table",
				"Agent 01234567-89ab-cdef-0123-456789abcdef used tokens: 4096", "PATH not found", "https://example.com/home/page")) {
			assertEquals(ordinary, AgentControlRedaction.redactText(ordinary, 512), "ordinary text is unchanged");
			assertions++;
		}
		assertEquals(256, AgentControlRedaction.redactText("A_B=x ".repeat(100), 256).length(), "redaction stays within the field bound");
		assertions++;

		AgentRegistry registry = AgentRegistry.createDefault(() -> { }, ignored -> { });
		var agent = registry.create("gpt-6.1-sol", "low", Optional.empty(), 100L);
		registry.attachEntity(agent.agentId(), UUID.randomUUID(), AgentEntityLocation.exact("minecraft:the_nether", 7, -3, 115, 42, -40, 90, 5), 101L);
		registry.start(agent.agentId(), "Build a base. Use GEMINI_API_KEY=AIzaSyA1234567890abcdefghijklmnopqrstuv from /home/exampleplayer/keys", 102L);
		var catalog = AgentControlCatalog.currentOptions();
		var operator = AgentControlSync.controlSnapshot(true, true, "Automation ready", 103L, registry.records(), catalog, ignored -> Optional.empty()).agents().getFirst();
		assertEquals("Build a base. Use GEMINI_API_KEY=[REDACTED] from ~/keys", operator.currentGoal(), "an operator sees the goal without secrets or home paths");
		var viewer = AgentControlSync.controlSnapshot(false, true, "Automation ready", 104L, registry.records(), catalog, ignored -> Optional.empty());
		assertTrue(!viewer.canControl(), "a non-operator snapshot says so");
		assertEquals("", viewer.agents().getFirst().currentGoal(), "a non-operator gets no goal text");
		assertEquals("", viewer.agents().getFirst().lastSummary(), "a non-operator gets no summary text");
		assertEquals("", viewer.agents().getFirst().lastError(), "a non-operator gets no error text");
		assertEquals(operator.displayName(), viewer.agents().getFirst().displayName(), "a non-operator still sees the roster");
		assertEquals(viewer, new AgentControlSnapshotPayload(AgentControlSnapshotPayload.fromSnapshot(viewer).encodedSnapshot()).snapshot(),
				"the redacted snapshot survives the payload codec");
		assertions += 7;

		return assertions;
	}

	/** The bytes a player's game receives: account details for operators only, and no part of a saved key for anyone. */
	private static int verifyAccountDetails() {
		String key = "test-provider-key-7391";
		var details = List.of("sample-account", "sample-plan", "weekly 84% used", "9.8.765", "plan_percent", "1700000000123");
		var row = new AgentControlProvider("codex", "Codex CLI", 0x42D39B, true, "9.8.765", false, "sample-account", "sample-plan",
				"gpt-6.1-sol", List.of("free-model"), "plan_percent", "weekly 84% used", 1_700_000_000_123L);
		java.nio.file.Path root = null;
		try {
			root = java.nio.file.Files.createTempDirectory("mineagen-account-details");
			ProviderApiKeyStore.update(true, true, root, "codex", key);
			var result = new AgentControlResult(7L, false, "Refused: token=abcdef0123456789");
			var operator = AgentControlSync.outgoing(new AgentControlSnapshot(AgentControlSnapshot.SCHEMA_VERSION, true, true,
					"Automation ready", 104L, List.of(), List.of(), List.of(row)), root, result);
			var viewer = AgentControlSync.outgoing(new AgentControlSnapshot(AgentControlSnapshot.SCHEMA_VERSION, false, true,
					"Automation ready", 104L, List.of(), List.of(), List.of(row)), root, result);
			for (String detail : details) {
				assertTrue(operator.encodedSnapshot().contains(detail), "an operator's game receives " + detail);
				assertTrue(!viewer.encodedSnapshot().contains(detail), "another player's game never receives " + detail);
			}
			for (var payload : List.of(operator, viewer)) {
				assertTrue(!payload.encodedSnapshot().contains("7391"), "no game receives any part of a saved key");
				assertTrue(!payload.encodedSnapshot().contains("abcdef0123456789"), "a command result is scrubbed on the way out");
				assertEquals(2, payload.snapshot().providers().size(), "every player still sees both tools");
			}
			assertTrue(operator.snapshot().providers().getFirst().apiKeySaved(), "an operator sees that a key is saved");
			var seen = viewer.snapshot().providers().getFirst();
			assertTrue(!seen.apiKeySaved(), "another player is not told a key is saved");
			assertEquals(Boolean.TRUE, seen.signedIn(), "a tool that works through a saved key reads as ready, not signed out");
			assertEquals("Codex CLI", seen.label(), "another player still sees the tool's name");
			assertEquals("gpt-6.1-sol", seen.defaultModel(), "another player still sees its default model");
			assertEquals(List.of("free-model"), seen.freeModels(), "another player still sees its models");
			return 2 * details.size() + 12;
		} catch (java.io.IOException failure) {
			throw new AssertionError("could not prepare a saved key", failure);
		} finally {
			if (root != null) deleteTree(root);
		}
	}

	private static void deleteTree(java.nio.file.Path root) {
		try (var paths = java.nio.file.Files.walk(root)) {
			for (var path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) java.nio.file.Files.delete(path);
		} catch (java.io.IOException failure) {
			throw new AssertionError("could not remove the test folder", failure);
		}
	}

	private static int verifyObservedPresence() {
		AgentRegistry registry = AgentRegistry.createDefault(() -> { }, ignored -> { });
		var active = registry.create("gpt-6.1-sol", "low", Optional.empty(), 100L);
		var idle = registry.create("gpt-6.1-sol", "low", Optional.empty(), 101L);
		var location = AgentEntityLocation.exact("minecraft:the_nether", 7, -3, 115, 42, -40, 90, 5);
		UUID attachment = UUID.randomUUID();
		registry.attachEntity(active.agentId(), attachment, location, 102L);
		registry.attachEntity(idle.agentId(), UUID.randomUUID(), location, 102L);
		registry.start(active.agentId(), "continue mining", 103L);
		AgentManager.prepareMissingPlayer(registry, registry.require(active.agentId()), true,
				new java.util.LinkedHashSet<>(), 104L);
		var catalog = AgentControlCatalog.currentOptions();
		var absent = AgentControlSync.controlSnapshot(true, true, "Automation ready", 105L,
				registry.records(), catalog, ignored -> Optional.empty());
		int assertions = 0;
		for (var control : absent.agents()) {
			assertTrue(!control.entityPresent(), "absent active and idle agents have no live body");
			assertTrue(!AgentControlActions.supports(control, "start"), "absent body disables Start");
			assertTrue(!AgentControlActions.supports(control, "resume"), "absent body disables Resume");
			assertions += 3;
		}
		assertEquals(catalog, absent.catalog(), "presence projection retains the runtime model catalog");
		assertEquals(absent, new AgentControlSnapshotPayload(
				AgentControlSnapshotPayload.fromSnapshot(absent).encodedSnapshot()).snapshot(),
				"missing-body control flag survives the actual payload codec");
		assertEquals(Optional.of(attachment), registry.require(active.agentId()).entityUuid(), "projection retains the exact UUID");
		assertEquals(Optional.of(location), registry.require(active.agentId()).entityLocation(), "projection retains exact recovery coordinates");
		assertions += 4;
		FixturePlayer body = fixturePlayer();
		for (boolean alive : List.of(false, true)) {
			body.alive = alive;
			var snapshot = AgentControlSync.controlSnapshot(true, true, "Automation ready", 106L,
					registry.records(), catalog, ignored -> Optional.of(body));
			for (var control : snapshot.agents()) {
				assertEquals(alive, control.entityPresent(), "only an observed living replacement projects present");
				assertEquals(alive, AgentControlActions.supports(control, "start"), "living body restores Start eligibility");
				assertEquals(alive && control.agentId().equals(active.agentId().toString()),
						AgentControlActions.supports(control, "resume"), "Resume also requires the retained goal");
				assertions += 3;
			}
		}
		// Detached negative control: removing the attachment also loses the location, so it is not the fix.
		registry.detachEntity(active.agentId(), 107L);
		var detached = AgentControlSync.controlSnapshot(true, true, "Automation ready", 108L,
				List.of(registry.require(active.agentId())), catalog, ignored -> Optional.empty()).agents().getFirst();
		assertTrue(!detached.entityPresent(), "detached absent body remains unavailable");
		assertTrue(!AgentControlActions.supports(detached, "start"), "detached negative control disables Start");
		assertTrue(!AgentControlActions.supports(detached, "resume"), "detached negative control disables Resume");
		assertEquals(Optional.empty(), registry.require(active.agentId()).entityLocation(), "detachment loses durable recovery coordinates");
		assertions += 4;
		return assertions;
	}

	private static FixturePlayer fixturePlayer() {
		try {
			Class<?> type = Class.forName("sun.misc.Unsafe");
			var field = type.getDeclaredField("theUnsafe");
			field.setAccessible(true);
			return (FixturePlayer) type.getMethod("allocateInstance", Class.class).invoke(field.get(null), FixturePlayer.class);
		} catch (ReflectiveOperationException exception) {
			throw new AssertionError("Could not allocate headless presence fixture", exception);
		}
	}

	private static final class FixturePlayer extends ServerPlayer {
		private boolean alive;
		private FixturePlayer() { super(null, null, null, null); }
		@Override public boolean isAlive() { return alive; }
	}

	private static void assertTrue(boolean value, String label) {
		if (!value) throw new AssertionError(label);
	}

	private static void assertEquals(int expected, int actual, String label) {
		if (expected != actual) {
			throw new AssertionError(label + ": expected <" + expected + "> but was <" + actual + ">");
		}
	}

	private static void assertEquals(Object expected, Object actual, String label) {
		if (!expected.equals(actual)) {
			throw new AssertionError(label + ": expected <" + expected + "> but was <" + actual + ">");
		}
	}
}
