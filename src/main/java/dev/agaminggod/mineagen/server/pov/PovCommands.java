package dev.agaminggod.mineagen.server.pov;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.exceptions.DynamicCommandExceptionType;
import dev.agaminggod.mineagen.agent.AgentDomainException;
import dev.agaminggod.mineagen.agent.AgentRecord;
import dev.agaminggod.mineagen.control.AgentControlCommandBuilder;
import dev.agaminggod.mineagen.pov.PovMode;
import dev.agaminggod.mineagen.pov.PovStopPayload;
import dev.agaminggod.mineagen.server.AgentManager;
import dev.agaminggod.mineagen.server.CommandVoice;
import dev.agaminggod.mineagen.server.GoalControl;
import java.util.function.Predicate;
import java.util.function.Supplier;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * /mineagen spectate|takeover {@code <agent> [start|stop]}. A bare {@code exit} or {@code stop} is read from the agent
 * argument so suggestions list only agent names; an agent with such a name stays reachable by its id.
 */
public final class PovCommands {
	static final String ARGUMENT_AGENT = "agent";
	private static final Logger LOGGER = LoggerFactory.getLogger(PovCommands.class);
	private static final DynamicCommandExceptionType COMMAND_FAILURE = new DynamicCommandExceptionType(
			message -> Component.literal(String.valueOf(message))
	);

	private PovCommands() {
	}

	public static LiteralArgumentBuilder<CommandSourceStack> command(String literal, PovMode mode,
			Supplier<RequiredArgumentBuilder<CommandSourceStack, String>> agentArgument) {
		return grammar(literal, agentArgument, GoalControl::mayControl,
				context -> start(context, mode), context -> exitAgent(context, mode), PovCommands::exit);
	}

	/** Generic in the source type so it can be verified without a server. */
	static <S> LiteralArgumentBuilder<S> grammar(String literal, Supplier<RequiredArgumentBuilder<S, String>> agentArgument,
			Predicate<S> permission, Command<S> start, Command<S> exitAgent, Command<S> exitAny) {
		Command<S> startOrExit = context -> isExitWord(StringArgumentType.getString(context, ARGUMENT_AGENT))
				? exitAny.run(context) : start.run(context);
		return LiteralArgumentBuilder.<S>literal(literal)
				.requires(permission)
				.then(agentArgument.get()
						.executes(startOrExit)
						.then(LiteralArgumentBuilder.<S>literal("start").executes(start))
						.then(LiteralArgumentBuilder.<S>literal("stop").executes(exitAgent)));
	}

	private static boolean isExitWord(String selector) {
		return selector.equalsIgnoreCase("exit") || selector.equalsIgnoreCase("stop");
	}

	static String exitCommand(PovMode mode) {
		return "/" + AgentControlCommandBuilder.ROOT + " " + commandName(mode) + " exit";
	}

	static String startMessage(PovMode mode, String agentName, boolean alreadyActive) {
		String exitCommand = exitCommand(mode);
		if (alreadyActive) return "You're already " + (mode == PovMode.TAKEOVER ? "playing as " : "watching ") + agentName + ". Type " + exitCommand + " to go back.";
		if (mode == PovMode.TAKEOVER) {
			return "You're playing as " + agentName + " now, and its AI waits until you type " + exitCommand
					+ ". Your own body stays here, so if it loses 2 hearts you go back to it.";
		}
		return "You're watching " + agentName + " now. Type " + exitCommand + " to go back.";
	}

	static String viewRangeWarning(String agentName, boolean chunkViewFollows) {
		if (chunkViewFollows) return "";
		return " Another mod on this server only sends you the land around your own body, so stay near " + agentName
				+ " to see its surroundings.";
	}

