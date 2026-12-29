package dev.agaminggod.mineagen.server.perception;

import static dev.agaminggod.mineagen.verification.Verify.deleteTree;

import carpet.patches.EntityPlayerMPFake;
import dev.agaminggod.mineagen.compat.TestCompat;
import dev.agaminggod.mineagen.compat.TestDedicatedServerBase;
import dev.agaminggod.mineagen.compat.TestServerLevelBase;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.server.dedicated.DedicatedPlayerList;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.ServerPlayerGameMode;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Abilities;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.dimension.BuiltinDimensionTypes;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.phys.Vec3;

/** Runs the real tick and save hooks of {@link RouteMemory} with a bot and people on the server: only the bot's way is kept and saved. */
public final class RoutesOfBotsOnlyVerification {
	private static final sun.misc.Unsafe UNSAFE = unsafe();
	private static int assertions;

	private RoutesOfBotsOnlyVerification() { }

	public static void main(String[] args) throws Exception {
		System.out.println("PASS: " + verify() + " routes of bots only assertions");
	}

	public static int verify() throws Exception {
		assertions = 0;
		net.minecraft.SharedConstants.tryDetectVersion();
		net.minecraft.server.Bootstrap.bootStrap();
		FlatLevel level = (FlatLevel) UNSAFE.allocateInstance(FlatLevel.class);
		set(level, Level.class, "dimension", Level.OVERWORLD);
		level.type = TestCompat.vanillaWorldLookup().lookupOrThrow(Registries.DIMENSION_TYPE).getOrThrow(BuiltinDimensionTypes.OVERWORLD).value();
		World server = (World) UNSAFE.allocateInstance(World.class);
		server.players = (Players) UNSAFE.allocateInstance(Players.class);
		server.players.online = new ArrayList<>();
		server.folder = Files.createTempDirectory("mineagen-bot-routes-");
		UUID botId = UUID.randomUUID(), personId = UUID.randomUUID(), returningId = UUID.randomUUID();
		Path routes = Files.createDirectories(RouteMemory.folder(server));
		Path botFile = routes.resolve(botId + ".json"), personFile = routes.resolve(personId + ".json"), returningFile = routes.resolve(returningId + ".json");
		String old = RouteMemory.blank().text();
		Files.writeString(returningFile, old);
		Map<?, ?> kept = kept();
		RouteMemory.register();
		try {
			RouteMemory.readBots(server, List.of(botId));
			ServerPlayer bot = body(EntityPlayerMPFake.class, botId, level), person = body(ServerPlayer.class, personId, level), returning = body(ServerPlayer.class, returningId, level);
			server.players.online.addAll(List.of(person, bot, returning));
			at(bot, 0); at(person, 10); at(returning, 20);
			tick(server);
			check(kept.containsKey(botId) && RouteMemory.of(bot).stood(RouteMemory.point(bot)), "the bot has its first footstep after one tick");
			check(!kept.containsKey(personId), "a person has no route memory");
			// The flushing save also waits for a file being read, so a version that reads the returning person's has it by the next tick.
			save(server);
			at(bot, 1); at(person, 11); at(returning, 21);
			tick(server);
			save(server);
			check(Files.readString(botFile).equals(RouteMemory.of(bot).text()) && RouteMemory.of(bot).stood(RouteMemory.point(bot)), "the bot's walked way is saved with the world");
			check(!Files.exists(personFile), "a person has no route file");
			check(!kept.containsKey(returningId) && Files.readString(returningFile).equals(old), "a route file a person has from before stays as it was");

			// On an offline-mode server a person can join under the bot's id.
			ServerPlayer namesake = body(ServerPlayer.class, botId, level);
			at(namesake, 30);
			server.players.online.set(1, namesake);
			String before = RouteMemory.memory(botId).text();
			tick(server);
			check(RouteMemory.memory(botId).text().equals(before), "a person under the bot's id adds nothing to the bot's way");
		} finally {
			ServerLifecycleEvents.SERVER_STOPPING.invoker().onServerStopping(server);
			deleteTree(server.folder);
		}
		return assertions;
	}

