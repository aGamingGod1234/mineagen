package dev.agaminggod.mineagen.client.gui;

import dev.agaminggod.mineagen.client.compat.McClientCompat;
import dev.agaminggod.mineagen.control.AgentControlAgent;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.regex.Pattern;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.ItemStack;

/**
 * How far a bot is, as the game's own advancement frames: from wood to the dragon when it is out to beat the game, else
 * the steps of its plan. The dragon's road is read from the bot's advancements, which only a world this client hosts has.
 */
final class BoardRoad {
	/** Frame, gap, name, and the space to what follows. */
	static final int HEIGHT = 43;
	private static final int FRAME = 26;
	/** From one stop to the next, so that "Fortress" fits, and from the road's end to the middle of its last frame. */
	private static final int STOP_MINIMUM = 50;
	private static final int END = 20;

	enum Mark { DONE, HERE, AHEAD }

	/** {@code shape} is one of the game's advancement frames: task, goal or challenge. */
	record Stop(String name, String item, String shape, Mark mark) {
	}

	private record Leg(String key, String advancement, String item, String shape) {
	}

	private static final List<Leg> DRAGON = List.of(
			new Leg("wood", "story/root", "wooden_pickaxe", "task"),
			new Leg("stone", "story/mine_stone", "stone_pickaxe", "task"),
			new Leg("iron", "story/smelt_iron", "iron_ingot", "task"),
			new Leg("nether", "story/enter_the_nether", "flint_and_steel", "goal"),
			new Leg("fortress", "nether/find_fortress", "nether_brick", "task"),
			new Leg("blaze", "nether/obtain_blaze_rod", "blaze_rod", "task"),
			new Leg("eyes", "story/follow_ender_eye", "ender_eye", "task"),
			new Leg("end", "story/enter_the_end", "ender_pearl", "goal"),
			new Leg("dragon", "end/kill_dragon", "dragon_egg", "challenge"));

	private static final int EYES = 6;

	private static final Pattern BEAT = Pattern.compile(
			"(?i)\\b(?:beat|finish|complete|win)\\s+(?:(?:the|this|my|whole|entire|vanilla|hardcore)\\s+){0,3}(?:game|minecraft(?:\\s+(?:game|\\d+(?:\\.\\d+)*))?)"
			+ "(?=\\s*$|[^\\w\\s'\u2019-]|\\s+(?:[^\\w\\s]|(?:for|from|by|with|without|and|then|as|in|on|please|now|alone|solo|yourself|while|when|before|until|quickly|fast|asap|again|today|tonight|once|if|so|right|completely|properly|all)\\b))|"
			+ "\\b(kill|slay|defeat|beat|fight)\\b.{0,24}\\bdragon\\b");

	/** Empty until the world has told how far the bot is. */
	private List<Stop> dragon = List.of();
	private String reachedOf = "";

	static boolean toDragon(String goal) {
		return goal != null && BEAT.matcher(goal).find();
	}

	/** Asks the hosted world which legs the bot has behind it; the answer is there a moment later. */
	void read(Minecraft minecraft, AgentControlAgent agent) {
		if (!agent.agentId().equals(reachedOf)) {
			reachedOf = agent.agentId();
			dragon = List.of();
		}
		var server = minecraft.getSingleplayerServer();
		if (server == null || !toDragon(agent.currentGoal())) return;
		String of = reachedOf;
		server.execute(() -> {
			var player = server.getPlayerList().getPlayerByName(agent.playerName());
			if (player == null) return;
			BitSet found = new BitSet(DRAGON.size());
			for (int index = 0; index < DRAGON.size(); index++) {
				var advancement = server.getAdvancements().get(Identifier.withDefaultNamespace(DRAGON.get(index).advancement()));
				if (advancement != null && player.getAdvancements().getOrStartProgress(advancement).isDone()) found.set(index);
			}
			minecraft.execute(() -> {
				if (of.equals(reachedOf)) dragon = dragon(found);
			});
		});
	}

	/** Empty when there is nothing to show. */
	List<Stop> stops(AgentControlAgent agent, BoardNews news) {
		return !dragon.isEmpty() && agent.agentId().equals(reachedOf) && toDragon(agent.currentGoal()) ? dragon : news.road();
	}

	/**
	 * Only what the bot did is done. It stands at the first stop it still needs: one it got past without, such as stone when
	 * it found iron in a chest, stays grey. "Eyes" is the game's word for being in a stronghold, which it can stumble into early.
	 */
	static List<Stop> dragon(BitSet reached) {
		BitSet past = (BitSet) reached.clone();
		if (past.length() == EYES + 1 && !past.get(EYES - 1)) past.clear(EYES);
		int here = reached.nextClearBit(past.length());
		List<Stop> stops = new ArrayList<>(DRAGON.size());
		for (int index = 0; index < DRAGON.size(); index++) {
			Leg leg = DRAGON.get(index);
			stops.add(new Stop(Component.translatable("screen.mineagen.road." + leg.key()).getString(), leg.item(), leg.shape(),
					reached.get(index) ? Mark.DONE : index == here ? Mark.HERE : Mark.AHEAD));
		}
		return stops;
	}

