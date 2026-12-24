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
		assertTrue(automationStatus(AgentControlSnapshot.STATUS_CONNECTING).text().equals("Starting"), "a starting coordinator reads as starting");
		assertTrue(automationStatus("Automation is offline. Restart Minecraft after checking the coordinator setup.").danger(),
				"a failed coordinator is an error");
		assertTrue(automationStatus("Automation is offline. Restart Minecraft after checking the coordinator setup.").text()
				.equals("Your agents can't think right now. Restart Minecraft to wake them up; if that doesn't help, the reason is in logs/mineagen-coordinator-error.log or logs/latest.log."),
				"a failure without a known reason says what to do");
		assertTrue(automationStatus("Automation is offline: Node.js 22+ not found. Put it in the runtime folder.").text()
				.equals("Your agents can't think right now. Node.js 22+ not found. Put it in the runtime folder."), "a known reason stays");
		assertTrue(automationStatus("Automation is offline. Coordinator stopped repeatedly; retrying every 10 minutes. Check the coordinator error log and runtime/config, or restart Minecraft.").text()
				.equals("Your agents can't think right now. They stopped several times in a row, so they try again every 10 minutes; the reason is in logs/mineagen-coordinator-error.log or logs/latest.log."),
				"a crash that repeats is told in plain words");
		assertTrue(automationStatus("Automation is offline. Restart Minecraft after checking the bridge setup.").text()
				.equals("Your agents can't think right now. Restart Minecraft to wake them up."), "no log is named when nothing was logged");
		assertTrue(automationStatus("Automation is offline. Minecraft is set not to start the coordinator, and none is connected.").text()
				.equals("Your agents can't think right now. This Minecraft is set not to start them on its own."), "a player's setting is named plainly");
		return 15 + verifyFirstStep();
	}

	private static int verifyFirstStep() {
		var ready = provider(true, true);
		var signedOut = provider(true, false);
		var missing = provider(false, null);
		var checking = provider(null, null);
		assertTrue(AgentControlScreen.noAiReason(List.of(), true).contains("claude.com/claude-code"), "no tool at all says where to get one");
		assertTrue(AgentControlScreen.noAiReason(List.of(missing, missing), true).contains("claude.com/claude-code"),
				"two tools that are not installed are no tool");
		assertTrue(AgentControlScreen.noAiReason(List.of(checking, signedOut), true).startsWith("Looking for"), "a running check is no answer yet");
		assertTrue(AgentControlScreen.noAiReason(List.of(signedOut, missing), true).contains("Runs on this PC"), "the host is led to the sign-in");
		assertTrue(!AgentControlScreen.noAiReason(List.of(signedOut, missing), false).contains("Runs on this PC"),
				"a guest cannot sign in there");
		assertTrue(AgentControlScreen.firstStepKey(List.of(ready), true, true).endsWith("empty.detail"), "with an AI ready the first step is New agent");
		assertTrue(AgentControlScreen.firstStepKey(List.of(checking), false, true).endsWith("empty.detail"), "nothing is claimed while it checks");
		assertTrue(AgentControlScreen.firstStepKey(List.of(signedOut, missing), false, true).endsWith("empty.sign_in"), "the host signs in first");
		assertTrue(AgentControlScreen.firstStepKey(List.of(signedOut), false, false).endsWith("empty.sign_in_there"), "a guest has the host sign in");
		assertTrue(AgentControlScreen.firstStepKey(List.of(missing), false, true).endsWith("empty.install"), "without a tool the first step is installing one");
		return 10;
	}

	private static dev.agaminggod.mineagen.control.AgentControlProvider provider(Boolean installed, Boolean signedIn) {
		return new dev.agaminggod.mineagen.control.AgentControlProvider("codex", "Codex CLI", 0x42D39B, installed, null, signedIn,
				null, null, null, List.of(), "plan_percent", null, 0L);
	}

	private static AgentControlScreen.Status automationStatus(String status) {
		return AgentControlScreen.automationStatus(new AgentControlSnapshot(AgentControlSnapshot.SCHEMA_VERSION, true, false,
				status, 1L, List.of(), List.of(), List.of()));
	}

	private static void assertEquals(int expected, int actual, String label) {
		if (expected != actual) throw new AssertionError(label + ": expected=" + expected + ", actual=" + actual);
	}
}
