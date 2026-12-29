package dev.agaminggod.mineagen.compat;

import com.google.gson.JsonObject;
import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import dev.agaminggod.mineagen.compat.mixin.ArgumentTypeInfosAccessor;
import dev.agaminggod.mineagen.server.AgentModelArgumentType;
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
public final class ModelArgument implements ArgumentType<String> {
	private static final ModelArgument INSTANCE = new ModelArgument();
	private static final ToldAsScoreHolder NETWORK_INFO = new ToldAsScoreHolder();

	private ModelArgument() {
	}

	public static ModelArgument model() {
		return INSTANCE;
	}

	static ArgumentTypeInfo<ModelArgument, ?> networkInfo() {
		return NETWORK_INFO;
	}

	public static void register() {
		ArgumentTypeInfosAccessor.mineagen$byClass().put(ModelArgument.class, NETWORK_INFO);
	}

	@Override
	public String parse(StringReader reader) throws CommandSyntaxException {
		return AgentModelArgumentType.read(reader);
	}

	private static final class ToldAsScoreHolder implements ArgumentTypeInfo<ModelArgument, ArgumentTypeInfo.Template<ModelArgument>> {
		@Override
		@SuppressWarnings("unchecked")
		public Template<ModelArgument> unpack(ModelArgument argument) {
			return (Template<ModelArgument>) (Template<?>) ArgumentTypeInfos.unpack(ScoreHolderArgument.scoreHolder());
		}

		// The template above names Minecraft's own type, so Minecraft writes and reads that one and never asks this.
		@Override
		public void serializeToNetwork(Template<ModelArgument> template, FriendlyByteBuf buffer) {
			throw new UnsupportedOperationException();
		}

		@Override
		public Template<ModelArgument> deserializeFromNetwork(FriendlyByteBuf buffer) {
			throw new UnsupportedOperationException();
		}

		@Override
		public void serializeToJson(Template<ModelArgument> template, JsonObject json) {
		}
	}
}
