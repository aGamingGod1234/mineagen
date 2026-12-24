package dev.agaminggod.mineagen.client.gui;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import dev.agaminggod.mineagen.agent.AgentModelNames;
import dev.agaminggod.mineagen.client.control.PlanItemIcons;
import dev.agaminggod.mineagen.client.gui.ground.GroundWindow;
import dev.agaminggod.mineagen.control.AgentControlAgent;
import dev.agaminggod.mineagen.control.AgentControlPresentation;
import dev.agaminggod.mineagen.control.AgentControlResult;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.ItemStack;

/**
 * What the first page shows of the chosen bot: the window on it, its name and state, hearts and hotbar, then plan and
 * activity. Every value comes from {@link AgentBody} or the coordinator's live view; a part with no data is left out.
 */
final class BoardLiveView {
	static final int GAP = 16;
	static final int HOTBAR_WIDTH = 182;
	private static final int BAR_WIDTH = 81;
	/** Less room than this left of the hearts and hotbar cuts names off. */
	private static final int NAME_ROOM = 88;
	private static final int VITALS_GAP = 8;
	private static final int LINE = 11;

	private static final Identifier HEART_CONTAINER = Identifier.withDefaultNamespace("hud/heart/container");
	private static final Identifier HEART_FULL = Identifier.withDefaultNamespace("hud/heart/full");
	private static final Identifier HEART_HALF = Identifier.withDefaultNamespace("hud/heart/half");
	private static final Identifier FOOD_EMPTY = Identifier.withDefaultNamespace("hud/food_empty");
	private static final Identifier FOOD_FULL = Identifier.withDefaultNamespace("hud/food_full");
	private static final Identifier FOOD_HALF = Identifier.withDefaultNamespace("hud/food_half");
	private static final Identifier ARMOR_EMPTY = Identifier.withDefaultNamespace("hud/armor_empty");
	private static final Identifier ARMOR_FULL = Identifier.withDefaultNamespace("hud/armor_full");
	private static final Identifier ARMOR_HALF = Identifier.withDefaultNamespace("hud/armor_half");
	private static final Identifier HOTBAR = Identifier.withDefaultNamespace("hud/hotbar");
	private static final Identifier HOTBAR_SELECTION = Identifier.withDefaultNamespace("hud/hotbar_selection");
	private static final Identifier SLOT = Identifier.withDefaultNamespace("container/slot");

	record Parts(AgentControlLayout.Bounds mission, AgentControlLayout.Bounds activity) {
	}

	/** Read once per frame by the screen, so drawing reads no game state; {@code buttonsLeft} is where its buttons start. */
	record Frame(AgentControlAgent agent, AgentBody body, BoardNews news, BoardState state, String attention,
			int attentionColor, int buttonsLeft, List<BoardRoad.Stop> road) {
		/** Its body is close enough to be drawn, and alive. */
		boolean inSight() {
			return body != null && body.entity() != null && !dead();
		}

		boolean dead() {
			return AgentControlPresentation.stateCue(agent.state()) == AgentControlPresentation.StateCue.DEAD;
		}
	}

	private final Font font;

	BoardLiveView(Font font) {
		this.font = font;
	}

	static Parts parts(AgentControlLayout.Bounds lower) {
		int split = lower.left() + Math.max(0, (lower.width() - GAP) * 40 / 100);
		return new Parts(new AgentControlLayout.Bounds(lower.left(), lower.top(), split, lower.bottom()),
				new AgentControlLayout.Bounds(Math.min(lower.right(), split + GAP), lower.top(), lower.right(), lower.bottom()));
	}

	/** Where hearts and hotbar go; {@code hotbar} false leaves only the hearts, null leaves nothing. */
	record Vitals(int x, boolean hotbar) {
	}

	/** The hotbar keeps its place in the middle with buttons from {@code buttonsLeft} on. */
	static boolean leavesHotbar(AgentControlLayout.Bounds who, int buttonsLeft) {
		return buttonsLeft - VITALS_GAP >= (who.left() + who.right() + HOTBAR_WIDTH) / 2;
	}

