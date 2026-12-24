package dev.agaminggod.mineagen.compat;

import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.arguments.DoubleArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import java.util.function.Function;
import java.util.function.Predicate;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.server.MinecraftServer;

/** The parts of a command that differ between 26.x drops: until 26.4, Brigadier's own argument types and plain lambdas. */
public final class McCommands {
	private McCommands() {
	}

	public static ArgumentType<String> word() {
		return StringArgumentType.word();
	}

	public static ArgumentType<String> string() {
		return StringArgumentType.string();
	}

	public static ArgumentType<String> greedyString() {
		return StringArgumentType.greedyString();
	}

	public static ArgumentType<Integer> integer() {
		return IntegerArgumentType.integer();
	}

	public static ArgumentType<Integer> integer(int min, int max) {
		return IntegerArgumentType.integer(min, max);
	}

	public static ArgumentType<Double> doubleArg(double min, double max) {
		return DoubleArgumentType.doubleArg(min, max);
	}

	public static SuggestionProvider<CommandSourceStack> suggestions(Function<MinecraftServer, ? extends Iterable<String>> words) {
		return (context, builder) -> SharedSuggestionProvider.suggest(words.apply(context.getSource().getServer()), builder);
	}

	public static Predicate<CommandSourceStack> gameMasters() {
		return source -> Commands.LEVEL_GAMEMASTERS.check(source.permissions());
	}
}