	static List<Stop> ofPlan(List<BoardLiveView.Step> plan) {
		List<Stop> stops = new ArrayList<>(plan.size());
		for (BoardLiveView.Step step : plan) {
			stops.add(new Stop(step.label(), step.item(), "task", switch (step.status()) {
				case "complete" -> Mark.DONE;
				case "active" -> Mark.HERE;
				default -> Mark.AHEAD;
			}));
		}
		return stops;
	}

	/** The stretch of the road that fits, with the bot's place in it. */
	static List<Stop> stretch(List<Stop> stops, int width) {
		int fit = Math.max(1, (width - 2 * END) / STOP_MINIMUM + 1);
		if (stops.size() <= fit) return stops;
		int here = 0;
		for (int index = 0; index < stops.size(); index++) {
			if (stops.get(index).mark() == Mark.DONE) here = index;
			if (stops.get(index).mark() != Mark.HERE) continue;
			here = index;
			break;
		}
		int first = Math.clamp(here - fit / 3, 0, stops.size() - fit);
		return stops.subList(first, first + fit);
	}

	static void draw(GuiGraphicsExtractor graphics, Font font, AgentControlLayout.Bounds road, List<Stop> all) {
		List<Stop> stops = stretch(all, road.width());
		if (stops.isEmpty()) return;
		int count = stops.size(), y = road.top();
		int[] middle = middles(road, count, Math.max(ConsoleText.width(font, stops.getFirst().name()), ConsoleText.width(font, stops.getLast().name())));
		int room = count == 1 ? road.width() : middle[1] - middle[0];
		for (int index = 0; index + 1 < count; index++) {
			int from = middle[index] + FRAME / 2 - 1, to = middle[index + 1] - FRAME / 2 + 1;
			graphics.fill(from, y + 11, to, y + 15, ConsoleTheme.EDGE_DARK);
			graphics.fill(from, y + 12, to, y + 14, stops.get(index).mark() == Mark.DONE ? ConsoleTheme.WARNING : ConsoleTheme.EDGE_LIGHT);
		}
		for (int index = 0; index < count; index++) {
			Stop stop = stops.get(index);
			int x = middle[index] - FRAME / 2;
			boolean ahead = stop.mark() == Mark.AHEAD;
			Identifier frame = Identifier.withDefaultNamespace("advancements/" + stop.shape() + "_frame_"
					+ (stop.mark() == Mark.DONE ? "obtained" : "unobtained"));
			graphics.blitSprite(McClientCompat.GUI_TEXTURED, frame, x, y, FRAME, FRAME, ahead ? DIM : 0xFFFFFFFF);
			graphics.item(item(stop.item()), x + 5, y + 5);
			// Items can't be tinted, so what lies ahead is veiled inside its frame.
			if (ahead) graphics.fill(x + 4, y + 4, x + FRAME - 4, y + FRAME - 4, VEIL);
			if (stop.mark() == Mark.HERE) ConsoleDraw.ring(graphics, x - 2, y - 2, FRAME + 4, FRAME + 4, ConsoleTheme.WARNING);
			int color = stop.mark() == Mark.HERE ? ConsoleTheme.WARNING : ahead ? ConsoleTheme.MUTED : ConsoleTheme.TEXT;
			String name = ConsoleText.fit(font, stop.name(), Math.max(24, Math.min(room - 4, nameRoom(road, middle[index]))));
			ConsoleText.centered(graphics, font, name, middle[index], y + 30, color);
		}
	}

	/** From edge to edge while the names at both ends fit there, else each stop in the middle of its own column. */
	static int[] middles(AgentControlLayout.Bounds road, int count, int endName) {
		int[] middle = new int[count];
		int end = END;
		if (endName > 2 * (end + OVERHANG)) end = Math.min(road.width() / (2 * count), endName / 2);
		for (int index = 0; index < count; index++) {
			middle[index] = road.left() + end + (count == 1 ? 0 : (road.width() - 2 * end) * index / (count - 1));
		}
		return middle;
	}

	/** Into the frame's padding. */
	private static final int OVERHANG = 4;

	/** Names at both ends stay inside the frame. */
	private static int nameRoom(AgentControlLayout.Bounds road, int middle) {
		return 2 * Math.min(middle - road.left() + OVERHANG, road.right() - middle + OVERHANG);
	}

	private static final int DIM = 0xFF807E8A;
	private static final int VEIL = 0x9A3A3941;

	private static ItemStack item(String id) {
		Identifier key = Identifier.tryParse(id);
		return key == null ? ItemStack.EMPTY : BuiltInRegistries.ITEM.getOptional(key).map(ItemStack::new).orElse(ItemStack.EMPTY);
	}
}
