package dev.agaminggod.mineagen.server.perception;

import com.google.gson.*;
import dev.agaminggod.mineagen.server.AgentServerRuntime;
import dev.agaminggod.mineagen.server.WorldMemory;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.LevelResource;

/** The ways bots walked. A memory belongs to the bot's UUID across bodies and dimensions, saved with the world one file per bot. Nothing reads a person's way, so none is kept. */
public final class RouteMemory {
	private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger(RouteMemory.class);
	private static final String[] RESOURCE_KINDS = { "wood", "planks", "crafting table", "chest" };
	static final Map<UUID, RouteMemory> PLAYERS = WorldMemory.perWorld(new HashMap<>());
	/** Players with a route file since before this server start: the only ones there is anything to read for. */
	private static final Set<UUID> SAVED = WorldMemory.perWorld(new HashSet<>());
	/** Files being read on the writer's thread. */
	private static final Map<UUID, java.util.concurrent.CompletableFuture<RouteMemory>> ARRIVING = WorldMemory.perWorld(new HashMap<>());
	/** Where they lie. */
	private static Path saved;
	/** Bots whose changed route the last ordinary autosave left for the next ticks, one each, oldest first. */
	private static final LinkedHashSet<UUID> WAITING = WorldMemory.perWorld(new LinkedHashSet<>());
	static final int FILE_FORMAT = 1;
	/** Saved footsteps: the newest this many, about twice what a long game walks. */
	static final int MAX_SAVED_FOOTSTEPS = 32_768;
	/** Per dimension, newest kept. */
	static final int MAX_SAVED_RESOURCES = 1_024;
	/** A file larger than this is not read: a full route is about 1.5 MB. */
	static final long MAX_FILE_BYTES = 8L << 20;
	private static java.util.concurrent.ExecutorService writer;
	private int changes;
	/** The stamp of the last file text handed to the writer; cleared by the writer when that write fails. */
	private volatile String savedStamp;
	private final WalkedRoute route = new WalkedRoute();
	private final Map<String, Long2ObjectLinkedOpenHashMap<ResourceEntry>> resources = new HashMap<>();
	private WalkedRoute.Point death;
	/** The last body seen here. Weak: this memory outlives a body that left for good, and a body holds its advancements, inventory and level. */
	private java.lang.ref.WeakReference<ServerPlayer> body;
	private boolean wasAlive;
	private WalkedRoute.Point lastPortal;
	private WalkedRoute.Point lastPosition;
	/** Footsteps the body stood on under open sky, oldest first: the ways out a retrace can walk back up to. */
	private final LinkedHashSet<WalkedRoute.Point> sky = new LinkedHashSet<>();
	static final int SKY_FOOTSTEPS = 4096;
	private Object wayUpKey;
	private JsonObject wayUp;
	private long wayUpAt;
	private int skyVersion;
	/** wayUp searches at most this often per bot: one search on a long route takes milliseconds. */
	static final long WAY_UP_EVERY_NANOS = 1_000_000_000L;
	private JsonObject deathSight;
	private long deathSightAt;
	/** The out-of-sight ground round the death spot is looked at again at most this often (up to 324 cells, a few rays each). */
	static final long DEATH_SIGHT_EVERY_NANOS = 1_000_000_000L;

	private record ResourceEntry(int x, int y, int z, byte kindIndex, String blockId) {
		JsonObject toJson(String dimension) {
			JsonObject r = new JsonObject();
			r.addProperty("blockId", blockId);
			r.addProperty("x", x);
			r.addProperty("y", y);
			r.addProperty("z", z);
			r.addProperty("kind", RESOURCE_KINDS[kindIndex]);
			r.addProperty("dimension", dimension);
			return r;
		}

		void writeTo(StringBuilder out, String dimension) {
			WalkedRoute.jsonString(out.append("{\"blockId\":"), blockId).append(",\"x\":").append(x).append(",\"y\":").append(y).append(",\"z\":").append(z);
			WalkedRoute.jsonString(WalkedRoute.jsonString(out.append(",\"kind\":"), RESOURCE_KINDS[kindIndex]).append(",\"dimension\":"), dimension).append('}');
		}
	}

