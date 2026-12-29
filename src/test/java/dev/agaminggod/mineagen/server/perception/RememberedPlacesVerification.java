package dev.agaminggod.mineagen.server.perception;

import static dev.agaminggod.mineagen.verification.Verify.assertEquals;
import static dev.agaminggod.mineagen.verification.Verify.assertTrue;
import static dev.agaminggod.mineagen.verification.Verify.deleteTree;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.agaminggod.mineagen.agent.AgentDeathSnapshot;
import dev.agaminggod.mineagen.compat.TestDedicatedServerBase;
import dev.agaminggod.mineagen.compat.TestServerLevelBase;
import dev.agaminggod.mineagen.compat.TestServerPlayerBase;
import dev.agaminggod.mineagen.server.perception.WalkedRoute.Point;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.phys.Vec3;

/**
 * What a bot remembers of its world, next to a list kept by hand: where it died, its nearest portal, where it walked, and
 * the wood, planks, tables and chests it saw. Random games with several bots, in which the world is saved, closed and
 * opened, breaks off without a save, cannot be written for a while, or has one bot's file damaged.
 */
public final class RememberedPlacesVerification {
	private static final String NETHER = "minecraft:the_nether", OVERWORLD = "minecraft:overworld";
	private static final int GAMES = 30, EVENTS = 80;
	private static final Map<String, String> THINGS = Map.of("minecraft:oak_log", "wood", "minecraft:crimson_stem", "wood", "minecraft:birch_wood", "wood",
			"minecraft:warped_hyphae", "wood", "minecraft:spruce_planks", "planks", "minecraft:crafting_table", "crafting table",
			"minecraft:chest", "chest", "minecraft:barrel", "chest");
	private static final List<String> OTHERS = List.of("minecraft:stone", "minecraft:ender_chest", "minecraft:lava", "minecraft:trapped_chest");
	private static final List<String> PORTALS = List.of("minecraft:nether_portal", "minecraft:end_portal", "minecraft:end_gateway");

	private static World server;

	private RememberedPlacesVerification() {
	}

	public static int verify() {
		try {
			Path root = Files.createTempDirectory("mineagen-remembered-places");
			Map<UUID, RouteMemory> before = new HashMap<>(RouteMemory.PLAYERS);
			Set<UUID> files = new HashSet<>(known());
			Object folder = field("saved").get(null);
			try {
				TreeMap<String, Integer> seen = new TreeMap<>();
				int checks = 0;
				for (int game = 0; game < GAMES; game++) checks += new Game(game, root.resolve("world" + game), seen).play();
				for (String kind : new String[] { "death", "portal", "walk", "sight", "another world", "saved", "opened", "broken off", "disk full", "damaged" }) {
					assertTrue(seen.getOrDefault(kind, 0) >= 5, "enough games with " + kind + ": " + seen);
				}
				return checks + nearDeath(root.resolve("death")) + caps(root.resolve("full"));
			} finally {
				RouteMemory.finishWrites();
				RouteMemory.PLAYERS.clear();
				RouteMemory.PLAYERS.putAll(before);
				known().clear();
				known().addAll(files);
				field("saved").set(null, folder);
				server = null;
				deleteTree(root);
			}
		} catch (ReflectiveOperationException | IOException exception) {
			throw new AssertionError("the remembered places could not be played", exception);
		}
	}

	/** What one bot should remember. */
	private static final class Known {
		private Point death;
		private Point portal;
		private final Map<Point, Point> walked = new LinkedHashMap<>();
		private final Map<Point, String> things = new LinkedHashMap<>();
		/** The two ends of its newest walk. */
		private Point first;
		private Point last;

		private Known copy() {
			Known copy = new Known();
			copy.death = death;
			copy.portal = portal;
			copy.walked.putAll(walked);
			copy.things.putAll(things);
			copy.first = first;
			copy.last = last;
			return copy;
		}
	}

	private static final class Game {
		private final int number;
		private final Random random;
		private final Path world;
		private final Map<String, Integer> seen;
		private final List<UUID> bots = new ArrayList<>();
		private Map<UUID, Known> now = new HashMap<>();
		/** As in the files: what is left when the game breaks off. */
		private Map<UUID, Known> saved = new HashMap<>();
		private int event;
		private String what = "";

		private Game(int number, Path world, Map<String, Integer> seen) throws ReflectiveOperationException, IOException {
			this.number = number;
			this.random = new Random(number * 17L + 3L);
			this.world = world;
			this.seen = seen;
			for (int bot = 0; bot < 3; bot++) {
				UUID id = new UUID(random.nextLong(), random.nextLong());
				bots.add(id);
				now.put(id, new Known());
				saved.put(id, new Known());
			}
			Files.createDirectories(world);
			open(world, bots);
		}

