package dev.agaminggod.mineagen.server.conversation;

import static dev.agaminggod.mineagen.verification.Verify.assertEquals;
import static dev.agaminggod.mineagen.verification.Verify.assertTrue;
import static dev.agaminggod.mineagen.verification.Verify.deleteTree;

import com.mojang.authlib.GameProfile;
import com.mojang.serialization.Lifecycle;
import dev.agaminggod.mineagen.agent.AgentDomainException;
import dev.agaminggod.mineagen.agent.AgentGameMode;
import dev.agaminggod.mineagen.agent.AgentId;
import dev.agaminggod.mineagen.agent.AgentIdentity;
import dev.agaminggod.mineagen.agent.AgentLifecycleState;
import dev.agaminggod.mineagen.agent.AgentRecord;
import dev.agaminggod.mineagen.agent.AgentTransition;
import dev.agaminggod.mineagen.compat.TestDedicatedServerBase;
import dev.agaminggod.mineagen.server.AgentManager;
import dev.agaminggod.mineagen.server.AgentSavedData;
import dev.agaminggod.mineagen.server.WorldMemory;
import dev.agaminggod.mineagen.server.conversation.ConversationEvent.Wake;
import dev.agaminggod.mineagen.server.perception.PlayerObservationEvents;
import dev.agaminggod.mineagen.server.pov.AgentControlReservations;
import dev.agaminggod.mineagen.server.pov.PovMessageRelay;
import dev.agaminggod.mineagen.server.pov.PovReportOutbox;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Stream;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.ChatType;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundDisguisedChatPacket;
import net.minecraft.network.protocol.game.ClientboundSystemChatPacket;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.server.dedicated.DedicatedPlayerList;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.server.players.NameAndId;
import net.minecraft.server.players.PlayerList;
import net.minecraft.util.datafix.DataFixers;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.ChatVisiblity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.SavedDataStorage;
import net.minecraft.world.phys.Vec3;

/**
 * Who hears whom. People and bots talk in random games: typed messages, whispers, speech, public chat, bots talking to
 * bots and people. What everyone reads on their screen and what every bot is told is compared with a list kept by hand.
 */
public final class TalkingVerification {
	private static final int GAMES = 24, TURNS = 110;
	private static final String[] SMALL_TALK = { "nice house", "thanks", "how are you?", "there is a creeper behind you" };
	private static final String[] RESUMING = { "continue", "Resume.", "keep going" };
	private static final String[] KINDS = { "typed", "whispered", "over the limit", "to nobody", "resumed", "not theirs to resume", "in control, not resumed",
			"order from a guest", "bot to person", "bot to bot", "bot to bots only", "bot to all", "bot nearby", "spoke", "nobody near", "changed while speaking", "read public chat",
			"report", "world opened again", "waiting message reloaded", "forgotten waiting message", "seen through the body", "another bot" };

	private TalkingVerification() {
	}

	public static int verify() {
		try {
			TreeMap<String, Integer> seen = new TreeMap<>();
			int checks = 0;
			for (int game = 0; game < GAMES; game++) checks += new Game(game, seen).play();
			for (String kind : KINDS) assertTrue(seen.getOrDefault(kind, 0) >= 5, "enough turns with: " + kind + " " + seen);
			return checks;
		} catch (ReflectiveOperationException | IOException exception) {
			throw new AssertionError("the talk could not be played", exception);
		}
	}

	/** Somebody in the world, a person or a bot's body. */
	private static final class Someone {
		private String name;
		private UUID id;
		private ServerPlayer player;
		private boolean online = true;
		private boolean operator;
		private int x;
		private ResourceKey<Level> world;
		/** What should be on this screen after the turn. */
		private final List<String> lines = new ArrayList<>();
		// Only for a bot.
		private AgentId bot;
		private Someone driver;
		private long count;
		/** The original message expected on disk, even after several restarts. */
		private PendingConversationWake waiting;
		private final List<Long> wakes = new ArrayList<>();
		private final Map<Someone, Integer> wakesBy = new LinkedHashMap<>();
		private final List<String[]> publicChat = new ArrayList<>();
		private final List<String> told = new ArrayList<>();

		private long waitingSequence() {
			return waiting == null ? 0 : waiting.event().sequence();
		}

