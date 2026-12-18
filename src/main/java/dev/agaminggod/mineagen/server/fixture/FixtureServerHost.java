package dev.agaminggod.mineagen.server.fixture;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.serialization.Dynamic;
import com.mojang.serialization.Lifecycle;
import dev.agaminggod.mineagen.compat.McCompat;
import dev.agaminggod.mineagen.server.AgentServerRuntime;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.WorldLoader;
import net.minecraft.server.WorldStem;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.dedicated.DedicatedServerProperties;
import net.minecraft.server.dedicated.DedicatedServerSettings;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.packs.repository.PackRepository;
import net.minecraft.server.packs.repository.ServerPacksSource;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.Util;
import net.minecraft.util.datafix.DataFixers;
import net.minecraft.util.worldupdate.UpgradeProgress;
import net.minecraft.world.flag.FeatureFlags;
import net.minecraft.world.level.LevelSettings;
import net.minecraft.world.level.WorldDataConfiguration;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.storage.RegionFileVersion;
import net.minecraft.world.level.dimension.LevelStem;
import net.minecraft.world.level.levelgen.WorldDimensions;
import net.minecraft.world.level.levelgen.WorldGenSettings;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.storage.LevelDataAndDimensions;
import net.minecraft.world.level.storage.LevelStorageSource;
import net.minecraft.world.level.storage.PrimaryLevelData;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Test-only warm JVM host for provider-free practice rooms. Activated only when
 * {@code -Dmineagen.fixtureHostPort=<port>} is set; completely dormant in normal servers.
 *
 * <p>Boots Fabric, mixins, registries and Minecraft bootstrap once, then starts and stops
 * isolated {@link DedicatedServer} instances on demand over an authenticated loopback TCP socket.
 */
public final class FixtureServerHost {
	public static final String PORT_PROPERTY = "mineagen.fixtureHostPort";
	public static final String SECRET_FILE_PROPERTY = "mineagen.fixtureHostSecretFile";
	public static final String READY_FILE_PROPERTY = "mineagen.fixtureHostReadyFile";
	public static final String IDLE_MS_PROPERTY = "mineagen.fixtureHostIdleMs";
	private static final Logger LOGGER = LoggerFactory.getLogger(FixtureServerHost.class);
	private static final String RUN_APPENDER_NAME = "mineagen-fixture-run";
	private static final long DEFAULT_IDLE_MS = 180_000L;

	private static volatile Path activeServerDir;
	private static volatile boolean discarding;
	private static volatile boolean discardOnStop;
	private static volatile FixtureServerHost activeHost;

	private final byte[] secretBytes;
	private final long idleTimeoutNanos;
	private final Object lifecycleLock = new Object();
	private final AtomicInteger runs = new AtomicInteger();
	private volatile DedicatedServer currentServer;
	private volatile long currentOwnerPid;
	private volatile long lastActivityNanos = System.nanoTime();
	private volatile boolean shuttingDown;
	private volatile ServerSocket listenSocket;
	private Object activeAppender;

	private FixtureServerHost(byte[] secretBytes, long idleTimeoutMs) {
		this.secretBytes = secretBytes;
		this.idleTimeoutNanos = TimeUnit.MILLISECONDS.toNanos(Math.max(5_000L, idleTimeoutMs));
	}

	public static boolean isActive() {
		return FixtureHostState.isActive();
	}

	public static Path activeServerDir() {
		return activeServerDir;
	}

	public static boolean isDiscarding() {
		return discarding || discardOnStop;
	}

