package dev.agaminggod.mineagen.client.control;

import static dev.agaminggod.mineagen.verification.Verify.assertEquals;
import static dev.agaminggod.mineagen.verification.Verify.assertThrows;
import static dev.agaminggod.mineagen.verification.Verify.assertTrue;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.agaminggod.mineagen.control.AgentControlCatalog;
import dev.agaminggod.mineagen.control.LiveTaskViewPayload;
import java.awt.Color;
import java.awt.Point;
import java.awt.event.MouseEvent;
import java.awt.event.MouseWheelEvent;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.IntSupplier;
import java.util.stream.Collectors;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;

/**
 * The two desktop windows, read as a player reads them: what stands where, in which colour, and what a click there does.
 * Random bots, plans and window sizes. Nothing stands outside the window or over something else, the newest line is
 * there, turning the wheel shows the rest, and a click on a step tells about that step.
 */
public final class LiveWindowReadVerification {
	private static final int SCALE = 2;
	private static final String[] WORDS = { "wood", "iron", "cave", "dig", "a", "blaze", "the", "ladder", "portal", "42", "lava,", "sheep", "(near)", "creeper" };
	private static final String[] STATUSES = { "complete", "active", "lost", "pending" };
	private static final String[] KINDS = { "world", "inventory", "milestone", "manual" };
	private static final Map<String, Color> STAGES = Map.ofEntries(Map.entry("lifecycle", McUi.AQUA), Map.entry("planner", McUi.GOLD),
			Map.entry("decision", McUi.GOLD), Map.entry("provider", McUi.LIGHT_PURPLE), Map.entry("agent_message", McUi.GREEN), Map.entry("say", McUi.GREEN),
			Map.entry("chat", McUi.GREEN), Map.entry("retry", McUi.YELLOW), Map.entry("error", McUi.RED), Map.entry("failure", McUi.RED),
			Map.entry("tool", McUi.BLUE.brighter()), Map.entry("action", McUi.BLUE.brighter()), Map.entry("event", McUi.GRAY));

	private LiveWindowReadVerification() {
	}

	public static int verify() {
		StringBuilder repeated = new StringBuilder("abcabcabc");
		assertThrows(AssertionError.class, () -> olderStart(repeated, "", 6), "a blank redraw fails immediately");
		assertThrows(AssertionError.class, () -> olderStart(repeated, "ab", 6), "a redraw cannot skip a line");
		assertEquals(3, olderStart(repeated, "abc", 6), "the nearest earlier copy continues the log");
		int[] checks = { 3 };
		try {
			SwingUtilities.invokeAndWait(() -> {
				Function<String, String> names = LiveAgentWindows.names;
				Map<String, Object> before = new HashMap<>();
				String[] fields = { "latest", "roster", "lastSnapshot", "receivedAt", "displayName", "provider", "selected",
						"waitingStatus", "detailText", "graph", "terminalHits", "planHits" };
				try {
					for (String field : fields) before.put(field, field(field).get(null));
					LiveAgentWindows.names = id -> "Bot " + id;
					for (int scene = 0; scene < 40; scene++) checks[0] += new Scene(scene).log();
					for (int scene = 0; scene < 60; scene++) checks[0] += new Scene(1_000 + scene).plan();
				} catch (ReflectiveOperationException exception) {
					throw new AssertionError(exception);
				} finally {
					LiveAgentWindows.names = names;
					for (Map.Entry<String, Object> old : before.entrySet()) set(old.getKey(), old.getValue());
				}
			});
		} catch (InterruptedException | java.lang.reflect.InvocationTargetException exception) {
			throw new AssertionError(exception);
		}
		return checks[0];
	}

	/** The last match before the part already read must reach that part, even for repeated lines. */
	private static int olderStart(StringBuilder all, String shown, int boundary) {
		assertTrue(!shown.isEmpty(), "scrolling back must show log text");
		int start = all.lastIndexOf(shown, boundary - 1);
		assertTrue(start >= 0 && start + shown.length() >= boundary, "a notch back shows older lines without a gap");
		return start;
	}

	private static java.lang.reflect.Field field(String name) throws ReflectiveOperationException {
		java.lang.reflect.Field field = LiveAgentWindows.class.getDeclaredField(name);
		field.setAccessible(true);
		return field;
	}

