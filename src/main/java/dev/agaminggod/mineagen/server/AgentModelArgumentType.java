package dev.agaminggod.mineagen.server;

import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import dev.agaminggod.mineagen.compat.ModelArgument;

/** The {@code <model>} argument: one token up to a space, slashes and colons included, or a quoted string. */
public final class AgentModelArgumentType {
	private AgentModelArgumentType() {
	}

	static ArgumentType<String> model() {
		return ModelArgument.model();
	}

	/** Expose only vanilla argument types to players. Custom registry entries require the client to install Fabric. */
	public static void register() {
		ModelArgument.register();
	}

	public static String read(StringReader reader) throws CommandSyntaxException {
		if (reader.canRead() && reader.peek() == '"') {
			String quotedModel = reader.readQuotedString();
			if (quotedModel.isEmpty()) {
				throw CommandSyntaxException.BUILT_IN_EXCEPTIONS.readerExpectedSymbol().createWithContext(reader, "model");
			}
			return quotedModel;
		}
		int start = reader.getCursor();
		while (reader.canRead() && !Character.isWhitespace(reader.peek())) {
			reader.skip();
		}
		if (reader.getCursor() == start) {
			throw CommandSyntaxException.BUILT_IN_EXCEPTIONS.readerExpectedSymbol().createWithContext(reader, "model");
		}
		return reader.getString().substring(start, reader.getCursor());
	}
}