	private RouteMemory() {}
	static RouteMemory blank() { return new RouteMemory(); }
	public static RouteMemory of(ServerPlayer p) { return memory(p.getUUID()); }
	static RouteMemory memory(UUID id) {
		RouteMemory known = PLAYERS.get(id);
		if (known != null) return known;
		RouteMemory memory = SAVED.contains(id) ? arrived(id) : new RouteMemory();
		// The bots' files are read at the start. A bot made since that already has one, or a person named in the setup
		// command, can come here with it still being read: until it is there, some ticks later, nothing is kept for them and
		// nothing is written over the file.
		if (memory == null) return new RouteMemory();
		PLAYERS.put(id, memory);
		return memory;
	}

	private static RouteMemory arrived(UUID id) {
		java.util.concurrent.CompletableFuture<RouteMemory> reading = ARRIVING.get(id);
		if (reading == null) {
			Path file = saved.resolve(id + ".json");
			ARRIVING.put(id, reading = java.util.concurrent.CompletableFuture.supplyAsync(() -> load(file), writer()));
		}
		RouteMemory memory = reading.getNow(null);
		if (memory != null) ARRIVING.remove(id);
		return memory;
	}

	/** At the server's start, while nobody plays: which players have a file, and what is in the bots' own, so a bot knows its ways from its first look. */
	public static void readBots(MinecraftServer started, Collection<UUID> bots) { readBots(folder(started), bots); }

	static void readBots(Path folder, Collection<UUID> bots) {
		saved = folder;
		try (var files = Files.newDirectoryStream(folder, "*.json")) {
			for (Path file : files) {
				String name = file.getFileName().toString();
				try { SAVED.add(UUID.fromString(name.substring(0, name.length() - ".json".length()))); }
				catch (IllegalArgumentException notAPlayer) { /* some other file */ }
			}
		} catch (java.nio.file.NoSuchFileException none) {
			return; // no route was ever saved here
		} catch (IOException | java.nio.file.DirectoryIteratorException unreadable) {
			LOGGER.warn("Could not list the saved route memories; starting without them", unreadable);
			return;
		}
		for (UUID bot : bots) if (SAVED.contains(bot)) PLAYERS.computeIfAbsent(bot, id -> load(folder.resolve(id + ".json")));
	}

	public static void died(UUID id, dev.agaminggod.mineagen.agent.AgentDeathSnapshot snapshot) {
		RouteMemory m = memory(id);
		m.death = new WalkedRoute.Point(snapshot.dimensionId(), (int) Math.floor(snapshot.x()), (int) Math.floor(snapshot.y()), (int) Math.floor(snapshot.z()));
		m.route.disconnect(); m.wasAlive = false; m.lastPosition = null; m.lastPortal = null; m.deathSightAt = 0L; m.changes++;
	}

	public static void register() {
		net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents.SERVER_STARTING.register(starting -> PLAYERS.clear());
		net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents.END_SERVER_TICK.register(ticking -> {
			for (ServerPlayer p : ticking.getPlayerList().getPlayers()) if (p instanceof carpet.patches.EntityPlayerMPFake) of(p).observe(p);
		});
		// With every world save, so a crash loses at most the footsteps since the last one and, after an ordinary autosave, the
		// one tick per changed route it takes to write them; a flushing save waits for the files on disk, as fixtures copy the world next.
		net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents.AFTER_SAVE.register(RouteMemory::worldSaved);
		// The start of a tick: the tick that saved the world is long enough, and a paused server does not come here.
		net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents.START_SERVER_TICK.register(ticking -> { if (!WAITING.isEmpty()) saveNext(folder(ticking)); });
		AgentServerRuntime.onServerStopping(stopping -> AgentServerRuntime.runStopSteps(
				() -> saveAll(folder(stopping)), RouteMemory::finishWrites, PLAYERS::clear));
	}

	/**
	 * An ordinary autosave leaves the routes to the ticks that follow. All at once goes a save somebody asked for (forced or
	 * flushing), and the one Minecraft makes as its ticks stop: a single-player world behind its menu, a server with
	 * nobody on. A bot counts as on: with only bots the ticks go on, and so does the queue.
	 */
	static void worldSaved(MinecraftServer server, boolean flush, boolean force) {
		// No player list yet when the server failed to start.
		if (flush || force || server.isPaused() || server.getPlayerList() == null || server.getPlayerList().getPlayers().isEmpty()) saveAll(folder(server));
		else saveSoon();
		if (flush) awaitWrites();
	}

