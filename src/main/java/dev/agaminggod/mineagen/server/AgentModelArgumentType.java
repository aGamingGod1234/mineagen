package dev.agaminggod.mineagen.server;

import com.google.gson.JsonObject;
import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import dev.agaminggod.mineagen.mixin.ArgumentTypeInfosAccessor;
import net.minecraft.commands.arguments.ScoreHolderArgument;
import net.minecraft.commands.synchronization.ArgumentTypeInfo;
import net.minecraft.commands.synchronization.ArgumentTypeInfos;
import net.minecraft.network.FriendlyByteBuf;

/**
 * The name of a model: everything up to the next space, or a quoted text.
 *
 * <p>Never put this type, or anything else, into one of Minecraft's registries: Fabric then turns away every player
 * without the mod. Players get told of it as Minecraft's own "score holder", which takes the same words.
 */
public final class AgentModelArgumentType implements ArgumentType<String> {
	private static final AgentModelArgumentType INSTANCE = new AgentModelArgumentType();
	private static final ToldAsScoreHolder NETWORK_INFO = new ToldAsScoreHolder();

	private AgentModelArgumentType() {
	}

	static AgentModelArgumentType model() {
		return INSTANCE;
	}

	static ArgumentTypeInfo<AgentModelArgumentType, ?> networkInfo() {
		return NETWORK_INFO;
	}

	public static void register() {
		ArgumentTypeInfosAccessor.mineagen$byClass().put(AgentModelArgumentType.class, NETWORK_INFO);
	}

	@Override
	public String parse(StringReader reader) throws CommandSyntaxException {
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

	private static final class ToldAsScoreHolder implements ArgumentTypeInfo<AgentModelArgumentType, ArgumentTypeInfo.Template<AgentModelArgumentType>> {
		@Override
		@SuppressWarnings("unchecked")
		public Template<AgentModelArgumentType> unpack(AgentModelArgumentType argument) {
			return (Template<AgentModelArgumentType>) (Template<?>) ArgumentTypeInfos.unpack(ScoreHolderArgument.scoreHolder());
		}

		// The template above names Minecraft's own type, so Minecraft writes and reads that one and never asks this.
		@Override
		public void serializeToNetwork(Template<AgentModelArgumentType> template, FriendlyByteBuf buffer) {
			throw new UnsupportedOperationException();
		}

		@Override
		public Template<AgentModelArgumentType> deserializeFromNetwork(FriendlyByteBuf buffer) {
			throw new UnsupportedOperationException();
		}

		@Override
		public void serializeToJson(Template<AgentModelArgumentType> template, JsonObject json) {
		}
	}
}