	/** In the middle, pushed left by the buttons, and never so far that the name has no room. */
	static Vitals vitals(AgentControlLayout.Bounds who, int buttonsLeft, boolean hotbar) {
		int limit = buttonsLeft - VITALS_GAP;
		if (hotbar) {
			int x = Math.min((who.left() + who.right() - HOTBAR_WIDTH) / 2, limit - HOTBAR_WIDTH);
			if (x - who.left() >= NAME_ROOM) return new Vitals(x, true);
		}
		int x = Math.min(Math.max((who.left() + who.right() - HOTBAR_WIDTH) / 2, who.left() + NAME_ROOM), limit - BAR_WIDTH);
		return x - who.left() >= NAME_ROOM ? new Vitals(x, false) : null;
	}

	void render(GuiGraphicsExtractor graphics, MissionBoardLayout layout, Frame frame) {
		if (layout.window().height() > 0) window(graphics, layout.window(), frame);
		who(graphics, layout.who(), frame);
		AgentControlLayout.Bounds lower = layout.lower();
		if (lower.height() < 12) return;
		if (idle(frame)) {
			String line = tr("screen.mineagen.board.ready", frame.agent().displayName());
			ConsoleText.text(graphics, font, ConsoleText.fit(font, line, lower.width()), lower.left(), lower.top() + 4, ConsoleTheme.MUTED);
			return;
		}
		List<BoardRoad.Stop> stops = frame.road();
		if (!stops.isEmpty() && lower.height() >= BoardRoad.HEIGHT + 2 * LINE) {
			BoardRoad.draw(graphics, font, lower, stops);
			lower = new AgentControlLayout.Bounds(lower.left(), lower.top() + BoardRoad.HEIGHT, lower.right(), lower.bottom());
		}
		divider(graphics, lower.left(), lower.right(), lower.top() - 1);
		Parts parts = parts(lower);
		int x = parts.activity().left() - GAP / 2 - 1;
		graphics.fill(x, lower.top() + 6, x + 1, lower.bottom() - 2, LINE_DARK);
		graphics.fill(x + 1, lower.top() + 6, x + 2, lower.bottom() - 2, LINE_LIGHT);
		plan(graphics, below(parts.mission()), frame);
		activity(graphics, below(parts.activity()), frame);
	}

	private static AgentControlLayout.Bounds below(AgentControlLayout.Bounds part) {
		return new AgentControlLayout.Bounds(part.left(), Math.min(part.bottom(), part.top() + 6), part.right(), part.bottom());
	}

	private static final int LINE_DARK = 0xFF18171B;
	private static final int LINE_LIGHT = 0xFF34333A;

	private static void divider(GuiGraphicsExtractor graphics, int left, int right, int y) {
		graphics.fill(left, y, right, y + 1, LINE_DARK);
		graphics.fill(left, y + 1, right, y + 2, LINE_LIGHT);
	}

	/** No task, plan, decision, events, error or summary. */
	static boolean idle(Frame frame) {
		return frame.agent().currentGoal().isBlank() && frame.agent().lastSummary().isBlank() && frame.attention().isEmpty()
				&& !frame.dead() && frame.news().steps().isEmpty() && frame.news().events().isEmpty() && frame.news().doing() == null;
	}

	/** Under the idle bot's line. */
	static int ideasTop(AgentControlLayout.Bounds lower) {
		return lower.top() + 19;
	}

	private GroundWindow ground;
	private String groundOf = "";

	private void window(GuiGraphicsExtractor graphics, AgentControlLayout.Bounds well, Frame frame) {
		ConsoleDraw.well(graphics, well.left(), well.top(), well.width(), well.height(), ConsoleTheme.TRACK);
		if (!frame.agent().agentId().equals(groundOf)) {
			ground = new GroundWindow();
			groundOf = frame.agent().agentId();
		}
		int x0 = well.left() + 1, y0 = well.top() + 1, x1 = well.right() - 1, y1 = well.bottom() - 1;
		if (frame.inSight()) {
			ground.draw(graphics, x0, y0, x1, y1, frame.body().entity());
			return;
		}
		if (frame.dead() && ground.drawStill(graphics, x0, y0, x1, y1)) return;
		int middle = (well.left() + well.right()) / 2;
		String line = tr(frame.dead() ? "screen.mineagen.state.died" : "screen.mineagen.board.too_far");
		ConsoleText.centered(graphics, font, ConsoleText.fit(font, line, well.width() - 8), middle, (well.top() + well.bottom()) / 2 - 4,
				frame.dead() ? ConsoleTheme.ERROR : ConsoleTheme.MUTED);
	}

