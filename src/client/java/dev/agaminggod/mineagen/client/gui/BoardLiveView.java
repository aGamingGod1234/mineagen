package dev.agaminggod.mineagen.client.gui;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import dev.agaminggod.mineagen.agent.AgentModelNames;
import dev.agaminggod.mineagen.client.gui.ground.GroundWindow;
import dev.agaminggod.mineagen.control.AgentControlAgent;
import dev.agaminggod.mineagen.control.AgentControlPresentation;
import dev.agaminggod.mineagen.control.AgentControlResult;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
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
	private static final int STEP_ROW = 12;
	private static final int EVENT_ROW = 12;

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
	record Frame(AgentControlAgent agent, AgentBody body, JsonObject live, BoardState state, String attention,
			int attentionColor, int buttonsLeft) {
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
		divider(graphics, lower.left(), lower.right(), lower.top() - 1);
		Parts parts = parts(lower);
		int x = parts.activity().left() - GAP / 2 - 1;
		graphics.fill(x, lower.top() + 6, x + 1, lower.bottom() - 4, LINE_DARK);
		graphics.fill(x + 1, lower.top() + 6, x + 2, lower.bottom() - 4, LINE_LIGHT);
		mission(graphics, below(parts.mission()), frame);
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
				&& !frame.dead() && steps(frame.live()).isEmpty() && events(frame.live()).isEmpty() && decision(frame.live()).isEmpty();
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
			// Under the hotbar's lower edge, so it has the whole width.
			ConsoleText.text(graphics, font, ConsoleText.fit(font, state.detail(), who.right() - textLeft), textLeft, stateY + 11, ConsoleTheme.MUTED);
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

	static int dimensionColor(String id) {
		String path = id == null ? "" : id.substring(id.indexOf(':') + 1);
		return switch (path) {
			case "the_nether" -> 0xFFFF7A5C;
			case "the_end" -> 0xFFC79BFF;
			default -> ConsoleTheme.SUCCESS;
		};
	}

	private void heading(GuiGraphicsExtractor graphics, String text, String aside, int left, int right, int y) {
		ConsoleText.text(graphics, font, text, left, y, ConsoleTheme.MUTED);
		if (!aside.isEmpty()) ConsoleText.text(graphics, font, aside, right - ConsoleText.width(font, aside), y, ConsoleTheme.MUTED);
	}

	private void mission(GuiGraphicsExtractor graphics, AgentControlLayout.Bounds panel, Frame frame) {
		if (panel.height() < 24) return;
		int left = panel.left(), right = panel.right(), width = right - left;
		int y = panel.top();
		List<Step> steps = steps(frame.live());
		int done = (int) steps.stream().filter(step -> step.status().equals("complete")).count();
		heading(graphics, tr("screen.mineagen.board.mission"), steps.isEmpty() ? "" : tr("screen.mineagen.board.plan_progress", done, steps.size()),
				left, right, y);
		y += 13;
		AgentControlAgent agent = frame.agent();
		boolean noTask = agent.currentGoal().isBlank();
		List<String> goal = wrap(noTask ? tr("screen.mineagen.board.no_task") : agent.currentGoal(), width, 2);
		for (String line : goal) {
			graphics.text(font, line, left, y, noTask ? ConsoleTheme.MUTED : ConsoleTheme.TEXT, true);
			y += 10;
		}
		y += 4;
		if (steps.isEmpty()) {
			if (!noTask) graphics.text(font, ConsoleText.component(tr("screen.mineagen.board.no_plan")), left, y, ConsoleTheme.MUTED, true);
			return;
		}
		graphics.fill(left, y, right, y + 2, ConsoleTheme.TRACK);
		if (done > 0) graphics.fill(left, y, left + Math.max(2, width * done / steps.size()), y + 2, ConsoleTheme.ACCENT);
		y += 9;
		int capacity = Math.max(0, (panel.bottom() - 2 - y) / STEP_ROW);
		if (capacity == 0) return;
		int active = 0;
		for (int index = 0; index < steps.size(); index++) {
			if (steps.get(index).status().equals("active")) {
				active = index;
				break;
			}
			if (steps.get(index).status().equals("complete")) active = Math.min(steps.size() - 1, index + 1);
		}
		boolean overflow = steps.size() > capacity;
		int shown = overflow ? Math.max(1, capacity - 1) : steps.size();
		int start = overflow ? Math.clamp(active - shown / 3, 0, steps.size() - shown) : 0;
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
			String label = ConsoleText.fit(font, step.label(), width - 13);
			graphics.text(font, label, left + 13, y, color, true);
			y += STEP_ROW;
		}
		if (overflow) {
			int hidden = steps.size() - shown;
			ConsoleText.text(graphics, font, tr("screen.mineagen.board.more_steps", hidden), left + 13, y, ConsoleTheme.MUTED);
		}
	}

	private void activity(GuiGraphicsExtractor graphics, AgentControlLayout.Bounds panel, Frame frame) {
		if (panel.height() < 24) return;
		int left = panel.left(), right = panel.right(), width = right - left;
		int bottom = panel.bottom();
		int y = panel.top();
		JsonObject live = frame.live();
		heading(graphics, tr("screen.mineagen.board.activity"), "", left, right, y);
		y += 13;
		if (!frame.attention().isEmpty()) {
			List<String> lines = wrap(frame.attention(), width - 8, 2);
			graphics.fill(left, y - 1, left + 2, y - 3 + lines.size() * 10 + 2, frame.attentionColor());
			for (String line : lines) {
				graphics.text(font, ConsoleText.component(line), left + 8, y, frame.attentionColor(), true);
				y += 10;
			}
			y += 6;
		}
		long now = System.currentTimeMillis();
		int timeColumn = ConsoleText.width(font, "59m") + 8;
		String next = decision(live);
		if (!next.isEmpty() && y + 20 <= bottom) {
			ConsoleText.text(graphics, font, tr("screen.mineagen.board.next"), left, y, ConsoleTheme.ACCENT);
			List<String> lines = wrap(next, width - timeColumn, 2);
			for (String line : lines) {
				graphics.text(font, ConsoleText.component(line), left + timeColumn, y, ConsoleTheme.TEXT, true);
				y += 10;
			}
			y += 4;
		}
		List<Event> events = events(live);
		if (events.isEmpty()) {
			if (next.isEmpty()) {
				String summary = frame.agent().lastSummary();
				boolean none = summary.isBlank();
				for (String line : wrap(none ? tr("screen.mineagen.board.no_activity") : summary, width, Math.max(1, (bottom - y) / 10))) {
					graphics.text(font, ConsoleText.component(line), left, y, ConsoleTheme.MUTED, true);
					y += 10;
				}
			}
			return;
		}
		for (Event event : events) {
			if (y + EVENT_ROW > bottom + 2) break;
			String when = event.at() > 0 ? since(now - event.at()) : "";
			if (!when.isEmpty()) ConsoleText.text(graphics, font, when, left, y, ConsoleTheme.MUTED);
			String repeats = event.repeats() > 1 ? "  x" + event.repeats() : "";
			int repeatsWidth = repeats.isEmpty() ? 0 : ConsoleText.width(font, repeats);
			String message = ConsoleText.fit(font, event.message(), width - timeColumn - repeatsWidth);
			graphics.text(font, ConsoleText.component(message), left + timeColumn, y, event.color(), true);
			if (!repeats.isEmpty()) {
				ConsoleText.text(graphics, font, repeats, left + timeColumn + ConsoleText.width(font, message), y, ConsoleTheme.MUTED);
			}
			y += EVENT_ROW;
		}
	}
	record Step(String label, String status) {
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
			steps.add(new Step(label, status.isEmpty() ? "pending" : status.toLowerCase(Locale.ROOT)));
		}
		return steps;
	}

	record Event(ActivityText.Kind kind, String message, int color, long at, int repeats) {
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
				events.add(new Event(last.kind(), last.message(), last.color(), Math.max(at, last.at()), last.repeats() + 1));
				continue;
			}
			events.add(new Event(line.kind(), line.text(), kindColor(line.kind()), at, 1));
		}
		java.util.Collections.reverse(events);
		return events;
	}

	static int kindColor(ActivityText.Kind kind) {
		return switch (kind) {
			case ACTION -> ConsoleTheme.TEXT;
			case THOUGHT, LIFE -> ConsoleTheme.MUTED;
			case SAID -> 0xFFB9E6C6;
			case WARNING -> ConsoleTheme.WARNING;
			case ERROR -> ConsoleTheme.ERROR;
		};
	}

	/** The coordinator's next action and why; empty when it has none. */
	static String decision(JsonObject live) {
		if (live == null || !(live.get("decision") instanceof JsonObject decision)) return "";
		String action = string(decision, "action");
		String purpose = string(decision, "purpose");
		if (action.isEmpty()) return purpose;
		return purpose.isEmpty() ? action : action + ": " + purpose;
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

	private List<String> wrap(String text, int width, int maxLines) {
		List<String> lines = AgentControlResult.wrap(text, Math.max(8, width), value -> ConsoleText.width(font, value));
		if (lines.size() <= maxLines) return lines;
		List<String> capped = new ArrayList<>(lines.subList(0, maxLines));
		capped.set(maxLines - 1, ConsoleText.fit(font, capped.get(maxLines - 1) + " " + lines.get(maxLines), width));
		return capped;
	}
}
