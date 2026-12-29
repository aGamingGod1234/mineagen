package dev.agaminggod.mineagen.server;

import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import dev.agaminggod.mineagen.agent.AgentRecord;
import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@code /mineagen removeall}: the agents go at once. Their player files and everything Mineagen keeps in the world go when
 * the server has stopped, because until then Minecraft and Mineagen still write them.
 */
final class GoneForGood {
	private static final Logger LOGGER = LoggerFactory.getLogger(GoneForGood.class);
	private static Leftovers leftovers;

	private record Leftovers(Path world, Set<UUID> bodies) {
	}

	private GoneForGood() {
	}

	static void register() {
		ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
			leftovers = null;
			// A server that failed to start has no world.
			if (server.overworld() == null) return;
			AgentSavedData saved = AgentSavedData.get(server);
			if (saved.leavesForGood()) leftovers = new Leftovers(server.getWorldPath(LevelResource.ROOT), saved.removedBodies());
		});
		ServerLifecycleEvents.SERVER_STOPPED.register(server -> {
			if (leftovers == null) return;
			int files = clear(leftovers.world(), leftovers.bodies());
			leftovers = null;
			LOGGER.info("Mineagen removed its {} files from this world. Delete its JARs and the mineagen-runtime folder and nothing of it is left.", files);
		});
	}

	static LiteralArgumentBuilder<CommandSourceStack> command() {
		return Commands.literal("removeall")
				.requires(GoalControl::mayControl)
				.executes(GoneForGood::explain)
				.then(Commands.literal("confirm").executes(GoneForGood::removeAll));
	}

	private static int explain(CommandContext<CommandSourceStack> context) {
		MinecraftServer server = context.getSource().getServer();
		int agents = AgentManager.get(server).records().size();
		say(context, question(agents, server.isDedicatedServer()));
		return agents;
	}

	private static int removeAll(CommandContext<CommandSourceStack> context) {
		MinecraftServer server = context.getSource().getServer();
		AgentManager manager = AgentManager.get(server);
		List<AgentRecord> agents = manager.records();
		int removed = 0;
		for (AgentRecord agent : agents) {
			try {
				manager.remove(agent.agentId().toString());
				removed++;
			} catch (RuntimeException failure) {
				LOGGER.warn("Could not remove agent {}", agent.agentId(), failure);
			}
		}
		if (removed == agents.size()) AgentSavedData.get(server).leaveForGood();
		say(context, answer(removed, agents.size(), server.isDedicatedServer()));
		return removed;
	}

	static String question(int agents, boolean dedicated) {
		return "This removes " + (agents == 0 ? "everything Mineagen keeps in this world" : (agents == 1 ? "your only agent" : "all " + agents + " agents")
				+ " for good, with everything they carry") + ". What they built stays. " + whenItEnds(dedicated)
				+ " It can't be undone. To do it, type /mineagen removeall confirm.";
	}

	static String answer(int removed, int agents, boolean dedicated) {
		if (removed < agents) {
			return removed + " of " + agents + " agents are gone, the others could not be removed. The server log says why. Try it again in a moment.";
		}
		return (agents == 0 ? "No agents are left." : agents == 1 ? "Your agent is gone." : "All " + agents + " agents are gone.") + " " + whenItEnds(dedicated)
				+ " After that you can delete the Mineagen JARs and the mineagen-runtime folder.";
	}

	private static String whenItEnds(boolean dedicated) {
		return (dedicated ? "When the server stops" : "When you leave this world") + ", Mineagen deletes its files from the world folder.";
	}

	private static void say(CommandContext<CommandSourceStack> context, String line) {
		context.getSource().sendSuccess(() -> Component.literal(line), false);
	}

	/** Deletes what Mineagen and these bodies left in the world folder, and says how many files that were. */
	static int clear(Path world, Set<UUID> bodies) {
		int files = 0;
		for (UUID body : bodies) {
			for (String directory : List.of(LevelResource.PLAYER_DATA_DIR.id(), LevelResource.PLAYER_OLD_DATA_DIR.id(), "playerdata")) {
				files += delete(world.resolve(directory).resolve(body + ".dat")) + delete(world.resolve(directory).resolve(body + ".dat_old"));
			}
			for (String directory : List.of(LevelResource.PLAYER_STATS_DIR.id(), LevelResource.PLAYER_ADVANCEMENTS_DIR.id(), "stats", "advancements")) {
				files += delete(world.resolve(directory).resolve(body + ".json"));
			}
		}
		files += delete(AgentSavedData.savedFolder(world));
		try (Stream<Path> own = Files.list(world.resolve(LevelResource.DATA.id()))) {
			for (Path file : own.filter(path -> path.getFileName().toString().startsWith("mineagen-")).toList()) files += delete(file);
		} catch (NoSuchFileException none) {
			// Nothing was ever kept there.
		} catch (IOException unreadable) {
			LOGGER.warn("Could not look for Mineagen's files in the world's data folder", unreadable);
		}
		return files;
	}

	private static int delete(Path path) {
		int[] files = {0};
		try {
			Files.walkFileTree(path, new SimpleFileVisitor<>() {
				@Override
				public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
					Files.delete(file);
					files[0]++;
					return FileVisitResult.CONTINUE;
				}

				@Override
				public FileVisitResult postVisitDirectory(Path directory, IOException failure) throws IOException {
					if (failure != null) throw failure;
					Files.delete(directory);
					return FileVisitResult.CONTINUE;
				}
			});
		} catch (NoSuchFileException none) {
			// Not every body has every file.
		} catch (IOException failure) {
			LOGGER.warn("Could not delete {}", path, failure);
		}
		return files[0];
	}
}
