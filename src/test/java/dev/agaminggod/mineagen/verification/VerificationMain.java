package dev.agaminggod.mineagen.verification;

import static dev.agaminggod.mineagen.verification.Verify.assertEquals;
import static dev.agaminggod.mineagen.verification.Verify.assertTrue;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.agaminggod.mineagen.agent.AgentRegistryVerification;
import dev.agaminggod.mineagen.agent.GoalSpecVerification;
import dev.agaminggod.mineagen.agent.AgentIdentityVerification;
import dev.agaminggod.mineagen.server.AgentActivityPresentationVerification;
import dev.agaminggod.mineagen.server.AgentChatSanitizerVerification;
import dev.agaminggod.mineagen.server.AgentDeathCaptureVerification;
import dev.agaminggod.mineagen.server.AgentControlSyncVerification;
import dev.agaminggod.mineagen.server.ChunkedSavedPayloadVerification;
import dev.agaminggod.mineagen.server.OfflineAgentProfileLookupVerification;
import dev.agaminggod.mineagen.server.VoiceConsentCommandVerification;
import dev.agaminggod.mineagen.client.gui.AgentControlLayoutVerification;
import dev.agaminggod.mineagen.client.gui.AgentNowCardLayoutVerification;
import dev.agaminggod.mineagen.client.gui.AgentControlSubmissionVerification;
import dev.agaminggod.mineagen.client.gui.AgentRosterGridLayoutVerification;
import dev.agaminggod.mineagen.client.gui.AgentRosterGridVerification;
import dev.agaminggod.mineagen.client.gui.ConsoleThemeVerification;
import dev.agaminggod.mineagen.client.gui.LocalizationVerification;
import dev.agaminggod.mineagen.client.gui.ground.GroundSightVerification;
import dev.agaminggod.mineagen.client.control.AgentClientPresentationVerification;
import dev.agaminggod.mineagen.client.navigation.LocalPathfinderVerification;
import dev.agaminggod.mineagen.control.AgentControlVerification;
import dev.agaminggod.mineagen.control.AgentControlSelectionStateVerification;
import dev.agaminggod.mineagen.control.AgentRosterViewStateVerification;
import dev.agaminggod.mineagen.pov.PovContractsVerification;
import dev.agaminggod.mineagen.protocol.ActionType;
import dev.agaminggod.mineagen.protocol.ProtocolCodec;
import dev.agaminggod.mineagen.protocol.ProtocolConstants;
import dev.agaminggod.mineagen.protocol.ProtocolException;
import dev.agaminggod.mineagen.server.GoalControlVerification;
import dev.agaminggod.mineagen.server.GoalDraftAdvancementRevalidationVerification;
import dev.agaminggod.mineagen.server.QueuedGoalRevalidationVerification;
import dev.agaminggod.mineagen.server.AgentSavedDataGoalDraftVerification;
import dev.agaminggod.mineagen.server.goal.GoalCompilerVerification;
import dev.agaminggod.mineagen.server.goal.GoalInventoryCapacityVerification;
import dev.agaminggod.mineagen.server.conversation.AgentConversationRouterVerification;
import dev.agaminggod.mineagen.server.conversation.NativeAgentWhisperTargetsVerification;
import dev.agaminggod.mineagen.server.AgentModelArgumentVerification;
import dev.agaminggod.mineagen.server.CoordinatorRecoveryFaultMatrixVerification;
import dev.agaminggod.mineagen.server.BundledCoordinatorInstallerVerification;
import dev.agaminggod.mineagen.server.CoordinatorProcessOwnershipVerification;
import dev.agaminggod.mineagen.server.CoordinatorStartupSmokeVerification;
import dev.agaminggod.mineagen.server.CoordinatorLogRotationVerification;
import dev.agaminggod.mineagen.server.NodeRuntimeLocatorVerification;
import dev.agaminggod.mineagen.server.SystemOwnedFileVerification;
import dev.agaminggod.mineagen.server.CoordinatorLaunchPolicyVerification;
import dev.agaminggod.mineagen.server.CoordinatorExhaustedStatusSnapshotVerification;
import dev.agaminggod.mineagen.server.CoordinatorVoiceEndpointVerification;
import dev.agaminggod.mineagen.server.CoordinatorVoiceEndpointRefreshVerification;
import dev.agaminggod.mineagen.server.CoordinatorVoiceTimeoutLifecycleVerification;
import dev.agaminggod.mineagen.server.AgentServerRuntimeVoiceStartVerification;
import dev.agaminggod.mineagen.server.AgentSpawnPlacementVerification;
import dev.agaminggod.mineagen.server.OfflineAgentPlayersVerification;
import dev.agaminggod.mineagen.server.PendingSpawnCancellationLedgerVerification;
import dev.agaminggod.mineagen.server.bridge.BridgeEnvelopeCodecVerification;
import dev.agaminggod.mineagen.server.bridge.BoundedServerTaskQueueVerification;
import dev.agaminggod.mineagen.server.bridge.ProgramActionLedgerVerification;
import dev.agaminggod.mineagen.server.bridge.TerminalResultLedgerVerification;
import dev.agaminggod.mineagen.server.bridge.CoordinatorStatusVerification;
import dev.agaminggod.mineagen.server.bridge.MultiplexedServerBridgeVerification;
import dev.agaminggod.mineagen.server.bridge.AgentVerboseVerification;
import dev.agaminggod.mineagen.server.bridge.SingleBrainBoundaryVerification;
import dev.agaminggod.mineagen.server.AgentRecoverySpawnPolicyVerification;
import dev.agaminggod.mineagen.server.AgentRespawnSpawnPolicyVerification;
import dev.agaminggod.mineagen.server.perception.BlockObservationLazyVisibilityVerification;
import dev.agaminggod.mineagen.server.perception.BlockObservationOrderingVerification;
import dev.agaminggod.mineagen.server.perception.InventoryObservationSlotsVerification;
import dev.agaminggod.mineagen.server.perception.ObservationBudgetVerification;
import dev.agaminggod.mineagen.server.perception.ServerObservationRayTargetVerification;
import dev.agaminggod.mineagen.server.perception.ServerObservationTagCacheVerification;
import dev.agaminggod.mineagen.server.perception.ServerObservationInventorySnapshotVerification;
import dev.agaminggod.mineagen.server.perception.ServerObservationWireBudgetVerification;
import dev.agaminggod.mineagen.server.runtime.ActionProgressEmissionPolicyVerification;
import dev.agaminggod.mineagen.server.runtime.AdvancedInteractionRollbackVerification;
import dev.agaminggod.mineagen.server.runtime.BlockPlacementPostconditionVerification;
import dev.agaminggod.mineagen.server.runtime.BlockPlacementAttemptPolicyVerification;
import dev.agaminggod.mineagen.server.runtime.BreakSpeedAdvisorVerification;
import dev.agaminggod.mineagen.server.runtime.HotbarSwapTargetVerification;
import dev.agaminggod.mineagen.server.runtime.BreakOutcomeEvidenceVerification;
import dev.agaminggod.mineagen.server.runtime.DesiredBlockStateVerification;
import dev.agaminggod.mineagen.server.runtime.PerceptionGateVerification;
import dev.agaminggod.mineagen.server.runtime.ResourceLeaseManagerVerification;
import dev.agaminggod.mineagen.server.runtime.RecipeActionVerification;
import dev.agaminggod.mineagen.server.runtime.ServerActionExecutorVerification;
import dev.agaminggod.mineagen.server.goal.GoalVerificationRuntimeVerification;
import dev.agaminggod.mineagen.server.runtime.ActionSuccessLedgerVerification;
import dev.agaminggod.mineagen.server.runtime.input.InputStateVerification;
import dev.agaminggod.mineagen.server.runtime.input.UseTickPhaseVerification;
import dev.agaminggod.mineagen.server.perception.AttentionHazardVerification;
import dev.agaminggod.mineagen.server.runtime.menu.MenuCapabilityRegistryVerification;
import dev.agaminggod.mineagen.server.voice.VoiceSubsystemVerification;
import dev.agaminggod.mineagen.server.voice.VoiceDirectorVerification;
import dev.agaminggod.mineagen.server.runtime.transaction.EquipmentAndUseVerification;
import dev.agaminggod.mineagen.server.runtime.transaction.TransactionPostconditionVerification;
import dev.agaminggod.mineagen.server.runtime.transaction.TransactionProtocolVerification;
import dev.agaminggod.mineagen.server.runtime.controller.ServerPathPlannerVerification;
import dev.agaminggod.mineagen.server.runtime.controller.MinecraftNavigationWorldVerification;
import dev.agaminggod.mineagen.server.runtime.controller.NavigationProgressVerification;
import dev.agaminggod.mineagen.server.runtime.controller.ItemPickupProgressVerification;
import dev.agaminggod.mineagen.control.LiveTaskViewVerification;
import dev.agaminggod.mineagen.server.PendingDragonKillVerification;
import dev.agaminggod.mineagen.server.WorldMemoryVerification;
import dev.agaminggod.mineagen.server.audit.InterventionAuditVerification;
import dev.agaminggod.mineagen.server.bridge.ObservationWirePipelineVerification;
import dev.agaminggod.mineagen.server.bridge.RespawnContractTruthVerification;
import dev.agaminggod.mineagen.server.conversation.ModelTaskAdoptionVerification;
import dev.agaminggod.mineagen.server.conversation.WakeLimitVerification;
import dev.agaminggod.mineagen.server.perception.FurnaceMemoryVerification;
import dev.agaminggod.mineagen.server.perception.HearingPerceptionVerification;
import dev.agaminggod.mineagen.server.perception.PlayerHudInspectionVerification;
import dev.agaminggod.mineagen.server.perception.PoolMemoryVerification;
import dev.agaminggod.mineagen.server.perception.PortalFrameSightVerification;
import dev.agaminggod.mineagen.server.perception.ProjectilePerceptionVerification;
import dev.agaminggod.mineagen.server.perception.SightBlockersVerification;
import dev.agaminggod.mineagen.server.perception.ThreatAttentionVerification;
import dev.agaminggod.mineagen.server.perception.WaterAirFactsVerification;
import dev.agaminggod.mineagen.server.runtime.ToolContractTruthVerification;
import dev.agaminggod.mineagen.server.runtime.controller.BrinkGuardVerification;
import dev.agaminggod.mineagen.server.runtime.controller.BuildPlanVerification;
import dev.agaminggod.mineagen.server.runtime.controller.CombatPlanningVerification;
import dev.agaminggod.mineagen.server.runtime.controller.CombatResultContractVerification;
import dev.agaminggod.mineagen.server.runtime.controller.DigContinuationVerification;
import dev.agaminggod.mineagen.server.runtime.controller.DigPlanVerification;
import dev.agaminggod.mineagen.server.runtime.controller.DigPastWaterVerification;
import dev.agaminggod.mineagen.server.runtime.controller.DragonPerchSafetyVerification;
import dev.agaminggod.mineagen.server.runtime.controller.EscapeVerification;
import dev.agaminggod.mineagen.server.runtime.controller.FightWeaponBreakVerification;
import dev.agaminggod.mineagen.server.runtime.controller.LavaSpreadVerification;
import dev.agaminggod.mineagen.server.runtime.controller.RestSpotVerification;
import dev.agaminggod.mineagen.server.runtime.controller.ShelterPlanVerification;
import dev.agaminggod.mineagen.server.runtime.controller.TravelVerification;
import dev.agaminggod.mineagen.server.runtime.controller.VeinPickupLavaGapVerification;
import dev.agaminggod.mineagen.server.runtime.input.VanillaMoveInputVerification;
import dev.agaminggod.mineagen.server.runtime.reflex.ArrowDodgeVerification;
import dev.agaminggod.mineagen.server.runtime.reflex.CoverFootingVerification;
import dev.agaminggod.mineagen.server.runtime.reflex.CreeperGuardVerification;
import dev.agaminggod.mineagen.server.runtime.reflex.DefaultEatRearmingVerification;
import dev.agaminggod.mineagen.server.runtime.reflex.DrawnBowShieldVerification;
import dev.agaminggod.mineagen.server.runtime.reflex.EndBreathFloorVerification;
import dev.agaminggod.mineagen.server.runtime.reflex.OwedDropsVerification;
import dev.agaminggod.mineagen.server.runtime.reflex.ReflexBodyVerification;
import dev.agaminggod.mineagen.server.runtime.reflex.RetreatEmergencyPriorityVerification;
import dev.agaminggod.mineagen.world.WorldMutationRevisionsVerification;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Callable;