	/**
	 * Invoked by {@code FixtureHostMainMixin} right after Bootstrap and Fabric mod initialization.
	 * Returns {@code false} when not configured so normal server startup runs unchanged.
	 */
	public static boolean runIfConfigured() {
		String rawPort = System.getProperty(PORT_PROPERTY);
		if (rawPort == null || rawPort.isBlank()) return false;
		int port;
		try {
			port = Integer.parseInt(rawPort.trim());
		} catch (NumberFormatException error) {
			throw new IllegalArgumentException("Invalid " + PORT_PROPERTY + ": " + rawPort, error);
		}
		if (port < 0 || port > 65535) {
			throw new IllegalArgumentException(PORT_PROPERTY + " out of range: " + port);
		}
		String secretPath = System.getProperty(SECRET_FILE_PROPERTY);
		if (secretPath == null || secretPath.isBlank()) {
			throw new IllegalStateException(SECRET_FILE_PROPERTY + " must be set with " + PORT_PROPERTY);
		}
		byte[] secret;
		try {
			String text = Files.readString(Path.of(secretPath), StandardCharsets.UTF_8).trim();
			if (text.length() < 32) throw new IllegalStateException("Fixture host secret must be at least 32 characters");
			secret = text.getBytes(StandardCharsets.UTF_8);
		} catch (IOException error) {
			throw new IllegalStateException("Could not read " + SECRET_FILE_PROPERTY, error);
		}
		long idleMs = DEFAULT_IDLE_MS;
		String rawIdle = System.getProperty(IDLE_MS_PROPERTY);
		if (rawIdle != null && !rawIdle.isBlank()) {
			idleMs = Long.parseLong(rawIdle.trim());
		}
		FixtureHostState.setActive(true);
		FixtureServerHost host = new FixtureServerHost(secret, idleMs);
		activeHost = host;
		host.serve(port, System.getProperty(READY_FILE_PROPERTY));
		return true;
	}

	/** Called from DedicatedServer.onServerExit() so an RCON /stop cleans up host state immediately. */
	public static void onServerExited(DedicatedServer server) {
		FixtureServerHost host = activeHost;
		if (host == null || server == null) return;
		host.handleNaturalExit(server);
	}

	private void serve(int requestedPort, String readyFile) {
		Thread watchdog = new Thread(this::watchdogLoop, "FixtureHost-Watchdog");
		watchdog.setDaemon(true);
		watchdog.start();
		try (ServerSocket socket = new ServerSocket(requestedPort, 16, InetAddress.getLoopbackAddress())) {
			this.listenSocket = socket;
			int boundPort = socket.getLocalPort();
			writeReadyFile(readyFile, boundPort);
			LOGGER.info("[fixture-host] ready on 127.0.0.1:{} (pid {})", boundPort, ProcessHandle.current().pid());
			while (!shuttingDown) {
				Socket client;
				try {
					client = socket.accept();
				} catch (IOException error) {
					if (shuttingDown) break;
					LOGGER.warn("[fixture-host] accept failed", error);
					continue;
				}
				client.setTcpNoDelay(true);
				Thread worker = new Thread(() -> handleConnection(client), "FixtureHost-Conn");
				worker.setDaemon(true);
				worker.start();
			}
		} catch (IOException error) {
			LOGGER.error("[fixture-host] server loop failed", error);
		} finally {
			stopActiveServer(true);
			Util.shutdownExecutors();
			System.exit(0);
		}
	}

	private static void writeReadyFile(String readyFile, int boundPort) throws IOException {
		if (readyFile == null || readyFile.isBlank()) return;
		Path target = Path.of(readyFile).toAbsolutePath();
		if (target.getParent() != null) Files.createDirectories(target.getParent());
		Path temp = target.resolveSibling(target.getFileName() + ".tmp-" + ProcessHandle.current().pid());
		JsonObject info = new JsonObject();
		info.addProperty("port", boundPort);
		info.addProperty("pid", ProcessHandle.current().pid());
		Files.writeString(temp, info.toString() + "\n", StandardCharsets.UTF_8);
		Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
	}

	private void watchdogLoop() {
		while (!shuttingDown) {
			try {
				Thread.sleep(1_000L);
			} catch (InterruptedException ignored) {
				return;
			}
			long owner = currentOwnerPid;
			if (currentServer != null && owner > 0L) {
				boolean alive = ProcessHandle.of(owner).map(ProcessHandle::isAlive).orElse(false);
				if (!alive) {
					LOGGER.warn("[fixture-host] owner pid {} exited; stopping orphaned server", owner);
					stopActiveServer(true);
				}
			}
			if (currentServer == null && System.nanoTime() - lastActivityNanos > idleTimeoutNanos) {
				LOGGER.info("[fixture-host] idle timeout reached; shutting down");
				initiateShutdown();
				return;
			}
		}
	}