	private void who(GuiGraphicsExtractor graphics, AgentControlLayout.Bounds who, Frame frame) {
		AgentControlAgent agent = frame.agent();
		AgentBody body = frame.body();
		int left = who.left(), y = who.top() + 1;
		int right = frame.buttonsLeft() - VITALS_GAP;
		if (body != null && !frame.dead()) {
			Vitals vitals = vitals(who, frame.buttonsLeft(), body.knowsHotbar() || body.hasEquipment());
			if (vitals != null) {
				vitals(graphics, vitals, y - 1, body);
				right = vitals.x() - VITALS_GAP;
			}
		}
		String name = ConsoleText.fit(font, agent.displayName(), (right - left) / ConsoleDraw.TITLE_SIZE);
		ConsoleDraw.title(graphics, font, name, left, y, ConsoleTheme.TEXT);
		int after = left + ConsoleText.width(font, name) * ConsoleDraw.TITLE_SIZE + 6;
		String model = AgentModelNames.displayName(agent.provider(), agent.model());
		if (after + ConsoleText.width(font, model) <= right) ConsoleText.text(graphics, font, model, after, y + 7, ConsoleTheme.MUTED);
		BoardState state = frame.state();
		int stateY = y + 21;
		PixelMark shape = state.mark().shape();
		shape.draw(graphics, left + 1, stateY + (7 - shape.height()) / 2, state.mark().color());
		int textLeft = left + 11;
		String word = ConsoleText.fit(font, state.word(), right - textLeft);
		ConsoleText.text(graphics, font, word, textLeft, stateY, state.mark().color());
		int detailLeft = textLeft + ConsoleText.width(font, word) + 6;
		if (state.detail().isEmpty()) return;
		if (detailLeft + ConsoleText.width(font, state.detail()) <= right) {
			ConsoleText.text(graphics, font, state.detail(), detailLeft, stateY, ConsoleTheme.MUTED);
		} else {
			// Its own row under the hotbar, with the whole width.
			ConsoleText.text(graphics, font, ConsoleText.fit(font, state.detail(), who.right() - textLeft), textLeft, who.top() + MissionBoardLayout.WHO - 9, ConsoleTheme.MUTED);
		}
	}

	/** As the game's own screen draws them. */
	private void vitals(GuiGraphicsExtractor graphics, Vitals vitals, int y, AgentBody body) {
		int x = vitals.x(), right = x + HOTBAR_WIDTH;
		hearts(graphics, x, y, body.health(), body.maxHealth());
		if (!vitals.hotbar()) return;
		if (body.knowsFood()) food(graphics, right - 9, y, body.food());
		else if (body.armor() > 0) armor(graphics, right - BAR_WIDTH, y, body.armor());
		int bar = y + 11;
		// The hotbar when this client runs the world, else what it is sent: armour and both hands.
		if (body.knowsHotbar()) {
			graphics.blitSprite(RenderPipelines.GUI_TEXTURED, HOTBAR, x, bar, HOTBAR_WIDTH, 22);
			if (body.selectedSlot() >= 0 && body.selectedSlot() < 9) {
				graphics.blitSprite(RenderPipelines.GUI_TEXTURED, HOTBAR_SELECTION, x - 1 + body.selectedSlot() * 20, bar - 1, 24, 23);
			}
			for (int slot = 0; slot < 9; slot++) item(graphics, body.hotbar().get(slot), x + 3 + slot * 20, bar + 3);
			return;
		}
		int slots = body.equipment().size();
		int first = x + (HOTBAR_WIDTH - slots * 18) / 2;
		for (int index = 0; index < slots; index++) {
			graphics.blitSprite(RenderPipelines.GUI_TEXTURED, SLOT, first + index * 18, bar + 2, 18, 18);
			item(graphics, body.equipment().get(index), first + index * 18 + 1, bar + 3);
		}
	}

	private void item(GuiGraphicsExtractor graphics, ItemStack stack, int x, int y) {
		if (stack == null || stack.isEmpty()) return;
		graphics.item(stack, x, y);
		graphics.itemDecorations(font, stack, x, y);
	}

	private static void hearts(GuiGraphicsExtractor graphics, int x, int y, float health, float maxHealth) {
		int containers = Math.clamp((int) Math.ceil(maxHealth / 2F), 1, 10);
		int halves = Math.round(health);
		for (int index = 0; index < containers; index++) {
			int hx = x + index * 8;
			graphics.blitSprite(RenderPipelines.GUI_TEXTURED, HEART_CONTAINER, hx, y, 9, 9);
			if (halves >= index * 2 + 2) graphics.blitSprite(RenderPipelines.GUI_TEXTURED, HEART_FULL, hx, y, 9, 9);
			else if (halves == index * 2 + 1) graphics.blitSprite(RenderPipelines.GUI_TEXTURED, HEART_HALF, hx, y, 9, 9);
		}
	}

