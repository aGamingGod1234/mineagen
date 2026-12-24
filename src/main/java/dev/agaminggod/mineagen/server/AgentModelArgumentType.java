package dev.agaminggod.mineagen.server;

import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import dev.agaminggod.mineagen.compat.ModelArgument;
import net.minecraft.resources.Identifier;

/** The {@code <model>} argument: one token up to a space, slashes and colons included, or a quoted string. */
public final class AgentModelArgumentType {
	private static final Identifier ID = Identifier.fromNamespaceAndPath("mineagen", "model");
	private static boolean registered;

	private AgentModelArgumentType() {
	}

	static ArgumentType<String> model() {
		return ModelArgument.argument();
	}

	public static synchronized void register() {
		if (registered) return;
		ModelArgument.register(ID);
		registered = true;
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
