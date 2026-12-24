package dev.agaminggod.mineagen.server;

import static dev.agaminggod.mineagen.verification.Verify.assertEquals;
import static dev.agaminggod.mineagen.verification.Verify.assertTrue;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;
import dev.agaminggod.mineagen.agent.AgentRecord;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

/** What an owner's world folder keeps when a saved agent can't be read, and what is left in it when the agents go for good. */
public final class OwnersWorldFilesVerification {
	private OwnersWorldFilesVerification() {
	}

	public static int verify() throws Exception {
		verifyOneUnreadableAgentCostsNoOther();
		verifyUnreadableRestCostsNoAgent();
		verifyTheFileIsKeptOnce();
		verifyLeavingForGoodIsRemembered();
		verifyOnlyMineagensFilesGo();
		verifyWords();
		return 38;
	}

	private static AgentSavedData threeAgents() {
		AgentSavedData data = new AgentSavedData();
		for (String name : List.of("Miner", "Farmer", "Guard")) data.registry().create("gpt-5.6-luna", "low", Optional.of(name), 1_000L);
		return data;
	}

	private static JsonObject saved(AgentSavedData data) {
		return AgentSavedData.codec().encodeStart(JsonOps.INSTANCE, data).getOrThrow().getAsJsonObject();
	}

	private static AgentSavedData read(JsonObject saved) {
		return AgentSavedData.codec().parse(JsonOps.INSTANCE, saved).getOrThrow();
	}

	private static List<String> names(AgentSavedData data) {
		return data.registry().records().stream().map(record -> record.profile().userName().orElseThrow()).toList();
	}

	private static void verifyOneUnreadableAgentCostsNoOther() {
		JsonObject saved = saved(threeAgents());
		assertEquals(List.of(), read(saved).leftOut(), "a readable file leaves nothing out");
		JsonObject payload = JsonParser.parseString(saved.getAsJsonArray("payload_chunks").get(0).getAsString()).getAsJsonObject();
		payload.getAsJsonArray("agents").get(1).getAsJsonObject().addProperty("state", "A_STATE_OF_A_LATER_VERSION");
		// The agents are saved in the order of their random ids.
		List<String> all = names(read(saved));
		saved.add("payload_chunks", JsonOps.INSTANCE.createList(Stream.of(JsonOps.INSTANCE.createString(payload.toString()))));
		AgentSavedData read = read(saved);
		assertEquals(List.of(all.get(0), all.get(2)), names(read), "the agents this version can read are still there");
		assertEquals(1, read.leftOut().size(), "one agent is left out");
		assertTrue(read.leftOut().getFirst().startsWith(all.get(1) + " ("), "the console names the agent that is missing");
	}

	private static void verifyUnreadableRestCostsNoAgent() {
		JsonObject saved = saved(threeAgents());
		for (String field : List.of("conversation_wakes", "goal_drafts", "kill_ledger_chunks", "survival_progress_chunks", "operator_confirmation_chunks")) {
			saved.add(field, JsonOps.INSTANCE.createList(Stream.of(JsonOps.INSTANCE.createString("{\"written_by\":\"a later version\"}"))));
		}
		AgentSavedData read = read(saved);
		assertEquals(3, names(read).size(), "no agent is lost with a count or a message");
		assertEquals(5, read.leftOut().size(), "each of the five is named");
	}

	private static void verifyTheFileIsKeptOnce() throws Exception {
		Path world = Files.createTempDirectory("owners-world");
		try {
			Path file = AgentSavedData.savedFile(world);
			assertEquals("dimensions/minecraft/overworld/data/mineagen/codex_agents.dat", world.relativize(file).toString().replace('\\', '/'),
					"where Minecraft keeps the agents");
			assertEquals(null, AgentSavedData.keepUnread(file), "a new world has no file to keep");
			Files.createDirectories(file.getParent());
			Files.writeString(file, "what an owner had");
			Path kept = AgentSavedData.keepUnread(file);
			assertEquals("what an owner had", Files.readString(kept), "the copy holds what the file held");
			assertEquals(kept, AgentSavedData.keepUnread(file), "the same file is not kept twice");
			assertEquals(2L, files(world), "the file and its one copy");
		} finally {
			GoneForGood.clear(world, Set.of());
		}
	}