		private List<String> screen() {
			return ((Screen) player.connection).lines;
		}

		private boolean near(Someone other, int range) {
			return world == other.world && Math.abs(x - other.x) <= range;
		}
	}

	private static final class Game {
		private final int number;
		private final Random random;
		private final Map<String, Integer> seen;
		private final TalkServer server = allocate(TalkServer.class);
		private final DedicatedPlayerList list = allocate(DedicatedPlayerList.class);
		private AgentSavedData save = new AgentSavedData();
		private final AgentManager manager = allocate(AgentManager.class);
		private final Map<ResourceKey<Level>, ServerLevel> levels = new LinkedHashMap<>();
		private final List<Someone> people = new ArrayList<>(), bots = new ArrayList<>();
		private final Map<AgentId, List<String>> heard = new LinkedHashMap<>(), expected = new LinkedHashMap<>();
		private ServerAgentConversationRouter router;
		private int turn;
		private int made;
		private int checks;
		private String what = "";

		private Game(int number, Map<String, Integer> seen) throws ReflectiveOperationException {
			this.number = number;
			this.random = new Random(number * 31L + 7L);
			this.seen = seen;
			server.operators = new HashSet<>();
			put(server, MinecraftServer.class, "serverThread", Thread.currentThread());
			put(server, MinecraftServer.class, "playerList", list);
			put(server, MinecraftServer.class, "levels", levels);
			put(server, MinecraftServer.class, "scoreboard", new ServerScoreboard(server));
			put(manager, AgentManager.class, "server", server);
			put(manager, AgentManager.class, "savedData", save);
			var chat = new MappedRegistry<ChatType>(Registries.CHAT_TYPE, Lifecycle.stable());
			Registry.register(chat, ChatType.MSG_COMMAND_INCOMING, new ChatType(ChatType.DEFAULT_CHAT_DECORATION, ChatType.DEFAULT_CHAT_DECORATION));
			chat.freeze();
			var registries = new RegistryAccess.ImmutableRegistryAccess(List.of(chat));
			for (ResourceKey<Level> world : List.of(Level.OVERWORLD, Level.NETHER)) {
				ServerLevel level = allocate(ServerLevel.class);
				put(level, ServerLevel.class, "server", server);
				put(level, Level.class, "dimension", world);
				put(level, Level.class, "registryAccess", registries);
				levels.put(world, level);
			}
			for (String name : new String[] { "Ann", "Ben", "Cas" }) {
				Someone person = new Someone();
				person.name = name;
				person.id = AgentIdentity.offlinePlayerUuid(name);
				body(person, allocate(ServerPlayer.class), name);
				people.add(person);
			}
			for (int bot = 0; bot < 3; bot++) bots.add(newBot());
			operator(people.get(0), true);
			seat();
			open();
		}

		private Someone newBot() throws ReflectiveOperationException {
			Someone bot = new Someone();
			AgentRecord record = save.registry().create("codex", "gpt-6.1-sol", "low", "priority", Optional.of("Bot" + made++), AgentGameMode.SURVIVAL, now());
			bot.bot = record.agentId();
			bot.name = manager.displayName(record);
			String account = AgentIdentity.playerName(record.agentId(), record.profile());
			bot.id = AgentIdentity.offlinePlayerUuid(account);
			save.registry().attachEntity(bot.bot, bot.id, now());
			body(bot, allocate(carpet.patches.EntityPlayerMPFake.class), account);
			heard.put(bot.bot, new ArrayList<>());
			return bot;
		}

		private void body(Someone someone, ServerPlayer player, String account) throws ReflectiveOperationException {
			someone.player = player;
			player.setId(70_000 + number * 100 + server.bodies++);
			put(player, Entity.class, "uuid", someone.id);
			put(player, ServerPlayer.class, "server", server);
			put(player, Player.class, "gameProfile", new GameProfile(someone.id, account));
			put(player, ServerPlayer.class, "chatVisibility", ChatVisiblity.FULL);
			Screen screen = allocate(Screen.class);
			screen.player = player;
			screen.lines = new ArrayList<>();
			player.connection = screen;
			move(someone);
		}