	private void handleConnection(Socket client) {
		try (client;
				BufferedReader in = new BufferedReader(new InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8));
				BufferedWriter out = new BufferedWriter(new OutputStreamWriter(client.getOutputStream(), StandardCharsets.UTF_8))) {
			String line;
			while ((line = in.readLine()) != null) {
				lastActivityNanos = System.nanoTime();
				JsonObject response = dispatch(line);
				out.write(response.toString());
				out.write('\n');
				out.flush();
				if (shuttingDown) break;
			}
		} catch (IOException ignored) {
			// Client disconnected.
		}
	}

	private JsonObject dispatch(String line) {
		JsonObject req;
		try {
			req = JsonParser.parseString(line).getAsJsonObject();
		} catch (RuntimeException error) {
			return error("invalid-json", error.getMessage());
		}
		String supplied = stringField(req, "secret", "");
		if (!MessageDigest.isEqual(secretBytes, supplied.getBytes(StandardCharsets.UTF_8))) {
			return error("unauthorized", "invalid host secret");
		}
		String op = stringField(req, "op", "");
		try {
			return switch (op) {
				case "ping" -> handlePing();
				case "start" -> handleStart(req);
				case "stop" -> handleStop(req);
				case "waitStop" -> handleWaitStop(req);
				case "waitCatalog" -> handleWaitCatalog(req);
				case "command" -> handleCommand(req);
				case "commands" -> handleCommands(req);
				case "probe" -> handleProbe(req);
				case "shutdown" -> handleShutdown();
				default -> error("unknown-op", "unknown op: " + op);
			};
		} catch (Throwable error) {
			LOGGER.error("[fixture-host] op {} failed", op, error);
			return error("host-error", error.getClass().getSimpleName() + ": " + error.getMessage());
		}
	}

	private JsonObject handlePing() {
		JsonObject res = ok();
		res.addProperty("pid", ProcessHandle.current().pid());
		res.addProperty("runs", runs.get());
		res.addProperty("active", currentServer != null);
		return res;
	}

	private JsonObject handleStart(JsonObject req) throws Exception {
		Path serverDir = Path.of(requireString(req, "serverDir")).toAbsolutePath().normalize();
		String logFile = stringField(req, "logFile", null);
		int bridgePort = req.get("bridgePort").getAsInt();
		String bridgeSecretFile = requireString(req, "bridgeSecretFile");
		boolean watch = !req.has("watch") || req.get("watch").getAsBoolean();
		boolean discardDefault = req.has("discardOnStop") && req.get("discardOnStop").getAsBoolean();
		long ownerPid = req.has("ownerPid") ? req.get("ownerPid").getAsLong() : 0L;
		long readyTimeoutMs = req.has("readyTimeoutMs") ? req.get("readyTimeoutMs").getAsLong() : 60_000L;

		synchronized (lifecycleLock) {
			if (currentServer != null) {
				stopActiveServerLocked(true);
			}
			discardOnStop = discardDefault;
			long startedNanos = System.nanoTime();
			attachRunLog(logFile);
			try {
				System.setProperty("mineagen.bridgePort", Integer.toString(bridgePort));
				System.setProperty("mineagen.bridgeSecretFile", bridgeSecretFile);
				System.setProperty("mineagen.coordinatorAutoStart", "false");
				System.setProperty("mineagen.watch", Boolean.toString(watch));
				if (req.has("properties") && req.get("properties").isJsonObject()) {
					for (var entry : req.getAsJsonObject("properties").entrySet()) {
						if (entry.getValue().isJsonNull()) System.clearProperty(entry.getKey());
						else System.setProperty(entry.getKey(), entry.getValue().getAsString());
					}
				}
				activeServerDir = serverDir;
				discarding = false;
				setFabricGameInstance(null);

				DedicatedServerSettings settings = new DedicatedServerSettings(serverDir.resolve("server.properties"));
				DedicatedServerProperties props = settings.getProperties();
				RegionFileVersion.configure(props.regionFileComression);
				LevelStorageSource storageSource = LevelStorageSource.createDefault(serverDir);
				LevelStorageSource.LevelStorageAccess storage = storageSource.validateAndCreateAccess(props.levelName);
				Dynamic<?> fixed = null;
				if (storage.hasWorldData()) {
					Dynamic<?> unfixed = storage.getUnfixedDataTagWithFallback();
					fixed = DataFixers.getFileFixer().fix(storage, unfixed, new UpgradeProgress());
				}
				PackRepository packs = ServerPacksSource.createPackRepository(storage);
				WorldDataConfiguration dataConfig = fixed != null
						? LevelStorageSource.readDataConfig(fixed)
						: new WorldDataConfiguration(props.initialDataPackConfiguration, FeatureFlags.DEFAULT_FLAGS);
				WorldLoader.PackConfig packConfig = new WorldLoader.PackConfig(packs, dataConfig, false, fixed == null);
				WorldLoader.InitConfig initConfig = new WorldLoader.InitConfig(packConfig, Commands.CommandSelection.DEDICATED, props.functionPermissions);

				final Dynamic<?> worldTag = fixed;
				long stemStartNanos = System.nanoTime();
				WorldStem stem = Util.blockUntilDone(executor -> WorldLoader.load(
						initConfig,
						context -> loadWorldData(worldTag, storage, props, context),
						WorldStem::new,
						Util.backgroundExecutor(),
						executor
				)).get();
				long worldStemMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stemStartNanos);

				storage.saveDataTag(stem.worldDataAndGenSettings().data());

				long initStartNanos = System.nanoTime();
				DedicatedServer server = McCompat.launchDedicatedServer(serverDir, storage, packs, stem, settings);
				setFabricGameInstance(server);
				currentServer = server;
				currentOwnerPid = ownerPid;

				long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(5_000L, readyTimeoutMs));
				while (!server.isReady() || !AgentServerRuntime.hasBridge(server)) {
					if (server.isStopped() || !server.isRunning()) {
						throw new IllegalStateException("DedicatedServer stopped before becoming ready");
					}
					if (System.nanoTime() > deadline) {
						throw new IllegalStateException("Timed out waiting for DedicatedServer to become ready");
					}
					Thread.sleep(5L);
				}
				long initMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - initStartNanos);
				long bootMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);
				runs.incrementAndGet();

				JsonObject res = ok();
				res.addProperty("bootMs", bootMs);
				res.addProperty("worldStemMs", worldStemMs);
				res.addProperty("initMs", initMs);
				res.addProperty("runs", runs.get());
				res.addProperty("bridgePort", bridgePort);
				res.addProperty("rconPort", props.rconPort);
				return res;
			} catch (Throwable error) {
				try {
					stopActiveServerLocked(true);
				} catch (Throwable ignored) {
				}
				detachRunLog();
				activeServerDir = null;
				discarding = false;
				throw error;
			}
		}
	}

	private static WorldLoader.DataLoadOutput<LevelDataAndDimensions.WorldDataAndGenSettings> loadWorldData(
			Dynamic<?> worldTag,
			LevelStorageSource.LevelStorageAccess storage,
			DedicatedServerProperties props,
			WorldLoader.DataLoadContext context
	) {
		Registry<LevelStem> dimensionsRegistry = context.datapackDimensions().lookupOrThrow(Registries.LEVEL_STEM);
		HolderLookup.Provider registries = McCompat.datapackWorldRegistries(context);
		if (worldTag != null) {
			LevelDataAndDimensions loaded = LevelStorageSource.getLevelDataAndDimensions(
					storage, worldTag, context.dataConfiguration(), dimensionsRegistry, registries
			);
			return new WorldLoader.DataLoadOutput<>(
					loaded.worldDataAndGenSettings(), loaded.dimensions().dimensionsRegistryAccess()
			);
		}
		LevelSettings levelSettings = new LevelSettings(
				props.levelName,
				props.gameMode.get(),
				new LevelSettings.DifficultySettings(props.difficulty.get(), props.hardcore, false),
				false,
				context.dataConfiguration()
		);
		WorldOptions worldOptions = props.worldOptions;
		WorldDimensions worldDimensions = props.createDimensions(registries);
		WorldDimensions.Complete complete = worldDimensions.bake(dimensionsRegistry);
		Lifecycle lifecycle = complete.lifecycle().add(registries.allRegistriesLifecycle());
		PrimaryLevelData levelData = new PrimaryLevelData(levelSettings, complete.specialWorldProperty(), lifecycle);
		return new WorldLoader.DataLoadOutput<>(
				new LevelDataAndDimensions.WorldDataAndGenSettings(levelData, new WorldGenSettings(worldOptions, worldDimensions)),
				complete.dimensionsRegistryAccess()
		);
	}

	private JsonObject handleStop(JsonObject req) {
		boolean discard = req.has("discard") && req.get("discard").getAsBoolean();
		long started = System.nanoTime();
		stopActiveServer(discard);
		JsonObject res = ok();
		res.addProperty("stopMs", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
		return res;
	}

	private JsonObject handleWaitStop(JsonObject req) throws InterruptedException {
		long timeoutMs = req.has("timeoutMs") ? req.get("timeoutMs").getAsLong() : 15_000L;
		long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(100L, timeoutMs));
		synchronized (lifecycleLock) {
			while (currentServer != null) {
				long leftMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
				if (leftMs <= 0L) break;
				lifecycleLock.wait(Math.min(50L, leftMs));
			}
			JsonObject res = ok();
			res.addProperty("stopped", currentServer == null);
			return res;
		}
	}

	private JsonObject handleWaitCatalog(JsonObject req) throws InterruptedException {
		DedicatedServer server = currentServer;
		if (server == null || !server.isRunning()) return error("no-server", "no active fixture server");
		long timeoutMs = req.has("timeoutMs") ? req.get("timeoutMs").getAsLong() : 5_000L;
		long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(50L, timeoutMs));
		while (server.isRunning() && AgentServerRuntime.modelCatalog(server).isEmpty()) {
			if (System.nanoTime() >= deadline) break;
			Thread.sleep(5L);
		}
		JsonObject res = ok();
		res.addProperty("ready", !AgentServerRuntime.modelCatalog(server).isEmpty());
		return res;
	}

	private void handleNaturalExit(DedicatedServer server) {
		if (currentServer != server) return;
		synchronized (lifecycleLock) {
			if (currentServer != server) return;
			currentServer = null;
			currentOwnerPid = 0L;
			discarding = false;
			discardOnStop = false;
			activeServerDir = null;
			setFabricGameInstance(null);
			detachRunLog();
			lifecycleLock.notifyAll();
		}
	}

	private void stopActiveServer(boolean discard) {
		synchronized (lifecycleLock) {
			stopActiveServerLocked(discard);
		}
	}

	private void stopActiveServerLocked(boolean discard) {
		DedicatedServer server = currentServer;
		currentServer = null;
		currentOwnerPid = 0L;
		try {
			if (server != null) {
				discarding = discard;
				if (discard) {
					for (ServerLevel level : server.getAllLevels()) {
						if (level != null) level.noSave = true;
					}
				}
				server.halt(true);
			}
		} finally {
			discarding = false;
			discardOnStop = false;
			activeServerDir = null;
			setFabricGameInstance(null);
			detachRunLog();
			lifecycleLock.notifyAll();
		}
	}

	private JsonObject handleCommand(JsonObject req) {
		DedicatedServer server = currentServer;
		if (server == null || !server.isRunning()) return error("no-server", "no active fixture server");
		String cmd = requireString(req, "cmd");
		String text = server.runCommand(cmd);
		JsonObject res = ok();
		res.addProperty("text", text == null ? "" : text);
		return res;
	}

	private JsonObject handleCommands(JsonObject req) {
		DedicatedServer server = currentServer;
		if (server == null || !server.isRunning()) return error("no-server", "no active fixture server");
		JsonArray cmds = req.getAsJsonArray("cmds");
		JsonArray replies = new JsonArray();
		if (cmds != null) {
			for (JsonElement element : cmds) {
				String text = server.runCommand(element.getAsString());
				replies.add(text == null ? "" : text);
			}
		}
		JsonObject res = ok();
		res.add("replies", replies);
		return res;
	}

	private JsonObject handleProbe(JsonObject req) throws Exception {
		DedicatedServer server = currentServer;
		if (server == null || !server.isRunning()) return error("no-server", "no active fixture server");
		String agentName = requireString(req, "agent");
		CompletableFuture<JsonObject> future = server.submit(() -> {
			JsonObject out = ok();
			ServerLevel overworld = server.overworld();
			out.addProperty("gameTime", overworld != null ? overworld.getGameTime() : 0L);
			ServerPlayer player = server.getPlayerList().getPlayerByName(agentName);
			if (player == null) {
				out.addProperty("present", false);
				return out;
			}
			out.addProperty("present", true);
			out.addProperty("alive", player.isAlive());
			JsonArray pos = new JsonArray();
			pos.add(player.getX());
			pos.add(player.getY());
			pos.add(player.getZ());
			out.add("pos", pos);
			out.addProperty("health", player.getHealth());
			out.addProperty("air", player.getAirSupply());
			out.addProperty("fire", player.getRemainingFireTicks());
			ServerLevel level = player.level();
			out.addProperty("dimension", level.dimension().identifier().toString());
			BlockPos feet = BlockPos.containing(player.getX(), player.getY(), player.getZ());
			BlockPos head = feet.above();
			var feetState = level.getBlockState(feet);
			var headState = level.getBlockState(head);
			out.addProperty("lavaFeet", feetState.is(Blocks.LAVA));
			out.addProperty("lavaHead", headState.is(Blocks.LAVA));
			out.addProperty("fireFeet", feetState.is(BlockTags.FIRE));
			out.addProperty("fireHead", headState.is(BlockTags.FIRE));
			return out;
		});
		return future.get(15L, TimeUnit.SECONDS);
	}

	private JsonObject handleShutdown() {
		stopActiveServer(true);
		initiateShutdown();
		return ok();
	}

	private void initiateShutdown() {
		shuttingDown = true;
		ServerSocket socket = listenSocket;
		if (socket != null) {
			try {
				socket.close();
			} catch (IOException ignored) {
			}
		}
	}

	private static void setFabricGameInstance(Object value) {
		try {
			Class<?> implClass = Class.forName("net.fabricmc.loader.impl.FabricLoaderImpl");
			Field instanceField = implClass.getField("INSTANCE");
			Object loader = instanceField.get(null);
			Field gameField = implClass.getDeclaredField("gameInstance");
			gameField.setAccessible(true);
			gameField.set(loader, value);
		} catch (Throwable error) {
			LOGGER.warn("[fixture-host] could not update FabricLoaderImpl.gameInstance", error);
		}
	}

	private void attachRunLog(String logFile) {
		detachRunLog();
		if (logFile == null || logFile.isBlank()) return;
		try {
			Path target = Path.of(logFile).toAbsolutePath();
			if (target.getParent() != null) Files.createDirectories(target.getParent());
			Files.writeString(target, buildModHeader(), StandardCharsets.UTF_8,
					StandardOpenOption.CREATE, StandardOpenOption.APPEND);

			Class<?> logManagerClass = Class.forName("org.apache.logging.log4j.LogManager");
			Object context = logManagerClass.getMethod("getContext", boolean.class).invoke(null, false);
			Object config = context.getClass().getMethod("getConfiguration").invoke(context);

			Class<?> patternLayoutClass = Class.forName("org.apache.logging.log4j.core.layout.PatternLayout");
			Object layoutBuilder = patternLayoutClass.getMethod("newBuilder").invoke(null);
			layoutBuilder.getClass().getMethod("withPattern", String.class)
					.invoke(layoutBuilder, "[%d{HH:mm:ss}] [%t/%level]: %msg%n");
			layoutBuilder.getClass().getMethod("withCharset", java.nio.charset.Charset.class)
					.invoke(layoutBuilder, StandardCharsets.UTF_8);
			Object layout = layoutBuilder.getClass().getMethod("build").invoke(layoutBuilder);

			Class<?> fileAppenderClass = Class.forName("org.apache.logging.log4j.core.appender.FileAppender");
			Object builder = fileAppenderClass.getMethod("newBuilder").invoke(null);
			invokeBuilder(builder, "setName", String.class, RUN_APPENDER_NAME);
			invokeBuilder(builder, "withFileName", String.class, target.toString());
			invokeBuilder(builder, "withAppend", boolean.class, true);
			invokeBuilder(builder, "withImmediateFlush", boolean.class, true);
			invokeBuilder(builder, "setLayout", Class.forName("org.apache.logging.log4j.core.Layout"), layout);
			Object appender = builder.getClass().getMethod("build").invoke(builder);
			appender.getClass().getMethod("start").invoke(appender);

			Object rootLogger = config.getClass().getMethod("getRootLogger").invoke(config);
			Class<?> appenderIface = Class.forName("org.apache.logging.log4j.core.Appender");
			Class<?> levelClass = Class.forName("org.apache.logging.log4j.Level");
			Class<?> filterClass = Class.forName("org.apache.logging.log4j.core.Filter");
			rootLogger.getClass().getMethod("addAppender", appenderIface, levelClass, filterClass)
					.invoke(rootLogger, appender, null, null);
			context.getClass().getMethod("updateLoggers").invoke(context);
			this.activeAppender = appender;
		} catch (Throwable error) {
			LOGGER.warn("[fixture-host] could not attach per-run log {}", logFile, error);
		}
	}

	private static void invokeBuilder(Object builder, String name, Class<?> paramType, Object arg) throws Exception {
		Method method = builder.getClass().getMethod(name, paramType);
		method.setAccessible(true);
		method.invoke(builder, arg);
	}

	private void detachRunLog() {
		Object appender = this.activeAppender;
		this.activeAppender = null;
		if (appender == null) return;
		try {
			Class<?> logManagerClass = Class.forName("org.apache.logging.log4j.LogManager");
			Object context = logManagerClass.getMethod("getContext", boolean.class).invoke(null, false);
			Object config = context.getClass().getMethod("getConfiguration").invoke(context);
			Object rootLogger = config.getClass().getMethod("getRootLogger").invoke(config);
			rootLogger.getClass().getMethod("removeAppender", String.class).invoke(rootLogger, RUN_APPENDER_NAME);
			context.getClass().getMethod("updateLoggers").invoke(context);
			appender.getClass().getMethod("stop").invoke(appender);
		} catch (Throwable ignored) {
		}
	}

	/**
	 * Replays the Fabric loaded-mods header into each run's server.log so harnesses that audit
	 * active server mods (such as Lithium) see the exact mod list on warm-reused runs too.
	 */
	private static String buildModHeader() {
		List<ModContainer> mods = new ArrayList<>(FabricLoader.getInstance().getAllMods());
		mods.sort(Comparator.comparing(m -> m.getMetadata().getId()));
		StringBuilder sb = new StringBuilder();
		sb.append("[fixture-host] Reusing warm Fabric JVM with ").append(mods.size()).append(" mods:\n");
		for (ModContainer mod : mods) {
			sb.append("\t- ").append(mod.getMetadata().getId()).append(' ')
					.append(mod.getMetadata().getVersion().getFriendlyString()).append('\n');
		}
		return sb.toString();
	}

	private static JsonObject ok() {
		JsonObject res = new JsonObject();
		res.addProperty("ok", true);
		return res;
	}

	private static JsonObject error(String code, String message) {
		JsonObject res = new JsonObject();
		res.addProperty("ok", false);
		res.addProperty("code", code);
		res.addProperty("error", message == null ? code : message);
		return res;
	}

	private static String stringField(JsonObject obj, String key, String fallback) {
		if (!obj.has(key) || obj.get(key).isJsonNull()) return fallback;
		return obj.get(key).getAsString();
	}

	private static String requireString(JsonObject obj, String key) {
		String value = stringField(obj, key, null);
		if (value == null || value.isBlank()) throw new IllegalArgumentException("missing field " + key);
		return value;
	}
}