		private String at(String text) {
			return text + " (game " + number + ", event " + event + ": " + what + ")";
		}

		private void came(String kind) {
			what = kind;
			seen.merge(kind, 1, Integer::sum);
		}

		private int play() throws ReflectiveOperationException, IOException {
			int checks = 0;
			for (event = 0; event < EVENTS; event++) {
				UUID bot = bots.get(random.nextInt(bots.size()));
				int pick = random.nextInt(100);
				if (pick < 12) die(bot);
				else if (pick < 22) portal(bot);
				else if (pick < 50) walk(bot);
				else if (pick < 80) look(bot);
				else if (pick < 85) save();
				else if (pick < 89) close();
				else if (pick < 92) breakOff();
				else if (pick < 93) full();
				else if (pick < 94) damage(bot);
				else if (pick < 96) elsewhere(bot);
				else look(bot);
				for (UUID each : event % 8 == 7 ? bots : List.of(bot)) checks += compare(each);
			}
			RouteMemory.finishWrites();
			return checks;
		}

		private String dimension() {
			return random.nextInt(3) == 0 ? OVERWORLD : NETHER;
		}

		private Point spot(String dimension) {
			return new Point(dimension, random.nextInt(81) - 40, 40 + random.nextInt(60), random.nextInt(81) - 40);
		}

		private void die(UUID bot) {
			came("death");
			Point spot = spot(dimension());
			// Anywhere within the block, on both sides of zero.
			RouteMemory.died(bot, new AgentDeathSnapshot("fell", spot.dimension(), spot.x() + random.nextInt(1_000) / 1_000.0D, spot.y() + random.nextInt(1_000) / 1_000.0D,
					spot.z() + random.nextInt(1_000) / 1_000.0D, Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(), 1_000L));
			now.get(bot).death = spot;
			// It comes back somewhere else: the portal it knew is no longer the way home.
			now.get(bot).portal = null;
		}

		private void portal(UUID bot) {
			came("portal");
			Point spot = spot(dimension());
			RouteMemory.rememberPortal(bot, spot.dimension(), spot.x(), spot.y(), spot.z());
			now.get(bot).portal = spot;
		}

		/** A walk of its own, or on from where the last one ended. */
		private void walk(UUID bot) {
			came("walk");
			Known known = now.get(bot);
			Point at = known.last != null && random.nextBoolean() ? known.last : null;
			if (at == null) at = known.first = spot(dimension());
			List<int[]> steps = new ArrayList<>();
			for (int count = 1 + random.nextInt(12); count > 0; count--) {
				steps.add(new int[] { at.x(), at.y(), at.z() });
				known.walked.put(at, at);
				known.last = at;
				at = new Point(at.dimension(), at.x() + (random.nextBoolean() ? 1 : 0), at.y() + random.nextInt(3) - 1, at.z() + 1);
			}
			assertEquals(known.walked.size(), RouteMemory.remember(bot, known.last.dimension(), steps), at("the number of places walked"));
		}

		private void look(UUID bot) throws ReflectiveOperationException {
			came("sight");
			Known known = now.get(bot);
			Point eyes = known.last != null && random.nextBoolean() ? known.last : spot(dimension());
			JsonArray blocks = new JsonArray();
			List<String> names = new ArrayList<>(THINGS.keySet().stream().sorted().toList());
			names.addAll(OTHERS);
			names.addAll(PORTALS);
			for (int count = 1 + random.nextInt(6); count > 0; count--) {
				String name = names.get(random.nextInt(names.size()));
				// Now and then a place already known, where something else may stand by now.
				Point place = !known.things.isEmpty() && random.nextInt(3) == 0 ? known.things.keySet().iterator().next() : spot(eyes.dimension());
				if (!place.dimension().equals(eyes.dimension())) place = spot(eyes.dimension());
				JsonObject block = new JsonObject();
				block.addProperty("blockId", name);
				block.addProperty("x", place.x());
				block.addProperty("y", place.y());
				block.addProperty("z", place.z());
				blocks.add(block);
				known.things.remove(place);
				if (THINGS.containsKey(name)) known.things.put(place, name);
				if (PORTALS.contains(name) && (known.portal == null || !known.portal.dimension().equals(place.dimension()) || eyes.distance(place) < eyes.distance(known.portal))) known.portal = place;
				// Where it stood when it saw lava counts as a place it knows.
				if (name.equals("minecraft:lava")) known.walked.put(eyes, eyes);
			}
			ServerPlayer body = body(bot, eyes);
			RouteMemory.of(body).seen(body, blocks);
		}