	private static int start(CommandContext<CommandSourceStack> context, PovMode mode) throws CommandSyntaxException {
		ServerPlayer operator = context.getSource().getPlayerOrException();
		try {
			if (!ServerPlayNetworking.canSend(operator, PovStopPayload.TYPE)) {
				throw new AgentDomainException("POV_CLIENT_REQUIRED",
						"You need Mineagen in your own game to do that. Install it, then try again.");
			}
			String selector = StringArgumentType.getString(context, ARGUMENT_AGENT);
			AgentManager manager = AgentManager.get(context.getSource().getServer());
			AgentRecord record = manager.resolve(selector);
			boolean alreadyActive = PovSessionRuntime.session(operator)
					.filter(session -> session.agentId().equals(record.agentId()) && session.mode() == mode)
					.isPresent();
			PovSession session = PovSessionRuntime.start(operator, record.agentId(), mode, selector);
			String message = startMessage(mode, session.agentName(), alreadyActive)
					+ viewRangeWarning(session.agentName(), PovViewRedirect.chunkViewFollows());
			context.getSource().sendSuccess(() -> Component.literal(message), false);
			return 1;
		} catch (AgentDomainException exception) {
			throw commandFailure(exception);
		} catch (RuntimeException exception) {
			throw unexpectedFailure(commandName(mode), exception);
		}
	}

	// "<agent> stop": only that agent's session ends, so a typo never drops a different view.
	private static int exitAgent(CommandContext<CommandSourceStack> context, PovMode mode) throws CommandSyntaxException {
		ServerPlayer operator = context.getSource().getPlayerOrException();
		try {
			String selector = StringArgumentType.getString(context, ARGUMENT_AGENT);
			AgentManager manager = AgentManager.get(context.getSource().getServer());
			AgentRecord record = manager.resolve(selector);
			PovSession session = PovSessionRuntime.session(operator)
					.filter(current -> current.agentId().equals(record.agentId()))
					.orElseThrow(() -> new AgentDomainException("POV_NOT_ACTIVE",
							"You aren't watching or playing as " + manager.displayName(record) + ". If you're with another agent, type "
									+ exitCommand(mode) + " to go back to your own body."));
			if (!PovSessionRuntime.exit(operator, PovExitReason.MANUAL)) {
				throw new AgentDomainException("POV_NOT_ACTIVE", "You aren't watching or playing as " + session.agentName() + ".");
			}
			return 1;
		} catch (AgentDomainException exception) {
			throw commandFailure(exception);
		} catch (RuntimeException exception) {
			throw unexpectedFailure(commandName(mode) + " exit", exception);
		}
	}

	private static int exit(CommandContext<CommandSourceStack> context) throws CommandSyntaxException {
		ServerPlayer operator = context.getSource().getPlayerOrException();
		try {
			if (!PovSessionRuntime.exit(operator, PovExitReason.MANUAL)) {
				throw new AgentDomainException("POV_NOT_ACTIVE", "You're already in your own body.");
			}
			return 1;
		} catch (AgentDomainException exception) {
			throw commandFailure(exception);
		} catch (RuntimeException exception) {
			throw unexpectedFailure("view exit", exception);
		}
	}

	private static String commandName(PovMode mode) {
		return mode == PovMode.TAKEOVER ? "takeover" : "spectate";
	}

	/** These commands run as a player, so no answer shows a code. */
	private static CommandSyntaxException commandFailure(AgentDomainException exception) {
		return COMMAND_FAILURE.create(refusal(exception.code(), exception.getMessage()));
	}

	private static CommandSyntaxException unexpectedFailure(String operation, RuntimeException exception) {
		LOGGER.error("Unexpected {} failure", operation, exception);
		return COMMAND_FAILURE.create(CommandVoice.WENT_WRONG);
	}

	/** The refusals of this package are written for players already; any other code gets the words every command uses. */
	static String refusal(String code, String message) {
		return code.startsWith("POV_") || code.equals(AgentControlReservations.RESERVED_CODE) ? message : CommandVoice.refusal(code, message, null);
	}
}