	/** Fills from the right, as in the game; {@code last} is the rightmost one's left edge. */
	private static void food(GuiGraphicsExtractor graphics, int last, int y, int food) {
		for (int index = 0; index < 10; index++) {
			int fx = last - index * 8;
			graphics.blitSprite(RenderPipelines.GUI_TEXTURED, FOOD_EMPTY, fx, y, 9, 9);
			if (food >= index * 2 + 2) graphics.blitSprite(RenderPipelines.GUI_TEXTURED, FOOD_FULL, fx, y, 9, 9);
			else if (food == index * 2 + 1) graphics.blitSprite(RenderPipelines.GUI_TEXTURED, FOOD_HALF, fx, y, 9, 9);
		}
	}

	private static void armor(GuiGraphicsExtractor graphics, int x, int y, int armor) {
		for (int index = 0; index < 10; index++) {
			int ax = x + index * 8;
			Identifier sprite = armor >= index * 2 + 2 ? ARMOR_FULL : armor == index * 2 + 1 ? ARMOR_HALF : ARMOR_EMPTY;
			graphics.blitSprite(RenderPipelines.GUI_TEXTURED, sprite, ax, y, 9, 9);
		}
	}

	/** Its steps with a tick, an arrow at the one under way, and boxes for what is left; its task while it has no plan. */
	private void plan(GuiGraphicsExtractor graphics, AgentControlLayout.Bounds panel, Frame frame) {
		int left = panel.left(), width = panel.width(), y = panel.top();
		int capacity = (panel.height() + 2) / LINE;
		if (capacity <= 0) return;
		List<Step> steps = frame.news().steps();
		if (steps.isEmpty()) {
			String goal = frame.agent().currentGoal();
			List<String> lines = wrap(goal.isBlank() ? tr("screen.mineagen.board.no_task") : goal, width, Math.max(1, capacity - 1));
			for (String line : lines) {
				ConsoleText.text(graphics, font, line, left, y, goal.isBlank() ? ConsoleTheme.MUTED : ConsoleTheme.TEXT);
				y += LINE;
			}
			if (!goal.isBlank() && lines.size() < capacity) ConsoleText.text(graphics, font, tr("screen.mineagen.board.no_plan"), left, y, ConsoleTheme.MUTED);
			return;
		}
		int active = 0;
		for (int index = 0; index < steps.size(); index++) {
			if (steps.get(index).status().equals("active")) {
				active = index;
				break;
			}
			if (steps.get(index).status().equals("complete")) active = Math.min(steps.size() - 1, index + 1);
		}
		int shown = Math.min(capacity, steps.size());
		int start = Math.clamp(active - Math.min(1, shown - 1), 0, steps.size() - shown);
		for (int index = start; index < start + shown; index++) {
			Step step = steps.get(index);
			int color = switch (step.status()) {
				case "complete" -> ConsoleTheme.MUTED;
				case "active" -> ConsoleTheme.WARNING;
				case "lost" -> ConsoleTheme.ERROR;
				default -> ConsoleTheme.TEXT;
			};
			switch (step.status()) {
				case "complete" -> PixelMark.TICK.draw(graphics, left + 1, y + 1, ConsoleTheme.ACCENT);
				case "active" -> PixelMark.ARROW.draw(graphics, left + 1, y, ConsoleTheme.WARNING);
				case "lost" -> PixelMark.BANG.draw(graphics, left + 2, y, ConsoleTheme.ERROR);
				default -> ConsoleDraw.ring(graphics, left + 2, y + 2, 4, 4, ConsoleTheme.SUBTLE);
			}
			// The last row says how many more there are, beside its own step.
			int hidden = index == start + shown - 1 ? steps.size() - start - shown : 0;
			String more = hidden > 0 ? tr("screen.mineagen.board.more_steps", hidden) : "";
			int moreWidth = more.isEmpty() ? 0 : ConsoleText.width(font, more) + 6;
			ConsoleText.text(graphics, font, ConsoleText.fit(font, step.label(), width - 13 - moreWidth), left + 13, y, color);
			if (hidden > 0) ConsoleText.text(graphics, font, more, left + width - moreWidth + 6, y, ConsoleTheme.MUTED);
			y += LINE;
		}
	}

