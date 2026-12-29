package dev.agaminggod.mineagen.server;

import static dev.agaminggod.mineagen.verification.Verify.assertEquals;
import static dev.agaminggod.mineagen.verification.Verify.assertTrue;

import dev.agaminggod.mineagen.agent.AgentGameMode;
import dev.agaminggod.mineagen.agent.AgentId;
import dev.agaminggod.mineagen.agent.AgentIdentity;
import dev.agaminggod.mineagen.agent.AgentRecord;
import dev.agaminggod.mineagen.agent.AgentRegistry;
import com.google.gson.JsonElement;
import com.mojang.serialization.JsonOps;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import net.minecraft.world.level.storage.LevelResource;

/**
 * Whose body and things are whose. A new bot never gets the name of somebody who has things in this world, a bot never
 * takes the body of another bot, a removed bot is gone even when tidying up fails, and a bot whose body is missing
 * comes back at the nearest safe place.
 */
public final class BotBodyVerification {
	private BotBodyVerification() {
	}

	public static int verify() {
		try {
			return names() + remembered() + bodies() + removal() + places() + heights();
		} catch (IOException exception) {
			throw new AssertionError(exception);
		}
	}

	/** Every file the game keeps for a player reserves the player's name, whichever of the two ids it is kept under. */
	private static int names() throws IOException {
		int checks = 0;
		UUID signedIn = new UUID(5L, 6L), stranger = new UUID(7L, 8L), offline = AgentIdentity.offlinePlayerUuid("Steve");
		List<String> files = new ArrayList<>();
		for (String folder : new String[] { LevelResource.PLAYER_DATA_DIR.id(), LevelResource.PLAYER_OLD_DATA_DIR.id(), "playerdata" }) {
			files.add(folder + "/%s.dat");
			files.add(folder + "/%s.dat_old");
		}
		for (String folder : new String[] { LevelResource.PLAYER_STATS_DIR.id(), LevelResource.PLAYER_ADVANCEMENTS_DIR.id(), "stats", "advancements" }) {
			files.add(folder + "/%s.json");
		}
		Path world = Files.createTempDirectory("mineagen-bot-body-");
		try {
			assertEquals(false, AgentPlayerNameReservations.isReserved(AgentPlayerNameReservations.savedPlayers(world), signedIn, "Steve"), "a name nobody used is free");
			for (String file : files) {
				for (UUID owner : new UUID[] { offline, signedIn, stranger }) {
					Path path = world.resolve(file.formatted(owner));
					Files.createDirectories(path.getParent());
					Files.createFile(path);
					assertEquals(owner != stranger, AgentPlayerNameReservations.isReserved(AgentPlayerNameReservations.savedPlayers(world), signedIn, "Steve"), "Steve's name with " + file + " of " + owner);
					assertEquals(owner == offline, AgentPlayerNameReservations.isReserved(AgentPlayerNameReservations.savedPlayers(world), null, "Steve"), "Steve's name, never signed in, with " + file + " of " + owner);
					assertEquals(owner == offline, AgentPlayerNameReservations.isReserved(AgentPlayerNameReservations.savedPlayers(world), offline, "Steve"), "Steve's name, offline id only, with " + file + " of " + owner);
					Files.delete(path);
					checks += 3;
				}
			}
		} finally {
			try (var paths = Files.walk(world)) {
				for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
			}
		}
		return checks + 1;
	}

	/** Everybody who ever came into the world keeps their name, however it is typed, also after a restart. */
	private static int remembered() {
		WorldPlayerNames names = new WorldPlayerNames();
		assertEquals(false, names.isDirty(), "nobody came in, nothing to save");
		for (String name : List.of("Steve", "alex", "Steve")) {
			boolean known = names.contains(name);
			names.setDirty(false);
			names.remember(name, new UUID(11L, name.hashCode()));
			assertEquals(!known, names.isDirty(), "the world saves who came in, once: " + name);
		}
		JsonElement saved = WorldPlayerNames.CODEC.encodeStart(JsonOps.INSTANCE, names).getOrThrow();
		WorldPlayerNames opened = WorldPlayerNames.CODEC.parse(JsonOps.INSTANCE, saved).getOrThrow();
		for (WorldPlayerNames world : List.of(names, opened)) {
			for (String taken : List.of("Steve", "STEVE", "Alex")) assertTrue(world.contains(taken), "a player's name is taken: " + taken);
			assertEquals(false, world.contains("Miner"), "a name nobody used is free");
		}
		return 12;
	}