		private void save() throws ReflectiveOperationException {
			came("saved");
			if (random.nextBoolean()) RouteMemory.worldSaved(server, true, false);
			else RouteMemory.saveAll(RouteMemory.folder(server));
			keep();
		}

		private void keep() {
			saved = new HashMap<>();
			now.forEach((bot, known) -> saved.put(bot, known.copy()));
		}

		private void close() throws ReflectiveOperationException {
			came("opened");
			RouteMemory.saveAll(RouteMemory.folder(server));
			RouteMemory.finishWrites();
			keep();
			open(world, bots);
		}

		/** The computer goes off: only what was saved is left. */
		private void breakOff() throws ReflectiveOperationException {
			came("broken off");
			RouteMemory.finishWrites();
			now = new HashMap<>();
			saved.forEach((bot, known) -> now.put(bot, known.copy()));
			open(world, bots);
		}

		/** Files cannot be written while something is in the way; the first save after that writes all of it. */
		private void full() throws ReflectiveOperationException, IOException {
			came("disk full");
			RouteMemory.finishWrites();
			Path folder = RouteMemory.folder(server), aside = world.resolve("aside");
			boolean was = Files.exists(folder);
			if (was) Files.move(folder, aside);
			else Files.createDirectories(folder.getParent());
			Files.writeString(folder, "in the way");
			RouteMemory.worldSaved(server, true, false);
			Files.delete(folder);
			if (was) Files.move(aside, folder);
			if (random.nextBoolean()) breakOff();
			else close();
		}

		/** One bot's file is damaged: that bot starts afresh, the others know everything. */
		private void damage(UUID bot) throws ReflectiveOperationException, IOException {
			close();
			came("damaged");
			Path file = RouteMemory.folder(server).resolve(bot + ".json");
			if (!Files.exists(file)) return;
			String text = Files.readString(file);
			Files.writeString(file, random.nextBoolean() ? text.substring(0, random.nextInt(text.length())) : text.replace("\"format\":1", "\"format\":2"));
			now.put(bot, new Known());
			saved.put(bot, new Known());
			open(world, bots);
		}

		/** Another world knows nothing of this one, and back here everything is as it was. */
		private void elsewhere(UUID bot) throws ReflectiveOperationException, IOException {
			close();
			came("another world");
			open(world.resolve("other" + event), bots);
			assertEquals("0 walked, died null", RouteMemory.of(body(bot, spot(NETHER))).facts(body(bot, spot(NETHER))).get("walkedCells").getAsInt() + " walked, died "
					+ place(RouteMemory.of(body(bot, spot(NETHER))).write(), "death"), at("another world starts with nothing remembered"));
			RouteMemory.saveAll(RouteMemory.folder(server));
			RouteMemory.finishWrites();
			open(world, bots);
		}

		private int compare(UUID bot) throws ReflectiveOperationException {
			Known known = now.get(bot);
			Point here = known.last != null && known.last.dimension().equals(NETHER) && random.nextBoolean() ? known.last : spot(NETHER);
			ServerPlayer body = body(bot, here);
			RouteMemory memory = RouteMemory.of(body);
			JsonObject file = memory.write();
			assertEquals(known.death, place(file, "death"), at("where it died"));
			assertEquals(known.portal, place(file, "portal"), at("its portal"));
			for (Point step : known.walked.keySet()) assertTrue(memory.stood(step), at("it knows it stood at " + step));
			if (known.last != null) {
				ServerPlayer end = body(bot, known.last);
				assertTrue(memory.path(end, known.first.dimension(), known.first.x(), known.first.y(), known.first.z()) != null, at("it knows the way back along its newest walk"));
			}
			Point never = new Point(NETHER, 500, 70, random.nextInt(9));
			assertTrue(!memory.stood(never), at("it knows it never stood at " + never));
			Map<Point, String> things = new HashMap<>();
			for (var value : file.getAsJsonArray("resources")) {
				JsonObject thing = value.getAsJsonObject();
				assertEquals(THINGS.get(thing.get("blockId").getAsString()), thing.get("kind").getAsString(), at("what kind of thing it is"));
				things.put(new Point(thing.get("dimension").getAsString(), thing.get("x").getAsInt(), thing.get("y").getAsInt(), thing.get("z").getAsInt()), thing.get("blockId").getAsString());
			}
			assertEquals(known.things, things, at("the things it saw"));

			// What the AI is told, standing in the Nether.
			JsonObject told = memory.facts(body);
			assertEquals(known.walked.size(), told.get("walkedCells").getAsInt(), at("how many places it is told it walked"));
			assertEquals(known.death, told.has("death") ? told(told.getAsJsonObject("death")) : null, at("where it is told it died"));
			Point home = known.portal != null && known.portal.dimension().equals(NETHER) ? known.portal : null;
			assertEquals(home, told.has("portal") ? told(told.getAsJsonObject("portal")) : null, at("the portal it is told of"));
			Map<String, Double> nearest = new TreeMap<>(), said = new TreeMap<>();
			known.things.forEach((place, name) -> {
				if (place.dimension().equals(NETHER)) nearest.merge(THINGS.get(name), place.distance(here), Math::min);
			});
			for (var value : told.getAsJsonArray("seenResources")) {
				JsonObject thing = value.getAsJsonObject();
				Point place = told(thing);
				assertEquals(thing.get("blockId").getAsString(), known.things.get(place), at("what it is told stands at " + place));
				said.put(thing.get("kind").getAsString(), place.distance(here));
			}
			assertEquals(nearest, said, at("the nearest of each kind"));
			return 14;
		}
	}

