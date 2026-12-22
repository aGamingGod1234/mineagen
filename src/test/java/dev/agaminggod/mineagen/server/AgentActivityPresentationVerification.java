package dev.agaminggod.mineagen.server;

import static dev.agaminggod.mineagen.verification.Verify.assertEquals;
import static dev.agaminggod.mineagen.verification.Verify.assertTrue;
import dev.agaminggod.mineagen.agent.AgentId;
import dev.agaminggod.mineagen.protocol.ActionType;
import dev.agaminggod.mineagen.server.runtime.ServerActionResult;
import dev.agaminggod.mineagen.server.runtime.ServerActionState;

public final class AgentActivityPresentationVerification {
	private AgentActivityPresentationVerification() {
	}

	public static int verify() {
		assertEquals("Mining a block", AgentActivityPresentation.action(ActionType.BREAK_BLOCK),
				"actions use plain-language activity copy");
		assertTrue(AgentActivityPresentation.result(result(ServerActionState.SUCCEEDED, "DONE", "Block broken")).isEmpty(),
				"routine successes do not flood chat");
		String failure = AgentActivityPresentation.result(result(
				ServerActionState.FAILED, "CRAFT_REMAINDER_UNSAFE", "Recipe layout was incompatible")).orElseThrow();
		assertTrue(failure.equals("Can't craft that recipe with this inventory layout."),
				"failures identify the real activity without lifecycle jargon");
		assertTrue(!failure.contains("Failed") && !failure.contains("Succeeded") && !failure.contains("Planning"),
				"player activity copy omits internal lifecycle terms");
		assertTrue(!AgentFeedPolicy.shouldAnnounceFailure("PATH_BLOCKED"),
				"retryable path failures remain in the control center until the task actually stops");
		assertTrue(!AgentFeedPolicy.shouldAnnounceFailure("TARGET_NOT_FOUND"),
				"stale target selectors are routine replanning evidence rather than red errors");
		assertTrue(!AgentFeedPolicy.shouldAnnounceFailure("TARGET_TOO_FAR"),
				"out-of-range targets are routine pursuit evidence rather than red errors");
		assertTrue(!AgentFeedPolicy.shouldAnnounceFailure("ACTION_CANCELLED"),
				"routine cancellation stays in structured diagnostics rather than red chat");
		assertTrue(!AgentFeedPolicy.shouldAnnounceFailure("PLACEMENT_NOT_CONFIRMED"),
				"recoverable placement failures stay in structured diagnostics rather than red chat");
		assertTrue(AgentActivityPresentation.result(result(
				ServerActionState.CANCELLED, "ACTION_CANCELLED", "Cancelled by explicit model decision")).isEmpty(),
				"intentional model cancellation is not rendered as a red chat error");
		for (String reason : new String[] {
				"ITEM_PICKUP_TIMED_OUT", "INVENTORY_FULL", "RANGED_USE_TIMED_OUT", "RANGED_USE_NOT_STARTED",
				"RANGED_RELEASE_NOT_OBSERVED", "BUILD_SEQUENCE_TIMEOUT", "TARGET_OCCUPIED" }) {
			assertTrue(!AgentFeedPolicy.shouldAnnounceFailure(reason),
					reason + " remains structured recoverable evidence rather than red chat");
		}
		var arguments = new com.google.gson.JsonObject();
		arguments.addProperty("expectedBlockId", "minecraft:oak_log");
		assertEquals("Mining oak log", AgentActivityPresentation.status(ActionType.BREAK_BLOCK, arguments),
				"the status uses the model-selected target without inventing intent");
		arguments.addProperty("expectedBlockId", "technical\ntext");
		assertEquals("Mining a block", AgentActivityPresentation.status(ActionType.BREAK_BLOCK, arguments),
				"malformed identifiers cannot leak into the action bar");
		assertTrue(AgentActivityPresentation.result(result(ServerActionState.CANCELLED, "UNKNOWN", "Collected 1 minecraft:diamond")).isEmpty(),
				"all intentional cancellations stay quiet, including unknown codes");
		for (String reason : new String[] { "PATH_BLOCKED", "NO_PATH", "ACTION_TIMEOUT", "TARGET_NOT_FOUND", "TARGET_TOO_FAR",
				"ITEM_UNAVAILABLE", "PLACEMENT_NOT_CONFIRMED", "TARGET_LOST", "SHIELD_USE_NOT_STARTED", "RANGED_USE_NOT_STARTED", "UNMAPPED_FAILURE" }) {
			assertTrue(AgentActivityPresentation.result(result(ServerActionState.FAILED, reason, "raw technical evidence")).isPresent(), reason + " remains visible as a real problem");
		}
		assertTrue(AgentActivityPresentation.result(result(ServerActionState.SUCCEEDED, "UNKNOWN_SUCCESS", "Step complete")).isEmpty(), "unknown success remains quiet by terminal state");
		assertTrue(AgentActivityPresentation.result(result(ServerActionState.TIMED_OUT, "", "")).orElseThrow().contains("took too long"), "missing-code timeout is still plain and visible");
		assertTrue(AgentActivityPresentation.result(result(ServerActionState.TIMED_OUT, "NO_PROGRESS", "")).orElseThrow().contains("took too long"), "timeout state cannot be hidden by retry-only code");
		return 33;
	}

	private static ServerActionResult result(ServerActionState state, String reason, String message) {
		return new ServerActionResult(
				AgentId.parse("01234567-89ab-cdef-0123-456789abcdef"), 1L, "action-1",
				ActionType.CRAFT_INVENTORY, state, reason, message, 1L, 1L);
	}

}
