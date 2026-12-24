package dev.agaminggod.mineagen.server;

import static dev.agaminggod.mineagen.verification.Verify.assertTrue;
import dev.agaminggod.mineagen.control.AgentControlRedaction;
import dev.agaminggod.mineagen.control.AgentControlSnapshot;
import java.util.List;

public final class CoordinatorExhaustedStatusSnapshotVerification {
	private CoordinatorExhaustedStatusSnapshotVerification() {
	}

	public static void main(String[] arguments) throws Exception {
		System.out.println("PASS: " + verify() + " exhausted status snapshot assertions");
	}

	public static int verify() throws Exception {
		var statusMethod = Class.forName("dev.agaminggod.mineagen.server.AgentServerRuntime")
				.getDeclaredMethod("startupFailureStatus", String.class);
		statusMethod.setAccessible(true);
		String status = (String) statusMethod.invoke(null, "COORDINATOR_RESTART_EXHAUSTED");
		int assertions = 0;
		for (boolean canControl : List.of(false, true)) {
			// Match the publisher: construction must succeed before redaction can bound fields.
			AgentControlSnapshot snapshot = AgentControlRedaction.forViewer(AgentControlSnapshot.fromRecords(
					canControl, false, status, 1L, List.of(), List.of(), List.of(), ignored -> false));
			assertTrue(snapshot.automationStatus().equals(status), "the complete failure status survives publication");
			assertTrue(!snapshot.automationAvailable(), "exhausted coordinator remains unavailable");
			assertTrue(snapshot.canControl() == canControl, "viewer permissions survive publication");
			assertions += 3;
		}
		assertTrue(status.contains(CoordinatorLaunchPolicy.EXHAUSTED_RETRY_MS / 60_000L + " minutes"),
				"status explains the current slow retry interval");
		assertTrue(status.contains("coordinator error log"), "status points to diagnostic logs");
		assertTrue(status.contains("runtime/config") && status.contains("restart Minecraft"),
				"status retains recovery guidance");
		assertions += 3;
		// Every startup failure must fit the snapshot, or the control center never leaves "Syncing".
		for (String code : List.of("NODE_RUNTIME_NOT_FOUND", "NODE_RUNTIME_RECOVERY_FAILED",
				"NODE_RUNTIME_VERSION_UNSUPPORTED", "NODE_RUNTIME_EXPLICIT_INVALID",
				"BRIDGE_SECRET_PATH_CONFLICT", "COORDINATOR_RESTART_EXHAUSTED", "UNKNOWN_FAILURE")) {
			String failure = (String) statusMethod.invoke(null, code);
			AgentControlSnapshot snapshot = AgentControlSnapshot.fromRecords(
					true, false, failure, 1L, List.of(), List.of(), List.of(), ignored -> false);
			assertTrue(snapshot.automationStatus().equals(failure), code + " status survives publication");
			assertions++;
		}
		for (String reason : List.of("limits.agentCap must not exceed 16", "Unknown dynamic coordinator config key '" + "x".repeat(200) + "'", "")) {
			String mistake = AgentServerRuntime.settingsMistakeStatus(reason);
			AgentControlSnapshot snapshot = AgentControlSnapshot.fromRecords(
					true, false, mistake, 1L, List.of(), List.of(), List.of(), ignored -> false);
			assertTrue(snapshot.automationStatus().equals(mistake) && mistake.endsWith("runtime/dynamic-agents.json"),
					"a settings mistake of any length still names the file: " + mistake);
			assertions++;
		}
		String node = (String) statusMethod.invoke(null, "NODE_RUNTIME_NOT_FOUND");
		assertTrue(node.contains("Node.js 22+") && node.contains("mineagen.nodePath"), "Node status keeps its fix");
		assertions++;
		for (String code : List.of("NODE_RUNTIME_VERSION_UNSUPPORTED", "NODE_RUNTIME_EXPLICIT_INVALID")) {
			String own = (String) statusMethod.invoke(null, code);
			assertTrue(!own.contains("not found") && own.contains("Node.js 22+") && own.contains("mineagen.nodePath")
					&& own.contains("restart Minecraft"), code + " does not claim that Node.js is missing, and says what to do");
			assertions++;
		}
		String starting = AgentControlSnapshot.STATUS_CONNECTING;
		assertTrue(AgentServerRuntime.waitingStatus(CoordinatorRecoveryState.STARTING, false, false).equals(starting),
				"preparing the runtime, before the bridge exists, is starting");
		assertTrue(AgentServerRuntime.waitingStatus(CoordinatorRecoveryState.AUTHENTICATING, true, true).equals(starting),
				"a launched coordinator that has not connected yet is starting");
		assertTrue(!AgentServerRuntime.waitingStatus(CoordinatorRecoveryState.STARTING, true, false).equals(starting),
				"a prepared runtime whose bridge port did not open is a failure");
		assertTrue(!AgentServerRuntime.waitingStatus(CoordinatorRecoveryState.STOPPED, false, true).equals(starting),
				"a coordinator Minecraft will not start is never shown as starting");
		assertTrue(!AgentServerRuntime.waitingStatus(null, false, false).equals(starting), "no supervisor is offline");
		assertTrue(LiveTaskViewSync.offlineStatus(starting, false).equals("Starting"),
				"the live task window says starting, like the control center");
		assertTrue(LiveTaskViewSync.offlineStatus(starting, true).equals("Starting; displayed data may be stale"),
				"a reconnecting coordinator still marks the shown task as old");
		assertTrue(LiveTaskViewSync.offlineStatus(status, false).equals("Coordinator offline"),
				"an empty live task window does not warn about old data");
		assertTrue(LiveTaskViewSync.offlineStatus(status, true).equals("Coordinator offline; displayed data may be stale"),
				"a failure with a task on screen keeps its warning");
		return assertions + 9;
	}

}
