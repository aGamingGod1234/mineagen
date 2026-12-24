package dev.agaminggod.mineagen.server;

import static dev.agaminggod.mineagen.verification.Verify.check;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.agaminggod.mineagen.server.perception.PlayerObservationEvents;
import dev.agaminggod.mineagen.server.pov.PovMessageRelay;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundSystemChatPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;

/**
 * People and bots read different copies of one chat line. Every line goes out twice, the way it did before the split and
 * through {@link AgentChatReporter#broadcast}, over Minecraft's own player list; what the bot's model can look up must match.
 */
public final class AgentChatSplitVerification {
	/** One line of every shape the reporter sends; {@code main} takes a file of recorded lines, one per row, for a larger run. */
	private static final List<String> LINES = List.of(
			"[Rook] dig to: Start a sheltered staircase down to the iron.",
			"[Rook] obtain: Craft a bucket before the lava pool.",
			"[Rook] Heading south for exposed iron",
			"[Rook] Couldn't finish moving to the next position: no route.",
			"[Rook] Can't find a path to the target.",
			"[Rook] Can't reach the target: blocked by oak leaves.",
			"[Rook] Obtained raw iron.",
			"[Rook] Entered the Nether.",
			"[Rook] Health is dangerously low.",
			"[Rook] Goal verified: minecraft:iron_ingot.",
			"[Rook] Finished the work. Waiting for your confirmation.",
			"[Rook] Still need iron ingot. I'll keep working.",
			"[Rook] Can't continue: provider failed.",
			"[Rook] Connection lost. Reconnect the coordinator, then resume or restart this task.",
			"[Rook] travel to: Walk the supported ledge down beside the lava, then cross to the far side of the cave and stop where the tunnel opens up.",
			"[GPT-6.2 Sol (2)] Prüfe die Höhle: \"zwei\" \\ Wege, §cRot 🪓");

	private AgentChatSplitVerification() { }

	public static void main(String[] args) throws Exception {
		net.minecraft.SharedConstants.tryDetectVersion();
		net.minecraft.server.Bootstrap.bootStrap();
		List<String> lines = args.length == 0 ? LINES : Files.readAllLines(Path.of(args[0]));
		System.out.println("PASS: " + verify(lines) + " chat split assertions over " + lines.size() + " lines");
	}

	public static int verify() { return verify(LINES); }

	private static int verify(List<String> lines) {
		try {
			Table before = new Table(1), after = new Table(2);
			PovSession.start(after.body.getUUID(), after.person.getUUID());
			long calm = PlayerObservationEvents.attentionSequence(after.body);
			int events = 0;
			for (String text : lines) {
				Component exact = line(text);
				PlayerObservationEvents.activityLine(exact, shown -> before.players.broadcastSystemMessage(shown, false));
				Component people = Component.literal("for people: " + text);
				AgentChatReporter.broadcast(after.players, exact, people);
				before.time++;
				after.time++;
				// The bot keeps only its newest events, so compare each line as it lands.
				JsonObject today = before.newest(), split = after.newest();
				check(today.equals(split), "the bot reads something else for: " + text + "\n" + today + "\n" + split);
				JsonObject todayInFull = before.inFull(today), splitInFull = after.inFull(split);
				check(todayInFull.equals(splitInFull), "the bot looks up something else for: " + text + "\n" + todayInFull + "\n" + splitInFull);
				check(splitInFull.get("text").getAsString().equals(text), "the bot reads today's line letter for letter: " + text);
				check(after.last(after.person) == people && after.last(after.body) == exact, "people get their own line: " + text);
				events++;
			}
			check(before.server.console.equals(after.server.console) && after.server.console.equals(lines), "the console keeps today's lines");
			check(before.count(before.person) == lines.size() && after.count(after.person) == lines.size(), "one line each, never two");
			check(before.count(before.body) == lines.size() && after.count(after.body) == lines.size(), "one line for each bot, never two");
			check(PlayerObservationEvents.attentionSequence(after.body) == calm, "a chat line never asks for the bot's attention");
			check(PovSession.pending() == 0, "someone in control of the bot does not get the bots' copy as well");
			AgentChatReporter.broadcast(after.players, line("[Rook] hi"), line("[Rook] hi"));
			after.body.sendSystemMessage(Component.literal("You can sleep only at night"), false);
			check(PovSession.pending() == 1, "a message only the body got still reaches the person in control");
			WorldMemory.forgetAll();
			return events * 4 + 6;
		} catch (ReflectiveOperationException exception) {
			throw new AssertionError("could not set up the chat split table", exception);
		}
	}

	private static Component line(String text) {
		int end = text.indexOf(']') + 1;
		return Component.literal(text.substring(0, end)).withStyle(ChatFormatting.AQUA)
				.append(Component.literal(text.substring(end)).withStyle(ChatFormatting.WHITE));
	}