		private void move(Someone someone) throws ReflectiveOperationException {
			// The voice reaches 48 blocks: 0 and 48 hear each other, 0 and 49 do not.
			someone.x = new int[] { 0, 10, 48, 49, 60, 97 }[random.nextInt(6)];
			someone.world = random.nextInt(4) == 0 ? Level.NETHER : Level.OVERWORLD;
			put(someone.player, Entity.class, "position", new Vec3(someone.x, 64, 0));
			put(someone.player, Entity.class, "level", levels.get(someone.world));
		}

		private void operator(Someone person, boolean may) {
			person.operator = may;
			if (may) server.operators.add(person.id);
			else server.operators.remove(person.id);
		}

		/** The player list as it is now. */
		private void seat() throws ReflectiveOperationException {
			List<ServerPlayer> players = new ArrayList<>();
			Map<UUID, ServerPlayer> byId = new LinkedHashMap<>();
			for (Someone someone : online()) {
				players.add(someone.player);
				byId.put(someone.id, someone.player);
			}
			put(list, PlayerList.class, "players", players);
			put(list, PlayerList.class, "playersByUUID", byId);
		}

		private void open() {
			router = new ServerAgentConversationRouter(manager, (event, order) -> {
				assertEquals(Optional.empty(), order, at("talk gives no order"));
				assertTrue(event.observedAtEpochMs() > 0, at("a message has a time"));
				heard.get(event.agentId()).add(line(event.sourceId(), event.sourceName(), event.operator(), event.audience(), event.kind(), event.text(),
						event.goalRevision(), event.sequence(), event.dimensionId(), event.wake()));
				assertEquals(event.agentId().toString(), event.recipientId(), at("a bot is told that it is meant"));
			});
		}

		private List<Someone> online() {
			return Stream.concat(people.stream(), bots.stream()).filter(someone -> someone.online).toList();
		}

		private List<Someone> operators() {
			return people.stream().filter(person -> person.online && person.operator).toList();
		}

		private <T> T any(List<T> from) {
			return from.get(random.nextInt(from.size()));
		}

		private String at(String text) {
			return text + " (game " + number + ", turn " + turn + ": " + what + ")";
		}

		private void came(String kind) {
			what = what.isEmpty() ? kind : what + ", " + kind;
			seen.merge(kind, 1, Integer::sum);
		}

		private AgentRecord record(Someone bot) {
			return save.registry().require(bot.bot);
		}

		private int play() throws ReflectiveOperationException, IOException {
			try {
				for (turn = 0; turn < TURNS; turn++) {
					what = "";
					turn(random.nextInt(100));
					look();
				}
				return checks;
			} finally {
				call(WorldMemory.class, "forgetAll");
			}
		}

		private void turn(int pick) throws ReflectiveOperationException, IOException {
			Someone person = any(people), bot = any(bots);
			// One guest talks to one bot far more than the others do.
			if (random.nextInt(3) == 0) {
				person = people.get(2);
				bot = bots.get(0);
			}
			if (pick < 28) tell(person, bot);
			else if (pick < 30) flood(bot);
			else if (pick < 34) goOnWhileDriven(bot);
			else if (pick < 50) botSays(bot);
			else if (pick < 62) speak(person);
			else if (pick < 72) publicChat(person, bot);
			else if (pick < 74) report(person, bot);
			else if (pick < 80) task(bot);
			else if (pick < 85) drive(person, bot);
			else if (pick < 89) move(any(online().isEmpty() ? people : online()));
			else if (pick < 91) operator(person, !person.operator);
			else if (pick < 94) comeOrGo(any(Stream.concat(people.stream(), bots.stream()).toList()));
			else if (pick < 96) another(bot);
			else if (pick < 98) openAgain();
			else {
				if (bot.waiting != null) came("forgotten waiting message");
				save.clearConversationWake(bot.bot);
				bot.waiting = null;
			}
		}