public final class VerificationMain {
	private static final String DESIRED_OAK_STAIRS_STATE =
			"minecraft:oak_stairs[facing=north,half=bottom,shape=straight,waterlogged=false]";
	// Bootstrap and some fixtures redirect System.out while other suites run in parallel.
	private static final PrintStream RESULTS = System.out;
	private static int passedAssertions;

	// The checks run in two JVMs side by side. The one Gradle starts runs the first half and starts the other, which
	// finds here the file it writes its assertion count to.
	private static final String SECOND_HALF = System.getProperty("mineagen.verify.secondHalf");

	private static java.util.function.Supplier<String> slowChecks = () -> "";

	private VerificationMain() {
	}

	public static void main(String[] args) throws Exception {
		Throwable failure = null;
		watchSlowChecks(Thread.currentThread());
		try (SecondHalf other = SECOND_HALF == null ? new SecondHalf() : null) {
			verifyAll();
			if (other == null) {
				Files.writeString(Path.of(SECOND_HALF), Integer.toString(passedAssertions));
			} else {
				passedAssertions += other.await();
				RESULTS.println("PASS: " + passedAssertions + " protocol and core assertions");
			}
		} catch (Throwable verificationFailure) {
			failure = verificationFailure;
			throw verificationFailure;
		} finally {
			// Minecraft's IO pool keeps an idle non-daemon worker alive for 60 s; shut its executors down as a real server does,
			// or this JVM stays open a minute after the last check.
			try {
				net.minecraft.util.Util.shutdownExecutors();
			} catch (Throwable shutdownFailure) {
				// A shutdown problem never hides the verification result: it rides along on the real failure.
				if (failure != null) failure.addSuppressed(shutdownFailure);
				else throw shutdownFailure;
			}
		}
	}

	/** The other JVM: this one's options and classpath, and the same output. Closing it stops it if it still runs. */
	private static final class SecondHalf implements AutoCloseable {
		private final Path folder = Files.createTempDirectory("mineagen-verify-half-");
		private final Path count = folder.resolve("count");
		private final Process process;

		SecondHalf() throws IOException {
			java.util.List<String> options = new java.util.ArrayList<>();
			for (String option : java.lang.management.ManagementFactory.getRuntimeMXBean().getInputArguments()) {
				if (!option.startsWith("-Djava.class.path=") && !option.startsWith("-agentlib:")) options.add(option);
			}
			options.add("-Dmineagen.verify.secondHalf=" + count);
			options.add("-cp");
			options.add(System.getProperty("java.class.path"));
			options.add(VerificationMain.class.getName());
			// In a file, because Windows limits the length of a command line. A backslash escapes there.
			Path arguments = Files.write(folder.resolve("arguments"), options.stream()
					.map(option -> '"' + option.replace("\\", "\\\\").replace("\"", "\\\"") + '"').toList());
			process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "@" + arguments)
					.inheritIO().start();
		}

		int await() throws Exception {
			int exit = process.waitFor();
			if (exit != 0) throw new AssertionError("The second half of the checks failed with exit code " + exit + "; its error is above.");
			int passed = Integer.parseInt(Files.readString(count));
			if (passed <= 0) throw new AssertionError("The second half of the checks returned " + passed + " assertions");
			return passed;
		}

