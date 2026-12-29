package dev.agaminggod.mineagen.server;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.tree.ArgumentCommandNode;
import com.mojang.brigadier.tree.CommandNode;
import dev.agaminggod.mineagen.compat.TestCompat;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import net.minecraft.SharedConstants;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.RegistryAccess;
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
		return 9;
	}

	/** Players without the mod get this command tree, so every argument must reach them as one of Minecraft's own types. */
	private static void playersWithoutTheModCanReadEveryArgument() throws Exception {
		SharedConstants.tryDetectVersion();
		Bootstrap.bootStrap();
		Identifier name = TestCompat.argumentName(AgentModelArgumentType.model());
		if (name == null || !name.toString().equals("minecraft:score_holder")) throw new AssertionError("players are told of the model argument as " + name);
		for (String typed : List.of("example-org/model-1", "\"example-org/model-1\"", "gpt-6.1-sol", "claude-opus-5-6[1m]")) {
			StringReader reader = new StringReader(typed + " high");
			TestCompat.parseScoreHolder(reader);
			if (reader.getCursor() != typed.length()) throw new AssertionError("a player's own game stops inside " + typed);
		}
		CommandDispatcher<CommandSourceStack> dispatcher = new CommandDispatcher<>();
		AgentCommands.register(dispatcher);
		// In 26.4 the server builds a separate parse tree. The vanilla argument belongs only on the wire.
		var parse = TestCompat.commandParser(dispatcher, RegistryAccess.EMPTY).apply("mineagen summon example-org/model-1 high");
		if (parse.getReader().canRead() || !"example-org/model-1".equals(parse.getContext().getArguments().get("model").getResult())) {
			throw new AssertionError("the server did not parse the model as a string in the actual summon command");
		}
		Set<CommandNode<CommandSourceStack>> seen = Collections.newSetFromMap(new IdentityHashMap<>());
		int arguments = arguments(dispatcher.getRoot(), seen);
		if (arguments < 10) throw new AssertionError("only " + arguments + " arguments seen, that is not the whole tree");
	}

	private static int arguments(CommandNode<CommandSourceStack> node, Set<CommandNode<CommandSourceStack>> seen) {
		if (!seen.add(node)) return 0;
		int count = 0;
		if (node instanceof ArgumentCommandNode<?, ?> argument) {
			count++;
			Identifier name = TestCompat.argumentName(argument.getType());
			if (name == null || !(name.getNamespace().equals("minecraft") || name.getNamespace().equals("brigadier"))) {
				throw new AssertionError("a player without the mod can't read the argument " + node.getName() + " of type " + name);
			}
		}
		for (CommandNode<CommandSourceStack> child : node.getChildren()) count += arguments(child, seen);
		return count;
	}
}