		/** Every screen and every bot against the list, which starts empty for the next turn. */
		private void look() throws ReflectiveOperationException {
			// Whoever drives a body reads what the body was sent, once.
			for (Someone bot : bots) {
				if (bot.driver == null || !bot.driver.online) continue;
				List<String> own = List.copyOf(bot.driver.lines);
				List<String> through = new ArrayList<>(bot.lines);
				through.addAll(bot.told);
				for (String line : through) {
					if (own.contains(line)) continue;
					came("seen through the body");
					bot.driver.lines.add("[" + bot.name + "] " + line);
				}
			}
			call(PovMessageRelay.class, "flush", MinecraftServer.class, server);
			for (Someone someone : Stream.concat(people.stream(), bots.stream()).toList()) {
				assertEquals(someone.lines, someone.screen(), at("the screen of " + someone.name));
				someone.lines.clear();
				someone.told.clear();
				someone.screen().clear();
				checks++;
			}
			for (Someone bot : bots) {
				assertEquals(expected.getOrDefault(bot.bot, List.of()), heard.get(bot.bot), at("what " + bot.name + " is told"));
				heard.get(bot.bot).clear();
				checks++;
			}
			expected.clear();
		}

		/** One message for a bot, in the order in which it should come. */
		private void hears(Someone bot, String sourceId, String sourceName, boolean operator, ConversationAudience audience, ConversationKind kind, String text,
				long revision, ResourceKey<Level> world, Wake wake) {
			bot.count = Math.max(bot.count, bot.waitingSequence()) + 1;
			expected.computeIfAbsent(bot.bot, ignored -> new ArrayList<>())
					.add(line(sourceId, sourceName, operator, audience, kind, text, revision, bot.count, name(world), wake));
		}

		/** Before a message that wakes the bot it gets the public chat it has not read. */
		private void catchUp(Someone bot, long revision) {
			if (!bot.online) return;
			for (String[] said : bot.publicChat) {
				Optional<Someone> by = people.stream().filter(person -> person.online && person.id.toString().equals(said[0])).findFirst();
				hears(bot, said[0], by.map(person -> person.name).orElse(""), by.map(person -> person.operator).orElse(false),
						ConversationAudience.PUBLIC, ConversationKind.PLAYER_MESSAGE, said[1], revision, bot.world, Wake.USUAL);
				came("read public chat");
			}
			bot.publicChat.clear();
		}

		private String talk(boolean operator, boolean paused) {
			String text = SMALL_TALK[random.nextInt(SMALL_TALK.length)] + " " + turn;
			int pick = random.nextInt(12);
			if (pick < 2 || paused && pick % 2 == 0) return RESUMING[random.nextInt(RESUMING.length)];
			if (pick == 3) return "wait";
			if (pick == 4) return "  " + text + "\t";
			if (pick == 5) return text + "x".repeat(600);
			return !operator && pick < 9 ? "get me " + (turn + 1) + " diamonds" : text;
		}

		/** The text as a bot and a screen get it: at most 512 letters, no blanks around it. */
		private static String cut(String text) {
			String bare = text.strip();
			return bare.length() > 512 ? bare.substring(0, 512) : bare;
		}

		/** A person's words can wake a paused bot only when that person may give orders and nobody is driving the bot. */
		private long afterWords(Someone bot, Someone person, boolean may, String text, AgentRecord before) {
			boolean paused = before.state() == AgentLifecycleState.PAUSED, resuming = List.of(RESUMING).contains(text);
			AgentRecord after = record(bot);
			if (!may && text.startsWith("get me")) came("order from a guest");
			if (paused && resuming && may && bot.driver == null) {
				came("resumed");
				assertTrue(after.state().isActive(), at("a paused bot goes on when it is told to"));
				assertEquals(before.goalRevision() + 1, after.goalRevision(), at("a bot that goes on"));
			} else {
				if (paused && resuming) came(may ? "in control, not resumed" : "not theirs to resume");
				assertEquals(before, after, at("words change nothing on a bot's task"));
			}
			checks++;
			return after.goalRevision();
		}