		@Override
		public void close() throws Exception {
			if (process.isAlive()) {
				process.descendants().forEach(ProcessHandle::destroyForcibly);
				process.destroyForcibly().waitFor();
			}
			for (String file : new String[] {"count", "arguments", ""}) Files.deleteIfExists(folder.resolve(file));
		}
	}

	/** Names the checks that hold the main thread longest, so a slow one shows up in the output. */
	private static void watchSlowChecks(Thread main) {
		java.util.Map<String, Integer> samples = new java.util.concurrent.ConcurrentHashMap<>();
		Thread watcher = new Thread(() -> {
			try {
				while (main.isAlive()) {
					Thread.sleep(50L);
					StackTraceElement[] stack = main.getStackTrace();
					int check = stack.length - 1;
					while (check >= 0 && stack[check].getClassName().startsWith(VerificationMain.class.getName())) check--;
					if (check >= 0) samples.merge(stack[check].getClassName().replaceFirst(".*\\.", ""), 50, Integer::sum);
				}
			} catch (InterruptedException stopped) {
				Thread.currentThread().interrupt();
			}
		}, "mineagen-verify-watch");
		watcher.setDaemon(true);
		watcher.start();
		slowChecks = () -> samples.entrySet().stream().sorted(java.util.Map.Entry.<String, Integer>comparingByValue().reversed())
				.limit(12).map(entry -> entry.getKey() + " " + entry.getValue()).collect(java.util.stream.Collectors.joining(", "));
	}

	private static int runSuite(Class<?> suite, Callable<Integer> verify) throws Exception {
		int count = verify.call();
		if (count <= 0) throw new AssertionError(suite.getSimpleName() + " returned " + count + " assertions");
		RESULTS.println("PASS: Java suite " + suite.getSimpleName() + " " + count);
		return count;
	}

	private static void verifyAll() throws Exception {
		configureExplicitNodeForVerification();
		int workerCount = Math.max(4, Math.min(8, Runtime.getRuntime().availableProcessors()));
		java.util.concurrent.ExecutorService parallelChecks = java.util.concurrent.Executors.newFixedThreadPool(workerCount, runnable -> {
			Thread thread = new Thread(runnable, "mineagen-verify-worker");
			thread.setDaemon(true);
			return thread;
		});
		java.util.List<java.util.concurrent.Future<Integer>> pendingChecks = new java.util.ArrayList<>();
		try {
			if (SECOND_HALF == null) {
			// Isolated child-JVM / javac checks need neither this JVM's Bootstrap nor its registries,
			// so overlap them with Bootstrap right from the start.
			pendingChecks.add(parallelChecks.submit(AgentServerRuntimeVoiceStartVerification::verify));
			pendingChecks.add(parallelChecks.submit(() -> runSuite(dev.agaminggod.mineagen.server.runtime.reflex.LeaveFireDouseRecoveryVerification.class, dev.agaminggod.mineagen.server.runtime.reflex.LeaveFireDouseRecoveryVerification::verify)));
			// Only reads the compiled classes.
			pendingChecks.add(parallelChecks.submit(() -> runSuite(GameThreadWaitVerification.class, GameThreadWaitVerification::run)));
			}
			// Bootstrap registries once on the main thread before post-Bootstrap parallel verification tasks start.
			net.minecraft.SharedConstants.tryDetectVersion();
			net.minecraft.server.Bootstrap.bootStrap();
			// The mod bundles no model catalog; verifications run against a discovered-looking one.
			dev.agaminggod.mineagen.control.TestCatalog.install();
			if (SECOND_HALF != null) {
			// Without a world, Minecraft gives items no stack size. The goal checks in the first half leave these four
			// with one, and checks in this half make stacks of them.
			for (var item : new net.minecraft.world.item.Item[] {net.minecraft.world.item.Items.APPLE, net.minecraft.world.item.Items.DIRT,
					net.minecraft.world.item.Items.STICK, net.minecraft.world.item.Items.DIAMOND_PICKAXE}) {
				item.builtInRegistryHolder().bindComponents(net.minecraft.core.component.DataComponentMap.builder()
						.set(net.minecraft.core.component.DataComponents.MAX_STACK_SIZE, item == net.minecraft.world.item.Items.DIAMOND_PICKAXE ? 1 : 64).build());
			}
			pendingChecks.add(parallelChecks.submit(() -> runSuite(SightBlockersVerification.class, SightBlockersVerification::verify)));
			pendingChecks.add(parallelChecks.submit(LocalPathfinderVerification::verify));
			pendingChecks.add(parallelChecks.submit(() -> runSuite(InterventionAuditVerification.class, InterventionAuditVerification::verify)));
			pendingChecks.add(parallelChecks.submit(dev.agaminggod.mineagen.server.runtime.controller.NavigationMotionVerification::verify));
			pendingChecks.add(parallelChecks.submit(() -> runSuite(ProgramActionLedgerVerification.class, ProgramActionLedgerVerification::verify)));
			// Both are slow on their own and share nothing with the checks below: the first waits out the real handshake limit.
			pendingChecks.add(parallelChecks.submit(MultiplexedServerBridgeVerification::verifyHandshakeDeadline));
			pendingChecks.add(parallelChecks.submit(dev.agaminggod.mineagen.server.runtime.ExplicitFrameResumeVerification::verify));
			String strategyJar = System.getProperty("mineagen.verify.strategyKnowledgeJar");
			String strategyGuide = System.getProperty("mineagen.verify.strategyKnowledgeGuide");
			if (strategyJar != null && strategyGuide != null) {
				pendingChecks.add(parallelChecks.submit(() -> {
					StrategyKnowledgeVerification.main(new String[] { strategyJar, strategyGuide });
					return 1;
				}));
			}
			}

			if (SECOND_HALF == null) {
			// Run BundledCoordinatorInstallerVerification first so CoordinatorProcessOwnershipVerification
			// (which installs a static cleanup probe) starts in the parallel pool right at the beginning.
			passedAssertions += BundledCoordinatorInstallerVerification.verify();
			pendingChecks.add(parallelChecks.submit(CoordinatorProcessOwnershipVerification::verify));

		passedAssertions += AgentChatSanitizerVerification.verify();
		verifyProtocolConstants();
		verifyActionWireNames();
		verifyValidActionUnion();
		verifyBriefExamples();
		verifyBoundedValidation();
		verifyStrictArguments();
		verifyDesiredStateProtocol();
		verifyBuildSequenceProtocol();
		verifyArgumentsAreCopied();
		passedAssertions += dev.agaminggod.mineagen.server.runtime.reflex.ReflexVerification.verify();
		passedAssertions += runSuite(ReflexBodyVerification.class, ReflexBodyVerification::verify);
		passedAssertions += runSuite(dev.agaminggod.mineagen.server.runtime.reflex.ReflexShieldVerification.class, dev.agaminggod.mineagen.server.runtime.reflex.ReflexShieldVerification::verify);
		passedAssertions += dev.agaminggod.mineagen.server.runtime.reflex.ShelterHoldVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.watch.WatchVerification.verify();
		passedAssertions += runSuite(WorldMemoryVerification.class, WorldMemoryVerification::verify);
		passedAssertions += dev.agaminggod.mineagen.server.watch.KillRowVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.runtime.controller.NetherCostsVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.runtime.controller.EdgeDropCostVerification.verify();
		passedAssertions += runSuite(TravelVerification.class, TravelVerification::verify);
		passedAssertions += dev.agaminggod.mineagen.server.perception.WalkedRouteVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.runtime.controller.RetraceArrivalVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.runtime.controller.LavaFlowMovementVerification.verify();
		passedAssertions += runSuite(LavaSpreadVerification.class, LavaSpreadVerification::verify);
		passedAssertions += runSuite(dev.agaminggod.mineagen.server.perception.LavaFlowVerification.class, dev.agaminggod.mineagen.server.perception.LavaFlowVerification::verify);
		passedAssertions += runSuite(dev.agaminggod.mineagen.server.runtime.controller.EdgesAndEyesVerification.class, dev.agaminggod.mineagen.server.runtime.controller.EdgesAndEyesVerification::verify);
		passedAssertions += runSuite(dev.agaminggod.mineagen.server.runtime.controller.ThreatRowsVerification.class, dev.agaminggod.mineagen.server.runtime.controller.ThreatRowsVerification::verify);
		passedAssertions += runSuite(dev.agaminggod.mineagen.server.runtime.controller.SafeStepSearchVerification.class, dev.agaminggod.mineagen.server.runtime.controller.SafeStepSearchVerification::verify);
		passedAssertions += runSuite(dev.agaminggod.mineagen.server.runtime.controller.CorneredStandVerification.class, dev.agaminggod.mineagen.server.runtime.controller.CorneredStandVerification::verify);
		passedAssertions += dev.agaminggod.mineagen.server.runtime.controller.LavaStepVerification.verify();
		passedAssertions += runSuite(VeinPickupLavaGapVerification.class, VeinPickupLavaGapVerification::verify);
		passedAssertions += runSuite(GoalControlVerification.class, GoalControlVerification::verify);
		passedAssertions += GoalDraftAdvancementRevalidationVerification.verify();
		passedAssertions += runSuite(QueuedGoalRevalidationVerification.class, QueuedGoalRevalidationVerification::verify);
		passedAssertions += AgentSavedDataGoalDraftVerification.verify();
		passedAssertions += runSuite(dev.agaminggod.mineagen.server.OwnersWorldFilesVerification.class, dev.agaminggod.mineagen.server.OwnersWorldFilesVerification::verify);
		passedAssertions += runSuite(PendingDragonKillVerification.class, PendingDragonKillVerification::verify);
		passedAssertions += runSuite(GoalCompilerVerification.class, GoalCompilerVerification::verify);
		dev.agaminggod.mineagen.server.voice.VoiceProfileVerification.main(new String[0]);
		passedAssertions += runSuite(GoalInventoryCapacityVerification.class, GoalInventoryCapacityVerification::verify);
		passedAssertions += runSuite(AgentConversationRouterVerification.class, AgentConversationRouterVerification::verify);
		passedAssertions += runSuite(ModelTaskAdoptionVerification.class, ModelTaskAdoptionVerification::verify);
		passedAssertions += runSuite(WakeLimitVerification.class, WakeLimitVerification::verify);
		passedAssertions += dev.agaminggod.mineagen.server.bridge.ModelTaskRequestHandlerVerification.verify();
		passedAssertions += runSuite(NativeAgentWhisperTargetsVerification.class, NativeAgentWhisperTargetsVerification::verify);
		passedAssertions += AgentModelArgumentVerification.verify();
		passedAssertions += runSuite(CoordinatorRecoveryFaultMatrixVerification.class, CoordinatorRecoveryFaultMatrixVerification::verify);
		passedAssertions += CoordinatorLogRotationVerification.verify();
		passedAssertions += NodeRuntimeLocatorVerification.verify();
		passedAssertions += SystemOwnedFileVerification.verify();
		passedAssertions += CoordinatorLaunchPolicyVerification.verify();
		passedAssertions += CoordinatorExhaustedStatusSnapshotVerification.verify();
		passedAssertions += runSuite(RetreatEmergencyPriorityVerification.class, RetreatEmergencyPriorityVerification::verify);
		passedAssertions += runSuite(DefaultEatRearmingVerification.class, DefaultEatRearmingVerification::verify);
		passedAssertions += dev.agaminggod.mineagen.server.runtime.reflex.StrikeRearmVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.runtime.reflex.DefaultRearmVerification.verify();
		passedAssertions += runSuite(dev.agaminggod.mineagen.server.runtime.reflex.ModelOwnedDefaultRulesVerification.class, dev.agaminggod.mineagen.server.runtime.reflex.ModelOwnedDefaultRulesVerification::verify);
		passedAssertions += dev.agaminggod.mineagen.server.runtime.reflex.ReflexOutageVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.runtime.reflex.DriverRuleVerification.verify();
		passedAssertions += runSuite(EndBreathFloorVerification.class, EndBreathFloorVerification::verify);
		passedAssertions += dev.agaminggod.mineagen.server.runtime.reflex.LavaCutStepHoldVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.runtime.reflex.CoverRuleVerification.verify();
		passedAssertions += runSuite(DrawnBowShieldVerification.class, DrawnBowShieldVerification::verify);
		passedAssertions += runSuite(ArrowDodgeVerification.class, ArrowDodgeVerification::verify);
		passedAssertions += dev.agaminggod.mineagen.server.WindowsCoordinatorJobDrainVerification.verify();
		passedAssertions += runSuite(CoordinatorStartupSmokeVerification.class, CoordinatorStartupSmokeVerification::verify);
		passedAssertions += dev.agaminggod.mineagen.server.ProviderApiKeyVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.BoatAccountVerification.verify();
		passedAssertions += CoordinatorVoiceTimeoutLifecycleVerification.verify();
		passedAssertions += runSuite(CoordinatorVoiceEndpointVerification.class, CoordinatorVoiceEndpointVerification::verify);
		passedAssertions += CoordinatorVoiceEndpointRefreshVerification.verify();
		passedAssertions += AgentActivityPresentationVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.FailureChatThrottleVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.AgentFeedVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.AgentChatSplitVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.AgentVoiceVerification.verify();
		passedAssertions += runSuite(AgentDeathCaptureVerification.class, AgentDeathCaptureVerification::verify);
		passedAssertions += runSuite(AgentControlSyncVerification.class, AgentControlSyncVerification::verify);
		passedAssertions += VoiceConsentCommandVerification.verify();
		passedAssertions += runSuite(AgentSpawnPlacementVerification.class, AgentSpawnPlacementVerification::verify);
		passedAssertions += ChunkedSavedPayloadVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.RemovedWorldDataVerification.verify();
		passedAssertions += OfflineAgentProfileLookupVerification.verify();
		passedAssertions += OfflineAgentPlayersVerification.verify();
		passedAssertions += PendingSpawnCancellationLedgerVerification.verify();
		passedAssertions += runSuite(AgentRegistryVerification.class, AgentRegistryVerification::verify);
		passedAssertions += runSuite(dev.agaminggod.mineagen.agent.AgentLifecycleVerification.class, dev.agaminggod.mineagen.agent.AgentLifecycleVerification::verify);
		passedAssertions += dev.agaminggod.mineagen.agent.AgentGoalVerification.verify();
		passedAssertions += runSuite(GoalSpecVerification.class, GoalSpecVerification::verify);
		passedAssertions += AgentIdentityVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.agent.AgentVisualIdentityVerification.verify();
		passedAssertions += AgentControlVerification.verify();
		passedAssertions += runSuite(LiveTaskViewVerification.class, LiveTaskViewVerification::verify);
		passedAssertions += runSuite(dev.agaminggod.mineagen.server.LiveTaskViewRepeatVerification.class, dev.agaminggod.mineagen.server.LiveTaskViewRepeatVerification::verify);
		passedAssertions += dev.agaminggod.mineagen.control.PlanItemIconsVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.control.LiveTaskUsageVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.client.control.UsageCardsRenderVerification.verify();
		passedAssertions += AgentClientPresentationVerification.verify();
		passedAssertions += AgentControlSelectionStateVerification.verify();
		passedAssertions += AgentRosterViewStateVerification.verify();
		passedAssertions += runSuite(AgentControlLayoutVerification.class, AgentControlLayoutVerification::verify);
		} else {
		passedAssertions += runSuite(GroundSightVerification.class, GroundSightVerification::verify);
		passedAssertions += AgentNowCardLayoutVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.control.AgentNowCardVerification.verify();
		passedAssertions += AgentControlSubmissionVerification.verify();
		passedAssertions += runSuite(BlockObservationOrderingVerification.class, BlockObservationOrderingVerification::verify);
		passedAssertions += runSuite(PortalFrameSightVerification.class, PortalFrameSightVerification::verify);
		passedAssertions += BlockObservationLazyVisibilityVerification.verify();
		passedAssertions += runSuite(InventoryObservationSlotsVerification.class, InventoryObservationSlotsVerification::verify);
		passedAssertions += runSuite(dev.agaminggod.mineagen.server.perception.PlayerKnowledgeInspectionVerification.class, dev.agaminggod.mineagen.server.perception.PlayerKnowledgeInspectionVerification::verify);
		passedAssertions += runSuite(dev.agaminggod.mineagen.server.perception.InspectionContractTruthVerification.class, dev.agaminggod.mineagen.server.perception.InspectionContractTruthVerification::verify);
		passedAssertions += runSuite(RespawnContractTruthVerification.class, RespawnContractTruthVerification::verify);
		passedAssertions += ServerObservationTagCacheVerification.verify();
		passedAssertions += runSuite(ServerObservationInventorySnapshotVerification.class, ServerObservationInventorySnapshotVerification::verify);
		passedAssertions += runSuite(ObservationBudgetVerification.class, ObservationBudgetVerification::verify);
		passedAssertions += runSuite(FurnaceMemoryVerification.class, FurnaceMemoryVerification::verify);
		passedAssertions += runSuite(WorldMutationRevisionsVerification.class, WorldMutationRevisionsVerification::verify);
		passedAssertions += dev.agaminggod.mineagen.world.LandmarkMutationLocalityVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.perception.TerminalObservationCacheVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.perception.SkyOpenVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.perception.FoodObservationVerification.verify();
		passedAssertions += runSuite(dev.agaminggod.mineagen.server.perception.BurnEstimateContractVerification.class, dev.agaminggod.mineagen.server.perception.BurnEstimateContractVerification::verify);
		passedAssertions += ServerObservationRayTargetVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.perception.UnfinishedGroundVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.world.LevelReadsVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.world.LoadedKindsVerification.verify();
		passedAssertions += ServerObservationWireBudgetVerification.verify();
		passedAssertions += runSuite(ObservationWirePipelineVerification.class, ObservationWirePipelineVerification::verify);
		passedAssertions += dev.agaminggod.mineagen.server.perception.ObservationBlockTagsVerification.verify();
		passedAssertions += runSuite(dev.agaminggod.mineagen.server.goal.PlanProgressFactsVerification.class, dev.agaminggod.mineagen.server.goal.PlanProgressFactsVerification::verify);
		passedAssertions += ActionProgressEmissionPolicyVerification.verify();
		passedAssertions += runSuite(AdvancedInteractionRollbackVerification.class, AdvancedInteractionRollbackVerification::verify);
		passedAssertions += runSuite(BlockPlacementPostconditionVerification.class, BlockPlacementPostconditionVerification::verify);
		passedAssertions += runSuite(BlockPlacementAttemptPolicyVerification.class, BlockPlacementAttemptPolicyVerification::verify);
		passedAssertions += dev.agaminggod.mineagen.server.perception.PlacementPerceptionAgreementVerification.verify();
		passedAssertions += BreakSpeedAdvisorVerification.verify();
		passedAssertions += HotbarSwapTargetVerification.verify();
		passedAssertions += BreakOutcomeEvidenceVerification.verify();
		passedAssertions += runSuite(dev.agaminggod.mineagen.server.perception.ObservedDropsVerification.class, dev.agaminggod.mineagen.server.perception.ObservedDropsVerification::verify);
		passedAssertions += dev.agaminggod.mineagen.server.runtime.controller.KillDropRoomVerification.verify();
		passedAssertions += runSuite(OwedDropsVerification.class, OwedDropsVerification::verify);
		passedAssertions += runSuite(dev.agaminggod.mineagen.server.runtime.reflex.SwimUnderLedgeVerification.class, dev.agaminggod.mineagen.server.runtime.reflex.SwimUnderLedgeVerification::verify);
		passedAssertions += dev.agaminggod.mineagen.server.perception.LastBreathVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.runtime.OreHarvestFactsVerification.verify();
		passedAssertions += DesiredBlockStateVerification.verify();
		passedAssertions += ResourceLeaseManagerVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.runtime.GameClockVerification.verify();
		passedAssertions += runSuite(RecipeActionVerification.class, RecipeActionVerification::verify);
		passedAssertions += TransactionProtocolVerification.verify();
		passedAssertions += TransactionPostconditionVerification.verify();
		passedAssertions += EquipmentAndUseVerification.verify();
		passedAssertions += runSuite(ServerActionExecutorVerification.class, ServerActionExecutorVerification::verify);
		passedAssertions += dev.agaminggod.mineagen.server.runtime.BlockerVisibilityVerification.verify();
		passedAssertions += runSuite(ToolContractTruthVerification.class, ToolContractTruthVerification::verify);
		passedAssertions += runSuite(dev.agaminggod.mineagen.server.runtime.TargetSightlineVerification.class, dev.agaminggod.mineagen.server.runtime.TargetSightlineVerification::verify);
		passedAssertions += runSuite(dev.agaminggod.mineagen.server.runtime.BucketUseVerification.class, dev.agaminggod.mineagen.server.runtime.BucketUseVerification::verify);
		passedAssertions += runSuite(CombatResultContractVerification.class, CombatResultContractVerification::verify);
		passedAssertions += dev.agaminggod.mineagen.server.voice.VoiceAsyncChatContractVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.runtime.controller.RangedTargetContractVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.runtime.controller.BowBallisticsVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.runtime.controller.EndermanGazeVerification.verify();
		passedAssertions += runSuite(GoalVerificationRuntimeVerification.class, GoalVerificationRuntimeVerification::verify);
		passedAssertions += dev.agaminggod.mineagen.server.perception.ObservationPageVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.perception.PlayerObservationEventsVerification.verify();
		passedAssertions += runSuite(PlayerHudInspectionVerification.class, PlayerHudInspectionVerification::verify);
		passedAssertions += dev.agaminggod.mineagen.server.perception.PlayerHudExtrasVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.perception.PerceivedHarmVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.perception.CloudDangerVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.runtime.controller.ThrowPreviewVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.runtime.input.SneakSettlingVerification.verify();
		passedAssertions += runSuite(BrinkGuardVerification.class, BrinkGuardVerification::verify);
		passedAssertions += runSuite(DragonPerchSafetyVerification.class, DragonPerchSafetyVerification::verify);
		passedAssertions += dev.agaminggod.mineagen.server.runtime.controller.EndermanHuntLeadsVerification.verify();
		passedAssertions += runSuite(dev.agaminggod.mineagen.server.runtime.controller.SkipUnreachableVerification.class, dev.agaminggod.mineagen.server.runtime.controller.SkipUnreachableVerification::verify);
		passedAssertions += runSuite(ShelterPlanVerification.class, ShelterPlanVerification::verify);
		passedAssertions += runSuite(RestSpotVerification.class, RestSpotVerification::verify);
		passedAssertions += dev.agaminggod.mineagen.server.runtime.controller.CarryOnRulesVerification.verify();
		passedAssertions += runSuite(PoolMemoryVerification.class, PoolMemoryVerification::verify);
		passedAssertions += dev.agaminggod.mineagen.server.runtime.controller.PoolRevisitVerification.verify();
		passedAssertions += runSuite(BuildPlanVerification.class, BuildPlanVerification::verify);
		passedAssertions += runSuite(DigPlanVerification.class, DigPlanVerification::verify);
		passedAssertions += runSuite(DigPastWaterVerification.class, DigPastWaterVerification::verify);
		passedAssertions += runSuite(dev.agaminggod.mineagen.server.runtime.controller.DigFootprintVerification.class, dev.agaminggod.mineagen.server.runtime.controller.DigFootprintVerification::verify);
		passedAssertions += dev.agaminggod.mineagen.server.runtime.controller.VerticalDescentHeadingVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.runtime.controller.MiningToolsVerification.verify();
		passedAssertions += runSuite(dev.agaminggod.mineagen.server.runtime.controller.VeinPlanVerification.class, dev.agaminggod.mineagen.server.runtime.controller.VeinPlanVerification::verify);
		passedAssertions += runSuite(dev.agaminggod.mineagen.server.runtime.controller.VeinSelectedToolInventoryVerification.class, dev.agaminggod.mineagen.server.runtime.controller.VeinSelectedToolInventoryVerification::verify);
		passedAssertions += runSuite(dev.agaminggod.mineagen.server.runtime.controller.TravelStopsVerification.class, dev.agaminggod.mineagen.server.runtime.controller.TravelStopsVerification::verify);
		passedAssertions += dev.agaminggod.mineagen.server.runtime.controller.TravelStallWatchVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.runtime.controller.WayOnSearchVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.runtime.controller.TravelOvertimeVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.runtime.controller.TravelStallTickVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.runtime.controller.HandPassageCallVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.runtime.controller.DigSlotVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.runtime.controller.LavaTipVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.runtime.controller.SwimOutVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.runtime.controller.DoorNavigationVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.runtime.controller.NavigationKnockbackVerification.verify();
		passedAssertions += runSuite(DigContinuationVerification.class, DigContinuationVerification::verify);
		passedAssertions += runSuite(HearingPerceptionVerification.class, HearingPerceptionVerification::verify);
		passedAssertions += dev.agaminggod.mineagen.server.perception.SightedFeaturesVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.perception.PlayerTeleportsVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.runtime.input.RidingJumpInputVerification.verify();
		passedAssertions += runSuite(VanillaMoveInputVerification.class, VanillaMoveInputVerification::verify);
		passedAssertions += runSuite(UseTickPhaseVerification.class, UseTickPhaseVerification::verify);
		passedAssertions += runSuite(ActionSuccessLedgerVerification.class, ActionSuccessLedgerVerification::verify);
		passedAssertions += runSuite(InputStateVerification.class, InputStateVerification::verify);
		passedAssertions += runSuite(AttentionHazardVerification.class, AttentionHazardVerification::verify);
		passedAssertions += runSuite(WaterAirFactsVerification.class, WaterAirFactsVerification::verify);
		passedAssertions += dev.agaminggod.mineagen.server.runtime.controller.NavigationBreathingVerification.verify();
		passedAssertions += runSuite(EscapeVerification.class, EscapeVerification::verify);
		passedAssertions += runSuite(ProjectilePerceptionVerification.class, ProjectilePerceptionVerification::verify);
		passedAssertions += runSuite(ThreatAttentionVerification.class, ThreatAttentionVerification::verify);
		passedAssertions += runSuite(CombatPlanningVerification.class, CombatPlanningVerification::verify);
		passedAssertions += runSuite(FightWeaponBreakVerification.class, FightWeaponBreakVerification::verify);
		passedAssertions += runSuite(CreeperGuardVerification.class, CreeperGuardVerification::verify);
		passedAssertions += runSuite(CoverFootingVerification.class, CoverFootingVerification::verify);
		passedAssertions += runSuite(dev.agaminggod.mineagen.server.runtime.controller.CombatBailoutVerification.class, dev.agaminggod.mineagen.server.runtime.controller.CombatBailoutVerification::verify);
		passedAssertions += runSuite(dev.agaminggod.mineagen.server.runtime.controller.HazardExitsVerification.class, dev.agaminggod.mineagen.server.runtime.controller.HazardExitsVerification::verify);
		passedAssertions += dev.agaminggod.mineagen.server.runtime.controller.SeenHazardAdoptionVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.perception.HazardSightVerification.verify();
		passedAssertions += runSuite(dev.agaminggod.mineagen.server.runtime.BreakSightlineVerification.class, dev.agaminggod.mineagen.server.runtime.BreakSightlineVerification::verify);
		passedAssertions += dev.agaminggod.mineagen.server.perception.BreakExposureEvidenceVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.perception.SeenTerrainVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.perception.DropAheadVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.perception.VoidEdgeVerification.verify();
		passedAssertions += runSuite(dev.agaminggod.mineagen.server.perception.DangerAheadVerification.class, dev.agaminggod.mineagen.server.perception.DangerAheadVerification::verify);
		passedAssertions += dev.agaminggod.mineagen.server.runtime.FallReportVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.runtime.controller.FightMovementVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.runtime.controller.BlazeApproachVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.runtime.controller.CountFightVerification.verify();
		passedAssertions += runSuite(dev.agaminggod.mineagen.server.runtime.controller.EndermanHuntTickVerification.class, dev.agaminggod.mineagen.server.runtime.controller.EndermanHuntTickVerification::verify);
		passedAssertions += runSuite(dev.agaminggod.mineagen.server.runtime.controller.BowShotVerification.class, dev.agaminggod.mineagen.server.runtime.controller.BowShotVerification::verify);
		passedAssertions += dev.agaminggod.mineagen.server.runtime.controller.HuntHopVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.runtime.controller.AreaClearedVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.runtime.controller.SpawnerHoldVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.runtime.controller.SpawnerHoldTickVerification.verify();
		passedAssertions += runSuite(dev.agaminggod.mineagen.server.runtime.controller.SpawnerBoxVerification.class, dev.agaminggod.mineagen.server.runtime.controller.SpawnerBoxVerification::verify);
		passedAssertions += runSuite(PerceptionGateVerification.class, PerceptionGateVerification::verify);
		passedAssertions += dev.agaminggod.mineagen.server.runtime.controller.FightMotionVerification.verify();
		passedAssertions += runSuite(dev.agaminggod.mineagen.server.runtime.controller.PushAndBreathVerification.class, dev.agaminggod.mineagen.server.runtime.controller.PushAndBreathVerification::verify);
		passedAssertions += dev.agaminggod.mineagen.server.perception.EntityHitboxSightVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.perception.CombatRiskVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.perception.VisibleAppearanceVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.perception.SpawnerAppearanceVerification.verify();
		passedAssertions += runSuite(MenuCapabilityRegistryVerification.class, MenuCapabilityRegistryVerification::verify);
		passedAssertions += runSuite(VoiceSubsystemVerification.class, VoiceSubsystemVerification::verify);
		passedAssertions += VoiceDirectorVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.VoiceCommandVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.CommandAnswersVerification.verify();
		passedAssertions += ServerPathPlannerVerification.verify();
		passedAssertions += runSuite(MinecraftNavigationWorldVerification.class, MinecraftNavigationWorldVerification::verify);
		passedAssertions += dev.agaminggod.mineagen.server.runtime.controller.SeenNavigationVerification.verify();
		passedAssertions += runSuite(dev.agaminggod.mineagen.server.runtime.controller.StepDownFrontierVerification.class, dev.agaminggod.mineagen.server.runtime.controller.StepDownFrontierVerification::verify);
		passedAssertions += NavigationProgressVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.runtime.controller.RouteProgressVerification.verify();
		passedAssertions += runSuite(ItemPickupProgressVerification.class, ItemPickupProgressVerification::verify);
		passedAssertions += runSuite(dev.agaminggod.mineagen.server.runtime.controller.PickupBudgetVerification.class, dev.agaminggod.mineagen.server.runtime.controller.PickupBudgetVerification::verify);
		passedAssertions += runSuite(dev.agaminggod.mineagen.server.runtime.controller.PickupRouteLimitTickVerification.class, dev.agaminggod.mineagen.server.runtime.controller.PickupRouteLimitTickVerification::verify);
		passedAssertions += AgentRosterGridLayoutVerification.verify();
		passedAssertions += AgentRosterGridVerification.verify();
		passedAssertions += ConsoleThemeVerification.verify();
		passedAssertions += LocalizationVerification.verify();
		passedAssertions += BridgeEnvelopeCodecVerification.verify();
		passedAssertions += BoundedServerTaskQueueVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.bridge.ActionAcknowledgementRetryVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.bridge.BridgeAcknowledgementTickVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.bridge.BridgeJournalGroupVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.bridge.JournalPowerCutVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.bridge.ServerTaskPhaseVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.bridge.TerminalReplayFairnessVerification.verify();
		passedAssertions += TerminalResultLedgerVerification.verify();
		passedAssertions += CoordinatorStatusVerification.verify();
		passedAssertions += AgentRecoverySpawnPolicyVerification.verify();
		passedAssertions += AgentRespawnSpawnPolicyVerification.verify();
		passedAssertions += runSuite(MultiplexedServerBridgeVerification.class, MultiplexedServerBridgeVerification::verify);
		passedAssertions += dev.agaminggod.mineagen.server.bridge.BridgeIntegrationFindingsVerification.verify();
		passedAssertions += AgentVerboseVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.bridge.AgentNoticeVerification.verify();
		passedAssertions += SingleBrainBoundaryVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.pov.PovViewRedirectVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.pov.PovStatePublisherVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.pov.PovSessionVerification.verify();
		passedAssertions += runSuite(dev.agaminggod.mineagen.server.pov.DetachedActionReservationVerification.class, dev.agaminggod.mineagen.server.pov.DetachedActionReservationVerification::verify);
		passedAssertions += dev.agaminggod.mineagen.server.pov.OperatorBodyControlVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.pov.PovMessageRelayVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.client.pov.PovClientStateVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.client.pov.PovInputCaptureVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.client.pov.PovSignalAnchorVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.compat.PovAvatarCompatVerification.verify();
		passedAssertions += PovContractsVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.server.pov.PovRelayVerification.verify();
		passedAssertions += dev.agaminggod.mineagen.client.pov.input.PovOutgoingRelayVerification.verify();
		}
		for (java.util.concurrent.Future<Integer> future : pendingChecks) {
			try {
				passedAssertions += future.get();
			} catch (java.util.concurrent.ExecutionException execution) {
				Throwable cause = execution.getCause();
				if (cause instanceof Exception exception) throw exception;
				if (cause instanceof Error error) throw error;
				throw new RuntimeException(cause);
			}
		}
		} finally {
			parallelChecks.shutdownNow();
		}

		RESULTS.println((SECOND_HALF == null ? "First" : "Second") + " half: " + passedAssertions + " assertions in "
				+ java.lang.management.ManagementFactory.getRuntimeMXBean().getUptime() / 1000 + " s. Slowest checks on the main thread, about, in ms: "
				+ slowChecks.get());
	}

	private static void verifyProtocolConstants() {
		assertEquals(600_000L, ProtocolConstants.MAX_DURATION_MS, "duration limit");
	}

	private static void verifyActionWireNames() {
		List<String> expectedWireNames = List.of(
				"move_to",
				"control",
				"control_sequence",
				"look_at",
				"attack",
				"select_item",
				"use_item",
				"break_block",
				"place_block",
				"build_sequence",
				"chat",
				"wait",
				"set_door",
				"pick_up_item",
				"drop_item",
				"navigate_to",
				"dig_to",
				"mine_vein",
				"build_shelter",
				"cast_obsidian",
				"barter_until",
				"rest",
				"escape",
				"build",
				"travel_to",
				"fight_target",
				"fight_until",
				"flee_from",
				"follow_entity",
				"transfer_container",
				"craft_inventory",
				"craft_table",
				"furnace_transaction",
				"equip_item",
				"select_tool",
				"block_with_shield",
				"use_ranged",
				"interact_block",
				"interact_entity",
				"dismount",
				"start_fall_flying",
				"wake_up",
				"set_flight",
				"write_sign",
				"edit_book",
				"menu_click",
				"menu_close",
				"beacon_effects",
				"menu_transfer",
				"menu_button",
				"anvil_rename",
				"respawn",
				"complete_goal"
		);
		List<String> actualWireNames = List.of(ActionType.values()).stream()
				.map(ActionType::wireName)
				.toList();

		assertEquals(expectedWireNames, actualWireNames, "exhaustive action wire names");
		assertEquals(ActionType.WAIT, ActionType.fromWireName("wait").orElseThrow(), "wire action lookup");
		assertTrue(ActionType.fromWireName("WAIT").isEmpty(), "wire action lookup is case-sensitive");
		assertTrue(ActionType.fromWireName(null).isEmpty(), "null wire action lookup is empty");
	}

	private static void verifyValidActionUnion() throws ProtocolException {
		assertDecodedType("move_to", "\"x\":1.5,\"y\":64,\"z\":-2.5,\"tolerance\":0.75,\"sprint\":true", ActionType.MOVE_TO);
		assertDecodedType("control", "\"forward\":1,\"strafe\":-0.5,\"jump\":true,\"sneak\":false,"
				+ "\"sprint\":true,\"attack\":false,\"use\":true,\"yaw\":90,\"pitch\":-15,\"selectedSlot\":2,\"hand\":\"off\",\"ticks\":20",
				ActionType.CONTROL);
		assertDecodedType("look_at", "\"x\":1,\"y\":65.25,\"z\":3", ActionType.LOOK_AT);
		assertDecodedType("attack", "\"targetId\":\"00000000-0000-0000-0000-000000000001\",\"timeoutMs\":5000", ActionType.ATTACK);
		assertDecodedType("select_item", "\"itemId\":\"minecraft:diamond_sword\"", ActionType.SELECT_ITEM);
		assertDecodedType("use_item", "\"durationMs\":1250", ActionType.USE_ITEM);
		assertDecodedType("break_block", "\"x\":1,\"y\":64,\"z\":-2,\"timeoutMs\":5000", ActionType.BREAK_BLOCK);
		assertDecodedType("place_block", "\"x\":1,\"y\":64,\"z\":-2,\"face\":\"up\",\"itemId\":\"minecraft:stone\",\"desiredState\":null", ActionType.PLACE_BLOCK);
		for (String faceMode : List.of("preferred", "strict")) {
			assertDecodedType("place_block", "\"x\":1,\"y\":64,\"z\":0,\"face\":\"up\",\"itemId\":\"minecraft:stone\",\"faceMode\":\"" + faceMode + "\"", ActionType.PLACE_BLOCK);
		}
		expectProtocolException(() -> decodeArguments("place_block",
				"\"x\":1,\"y\":64,\"z\":0,\"face\":\"up\",\"itemId\":\"minecraft:stone\",\"faceMode\":\"any\""),
				"INVALID_FIELD", "faceMode", "placement face mode");
		assertDecodedType("build_sequence", "\"placements\":[{\"x\":1,\"y\":64,\"z\":-2,\"face\":\"up\",\"itemId\":\"minecraft:stone\",\"desiredState\":null}],\"timeoutMs\":60000", ActionType.BUILD_SEQUENCE);
		assertDecodedType("chat", "\"message\":\"Ready.\"", ActionType.CHAT);
		JsonObject directChat = decodeArguments(
				"chat",
				"\"message\":\"Meet behind the tower.\",\"audience\":\"direct\","
						+ "\"recipientId\":\"00000000-0000-0000-0000-000000000001\""
		);
		assertEquals("direct", directChat.get("audience").getAsString(), "direct chat audience");
		assertEquals(
				"00000000-0000-0000-0000-000000000001",
				directChat.get("recipientId").getAsString(),
				"direct chat recipient"
		);
		assertDecodedType("wait", "\"durationMs\":250", ActionType.WAIT);
		assertDecodedType("set_door", "\"x\":1,\"y\":64,\"z\":-2,\"open\":true", ActionType.SET_DOOR);
		assertDecodedType("pick_up_item", "\"targetSelector\":\"minecraft:item\"", ActionType.PICK_UP_ITEM);
		assertDecodedType("drop_item", "\"slot\":0,\"count\":1", ActionType.DROP_ITEM);
		assertDecodedType("navigate_to", "\"x\":10,\"y\":64,\"z\":-5,\"tolerance\":1.25,\"sprint\":true,\"timeoutMs\":30000", ActionType.NAVIGATE_TO);
		assertDecodedType("dig_to", "\"pattern\":\"stairs_down\",\"y\":-55,\"timeoutMs\":300000", ActionType.DIG_TO);
		assertDecodedType("mine_vein", "\"x\":4,\"y\":64,\"z\":-2,\"maxBlocks\":24,\"timeoutMs\":120000", ActionType.MINE_VEIN);
		expectProtocolException(
				() -> decodeArguments("mine_vein", "\"x\":4,\"y\":64,\"z\":-2,\"maxBlocks\":65,\"timeoutMs\":120000"),
				"OUT_OF_RANGE",
				"maxBlocks",
				"mine_vein maxBlocks is at most 64"
		);
		assertDecodedType("build", "\"structure\":\"nether_portal\",\"timeoutMs\":300000", ActionType.BUILD);
		assertDecodedType("build", "\"structure\":\"bridge\",\"x\":8,\"y\":64,\"z\":0,\"itemId\":\"minecraft:cobblestone\",\"size\":12,\"timeoutMs\":300000", ActionType.BUILD);
		expectProtocolException(
				() -> decodeArguments("build", "\"structure\":\"castle\",\"timeoutMs\":300000"),
				"INVALID_FIELD",
				"structure",
				"build structure is one of the four"
		);
		assertDecodedType("build_shelter", "\"x\":83,\"y\":73,\"z\":91,\"opening\":\"east\",\"itemId\":\"minecraft:cobblestone\",\"timeoutMs\":120000", ActionType.BUILD_SHELTER);
		assertDecodedType("fight_target", "\"targetId\":\"00000000-0000-0000-0000-000000000001\",\"desiredRange\":2.5,\"fleeAtHealth\":6,\"timeoutMs\":15000", ActionType.FIGHT_TARGET);
		assertDecodedType("fight_until", "\"mob\":\"minecraft:blaze\",\"untilItem\":\"minecraft:blaze_rod\",\"untilCount\":6,\"weapon\":\"auto\",\"x\":1,\"y\":70,\"z\":2,\"radius\":16,\"timeoutMs\":180000", ActionType.FIGHT_UNTIL);
		assertDecodedType("fight_target", "\"targetId\":\"00000000-0000-0000-0000-000000000001\",\"untilItem\":\"minecraft:ender_pearl\",\"untilCount\":4,\"roof\":true,\"timeoutMs\":180000", ActionType.FIGHT_TARGET);
		assertDecodedType("use_ranged", "\"targetId\":\"00000000-0000-0000-0000-000000000001\",\"drawDurationMs\":1000,\"untilItem\":\"minecraft:blaze_rod\",\"untilCount\":3,\"collect\":true", ActionType.USE_RANGED);
		expectProtocolException(
				() -> decodeArguments("fight_target",
						"\"targetId\":\"00000000-0000-0000-0000-000000000001\",\"untilItem\":\"minecraft:ender_pearl\",\"timeoutMs\":15000"),
				"INVALID_FIELD",
				"untilCount",
				"fight_target untilItem needs untilCount"
		);
		expectProtocolException(
				() -> decodeArguments("fight_target",
						"\"targetId\":\"00000000-0000-0000-0000-000000000001\",\"roof\":true,\"timeoutMs\":15000"),
				"INVALID_FIELD",
				"roof",
				"fight_target roof needs count mode"
		);
		JsonObject followThrough = decodeArguments("fight_target",
				"\"targetId\":\"00000000-0000-0000-0000-000000000001\",\"continueWithAttackers\":false,\"timeoutMs\":15000");
		assertEquals(false, followThrough.get("continueWithAttackers").getAsBoolean(),
				"fight_target keeps the model's continueWithAttackers opt-out");
		expectProtocolException(
				() -> decodeArguments("fight_target",
						"\"targetId\":\"00000000-0000-0000-0000-000000000001\",\"continueWithAttackers\":\"yes\",\"timeoutMs\":15000"),
				"INVALID_FIELD",
				"continueWithAttackers",
				"fight_target continueWithAttackers must be a boolean"
		);
		JsonObject riskPolicy = decodeArguments("fight_target",
				"\"targetId\":\"00000000-0000-0000-0000-000000000001\",\"targetPolicy\":\"highest_risk\",\"timeoutMs\":15000");
		assertEquals("highest_risk", riskPolicy.get("targetPolicy").getAsString(),
				"fight_target keeps the model-chosen targetPolicy");
		expectProtocolException(
				() -> decodeArguments("fight_target",
						"\"targetId\":\"00000000-0000-0000-0000-000000000001\",\"targetPolicy\":\"auto\",\"timeoutMs\":15000"),
				"INVALID_FIELD",
				"targetPolicy",
				"fight_target targetPolicy must be a known policy"
		);
		JsonObject optIn = decodeArguments("fight_target",
				"\"targetId\":\"00000000-0000-0000-0000-000000000001\",\"includePlayers\":true,\"timeoutMs\":15000");
		assertEquals(true, optIn.get("includePlayers").getAsBoolean(), "fight_target keeps the model's includePlayers opt-in");
		expectProtocolException(
				() -> decodeArguments("fight_target",
						"\"targetId\":\"00000000-0000-0000-0000-000000000001\",\"includePlayers\":\"yes\",\"timeoutMs\":15000"),
				"INVALID_FIELD",
				"includePlayers",
				"fight_target includePlayers must be a boolean"
		);
		assertDecodedType("flee_from", "\"targetId\":\"00000000-0000-0000-0000-000000000001\",\"distance\":16,\"timeoutMs\":10000", ActionType.FLEE_FROM);
		assertDecodedType("follow_entity", "\"targetSelector\":\"player:ExamplePlayer\",\"distance\":3,\"timeoutMs\":30000", ActionType.FOLLOW_ENTITY);
		assertDecodedType("interact_block", "\"x\":1,\"y\":64,\"z\":-2,\"face\":\"north\",\"hand\":\"main\",\"expectedItemId\":\"minecraft:air\"", ActionType.INTERACT_BLOCK);
		assertDecodedType("interact_entity", "\"targetId\":\"00000000-0000-0000-0000-000000000001\",\"hand\":\"off\",\"expectedItemId\":\"minecraft:lead\"", ActionType.INTERACT_ENTITY);
		assertDecodedType("dismount", "", ActionType.DISMOUNT);
		assertDecodedType("start_fall_flying", "", ActionType.START_FALL_FLYING);
		assertDecodedType("menu_transfer", "\"menuId\":\"minecraft:smithing\",\"sourceSlot\":3,\"destinationSlot\":4,\"count\":1,\"expectedItemId\":\"minecraft:netherite_sword\",\"timeoutMs\":5000", ActionType.MENU_TRANSFER);
		assertDecodedType("menu_button", "\"menuId\":\"minecraft:enchantment\",\"buttonId\":1,\"timeoutMs\":5000", ActionType.MENU_BUTTON);
		assertDecodedType("anvil_rename", "\"menuId\":\"minecraft:anvil\",\"name\":\"Explorer\",\"timeoutMs\":5000", ActionType.ANVIL_RENAME);
		assertDecodedType("respawn", "", ActionType.RESPAWN);
		assertDecodedType("complete_goal", "\"summary\":\"Reached the arena.\"", ActionType.COMPLETE_GOAL);
	}

	private static void verifyBriefExamples() throws ProtocolException {
		assertTrue(ActionType.fromWireName("unknown").isEmpty(), "unknown action");
		expectProtocolException(
				() -> decodeArguments("wait", "\"durationMs\":600001"),
				"OUT_OF_RANGE",
				"durationMs",
				"overlong wait"
		);
		expectProtocolException(
				() -> decodeArguments(
						"control",
						"\"forward\":0,\"strafe\":0,\"jump\":false,\"sneak\":false,\"sprint\":false,"
								+ "\"attack\":false,\"use\":false,\"yaw\":0,\"pitch\":0,\"selectedSlot\":0,\"hand\":\"left\",\"ticks\":1"
				),
				"INVALID_FIELD",
				"hand",
				"control hand selector"
		);
	}

	private static void verifyBoundedValidation() {
		expectProtocolException(
				() -> decodeArguments("look_at", "\"x\":1e309,\"y\":64,\"z\":0"),
				"OUT_OF_RANGE",
				"x",
				"finite coordinate"
		);
		expectProtocolException(
				() -> decodeArguments("break_block", "\"x\":1.5,\"y\":64,\"z\":0,\"timeoutMs\":1"),
				"OUT_OF_RANGE",
				"x",
				"integral block coordinate"
		);
		expectProtocolException(
				() -> decodeArguments(
						"break_block",
						"\"x\":1.00000000000000001,\"y\":64,\"z\":0,\"timeoutMs\":1"
				),
				"OUT_OF_RANGE",
				"x",
				"exact break block coordinate"
		);
		expectProtocolException(
				() -> decodeArguments(
						"place_block",
						"\"x\":0,\"y\":64,\"z\":-2.00000000000000001,\"face\":\"up\",\"itemId\":\"minecraft:stone\""
				),
				"OUT_OF_RANGE",
				"z",
				"exact place block coordinate"
		);
		expectProtocolException(
				() -> decodeArguments("wait", "\"durationMs\":0"),
				"OUT_OF_RANGE",
				"durationMs",
				"minimum duration"
		);
		expectProtocolException(
				() -> decodeArguments("chat", "\"message\":\"" + "a".repeat(ProtocolConstants.MAX_CHAT_LENGTH + 1) + "\""),
				"OUT_OF_RANGE",
				"message",
				"chat text limit"
		);
		expectProtocolException(
				() -> decodeArguments("chat", "\"message\":\"Missing target.\",\"audience\":\"direct\""),
				"MISSING_FIELD",
				"recipientId",
				"direct chat recipient"
		);
		expectProtocolException(
				() -> decodeArguments(
						"chat",
						"\"message\":\"Wrong target.\",\"audience\":\"public\","
								+ "\"recipientId\":\"00000000-0000-0000-0000-000000000001\""
				),
				"INVALID_FIELD",
				"recipientId",
				"public chat recipient"
		);
	}

	private static void verifyStrictArguments() throws ProtocolException {
		expectProtocolException(
				() -> decodeArguments("wait", "\"durationMs\":1,\"extra\":true"),
				"UNKNOWN_FIELD",
				"extra",
				"unknown action field"
		);
		expectProtocolException(
				() -> decodeArguments("wait", ""),
				"MISSING_FIELD",
				"durationMs",
				"required action argument"
		);
		expectProtocolException(
				() -> decodeArguments("move_to", "\"x\":0,\"y\":64,\"z\":0,\"tolerance\":1,\"sprint\":\"yes\""),
				"INVALID_FIELD",
				"sprint",
				"boolean action argument"
		);
		expectProtocolException(
				() -> decodeArguments("place_block", "\"x\":0,\"y\":64,\"z\":0,\"face\":\"forward\",\"itemId\":\"minecraft:stone\""),
				"INVALID_FIELD",
				"face",
				"block face"
		);

		JsonObject shortestWait = decodeArguments("wait", "\"durationMs\":1");
		JsonObject longestWait = decodeArguments("wait", "\"durationMs\":" + ProtocolConstants.MAX_DURATION_MS);
		assertEquals(1L, shortestWait.get("durationMs").getAsLong(), "minimum valid duration");
		assertEquals(ProtocolConstants.MAX_DURATION_MS, longestWait.get("durationMs").getAsLong(), "maximum valid duration");
	}

	private static void verifyDesiredStateProtocol() throws ProtocolException {
		JsonObject command = decodeArguments(
				"place_block",
				"\"x\":1,\"y\":64,\"z\":-2,\"face\":\"up\",\"itemId\":\"minecraft:oak_stairs\",\"desiredState\":\""
						+ DESIRED_OAK_STAIRS_STATE + "\""
		);
		assertEquals(
			DESIRED_OAK_STAIRS_STATE,
			command.get("desiredState").getAsString(),
			"desired block state survives Java protocol validation"
		);

		JsonObject nullable = decodeArguments(
				"place_block",
				"\"x\":1,\"y\":64,\"z\":-2,\"face\":\"up\",\"itemId\":\"minecraft:oak_stairs\",\"desiredState\":null"
		);
		assertTrue(nullable.get("desiredState").isJsonNull(), "null desired block state is accepted");

		JsonObject mismatchedBlockId = decodeArguments(
				"place_block",
				"\"x\":1,\"y\":64,\"z\":-2,\"face\":\"up\",\"itemId\":\"minecraft:oak_stairs\",\"desiredState\":\"minecraft:stone[facing=north]\""
		);
		assertEquals(
			"minecraft:stone[facing=north]",
			mismatchedBlockId.get("desiredState").getAsString(),
			"block-id mismatch is deferred to execution validation"
		);

		expectProtocolException(
				() -> decodeArguments(
						"place_block",
						"\"x\":1,\"y\":64,\"z\":-2,\"face\":\"up\",\"itemId\":\"minecraft:oak_stairs\",\"desiredState\":\""
								+ "x".repeat(513) + "\""
				),
				"OUT_OF_RANGE",
				"desiredState",
				"desired block state length"
		);
	}

	private static void verifyBuildSequenceProtocol() throws ProtocolException {
		String placement = "{\"x\":1,\"y\":64,\"z\":-2,\"face\":\"up\","
				+ "\"itemId\":\"minecraft:stone\",\"desiredState\":null}";
		String placements32 = java.util.stream.IntStream.range(0, 32)
				.mapToObj(ignored -> placement)
				.collect(java.util.stream.Collectors.joining(","));
		JsonObject command = decodeArguments(
				"build_sequence", "\"placements\":[" + placements32 + "],\"timeoutMs\":60000");
		assertEquals(32, command.getAsJsonArray("placements").size(),
				"build sequence preserves 32 ordered placements");
		expectProtocolException(
				() -> decodeArguments(
						"build_sequence", "\"placements\":[" + placements32 + "," + placement + "],\"timeoutMs\":60000"),
				"OUT_OF_RANGE",
				"placements",
				"build sequence placement limit"
		);
	}

	private static void verifyArgumentsAreCopied() throws ProtocolException {
		JsonObject source = new JsonObject();
		source.addProperty("durationMs", 250);
		JsonObject checked = ProtocolCodec.validateActionArguments(ActionType.WAIT, source);
		source.addProperty("durationMs", 500);
		assertEquals(250L, checked.get("durationMs").getAsLong(), "action arguments are defensively copied");
	}

	private static void configureExplicitNodeForVerification() throws IOException {
		if (System.getProperty("mineagen.nodePath") != null) return;
		String executableName = System.getProperty("os.name", "")
				.toLowerCase(java.util.Locale.ROOT).contains("win") ? "node.exe" : "node";
		String path = System.getenv("PATH");
		if (path != null) {
			for (String entry : path.split(java.util.regex.Pattern.quote(java.io.File.pathSeparator), -1)) {
				if (entry.isBlank()) continue;
				Path candidate = Path.of(entry).resolve(executableName).toAbsolutePath().normalize();
				if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) {
					System.setProperty("mineagen.nodePath", candidate.toString());
					return;
				}
			}
		}
		throw new IOException("Node 22+ is required for the integrated verification fixture");
	}























	private static void assertDecodedType(String wireType, String actionFields, ActionType expectedType)
			throws ProtocolException {
		decodeArguments(wireType, actionFields);
		assertEquals(expectedType, ActionType.fromWireName(wireType).orElseThrow(), wireType + " action type");
	}

	private static JsonObject decodeArguments(String wireType, String actionFields) throws ProtocolException {
		return ProtocolCodec.validateActionArguments(ActionType.fromWireName(wireType).orElseThrow(),
				JsonParser.parseString("{" + actionFields + "}").getAsJsonObject());
	}
















	private static void expectProtocolException(
			ThrowingRunnable action,
			String expectedCode,
			String expectedMessagePart,
			String label
	) {
		try {
			action.run();
		} catch (ProtocolException exception) {
			assertEquals(expectedCode, exception.code(), label + " code");
			assertTrue(exception.getMessage().contains(expectedMessagePart), label + " message");
			return;
		} catch (Exception exception) {
			throw new AssertionError(label + " threw " + exception.getClass().getSimpleName(), exception);
		}

		throw new AssertionError(label + " did not throw ProtocolException");
	}

	private static void assertDoesNotThrow(ThrowingRunnable action, String label) {
		try {
			action.run();
		} catch (Exception exception) {
			throw new AssertionError(label + " threw " + exception.getClass().getSimpleName(), exception);
		}
		pass(label);
	}

	private static void pass(String label) {
		passedAssertions++;
		System.out.println("PASS: " + label);
	}



	@FunctionalInterface
	private interface ThrowingRunnable {
		void run() throws Exception;
	}
}