	/** One bot and one person on a real player list, with no world or network behind them. */
	private static final class Table {
		final TableServer server = allocate(TableServer.class);
		final net.minecraft.server.dedicated.DedicatedPlayerList players = allocate(net.minecraft.server.dedicated.DedicatedPlayerList.class);
		final ServerPlayer body = allocate(carpet.patches.EntityPlayerMPFake.class);
		final ServerPlayer person = allocate(ServerPlayer.class);
		long time = 100;

		Table(int number) throws ReflectiveOperationException {
			server.console = new ArrayList<>();
			put(server, net.minecraft.server.MinecraftServer.class, "serverThread", Thread.currentThread());
			put(players, net.minecraft.server.players.PlayerList.class, "server", server);
			put(players, net.minecraft.server.players.PlayerList.class, "players", List.of(person, body));
			var level = allocate(net.minecraft.server.level.ServerLevel.class);
			put(level, net.minecraft.server.level.ServerLevel.class, "server", server);
			put(level, net.minecraft.world.level.Level.class, "dimension", net.minecraft.world.level.Level.OVERWORLD);
			var data = net.minecraft.world.level.storage.WritableLevelData.class;
			put(level, net.minecraft.world.level.Level.class, "levelData", java.lang.reflect.Proxy.newProxyInstance(data.getClassLoader(),
					new Class<?>[] {data}, (proxy, method, arguments) -> {
						if (method.getName().equals("getGameTime")) return time;
						throw new UnsupportedOperationException(method.getName());
					}));
			seat(body, level, number * 10);
			seat(person, level, number * 10 + 1);
		}

		private static void seat(ServerPlayer player, Object level, int id) throws ReflectiveOperationException {
			player.setId(id); // Events are kept per player, and players compare by this id.
			put(player, net.minecraft.world.entity.Entity.class, "level", level);
			put(player, net.minecraft.world.entity.Entity.class, "uuid", new UUID(7, id));
			put(player, ServerPlayer.class, "chatVisibility", net.minecraft.world.entity.player.ChatVisiblity.FULL);
			TableConnection connection = allocate(TableConnection.class);
			connection.player = player;
			connection.received = new ArrayList<>();
			player.connection = connection;
		}

		/** The newest event as every observation shows it, where a long text is cut short. */
		JsonObject newest() {
			JsonArray events = PlayerObservationEvents.snapshot(body).getAsJsonArray("events");
			JsonObject event = events.get(events.size() - 1).getAsJsonObject().deepCopy();
			event.remove("observedAtEpochMs");
			return event;
		}

		/** The same event with its whole text, as the model gets it when it asks. */
		JsonObject inFull(JsonObject shown) {
			JsonArray found = PlayerObservationEvents.page(body, shown.get("sequence").getAsLong() - 1, 0, 1).getAsJsonArray("entries");
			JsonObject event = found.get(0).getAsJsonObject().deepCopy();
			event.remove("observedAtEpochMs");
			return event;
		}

		Component last(ServerPlayer player) { return ((TableConnection) player.connection).received.getLast(); }

		int count(ServerPlayer player) { return ((TableConnection) player.connection).received.size(); }
	}

	/** Does what the packet hook (PlayerObservationEventsMixin) does, since mixins are not applied here. */
	private static final class TableConnection extends ServerGamePacketListenerImpl {
		List<Component> received;
		private TableConnection() { super(null, null, null, null); }
		@Override public void send(Packet<?> packet, io.netty.channel.ChannelFutureListener listener) {
			if (player instanceof carpet.patches.EntityPlayerMPFake) PlayerObservationEvents.capture(player, packet);
			PovMessageRelay.observe(player, packet);
			received.add(((ClientboundSystemChatPacket) packet).content());
		}
	}

	private static final class TableServer extends dev.agaminggod.mineagen.compat.TestDedicatedServerBase {
		List<String> console;
		private TableServer() { }
		@Override public void sendSystemMessage(Component message) { console.add(message.getString()); }
	}

	/** The takeover relay keeps its state to itself; nothing else needs to see it. */
	private static final class PovSession {
		static void start(UUID body, UUID operator) throws ReflectiveOperationException {
			var start = PovMessageRelay.class.getDeclaredMethod("start", UUID.class, UUID.class, String.class);
			start.setAccessible(true);
			start.invoke(null, body, operator, "Rook");
		}

		static int pending() throws ReflectiveOperationException {
			var pending = PovMessageRelay.class.getDeclaredField("PENDING");
			pending.setAccessible(true);
			return ((List<?>) pending.get(null)).size();
		}
	}

	@SuppressWarnings("unchecked")
	private static <T> T allocate(Class<T> type) {
		try { return (T) unsafe().allocateInstance(type); }
		catch (ReflectiveOperationException exception) { throw new AssertionError(exception); }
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