	/** A respawned bot can approach the place from behind a wall. The drop may still be there. */
	private static int nearDeath(Path world) throws ReflectiveOperationException, IOException {
		Files.createDirectories(world);
		UUID bot = new UUID(7L, 8L);
		Point death = new Point(NETHER, 0, 70, 0);
		open(world, List.of(bot));
		RouteMemory.rememberPortal(bot, NETHER, 5, 70, 0);
		RouteMemory.died(bot, new AgentDeathSnapshot("fell", NETHER, 0.5D, 70.0D, 0.5D,
				Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(), 1_000L));
		checkDeathReport(bot, death);
		RouteMemory.worldSaved(server, true, false);
		open(world, List.of(bot));
		checkDeathReport(bot, death);
		return 16;
	}

	private static void checkDeathReport(UUID bot, Point death) throws ReflectiveOperationException {
		ServerPlayer player = body(bot, new Point(NETHER, -3, 70, 0));
		JsonObject facts = RouteMemory.of(player).facts(player);
		JsonObject site = facts.getAsJsonObject("death");
		assertTrue(site != null, "a death is reported on approaching the site");
		assertEquals(death, told(site), "the bot is told where it died");
		assertTrue(!facts.has("portal"), "the portal from the previous life is gone");
		JsonObject hidden = site.getAsJsonObject("outOfSight");
		assertTrue(hidden != null, "the bot is told about hidden ground near its death");
		assertEquals(1, hidden.get("floorCells").getAsInt(), "one place a dropped item could land");
		assertEquals(1, hidden.get("outOfSight").getAsInt(), "the wall hides that place");
		JsonObject cell = hidden.getAsJsonArray("nearest").get(0).getAsJsonObject();
		assertEquals(new BlockPos(death.x(), death.y(), death.z()),
				new BlockPos(cell.get("x").getAsInt(), cell.get("y").getAsInt(), cell.get("z").getAsInt()), "where to look for drops");
		assertEquals("minecraft:stone", cell.get("cover").getAsString(), "what blocks the view");
	}

	/** Only the newest of very many things are kept, as many as the file holds. */
	private static int caps(Path world) throws ReflectiveOperationException, IOException {
		Files.createDirectories(world);
		UUID bot = new UUID(5L, 6L);
		open(world, List.of(bot, bot));
		ServerPlayer body = body(bot, new Point(NETHER, 0, 70, 0));
		for (int index = 0; index < 1_100; index++) {
			JsonArray one = new JsonArray();
			JsonObject block = new JsonObject();
			block.addProperty("blockId", "minecraft:chest");
			block.addProperty("x", index);
			block.addProperty("y", 70);
			block.addProperty("z", 0);
			one.add(block);
			RouteMemory.of(body).seen(body, one);
			// The first one is looked at again and again: it stays known.
			if (index % 100 == 99) {
				block.addProperty("x", 0);
				RouteMemory.of(body).seen(body, one);
			}
		}
		RouteMemory.saveAll(RouteMemory.folder(server));
		RouteMemory.finishWrites();
		open(world, List.of(bot, bot));
		List<Integer> kept = new ArrayList<>();
		for (var value : RouteMemory.of(body).write().getAsJsonArray("resources")) kept.add(value.getAsJsonObject().get("x").getAsInt());
		assertTrue(kept.contains(0), "the chest seen again last is still known");
		assertTrue(kept.contains(1_099) && kept.contains(200), "the newest chests are still known");
		assertTrue(kept.size() >= 1_000 && kept.size() < 1_100, "the list of chests stays bounded: " + kept.size());
		return 3;
	}

