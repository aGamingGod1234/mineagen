package dev.agaminggod.mineagen.server;

import dev.agaminggod.mineagen.server.perception.PlayerObservationEvents;
import dev.agaminggod.mineagen.agent.AgentRecord;
import dev.agaminggod.mineagen.server.runtime.ServerActionRequest;
import dev.agaminggod.mineagen.server.runtime.ServerActionResult;
import dev.agaminggod.mineagen.agent.goal.GoalEvidence;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.server.MinecraftServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class AgentChatReporter {
	public static final Set<String> NOTICE_SEVERITIES = Set.of("error", "warning", "info");
	public static final int MAX_NOTICE_LENGTH = 2_048;
	private static final Logger LOGGER = LoggerFactory.getLogger(AgentChatReporter.class);
	private static final java.util.Map<MinecraftServer, AgentFeedPolicy> FEEDS = WorldMemory.perWorld(java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>()));

	private static AgentFeedPolicy feed(AgentManager manager) { return feed(manager.server()); }

	private static AgentFeedPolicy feed(MinecraftServer server) {
		if (!server.isSameThread()) throw new IllegalStateException("Feed state requires the server thread");
		return FEEDS.computeIfAbsent(server, ignored -> new AgentFeedPolicy());
	}

	private static boolean defer(MinecraftServer server, Runnable task) {
		if (server == null) return true;
		if (server.isSameThread()) return false;
		server.execute(task);
		return true;
	}

	/** Feed sends pass through the same packet hook, so exclude them from vanilla overlay protection. */
	public static void observeOverlay(net.minecraft.server.level.ServerPlayer player, net.minecraft.network.protocol.Packet<?> packet) {
		boolean overlay = packet instanceof net.minecraft.network.protocol.game.ClientboundSetActionBarTextPacket
				|| packet instanceof net.minecraft.network.protocol.game.ClientboundSystemChatPacket chat && chat.overlay();
		if (!overlay || player instanceof carpet.patches.EntityPlayerMPFake) return;
		MinecraftServer server = player.level().getServer();
		if (defer(server, () -> observeOverlay(player, packet))) return;
		AgentFeedPolicy feed = feed(server);
		if (!feed.sendingOverlay) feed.externalOverlay(player.getUUID().toString(), System.currentTimeMillis());
	}

	/** A single shared action bar keeps simultaneous agents from overwriting each other. */
	static void tick(AgentManager manager) {
		MinecraftServer server = manager.server();
		if (defer(server, () -> tick(manager))) return;
		if (server.getTickCount() % 10 != 0) return;
		AgentFeedPolicy feed = feed(manager);
		long now = System.currentTimeMillis();
		java.util.Set<String> ids = new java.util.HashSet<>();
		java.util.Set<java.util.UUID> agentPlayers = new java.util.HashSet<>();
		java.util.List<Component> statuses = new java.util.ArrayList<>();
		for (AgentRecord record : manager.records().stream().sorted(java.util.Comparator.comparing(record -> record.agentId().toString())).toList()) {
			String id = record.agentId().toString();
			ids.add(id);
			record.entityUuid().ifPresent(agentPlayers::add);
			manager.findAgentPlayer(record.agentId()).ifPresent(player -> {
				for (String warning : feed.danger(id, player.getHealth(), player.getFoodData().getFoodLevel(), player.isAlive())) {
					boolean hurt = warning.startsWith("Health");
					report(manager, record, warning, ChatFormatting.RED,
							hurt ? AgentVoice.health(player.getHealth()) : AgentVoice.hungry(), AgentVoice.REDSTONE);
				}
				feed.body(id, player.getX(), player.getY(), player.getZ(), now);
				if (server.getTickCount() % 20 == 0) {
					java.util.Map<String, Integer> inventory = new java.util.HashMap<>();
					int pack = 0;
					for (int slot = 0; slot < player.getInventory().getContainerSize(); slot++) {
						var stack = player.getInventory().getItem(slot);
						if (stack.isEmpty()) continue;
						String item = net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
						inventory.merge(item, stack.getCount(), Integer::sum);
						pack = 31 * pack + (slot + 1) * (item.hashCode() * 31 + stack.getCount());
					}
					feed.pack(id, pack, now);
					for (String item : feed.items(id, inventory.keySet())) {
						report(manager, record, "Obtained " + item.substring(item.indexOf(':') + 1).replace('_', ' ') + ".", ChatFormatting.GREEN,
								AgentVoice.got(item, inventory.get(item)), AgentVoice.EMERALD);
					}
					String dimension = feed.dimension(id, player.level().dimension().identifier().toString());
					if (dimension != null) {
						String place = switch (dimension) {
							case "minecraft:the_nether" -> "the Nether";
							case "minecraft:the_end" -> "the End";
							case "minecraft:overworld" -> "the Overworld";
							default -> dimension.substring(dimension.indexOf(':') + 1).replace('_', ' ');
						};
						report(manager, record, "Entered " + place + ".", ChatFormatting.LIGHT_PURPLE, AgentVoice.entered(dimension), AgentVoice.CHALK);
					}
				}
				// Between actions the server holds the agent in STARTING until the next command: the model is deciding then too.
				boolean planning = record.state() == dev.agaminggod.mineagen.agent.AgentLifecycleState.PLANNING
						|| record.state() == dev.agaminggod.mineagen.agent.AgentLifecycleState.STARTING;
				String status = feed.line(id, stepLine(server, record), planning, AgentServerRuntime.awaitingConfirmation(server, record.agentId()), now);
				if (manager.automaticProgress(record.agentId()) && record.state().isActive() && player.isAlive() && !status.isBlank()) {
					statuses.add(voiceLine(manager.displayName(record), status, AgentVoice.CHALK));
				}
			});
		}
		feed.retain(ids);
		java.util.Set<String> viewers = new java.util.HashSet<>();
		for (var viewer : server.getPlayerList().getPlayers()) viewers.add(viewer.getUUID().toString());
		feed.retainViewers(viewers);
		if (statuses.isEmpty()) return;
		MutableComponent line = Component.empty();
		for (int index : AgentFeedPolicy.statusIndices(statuses.size(), now)) {
			if (!line.getString().isEmpty()) line.append(Component.literal("  |  ").withStyle(ChatFormatting.DARK_GRAY));
			line.append(statuses.get(index));
		}
		for (var viewer : server.getPlayerList().getPlayers()) {
			boolean agentBody = agentPlayers.contains(viewer.getUUID()) || viewer instanceof carpet.patches.EntityPlayerMPFake;
			boolean operatorOrOwner = GoalControl.mayControl(viewer.createCommandSourceStack())
					|| server.isSingleplayerOwner(new net.minecraft.server.players.NameAndId(viewer.getGameProfile()));
			if (feed.overlay(viewer.getUUID().toString(), operatorOrOwner, agentBody, line.getString(), now)) {
				feed.sendingOverlay = true;
				try { viewer.sendSystemMessage(line, true); }
				finally { feed.sendingOverlay = false; }
			}
		}
	}

	private AgentChatReporter() {
	}

	/**
	 * The coordinator's step line for the action bar. Model-written, so it passes chat's credential filter (a replaced line
	 * is dropped); no goal-prompt check, since only operators and the owner see the bar.
	 */
	static String stepLine(MinecraftServer server, AgentRecord record) {
		String step = AgentServerRuntime.stepStatus(server, record.agentId());
		if (step == null || step.isBlank()) return null;
		String safe = AgentChatSanitizer.sanitizeMessage(step);
		return safe.endsWith("redacted.") || safe.equals("Technical details hidden.") || safe.equals("No details.") ? null : safe;
	}

	/** What a player who cannot control agents reads when an agent cannot think: the reason names the server's tools and folders. */
	private static final String NOTICE_FOR_OTHERS = "The AI tool this agent uses needs an operator's attention.";
	/** The coordinator's fixed lines on what was said to the bot and lost, with nothing of the server in them: everyone reads them as written. */
	private static final Set<String> LOST_WORDS = Set.of("MESSAGES_NOT_TAKEN", "ORDER_UNREADABLE", "QUEUE_UNREADABLE", "TASK_NOT_READ");

	/**
	 * Always reaches chat, bypassing progress and reason-code filters: it says why an agent cannot think at all. Only
	 * those who can control agents read the reason.
	 */
	public static void notice(AgentManager manager, AgentRecord record, String severity, String code, String message) {
		notice(manager, record, severity, code, message, noticeForOthers(code, message), record == null ? null
				: programTrouble(manager.displayName(record), record.profile().provider(), severity, code, message));
	}

	static String noticeForOthers(String code, String message) {
		return LOST_WORDS.contains(code) ? message : NOTICE_FOR_OTHERS;
	}

	private static void notice(AgentManager manager, AgentRecord record, String severity, String code, String message, String forOthers, ForPeople people) {
		Objects.requireNonNull(manager, "manager must not be null");
		if (manager.server() != null && defer(manager.server(), () -> notice(manager, record, severity, code, message, forOthers, people))) return;
		String level = NOTICE_SEVERITIES.contains(severity) ? severity : "info";
		String body = readableNotice(message);
		if (record == null) {
			log(level, "[agent notice] " + code + ": " + body);
			return;
		}
		String displayName = manager.displayName(record);
		log(level, "[" + displayName + "] " + code + ": " + body);
		if (manager.server() == null) return;
		try {
			tell(manager, record, level, body, forOthers, people);
		} catch (RuntimeException exception) {
			LOGGER.warn("Could not broadcast agent notice {} for {}", code, record.agentId(), exception);
		}
	}

	/** What people read in place of a notice's exact words: those who can control agents, and everyone else. */
	private record ForPeople(Component operators, Component others) { }

	/** The reason an agent cannot go on, in its own voice. Only those who can control agents read the reason itself. */
	private static ForPeople needsYou(AgentManager manager, AgentRecord record, String reasonCode, String message, String forOthers) {
		String name = manager.displayName(record);
		return new ForPeople(voiceLine(name, AgentVoice.needsYou(reasonCode, withoutHomeFolders(message)), AgentVoice.REDSTONE),
				voiceLine(name, forOthers, AgentVoice.REDSTONE));
	}

	/**
	 * Each player online reads the line for them. A bot gets the exact words, since its model can look them up later: the
	 * reason when the bot may control agents, forOthers when not.
	 */
	private static void tell(AgentManager manager, AgentRecord record, String severity, String reason, String forOthers, ForPeople people) {
		for (var player : manager.server().getPlayerList().getPlayers()) {
			boolean canControl = GoalControl.mayControl(player.createCommandSourceStack());
			Component line = player instanceof carpet.patches.EntityPlayerMPFake
					? lineFor(canControl, manager.displayName(record), record.profile().provider(), severity, reason, forOthers)
					: canControl ? people.operators() : people.others();
			PlayerObservationEvents.activityLine(line, player::sendSystemMessage);
		}
	}

	/** The AI program behind an agent can't be used, or what people said to it was lost: that is for everyone. */
	private static ForPeople programTrouble(String displayName, String provider, String severity, String code, String message) {
		if (LOST_WORDS.contains(code)) {
			Component line = voiceLine(displayName, readableNotice(message), severity.equals("error") ? AgentVoice.REDSTONE : AgentVoice.LANTERN);
			return new ForPeople(line, line);
		}
		int color = severity.equals("error") ? AgentVoice.REDSTONE : AgentVoice.LANTERN;
		// The coordinator wrote this line for people: why the AI refuses, and whether it passes by itself.
		if (code.equals("PROVIDER_BLOCKED")) return new ForPeople(voiceLine(displayName, withoutHomeFolders(readableNotice(message)), color), voiceLine(displayName, AgentVoice.NO_ANSWER, color));
		boolean account = code.equals("PROVIDER_ACCOUNT_PROBLEM");
		return new ForPeople(voiceLine(displayName, account ? AgentVoice.accountTrouble(withoutHomeFolders(readableNotice(message)))
						: AgentVoice.programTrouble(code, provider), color),
				voiceLine(displayName, account ? AgentVoice.NO_ANSWER : AgentVoice.CANNOT_THINK, color));
	}

	/** One player's line for a notice on joining, the same one {@link #tell} gives those who are online. */
	public static Component noticeFor(boolean bot, boolean canControl, String displayName, String provider, String severity, String code, String message) {
		if (bot) return lineFor(canControl, displayName, provider, severity, message, noticeForOthers(code, message));
		ForPeople people = programTrouble(displayName, provider, severity, code, message);
		return canControl ? people.operators() : people.others();
	}

	/** Home folders name the machine's user, so nobody's line has them. */
	private static String withoutHomeFolders(String reason) {
		return dev.agaminggod.mineagen.control.AgentControlRedaction.redactText(reason, MAX_NOTICE_LENGTH);
	}

	private static Component lineFor(boolean canControl, String displayName, String provider, String severity, String reason, String forOthers) {
		return noticeLine(displayName, provider, severity, canControl ? withoutHomeFolders(reason) : forOthers);
	}

	public static Component noticeLine(String displayName, String provider, String severity, String message) {
		MutableComponent prefix = Component.literal("[" + displayName + "]").withStyle(familyColor(provider));
		MutableComponent body = Component.literal(" " + message).withStyle(noticeColor(severity));
		return prefix.append(body);
	}

	public static ChatFormatting noticeColor(String severity) {
		return switch (severity) {
			case "error" -> ChatFormatting.RED;
			case "warning" -> ChatFormatting.YELLOW;
			default -> ChatFormatting.GRAY;
		};
	}

	private static void log(String severity, String text) {
		if ("info".equals(severity)) LOGGER.info(text);
		else LOGGER.warn(text);
	}

	private static String readableNotice(String message) {
		if (message == null || message.isBlank()) return "No details.";
		String compact = message.replace('\n', ' ').replace('\r', ' ').trim();
		return compact.length() <= MAX_NOTICE_LENGTH ? compact : compact.substring(0, MAX_NOTICE_LENGTH - 3) + "...";
	}

	public static void planning(AgentManager manager, AgentRecord record) {
		// Public agent summaries describe intent. Generic planner state stays in the control center.
	}

	public static void stillPlanning(AgentManager manager, AgentRecord record) {
		// Periodic planner heartbeats do not belong in player chat; tick() shows "Thinking, N seconds so far" on the action bar.
	}

	public static void acting(AgentManager manager, AgentRecord record, ServerActionRequest request) {
		if (defer(manager.server(), () -> acting(manager, record, request))) return;
		// Speech can run alongside a body action and must not replace its status.
		if (request.type() != dev.agaminggod.mineagen.protocol.ActionType.CHAT) {
			feed(manager).acting(record.agentId().toString(), request.actionId(), AgentVoice.doing(request.type(), request.arguments(), targetBlock(manager, record, request)), System.currentTimeMillis());
		}
	}

	/** The id of the block a job works on, for the action bar only; "" when it names none, or its chunk isn't there: never wait for one here. */
	private static String targetBlock(AgentManager manager, AgentRecord record, ServerActionRequest request) {
		switch (request.type()) {
			case MINE_VEIN, BREAK_BLOCK, INTERACT_BLOCK -> { }
			default -> { return ""; }
		}
		var arguments = request.arguments();
		try {
			if (!arguments.has("x") || !arguments.has("y") || !arguments.has("z")) return "";
			var position = net.minecraft.core.BlockPos.containing(arguments.get("x").getAsDouble(), arguments.get("y").getAsDouble(), arguments.get("z").getAsDouble());
			var player = manager.findAgentPlayer(record.agentId()).orElse(null);
			var chunk = player == null ? null : player.level().getChunkSource().getChunkNow(position.getX() >> 4, position.getZ() >> 4);
			var state = chunk == null ? null : chunk.getBlockState(position);
			return state == null || state.isAir() ? "" : net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
		} catch (RuntimeException notABlock) {
			return "";
		}
	}

	public static void decision(AgentManager manager, AgentRecord record, String summary) {
		if (defer(manager.server(), () -> decision(manager, record, summary))) return;
		if (summary == null || summary.isBlank() || summary.equals("Plan accepted.")) return;
		if (manager.records().stream().noneMatch(current -> current.agentId().equals(record.agentId()) && current.goalRevision() == record.goalRevision())) return;
		String safe = AgentChatSanitizer.sanitizeMessage(record, summary);
		if (safe.endsWith("redacted.") || safe.equals("Technical details hidden.") || safe.equals("No details.")) return;
		if (!manager.automaticProgress(record.agentId())) return;
		if (!feed(manager).decision(record.agentId().toString(), record.goalRevision(), safe)) return;
		report(manager, record, safe, ChatFormatting.WHITE, AgentVoice.step(safe), AgentVoice.CHALK);
	}

	public static void result(AgentManager manager, AgentRecord record, ServerActionResult result) {
		if (defer(manager.server(), () -> result(manager, record, result))) return;
		AgentFeedPolicy feed = feed(manager);
		feed.result(record.agentId().toString(), result.actionId(), result.state() == dev.agaminggod.mineagen.server.runtime.ServerActionState.SUCCEEDED, System.currentTimeMillis());
		AgentActivityPresentation.result(result)
				.filter(message -> feed.problem(record.agentId().toString(), result.reasonCode(), message, System.currentTimeMillis()))
				.ifPresent(message -> report(manager, record, message, ChatFormatting.RED,
						AgentVoice.problem(result), AgentVoice.LANTERN));
	}

	public static void goalVerified(AgentManager manager, AgentRecord record, java.util.List<GoalEvidence.Fact> facts) {
		if (defer(manager.server(), () -> goalVerified(manager, record, facts))) return;
		GoalEvidence.Fact fact = firstFact(facts, true);
		String detail = fact == null ? "server-observed requirements satisfied" : fact.expectedValue();
		report(manager, record, "Goal verified: " + detail + ".", ChatFormatting.GREEN, AgentVoice.done(facts), AgentVoice.EMERALD);
	}

	public static void goalNotComplete(AgentManager manager, AgentRecord record, java.util.List<GoalEvidence.Fact> facts) {
		if (defer(manager.server(), () -> goalNotComplete(manager, record, facts))) return;
		report(manager, record, AgentActivityPresentation.goalNotComplete(facts), ChatFormatting.YELLOW,
				AgentVoice.notDone(facts, commandName(record)), AgentVoice.LANTERN);
	}

	private static GoalEvidence.Fact firstFact(java.util.List<GoalEvidence.Fact> facts, boolean fallbackToFirst) {
		if (facts == null || facts.isEmpty()) return null;
		return facts.stream().filter(fact -> !fact.satisfied()).findFirst()
				.orElse(fallbackToFirst ? facts.getFirst() : null);
	}

	public static void failed(AgentManager manager, AgentRecord record, String reasonCode, String error) {
		if (defer(manager.server(), () -> failed(manager, record, reasonCode, error))) return;
		String safe = AgentChatSanitizer.sanitizeMessage(record, error == null ? "" : error);
		String message = failureMessage(reasonCode, safe);
		if (AgentFeedPolicy.severe(reasonCode)) {
			notice(manager, record, "error", reasonCode, message, NOTICE_FOR_OTHERS, needsYou(manager, record, reasonCode, message, AgentVoice.CANNOT_THINK));
			return;
		}
		AgentFeedPolicy.problem("continue", reasonCode, "")
				.filter(ignored -> feed(manager).problem(record.agentId().toString(), message, System.currentTimeMillis()))
				.filter(ignored -> manager.automaticProgress(record.agentId()))
				// The text is the coordinator's own and can name the server's settings; everyone else reads the plain reason.
				.ifPresent(ignored -> {
					log("error", "[" + manager.displayName(record) + "] " + reasonCode + ": " + message);
					String plain = failureMessage(reasonCode, "");
					tell(manager, record, "error", message, plain, needsYou(manager, record, reasonCode, message, AgentVoice.trouble(reasonCode, plain)));
				});
	}

	static String failureMessage(String reasonCode, String safeError) {
		if (safeError != null && !safeError.isBlank() && !safeError.endsWith("redacted.")
				&& !safeError.equals("Technical details hidden.") && !safeError.equals("No details.")) {
			String shortReason = safeError.replaceAll("\\s+", " ").strip();
			if (shortReason.length() > 160) shortReason = shortReason.substring(0, 157) + "...";
			return "Can't continue: " + shortReason;
		}
		return "Can't continue: " + AgentFeedPolicy.plainReason(AgentFeedPolicy.normalize(reasonCode)) + ".";
	}

	public static void disconnected(AgentManager manager, AgentRecord record) {
		if (defer(manager.server(), () -> disconnected(manager, record))) return;
		Component away = Component.literal(manager.displayName(record) + " is away: its AI can't be reached.").withColor(AgentVoice.REDSTONE);
		notice(manager, record, "error", "DISCONNECTED", "Connection lost. Reconnect the coordinator, then resume or restart this task.", "Connection lost.",
				new ForPeople(away, away));
	}

	private static void report(
			AgentManager manager,
			AgentRecord record,
			String message,
			ChatFormatting messageColor,
			String forPeople,
			int peopleColor
	) {
		if (!manager.automaticProgress(record.agentId())) return;
		MutableComponent prefix = Component.literal("[" + manager.displayName(record) + "]")
				.withStyle(familyColor(record.profile().provider()));
		MutableComponent body = Component.literal(" " + (message == null || message.isBlank() ? "No details." : message))
				.withStyle(messageColor);
		Component line = prefix.append(body);
		broadcast(manager.server().getPlayerList(), line, voiceLine(manager.displayName(record), forPeople, peopleColor));
	}

	private static Component voiceLine(String displayName, String text, int color) {
		return Component.literal("[" + displayName + "]").withColor(AgentVoice.ASH).append(Component.literal(" " + text).withColor(color));
	}

	/** The name /mineagen accepts for this agent; the one above its head may hold a space or a dot, which it doesn't. */
	private static String commandName(AgentRecord record) {
		return record.profile().userName().orElse(record.agentId().shortValue());
	}

	/**
	 * One chat line for two kinds of reader. The console and every bot get {@code exact}: bots keep it in the events their
	 * model can look up, so rewording it would change what the AI reads. People get {@code forPeople}.
	 */
	static void broadcast(net.minecraft.server.players.PlayerList players, Component exact, Component forPeople) {
		PlayerObservationEvents.activityLine(exact, line -> players.broadcastSystemMessage(line,
				player -> player instanceof carpet.patches.EntityPlayerMPFake ? line : forPeople, false));
	}

	private static ChatFormatting familyColor(String provider) {
		return switch (provider.toLowerCase(Locale.ROOT)) {
			case "codex" -> ChatFormatting.AQUA;
			case "claude" -> ChatFormatting.GOLD;
			default -> ChatFormatting.WHITE;
		};
	}

}
