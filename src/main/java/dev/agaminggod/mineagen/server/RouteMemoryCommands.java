package dev.agaminggod.mineagen.server;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.exceptions.DynamicCommandExceptionType;
import dev.agaminggod.mineagen.server.perception.RouteMemory;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;

/**
 * Save-point setup: {@code mineagen route remember <player> <the_nether> <x y z;x y z;...>} adds footsteps the player
 * walked, in order, and {@code mineagen route portal <player> <dimension> <x> <y> <z>} the portal it came through. A save
 * point's world is regenerated from the seed, so these commands are how it carries the walked way home.
 */
final class RouteMemoryCommands {
	/** Footsteps per command: a command line holds at most 32,500 characters. */
	static final int MAX_FOOTSTEPS = 1_500;
	private static final DynamicCommandExceptionType FAILURE = new DynamicCommandExceptionType(message -> Component.literal(String.valueOf(message)));

	private RouteMemoryCommands() {
	}

	static LiteralArgumentBuilder<CommandSourceStack> command() {
		return Commands.literal("route").requires(GoalControl::mayControl)
				.then(Commands.literal("remember").then(Commands.argument("player", StringArgumentType.word())
						.then(Commands.argument("dimension", StringArgumentType.word())
								.then(Commands.argument("footsteps", StringArgumentType.greedyString()).executes(RouteMemoryCommands::remember)))))
				.then(Commands.literal("portal").then(Commands.argument("player", StringArgumentType.word())
						.then(Commands.argument("dimension", StringArgumentType.word())
								.then(Commands.argument("x", IntegerArgumentType.integer())
										.then(Commands.argument("y", IntegerArgumentType.integer())
												.then(Commands.argument("z", IntegerArgumentType.integer()).executes(RouteMemoryCommands::portal)))))));
	}

	/** A vanilla dimension by its path (overworld, the_nether, the_end): a command word cannot hold the namespace colon. */
	private static String dimension(CommandContext<CommandSourceStack> context) {
		return "minecraft:" + StringArgumentType.getString(context, "dimension");
	}

	private static ServerPlayer player(CommandContext<CommandSourceStack> context) throws CommandSyntaxException {
		String name = StringArgumentType.getString(context, "player");
		ServerPlayer player = context.getSource().getServer().getPlayerList().getPlayerByName(name);
		if (player == null) throw FAILURE.create("No player named " + name + " is online");
		return player;
	}

	private static int remember(CommandContext<CommandSourceStack> context) throws CommandSyntaxException {
		ServerPlayer player = player(context);
		List<int[]> footsteps = new ArrayList<>();
		for (String step : StringArgumentType.getString(context, "footsteps").split(";")) {
			String[] xyz = step.trim().split(" ");
			if (xyz.length != 3) throw FAILURE.create("A footstep is x y z: " + step);
			try {
				footsteps.add(new int[] {Integer.parseInt(xyz[0]), Integer.parseInt(xyz[1]), Integer.parseInt(xyz[2])});
			} catch (NumberFormatException exception) {
				throw FAILURE.create("A footstep is three whole numbers: " + step);
			}
		}
		if (footsteps.size() > MAX_FOOTSTEPS) throw FAILURE.create("At most " + MAX_FOOTSTEPS + " footsteps per command");
		int size = RouteMemory.remember(player.getUUID(), dimension(context), footsteps);
		context.getSource().sendSuccess(() -> Component.literal("Remembered " + footsteps.size() + " footsteps; " + size + " in route memory"), false);
		return footsteps.size();
	}

	private static int portal(CommandContext<CommandSourceStack> context) throws CommandSyntaxException {
		ServerPlayer player = player(context);
		String dimension = dimension(context);
		int x = IntegerArgumentType.getInteger(context, "x"), y = IntegerArgumentType.getInteger(context, "y"), z = IntegerArgumentType.getInteger(context, "z");
		RouteMemory.rememberPortal(player.getUUID(), dimension, x, y, z);
		context.getSource().sendSuccess(() -> Component.literal("Remembered the portal at " + x + " " + y + " " + z + " in " + dimension), false);
		return 1;
	}
}