	private static void set(String name, Object value) {
		try {
			field(name).set(null, value);
		} catch (ReflectiveOperationException exception) {
			throw new AssertionError(exception);
		}
	}

	private static final class Scene {
		private final int number;
		private final Random random;
		private final int width;
		private final int height;
		private final JsonObject view = new JsonObject();
		private String provider;
		private String state;
		private Color stateColor;

		private Scene(int number) {
			this.number = number;
			this.random = new Random(number * 31L + 5L);
			// As small as the windows can be made, up to a large one.
			this.width = random.nextInt(4) == 0 ? 620 : 620 + random.nextInt(900);
			this.height = random.nextInt(4) == 0 ? 380 : 380 + random.nextInt(700);
			view.addProperty("goalRevision", number);
			view.addProperty("revision", 7);
			view.addProperty("goal", words(1 + random.nextInt(12)));
			view.addProperty("active", random.nextBoolean());
			view.addProperty("verified", random.nextInt(3) == 0);
		}

		private String at(String text) {
			return text + " (scene " + number + ", window " + width + "x" + height + ")";
		}

		private String words(int count) {
			StringBuilder text = new StringBuilder();
			for (int index = 0; index < count; index++) text.append(index == 0 ? "" : " ").append(WORDS[random.nextInt(WORDS.length)]);
			return text.toString();
		}

		/** One word wider than the window, with no part twice. */
		private String longWord() {
			StringBuilder word = new StringBuilder();
			while (word.length() < 300) word.append((char) ('a' + random.nextInt(26)));
			return word.toString();
		}

		private void connection() {
			boolean online = random.nextInt(4) > 0, old = random.nextInt(3) == 0;
			String status = online ? "Connected" : "Coordinator offline; displayed data may be stale";
			set("lastSnapshot", new LiveTaskViewPayload.Snapshot(new UUID(1L, 2L), online, status, view.toString()));
			set("receivedAt", System.currentTimeMillis() - (old ? 5_000L : 0L));
			state = online && old ? "Live data is stale; waiting for coordinator" : status;
			stateColor = online && !old ? McUi.GREEN : McUi.RED;
			set("latest", view);
			set("displayName", "Rosa");
			set("selected", "2");
			provider = random.nextBoolean() ? "codex" : "claude";
			set("provider", provider);
		}

		/** What can be read. Only bots' cards, from {@code cards} down, may be cut off: they can be scrolled. */
		private List<DrawnText.Text> read(JPanel panel, IntSupplier cards) {
			DrawnText paper = new DrawnText(width, height);
			try {
				panel.paint(paper);
			} finally {
				paper.dispose();
			}
			List<DrawnText.Text> texts = new ArrayList<>(paper.texts());
			for (DrawnText.Text text : texts) {
				if (!text.whole() && text.place().getMaxY() <= cards.getAsInt()) throw new AssertionError(at("\"" + text.words() + "\" can be read whole, at " + text.place()));
			}
			texts.removeIf(text -> text.seen().isEmpty());
			for (int one = 0; one < texts.size(); one++) {
				for (int two = one + 1; two < texts.size(); two++) {
					if (texts.get(one).over(texts.get(two)) && !texts.get(two).words().startsWith("Scrolled back")) {
						throw new AssertionError(at("\"" + texts.get(one).words() + "\" and \"" + texts.get(two).words() + "\" stand over each other"));
					}
				}
			}
			return texts;
		}

		private JPanel panel(String name, Class<?>[] types, Object... with) {
			try {
				var constructor = Class.forName(LiveAgentWindows.class.getName() + "$" + name).getDeclaredConstructor(types);
				constructor.setAccessible(true);
				return (JPanel) constructor.newInstance(with);
			} catch (ReflectiveOperationException exception) {
				throw new AssertionError(exception);
			}
		}

		private static Object of(Object panel, String name) {
			try {
				var field = panel.getClass().getDeclaredField(name);
				field.setAccessible(true);
				return field.get(panel);
			} catch (ReflectiveOperationException exception) {
				throw new AssertionError(exception);
			}
		}