		private void tell(Someone person, Someone bot) {
			if (!person.online) return;
			boolean whisper = random.nextInt(3) == 0;
			AgentRecord before = record(bot);
			String text = talk(person.operator, before.state() == AgentLifecycleState.PAUSED), shown = cut(text);
			if (!bot.online) {
				came("to nobody");
				refused("RECIPIENT_OFFLINE", () -> router.deliverPlayerMessage(person.player, bot.bot, text));
				return;
			}
			came(whisper ? "whispered" : "typed");
			boolean wakes = person.operator || bot.wakes.size() < 12 && bot.wakesBy.getOrDefault(person, 0) < 6;
			if (!person.operator && wakes) {
				bot.wakes.add(0L);
				bot.wakesBy.merge(person, 1, Integer::sum);
			}
			DeliveryReceipt receipt = whisper ? router.deliverPlayerMessageFromNativeWhisper(person.player, bot.bot, text)
					: router.deliverPlayerMessage(person.player, bot.bot, text);
			long revision = afterWords(bot, person, person.operator, text, before);
			catchUp(bot, before.goalRevision());
			hears(bot, person.id.toString(), person.name, person.operator, ConversationAudience.DIRECT, ConversationKind.PLAYER_MESSAGE, shown,
					revision, person.world, wakes ? Wake.USUAL : Wake.CONTEXT);
			String line = person.name + " -> " + bot.name + ": " + shown;
			(wakes ? bot.lines : bot.told).add("[DM] " + line);
			for (Someone operator : operators()) {
				if (operator != bot.driver && !(whisper && operator == person)) operator.lines.add("[DM spy] " + line);
			}
			if (!whisper && !person.operator) person.lines.add("[DM] " + line);
			if (!wakes) {
				came("over the limit");
				person.lines.add(bot.name + " has a lot of messages right now and will read this one later.");
			}
			assertEquals(Stream.concat(Stream.of(bot.bot.toString()), operators().stream().map(operator -> operator.id.toString())).toList(),
					receipt.deliveredIds(), at("who got it"));
			var asked = manager.spokenRequests().find(bot.bot, bot.count).orElseThrow();
			assertEquals(shown + person.id + revision, asked.text() + asked.sourceId() + asked.goalRevision(), at("what the bot can take as its task"));
			checks += 2;
		}

		/** Guests who keep writing: neither one of them nor all together keep the bot busy. */
		private void flood(Someone bot) throws ReflectiveOperationException {
			List<Someone> guests = people.stream().filter(person -> person.online && !person.operator).toList();
			if (guests.isEmpty() || !bot.online) return;
			for (int message = 0; message < 14; message++) {
				tell(any(guests), bot);
				look();
			}
		}

		/** Somebody who may give orders tells a paused bot to go on while a person drives its body. */
		private void goOnWhileDriven(Someone bot) throws ReflectiveOperationException {
			if (operators().isEmpty() || !bot.online) return;
			if (bot.driver == null) drive(any(people), bot);
			while (record(bot).state() != AgentLifecycleState.PAUSED) task(bot);
			tell(any(operators()), bot);
		}

		private void botSays(Someone bot) {
			String text = SMALL_TALK[random.nextInt(SMALL_TALK.length)] + " " + turn;
			int pick = random.nextInt(8);
			if (!bot.online) {
				refused("AGENT_PLAYER_MISSING", () -> router.deliverAgentMessage(bot.bot, ConversationAudience.PUBLIC, "", text));
				return;
			}
			if (pick == 0) refused("MISSING_RECIPIENT", () -> router.deliverAgentMessage(bot.bot, ConversationAudience.DIRECT, " ", text));
			else if (pick < 3) direct(bot, any(people), text, true);
			else if (pick < 5) direct(bot, any(bots), text, random.nextInt(3) > 0);
			else {
				boolean all = pick == 5;
				came(all ? "bot to all" : "bot nearby");
				ConversationAudience audience = all ? ConversationAudience.PUBLIC : ConversationAudience.PROXIMITY;
				router.deliverAgentMessage(bot.bot, audience, "", text);
				for (Someone someone : online()) {
					if (!all && !bot.near(someone, 48)) continue;
					someone.lines.add((all ? "<" : "[Nearby] <") + bot.name + "> " + text);
					if (someone.bot != null && someone != bot) {
						hears(someone, bot.bot.toString(), bot.name, false, audience, ConversationKind.AGENT_MESSAGE, text, record(someone).goalRevision(), bot.world, Wake.USUAL);
					}
				}
			}
		}

