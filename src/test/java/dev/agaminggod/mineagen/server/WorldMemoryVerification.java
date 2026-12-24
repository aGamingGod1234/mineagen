package dev.agaminggod.mineagen.server;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import net.minecraft.server.level.ServerPlayer;

/** A closed world is forgotten: every static memory about players and worlds goes through {@link WorldMemory}, and it clears. */
public final class WorldMemoryVerification {
	/** Static collections that name something of one world. */
	private static final Pattern MEMORY = Pattern.compile(
			"\\bstatic\\s+(?:final\\s+|volatile\\s+)*([\\w.]*(?:Map|Set|List|Deque|Queue|Cache)<[^=;()]*>)\\s+(\\w+)\\s*=\\s*([^;]{0,60})");
	private static final Pattern OF_A_WORLD = Pattern.compile(
			"\\b(ServerPlayer|Player|MinecraftServer|ServerLevel|Level|LevelChunk|Entity|LivingEntity|Mob|EyeOfEnder|ItemStack|UUID|AgentId|Object)\\b");
	/** One of them on its own, outside any collection. */
	private static final Pattern HELD = Pattern.compile(
			"\\bstatic\\s+(?:volatile\\s+)?(?:ServerPlayer|MinecraftServer|ServerLevel|Level|LevelChunk|Entity|LivingEntity|Mob)\\s+(\\w+)\\s*[;=]");
	/** Set back to null by their owner when the server stops. */
	private static final Set<String> CLEARED_BY_OWNER = Set.of("RouteMemory.server", "MineagenVoiceProvider.legacyMinecraftServer");
	private static int assertions;

	private WorldMemoryVerification() { }

	public static int verify() throws Exception {
		assertions = 0;
		everyStaticMemoryIsRegistered();
		aBodyThatLeftIsForgottenAtTheEndOfTheTick();
		aRespawnedBodyKeepsItsMemory();
		everythingIsForgottenWhenTheServerStops();
		return assertions;
	}

	private static void everyStaticMemoryIsRegistered() throws IOException {
		List<String> missing = new ArrayList<>();
		int found = 0;
		for (Path root : List.of(Path.of("src/main/java"), Path.of("src/compat"), Path.of("voice-addon/src/main/java"))) {
			try (Stream<Path> files = Files.walk(root)) {
				for (Path file : files.filter(path -> path.toString().endsWith(".java")).toList()) {
					String owner = file.getFileName().toString().replace(".java", "");
					if (owner.equals("WorldMemory")) continue;
					String source = Files.readString(file);
					var memories = MEMORY.matcher(source);
					while (memories.find()) {
						String value = memories.group(3);
						if (!OF_A_WORLD.matcher(memories.group(1)).find() || value.matches("(?s)[\\w.]*(?:Map|Set|List)\\.(?:of|copyOf|ofEntries)\\(.*")) continue;
						found++;
						if (!value.startsWith("WorldMemory.")) missing.add(owner + "." + memories.group(2));
					}
					var held = HELD.matcher(source);
					while (held.find()) {
						String name = owner + "." + held.group(1);
						if (!CLEARED_BY_OWNER.contains(name)) missing.add(name);
					}
				}
			}
		}
		check(missing.isEmpty(), "static memory about a player or world that never goes through WorldMemory: " + missing);
		check(found >= 80, "the scan still finds the mod's memories, found " + found);
	}

	private static void aBodyThatLeftIsForgottenAtTheEndOfTheTick() throws ReflectiveOperationException {
		Map<ServerPlayer, String> memory = WorldMemory.perBody();
		Map<UUID, String> byId = WorldMemory.perWorld(new ConcurrentHashMap<>());
		ServerPlayer left = body(1);
		ServerPlayer stays = body(2);
		memory.put(left, "left");
		memory.put(stays, "stays");
		byId.put(new UUID(0L, 1L), "left");
		WorldMemory.left(left);
		check(memory.containsKey(left), "a body's memory is in place for the rest of the tick it left in");
		WorldMemory.forgetLeft();
		check(!memory.containsKey(left) && "stays".equals(memory.get(stays)), "only the body that left is forgotten");
		check(byId.size() == 1, "memory kept by id waits for the player to come back");
		memory.put(left, "again");
		WorldMemory.forgetLeft();
		check(memory.containsKey(left), "a body is forgotten once per leaving");
		WorldMemory.forgetAll();
	}

	private static void aRespawnedBodyKeepsItsMemory() throws ReflectiveOperationException {
		Map<ServerPlayer, String> memory = WorldMemory.perBody();
		Map<ServerPlayer, String> empty = WorldMemory.perBody();
		Map<ServerPlayer, String> ownTicks = WorldMemory.perLife();
		ServerPlayer dead = body(4);
		ServerPlayer other = body(5);
		ServerPlayer reborn = body(4);
		memory.put(dead, "seen");
		memory.put(other, "other");
		ownTicks.put(dead, "tick 9000");
		ownTicks.put(other, "tick 7");
		WorldMemory.respawned(reborn);
		check("seen".equals(memory.get(reborn)) && "other".equals(memory.get(other)) && memory.size() == 2, "a respawn changes no memory");
		// The key is weak: the memory lives as long as the body it is filed under.
		check(memory.keySet().stream().anyMatch(key -> key == reborn) && memory.keySet().stream().noneMatch(key -> key == dead),
				"the memory is filed under the new body, not under the dead one");
		check(ownTicks.get(reborn) == null && "tick 7".equals(ownTicks.get(other)), "what counts in the body's own ticks starts again with a new body");
		check(empty.isEmpty(), "nothing is made up for a body without memory");
		ownTicks.put(reborn, "tick 1");
		WorldMemory.left(reborn);
		check("seen".equals(memory.get(reborn)) && "tick 1".equals(ownTicks.get(reborn)), "a body that leaves in the tick it respawned in keeps its memory to the end of it");
		WorldMemory.forgetLeft();
		check("other".equals(memory.get(other)) && memory.size() == 1 && "tick 7".equals(ownTicks.get(other)) && ownTicks.size() == 1,
				"then nothing of the old or the new body is left, and others keep theirs");
		WorldMemory.forgetAll();
	}

	private static void everythingIsForgottenWhenTheServerStops() throws ReflectiveOperationException {
		Map<ServerPlayer, String> memory = WorldMemory.perBody();
		Map<UUID, String> byId = WorldMemory.perWorld(new ConcurrentHashMap<>());
		Set<UUID> ids = WorldMemory.perWorld(new HashSet<>());
		boolean[] ran = {false};
		WorldMemory.atStop(() -> ran[0] = true);
		memory.put(body(3), "value");
		byId.put(new UUID(0L, 3L), "value");
		ids.add(new UUID(0L, 3L));
		WorldMemory.forgetAll();
		check(memory.isEmpty() && byId.isEmpty() && ids.isEmpty() && ran[0], "a stopped server leaves nothing behind");
	}

	/** Entities are equal by their id, all these maps look at. */
	private static ServerPlayer body(int id) throws ReflectiveOperationException {
		var field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
		field.setAccessible(true);
		ServerPlayer player = (ServerPlayer) ((sun.misc.Unsafe) field.get(null)).allocateInstance(ServerPlayer.class);
		player.setId(id);
		return player;
	}

	private static void check(boolean condition, String message) {
		if (!condition) throw new AssertionError("WorldMemoryVerification: " + message);
		assertions++;
	}
}