	/** Save-point setup only: a regenerated world carries the walked way home this way. Returns the remembered footstep count. */
	public static int remember(UUID id, String dimension, List<int[]> footsteps) {
		RouteMemory m = memory(id);
		List<WalkedRoute.Point> walk = new ArrayList<>(footsteps.size());
		for (int[] at : footsteps) walk.add(new WalkedRoute.Point(dimension, at[0], at[1], at[2]));
		m.route.appendWalk(walk); m.changes++;
		return m.route.size();
	}

	public static void rememberPortal(UUID id, String dimension, int x, int y, int z) {
		RouteMemory m = memory(id);
		m.lastPortal = new WalkedRoute.Point(dimension, x, y, z); m.changes++;
	}

	/** The folder holding one route file per player UUID, also where a save point puts the route it carries. */
	public static Path folder(MinecraftServer s) { return s.getWorldPath(LevelResource.ROOT).resolve("data").resolve("mineagen-route-memory"); }

	private static RouteMemory load(Path file) {
		RouteMemory m = new RouteMemory();
		try {
			if (!Files.isRegularFile(file)) return m;
			if (Files.size(file) > MAX_FILE_BYTES) { LOGGER.warn("Route memory {} is over {} bytes; starting without it", file.getFileName(), MAX_FILE_BYTES); return m; }
			m.read(JsonParser.parseString(Files.readString(file)).getAsJsonObject());
			m.savedStamp = m.stamp();
		} catch (IOException | RuntimeException exception) {
			LOGGER.warn("Could not read route memory {}; starting without it", file.getFileName(), exception);
			return new RouteMemory();
		}
		return m;
	}

	/** Writes every changed memory now, also those still waiting for their tick. */
	static void saveAll(Path dir) {
		WAITING.clear();
		PLAYERS.forEach((id, m) -> { if (m.changed()) save(dir, id, m); });
	}

	/** Leaves every changed memory to {@link #saveNext}; one still waiting from the save before keeps its place. */
	static void saveSoon() {
		PLAYERS.forEach((id, m) -> { if (m.changed()) WAITING.add(id); });
	}

	/** Writes the first waiting memory that is still there and still changed: a long route's text takes milliseconds, so one a tick. */
	static void saveNext(Path dir) {
		while (!WAITING.isEmpty()) {
			UUID id = WAITING.removeFirst();
			RouteMemory m = PLAYERS.get(id);
			if (m == null || !m.changed()) continue;
			save(dir, id, m);
			return;
		}
	}

	private boolean changed() { return !stamp().equals(savedStamp); }