		private void direct(Someone bot, Someone to, String text, boolean shown) {
			String id = to.bot != null && random.nextBoolean() ? to.bot.toString() : to.id.toString();
			if (!to.online) {
				came("to nobody");
				refused("RECIPIENT_OFFLINE", () -> router.deliverAgentMessage(bot.bot, ConversationAudience.DIRECT, id, text));
				return;
			}
			came(to.bot == null ? "bot to person" : shown ? "bot to bot" : "bot to bots only");
			if (shown) router.deliverAgentMessage(bot.bot, ConversationAudience.DIRECT, id, text);
			else router.deliverAgentMessageToAgents(bot.bot, ConversationAudience.DIRECT, id, text);
			if (to.bot != null && to != bot) {
				catchUp(to, record(to).goalRevision());
				hears(to, bot.bot.toString(), bot.name, false, ConversationAudience.DIRECT, ConversationKind.AGENT_MESSAGE, text, record(to).goalRevision(), bot.world, Wake.USUAL);
			}
			if (!shown) return;
			to.lines.add(to.bot == null ? "whisper from " + bot.name + ": " + text : "[DM] " + bot.name + " -> " + to.name + ": " + text);
			for (Someone operator : operators()) {
				if (operator != to && (to.driver == null || operator != to.driver)) operator.lines.add("[DM spy] " + bot.name + " -> " + to.name + ": " + text);
			}
		}

		/** Speech is meant for the bots that were near when it began; it is written down later. */
		private void speak(Someone person) throws ReflectiveOperationException {
			if (!person.online) return;
			int range = new int[] { 10, 48, 128 }[random.nextInt(3)], change = random.nextInt(10);
			// Orders are left out for somebody who may give them by the time the words arrive.
			String text = talk(person.operator || change == 1, bots.stream().anyMatch(bot -> record(bot).state() == AgentLifecycleState.PAUSED));
			ResourceKey<Level> world = person.world;
			List<Someone> near = new ArrayList<>(bots.stream().filter(bot -> bot.online && person.near(bot, range)).toList());
			var audience = router.capturePlayerProximitySpeechAudience(person.player, range);
			assertEquals(near.stream().map(bot -> bot.bot).toList(), audience.recipientAgentIds(), at("the bots within " + range + " blocks"));
			for (double wrong : new double[] { 0, -1, 128.5, Double.NaN }) {
				try {
					router.capturePlayerProximitySpeechAudience(person.player, wrong);
				} catch (IllegalArgumentException refused) {
					continue;
				}
				throw new AssertionError(at("nobody speaks " + wrong + " blocks far"));
			}
			came(near.isEmpty() ? "nobody near" : "spoke");
			if (change == 0) comeOrGo(person);
			else if (change == 1) operator(person, !person.operator);
			else if (change == 2) move(person);
			else if (change == 3 && !near.isEmpty()) comeOrGo(near.getFirst());
			else if (change == 4 && !near.isEmpty()) another(near.removeFirst());
			if (change < 5) came("changed while speaking");
			boolean may = person.online && person.operator;
			Map<Someone, AgentRecord> before = new LinkedHashMap<>();
			for (Someone bot : near) before.put(bot, record(bot));
			DeliveryReceipt receipt = router.deliverPlayerProximitySpeech(audience, text);
			assertEquals(near.stream().map(bot -> bot.bot.toString()).toList(), receipt.deliveredIds(), at("the bots that heard it"));
			for (Someone bot : near) {
				long revision = afterWords(bot, person, may, text, before.get(bot));
				if (may) catchUp(bot, before.get(bot).goalRevision());
				hears(bot, person.id.toString(), person.online ? person.name : "", may, ConversationAudience.PROXIMITY, ConversationKind.PROXIMITY_SPEECH, cut(text),
						revision, world, Wake.USUAL);
			}
			checks += 6;
		}

		/** Public chat is not passed on by itself: a bot reads it with the next message that wakes it. */
		private void publicChat(Someone person, Someone bot) throws ReflectiveOperationException {
			if (!bot.online) return;
			String from = random.nextInt(4) == 0 ? "server" : person.id.toString(), text = "<" + person.name + "> hello all " + turn;
			var stream = PlayerObservationEvents.class.getDeclaredMethod("stream", ServerPlayer.class);
			stream.setAccessible(true);
			Object events = stream.invoke(null, bot.player);
			var add = events.getClass().getDeclaredMethod("publicChat", String.class, String.class, long.class, String.class);
			add.setAccessible(true);
			add.invoke(events, from, text, turn, name(bot.world));
			bot.publicChat.add(new String[] { from, text });
		}

