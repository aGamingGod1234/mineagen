package dev.agaminggod.mineagen.compat;

import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import dev.agaminggod.mineagen.server.AgentModelArgumentType;
import net.minecraft.commands.arguments.ScoreHolderArgument;
import net.minecraft.commands.arguments.SerializableArgument;

/** The server reads a model name. The command packet carries the game's own single score holder. */
public final class ModelArgument implements SerializableArgument.BrigadierWrapper<String> {
	private static final ModelArgument INSTANCE = new ModelArgument();

	private ModelArgument() {
	}

	public static ModelArgument model() {
		return INSTANCE;
	}

	public static void register() {
		// 26.4 asks the wrapper directly. There is no class lookup or registry entry to install.
	}

	@Override
	public String parse(StringReader reader) throws CommandSyntaxException {
		return AgentModelArgumentType.read(reader);
	}

	@Override
	@SuppressWarnings("unchecked")
	public SerializableArgument<String> argument() {
		// Only the wire representation uses the score holder result type. Brigadier calls parse above on the server.
		return (SerializableArgument<String>) (SerializableArgument<?>) new ScoreHolderArgument(false);
	}
}
