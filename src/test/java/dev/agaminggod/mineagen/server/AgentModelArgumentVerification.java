package dev.agaminggod.mineagen.server;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.tree.ArgumentCommandNode;
import com.mojang.brigadier.tree.CommandNode;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import net.minecraft.SharedConstants;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.ScoreHolderArgument;
import net.minecraft.commands.synchronization.ArgumentTypeInfo;
import net.minecraft.commands.synchronization.ArgumentTypeInfos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.Bootstrap;

public final class AgentModelArgumentVerification {
	private AgentModelArgumentVerification() {
	}

	public static int verify() throws Exception {
		StringReader reader = new StringReader("example-org/model-1 high");
		String model = AgentModelArgumentType.model().parse(reader);
		if (!"example-org/model-1".equals(model)) throw new AssertionError("slash model token was not preserved: " + model);
		if (reader.getCursor() != "example-org/model-1".length()) throw new AssertionError("model parser consumed the reasoning token");
		StringReader quotedReader = new StringReader("\"example-org/model-1\" high");
		String quotedModel = AgentModelArgumentType.model().parse(quotedReader);
		if (!"example-org/model-1".equals(quotedModel)) throw new AssertionError("quoted model token was not unwrapped: " + quotedModel);
		if (quotedReader.getCursor() != "\"example-org/model-1\"".length()) throw new AssertionError("quoted model parser consumed the reasoning token");
		playersWithoutTheModCanReadEveryArgument();
		return 8;
	}

	/** Players without the mod get this command tree, so every argument must reach them as one of Minecraft's own types. */
	private static void playersWithoutTheModCanReadEveryArgument() throws Exception {
		SharedConstants.tryDetectVersion();
		Bootstrap.bootStrap();
		Object told = AgentModelArgumentType.networkInfo().unpack(AgentModelArgumentType.model()).type();
		Identifier name = BuiltInRegistries.COMMAND_ARGUMENT_TYPE.getKey((ArgumentTypeInfo<?, ?>) told);
		if (name == null || !name.toString().equals("minecraft:score_holder")) throw new AssertionError("players are told of the model argument as " + name);
		for (String typed : List.of("example-org/model-1", "\"example-org/model-1\"", "gpt-6.1-sol", "claude-opus-5-6[1m]")) {
			StringReader reader = new StringReader(typed + " high");
			ScoreHolderArgument.scoreHolder().parse(reader);
			if (reader.getCursor() != typed.length()) throw new AssertionError("a player's own game stops inside " + typed);
		}
		CommandDispatcher<CommandSourceStack> dispatcher = new CommandDispatcher<>();
		AgentCommands.register(dispatcher);
		Set<CommandNode<CommandSourceStack>> seen = Collections.newSetFromMap(new IdentityHashMap<>());
		int arguments = arguments(dispatcher.getRoot(), seen);
		if (arguments < 10) throw new AssertionError("only " + arguments + " arguments seen, that is not the whole tree");
	}

	private static int arguments(CommandNode<CommandSourceStack> node, Set<CommandNode<CommandSourceStack>> seen) {
		if (!seen.add(node)) return 0;
		int count = 0;
		if (node instanceof ArgumentCommandNode<?, ?> argument) {
			count++;
			if (!(argument.getType() instanceof AgentModelArgumentType) && !ArgumentTypeInfos.isClassRecognized(argument.getType().getClass())) {
				throw new AssertionError("a player without the mod can't read the argument " + node.getName());
			}
		}
		for (CommandNode<CommandSourceStack> child : node.getChildren()) count += arguments(child, seen);
		return count;
	}
}
