package dev.agaminggod.mineagen.server.runtime;

import static dev.agaminggod.mineagen.verification.Verify.assertEquals;

public final class ActionProgressEmissionPolicyVerification {
	private ActionProgressEmissionPolicyVerification() {
	}

	public static int verify() {
		ActionProgressEmissionPolicy policy = new ActionProgressEmissionPolicy(0.05D, 1_000L);
		assertEquals(true, policy.shouldEmit(0.0D, 1_000L), "first progress emits");
		assertEquals(false, policy.shouldEmit(0.01D, 1_100L), "jitter is suppressed");
		assertEquals(true, policy.shouldEmit(0.06D, 1_200L), "material progress emits");
		assertEquals(true, policy.shouldEmit(0.06D, 2_200L), "heartbeat emits without progress");

		ActionProgressEmissionPolicy rollbackPolicy = new ActionProgressEmissionPolicy(0.05D, 300L);
		assertEquals(true, rollbackPolicy.shouldEmit(0.0D, 1_000L), "rollback policy emits its first sample");
		assertEquals(false, rollbackPolicy.shouldEmit(0.0D, 1_200L), "heartbeat time accumulates before rollback");
		assertEquals(false, rollbackPolicy.shouldEmit(0.0D, 900L), "progress emission tolerates a corrected wall clock");
		assertEquals(true, rollbackPolicy.shouldEmit(0.0D, 1_000L), "heartbeat resumes after rollback");
		return 8;
	}
}
