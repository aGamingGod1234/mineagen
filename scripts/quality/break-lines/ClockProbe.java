import dev.agaminggod.mineagen.agent.AgentRecord;
import dev.agaminggod.mineagen.server.AgentSavedData;
import java.nio.file.*;
import java.util.*;
import net.minecraft.core.RegistryAccess;
import net.minecraft.util.datafix.DataFixers;
import net.minecraft.world.level.storage.SavedDataStorage;

/** Two bots, one working. Closes the world, opens it again, saves once more, opens it a third time. Counts the bots. */
public final class ClockProbe {
	public static void main(String[] args) throws Exception {
		net.minecraft.SharedConstants.tryDetectVersion();
		net.minecraft.server.Bootstrap.bootStrap();
		for (String scene : List.of("clock right, one thinking", "clock set back 1 h, one thinking", "clock set back 1 h, one cut off", "clock set back 1 h, one starting", "clock set back 1 h, both at rest")) {
			long made = System.currentTimeMillis() + (scene.contains("back") ? 3_600_000L : -3_600_000L);
			Path world = Files.createTempDirectory("clock-probe-");
			try (var storage = open(world)) {
				var data = storage.computeIfAbsent(AgentSavedData.TYPE);
				AgentRecord first = data.registry().create("codex", "gpt-6.1-sol", "low", Optional.of("Builder"), made);
				data.registry().create("codex", "gpt-6.1-sol", "low", Optional.of("Miner"), made);
				if (!scene.contains("rest")) data.registry().start(first.agentId(), "get wood", made);
				if (scene.contains("thinking")) data.registry().beginPlanning(first.agentId(), made);
				if (scene.contains("cut off")) data.registry().disconnect(first.agentId(), made);
				storage.saveAndJoin();
			}
			String opened;
			try (var storage = open(world)) {
				var data = storage.computeIfAbsent(AgentSavedData.TYPE);
				opened = data.registry().records().size() + " bots";
				data.registry().create("codex", "gpt-6.1-sol", "low", Optional.of("Later"), System.currentTimeMillis());
				storage.saveAndJoin();
			} catch (Throwable failure) {
				opened = "threw " + failure;
			}
			String third;
			try (var storage = open(world)) {
				var data = storage.get(AgentSavedData.TYPE);
				third = data == null ? "none" : data.registry().records().stream().map(bot -> bot.profile().userName().orElse("?")).toList().toString();
			}
			System.out.println("PROBE " + scene + ": saved 2 bots, opened " + opened + ", after one more save the file holds " + third);
		}
	}
	private static SavedDataStorage open(Path world) {
		return new SavedDataStorage(world, DataFixers.getDataFixer(), RegistryAccess.EMPTY);
	}
}