	private static void verifyLeavingForGoodIsRemembered() {
		AgentSavedData data = threeAgents();
		data.leaveForGood();
		assertTrue(!data.leavesForGood(), "nothing goes while an agent is here");
		AgentRecord miner = data.registry().records().getFirst();
		Set<UUID> body = AgentSavedData.bodies(miner);
		for (AgentRecord record : data.registry().records()) {
			Set<UUID> bodies = AgentSavedData.bodies(record);
			data.registry().remove(record.agentId());
			data.bodiesRemoved(bodies);
		}
		assertTrue(!data.leavesForGood(), "agents removed one by one leave Mineagen's files alone");
		data.leaveForGood();
		AgentSavedData read = read(saved(data));
		assertTrue(read.leavesForGood(), "a crash before the stop does not forget it");
		assertEquals(3, read.removedBodies().size(), "the three bodies are known after a restart");
		read.playerJoined(body.iterator().next());
		assertEquals(2, read.removedBodies().size(), "a player who comes in under that name keeps the files");
		read.playerJoined(UUID.randomUUID());
		assertEquals(2, read.removedBodies().size(), "any other player changes nothing");
		read.registry().create("gpt-5.6-luna", "low", Optional.of("Back"), 2_000L);
		assertTrue(!read.leavesForGood(), "a new agent keeps Mineagen in the world");
		playerWithTheBodyOfAnAgentStillHere();
		JsonObject older = saved(threeAgents());
		older.remove("player_bodies");
		older.remove("removed_bodies");
		older.remove("gone_for_good");
		assertEquals(3, names(read(older)).size(), "a file of an older version has neither field");
	}

	private static void playerWithTheBodyOfAnAgentStillHere() {
		AgentSavedData data = threeAgents();
		AgentRecord shared = data.registry().records().getFirst();
		UUID player = AgentSavedData.bodies(shared).iterator().next();
		data.playerJoined(player);
		assertTrue(data.removedBodies().isEmpty(), "the agent is still here");
		AgentSavedData read = read(saved(data));
		for (AgentRecord record : read.registry().records()) {
			Set<UUID> bodies = AgentSavedData.bodies(record);
			read.registry().remove(record.agentId());
			read.bodiesRemoved(bodies);
		}
		read.leaveForGood();
		assertTrue(read.leavesForGood(), "Mineagen's own files still go");
		assertTrue(!read.removedBodies().contains(player), "the player who shared an agent's body keeps their things");
		assertEquals(2, read.removedBodies().size(), "the other two bodies go");
	}

	private static void verifyOnlyMineagensFilesGo() throws Exception {
		Path world = Files.createTempDirectory("owners-world");
		UUID agent = UUID.randomUUID(), player = UUID.randomUUID();
		List<String> own = List.of("players/data/" + agent + ".dat", "players/data/" + agent + ".dat_old", "players/stats/" + agent + ".json",
				"players/advancements/" + agent + ".json", "data/mineagen-action-journal.json", "data/mineagen-route-memory/" + player + ".json",
				"dimensions/minecraft/overworld/data/mineagen/codex_agents.dat", "dimensions/minecraft/overworld/data/mineagen/player_names.dat");
		List<String> others = List.of("level.dat", "players/data/" + player + ".dat", "players/stats/" + player + ".json", "data/scoreboard.dat",
				"dimensions/minecraft/overworld/data/raids.dat", "dimensions/minecraft/overworld/region/r.0.0.mca");
		for (String name : Stream.concat(own.stream(), others.stream()).toList()) {
			Files.createDirectories(world.resolve(name).getParent());
			Files.writeString(world.resolve(name), name);
		}
		assertEquals(own.size(), GoneForGood.clear(world, Set.of(agent)), "every file of Mineagen and its agent is deleted");
		for (String name : own) assertTrue(!Files.exists(world.resolve(name)), name + " is gone");
		assertTrue(!Files.exists(world.resolve("dimensions/minecraft/overworld/data/mineagen")), "the folder goes too");
		for (String name : others) Files.delete(world.resolve(name));
		assertEquals(0L, files(world), "each file of the world and its players was still there");
		assertEquals(0, GoneForGood.clear(world, Set.of(agent)), "a second time finds nothing and does not fail");
	}

	private static void verifyWords() {
		assertTrue(GoneForGood.question(3, true).startsWith("This removes all 3 agents for good, with everything they carry. What they built stays. When the server stops"),
				"the question says what goes and what stays");
		assertTrue(GoneForGood.question(1, false).contains("When you leave this world"), "alone, there is no server to stop");
		assertTrue(GoneForGood.answer(2, 3, true).startsWith("2 of 3 agents are gone"), "a failure is not told as done");
	}

	private static long files(Path world) throws Exception {
		try (Stream<Path> walk = Files.walk(world)) {
			return walk.filter(Files::isRegularFile).count();
		}
	}
}