		private void report(Someone person, Someone bot) {
			came("report");
			String text = "I dug a tunnel " + turn;
			router.deliverTakeoverReport(new PovReportOutbox.Report(UUID.randomUUID(), person.id, person.name, bot.bot, name(Level.NETHER), text, now() + 60_000L));
			hears(bot, person.id.toString(), person.name, false, ConversationAudience.DIRECT, ConversationKind.PLAYER_MESSAGE, text, record(bot).goalRevision(), Level.NETHER, Wake.USUAL);
		}

		/** An idle bot gets a task, which may come with a message that waits in the save; a busy one is paused; a paused one goes on. */
		private void task(Someone bot) {
			AgentRecord before = record(bot);
			if (before.state().isActive()) {
				save.registry().stop(bot.bot, now());
				// The message belonged to the task that was paused.
				bot.waiting = null;
			} else if (before.state() == AgentLifecycleState.PAUSED) save.registry().resume(bot.bot, now());
			else {
				Someone from = people.getFirst();
				String order = "find a village for " + bot.name + " on turn " + turn;
				AgentTransition started = save.registry().start(bot.bot, order, now());
				bot.waiting = PendingConversationWake.create(new ConversationEvent(bot.bot, from.id.toString(), bot.bot.toString(), ConversationAudience.DIRECT,
						ConversationKind.PLAYER_MESSAGE, order, before.goalRevision(), now(), Math.max(1, bot.count), name(from.world), from.name, from.operator), started);
				save.stageConversationWake(bot.waiting);
			}
		}

		private void drive(Someone person, Someone bot) throws ReflectiveOperationException {
			if (bot.driver != null) letGo(bot);
			else if (person.online && bots.stream().noneMatch(other -> other.driver == person)) {
				bot.driver = person;
				call(AgentControlReservations.class, "reserve", MinecraftServer.class, server, AgentId.class, bot.bot, UUID.class, person.id);
				call(PovMessageRelay.class, "start", UUID.class, bot.id, UUID.class, person.id, String.class, bot.name);
			}
		}

		private void letGo(Someone bot) throws ReflectiveOperationException {
			call(AgentControlReservations.class, "release", MinecraftServer.class, server, AgentId.class, bot.bot, UUID.class, bot.driver.id);
			call(PovMessageRelay.class, "stop", UUID.class, bot.id, UUID.class, bot.driver.id);
			bot.driver = null;
		}

		private void comeOrGo(Someone someone) throws ReflectiveOperationException {
			someone.online = !someone.online;
			for (Someone bot : bots) {
				if (bot.driver != null && (bot == someone || bot.driver == someone)) letGo(bot);
			}
			seat();
		}

		/** The bot is removed and a new one takes its place. */
		private void another(Someone bot) throws ReflectiveOperationException {
			came("another bot");
			if (bot.driver != null) letGo(bot);
			save.clearConversationWake(bot.bot);
			save.registry().remove(bot.bot);
			router.removeAgent(bot.bot);
			bots.set(bots.indexOf(bot), newBot());
			seat();
		}

		/** The world is closed and opened: only the messages that wait in the save are still known. */
		private void openAgain() throws ReflectiveOperationException, IOException {
			came("world opened again");
			Path world = Files.createTempDirectory("mineagen-talking-");
			try {
				try (var storage = new SavedDataStorage(world, DataFixers.getDataFixer(), RegistryAccess.EMPTY)) {
					storage.set(AgentSavedData.TYPE, save);
					storage.saveAndJoin();
				}
				call(WorldMemory.class, "forgetAll");
				try (var storage = new SavedDataStorage(world, DataFixers.getDataFixer(), RegistryAccess.EMPTY)) {
					AgentSavedData loaded = storage.get(AgentSavedData.TYPE);
					assertTrue(loaded != null && loaded != save, at("a fresh save was read from disk"));
					save = loaded;
				}
			} finally {
				deleteTree(world);
			}
			put(manager, AgentManager.class, "savedData", save);
			put(manager, AgentManager.class, "spokenRequests", null);
			int waiting = 0;
			for (Someone bot : bots) {
				assertEquals(Optional.ofNullable(bot.waiting), manager.pendingConversationWake(bot.bot), at("message waiting for " + bot.name));
				if (bot.waiting != null) {
					came("waiting message reloaded");
					waiting++;
				}
				bot.count = bot.waitingSequence();
				bot.driver = null;
				bot.publicChat.clear();
				bot.wakes.clear();
				bot.wakesBy.clear();
			}
			assertEquals(waiting, manager.pendingConversationWakes().size(), at("no other recipient has a message"));
			checks += bots.size() + 2;
			open();
			// A new message must follow this bot's own saved sequence. The usual screen and listener checks run next.
			for (Someone bot : bots) if (bot.waiting != null) report(people.getFirst(), bot);
		}

