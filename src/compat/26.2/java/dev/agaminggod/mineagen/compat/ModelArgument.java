package dev.agaminggod.mineagen.compat;

import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import dev.agaminggod.mineagen.server.AgentModelArgumentType;
import net.fabricmc.fabric.api.command.v2.ArgumentTypeRegistry;
import net.minecraft.commands.synchronization.SingletonArgumentInfo;
import net.minecraft.resources.Identifier;

/** The model argument as this Minecraft version sends it to clients. */
public final class ModelArgument implements ArgumentType<String> {
	private static final ModelArgument INSTANCE = new ModelArgument();
	private static final SingletonArgumentInfo<ModelArgument> NETWORK_INFO = SingletonArgumentInfo.contextFree(() -> INSTANCE);

	private ModelArgument() {
	}

	public static ArgumentType<String> argument() {
		return INSTANCE;
	}

	public static void register(Identifier id) {
		ArgumentTypeRegistry.registerArgumentType(id, ModelArgument.class, NETWORK_INFO);
	}

	/** Whether the argument unpacks to the type that is registered, which is how a client reads it back. */
	public static boolean travels() {
		return NETWORK_INFO.unpack(INSTANCE).type() == NETWORK_INFO;
	}

	@Override
	public String parse(StringReader reader) throws CommandSyntaxException {
		return AgentModelArgumentType.read(reader);
	}
}