	private static int bodies() {
		AgentRegistry registry = new AgentRegistry(8, 4, () -> { }, transition -> { });
		List<AgentRecord> bots = new ArrayList<>();
		for (int number = 0; number < 4; number++) {
			AgentRecord made = registry.create("codex", "gpt-6.1-sol", "low", "priority", Optional.of("Bot" + number), AgentGameMode.SURVIVAL, 100L + number);
			if (number % 2 == 0) registry.attachEntity(made.agentId(), new UUID(9L, number), 200L);
			bots.add(registry.require(made.agentId()));
		}
		for (AgentRecord bot : bots) {
			Set<UUID> others = new HashSet<>();
			for (AgentRecord other : bots) {
				if (other == bot) continue;
				others.add(AgentIdentity.offlinePlayerUuid(AgentIdentity.playerName(other.agentId(), other.profile())));
				if (bots.indexOf(other) % 2 == 0) others.add(new UUID(9L, bots.indexOf(other)));
			}
			assertEquals(others, OfflineAgentPlayers.uuidsOwnedByOtherAgents(bot.agentId(), bots), "the bodies of the other bots");
		}
		return bots.size();
	}

	private static int removal() {
		for (int fails = 0; fails < 4; fails++) {
			AgentRegistry registry = new AgentRegistry(8, 4, () -> { }, transition -> { });
			AgentId id = registry.create("codex", "gpt-6.1-sol", "low", "priority", Optional.empty(), AgentGameMode.SURVIVAL, 100L).agentId();
			boolean tidyFails = (fails & 1) != 0, tellFails = (fails & 2) != 0;
			List<String> seen = new ArrayList<>();
			AgentRecord removed = AgentRemovalCoordinator.removeRegistryFirst(registry, id,
					() -> step(seen, registry, "tidy", tidyFails), () -> step(seen, registry, "tell", tellFails),
					failure -> seen.add("failed " + failure.getMessage()));
			List<String> expected = new ArrayList<>(List.of("tidy"));
			if (tidyFails) expected.add("failed tidy");
			expected.add("tell");
			if (tellFails) expected.add("failed tell");
			assertEquals(expected, seen, "a removed bot is tidied up and told about");
			assertEquals(id, removed.agentId(), "the removed bot");
		}
		return 8;
	}

	private static void step(List<String> seen, AgentRegistry registry, String name, boolean fails) {
		assertTrue(registry.records().isEmpty(), "the bot is gone before " + name);
		seen.add(name);
		if (fails) throw new IllegalStateException(name);
	}