		private void refused(String code, Runnable message) {
			checks++;
			try {
				message.run();
			} catch (AgentDomainException exception) {
				assertEquals(code, exception.code(), at("why it was refused"));
				return;
			}
			throw new AssertionError(at("a message to nobody is refused"));
		}
	}

	private static String line(String sourceId, String sourceName, boolean operator, ConversationAudience audience, ConversationKind kind, String text,
			long revision, long number, String world, Wake wake) {
		return "message " + number + " from " + sourceName + (operator ? " (operator) " : " ") + sourceId + " in " + world + ", " + audience + " " + kind + " " + wake
				+ ", task " + revision + ": " + text;
	}

	private static String name(ResourceKey<Level> world) {
		return world.identifier().toString();
	}

	private static long now() {
		return System.currentTimeMillis();
	}

	private static final class TalkServer extends TestDedicatedServerBase {
		private Set<UUID> operators;
		private int bodies;
		private TalkServer() { }
		@Override public LevelBasedPermissionSet getProfilePermissions(NameAndId profile) {
			return operators.contains(profile.id()) ? LevelBasedPermissionSet.GAMEMASTER : LevelBasedPermissionSet.ALL;
		}
	}

	/** Keeps what a player would read. */
	private static final class Screen extends ServerGamePacketListenerImpl {
		private List<String> lines;
		private Screen() { super(null, null, null, null); }
		@Override public void send(Packet<?> packet, io.netty.channel.ChannelFutureListener listener) {
			PovMessageRelay.observe(player, packet);
			if (packet instanceof ClientboundSystemChatPacket chat) lines.add((chat.overlay() ? "above the bar: " : "") + chat.content().getString());
			else if (packet instanceof ClientboundDisguisedChatPacket chat) {
				boolean whisper = chat.chatType().chatType().is(ChatType.MSG_COMMAND_INCOMING);
				lines.add((whisper ? "whisper from " : "chat from ") + chat.chatType().name().getString() + ": " + chat.message().getString());
			} else throw new AssertionError("a packet nobody expected: " + packet);
		}
	}

	/** Calls a static method that only its own package may call: its name, then type and value of each argument. */
	private static void call(Class<?> owner, String name, Object... arguments) throws ReflectiveOperationException {
		Class<?>[] types = new Class<?>[arguments.length / 2];
		Object[] values = new Object[types.length];
		for (int argument = 0; argument < types.length; argument++) {
			types[argument] = (Class<?>) arguments[argument * 2];
			values[argument] = arguments[argument * 2 + 1];
		}
		var method = owner.getDeclaredMethod(name, types);
		method.setAccessible(true);
		try {
			method.invoke(null, values);
		} catch (InvocationTargetException exception) {
			throw new AssertionError(name + " failed", exception.getCause());
		}
	}

	@SuppressWarnings("unchecked")
	private static <T> T allocate(Class<T> type) {
		try {
			return (T) unsafe().allocateInstance(type);
		} catch (ReflectiveOperationException exception) {
			throw new AssertionError(exception);
		}
	}

	private static void put(Object target, Class<?> owner, String name, Object value) throws ReflectiveOperationException {
		unsafe().putObject(target, unsafe().objectFieldOffset(owner.getDeclaredField(name)), value);
	}

	private static sun.misc.Unsafe unsafe() throws ReflectiveOperationException {
		var field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
		field.setAccessible(true);
		return (sun.misc.Unsafe) field.get(null);
	}
}
