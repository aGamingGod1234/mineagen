package dev.agaminggod.mineagen.server.bridge;

import static dev.agaminggod.mineagen.verification.Verify.assertEquals;
import com.google.gson.JsonObject;
import dev.agaminggod.mineagen.server.AgentChatReporter;
import dev.agaminggod.mineagen.server.AgentSavedData;
import dev.agaminggod.mineagen.server.AgentManager;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Field;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.TextColor;

/** The provider CLI notice: its agent_notice contract and chat form, delivery to idle and unknown agents, and replay to late joiners. */
public final class AgentNoticeVerification {
	private static final String MESSAGE =
			"Claude Code CLI is not installed on the server machine (no 'claude' found on PATH). "
					+ "Install it, sign in with 'claude auth login', then restart Minecraft and relaunch this agent.";

	private AgentNoticeVerification() {
	}

	public static void main(String[] args) {
		net.minecraft.SharedConstants.tryDetectVersion();
		net.minecraft.server.Bootstrap.bootStrap();
		int assertions = verify();
		System.out.println("Agent notice verification passed: " + assertions + " assertions");
	}

	public static int verify() {
		verifyStrictSchema();
		verifyChatPresentation();
		verifyNoticeIsAcceptedForIdleAndUnknownAgents();
		return 40;
	}

	private static void verifyStrictSchema() {
		MultiplexedServerBridge.AgentNotice decoded =
				MultiplexedServerBridge.decodeAgentNotice(noticePayload("error", "PROVIDER_CLI_MISSING", MESSAGE));
		assertEquals("error", decoded.severity(), "notice retains its severity");
		assertEquals("PROVIDER_CLI_MISSING", decoded.code(), "notice retains its reason code");
		assertEquals(MESSAGE, decoded.message(), "notice retains the player-facing message beyond 256 characters");
		assertEquals("warning", MultiplexedServerBridge.decodeAgentNotice(noticePayload("warning", "X", "m")).severity(),
				"warning notices are accepted");
		assertEquals("info", MultiplexedServerBridge.decodeAgentNotice(noticePayload("info", "X", "m")).severity(),
				"info notices are accepted");

		JsonObject extra = noticePayload("error", "PROVIDER_CLI_MISSING", MESSAGE);
		extra.addProperty("goalRevision", 3L);
		assertThrows(() -> MultiplexedServerBridge.decodeAgentNotice(extra), "notices reject unknown fields");
		assertThrows(() -> MultiplexedServerBridge.decodeAgentNotice(noticePayload("fatal", "X", "m")),
				"notices reject unknown severities");
		assertThrows(() -> MultiplexedServerBridge.decodeAgentNotice(noticePayload("error", "X", "x".repeat(2_049))),
				"notices reject messages beyond the wire bound");
		assertThrows(() -> MultiplexedServerBridge.decodeAgentNotice(noticePayload("error", "X", "line\nbreak")),
				"notices reject control characters");
		JsonObject missingCode = new JsonObject();
		missingCode.addProperty("severity", "error");
		missingCode.addProperty("message", "m");
		assertThrows(() -> MultiplexedServerBridge.decodeAgentNotice(missingCode), "notices require a reason code");
		JsonObject task = noticePayload("warning", "TASK_NOT_READ", "Please rephrase.");
		assertThrows(() -> MultiplexedServerBridge.decodeAgentNotice(task), "a refusal must name its request");
		task.addProperty("requestId", "0-0-0-0-1");
		assertThrows(() -> MultiplexedServerBridge.decodeAgentNotice(task), "a shortened UUID cannot match another request");
		task.addProperty("requestId", java.util.UUID.randomUUID().toString());
		task.addProperty("severity", "error");
		assertThrows(() -> MultiplexedServerBridge.decodeAgentNotice(task), "task refusals are warnings");
		task.addProperty("code", "PROVIDER_CLI_MISSING");
		assertThrows(() -> MultiplexedServerBridge.decodeAgentNotice(task), "ordinary notices cannot cancel tasks");
	}