	/** Takes the memory's file text on the server thread, then writes it on one background thread, in order, so no tick waits on the disk. */
	private static void save(Path dir, UUID id, RouteMemory m) {
		String stamp = m.stamp();
		Path file = dir.resolve(id + ".json"), staged = dir.resolve(id + ".json.tmp");
		String text;
		try { text = m.text(); }
		catch (RuntimeException exception) { LOGGER.warn("Could not save route memory {}", file.getFileName(), exception); return; }
		m.savedStamp = stamp;
		writer().execute(() -> {
			try {
				Files.createDirectories(dir);
				Files.writeString(staged, text);
				try { Files.move(staged, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
				catch (AtomicMoveNotSupportedException ignored) { Files.move(staged, file, StandardCopyOption.REPLACE_EXISTING); }
			} catch (IOException | RuntimeException exception) {
				LOGGER.warn("Could not save route memory {}", file.getFileName(), exception);
				m.savedStamp = null; // the next world save tries again
			}
		});
	}

	private static synchronized java.util.concurrent.ExecutorService writer() {
		if (writer == null) writer = java.util.concurrent.Executors.newSingleThreadExecutor(task -> {
			Thread thread = new Thread(task, "mineagen-route-memory-writer");
			thread.setDaemon(true);
			return thread;
		});
		return writer;
	}

	private static void awaitWrites() {
		java.util.concurrent.ExecutorService pending;
		synchronized (RouteMemory.class) { pending = writer; }
		if (pending == null) return;
		try {
			pending.submit(() -> { }).get(30, java.util.concurrent.TimeUnit.SECONDS);
		} catch (InterruptedException interrupted) {
			Thread.currentThread().interrupt();
		} catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException | java.util.concurrent.RejectedExecutionException exception) {
			LOGGER.warn("Route memory files still writing after a flushing save", exception);
		}
	}

	/** Waits for every queued route file: the server is stopping, and a restart in this JVM reads them back. */
	static void finishWrites() {
		java.util.concurrent.ExecutorService pending;
		synchronized (RouteMemory.class) { pending = writer; writer = null; }
		if (pending == null) return;
		pending.shutdown();
		try {
			if (!pending.awaitTermination(30, java.util.concurrent.TimeUnit.SECONDS)) LOGGER.warn("Route memory files still writing after 30 s at shutdown");
		} catch (InterruptedException interrupted) {
			Thread.currentThread().interrupt();
		}
	}

	String savedStamp() { return savedStamp; }

	String stamp() { return route.version() + "/" + skyVersion + "/" + changes; }

	/** The saved file as a JSON tree; the server writes {@link #text()} instead. */
	JsonObject write() { return JsonParser.parseString(text()).getAsJsonObject(); }

	/** The saved file's text: byte for byte the JSON a printed tree gives, built without a boxed tree. */
	String text() {
		List<String> dims = new ArrayList<>();
		StringBuilder out = new StringBuilder(64 + 40 * route.size()).append('{');
		route.writeTo(out, MAX_SAVED_FOOTSTEPS, dims);
		out.append(",\"format\":").append(FILE_FORMAT).append(",\"sky\":[");
		boolean first = true;
		for (WalkedRoute.Point p : sky) { if (!first) out.append(','); WalkedRoute.writePoint(out, p, dims); first = false; }
		out.append(']');
		if (lastPortal != null) WalkedRoute.writePoint(out.append(",\"portal\":["), lastPortal, dims).append(']');
		if (death != null) WalkedRoute.writePoint(out.append(",\"death\":["), death, dims).append(']');
		out.append(",\"resources\":[");
		first = true;
		for (Map.Entry<String, Long2ObjectLinkedOpenHashMap<ResourceEntry>> entry : resources.entrySet()) {
			Long2ObjectLinkedOpenHashMap<ResourceEntry> seen = entry.getValue();
			int skip = Math.max(0, seen.size() - MAX_SAVED_RESOURCES);
			int i = 0;
			for (ResourceEntry r : seen.values()) {
				if (i++ < skip) continue;
				if (!first) out.append(',');
				r.writeTo(out, entry.getKey());
				first = false;
			}
		}
		out.append("],\"dimensions\":[");
		for (int i = 0; i < dims.size(); i++) WalkedRoute.jsonString(i == 0 ? out : out.append(','), dims.get(i));
		return out.append("]}").toString();
	}

	private static byte resourceKindIndex(String id) {
		if (id.endsWith("_log") || id.endsWith("_stem") || id.endsWith("_wood") || id.endsWith("_hyphae")) return 0;
		if (id.endsWith("_planks")) return 1;
		if (id.equals("minecraft:crafting_table")) return 2;
		if (id.endsWith(":chest") || id.endsWith(":barrel")) return 3;
		return -1;
	}

	private static byte kindIndexByName(String kind) {
		return switch (kind) {
			case "wood" -> 0;
			case "planks" -> 1;
			case "crafting table" -> 2;
			case "chest" -> 3;
			default -> -1;
		};
	}

	void read(JsonObject in) {
		if (!in.has("format") || in.get("format").getAsInt() != FILE_FORMAT) throw new IllegalArgumentException("unknown route memory format");
		List<String> dims = new ArrayList<>(); for (JsonElement d : in.getAsJsonArray("dimensions")) dims.add(d.getAsString());
		route.read(in, dims);
		if (in.has("sky")) { List<WalkedRoute.Point> open = WalkedRoute.readPoints(in.getAsJsonArray("sky"), dims); open.subList(Math.max(0, open.size() - SKY_FOOTSTEPS), open.size()).forEach(sky::add); }
		if (in.has("portal")) lastPortal = WalkedRoute.readPoints(in.getAsJsonArray("portal"), dims).getFirst();
		if (in.has("death")) death = WalkedRoute.readPoints(in.getAsJsonArray("death"), dims).getFirst();
		if (in.has("resources")) for (JsonElement e : in.getAsJsonArray("resources")) {
			JsonObject r = e.getAsJsonObject();
			int x = r.get("x").getAsInt(), y = r.get("y").getAsInt(), z = r.get("z").getAsInt();
			byte kindIndex = kindIndexByName(r.get("kind").getAsString());
			if (kindIndex < 0) continue;
			Long2ObjectLinkedOpenHashMap<ResourceEntry> seen = resources.computeIfAbsent(r.get("dimension").getAsString(), k -> new Long2ObjectLinkedOpenHashMap<>(32));
			seen.putAndMoveToLast(BlockPos.asLong(x, y, z), new ResourceEntry(x, y, z, kindIndex, r.get("blockId").getAsString()));
			while (seen.size() > MAX_SAVED_RESOURCES) seen.removeFirst();
		}
		skyVersion++;
	}

	public static WalkedRoute.Point point(ServerPlayer p) {
		BlockPos b = p.blockPosition(); int y = (int) Math.floor(p.getY() + 0.5D);
		// At a bridge or portal lip the centre can hang over air while the body stands on the rim: match travel's footing anchor.
		BlockPos under = new BlockPos(b.getX(), y - 1, b.getZ());
		if (p.onGround() && p.level().getBlockState(under).getCollisionShape(p.level(), under).isEmpty()) {
			BlockPos support = p.getOnPos();
			if (!p.level().getBlockState(support).getCollisionShape(p.level(), support).isEmpty()) b = support;
		}
		return new WalkedRoute.Point(p.level().dimension().identifier().toString(), b.getX(), y, b.getZ());
	}

	private void observe(ServerPlayer p) {
		if (!p.isAlive()) {
			if (wasAlive) death = point(p);
			route.disconnect(); wasAlive = false; hold(p); return;
		}
		if (otherBodyEnded(p)) route.disconnect();
		hold(p); wasAlive = true;
		// Contact is player knowledge, including an End portal just below the feet.
		boolean portal = false;
		BlockPos bp = p.blockPosition();
		BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
		for (int dy = -1; dy <= 1; dy++) {
			BlockState state = p.level().getBlockState(cursor.set(bp.getX(), bp.getY() + dy, bp.getZ()));
			if (state.is(Blocks.NETHER_PORTAL) || state.is(Blocks.END_PORTAL) || state.is(Blocks.END_GATEWAY)) {
				portal = true;
				break;
			}
		}
		WalkedRoute.Point at = point(p);
		if (lastPosition != null && !lastPosition.dimension().equals(at.dimension()) && lastPortal != null && lastPosition.distance(lastPortal) <= 5) route.step(lastPortal, true);
		if (p.onGround() || p.isInWater() || p.onClimbable() || lastPosition != null && !lastPosition.dimension().equals(at.dimension())) {
			route.step(at, portal);
			if (p.onGround() && !at.equals(lastPosition) && ServerObservationCollector.skyOpenAt(p.level(), new BlockPos(at.x(), at.y() + 1, at.z()))) stoodUnderSky(at);
		}
		if (p.onClimbable() && !route.climbable(at)) { route.mark(at, WalkedRoute.CLIMBABLE); changes++; }
		lastPosition = at;
	}

	void hold(ServerPlayer p) { if (body == null || body.get() != p) body = new java.lang.ref.WeakReference<>(p); }

	/** Whether another body was seen here before and is dead or gone. One no longer in memory is gone: the server holds every living one. */
	boolean otherBodyEnded(ServerPlayer p) {
		if (body == null) return false;
		ServerPlayer last = body.get();
		return last != p && (last == null || !last.isAlive());
	}

	/** A footstep under open sky becomes the newest sky spot. */
	void stoodUnderSky(WalkedRoute.Point at) {
		if (!sky.isEmpty() && sky.getLast().equals(at)) return;
		// Walked again, it only moves to the newest end; the save order changed, so the next world save writes it. A new
		// footstep changes which sky spots exist, so the way up is stale.
		if (sky.remove(at)) changes++;
		else skyVersion++;
		sky.add(at);
		if (sky.size() > SKY_FOOTSTEPS) sky.remove(sky.iterator().next());
	}

	/** The nearest portal this body touched or saw in its current dimension since its last death; null when none. */
	public WalkedRoute.Point portal(ServerPlayer p) {
		return lastPortal != null && lastPortal.dimension().equals(point(p).dimension()) ? lastPortal : null;
	}

	public WalkedRoute.Path path(ServerPlayer p, String dimension, double x, double y, double z) {
		return path(p, dimension, x, y, z, Set.of());
	}

	/** The walked way, leaving out remembered footsteps a leg of this retrace already failed to reach. */
	public WalkedRoute.Path path(ServerPlayer p, String dimension, double x, double y, double z, Set<WalkedRoute.Point> avoid) {
		return route.path(point(p), new WalkedRoute.Point(dimension, (int) Math.floor(x), (int) Math.floor(y), (int) Math.floor(z)), avoid);
	}

	public Set<WalkedRoute.Point> around(WalkedRoute.Point at, double radius) { return route.around(at, radius); }
	/** Whether a footstep was remembered in this cell: the block under it held the body then. */
	public boolean stood(WalkedRoute.Point at) { return route.contains(at); }
	public WalkedRoute.Proven provenAround(WalkedRoute.Point at, double radius) { return route.provenAround(at, radius); }
	/** Remembered footsteps straight overhead that cut the walked way to the target short (see WalkedRoute.columnShortcuts). */
	public java.util.List<WalkedRoute.Point> columnShortcuts(ServerPlayer p, String dimension, double x, double y, double z, int maxRise, double margin, java.util.Set<WalkedRoute.Point> skip) {
		return route.columnShortcuts(point(p), new WalkedRoute.Point(dimension, (int) Math.floor(x), (int) Math.floor(y), (int) Math.floor(z)), maxRise, margin, skip);
	}
	public boolean climbable(WalkedRoute.Point at) { return route.climbable(at); }
	public void mark(ServerPlayer p, String hazard) { route.mark(point(p), hazard); changes++; }
	/** Notes a resource as the newest seen, so the save cap drops by when it was last seen; true when it changed. */
	static boolean note(LinkedHashMap<String, JsonObject> seen, String key, JsonObject r) { JsonObject old = seen.remove(key); seen.put(key, r); return !r.equals(old); }

	public void seen(ServerPlayer p, JsonArray blocks) {
		WalkedRoute.Point playerPoint = point(p);
		String dim = playerPoint.dimension();
		Long2ObjectLinkedOpenHashMap<ResourceEntry> seen = resources.computeIfAbsent(dim, k -> new Long2ObjectLinkedOpenHashMap<>(32));
		for (JsonElement e : blocks) {
			JsonObject b = e.getAsJsonObject();
			String id = b.get("blockId").getAsString();
			if (id.equals("minecraft:lava") && route.mark(playerPoint, "seen lava nearby")) changes++;
			int bx = b.get("x").getAsInt(), by = b.get("y").getAsInt(), bz = b.get("z").getAsInt();
			if (id.equals("minecraft:nether_portal") || id.equals("minecraft:end_portal") || id.equals("minecraft:end_gateway")) {
				WalkedRoute.Point portalPoint = new WalkedRoute.Point(dim, bx, by, bz);
				if (lastPortal == null || !lastPortal.dimension().equals(dim) || playerPoint.distance(portalPoint) < playerPoint.distance(lastPortal)) {
					if (!portalPoint.equals(lastPortal)) changes++;
					lastPortal = portalPoint;
				}
			}
			long key = BlockPos.asLong(bx, by, bz);
			byte kindIndex = resourceKindIndex(id);
			if (kindIndex < 0) {
				if (seen.remove(key) != null) changes++;
				continue;
			}
			ResourceEntry entry = new ResourceEntry(bx, by, bz, kindIndex, id);
			ResourceEntry old = seen.putAndMoveToLast(key, entry);
			if (!entry.equals(old)) changes++;
			if (seen.size() > MAX_SAVED_RESOURCES) seen.removeFirst();
		}
	}

	/**
	 * The open-sky footstep the walked route reaches by the shortest walk, with connected false when none does, so retrace
	 * is offered only toward a reachable one. Null outside the Overworld or under open sky; searched again when the body
	 * or route changed, at most once a second.
	 */
	private JsonObject wayUp(ServerPlayer p) {
		WalkedRoute.Point from = point(p);
		if (!from.dimension().equals("minecraft:overworld") || ServerObservationCollector.skyOpenAt(p.level(), BlockPos.containing(p.getEyePosition()))) return null;
		Object key = java.util.List.of(from, route.version(), skyVersion);
		long now = System.nanoTime();
		if (wayUp != null && (key.equals(wayUpKey) || now - wayUpAt < WAY_UP_EVERY_NANOS)) return wayUp;
		JsonObject out = new JsonObject();
		WalkedRoute.Path path = route.nearestOf(from, sky);
		out.addProperty("connected", path != null);
		if (path != null) {
			WalkedRoute.Point at = path.points().getLast();
			out.addProperty("dimension", at.dimension()); out.addProperty("x", at.x()); out.addProperty("y", at.y()); out.addProperty("z", at.z());
			out.addProperty("length", Math.round(path.length())); out.addProperty("waypoints", path.points().size());
			if (path.join() > 0) out.addProperty("join", Math.round(path.join()));
		}
		wayUpKey = key; wayUp = out; wayUpAt = now;
		return out;
	}

	/** {@link DeathSiteSight#facts} for the death spot, again at most once a second; null away from it. */
	private JsonObject deathSight(ServerPlayer p) {
		long now = System.nanoTime();
		if (deathSightAt != 0L && now - deathSightAt < DEATH_SIGHT_EVERY_NANOS) return deathSight;
		deathSight = DeathSiteSight.facts(p, death.dimension(), death.x(), death.y(), death.z());
		deathSightAt = now;
		return deathSight;
	}

	public JsonObject facts(ServerPlayer p) {
		JsonObject out = new JsonObject(); out.addProperty("walkedCells", route.size());
		if (death != null) {
			JsonObject target = new JsonObject(); target.addProperty("dimension", death.dimension()); target.addProperty("x", death.x()); target.addProperty("y", death.y()); target.addProperty("z", death.z()); out.add("death", target);
			JsonObject hidden = deathSight(p);
			if (hidden != null) target.add("outOfSight", hidden);
			WalkedRoute.Path path = path(p, death.dimension(), death.x(), death.y(), death.z());
			out.addProperty("connected", path != null);
			if (path != null) {
				out.addProperty("length", Math.round(path.length())); out.addProperty("waypoints", path.points().size());
				JsonArray hazards = new JsonArray(); path.hazards().stream().sorted().forEach(hazards::add); out.add("hazards", hazards);
				JsonArray portals = new JsonArray();
				for (int i = 1; i < path.points().size(); i++) if (!path.points().get(i - 1).dimension().equals(path.points().get(i).dimension())) {
					WalkedRoute.Point a = path.points().get(i - 1); JsonObject v = new JsonObject(); v.addProperty("dimension", a.dimension()); v.addProperty("x", a.x()); v.addProperty("y", a.y()); v.addProperty("z", a.z()); v.addProperty("to", path.points().get(i).dimension()); portals.add(v);
				}
				out.add("portals", portals);
			}
		}
		JsonObject way = wayUp(p);
		if (way != null) out.add("wayUp", way);
		WalkedRoute.Point home = portal(p);
		if (home != null) { JsonObject v = new JsonObject(); v.addProperty("dimension", home.dimension()); v.addProperty("x", home.x()); v.addProperty("y", home.y()); v.addProperty("z", home.z()); out.add("portal", v); }
		JsonArray nearest = new JsonArray();
		String dim = p.level().dimension().identifier().toString();
		Long2ObjectLinkedOpenHashMap<ResourceEntry> dimResources = resources.get(dim);
		if (dimResources != null && !dimResources.isEmpty()) {
			ResourceEntry[] best = new ResourceEntry[RESOURCE_KINDS.length];
			double[] bestDist = { Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY };
			double px = p.getX(), py = p.getY(), pz = p.getZ();
			for (ResourceEntry r : dimResources.values()) {
				int k = r.kindIndex;
				double dx = r.x - px, dy = r.y - py, dz = r.z - pz;
				double d = dx * dx + dy * dy + dz * dz;
				if (d < bestDist[k]) {
					bestDist[k] = d;
					best[k] = r;
				}
			}
			for (int k = 0; k < best.length; k++) {
				if (best[k] != null) nearest.add(best[k].toJson(dim));
			}
		}
		out.add("seenResources", nearest); return out;
	}
}