	private static Point told(JsonObject place) {
		return new Point(place.get("dimension").getAsString(), place.get("x").getAsInt(), place.get("y").getAsInt(), place.get("z").getAsInt());
	}

	private static Point place(JsonObject file, String name) {
		if (!file.has(name)) return null;
		JsonArray numbers = file.getAsJsonArray(name);
		return new Point(file.getAsJsonArray("dimensions").get(numbers.get(0).getAsInt()).getAsString(), numbers.get(1).getAsInt(), numbers.get(2).getAsInt(), numbers.get(3).getAsInt());
	}

	/** A game started in this folder with nothing in memory. The last one is a person, whose file is read when they join. */
	private static void open(Path world, List<UUID> everybody) throws ReflectiveOperationException {
		server = (World) unsafe().allocateInstance(World.class);
		server.folder = world;
		RouteMemory.PLAYERS.clear();
		known().clear();
		((Map<?, ?>) field("ARRIVING").get(null)).clear();
		UUID person = everybody.getLast();
		RouteMemory.readBots(server, everybody.stream().filter(id -> !id.equals(person) || everybody.getFirst().equals(id)).toList());
		RouteMemory.memory(person);
		RouteMemory.finishWrites();
		assertTrue(RouteMemory.memory(person) == RouteMemory.PLAYERS.get(person), "a person's file is there once it is read");
	}

	private static final class World extends TestDedicatedServerBase {
		private Path folder;

		private World() {
		}

		@Override
		public Path getWorldPath(LevelResource resource) {
			return folder;
		}
	}

	/** A single stone floor block at the death site, hidden from the west by a wall. */
	private static final class Ground extends TestServerLevelBase {
		private Ground() { super(null, null, null, null, null, null, false, 0L, null, false); }

		@Override public boolean hasChunkAt(BlockPos at) { return true; }
		@Override public boolean hasChunk(int x, int z) { return true; }
		@Override public FluidState getFluidState(BlockPos at) { return getBlockState(at).getFluidState(); }

		@Override public BlockState getBlockState(BlockPos at) {
			boolean stone = at.getX() == -1 || at.getX() == 0 && at.getY() == 69 && at.getZ() == 0;
			return (stone ? Blocks.STONE : Blocks.AIR).defaultBlockState();
		}
	}

	private static final class Body extends TestServerPlayerBase {
		private Body() { super(null, null, null, null); }

		@Override public boolean isDescending() { return false; }
		@Override public ItemStack getMainHandItem() { return ItemStack.EMPTY; }
	}

	private static ServerPlayer body(UUID bot, Point at) throws ReflectiveOperationException {
		ServerLevel level = (ServerLevel) unsafe().allocateInstance(Ground.class);
		put(level, Level.class, "dimension", at.dimension().equals(NETHER) ? Level.NETHER : Level.OVERWORLD);
		ServerPlayer body = (ServerPlayer) unsafe().allocateInstance(Body.class);
		body.setId(1);
		put(body, Entity.class, "uuid", bot);
		put(body, Entity.class, "level", level);
		put(body, Entity.class, "position", new Vec3(at.x(), at.y(), at.z()));
		put(body, Entity.class, "blockPosition", new BlockPos(at.x(), at.y(), at.z()));
		return body;
	}

	private static java.lang.reflect.Field field(String name) throws ReflectiveOperationException {
		java.lang.reflect.Field field = RouteMemory.class.getDeclaredField(name);
		field.setAccessible(true);
		return field;
	}

	/** Everybody with a file. */
	@SuppressWarnings("unchecked")
	private static Set<UUID> known() throws ReflectiveOperationException {
		return (Set<UUID>) field("SAVED").get(null);
	}

	private static void put(Object target, Class<?> owner, String name, Object value) throws ReflectiveOperationException {
		unsafe().putObject(target, unsafe().objectFieldOffset(owner.getDeclaredField(name)), value);
	}

	private static sun.misc.Unsafe unsafe() throws ReflectiveOperationException {
		java.lang.reflect.Field field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
		field.setAccessible(true);
		return (sun.misc.Unsafe) field.get(null);
	}
}