	private static void verifyChatPresentation() {
		assertEquals(ChatFormatting.RED, AgentChatReporter.noticeColor("error"), "errors are shown in red");
		assertEquals(ChatFormatting.YELLOW, AgentChatReporter.noticeColor("warning"), "warnings are shown in yellow");
		assertEquals(ChatFormatting.GRAY, AgentChatReporter.noticeColor("info"), "information is shown in gray");
		Component line = AgentChatReporter.noticeLine("Claude Sonnet 5.5", "claude", "error", MESSAGE);
		assertEquals("[Claude Sonnet 5.5] " + MESSAGE, line.getString(), "chat line carries the agent prefix and message");
		assertEquals(TextColor.fromLegacyFormat(ChatFormatting.GOLD), line.getStyle().getColor(),
				"the prefix uses the provider colour");
		assertEquals(TextColor.fromLegacyFormat(ChatFormatting.RED), line.getSiblings().getFirst().getStyle().getColor(),
				"the body uses the severity colour");
		String details = "Claude Code CLI is installed at /home/exampleplayer/bin/claude but is not working: sample output";
		assertEquals("[Claude Sonnet 5.5] Claude Code CLI is installed at ~/bin/claude but is not working: sample output",
				AgentChatReporter.noticeFor(true, true, "Claude Sonnet 5.5", "claude", "error", "PROVIDER_ACCOUNT_PROBLEM", details).getString(),
				"an operator reads the reason without the machine user's name");
		assertEquals("[Claude Sonnet 5.5] The AI tool this agent uses needs an operator's attention.",
				AgentChatReporter.noticeFor(true, false, "Claude Sonnet 5.5", "claude", "error", "PROVIDER_ACCOUNT_PROBLEM", details).getString(),
				"another player reads only that an operator is needed");
		assertEquals("[Claude Sonnet 5.5] My AI can't answer right now. It says: Claude Code CLI is installed at ~/bin/claude but is not working: sample output.",
				AgentChatReporter.noticeFor(false, true, "Claude Sonnet 5.5", "claude", "error", "PROVIDER_ACCOUNT_PROBLEM", details).getString(),
				"a person who is an operator reads the reason without that name too");
		assertEquals("[Claude Sonnet 5.5] My AI can't answer right now.",
				AgentChatReporter.noticeFor(false, false, "Claude Sonnet 5.5", "claude", "warning", "PROVIDER_ACCOUNT_PROBLEM", details).getString(),
				"a person who is no operator reads none of it");
		String blocked = "Codex has no usage left right now. I'll carry on by myself when it's back.";
		assertEquals("[Ada] " + blocked, AgentChatReporter.noticeFor(false, true, "Ada", "codex", "warning", "PROVIDER_BLOCKED", blocked).getString(),
				"an operator reads why the bot stands still, as written");
		assertEquals("[Ada] My AI can't answer right now.", AgentChatReporter.noticeFor(false, false, "Ada", "codex", "warning", "PROVIDER_BLOCKED", blocked).getString(),
				"another player reads that it can't answer");
	}

	private static void verifyNoticeIsAcceptedForIdleAndUnknownAgents() {
		MultiplexedServerBridge bridge = null;
		Path secretFile = null;
		try {
			String secret = "0123456789abcdef0123456789abcdef";
			secretFile = Files.createTempFile("mineagen-agent-notice-", ".txt");
			Files.writeString(secretFile, secret);
			AgentManager manager = uninitializedManager();
			var record = manager.registry().create("gpt-5.6-luna", "high", Optional.of("NoticeAgent"), 1_000L);
			bridge = new MultiplexedServerBridge(manager, 0, secretFile);
			List<MultiplexedServerBridge.AcceptedAgentNotice> accepted = new ArrayList<>();
			bridge.setAgentNoticeHookForVerification(accepted::add);
			bridge.start();
			BridgeEnvelopeCodec codec = new BridgeEnvelopeCodec();
			try (Socket socket = new Socket(MultiplexedServerBridge.LOOPBACK_HOST, bridge.boundPortForVerification());
				 BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
				socket.setSoTimeout(1_000);
				sendHello(socket, reader, codec, secret, "hello-agent-notice");
				BridgeEnvelope helloAck = codec.decode(reader.readLine());
				assertEquals("hello_ack", helloAck.type(), "notice fixture authenticates");

				// The agent is idle (no goal revision), which is exactly when agent_error would be dropped.
				send(socket, codec, new BridgeEnvelope(
						2, helloAck.serverInstanceId(), record.agentId().toString(), "agent_notice", "agent-notice-1",
						noticePayload("error", "PROVIDER_CLI_MISSING", MESSAGE)
				));
				send(socket, codec, new BridgeEnvelope(
						2, helloAck.serverInstanceId(), UUID.randomUUID().toString(), "agent_notice", "agent-notice-2",
						noticePayload("warning", "PROVIDER_CLI_UNAUTHENTICATED", "unknown agent is logged only")
				));
				send(socket, codec, new BridgeEnvelope(
						2, helloAck.serverInstanceId(), record.agentId().toString(), "agent_notice", "agent-notice-3",
						noticePayload("warning", "PROVIDER_ACCOUNT_PROBLEM", "a passing problem")
				));
				send(socket, codec, new BridgeEnvelope(
						2, helloAck.serverInstanceId(), "server", "heartbeat", "agent-notice-heartbeat", new JsonObject()
				));
				BridgeEnvelope response = MultiplexedServerBridgeVerification.pollBridgeResponse(bridge, socket, reader, codec);
				assertEquals("heartbeat", response.type(), "agent notices preserve the authenticated session");
				// Server tasks swallow RuntimeExceptions, so the heartbeat alone cannot prove delivery.
				assertEquals(3, accepted.size(), "all notices reached the reporter path before the heartbeat");
				assertEquals(record.agentId(), accepted.get(0).agentId(), "the idle agent notice is attributed to its agent");
				assertEquals(true, accepted.get(0).known(), "the idle agent is resolved from the registry");
				assertEquals("PROVIDER_CLI_MISSING", accepted.get(0).notice().code(), "the idle agent notice keeps its code");
				assertEquals(MESSAGE, accepted.get(0).notice().message(), "the idle agent notice keeps its message");
				assertEquals(false, accepted.get(1).known(), "an unknown agent is accepted and logged only");
				// The third, a warning, must neither be replayed nor hide the error that still stands.
				String prefix = "[" + manager.displayName(record) + "] ";
				List<Component> replay = bridge.pendingAgentNoticeLines(true, true);
				assertEquals(1, replay.size(), "only notices for registered agents are replayed to late joiners");
				assertEquals(prefix + MESSAGE, replay.getFirst().getString(), "a joining bot with rights reads the notice's exact words");
				assertEquals(prefix + "The AI tool this agent uses needs an operator's attention.",
						bridge.pendingAgentNoticeLines(true, false).getFirst().getString(), "a joining bot without rights reads the exact line for others");
				assertEquals(prefix + "I need you: Codex isn't installed on the computer running this world."
						+ " Install it there and sign in, then restart Minecraft there too.",
						bridge.pendingAgentNoticeLines(false, true).getFirst().getString(), "a joining operator reads the reason in plain words");
				List<Component> others = bridge.pendingAgentNoticeLines(false, false);
				assertEquals(1, others.size(), "another player who joins later still learns of the problem");
				assertEquals(prefix + "I can't think right now. An operator needs to take a look.",
						others.getFirst().getString(), "another player who joins later gets no reason either");
			}
		} catch (AssertionError error) {
			throw error;
		} catch (Exception exception) {
			throw new AssertionError("agent notice verification failed", exception);
		} finally {
			if (bridge != null) bridge.close();
			if (secretFile != null) {
				try {
					Files.deleteIfExists(secretFile);
				} catch (java.io.IOException exception) {
					throw new AssertionError("could not remove temporary notice secret", exception);
				}
			}
		}
	}

