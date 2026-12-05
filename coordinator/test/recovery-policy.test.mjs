import assert from 'node:assert/strict';
import test from 'node:test';
import { classifyRecoveryFailure } from '../src/recovery-policy.mjs';

test('a used-up allowance and an expired login are blocked retries; a plain failed turn stays infrastructure', () => {
	for (const code of ['RATE_LIMITED', 'PROVIDER_NOT_AUTHENTICATED']) {
		const recovery = classifyRecoveryFailure({ code, nextProbeAtEpochMs: 1_000 });
		assert.deepEqual([recovery.kind, recovery.blocked, recovery.retryable, recovery.nextProbeAtEpochMs], ['blocked_retryable', true, true, 1_000], code);
	}
	assert.deepEqual([classifyRecoveryFailure('TURN_FAILED').kind, classifyRecoveryFailure('TURN_FAILED').blocked], ['infrastructure', false]);
});
