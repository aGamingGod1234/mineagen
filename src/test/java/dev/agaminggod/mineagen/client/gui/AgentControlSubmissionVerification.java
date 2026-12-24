package dev.agaminggod.mineagen.client.gui;

import static dev.agaminggod.mineagen.verification.Verify.assertTrue;
import dev.agaminggod.mineagen.control.AgentControlSnapshot;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

public final class AgentControlSubmissionVerification {
	private AgentControlSubmissionVerification() {
	}

	public static int verify() {
		AgentControlScreen.SingleSubmissionGate gate = new AgentControlScreen.SingleSubmissionGate();
		AtomicInteger commands = new AtomicInteger();
		AtomicInteger closes = new AtomicInteger();
		for (int attempt = 1; attempt <= 5; attempt++) {
			AgentControlScreen.dispatchSummonOnce(
					gate,
					() -> {
						commands.incrementAndGet();
						return true;
					},
					closes::incrementAndGet
			);
		}
		assertEquals(1, commands.get(), "five Create invocations dispatch one summon command");
		assertEquals(1, closes.get(), "accepted summon closes the UI exactly once");
		assertTrue(gate.claimed(), "accepted summon keeps duplicate submission fenced");

		AgentControlScreen.SingleSubmissionGate retryGate = new AgentControlScreen.SingleSubmissionGate();
		AtomicInteger retryCommands = new AtomicInteger();
		AtomicInteger retryCloses = new AtomicInteger();
		assertTrue(!AgentControlScreen.dispatchSummonOnce(
				retryGate,
				() -> {
					retryCommands.incrementAndGet();
					return false;
				},
				retryCloses::incrementAndGet
		), "failed transport is not accepted");
		assertTrue(AgentControlScreen.dispatchSummonOnce(
				retryGate,
				() -> {
					retryCommands.incrementAndGet();
					return true;
				},
				retryCloses::incrementAndGet
		), "failed transport releases the gate for one real retry");
		assertEquals(2, retryCommands.get(), "retry dispatches only after the failed transport");
		assertEquals(1, retryCloses.get(), "only an accepted retry closes the UI");
		assertTrue(!automationStatus(AgentControlSnapshot.STATUS_CONNECTING).danger(), "a coordinator that is still starting is not an error");
		assertTrue(automationStatus(AgentControlSnapshot.STATUS_CONNECTING).shortText().equals("Starting"), "a starting coordinator reads as starting");
		assertTrue(automationStatus("Automation is offline. Restart Minecraft after checking the coordinator setup.").danger(),
				"a failed coordinator is an error");
		return 10;
	}

	private static AgentControlScreen.Status automationStatus(String status) {
		return AgentControlScreen.automationStatus(new AgentControlSnapshot(AgentControlSnapshot.SCHEMA_VERSION, true, false,
				status, 1L, List.of(), List.of(), List.of()));
	}

	private static void assertEquals(int expected, int actual, String label) {
		if (expected != actual) throw new AssertionError(label + ": expected=" + expected + ", actual=" + actual);
	}
}
