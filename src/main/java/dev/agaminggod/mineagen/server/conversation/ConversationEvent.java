package dev.agaminggod.mineagen.server.conversation;

import dev.agaminggod.mineagen.agent.AgentDomainException;
import dev.agaminggod.mineagen.agent.AgentId;
import java.util.Objects;

public record ConversationEvent(
		AgentId agentId,
		String sourceId,
		String recipientId,
		ConversationAudience audience,
		ConversationKind kind,
		String text,
		long goalRevision,
		long observedAtEpochMs,
		long sequence,
		String dimensionId,
		String sourceName,
		boolean operator,
		Wake wake
) {
	/** USUAL: the wake rule for its kind of message; CONTEXT: it waits for the bot's next turn. */
	public enum Wake { USUAL, CONTEXT }

	public static final int MAX_TEXT_CODE_POINTS = 512;
	public static final int MAX_ID_CODE_POINTS = 128;

	public ConversationEvent(AgentId agentId, String sourceId, String recipientId, ConversationAudience audience,
			ConversationKind kind, String text, long goalRevision, long observedAtEpochMs, long sequence, String dimensionId) {
		this(agentId, sourceId, recipientId, audience, kind, text, goalRevision, observedAtEpochMs, sequence, dimensionId, "", false);
	}

	public ConversationEvent(AgentId agentId, String sourceId, String recipientId, ConversationAudience audience,
			ConversationKind kind, String text, long goalRevision, long observedAtEpochMs, long sequence, String dimensionId,
			String sourceName, boolean operator) {
		this(agentId, sourceId, recipientId, audience, kind, text, goalRevision, observedAtEpochMs, sequence, dimensionId,
				sourceName, operator, Wake.USUAL);
	}

	public ConversationEvent {
		Objects.requireNonNull(wake, "wake must not be null");
		sourceName = boundedIdentifier(sourceName, "sourceName", true);
		Objects.requireNonNull(agentId, "agentId must not be null");
		sourceId = boundedIdentifier(sourceId, "sourceId", false);
		recipientId = boundedIdentifier(recipientId, "recipientId", true);
		Objects.requireNonNull(audience, "audience must not be null");
		Objects.requireNonNull(kind, "kind must not be null");
		text = boundedText(text);
		if (audience == ConversationAudience.DIRECT && recipientId.isEmpty()) {
			throw new AgentDomainException("MISSING_RECIPIENT", "Direct conversations require a recipient");
		}
		if (goalRevision < 0L) throw new AgentDomainException("INVALID_REVISION", "goalRevision must not be negative");
		if (observedAtEpochMs <= 0L) throw new AgentDomainException("INVALID_CONVERSATION_TIME", "observedAtEpochMs must be positive");
		if (sequence < 0L) throw new AgentDomainException("INVALID_CONVERSATION_SEQUENCE", "sequence must not be negative");
		dimensionId = boundedIdentifier(dimensionId, "dimensionId", false);
	}

	private static String boundedIdentifier(String value, String field, boolean allowEmpty) {
		if (value == null) {
			if (allowEmpty) return "";
			throw new AgentDomainException("INVALID_CONVERSATION_ID", field + " must not be null");
		}
		String normalized = stripBlank(value);
		if (!allowEmpty && normalized.isEmpty()) {
			throw new AgentDomainException("INVALID_CONVERSATION_ID", field + " must not be blank");
		}
		if (normalized.codePointCount(0, normalized.length()) > MAX_ID_CODE_POINTS) {
			throw new AgentDomainException("CONVERSATION_ID_TOO_LONG", field + " exceeds " + MAX_ID_CODE_POINTS + " code points");
		}
		return normalized;
	}

	private static String boundedText(String value) {
		if (value == null) throw new AgentDomainException("CONVERSATION_EMPTY", "Conversation text must not be null");
		String normalized = stripBlank(value);
		if (normalized.isEmpty()) throw new AgentDomainException("CONVERSATION_EMPTY", "Conversation text must not be blank");
		int count = normalized.codePointCount(0, normalized.length());
		if (count <= MAX_TEXT_CODE_POINTS) return normalized;
		return normalized.substring(0, normalized.offsetByCodePoints(0, MAX_TEXT_CODE_POINTS));
	}

	/** Text without the blank characters at either end; empty when nobody said anything a conversation can carry. */
	public static String stripBlank(String value) {
		int start = 0;
		int end = value.length();
		while (start < end && isBlank(value.codePointAt(start))) start += Character.charCount(value.codePointAt(start));
		while (end > start && isBlank(value.codePointBefore(end))) end -= Character.charCount(value.codePointBefore(end));
		return value.substring(start, end);
	}

	/** The same blank characters as protocol-v2.mjs's BLANK_CONVERSATION_TEXT, so neither side accepts what the other refuses. */
	static boolean isBlank(int codePoint) {
		return Character.isWhitespace(codePoint) || Character.isSpaceChar(codePoint) || codePoint == 0xFEFF;
	}
}
