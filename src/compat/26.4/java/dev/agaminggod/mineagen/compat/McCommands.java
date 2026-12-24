package dev.agaminggod.mineagen.compat;

import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import java.util.function.Function;
import java.util.function.Predicate;
import net.minecraft.commands.CommandPermissionLevels;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.DoubleArgument;
import net.minecraft.commands.arguments.IntegerArgument;
import net.minecraft.commands.arguments.StringArgument;
import net.minecraft.commands.suggestions.SuggestionContext;
import net.minecraft.commands.suggestions.SuggestionProviders;
import net.minecraft.server.MinecraftServer;

/**
 * The parts of a command that differ between 26.x drops. 26.4 refuses to register one that uses Brigadier's own
 * argument types, a plain suggestion lambda or a plain permission lambda; these are the forms it accepts.
 */
public final class McCommands {
	private McCommands() {
	}

	public static ArgumentType<String> word() {
		return StringArgument.word();
	}

	public static ArgumentType<String> string() {
		return StringArgument.string();
	}

	public static ArgumentType<String> greedyString() {
		return StringArgument.greedyString();
	}

	public static ArgumentType<Integer> integer() {
		return IntegerArgument.integer();
	}

	public static ArgumentType<Integer> integer(int min, int max) {
		return IntegerArgument.integer(min, max);
	}

	public static ArgumentType<Double> doubleArg(double min, double max) {
		return DoubleArgument.doubleArg(min, max);
	}

	public static SuggestionProvider<CommandSourceStack> suggestions(Function<MinecraftServer, ? extends Iterable<String>> words) {
		return SuggestionProviders.serverOnly((server, context, builder) -> SuggestionContext.suggest(words.apply(server), builder));
	}

	public static Predicate<CommandSourceStack> gameMasters() {
		return Commands.hasPermission(CommandPermissionLevels.LEVEL_GAMEMASTERS);
	}
}
