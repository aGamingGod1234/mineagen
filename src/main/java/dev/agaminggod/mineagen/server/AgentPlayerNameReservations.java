package dev.agaminggod.mineagen.server;

import dev.agaminggod.mineagen.agent.AgentIdentity;
import dev.agaminggod.mineagen.mixin.CachedProfileInfoAccessor;
import dev.agaminggod.mineagen.mixin.CachedUserNameToIdResolverAccessor;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.WeakHashMap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** A global lookup cache is not ownership: only this world's player artifacts reserve a name. */
final class AgentPlayerNameReservations {
	private static final Logger LOGGER = LoggerFactory.getLogger(AgentPlayerNameReservations.class);
	/** Every player this world has a file of: read once at the start, and whoever joined since. */
	private static final Map<MinecraftServer, Set<UUID>> PLAYERS = WorldMemory.perWorld(new WeakHashMap<>());

	private AgentPlayerNameReservations() {}

	/** At the server's start, while nobody plays, so that making a bot later asks no disk. */
	static void readPlayers(MinecraftServer server) {
		PLAYERS.put(server, savedPlayers(server.getWorldPath(LevelResource.ROOT)));
	}

	/** Minecraft writes this player's files from now on. */
	static void joined(MinecraftServer server, UUID id) {
		PLAYERS.computeIfAbsent(server, ignored -> new HashSet<>()).add(id);
	}

	static boolean isReserved(MinecraftServer server, String name) {
		WorldPlayerNames names = WorldPlayerNames.get(server);
		if (names.contains(name)) return true;
		Set<UUID> players = PLAYERS.getOrDefault(server, Set.of());
		var cache = server.services().nameToIdCache();
		Object entry = ((CachedUserNameToIdResolverAccessor) cache).mineagen$cachedProfilesByName().get(name.toLowerCase(Locale.ROOT));
		UUID cachedId = entry == null ? null : ((CachedProfileInfoAccessor) entry).mineagen$nameAndId().id();
		boolean reserved = isReserved(players, cachedId, name);
		if (reserved) names.remember(name, players.contains(AgentIdentity.offlinePlayerUuid(name)) ? AgentIdentity.offlinePlayerUuid(name) : cachedId);
		return reserved;
	}

	static boolean isReserved(Set<UUID> players, UUID cachedId, String name) {
		UUID offlineId = AgentIdentity.offlinePlayerUuid(name);
		return players.contains(offlineId) || cachedId != null && players.contains(cachedId);
	}

	/** The players whose data, statistics or advancements lie in this world's folder, also from before Minecraft moved those folders. */
	static Set<UUID> savedPlayers(Path world) {
		Set<UUID> players = new HashSet<>();
		for (String directory : List.of(LevelResource.PLAYER_DATA_DIR.id(), LevelResource.PLAYER_OLD_DATA_DIR.id(), "playerdata"))
			collect(world.resolve(directory), List.of(".dat", ".dat_old"), players);
		for (String directory : List.of(LevelResource.PLAYER_STATS_DIR.id(), LevelResource.PLAYER_ADVANCEMENTS_DIR.id(), "stats", "advancements"))
			collect(world.resolve(directory), List.of(".json"), players);
		return players;
	}

	private static void collect(Path directory, List<String> endings, Set<UUID> players) {
		try (DirectoryStream<Path> files = Files.newDirectoryStream(directory)) {
			for (Path file : files) {
				String name = file.getFileName().toString();
				for (String ending : endings) {
					if (!name.endsWith(ending)) continue;
					try { players.add(UUID.fromString(name.substring(0, name.length() - ending.length()))); }
					catch (IllegalArgumentException notAPlayer) { /* some other file */ }
				}
			}
		} catch (NoSuchFileException none) {
			// A new world, or one that never had this older folder.
		} catch (IOException | java.nio.file.DirectoryIteratorException unreadable) {
			LOGGER.warn("Could not list the players in {}; a new bot could take the name of one of them", directory.getFileName(), unreadable);
		}
	}
}