	private static void send(Socket socket, BridgeEnvelopeCodec codec, BridgeEnvelope envelope) throws Exception {
		socket.getOutputStream().write(codec.encode(envelope).getBytes(StandardCharsets.UTF_8));
		socket.getOutputStream().flush();
	}

	private static JsonObject noticePayload(String severity, String code, String message) {
		JsonObject payload = new JsonObject();
		payload.addProperty("severity", severity);
		payload.addProperty("code", code);
		payload.addProperty("message", message);
		return payload;
	}

	private static AgentManager uninitializedManager() {
		try {
			Field field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
			field.setAccessible(true);
			sun.misc.Unsafe unsafe = (sun.misc.Unsafe) field.get(null);
			AgentManager manager = (AgentManager) unsafe.allocateInstance(AgentManager.class);
			Field savedData = AgentManager.class.getDeclaredField("savedData");
			unsafe.putObject(manager, unsafe.objectFieldOffset(savedData), new AgentSavedData());
			Field pendingRegistrations = AgentManager.class.getDeclaredField("pendingAgentRegistrations");
			unsafe.putObject(manager, unsafe.objectFieldOffset(pendingRegistrations), ConcurrentHashMap.newKeySet());
			return manager;
		} catch (ReflectiveOperationException exception) {
			throw new AssertionError("could not allocate notice-only manager", exception);
		}
	}

	private static void sendHello(Socket socket, BufferedReader reader, BridgeEnvelopeCodec codec, String secret, String messageId)
			throws Exception {
		String clientNonce = Base64.getUrlEncoder().withoutPadding().encodeToString(
				MessageDigest.getInstance("SHA-256").digest(messageId.getBytes(StandardCharsets.UTF_8))
		);
		JsonObject challenge = new JsonObject();
		challenge.addProperty("clientNonce", clientNonce);
		send(socket, codec, new BridgeEnvelope(2, "pending", "server", "auth_challenge", messageId + "-challenge", challenge));
		BridgeEnvelope response = codec.decode(reader.readLine());
		String serverNonce = response.payload().get("serverNonce").getAsString();
		JsonObject hello = new JsonObject();
		hello.addProperty("replyTo", response.messageId());
		hello.addProperty("clientNonce", clientNonce);
		hello.addProperty("serverNonce", serverNonce);
		hello.addProperty("proof", MultiplexedServerBridge.authenticationProof(
				secret, "coordinator", clientNonce, serverNonce, response.serverInstanceId(), null
		));
		send(socket, codec, new BridgeEnvelope(2, response.serverInstanceId(), "server", "hello", messageId, hello));
	}

	private static void assertThrows(Runnable action, String label) {
		try {
			action.run();
		} catch (BridgeProtocolException exception) {
			return;
		}
		throw new AssertionError(label);
	}
}