		/** The live terminal. */
		private int log() {
			JsonArray events = new JsonArray();
			StringBuilder all = new StringBuilder();
			Map<String, Color> tags = new HashMap<>();
			List<String> stages = STAGES.keySet().stream().sorted().toList();
			for (int count = random.nextInt(4) == 0 ? random.nextInt(3) : random.nextInt(30); count > 0; count--) {
				String stage = stages.get(random.nextInt(stages.size()));
				String message = random.nextInt(15) == 0 ? longWord() : words(1 + random.nextInt(40));
				JsonObject event = new JsonObject();
				event.addProperty("stage", (random.nextBoolean() ? "live_" : "") + stage);
				event.addProperty("message", message);
				events.add(event);
				tags.put("[" + stage + "]", STAGES.get(stage));
				all.append('[').append(stage).append(']').append(message.replace(" ", ""));
			}
			if (random.nextInt(8) > 0) view.add("events", events);
			else all = new StringBuilder("Noeventsyet.");
			JsonObject roster = random.nextInt(4) == 0 ? null : roster();
			set("roster", roster);
			connection();
			JPanel terminal = panel("TerminalView", new Class<?>[0]);
			terminal.setSize(width, height);

			IntSupplier strip = () -> roster == null ? Integer.MAX_VALUE : (int) of(terminal, "footerTopPx");
			List<DrawnText.Text> texts = read(terminal, strip);
			assertEquals("Rosa", texts.get(0).words(), at("the bot's name stands on top"));
			assertEquals(new Color(AgentControlCatalog.providerColor(provider)), texts.get(0).color(), at("the name has its provider's colour"));
			heading(texts.get(1), state);
			int cards = roster == null ? 0 : clicks(texts, "terminalHits");

			int bottom = strip.getAsInt();
			String newest = lines(texts, bottom, tags);
			assertTrue(newest.length() > 0 || all.isEmpty(), at("the log shows something"));
			assertTrue(all.toString().endsWith(newest), at("the log ends with the newest line: " + newest));
			long rows = texts.stream().filter(text -> text.place().getY() > 36 * SCALE && text.place().getMaxY() <= bottom && text.color().equals(Color.WHITE))
					.map(text -> text.place().getY()).distinct().count();
			assertTrue(rows >= 6 || newest.contentEquals(all), at("a long log shows at least six lines, not " + rows));
			// The wheel goes back three lines a notch; the log never has fewer than six.
			String seen = newest;
			int notches = 0;
			while (!seen.contentEquals(all)) {
				assertTrue(notches++ < 400, at("the wheel gets to the first line"));
				wheel(terminal, -1);
				List<DrawnText.Text> back = read(terminal, strip);
				assertTrue(back.stream().anyMatch(text -> text.words().startsWith("Scrolled back")), at("the window says it is scrolled back"));
				String shown = lines(back, bottom, tags);
				seen = all.substring(olderStart(all, shown, all.length() - seen.length()));
			}
			for (int notch = 0; notch < notches; notch++) wheel(terminal, 1);
			assertEquals(newest, lines(read(terminal, strip), bottom, tags), at("turning the wheel back ends at the newest line"));
			return 8 + 4 * notches + cards;
		}

		private void heading(DrawnText.Text text, String start) {
			assertTrue(cut(text.words(), start), at("under it stands how the connection is: " + text.words()));
			assertEquals(stateColor, text.color(), at("the connection's colour"));
		}

		/** Text that did not fit ends in three dots. The font has no middle dot. */
		private static boolean cut(String shown, String whole) {
			String text = shown.endsWith("...") ? shown.substring(0, shown.length() - 3) : shown;
			return whole.startsWith(text) || text.startsWith(whole);
		}

		private void wheel(JPanel panel, int notches) {
			panel.dispatchEvent(new MouseWheelEvent(panel, MouseEvent.MOUSE_WHEEL, 0L, 0, width / 2, 100, 0, false, MouseWheelEvent.WHEEL_UNIT_SCROLL, 3, notches));
		}

		/** The log's words without spaces, in reading order: tags in their colour, what was said in white. */
		private String lines(List<DrawnText.Text> texts, int bottom, Map<String, Color> tags) {
			StringBuilder read = new StringBuilder();
			texts.stream().filter(text -> text.place().getY() > 36 * SCALE && text.place().getMaxY() <= bottom)
					.filter(text -> tags.containsKey(text.words()) || text.color().equals(Color.WHITE))
					.sorted(Comparator.comparingDouble((DrawnText.Text text) -> text.place().getY()).thenComparingDouble(text -> text.place().getX()))
					.forEach(text -> {
						if (tags.containsKey(text.words()) && !tags.get(text.words()).equals(text.color())) throw new AssertionError(at("the colour of " + text.words()));
						read.append(text.words().replace(" ", ""));
					});
			return read.toString();
		}