	/** Random ground with few safe columns: no safe one is nearer than the chosen one. */
	private static int places() {
		int checks = 0, found = 0, none = 0;
		Random random = new Random(11L);
		for (int scene = 0; scene < 120; scene++) {
			int left = random.nextInt(60) - 30, top = random.nextInt(60) - 30;
			int wide = scene == 0 ? 48 : 1 + random.nextInt(16), deep = scene == 1 ? 48 : 1 + random.nextInt(16);
			int middleX = left + random.nextInt(wide + 8) - 4, middleZ = top + random.nextInt(deep + 8) - 4;
			AgentRecoverySpawnPolicy.Column[][] ground = new AgentRecoverySpawnPolicy.Column[wide][deep];
			List<AgentRecoverySpawnPolicy.Position> safe = new ArrayList<>();
			int one = random.nextInt(40) + 2;
			for (int x = 0; x < wide; x++) {
				for (int z = 0; z < deep; z++) {
					// One of the seven things wrong, or nothing.
					int wrong = random.nextInt(one) == 0 ? 7 : random.nextInt(7);
					int feet = random.nextInt(100);
					ground[x][z] = new AgentRecoverySpawnPolicy.Column(feet, wrong != 0, wrong != 1, wrong != 2, wrong != 3, wrong != 4, wrong != 5, wrong != 6);
					if (wrong == 7) safe.add(new AgentRecoverySpawnPolicy.Position(left + x, feet, top + z));
				}
			}
			Optional<AgentRecoverySpawnPolicy.Position> chosen = AgentRecoverySpawnPolicy.selectNearestDryPosition(middleX, middleZ,
					left, left + wide - 1, top, top + deep - 1, (x, z) -> ground[x - left][z - top]);
			assertEquals(!safe.isEmpty(), chosen.isPresent(), "a safe place is found when there is one, scene " + scene);
			checks++;
			if (chosen.isEmpty()) {
				none++;
				continue;
			}
			found++;
			AgentRecoverySpawnPolicy.Position place = chosen.get();
			assertTrue(safe.contains(place), "the bot comes back at a safe place, scene " + scene);
			int away = far(place, middleX, middleZ);
			for (AgentRecoverySpawnPolicy.Position other : safe) {
				assertTrue(far(other, middleX, middleZ) >= away, "no safe place is nearer, scene " + scene);
			}
			checks += 2;
		}
		assertTrue(found > 20 && none > 5, "ground with and without a safe place came up: " + found + " and " + none);
		AgentRecoverySpawnPolicy.ColumnLookup nothing = (x, z) -> new AgentRecoverySpawnPolicy.Column(0, false, true, true, true, true, true, true);
		refused(() -> AgentRecoverySpawnPolicy.selectNearestDryPosition(0, 0, 0, 48, 0, 0, nothing), "49 wide");
		refused(() -> AgentRecoverySpawnPolicy.selectNearestDryPosition(0, 0, 0, 0, 0, 48, nothing), "49 deep");
		refused(() -> AgentRecoverySpawnPolicy.selectNearestDryPosition(0, 0, 1, 0, 0, 0, nothing), "no width");
		refused(() -> AgentRecoverySpawnPolicy.selectNearestDryPosition(0, 0, 0, 0, 1, 0, nothing), "no depth");
		double end = Integer.MAX_VALUE;
		assertEquals(new AgentRecoverySpawnPolicy.ChunkPosition(134_217_727, -134_217_728), AgentRecoverySpawnPolicy.chunkContaining(end, -end - 1.0D), "the last chunks");
		for (double beyond : new double[] { end + 1.0D, -end - 2.0D, Double.NaN, Double.POSITIVE_INFINITY }) {
			refused(() -> AgentRecoverySpawnPolicy.chunkContaining(beyond, 0.0D), "x " + beyond);
			refused(() -> AgentRecoverySpawnPolicy.chunkContaining(0.0D, beyond), "z " + beyond);
		}
		return checks + 14;
	}

	private static int far(AgentRecoverySpawnPolicy.Position place, int x, int z) {
		return (place.x() - x) * (place.x() - x) + (place.z() - z) * (place.z() - z);
	}

	/** Up or down at most 32 blocks to the nearest safe height, down first. */
	private static int heights() {
		int checks = 0, found = 0;
		Random random = new Random(12L);
		for (int scene = 0; scene < 400; scene++) {
			int low = random.nextInt(20) - 64, high = low + random.nextInt(120), wanted = low - 10 + random.nextInt(140);
			Set<Integer> safe = new HashSet<>();
			for (int count = random.nextInt(4); count > 0; count--) safe.add(low - 6 + random.nextInt(high - low + 13));
			int from = Math.clamp(wanted, low, high);
			OptionalInt expected = safe.stream().filter(y -> y >= low && y <= high && Math.abs(y - from) <= 32)
					.min(Comparator.comparingInt((Integer y) -> Math.abs(y - from)).thenComparing(Comparator.naturalOrder()))
					.map(OptionalInt::of).orElse(OptionalInt.empty());
			assertEquals(expected, AgentRecoverySpawnPolicy.selectNearestSafeY(wanted, low, high, safe::contains), "the nearest safe height, scene " + scene);
			if (expected.isPresent()) found++;
			checks++;
		}
		assertTrue(found > 100 && found < 300, "heights with and without a safe one came up: " + found);
		refused(() -> AgentRecoverySpawnPolicy.selectNearestSafeY(0, 1, 0, y -> true), "no height");
		return checks + 2;
	}

	private static void refused(Runnable asked, String label) {
		try {
			asked.run();
		} catch (IllegalArgumentException expected) {
			return;
		}
		throw new AssertionError("refused: " + label);
	}
}
