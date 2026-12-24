package dev.agaminggod.mineagen.compat;

import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import dev.agaminggod.mineagen.server.AgentModelArgumentType;
import net.minecraft.commands.arguments.SerializableArgument;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;

/** The model argument as this Minecraft version sends it to clients. */
public final class ModelArgument implements SerializableArgument.ContextFree<String> {
	private static final ModelArgument INSTANCE = new ModelArgument();
	private static final SerializableArgument.Type<ModelArgument> TYPE = SerializableArgument.singletonType(INSTANCE);

	private ModelArgument() {
	}

	public static ArgumentType<String> argument() {
		return INSTANCE.toBrigadier();
	}

	public static void register(Identifier id) {
		Registry.register(BuiltInRegistries.COMMAND_ARGUMENT_TYPE, id, TYPE);
	}

	/** Whether the argument unpacks to the type that is registered, which is how a client reads it back. */
	public static boolean travels() {
		return SerializableArgument.unwrapOrThrow(argument()).type() == TYPE;
	}

	@Override
	public String parse(StringReader reader) throws CommandSyntaxException {
		return AgentModelArgumentType.read(reader);
	}

	@Override
	public SerializableArgument.Type<ModelArgument> type() {
		return TYPE;
	}
}