		private JsonObject roster() {
			JsonObject roster = new JsonObject();
			JsonArray agents = new JsonArray();
			int count = 1 + random.nextInt(9);
			for (int index = 0; index < count; index++) {
				JsonObject agent = new JsonObject();
				agent.addProperty("agentId", String.valueOf(index));
				agent.addProperty("provider", index % 2 == 0 ? "codex" : "claude");
				agent.addProperty("model", index % 2 == 0 ? "gpt-6.1-sol" : "opus");
				agent.addProperty("effort", "high");
				agent.addProperty("calls", random.nextInt(900));
				agent.addProperty("busyPercent", random.nextInt(100));
				agent.addProperty("costUsd", random.nextInt(900) / 100.0);
				agents.add(agent);
			}
			roster.add("agents", agents);
			roster.add("accounts", new JsonArray());
			return roster;
		}

		/** Every bot's name that can be read is on that bot's card: a click there picks it. */
		private int clicks(List<DrawnText.Text> texts, String cards) {
			int found = 0;
			try {
				@SuppressWarnings("unchecked") List<UsageCards.Hit> hits = (List<UsageCards.Hit>) field(cards).get(null);
				for (DrawnText.Text text : texts) {
					if (!text.words().matches("Bot \\d")) continue;
					List<String> on = hits.stream().filter(hit -> hit.bounds().contains(text.seen())).map(UsageCards.Hit::agentId).toList();
					assertEquals(List.of(text.words().substring(4)), on, at("the card under " + text.words()));
					found++;
				}
			} catch (ReflectiveOperationException exception) {
				throw new AssertionError(exception);
			}
			assertTrue(found > 0, at("at least one bot's card can be clicked"));
			return found + 1;
		}