	/** Newest first, each with how long ago; trouble stands above it all. */
	private void activity(GuiGraphicsExtractor graphics, AgentControlLayout.Bounds panel, Frame frame) {
		int left = panel.left(), width = panel.width(), y = panel.top();
		int capacity = (panel.height() + 2) / LINE;
		if (capacity <= 0) return;
		if (!frame.attention().isEmpty()) {
			for (String line : wrap(frame.attention(), width - TIMES, Math.min(2, capacity))) {
				ConsoleText.text(graphics, font, line, left + TIMES, y, frame.attentionColor());
				y += LINE;
				capacity--;
			}
			PixelMark.BANG.draw(graphics, left + TIMES - 11, panel.top(), frame.attentionColor());
		}
		List<Event> events = before(frame.news(), frame.state());
		if (frame.news().events().isEmpty()) {
			if (capacity <= 0) return;
			String summary = frame.agent().lastSummary();
			for (String line : wrap(summary.isBlank() ? tr("screen.mineagen.board.no_activity") : summary, width, capacity)) {
				ConsoleText.text(graphics, font, line, left, y, ConsoleTheme.MUTED);
				y += LINE;
			}
			return;
		}
		long now = System.currentTimeMillis();
		boolean newest = true;
		for (Event event : events) {
			if (capacity <= 0) return;
			String when = event.at() > 0 ? now - event.at() < 5_000L ? tr("screen.mineagen.board.just_now") : since(now - event.at()) : "";
			ConsoleText.text(graphics, font, when, left + TIMES - 8 - ConsoleText.width(font, when), y, ConsoleTheme.MUTED);
			String repeats = event.repeats() > 1 ? " x" + event.repeats() : "";
			int room = width - TIMES - ConsoleText.width(font, repeats);
			// The newest may take a second row; the rest are cut to one.
			List<String> rows = newest && capacity > 1 ? wrap(event.message(), room, 2) : List.of(ConsoleText.fit(font, event.message(), room));
			if (rows.isEmpty()) continue;
			boolean trouble = event.kind() == ActivityText.Kind.ERROR || event.kind() == ActivityText.Kind.WARNING;
			for (String row : rows) {
				ConsoleText.text(graphics, font, row, left + TIMES, y, trouble ? event.color() : newest ? ConsoleTheme.TEXT : ConsoleTheme.MUTED);
				y += LINE;
				capacity--;
			}
			ConsoleText.text(graphics, font, repeats, left + TIMES + ConsoleText.width(font, rows.getLast()), y - LINE, ConsoleTheme.MUTED);
			newest = false;
		}
	}

	/** The list without what the bot is at now, when the line under its name says that already. */
	static List<Event> before(BoardNews news, BoardState state) {
		Event doing = news.doing();
		if (doing == null || !doing.message().equals(state.detail()) && !doing.message().equals(state.word())) return news.events();
		return news.events().stream().filter(event -> event != doing).toList();
	}

	/** Room for how long ago, right-aligned before each line. */
	private static final int TIMES = 30;

	/** {@code item} is the id of the item that stands for it. */
	record Step(String label, String status, String item) {
	}

	static List<Step> steps(JsonObject live) {
		List<Step> steps = new ArrayList<>();
		if (live == null || !(live.get("plan") instanceof JsonObject plan) || !plan.has("steps") || !plan.get("steps").isJsonArray()) return steps;
		for (JsonElement element : plan.getAsJsonArray("steps")) {
			if (!(element instanceof JsonObject step)) continue;
			String label = string(step, "label");
			if (label.isEmpty()) label = string(step, "detail");
			if (label.isEmpty()) label = string(step, "id");
			if (label.isEmpty()) continue;
			String status = string(step, "status");
			steps.add(new Step(label, status.isEmpty() ? "pending" : status.toLowerCase(Locale.ROOT),
					PlanItemIcons.itemId(step)));
		}
		return steps;
	}

	record Event(ActivityText.Kind kind, String message, String job, String spot, int color, long at, int repeats) {
		/** Something it did, not something it thought or said. */
		boolean did() {
			return kind == ActivityText.Kind.ACTION || kind == ActivityText.Kind.ASIDE;
		}

		boolean thought() {
			return kind == ActivityText.Kind.THOUGHT;
		}
	}

