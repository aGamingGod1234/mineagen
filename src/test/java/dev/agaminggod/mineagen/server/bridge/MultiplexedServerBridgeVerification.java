package dev.agaminggod.mineagen.server.bridge;

import static dev.agaminggod.mineagen.verification.Verify.assertEquals;
import static dev.agaminggod.mineagen.verification.Verify.assertTrue;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.serialization.Codec;
import dev.agaminggod.mineagen.agent.AgentConstants;
import dev.agaminggod.mineagen.agent.AgentDeathSnapshot;
import dev.agaminggod.mineagen.agent.AgentDomainException;
import dev.agaminggod.mineagen.agent.AgentId;
import dev.agaminggod.mineagen.agent.AgentLifecycleState;
import dev.agaminggod.mineagen.agent.AgentProfile;
import dev.agaminggod.mineagen.agent.AgentRecord;
import dev.agaminggod.mineagen.agent.AgentTransition;
import dev.agaminggod.mineagen.agent.goal.GoalEvidence;
import dev.agaminggod.mineagen.agent.goal.GoalPredicate;
import dev.agaminggod.mineagen.agent.goal.GoalSpec;
import dev.agaminggod.mineagen.server.AgentRuntimeHooks;
import dev.agaminggod.mineagen.server.AgentSavedData;
import dev.agaminggod.mineagen.server.AgentManager;
import dev.agaminggod.mineagen.server.conversation.ConversationAudience;
import dev.agaminggod.mineagen.server.conversation.ConversationEvent;
import dev.agaminggod.mineagen.server.conversation.ConversationKind;
import dev.agaminggod.mineagen.server.conversation.PendingConversationWakeCodec;
import dev.agaminggod.mineagen.server.goal.DraftIntent;
import dev.agaminggod.mineagen.server.goal.GoalCompiler;
import dev.agaminggod.mineagen.server.goal.GoalDraftChoice;
import dev.agaminggod.mineagen.server.goal.GoalSpecWireCodec;
import dev.agaminggod.mineagen.server.goal.PendingGoalDraft;
import dev.agaminggod.mineagen.server.perception.ObservationDispatchQueue;
import dev.agaminggod.mineagen.server.perception.ServerObservationWireBudget;
import dev.agaminggod.mineagen.server.runtime.ActionProvenance;
import dev.agaminggod.mineagen.server.runtime.ActionTimelines;
import dev.agaminggod.mineagen.server.runtime.GoalCompletionVerifier;
import dev.agaminggod.mineagen.server.runtime.ServerActionProgress;
import dev.agaminggod.mineagen.server.runtime.ServerActionObservation;
import dev.agaminggod.mineagen.server.runtime.ServerActionRequest;
import dev.agaminggod.mineagen.server.runtime.ServerActionResult;
import dev.agaminggod.mineagen.server.runtime.ServerActionState;
import dev.agaminggod.mineagen.server.runtime.ServerActionExecutor;
import dev.agaminggod.mineagen.protocol.ActionType;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.StringWriter;
import java.lang.reflect.Field;
import java.net.ServerSocket;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.SystemReport;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.server.players.PlayerList;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.debugchart.SampleLogger;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.WriterAppender;
import org.apache.logging.log4j.core.layout.PatternLayout;

public final class MultiplexedServerBridgeVerification {
	private static final int BACKPRESSURE_HANDSHAKE_TIMEOUT_MS = 10_000;

	private MultiplexedServerBridgeVerification() {
	}

	public static void main(String[] args) {
		net.minecraft.SharedConstants.tryDetectVersion();
		net.minecraft.server.Bootstrap.bootStrap();
		if (args.length == 1 && "registry-framing-local".equals(args[0])) {
			verifyRegistryFramingLocal();
			verifyObservationWriterRacesSessionClose();
			System.out.println("MultiplexedServerBridgeVerification registry-framing-local passed");
			return;
		}
		if (args.length == 1 && "observation-close-local".equals(args[0])) {
			verifyObservationWriterRacesSessionClose();
			verifyObservationPublicationLifecycle(AgentId.parse("00000000-0000-0000-0000-000000000001"));
			System.out.println("MultiplexedServerBridgeVerification observation-close-local passed");
			return;
		}
		if (args.length == 1 && "preauth-overflow".equals(args[0])) {
			verifyPreauthOverflowPreservesIncumbentHandshake();
			System.out.println("MultiplexedServerBridgeVerification preauth-overflow assertions=13");
			return;
		}
		if (args.length == 1 && "server-stop".equals(args[0])) {
			verifyServerStopSurvivesCoordinatorDisconnect();
			verifyServerStopSurvivesBackpressure("AGENT_BACKPRESSURE");
			verifyServerStopSurvivesBackpressure("CONNECTION_BACKPRESSURE");
			System.out.println("MultiplexedServerBridgeVerification server-stop passed");
			return;
		}
		System.out.println("MultiplexedServerBridgeVerification assertions=" + (verify() + verifyHandshakeDeadline()));
	}

	public static int verify() {
		verifyBufferedResponsePolling();
		verifyGoalSummaryWireBoundaries();
		verifyPendingRegistrationBoundary();
		verifyRemovalBackpressureForcesReconciliation();
		verifyHandshakeWaitsForPendingMarker();
		verifyReplacementHandshakeSupersedesPendingDisconnect();
		verifyAuthenticatedReconnectRecovery();
		verifyTerminalReplaySurvivesDisconnectRevision();
		verifyActionTimingFollowsNegotiatedCapability();
		verifyAcceptedActionRecoversWithoutReplay();
		verifyRebindPersistsCancellationBeforeClosingJournal();
		verifyStaleCancellationOutcome();
		verifyAcceptedTapFollowsAdmission();
		verifyObsoletePlannerReadinessIsIgnored();
		verifyPlanningStateStepStatus();
		verifyAgentErrorRevisionGate();
		verifyRespawnContinuationPayload();
		verifyActionProgressReachesCoordinator();
		verifyBlockTagCapability();
		verifyPlanFactsWireCapability();
		verifyHeartbeatAnsweredWithoutTicks();
		verifyPlanFactsBackpressureSnapshot();
		verifyBodyFactsCapability();
		verifyBreakExposureCapability();
		assertEquals(true, MultiplexedServerBridge.HANDSHAKE_RETRY_WAIT_MS > 0L,
				"hello retries wait instead of spinning when the registry snapshot moves");
		List<AgentRecord> registered = new ArrayList<>();
		for (int index = 0; index <= AgentConstants.DEFAULT_AGENT_LIMIT; index++) {
			registered.add(AgentRecord.create(
					AgentId.parse(String.format("00000000-0000-0000-0000-%012d", index + 1)),
					new AgentProfile("codex", "gpt-5.6-sol", "high", Optional.empty(), index),
					1_000L + index
			));
		}
		List<AgentId> candidates = MultiplexedServerBridge.registeredObservationIds(registered);
		assertEquals(AgentConstants.DEFAULT_AGENT_LIMIT, candidates.size(),
				"publication remains capped at sixteen despite a malformed seventeen-agent registry");
		ObservationDispatchQueue<AgentId> publicationQueue = new ObservationDispatchQueue<>(
				AgentConstants.DEFAULT_AGENT_LIMIT,
				AgentConstants.DEFAULT_AGENT_LIMIT
		);
		candidates.forEach(publicationQueue::offer);
		List<AgentId> published = new ArrayList<>();
		publicationQueue.drain(published::add);
		assertEquals(candidates, published, "all sixteen registered agents publish within one server tick");
		assertEquals(0, publicationQueue.pendingCount(), "one-tick publication drains the bounded queue");
		AgentId idleAgent = registered.getFirst().agentId();
		assertTrue(idleAgent.equals(published.getFirst()),
				"an idle registered agent without an active action is sampled and published");

		verifyDeathFacts();
		verifyTraceWireValidation();
		verifyIdleDirectReplyRevisionPolicy(registered.getFirst());
		verifyConcurrentChatRoute(registered.getFirst());
		verifyExactTargetObservationLedger(registered.getFirst().agentId());
		verifyInventoryMarker(registered.getFirst().agentId());
		verifyConversationAttention(registered.getFirst().agentId());
		verifyObservationCadence(candidates);
		verifyRestingCadence(candidates);
		verifyObservationPublicationLifecycle(registered.getFirst().agentId());
		int dropSampleAssertions = verifyDropAheadSamplePublication(registered.getFirst().agentId());
		verifyFullThreatSetAttention(registered.getFirst().agentId());
		verifyInspectionQueryValidation();
		verifyInspectionPublication(registered.getFirst().agentId());
		verifyInspectionWireBudget(registered.getFirst().agentId());
		verifyEmptyCatalogRequestsLiveDiscovery();
		verifyPartialCatalogIsNotTheWholeOne();
		verifyRegistryFramingLocal();
		verifyRealBridgeSessionLifecycle();
		verifyPreauthOverflowPreservesIncumbentHandshake();
		verifyAtomicConversationWakePublication();
		verifyGoalSpecProposalLifecycle();
		verifyStaleGoalDraftIsPrunedBeforeHandshake();
		verifyGoalDraftCreatedDuringHandshakeIsReplayed();
		verifyCompletionResultFacts();
		verifyReplacementOperation();
		verifyFailedBindClosesEverySocket();
		verifyShutdownRejectsAcceptedSocketBeforePublication();
		verifyServerStopSurvivesCoordinatorDisconnect();
		verifyServerStopSurvivesBackpressure("AGENT_BACKPRESSURE");
		verifyServerStopSurvivesBackpressure("CONNECTION_BACKPRESSURE");
		verifyLaunchIdentityAndReconnectGeneration();
		verifyReplacementHandshakeDrainsPreviousDisconnect();
		verifyHandshakeSnapshotAvoidsRegistryLockInversion();
		verifyHandshakeResnapshotsLifecycleRaces();
		verifyImmediateHandshakeClosePreservesDisconnect();
		verifyPendingRegistrationMarkerIsFenced();
		verifyAtomicPublicationRacesSessionClose();
		verifyObservationWriterRacesSessionClose();
		return 419 + dropSampleAssertions;
	}

	@SuppressWarnings("unchecked")
	private static void verifyStaleCancellationOutcome() {
		MultiplexedServerBridge bridge = null;
		Path secretFile = null;
		try {
			secretFile = Files.createTempFile("mineagen-cancel-secret-", ".txt");
			Files.writeString(secretFile, "0123456789abcdef0123456789abcdef");
			AgentManager manager = uninitializedManager();
			AgentRecord agent = manager.registry().create("gpt-5.6-sol", "high", Optional.of("Cancel"), 4_000L);
			bridge = new MultiplexedServerBridge(manager, 0, secretFile);
			Method cancel = MultiplexedServerBridge.class.getDeclaredMethod("acceptActionCancel", BridgeEnvelope.class);
			cancel.setAccessible(true);
			JsonObject payload = new JsonObject();
			payload.addProperty("goalRevision", agent.goalRevision());
			payload.addProperty("actionId", "already-ended");
			BridgeEnvelope envelope = new BridgeEnvelope(2, "server-instance", agent.agentId().toString(), "action_cancel", "cancel-1", payload);
			cancel.invoke(bridge, envelope);
			assertEquals(0, bridge.terminalResultsForVerification().pendingCount(), "stale cancel returns without inventing an authoritative result");
			ServerActionExecutor executor = (ServerActionExecutor) readPrivateField(bridge, "actionExecutor");
			Class<?> actionClass = Class.forName(ServerActionExecutor.class.getName() + "$ActiveAction");
			Method waitFor = actionClass.getDeclaredMethod("waitFor", ServerActionRequest.class, ServerPlayer.class, long.class);
			waitFor.setAccessible(true);
			JsonObject arguments = new JsonObject();
			arguments.addProperty("durationMs", 1000L);
			ServerActionRequest request = new ServerActionRequest(agent.agentId(), agent.goalRevision(), "still-active", ActionType.WAIT, arguments,
					new ActionProvenance("codex", "gpt-5.6-sol", "high", "priority", "cancel-test", 1L, "wait", 1L));
			Map<AgentId, Object> active = (Map<AgentId, Object>) readPrivateField(executor, "active");
			Object action = waitFor.invoke(null, request, null, 1000L);
			active.put(agent.agentId(), action);
			for (boolean wrongRevision : List.of(false, true)) {
				payload.addProperty("actionId", wrongRevision ? "still-active" : "already-ended");
				payload.addProperty("goalRevision", agent.goalRevision() + (wrongRevision ? 1L : 0L));
				try { cancel.invoke(bridge, envelope); throw new AssertionError("identity mismatch must reject cancellation"); }
				catch (java.lang.reflect.InvocationTargetException exception) {
					assertTrue(exception.getCause() instanceof AgentDomainException domain && "STALE_ACTION".equals(domain.code()), "active cancellation keeps exact action and revision checks");
				}
				assertTrue(active.get(agent.agentId()) == action, "mismatched cancellation leaves the active action untouched");
			}
			active.clear();
		} catch (ReflectiveOperationException | IOException exception) {
			throw new AssertionError("stale cancellation verification failed", exception);
		} finally {
			if (bridge != null) bridge.close();
			deleteIfExists(secretFile);
		}
	}

	/** The audit tap's accepted command fires only after admission: a command the executor rejects is never a response. */
	@SuppressWarnings("unchecked")
	private static void verifyAcceptedTapFollowsAdmission() {
		MultiplexedServerBridge bridge = null;
		Path secretFile = null;
		Path journalFile = null;
		Field listenerField = null;
		Object previousListener = null;
		try {
			secretFile = Files.createTempFile("mineagen-tap-secret-", ".txt");
			Files.writeString(secretFile, "0123456789abcdef0123456789abcdef");
			journalFile = Files.createTempFile("mineagen-tap-journal-", ".json");
			Files.delete(journalFile);
			AgentManager manager = uninitializedManager();
			AgentRecord created = manager.registry().create("gpt-5.6-sol", "high", Optional.of("Tap"), 4_000L);
			AgentRecord agent = manager.registry().start(created.agentId(), "wait", 4_001L).after();
			bridge = new MultiplexedServerBridge(manager, 0, secretFile, ServerSocket::new, System::nanoTime, DurableActionJournal.open(journalFile));
			listenerField = BridgeTap.class.getDeclaredField("listener");
			listenerField.setAccessible(true);
			previousListener = listenerField.get(null);
			List<String> tapped = new java.util.concurrent.CopyOnWriteArrayList<>();
			BridgeTap.listen(new BridgeTap.Listener() {
				@Override public void observationDelivered(AgentId agentId, JsonObject delivery) { }
				@Override public void modelMessage(AgentId agentId, String type, String programId, long programVersion) { }
				@Override public void actionAccepted(AgentId agentId, String actionId, String actionType, String programId, String sourceStepId, String issuer) {
					tapped.add(actionId);
				}
			});
			Method accept = MultiplexedServerBridge.class.getDeclaredMethod("acceptAction", BridgeEnvelope.class);
			accept.setAccessible(true);
			ServerActionExecutor executor = (ServerActionExecutor) readPrivateField(bridge, "actionExecutor");
			Class<?> actionClass = Class.forName(ServerActionExecutor.class.getName() + "$ActiveAction");
			Method waitFor = actionClass.getDeclaredMethod("waitFor", ServerActionRequest.class, ServerPlayer.class, long.class);
			waitFor.setAccessible(true);
			JsonObject arguments = new JsonObject();
			arguments.addProperty("durationMs", 1000L);
			var profile = agent.profile();
			ServerActionRequest running = new ServerActionRequest(agent.agentId(), agent.goalRevision(), "running", ActionType.WAIT, arguments,
					new ActionProvenance(profile.provider(), profile.model(), profile.reasoning(), profile.serviceTier(), "tap-test", 1L, "wait", 1L));
			Map<AgentId, Object> active = (Map<AgentId, Object>) readPrivateField(executor, "active");
			active.put(agent.agentId(), waitFor.invoke(null, running, null, 1000L));
			accept.invoke(bridge, tapCommand(agent, "rejected-while-active"));
			assertTrue(tapped.isEmpty(), "a command rejected as ACTION_ALREADY_ACTIVE never reaches the tap: " + tapped);
			assertTrue(((DurableActionJournal) readPrivateField(bridge, "actionJournal")).snapshot().isEmpty(), "the rejected command's acceptance is rolled back");
			active.clear();
			accept.invoke(bridge, tapCommand(agent, "admitted"));
			assertEquals(List.of("admitted"), tapped, "an admitted command reaches the tap once");
		} catch (ReflectiveOperationException | IOException exception) {
			throw new AssertionError("accepted tap verification failed", exception);
		} finally {
			if (listenerField != null) {
				try { listenerField.set(null, previousListener); } catch (IllegalAccessException ignored) { }
			}
			if (bridge != null) bridge.close();
			deleteIfExists(secretFile);
			deleteIfExists(journalFile);
		}
	}

	private static BridgeEnvelope tapCommand(AgentRecord agent, String actionId) {
		var profile = agent.profile();
		String traceId = "trace-" + actionId;
		JsonObject payload = new JsonObject();
		payload.addProperty("traceId", traceId);
		payload.addProperty("goalRevision", agent.goalRevision());
		payload.addProperty("actionId", actionId);
		payload.addProperty("actionType", "wait");
		JsonObject arguments = new JsonObject();
		arguments.addProperty("durationMs", 50L);
		payload.add("arguments", arguments);
		JsonObject provenance = new JsonObject();
		provenance.addProperty("provider", profile.provider());
		provenance.addProperty("model", profile.model());
		provenance.addProperty("reasoningEffort", profile.reasoning());
		provenance.addProperty("serviceTier", profile.serviceTier());
		provenance.addProperty("programId", "tap-" + actionId);
		provenance.addProperty("programVersion", 1L);
		provenance.addProperty("sourceStepId", "step-1");
		provenance.addProperty("eventSequence", 1L);
		provenance.addProperty("traceId", traceId);
		provenance.addProperty("issuer", "model");
		payload.add("provenance", provenance);
		return new BridgeEnvelope(2, "server-instance", agent.agentId().toString(), "action_command", "message-" + actionId, payload);
	}

	@SuppressWarnings("unchecked")
	private static void verifyRebindPersistsCancellationBeforeClosingJournal() {
		MultiplexedServerBridge bridge = null;
		Path secretFile = null;
		Path journalFile = null;
		try {
			secretFile = Files.createTempFile("mineagen-rebind-secret-", ".txt");
			Files.writeString(secretFile, "0123456789abcdef0123456789abcdef");
			journalFile = Files.createTempFile("mineagen-rebind-journal-", ".json");
			Files.delete(journalFile);
			AgentManager manager = uninitializedManager();
			AgentRecord created = manager.registry().create("gpt-5.6-sol", "high", Optional.of("Rebind"), 4_000L);
			AgentRecord started = manager.registry().start(created.agentId(), "wait", 4_001L).after();
			JsonObject arguments = new JsonObject();
			arguments.addProperty("durationMs", 1000L);
			ServerActionRequest request = new ServerActionRequest(
					started.agentId(), started.goalRevision(), "wait-before-rebind", ActionType.WAIT, arguments,
					new ActionProvenance("codex", "gpt-5.6-sol", "high", "priority", "rebind", 1L, "wait", 1L)
			);
			DurableActionJournal journal = DurableActionJournal.open(journalFile);
			journal.accept(request, started.currentGoal().orElseThrow().goalId());
			bridge = new MultiplexedServerBridge(manager, 0, secretFile, ServerSocket::new, System::nanoTime, journal);
			ServerActionExecutor executor = (ServerActionExecutor) readPrivateField(bridge, "actionExecutor");
			Class<?> actionClass = Class.forName(ServerActionExecutor.class.getName() + "$ActiveAction");
			Method waitFor = actionClass.getDeclaredMethod("waitFor", ServerActionRequest.class, ServerPlayer.class, long.class);
			waitFor.setAccessible(true);
			((Map<AgentId, Object>) readPrivateField(executor, "active")).put(
					started.agentId(), waitFor.invoke(null, request, null, 1000L));
			((AgentSavedData) readPrivateField(manager, "savedData")).setRuntimeHooks(new AgentRuntimeHooks() {
				@Override public void onTransition(AgentTransition transition) {
					if (transition.cancelAction()) executor.cancel(transition.after().agentId(), "Bridge rebind");
				}
			});
			((AtomicBoolean) readPrivateField(bridge, "activeDisconnectPending")).set(true);
			bridge.closeAndDrainDisconnect();
			try (DurableActionJournal reopened = DurableActionJournal.open(journalFile)) {
				DurableActionJournal.Entry entry = reopened.snapshot().getFirst();
				assertEquals(DurableActionJournal.Phase.TERMINAL, entry.phase(), "rebind persists cancellation before closing the journal");
				assertEquals("ACTION_CANCELLED", entry.result().reasonCode(), "rebind retains the definite cancellation outcome");
			}
			assertTrue(((Map<?, ?>) readPrivateField(executor, "active")).isEmpty(), "rebind finishes the cancelled action");
		} catch (ReflectiveOperationException | IOException exception) {
			throw new AssertionError("rebind journal verification failed", exception);
		} finally {
			if (bridge != null) bridge.close();
			deleteIfExists(secretFile);
			deleteIfExists(journalFile);
		}
	}

	private static void verifyAcceptedActionRecoversWithoutReplay() {
		MultiplexedServerBridge bridge = null;
		Path secretFile = null;
		Path journalFile = null;
		try {
			secretFile = Files.createTempFile("mineagen-action-recovery-secret-", ".txt");
			Files.writeString(secretFile, "0123456789abcdef0123456789abcdef");
			journalFile = Files.createTempFile("mineagen-action-recovery-", ".json");
			Files.delete(journalFile);
			AgentManager manager = uninitializedManager();
			AgentRecord created = manager.registry().create("gpt-5.6-sol", "high", Optional.of("JournalRecovery"), 4_000L);
			AgentRecord started = manager.registry().start(created.agentId(), "recover the accepted action", 4_001L).after();
			JsonObject arguments = new JsonObject();
			arguments.addProperty("durationMs", 25L);
			String traceId = "trace-action-recovery";
			ServerActionRequest request = new ServerActionRequest(
					started.agentId(), started.goalRevision(), "accepted-before-crash", ActionType.WAIT, arguments,
					new ActionProvenance(
							"codex", "gpt-5.6-sol", "high", "priority", "recovery-program", 1L,
							"recovery-step", 1L, traceId, null
					), traceId
			);
			DurableActionJournal journal = DurableActionJournal.open(journalFile);
			journal.accept(request, started.currentGoal().orElseThrow().goalId());
			bridge = new MultiplexedServerBridge(manager, 0, secretFile, ServerSocket::new, System::nanoTime, journal);
			bridge.hydrateActionJournalForVerification();

			journal.close();
			DurableActionJournal recoveredJournal = DurableActionJournal.open(journalFile);
			DurableActionJournal.Entry recovered = recoveredJournal.snapshot().getFirst();
			assertEquals(DurableActionJournal.Phase.TERMINAL, recovered.phase(),
					"accepted-only crash recovery is durably terminalized");
			assertEquals("RECOVERY_UNCERTAIN", recovered.result().reasonCode(),
					"accepted-only crash recovery reports an explicit uncertain outcome");
			assertEquals(1, bridge.terminalResultsForVerification().pendingCount(),
					"uncertain recovery result is hydrated for coordinator replay");
			ProgramActionLedger actions = (ProgramActionLedger) readPrivateField(bridge, "programActions");
			assertThrowsDomain(() -> actions.accept(request), "ACTION_REPLAY");
			recoveredJournal.close();
		} catch (ReflectiveOperationException | IOException exception) {
			throw new AssertionError("accepted action crash recovery verification failed", exception);
		} finally {
			if (bridge != null) bridge.close();
			deleteIfExists(secretFile);
			deleteIfExists(journalFile);
		}
	}

	private static void verifyIdleDirectReplyRevisionPolicy(AgentRecord idle) {
		ActionProvenance provenance = new ActionProvenance(
				idle.profile().provider(), idle.profile().model(), idle.profile().reasoning(),
				idle.profile().serviceTier(), "conversation-only", 1L, "reply", 0L
		);
		JsonObject direct = new JsonObject();
		direct.addProperty("message", "Hello");
		direct.addProperty("audience", "direct");
		direct.addProperty("recipientId", "10000000-0000-4000-8000-000000000001");
		ServerActionRequest directReply = new ServerActionRequest(
				idle.agentId(), idle.goalRevision(), "idle-direct", ActionType.CHAT, direct, provenance
		);
		assertTrue(MultiplexedServerBridge.acceptsActionRevision(idle, directReply),
				"an idle conversation may issue only its same-revision private reply");
		assertTrue(MultiplexedServerBridge.isDetachedConversationReply(idle, directReply),
				"an idle private reply bypasses goal-action lifecycle transitions");
		JsonObject proximityArguments = direct.deepCopy();
		proximityArguments.addProperty("audience", "proximity");
		proximityArguments.remove("recipientId");
		ServerActionRequest proximityReply = new ServerActionRequest(
				idle.agentId(), idle.goalRevision(), "idle-proximity", ActionType.CHAT, proximityArguments, provenance
		);
		assertTrue(MultiplexedServerBridge.acceptsActionRevision(idle, proximityReply),
				"an idle proximity conversation may reply on the same channel");
		assertTrue(MultiplexedServerBridge.isDetachedConversationReply(idle, proximityReply),
				"an idle proximity reply bypasses goal-action lifecycle transitions");
		assertTrue(!MultiplexedServerBridge.acceptsActionRevision(idle, new ServerActionRequest(
				idle.agentId(), idle.goalRevision() + 1L, "idle-proximity-stale", ActionType.CHAT,
				proximityArguments, provenance
		)), "a proximity reply cannot cross a lifecycle revision");

		JsonObject publicArguments = direct.deepCopy();
		publicArguments.addProperty("audience", "public");
		ServerActionRequest publicReply = new ServerActionRequest(
				idle.agentId(), idle.goalRevision(), "idle-public", ActionType.CHAT, publicArguments, provenance
		);
		assertTrue(!MultiplexedServerBridge.acceptsActionRevision(idle, publicReply),
				"idle conversation cannot publish chat");
		assertTrue(!MultiplexedServerBridge.isDetachedConversationReply(idle, publicReply),
				"public chat cannot enter the detached reply executor");
		ServerActionRequest idleBody = new ServerActionRequest(
				idle.agentId(), idle.goalRevision(), "idle-wait", ActionType.WAIT, new JsonObject(), provenance
		);
		assertTrue(MultiplexedServerBridge.acceptsActionRevision(idle, idleBody)
				&& MultiplexedServerBridge.isDetachedBodyAction(idle, idleBody),
				"with no task the model still owns its body: a same-revision physical action runs detached");
		assertTrue(!MultiplexedServerBridge.acceptsActionRevision(idle, new ServerActionRequest(
				idle.agentId(), idle.goalRevision() + 1L, "idle-wait-stale", ActionType.WAIT, new JsonObject(), provenance
		)), "a detached body action cannot cross a lifecycle revision");
		var activeGoal = dev.agaminggod.mineagen.agent.AgentGoal.create("Wait for operator", idle.updatedAtEpochMs());
		var satisfiedGoal = activeGoal.withStatus(dev.agaminggod.mineagen.agent.goal.GoalStatus.SATISFIED,
				Optional.of(new GoalEvidence(1L, "COMPLETION_VERIFIED", List.of())), idle.updatedAtEpochMs());
		for (AgentLifecycleState state : java.util.List.of(AgentLifecycleState.IDLE, AgentLifecycleState.COMPLETED,
				AgentLifecycleState.PAUSED, AgentLifecycleState.ERROR)) {
			AgentRecord parked = idle.withLifecycle(state, state == AgentLifecycleState.IDLE ? Optional.empty()
					: Optional.of(state == AgentLifecycleState.COMPLETED ? satisfiedGoal : activeGoal),
					idle.goalRevision(), idle.queuedGoals(), idle.updatedAtEpochMs(), "");
			assertTrue(MultiplexedServerBridge.acceptsActionRevision(parked, idleBody), "parked body can defend in " + state);
			assertTrue(dev.agaminggod.mineagen.agent.AgentLifecycleReducer.beginAction(parked, parked.goalRevision(), 2_001L).after().equals(parked),
					"defense preserves parked lifecycle and goal in " + state);
			assertTrue(dev.agaminggod.mineagen.agent.AgentLifecycleReducer.actionFinished(parked, parked.goalRevision(), 2_002L).after().equals(parked),
					"finishing defense preserves parked lifecycle in " + state);
			assertTrue(!MultiplexedServerBridge.acceptsActionRevision(parked, new ServerActionRequest(
					parked.agentId(), parked.goalRevision(), "parked-place", ActionType.PLACE_BLOCK, new JsonObject(), provenance)),
					"parked goal work remains blocked in " + state);
		}
		for (AgentLifecycleState state : java.util.List.of(AgentLifecycleState.DEAD, AgentLifecycleState.DISCONNECTED)) {
			AgentRecord absent = idle.withLifecycle(state, Optional.of(activeGoal), idle.goalRevision(), idle.queuedGoals(), idle.updatedAtEpochMs(), "");
			assertTrue(!MultiplexedServerBridge.acceptsActionRevision(absent, idleBody), "no detached action without a live connected body");
		}
		ServerActionRequest pickUp = new ServerActionRequest(
				idle.agentId(), idle.goalRevision(), "idle-pick-up", ActionType.PICK_UP_ITEM, new JsonObject(), provenance
		);
		assertTrue(MultiplexedServerBridge.isDetachedBodyAction(idle, pickUp), "with no task the model may pick up food it hunted");
		JsonObject wheat = new JsonObject();
		wheat.addProperty("expectedBlockId", "minecraft:wheat");
		assertTrue(MultiplexedServerBridge.isDetachedBodyAction(idle, new ServerActionRequest(
				idle.agentId(), idle.goalRevision(), "idle-harvest", ActionType.BREAK_BLOCK, wheat, provenance
		)), "with no task the model may harvest a crop to eat");
		JsonObject stone = new JsonObject();
		stone.addProperty("expectedBlockId", "minecraft:stone");
		assertTrue(!MultiplexedServerBridge.acceptsActionRevision(idle, new ServerActionRequest(
				idle.agentId(), idle.goalRevision(), "idle-mine", ActionType.BREAK_BLOCK, stone, provenance
		)), "breaking anything but food still needs a task");
		JsonObject malformed = new JsonObject();
		malformed.add("expectedBlockId", new JsonObject());
		assertTrue(!MultiplexedServerBridge.acceptsActionRevision(idle, new ServerActionRequest(
				idle.agentId(), idle.goalRevision(), "idle-malformed", ActionType.BREAK_BLOCK, malformed, provenance
		)), "a malformed expected block is refused, not thrown");
		assertTrue(!MultiplexedServerBridge.acceptsActionRevision(idle, new ServerActionRequest(
				idle.agentId(), idle.goalRevision(), "idle-place", ActionType.PLACE_BLOCK, new JsonObject(), provenance
		)), "placing still needs a task");
		JsonObject walk = new JsonObject();
		walk.addProperty("attack", false);
		walk.addProperty("use", false);
		assertTrue(MultiplexedServerBridge.isDetachedBodyAction(idle, new ServerActionRequest(
				idle.agentId(), idle.goalRevision(), "idle-walk", ActionType.CONTROL, walk, provenance
		)), "with no task raw movement frames still run");
		JsonObject swing = walk.deepCopy();
		swing.addProperty("attack", true);
		assertTrue(!MultiplexedServerBridge.acceptsActionRevision(idle, new ServerActionRequest(
				idle.agentId(), idle.goalRevision(), "idle-swing", ActionType.CONTROL, swing, provenance
		)), "a held attack in a control frame could break any block, so it needs a task");
		JsonObject frames = new JsonObject();
		com.google.gson.JsonArray sequence = new com.google.gson.JsonArray();
		sequence.add(walk.deepCopy());
		JsonObject place = walk.deepCopy();
		place.addProperty("use", true);
		sequence.add(place);
		frames.add("frames", sequence);
		assertTrue(!MultiplexedServerBridge.acceptsActionRevision(idle, new ServerActionRequest(
				idle.agentId(), idle.goalRevision(), "idle-frames", ActionType.CONTROL_SEQUENCE, frames, provenance
		)), "a use frame in a control sequence needs a task");
		JsonObject sweetBerry = new JsonObject();
		sweetBerry.addProperty("expectedBlockId", "minecraft:sweet_berry_bush");
		assertTrue(!MultiplexedServerBridge.acceptsActionRevision(idle, new ServerActionRequest(
				idle.agentId(), idle.goalRevision(), "idle-break-bush", ActionType.BREAK_BLOCK, sweetBerry, provenance
		)), "berries are picked by right-click, not by breaking the bush");
		assertTrue(MultiplexedServerBridge.isDetachedBodyAction(idle, new ServerActionRequest(
				idle.agentId(), idle.goalRevision(), "idle-pick-berries", ActionType.INTERACT_BLOCK, new JsonObject(), provenance
		)), "a right-click passes the static gate; the live target must be ripe berries");
		java.util.function.Function<String, java.util.Map<String, String>> age = value -> java.util.Map.of("age", value);
		assertTrue(dev.agaminggod.mineagen.server.runtime.DetachedFoodTargets.harvestableByBreaking("minecraft:wheat", age.apply("7")), "grown wheat is food");
		assertTrue(!dev.agaminggod.mineagen.server.runtime.DetachedFoodTargets.harvestableByBreaking("minecraft:wheat", age.apply("6")), "growing wheat is not harvested");
		assertTrue(dev.agaminggod.mineagen.server.runtime.DetachedFoodTargets.harvestableByBreaking("minecraft:beetroots", age.apply("3")), "grown beetroots are food");
		assertTrue(dev.agaminggod.mineagen.server.runtime.DetachedFoodTargets.harvestableByBreaking("minecraft:melon", java.util.Map.of()), "a melon is food");
		assertTrue(!dev.agaminggod.mineagen.server.runtime.DetachedFoodTargets.harvestableByBreaking("minecraft:stone", java.util.Map.of()), "stone is not food");
		assertTrue(dev.agaminggod.mineagen.server.runtime.DetachedFoodTargets.harvestableByUse("minecraft:sweet_berry_bush", age.apply("2")), "a bush with berries is picked");
		assertTrue(!dev.agaminggod.mineagen.server.runtime.DetachedFoodTargets.harvestableByUse("minecraft:sweet_berry_bush", age.apply("1")), "a bush without berries is not");
		assertTrue(dev.agaminggod.mineagen.server.runtime.DetachedFoodTargets.harvestableByUse("minecraft:cave_vines_plant", java.util.Map.of("berries", "true")), "glow berries are picked");
		assertTrue(!dev.agaminggod.mineagen.server.runtime.DetachedFoodTargets.harvestableByUse("minecraft:cave_vines", java.util.Map.of("berries", "false")), "bare vines are not");
		assertTrue(!dev.agaminggod.mineagen.server.runtime.DetachedFoodTargets.harvestableByUse("minecraft:chest", java.util.Map.of()), "a chest is not food");
		assertTrue(dev.agaminggod.mineagen.server.runtime.DetachedFoodTargets.explicitItem("nearest_item") == null,
				"with no task a pick-up must name the exact item, so its stack can be checked for food");
		assertTrue(dev.agaminggod.mineagen.server.runtime.DetachedFoodTargets.explicitItem("00000000-0000-0000-0000-0000000000d1") != null, "an item UUID is checkable");
		try {
			dev.agaminggod.mineagen.server.runtime.DetachedFoodTargets.require(null, ActionType.PICK_UP_ITEM, new JsonObject());
			throw new AssertionError("a detached pick-up without a body must be refused");
		} catch (dev.agaminggod.mineagen.agent.AgentDomainException expected) {
			assertTrue("PLAYER_UNAVAILABLE".equals(expected.code()), "refused for want of a body");
		}
		dev.agaminggod.mineagen.server.runtime.DetachedFoodTargets.require(null, ActionType.FIGHT_TARGET, new JsonObject());
		assertTrue(!MultiplexedServerBridge.acceptsActionRevision(idle, new ServerActionRequest(
				idle.agentId(), idle.goalRevision() + 1L, "idle-stale", ActionType.CHAT, direct, provenance
		)), "idle conversation cannot cross a lifecycle revision");
	}

	/** The disconnect tick must not fence a queued result of the same goal before a replacement handshake replays it. */
	private static void verifyConcurrentChatRoute(AgentRecord record) {
		ActionProvenance provenance = new ActionProvenance(
			record.profile().provider(), record.profile().model(), record.profile().reasoning(),
			record.profile().serviceTier(), "conversation-test", 1L, "say", 0L
		);
		JsonObject chatArguments = new JsonObject();
		chatArguments.addProperty("message", "I am answering while I walk.");
		chatArguments.addProperty("audience", "direct");
		chatArguments.addProperty("recipientId", "10000000-0000-4000-8000-000000000001");
		ServerActionRequest chat = new ServerActionRequest(
			record.agentId(), record.goalRevision(), "concurrent-say", ActionType.CHAT, chatArguments, provenance
		);
		ServerActionRequest body = new ServerActionRequest(
			record.agentId(), record.goalRevision(), "running-body", ActionType.NAVIGATE_TO, new JsonObject(), provenance
		);
		ServerActionRequest activeChat = new ServerActionRequest(
			record.agentId(), record.goalRevision(), "running-chat", ActionType.CHAT, chatArguments, provenance
		);
		assertTrue(MultiplexedServerBridge.shouldRouteConcurrentChat(chat, body),
			"chat is routed outside the occupied body action slot");
		assertTrue(!MultiplexedServerBridge.shouldRouteConcurrentChat(chat, activeChat),
			"a chat still waits behind an earlier chat so speech order is preserved");
		assertTrue(!MultiplexedServerBridge.shouldRouteConcurrentChat(body, activeChat),
			"a body action cannot use the communication route");
	}

	private static void verifyTerminalReplaySurvivesDisconnectRevision() {
		MultiplexedServerBridge bridge = null;
		Path secretFile = null;
		try {
			String secret = "0123456789abcdef0123456789abcdef";
			secretFile = Files.createTempFile("mineagen-terminal-replay-reconnect-secret-", ".txt");
			Files.writeString(secretFile, secret);
			AgentManager manager = uninitializedManager();
			AgentRecord active = manager.registry().create("gpt-5.6-sol", "high", Optional.of("Replay"), 2_500L);
			manager.registry().start(active.agentId(), "finish the queued action", 2_501L);
			AgentRecord started = manager.registry().require(active.agentId());
			ServerActionResult result = new ServerActionResult(
					started.agentId(), started.goalRevision(), "terminal-after-close", ActionType.WAIT,
					"trace-terminal-after-close", ServerActionState.SUCCEEDED, "DONE", "done", 1L,
					1_750_000_000_001L, true, true
			);

			bridge = new MultiplexedServerBridge(manager, 0, secretFile);
			bridge.start();
			TerminalResultLedger ledger = bridge.terminalResultsForVerification();
			BridgeEnvelopeCodec codec = new BridgeEnvelopeCodec();
			try (Socket first = new Socket(MultiplexedServerBridge.LOOPBACK_HOST, bridge.boundPortForVerification());
				 BufferedReader firstReader = new BufferedReader(new InputStreamReader(first.getInputStream(), StandardCharsets.UTF_8))) {
				first.setSoTimeout(2_000);
				authenticate(first, firstReader, codec, secret, "hello-terminal-replay-first");
				assertTrue(ledger.retain(result), "terminal result is retained before the coordinator closes");
				assertTrue(ledger.claim(result, session(bridge)), "first session owns the initial result delivery");
				bridge.tick();
				assertNoActionResult(
						first, firstReader, codec, result.actionId(),
						"claimed terminal result is not replayed twice on the first session"
				);
			}

			MultiplexedServerBridge activeBridge = bridge;
			awaitCondition(() -> !activeBridge.observationPublicationForVerification().hasActiveSession(),
					"closed coordinator session releases terminal result delivery ownership");
			// The fixture has no server for the chat reporter, so drive the disconnect tick's registry transition directly.
			manager.registry().disconnect(active.agentId(), 2_502L);
			bridge.tick();
			AgentRecord disconnected = manager.registry().require(active.agentId());
			assertEquals(AgentLifecycleState.DISCONNECTED, disconnected.state(),
					"disconnect reconciliation advances the lifecycle after the close");
			assertEquals(2L, disconnected.goalRevision(), "disconnect reconciliation advances the goal revision");
			assertTrue(disconnected.currentGoal().isPresent(), "disconnect reconciliation retains the logical goal");

			try (Socket replacement = new Socket(MultiplexedServerBridge.LOOPBACK_HOST, bridge.boundPortForVerification());
				 BufferedReader replacementReader = new BufferedReader(new InputStreamReader(replacement.getInputStream(), StandardCharsets.UTF_8))) {
				replacement.setSoTimeout(2_000);
				AuthenticationExchange replacementExchange = beginAuthentication(
						replacement, replacementReader, codec, secret, "hello-terminal-replay-replacement"
				);
				writeAuthenticatedHello(
						replacement, codec, secret, null, "hello-terminal-replay-replacement", replacementExchange
				);
				BridgeEnvelope replacementAck = codec.decode(replacementReader.readLine());
				assertEquals("hello_ack", replacementAck.type(), "replacement authenticates before terminal replay");
				BridgeEnvelope replay = codec.decode(replacementReader.readLine());
				assertEquals("action_result", replay.type(),
						"replacement handshake replays a terminal result after the disconnect revision");
				assertEquals("terminal-after-close", replay.payload().get("actionId").getAsString(),
						"replacement handshake replays the original action exactly once");
				assertEquals(MultiplexedServerBridge.actionResultReplayProof(
						secret, replacementExchange.clientNonce(), replacementExchange.serverNonce(),
						replacementAck.serverInstanceId(), result.agentId().toString(), result.goalRevision(), result.actionId()
				), replay.payload().get("replayProof").getAsString(),
						"retained result provenance is bound to the replacement authenticated session");
				assertEquals(2L, replacementAck.payload().getAsJsonArray("registry").get(0)
						.getAsJsonObject().get("goalRevision").getAsLong(),
						"replacement handshake reports the reconciled lifecycle revision");

				JsonObject acknowledgement = new JsonObject();
				acknowledgement.addProperty("goalRevision", result.goalRevision());
				acknowledgement.addProperty("actionId", result.actionId());
				writeEnvelope(replacement, codec, new BridgeEnvelope(
						2, replacementAck.serverInstanceId(), result.agentId().toString(), "action_result_ack",
						"ack-terminal-after-close", acknowledgement
				));
				awaitCondition(() -> {
					activeBridge.tick();
					return ledger.pendingCount() == 0;
				}, "replacement acknowledgement removes the replayed result");
				bridge.tick();
				while (replacementReader.ready()) {
					assertTrue(!"action_result".equals(codec.decode(replacementReader.readLine()).type()),
							"acknowledged terminal result is not replayed again");
				}

				// A new order went out while the AI side sent this one, so its refusal reaches an AI side that has already
				// forgotten the old order's steps. Without the proof that side closes the line, for every bot.
				BridgeEnvelope late = tapCommand(started, "late-for-the-old-order");
				writeEnvelope(replacement, codec, new BridgeEnvelope(2, replacementAck.serverInstanceId(), late.agentId(), late.type(), late.messageId(), late.payload()));
				BridgeEnvelope refusal = pollBridgeResponseOfType(bridge, replacement, replacementReader, codec, "action_result", null);
				assertEquals("STALE_REVISION", refusal.payload().get("reasonCode").getAsString(), "a step of the old order is refused");
				assertTrue(refusal.payload().has("replayProof"), "a refused step carries the proof every other result has");
				assertEquals(MultiplexedServerBridge.actionResultReplayProof(
						secret, replacementExchange.clientNonce(), replacementExchange.serverNonce(),
						replacementAck.serverInstanceId(), late.agentId(), started.goalRevision(), "late-for-the-old-order"
				), refusal.payload().get("replayProof").getAsString(), "the proof is that of this step and this connection");
			}
		} catch (Exception exception) {
			throw new AssertionError("terminal replay disconnect revision verification failed", exception);
		} finally {
			if (bridge != null) bridge.close();
			if (secretFile != null) {
				try {
					Files.deleteIfExists(secretFile);
				} catch (java.io.IOException exception) {
					throw new AssertionError("could not remove terminal replay bridge secret", exception);
				}
			}
		}
	}

	private static void verifyBreakExposureCapability() {
		MultiplexedServerBridge bridge = null;
		Path secretFile = null;
		try (Socket socket = new Socket()) {
			secretFile = Files.createTempFile("mineagen-break-exposure-secret-", ".txt");
			Files.writeString(secretFile, "0123456789abcdef0123456789abcdef");
			bridge = new MultiplexedServerBridge(uninitializedManager(), 0, secretFile);
			Class<?> sessionClass = Class.forName(MultiplexedServerBridge.class.getName() + "$Session");
			var constructor = sessionClass.getDeclaredConstructor(MultiplexedServerBridge.class, Socket.class);
			constructor.setAccessible(true);
			Object session = constructor.newInstance(bridge, socket);
			for (String nonce : List.of("clientNonce", "serverNonce")) {
				Field field = sessionClass.getDeclaredField(nonce); field.setAccessible(true); field.set(session, nonce);
			}
			Field capability = sessionClass.getDeclaredField("breakExposureFacts"); capability.setAccessible(true);
			var encoder = MultiplexedServerBridge.class.getDeclaredMethod("actionResultPayload", ServerActionResult.class, sessionClass);
			encoder.setAccessible(true);
			var exposed = new ServerActionObservation.RevealedBlock(new ServerActionObservation.Position(3, 64, 0), "minecraft:diamond_ore", "west");
			var observation = new ServerActionObservation(42L, 1L, null, null, 0, 0, null, null, null, null, null)
					.withRevealedBlocks(List.of(exposed));
			assertTrue(!invokeActionObservationPayload(observation).has("revealedBlocks"), "legacy progress serializer never emits exposure facts");
			for (ActionType type : List.of(ActionType.BREAK_BLOCK, ActionType.WAIT)) {
				for (ServerActionState state : List.of(ServerActionState.SUCCEEDED, ServerActionState.FAILED, ServerActionState.CANCELLED, ServerActionState.TIMED_OUT)) {
					var result = new ServerActionResult(AgentId.random(), 1L, "exposed-action", type, "trace-exposed", state, "RESULT", "", 1L, 1L,
							true, true, observation);
					capability.set(session, true);
					JsonObject wire = (JsonObject) encoder.invoke(bridge, result, session);
					boolean expected = type == ActionType.BREAK_BLOCK && state == ServerActionState.SUCCEEDED;
					assertEquals(expected, wire.getAsJsonObject("actionObservation").has("revealedBlocks"), "only terminal successful breaks transmit negotiated exposure facts");
					if (expected) {
						var row = wire.getAsJsonObject("actionObservation").getAsJsonArray("revealedBlocks").get(0).getAsJsonObject();
						assertEquals("west", row.get("face").getAsString(), "wire carries the confirmed face");
						assertEquals("minecraft:diamond_ore", row.get("blockId").getAsString(), "wire carries only the visible block ID");
						capability.set(session, false);
						assertTrue(!((JsonObject) encoder.invoke(bridge, result, session)).getAsJsonObject("actionObservation").has("revealedBlocks"),
								"a coordinator without the optional capability receives the legacy payload");
					}
				}
			}
			Field placement = sessionClass.getDeclaredField("placementFacts"); placement.setAccessible(true);
			var placementResult = new ServerActionResult(AgentId.random(), 1L, "placement-action", ActionType.PLACE_BLOCK, "trace-place",
					ServerActionState.FAILED, "NO_PLACEMENT_SUPPORT", "requestedSupport=0,64,0", 0L, 1L).withCause("SUPPORT_FACE_HIDDEN");
			assertTrue(!((JsonObject) encoder.invoke(bridge, placementResult, session)).has("cause"), "legacy coordinator receives no new cause key");
			placement.set(session, true);
			assertEquals("SUPPORT_FACE_HIDDEN", ((JsonObject) encoder.invoke(bridge, placementResult, session)).get("cause").getAsString(),
					"negotiated placement cause reaches the actual wire payload");
			// pausedBy reaches only a coordinator that announced pausedByFacts: an older one rejects unknown action_result keys.
			Field pausedByFacts = sessionClass.getDeclaredField("pausedByFacts"); pausedByFacts.setAccessible(true);
			var paused = new ServerActionResult(AgentId.random(), 1L, "paused-action", ActionType.NAVIGATE_TO, "trace-paused",
					ServerActionState.SUCCEEDED, "ARRIVED", "", 1L, 1L).withPausedBy(new ServerActionResult.PausedBy(
					List.of(new ServerActionResult.PausedBy.Rule("default-defend", 2)), 3_400L, 2, false));
			assertTrue(!((JsonObject) encoder.invoke(bridge, paused, session)).has("pausedBy"), "a coordinator without pausedByFacts receives no pausedBy");
			pausedByFacts.set(session, true);
			JsonObject pausedWire = ((JsonObject) encoder.invoke(bridge, paused, session)).getAsJsonObject("pausedBy");
			assertEquals("{\"rules\":[{\"id\":\"default-defend\",\"times\":2}],\"ms\":3400,\"resumes\":2,\"endedPaused\":false}", pausedWire.toString(),
					"a negotiated coordinator receives pausedBy");
			var unpaused = new ServerActionResult(AgentId.random(), 1L, "plain-action", ActionType.WAIT, "trace-plain", ServerActionState.SUCCEEDED, "DONE", "", 1L, 1L);
			assertTrue(!((JsonObject) encoder.invoke(bridge, unpaused, session)).has("pausedBy"), "an action no firing paused has no pausedBy");
			var announced = MultiplexedServerBridge.class.getDeclaredMethod("announcedCapability", JsonObject.class, String.class);
			announced.setAccessible(true);
			JsonObject hello = new JsonObject(); hello.addProperty("breakExposureFacts", true);
			assertEquals(true, announced.invoke(null, hello, "breakExposureFacts"), "hello accepts the optional capability");
		} catch (Exception exception) {
			throw new AssertionError("break exposure capability verification failed", exception);
		} finally {
			if (bridge != null) bridge.close();
			if (secretFile != null) try { Files.deleteIfExists(secretFile); } catch (java.io.IOException exception) { throw new AssertionError(exception); }
		}
	}

	/** An older coordinator rejects unknown action_result keys, so Java clocks may only reach one that announced actionTiming. */
	private static void verifyActionTimingFollowsNegotiatedCapability() {
		verifyActionTimingReplay(false);
		verifyActionTimingReplay(true);
	}

	private static void verifyActionTimingReplay(boolean negotiated) {
		MultiplexedServerBridge bridge = null;
		Path secretFile = null;
		try {
			String secret = "0123456789abcdef0123456789abcdef";
			secretFile = Files.createTempFile("mineagen-action-timing-secret-", ".txt");
			Files.writeString(secretFile, secret);
			AgentManager manager = uninitializedManager();
			AgentRecord active = manager.registry().create("gpt-5.6-sol", "high", Optional.of("Timing"), 2_500L);
			manager.registry().start(active.agentId(), "finish the timed action", 2_501L);
			AgentRecord started = manager.registry().require(active.agentId());
			ServerActionResult result = new ServerActionResult(
					started.agentId(), started.goalRevision(), "timed-action-" + negotiated, ActionType.WAIT,
					"trace-timed-action", ServerActionState.SUCCEEDED, "DONE", "done", 1L,
					1_750_000_000_001L, true, true
			);
			ActionTimelines.remember(result.agentId(), result.actionId(), new ActionTimelines.Timeline(1_750_000_000_000L, 1_750_000_000_001L, 40L, 41L));
			bridge = new MultiplexedServerBridge(manager, 0, secretFile);
			bridge.start();
			TerminalResultLedger ledger = bridge.terminalResultsForVerification();
			BridgeEnvelopeCodec codec = new BridgeEnvelopeCodec();
			try (Socket first = new Socket(MultiplexedServerBridge.LOOPBACK_HOST, bridge.boundPortForVerification());
				 BufferedReader firstReader = new BufferedReader(new InputStreamReader(first.getInputStream(), StandardCharsets.UTF_8))) {
				first.setSoTimeout(2_000);
				authenticate(first, firstReader, codec, secret, "hello-action-timing-first");
				assertTrue(ledger.retain(result), "the timed result is retained for replay");
				assertTrue(ledger.claim(result, session(bridge)), "the first session owns the initial delivery");
				bridge.tick();
			}
			MultiplexedServerBridge activeBridge = bridge;
			awaitCondition(() -> !activeBridge.observationPublicationForVerification().hasActiveSession(),
					"timing fixture releases the first session");
			manager.registry().disconnect(active.agentId(), 2_502L);
			bridge.tick();
			try (Socket socket = new Socket(MultiplexedServerBridge.LOOPBACK_HOST, bridge.boundPortForVerification());
				 BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
				socket.setSoTimeout(2_000);
				String messageId = "hello-action-timing-replacement";
				AuthenticationExchange exchange = beginAuthentication(socket, reader, codec, secret, messageId);
				writeAuthenticatedHello(socket, codec, secret, null, messageId, exchange, negotiated);
				assertEquals("hello_ack", codec.decode(reader.readLine()).type(), "timing fixture authenticates");
				BridgeEnvelope replay = codec.decode(reader.readLine());
				assertEquals("action_result", replay.type(), "the retained result is replayed on handshake");
				assertEquals(negotiated, replay.payload().has("timing"),
						"timing reaches only a coordinator that announced actionTiming (negotiated=" + negotiated + ")");
				if (negotiated) {
					assertEquals(41L, replay.payload().getAsJsonObject("timing").get("endedTick").getAsLong(), "negotiated timing carries the end tick");
				}
			}
		} catch (Exception exception) {
			throw new AssertionError("action timing capability verification failed (negotiated=" + negotiated + ")", exception);
		} finally {
			if (bridge != null) bridge.close();
			if (secretFile != null) {
				try {
					Files.deleteIfExists(secretFile);
				} catch (java.io.IOException exception) {
					throw new AssertionError("could not remove action timing bridge secret", exception);
				}
			}
		}
	}

	private static void verifyReplacementOperation() {
		long now = 50_000L;
		dev.agaminggod.mineagen.agent.AgentRegistry registry =
				dev.agaminggod.mineagen.agent.AgentRegistry.createDefault(() -> { }, ignored -> { });
		AgentRecord idle = registry.create("codex", "gpt-5.6-sol", "high", "priority", Optional.of("ReplaceWire"),
				dev.agaminggod.mineagen.agent.AgentGameMode.SURVIVAL, now);
		GoalSpec first = GoalSpec.create("Get stone", new GoalPredicate.InventoryContains("minecraft:stone", 1), 1L);
		GoalSpec replacement = GoalSpec.create("Get dirt", new GoalPredicate.InventoryContains("minecraft:dirt", 1), 2L);
		registry.start(idle.agentId(), first, now + 1L);
		AgentTransition replaced = registry.replace(idle.agentId(), replacement, now + 2L);
		assertEquals("replace", invokeGoalOperation(replaced), "replacement retains a distinct bridge operation");
		JsonObject payload = invokeGoalControlPayload(replaced, invokeGoalOperation(replaced));
		assertEquals("Get dirt", payload.get("goal").getAsString(), "replacement serializes the new goal");
		assertEquals(replacement.fingerprint(), payload.getAsJsonObject("goalSpec").get("fingerprint").getAsString(),
				"replacement serializes the immutable new goal spec");

		registry.queue(idle.agentId(), first, now + 3L);
		GoalEvidence evidence = new GoalEvidence(3L, "COMPLETION_VERIFIED",
				List.of(new GoalEvidence.Fact("inventory_contains", true, "minecraft:dirt x1", "minecraft:dirt x1")));
		registry.satisfyGoal(idle.agentId(), registry.require(idle.agentId()).goalRevision(), evidence, now + 4L);
		AgentTransition rejected = registry.rejectQueuedGoal(
				idle.agentId(), registry.require(idle.agentId()).queuedGoals().getFirst().goalId(),
				"Removed block", now + 5L);
		assertEquals("dequeue", invokeGoalOperation(rejected),
				"queued rejection publishes a distinct bridge operation before later promotion");
		JsonObject rejectedPayload = invokeGoalControlPayload(rejected, invokeGoalOperation(rejected));
		assertEquals("Get stone", rejectedPayload.get("goal").getAsString(),
				"queued rejection fences the exact removed head");
		assertEquals(first.fingerprint(), rejectedPayload.getAsJsonObject("goalSpec").get("fingerprint").getAsString(),
				"queued rejection serializes the immutable removed goal spec");

		registry.queue(idle.agentId(), first, now + 6L);
		AgentTransition promoted = registry.promoteSatisfied(idle.agentId(), now + 7L);
		assertEquals("start", invokeGoalOperation(promoted), "queued promotion remains a start operation");
		registry.stop(idle.agentId(), now + 8L);
		AgentTransition resumed = registry.resume(idle.agentId(), now + 9L);
		assertEquals("resume", invokeGoalOperation(resumed), "same logical goal resumes");
		assertTrue(!invokeGoalControlPayload(resumed, "resume").has("goal"), "a plain resume carries no goal text");
		// A steer while paused or disconnected resumes the goal and must carry the steered goal text.
		registry.stop(idle.agentId(), now + 10L);
		AgentTransition pausedSteer = registry.steer(idle.agentId(), "Bring it to the chest", now + 10L);
		assertEquals("steer", invokeGoalOperation(pausedSteer), "a steer while paused is sent as a steer, not a resume");
		assertTrue(invokeGoalControlPayload(pausedSteer, "steer").get("goal").getAsString().contains("Bring it to the chest"),
				"a steer while paused sends the steered goal text");
		registry.disconnect(idle.agentId(), now + 10L);
		AgentTransition disconnectedSteer = registry.steer(idle.agentId(), "Stay near the base", now + 10L);
		assertEquals("steer", invokeGoalOperation(disconnectedSteer), "a steer while disconnected is sent as a steer, not a resume");
		String disconnectedGoal = invokeGoalControlPayload(disconnectedSteer, "steer").get("goal").getAsString();
		assertTrue(disconnectedGoal.contains("Bring it to the chest") && disconnectedGoal.contains("Stay near the base"),
				"a steer while disconnected sends every steering instruction");
		registry.stop(idle.agentId(), now + 10L);
		assertEquals("resume", invokeGoalOperation(registry.resume(idle.agentId(), now + 10L)), "a plain resume after steers still resumes");
		registry.stop(idle.agentId(), now + 10L);
		AgentTransition fresh = registry.start(idle.agentId(), replacement, now + 11L);
		assertEquals("start", invokeGoalOperation(fresh), "new goal after pause starts rather than resumes");
		JsonObject freshPayload = invokeGoalControlPayload(fresh, invokeGoalOperation(fresh));
		assertEquals("Get dirt", freshPayload.get("goal").getAsString(), "paused replacement transmits new goal");
		assertEquals(replacement.fingerprint(), freshPayload.getAsJsonObject("goalSpec").get("fingerprint").getAsString(), "paused replacement transmits its new contract");
	}
	/** Half a catalog lets the bots it names respawn and changes nothing else; the whole one takes over. */
	private static void verifyPartialCatalogIsNotTheWholeOne() {
		MultiplexedServerBridge bridge = null;
		Path secretFile = null;
		try {
			String secret = "0123456789abcdef0123456789abcdef";
			secretFile = Files.createTempFile("mineagen-partial-catalog-secret-", ".txt");
			Files.writeString(secretFile, secret);
			AgentManager manager = uninitializedManager();
			AgentRecord bot = manager.registry().create("gpt-5.6-sol", "high", Optional.of("Waiting"), 1_000L);
			AgentRecord dead = manager.registry().die(bot.agentId(), deathSnapshot(1_001L), 1_001L).after();
			bridge = new MultiplexedServerBridge(manager, 0, secretFile, ServerSocket::new, System::nanoTime);
			bridge.start();
			BridgeEnvelopeCodec codec = new BridgeEnvelopeCodec();
			AgentProfile claude = new AgentProfile("claude", "claude-opus-5-5", "high", "priority", Optional.empty(), 0, dev.agaminggod.mineagen.agent.AgentGameMode.SURVIVAL);
			AgentProfile codex = new AgentProfile("codex", "gpt-5.6-sol", "high", Optional.empty(), 0);
			String claudeModel = """
					{"provider":"claude","id":"claude:opus","model":"claude-opus-5-5","displayName":"Opus","reasoningEfforts":["high"],"serviceTiers":[]}""";
			String codexModel = """
					{"provider":"codex","id":"codex:sol","model":"gpt-5.6-sol","displayName":"Sol","reasoningEfforts":["high"],"serviceTiers":["priority"]}""";
			try (Socket socket = new Socket(MultiplexedServerBridge.LOOPBACK_HOST, bridge.boundPortForVerification());
				 BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
				socket.setSoTimeout(2_000);
				String server = authenticate(socket, reader, codec, secret, "hello-partial-catalog").serverInstanceId();
				MultiplexedServerBridge live = bridge;
				assertTrue(!live.canAutomaticallyRespawn(dead), "authentication alone cannot respawn the bot");
				for (String[] step : new String[][] {
						{"partial", "{\"refreshedAtEpochMs\":1,\"partial\":true,\"models\":[" + claudeModel + "]}"},
						{"second partial", "{\"refreshedAtEpochMs\":1,\"partial\":true,\"models\":[" + codexModel + "]}"},
						{"whole", "{\"refreshedAtEpochMs\":2,\"models\":[" + claudeModel + "," + codexModel + "]}"},
						{"late partial", "{\"refreshedAtEpochMs\":3,\"partial\":true,\"models\":[" + claudeModel + "]}"}}) {
					writeEnvelope(socket, codec, new BridgeEnvelope(2, server, "server", "catalog_snapshot", step[0].replace(' ', '-'),
							com.google.gson.JsonParser.parseString(step[1]).getAsJsonObject()));
					awaitServerTaskCount(bridge, 1, step[0] + " catalog reaches the server-task handoff");
					bridge.tick();
					if (step[0].equals("second partial")) {
						assertTrue(!live.canAutomaticallyRespawn(dead), "a model without this bot's readiness cannot respawn it");
						JsonObject ready = new JsonObject();
						ready.addProperty("goalRevision", dead.goalRevision());
						writeEnvelope(socket, codec, new BridgeEnvelope(2, server, dead.agentId().toString(), "agent_ready", "ready-dead", ready));
						awaitServerTaskCount(bridge, 1, "the coordinator accepts the dead bot");
						bridge.tick();
					}
					assertEquals(!step[0].equals("partial"), live.canAutomaticallyRespawn(dead),
							step[0] + " catalog allows automatic respawn only for a ready bot with its own model");
					assertDoesNotThrow(() -> live.validateProfile(claude), step[0] + " catalog accepts the bot of the AI program that answered");
					assertEquals(step[0].endsWith("partial") && !step[0].startsWith("late") ? 0 : 2, bridge.catalogModels().size(), step[0] + " catalog: only the whole one fills the summon menu");
					if (step[0].equals("partial")) {
						assertThrowsDomain(() -> live.validateProfile(codex), "MODEL_CATALOG_UNAVAILABLE");
					} else {
						assertDoesNotThrow(() -> live.validateProfile(codex), step[0] + " catalog leaves the other AI program's bot accepted");
					}
				}
				writeEnvelope(socket, codec, new BridgeEnvelope(2, server, "server", "catalog_snapshot", "removed-model",
						com.google.gson.JsonParser.parseString("{\"refreshedAtEpochMs\":4,\"models\":[" + claudeModel + "]}").getAsJsonObject()));
				awaitServerTaskCount(bridge, 1, "the revised catalog reaches the server");
				bridge.tick();
				assertTrue(!live.canAutomaticallyRespawn(dead), "the ready bot waits again when its model goes away");
				writeEnvelope(socket, codec, new BridgeEnvelope(2, server, "server", "catalog_snapshot", "returned-model",
						com.google.gson.JsonParser.parseString("{\"refreshedAtEpochMs\":5,\"models\":[" + codexModel + "]}").getAsJsonObject()));
				awaitServerTaskCount(bridge, 1, "the model returns");
				bridge.tick();
				assertTrue(live.canAutomaticallyRespawn(dead), "the bot can return with its model");
				JsonObject notice = new JsonObject();
				notice.addProperty("severity", "error");
				notice.addProperty("code", "PROVIDER_CLI_UNAUTHENTICATED");
				notice.addProperty("message", "Sign in to use the model.");
				writeEnvelope(socket, codec, new BridgeEnvelope(2, server, dead.agentId().toString(), "agent_notice", "signed-out", notice));
				awaitServerTaskCount(bridge, 1, "the provider reports a sign-in failure");
				bridge.tick();
				assertTrue(!live.canAutomaticallyRespawn(dead), "a listed model cannot steer a bot while signed out");
			}
		} catch (Exception exception) {
			throw new AssertionError("partial catalog verification failed", exception);
		} finally {
			dev.agaminggod.mineagen.control.TestCatalog.install();
			if (bridge != null) bridge.close();
			if (secretFile != null) secretFile.toFile().delete();
		}
	}

	private static void verifyEmptyCatalogRequestsLiveDiscovery() {
		MultiplexedServerBridge bridge = null;
		Path secretFile = null;
		try {
			assertEquals(50_000_000L, MultiplexedServerBridge.catalogRetryDelayNanos(1),
					"catalog retry starts at the bounded base interval");
			assertEquals(3_200_000_000L, MultiplexedServerBridge.catalogRetryDelayNanos(7),
					"catalog retry reaches its capped interval");
			assertEquals(3_200_000_000L, MultiplexedServerBridge.catalogRetryDelayNanos(10_000),
					"catalog retry remains capped across indefinite attempts");
			AtomicLong nanoTime = new AtomicLong(Long.MAX_VALUE - 25_000_000L);
			String secret = "0123456789abcdef0123456789abcdef";
			secretFile = Files.createTempFile("mineagen-catalog-secret-", ".txt");
			Files.writeString(secretFile, secret);
			bridge = new MultiplexedServerBridge(uninitializedManager(), 0, secretFile, ServerSocket::new, nanoTime::get);
			bridge.start();
			BridgeEnvelopeCodec codec = new BridgeEnvelopeCodec();
			try (Socket socket = new Socket(MultiplexedServerBridge.LOOPBACK_HOST, bridge.boundPortForVerification());
				 BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
				socket.setSoTimeout(2_000);
				BridgeEnvelope acknowledgement = authenticate(
						socket, reader, codec, secret, "hello-empty-catalog"
				);
				assertEquals("hello_ack", acknowledgement.type(), "empty-catalog fixture authenticates the bridge");
				nanoTime.addAndGet(1_000_000L);
				for (int tick = 0; tick < 8; tick++) bridge.tick();
				assertTrue(!reader.ready(), "catalog discovery does not start eagerly before an empty snapshot");

				JsonObject catalog = new JsonObject();
				catalog.addProperty("refreshedAtEpochMs", 0L);
				catalog.add("models", new JsonArray());
				writeEnvelope(socket, codec, new BridgeEnvelope(
						2, acknowledgement.serverInstanceId(), "server", "catalog_snapshot", "empty-catalog", catalog
				));

				BridgeEnvelope request = null;
				long deadline = System.currentTimeMillis() + 2_000L;
				while (request == null && System.currentTimeMillis() < deadline) {
					bridge.tick();
					if (reader.ready()) request = codec.decode(reader.readLine());
					else Thread.sleep(10L);
				}
				assertTrue(request != null && "catalog_request".equals(request.type()),
						"an empty bootstrap catalog requests live provider discovery asynchronously");
				assertTrue(bridge.catalogModels().isEmpty(),
						"nothing bundled is offered while live discovery retries");
				nanoTime.addAndGet(49_000_000L);
				for (int tick = 0; tick < 8; tick++) bridge.tick();
				assertTrue(!reader.ready(), "catalog retry remains pending immediately before a wrapping deadline");
				nanoTime.addAndGet(1_000_000L);
				BridgeEnvelope wrappedRetry = null;
				deadline = System.currentTimeMillis() + 2_000L;
				while (wrappedRetry == null && System.currentTimeMillis() < deadline) {
					bridge.tick();
					if (reader.ready()) wrappedRetry = codec.decode(reader.readLine());
					else Thread.sleep(1L);
				}
				assertTrue(wrappedRetry != null && "catalog_request".equals(wrappedRetry.type()),
						"catalog retry fires when nanoTime crosses Long.MAX_VALUE into Long.MIN_VALUE");

				for (int attempt = 3; attempt <= 6; attempt++) {
					writeEnvelope(socket, codec, new BridgeEnvelope(
							2, acknowledgement.serverInstanceId(), "server", "catalog_snapshot", "empty-catalog-" + attempt, catalog
					));
					awaitServerTaskCount(bridge, 1,
							"empty catalog attempt " + attempt + " reaches the server-task handoff");
					bridge.tick();
					assertTrue(!catalogDiscoveryPending(bridge),
							"empty catalog attempt " + attempt + " is applied before retry time advances");
					nanoTime.addAndGet(60_000_000_000L);
					if (attempt == 4) {
						setQueuedCount(bridge, "server", MultiplexedServerBridge.AGENT_QUEUE_CAP);
						assertDoesNotThrow(bridge::tick,
								"catalog retry backpressure remains best effort outside Minecraft tick control");
						setQueuedCount(bridge, "server", 0);
						long noSpinDeadline = System.nanoTime() + 100_000_000L;
						while (System.nanoTime() < noSpinDeadline) {
							bridge.tick();
							Thread.sleep(1L);
						}
						assertTrue(!reader.ready(), "failed catalog publication retains one future retry instead of spinning");
						nanoTime.addAndGet(60_000_000_000L);
					}
					BridgeEnvelope retry = null;
					deadline = System.currentTimeMillis() + 2_000L;
					while (retry == null && System.currentTimeMillis() < deadline) {
						bridge.tick();
						if (reader.ready()) retry = codec.decode(reader.readLine());
						else Thread.sleep(1L);
					}
					assertTrue(retry != null && "catalog_request".equals(retry.type()),
							"empty catalog discovery keeps probing after attempt " + attempt);
					for (int tick = 0; tick < 8; tick++) bridge.tick();
					assertTrue(!reader.ready(), "one exact catalog request owns each retry deadline");
				}

				JsonObject liveModel = new JsonObject();
				liveModel.addProperty("provider", "codex");
				liveModel.addProperty("id", "codex:review-recovered");
				liveModel.addProperty("model", "gpt-5.6-sol");
				liveModel.addProperty("displayName", "Recovered Sol");
				JsonArray efforts = new JsonArray();
				efforts.add("high");
				liveModel.add("reasoningEfforts", efforts);
				JsonArray tiers = new JsonArray();
				tiers.add("priority");
				liveModel.add("serviceTiers", tiers);
				JsonObject recoveredCatalog = new JsonObject();
				recoveredCatalog.addProperty("refreshedAtEpochMs", 1L);
				JsonArray liveModels = new JsonArray();
				liveModels.add(liveModel);
				recoveredCatalog.add("models", liveModels);
				// Discovery rows ride beside the models; a malformed row is dropped without costing the catalog.
				recoveredCatalog.add("providers", com.google.gson.JsonParser.parseString("""
						[{"id":"codex","label":"Codex CLI","color":5636095,"installed":true,"version":"0.163.0","signedIn":true,"account":"agam...","plan":"pro",
						  "models":[{"id":"codex:review-recovered","label":"Recovered Sol","efforts":["high"],"defaultEffort":"high","tiers":["priority"],"free":false}],
						  "defaultModel":"codex:review-recovered","limitKind":"plan_percent","limit":"weekly 84% used","checkedAt":5},
						 {"id":"BAD ID","label":"x","color":-1}]
						"""));
				writeEnvelope(socket, codec, new BridgeEnvelope(
						2, acknowledgement.serverInstanceId(), "server", "catalog_snapshot", "recovered-catalog", recoveredCatalog
				));
				deadline = System.currentTimeMillis() + 2_000L;
				while (bridge.catalogModels().stream().noneMatch(model -> "codex:review-recovered".equals(model.model()))
						&& System.currentTimeMillis() < deadline) {
					bridge.tick();
					Thread.sleep(1L);
				}
				assertTrue(bridge.catalogModels().stream().anyMatch(model -> "codex:review-recovered".equals(model.model())),
						"eventual provider recovery promotes the live model catalog automatically");
				assertTrue(bridge.catalogProviders().size() == 1
								&& "pro".equals(bridge.catalogProviders().getFirst().plan())
								&& "weekly 84% used".equals(bridge.catalogProviders().getFirst().limit())
								&& "codex:review-recovered".equals(bridge.catalogProviders().getFirst().defaultModel())
								&& bridge.catalogProviders().getFirst().freeModels().isEmpty(),
						"catalog decode keeps valid discovery rows and drops malformed ones");
				nanoTime.addAndGet(60_000_000_000L);
				for (int tick = 0; tick < 8; tick++) bridge.tick();
				assertTrue(!reader.ready(), "live catalog promotion cancels the fallback retry timer");
			}
		} catch (Exception exception) {
			throw new AssertionError("empty catalog discovery verification failed", exception);
		} finally {
			dev.agaminggod.mineagen.control.TestCatalog.install();
			if (bridge != null) bridge.close();
			if (secretFile != null) {
				try {
					Files.deleteIfExists(secretFile);
				} catch (java.io.IOException exception) {
					throw new AssertionError("could not remove empty catalog bridge secret", exception);
				}
			}
		}
	}

	private static void verifyAlternativeItemProposalIdentifiers(MultiplexedServerBridge bridge) {
		Set<String> candidates = Set.of("minecraft:oak_log", "minecraft:birch_log");
		GoalPredicate alternatives = new GoalPredicate.InventoryContainsAny(List.copyOf(candidates), 12);
		assertDoesNotThrow(() -> validateProposalIdentifiers(bridge, alternatives, candidates),
				"mixed-item proposals accept every offered live item");
		assertDoesNotThrow(() -> validateProposalIdentifiers(bridge,
				new GoalPredicate.AllOf(List.of(alternatives, new GoalPredicate.SurviveDuration(20))), candidates),
				"nested mixed-item proposals retain identifier validation");
		assertThrowsCode(() -> validateProposalIdentifiers(bridge,
				new GoalPredicate.InventoryContainsAny(List.of("minecraft:oak_log", "minecraft:birch_log"), 12),
				Set.of("minecraft:oak_log")), "GOAL_IDENTIFIER_NOT_CANDIDATE");
		assertThrowsCode(() -> validateProposalIdentifiers(bridge,
				new GoalPredicate.AnyOf(List.of(new GoalPredicate.SurviveDuration(20),
						new GoalPredicate.InventoryContainsAny(List.of("minecraft:oak_log", "example:missing_log"), 12))),
				Set.of("minecraft:oak_log", "example:missing_log")), "UNKNOWN_GOAL_IDENTIFIER");
	}

	private static void validateProposalIdentifiers(
			MultiplexedServerBridge bridge, GoalPredicate predicate, Set<String> candidates
	) {
		try {
			Method method = MultiplexedServerBridge.class.getDeclaredMethod(
					"validateProposalIdentifiers", GoalPredicate.class, Set.class);
			method.setAccessible(true);
			method.invoke(bridge, predicate, candidates);
		} catch (java.lang.reflect.InvocationTargetException exception) {
			if (exception.getCause() instanceof RuntimeException cause) throw cause;
			throw new AssertionError("proposal identifier validation failed", exception.getCause());
		} catch (ReflectiveOperationException exception) {
			throw new AssertionError("could not invoke proposal identifier validation", exception);
		}
	}

	private static void verifyGoalSummaryWireBoundaries() {
		AgentManager manager = uninitializedManager();
		AgentRecord idle = manager.registry().create("gpt-5.6-sol", "high", Optional.of("Summary"), 1_000L);
		UUID requestId = UUID.fromString("00000000-0000-0000-0000-000000000331");
		manager.stageGoalDraft(new PendingGoalDraft(requestId, idle.agentId(), UUID.randomUUID(),
				"Explore until I confirm", List.of(), Optional.empty(), DraftIntent.CONFIRM_TRANSLATION,
				1_001L, idle.goalRevision(), Optional.empty()));
		String secret = "0123456789abcdef0123456789abcdef";
		try (MultiplexedServerBridge bridge = MultiplexedServerBridge.withPreparedSecret(manager, 0, secret)) {
			bridge.start();
			BridgeEnvelopeCodec codec = new BridgeEnvelopeCodec();
			try (Socket socket = new Socket(MultiplexedServerBridge.LOOPBACK_HOST, bridge.boundPortForVerification());
					BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
				socket.setSoTimeout(2_000);
				BridgeEnvelope hello = authenticate(socket, reader, codec, secret, "hello-summary-boundary");
				assertEquals("goal_spec_request", pollBridgeResponse(bridge, socket, reader, codec).type(), "pending draft is replayed");
				// Correlation must survive invalid summaries after a usable request ID is read.
				for (int invalidCase = 0; invalidCase < 6; invalidCase++) {
					JsonObject invalid = goalSpecProposal(requestId, new GoalPredicate.OperatorConfirmed());
					switch (invalidCase) {
						case 0 -> invalid.addProperty("summary", " ");
						case 1 -> invalid.addProperty("summary", "x".repeat(513));
						case 2 -> invalid.addProperty("summary", true);
						case 3 -> invalid.add("summary", com.google.gson.JsonNull.INSTANCE);
						case 4 -> invalid.remove("summary");
						case 5 -> invalid.addProperty("unexpected", "field");
					}
					writeEnvelope(socket, codec, new BridgeEnvelope(2, hello.serverInstanceId(), idle.agentId().toString(),
							"goal_spec_proposal", "invalid-summary-" + invalidCase, invalid));
					BridgeEnvelope result = pollBridgeResponseOfType(bridge, socket, reader, codec, "goal_spec_result", null);
					assertEquals(requestId.toString(), result.payload().get("requestId").getAsString(), "invalid summary rejection retains request correlation");
					assertEquals("rejected", result.payload().get("status").getAsString(), "invalid summary is rejected");
					assertEquals(invalidCase < 4 ? "INVALID_GOAL_SPEC_SUMMARY" : "INVALID_FIELD",
							result.payload().get("reasonCode").getAsString(), "invalid summary reason is actionable");
					assertTrue(manager.goalDraft(requestId).orElseThrow().proposedPredicate().isEmpty(), "invalid summaries cannot stage a predicate");
				}

				for (int summaryLength : List.of(256, 257, 300, 512)) {
					JsonObject boundary = goalSpecProposal(requestId, new GoalPredicate.OperatorConfirmed());
					boundary.addProperty("summary", "x".repeat(summaryLength));
					writeEnvelope(socket, codec, new BridgeEnvelope(2, hello.serverInstanceId(), idle.agentId().toString(),
							"goal_spec_proposal", "summary-boundary-" + summaryLength, boundary));
					BridgeEnvelope result = pollBridgeResponseOfType(bridge, socket, reader, codec, "goal_spec_result", null);
					assertEquals(requestId.toString(), result.payload().get("requestId").getAsString(), "valid summary retains request correlation");
					assertEquals("accepted", result.payload().get("status").getAsString(), "summary wire boundary " + summaryLength + " is accepted");
				}

			}
		} catch (Exception exception) {
			throw new AssertionError("goal summary wire boundary regression", exception);
		}
	}

	private static void verifyGoalSpecProposalLifecycle() {
		MultiplexedServerBridge bridge = null;
		Path secretFile = null;
		try {
			String secret = "0123456789abcdef0123456789abcdef";
			secretFile = Files.createTempFile("mineagen-goal-spec-secret-", ".txt");
			Files.writeString(secretFile, secret);
			AgentManager manager = uninitializedManager();
			AgentRecord idle = manager.registry().create("gpt-5.6-sol", "high", Optional.of("Translator"), 1_000L);
			UUID requestId = UUID.fromString("00000000-0000-0000-0000-000000000301");
			PendingGoalDraft draft = new PendingGoalDraft(
					requestId, idle.agentId(), UUID.fromString("00000000-0000-0000-0000-000000000302"),
					"Get a good pickaxe", List.of("minecraft:diamond_pickaxe", "minecraft:iron_pickaxe"),
					Optional.empty(), DraftIntent.CONFIRM_TRANSLATION, 1_001L, idle.goalRevision(), Optional.empty()
			);
			assertEquals(
					"Proposed goal for \"Get a good pickaxe\": Goal set: obtain minecraft:iron_pickaxe. To go ahead, type /mineagen goal confirm "
							+ requestId + ". To drop it, type /mineagen goal cancel " + requestId + ".",
					MultiplexedServerBridge.goalProposalMessage(draft, "Goal set:\n obtain minecraft:iron_pickaxe"),
					"player goal proposal is a readable sentence without raw predicate JSON"
			);
			manager.stageGoalDraft(draft);
			bridge = new MultiplexedServerBridge(manager, 0, secretFile);
			verifyAlternativeItemProposalIdentifiers(bridge);
			bridge.start();
			BridgeEnvelopeCodec codec = new BridgeEnvelopeCodec();
			try (Socket socket = new Socket(MultiplexedServerBridge.LOOPBACK_HOST, bridge.boundPortForVerification());
				 BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
				socket.setSoTimeout(2_000);
				BridgeEnvelope hello = authenticate(socket, reader, codec, secret, "hello-goal-spec");
				BridgeEnvelope replay = codec.decode(reader.readLine());
				assertEquals("goal_spec_request", replay.type(), "pending goal translation is replayed during authentication");
				assertEquals(requestId.toString(), replay.payload().get("requestId").getAsString(), "goal translation replay retains draft identity");
				assertEquals(2, replay.payload().getAsJsonArray("candidateIds").size(), "goal translation replay retains bounded candidate IDs");

				JsonObject malformedId = goalSpecProposal(requestId, "minecraft:iron_pickaxe");
				malformedId.addProperty("requestId", "not-a-uuid");
				writeEnvelope(socket, codec, new BridgeEnvelope(2, hello.serverInstanceId(), idle.agentId().toString(),
						"goal_spec_proposal", "proposal-invalid-id", malformedId));
				BridgeEnvelope malformedRejected = pollBridgeResponseOfType(
						bridge, socket, reader, codec, "goal_spec_result", null);
				assertEquals("rejected", malformedRejected.payload().get("status").getAsString(),
						"malformed proposal identity receives an explicit rejection");
				assertEquals("INVALID_GOAL_SPEC_REQUEST_ID", malformedRejected.payload().get("reasonCode").getAsString(),
						"malformed proposal identity reports its stable reason code");

				writeEnvelope(socket, codec, new BridgeEnvelope(2, hello.serverInstanceId(), idle.agentId().toString(),
						"goal_spec_proposal", "proposal-million", goalSpecProposal(
								requestId, new GoalPredicate.InventoryContains("minecraft:iron_pickaxe", 1_000_000))));
				BridgeEnvelope millionRejected = pollBridgeResponseOfType(
						bridge, socket, reader, codec, "goal_spec_result", null);
				assertEquals("rejected", millionRejected.payload().get("status").getAsString(),
						"translated million-item inventory goal is rejected");
				assertEquals("INVALID_GOAL_PREDICATE", millionRejected.payload().get("reasonCode").getAsString(),
						"translated inventory overflow reports a correctable predicate error");
				assertTrue(manager.goalDraft(requestId).orElseThrow().proposedPredicate().isEmpty(),
						"an impossible translated count is never staged");

				GoalPredicate compoundOverflow = new GoalPredicate.AllOf(List.of(
						new GoalPredicate.InventoryContains("minecraft:iron_pickaxe", 20),
						new GoalPredicate.InventoryContains("minecraft:diamond_pickaxe", 18)
				));
				writeEnvelope(socket, codec, new BridgeEnvelope(2, hello.serverInstanceId(), idle.agentId().toString(),
						"goal_spec_proposal", "proposal-compound-overflow", goalSpecProposal(requestId, compoundOverflow)));
				BridgeEnvelope compoundRejected = pollBridgeResponseOfType(
						bridge, socket, reader, codec, "goal_spec_result", null);
				assertEquals("rejected", compoundRejected.payload().get("status").getAsString(),
						"translated distinct inventory requirements share the finite carrying capacity");
				assertEquals("INVALID_GOAL_PREDICATE", compoundRejected.payload().get("reasonCode").getAsString(),
						"compound translated capacity overflow reports a correctable predicate error");
				assertTrue(manager.goalDraft(requestId).orElseThrow().proposedPredicate().isEmpty(),
						"an impossible compound inventory predicate is never staged");

				JsonObject proposal = goalSpecProposal(requestId, "minecraft:iron_pickaxe");
				writeEnvelope(socket, codec, new BridgeEnvelope(2, hello.serverInstanceId(), idle.agentId().toString(),
						"goal_spec_proposal", "proposal-1", proposal));
				BridgeEnvelope accepted = pollBridgeResponseOfType(
						bridge, socket, reader, codec, "goal_spec_result", null);
				assertEquals("goal_spec_result", accepted.type(), "valid proposal receives an explicit acknowledgement");
				assertEquals("accepted", accepted.payload().get("status").getAsString(), "valid proposal is staged");
				assertEquals(new GoalPredicate.InventoryContains("minecraft:iron_pickaxe", 1),
						manager.goalDraft(requestId).orElseThrow().proposedPredicate().orElseThrow(),
						"proposal atomically updates only the matching draft");
				assertEquals(AgentLifecycleState.IDLE, manager.registry().require(idle.agentId()).state(),
						"proposal cannot start or replace the agent goal");

				writeEnvelope(socket, codec, new BridgeEnvelope(2, hello.serverInstanceId(), idle.agentId().toString(),
						"goal_spec_proposal", "proposal-2", proposal));
				assertEquals("accepted", pollBridgeResponseOfType(
						bridge, socket, reader, codec, "goal_spec_result", null).payload().get("status").getAsString(),
						"identical proposal replay is idempotent");

				writeEnvelope(socket, codec, new BridgeEnvelope(2, hello.serverInstanceId(), idle.agentId().toString(),
						"goal_spec_proposal", "proposal-3", goalSpecProposal(requestId, "minecraft:diamond_pickaxe")));
				BridgeEnvelope rejected = pollBridgeResponseOfType(
						bridge, socket, reader, codec, "goal_spec_result", null);
				assertEquals("rejected", rejected.payload().get("status").getAsString(), "changed proposal replay is rejected");
				assertEquals("GOAL_DRAFT_PROPOSAL_CONFLICT", rejected.payload().get("reasonCode").getAsString(),
						"changed proposal replay reports the stable conflict code");

				UUID nonTranslationId = UUID.fromString("00000000-0000-0000-0000-000000000303");
				manager.stageGoalDraft(new PendingGoalDraft(
						nonTranslationId, idle.agentId(), UUID.fromString("00000000-0000-0000-0000-000000000304"),
						"Get an iron pickaxe", List.of("minecraft:iron_pickaxe"), Optional.empty(),
						DraftIntent.START, 1_002L, idle.goalRevision(), Optional.empty()
				));
				writeEnvelope(socket, codec, new BridgeEnvelope(2, hello.serverInstanceId(), idle.agentId().toString(),
						"goal_spec_proposal", "proposal-wrong-intent", goalSpecProposal(nonTranslationId, "minecraft:iron_pickaxe")));
				BridgeEnvelope intentRejected = pollBridgeResponseOfType(
						bridge, socket, reader, codec, "goal_spec_result", null);
				assertEquals("GOAL_DRAFT_INTENT_MISMATCH", intentRejected.payload().get("reasonCode").getAsString(),
						"coordinator proposals cannot populate non-translation drafts");

				UUID countedKillId = UUID.fromString("00000000-0000-0000-0000-000000000305");
				UUID countedKillRequester = UUID.fromString("00000000-0000-0000-0000-000000000306");
				var countedKillConstraint = new GoalCompiler().translationConstraintFor(
						"Kill 3 good zombies", net.minecraft.core.RegistryAccess.EMPTY);
				manager.stageGoalDraft(new PendingGoalDraft(
						countedKillId, idle.agentId(), countedKillRequester, "Kill 3 good zombies",
						dev.agaminggod.mineagen.agent.goal.GoalPredicate.DEFAULT_DIMENSION,
						List.of("minecraft:zombie"), countedKillConstraint, Optional.empty(),
						DraftIntent.CONFIRM_TRANSLATION, 1_003L, idle.goalRevision(), Optional.empty()
				));
				writeEnvelope(socket, codec, new BridgeEnvelope(2, hello.serverInstanceId(), idle.agentId().toString(),
						"goal_spec_proposal", "proposal-kill-operator-bypass",
						goalSpecProposal(countedKillId, new GoalPredicate.OperatorConfirmed())));
				BridgeEnvelope operatorBypass = pollBridgeResponseOfType(
						bridge, socket, reader, codec, "goal_spec_result", null);
				assertEquals("GOAL_TRANSLATION_CONSTRAINT_MISMATCH",
						operatorBypass.payload().get("reasonCode").getAsString(),
						"operator confirmation cannot bypass a server-authored kill count");
				writeEnvelope(socket, codec, new BridgeEnvelope(2, hello.serverInstanceId(), idle.agentId().toString(),
						"goal_spec_proposal", "proposal-kill-undercount",
						goalSpecProposal(countedKillId,
								new GoalPredicate.EntityKilledByAgent("minecraft:zombie", true))));
				BridgeEnvelope undercounted = pollBridgeResponseOfType(
						bridge, socket, reader, codec, "goal_spec_result", null);
				assertEquals("GOAL_TRANSLATION_CONSTRAINT_MISMATCH",
						undercounted.payload().get("reasonCode").getAsString(),
						"one translated kill cannot satisfy a server-authored count of three");

				UUID confirmationBypassId = UUID.fromString("00000000-0000-0000-0000-000000000307");
				manager.stageGoalDraft(new PendingGoalDraft(
						confirmationBypassId, idle.agentId(), countedKillRequester, "Kill 3 good zombies",
						dev.agaminggod.mineagen.agent.goal.GoalPredicate.DEFAULT_DIMENSION,
						List.of("minecraft:zombie"), countedKillConstraint,
						Optional.of(new GoalPredicate.OperatorConfirmed()), DraftIntent.CONFIRM_TRANSLATION,
						1_004L, idle.goalRevision(), Optional.empty()
				));
				assertThrowsDomain(
						() -> manager.resolveGoalDraft(
								confirmationBypassId, countedKillRequester, true, GoalDraftChoice.CONFIRM),
						"GOAL_TRANSLATION_CONSTRAINT_MISMATCH");

				UUID countedItemId = UUID.fromString("00000000-0000-0000-0000-000000000308");
				UUID countedItemRequester = UUID.fromString("00000000-0000-0000-0000-000000000309");
				var countedItemConstraint = new GoalCompiler().translationConstraintFor(
						"Get 3 good iron pickaxes", net.minecraft.core.RegistryAccess.EMPTY);
				manager.stageGoalDraft(new PendingGoalDraft(
						countedItemId, idle.agentId(), countedItemRequester, "Get 3 good iron pickaxes",
						dev.agaminggod.mineagen.agent.goal.GoalPredicate.DEFAULT_DIMENSION,
						List.of("minecraft:iron_pickaxe"), countedItemConstraint, Optional.empty(),
						DraftIntent.CONFIRM_TRANSLATION, 1_005L, idle.goalRevision(), Optional.empty()
				));
				writeEnvelope(socket, codec, new BridgeEnvelope(2, hello.serverInstanceId(), idle.agentId().toString(),
						"goal_spec_proposal", "proposal-item-undercount",
						goalSpecProposal(countedItemId,
								new GoalPredicate.InventoryContains("minecraft:iron_pickaxe", 1))));
				BridgeEnvelope itemUndercount = pollBridgeResponseOfType(
						bridge, socket, reader, codec, "goal_spec_result", null);
				assertEquals("GOAL_TRANSLATION_CONSTRAINT_MISMATCH",
						itemUndercount.payload().get("reasonCode").getAsString(),
						"one translated item cannot satisfy a server-authored count of three");
				writeEnvelope(socket, codec, new BridgeEnvelope(2, hello.serverInstanceId(), idle.agentId().toString(),
						"goal_spec_proposal", "proposal-item-operator-bypass",
						goalSpecProposal(countedItemId, new GoalPredicate.OperatorConfirmed())));
				BridgeEnvelope itemOperatorBypass = pollBridgeResponseOfType(
						bridge, socket, reader, codec, "goal_spec_result", null);
				assertEquals("GOAL_TRANSLATION_CONSTRAINT_MISMATCH",
						itemOperatorBypass.payload().get("reasonCode").getAsString(),
						"operator confirmation cannot bypass a server-authored item count");
				writeEnvelope(socket, codec, new BridgeEnvelope(2, hello.serverInstanceId(), idle.agentId().toString(),
						"goal_spec_proposal", "proposal-item-anyof-bypass",
						goalSpecProposal(countedItemId, new GoalPredicate.AnyOf(List.of(
								new GoalPredicate.InventoryContains("minecraft:iron_pickaxe", 3),
								new GoalPredicate.OperatorConfirmed())))));
				BridgeEnvelope itemAnyOfBypass = pollBridgeResponseOfType(
						bridge, socket, reader, codec, "goal_spec_result", null);
				assertEquals("GOAL_TRANSLATION_CONSTRAINT_MISMATCH",
						itemAnyOfBypass.payload().get("reasonCode").getAsString(),
						"an operator-confirmed any-of branch cannot bypass a server-authored item count");
				writeEnvelope(socket, codec, new BridgeEnvelope(2, hello.serverInstanceId(), idle.agentId().toString(),
						"goal_spec_proposal", "proposal-item-valid",
						goalSpecProposal(countedItemId,
								new GoalPredicate.InventoryContains("minecraft:iron_pickaxe", 3))));
				assertEquals("accepted", pollBridgeResponseOfType(
						bridge, socket, reader, codec, "goal_spec_result", null)
						.payload().get("status").getAsString(),
						"the bridge accepts a translated item predicate that preserves the requested count");

				UUID legacyItemBypassId = UUID.fromString("00000000-0000-0000-0000-000000000310");
				manager.stageGoalDraft(new PendingGoalDraft(
						legacyItemBypassId, idle.agentId(), countedItemRequester, "Get 3 good iron pickaxes",
						dev.agaminggod.mineagen.agent.goal.GoalPredicate.DEFAULT_DIMENSION,
						List.of("minecraft:iron_pickaxe"), dev.agaminggod.mineagen.server.goal.GoalTranslationConstraint.none(),
						Optional.of(new GoalPredicate.InventoryContains("minecraft:iron_pickaxe", 1)),
						DraftIntent.CONFIRM_TRANSLATION, 1_006L, idle.goalRevision(), Optional.empty()
				));
				assertThrowsDomain(
						() -> manager.resolveGoalDraft(
								legacyItemBypassId, countedItemRequester, true, GoalDraftChoice.CONFIRM),
						"GOAL_TRANSLATION_CONSTRAINT_MISMATCH");

				String reportedRequest = "Go beat the game and kill the Ender Dragon";
				GoalPredicate dragonKill = new GoalPredicate.EntityKilledByAgent("minecraft:ender_dragon", true);
				GoalPredicate redundantDragonConfirmation = new GoalPredicate.AllOf(List.of(
						new GoalPredicate.OperatorConfirmed(), dragonKill));
				var dragonConstraint = new GoalCompiler().translationConstraintFor(
						reportedRequest, net.minecraft.core.RegistryAccess.EMPTY);
				UUID invalidManagerId = UUID.fromString("00000000-0000-0000-0000-000000000311");
				manager.stageGoalDraft(managerTranslationDraft(
						invalidManagerId, idle.agentId(),
						UUID.fromString("00000000-0000-0000-0000-000000000312"),
						reportedRequest, dragonConstraint, DraftIntent.TRANSLATE_START,
						manager.registry().require(idle.agentId()), 1_007L));
				writeEnvelope(socket, codec, new BridgeEnvelope(2, hello.serverInstanceId(), idle.agentId().toString(),
						"goal_spec_proposal", "proposal-manager-bypass",
						goalSpecProposal(invalidManagerId, new GoalPredicate.OperatorConfirmed())));
				BridgeEnvelope managerBypass = pollBridgeResponseOfType(
						bridge, socket, reader, codec, "goal_spec_result", null);
				assertEquals("GOAL_TRANSLATION_CONSTRAINT_MISMATCH",
						managerBypass.payload().get("reasonCode").getAsString(),
						"a Manager request cannot auto-activate an operator-confirmed placeholder");
				assertEquals(AgentLifecycleState.IDLE, manager.registry().require(idle.agentId()).state(),
						"an invalid Manager translation activates nothing");

				UUID offlineDraftId = UUID.randomUUID();
				PendingGoalDraft offlineDraft = managerTranslationDraft(offlineDraftId, idle.agentId(), UUID.randomUUID(),
						reportedRequest, dragonConstraint, DraftIntent.TRANSLATE_START,
						manager.registry().require(idle.agentId()), 1_008L).withProposedPredicate(dragonKill);
				manager.stageGoalDraft(offlineDraft);
				assertThrowsDomain(() -> manager.activateTranslatedManagerDraft(offlineDraft), "GOAL_DRAFT_FORBIDDEN");
				assertEquals(AgentLifecycleState.IDLE, manager.registry().require(idle.agentId()).state(),
						"a retained player draft cannot activate without current online operator authority");

				UUID managerStartId = UUID.fromString("00000000-0000-0000-0000-000000000313");
				manager.stageGoalDraft(managerTranslationDraft(
						managerStartId, idle.agentId(),
						PendingGoalDraft.SYSTEM_REQUESTER_ID,
						reportedRequest, dragonConstraint, DraftIntent.TRANSLATE_START,
						manager.registry().require(idle.agentId()), 1_008L));
				writeEnvelope(socket, codec, new BridgeEnvelope(2, hello.serverInstanceId(), idle.agentId().toString(),
						"goal_spec_proposal", "proposal-manager-start",
						goalSpecProposal(managerStartId, redundantDragonConfirmation)));
				BridgeEnvelope managerStarted = pollBridgeResponseOfType(
						bridge, socket, reader, codec, "goal_spec_result", null);
				assertEquals("accepted", managerStarted.payload().get("status").getAsString(),
						"a verified Manager translation is accepted");
				assertEquals("PROPOSAL_ACTIVATED", managerStarted.payload().get("reasonCode").getAsString(),
						"a verified Manager start activates without a second confirmation");
				AgentRecord started = manager.registry().require(idle.agentId());
				assertEquals(AgentLifecycleState.STARTING, started.state(),
						"the verified Manager proposal starts the agent");
				assertEquals(dragonKill, started.currentGoal().orElseThrow().spec().completion(),
						"the bridge removes redundant manual confirmation from the objective terminal result");
				assertTrue(started.currentGoal().orElseThrow().steeringInstructions().isEmpty(),
						"translated advice never becomes steering");
				assertEquals(started.currentGoal().orElseThrow().spec().originalRequest(), started.currentGoal().orElseThrow().plannerPrompt(),
						"the immutable request reaches both providers without the translator route");
				assertTrue(manager.goalDraft(managerStartId).isEmpty(),
						"activation consumes the durable Manager draft");

				writeEnvelope(socket, codec, new BridgeEnvelope(2, hello.serverInstanceId(), idle.agentId().toString(),
						"goal_spec_proposal", "proposal-manager-start-replay",
						goalSpecProposal(managerStartId, redundantDragonConfirmation)));
				BridgeEnvelope startReplay = pollBridgeResponseOfType(
						bridge, socket, reader, codec, "goal_spec_result", null);
				assertEquals("PROPOSAL_ALREADY_ACTIVATED", startReplay.payload().get("reasonCode").getAsString(),
						"an identical Manager start replay is acknowledged idempotently");
				assertEquals(started.goalRevision(), manager.registry().require(idle.agentId()).goalRevision(),
						"an identical start replay cannot activate a second goal revision");
				writeEnvelope(socket, codec, new BridgeEnvelope(2, hello.serverInstanceId(), idle.agentId().toString(),
						"goal_spec_proposal", "proposal-manager-start-conflict", goalSpecProposal(
								managerStartId, new GoalPredicate.EntityKilledByAgent("minecraft:zombie", true))));
				BridgeEnvelope startConflict = pollBridgeResponseOfType(
						bridge, socket, reader, codec, "goal_spec_result", null);
				assertEquals("GOAL_DRAFT_PROPOSAL_CONFLICT",
						startConflict.payload().get("reasonCode").getAsString(),
						"a changed replay cannot replace an already activated Manager proposal");
				assertEquals(started.goalRevision(), manager.registry().require(idle.agentId()).goalRevision(),
						"a changed replay cannot activate a second goal revision");

				UUID managerQueueId = UUID.fromString("00000000-0000-0000-0000-000000000315");
				manager.stageGoalDraft(managerTranslationDraft(
						managerQueueId, idle.agentId(),
						PendingGoalDraft.SYSTEM_REQUESTER_ID,
						reportedRequest, dragonConstraint, DraftIntent.TRANSLATE_QUEUE,
						manager.registry().require(idle.agentId()), 1_009L));
				writeEnvelope(socket, codec, new BridgeEnvelope(2, hello.serverInstanceId(), idle.agentId().toString(),
						"goal_spec_proposal", "proposal-manager-queue", goalSpecProposal(managerQueueId, dragonKill)));
				BridgeEnvelope managerQueued = pollBridgeResponseOfType(
						bridge, socket, reader, codec, "goal_spec_result", null);
				assertEquals("PROPOSAL_ACTIVATED", managerQueued.payload().get("reasonCode").getAsString(),
						"a verified Manager queue proposal is applied automatically");
				assertEquals(1, manager.registry().require(idle.agentId()).queuedGoals().size(),
						"the verified queue proposal appends one goal");
				writeEnvelope(socket, codec, new BridgeEnvelope(2, hello.serverInstanceId(), idle.agentId().toString(),
						"goal_spec_proposal", "proposal-manager-queue-replay", goalSpecProposal(managerQueueId, dragonKill)));
				BridgeEnvelope queueReplay = pollBridgeResponseOfType(
						bridge, socket, reader, codec, "goal_spec_result", null);
				assertEquals("PROPOSAL_ALREADY_ACTIVATED", queueReplay.payload().get("reasonCode").getAsString(),
						"an identical queue replay is acknowledged idempotently");
				assertEquals(1, manager.registry().require(idle.agentId()).queuedGoals().size(),
						"an identical queue replay cannot append the goal twice");

				UUID staleManagerId = UUID.fromString("00000000-0000-0000-0000-000000000317");
				manager.stageGoalDraft(managerTranslationDraft(
						staleManagerId, idle.agentId(),
						PendingGoalDraft.SYSTEM_REQUESTER_ID,
						reportedRequest, dragonConstraint, DraftIntent.TRANSLATE_QUEUE,
						manager.registry().require(idle.agentId()), 1_010L));
				manager.registry().stop(idle.agentId(), 1_011L);
				writeEnvelope(socket, codec, new BridgeEnvelope(2, hello.serverInstanceId(), idle.agentId().toString(),
						"goal_spec_proposal", "proposal-manager-stale", goalSpecProposal(staleManagerId, dragonKill)));
				BridgeEnvelope staleManager = pollBridgeResponseOfType(
						bridge, socket, reader, codec, "goal_spec_result", null);
				assertEquals("STALE_GOAL_DRAFT", staleManager.payload().get("reasonCode").getAsString(),
						"a proposal fenced to an old Manager goal revision is rejected");
				assertEquals(1, manager.registry().require(idle.agentId()).queuedGoals().size(),
						"a stale Manager proposal activates nothing");
			}
		} catch (Exception exception) {
			throw new AssertionError("goal specification proposal lifecycle failed", exception);
		} finally {
			if (bridge != null) bridge.close();
			if (secretFile != null) try { Files.deleteIfExists(secretFile); } catch (java.io.IOException exception) {
				throw new AssertionError("could not remove goal spec bridge secret", exception);
			}
		}
	}

	private static PendingGoalDraft managerTranslationDraft(
			UUID requestId,
			dev.agaminggod.mineagen.agent.AgentId agentId,
			UUID requesterId,
			String request,
			dev.agaminggod.mineagen.server.goal.GoalTranslationConstraint constraint,
			DraftIntent intent,
			AgentRecord record,
			long createdAtTick
	) {
		return new PendingGoalDraft(
				requestId, agentId, requesterId, request,
				dev.agaminggod.mineagen.agent.goal.GoalPredicate.DEFAULT_DIMENSION,
				List.of("minecraft:ender_dragon"), constraint, Optional.empty(), intent,
				createdAtTick, record.goalRevision(), PendingGoalDraft.expectedGoalIdFor(record)
		);
	}

	private static JsonObject goalSpecProposal(UUID requestId, String itemId) {
		return goalSpecProposal(requestId, new GoalPredicate.InventoryContains(itemId, 1));
	}

	private static JsonObject goalSpecProposal(UUID requestId, GoalPredicate predicate) {
		JsonObject payload = new JsonObject();
		payload.addProperty("requestId", requestId.toString());
		payload.addProperty("summary", "Obtain the selected pickaxe.");
		payload.add("predicate", new GoalSpecWireCodec().encodePredicate(predicate));
		return payload;
	}

	private static void verifyStaleGoalDraftIsPrunedBeforeHandshake() {
		MultiplexedServerBridge bridge = null;
		Path secretFile = null;
		try {
			String secret = "0123456789abcdef0123456789abcdef";
			secretFile = Files.createTempFile("mineagen-stale-goal-draft-secret-", ".txt");
			Files.writeString(secretFile, secret);
			AgentManager manager = uninitializedManager();
			AgentRecord idle = manager.registry().create("gpt-5.6-sol", "high", Optional.of("StaleDraft"), 1_000L);
			UUID draftId = UUID.fromString("00000000-0000-0000-0000-000000000311");
			manager.stageGoalDraft(new PendingGoalDraft(
					draftId, idle.agentId(), UUID.fromString("00000000-0000-0000-0000-000000000312"),
					"Obtain an iron pickaxe", List.of("minecraft:iron_pickaxe"), Optional.empty(),
					DraftIntent.CONFIRM_TRANSLATION, 1_001L, idle.goalRevision(), Optional.empty()
			));
			manager.registry().start(idle.agentId(), "a replacement goal", 1_002L);
			AgentRecord wordless = manager.registry().create("gpt-5.6-sol", "high", Optional.of("Wordless"), 1_003L);
			UUID wordlessId = UUID.fromString("00000000-0000-0000-0000-000000000313");
			manager.stageGoalDraft(new PendingGoalDraft(
					wordlessId, wordless.agentId(), UUID.fromString("00000000-0000-0000-0000-000000000312"),
					"\u00a0", List.of(), Optional.empty(),
					DraftIntent.CONFIRM_TRANSLATION, 1_004L, wordless.goalRevision(), Optional.empty()
			));
			bridge = new MultiplexedServerBridge(manager, 0, secretFile);
			bridge.start();
			BridgeEnvelopeCodec codec = new BridgeEnvelopeCodec();
			try (Socket socket = new Socket(MultiplexedServerBridge.LOOPBACK_HOST, bridge.boundPortForVerification());
				 BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
				socket.setSoTimeout(2_000);
				authenticate(socket, reader, codec, secret, "hello-stale-goal-draft");
				Thread.sleep(50L);
				assertTrue(!reader.ready(), "stale goal draft is not replayed during authentication");
			}
			bridge.tick();
			assertTrue(manager.goalDraft(draftId).isEmpty(), "stale goal draft cleanup runs on the server tick");
			assertTrue(manager.goalDraft(wordlessId).isEmpty(), "a saved goal without words is neither sent nor kept");
		} catch (Exception exception) {
			throw new AssertionError("stale goal draft handshake verification failed", exception);
		} finally {
			if (bridge != null) bridge.close();
			if (secretFile != null) try { Files.deleteIfExists(secretFile); } catch (java.io.IOException exception) {
				throw new AssertionError("could not remove stale goal draft secret", exception);
			}
		}
	}

	private static void verifyGoalDraftCreatedDuringHandshakeIsReplayed() {
		MultiplexedServerBridge bridge = null;
		Path secretFile = null;
		CountDownLatch releaseSnapshot = new CountDownLatch(1);
		try {
			String secret = "0123456789abcdef0123456789abcdef";
			secretFile = Files.createTempFile("mineagen-goal-draft-handshake-", ".txt");
			Files.writeString(secretFile, secret);
			AgentManager manager = uninitializedManager();
			AgentRecord idle = manager.registry().create("gpt-5.6-sol", "high", Optional.of("DraftRace"), 1_100L);
			bridge = new MultiplexedServerBridge(manager, 0, secretFile);
			CountDownLatch snapshotCaptured = new CountDownLatch(1);
			bridge.setHandshakeSnapshotHookForVerification(() -> {
				snapshotCaptured.countDown();
				awaitLatch(releaseSnapshot, "goal draft handshake snapshot released");
			});
			bridge.start();
			BridgeEnvelopeCodec codec = new BridgeEnvelopeCodec();
			try (Socket socket = new Socket(MultiplexedServerBridge.LOOPBACK_HOST, bridge.boundPortForVerification());
				 BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
				socket.setSoTimeout(2_000);
				String messageId = "hello-goal-draft-handshake";
				AuthenticationExchange exchange = beginAuthentication(socket, reader, codec, secret, messageId);
				writeAuthenticatedHello(socket, codec, secret, null, messageId, exchange);
				awaitLatch(snapshotCaptured, "handshake captures state before the goal draft is staged");
				PendingGoalDraft draft = new PendingGoalDraft(
						UUID.fromString("00000000-0000-0000-0000-000000000321"), idle.agentId(),
						UUID.fromString("00000000-0000-0000-0000-000000000322"),
						"Obtain an iron pickaxe", List.of("minecraft:iron_pickaxe"), Optional.empty(),
						DraftIntent.CONFIRM_TRANSLATION, 1_101L, idle.goalRevision(), Optional.empty()
				);
				manager.stageGoalDraft(draft);
				bridge.publishGoalSpecRequest(draft);
				releaseSnapshot.countDown();
				assertEquals("hello_ack", codec.decode(reader.readLine()).type(),
						"handshake retries after the staged goal draft invalidates its snapshot");
				BridgeEnvelope replay = codec.decode(reader.readLine());
				assertEquals("goal_spec_request", replay.type(),
						"goal draft staged during authentication is included by the retried handshake");
				assertEquals(draft.draftId().toString(), replay.payload().get("requestId").getAsString(),
						"retried handshake preserves the staged draft identity");
			}
		} catch (Exception exception) {
			throw new AssertionError("goal draft handshake race verification failed", exception);
		} finally {
			releaseSnapshot.countDown();
			if (bridge != null) bridge.close();
			deleteIfExists(secretFile);
		}
	}

	private static void verifyObsoletePlannerReadinessIsIgnored() {
		MultiplexedServerBridge bridge = null;
		Path secretFile = null;
		try {
			secretFile = Files.createTempFile("mineagen-obsolete-ready-secret-", ".txt");
			Files.writeString(secretFile, "0123456789abcdef0123456789abcdef");
			AgentManager manager = uninitializedManager();
			AgentRecord created = manager.registry().create("gpt-5.6-sol", "high", Optional.of("LateReady"), 1_700L);
			AgentRecord started = manager.registry().start(created.agentId(), "keep working", 1_701L).after();
			bridge = new MultiplexedServerBridge(manager, 0, secretFile);
			JsonObject stalePayload = new JsonObject();
			stalePayload.addProperty("goalRevision", started.goalRevision() - 1L);
			invokePlannerReady(bridge, new BridgeEnvelope(
					2, "coordinator", started.agentId().toString(), "agent_ready", "late-stale-ready", stalePayload
			));
			assertEquals(AgentLifecycleState.STARTING, manager.registry().require(started.agentId()).state(),
					"an obsolete readiness frame cannot mutate the current lifecycle");

			AgentRecord disconnected = manager.registry().disconnect(started.agentId(), 1_702L).after();
			JsonObject recoveredPayload = new JsonObject();
			recoveredPayload.addProperty("goalRevision", disconnected.goalRevision());
			recoveredPayload.addProperty("reconciled", true);
			BridgeEnvelope recoveredReady = new BridgeEnvelope(
					2, "coordinator", disconnected.agentId().toString(), "agent_ready", "ready-recovered", recoveredPayload
			);
			invokePlannerReady(bridge, recoveredReady);
			AgentRecord recovered = manager.registry().require(disconnected.agentId());
			assertEquals(disconnected.goalRevision(), recovered.goalRevision(),
					"coordinator readiness preserves the authoritative goal revision");
			assertEquals(disconnected.profile(), recovered.profile(),
					"coordinator readiness preserves the exact selected profile");
			assertEquals(1, bridge.observationPublicationForVerification().pendingCount(),
					"coordinator readiness requests one fresh Minecraft observation");
			invokePlannerReady(bridge, recoveredReady);
			assertEquals(1, bridge.observationPublicationForVerification().pendingCount(),
					"duplicate readiness coalesces to one fresh observation request");
			assertEquals(AgentLifecycleState.STARTING, manager.registry().require(disconnected.agentId()).state(),
					"duplicate recovery readiness leaves the same re-armed lifecycle state");
			List<AgentId> recoveryObservations = new ArrayList<>();
			bridge.observationPublicationForVerification().drain(recoveryObservations::add);
			assertEquals(List.of(disconnected.agentId()), recoveryObservations,
					"the first recovery readiness drains one observation request");
			assertEquals(0, bridge.observationPublicationForVerification().pendingCount(),
					"the first recovery observation is fully drained");
			JsonObject planningPayload = new JsonObject();
			planningPayload.addProperty("goalRevision", disconnected.goalRevision());
			invokePlannerReady(bridge, new BridgeEnvelope(
					2, "coordinator", disconnected.agentId().toString(), "planning_state", "planning-recovered", planningPayload
			));
			assertEquals(AgentLifecycleState.PLANNING, manager.registry().require(disconnected.agentId()).state(),
					"the first recovery observation progresses into planning");
			invokePlannerReady(bridge, recoveredReady);
			assertEquals(0, bridge.observationPublicationForVerification().pendingCount(),
					"late duplicate readiness cannot queue a second recovery observation");
			assertEquals(AgentLifecycleState.PLANNING, manager.registry().require(disconnected.agentId()).state(),
					"late duplicate readiness cannot restart the progressed recovery lifecycle");

			manager.registry().remove(started.agentId());
			JsonObject removedPayload = new JsonObject();
			removedPayload.addProperty("goalRevision", started.goalRevision());
			invokePlannerReady(bridge, new BridgeEnvelope(
					2, "coordinator", started.agentId().toString(), "agent_ready", "late-removed-ready", removedPayload
			));
			assertEquals(0, manager.registry().records().size(),
					"readiness for a removed agent is an idempotent no-op");
		} catch (java.io.IOException exception) {
			throw new AssertionError("could not prepare obsolete readiness verification", exception);
		} finally {
			if (bridge != null) bridge.close();
			if (secretFile != null) {
				try {
					Files.deleteIfExists(secretFile);
				} catch (java.io.IOException exception) {
					throw new AssertionError("could not remove obsolete readiness secret", exception);
				}
			}
		}
	}

	/** coordinator/test/protocol-v2.test.mjs checks the Node sanitiser against the same vectors. */
	private static void verifyPlanningStateStepStatus() {
		String[][] vectors = {
				{"Mining iron: need 3", "Mining iron: need 3"},
				{"  a\n\tb\r\n  c  ", "a b c"},
				{"\u00a7cRed\u00a7r text", "cRedr text"},
				{"x\u2028y\u0085z\u007f", "x y z"},
				{"a\u2029b\u2029", "a b"},
				{"\u00a7\n ", ""},
				{"a".repeat(100), "a".repeat(80)},
				{"a".repeat(79) + "\uD83D\uDE00b", "a".repeat(79)},
				{"a".repeat(78) + "\uD83D\uDE00b", "a".repeat(78) + "\uD83D\uDE00"},
				{"a".repeat(79) + " bbbbb", "a".repeat(79)},
		};
		for (String[] vector : vectors) {
			assertEquals(vector[1], MultiplexedServerBridge.sanitizeStepStatus(vector[0]), "step status sanitiser for <" + vector[0] + ">");
		}
		assertEquals("", MultiplexedServerBridge.sanitizeStepStatus(null), "a null step status is empty");
		assertEquals(80, MultiplexedServerBridge.STEP_STATUS_MAX_LENGTH, "step status bound matches the coordinator");
		assertEquals("stepStatus", MultiplexedServerBridge.STEP_STATUS_FIELD, "step status field matches the coordinator");

		MultiplexedServerBridge bridge = null;
		Path secretFile = null;
		try {
			secretFile = Files.createTempFile("mineagen-step-status-secret-", ".txt");
			Files.writeString(secretFile, "0123456789abcdef0123456789abcdef");
			AgentManager manager = uninitializedManager();
			AgentRecord created = manager.registry().create("gpt-5.6-sol", "high", Optional.of("StepStatus"), 1_800L);
			AgentRecord started = manager.registry().start(created.agentId(), "keep working", 1_801L).after();
			bridge = new MultiplexedServerBridge(manager, 0, secretFile);
			assertTrue(bridge.stepStatus(started.agentId()) == null, "no step status before the coordinator sends one");

			JsonObject withStatus = new JsonObject();
			withStatus.addProperty("goalRevision", started.goalRevision());
			withStatus.addProperty("state", "PLANNING");
			withStatus.addProperty("stepStatus", "Doing: mine \u00a7citer\non");
			invokePlannerReady(bridge, new BridgeEnvelope(2, "coordinator", started.agentId().toString(), "planning_state", "step-status-1", withStatus));
			assertEquals("Doing: mine citer on", bridge.stepStatus(started.agentId()), "planning_state stores the sanitised step status");
			assertEquals(AgentLifecycleState.STARTING, started.state(), "the agent starts in STARTING");
			assertEquals(AgentLifecycleState.STARTING, manager.registry().require(started.agentId()).state(),
					"a step-status update is display only and leaves a STARTING agent STARTING");

			JsonObject withoutStatus = new JsonObject();
			withoutStatus.addProperty("goalRevision", started.goalRevision());
			withoutStatus.addProperty("state", "PLANNING");
			invokePlannerReady(bridge, new BridgeEnvelope(2, "coordinator", started.agentId().toString(), "planning_state", "step-status-2", withoutStatus));
			assertEquals("Doing: mine citer on", bridge.stepStatus(started.agentId()), "a planning_state without the field keeps the status");
			assertEquals(AgentLifecycleState.PLANNING, manager.registry().require(started.agentId()).state(),
					"the coordinator's own planning_state still moves a STARTING agent to PLANNING");

			JsonObject wrongType = withoutStatus.deepCopy();
			wrongType.addProperty("stepStatus", 42);
			invokePlannerReady(bridge, new BridgeEnvelope(2, "coordinator", started.agentId().toString(), "planning_state", "step-status-3", wrongType));
			assertEquals("Doing: mine citer on", bridge.stepStatus(started.agentId()), "a non-string step status is ignored, not fatal");

			JsonObject readyWithStatus = new JsonObject();
			readyWithStatus.addProperty("goalRevision", started.goalRevision());
			readyWithStatus.addProperty("stepStatus", "ignored on agent_ready");
			invokePlannerReady(bridge, new BridgeEnvelope(2, "coordinator", started.agentId().toString(), "agent_ready", "step-status-4", readyWithStatus));
			assertEquals("Doing: mine citer on", bridge.stepStatus(started.agentId()), "agent_ready never sets the step status");

			JsonObject cleared = withoutStatus.deepCopy();
			cleared.addProperty("stepStatus", "");
			invokePlannerReady(bridge, new BridgeEnvelope(2, "coordinator", started.agentId().toString(), "planning_state", "step-status-5", cleared));
			assertTrue(bridge.stepStatus(started.agentId()) == null, "an empty step status clears it");

			JsonObject again = withoutStatus.deepCopy();
			again.addProperty("stepStatus", "Doing: smelt iron");
			invokePlannerReady(bridge, new BridgeEnvelope(2, "coordinator", started.agentId().toString(), "planning_state", "step-status-6", again));
			assertEquals("Doing: smelt iron", bridge.stepStatus(started.agentId()), "a new step status is stored after a clear");

			// planning_state.waiting: the confirmation wait rides with the step line and is display only.
			assertEquals("", bridge.waiting(started.agentId()), "not waiting until the coordinator says so");
			JsonObject waiting = withoutStatus.deepCopy();
			waiting.addProperty("stepStatus", "");
			waiting.addProperty(MultiplexedServerBridge.WAITING_FIELD, MultiplexedServerBridge.WAITING_OPERATOR_CONFIRMATION);
			invokePlannerReady(bridge, new BridgeEnvelope(2, "coordinator", started.agentId().toString(), "planning_state", "step-wait-1", waiting));
			assertEquals("operator_confirmation", bridge.waiting(started.agentId()), "planning_state stores the wait");
			assertTrue(bridge.stepStatus(started.agentId()) == null, "an empty line with a wait shows no step line");
			JsonObject lineOnly = withoutStatus.deepCopy();
			lineOnly.addProperty("stepStatus", "Doing: guard the base");
			invokePlannerReady(bridge, new BridgeEnvelope(2, "coordinator", started.agentId().toString(), "planning_state", "step-wait-2", lineOnly));
			assertEquals("operator_confirmation", bridge.waiting(started.agentId()), "a send without the field keeps the wait");
			assertEquals("Doing: guard the base", bridge.stepStatus(started.agentId()), "the line updates while waiting");
			JsonObject unknown = lineOnly.deepCopy();
			unknown.addProperty(MultiplexedServerBridge.WAITING_FIELD, "something_else");
			invokePlannerReady(bridge, new BridgeEnvelope(2, "coordinator", started.agentId().toString(), "planning_state", "step-wait-3", unknown));
			assertEquals("", bridge.waiting(started.agentId()), "an unknown wait reads as not waiting");
			invokePlannerReady(bridge, new BridgeEnvelope(2, "coordinator", started.agentId().toString(), "planning_state", "step-wait-4", waiting));
			JsonObject clearWait = lineOnly.deepCopy();
			clearWait.addProperty(MultiplexedServerBridge.WAITING_FIELD, "");
			invokePlannerReady(bridge, new BridgeEnvelope(2, "coordinator", started.agentId().toString(), "planning_state", "step-wait-5", clearWait));
			assertEquals("", bridge.waiting(started.agentId()), "an empty wait clears it");
			assertEquals("Doing: guard the base", bridge.stepStatus(started.agentId()), "clearing the wait keeps the line");
			invokePlannerReady(bridge, new BridgeEnvelope(2, "coordinator", started.agentId().toString(), "planning_state", "step-wait-6", waiting));
			assertEquals("operator_confirmation", bridge.waiting(started.agentId()), "the wait is set again before the revision moves");
			AgentRecord paused = manager.registry().stop(started.agentId(), 1_802L).after();
			assertTrue(paused.goalRevision() != started.goalRevision(), "stopping the agent moves its goal revision");
			assertTrue(bridge.stepStatus(started.agentId()) == null, "a goal revision change drops the previous step status");
			assertEquals("", bridge.waiting(started.agentId()), "a goal revision change drops the previous wait");

			JsonObject pausedStatus = new JsonObject();
			pausedStatus.addProperty("goalRevision", paused.goalRevision());
			pausedStatus.addProperty("state", "PLANNING");
			pausedStatus.addProperty("stepStatus", "Doing: wait");
			invokePlannerReady(bridge, new BridgeEnvelope(2, "coordinator", started.agentId().toString(), "planning_state", "step-status-7", pausedStatus));
			assertEquals("Doing: wait", bridge.stepStatus(started.agentId()), "a step status for the current revision is stored");
			manager.registry().remove(started.agentId());
			assertTrue(bridge.stepStatus(started.agentId()) == null, "removing the agent drops its step status");
		} catch (java.io.IOException exception) {
			throw new AssertionError("could not prepare step status verification", exception);
		} finally {
			if (bridge != null) bridge.close();
			if (secretFile != null) {
				try {
					Files.deleteIfExists(secretFile);
				} catch (java.io.IOException exception) {
					throw new AssertionError("could not remove step status secret", exception);
				}
			}
		}
	}

	private static void verifyHandshakeWaitsForPendingMarker() {
		MultiplexedServerBridge bridge = null;
		Path secretFile = null;
		Thread creator = null;
		CountDownLatch releaseCreation = new CountDownLatch(1);
		AtomicReference<AgentRecord> created = new AtomicReference<>();
		try {
			String secret = "0123456789abcdef0123456789abcdef";
			secretFile = Files.createTempFile("mineagen-atomic-pending-secret-", ".txt");
			Files.writeString(secretFile, secret);
			AgentManager manager = uninitializedManager();
			Set<AgentId> pending = pendingRegistrations(manager);
			bridge = new MultiplexedServerBridge(manager, 0, secretFile);
			manager.setRuntimeHooks(bridge);
			bridge.start();
			MultiplexedServerBridge activeBridge = bridge;
			BridgeEnvelopeCodec codec = new BridgeEnvelopeCodec();
			try (Socket socket = new Socket(MultiplexedServerBridge.LOOPBACK_HOST, bridge.boundPortForVerification());
				 BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
				socket.setSoTimeout(2_000);
				String messageId = "hello-during-pending-marker";
				AuthenticationExchange exchange = beginAuthentication(socket, reader, codec, secret, messageId);
				CountDownLatch recordVisible = new CountDownLatch(1);
				creator = Thread.ofPlatform().start(() -> activeBridge.withinPublicationBoundary(() -> {
					AgentRecord record = manager.registry().create(
							"gpt-5.6-sol", "high", Optional.of("AtomicSpawn"), 1_250L
					);
					created.set(record);
					recordVisible.countDown();
					awaitLatch(releaseCreation, "pending marker release");
					pending.add(record.agentId());
					return null;
				}));
				awaitLatch(recordVisible, "logical record creation");
				writeAuthenticatedHello(socket, codec, secret, null, messageId, exchange);
				Thread.sleep(50L);
				assertTrue(!activeBridge.authenticated(),
						"handshake cannot authenticate before the pending marker is installed");
				releaseCreation.countDown();
				BridgeEnvelope acknowledgement = codec.decode(reader.readLine());
				assertEquals(0, acknowledgement.payload().getAsJsonArray("registry").size(),
						"handshake excludes the atomically marked pending spawn");
			}
			creator.join(2_000L);
			assertTrue(!creator.isAlive(), "pending creation boundary finishes after the handshake snapshot is released");
			assertTrue(pending.contains(created.get().agentId()), "pending marker survives the serialized creation boundary");
		} catch (Exception exception) {
			throw new AssertionError("atomic pending creation verification failed", exception);
		} finally {
			releaseCreation.countDown();
			if (creator != null) {
				try {
					creator.join(2_000L);
				} catch (InterruptedException exception) {
					Thread.currentThread().interrupt();
				}
			}
			if (bridge != null) bridge.close();
			if (secretFile != null) {
				try {
					Files.deleteIfExists(secretFile);
				} catch (java.io.IOException exception) {
					throw new AssertionError("could not remove atomic-pending secret", exception);
				}
			}
		}
	}

	/**
	 * A single-player pause stops server ticks, so a server not ticking for HEARTBEAT_DIRECT_AFTER_MS (or paused) answers
	 * heartbeats from the reader thread; tick age and pause state go only to a coordinator that announced tickClock.
	 */
	private static void verifyHeartbeatAnsweredWithoutTicks() {
		for (boolean tickClock : List.of(false, true)) {
			MultiplexedServerBridge bridge = null;
			Path secretFile = null;
			try {
				String secret = "0123456789abcdef0123456789abcdef";
				secretFile = Files.createTempFile("mineagen-heartbeat-secret-", ".txt");
				Files.writeString(secretFile, secret);
				AgentManager manager = uninitializedManager();
				bridge = new MultiplexedServerBridge(manager, 0, secretFile);
				bridge.start();
				BridgeEnvelopeCodec codec = new BridgeEnvelopeCodec();
				try (Socket socket = new Socket(MultiplexedServerBridge.LOOPBACK_HOST, bridge.boundPortForVerification());
					 BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
					socket.setSoTimeout(2_000);
					AuthenticationExchange exchange = beginAuthentication(socket, reader, codec, secret, "hello-heartbeat");
					writeAuthenticatedHello(socket, codec, secret, null, "hello-heartbeat", exchange, false, false, tickClock ? "tickClock" : null);
					BridgeEnvelope hello = codec.decode(reader.readLine());
					assertEquals("hello_ack", hello.type(), "the coordinator authenticates");
					// The server last ticked 6 s ago and ticks nothing during the test, as a paused or hung game: the reply must come.
					java.lang.reflect.Field lastTick = MultiplexedServerBridge.class.getDeclaredField("lastTickNanos");
					lastTick.setAccessible(true);
					lastTick.setLong(bridge, System.nanoTime() - (MultiplexedServerBridge.HEARTBEAT_DIRECT_AFTER_MS + 1_000L) * 1_000_000L);
					writeEnvelope(socket, codec, new BridgeEnvelope(2, hello.serverInstanceId(), "server", "heartbeat", "paused-heartbeat", new JsonObject()));
					BridgeEnvelope reply = codec.decode(reader.readLine());
					// Publications the handshake queued may come first; only the heartbeat is waited for.
					for (int skipped = 0; !"heartbeat".equals(reply.type()) && skipped < 8; skipped++) reply = codec.decode(reader.readLine());
					assertEquals("heartbeat", reply.type(), "the heartbeat is answered without a server tick");
					if (tickClock) {
						assertTrue(reply.payload().has("tickAgeMs") && reply.payload().get("tickAgeMs").getAsLong() >= MultiplexedServerBridge.HEARTBEAT_DIRECT_AFTER_MS,
								"the reply carries the tick age");
						assertTrue(reply.payload().has("paused") && !reply.payload().get("paused").getAsBoolean(), "no server, not paused");
					} else {
						assertTrue(reply.payload().size() == 0, "an older coordinator gets the empty heartbeat its schema accepts");
					}
					// Only the newest status update waits for the server thread, so a long pause cannot fill the queue and close the link.
					java.lang.reflect.Field tasksField = MultiplexedServerBridge.class.getDeclaredField("serverTasks");
					tasksField.setAccessible(true);
					Object tasks = tasksField.get(bridge);
					java.lang.reflect.Method pendingCount = tasks.getClass().getDeclaredMethod("pendingCount");
					pendingCount.setAccessible(true);
					int queuedBefore = (int) pendingCount.invoke(tasks);
					for (int status = 0; status < 200; status++) {
						writeEnvelope(socket, codec, new BridgeEnvelope(2, hello.serverInstanceId(), "server", "coordinator_status", "status-" + tickClock + "-" + status, new JsonObject()));
					}
					writeEnvelope(socket, codec, new BridgeEnvelope(2, hello.serverInstanceId(), "server", "heartbeat", "after-status-" + tickClock, new JsonObject()));
					BridgeEnvelope afterStatus = codec.decode(reader.readLine());
					for (int skipped = 0; !"heartbeat".equals(afterStatus.type()) && skipped < 8; skipped++) afterStatus = codec.decode(reader.readLine());
					assertEquals("heartbeat", afterStatus.type(), "the link is still open after 200 status updates with no tick");
					assertTrue((int) pendingCount.invoke(tasks) <= queuedBefore + 1, "200 status updates queue at most one server task");
					// A pause is told the moment it starts and ends, unprompted, not at the next heartbeat probe up to 5 s later.
					bridge.announcePause(true);
					bridge.announcePause(true);
					bridge.announcePause(false);
					if (tickClock) {
						BridgeEnvelope paused = codec.decode(reader.readLine());
						for (int skipped = 0; !"heartbeat".equals(paused.type()) && skipped < 8; skipped++) paused = codec.decode(reader.readLine());
						assertTrue("heartbeat".equals(paused.type()) && paused.payload().get("paused").getAsBoolean(), "the pause is announced at once");
						BridgeEnvelope resumed = codec.decode(reader.readLine());
						assertTrue("heartbeat".equals(resumed.type()) && !resumed.payload().get("paused").getAsBoolean(), "one announcement per change, then the resume");
						verifyEmptyServerPause(bridge, lastTick, socket, reader, codec, hello.serverInstanceId());
					}
				}
			} catch (Exception exception) {
				throw new AssertionError("heartbeat without ticks verification failed", exception);
			} finally {
				if (bridge != null) bridge.close();
				deleteIfExists(secretFile);
			}
		}
	}

	/**
	 * Vanilla's pause of a server with nobody on it runs its own tick instead of a world tick and leaves isPaused() false.
	 * It is told as a pause while those ticks keep coming, and as a server that stopped ticking once they stop.
	 */
	private static void verifyEmptyServerPause(MultiplexedServerBridge bridge, java.lang.reflect.Field lastTick, Socket socket,
			BufferedReader reader, BridgeEnvelopeCodec codec, String serverInstanceId) throws Exception {
		java.lang.reflect.Field emptyPauseTick = MultiplexedServerBridge.class.getDeclaredField("lastEmptyPauseTickNanos");
		emptyPauseTick.setAccessible(true);
		long minuteAgo = System.nanoTime() - 60_000_000_000L;
		lastTick.setLong(bridge, minuteAgo);
		assertTrue(!bridge.heartbeatPayload().get("paused").getAsBoolean(), "a server with no tick and no pause tick is not paused");
		bridge.emptyPauseTick();
		JsonObject paused = nextHeartbeat(reader, codec);
		assertTrue(paused.get("paused").getAsBoolean(), "the empty server's pause is announced unprompted");
		writeEnvelope(socket, codec, new BridgeEnvelope(2, serverInstanceId, "server", "heartbeat", "empty-pause", new JsonObject()));
		JsonObject answered = nextHeartbeat(reader, codec);
		assertTrue(answered.get("paused").getAsBoolean() && answered.get("tickAgeMs").getAsLong() < 5_000L,
				"a heartbeat during the pause says paused, with the age of the last pause tick");
		// The server thread hangs during the pause: its pause ticks stop, and the age counts from the last of them.
		emptyPauseTick.setLong(bridge, System.nanoTime() - 16_000_000_000L);
		JsonObject hung = nextHeartbeat(reader, codec);
		assertTrue(!hung.get("paused").getAsBoolean() && hung.get("tickAgeMs").getAsLong() >= 16_000L,
				"an empty server that hangs is reported as not ticking, not as paused");
		// Somebody joins: the first world tick is newer than the last pause tick.
		bridge.emptyPauseTick();
		assertTrue(nextHeartbeat(reader, codec).get("paused").getAsBoolean(), "the pause ticks run again");
		lastTick.setLong(bridge, System.nanoTime());
		assertTrue(!nextHeartbeat(reader, codec).get("paused").getAsBoolean(), "the first world tick ends the pause");
	}

	private static JsonObject nextHeartbeat(BufferedReader reader, BridgeEnvelopeCodec codec) throws java.io.IOException {
		BridgeEnvelope next = codec.decode(reader.readLine());
		for (int skipped = 0; !"heartbeat".equals(next.type()) && skipped < 8; skipped++) next = codec.decode(reader.readLine());
		assertEquals("heartbeat", next.type(), "a heartbeat follows");
		return next.payload();
	}

	private static void verifyPlanFactsWireCapability() {
		for (boolean supported : List.of(false, true)) {
			MultiplexedServerBridge bridge = null;
			Path secretFile = null;
			try {
				String secret = "0123456789abcdef0123456789abcdef";
				secretFile = Files.createTempFile("mineagen-plan-facts-secret-", ".txt");
				Files.writeString(secretFile, secret);
				AgentManager manager = uninitializedManager();
				AgentRecord agent = manager.registry().create("gpt-5.6-sol", "high", Optional.of("ProtocolSkew"), 1_000L);
				bridge = new MultiplexedServerBridge(manager, 0, secretFile);
				bridge.start();
				BridgeEnvelopeCodec codec = new BridgeEnvelopeCodec();
				try (Socket socket = new Socket(MultiplexedServerBridge.LOOPBACK_HOST, bridge.boundPortForVerification());
					 BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
					socket.setSoTimeout(2_000);
					AuthenticationExchange exchange = beginAuthentication(socket, reader, codec, secret, "hello-progress");
					writeAuthenticatedHello(socket, codec, secret, null, "hello-progress", exchange, false, supported);
					BridgeEnvelope hello = codec.decode(reader.readLine());
					assertEquals("hello_ack", hello.type(), "both coordinator generations authenticate");
					bridge.publishProgressReceipt(agent.agentId(), "advancement_granted", "advancementId", "minecraft:story/root");
					bridge.publishProgressReceipt(agent.agentId(), "entity_killed", "entityType", "minecraft:zombie");
					Method publish = MultiplexedServerBridge.class.getDeclaredMethod("publishPlanFacts", AgentId.class, String.class, JsonObject.class);
					publish.setAccessible(true);
					JsonObject facts = new JsonObject();
					facts.addProperty("goalRevision", agent.goalRevision());
					facts.add("advancements", new JsonArray());
					facts.add("verifiedKills", new JsonArray());
					publish.invoke(bridge, agent.agentId(), "plan_facts", facts);
					if (supported) {
						for (String type : List.of("advancement_granted", "entity_killed", "plan_facts")) {
							assertEquals(type, codec.decode(reader.readLine()).type(), "capable coordinator receives each progress extension");
						}
					}
					writeEnvelope(socket, codec, new BridgeEnvelope(2, hello.serverInstanceId(), "server", "heartbeat", "skew-heartbeat", new JsonObject()));
					assertEquals("heartbeat", pollBridgeResponseOfType(bridge, socket, reader, codec, "heartbeat", null).type(),
							"old coordinator receives no progress frames and the connection stays alive");
				}
			} catch (Exception exception) {
				throw new AssertionError("plan facts protocol skew verification failed", exception);
			} finally {
				if (bridge != null) bridge.close();
				deleteIfExists(secretFile);
			}
		}
	}

	/** Receipts for an advancement or kill must not throw out of the tick on a full queue; one plan_facts snapshot replaces them. */
	private static void verifyPlanFactsBackpressureSnapshot() {
		MultiplexedServerBridge bridge = null;
		Path secretFile = null;
		try {
			String secret = "0123456789abcdef0123456789abcdef";
			secretFile = Files.createTempFile("mineagen-plan-facts-backpressure-secret-", ".txt");
			Files.writeString(secretFile, secret);
			AgentManager manager = uninitializedManager();
			AgentRecord agent = manager.registry().create("gpt-5.6-sol", "high", Optional.of("Backpressure"), 1_000L);
			bridge = new MultiplexedServerBridge(manager, 0, secretFile);
			bridge.setProgressSnapshotSourceForVerification(record -> {
				JsonObject snapshot = new JsonObject();
				snapshot.addProperty("goalRevision", record.goalRevision());
				JsonArray advancements = new JsonArray();
				advancements.add("minecraft:adventure/shoot_arrow");
				snapshot.add("advancements", advancements);
				JsonArray kills = new JsonArray();
				kills.add("minecraft:zombie");
				snapshot.add("verifiedKills", kills);
				return snapshot;
			});
			bridge.start();
			BridgeEnvelopeCodec codec = new BridgeEnvelopeCodec();
			try (Socket socket = new Socket(MultiplexedServerBridge.LOOPBACK_HOST, bridge.boundPortForVerification());
				 BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
				socket.setSoTimeout(2_000);
				AuthenticationExchange exchange = beginAuthentication(socket, reader, codec, secret, "hello-backpressure");
				writeAuthenticatedHello(socket, codec, secret, null, "hello-backpressure", exchange, false, true);
				assertEquals("hello_ack", codec.decode(reader.readLine()).type(), "plan-facts coordinator authenticates");
				AgentId id = agent.agentId();
				MultiplexedServerBridge full = bridge;
				saturateAgentQueue(bridge, id);
				assertDoesNotThrow(() -> full.publishProgressReceipt(id, "advancement_granted", "advancementId", "minecraft:adventure/shoot_arrow"),
						"an advancement during agent backpressure does not throw into the server tick");
				assertDoesNotThrow(() -> full.publishKill(id, "minecraft:zombie", null),
						"a kill during agent backpressure does not throw into the server tick");
				assertTrue(bridge.progressSnapshotPendingForVerification(id), "a dropped receipt leaves the agent owed a snapshot");
				assertEquals(0, progressFrames(bridge, reader, codec, id, 100L).size(), "nothing is published for the agent while its queue stays full");
				assertTrue(bridge.progressSnapshotPendingForVerification(id), "the owed snapshot survives ticks with a full queue");

				setQueuedCount(bridge, id.toString(), 0);
				BridgeEnvelope snapshot = null;
				long deadline = System.currentTimeMillis() + 2_000L;
				while (snapshot == null && System.currentTimeMillis() < deadline) {
					List<BridgeEnvelope> frames = progressFrames(bridge, reader, codec, id, 10L);
					if (!frames.isEmpty()) snapshot = frames.get(0);
				}
				assertTrue(snapshot != null, "the snapshot is published once the agent queue drains");
				assertEquals("plan_facts", snapshot.type(), "a plan_facts snapshot replaces the dropped receipts");
				assertEquals(agent.goalRevision(), snapshot.payload().get("goalRevision").getAsLong(), "the snapshot carries the current goal revision");
				assertEquals("[\"minecraft:adventure/shoot_arrow\"]", snapshot.payload().get("advancements").toString(),
						"the snapshot carries the dropped advancement");
				assertEquals("[\"minecraft:zombie\"]", snapshot.payload().get("verifiedKills").toString(), "the snapshot carries the dropped kill");
				assertTrue(!bridge.progressSnapshotPendingForVerification(id), "an enqueued snapshot settles the debt");
				assertEquals(0, progressFrames(bridge, reader, codec, id, 100L).size(), "later ticks send no duplicate snapshot");
			}
		} catch (Exception exception) {
			throw new AssertionError("plan facts backpressure verification failed", exception);
		} finally {
			if (bridge != null) bridge.close();
			deleteIfExists(secretFile);
		}
	}

	/** Ticks for {@code millis} and returns the plan_facts, advancement_granted and entity_killed frames published for the agent. */
	private static List<BridgeEnvelope> progressFrames(MultiplexedServerBridge bridge, BufferedReader reader, BridgeEnvelopeCodec codec,
			AgentId agentId, long millis) throws Exception {
		List<BridgeEnvelope> frames = new ArrayList<>();
		long deadline = System.currentTimeMillis() + millis;
		do {
			bridge.tick();
			Thread.sleep(1L);
			while (reader.ready()) {
				BridgeEnvelope envelope = codec.decode(reader.readLine());
				if (agentId.toString().equals(envelope.agentId())
						&& Set.of("plan_facts", "advancement_granted", "entity_killed").contains(envelope.type())) frames.add(envelope);
			}
		} while (System.currentTimeMillis() < deadline);
		return frames;
	}

	/** Tags are listed once per block type only for a coordinator whose hello announced it; an older one keeps them inline. */
	private static void verifyBlockTagCapability() {
		JsonObject hello = new JsonObject();
		assertEquals(false, MultiplexedServerBridge.announcedCapability(hello, "planFacts"), "an old coordinator receives no progress extensions");
		hello.addProperty("planFacts", true);
		assertEquals(true, MultiplexedServerBridge.announcedCapability(hello, "planFacts"), "a new coordinator opts into progress extensions");
		hello.addProperty("planFacts", false);
		assertEquals(false, MultiplexedServerBridge.announcedCapability(hello, "planFacts"), "a coordinator can decline progress extensions");
		hello.addProperty("planFacts", "yes");
		assertThrowsBridgeCode(() -> MultiplexedServerBridge.announcedCapability(hello, "planFacts"), "INVALID_FIELD", "planFacts must be a boolean");
		assertEquals(false, MultiplexedServerBridge.announcedCapability(hello, "blockTags"), "a coordinator that predates blockTags announces nothing");
		hello.addProperty("blockTags", true);
		assertEquals(true, MultiplexedServerBridge.announcedCapability(hello, "blockTags"), "the hello announces blockTags");
		hello.addProperty("blockTags", false);
		assertEquals(false, MultiplexedServerBridge.announcedCapability(hello, "blockTags"), "the hello may decline blockTags");
		hello.addProperty("blockTags", "yes");
		assertThrowsBridgeCode(() -> MultiplexedServerBridge.announcedCapability(hello, "blockTags"), "INVALID_FIELD", "blockTags must be a boolean");
		JsonObject observation = new JsonObject();
		JsonArray blocks = new JsonArray();
		for (int index = 0; index < 2; index++) {
			JsonObject row = new JsonObject();
			row.addProperty("blockId", "minecraft:stone");
			row.addProperty("x", index);
			JsonArray tags = new JsonArray();
			tags.add("minecraft:mineable/pickaxe");
			row.add("tags", tags);
			blocks.add(row);
		}
		observation.add("blocks", blocks);
		JsonObject inline = observation.deepCopy();
		JsonObject compact = MultiplexedServerBridge.forSession(observation.deepCopy(), true, true);
		assertTrue(compact.has("blockTags") && !compact.getAsJsonArray("blocks").get(0).getAsJsonObject().has("tags"),
				"a coordinator that announced blockTags gets the dictionary");
		assertEquals(inline, MultiplexedServerBridge.forSession(observation.deepCopy(), false, true),
				"a coordinator that did not announce blockTags gets every tag inline, as before");
	}

	/** A coordinator that predates bodyFacts rejects the player's teleport tick, so only one that announced it gets it. */
	private static void verifyBodyFactsCapability() {
		JsonObject observation = new JsonObject();
		JsonObject player = new JsonObject();
		player.addProperty("passenger", false);
		player.addProperty("teleportTick", 40L);
		observation.add("player", player);
		assertEquals(40L, MultiplexedServerBridge.forSession(observation.deepCopy(), false, true).getAsJsonObject("player").get("teleportTick").getAsLong(),
				"a coordinator that announced bodyFacts gets a recent teleport");
		JsonObject older = MultiplexedServerBridge.forSession(observation.deepCopy(), false, false).getAsJsonObject("player");
		assertTrue(!older.has("teleportTick") && older.has("passenger"), "an older coordinator gets the player without the teleport tick");
		JsonObject notReady = new JsonObject();
		notReady.addProperty("ready", false);
		assertEquals(notReady, MultiplexedServerBridge.forSession(notReady.deepCopy(), false, false), "an observation without a player is unchanged");
		// The approach-drop fact (and so its attention path) reaches only a coordinator that announced dropAheadFacts.
		JsonObject drop = new JsonObject();
		drop.addProperty("drop", 9);
		drop.addProperty("at", 2);
		player.add("dropAhead", drop);
		assertTrue(MultiplexedServerBridge.forSession(observation.deepCopy(), false, true, true).getAsJsonObject("player").has("dropAhead"),
				"a coordinator that announced dropAheadFacts gets the drop ahead");
		JsonObject withoutDrop = MultiplexedServerBridge.forSession(observation.deepCopy(), false, true, false).getAsJsonObject("player");
		assertTrue(!withoutDrop.has("dropAhead") && withoutDrop.has("teleportTick"), "an older coordinator never sees the drop ahead");
		assertTrue(!MultiplexedServerBridge.forSession(observation.deepCopy(), false, true).getAsJsonObject("player").has("dropAhead"),
				"the legacy overload strips it too");
	}

	private static void verifyActionProgressReachesCoordinator() {
		MultiplexedServerBridge bridge = null;
		Path secretFile = null;
		try {
			String secret = "0123456789abcdef0123456789abcdef";
			secretFile = Files.createTempFile("mineagen-action-progress-secret-", ".txt");
			Files.writeString(secretFile, secret);
			bridge = new MultiplexedServerBridge(uninitializedManager(), 0, secretFile);
			bridge.start();
			BridgeEnvelopeCodec codec = new BridgeEnvelopeCodec();
			try (Socket socket = new Socket(MultiplexedServerBridge.LOOPBACK_HOST, bridge.boundPortForVerification());
				 BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
				socket.setSoTimeout(2_000);
				BridgeEnvelope handshake = authenticate(
						socket, reader, codec, secret, "hello-action-progress"
				);
				assertEquals("hello_ack", handshake.type(),
						"action progress fixture authenticates the bridge");
				AgentId agent = AgentId.parse("00000000-0000-0000-0000-000000000401");
				invokeActionProgress(bridge, new ServerActionProgress(
						agent, 1L, "action-progress-1", ActionType.WAIT, "trace-progress-1",
						0.5D, 25L, 4_000L
				));
				assertEquals("action_progress", codec.decode(reader.readLine()).type(),
						"server action progress is sent to the authenticated coordinator as an action_progress frame");
			}
		} catch (Exception exception) {
			throw new AssertionError("action progress verification failed", exception);
		} finally {
			if (bridge != null) bridge.close();
			if (secretFile != null) {
				try {
					Files.deleteIfExists(secretFile);
				} catch (java.io.IOException exception) {
					throw new AssertionError("could not remove action progress secret", exception);
				}
			}
		}
	}

	private static void verifyRespawnContinuationPayload() {
		AgentManager activeManager = uninitializedManager();
		AgentRecord active = activeManager.registry().create("gpt-5.6-sol", "high", Optional.of("ActiveDeath"), 3_000L);
		activeManager.registry().start(active.agentId(), "continue after respawn", 3_001L);
		activeManager.registry().die(active.agentId(), deathSnapshot(3_002L), 3_002L);
		AgentTransition activeRespawn = activeManager.registry().respawn(
				active.agentId(), UUID.fromString("00000000-0000-0000-0000-000000000301"), 3_003L
		);
		JsonObject activePayload = invokeGoalControlPayload(activeRespawn, "respawn");
		assertTrue(activePayload.has("resumeGoal") && activePayload.get("resumeGoal").getAsBoolean(),
				"active-at-death respawn tells the coordinator to continue the unfinished goal");

		AgentManager pausedManager = uninitializedManager();
		AgentRecord paused = pausedManager.registry().create("gpt-5.6-sol", "high", Optional.of("PausedDeath"), 3_010L);
		pausedManager.registry().start(paused.agentId(), "remain paused after respawn", 3_011L);
		pausedManager.registry().stop(paused.agentId(), 3_012L);
		pausedManager.registry().die(paused.agentId(), deathSnapshot(3_013L), 3_013L);
		AgentTransition pausedRespawn = pausedManager.registry().respawn(
				paused.agentId(), UUID.fromString("00000000-0000-0000-0000-000000000302"), 3_014L
		);
		assertTrue(!invokeGoalControlPayload(pausedRespawn, "respawn").has("resumeGoal"),
				"explicitly paused-at-death respawn omits automatic goal continuation");
	}

	private static AgentDeathSnapshot deathSnapshot(long diedAtEpochMs) {
		return new AgentDeathSnapshot(
				"verification", "minecraft:overworld", 0.0D, 64.0D, 0.0D,
				Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(),
				Optional.empty(), Optional.empty(), Optional.empty(), "survival", diedAtEpochMs
		);
	}

	private static void verifyPendingRegistrationBoundary() {
		MultiplexedServerBridge bridge = null;
		Path secretFile = null;
		try {
			String secret = "0123456789abcdef0123456789abcdef";
			secretFile = Files.createTempFile("mineagen-pending-registration-secret-", ".txt");
			Files.writeString(secretFile, secret);
			AgentManager manager = uninitializedManager();
			AgentRecord registered = manager.registry().create("gpt-5.6-sol", "high", Optional.of("Luna"), 1_000L);
			AgentRecord pending = manager.registry().create("gpt-5.6-sol", "high", Optional.of("Sol"), 1_001L);
			Set<AgentId> pendingRegistrations = pendingRegistrations(manager);
			pendingRegistrations.add(pending.agentId());
			assertEquals(List.of(registered), manager.coordinatorVisibleRecords(),
					"a logical record remains coordinator-invisible until its verified registration is published");

			bridge = new MultiplexedServerBridge(manager, 0, secretFile);
			manager.setRuntimeHooks(bridge);
			invokePendingRegistrationPublication(manager, pending);
			assertTrue(pendingRegistrations.contains(pending.agentId()),
					"an unauthenticated publication attempt retains the pending marker for retry");
			bridge.start();
			MultiplexedServerBridge activeBridge = bridge;
			BridgeEnvelopeCodec codec = new BridgeEnvelopeCodec();
			try (Socket socket = new Socket(MultiplexedServerBridge.LOOPBACK_HOST, bridge.boundPortForVerification());
				 BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
				socket.setSoTimeout(2_000);
				BridgeEnvelope helloAck = authenticate(
						socket, reader, codec, secret, "hello-pending-registration"
				);
				assertEquals("hello_ack", helloAck.type(), "pending-registration fixture authenticates the bridge");
				JsonArray registry = helloAck.payload().getAsJsonArray("registry");
				assertEquals(1, registry.size(), "handshake excludes the unregistered logical record");
				assertEquals(registered.agentId().toString(), registry.get(0).getAsJsonObject().get("agentId").getAsString(),
						"handshake retains the previously registered agent");
				invokeUrgentObservation(bridge, pending.agentId());
				assertEquals(0, bridge.observationPublicationForVerification().pendingCount(),
						"pending registration cannot enter the urgent observation queue");
				MultiplexedServerBridge.ObservationPublication publication =
						bridge.observationPublicationForVerification();
				publication.scheduleIdleHeartbeat(
						MultiplexedServerBridge.registeredObservationIds(manager.coordinatorVisibleRecords())
				);
				AtomicReference<AgentId> heartbeatAgent = new AtomicReference<>();
				publication.drain(agentId -> {
					heartbeatAgent.set(agentId);
					assertTrue(publication.takeHeartbeat(agentId),
							"registered agent remains eligible for heartbeat publication");
				});
				assertEquals(registered.agentId(), heartbeatAgent.get(),
						"heartbeat scheduling selects the registered agent");
				assertTrue(!publication.takeHeartbeat(pending.agentId()),
						"pending registration cannot enter the heartbeat queue");
				AgentRecord beforeConversation = manager.registry().require(pending.agentId());
				ConversationEvent pendingMessage = new ConversationEvent(
						pending.agentId(), "00000000-0000-0000-0000-000000000098", pending.agentId().toString(),
						ConversationAudience.DIRECT, ConversationKind.PLAYER_MESSAGE, "Can you respond while joining?",
						0L, 1_002L, 1L, "minecraft:overworld"
				);
				assertThrowsCode(
						() -> activeBridge.publishConversationEvent(pendingMessage, Optional.of(testGoal("Respond after registration."))),
						"AGENT_NOT_READY"
				);
				assertEquals(beforeConversation, manager.registry().require(pending.agentId()),
						"pending online direct message cannot commit STARTING before registration");
				assertTrue(manager.pendingConversationWakes().isEmpty(),
						"rejected pending direct message leaves no durable conversation wake");
				assertThrowsCode(
						() -> activeBridge.publishConversationEvent(pendingMessage, Optional.empty()),
						"AGENT_NOT_READY"
				);
				writeEnvelope(socket, codec, new BridgeEnvelope(
						2, helloAck.serverInstanceId(), "server", "heartbeat",
						"heartbeat-after-pending-conversation", new JsonObject()
				));
				assertEquals("heartbeat", pollBridgeResponseOfType(
						bridge, socket, reader, codec, "heartbeat", pending.agentId()).type(),
						"pending direct message emits neither conversation_event nor conversation_wake");

				AgentTransition pendingStart = manager.registry().start(
						pending.agentId(), "must register before lifecycle", 1_003L
				);
				bridge.onTransition(pendingStart);
				writeEnvelope(socket, codec, new BridgeEnvelope(
						2, helloAck.serverInstanceId(), "server", "heartbeat",
						"heartbeat-after-pending-transition", new JsonObject()
				));
				assertEquals("heartbeat", pollBridgeResponseOfType(
						bridge, socket, reader, codec, "heartbeat", pending.agentId()).type(),
						"a pending agent cannot publish lifecycle frames before agent_registered");

				bridge.onRemoved(pending.agentId(), pendingStart.after().goalRevision() + 1L);
				writeEnvelope(socket, codec, new BridgeEnvelope(
						2, helloAck.serverInstanceId(), "server", "heartbeat",
						"heartbeat-after-pending-removal", new JsonObject()
				));
				assertEquals("heartbeat", pollBridgeResponseOfType(
						bridge, socket, reader, codec, "heartbeat", pending.agentId()).type(),
						"removing a never-registered pending agent emits no unknown agent_removed frame");

				invokePendingRegistrationPublication(manager, pendingStart.after());
				BridgeEnvelope registration = pollBridgeResponseOfType(
						bridge, socket, reader, codec, "agent_registered", pending.agentId());
				assertEquals("agent_registered", registration.type(),
						"verified registration is the first frame published for the new agent");
				assertEquals(pending.agentId().toString(), registration.agentId(),
						"verified registration carries the new stable agent ID");
				assertTrue(!pendingRegistrations.contains(pending.agentId()),
						"manager clears pending registration only after the hook publishes it");
				ConversationEvent awaitingCoordinatorReady = new ConversationEvent(
						pending.agentId(), "00000000-0000-0000-0000-000000000099", pending.agentId().toString(),
						ConversationAudience.DIRECT, ConversationKind.PLAYER_MESSAGE, "Do not lose this while registering.",
						pendingStart.after().goalRevision(), 1_004L, 2L, "minecraft:overworld"
				);
				assertThrowsCode(
						() -> activeBridge.publishConversationEvent(awaitingCoordinatorReady, Optional.empty()),
						"AGENT_NOT_READY"
				);
				writeEnvelope(socket, codec, new BridgeEnvelope(
						2, helloAck.serverInstanceId(), "server", "heartbeat",
						"heartbeat-before-agent-ready", new JsonObject()
				));
				assertEquals("heartbeat", pollBridgeResponseOfType(
						bridge, socket, reader, codec, "heartbeat", null).type(),
						"queued registration does not accept conversation frames before coordinator readiness");

				JsonObject ready = new JsonObject();
				ready.addProperty("goalRevision", pendingStart.after().goalRevision());
				writeEnvelope(socket, codec, new BridgeEnvelope(
						2, helloAck.serverInstanceId(), pending.agentId().toString(), "agent_ready",
						"pending-registration-ready", ready
				));
				awaitCondition(() -> {
					activeBridge.tick();
					return manager.registry().require(pending.agentId()).state() == AgentLifecycleState.PLANNING;
				}, "coordinator readiness completes the pending registration boundary");
				activeBridge.publishConversationEvent(awaitingCoordinatorReady, Optional.empty());
				assertEquals("conversation_event", pollBridgeResponseOfType(
						bridge, socket, reader, codec, "conversation_event", null).type(),
						"conversation publication begins after coordinator readiness is acknowledged");
				bridge.onTransition(pendingStart);
				BridgeEnvelope lifecycle = pollBridgeResponseOfType(
						bridge, socket, reader, codec, "goal_control", null);
				assertEquals("goal_control", lifecycle.type(),
						"lifecycle publication follows the successful agent_registered frame");
				assertEquals(List.of(registered, manager.registry().require(pending.agentId())), manager.coordinatorVisibleRecords(),
						"successful registration makes the new agent observation-eligible");
				invokeUrgentObservation(bridge, pending.agentId());
				assertEquals(1, bridge.observationPublicationForVerification().pendingCount(),
						"the first observation may queue only after registration publication succeeds");
			}
		} catch (Exception exception) {
			throw new AssertionError("pending registration boundary verification failed", exception);
		} finally {
			if (bridge != null) bridge.close();
			if (secretFile != null) {
				try {
					Files.deleteIfExists(secretFile);
				} catch (java.io.IOException exception) {
					throw new AssertionError("could not remove pending-registration bridge secret", exception);
				}
			}
		}
	}

	private static void verifyRemovalBackpressureForcesReconciliation() {
		MultiplexedServerBridge bridge = null;
		Path secretFile = null;
		try {
			String secret = "0123456789abcdef0123456789abcdef";
			secretFile = Files.createTempFile("mineagen-removal-backpressure-secret-", ".txt");
			Files.writeString(secretFile, secret);
			AgentManager manager = uninitializedManager();
			AgentRecord removed = manager.registry().create("gpt-5.6-sol", "high", Optional.of("Removed"), 1_100L);
			bridge = new MultiplexedServerBridge(manager, 0, secretFile);
			bridge.start();
			MultiplexedServerBridge activeBridge = bridge;
			BridgeEnvelopeCodec codec = new BridgeEnvelopeCodec();
			try (Socket socket = new Socket(MultiplexedServerBridge.LOOPBACK_HOST, bridge.boundPortForVerification());
				 BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
				socket.setSoTimeout(BACKPRESSURE_HANDSHAKE_TIMEOUT_MS);
				authenticate(socket, reader, codec, secret, "hello-before-removal-backpressure");
				manager.registry().remove(removed.agentId());
				saturateAgentQueue(bridge, removed.agentId());
				assertThrowsBridgeCode(
						() -> activeBridge.onRemoved(removed.agentId(), 1L), "AGENT_BACKPRESSURE",
						"failed agent_removed enqueue retains reconciliation responsibility"
				);
				awaitCondition(() -> !activeBridge.observationPublicationForVerification().hasActiveSession(),
						"agent_removed backpressure closes the stale coordinator session");
			}
			awaitCondition(activeBridge::coordinatorDisconnectPendingForVerification,
					"agent_removed backpressure schedules coordinator reconciliation");
			bridge.tick();

			try (Socket replacement = new Socket(MultiplexedServerBridge.LOOPBACK_HOST, bridge.boundPortForVerification());
				 BufferedReader reader = new BufferedReader(new InputStreamReader(replacement.getInputStream(), StandardCharsets.UTF_8))) {
				replacement.setSoTimeout(BACKPRESSURE_HANDSHAKE_TIMEOUT_MS);
				BridgeEnvelope acknowledgement = authenticate(
						replacement, reader, codec, secret, "hello-after-removal-backpressure"
				);
				assertEquals(0, acknowledgement.payload().getAsJsonArray("registry").size(),
						"replacement handshake reconciles the removed agent out of coordinator state");
			}
		} catch (Exception exception) {
			throw new AssertionError("agent removal backpressure verification failed", exception);
		} finally {
			if (bridge != null) bridge.close();
			if (secretFile != null) {
				try {
					Files.deleteIfExists(secretFile);
				} catch (java.io.IOException exception) {
					throw new AssertionError("could not remove removal-backpressure secret", exception);
				}
			}
		}
	}

	private static void verifyReplacementHandshakeSupersedesPendingDisconnect() {
		MultiplexedServerBridge bridge = null;
		Path secretFile = null;
		try {
			String secret = "0123456789abcdef0123456789abcdef";
			secretFile = Files.createTempFile("mineagen-replacement-handshake-secret-", ".txt");
			Files.writeString(secretFile, secret);
			AgentManager manager = uninitializedManager();
			AgentRecord active = manager.registry().create("gpt-5.6-sol", "high", Optional.of("Replacement"), 1_500L);
			AgentTransition started = manager.registry().start(active.agentId(), "survive fast reconnect", 1_501L);
			bridge = new MultiplexedServerBridge(manager, 0, secretFile);
			savedData(manager).setRuntimeHooks(bridge);
			bridge.start();
			BridgeEnvelopeCodec codec = new BridgeEnvelopeCodec();
			try (Socket first = new Socket(MultiplexedServerBridge.LOOPBACK_HOST, bridge.boundPortForVerification());
				 BufferedReader firstReader = new BufferedReader(new InputStreamReader(first.getInputStream(), StandardCharsets.UTF_8))) {
				first.setSoTimeout(2_000);
				BridgeEnvelope firstAck = authenticate(first, firstReader, codec, secret, "hello-before-replacement");
				assertEquals(started.after().agentId().toString(),
						firstAck.payload().getAsJsonArray("registry").get(0).getAsJsonObject().get("agentId").getAsString(),
						"first session knows the active agent");
				JsonObject emptyCatalog = new JsonObject();
				emptyCatalog.addProperty("refreshedAtEpochMs", 0L);
				emptyCatalog.add("models", new JsonArray());
				writeEnvelope(first, codec, new BridgeEnvelope(
						2, firstAck.serverInstanceId(), "server", "catalog_snapshot", "old-session-empty-catalog", emptyCatalog
				));
				assertEquals("catalog_request", pollBridgeResponseOfType(
						bridge, first, firstReader, codec, "catalog_request", null).type(),
						"old session owns its catalog discovery request");
			}
			MultiplexedServerBridge activeBridge = bridge;
			awaitCondition(() -> !activeBridge.observationPublicationForVerification().hasActiveSession(),
					"old authenticated session closes before its disconnect tick");

			try (Socket replacement = new Socket(MultiplexedServerBridge.LOOPBACK_HOST, bridge.boundPortForVerification());
				 BufferedReader replacementReader = new BufferedReader(new InputStreamReader(replacement.getInputStream(), StandardCharsets.UTF_8))) {
				replacement.setSoTimeout(2_000);
				BridgeEnvelope replacementAck = authenticateWithTicks(
						bridge, replacement, replacementReader, codec, secret, "hello-fast-replacement"
				);
				AgentRecord reconciled = manager.registry().require(active.agentId());
				assertEquals(reconciled.goalRevision(),
						replacementAck.payload().getAsJsonArray("registry").get(0).getAsJsonObject().get("goalRevision").getAsLong(),
						"replacement handshake snapshots the reconciled authoritative revision");
				assertEquals(AgentLifecycleState.DISCONNECTED, reconciled.state(),
						"replacement authentication waits for old-session disconnect reconciliation");
				long staleRetryDeadline = System.nanoTime() + 150_000_000L;
				while (System.nanoTime() < staleRetryDeadline) {
					bridge.tick();
					Thread.sleep(1L);
				}
				while (replacement.getInputStream().available() > 0) {
					BridgeEnvelope response = codec.decode(replacementReader.readLine());
					assertTrue(!"catalog_request".equals(response.type()),
							"replacement session never receives the closed session catalog retry");
				}

				AgentTransition resumed = manager.registry().resume(active.agentId(), 1_502L);
				bridge.onTransition(resumed);
				assertEquals("goal_control", pollBridgeResponseOfType(
						bridge, replacement, replacementReader, codec, "goal_control", null).type(),
						"replacement session receives the resumed authoritative goal");
				JsonObject ready = new JsonObject();
				ready.addProperty("goalRevision", resumed.after().goalRevision());
				writeEnvelope(replacement, codec, new BridgeEnvelope(
						2, replacementAck.serverInstanceId(), active.agentId().toString(), "agent_ready",
						"ready-after-fast-replacement", ready
				));
				awaitCondition(() -> {
					activeBridge.tick();
					return manager.registry().require(active.agentId()).state() == AgentLifecycleState.PLANNING;
				}, "replacement agent_ready for the resumed authoritative revision remains current");
			}
		} catch (Exception exception) {
			throw new AssertionError("replacement handshake disconnect ordering verification failed", exception);
		} finally {
			if (bridge != null) bridge.close();
			if (secretFile != null) {
				try {
					Files.deleteIfExists(secretFile);
				} catch (java.io.IOException exception) {
					throw new AssertionError("could not remove replacement-handshake secret", exception);
				}
			}
		}
	}

	private static void verifyAuthenticatedReconnectRecovery() {
		MultiplexedServerBridge bridge = null;
		Path secretFile = null;
		try {
			String secret = "0123456789abcdef0123456789abcdef";
			secretFile = Files.createTempFile("mineagen-reconnect-secret-", ".txt");
			Files.writeString(secretFile, secret);
			AgentManager manager = uninitializedManager();
			AgentRecord disconnected = manager.registry().create("gpt-5.6-sol", "high", Optional.of("Recovering"), 2_000L);
			manager.registry().start(disconnected.agentId(), "finish the interrupted task", 2_001L);
			disconnected = manager.registry().disconnect(disconnected.agentId(), 2_002L).after();
			AgentId disconnectedId = disconnected.agentId();
			long disconnectedRevision = disconnected.goalRevision();
			AgentRecord paused = manager.registry().create("gpt-5.6-sol", "high", Optional.of("Paused"), 2_003L);
			manager.registry().start(paused.agentId(), "stay explicitly paused", 2_004L);
			paused = manager.registry().stop(paused.agentId(), 2_005L).after();
			long pausedRevision = paused.goalRevision();

			bridge = new MultiplexedServerBridge(manager, 0, secretFile);
			ProgramActionLedger programActions = programActions(bridge);
			JsonObject replayArguments = new JsonObject();
			replayArguments.addProperty("durationMs", 25L);
			ServerActionRequest replayProtected = new ServerActionRequest(
					disconnected.agentId(), disconnectedRevision, "action-before-reconnect", ActionType.WAIT, replayArguments,
					new ActionProvenance("codex", "gpt-5.6-sol", "high", "priority", "program-before-reconnect", 1L, "step-1", 1L)
			);
			programActions.accept(replayProtected);
			savedData(manager).setRuntimeHooks(bridge);
			bridge.start();
			BridgeEnvelopeCodec codec = new BridgeEnvelopeCodec();
			try (Socket socket = new Socket(MultiplexedServerBridge.LOOPBACK_HOST, bridge.boundPortForVerification());
				 BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
				socket.setSoTimeout(2_000);
				BridgeEnvelope helloAck = authenticate(
						socket, reader, codec, secret, "hello-reconnect"
				);
				assertEquals("hello_ack", helloAck.type(), "reconnect fixture authenticates the bridge");
				assertThrowsCode(() -> programActions.accept(replayProtected), "ACTION_REPLAY");

				JsonObject reconnectReady = new JsonObject();
				reconnectReady.addProperty("goalRevision", disconnectedRevision);
				reconnectReady.addProperty("reconciled", true);
				writeEnvelope(socket, codec, new BridgeEnvelope(
						2, helloAck.serverInstanceId(), disconnected.agentId().toString(), "agent_ready",
						"ready-reconnected", reconnectReady
				));
				writeEnvelope(socket, codec, new BridgeEnvelope(
						2, helloAck.serverInstanceId(), "server", "heartbeat", "heartbeat-after-recovery", new JsonObject()
				));
				BridgeEnvelope heartbeat = pollBridgeResponseOfType(
						bridge, socket, reader, codec, "heartbeat", null);
				assertEquals("heartbeat", heartbeat.type(),
						"infrastructure recovery emits no player resume command");
				assertEquals(AgentLifecycleState.STARTING, manager.registry().require(disconnected.agentId()).state(),
						"disconnected goal re-enters STARTING after authenticated reconciliation");
				assertEquals(disconnectedRevision, manager.registry().require(disconnected.agentId()).goalRevision(),
						"authenticated recovery preserves the authoritative goal revision");
				assertEquals(disconnected.profile(), manager.registry().require(disconnected.agentId()).profile(),
						"authenticated recovery preserves the exact selected profile");
				assertEquals("finish the interrupted task",
						manager.registry().require(disconnected.agentId()).currentGoal().orElseThrow().prompt(),
						"automatic reconnect recovery preserves the unfinished goal");

				JsonObject resumedReady = new JsonObject();
				resumedReady.addProperty("goalRevision", disconnectedRevision);
				writeEnvelope(socket, codec, new BridgeEnvelope(
						2, helloAck.serverInstanceId(), disconnected.agentId().toString(), "agent_ready",
						"ready-resumed", resumedReady
				));
				MultiplexedServerBridge activeBridge = bridge;
				awaitCondition(() -> {
					activeBridge.tick();
					return manager.registry().require(disconnectedId).state() == AgentLifecycleState.PLANNING;
				}, "fresh coordinator readiness advances the recovered goal to planning");

				JsonObject pausedReady = new JsonObject();
				pausedReady.addProperty("goalRevision", pausedRevision);
				pausedReady.addProperty("reconciled", true);
				writeEnvelope(socket, codec, new BridgeEnvelope(
						2, helloAck.serverInstanceId(), paused.agentId().toString(), "agent_ready",
						"ready-explicitly-paused", pausedReady
				));
				writeEnvelope(socket, codec, new BridgeEnvelope(
						2, helloAck.serverInstanceId(), "server", "heartbeat", "heartbeat-after-paused-ready", new JsonObject()
				));
				assertEquals("heartbeat", pollBridgeResponseOfType(
						bridge, socket, reader, codec, "heartbeat", null).type(),
						"explicitly paused reconciliation emits no automatic resume control");
				assertEquals(AgentLifecycleState.PAUSED, manager.registry().require(paused.agentId()).state(),
						"explicitly paused agent remains paused after authenticated reconciliation");
			}
		} catch (Exception exception) {
			throw new AssertionError("authenticated reconnect recovery verification failed", exception);
		} finally {
			if (bridge != null) bridge.close();
			if (secretFile != null) {
				try {
					Files.deleteIfExists(secretFile);
				} catch (java.io.IOException exception) {
					throw new AssertionError("could not remove reconnect bridge secret", exception);
				}
			}
		}
	}

	private static void verifyAgentErrorRevisionGate() {
		MultiplexedServerBridge bridge = null;
		Path secretFile = null;
		try {
			String secret = "0123456789abcdef0123456789abcdef";
			secretFile = Files.createTempFile("mineagen-error-revision-secret-", ".txt");
			Files.writeString(secretFile, secret);
			AgentManager manager = uninitializedManager();
			AgentRecord active = manager.registry().create(
					"gpt-5.6-sol", "high", Optional.of("Error gate"), 2_100L
			);
			AgentTransition started = manager.registry().start(
					active.agentId(), "fail the interrupted task", 2_101L
			);
			long currentRevision = started.after().goalRevision();

			bridge = new MultiplexedServerBridge(manager, 0, secretFile);
			savedData(manager).setRuntimeHooks(bridge);
			bridge.start();
			BridgeEnvelopeCodec codec = new BridgeEnvelopeCodec();
			try (Socket socket = new Socket(MultiplexedServerBridge.LOOPBACK_HOST, bridge.boundPortForVerification());
				 BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
				socket.setSoTimeout(2_000);
				BridgeEnvelope helloAck = authenticate(socket, reader, codec, secret, "hello-error-revision");

				JsonObject staleError = new JsonObject();
				staleError.addProperty("goalRevision", currentRevision - 1L);
				staleError.addProperty("code", "STALE_PLANNER_FAILED");
				staleError.addProperty("message", "Stale planner failure must be ignored");
				writeEnvelope(socket, codec, new BridgeEnvelope(
						2, helloAck.serverInstanceId(), active.agentId().toString(), "agent_error",
						"agent-error-stale", staleError
				));
				writeEnvelope(socket, codec, new BridgeEnvelope(
						2, helloAck.serverInstanceId(), "server", "heartbeat",
						"heartbeat-after-stale-agent-error", new JsonObject()
				));
				assertEquals("heartbeat", pollBridgeResponseOfType(
						bridge, socket, reader, codec, "heartbeat", null).type(),
						"stale agent_error leaves the authenticated bridge usable");

				AgentRecord afterStale = manager.registry().require(active.agentId());
				assertEquals(AgentLifecycleState.STARTING, afterStale.state(),
						"stale agent_error leaves the active Java lifecycle unchanged");
				assertEquals(currentRevision, afterStale.goalRevision(),
						"stale agent_error cannot manufacture a revision");
				assertEquals("", afterStale.lastError(),
						"stale agent_error cannot write a terminal planner message");

				JsonObject currentError = new JsonObject();
				currentError.addProperty("goalRevision", currentRevision);
				currentError.addProperty("code", "PLANNER_FAILED");
				currentError.addProperty("message", "Planner could not continue");
				writeEnvelope(socket, codec, new BridgeEnvelope(
						2, helloAck.serverInstanceId(), active.agentId().toString(), "agent_error",
						"agent-error-current", currentError
				));

				BridgeEnvelope failure = pollBridgeResponseOfType(
						bridge, socket, reader, codec, "goal_control", null);
				assertEquals("goal_control", failure.type(),
						"current agent_error publishes a lifecycle failure control");
				assertEquals("fail", failure.payload().get("operation").getAsString(),
						"current agent_error publishes the fail operation");
				assertEquals(currentRevision + 1L, failure.payload().get("goalRevision").getAsLong(),
						"current agent_error advances the authoritative revision exactly once");

				AgentRecord failed = manager.registry().require(active.agentId());
				assertEquals(AgentLifecycleState.ERROR, failed.state(),
						"current agent_error aligns the Java lifecycle with ERROR");
				assertEquals(currentRevision + 1L, failed.goalRevision(),
						"current agent_error stores the single terminal revision increment");
				assertEquals("Planner could not continue", failed.lastError(),
						"current agent_error stores the terminal planner message");
			}
		} catch (Exception exception) {
			throw new AssertionError("agent_error revision gate verification failed", exception);
		} finally {
			if (bridge != null) bridge.close();
			if (secretFile != null) {
				try {
					Files.deleteIfExists(secretFile);
				} catch (java.io.IOException exception) {
					throw new AssertionError("could not remove agent_error revision gate secret", exception);
				}
			}
		}
	}

	private static void verifyShutdownRejectsAcceptedSocketBeforePublication() {
		MultiplexedServerBridge bridge = null;
		ShutdownRaceServerSocket listener = null;
		try {
			long baselineBridgeThreads = bridgeThreadCount();
			bridge = MultiplexedServerBridge.withPreparedSecret(
					uninitializedManager(), 0, "0123456789abcdef0123456789abcdef");
			listener = new ShutdownRaceServerSocket();
			MultiplexedServerBridge activeBridge = bridge;
			ShutdownRaceServerSocket activeListener = listener;
			bridge.start(() -> activeListener);
			activeListener.releaseAccept();
			awaitLatch(activeListener.acceptedSocket.addressLookupStarted,
					"accept returns before bridge shutdown");
			Thread closer = Thread.ofPlatform().daemon().start(activeBridge::close);
			closer.join(2_000L);
			assertTrue(!closer.isAlive(), "bridge close completes after the publication boundary opens");
			assertTrue(activeListener.isClosed(), "bridge close releases the obsolete listener");
			activeListener.acceptedSocket.releaseAddressLookup();
			awaitCondition(activeListener.acceptedSocket.closed::get,
					"socket accepted by the obsolete listener closes instead of becoming a session");
			assertTrue(readPrivateField(bridge, "session") == null,
					"shutdown leaves no obsolete session published");
			assertTrue(!bridge.observationPublicationForVerification().hasActiveSession(),
					"shutdown leaves no obsolete observation publisher active");
			BoundedServerTaskQueue tasks = (BoundedServerTaskQueue) readPrivateField(bridge, "serverTasks");
			assertEquals(0, tasks.pendingCount(), "shutdown queues no inbound work from the rejected socket");
			awaitCondition(() -> bridgeThreadCount() <= baselineBridgeThreads,
					"shutdown leaves no accept, reader, or writer thread behind");
		} catch (Exception exception) {
			throw new AssertionError("accepted socket shutdown race verification failed", exception);
		} finally {
			if (bridge != null) bridge.close();
			if (listener != null) {
				listener.acceptedSocket.releaseAddressLookup();
				listener.acceptedSocket.close();
				listener.close();
			}
		}
	}

	/** The coordinator hangs up after the shutdown notice picked its session and before the notice is queued. */
	private static void verifyServerStopSurvivesCoordinatorDisconnect() {
		try (ServerStopFixture fixture = new ServerStopFixture("server-stop-race")) {
			int port = fixture.bridge.boundPortForVerification();
			Object session = readPrivateField(fixture.bridge, "session");
			AtomicReference<Throwable> failure = new AtomicReference<>();
			Thread stopper;
			synchronized (readPrivateField(fixture.bridge, "publicationLock")) {
				stopper = Thread.ofPlatform().daemon().name("server-stop-race").start(() -> {
					try {
						fixture.bridge.onServerStopping();
					} catch (Throwable exception) {
						failure.set(exception);
					}
				});
				Thread waiting = stopper;
				awaitCondition(() -> waiting.getState() == Thread.State.BLOCKED && java.util.Arrays.stream(waiting.getStackTrace())
						.anyMatch(frame -> frame.getMethodName().equals("enqueue")), "the shutdown notice waits to be queued");
				sessionClose(session, failure);
			}
			stopper.join(2_000L);
			assertTrue(!stopper.isAlive(), "server stop finishes after the coordinator hangs up");
			if (failure.get() != null) throw new AssertionError("a coordinator hanging up must not fail the server stop", failure.get());
			fixture.assertReleased("server stop after a disconnect");
			try (DurableActionJournal reopened = DurableActionJournal.open(fixture.journalFile);
				 MultiplexedServerBridge restarted = new MultiplexedServerBridge(
						 uninitializedManager(), port, fixture.secretFile, ServerSocket::new, System::nanoTime, reopened)) {
				restarted.start();
				assertEquals(port, restarted.boundPortForVerification(), "the next server start gets the same bridge port");
				try (Socket socket = new Socket(MultiplexedServerBridge.LOOPBACK_HOST, port);
					 BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
					socket.setSoTimeout(2_000);
					authenticate(socket, reader, new BridgeEnvelopeCodec(), ServerStopFixture.SECRET, null, "hello-after-server-stop");
					restarted.onServerStopping();
				}
				assertTrue(((ServerSocket) readPrivateField(restarted, "serverSocket")).isClosed(),
						"a server stop with the coordinator still connected releases the port");
			}
		} catch (Exception exception) {
			throw new AssertionError("server stop disconnect verification failed", exception);
		}
	}

	private static void verifyServerStopSurvivesBackpressure(String code) {
		try (ServerStopFixture fixture = new ServerStopFixture("server-stop-backpressure")) {
			Object session = readPrivateField(fixture.bridge, "session");
			Map<?, ?> queued = (Map<?, ?>) readPrivateField(session, "queuedByAgent");
			awaitCondition(() -> {
				synchronized (session) {
					return queued.isEmpty();
				}
			}, "handshake messages drain before saturating the queue");
			if ("AGENT_BACKPRESSURE".equals(code)) {
				setQueuedCount(fixture.bridge, "server", MultiplexedServerBridge.AGENT_QUEUE_CAP);
			} else {
				Field bytes = session.getClass().getDeclaredField("queuedBytes");
				bytes.setAccessible(true);
				synchronized (session) {
					bytes.setLong(session, (long) readPrivateField(session, "MAX_QUEUED_BYTES"));
				}
			}
			StringWriter log = new StringWriter();
			Logger logger = (Logger) LogManager.getLogger(MultiplexedServerBridge.class);
			WriterAppender capture = WriterAppender.newBuilder().setName("shutdown-warning").setTarget(log)
					.setLayout(PatternLayout.newBuilder().withPattern("%level %msg%n").build()).build();
			capture.start();
			logger.addAppender(capture);
			try {
				fixture.bridge.onServerStopping();
			} finally {
				logger.removeAppender(capture);
				capture.stop();
			}
			fixture.assertReleased("server stop after " + code);
			assertTrue(log.toString().lines().anyMatch(line -> line.startsWith("WARN ") && line.contains(code)),
					"the failed shutdown notice warns with " + code);
		} catch (Exception exception) {
			throw new AssertionError("server stop failed with " + code, exception);
		}
	}

	/** An authenticated bridge with one accepted action that only its shutdown writes to the journal file. */
	private static final class ServerStopFixture implements AutoCloseable {
		static final String SECRET = "0123456789abcdef0123456789abcdef";
		final Path secretFile;
		final Path journalFile;
		final MultiplexedServerBridge bridge;
		private final Socket socket;

		ServerStopFixture(String name) throws Exception {
			secretFile = Files.createTempFile("mineagen-" + name + "-", ".txt");
			Files.writeString(secretFile, SECRET);
			journalFile = Files.createTempFile("mineagen-" + name + "-", ".json");
			Files.delete(journalFile);
			DurableActionJournal journal = DurableActionJournal.open(journalFile);
			bridge = new MultiplexedServerBridge(uninitializedManager(), 0, secretFile, ServerSocket::new, System::nanoTime, journal);
			bridge.start();
			socket = new Socket(MultiplexedServerBridge.LOOPBACK_HOST, bridge.boundPortForVerification());
			socket.setSoTimeout(2_000);
			authenticate(socket, new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8)),
					new BridgeEnvelopeCodec(), SECRET, null, "hello-" + name);
			JsonObject arguments = new JsonObject();
			arguments.addProperty("durationMs", 1000L);
			journal.acceptForTick(new ServerActionRequest(AgentId.random(), 1L, "accepted-before-stop", ActionType.WAIT, arguments,
					new ActionProvenance("codex", "gpt-5.6-sol", "high", "priority", name, 1L, "wait", 1L)), UUID.randomUUID());
			assertEquals(1, journal.stagedAcceptances().size(), "the accepted action waits for the next journal write");
		}

		void assertReleased(String when) throws Exception {
			assertTrue(((ServerSocket) readPrivateField(bridge, "serverSocket")).isClosed(), when + " releases the bridge port");
			assertTrue(readPrivateField(bridge, "session") == null, when + " leaves no session");
			assertTrue((boolean) readPrivateField(readPrivateField(bridge, "actionJournal"), "closed"), when + " closes the journal");
			try (DurableActionJournal reopened = DurableActionJournal.open(journalFile)) {
				assertEquals("accepted-before-stop", reopened.snapshot().getFirst().request().actionId(), when + " writes the journal first");
			}
		}

		@Override
		public void close() throws IOException {
			socket.close();
			bridge.close();
			deleteIfExists(secretFile);
			deleteIfExists(journalFile);
		}
	}

	private static void verifyFailedBindClosesEverySocket() {
		MultiplexedServerBridge bridge = null;
		try (ServerSocket conflict = new ServerSocket(0, 1, InetAddress.getByName(MultiplexedServerBridge.LOOPBACK_HOST))) {
			int port = conflict.getLocalPort();
			bridge = MultiplexedServerBridge.withPreparedSecret(
					uninitializedManager(), port, "0123456789abcdef0123456789abcdef");
			List<ServerSocket> candidates = new ArrayList<>();
			MultiplexedServerBridge.ServerSocketFactory socketFactory = () -> {
				ServerSocket candidate = new ServerSocket();
				candidates.add(candidate);
				return candidate;
			};

			MultiplexedServerBridge retryingBridge = bridge;
			for (int attempt = 0; attempt < 4; attempt++) {
				assertThrows(BridgeProtocolException.class, () -> retryingBridge.start(socketFactory),
						"occupied bridge port rejects retry " + attempt);
			}
			assertEquals(4, candidates.size(), "each occupied-port retry creates one candidate socket");
			assertTrue(candidates.stream().allMatch(ServerSocket::isClosed),
					"every candidate socket closes when bind fails before bridge ownership transfer");
		} catch (IOException exception) {
			throw new AssertionError("failed-bind socket cleanup verification failed", exception);
		} finally {
			if (bridge != null) bridge.close();
		}
	}

	private static void verifyLaunchIdentityAndReconnectGeneration() {
		MultiplexedServerBridge bridge = null;
		Path secretFile = null;
		try {
			String secret = "0123456789abcdef0123456789abcdef";
			String launchId = "00000000-0000-0000-0000-000000000881";
			secretFile = Files.createTempFile("mineagen-launch-identity-", ".txt");
			Files.writeString(secretFile, secret);
			bridge = new MultiplexedServerBridge(uninitializedManager(), 0, secretFile);
			bridge.start();
			BridgeEnvelopeCodec codec = new BridgeEnvelopeCodec();
			long firstGeneration;
			try (Socket socket = new Socket(MultiplexedServerBridge.LOOPBACK_HOST, bridge.boundPortForVerification());
				 BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
				socket.setSoTimeout(2_000);
				BridgeEnvelope acknowledgement = authenticate(socket, reader, codec, secret, launchId, "hello-launch-1");
				assertEquals(launchId, acknowledgement.payload().get("launchId").getAsString(),
						"hello acknowledgement echoes the owned launch identity");
				assertEquals(launchId, bridge.authenticatedLaunchId(),
						"bridge publishes the exact authenticated launch identity");
				firstGeneration = bridge.authenticatedSessionGeneration();
				assertTrue(firstGeneration > 0L, "first authenticated socket receives a positive session generation");
			}
			MultiplexedServerBridge activeBridge = bridge;
			awaitCondition(() -> !activeBridge.authenticated(), "closed authenticated socket releases bridge authentication");
			awaitCondition(activeBridge::coordinatorDisconnectPendingForVerification,
					"closed authenticated socket schedules coordinator cleanup");
			bridge.tick();
			try (Socket socket = new Socket(MultiplexedServerBridge.LOOPBACK_HOST, bridge.boundPortForVerification());
				 BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
				socket.setSoTimeout(2_000);
				authenticate(socket, reader, codec, secret, launchId, "hello-launch-2");
				assertTrue(bridge.authenticatedSessionGeneration() > firstGeneration,
						"replacement authentication advances the bridge session generation");
			}
		} catch (Exception exception) {
			throw new AssertionError("launch identity bridge verification failed", exception);
		} finally {
			if (bridge != null) bridge.close();
			deleteIfExists(secretFile);
		}
	}

	private static void verifyReplacementHandshakeDrainsPreviousDisconnect() {
		MultiplexedServerBridge bridge = null;
		Path secretFile = null;
		try {
			String secret = "0123456789abcdef0123456789abcdef";
			secretFile = Files.createTempFile("mineagen-replacement-disconnect-", ".txt");
			Files.writeString(secretFile, secret);
			AgentManager manager = uninitializedManager();
			AgentRecord record = manager.registry().create("gpt-5.6-sol", "high", Optional.of("Disconnect"), 1_000L);
			manager.registry().setAutomaticProgress(record.agentId(), false, 1_001L);
			manager.registry().start(record.agentId(), "remain owned until cleanup", 1_002L);
			bridge = new MultiplexedServerBridge(manager, 0, secretFile);
			bridge.start();
			BridgeEnvelopeCodec codec = new BridgeEnvelopeCodec();
			try (Socket socket = new Socket(MultiplexedServerBridge.LOOPBACK_HOST, bridge.boundPortForVerification());
				 BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
				socket.setSoTimeout(2_000);
				authenticate(socket, reader, codec, secret, null, "hello-before-replacement");
			}

			MultiplexedServerBridge activeBridge = bridge;
			awaitCondition(activeBridge::coordinatorDisconnectPendingForVerification,
					"previous authenticated session schedules coordinator cleanup");
			assertEquals(AgentLifecycleState.STARTING, manager.registry().require(record.agentId()).state(),
					"pending cleanup leaves the previous lifecycle active");
			assertEquals(0L, coordinatorGeneration(bridge),
					"pending cleanup has not fenced coordinator-owned actions early");

			CountDownLatch replacementSnapshot = new CountDownLatch(1);
			CountDownLatch replacementCommitted = new CountDownLatch(1);
			AtomicBoolean cleanupVisibleAtCommit = new AtomicBoolean();
			AtomicInteger commitCount = new AtomicInteger();
			bridge.setHandshakeSnapshotHookForVerification(replacementSnapshot::countDown);
			bridge.setHandshakeCommittedHookForVerification(ignored -> {
				commitCount.incrementAndGet();
				cleanupVisibleAtCommit.set(
						manager.registry().require(record.agentId()).state() == AgentLifecycleState.DISCONNECTED
								&& coordinatorGeneration(activeBridge) == 1L
				);
				replacementCommitted.countDown();
			});

			try (Socket socket = new Socket(MultiplexedServerBridge.LOOPBACK_HOST, bridge.boundPortForVerification());
				 BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
				socket.setSoTimeout(2_000);
				writeHello(socket, reader, codec, secret, null, "hello-replacement-disconnect-race");
				awaitLatch(replacementSnapshot, "replacement handshake captures its registry snapshot");
				assertTrue(!replacementCommitted.await(100L, java.util.concurrent.TimeUnit.MILLISECONDS),
						"replacement handshake waits for the previous disconnect cleanup");
				assertTrue(activeBridge.coordinatorDisconnectPendingForVerification(),
						"replacement handshake preserves the previous disconnect marker");

				bridge.tick();
				awaitLatch(replacementCommitted, "replacement handshake commits after disconnect cleanup");
				assertEquals("hello_ack", codec.decode(reader.readLine()).type(),
						"replacement handshake acknowledges after cleanup");
				assertTrue(cleanupVisibleAtCommit.get(),
						"lifecycle and action cleanup complete before replacement commit");
				assertEquals(1, commitCount.get(), "replacement handshake commits once");
				assertEquals(AgentLifecycleState.DISCONNECTED, manager.registry().require(record.agentId()).state(),
						"previous active lifecycle disconnects exactly once");
				assertEquals(1L, coordinatorGeneration(bridge),
						"previous coordinator action ownership is fenced exactly once");

				bridge.tick();
				assertEquals(1, commitCount.get(), "later ticks do not recommit the replacement handshake");
				assertEquals(1L, coordinatorGeneration(bridge),
						"later ticks do not repeat previous coordinator cleanup");
			}
		} catch (Exception exception) {
			throw new AssertionError("replacement handshake disconnect cleanup verification failed", exception);
		} finally {
			if (bridge != null) bridge.close();
			deleteIfExists(secretFile);
		}
	}

	private static void verifyHandshakeSnapshotAvoidsRegistryLockInversion() {
		MultiplexedServerBridge bridge = null;
		Path secretFile = null;
		CountDownLatch releaseSnapshot = new CountDownLatch(1);
		try {
			String secret = "0123456789abcdef0123456789abcdef";
			secretFile = Files.createTempFile("mineagen-handshake-lock-order-", ".txt");
			Files.writeString(secretFile, secret);
			AgentManager manager = uninitializedManager();
			manager.registry().create("gpt-5.6-sol", "high", Optional.of("LockOrder"), 1_000L);
			bridge = new MultiplexedServerBridge(manager, 0, secretFile);
			CountDownLatch snapshotCaptured = new CountDownLatch(1);
			bridge.setHandshakeSnapshotHookForVerification(() -> {
				snapshotCaptured.countDown();
				awaitLatch(releaseSnapshot, "lock-order handshake snapshot released");
			});
			bridge.start();
			BridgeEnvelopeCodec codec = new BridgeEnvelopeCodec();
			try (Socket socket = new Socket(MultiplexedServerBridge.LOOPBACK_HOST, bridge.boundPortForVerification());
				 BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
				socket.setSoTimeout(2_000);
				writeHello(socket, reader, codec, secret, null, "hello-lock-order");
				awaitLatch(snapshotCaptured, "handshake captures registry state before publication");
				synchronized (manager.registry()) {
					releaseSnapshot.countDown();
					assertEquals("hello_ack", codec.decode(reader.readLine()).type(),
							"handshake publishes without reacquiring the registry under publicationLock");
				}
				assertTrue(bridge.authenticated(), "lock-order handshake commits while the registry monitor is held");
			}
		} catch (Exception exception) {
			throw new AssertionError("handshake registry lock-order verification failed", exception);
		} finally {
			releaseSnapshot.countDown();
			if (bridge != null) bridge.close();
			deleteIfExists(secretFile);
		}
	}

	private static void verifyHandshakeResnapshotsLifecycleRaces() {
		verifyRemovalDuringHandshakeResnapshots();
		verifyTransitionDuringHandshakePublishesOnce();
	}

	/** Takes the full handshake limit, so the core verification runs it beside its other checks. */
	public static int verifyHandshakeDeadline() {
		MultiplexedServerBridge bridge = null;
		Path secretFile = null;
		try {
			String secret = "0123456789abcdef0123456789abcdef";
			secretFile = Files.createTempFile("mineagen-handshake-deadline-", ".txt");
			Files.writeString(secretFile, secret);
			bridge = new MultiplexedServerBridge(uninitializedManager(), 0, secretFile);
			MultiplexedServerBridge activeBridge = bridge;
			AtomicBoolean churn = new AtomicBoolean(true);
			java.util.concurrent.atomic.AtomicInteger snapshots = new java.util.concurrent.atomic.AtomicInteger();
			bridge.setHandshakeSnapshotHookForVerification(() -> {
				if (!churn.get()) return;
				snapshots.incrementAndGet();
				activeBridge.withinPublicationBoundary(() -> null);
			});
			bridge.start();
			BridgeEnvelopeCodec codec = new BridgeEnvelopeCodec();
			try (Socket socket = new Socket(MultiplexedServerBridge.LOOPBACK_HOST, bridge.boundPortForVerification());
				 BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
				socket.setSoTimeout(8_000);
				writeHello(socket, reader, codec, secret, null, "hello-deadline-churn");
				assertTrue(reader.readLine() == null, "snapshot churn closes the session at the handshake deadline");
				assertTrue(snapshots.get() > 1, "snapshot churn retried before the handshake deadline");
			}
			awaitCondition(() -> !activeBridge.authenticated(), "expired handshake releases the bridge session");
			return 3;
		} catch (Exception exception) {
			throw new AssertionError("handshake snapshot deadline verification failed", exception);
		} finally {
			if (bridge != null) bridge.close();
			deleteIfExists(secretFile);
		}
	}

	private static void verifyRemovalDuringHandshakeResnapshots() {
		MultiplexedServerBridge bridge = null;
		Path secretFile = null;
		CountDownLatch releaseSnapshot = new CountDownLatch(1);
		try {
			String secret = "0123456789abcdef0123456789abcdef";
			secretFile = Files.createTempFile("mineagen-removal-handshake-", ".txt");
			Files.writeString(secretFile, secret);
			AgentManager manager = uninitializedManager();
			AgentRecord record = manager.registry().create("gpt-5.6-sol", "high", Optional.of("Removed"), 1_000L);
			bridge = new MultiplexedServerBridge(manager, 0, secretFile);
			AtomicBoolean firstSnapshot = new AtomicBoolean(true);
			CountDownLatch snapshotTaken = new CountDownLatch(1);
			bridge.setHandshakeSnapshotHookForVerification(() -> {
				if (!firstSnapshot.compareAndSet(true, false)) return;
				snapshotTaken.countDown();
				awaitLatch(releaseSnapshot, "removal handshake snapshot released");
			});
			bridge.start();
			BridgeEnvelopeCodec codec = new BridgeEnvelopeCodec();
			try (Socket socket = new Socket(MultiplexedServerBridge.LOOPBACK_HOST, bridge.boundPortForVerification());
				 BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
				socket.setSoTimeout(2_000);
				writeHello(socket, reader, codec, secret, null, "hello-removal-race");
				awaitLatch(snapshotTaken, "handshake captured the pre-removal registry");
				MultiplexedServerBridge activeBridge = bridge;
				AtomicBoolean managerRemovalBoundaryUsed = new AtomicBoolean();
				manager.setRuntimeHooks(new AgentRuntimeHooks() {
					@Override
					public <T> T withinPublicationBoundary(java.util.function.Supplier<T> publication) {
						managerRemovalBoundaryUsed.set(true);
						return activeBridge.withinPublicationBoundary(publication);
					}

					@Override
					public void onRemoved(AgentId agentId, long terminalRevision) {
						activeBridge.onRemoved(agentId, terminalRevision);
					}
				});
				manager.remove(record.agentId().toString());
				assertTrue(managerRemovalBoundaryUsed.get(),
						"manager removal enters the bridge publication boundary before onRemoved");
				releaseSnapshot.countDown();
				BridgeEnvelope acknowledgement = codec.decode(reader.readLine());
				assertEquals(0, acknowledgement.payload().getAsJsonArray("registry").size(),
						"removal during authentication retries the snapshot without closing the candidate session");
				assertTrue(bridge.authenticated(), "removal race leaves the resnapshotted session authenticated");
			}
		} catch (Exception exception) {
			throw new AssertionError("removal handshake race verification failed", exception);
		} finally {
			releaseSnapshot.countDown();
			if (bridge != null) bridge.close();
			deleteIfExists(secretFile);
		}
	}

	private static void verifyTransitionDuringHandshakePublishesOnce() {
		MultiplexedServerBridge bridge = null;
		Path secretFile = null;
		CountDownLatch releaseSnapshot = new CountDownLatch(1);
		try {
			String secret = "0123456789abcdef0123456789abcdef";
			secretFile = Files.createTempFile("mineagen-transition-handshake-", ".txt");
			Files.writeString(secretFile, secret);
			AgentManager manager = uninitializedManager();
			AgentRecord record = manager.registry().create("gpt-5.6-sol", "high", Optional.of("Starting"), 1_000L);
			bridge = new MultiplexedServerBridge(manager, 0, secretFile);
			AtomicBoolean firstSnapshot = new AtomicBoolean(true);
			CountDownLatch snapshotTaken = new CountDownLatch(1);
			bridge.setHandshakeSnapshotHookForVerification(() -> {
				if (!firstSnapshot.compareAndSet(true, false)) return;
				snapshotTaken.countDown();
				awaitLatch(releaseSnapshot, "transition handshake snapshot released");
			});
			bridge.start();
			BridgeEnvelopeCodec codec = new BridgeEnvelopeCodec();
			try (Socket socket = new Socket(MultiplexedServerBridge.LOOPBACK_HOST, bridge.boundPortForVerification());
				 BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
				socket.setSoTimeout(2_000);
				writeHello(socket, reader, codec, secret, null, "hello-transition-race");
				awaitLatch(snapshotTaken, "handshake captured the pre-transition registry");
				AgentTransition transition = manager.registry().start(record.agentId(), "publish exactly once", 1_001L);
				bridge.onTransition(transition);
				releaseSnapshot.countDown();
				BridgeEnvelope acknowledgement = codec.decode(reader.readLine());
				JsonObject published = acknowledgement.payload().getAsJsonArray("registry").get(0).getAsJsonObject();
				assertEquals(AgentLifecycleState.STARTING.name(), published.get("state").getAsString(),
						"transition during authentication is folded into the retried handshake snapshot");
				socket.setSoTimeout(150);
				try {
					reader.readLine();
					throw new AssertionError("transition race published a duplicate lifecycle frame");
				} catch (SocketTimeoutException expected) {
					assertTrue(true, "transition race emits no duplicate queue or start frame after hello_ack");
				}
			}
		} catch (Exception exception) {
			throw new AssertionError("transition handshake race verification failed", exception);
		} finally {
			releaseSnapshot.countDown();
			if (bridge != null) bridge.close();
			deleteIfExists(secretFile);
		}
	}

	private static void verifyImmediateHandshakeClosePreservesDisconnect() {
		MultiplexedServerBridge bridge = null;
		Path secretFile = null;
		try {
			String secret = "0123456789abcdef0123456789abcdef";
			secretFile = Files.createTempFile("mineagen-immediate-close-", ".txt");
			Files.writeString(secretFile, secret);
			bridge = new MultiplexedServerBridge(uninitializedManager(), 0, secretFile);
			bridge.setHandshakeCommittedHookForVerification(session -> {
				try {
					session.close();
				} catch (Exception exception) {
					throw new AssertionError(exception);
				}
			});
			bridge.start();
			BridgeEnvelopeCodec codec = new BridgeEnvelopeCodec();
			try (Socket socket = new Socket(MultiplexedServerBridge.LOOPBACK_HOST, bridge.boundPortForVerification());
				 BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
				writeHello(socket, reader, codec, secret, null, "hello-immediate-close");
				MultiplexedServerBridge activeBridge = bridge;
				awaitCondition(activeBridge::coordinatorDisconnectPendingForVerification,
						"session close immediately after authentication preserves the pending disconnect");
			}
		} catch (Exception exception) {
			throw new AssertionError("immediate handshake close verification failed", exception);
		} finally {
			if (bridge != null) bridge.close();
			deleteIfExists(secretFile);
		}
	}

	private static void verifyPendingRegistrationMarkerIsFenced() {
		try {
			AgentManager manager = uninitializedManager();
			AgentRecord record = manager.registry().create("gpt-5.6-sol", "high", Optional.of("Pending"), 1_000L);
			Set<AgentId> pending = pendingRegistrations(manager);
			pending.add(record.agentId());
			assertTrue(MultiplexedServerBridge.registeredObservationIds(manager.coordinatorVisibleRecords()).isEmpty(),
					"pending registrations stay out of observation scheduling");
			AtomicBoolean inBoundary = new AtomicBoolean();
			AtomicBoolean removedInsideBoundary = new AtomicBoolean();
			manager.setRuntimeHooks(new AgentRuntimeHooks() {
				@Override
				public boolean onCreated(AgentRecord created) {
					assertTrue(inBoundary.get(), "registration hook runs inside the publication boundary");
					return true;
				}

				@Override
				public <T> T withinPublicationBoundary(java.util.function.Supplier<T> publication) {
					inBoundary.set(true);
					try {
						T result = publication.get();
						removedInsideBoundary.set(!pending.contains(record.agentId()));
						return result;
					} finally {
						inBoundary.set(false);
					}
				}
			});
			Method publish = AgentManager.class.getDeclaredMethod("publishPendingRegistration", AgentRecord.class);
			publish.setAccessible(true);
			publish.invoke(manager, record);
			assertTrue(removedInsideBoundary.get(),
					"pending registration marker clears before the publication boundary opens");
			assertEquals(List.of(record), manager.coordinatorVisibleRecords(),
					"published registration becomes observation-eligible after the fenced commit");
		} catch (ReflectiveOperationException exception) {
			throw new AssertionError("pending registration fence verification failed", exception);
		}
	}

	private static void verifyCompletionResultFacts() {
		GoalCompletionVerifier.VerificationResult verification = new GoalCompletionVerifier.VerificationResult(
				false,
				7L,
				"PREDICATE_FAILED",
				List.of(
						new GoalEvidence.Fact("inventory_contains", false, "minecraft:iron_pickaxe x1", "minecraft:iron_pickaxe x0"),
						new GoalEvidence.Fact("position_within", true, "12.0,64.0,12.0 radius=2.0", "12.0,64.0,13.25 stableTicks=1")
				)
		);
		String goalFingerprint = "a".repeat(64);
		JsonObject payload = MultiplexedServerBridge.completionResultPayload(7L, "trace-java-1", goalFingerprint, verification);
		assertEquals(2, payload.getAsJsonArray("facts").size(), "completion result retains every verifier fact");
		assertEquals(goalFingerprint, payload.get("goalFingerprint").getAsString(), "completion result retains the immutable goal fingerprint");
		assertEquals("minecraft:iron_pickaxe x1", payload.getAsJsonArray("facts").get(0).getAsJsonObject().get("expectedValue").getAsString(), "completion result retains expected value");
		assertEquals("minecraft:iron_pickaxe x0", payload.getAsJsonArray("facts").get(0).getAsJsonObject().get("observedValue").getAsString(), "completion result retains observed value");
		assertEquals("Still need iron pickaxe x1. I'll keep working.",
				dev.agaminggod.mineagen.server.AgentActivityPresentation.goalNotComplete(verification.facts()),
				"rejected completion feedback explains that work will continue");
		GoalCompletionVerifier.VerificationResult waiting = new GoalCompletionVerifier.VerificationResult(
				false, 7L, "PREDICATE_FAILED",
				List.of(new GoalEvidence.Fact("operator_confirmed", false, "operator confirmation", "not confirmed"))
		);
		assertEquals("Finished the work. Waiting for your confirmation.",
				dev.agaminggod.mineagen.server.AgentActivityPresentation.goalNotComplete(waiting.facts()),
				"manual confirmation feedback does not falsely claim the agent is continuing");
	}

	private static void verifyTraceWireValidation() {
		AgentId agent = AgentId.parse("00000000-0000-0000-0000-000000000001");
		String traceId = "trace-java-1";
		ActionProvenance provenance = new ActionProvenance(
				"codex", "gpt-5.6-sol", "high", "priority", "program-1-1", 1L, "step-1", 1L
		);
		ActionProvenance tracedProvenance = new ActionProvenance(
				"codex", "gpt-5.6-sol", "high", "priority", "program-1-1", 1L, "step-1", 1L, traceId
		);
		JsonObject payload = new JsonObject();
		payload.addProperty("traceId", traceId);
		payload.addProperty("goalRevision", 1L);
		payload.addProperty("actionId", "action-1");
		payload.addProperty("actionType", "wait");
		JsonObject arguments = new JsonObject();
		arguments.addProperty("durationMs", 1L);
		payload.add("arguments", arguments);
		JsonObject wireProvenance = new JsonObject();
		wireProvenance.addProperty("provider", "codex");
		wireProvenance.addProperty("model", "gpt-5.6-sol");
		wireProvenance.addProperty("reasoningEffort", "high");
		wireProvenance.addProperty("serviceTier", "priority");
		wireProvenance.addProperty("programId", "program-1-1");
		wireProvenance.addProperty("programVersion", 1L);
		wireProvenance.addProperty("sourceStepId", "step-1");
		wireProvenance.addProperty("eventSequence", 1L);
		wireProvenance.addProperty("traceId", traceId);
		wireProvenance.addProperty("watcherId", "watcher-0");
		payload.add("provenance", wireProvenance);
		ServerActionRequest request = MultiplexedServerBridge.decodeActionRequest(
				new BridgeEnvelope(2, "server-instance", agent.toString(), "action_command", "message-1", payload)
		);
		assertEquals(traceId, request.traceId(), "action request retains the trace ID");
		assertEquals("watcher-0", request.provenance().watcherId(), "action request retains watcher provenance");
		// provenance.issuer is optional (older coordinators omit it), audit-only, and limited to the known issuers.
		assertTrue(MultiplexedServerBridge.actionIssuer(payload) == null, "an older coordinator's command has no issuer");
		wireProvenance.addProperty("issuer", "standing_order");
		assertEquals("standing_order", MultiplexedServerBridge.actionIssuer(payload), "the explicit issuer is read");
		BridgeEnvelope issued = new BridgeEnvelope(2, "server-instance", agent.toString(), "action_command", "message-1", payload);
		assertEquals(request.provenance(), MultiplexedServerBridge.decodeActionRequest(issued).provenance(), "the issuer stays out of the provenance identity");
		wireProvenance.addProperty("issuer", "native-");
		BridgeEnvelope unknown = new BridgeEnvelope(2, "server-instance", agent.toString(), "action_command", "message-1", payload);
		assertThrowsBridgeCode(() -> MultiplexedServerBridge.decodeActionRequest(unknown), "INVALID_PROVENANCE", "an unknown issuer is rejected");
		wireProvenance.remove("issuer");
		ServerActionProgress progress = new ServerActionProgress(agent, 1L, "action-1", ActionType.WAIT, traceId, 0.5D, 1L, 2L);
		ServerActionResult result = new ServerActionResult(agent, 1L, "action-1", ActionType.WAIT, traceId, ServerActionState.SUCCEEDED, "DONE", "", 2L, 3L);
		assertEquals(traceId, progress.traceId(), "first progress retains the action trace ID");
		assertEquals(traceId, result.traceId(), "terminal result retains the action trace ID");
		ServerActionObservation evidence = new ServerActionObservation(
				42L, 1_750_000_000_250L,
				new ServerActionObservation.Position(1.0D, 64.0D, 2.0D),
				null, 0.0D, 0.0D, null,
				new ServerActionObservation.RayTarget("block", new ServerActionObservation.Position(2.0D, 64.0D, 2.0D), "minecraft:oak_log", "north", 3.0D),
				new ServerActionObservation.Reach(3.0D, 4.5D, true),
				new ServerActionObservation.Target("block", new ServerActionObservation.Position(2.0D, 64.0D, 2.0D), "minecraft:oak_log", "minecraft:oak_log", "minecraft:oak_log", "minecraft:oak_log", false, null, null, null),
				new ServerActionObservation.Progress(0.25D, "block_damage", true)
		);
		JsonObject evidenceWire = invokeActionObservationPayload(evidence);
		assertEquals(42L, evidenceWire.get("worldTick").getAsLong(), "action evidence preserves the server world tick");
		assertEquals("minecraft:oak_log", evidenceWire.getAsJsonObject("lookedAt").get("id").getAsString(), "action evidence preserves the server ray target");
		assertEquals("block_damage", evidenceWire.getAsJsonObject("progress").get("basis").getAsString(), "action evidence preserves the factual progress basis");
		assertTrue(!evidenceWire.has("onGround") && !evidenceWire.has("teleportTick"), "action evidence omits grounding and teleport facts it does not have");
		ServerActionObservation grounded = new ServerActionObservation(42L, 1_750_000_000_250L,
				new ServerActionObservation.Position(1.0D, 64.0D, 2.0D), null, 0.0D, 0.0D, null, null, null, null, null, true, 40L);
		JsonObject groundedWire = invokeActionObservationPayload(grounded);
		assertEquals(true, groundedWire.get("onGround").getAsBoolean(), "navigation evidence carries the body's grounding");
		assertEquals(40L, groundedWire.get("teleportTick").getAsLong(), "navigation evidence carries a recent teleport tick");
		java.util.Set<String> olderKeys = java.util.Set.of("worldTick", "observedAtEpochMs", "position", "velocity", "yaw", "pitch", "collision", "lookedAt", "reach", "target", "progress");
		assertTrue(olderKeys.containsAll(invokeActionObservationPayload(grounded, false).keySet()), "an older coordinator gets only the action evidence keys it accepts");
		assertThrows(IllegalArgumentException.class, () -> new ServerActionRequest(agent, 1L, "action-1", ActionType.WAIT, arguments, tracedProvenance, "trace-other"),
				"direct request construction rejects mismatched top-level and provenance traces");
		ServerActionRequest legacy = new ServerActionRequest(agent, 1L, "action-legacy", ActionType.WAIT, arguments, provenance);
		assertThrowsCode(() -> new ServerActionExecutor(uninitializedManager(), ignored -> { }).submitProgramPrimitive(legacy), "MISSING_TRACE_ID");
		JsonObject mismatched = payload.deepCopy();
		mismatched.getAsJsonObject("provenance").addProperty("traceId", "trace-other");
		assertThrows(BridgeProtocolException.class, () -> MultiplexedServerBridge.decodeActionRequest(
				new BridgeEnvelope(2, "server-instance", agent.toString(), "action_command", "message-mismatch", mismatched)),
				"mismatched wire trace IDs fail closed");
		assertThrows(IllegalArgumentException.class, () -> new ServerActionRequest(agent, 1L, "action-1", ActionType.WAIT, arguments, provenance, ""), "blank trace ID is typed validation");
		assertThrows(IllegalArgumentException.class, () -> new ServerActionRequest(agent, 1L, "action-1", ActionType.WAIT, arguments, provenance, "ÃƒÂ°Ã…Â¸Ã¢â€žÂ¢Ã¢â‚¬Å¡".repeat(40)), "overlong UTF-8 trace ID is typed validation");
	}

	private static void verifyAtomicConversationWakePublication() {
		MultiplexedServerBridge bridge = null;
		Path secretFile = null;
		try {
			String secret = "0123456789abcdef0123456789abcdef";
			secretFile = Files.createTempFile("mineagen-conversation-secret-", ".txt");
			Files.writeString(secretFile, secret);
			AgentManager manager = uninitializedManager();
			AgentRecord idle = manager.registry().create("gpt-5.6-sol", "high", Optional.of("WakeTarget"), 1_000L);
			ConversationEvent event = new ConversationEvent(
					idle.agentId(), "00000000-0000-0000-0000-000000000099", idle.agentId().toString(),
					ConversationAudience.DIRECT, ConversationKind.PLAYER_MESSAGE, "Can you respond?",
					0L, 1_001L, 1L, "minecraft:overworld"
			);
			bridge = new MultiplexedServerBridge(manager, 0, secretFile);
			MultiplexedServerBridge activeBridge = bridge;
			dev.agaminggod.mineagen.agent.AgentDomainException disconnected = assertThrowsDomain(
					() -> activeBridge.publishConversationEvent(event, Optional.of(testGoal("Respond to the player message."))),
					"COORDINATOR_DISCONNECTED"
			);
			assertEquals(
					"AI agent coordinator is offline; check logs/mineagen-coordinator-error.log for the startup cause",
					disconnected.getMessage(),
					"disconnected delivery reports the actual coordinator state instead of guessing authentication"
			);
			assertEquals(idle, manager.registry().require(idle.agentId()),
					"disconnected conversation publication leaves the exact idle record");

			bridge.start();
			BridgeEnvelopeCodec codec = new BridgeEnvelopeCodec();
			String transactionId;
			try (Socket socket = new Socket(MultiplexedServerBridge.LOOPBACK_HOST, bridge.boundPortForVerification());
				 BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
				socket.setSoTimeout(2_000);
				BridgeEnvelope helloAck = authenticate(socket, reader, codec, secret, null, "hello-atomic-wake");
				JsonObject ready = new JsonObject();
				ready.addProperty("goalRevision", idle.goalRevision());
				writeEnvelope(socket, codec, new BridgeEnvelope(
						2, helloAck.serverInstanceId(), idle.agentId().toString(), "agent_ready", "ready-before-atomic-wake", ready
				));
				awaitCondition(() -> {
					// Await inbound readiness without manufacturing publication ticks in
					// this spin loop; heartbeat output can otherwise fill the agent queue.
					activeBridge.startTick();
					return activeBridge.coordinatorReadyForVerification(idle.agentId());
				}, "conversation fixture acknowledges coordinator readiness before publishing a wake");

				bridge.publishConversationEvent(event, Optional.of(testGoal("Respond to the player message.")));
				BridgeEnvelope wake = pollBridgeResponseOfType(
						bridge, socket, reader, codec, "conversation_wake", null);
				assertEquals("conversation_wake", wake.type(), "conversation and lifecycle start cross the wire as one transaction");
				transactionId = wake.payload().get("transactionId").getAsString();
				assertEquals(
						manager.pendingConversationWakes().getFirst(),
						new PendingConversationWakeCodec().decode(
								new PendingConversationWakeCodec().encode(manager.pendingConversationWakes().getFirst())
						),
						"durable conversation wake round-trips without losing transaction identity or message context"
				);
				PendingGoalDraft draft = new PendingGoalDraft(
						UUID.fromString("00000000-0000-0000-0000-000000000201"),
						idle.agentId(),
						UUID.fromString("00000000-0000-0000-0000-000000000099"),
						"Get a good pickaxe",
						Optional.of(new GoalPredicate.InventoryContains("minecraft:iron_pickaxe", 1)),
						DraftIntent.REPLACE_OR_QUEUE,
						1_002L,
						1L,
						manager.registry().require(idle.agentId()).currentGoal().map(dev.agaminggod.mineagen.agent.AgentGoal::goalId)
				);
				manager.stageGoalDraft(draft);
				assertThrowsCode(() -> manager.stageGoalDraft(draft), "DUPLICATE_GOAL_DRAFT");
				AgentSavedData restored = roundTripSavedData(savedData(manager));
				assertEquals(manager.pendingConversationWakes(), restored.conversationWakes(),
						"Minecraft SavedData round-trip retains the durable wake outbox");
				assertEquals(List.of(draft), restored.goalDrafts(),
						"Minecraft SavedData round-trip retains the clarification draft");
				assertEquals(manager.registry().require(idle.agentId()).currentGoal(),
						restored.registry().require(idle.agentId()).currentGoal(),
						"clarification draft persistence leaves the active goal unchanged");
				assertEquals(AgentLifecycleState.STARTING, restored.registry().require(idle.agentId()).state(),
						"Minecraft SavedData restore re-arms the pending wake at the same lifecycle boundary");
				assertEquals(1L, restored.registry().require(idle.agentId()).goalRevision(),
						"Minecraft SavedData restore preserves the pending wake revision");
				JsonObject conversation = wake.payload().getAsJsonObject("event");
				JsonObject control = wake.payload().getAsJsonObject("control");
				assertEquals(0L, conversation.get("goalRevision").getAsLong(), "conversation event retains the prior goal revision");
				assertEquals("start", control.get("operation").getAsString(), "conversation wake publishes a start operation");
				assertEquals(1L, control.get("goalRevision").getAsLong(), "conversation wake control advances the goal revision once");
				assertEquals("Respond to the player message.", control.get("goal").getAsString(), "conversation wake carries the generated response goal");
				assertEquals(AgentLifecycleState.STARTING, manager.registry().require(idle.agentId()).state(),
						"durable publication commits STARTING only after the transaction is staged");
			}
			MultiplexedServerBridge activeBridgeAfterDisconnect = bridge;
			awaitCondition(() -> !activeBridgeAfterDisconnect.observationPublicationForVerification().hasActiveSession(),
					"unacknowledged wake fixture observes its failed connection");
			bridge.tick();
			assertEquals(AgentLifecycleState.STARTING, manager.registry().require(idle.agentId()).state(),
					"an unacknowledged wake remains armed across coordinator disconnect");
			assertEquals(1L, manager.registry().require(idle.agentId()).goalRevision(),
					"disconnect recovery does not manufacture another goal revision");

			try (Socket socket = new Socket(MultiplexedServerBridge.LOOPBACK_HOST, bridge.boundPortForVerification());
				 BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
				socket.setSoTimeout(2_000);
				BridgeEnvelope helloAck = authenticate(socket, reader, codec, secret, null, "hello-replay-wake");
				BridgeEnvelope replay = codec.decode(reader.readLine());
				assertEquals("conversation_wake", replay.type(), "unacknowledged conversation wake is replayed after reconnect");
				assertEquals(transactionId, replay.payload().get("transactionId").getAsString(),
						"replay retains the stable transaction identity");
				assertEquals(1L, replay.payload().getAsJsonObject("control").get("goalRevision").getAsLong(),
						"replay retains the original goal revision");
				JsonObject acknowledgement = new JsonObject();
				acknowledgement.addProperty("transactionId", transactionId);
				acknowledgement.addProperty("goalRevision", 1L);
				socket.getOutputStream().write(codec.encode(new BridgeEnvelope(
						2, helloAck.serverInstanceId(), idle.agentId().toString(), "conversation_wake_ack",
						"ack-replayed-wake", acknowledgement
				)).getBytes(StandardCharsets.UTF_8));
				socket.getOutputStream().flush();
				MultiplexedServerBridge activeBridgeAfterAck = bridge;
				awaitCondition(() -> {
					activeBridgeAfterAck.startTick();
					return manager.pendingConversationWakes().getFirst().acknowledged();
				}, "matching coordinator acknowledgement is persisted");
				assertEquals(1, manager.pendingConversationWakes().size(),
						"acknowledgement retains replay context until the wake goal is terminal");
				JsonObject replayReady = new JsonObject();
				replayReady.addProperty("goalRevision", 1L);
				writeEnvelope(socket, codec, new BridgeEnvelope(
						2, helloAck.serverInstanceId(), idle.agentId().toString(), "agent_ready", "ready-after-replay", replayReady));
				awaitCondition(() -> {
					activeBridgeAfterAck.startTick();
					return activeBridgeAfterAck.coordinatorReadyForVerification(idle.agentId());
				}, "coordinator is ready to receive the next direct task after reconnect");
				AgentRecord priorRecord = manager.registry().require(idle.agentId());
				var priorWake = manager.pendingConversationWakes().getFirst();
				ConversationEvent nextTask = new ConversationEvent(
						idle.agentId(), event.sourceId(), idle.agentId().toString(),
						ConversationAudience.DIRECT, ConversationKind.PLAYER_MESSAGE, "Get an iron pickaxe now.",
						1L, 1_003L, 2L, "minecraft:overworld"
				);
				try {
					manager.startConversationWakeAtomically(nextTask, testGoal("Get an iron pickaxe."),
							(stagedWake, commit) -> { throw new IllegalStateException("publication failed"); });
					throw new AssertionError("failed replacement publication was accepted");
				} catch (IllegalStateException expected) {
					assertEquals("publication failed", expected.getMessage(), "replacement returns the publication failure");
				}
				assertEquals(priorRecord, manager.registry().require(idle.agentId()), "failed replacement keeps the prior active goal");
				assertEquals(List.of(priorWake), manager.pendingConversationWakes(), "failed replacement restores the prior durable message");
				bridge.publishConversationEvent(nextTask, Optional.of(testGoal("Get an iron pickaxe.")));
				BridgeEnvelope replacement = pollBridgeResponseOfType(bridge, socket, reader, codec, "conversation_wake", null);
				assertEquals(2L, replacement.payload().getAsJsonObject("control").get("goalRevision").getAsLong(),
						"direct new task advances the revision once while the old task is active");
				assertEquals("replace", replacement.payload().getAsJsonObject("control").get("operation").getAsString(),
						"direct new task cannot be mistaken for promotion of a queued goal by the coordinator");
				assertEquals("Get an iron pickaxe.", manager.registry().require(idle.agentId()).currentGoal().orElseThrow().prompt(),
						"direct new task replaces the old server goal");
				assertEquals(1, manager.pendingConversationWakes().size(), "new task replaces the old durable message instead of rejecting it");
				manager.registry().satisfyGoal(
						idle.agentId(),
						2L,
						new GoalEvidence(System.currentTimeMillis(), "operator_confirmed", List.of()),
						System.currentTimeMillis()
				);
				assertTrue(manager.pendingConversationWakes().isEmpty(),
						"terminal wake goal clears its durable replay context");
			}
		} catch (Exception exception) {
			throw new AssertionError("atomic conversation wake publication failed", exception);
		} finally {
			if (bridge != null) bridge.close();
			if (secretFile != null) {
				try {
					Files.deleteIfExists(secretFile);
				} catch (java.io.IOException exception) {
					throw new AssertionError("could not remove temporary conversation bridge secret", exception);
				}
			}
		}
	}

	/** Real domain records, handshake queue and writer, using only an in-memory unconnected socket. */
	private static void verifyRegistryFramingLocal() {
		try {
			var registry = dev.agaminggod.mineagen.agent.AgentRegistry.createDefault(() -> { }, ignored -> { });
			AgentRecord idle = registry.create("codex", "gpt-5.6-sol", "high", "priority", Optional.of("Framing"),
					dev.agaminggod.mineagen.agent.AgentGameMode.SURVIVAL, 1L);
			String prompt = "\u63a1\u96c6\ud83e\udeb5".repeat(1024);
			GoalSpec goal = GoalSpec.create(prompt, new GoalPredicate.InventoryContains("minecraft:oak_log", 1), 1L);
			registry.start(idle.agentId(), goal, 2L);
			for (int index = 0; index < 32; index++) registry.queue(idle.agentId(), goal, index + 3L);
			var registered = MultiplexedServerBridge.class.getDeclaredMethod("registeredPayload", AgentRecord.class);
			registered.setAccessible(true);
			JsonObject record = (JsonObject) registered.invoke(null, registry.require(idle.agentId()));
			JsonObject payload = new JsonObject();
			payload.addProperty("replyTo", "coordinator-hello");
			payload.addProperty("authenticated", true);
			JsonArray entries = new JsonArray(); entries.add(record); payload.add("registry", entries);
			BridgeEnvelope ack = new BridgeEnvelope(2, "server-framing", "server", "hello_ack", "snapshot-1", payload);
			BridgeEnvelopeCodec codec = new BridgeEnvelopeCodec();
			assertThrowsBridgeCode(() -> codec.publicationBytes(ack, false), "REGISTRY_FRAGMENT_CAPABILITY_REQUIRED", "legacy oversized snapshot fails with a capability error");
			assertTrue(codec.publicationBytes(ack, true) > BridgeEnvelopeCodec.MAX_LINE_BYTES, "legal default goal queue exceeds a single line");
			assertTrue(ack.encodedFrame() == null, "preflight does not allocate or cache the entire oversized registry wire frame");
			Object[] holder = new Object[1];
			java.io.ByteArrayOutputStream wire = new java.io.ByteArrayOutputStream() {
				@Override public void flush() {
					try { ((AutoCloseable) holder[0]).close(); } catch (Exception exception) { throw new AssertionError(exception); }
				}
			};
			Socket socket = new Socket() {
				@Override public java.io.OutputStream getOutputStream() { return wire; }
			};
			MultiplexedServerBridge bridge = MultiplexedServerBridge.withPreparedSecret(uninitializedManager(), 0, "0123456789abcdef0123456789abcdef");
			Class<?> sessionClass = Class.forName(MultiplexedServerBridge.class.getName() + "$Session");
			var constructor = sessionClass.getDeclaredConstructor(MultiplexedServerBridge.class, Socket.class);
			constructor.setAccessible(true);
			Object session = constructor.newInstance(bridge, socket); holder[0] = session;
			Field capability = sessionClass.getDeclaredField("registryFragments"); capability.setAccessible(true); capability.set(session, true);
			JsonObject headerPayload = payload.deepCopy(); headerPayload.add("registry", new JsonArray());
			BridgeEnvelope header = new BridgeEnvelope(2, "server-framing", "server", "hello_ack", ack.messageId(), headerPayload);
			Method complete = sessionClass.getDeclaredMethod("completeHandshake", List.class, String.class, long.class, List.class); complete.setAccessible(true);
			complete.invoke(session, List.of(header), null, 1L, List.of(registry.require(idle.agentId())));
			assertTrue((long) readPrivateField(session, "queuedBytes") < BridgeEnvelopeCodec.MAX_LINE_BYTES, "lazy snapshot charges only the small header and retains immutable record references");
			Method writer = sessionClass.getDeclaredMethod("writeLoop"); writer.setAccessible(true); writer.invoke(session);
			String[] lines = wire.toString(StandardCharsets.UTF_8).strip().split("\n");
			BridgeEnvelope begin = codec.decode(lines[0]);
			assertEquals(1, begin.payload().get("registryCount").getAsInt(), "oversized registry begins with its exact bounded count");
			assertEquals(0, begin.payload().getAsJsonArray("registry").size(), "begin cannot expose a partial registry");
			java.io.ByteArrayOutputStream assembled = new java.io.ByteArrayOutputStream();
			for (int index = 1; index < lines.length - 1; index++) {
				assertTrue(lines[index].getBytes(StandardCharsets.UTF_8).length <= BridgeEnvelopeCodec.MAX_LINE_BYTES, "every fragment remains inside the existing line bound");
				BridgeEnvelope fragment = codec.decode(lines[index]);
				assertEquals("registry_fragment", fragment.type(), "large per-agent entry is itself fragmented");
				assertEquals(index - 1, fragment.payload().get("index").getAsInt(), "fragment indices are contiguous");
				assembled.write(Base64.getDecoder().decode(fragment.payload().get("data").getAsString()));
			}
			JsonObject rebuilt = com.google.gson.JsonParser.parseString(assembled.toString(StandardCharsets.UTF_8)).getAsJsonObject();
			assertEquals(record, rebuilt, "production registered payload survives the production writer exactly");
			BridgeEnvelope end = codec.decode(lines[lines.length - 1]);
			assertEquals("registry_complete", end.type(), "explicit completion follows all entry bytes");
			assertEquals(ack.messageId(), end.payload().get("replyTo").getAsString(), "completion binds the exact snapshot");
			assertTrue(ack.encodedFrame() == null, "streaming does not cache a giant hello frame");
			assertEquals(0L, readPrivateField(session, "queuedBytes"), "teardown releases the logical byte charge");
			@SuppressWarnings("unchecked") var queue = (java.util.concurrent.ArrayBlockingQueue<BridgeEnvelope>) readPrivateField(session, "outbound");
			assertTrue(queue.isEmpty(), "teardown releases unsent logical publications");
			// The same delivery mechanism covers creation/update, not only reconnect hello.
			java.io.ByteArrayOutputStream live = new java.io.ByteArrayOutputStream();
			java.util.concurrent.atomic.AtomicLong ids = new java.util.concurrent.atomic.AtomicLong();
			codec.writePublication(new BridgeEnvelope(2, "server-framing", idle.agentId().toString(), "agent_registered", "live-1", record),
					true, () -> "live-part-" + ids.incrementAndGet(), live);
			assertTrue(live.toString(StandardCharsets.UTF_8).contains("registry_fragment"), "large live registration uses the same bounded writer");
			JsonObject small = new JsonObject(); small.addProperty("replyTo", "hello"); small.addProperty("authenticated", true); small.add("registry", new JsonArray());
			BridgeEnvelope legacy = new BridgeEnvelope(2, "server-framing", "server", "hello_ack", "small-1", small);
			java.io.ByteArrayOutputStream legacyWire = new java.io.ByteArrayOutputStream();
			codec.writePublication(legacy, true, () -> "unused", legacyWire);
			assertEquals(codec.encode(legacy), legacyWire.toString(StandardCharsets.UTF_8), "small negotiated hello remains byte-compatible");
			bridge.close();
		} catch (Exception exception) {
			throw new AssertionError("local registry framing verification failed", exception);
		}
	}

	/** Exercises the production writer without opening a listener or connecting a socket. */
	private static void verifyObservationWriterRacesSessionClose() {
		CountDownLatch writerCheckedSession = new CountDownLatch(1);
		CountDownLatch releaseWriter = new CountDownLatch(1);
		try {
			MultiplexedServerBridge bridge = MultiplexedServerBridge.withPreparedSecret(
					uninitializedManager(), 0, "0123456789abcdef0123456789abcdef");
			Class<?> sessionClass = Class.forName(MultiplexedServerBridge.class.getName() + "$Session");
			var constructor = sessionClass.getDeclaredConstructor(MultiplexedServerBridge.class, Socket.class);
			constructor.setAccessible(true);
			ShutdownRaceSocket socket = new ShutdownRaceSocket();
			Object session = constructor.newInstance(bridge, socket);
			((AtomicBoolean) readPrivateField(session, "authenticated")).set(true);
			Field sessionField = MultiplexedServerBridge.class.getDeclaredField("session");
			sessionField.setAccessible(true);
			sessionField.set(bridge, session);
			var publication = bridge.observationPublicationForVerification();
			MultiplexedServerBridge.onSessionAccepted(publication, session);
			Method writer = MultiplexedServerBridge.class.getDeclaredMethod(
					"sendObservationEnvelope", sessionClass, AgentId.class, JsonObject.class);
			writer.setAccessible(true);
			bridge.setObservationEnqueueHookForVerification(() -> {
				writerCheckedSession.countDown();
				awaitLatch(releaseWriter, "release observation writer after session check");
			});
			AgentId agent = AgentId.parse("00000000-0000-0000-0000-000000000001");
			var failure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
			var result = new java.util.concurrent.atomic.AtomicReference<MultiplexedServerBridge.ObservationPublication.Result>();
			Thread publisher = Thread.ofPlatform().daemon().name("observation-close-local-publisher").start(() -> {
				try {
					result.set(publication.publish(agent, session, observation(agent.toString(), 1_000L), (id, payload) -> {
						try {
							boolean accepted = (boolean) writer.invoke(bridge, session, id, payload);
							@SuppressWarnings("unchecked") var pending = (java.util.concurrent.ArrayBlockingQueue<BridgeEnvelope>) readPrivateField(session, "outbound");
							assertEquals(1, pending.size(), "actual writer enqueues exactly one observation before close");
							assertEquals("observation", pending.peek().type(), "queued frame is the production observation envelope");
							return accepted;
						} catch (ReflectiveOperationException exception) {
							throw new AssertionError("production observation writer failed", exception);
						}
					}));
				} catch (Throwable exception) {
					failure.set(exception);
				}
			});
			awaitLatch(writerCheckedSession, "production writer passed the session/open check");
			Thread closer = Thread.ofPlatform().daemon().name("observation-close-local-closer")
					.start(() -> sessionClose(session, failure));
			// A blocked closer proves teardown is contending inside the writer's critical window.
			awaitCondition(() -> closer.getState() == Thread.State.BLOCKED, "close contends with the in-flight writer");
			releaseWriter.countDown();
			publisher.join(2_000L);
			closer.join(2_000L);
			assertTrue(!publisher.isAlive() && !closer.isAlive(), "observation writer and close finish without lock inversion");
			if (failure.get() != null) throw new AssertionError("observation/close worker failed", failure.get());
			assertEquals(MultiplexedServerBridge.ObservationPublication.Result.COMMITTED, result.get(),
					"in-flight observation commits before close can clear its baseline");
			@SuppressWarnings("unchecked")
			var outbound = (java.util.concurrent.ArrayBlockingQueue<BridgeEnvelope>) readPrivateField(session, "outbound");
			assertEquals(0, outbound.size(), "close releases queued publications after the actual writer commits");
			assertEquals(0L, readPrivateField(session, "queuedBytes"), "close releases queued publication byte accounting");
			assertEquals(0, publication.retainedCount(), "close clears the committed baseline without a late resurrection");
			assertTrue(!publication.hasActiveSession() && socket.isClosed(), "close clears session ownership and releases transport");
			assertTrue(bridge.coordinatorDisconnectPendingForVerification(), "close schedules authenticated disconnect recovery");
			bridge.close();
		} catch (Exception exception) {
			throw new AssertionError("local observation writer/session close verification failed", exception);
		} finally {
			releaseWriter.countDown();
		}
	}

	private static void verifyAtomicPublicationRacesSessionClose() {
		MultiplexedServerBridge bridge = null;
		Path secretFile = null;
		try {
			String secret = "0123456789abcdef0123456789abcdef";
			secretFile = Files.createTempFile("mineagen-publication-close-race-", ".txt");
			Files.writeString(secretFile, secret);
			bridge = new MultiplexedServerBridge(uninitializedManager(), 0, secretFile);
			MultiplexedServerBridge activeBridge = bridge;
			bridge.start();
			BridgeEnvelopeCodec codec = new BridgeEnvelopeCodec();
			try (Socket socket = new Socket(MultiplexedServerBridge.LOOPBACK_HOST, bridge.boundPortForVerification());
				 BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
				socket.setSoTimeout(2_000);
				authenticate(socket, reader, codec, secret, null, "hello-publication-close-race");
				Object session = readPrivateField(bridge, "session");
				Object publicationLock = readPrivateField(bridge, "publicationLock");
				Method enqueuePair = session.getClass().getDeclaredMethod(
						"enqueuePair", BridgeEnvelope.class, BridgeEnvelope.class, Runnable.class);
				enqueuePair.setAccessible(true);
				BridgeEnvelope pairFirst = new BridgeEnvelope(
						2, "server-instance", "server", "heartbeat", "paired-rollback-first", new JsonObject());
				BridgeEnvelope pairSecond = new BridgeEnvelope(
						2, "server-instance", "server", "heartbeat", "paired-rollback-second", new JsonObject());
				try {
					enqueuePair.invoke(session, pairFirst, pairSecond,
							(Runnable) () -> { throw new IllegalStateException("paired callback failed"); });
					throw new AssertionError("failed paired callback was accepted");
				} catch (java.lang.reflect.InvocationTargetException exception) {
					assertTrue(exception.getCause() instanceof IllegalStateException,
							"paired callback failure is returned to the transaction owner");
				}
				@SuppressWarnings("unchecked")
				java.util.concurrent.ArrayBlockingQueue<BridgeEnvelope> outbound =
						(java.util.concurrent.ArrayBlockingQueue<BridgeEnvelope>) readPrivateField(session, "outbound");
				assertTrue(outbound.stream().noneMatch(envelope -> envelope.messageId().startsWith("paired-rollback-")),
						"failed paired callback publishes neither envelope");
				Method enqueueAtomically = session.getClass().getDeclaredMethod("enqueueAtomically", BridgeEnvelope.class, Runnable.class);
				enqueueAtomically.setAccessible(true);
				BridgeEnvelope envelope = new BridgeEnvelope(2, "server-instance", "server", "heartbeat", "publication-close-race", new JsonObject());
				CountDownLatch callbackEntered = new CountDownLatch(1);
				java.util.concurrent.atomic.AtomicReference<Throwable> enqueueFailure = new java.util.concurrent.atomic.AtomicReference<>();
				Thread enqueuer;
				Thread closer;
				synchronized (publicationLock) {
					enqueuer = Thread.ofPlatform().daemon().start(() -> {
						try {
							enqueueAtomically.invoke(session, envelope, (Runnable) () -> {
								callbackEntered.countDown();
								activeBridge.withinPublicationBoundary(() -> null);
							});
						} catch (java.lang.reflect.InvocationTargetException exception) {
							enqueueFailure.set(exception.getCause());
						} catch (ReflectiveOperationException exception) {
							enqueueFailure.set(exception);
						}
					});
					closer = Thread.ofPlatform().daemon().start(() -> sessionClose(session, enqueueFailure));
					assertTrue(!callbackEntered.await(100L, java.util.concurrent.TimeUnit.MILLISECONDS),
							"atomic enqueue acquires publicationLock before entering its transition callback");
				}
				enqueuer.join(2_000L);
				closer.join(2_000L);
				assertTrue(!enqueuer.isAlive() && !closer.isAlive(),
						"atomic publication and session close complete without lock-order deadlock");
				Throwable failure = enqueueFailure.get();
				if (failure != null && !(failure instanceof BridgeProtocolException)) {
					throw new AssertionError("atomic publication failed with an unexpected exception", failure);
				}
			} finally {
				if (bridge != null) bridge.close();
			}
		} catch (Exception exception) {
			throw new AssertionError("atomic publication/session close race verification failed", exception);
		} finally {
			deleteIfExists(secretFile);
		}
	}

	private static void sessionClose(Object session, java.util.concurrent.atomic.AtomicReference<Throwable> failure) {
		try {
			Method close = session.getClass().getDeclaredMethod("close");
			close.setAccessible(true);
			close.invoke(session);
		} catch (java.lang.reflect.InvocationTargetException exception) {
			failure.compareAndSet(null, exception.getCause());
		} catch (ReflectiveOperationException exception) {
			failure.compareAndSet(null, exception);
		}
	}

	private static Object readPrivateField(Object owner, String fieldName) throws ReflectiveOperationException {
		Field field = owner.getClass().getDeclaredField(fieldName);
		field.setAccessible(true);
		return field.get(owner);
	}

	private static long coordinatorGeneration(MultiplexedServerBridge bridge) {
		try {
			Object actionExecutor = readPrivateField(bridge, "actionExecutor");
			Field field = actionExecutor.getClass().getDeclaredField("coordinatorGeneration");
			field.setAccessible(true);
			return field.getLong(actionExecutor);
		} catch (ReflectiveOperationException exception) {
			throw new AssertionError("could not read coordinator action generation", exception);
		}
	}

	private static void verifyConversationAttention(AgentId agentId) {
		MultiplexedServerBridge.PublishedObservationState state =
				new MultiplexedServerBridge.PublishedObservationState(AgentConstants.DEFAULT_AGENT_LIMIT);
		JsonObject observation = new JsonObject();
		observation.addProperty("observedAtEpochMs", 1_000L);
		assertTrue(state.markAttention(agentId), "conversation attention is retained for publication");
		var forced = state.delta(agentId, observation, 1L, 1_000L);
		assertTrue(forced.attention() && forced.changedFacts().isEmpty(),
				"conversation triggers attention without inventing factual changes");
		observation.addProperty("eventSequence", 1L);
		state.commit(agentId, observation);
		assertTrue(!state.delta(agentId, observation, 2L, 1_001L).attention(),
				"committed conversation attention is exact once");
		verifyResyncFromAcceptedDelivery(agentId);
	}

	private static void verifyResyncFromAcceptedDelivery(AgentId agentId) {
		MultiplexedServerBridge.PublishedObservationState state =
				new MultiplexedServerBridge.PublishedObservationState(AgentConstants.DEFAULT_AGENT_LIMIT);
		JsonObject breathing = com.google.gson.JsonParser.parseString("{\"eventSequence\":1,\"player\":{\"air\":300}}").getAsJsonObject();
		JsonObject drowning = com.google.gson.JsonParser.parseString("{\"eventSequence\":2,\"player\":{\"air\":40}}").getAsJsonObject();
		state.commit(agentId, breathing);
		state.commit(agentId, drowning); // Sent with the low-air edge, then dropped by the coordinator.
		JsonObject still = com.google.gson.JsonParser.parseString("{\"eventSequence\":3,\"player\":{\"air\":40}}").getAsJsonObject();
		assertTrue(!state.delta(agentId, still, 3L, 3L).changedFacts().contains("player.air"), "without a resync the low-air edge is spent");
		state.forgetDelivered(agentId, 1L);
		assertTrue(state.delta(agentId, still, 3L, 3L).changedFacts().contains("player.air"),
				"a resync from the accepted delivery announces low air again");
		// A lasting fault: 2 dropped, the answer to the first resync (3) dropped too, 4 accepted. Counted from 1 again.
		state.commit(agentId, still);
		JsonObject later = com.google.gson.JsonParser.parseString("{\"eventSequence\":4,\"player\":{\"air\":40}}").getAsJsonObject();
		state.commit(agentId, later);
		state.forgetDelivered(agentId, 1L);
		assertTrue(state.delta(agentId, later, 5L, 5L).changedFacts().contains("player.air"),
				"a resync after a lasting fault still announces low air");
		state.forgetDelivered(agentId, 99L); // Unknown: falls back to re-announcing threats only.
		assertEquals(Set.of(), state.threatBaseline(agentId), "an unknown accepted delivery still clears the threat baseline");
	}

	private static void verifyDeathFacts() {
		AgentDeathSnapshot death = new AgentDeathSnapshot(
				"fell from a high place", "minecraft:the_nether", 12.5D, 64.0D, -3.5D,
				Optional.of("minecraft:overworld"), Optional.of(100.5D), Optional.of(70.0D), Optional.of(-20.5D),
				Optional.of(37.5F), Optional.of(-12.25F), Optional.of(true), "spectator", 2_000L
		);
		JsonObject facts = MultiplexedServerBridge.deathFacts(death);
		assertEquals("minecraft:overworld", facts.get("respawnDimensionId").getAsString(), "death facts expose respawn dimension");
		assertEquals(100.5D, facts.get("respawnX").getAsDouble(), "death facts expose respawn x");
		assertEquals(70.0D, facts.get("respawnY").getAsDouble(), "death facts expose respawn y");
		assertEquals(-20.5D, facts.get("respawnZ").getAsDouble(), "death facts expose respawn z");
		assertEquals(37.5F, facts.get("respawnYaw").getAsFloat(), "death facts expose respawn yaw");
		assertEquals(-12.25F, facts.get("respawnPitch").getAsFloat(), "death facts expose respawn pitch");
		assertEquals(true, facts.get("respawnForced").getAsBoolean(), "death facts expose forced respawn flag");
		assertEquals("spectator", facts.get("gameMode").getAsString(), "death facts expose game mode");
		assertTrue(!facts.has("damageType") && !facts.has("attacker"), "a death with no recorded damage sends no cause fields");
		AgentDeathSnapshot burned = new AgentDeathSnapshot(
				"Miner burned to death", "minecraft:the_nether", 12.5D, 64.0D, -3.5D,
				Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(),
				"survival", 2_000L, java.util.OptionalInt.empty(),
				Optional.of(new AgentDeathSnapshot.Detail("minecraft:on_fire", Optional.empty(), Optional.empty(), 3, 0.0F, 7))
		);
		JsonObject burnedFacts = MultiplexedServerBridge.deathFacts(burned);
		assertEquals("minecraft:on_fire", burnedFacts.get("damageType").getAsString(), "death facts name the vanilla damage type");
		assertTrue(burnedFacts.get("attacker").isJsonNull() && burnedFacts.get("directAttacker").isJsonNull(), "a death with no killer sends null attackers");
		assertEquals(3, burnedFacts.get("foodLevel").getAsInt(), "death facts carry hunger");
		assertEquals(7, burnedFacts.get("armor").getAsInt(), "death facts carry armour");
		AgentDeathSnapshot shot = new AgentDeathSnapshot(
				"Miner was shot by Skeleton", "minecraft:overworld", 12.5D, 64.0D, -3.5D,
				Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(),
				"survival", 2_000L, java.util.OptionalInt.empty(),
				Optional.of(new AgentDeathSnapshot.Detail("minecraft:arrow", Optional.of("minecraft:skeleton"), Optional.of("minecraft:arrow"), 20, 5.0F, 0))
		);
		JsonObject shotFacts = MultiplexedServerBridge.deathFacts(shot);
		assertEquals("minecraft:skeleton", shotFacts.get("attacker").getAsString(), "death facts name the killer's entity type");
		assertEquals("minecraft:arrow", shotFacts.get("directAttacker").getAsString(), "death facts name what hit");
		AgentDeathSnapshot noConfiguredRespawn = new AgentDeathSnapshot(
				"fell from a high place", "minecraft:overworld", 12.5D, 64.0D, -3.5D,
				Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(),
				Optional.empty(), Optional.empty(), Optional.empty(), "survival", 2_001L
		);
		JsonObject envelopePayload = new JsonObject();
		envelopePayload.add("death", MultiplexedServerBridge.deathFacts(noConfiguredRespawn));
		BridgeEnvelope roundTrip = new BridgeEnvelopeCodec().decode(new BridgeEnvelopeCodec().encode(
				new BridgeEnvelope(2, "server-instance", "server", "hello_ack", "death-null-check", envelopePayload)
		));
		JsonObject encodedDeath = roundTrip.payload().getAsJsonObject("death");
		for (String field : List.of("respawnDimensionId", "respawnX", "respawnY", "respawnZ", "respawnYaw", "respawnPitch", "respawnForced")) {
			assertTrue(encodedDeath.has(field) && encodedDeath.get(field).isJsonNull(),
					"encoded death facts retain explicit null " + field);
		}
	}

	private static void verifyRealBridgeSessionLifecycle() {
		MultiplexedServerBridge bridge = null;
		Path secretFile = null;
		try {
			String secret = "0123456789abcdef0123456789abcdef";
			secretFile = Files.createTempFile("mineagen-bridge-secret-", ".txt");
			Files.writeString(secretFile, secret);
			bridge = new MultiplexedServerBridge(uninitializedManager(), 0, secretFile);
			bridge.start();
			MultiplexedServerBridge activeBridge = bridge;
			assertTrue(!activeBridge.observationPublicationForVerification().hasActiveSession(),
					"bridge starts without an accepted session");
			try (Socket unauthenticated = new Socket(
					MultiplexedServerBridge.LOOPBACK_HOST, activeBridge.boundPortForVerification())) {
				awaitPreauthSessionCount(activeBridge, 1,
						"silent candidate is admitted before the authenticated connection starts");
				assertTrue(!activeBridge.observationPublicationForVerification().hasActiveSession(),
						"an unauthenticated socket cannot claim the primary publication session");
				try (Socket authenticated = new Socket(
						MultiplexedServerBridge.LOOPBACK_HOST, activeBridge.boundPortForVerification());
					 BufferedReader reader = new BufferedReader(new InputStreamReader(
							 authenticated.getInputStream(), StandardCharsets.UTF_8))) {
					authenticate(authenticated, reader, new BridgeEnvelopeCodec(), secret, null,
							"hello-after-silent-candidate");
					awaitCondition(activeBridge.observationPublicationForVerification()::hasActiveSession,
							"a valid coordinator authenticates while a silent candidate remains connected");
				}
			}
			awaitCondition(() -> !activeBridge.observationPublicationForVerification().hasActiveSession(),
					"session close deactivates publication and clears lifecycle ownership");
		} catch (Exception exception) {
			throw new AssertionError("real bridge session lifecycle failed", exception);
		} finally {
			if (bridge != null) bridge.close();
			if (secretFile != null) {
				try {
					Files.deleteIfExists(secretFile);
				} catch (java.io.IOException exception) {
					throw new AssertionError("could not remove temporary bridge secret", exception);
				}
			}
		}
	}

	private static void verifyPreauthOverflowPreservesIncumbentHandshake() {
		MultiplexedServerBridge bridge = null;
		Path secretFile = null;
		List<Socket> fillers = new ArrayList<>();
		try {
			String secret = "0123456789abcdef0123456789abcdef";
			secretFile = Files.createTempFile("mineagen-preauth-overflow-secret-", ".txt");
			Files.writeString(secretFile, secret);
			bridge = new MultiplexedServerBridge(uninitializedManager(), 0, secretFile);
			bridge.start();
			MultiplexedServerBridge activeBridge = bridge;
			BridgeEnvelopeCodec codec = new BridgeEnvelopeCodec();
			try (Socket incumbent = new Socket(
					MultiplexedServerBridge.LOOPBACK_HOST, bridge.boundPortForVerification());
				 BufferedReader reader = new BufferedReader(new InputStreamReader(
						 incumbent.getInputStream(), StandardCharsets.UTF_8))) {
				incumbent.setSoTimeout(2_000);
				String messageId = "hello-preauth-incumbent";
				AuthenticationExchange exchange = beginAuthentication(
						incumbent, reader, codec, secret, messageId
				);
				for (int index = 1; index < 8; index++) {
					fillers.add(new Socket(
							MultiplexedServerBridge.LOOPBACK_HOST, bridge.boundPortForVerification()
					));
					awaitPreauthSessionCount(activeBridge, index + 1,
							"pre-authentication filler " + index + " is admitted before the next connection");
				}

				try (Socket overflow = new Socket(
						MultiplexedServerBridge.LOOPBACK_HOST, bridge.boundPortForVerification())) {
					overflow.setSoTimeout(2_000);
					assertEquals(-1, overflow.getInputStream().read(),
							"overflow arrival is closed instead of evicting an incumbent handshake");
				}
				assertEquals(8, preauthSessionCount(activeBridge),
						"overflow rejection leaves every incumbent pre-authentication session registered");

				writeAuthenticatedHello(incumbent, codec, secret, null, messageId, exchange);
				assertEquals("hello_ack", codec.decode(reader.readLine()).type(),
						"oldest incumbent completes authentication after overflow rejection");
				awaitCondition(activeBridge.observationPublicationForVerification()::hasActiveSession,
						"incumbent becomes the active coordinator after saturation");
			}
		} catch (Exception exception) {
			throw new AssertionError("pre-authentication overflow verification failed", exception);
		} finally {
			for (Socket filler : fillers) {
				try {
					filler.close();
				} catch (IOException ignored) {
				}
			}
			if (bridge != null) bridge.close();
			deleteIfExists(secretFile);
		}
	}

	@SuppressWarnings("unchecked")
	private static int preauthSessionCount(MultiplexedServerBridge bridge) {
		try {
			Object publicationLock = readPrivateField(bridge, "publicationLock");
			synchronized (publicationLock) {
				return ((Set<Object>) readPrivateField(bridge, "preauthSessions")).size();
			}
		} catch (ReflectiveOperationException exception) {
			throw new AssertionError("could not inspect bounded pre-authentication sessions", exception);
		}
	}

	static AgentManager uninitializedManager() {
		try {
			Field field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
			field.setAccessible(true);
			sun.misc.Unsafe unsafe = (sun.misc.Unsafe) field.get(null);
			AgentManager manager = (AgentManager) unsafe.allocateInstance(AgentManager.class);
			TestMinecraftServer server = (TestMinecraftServer) unsafe.allocateInstance(TestMinecraftServer.class);
			unsafe.putObject(server, unsafe.objectFieldOffset(MinecraftServer.class.getDeclaredField("serverThread")), Thread.currentThread());
			unsafe.putObject(server, unsafe.objectFieldOffset(net.minecraft.util.thread.BlockableEventLoop.class.getDeclaredField("pendingRunnables")),
					new java.util.concurrent.ConcurrentLinkedQueue<>());
			server.playerList = (EmptyPlayerList) unsafe.allocateInstance(EmptyPlayerList.class);
			putObject(unsafe, manager, "server", server);
			Field savedData = AgentManager.class.getDeclaredField("savedData");
			unsafe.putObject(manager, unsafe.objectFieldOffset(savedData), new AgentSavedData());
			putObject(unsafe, manager, "chunkTickets", new java.util.LinkedHashMap<>());
			putObject(unsafe, manager, "chunkTicketReferences", new java.util.LinkedHashMap<>());
			putObject(unsafe, manager, "pendingPlayerSpawns", new java.util.LinkedHashMap<>());
			putObject(unsafe, manager, "pendingVerifiedRespawns", new java.util.LinkedHashMap<>());
			putObject(unsafe, manager, "pendingAgentRegistrations", java.util.concurrent.ConcurrentHashMap.newKeySet());
			putObject(unsafe, manager, "pendingEntityRecoveries", new java.util.LinkedHashSet<>());
			putObject(unsafe, manager, "seenPlayers", new java.util.LinkedHashSet<>());
			putObject(unsafe, manager, "lastLocationPersistenceEpochMs", new java.util.LinkedHashMap<>());
			return manager;
		} catch (ReflectiveOperationException exception) {
			throw new AssertionError("could not allocate lifecycle-only manager", exception);
		}
	}

	@SuppressWarnings("unchecked")
	private static Set<AgentId> pendingRegistrations(AgentManager manager) {
		try {
			Field field = AgentManager.class.getDeclaredField("pendingAgentRegistrations");
			field.setAccessible(true);
			Set<AgentId> registrations = (Set<AgentId>) field.get(manager);
			return registrations;
		} catch (ReflectiveOperationException exception) {
			throw new AssertionError("could not access pending agent registrations", exception);
		}
	}

	private static void invokeUrgentObservation(MultiplexedServerBridge bridge, AgentId agentId) {
		try {
			var method = MultiplexedServerBridge.class.getDeclaredMethod("queueUrgentObservation", AgentId.class);
			method.setAccessible(true);
			method.invoke(bridge, agentId);
		} catch (ReflectiveOperationException exception) {
			throw new AssertionError("could not invoke urgent observation boundary", exception);
		}
	}

	private static void invokePlannerReady(MultiplexedServerBridge bridge, BridgeEnvelope envelope) {
		try {
			var method = MultiplexedServerBridge.class.getDeclaredMethod("plannerReady", BridgeEnvelope.class);
			method.setAccessible(true);
			method.invoke(bridge, envelope);
		} catch (java.lang.reflect.InvocationTargetException exception) {
			throw new AssertionError("obsolete planner readiness was not ignored", exception.getCause());
		} catch (ReflectiveOperationException exception) {
			throw new AssertionError("could not invoke planner readiness", exception);
		}
	}

	private static void invokePendingRegistrationPublication(AgentManager manager, AgentRecord record) {
		try {
			var method = AgentManager.class.getDeclaredMethod("publishPendingRegistration", AgentRecord.class);
			method.setAccessible(true);
			method.invoke(manager, record);
		} catch (ReflectiveOperationException exception) {
			throw new AssertionError("could not invoke pending registration publication", exception);
		}
	}

	private static JsonObject invokeGoalControlPayload(AgentTransition transition, String operation) {
		try {
			var method = MultiplexedServerBridge.class.getDeclaredMethod("goalControlPayload", AgentTransition.class, String.class);
			method.setAccessible(true);
			return (JsonObject) method.invoke(null, transition, operation);
		} catch (ReflectiveOperationException exception) {
			throw new AssertionError("could not serialize goal control payload", exception);
		}
	}

	private static String invokeGoalOperation(AgentTransition transition) {
		try {
			var method = MultiplexedServerBridge.class.getDeclaredMethod("operation", AgentTransition.class);
			method.setAccessible(true);
			return (String) method.invoke(null, transition);
		} catch (ReflectiveOperationException exception) {
			throw new AssertionError("could not classify goal control operation", exception);
		}
	}

	private static void invokeActionProgress(MultiplexedServerBridge bridge, ServerActionProgress progress) {
		try {
			var method = MultiplexedServerBridge.class.getDeclaredMethod("sendActionProgress", ServerActionProgress.class);
			method.setAccessible(true);
			method.invoke(bridge, progress);
		} catch (ReflectiveOperationException exception) {
			throw new AssertionError("could not publish action progress", exception);
		}
	}

	private static JsonObject invokeActionObservationPayload(ServerActionObservation observation) {
		return invokeActionObservationPayload(observation, true);
	}

	private static JsonObject invokeActionObservationPayload(ServerActionObservation observation, boolean bodyFacts) {
		try {
			var method = MultiplexedServerBridge.class.getDeclaredMethod("actionObservationPayload", ServerActionObservation.class, boolean.class);
			method.setAccessible(true);
			return (JsonObject) method.invoke(null, observation, bodyFacts);
		} catch (ReflectiveOperationException exception) {
			throw new AssertionError("could not serialize action observation", exception);
		}
	}

	private static void saturateAgentQueue(MultiplexedServerBridge bridge, AgentId agentId) {
		setQueuedCount(bridge, agentId.toString(), MultiplexedServerBridge.AGENT_QUEUE_CAP);
	}

	@SuppressWarnings("unchecked")
	private static void setQueuedCount(MultiplexedServerBridge bridge, String agentId, int count) {
		try {
			Field sessionField = MultiplexedServerBridge.class.getDeclaredField("session");
			sessionField.setAccessible(true);
			Object session = sessionField.get(bridge);
			Field queuedField = session.getClass().getDeclaredField("queuedByAgent");
			queuedField.setAccessible(true);
			synchronized (session) {
				Map<String, Integer> queued = (Map<String, Integer>) queuedField.get(session);
				if (count == 0) queued.remove(agentId);
				else queued.put(agentId, count);
			}
		} catch (ReflectiveOperationException exception) {
			throw new AssertionError("could not set the agent publication queue count", exception);
		}
	}

	private static void putObject(sun.misc.Unsafe unsafe, AgentManager manager, String fieldName, Object value)
			throws ReflectiveOperationException {
		Field field = AgentManager.class.getDeclaredField(fieldName);
		unsafe.putObject(manager, unsafe.objectFieldOffset(field), value);
	}

	private static final class TestMinecraftServer extends dev.agaminggod.mineagen.compat.TestMinecraftServerBase {
		private EmptyPlayerList playerList;

		private TestMinecraftServer() {
		}

		@Override protected boolean initServer() { return true; }
		@Override public LevelBasedPermissionSet operatorUserPermissions() { return null; }
		@Override public PermissionSet getFunctionCompilationPermissions() { return null; }
		@Override public boolean shouldRconBroadcast() { return false; }
		@Override protected SampleLogger getTickTimeLogger() { return null; }
		@Override public boolean isTickTimeLoggingEnabled() { return false; }
		@Override public SystemReport fillServerSystemReport(SystemReport report) { return report; }
		@Override public boolean isDedicatedServer() { return false; }
		@Override public int getRateLimitPacketsPerSecond() { return 0; }
		@Override public boolean useNativeTransport() { return false; }
		@Override public boolean isPublished() { return false; }
		@Override public boolean shouldInformAdmins() { return false; }
		@Override public boolean isSingleplayerOwner(net.minecraft.server.players.NameAndId profile) { return false; }
		@Override public int getMaxPlayers() { return 0; }
		@Override public PlayerList getPlayerList() { return playerList; }
		@Override public net.minecraft.core.RegistryAccess.Frozen registryAccess() {
			return net.minecraft.core.RegistryAccess.EMPTY;
		}
	}

	private static final class EmptyPlayerList extends PlayerList {
		private EmptyPlayerList() {
			super(null, null, null, null);
		}

		@Override public List<ServerPlayer> getPlayers() { return List.of(); }
		@Override public ServerPlayer getPlayer(UUID uuid) { return null; }
		@Override public ServerPlayer getPlayerByName(String name) { return null; }
		@Override public void broadcastSystemMessage(net.minecraft.network.chat.Component message,
				java.util.function.Function<ServerPlayer, net.minecraft.network.chat.Component> perPlayer, boolean overlay) { }
	}

	private static final class ShutdownRaceServerSocket extends ServerSocket {
		private final CountDownLatch releaseAccept = new CountDownLatch(1);
		private final ShutdownRaceSocket acceptedSocket = new ShutdownRaceSocket();
		private final AtomicBoolean closed = new AtomicBoolean();

		private ShutdownRaceServerSocket() throws IOException {
			super();
		}

		@Override
		public void bind(java.net.SocketAddress endpoint, int backlog) {
		}

		@Override
		public Socket accept() throws IOException {
			try {
				releaseAccept.await();
			} catch (InterruptedException exception) {
				Thread.currentThread().interrupt();
				throw new IOException("accept interrupted", exception);
			}
			return acceptedSocket;
		}

		@Override
		public synchronized void close() {
			closed.set(true);
			releaseAccept.countDown();
		}

		@Override
		public boolean isClosed() {
			return closed.get();
		}

		@Override
		public int getLocalPort() {
			return 25_570;
		}

		private void releaseAccept() {
			releaseAccept.countDown();
		}
	}

	private static void awaitPreauthSessionCount(
			MultiplexedServerBridge bridge,
			int expected,
			String label
	) {
		long deadline = System.nanoTime() + 2_000_000_000L;
		while (preauthSessionCount(bridge) != expected && System.nanoTime() < deadline) {
			try {
				Thread.sleep(1L);
			} catch (InterruptedException exception) {
				Thread.currentThread().interrupt();
				throw new AssertionError(label + " was interrupted", exception);
			}
		}
		assertEquals(expected, preauthSessionCount(bridge), label);
	}

	private static boolean catalogDiscoveryPending(MultiplexedServerBridge bridge) {
		try {
			Object publicationLock = readPrivateField(bridge, "publicationLock");
			synchronized (publicationLock) {
				return (boolean) readPrivateField(bridge, "catalogDiscoveryPending");
			}
		} catch (ReflectiveOperationException exception) {
			throw new AssertionError("could not inspect catalog discovery state", exception);
		}
	}

	private static void awaitServerTaskCount(
			MultiplexedServerBridge bridge,
			int expected,
			String label
	) {
		long deadline = System.nanoTime() + 2_000_000_000L;
		while (serverTaskCount(bridge) != expected && System.nanoTime() < deadline) {
			try {
				Thread.sleep(1L);
			} catch (InterruptedException exception) {
				Thread.currentThread().interrupt();
				throw new AssertionError(label + " was interrupted", exception);
			}
		}
		assertEquals(expected, serverTaskCount(bridge), label);
	}

	private static int serverTaskCount(MultiplexedServerBridge bridge) {
		try {
			return ((BoundedServerTaskQueue) readPrivateField(bridge, "serverTasks")).pendingCount();
		} catch (ReflectiveOperationException exception) {
			throw new AssertionError("could not inspect inbound server tasks", exception);
		}
	}

	private static final class ShutdownRaceSocket extends Socket {
		private final CountDownLatch addressLookupStarted = new CountDownLatch(1);
		private final CountDownLatch allowAddressLookup = new CountDownLatch(1);
		private final CountDownLatch closedLatch = new CountDownLatch(1);
		private final AtomicBoolean closed = new AtomicBoolean();
		private final java.io.InputStream input = new java.io.InputStream() {
			@Override
			public int read() throws IOException {
				try {
					closedLatch.await();
					return -1;
				} catch (InterruptedException exception) {
					Thread.currentThread().interrupt();
					throw new IOException("socket read interrupted", exception);
				}
			}
		};

		@Override
		public InetAddress getInetAddress() {
			addressLookupStarted.countDown();
			try {
				allowAddressLookup.await();
			} catch (InterruptedException exception) {
				Thread.currentThread().interrupt();
			}
			return InetAddress.getLoopbackAddress();
		}

		private void releaseAddressLookup() {
			allowAddressLookup.countDown();
		}

		@Override
		public void setTcpNoDelay(boolean on) {
		}

		@Override
		public void setSoTimeout(int timeout) {
		}

		@Override
		public java.io.InputStream getInputStream() {
			return input;
		}

		@Override
		public java.io.OutputStream getOutputStream() {
			return java.io.OutputStream.nullOutputStream();
		}

		@Override
		public synchronized void close() {
			if (closed.compareAndSet(false, true)) closedLatch.countDown();
		}

		@Override
		public boolean isClosed() {
			return closed.get();
		}
	}

	@SuppressWarnings("unchecked")
	private static BridgeEnvelope authenticate(
			Socket socket,
			BufferedReader reader,
			BridgeEnvelopeCodec codec,
			String secret,
			String launchId,
			String messageId
	) throws Exception {
		writeHello(socket, reader, codec, secret, launchId, messageId);
		BridgeEnvelope acknowledgement = codec.decode(reader.readLine());
		assertEquals("hello_ack", acknowledgement.type(), "launch fixture authenticates the session");
		return acknowledgement;
	}

	private static void writeHello(
			Socket socket,
			BufferedReader reader,
			BridgeEnvelopeCodec codec,
			String secret,
			String launchId,
			String messageId
	) throws Exception {
		AuthenticationExchange exchange = beginAuthentication(socket, reader, codec, secret, messageId);
		writeAuthenticatedHello(socket, codec, secret, launchId, messageId, exchange);
	}

	private static AuthenticationExchange beginAuthentication(
			Socket socket,
			BufferedReader reader,
			BridgeEnvelopeCodec codec,
			String secret,
			String messageId
	) throws Exception {
		String clientNonce = Base64.getUrlEncoder().withoutPadding().encodeToString(
				MessageDigest.getInstance("SHA-256").digest(messageId.getBytes(StandardCharsets.UTF_8))
		);
		JsonObject challenge = new JsonObject();
		challenge.addProperty("clientNonce", clientNonce);
		writeEnvelope(socket, codec, new BridgeEnvelope(
				2, "pending", "server", "auth_challenge", messageId + "-challenge", challenge
		));
		BridgeEnvelope response = codec.decode(reader.readLine());
		assertEquals("auth_response", response.type(), "server proves its identity before coordinator authentication");
		String serverNonce = response.payload().get("serverNonce").getAsString();
		assertEquals(
				MultiplexedServerBridge.authenticationProof(secret, "server", clientNonce, serverNonce, response.serverInstanceId(), null),
				response.payload().get("proof").getAsString(),
				"server response is bound to the fresh coordinator challenge"
		);
		return new AuthenticationExchange(clientNonce, response.payload().get("serverNonce").getAsString(), response);
	}

	private static void writeAuthenticatedHello(
			Socket socket,
			BridgeEnvelopeCodec codec,
			String secret,
			String launchId,
			String messageId,
			AuthenticationExchange exchange
	) throws Exception {
		writeAuthenticatedHello(socket, codec, secret, launchId, messageId, exchange, false);
	}

	private static void writeAuthenticatedHello(
			Socket socket,
			BridgeEnvelopeCodec codec,
			String secret,
			String launchId,
			String messageId,
			AuthenticationExchange exchange,
			boolean actionTiming
	) throws Exception {
		writeAuthenticatedHello(socket, codec, secret, launchId, messageId, exchange, actionTiming, false);
	}

	private static void writeAuthenticatedHello(
			Socket socket, BridgeEnvelopeCodec codec, String secret, String launchId,
			String messageId, AuthenticationExchange exchange, boolean actionTiming, boolean planFacts
	) throws Exception {
		writeAuthenticatedHello(socket, codec, secret, launchId, messageId, exchange, actionTiming, planFacts, null);
	}

	private static void writeAuthenticatedHello(
			Socket socket, BridgeEnvelopeCodec codec, String secret, String launchId,
			String messageId, AuthenticationExchange exchange, boolean actionTiming, boolean planFacts, String extraCapability
	) throws Exception {
		String clientNonce = exchange.clientNonce();
		String serverNonce = exchange.serverNonce();
		BridgeEnvelope response = exchange.response();
		JsonObject payload = new JsonObject();
		payload.addProperty("replyTo", response.messageId());
		payload.addProperty("clientNonce", clientNonce);
		payload.addProperty("serverNonce", serverNonce);
		payload.addProperty("proof", MultiplexedServerBridge.authenticationProof(
				secret, "coordinator", clientNonce, serverNonce, response.serverInstanceId(), launchId
		));
		if (launchId != null) payload.addProperty("launchId", launchId);
		if (actionTiming) payload.addProperty("actionTiming", true);
		if (planFacts) payload.addProperty("planFacts", true);
		if (extraCapability != null) payload.addProperty(extraCapability, true);
		socket.getOutputStream().write(codec.encode(new BridgeEnvelope(
				2, response.serverInstanceId(), "server", "hello", messageId, payload
		)).getBytes(StandardCharsets.UTF_8));
		socket.getOutputStream().flush();
	}

	private record AuthenticationExchange(String clientNonce, String serverNonce, BridgeEnvelope response) {
	}

	private static void awaitLatch(CountDownLatch latch, String label) {
		try {
			assertTrue(latch.await(2L, java.util.concurrent.TimeUnit.SECONDS), label);
		} catch (InterruptedException exception) {
			Thread.currentThread().interrupt();
			throw new AssertionError(label + " was interrupted", exception);
		}
	}

	private static void deleteIfExists(Path path) {
		if (path == null) return;
		try {
			Files.deleteIfExists(path);
		} catch (java.io.IOException exception) {
			throw new AssertionError("could not remove temporary bridge secret", exception);
		}
	}

	private static void awaitCondition(java.util.function.BooleanSupplier condition, String label) {
		long deadline = System.nanoTime() + 2_000_000_000L;
		while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
			Thread.onSpinWait();
		}
		assertTrue(condition.getAsBoolean(), label);
	}

	private static long bridgeThreadCount() {
		return Thread.getAllStackTraces().keySet().stream()
				.filter(Thread::isAlive)
				.filter(thread -> thread.getName().startsWith("mineagen-v2-"))
				.count();
	}

	/** Both helper entrypoints must consume complete lines already held by the reader. */
	static void verifyBufferedResponsePolling() {
		try (MultiplexedServerBridge bridge = MultiplexedServerBridge.withPreparedSecret(
				uninitializedManager(), 0, "0123456789abcdef0123456789abcdef")) {
			BridgeEnvelopeCodec codec = new BridgeEnvelopeCodec();
			String first = codec.encode(new BridgeEnvelope(2, "fixture", "server", "heartbeat", "first", new JsonObject()));
			String second = codec.encode(new BridgeEnvelope(2, "fixture", "server", "heartbeat", "second", new JsonObject()));
			for (Class<?> owner : List.of(MultiplexedServerBridgeVerification.class, AgentVerboseVerification.class)) {
				Method helper = owner.getDeclaredMethod("pollBridgeResponse", MultiplexedServerBridge.class,
						Socket.class, BufferedReader.class, BridgeEnvelopeCodec.class);
				helper.setAccessible(true);
				var raw = new java.io.ByteArrayInputStream((first + second).getBytes(StandardCharsets.UTF_8));
				try (Socket socket = new Socket() {
					@Override public java.io.InputStream getInputStream() { return raw; }
				}) {
					socket.setSoTimeout(1234);
					try (BufferedReader reader = new BufferedReader(new InputStreamReader(raw, StandardCharsets.UTF_8))) {
						assertEquals("first", ((BridgeEnvelope) helper.invoke(null, bridge, socket, reader, codec)).messageId(), "first coalesced frame");
						assertEquals(0, raw.available(), "raw input drained by reader prefetch");
						assertTrue(reader.ready(), "complete second frame is reader-buffered");
						assertEquals("second", ((BridgeEnvelope) helper.invoke(null, bridge, socket, reader, codec)).messageId(), "buffered frame needs no further traffic");
						assertEquals(1234, socket.getSoTimeout(), "helper preserves caller socket timeout");
					}
					try (BufferedReader reader = new BufferedReader(new java.io.StringReader(second))) {
						assertEquals("second", ((BridgeEnvelope) helper.invoke(null, bridge, socket, reader, codec)).messageId(), "separate frame control");
					}
				}
			}
			for (String incomplete : List.of("", first.substring(0, first.length() - 1))) {
				try (Socket socket = new Socket(); BufferedReader reader = new BufferedReader(new InputStreamReader(new java.io.ByteArrayInputStream(incomplete.getBytes(StandardCharsets.UTF_8)), StandardCharsets.UTF_8))) {
					socket.setSoTimeout(1234);
					long started = System.nanoTime();
					assertThrows(AssertionError.class, () -> {
						try { pollBridgeResponse(bridge, socket, reader, codec, started + TimeUnit.MILLISECONDS.toNanos(30)); }
						catch (Exception exception) { throw new RuntimeException(exception); }
					}, "absent or unterminated frame cannot be decoded as complete");
					assertTrue(System.nanoTime() - started >= TimeUnit.MILLISECONDS.toNanos(25)
							&& System.nanoTime() - started < TimeUnit.SECONDS.toNanos(1), "partial-frame wait respects overall deadline");
					assertEquals(1234, socket.getSoTimeout(), "timeout path restores caller socket timeout");
				}
			}
		} catch (Exception exception) {
			throw new AssertionError("buffered response polling regression", exception);
		}
	}

	static BridgeEnvelope pollBridgeResponse(
			MultiplexedServerBridge bridge,
			Socket socket,
			BufferedReader reader,
			BridgeEnvelopeCodec codec
	) throws Exception {
		return pollBridgeResponse(bridge, socket, reader, codec, System.nanoTime() + 2_000_000_000L);
	}

	private static BridgeEnvelope pollBridgeResponse(
			MultiplexedServerBridge bridge, Socket socket, BufferedReader reader,
			BridgeEnvelopeCodec codec, long deadline
	) throws Exception {
		StringBuilder line = new StringBuilder();
		int previousTimeout = socket.getSoTimeout();
		try {
			while (System.nanoTime() < deadline) {
				bridge.tick();
				// ready() and read() share the same buffer. readLine() could still block
				// on a partial frame, so accumulate ready characters under one deadline.
				while (System.nanoTime() < deadline && reader.ready()) {
					long remaining = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
					socket.setSoTimeout((int) Math.min(remaining, previousTimeout > 0 ? previousTimeout : Integer.MAX_VALUE));
					int character = reader.read();
					if (character < 0) throw new AssertionError("bridge closed before publishing a complete response");
					if (character == '\n') return codec.decode(line.toString());
					line.append((char) character);
				}
				Thread.sleep(5L);
			}
			throw new AssertionError("bridge did not publish a response");
		} finally {
			socket.setSoTimeout(previousTimeout);
		}
	}

	private static BridgeEnvelope pollBridgeResponseOfType(
			MultiplexedServerBridge bridge,
			Socket socket,
			BufferedReader reader,
			BridgeEnvelopeCodec codec,
			String expectedType,
			AgentId excludedAgent
	) throws Exception {
		long deadline = System.nanoTime() + 2_000_000_000L;
		while (System.nanoTime() < deadline) {
			BridgeEnvelope response = pollBridgeResponse(bridge, socket, reader, codec, deadline);
			if (expectedType.equals(response.type())) return response;
			if ((excludedAgent != null && excludedAgent.toString().equals(response.agentId()))
					|| "conversation_event".equals(response.type())
					|| "conversation_wake".equals(response.type())) {
				throw new AssertionError("pending agent leaked a bridge publication: " + response.type());
			}
			if (!"observation".equals(response.type()) && !"catalog_discovery_request".equals(response.type())) {
				throw new AssertionError("unexpected bridge response before " + expectedType + ": " + response.type());
			}
		}
		throw new AssertionError("bridge did not publish " + expectedType + " within the bounded response window");
	}

	private static BridgeEnvelope authenticate(
			Socket socket,
			BufferedReader reader,
			BridgeEnvelopeCodec codec,
			String secret,
			String messageId
	) throws Exception {
		writeHello(socket, reader, codec, secret, null, messageId);
		BridgeEnvelope acknowledgement = codec.decode(reader.readLine());
		assertEquals("hello_ack", acknowledgement.type(), "replacement fixture authenticates the session");
		return acknowledgement;
	}

	private static BridgeEnvelope authenticateWithTicks(
			MultiplexedServerBridge bridge,
			Socket socket,
			BufferedReader reader,
			BridgeEnvelopeCodec codec,
			String secret,
			String messageId
	) throws Exception {
		writeHello(socket, reader, codec, secret, null, messageId);
		BridgeEnvelope acknowledgement = pollBridgeResponseOfType(
				bridge, socket, reader, codec, "hello_ack", null);
		return acknowledgement;
	}

	private static void writeEnvelope(Socket socket, BridgeEnvelopeCodec codec, BridgeEnvelope envelope) throws Exception {
		socket.getOutputStream().write(codec.encode(envelope).getBytes(StandardCharsets.UTF_8));
		socket.getOutputStream().flush();
	}

	private static void assertNoActionResult(
			Socket socket,
			BufferedReader reader,
			BridgeEnvelopeCodec codec,
			String actionId,
			String label
	) throws Exception {
		int previousTimeout = socket.getSoTimeout();
		long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(200L);
		try {
			while (System.nanoTime() < deadline) {
				long remainingNanos = deadline - System.nanoTime();
				socket.setSoTimeout((int) Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNanos)));
				String line;
				try {
					line = reader.readLine();
				} catch (SocketTimeoutException expected) {
					return;
				}
				if (line == null) return;
				BridgeEnvelope envelope = codec.decode(line);
				if ("action_result".equals(envelope.type())
						&& actionId.equals(envelope.payload().get("actionId").getAsString())) {
					throw new AssertionError(label);
				}
			}
		} finally {
			socket.setSoTimeout(previousTimeout);
		}
	}

	private static void verifyFullThreatSetAttention(AgentId agent) {
		var publication = new MultiplexedServerBridge.ObservationPublication(16, 16, 10);
		Object session = new Object();
		publication.activate(session);
		List<JsonObject> deliveries = new ArrayList<>();
		boolean[] deliver = {true};
		MultiplexedServerBridge.ObservationPublication.Writer writer = (ignoredAgent, payload) -> {
			if (deliver[0]) deliveries.add(payload.deepCopy());
			return deliver[0];
		};
		java.util.function.BiFunction<AgentId, JsonObject, ServerObservationWireBudget.Fitted> fit =
				(id, payload) -> ServerObservationWireBudget.fit(payload, ignored -> 0, 0);
		String creeper = "00000000-0000-4000-8000-0000000000c9";
		String other = "00000000-0000-4000-8000-0000000000d1";
		List<String> old = new ArrayList<>();
		for (int index = 0; index < 8; index++) old.add("00000000-0000-4000-8000-00000000000" + index);
		java.util.Set<String> keys = new java.util.TreeSet<>();
		for (String id : old) keys.add(dev.agaminggod.mineagen.server.perception.ThreatSignalLatch.key(id, "targeting"));
		long[] clock = {1_000L};
		java.util.function.BiFunction<List<String[]>, java.util.Set<String>, JsonObject> publish = (rows, latched) -> {
			JsonObject observation = threatSample(rows, clock[0] += 50L);
			var result = publication.publishOwned(agent, session, observation, writer, true, fit, java.util.Set.copyOf(latched));
			JsonObject last = deliveries.isEmpty() ? null : deliveries.getLast();
			if (result != MultiplexedServerBridge.ObservationPublication.Result.COMMITTED) return null;
			return last;
		};
		List<String[]> eightOld = new ArrayList<>();
		for (String id : old) eightOld.add(new String[] {id, "targeting"});
		publish.apply(eightOld, keys);

		// A ninth creeper swells: it takes old-7's row and is a genuine urgent edge.
		keys.add(dev.agaminggod.mineagen.server.perception.ThreatSignalLatch.key(creeper, "targeting"));
		keys.add(dev.agaminggod.mineagen.server.perception.ThreatSignalLatch.key(creeper, "swelling"));
		List<String[]> withCreeper = new ArrayList<>();
		withCreeper.add(new String[] {creeper, "swelling", "targeting"});
		for (String id : old.subList(0, 7)) withCreeper.add(new String[] {id, "targeting"});
		deliver[0] = false;
		assertTrue(publish.apply(withCreeper, keys) == null, "a failed delivery keeps the old threat baseline");
		deliver[0] = true;
		JsonObject swelling = publish.apply(withCreeper, keys);
		assertEquals(java.util.List.of("threats." + creeper + ".swelling", "threats." + creeper + ".targeting"),
				changedFacts(swelling), "a new swelling creeper raises its own edges once, after the failed delivery too");

		java.util.Set<String> expired = new java.util.TreeSet<>(keys);
		expired.remove(dev.agaminggod.mineagen.server.perception.ThreatSignalLatch.key(creeper, "swelling"));
		for (int cycle = 0; cycle < 2; cycle++) {
			// Swelling expires: old-7 re-enters the eight rows with its continuous targeting latch. No raw key is new.
			JsonObject reentry = publish.apply(eightOld, expired);
			assertTrue(!reentry.get("attention").getAsBoolean() && changedFacts(reentry).isEmpty(),
					"a displaced row re-entering is detail, not attention (cycle " + cycle + "): " + changedFacts(reentry));
			JsonObject unchanged = publish.apply(eightOld, expired);
			assertTrue(changedFacts(unchanged).isEmpty(), "an unchanged publication stays quiet");
			// The same creeper swells again: only its genuinely new swelling key is attention, not old-7 leaving.
			JsonObject again = publish.apply(withCreeper, keys);
			assertEquals(java.util.List.of("threats." + creeper + ".swelling"), changedFacts(again),
					"a relatched swelling signal is a new edge (cycle " + cycle + ")");
		}

		java.util.Set<String> withOther = new java.util.TreeSet<>(expired);
		withOther.add(dev.agaminggod.mineagen.server.perception.ThreatSignalLatch.key(other, "ranged_aiming"));
		JsonObject hidden = publish.apply(eightOld, withOther);
		assertTrue(changedFacts(hidden).isEmpty(), "no fact names a threat the observation does not show: " + changedFacts(hidden));
		assertTrue(!publication.publishedState().threatBaseline(agent).contains(other + ".ranged_aiming"), "the unreported edge stays owed");
		List<String[]> promoted = new ArrayList<>(eightOld.subList(0, 7));
		promoted.add(new String[] {other, "ranged_aiming"});
		JsonObject shown = publish.apply(promoted, withOther);
		assertEquals(java.util.List.of("threats." + other + ".ranged_aiming"), changedFacts(shown),
				"the promoted row carries the owed edge as an urgent fact");
		assertTrue(changedFacts(publish.apply(eightOld, withOther)).isEmpty(), "after delivery the row may yield again quietly");

		// The coordinator dropped a delivery that announced a swell and asked for a resync: the creeper must wake it again.
		publish.apply(withCreeper, keys);
		assertTrue(changedFacts(publish.apply(withCreeper, keys)).isEmpty(), "a delivered swell is not announced twice");
		publication.publishedState().forgetDelivered(agent, null);
		JsonObject resynced = publish.apply(withCreeper, keys);
		assertTrue(changedFacts(resynced).contains("threats." + creeper + ".swelling"),
				"after a resync the swelling creeper is announced again: " + changedFacts(resynced));

		var mixed = new MultiplexedServerBridge.ObservationPublication(16, 16, 10);
		mixed.activate(session);
		mixed.publish(agent, session, threatSample(eightOld, 9_000L), writer, true);
		java.util.Set<String> hiddenEdge = new java.util.TreeSet<>(keys);
		hiddenEdge.add(dev.agaminggod.mineagen.server.perception.ThreatSignalLatch.key(other, "ranged_aiming"));
		mixed.publishOwned(agent, session, threatSample(eightOld, 9_050L), writer, true, fit, hiddenEdge);
		assertTrue(!mixed.publishedState().threatBaseline(agent).contains(other + ".ranged_aiming"), "a row-only baseline does not swallow a hidden edge");
		mixed.publishOwned(agent, session, threatSample(promoted, 9_100L), writer, true, fit, hiddenEdge);
		assertTrue(changedFacts(deliveries.getLast()).contains("threats." + other + ".ranged_aiming"), "the edge arrives once shown");

		// Far more new signals than rows: only those with rows are announced, the rest stay owed and request another delivery.
		var crowd = new MultiplexedServerBridge.ObservationPublication(16, 16, 10);
		crowd.activate(session);
		crowd.publishOwned(agent, session, threatSample(eightOld, 10_000L), writer, true, fit, keys);
		java.util.Set<String> many = new java.util.TreeSet<>(keys);
		for (int index = 0; index < 300; index++) {
			many.add(dev.agaminggod.mineagen.server.perception.ThreatSignalLatch.key(String.format("00000000-0000-4000-8000-%012d", 100 + index), "targeting"));
		}
		many.add(dev.agaminggod.mineagen.server.perception.ThreatSignalLatch.key(other, "ranged_aiming"));
		crowd.publishOwned(agent, session, threatSample(promoted, 10_050L), writer, true, fit, many);
		assertEquals(java.util.List.of("threats." + other + ".ranged_aiming"), changedFacts(deliveries.getLast()),
				"three hundred hidden edges cannot crowd out the shown urgent one");
		assertTrue(crowd.publishedState().takeThreatRepublish(agent), "owed edges request another publication");
		assertTrue(!crowd.publishedState().threatBaseline(agent).contains("00000000-0000-4000-8000-000000000100.targeting"),
				"unannounced edges are not marked delivered");
	}

	private static List<String> changedFacts(JsonObject delivery) {
		List<String> facts = new ArrayList<>();
		delivery.getAsJsonArray("changedFacts").forEach(value -> facts.add(value.getAsString()));
		return facts;
	}

	private static JsonObject threatSample(List<String[]> rows, long observedAtEpochMs) {
		JsonObject observation = new JsonObject();
		observation.addProperty("observedAtEpochMs", observedAtEpochMs);
		observation.addProperty("ready", true);
		JsonObject player = new JsonObject();
		player.addProperty("health", 20);
		observation.add("player", player);
		JsonArray entries = new JsonArray();
		for (String[] row : rows) {
			JsonObject entry = new JsonObject();
			entry.addProperty("uuid", row[0]);
			JsonArray signals = new JsonArray();
			for (int index = 1; index < row.length; index++) signals.add(row[index]);
			entry.add("signals", signals);
			entries.add(entry);
		}
		JsonObject threats = new JsonObject();
		threats.add("entries", entries);
		observation.add("threats", threats);
		return observation;
	}

	private static JsonObject dropSample(int drop, long observedAtEpochMs) {
		JsonObject observation = new JsonObject();
		observation.addProperty("observedAtEpochMs", observedAtEpochMs);
		observation.addProperty("ready", true);
		JsonObject player = new JsonObject();
		player.addProperty("health", 20);
		if (drop > 0) {
			JsonObject edge = new JsonObject();
			edge.addProperty("drop", drop);
			edge.addProperty("at", 2);
			player.add("dropAhead", edge);
		}
		observation.add("player", player);
		return observation;
	}

	private static int verifyDropAheadSamplePublication(AgentId agent) {
		var publication = new MultiplexedServerBridge.ObservationPublication(16, 16, 10);
		Object session = new Object();
		publication.activate(session);
		List<JsonObject> deliveries = new ArrayList<>();
		MultiplexedServerBridge.ObservationPublication.Writer writer = (ignoredAgent, payload) -> deliveries.add(payload.deepCopy());
		var committed = MultiplexedServerBridge.ObservationPublication.Result.COMMITTED;
		var suppressed = MultiplexedServerBridge.ObservationPublication.Result.SUPPRESSED;
		assertEquals(committed, publication.publish(agent, session, dropSample(0, 1_000L), writer), "initial sample");
		assertTrue(!deliveries.getLast().has("sampleOnly"), "a first delivery is never sampleOnly");

		assertEquals(committed, publication.publish(agent, session, dropSample(4, 1_050L), writer), "an edge appearing is published");
		JsonObject approach = deliveries.getLast();
		assertTrue(approach.get("sampleOnly").getAsBoolean() && !approach.get("attention").getAsBoolean()
				&& approach.getAsJsonArray("changedFacts").isEmpty(), "the drop alone is a sample, never attention");

		assertEquals(suppressed, publication.publish(agent, session, dropSample(0, 1_100L), writer),
				"an unrequested quiet change still waits for the heartbeat");
		publication.markSample(agent);
		assertEquals(committed, publication.publish(agent, session, dropSample(0, 1_150L), writer), "a sampled retreat is published");
		assertTrue(deliveries.getLast().get("sampleOnly").getAsBoolean()
				&& !deliveries.getLast().getAsJsonObject("player").has("dropAhead"), "the retreat clears the drop, so an order can rearm");

		publication.markSample(agent);
		assertEquals(committed, publication.publish(agent, session, dropSample(4, 1_200L), writer), "a second approach is published");
		publication.markSample(agent);
		assertEquals(committed, publication.publish(agent, session, dropSample(9, 1_250L), writer), "a deeper drop is published");
		assertEquals(9, deliveries.getLast().getAsJsonObject("player").getAsJsonObject("dropAhead").get("drop").getAsInt(),
				"the new depth reaches an order whose condition reads it");
		publication.markSample(agent);
		assertEquals(suppressed, publication.publish(agent, session, dropSample(9, 1_300L), writer), "an identical drop is not sent again");
		assertEquals(suppressed, publication.publish(agent, session, dropSample(9, 1_350L), writer), "and the request is cleared");

		JsonObject far = dropSample(9, 1_360L);
		far.getAsJsonObject("player").getAsJsonObject("dropAhead").addProperty("at", 3);
		publication.markSample(agent);
		assertEquals(committed, publication.publish(agent, session, far, writer), "a sampled distance retreat publishes before the heartbeat");
		JsonObject near = dropSample(9, 1_370L);
		near.getAsJsonObject("player").getAsJsonObject("dropAhead").addProperty("at", 1);
		publication.markSample(agent);
		assertEquals(committed, publication.publish(agent, session, near, writer), "at 3 to at 1 publishes before the heartbeat");
		JsonObject threshold = deliveries.getLast();
		assertEquals(1, threshold.getAsJsonObject("player").getAsJsonObject("dropAhead").get("at").getAsInt(),
				"the measured distance reaches authored thresholds immediately");
		assertTrue(threshold.get("sampleOnly").getAsBoolean() && !threshold.get("attention").getAsBoolean()
				&& threshold.getAsJsonArray("changedFacts").isEmpty(), "distance sampling does not wake the model");
		publication.markSample(agent);
		assertEquals(suppressed, publication.publish(agent, session, near, writer), "an unchanged measured distance stays suppressed");

		publication.markAttention(agent);
		assertEquals(committed, publication.publish(agent, session, dropSample(0, 1_400L), writer), "forced attention publishes");
		JsonObject forced = deliveries.getLast();
		assertTrue(forced.get("attention").getAsBoolean() && !forced.has("sampleOnly"), "an action result's forced attention keeps its wake");
		publication.markAttention(agent);
		assertEquals(committed, publication.publish(agent, session, dropSample(4, 1_450L), writer), "forced attention with a new edge");
		JsonObject forcedEdge = deliveries.getLast();
		assertTrue(forcedEdge.get("attention").getAsBoolean() && !forcedEdge.has("sampleOnly")
				&& forcedEdge.getAsJsonArray("changedFacts").contains(new com.google.gson.JsonPrimitive("player.dropAhead")),
				"the edge stays a listed fact beside the forced reason");

		JsonObject hurt = dropSample(0, 1_500L);
		hurt.getAsJsonObject("player").addProperty("health", 12);
		publication.markSample(agent);
		assertEquals(committed, publication.publish(agent, session, hurt, writer), "a retreat while hurt");
		assertTrue(deliveries.getLast().get("attention").getAsBoolean() && !deliveries.getLast().has("sampleOnly"),
				"another changed fact keeps its attention");

		JsonObject heartbeat = dropSample(4, 1_550L);
		heartbeat.getAsJsonObject("player").addProperty("health", 12);
		assertEquals(committed, publication.publish(agent, session, heartbeat, writer, true), "a heartbeat with a new edge");
		assertTrue(!deliveries.getLast().get("attention").getAsBoolean() && !deliveries.getLast().has("sampleOnly"),
				"a heartbeat stays a plain heartbeat: the drop neither adds nor removes its reason");
		return 25;
	}

	private static void verifyObservationPublicationLifecycle(AgentId agent) {
		MultiplexedServerBridge.ObservationPublication publication = new MultiplexedServerBridge.ObservationPublication(16, 16);
		Object oldSession = new Object();
		Object newSession = new Object();
		MultiplexedServerBridge.onSessionAccepted(publication, oldSession);
		JsonObject oldObservation = observation("00000000-0000-0000-0000-000000000002", 1_000L);
		assertEquals(MultiplexedServerBridge.ObservationPublication.Result.COMMITTED,
				publication.publish(agent, oldSession, oldObservation, (ignoredAgent, ignoredPayload) -> true),
				"old session writer commits its observation before disconnect");
		publication.offer(agent);
		assertEquals(1, publication.retainedCount(), "old session baseline is retained before reset");
		assertEquals(1, publication.pendingCount(), "old session queue is retained before reset");

		MultiplexedServerBridge.onSessionClosed(publication, oldSession);
		MultiplexedServerBridge.onSessionAccepted(publication, newSession);
		AtomicBoolean staleWriterCalled = new AtomicBoolean();
		JsonObject staleObservation = observation("00000000-0000-0000-0000-000000000003", 1_001L);
		assertEquals(MultiplexedServerBridge.ObservationPublication.Result.STALE_SESSION,
				publication.publish(agent, oldSession, staleObservation, (ignoredAgent, ignoredPayload) -> {
					staleWriterCalled.set(true);
					return true;
				}),
				"old session observation cannot publish after reset activates a new session");
		assertTrue(!staleWriterCalled.get(), "new session writer never receives stale old-session observation");
		assertEquals(0, publication.retainedCount(), "reset clears old delivered baseline before new session");
		assertEquals(0, publication.pendingCount(), "reset clears old queued observation before new session");

		List<JsonObject> freshDeliveries = new ArrayList<>();
		JsonObject freshObservation = observation("00000000-0000-0000-0000-000000000003", 1_002L);
		assertEquals(MultiplexedServerBridge.ObservationPublication.Result.COMMITTED,
				publication.publish(agent, newSession, freshObservation, (ignoredAgent, payload) -> {
					freshDeliveries.add(payload.deepCopy());
					return true;
				}),
				"new session writer commits a fresh observation");
		assertEquals(1, freshDeliveries.size(), "new session receives exactly its fresh observation");
		assertTrue(!freshDeliveries.getFirst().get("attention").getAsBoolean(),
				"fresh observation starts from an empty reset baseline");
		assertEquals(1, publication.retainedCount(), "new session baseline is retained after commit");
	}

	private static void verifyObservationCadence(List<AgentId> agents) {
		MultiplexedServerBridge.ObservationPublication publication =
				new MultiplexedServerBridge.ObservationPublication(16, 16, 1);
		List<AgentId> heartbeats = new ArrayList<>();
		for (int tick = 0; tick < agents.size(); tick++) {
			publication.scheduleIdleHeartbeat(agents);
			List<AgentId> emitted = new ArrayList<>();
			publication.drain(emitted::add);
			assertEquals(1, emitted.size(), "idle heartbeat is bounded to one agent per tick");
			heartbeats.addAll(emitted);
		}
		assertEquals(agents, heartbeats, "idle heartbeat rotates through all registered agents");

		Object session = new Object();
		MultiplexedServerBridge.onSessionAccepted(publication, session);
		AgentId agent = agents.getFirst();
		JsonObject first = observation("00000000-0000-0000-0000-000000000002", 1_000L);
		assertEquals(MultiplexedServerBridge.ObservationPublication.Result.COMMITTED,
				publication.publish(agent, session, first, (ignoredAgent, ignoredPayload) -> true, false),
				"the first urgent observation establishes a delivered baseline");
		AtomicInteger fitCalls = new AtomicInteger();
		MultiplexedServerBridge.ObservationPublication singleFitPublication =
				new MultiplexedServerBridge.ObservationPublication(16, 16, (ignoredAgent, payload) -> {
					fitCalls.incrementAndGet();
					return new ServerObservationWireBudget.Fitted(payload, List.of());
				});
		singleFitPublication.activate(session);
		JsonObject singleFitObservation = observation("00000000-0000-0000-0000-000000000002", 1_000L);
		assertEquals(MultiplexedServerBridge.ObservationPublication.Result.COMMITTED,
				singleFitPublication.publish(agent, session, singleFitObservation,
						(ignoredAgent, ignoredPayload) -> true, false),
				"an under-budget observation publishes through the single-fit path");
		assertEquals(1, fitCalls.get(), "an under-budget observation is fitted once");
		assertTrue(!singleFitObservation.has("eventSequence"), "single-fit publication does not mutate the collector snapshot");
		JsonObject unchanged = first.deepCopy();
		unchanged.addProperty("observedAtEpochMs", 1_001L);
		assertEquals(MultiplexedServerBridge.ObservationPublication.Result.SUPPRESSED,
				publication.publish(agent, session, unchanged, (ignoredAgent, ignoredPayload) -> true, false),
				"unchanged event-driven observations are suppressed");
		assertTrue(publication.markAttention(agent), "urgent attention can bypass unchanged suppression");
		assertEquals(MultiplexedServerBridge.ObservationPublication.Result.COMMITTED,
				publication.publish(agent, session, unchanged, (ignoredAgent, ignoredPayload) -> true, false),
				"urgent attention publishes even when facts are unchanged");
		JsonObject heartbeat = unchanged.deepCopy();
		heartbeat.addProperty("observedAtEpochMs", 1_002L);
		assertEquals(MultiplexedServerBridge.ObservationPublication.Result.COMMITTED,
				publication.publish(agent, session, heartbeat, (ignoredAgent, ignoredPayload) -> true, true),
				"a scheduled heartbeat publishes unchanged facts");
		publication.scheduleIdleHeartbeat(agents);
		assertTrue(publication.pendingCount() > 0, "heartbeat remains queued before a session reset");
		MultiplexedServerBridge.onSessionClosed(publication, session);
		assertEquals(0, publication.pendingCount(), "session cleanup clears pending idle heartbeats");
		verifyDueHeartbeatCadence(agents.subList(0, Math.min(2, agents.size())));
	}

	private static void verifyDueHeartbeatCadence(List<AgentId> agents) {
		MultiplexedServerBridge.ObservationPublication publication =
				new MultiplexedServerBridge.ObservationPublication(16, 16, 3);
		Object session = new Object();
		MultiplexedServerBridge.onSessionAccepted(publication, session);
		List<AgentId> emitted = new ArrayList<>();
		for (int tick = 0; tick < 8; tick++) {
			final long observedAt = 2_000L + tick;
			publication.scheduleIdleHeartbeat(agents);
			publication.drain(agentId -> {
				emitted.add(agentId);
				assertTrue(publication.takeHeartbeat(agentId), "scheduled work is marked as a heartbeat");
				assertEquals(MultiplexedServerBridge.ObservationPublication.Result.COMMITTED,
						publication.publish(agentId, session, observation("00000000-0000-0000-0000-000000000002", observedAt),
								(ignoredAgent, ignoredPayload) -> true, true),
						"a due heartbeat commits and advances its next due tick");
			});
		}
		assertEquals(List.of(agents.get(0), agents.get(1), agents.get(0), agents.get(1), agents.get(0), agents.get(1)),
				emitted, "minimum interval spaces each agent while retaining fair rotation");

		MultiplexedServerBridge.ObservationPublication retryPublication =
				new MultiplexedServerBridge.ObservationPublication(16, 16, 3);
		MultiplexedServerBridge.onSessionAccepted(retryPublication, session);
		retryPublication.scheduleIdleHeartbeat(List.of(agents.get(0)));
		List<AgentId> retryDrain = new ArrayList<>();
		retryPublication.drain(agentId -> {
			retryDrain.add(agentId);
			assertTrue(retryPublication.takeHeartbeat(agentId), "failed heartbeat is identified for retry");
			assertEquals(MultiplexedServerBridge.ObservationPublication.Result.DELIVERY_RETRY,
					retryPublication.publish(agentId, session, observation("00000000-0000-0000-0000-000000000002", 3_000L),
								(ignoredAgent, ignoredPayload) -> false, true),
						"a failed heartbeat remains undelivered");
		});
		assertTrue(retryPublication.offerHeartbeat(agents.get(0)), "failed heartbeat can be requeued");
		retryPublication.drain(agentId -> {
			assertTrue(retryPublication.takeHeartbeat(agentId), "requeued heartbeat retains its bypass marker");
			assertEquals(MultiplexedServerBridge.ObservationPublication.Result.COMMITTED,
					retryPublication.publish(agentId, session, observation("00000000-0000-0000-0000-000000000002", 3_001L),
								(ignoredAgent, ignoredPayload) -> true, true),
						"a requeued heartbeat commits successfully");
		});
		assertEquals(List.of(agents.get(0)), retryDrain, "only the failed agent is retried");

		MultiplexedServerBridge.ObservationPublication cleanupPublication =
				new MultiplexedServerBridge.ObservationPublication(16, 16, 3);
		Object oldSession = new Object();
		Object newSession = new Object();
		MultiplexedServerBridge.onSessionAccepted(cleanupPublication, oldSession);
		cleanupPublication.scheduleIdleHeartbeat(List.of(agents.get(0)));
		MultiplexedServerBridge.onSessionAccepted(cleanupPublication, newSession);
		assertEquals(0, cleanupPublication.pendingCount(), "session replacement clears queued heartbeat state");
		cleanupPublication.scheduleIdleHeartbeat(List.of(agents.get(0)));
		List<AgentId> freshSession = new ArrayList<>();
		cleanupPublication.drain(agentId -> {
			freshSession.add(agentId);
			assertTrue(cleanupPublication.takeHeartbeat(agentId), "fresh session starts with a due heartbeat");
		});
		assertEquals(List.of(agents.get(0)), freshSession, "session replacement does not delay first observation");
	}

	/** Counts looks: bots that rest are looked at a quarter as often, and the tick one stops resting its look is due. */
	private static void verifyRestingCadence(List<AgentId> candidates) {
		int normal = MultiplexedServerBridge.DEFAULT_HEARTBEAT_MIN_INTERVAL_TICKS, resting = MultiplexedServerBridge.RESTING_HEARTBEAT_INTERVAL_TICKS;
		List<AgentId> four = candidates.subList(0, 4);
		assertEquals(4 * (400 / normal), looks(four, 400, tick -> Set.of()).size(), "four busy bots are looked at every " + normal + " ticks each");
		assertEquals(4 * (400 / resting), looks(four, 400, tick -> Set.copyOf(four)).size(), "four resting bots are looked at every " + resting + " ticks each");
		AgentId busy = four.get(1);
		List<AgentId> mixed = looks(four, 400, tick -> Set.of(four.get(0), four.get(2), four.get(3)));
		assertEquals(400 / normal, java.util.Collections.frequency(mixed, busy), "a busy bot among resting ones keeps its own pace");

		// One bot, looked at on tick 1: whatever wakes it brings a look no later than it would have come without any rest.
		AgentId one = four.getFirst();
		for (int wakes = 2; wakes <= resting + 5; wakes++) {
			int wakeTick = wakes;
			int always = firstLookFrom(one, wakeTick, tick -> Set.of());
			int rested = firstLookFrom(one, wakeTick, tick -> tick < wakeTick ? Set.of(one) : Set.of());
			assertTrue(rested <= wakeTick + normal && (rested <= always || rested - wakeTick <= normal),
					"woken on tick " + wakeTick + " it was looked at on tick " + rested + ", without rest on tick " + always);
			if (wakeTick > 1 + normal && wakeTick <= 1 + resting) assertEquals(wakeTick, rested, "a look that is overdue comes on the waking tick itself");
		}
	}

	private static int firstLookFrom(AgentId agent, int from, java.util.function.IntFunction<Set<AgentId>> resting) {
		List<Integer> ticks = new ArrayList<>();
		looks(List.of(agent), from + 100, tick -> resting.apply(tick), ticks);
		return ticks.stream().filter(tick -> tick >= from).findFirst().orElseThrow();
	}

	private static List<AgentId> looks(List<AgentId> agents, int ticks, java.util.function.IntFunction<Set<AgentId>> resting) {
		return looks(agents, ticks, resting, new ArrayList<>());
	}

	private static List<AgentId> looks(List<AgentId> agents, int ticks, java.util.function.IntFunction<Set<AgentId>> resting, List<Integer> atTicks) {
		MultiplexedServerBridge.ObservationPublication publication = new MultiplexedServerBridge.ObservationPublication(16, 1);
		Object session = new Object();
		MultiplexedServerBridge.onSessionAccepted(publication, session);
		List<AgentId> looked = new ArrayList<>();
		for (int tick = 1; tick <= ticks; tick++) {
			int now = tick;
			publication.scheduleIdleHeartbeat(agents, resting.apply(tick));
			publication.drain(agentId -> {
				publication.takeHeartbeat(agentId);
				publication.publish(agentId, session, observation("00000000-0000-0000-0000-000000000002", 1_000L + now), (ignoredAgent, ignoredPayload) -> true, true);
				looked.add(agentId);
				atTicks.add(now);
			});
		}
		return looked;
	}

	private static void verifyInspectionQueryValidation() {
		JsonObject query = new JsonObject();
		query.addProperty("section", "observation");
		JsonObject normalized = MultiplexedServerBridge.validateInspectionQuery(query);
		assertEquals(0, normalized.get("offset").getAsInt(), "inspection defaults its offset");
		assertEquals(16, normalized.get("limit").getAsInt(), "inspection defaults its page size");
		assertTrue(!query.has("offset"), "inspection validation does not mutate its input");
		for (String section : List.of("observation", "inventory", "menu", "entities", "blocks", "events", "landmarks", "nearby_containers")) {
			query.addProperty("section", section);
			MultiplexedServerBridge.validateInspectionQuery(query);
		}
		for (String field : List.of("offset", "limit")) {
			JsonObject bad = query.deepCopy();
			bad.addProperty(field, "1");
			assertThrowsCode(() -> MultiplexedServerBridge.validateInspectionQuery(bad), "INVALID_INSPECTION");
			bad.addProperty(field, 1.5);
			assertThrowsCode(() -> MultiplexedServerBridge.validateInspectionQuery(bad), "INVALID_INSPECTION");
			bad.add(field, com.google.gson.JsonNull.INSTANCE);
			assertThrowsCode(() -> MultiplexedServerBridge.validateInspectionQuery(bad), "INVALID_INSPECTION");
		}
		query.addProperty("section", "observation");
		query.addProperty("slot", 0);
		assertThrowsCode(() -> MultiplexedServerBridge.validateInspectionQuery(query), "INVALID_INSPECTION");
		query.remove("slot");
		query.addProperty("offset", 4097);
		assertThrowsCode(() -> MultiplexedServerBridge.validateInspectionQuery(query), "INVALID_INSPECTION");
		query.remove("offset");
		query.addProperty("section", "item");
		assertThrowsCode(() -> MultiplexedServerBridge.validateInspectionQuery(query), "INVALID_INSPECTION");
		query.addProperty("slot", 40);
		MultiplexedServerBridge.validateInspectionQuery(query);
		query.remove("slot");
		query.addProperty("section", "block");
		query.addProperty("x", -30_000_000);
		query.addProperty("y", -64);
		assertThrowsCode(() -> MultiplexedServerBridge.validateInspectionQuery(query), "INVALID_INSPECTION");
		query.addProperty("z", 30_000_000);
		MultiplexedServerBridge.validateInspectionQuery(query);
		query.addProperty("y", 2049);
		assertThrowsCode(() -> MultiplexedServerBridge.validateInspectionQuery(query), "INVALID_INSPECTION");
		JsonObject events = new JsonObject();
		events.addProperty("section", "events");
		events.addProperty("afterSequence", -1);
		MultiplexedServerBridge.validateInspectionQuery(events);
		events.addProperty("afterSequence", 9_007_199_254_740_992L);
		assertThrowsCode(() -> MultiplexedServerBridge.validateInspectionQuery(events), "INVALID_INSPECTION");
		JsonObject recipes = new JsonObject();
		recipes.addProperty("section", "recipes");
		recipes.addProperty("recipeId", "minecraft:oak_planks");
		MultiplexedServerBridge.validateInspectionQuery(recipes);
		recipes.addProperty("recipeId", "../invalid");
		assertThrowsCode(() -> MultiplexedServerBridge.validateInspectionQuery(recipes), "INVALID_INSPECTION");
		recipes.addProperty("recipeId", "minecraft:oak_planks");
		recipes.addProperty("section", "mechanics");
		assertThrowsCode(() -> MultiplexedServerBridge.validateInspectionQuery(recipes), "INVALID_INSPECTION");
		JsonObject survey = new JsonObject();
		survey.addProperty("section", "survey");
		assertEquals(4, MultiplexedServerBridge.validateInspectionQuery(survey).get("limit").getAsInt(), "a survey defaults to 4 rows per section");
		com.google.gson.JsonArray include = new com.google.gson.JsonArray();
		include.add("structures");
		include.add("blocks:minecraft:diamond_ore");
		survey.add("include", include);
		com.google.gson.JsonArray exclude = new com.google.gson.JsonArray();
		exclude.add("biomes");
		survey.add("exclude", exclude);
		survey.addProperty("limit", 8);
		MultiplexedServerBridge.validateInspectionQuery(survey);
		survey.addProperty("limit", 9);
		assertThrowsCode(() -> MultiplexedServerBridge.validateInspectionQuery(survey), "INVALID_INSPECTION");
		survey.addProperty("limit", 2);
		exclude.add("blocks:minecraft:stone");
		assertThrowsCode(() -> MultiplexedServerBridge.validateInspectionQuery(survey), "INVALID_INSPECTION");
		exclude.remove(1);
		include.add("threats");
		assertThrowsCode(() -> MultiplexedServerBridge.validateInspectionQuery(survey), "INVALID_INSPECTION");
		include.remove(2);
		survey.addProperty("offset", 0);
		assertThrowsCode(() -> MultiplexedServerBridge.validateInspectionQuery(survey), "INVALID_INSPECTION");
	}

	private static void verifyInspectionPublication(AgentId agent) {
		MultiplexedServerBridge.ObservationPublication publication = new MultiplexedServerBridge.ObservationPublication(16, 16);
		Object session = new Object();
		publication.activate(session);
		JsonObject page = inspectionPage(65, 32);
		assertThrowsCode(() -> publication.deliverInspection(agent, session, page, (id, value) -> true), "STALE_FACTS");
		JsonObject baseline = observation(inspectionId(1), 1000);
		baseline.add("entities", inspectionPage(1, 64).get("entries"));
		JsonObject world = new JsonObject();
		world.addProperty("worldId", "test-world");
		world.addProperty("dimension", "minecraft:overworld");
		baseline.add("world", world);
		publication.publish(agent, session, baseline, (id, value) -> true);
		publication.markAttention(agent);
		List<JsonObject> deliveries = new ArrayList<>();
		assertEquals(MultiplexedServerBridge.ObservationPublication.Result.COMMITTED,
				publication.deliverInspection(agent, session, page, (id, value) -> { deliveries.add(value.deepCopy()); return true; }),
				"focused entity page publishes successfully");
		long sequence = deliveries.getFirst().get("eventSequence").getAsLong();
		assertEquals(1L, sequence, "focused query retains the existing causal observation sequence");
		assertTrue(!page.has("eventSequence"), "inspection publication does not mutate collector output");
		for (int index = 1; index <= 96; index++) publication.requireObservedTarget(agent, sequence, inspectionId(index));
		assertThrowsCode(() -> publication.requireObservedTarget(agent, sequence, inspectionId(97)), "TARGET_NOT_OBSERVED");
		assertEquals(1, publication.retainedCount(), "inspection preserves exactly one full baseline");
		assertEquals(MultiplexedServerBridge.ObservationPublication.Result.DELIVERY_RETRY,
				publication.deliverInspection(agent, session, inspectionPage(97, 1), (id, value) -> false),
				"failed write does not commit focused target authority");
		assertThrowsCode(() -> publication.requireObservedTarget(agent, sequence, inspectionId(97)), "TARGET_NOT_OBSERVED");
		assertThrows(BridgeProtocolException.class, () -> publication.deliverInspection(agent, session, inspectionPage(98, 1),
				(id, value) -> { throw new BridgeProtocolException("INSPECTION_TOO_LARGE", "oversize"); }), "oversized inspection fails before target commit");
		assertThrowsCode(() -> publication.requireObservedTarget(agent, sequence, inspectionId(98)), "TARGET_NOT_OBSERVED");
		JsonObject otherSection = inspectionPage(99, 1);
		otherSection.addProperty("section", "inventory");
		publication.deliverInspection(agent, session, otherSection, (id, value) -> true);
		assertThrowsCode(() -> publication.requireObservedTarget(agent, sequence, inspectionId(99)), "TARGET_NOT_OBSERVED");
		JsonObject hidden = inspectionPage(100, 1);
		hidden.add("unreturned", inspectionPage(101, 1).get("entries"));
		publication.deliverInspection(agent, session, hidden, (id, value) -> true);
		publication.requireObservedTarget(agent, sequence, inspectionId(100));
		assertThrowsCode(() -> publication.requireObservedTarget(agent, sequence, inspectionId(101)), "TARGET_NOT_OBSERVED");
		JsonObject wrongWorld = inspectionPage(102, 1);
		wrongWorld.addProperty("dimension", "minecraft:the_nether");
		assertThrowsCode(() -> publication.deliverInspection(agent, session, wrongWorld, (id, value) -> true), "STALE_FACTS");
		for (int start = 101; start < 320; start += 32) {
			publication.deliverInspection(agent, session, inspectionPage(start, Math.min(32, 320 - start)), (id, value) -> true);
		}
		AtomicBoolean overLimitWritten = new AtomicBoolean();
		assertThrowsCode(() -> publication.deliverInspection(agent, session, inspectionPage(321, 5), (id, value) -> {
			overLimitWritten.set(true); return true;
		}), "INSPECTION_AUTHORITY_LIMIT");
		assertTrue(!overLimitWritten.get(), "authority capacity cannot silently discard delivered target references");
		assertEquals(MultiplexedServerBridge.ObservationPublication.Result.COMMITTED,
				publication.publish(agent, session, baseline, (id, value) -> true), "inspection preserves pending attention and full baseline delta");
		publication.requireObservedTarget(agent, sequence, inspectionId(100));
		assertThrowsCode(() -> publication.requireObservedTarget(agent, 2L, inspectionId(100)), "TARGET_NOT_OBSERVED");
		Object replacement = new Object();
		publication.activate(replacement);
		AtomicBoolean staleWritten = new AtomicBoolean();
		assertEquals(MultiplexedServerBridge.ObservationPublication.Result.STALE_SESSION,
				publication.deliverInspection(agent, session, page, (id, value) -> { staleWritten.set(true); return true; }),
				"old session inspection cannot authorize targets in replacement session");
		assertTrue(!staleWritten.get(), "stale session inspection is not written");
		assertThrowsCode(() -> publication.requireObservedTarget(agent, sequence, inspectionId(100)), "TARGET_NOT_OBSERVED");
	}

	private static String inspectionId(int value) { return new UUID(0L, value).toString(); }

	private static JsonObject inspectionPage(int first, int count) {
		JsonObject result = new JsonObject();
		result.addProperty("section", "entities");
		result.addProperty("worldId", "test-world");
		result.addProperty("dimension", "minecraft:overworld");
		JsonArray entries = new JsonArray();
		for (int index = first; index < first + count; index++) entries.add(entity(inspectionId(index)));
		result.add("entries", entries);
		return result;
	}

	private static void verifyInspectionWireBudget(AgentId agent) {
		BridgeEnvelopeCodec codec = new BridgeEnvelopeCodec();
		String serverId = UUID.randomUUID().toString();
		JsonObject correlation = new JsonObject();
		correlation.addProperty("goalRevision", 9_007_199_254_740_991L);
		correlation.addProperty("requestId", "r".repeat(128));
		JsonObject source = observation(inspectionId(1), 1000);
		source.addProperty("eventSequence", 9_007_199_254_740_991L);
		source.addProperty("protected", "p".repeat(55_000));
		JsonArray entities = new JsonArray();
		for (int index = 0; index < 32; index++) {
			JsonObject entity = entity(inspectionId(index + 1));
			entity.addProperty("name", "ÃƒÂ°Ã…Â¸Ã‚Â§Ã‚Â­".repeat(120));
			entities.add(entity);
		}
		source.add("entities", entities);
		var fitted = MultiplexedServerBridge.fitInspectionObservation(codec, serverId, agent, correlation, source);
		assertTrue(!fitted.reductions().isEmpty(), "oversized observation is fitted for its correlated envelope");
		JsonObject reply = MultiplexedServerBridge.inspectionObservationReply(correlation, fitted.takeObservation());
		assertTrue(codec.encodedLineBytes(new BridgeEnvelope(2, serverId, agent.toString(), "observation", "m".repeat(128), fitted.takeObservation()))
				<= BridgeEnvelopeCodec.MAX_LINE_BYTES, "normal observation remains within the full wire budget");
		assertTrue(codec.encodedLineBytes(new BridgeEnvelope(2, serverId, agent.toString(), "inspection_result", "m".repeat(128), reply))
				<= BridgeEnvelopeCodec.MAX_LINE_BYTES, "correlated observation including request id and nesting remains within the full wire budget");
		assertEquals(32, source.getAsJsonArray("entities").size(), "wire fitting preserves collector source");
		JsonObject boundary = observation(inspectionId(1), 1000);
		boundary.addProperty("eventSequence", 1L);
		boundary.getAsJsonArray("entities").get(0).getAsJsonObject().addProperty("name", "x".repeat(1024));
		boundary.addProperty("protected", "");
		int overhead = codec.encodedLineBytes(new BridgeEnvelope(2, serverId, agent.toString(), "observation", "m".repeat(128), boundary));
		boundary.addProperty("protected", "p".repeat(BridgeEnvelopeCodec.MAX_LINE_BYTES - overhead));
		assertEquals(BridgeEnvelopeCodec.MAX_LINE_BYTES,
				codec.encodedLineBytes(new BridgeEnvelope(2, serverId, agent.toString(), "observation", "m".repeat(128), boundary)),
				"boundary fixture fits the original observation envelope exactly");
		assertTrue(codec.encodedLineBytes(new BridgeEnvelope(2, serverId, agent.toString(), "inspection_result", "m".repeat(128),
				MultiplexedServerBridge.inspectionObservationReply(correlation, boundary))) > BridgeEnvelopeCodec.MAX_LINE_BYTES,
				"reusing an observation-fitted payload overflows its correlated inspection envelope");
		var boundaryFit = MultiplexedServerBridge.fitInspectionObservation(codec, serverId, agent, correlation, boundary);
		assertTrue(codec.encodedLineBytes(new BridgeEnvelope(2, serverId, agent.toString(), "inspection_result", "m".repeat(128),
				MultiplexedServerBridge.inspectionObservationReply(correlation, boundaryFit.takeObservation()))) <= BridgeEnvelopeCodec.MAX_LINE_BYTES,
				"inspection fitting fixes the exact double-envelope boundary failure");
		source.addProperty("protected", "p".repeat(66_000));
		assertThrows(BridgeProtocolException.class, () -> MultiplexedServerBridge.fitInspectionObservation(codec, serverId, agent, correlation, source),
				"oversized protected facts fail before any inspection result is published");
	}

	private static JsonObject observation(String targetId, long observedAtEpochMs) {
		JsonObject observation = new JsonObject();
		observation.addProperty("observedAtEpochMs", observedAtEpochMs);
		JsonArray entities = new JsonArray();
		entities.add(entity(targetId));
		observation.add("entities", entities);
		return observation;
	}

	private static void verifyInventoryMarker(AgentId agent) {
		java.util.Map<AgentId, ObservationInventoryMarker.Baseline> delivered = new java.util.HashMap<>();
		JsonObject observation = com.google.gson.JsonParser.parseString("{\"ready\":true,\"inventory\":{\"items\":[{\"itemId\":\"minecraft:oak_log\",\"count\":3,\"damage\":0,\"maxDamage\":0,\"slot\":0}],\"selectedItem\":\"minecraft:oak_log\"},\"player\":{\"health\":20}}").getAsJsonObject();
		String original = observation.toString();
		ObservationInventoryMarker.Outgoing first = ObservationInventoryMarker.prepare(delivered.get(agent), observation);
		assertEquals(original, observation.toString(), "preparing never mutates the delivered baseline");
		assertTrue(first.payload().getAsJsonObject("inventory").has("items"), "the first observation of a connection carries the full inventory");
		String hash = first.payload().get("inventoryHash").getAsString();
		assertEquals(16, hash.length(), "a 64-bit hex hash names the full inventory");
		ObservationInventoryMarker.remember(delivered, agent, first);
		ObservationInventoryMarker.Outgoing repeat = ObservationInventoryMarker.prepare(delivered.get(agent), observation.deepCopy());
		assertEquals("{\"unchanged\":\"" + hash + "\"}", repeat.payload().get("inventory").toString(), "an unchanged inventory becomes a marker");
		assertTrue(!repeat.payload().has("inventoryHash"), "a marker carries no second hash");
		assertEquals(observation.get("player"), repeat.payload().get("player"), "every other field is unchanged");
		ObservationInventoryMarker.remember(delivered, agent, repeat);
		JsonObject changed = observation.deepCopy();
		changed.getAsJsonObject("inventory").getAsJsonArray("items").get(0).getAsJsonObject().addProperty("count", 4);
		ObservationInventoryMarker.Outgoing afterChange = ObservationInventoryMarker.prepare(delivered.get(agent), changed);
		assertTrue(afterChange.payload().getAsJsonObject("inventory").has("items"), "a changed inventory is sent in full");
		assertTrue(!hash.equals(afterChange.payload().get("inventoryHash").getAsString()), "a changed inventory gets a new hash");
		ObservationInventoryMarker.remember(delivered, agent, afterChange);
		int markers = 0;
		for (int index = 0; index < ObservationInventoryMarker.FULL_EVERY; index++) {
			ObservationInventoryMarker.Outgoing next = ObservationInventoryMarker.prepare(delivered.get(agent), changed.deepCopy());
			if (!next.payload().getAsJsonObject("inventory").has("items")) markers++;
			ObservationInventoryMarker.remember(delivered, agent, next);
		}
		assertEquals(ObservationInventoryMarker.FULL_EVERY - 1, markers, "an unchanged inventory is still sent in full every FULL_EVERY observations");
		JsonObject unavailable = com.google.gson.JsonParser.parseString("{\"ready\":false}").getAsJsonObject();
		ObservationInventoryMarker.Outgoing dead = ObservationInventoryMarker.prepare(delivered.get(agent), unavailable);
		assertTrue(dead.payload() == unavailable, "an observation without an inventory is sent as is");
		ObservationInventoryMarker.remember(delivered, agent, dead);
		assertTrue(delivered.containsKey(agent), "and keeps the inventory baseline");
		delivered.remove(agent);
		assertTrue(ObservationInventoryMarker.prepare(delivered.get(agent), observation).payload().getAsJsonObject("inventory").has("items"),
				"with no stored inventory for the agent the full inventory is sent");
		JsonObject request = com.google.gson.JsonParser.parseString("{\"goalRevision\":4}").getAsJsonObject();
		assertEquals(false, MultiplexedServerBridge.requestsFullInventory(request), "a routine observation request keeps the stored inventory");
		request.addProperty("fullInventory", true);
		assertEquals(true, MultiplexedServerBridge.requestsFullInventory(request), "a request after a marker miss asks for the inventory in full");
		request.addProperty("fullInventory", "yes");
		assertThrowsBridgeCode(() -> MultiplexedServerBridge.requestsFullInventory(request), "INVALID_FIELD", "fullInventory must be a boolean");
	}

	private static void verifyExactTargetObservationLedger(AgentId agent) {
		MultiplexedServerBridge.PublishedObservationState state = new MultiplexedServerBridge.PublishedObservationState(16);
		JsonObject first = com.google.gson.JsonParser.parseString("{\"world\":{\"dimension\":\"minecraft:overworld\"},\"position\":{\"x\":0.5,\"y\":64,\"z\":-0.5},\"player\":{\"health\":20,\"footing\":{\"drop\":4,\"atLeast\":true,\"yaw\":-90}}}").getAsJsonObject();
		state.commit(agent, first);
		JsonObject repeat = first.deepCopy();
		state.omitUnchangedFooting(agent, repeat);
		assertEquals(false, repeat.getAsJsonObject("player").has("footing"), "unchanged absolute footing omitted");
		state.commit(agent, repeat);
		repeat = first.deepCopy();
		state.omitUnchangedFooting(agent, repeat);
		assertEquals(false, repeat.getAsJsonObject("player").has("footing"), "omitted event retains last delivered footing");
		state.forgetDelivered(agent, null);
		JsonObject resynced = first.deepCopy();
		state.omitUnchangedFooting(agent, resynced);
		assertEquals(true, resynced.getAsJsonObject("player").has("footing"), "a resync delivers footing again");
		assertEquals(Set.of(), state.threatBaseline(agent), "a resync announces every current threat again");
		state.commit(agent, first);
		for (String field : new String[] {"drop", "atLeast", "into", "yaw"}) {
			JsonObject changed = first.deepCopy();
			JsonObject footing = changed.getAsJsonObject("player").getAsJsonObject("footing");
			if (field.equals("into")) footing.addProperty(field, "lava");
			else if (field.equals("atLeast")) footing.remove(field);
			else footing.addProperty(field, 9);
			state.omitUnchangedFooting(agent, changed);
			assertEquals(true, changed.getAsJsonObject("player").has("footing"), "changed footing delivered: " + field);
		}
		JsonObject withinBlock = first.deepCopy();
		withinBlock.getAsJsonObject("position").addProperty("x", 0.9);
		withinBlock.getAsJsonObject("position").addProperty("z", -0.9);
		state.omitUnchangedFooting(agent, withinBlock);
		assertEquals(false, withinBlock.getAsJsonObject("player").has("footing"), "same standing block retains footing baseline");
		for (String axis : new String[] {"x", "y", "z"}) {
			JsonObject moved = first.deepCopy();
			moved.getAsJsonObject("position").addProperty(axis, axis.equals("y") ? 65 : 1);
			state.omitUnchangedFooting(agent, moved);
			assertEquals(true, moved.getAsJsonObject("player").has("footing"), "same edge at another standing block delivered: " + axis);
		}
		JsonObject otherDimension = first.deepCopy();
		otherDimension.getAsJsonObject("world").addProperty("dimension", "minecraft:the_nether");
		state.omitUnchangedFooting(agent, otherDimension);
		assertEquals(true, otherDimension.getAsJsonObject("player").has("footing"), "same edge in another dimension delivered");
		JsonObject noEdge = first.deepCopy();
		noEdge.getAsJsonObject("player").remove("footing");
		MultiplexedServerBridge.dangerFootingFitter((id, payload) -> {}, state,
				(id, payload) -> ServerObservationWireBudget.fit(payload, ignored -> 0, 0)).apply(agent, noEdge);
		state.commit(agent, noEdge);
		repeat = first.deepCopy();
		state.omitUnchangedFooting(agent, repeat);
		assertEquals(true, repeat.getAsJsonObject("player").has("footing"), "footing-less probe and delivery clear stale edge, including after respawn");
		int[] probes = {0};
		var fitter = MultiplexedServerBridge.dangerFootingFitter((id, payload) -> probes[0]++, state,
				(id, payload) -> ServerObservationWireBudget.fit(payload, ignored -> 0, 0));
		fitter.apply(agent, first.deepCopy());
		fitter.apply(agent, first.deepCopy());
		assertEquals(1, probes[0], "two fitter passes compute exposure once even when no footing is added");
		state.remove(agent);
		repeat = first.deepCopy();
		state.omitUnchangedFooting(agent, repeat);
		assertEquals(true, repeat.getAsJsonObject("player").has("footing"), "agent removal clears footing baseline");

		JsonObject observation = new JsonObject();
		observation.addProperty("eventSequence", 1L);
		JsonArray entities = new JsonArray();
		entities.add(entity("00000000-0000-0000-0000-000000000002"));
		entities.add(entity("00000000-0000-0000-0000-000000000001"));
		observation.add("entities", entities);
		state.commit(agent, observation);
		state.requireObservedTarget(agent, 1L, "00000000-0000-0000-0000-000000000001");
		assertThrowsCode(() -> state.requireObservedTarget(agent, 1L, "00000000-0000-0000-0000-000000000003"), "TARGET_NOT_OBSERVED");
		state.retainConversationSource(agent, "00000000-0000-0000-0000-000000000004");
		state.requireDirectMessageRecipient(agent, 1L, "00000000-0000-0000-0000-000000000004");
		assertThrowsCode(() -> state.requireDirectMessageRecipient(agent, 1L, "00000000-0000-0000-0000-000000000003"), "TARGET_NOT_OBSERVED");
		for (long sequence = 2; sequence <= 2_401; sequence++) {
			JsonObject next = new JsonObject();
			next.addProperty("eventSequence", sequence);
			next.add("entities", new JsonArray());
			state.commit(agent, next);
		}
		state.requireObservedTarget(agent, 1L, "00000000-0000-0000-0000-000000000001");
		for (long sequence = 2_402; sequence <= 4_097; sequence++) {
			JsonObject next = new JsonObject();
			next.addProperty("eventSequence", sequence);
			next.add("entities", new JsonArray());
			state.commit(agent, next);
		}
		assertThrowsCode(() -> state.requireObservedTarget(agent, 1L, "00000000-0000-0000-0000-000000000001"), "STALE_FACTS");
		state.remove(agent);
		assertThrowsCode(() -> state.requireObservedTarget(agent, 4_097L, "00000000-0000-0000-0000-000000000001"), "TARGET_NOT_OBSERVED");
		assertThrowsCode(() -> state.requireDirectMessageRecipient(agent, 4_097L, "00000000-0000-0000-0000-000000000004"), "TARGET_NOT_OBSERVED");
	}

	private static AgentSavedData savedData(AgentManager manager) {
		try {
			Field field = AgentManager.class.getDeclaredField("savedData");
			field.setAccessible(true);
			return (AgentSavedData) field.get(manager);
		} catch (ReflectiveOperationException exception) {
			throw new AssertionError("could not read manager SavedData", exception);
		}
	}

	private static ProgramActionLedger programActions(MultiplexedServerBridge bridge) {
		try {
			Field field = MultiplexedServerBridge.class.getDeclaredField("programActions");
			field.setAccessible(true);
			return (ProgramActionLedger) field.get(bridge);
		} catch (ReflectiveOperationException exception) {
			throw new AssertionError("could not read bridge program action ledger", exception);
		}
	}

	private static Object session(MultiplexedServerBridge bridge) {
		try {
			Field field = MultiplexedServerBridge.class.getDeclaredField("session");
			field.setAccessible(true);
			Object current = field.get(bridge);
			if (current == null) throw new AssertionError("bridge has no active session");
			return current;
		} catch (ReflectiveOperationException exception) {
			throw new AssertionError("could not read bridge session", exception);
		}
	}

	private static GoalSpec testGoal(String request) {
		return GoalSpec.create(request, new GoalPredicate.OperatorConfirmed(), 0L);
	}

	@SuppressWarnings("unchecked")
	private static AgentSavedData roundTripSavedData(AgentSavedData data) {
		try {
			Field field = AgentSavedData.class.getDeclaredField("CODEC");
			field.setAccessible(true);
			Codec<AgentSavedData> codec = (Codec<AgentSavedData>) field.get(null);
			Tag encoded = codec.encodeStart(NbtOps.INSTANCE, data).getOrThrow();
			return codec.parse(NbtOps.INSTANCE, encoded).getOrThrow();
		} catch (ReflectiveOperationException exception) {
			throw new AssertionError("could not round-trip Minecraft SavedData", exception);
		}
	}

	private static JsonObject entity(String uuid) {
		JsonObject entity = new JsonObject();
		entity.addProperty("uuid", uuid);
		return entity;
	}

	private static void assertThrowsCode(Runnable action, String code) {
		assertThrowsDomain(action, code);
	}

	private static dev.agaminggod.mineagen.agent.AgentDomainException assertThrowsDomain(
			Runnable action,
			String code) {
		try {
			action.run();
		} catch (dev.agaminggod.mineagen.agent.AgentDomainException exception) {
			assertEquals(code, exception.code(), "target observation rejection code");
			return exception;
		}
		throw new AssertionError("expected " + code);
	}

	private static void assertThrowsBridgeCode(Runnable action, String code, String label) {
		try {
			action.run();
		} catch (BridgeProtocolException exception) {
			assertEquals(code, exception.code(), label);
			return;
		}
		throw new AssertionError(label + " did not throw " + code);
	}

	private static void assertThrows(Class<? extends Throwable> type, Runnable action, String label) {
		try {
			action.run();
		} catch (Throwable throwable) {
			if (type.isInstance(throwable)) return;
			throw new AssertionError(label + " threw " + throwable.getClass().getSimpleName(), throwable);
		}
		throw new AssertionError(label + " did not throw " + type.getSimpleName());
	}

	private static void assertDoesNotThrow(Runnable action, String label) {
		try {
			action.run();
		} catch (Throwable throwable) {
			throw new AssertionError(label + ": " + throwable.getClass().getSimpleName(), throwable);
		}
	}
}