		/** The plan window: steps as cards, each right of or in a lower row than what it needs first. */
		private int plan() {
			int count = random.nextInt(12) == 0 ? 0 : 1 + random.nextInt(14);
			List<JsonObject> steps = new ArrayList<>();
			JsonArray order = new JsonArray();
			for (int index = 0; index < count; index++) {
				JsonObject step = new JsonObject();
				step.addProperty("id", "step" + index);
				// Its own first word, so that no two cards read the same.
				step.addProperty("label", "S" + index + "." + (random.nextInt(3) == 0 ? " " + words(1 + random.nextInt(12)) : ""));
				step.addProperty("kind", KINDS[random.nextInt(KINDS.length)]);
				step.addProperty("status", STATUSES[random.nextInt(STATUSES.length)]);
				step.addProperty("detail", words(4));
				JsonArray needs = new JsonArray();
				for (int other = 0; other < index; other++) if (random.nextInt(index + 1) == 0) needs.add("step" + other);
				step.add("dependsOn", needs);
				steps.add(step);
			}
			List<JsonObject> mixed = new ArrayList<>(steps);
			java.util.Collections.shuffle(mixed, random);
			mixed.forEach(order::add);
			JsonObject plan = new JsonObject();
			plan.add("steps", order);
			view.add("plan", plan);
			// In a small window many bots' cards leave the plan itself no room, so there they stay out of it.
			JsonObject roster = random.nextBoolean() ? null : roster();
			if (roster != null && height / SCALE - 58 - UsageCards.height(roster, width / SCALE - 12, true) < 100) roster = null;
			set("roster", roster);
			connection();
			JPanel graph = panel("Graph", new Class<?>[0]);
			set("graph", graph);
			JPanel window = panel("PlanView", new Class<?>[] { graph.getClass() }, graph);
			try {
				var data = graph.getClass().getDeclaredMethod("setData", JsonObject.class);
				data.setAccessible(true);
				data.invoke(graph, view);
			} catch (ReflectiveOperationException exception) {
				throw new AssertionError(exception);
			}
			window.setSize(width, height);
			window.doLayout();

			List<DrawnText.Text> texts = read(window, () -> Integer.MAX_VALUE);
			String goal = view.get("goal").getAsString();
			String title = (view.get("verified").getAsBoolean() ? "Verified goal: " : view.get("active").getAsBoolean() ? "Goal: " : "Last task: ") + goal;
			assertTrue(cut(texts.get(0).words(), title), at("the order stands on top: " + texts.get(0).words()));
			heading(texts.get(1), state);
			for (String legend : new String[] { "Complete / known", "Active", "Lost", "Pending" }) {
				assertTrue(texts.stream().anyMatch(text -> text.words().equals(legend) && text.color().equals(McUi.GRAY)), at("the colours are explained: " + legend));
			}
			if (count == 0) {
				assertTrue(texts.stream().anyMatch(text -> text.words().equals("Waiting for the agent's plan")), at("the window waits for a plan"));
				return 8;
			}
			assertTrue(LiveAgentWindows.detailText().startsWith("Select a step."), at("nothing is picked at first"));
			Map<String, DrawnText.Text> cards = new HashMap<>();
			for (JsonObject step : steps) {
				String label = step.get("label").getAsString(), first = label.split(" ")[0];
				List<DrawnText.Text> found = texts.stream().filter(text -> text.words().split(" ")[0].equals(first)).toList();
				assertEquals(1, found.size(), at("one card says " + first));
				cards.put(step.get("id").getAsString(), found.getFirst());
			}
			int dependencies = 0;
			for (JsonObject step : steps) {
				DrawnText.Text card = cards.get(step.get("id").getAsString());
				for (var needed : step.getAsJsonArray("dependsOn")) {
					dependencies++;
					DrawnText.Text before = cards.get(needed.getAsString());
					assertTrue(before.place().getX() < card.place().getX() || before.place().getMaxY() < card.place().getY(),
							at(card.words() + " stands after " + before.words()));
				}
				// A click a little inside the card's title tells about that step.
				Point click = new Point((int) card.place().getCenterX() - graph.getX(), (int) card.place().getCenterY() - graph.getY());
				graph.dispatchEvent(new MouseEvent(graph, MouseEvent.MOUSE_CLICKED, 0L, 0, click.x, click.y, 1, false));
				String says = says(step);
				assertTrue(LiveAgentWindows.detailText().startsWith(step.get("label").getAsString() + "\n\nState: " + says + "\nEvidence: " + step.get("kind").getAsString()),
						at("a click on " + card.words() + " tells about it: " + LiveAgentWindows.detailText()));
				assertTrue(LiveAgentWindows.detailText().contains(step.get("detail").getAsString()), at("with its details"));
				Color color = switch (step.get("status").getAsString()) {
					case "complete" -> McUi.GREEN;
					case "active" -> McUi.YELLOW;
					case "lost" -> McUi.RED;
					default -> McUi.GRAY;
				};
				DrawnText.Text under = texts.stream().filter(text -> text.color().equals(color) && cut(text.words(), says)
						&& Math.abs(text.place().getX() - card.place().getX()) < 60 && text.place().getY() > card.place().getY()
						&& text.place().getY() - card.place().getY() < 5 * card.place().getHeight()).findFirst().orElse(null);
				assertTrue(under != null, at("the card of " + card.words() + " says " + says + " in its colour"));
			}
			// What the click told is also what the window shows beside the plan, as far as it has room.
			String told = LiveAgentWindows.detailText().replaceAll("\\s", "");
			List<DrawnText.Text> after = read(window, () -> Integer.MAX_VALUE);
			String beside = after.stream().filter(text -> text.place().getX() > graph.getX() + graph.getWidth() && text.place().getY() > 36 * SCALE
							&& text.place().getMaxY() < graph.getY() + graph.getHeight())
					.sorted(Comparator.comparingDouble((DrawnText.Text text) -> text.place().getY())).map(text -> text.words().replace(" ", "")).collect(Collectors.joining());
			assertTrue(beside.length() > 20 && cut(beside, told), at("the details beside the plan: " + beside));
			return 9 + 4 * count + dependencies;
		}

		private static String says(JsonObject step) {
			String kind = step.get("kind").getAsString();
			return switch (step.get("status").getAsString()) {
				case "complete" -> kind.equals("world") ? "Known" : kind.equals("inventory") ? "In inventory" : "Complete";
				case "lost" -> "Lost: recovery needed";
				case "active" -> "In progress";
				default -> "Pending";
			};
		}
	}
}