	/** Newest first, in words ({@link ActivityText}); back-to-back repeats show once with a count. */
	static List<Event> events(JsonObject live) {
		List<Event> events = new ArrayList<>();
		if (live == null || !live.has("events") || !live.get("events").isJsonArray()) return events;
		for (JsonElement element : live.getAsJsonArray("events")) {
			if (!(element instanceof JsonObject event)) continue;
			ActivityText.Line line = ActivityText.of(string(event, "stage"), string(event, "message"));
			if (line == null) continue;
			long at = event.has("at") && event.get("at").isJsonPrimitive() && event.get("at").getAsJsonPrimitive().isNumber()
					? event.get("at").getAsLong() : 0L;
			if (!events.isEmpty() && events.getLast().message().equals(line.text())) {
				Event last = events.removeLast();
				events.add(new Event(line.kind(), line.text(), line.job(), line.spot(), last.color(), Math.max(at, last.at()), last.repeats() + 1));
				continue;
			}
			events.add(new Event(line.kind(), line.text(), line.job(), line.spot(), kindColor(line.kind()), at, 1));
		}
		java.util.Collections.reverse(events);
		return events;
	}

	static int kindColor(ActivityText.Kind kind) {
		return switch (kind) {
			case ACTION, ASIDE -> ConsoleTheme.TEXT;
			case THOUGHT, LIFE -> ConsoleTheme.MUTED;
			case SAID -> 0xFFB9E6C6;
			case WARNING -> ConsoleTheme.WARNING;
			case ERROR -> ConsoleTheme.ERROR;
		};
	}

	/** The call the bot is in, or its last one, in words; null when there is none a player would know. */
	static Event call(JsonObject live) {
		if (live == null || !(live.get("decision") instanceof JsonObject decision)) return null;
		ActivityText.Line line = ActivityText.of("tool", string(decision, "action"));
		return line == null ? null : new Event(line.kind(), line.text(), line.job(), line.spot(), kindColor(line.kind()), 0L, 1);
	}

	/** Thread token totals ("12.4k in  3.1k out"); empty with no usage. */
	static String usage(JsonObject live) {
		if (live == null || !(live.get("usage") instanceof JsonObject usage)) return "";
		long in = number(usage, "inputTokens"), out = number(usage, "outputTokens");
		if (in < 0 && out < 0) return "";
		return tr("screen.mineagen.board.usage", tokens(Math.max(0, in)), tokens(Math.max(0, out)));
	}

	static String tokens(long count) {
		if (count < 1_000L) return Long.toString(count);
		if (count < 1_000_000L) return String.format(Locale.ROOT, "%.1fk", count / 1_000D);
		return String.format(Locale.ROOT, "%.1fM", count / 1_000_000D);
	}

	static String since(long elapsedMs) {
		long seconds = Math.max(0L, elapsedMs / 1000L);
		if (seconds < 60L) return seconds + "s";
		if (seconds < 3600L) return (seconds / 60L) + "m";
		return (seconds / 3600L) + "h";
	}

	private static long number(JsonObject object, String key) {
		JsonElement value = object.get(key);
		return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber() ? value.getAsLong() : -1L;
	}

	private static String string(JsonObject object, String key) {
		JsonElement value = object.get(key);
		return value != null && value.isJsonPrimitive() ? value.getAsString().trim() : "";
	}

	private static String tr(String key, Object... args) {
		return Component.translatable(key, args).getString();
	}

	private record Paragraph(String text, int width, int maxLines) {
	}

	/** Wrapped once per text and place; what is no longer shown goes when a new view brings new text. */
	private final Map<Paragraph, List<String>> wrapped = new HashMap<>();

	private List<String> wrap(String text, int width, int maxLines) {
		if (wrapped.size() > 32) wrapped.clear();
		return wrapped.computeIfAbsent(new Paragraph(text, width, maxLines), this::wrapNow);
	}

	private List<String> wrapNow(Paragraph paragraph) {
		String text = paragraph.text();
		int width = paragraph.width(), maxLines = paragraph.maxLines();
		List<String> lines = AgentControlResult.wrap(text, Math.max(8, width), value -> ConsoleText.width(font, value));
		if (lines.size() <= maxLines) return lines;
		List<String> capped = new ArrayList<>(lines.subList(0, maxLines));
		capped.set(maxLines - 1, ConsoleText.fit(font, capped.get(maxLines - 1) + " " + lines.get(maxLines), width));
		return capped;
	}
}
