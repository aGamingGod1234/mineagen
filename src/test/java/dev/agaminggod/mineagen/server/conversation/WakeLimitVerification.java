package dev.agaminggod.mineagen.server.conversation;

import static dev.agaminggod.mineagen.verification.Verify.assertEquals;
import dev.agaminggod.mineagen.agent.AgentId;
import java.util.Optional;
import java.util.UUID;

public final class WakeLimitVerification {
	private static final AgentId BOT = new AgentId(UUID.fromString("00000000-0000-0000-0000-0000000000a1"));
	private static final AgentId OTHER_BOT = new AgentId(UUID.fromString("00000000-0000-0000-0000-0000000000a2"));
	private static final String OPERATOR = "22222222-2222-4222-8222-222222222222";

	private WakeLimitVerification() {
	}

	public static int verify() {
		return verifyLimit() + verifyWake() + verifyOperatorRequestsSurviveAFlood();
	}

	private static int verifyLimit() {
		WakeLimit limit = new WakeLimit();
		for (int i = 0; i < WakeLimit.PER_PLAYER; i++) assertEquals(true, limit.allows(BOT, player(1), 1_000L + i), "an ordinary chat gets through");
		assertEquals(false, limit.allows(BOT, player(1), 2_000L), "one player cannot keep the bot busy");
		assertEquals("Rook has a lot of messages right now and will read this one later.", WakeLimit.waits("Rook"), "and is told so");
		assertEquals(true, limit.allows(BOT, player(2), 2_000L), "another player still gets through");
		assertEquals(true, limit.allows(OTHER_BOT, player(1), 2_000L), "each bot counts by itself");
		int through = 0;
		for (int i = 3; i < 13; i++) if (limit.allows(BOT, player(i), 3_000L)) through++;
		assertEquals(WakeLimit.PER_BOT - WakeLimit.PER_PLAYER - 1, through, "ten players together cannot either");
		assertEquals(true, limit.allows(BOT, player(1), 1_000L + WakeLimit.WINDOW_MS), "a minute later the first one gets through again");
		return WakeLimit.PER_PLAYER + 6;
	}

	private static int verifyWake() {
		assertEquals(true, ConversationWakePolicy.wakes(message(player(1), false, 1L, ConversationEvent.Wake.USUAL), false), "a whisper wakes the bot");
		assertEquals(false, ConversationWakePolicy.wakes(message(player(1), false, 1L, ConversationEvent.Wake.CONTEXT), false), "one over the limit waits");
		return 2;
	}

	private static int verifyOperatorRequestsSurviveAFlood() {
		ModelTaskAdoption.SpokenRequests spoken = new ModelTaskAdoption.SpokenRequests();
		spoken.record(message(OPERATOR, true, 1L, ConversationEvent.Wake.USUAL));
		for (long sequence = 2; sequence < 200; sequence++) spoken.record(message(player(1), false, sequence, ConversationEvent.Wake.USUAL));
		assertEquals(true, spoken.find(BOT, 1L).isPresent(), "other players' messages cannot push out the operator's request");
		assertEquals(Optional.empty(), spoken.find(BOT, 2L), "other players' messages stay bounded");
		spoken.consume(BOT, 1L);
		assertEquals(Optional.empty(), spoken.find(BOT, 1L), "an operator's request is still used once");
		return 3;
	}

	private static String player(int number) {
		return new UUID(0L, number).toString();
	}

	private static ConversationEvent message(String sourceId, boolean operator, long sequence, ConversationEvent.Wake wake) {
		return new ConversationEvent(BOT, sourceId, BOT.toString(), ConversationAudience.DIRECT, ConversationKind.PLAYER_MESSAGE,
				"go get iron", 3L, 1_000L, sequence, "minecraft:overworld", "", operator, wake);
	}
}