	private static void tick(World server) { ServerTickEvents.END_SERVER_TICK.invoker().onEndTick(server); }
	private static void save(World server) { ServerLifecycleEvents.AFTER_SAVE.invoker().onAfterSave(server, true, false); }

	private static Map<?, ?> kept() throws ReflectiveOperationException {
		Field field = RouteMemory.class.getDeclaredField("PLAYERS");
		field.setAccessible(true);
		return (Map<?, ?>) field.get(null);
	}

	/** A living body on the ground. Spectating only spares the ladder check, whose block tags no fixture binds. */
	private static ServerPlayer body(Class<? extends ServerPlayer> type, UUID id, ServerLevel level) throws ReflectiveOperationException {
		ServerPlayer body = (ServerPlayer) UNSAFE.allocateInstance(type);
		set(body, Entity.class, "uuid", id);
		set(body, Entity.class, "level", level);
		UNSAFE.putBoolean(body, UNSAFE.objectFieldOffset(Entity.class.getDeclaredField("onGround")), true);
		ServerPlayerGameMode mode = (ServerPlayerGameMode) UNSAFE.allocateInstance(ServerPlayerGameMode.class);
		set(mode, ServerPlayerGameMode.class, "gameModeForPlayer", GameType.SPECTATOR);
		set(body, ServerPlayer.class, "gameMode", mode);
		set(body, Player.class, "abilities", new Abilities());
		Field healthId = LivingEntity.class.getDeclaredField("DATA_HEALTH_ID");
		healthId.setAccessible(true);
		@SuppressWarnings("unchecked") EntityDataAccessor<Float> health = (EntityDataAccessor<Float>) healthId.get(null);
		SynchedEntityData.DataItem<?>[] items = new SynchedEntityData.DataItem<?>[health.id() + 1];
		items[health.id()] = new SynchedEntityData.DataItem<>(health, 20.0F);
		SynchedEntityData data = (SynchedEntityData) UNSAFE.allocateInstance(SynchedEntityData.class);
		set(data, SynchedEntityData.class, "itemsById", items);
		set(body, Entity.class, "entityData", data);
		return body;
	}

	private static void at(ServerPlayer body, int x) throws ReflectiveOperationException {
		Vec3 position = new Vec3(x + 0.5D, 70.0D, 0.5D);
		set(body, Entity.class, "position", position);
		set(body, Entity.class, "blockPosition", BlockPos.containing(position));
	}

	private static void set(Object target, Class<?> owner, String name, Object value) throws ReflectiveOperationException {
		UNSAFE.putObject(target, UNSAFE.objectFieldOffset(owner.getDeclaredField(name)), value);
	}

	private static sun.misc.Unsafe unsafe() {
		try {
			Field field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
			field.setAccessible(true);
			return (sun.misc.Unsafe) field.get(null);
		} catch (ReflectiveOperationException error) {
			throw new AssertionError(error);
		}
	}

	private static void check(boolean condition, String message) {
		if (!condition) throw new AssertionError("RoutesOfBotsOnlyVerification: " + message);
		assertions++;
	}

	private static final class World extends TestDedicatedServerBase {
		private Path folder;
		private Players players;

		@Override public Path getWorldPath(LevelResource resource) { return folder; }
		@Override public DedicatedPlayerList getPlayerList() { return players; }
	}

	private static final class Players extends DedicatedPlayerList {
		private List<ServerPlayer> online;

		private Players() { super(null, null, null); }

		@Override public List<ServerPlayer> getPlayers() { return online; }
	}

	/** Stone up to y 70 under open sky. */
	private static final class FlatLevel extends TestServerLevelBase {
		private DimensionType type;

		private FlatLevel() { super(null, null, null, null, null, null, false, 0L, null, false); }

		@Override public BlockState getBlockState(BlockPos position) { return (position.getY() < 70 ? Blocks.STONE : Blocks.AIR).defaultBlockState(); }
		@Override public DimensionType dimensionType() { return type; }
		@Override public int getHeight(Heightmap.Types kind, int x, int z) { return 70; }
	}
}
