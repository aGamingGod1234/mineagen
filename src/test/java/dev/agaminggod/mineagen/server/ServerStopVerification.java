package dev.agaminggod.mineagen.server;

import static dev.agaminggod.mineagen.verification.Verify.assertEquals;
import static dev.agaminggod.mineagen.verification.Verify.assertTrue;

import com.google.gson.JsonParser;
import dev.agaminggod.mineagen.compat.TestDedicatedServerBase;
import dev.agaminggod.mineagen.compat.TestServerLevelBase;
import dev.agaminggod.mineagen.server.perception.RouteMemory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.core.RegistryAccess;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.util.datafix.DataFixers;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.level.storage.SavedDataStorage;

/** Runs in the isolated runtime fixture JVM so the registered Fabric listeners never leak to other checks. */
final class ServerStopVerification {
	private ServerStopVerification() { }

	static int verify() throws Exception {
		var field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
		field.setAccessible(true);
		var unsafe = (sun.misc.Unsafe) field.get(null);
		var server = (Server) unsafe.allocateInstance(Server.class);
		var level = (Overworld) unsafe.allocateInstance(Overworld.class);
		server.root = Files.createDirectories(Path.of("shutdown-world"));
		unsafe.putObject(server, unsafe.objectFieldOffset(MinecraftServer.class.getDeclaredField("levels")), Map.of(Level.OVERWORLD, level));
		unsafe.putObject(server, unsafe.objectFieldOffset(MinecraftServer.class.getDeclaredField("scoreboard")), new ServerScoreboard(server));
		AgentServerRuntime.register();
		UUID removed = UUID.randomUUID(), walker = UUID.randomUUID();
		Path data = server.root.resolve("data");
		try (var storage = new SavedDataStorage(data, DataFixers.getDataFixer(), RegistryAccess.EMPTY)) {
			level.storage = storage;
			var saved = storage.computeIfAbsent(AgentSavedData.TYPE);
			AgentManager.get(server).setRuntimeHooks(new AgentRuntimeHooks() {
				@Override public void onServerStopping() {
					saved.bodiesRemoved(List.of(removed));
					level.failNextRead = true;
					throw new IllegalStateException("Injected manager stop failure");
				}
			});
			RouteMemory.remember(walker, "minecraft:overworld", List.of(new int[]{0, 64, 0}, new int[]{1, 64, 0}));
			ServerLifecycleEvents.SERVER_STOPPING.invoker().onServerStopping(server);
			assertTrue(level.failed, "the independent removal listener ran and failed after the manager failed");
			// Minecraft reaches this save only if the stopping event returns normally.
			storage.saveAndJoin();
		}
		try (var reopened = new SavedDataStorage(data, DataFixers.getDataFixer(), RegistryAccess.EMPTY)) {
			assertEquals(Set.of(removed), reopened.get(AgentSavedData.TYPE).removedBodies(),
					"the last change made by the failing handler reached the saved world");
		}
		Path route = RouteMemory.folder(server).resolve(walker + ".json");
		assertEquals(8, JsonParser.parseString(Files.readString(route)).getAsJsonObject().getAsJsonArray("footsteps").size(),
				"the later route listener wrote both footsteps before returning");
		return 3;
	}

	private static final class Server extends TestDedicatedServerBase {
		private Path root;
		@Override public Path getWorldPath(LevelResource resource) { return root; }
	}

	private static final class Overworld extends TestServerLevelBase {
		private SavedDataStorage storage;
		private boolean failNextRead;
		private boolean failed;

		private Overworld() { super(null, null, null, null, null, null, false, 0, List.of(), false); }

		@Override public SavedDataStorage getDataStorage() {
			if (failNextRead) {
				failNextRead = false;
				failed = true;
				throw new IllegalStateException("Injected removal check failure");
			}
			return storage;
		}
	}
}
