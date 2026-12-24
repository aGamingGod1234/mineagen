package dev.agaminggod.mineagen.server.perception;

import dev.agaminggod.mineagen.compat.McCompat;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.agaminggod.mineagen.agent.AgentId;
import dev.agaminggod.mineagen.agent.AgentRecord;
import dev.agaminggod.mineagen.agent.AgentDomainException;
import dev.agaminggod.mineagen.server.AgentManager;
import dev.agaminggod.mineagen.server.ObservedWorldIdentity;
import dev.agaminggod.mineagen.server.WorldMemory;
import dev.agaminggod.mineagen.server.runtime.BlockPlacementAttemptPolicy;
import dev.agaminggod.mineagen.server.runtime.ServerActionExecutor;
import dev.agaminggod.mineagen.server.runtime.ServerActionRequest;
import dev.agaminggod.mineagen.server.runtime.ServerActionResult;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputRuntime;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputState;
import dev.agaminggod.mineagen.server.runtime.menu.MenuCapabilityRegistry;
import dev.agaminggod.mineagen.server.runtime.menu.MenuInspection;
import dev.agaminggod.mineagen.server.runtime.menu.MenuStackIdentity;
import dev.agaminggod.mineagen.world.ReadyChunks;
import dev.agaminggod.mineagen.world.WorldMutationRevisionAccess;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import java.util.Comparator;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.MapItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.level.block.entity.SignBlockEntity;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;

public final class ServerObservationCollector {
	public static final int MAX_ENTITIES = 64;
	public static final int MAX_BLOCKS = 128;
	public static final int BLOCK_RADIUS = 6;
	static final int BLOCK_VERTICAL_RADIUS = 3;
	/** Each local-scan cell's place in BlockObservationOrdering's order, so a scan is ordered without a sort. */
	private static final int[] BLOCK_SCAN_RANKS = BlockObservationOrdering.scanRanks(BLOCK_RADIUS, BLOCK_VERTICAL_RADIUS);
	public static final int MAX_BLOCKS_PER_TYPE = 8;
	/** Sparse first-surface hits let the agent see structures and resources at player-like distances. */
	public static final int MAX_LANDMARKS = 32;
	public static final int LANDMARK_SIGHT_DISTANCE = 256;
	public static final int ENTITY_SIGHT_DISTANCE = 128;
	static final int MAX_BLOCK_VISIBILITY_CHECKS = MAX_BLOCKS * 4;
	static final int MAX_BLOCK_VISIBILITY_CHECKS_PER_TYPE = MAX_BLOCKS_PER_TYPE * 4;
	/** Entity sight tests per observation, so a hidden crowd cannot cost one observation everything; threats already seen are free. */
	static final int MAX_ENTITY_VISIBILITY_CHECKS = MAX_ENTITIES * 4;
	private static final int MAX_LANDMARK_VISIBILITY_CHECKS = MAX_LANDMARKS * 3;
	private static final int[] SIGHT_YAW_OFFSETS = {
		-42, -35, -28, -21, -14, -7, 0, 7, 14, 21, 28, 35, 42
	};
	private static final int[] SIGHT_PITCH_OFFSETS = {-24, -16, -8, 0, 8, 16, 24};
	public static final int MAX_NEARBY_TRANSACTION_TARGETS = 16;
	public static final int MAX_OBSERVATION_TAGS = 32;
	public static final int MAX_TAG_COUNT_ENTRIES = 128;
	private static final int MAX_ENTITY_NAME_CODE_POINTS = 256;
	private static final int SPATIAL_CACHE_CAPACITY = 16;
	/** Position and local mutations are in the key, so this age only bounds how long a still agent's candidates are kept. */
	private static final long SPATIAL_CACHE_TICKS = 200L;
	private static final int LANDMARK_CACHE_CAPACITY = 16;
	/** Mutation revision keys provide freshness; this age bounds retained stationary poses. */
	private static final long LANDMARK_CACHE_TICKS = 200L;
	/** Structure, cave and vein rows cost thousands of block reads; half a second between recomputes is faster than a player reads the scene. */
	static final long SIGHTED_RECOMPUTE_TICKS = 10L;
	/** A still agent with a complete far-sight scan reuses its rows this long; the age bounds only what the revisions cannot see. */
	static final long SIGHTED_STILL_TICKS = 100L;
	/** Landmark sight rays are reused while the eye stays within half a block and the view within 4 degrees. */
	static final double LANDMARK_EYE_QUANTUM = 0.5D;
	static final float LANDMARK_VIEW_QUANTUM_DEGREES = 4.0F;
	private static final EquipmentSlot[] EQUIPMENT_SLOTS = EquipmentSlot.values();

	private final AgentManager manager;
	private final ServerActionExecutor actionExecutor;
	private final ObservationSectionCache<RawSpatialObservation.Key, RawSpatialObservation> spatialCache =
			new ObservationSectionCache<>(SPATIAL_CACHE_CAPACITY, SPATIAL_CACHE_TICKS, value -> value);
	private final ObservationSectionCache<LandmarkSampleKey, SightSample> landmarkCache =
			new ObservationSectionCache<>(LANDMARK_CACHE_CAPACITY, LANDMARK_CACHE_TICKS, value -> value);
	/** Far-sight rows each agent saw recently, so a structure is announced as new once, not on every glance. */
	private final Map<AgentId, SightedFeatures.Announcements> seenStructures = new HashMap<>();
	private final Map<ServerLevel, FarSight.LevelIndex> farSightIndexes = new java.util.WeakHashMap<>();
	/** Each agent's line-of-sight results, reused while its eye and the world in sight range are unchanged. */
	private final Map<AgentId, FarSight.SightCache> sightCaches = new HashMap<>();
	private final Map<AgentId, SightedMemo> sightedSamples = new HashMap<>();
	private final Map<AgentId, RawSpatialObservation.Key> spatialKeys = new HashMap<>();
	private final Map<AgentId, RawPlayerState> lastRawStates = new HashMap<>();
	private final PerceivedHarm perceivedHarm = new PerceivedHarm();
	private final HazardFacts hazardFacts = new HazardFacts(perceivedHarm);
	private final ThreatPerception threats = new ThreatPerception();
	// The full latched threat set each agent's last collected observation was built from; the JSON carries at most 8 rows.
	private final Map<AgentId, Set<String>> collectedThreatSignalKeys = new java.util.concurrent.ConcurrentHashMap<>();
	private final ProjectilePerception projectiles = new ProjectilePerception();
	private final SurvivalPerception survival = new SurvivalPerception(perceivedHarm);
	private final Map<AgentId, InventorySnapshot> lastInventories = new HashMap<>();
	private static final IdentityHashMap<Holder<?>, List<String>> TAG_VALUES = WorldMemory.perWorld(new IdentityHashMap<>());

	public ServerObservationCollector(AgentManager manager, ServerActionExecutor actionExecutor) {
		this.manager = Objects.requireNonNull(manager, "manager must not be null");
		this.actionExecutor = Objects.requireNonNull(actionExecutor, "actionExecutor must not be null");
	}

	/** Called after publication selects an attention event, never by quiet collection/heartbeats. */
	public void addDangerFooting(AgentId agentId, JsonObject observation) {
		if (!observation.has("attention") || !observation.get("attention").getAsBoolean()) return;
		JsonObject player = observation.getAsJsonObject("player");
		if (player == null || !(observation.has("threats") || player.get("fallDistance").getAsDouble() > 0
				|| player.get("health").getAsDouble() < player.get("maxHealth").getAsDouble())) return;
		manager.findAgentPlayer(agentId).ifPresent(agent -> {
			JsonObject footing = EdgeExposure.facts(agent);
			if (footing != null) player.add("footing", footing);
			if (observation.has("threats")) {
				JsonObject stand = dev.agaminggod.mineagen.server.runtime.controller.FightingPosition.facts(agent);
				if (stand != null) player.add("stand", stand);
			}
		});
	}

	/** The full latched threat signal keys ("uuid:signal") of the last observation built for this agent, or null; never on the wire. */
	public Set<String> collectedThreatSignalKeys(AgentId agentId) {
		return collectedThreatSignalKeys.get(agentId);
	}

	public void acknowledgeThreatSignals(AgentId agentId, Set<String> delivered) {
		threats.acknowledge(agentId, delivered);
	}

	public JsonObject collect(AgentId agentId) {
		AgentRecord record = manager.registry().require(agentId);
		ServerPlayer agent = manager.findAgentPlayer(agentId).orElse(null);
		JsonObject observation = new JsonObject();
		observation.addProperty("goalRevision", record.goalRevision());
		observation.addProperty("observedAtEpochMs", System.currentTimeMillis());
		boolean ready = agent != null && agent.isAlive();
		observation.addProperty("ready", ready);
		observation.addProperty("status", agent == null ? "PLAYER_UNAVAILABLE"
				: ready ? record.state().name() : "PLAYER_DEAD");
		if (!ready) {
			collectedThreatSignalKeys.put(agentId, Set.of());
			perceivedHarm.reset(agentId);
			survival.reset(agentId);
			if (agent != null) {
				JsonObject deathScreen = new JsonObject();
				deathScreen.addProperty("message", ObservationDetails.bounded(agent.getCombatTracker().getDeathMessage().getString(), 512));
				deathScreen.addProperty("score", agent.getScore());
				observation.add("deathScreen", deathScreen);
			}
			invalidate(agentId);
			return observation;
		}

		ServerLevel level = agent.level();
		ObservationVisibility.Frame visibility = ObservationVisibility.frame(level, agent);
		observation.add("position", vector(agent.position()));
		observation.add("routeMemory", RouteMemory.of(agent).facts(agent));
		observation.add("velocity", vector(agent.getDeltaMovement()));
		JsonObject view = new JsonObject();
		view.addProperty("yaw", finite(agent.getYRot()));
		view.addProperty("pitch", finite(agent.getXRot()));
		observation.add("view", view);

		JsonObject player = new JsonObject();
		player.addProperty("health", finite(agent.getHealth()));
		player.addProperty("maxHealth", finite(agent.getMaxHealth()));
		if (agent.getAbsorptionAmount() > 0) player.addProperty("absorption", Math.ceil(agent.getAbsorptionAmount()));
		player.addProperty("armor", Math.max(0, agent.getArmorValue()));
		player.addProperty("foodLevel", agent.getFoodData().getFoodLevel());
		player.addProperty("saturation", finite(agent.getFoodData().getSaturationLevel()));
		player.addProperty("gameMode", agent.gameMode.getGameModeForPlayer().getName());
		player.addProperty("onGround", agent.onGround());
		player.addProperty("inWater", agent.isInWater());
		player.addProperty("onFire", agent.isOnFire());
		player.addProperty("air", Math.max(0, agent.getAirSupply()));
		player.addProperty("maxAir", Math.max(1, agent.getMaxAirSupply()));
		// airSecondsLeft is the time before drowning damage starts.
		player.addProperty("underWater", agent.isUnderWater());
		// Only while an operator's /mineagen takeover owns the body, so the coordinator never wakes the model to act on it.
		if (dev.agaminggod.mineagen.server.pov.AgentControlReservations.isReserved(level.getServer(), agentId)) {
			player.addProperty("operatorControlled", true);
		}
		WaterAirFacts.add(agent, player);
		player.addProperty("suffocating", agent.isInWall());
		player.addProperty("fallDistance", finite(agent.fallDistance));
		if (agent.fallDistance > 0) player.addProperty("fallDamage", FallDanger.reportedDamage(agent));
		player.addProperty("pose", agent.getPose().name().toLowerCase(java.util.Locale.ROOT));
		player.addProperty("swimming", agent.isSwimming());
		player.addProperty("gliding", agent.isFallFlying());
		player.addProperty("sprinting", agent.isSprinting());
		player.addProperty("crouching", agent.isCrouching());
		player.addProperty("onClimbable", agent.onClimbable());
		player.addProperty("inLava", agent.isInLava());
		player.addProperty("horizontalCollision", agent.horizontalCollision);
		player.addProperty("verticalCollision", agent.verticalCollision);
		player.addProperty("passenger", agent.isPassenger());
		// Only shortly after a forced reposition (respawn, teleport, ender pearl): one journey does not span it.
		Long teleportTick = PlayerTeleports.recent(agent);
		if (teleportTick != null) player.addProperty("teleportTick", teleportTick);
		if (agent.getVehicle() != null) {
			JsonObject vehicle = new JsonObject();
			vehicle.addProperty("uuid", agent.getVehicle().getUUID().toString());
			vehicle.addProperty("type", BuiltInRegistries.ENTITY_TYPE.getKey(agent.getVehicle().getType()).toString());
			player.add("vehicle", vehicle);
		}
		LivingEntity attacker = agent.getLastHurtByMob();
		if (attacker != null && attacker.isAlive() && visibility.canSeeEntity(attacker)) {
			JsonObject threat = new JsonObject();
			threat.addProperty("uuid", attacker.getUUID().toString());
			threat.addProperty("type", BuiltInRegistries.ENTITY_TYPE.getKey(attacker.getType()).toString());
			threat.addProperty("distance", finite(agent.distanceTo(attacker)));
			player.add("lastAttacker", threat);
		}
		player.add("effects", effects(agent));
		if (level.dimensionType().hasSkyLight()) {
			BlockPos head = BlockPos.containing(agent.getEyePosition());
			int coverTop = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, head.getX(), head.getZ());
			BlockPos.MutableBlockPos cursor = head.mutable();
			player.addProperty("skyOpen", skyOpen(head.getY(), coverTop, y -> level.getBlockState(cursor.setY(y))));
		}
		long hazardStarted = PerceptionTiming.start();
		hazardFacts.addPlayerFacts(agentId, agent, visibility, player);
		PerceptionTiming.record("hazard_facts", hazardStarted);
		LavaSpread.Arrival lavaFlow = LavaSpread.towardBody(agent);
		if (lavaFlow != null) player.add("lavaFlow", lavaFlowFact(lavaFlow));
		long dropStarted = PerceptionTiming.start();
		JsonObject groundAhead = GroundAhead.facts(agent);
		if (groundAhead != null) player.add("groundAhead", groundAhead);
		// A lethal brink within a shove of the body, any way (groundAhead sees only the view heading).
		JsonObject brink = dev.agaminggod.mineagen.server.runtime.controller.BrinkGuard.facts(agent);
		if (brink != null) player.add("brink", brink);
		JsonObject edges = EdgeExposure.sides(agent);
		if (edges != null) player.add("edges", edges);
		JsonObject dropAhead = DropAhead.approachFacts(agent);
		if (dropAhead != null) player.add("dropAhead", dropAhead);
		PerceptionTiming.record("drop_ahead", dropStarted);
		observation.add("player", player);
		ThreatPerception.Snapshot threatSnapshot = threats.sample(agentId, agent);
		collectedThreatSignalKeys.put(agentId, threatSnapshot.signalKeys());
		JsonObject threat = ThreatPerception.toJson(threatSnapshot);
		if (threat != null) observation.add("threats", threat);
		JsonArray incoming = ProjectilePerception.toJson(projectiles.sample(agentId, agent));
		if (incoming != null) observation.add("incomingProjectiles", incoming);
		JsonObject healing = SurvivalPerception.toJson(survival.sample(agentId, agent, threatSnapshot));
		if (healing != null) observation.add("survival", healing);
		// Sounds a player would hear (sent packets plus client-only ambience such as lava), most salient first.
		JsonArray heard = HearingPerception.observe(agent);
		if (!heard.isEmpty()) observation.add("heard", heard);
		observation.add("interaction", interaction(agentId, agent));

		observation.add("inventory", inventory(agent));
		EntityRows entityRows = entities(level, agent, visibility);
		observation.add("entities", entityRows.rows());
		LongArrayList lavaRows = new LongArrayList();
		JsonObject spatial = spatialObservation(agentId, level, agent, visibility, lavaRows);
		observation.add("blocks", spatial.get("blocks"));
		long lavaStarted = PerceptionTiming.start();
		hazardFacts.rememberLava(agentId, agent, visibility, lavaRows, player);
		PerceptionTiming.record("lava_memory", lavaStarted);
		observation.add("landmarks", spatial.get("landmarks"));
		if (spatial.has("sighted")) observation.add("sighted", spatial.get("sighted"));
		observation.add("nearbyContainers", spatial.get("nearbyContainers"));
		observation.add("furnaces", actionExecutor.furnaceFacts(agent));
		JsonObject world = new JsonObject();
		world.addProperty("dimension", level.dimension().identifier().toString());
		if (PlayerHudInspection.reducedDebug(agent)) world.addProperty("reducedDebugInfo", true);
		// The biome at the feet, as F3 shows it.
		level.getBiome(agent.blockPosition()).unwrapKey().ifPresent(key -> world.addProperty("biome", key.identifier().toString()));
		world.addProperty("worldId", ObservedWorldIdentity.get(level.getServer()));
		world.addProperty("gameTime", level.getGameTime());
		world.addProperty("dayTime", level.getDefaultClockTime());
		// Dimension/time rules are player knowledge; nearby monsters remain unknown until bed use.
		var bedRule = level.environmentAttributes().getValue(net.minecraft.world.attribute.EnvironmentAttributes.BED_RULE, agent.blockPosition());
		JsonObject sleep = new JsonObject();
		sleep.addProperty("bedExplodes", McCompat.bedExplodes(bedRule));
		sleep.addProperty("timeAllowsSleep", bedRule.canSleep(level));
		world.add("sleep", sleep);
		// Sent to every client at login; dropped items age only in chunks within this many chunks of a player.
		world.addProperty("simulationDistance", level.getServer().getPlayerList().getSimulationDistance());
		world.addProperty("raining", level.isRaining());
		world.addProperty("thundering", level.isThundering());
		// Both shown to a player (difficulty in the menu, the gamerule by /gamerule): they decide whether health regenerates.
		world.addProperty("difficulty", level.getDifficulty().getSerializedName());
		world.addProperty("naturalRegeneration",
				level.getGameRules().get(net.minecraft.world.level.gamerules.GameRules.NATURAL_HEALTH_REGENERATION));
		observation.add("world", world);
		observation.add("currentAction", currentAction(agentId));
		observation.add("lastResult", lastResult(agentId));
		observation.add("perception", PlayerObservationEvents.snapshot(agent));
		JsonObject coverage = ObservationPage.coverage(observation);
		if (entityRows.visibilityChecksLimited()) {
			coverage.getAsJsonObject("sections").getAsJsonObject("entities").addProperty("visibilityChecksLimited", true);
		}
		// Placeable faces depend on the item placed; name the one they were judged for.
		ItemStack placementBasis = placementBasis(agent);
		JsonObject blockCoverage = coverage.getAsJsonObject("sections").getAsJsonObject("blocks");
		blockCoverage.addProperty("placeableFacesFor", RegistryIds.itemId(placementBasis.getItem()));
		if (placementBasis != agent.getMainHandItem()) blockCoverage.addProperty("placeableFacesStandIn", true);
		observation.add("coverage", coverage);
		// The model's own reflex rules: their state and recent firings, so the coordinator can report them.
		JsonObject reflexes = dev.agaminggod.mineagen.server.runtime.reflex.ReflexEngine.existing(manager.server())
				.map(engine -> engine.status(agentId)).orElse(null);
		if (reflexes != null) observation.add("reflexes", reflexes);
		return observation;
	}

	/** Read a focused page from the player's current entitled view without changing game state. */
	public JsonObject collectInspection(ServerPlayer agent, JsonObject query) {
		return collectInspection(null, agent, query);
	}

	public JsonObject collectInspection(AgentId agentId, ServerPlayer agent, JsonObject query) {
		String section = query.get("section").getAsString();
		if ("survey".equals(section)) return withInspectionMetadata(survey(agentId, agent, query), section, agent);
		int offset = query.has("offset") ? query.get("offset").getAsInt() : 0;
		int limit = query.has("limit") ? query.get("limit").getAsInt() : 16;
		if (offset < 0 || limit < 1 || limit > ObservationPage.MAX_ENTRIES) {
			throw new AgentDomainException("INVALID_INSPECTION", "offset must be nonnegative and limit must be between 1 and 32");
		}
		return withInspectionMetadata(inspectionSection(agent, query, section, offset, limit), section, agent);
	}

	private JsonObject inspectionSection(ServerPlayer agent, JsonObject query, String section, int offset, int limit) {
		JsonObject result;
		switch (section) {
			case "recipes" -> result = PlayerKnowledgeInspection.recipes(agent, query, offset, limit);
			case "mechanics" -> result = PlayerKnowledgeInspection.mechanics(agent);
			case "hud" -> result = PlayerHudInspection.collect(agent);
			case "events" -> result = PlayerObservationEvents.page(agent,
					query.has("afterSequence") ? query.get("afterSequence").getAsLong() : -1, offset, limit);
			case "inventory" -> result = ObservationPage.collect(agent.getInventory().getContainerSize(), offset, limit, slot -> {
				JsonObject item = ObservationDetails.item(agent, agent.getInventory().getItem(slot), true);
				item.addProperty("slot", slot);
				item.addProperty("hotbar", slot < 9);
				return item;
			}, "player_inventory");
			case "menu" -> {
				result = ObservationPage.collect(agent.containerMenu.slots.size(), offset, limit,
						slot -> menuSlot(agent, slot, true), "open_menu", 6_000);
				JsonObject menu = menuIdentity(agent);
				menu.add("details", MenuInspection.details(agent, offset, limit));
				result.add("menu", menu);
			}
			case "item" -> {
				int slot = query.get("slot").getAsInt();
				if (slot < 0 || slot >= agent.getInventory().getContainerSize()) {
					throw new AgentDomainException("INVALID_INSPECTION", "slot is outside the player's inventory");
				}
				ItemStack stack = agent.getInventory().getItem(slot);
				result = new JsonObject();
				JsonObject item = ObservationDetails.item(agent, stack, true);
				item.addProperty("slot", slot);
				result.add("item", item);
				if (!stack.isEmpty()) {
					var lines = stack.getTooltipLines(Item.TooltipContext.of(agent.level()), agent, TooltipFlag.NORMAL);
					result.add("tooltipPage", ObservationPage.collect(lines.size(), offset, limit, index -> {
						JsonObject line = new JsonObject();
						String text = lines.get(index).getString();
						line.addProperty("line", index);
						line.addProperty("text", ObservationDetails.bounded(text, 768));
						line.addProperty("truncated", text.length() > 768);
						return line;
					}, "normal_item_tooltip", 4_000));
				}
				var map = stack.has(DataComponents.MAP_ID) ? MapItem.getSavedData(stack, agent.level()) : null;
				if (map != null) {
					JsonObject mapView = ObservationPage.collect(128, offset, limit, row -> {
						JsonObject value = new JsonObject();
						value.addProperty("row", row);
						JsonArray colors = new JsonArray();
						for (int column = 0; column < 128; column++) colors.add(Byte.toUnsignedInt(map.colors[row * 128 + column]));
						value.add("colors", colors);
						return value;
					}, "carried_map_visible_pixels", 6_000);
					mapView.addProperty("width", 128);
					mapView.addProperty("height", 128);
					mapView.addProperty("encoding", "minecraft_map_palette_indices");
					JsonArray decorations = new JsonArray();
					int decorationCount = 0;
					for (var decoration : map.getDecorations()) {
						decorationCount++;
						if (decorationCount <= offset || decorations.size() >= Math.min(limit, 16)) continue;
						JsonObject value = new JsonObject();
						decoration.type().unwrapKey().ifPresent(key -> value.addProperty("type", key.identifier().toString()));
						value.addProperty("x", decoration.x());
						value.addProperty("y", decoration.y());
						value.addProperty("rotation", decoration.rot());
						decoration.name().ifPresent(name -> value.addProperty("name", ObservationDetails.bounded(name.getString(), 128)));
						decorations.add(value);
					}
					mapView.add("decorations", decorations);
					mapView.addProperty("decorationCount", decorationCount);
					mapView.addProperty("decorationOffset", offset);
					mapView.addProperty("nextDecorationOffset", Math.min(decorationCount, offset + decorations.size()));
					mapView.addProperty("hasMoreDecorations", offset + decorations.size() < decorationCount);
					result.add("map", mapView);
				}
				var written = stack.get(DataComponents.WRITTEN_BOOK_CONTENT);
				var writable = stack.get(DataComponents.WRITABLE_BOOK_CONTENT);
				if (written != null || writable != null) {
					List<String> pages = written != null
							? written.getPages(agent.isTextFilteringEnabled()).stream().map(value -> value.getString()).toList()
							: writable.getPages(agent.isTextFilteringEnabled()).toList();
					JsonObject page = ObservationPage.collect(pages.size(), offset, limit, index -> {
						JsonObject value = new JsonObject();
						value.addProperty("page", index);
						value.addProperty("text", ObservationDetails.bounded(pages.get(index), 2048));
						value.addProperty("truncated", pages.get(index).length() > 2048);
						return value;
					}, "held_book", 8_000);
					result.add("pages", page);
				}
			}
			case "block" -> {
				BlockPos position = new BlockPos(query.get("x").getAsInt(), query.get("y").getAsInt(), query.get("z").getAsInt());
				if (!ReadyChunks.ready(agent.level(), position) || !ObservationVisibility.canSeeBlock(agent.level(), agent, position)) {
					throw new AgentDomainException("TARGET_NOT_VISIBLE", "Block must be in the current visible, loaded view");
				}
				if (!agent.isWithinBlockInteractionRange(position, 0.0D)) {
					throw new AgentDomainException("TARGET_OUT_OF_RANGE", "Focused block inspection requires normal interaction range");
				}
				result = new JsonObject();
				JsonObject block = blockDetails(agent, position);
				if (agent.level().getBlockEntity(position) instanceof SignBlockEntity sign) {
					var text = McCompat.signText(sign, McCompat.facingFrontText(sign, agent));
					JsonArray lines = new JsonArray();
					for (var line : McCompat.signMessages(text, agent.isTextFilteringEnabled())) lines.add(ObservationDetails.bounded(line.getString(), 512));
					block.add("text", lines);
				}
				result.add("block", block);
			}
			case "entities" -> {
				ObservationVisibility.Frame visibility = ObservationVisibility.frame(agent.level(), agent);
				List<Entity> inView = agent.level().getEntities(agent, agent.getBoundingBox().inflate(ENTITY_SIGHT_DISTANCE), Entity::isAlive)
						.stream().filter(entity -> agent.distanceToSqr(entity) <= (double) ENTITY_SIGHT_DISTANCE * ENTITY_SIGHT_DISTANCE)
						.filter(entity -> !query.has("entityType") || BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString().equals(query.get("entityType").getAsString()))
						.filter(visibility::isEntityWithinView).sorted(Comparator.comparingDouble(agent::distanceToSqr)).toList();
				result = candidatePage(inView, offset, limit, MAX_ENTITY_VISIBILITY_CHECKS, visibility::hasLineOfSight,
						entity -> entityDetails(agent, entity), "current_visible_entities_within_128_blocks");
			}
			case "blocks" -> {
				ObservationVisibility.Frame visibility = ObservationVisibility.frame(agent.level(), agent);
				BlockPos center = agent.blockPosition();
				List<BlockPos> visible = rawSpatialObservation(agent.level(), agent, center).blocks().stream()
						.map(candidate -> center.offset(candidate.x(), candidate.y(), candidate.z()))
						.filter(visibility::canSeeBlock).toList();
				result = ObservationPage.collect(visible.size(), offset, limit, index -> blockDetails(agent, visible.get(index)), "current_visible_blocks_in_13_by_7_by_13_cube");
			}
			case "landmarks" -> {
				ObservationVisibility.Frame visibility = ObservationVisibility.frame(agent.level(), agent);
				JsonArray visible = landmarks(agent.level(), agent, visibility,
						visibleSurfaceCandidates(agent.level(), agent, agent.blockPosition()), Integer.MAX_VALUE);
				result = ObservationPage.collect(visible.size(), offset, limit, index -> visible.get(index).getAsJsonObject(),
						"current_visible_first_surface_camera_samples_within_256_blocks");
				result.getAsJsonObject("coverage").addProperty("sampled", true);
				result.getAsJsonObject("coverage").addProperty("maximumDistance", LANDMARK_SIGHT_DISTANCE);
				result.getAsJsonObject("coverage").addProperty("rayCount", SIGHT_YAW_OFFSETS.length * SIGHT_PITCH_OFFSETS.length);
			}
			case "nearby_containers" -> {
				ObservationVisibility.Frame visibility = ObservationVisibility.frame(agent.level(), agent);
				JsonArray visible = nearbyTransactionTargets(
						rawSpatialObservation(agent.level(), agent, agent.blockPosition()).containers(), agent.level()::getBlockState,
						target -> ReadyChunks.ready(agent.level(), target) && visibility.canSeeBlock(target), agent.position(),
						target -> agent.isWithinBlockInteractionRange(target, 0.0D), Integer.MAX_VALUE);
				result = ObservationPage.collect(visible.size(), offset, limit, index -> visible.get(index).getAsJsonObject(),
						"current_visible_menu_blocks_in_13_by_7_by_13_cube");
			}
			default -> throw new AgentDomainException("UNSUPPORTED_INSPECTION", "Unknown inspection section: " + section);
		}
		return result;
	}

	private static JsonObject withInspectionMetadata(JsonObject result, String section, ServerPlayer agent) {
		result.addProperty("section", section);
		result.addProperty("observedAtEpochMs", System.currentTimeMillis());
		result.addProperty("gameTime", agent.level().getGameTime());
		result.addProperty("dimension", agent.level().dimension().identifier().toString());
		result.addProperty("worldId", ObservedWorldIdentity.get(agent.level().getServer()));
		result.addProperty("revision", worldMutationRevision(agent.level(), agent.blockPosition(), LANDMARK_SIGHT_DISTANCE + 1));
		return result;
	}

	/**
	 * What the agent sees from its eye in its current view cone, from world data, filtered by include/exclude. Threats
	 * are always included; nothing turns the body.
	 */
	private JsonObject survey(AgentId agentId, ServerPlayer agent, JsonObject query) {
		ServerLevel level = agent.level();
		int rows = query.has("limit") ? query.get("limit").getAsInt() : FarSight.DEFAULT_SURVEY_ROWS;
		if (rows < 1 || rows > FarSight.MAX_ROWS) throw new AgentDomainException("INVALID_INSPECTION", "survey limit must be between 1 and 8");
		FarSight.Request request = FarSight.surveyRequest(inspectionStrings(query, "include"), inspectionStrings(query, "exclude"), rows);
		BlockPos position = agent.blockPosition();
		ObservationVisibility.Frame visibility = ObservationVisibility.frame(level, agent);
		RawSpatialObservation raw = agentId == null ? rawSpatialObservation(level, agent, position) : rawSpatial(agentId, level, agent, position);
		SightSample rays = agentId == null ? sightRays(level, agent, position) : sightSample(agentId, level, agent, position);
		Sighted sighted = sightedNow(agentId, level, agent, position, visibility, raw, rays, request);
		Map<FarSight.Section, Integer> limits = new java.util.EnumMap<>(FarSight.Section.class);
		for (FarSight.Section section : FarSight.Section.values()) limits.put(section, rows);
		JsonObject result = new JsonObject();
		result.add("survey", SightedFeatures.render(sighted.sample(), agent.getEyePosition(), agent.getYRot(),
				agentId == null ? new SightedFeatures.Announcements() : announcements(agentId), level.getGameTime(), false, limits, request.sections()));
		if (sighted.far().standingIn() != null) result.addProperty("standingIn", sighted.far().standingIn());
		if (agentId != null) {
			JsonObject threat = ThreatPerception.toJson(threats.sample(agentId, agent));
			if (threat != null) result.add("threats", threat);
		}
		JsonObject coverage = new JsonObject();
		// The range and pose this pass saw from, so a completed survey is remembered as one view cone from one eye.
		coverage.addProperty("rangeBlocks", (int) Math.floor(sighted.far().range()));
		coverage.add("eye", vector(agent.getEyePosition()));
		coverage.addProperty("yaw", finite(agent.getYRot()));
		coverage.addProperty("pitch", finite(agent.getXRot()));
		coverage.addProperty("gameTime", level.getGameTime());
		coverage.addProperty("smallBlocksWithin", FarSight.SMALL_SIGHT);
		coverage.addProperty("namedWithin", FarSight.NAMED_STRUCTURE_DISTANCE);
		coverage.addProperty("currentViewOnly", true);
		// False while chunk reads around a new position are still spread over ticks; a repeat shortly after sees more.
		coverage.addProperty("complete", sighted.far().complete());
		result.add("coverage", coverage);
		return result;
	}

	private static List<String> inspectionStrings(JsonObject query, String field) {
		if (!query.has(field)) return List.of();
		List<String> values = new ArrayList<>();
		for (var value : query.getAsJsonArray(field)) values.add(value.getAsString());
		return values;
	}

	private static JsonObject blockDetails(ServerPlayer agent, BlockPos position) {
		SeenTerrain.of(agent).acquireSightline(agent.getEyePosition(), Vec3.atCenterOf(position));
		BlockState state = agent.level().getBlockState(position);
		JsonObject block = new JsonObject();
		block.addProperty("x", position.getX());
		block.addProperty("y", position.getY());
		block.addProperty("z", position.getZ());
		block.addProperty("blockId", BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString());
		ObservationDetails.block(block, agent, position, state);
		return block;
	}

	private static JsonObject entityDetails(ServerPlayer agent, Entity entity) {
		JsonObject json = new JsonObject();
		json.addProperty("uuid", entity.getUUID().toString());
		json.addProperty("type", BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString());
		json.addProperty("name", boundedEntityName(entity.getName().getString()));
		json.addProperty("distance", finite(agent.distanceTo(entity)));
		json.add("position", vector(entity.position()));
		ObservationDetails.entity(json, agent, entity);
		// An inspected crystal says whether an arrow from here reaches it, and if not what stops it and what would help.
		if (entity instanceof net.minecraft.world.entity.boss.enderdragon.EndCrystal) {
			json.addProperty("arrowFromHere", dev.agaminggod.mineagen.server.runtime.controller.RangedShotCheck.fromHere(agent, entity));
		}
		if (entity instanceof ItemEntity itemEntity) {
			json.addProperty("itemId", BuiltInRegistries.ITEM.getKey(itemEntity.getItem().getItem()).toString());
			json.addProperty("count", itemEntity.getItem().getCount());
			json.add("tags", tags(itemEntity.getItem().typeHolder()));
		}
		if (entity instanceof ServerPlayer) json.addProperty("isPlayer", true);
		return json;
	}

	public void invalidate(AgentId agentId) {
		Objects.requireNonNull(agentId, "agentId must not be null");
		spatialKeys.remove(agentId);
		spatialCache.invalidateMatching(key -> key.agentId().equals(agentId));
		landmarkCache.invalidateMatching(key -> key.agentId().equals(agentId));
		synchronized (sightedSamples) {
			sightedSamples.remove(agentId);
		}
		synchronized (sightCaches) {
			sightCaches.remove(agentId);
		}
		invalidatePlayerState(agentId);
	}

	/** Terrain freshness follows position, view context and world mutations, not action completion. */
	public void invalidatePlayerState(AgentId agentId) {
		Objects.requireNonNull(agentId, "agentId must not be null");
		synchronized (lastRawStates) {
			lastRawStates.remove(agentId);
			lastInventories.remove(agentId);
		}
	}

	/** Agents whose raw state reached an edge the attention policy raises as a fact; quiet churn never reaches the bridge. */
	public List<RawPlayerChange> changedActiveAgentSamples(List<AgentRecord> records) {
		return changedActiveAgentSamples(records, false);
	}

	/** As above; {@code dropAheadFacts} is the connected coordinator's announced support for the approach edge. */
	public List<RawPlayerChange> changedActiveAgentSamples(List<AgentRecord> records, boolean dropAheadFacts) {
		Objects.requireNonNull(records, "records must not be null");
		List<RawPlayerChange> changed = new ArrayList<>();
		if (manager.server() == null) {
			synchronized (lastRawStates) {
				lastRawStates.clear();
				lastInventories.clear();
			}
			return List.of();
		}
		HashSet<AgentId> tracked = new HashSet<>();
		for (AgentRecord record : records) {
			AgentId agentId = record.agentId();
			tracked.add(agentId);
			ServerPlayer agent = manager.findAgentPlayer(agentId).orElse(null);
			if (agent == null || !agent.isAlive()) {
				perceivedHarm.reset(agentId);
				survival.reset(agentId);
				synchronized (lastRawStates) {
					lastRawStates.remove(agentId);
					lastInventories.remove(agentId);
				}
				continue;
			}
			ThreatPerception.Snapshot threatSnapshot = threats.sample(agentId, agent);
			// Survival signals ride the same forced-attention rule as threat signals: a new one is delivered now.
			Set<String> threatKeys = threatSnapshot.signalKeys();
			Set<String> projKeys = projectiles.sample(agentId, agent).signalKeys();
			Set<String> cloudKeys = CloudDanger.signalKeys(agent);
			Set<String> survSignals = survival.sample(agentId, agent, threatSnapshot).signals();
			JsonArray furnaceRows = actionExecutor.furnaceFacts(agent);
			Set<String> finalSignals;
			if (threatKeys.isEmpty() && projKeys.isEmpty() && cloudKeys.isEmpty() && survSignals.isEmpty() && furnaceRows.isEmpty()) {
				finalSignals = Set.of();
			} else {
				Set<String> signalKeys = new HashSet<>(threatKeys);
				for (String signal : projKeys) signalKeys.add("projectile:" + signal);
				for (String signal : cloudKeys) signalKeys.add("cloud:" + signal);
				for (String signal : survSignals) signalKeys.add("survival:" + signal);
				if (!furnaceRows.isEmpty()) {
					JsonObject furnaceFacts = new JsonObject();
					furnaceFacts.add("furnaces", furnaceRows);
					signalKeys.addAll(FurnaceMemory.readyFacts(furnaceFacts));
				}
				finalSignals = Set.copyOf(signalKeys);
			}
			RawPlayerState current = rawPlayerState(agent, finalSignals, dropAheadKey(agentId, agent, dropAheadFacts));
			synchronized (lastRawStates) {
				RawPlayerState previous = lastRawStates.put(agentId, current);
				boolean inventoryChanged = updateInventory(agentId, agent);
				// Every sample refreshes the baseline, but only an attention-policy fact is reported; routine state waits for the heartbeat.
				if (previous != null && (!current.equals(previous) || inventoryChanged)) {
					if (current.requiresForcedAttention(previous, inventoryChanged)) changed.add(new RawPlayerChange(agentId, true));
					// Water and drop geometry refresh for authored guards; only a real attention delta wakes the model.
					else if (current.dropAheadChanged(previous) || current.airSampleChanged(previous)) changed.add(new RawPlayerChange(agentId, false, true));
				}
			}
		}
		synchronized (lastRawStates) {
			lastRawStates.keySet().removeIf(agentId -> !tracked.contains(agentId));
			threats.retain(tracked);
			collectedThreatSignalKeys.keySet().retainAll(tracked);
			projectiles.retain(tracked);
			synchronized (seenStructures) {
				SightedFeatures.retain(seenStructures, tracked);
			}
			synchronized (sightedSamples) {
				SightedFeatures.retain(sightedSamples, tracked);
			}
			synchronized (sightCaches) {
				SightedFeatures.retain(sightCaches, tracked);
			}
			survival.retain(tracked);
			hazardFacts.retain(tracked);
			lastInventories.keySet().removeIf(agentId -> !tracked.contains(agentId));
		}
		return List.copyOf(changed);
	}

	public record RawPlayerChange(AgentId agentId, boolean forceAttention, boolean sampleNow) {
		public RawPlayerChange(AgentId agentId, boolean forceAttention) {
			this(agentId, forceAttention, false);
		}
	}

	private JsonObject spatialObservation(
			AgentId agentId,
			ServerLevel level,
			ServerPlayer agent,
			ObservationVisibility.Frame visibility,
			LongArrayList lavaRows
	) {
		BlockPos position = agent.blockPosition();
		RawSpatialObservation raw = rawSpatial(agentId, level, agent, position);
		Vec3 eye = agent.getEyePosition();
		LandmarkSampleKey sightKey = landmarkKey(agentId, level, agent, position);
		SightSample sight = sightSample(level, agent, position, sightKey);
		JsonObject value = new JsonObject();
		value.add("blocks", blocks(level, agent, raw.blocks(), visibility, lavaRows));
		RouteMemory.of(agent).seen(agent, value.getAsJsonArray("blocks"));
		value.add("landmarks", landmarks(level, agent, visibility, sight.surfaces()));
		StillPose pose = new StillPose(spatialKeys.get(agentId), sightKey, eye.x, eye.y, eye.z, agent.getYRot(), agent.getXRot());
		SightedFeatures.Sample seen = sightedSample(agentId, level, agent, position, visibility, raw, sight, pose);
		JsonObject sighted = SightedFeatures.toJson(seen, eye, agent.getYRot(), announcements(agentId), level.getGameTime());
		// Recomputed every observation (unlike the throttled rows) so a just-cast block shows in the frame at once.
		JsonArray portalFrames = PortalFrameSight.observe(level, position, eye, agent.getYRot(), visibility, raw.blocks());
		if (portalFrames != null) {
			if (sighted == null) sighted = new JsonObject();
			sighted.add("portalFrames", portalFrames);
		}
		if (sighted != null) value.add("sighted", sighted);
		value.add("nearbyContainers", nearbyTransactionTargets(raw.containers(), level::getBlockState,
				target -> ReadyChunks.ready(level, target) && visibility.canSeeBlock(target), agent.position(),
				target -> agent.isWithinBlockInteractionRange(target, 0.0D)));
		return value;
	}

	private RawSpatialObservation rawSpatial(AgentId agentId, ServerLevel level, ServerPlayer agent, BlockPos position) {
		RawSpatialObservation.Key key = spatialKey(agentId, level.dimension().identifier().toString(),
				position, worldMutationRevision(level, position, BLOCK_RADIUS));
		RawSpatialObservation.Key previous = spatialKeys.put(agentId, key);
		if (previous != null && !previous.equals(key)) spatialCache.invalidate(previous);
		RawSpatialObservation raw = spatialCache.getOrCompute(key, level.getGameTime(), () -> rawSpatialObservation(level, agent, position));
		// Freshly made ground records a change, but ground that only regains its place in memory does not: a scan that missed it is not kept.
		if (raw.pending()) spatialCache.invalidate(key);
		return raw;
	}

	private static LandmarkSampleKey landmarkKey(AgentId agentId, ServerLevel level, ServerPlayer agent, BlockPos position) {
		Vec3 eye = agent.getEyePosition();
		// Quantized so a still agent's small head movements reuse the sight rays instead of recasting all 80.
		return new LandmarkSampleKey(
			agentId,
			level.dimension().identifier().toString(),
			position.getX(),
			position.getY(),
			position.getZ(),
			quantize(eye.x, LANDMARK_EYE_QUANTUM),
			quantize(eye.y, LANDMARK_EYE_QUANTUM),
			quantize(eye.z, LANDMARK_EYE_QUANTUM),
			(float) quantize(net.minecraft.util.Mth.wrapDegrees(agent.getYRot()), LANDMARK_VIEW_QUANTUM_DEGREES),
			(float) quantize(agent.getXRot(), LANDMARK_VIEW_QUANTUM_DEGREES),
			quantize(agent.getY(), LANDMARK_EYE_QUANTUM),
			agent.isDescending(),
			agent.getMainHandItem().getItem(),
			worldMutationRevision(level, position, LANDMARK_SIGHT_DISTANCE + 1)
		);
	}

	private SightSample sightSample(AgentId agentId, ServerLevel level, ServerPlayer agent, BlockPos position) {
		return sightSample(level, agent, position, landmarkKey(agentId, level, agent, position));
	}

	private SightSample sightSample(ServerLevel level, ServerPlayer agent, BlockPos position, LandmarkSampleKey landmarkKey) {
		SightSample sample = landmarkCache.getOrCompute(
			landmarkKey,
			level.getGameTime(),
			() -> {
				long started = PerceptionTiming.start();
				SightSample rays = sightRays(level, agent, position);
				PerceptionTiming.record("sight_rays", started);
				return rays;
			}
		);
		if (sample.pending()) landmarkCache.invalidate(landmarkKey);
		return sample;
	}

	static RawSpatialObservation.Key spatialKey(AgentId agentId, String dimension, BlockPos position, long revision) {
		return new RawSpatialObservation.Key(agentId, dimension, position.getX(), position.getY(), position.getZ(), revision);
	}

	private JsonObject currentAction(AgentId agentId) {
		JsonObject json = new JsonObject();
		ServerActionRequest request = actionExecutor.activeRequest(agentId);
		json.addProperty("active", request != null);
		if (request != null) {
			json.addProperty("actionId", request.actionId());
			json.addProperty("actionType", request.type().wireName());
		}
		return json;
	}

	private JsonObject lastResult(AgentId agentId) {
		JsonObject json = new JsonObject();
		ServerActionResult result = actionExecutor.lastResult(agentId);
		json.addProperty("present", result != null);
		if (result != null) {
			json.addProperty("actionId", result.actionId());
			json.addProperty("actionType", result.actionType().wireName());
			json.addProperty("state", result.state().name());
			json.addProperty("reasonCode", result.reasonCode());
			json.addProperty("message", result.message());
		}
		return json;
	}

	private JsonObject interaction(AgentId agentId, ServerPlayer agent) {
		JsonObject interaction = new JsonObject();
		interaction.addProperty("mainHandItemId", itemId(agent.getMainHandItem()));
		interaction.addProperty("offHandItemId", itemId(agent.getOffhandItem()));
		interaction.addProperty("usingItem", agent.isUsingItem());
		interaction.addProperty(
				"activeHand",
				agent.isUsingItem() ? agent.getUsedItemHand().name().toLowerCase(java.util.Locale.ROOT) : "none"
		);
		interaction.addProperty("useRemainingTicks", Math.max(0, agent.getUseItemRemainingTicks()));
		interaction.addProperty("attackCooldown", finite(agent.getAttackStrengthScale(0.0F)));

		var currentInput = AgentInputRuntime.controller(agent).currentState(agentId);
		AgentInputState input = currentInput
				.orElseGet(() -> AgentInputState.idle(
						agent.getYRot(),
						agent.getXRot(),
						agent.getInventory().getSelectedSlot()
				));
		JsonObject inputJson = new JsonObject();
		inputJson.addProperty("active", currentInput.isPresent());
		inputJson.addProperty("forward", finite(input.forward()));
		inputJson.addProperty("strafe", finite(input.strafe()));
		inputJson.addProperty("jump", input.jump());
		inputJson.addProperty("sneak", input.sneak());
		inputJson.addProperty("sprint", input.sprint());
		inputJson.addProperty("attack", input.attack());
		inputJson.addProperty("use", input.use());
		inputJson.addProperty("yaw", finite(input.yaw()));
		inputJson.addProperty("pitch", finite(input.pitch()));
		inputJson.addProperty("selectedSlot", input.selectedSlot());
		inputJson.addProperty("hand", input.hand().name().toLowerCase(java.util.Locale.ROOT));
		interaction.add("input", inputJson);

		JsonObject menu = menuIdentity(agent);
		JsonArray menuSlots = new JsonArray();
		for (int index = 0; index < agent.containerMenu.slots.size() && index < 16; index++) {
			menuSlots.add(menuSlot(agent, index, false));
		}
		menu.add("slots", menuSlots);
		menu.addProperty("offset", 0);
		menu.addProperty("hasMore", menuSlots.size() < agent.containerMenu.slots.size());
		interaction.add("menu", menu);

		interaction.add("rayTarget", crosshair(agent));
		return interaction;
	}

	static JsonObject crosshair(ServerPlayer agent) {
		double reach = Math.max(agent.blockInteractionRange(), agent.entityInteractionRange());
		HitResult block = agent.pick(readyReach(agent, reach), 0.0F, false);
		Vec3 eye = agent.getEyePosition();
		Vec3 view = agent.getViewVector(0.0F).scale(reach);
		double distanceSquared = block.getType() == HitResult.Type.MISS ? reach * reach : eye.distanceToSqr(block.getLocation());
		var entity = net.minecraft.world.entity.projectile.ProjectileUtil.getEntityHitResult(agent, eye, eye.add(view),
				agent.getBoundingBox().expandTowards(view).inflate(1.0D), candidate -> !candidate.isSpectator() && candidate.isPickable(), distanceSquared);
		if (entity != null && eye.distanceToSqr(entity.getLocation()) <= agent.entityInteractionRange() * agent.entityInteractionRange()) {
			JsonObject result = new JsonObject();
			result.addProperty("type", "entity");
			result.addProperty("uuid", entity.getEntity().getUUID().toString());
			result.addProperty("entityType", BuiltInRegistries.ENTITY_TYPE.getKey(entity.getEntity().getType()).toString());
			return result;
		}
		if (block.getType() != HitResult.Type.MISS && eye.distanceToSqr(block.getLocation()) > agent.blockInteractionRange() * agent.blockInteractionRange()) {
			JsonObject result = new JsonObject();
			result.addProperty("type", "miss");
			return result;
		}
		return rayTarget(block, position -> BuiltInRegistries.BLOCK.getKey(agent.level().getBlockState(position).getBlock()).toString());
	}

	/** How far along the crosshair every block can be read now: {@code reach}, or short of ground still being made. */
	private static double readyReach(ServerPlayer agent, double reach) {
		// The same eye and view as Entity.pick at partial tick 0.
		Vec3 eye = agent.getEyePosition(0.0F), view = agent.getViewVector(0.0F);
		double ready = reach;
		while (ready > 0.0D && !ObservationVisibility.hasLoadedSightPath(agent.level(), eye, eye.add(view.scale(ready)))) ready -= 0.25D;
		return Math.max(0.0D, ready);
	}

	private static JsonObject menuIdentity(ServerPlayer agent) {
		JsonObject menu = new JsonObject();
		String menuType = MenuInspection.menuId(agent.containerMenu);
		menu.addProperty("type", menuType);
		menu.addProperty("containerId", agent.containerMenu.containerId);
		menu.addProperty("stateId", agent.containerMenu.getStateId());
		menu.addProperty("slotCount", agent.containerMenu.slots.size());
		menu.add("cursor", ObservationDetails.item(agent, agent.containerMenu.getCarried(), false));
		JsonArray menuCapabilities = new JsonArray();
		MenuCapabilityRegistry.capabilities(menuType).orElse(List.of()).forEach(menuCapabilities::add);
		menu.add("capabilities", menuCapabilities);
		return menu;
	}

	private static JsonObject menuSlot(ServerPlayer agent, int index, boolean detailed) {
		var slot = agent.containerMenu.getSlot(index);
		JsonObject item = detailed ? ObservationDetails.item(agent, slot.getItem(), true) : compactItem(slot.getItem());
		if (!detailed && !slot.getItem().isEmpty()) item.addProperty("fingerprint", MenuStackIdentity.fingerprint(slot.getItem(), agent.registryAccess()));
		item.addProperty("slot", index);
		if (detailed) {
			item.addProperty("x", slot.x);
			item.addProperty("y", slot.y);
			item.addProperty("pickupAllowed", slot.mayPickup(agent));
			item.addProperty("slotLimit", slot.getMaxStackSize());
		}
		return item;
	}

	static JsonObject rayTarget(HitResult hit, Function<BlockPos, String> blockIdAt) {
		JsonObject rayTarget = new JsonObject();
		rayTarget.addProperty("type", hit.getType().name().toLowerCase(java.util.Locale.ROOT));
		if (hit.getType() == HitResult.Type.BLOCK && hit instanceof BlockHitResult blockHit) {
			BlockPos position = blockHit.getBlockPos();
			rayTarget.addProperty("x", position.getX());
			rayTarget.addProperty("y", position.getY());
			rayTarget.addProperty("z", position.getZ());
			rayTarget.addProperty("face", blockHit.getDirection().getName());
			rayTarget.addProperty("blockId", blockIdAt.apply(position));
		}
		return rayTarget;
	}

	private static JsonObject compactItem(ItemStack stack) {
		JsonObject item = new JsonObject();
		item.addProperty("itemId", itemId(stack));
		item.addProperty("count", stack.isEmpty() ? 0 : stack.getCount());
		return item;
	}

	private static String itemId(ItemStack stack) {
		return stack.isEmpty() ? "minecraft:air" : RegistryIds.itemId(stack.getItem());
	}

	private static JsonArray effects(ServerPlayer agent) {
		JsonArray values = new JsonArray();
		int count = 0;
		for (var effect : agent.getActiveEffects()) {
			if (count++ == 32) break;
			JsonObject json = new JsonObject();
			json.addProperty("effectId", effect.getEffect().unwrapKey()
					.map(key -> key.identifier().toString()).orElse(effect.getDescriptionId()));
			json.addProperty("amplifier", effect.getAmplifier());
			json.addProperty("duration", effect.getDuration());
			values.add(json);
		}
		return values;
	}

	private static JsonObject inventory(ServerPlayer agent) {
		JsonObject inventory = new JsonObject();
		JsonArray items = new JsonArray();
		Map<String, Integer> tagCounts = new HashMap<>();
		FoodObservation food = new FoodObservation();
		for (EquipmentSlot slot : EQUIPMENT_SLOTS) {
			ItemStack stack = agent.getItemBySlot(slot);
			if (stack.isEmpty()) continue;
			List<String> tags = tagValues(stack.typeHolder());
			JsonObject item = item(stack, tags);
			ObservationDetails.item(agent, stack, false).entrySet().forEach(entry -> item.add(entry.getKey(), entry.getValue()));
			item.addProperty("slot", slot.getName());
			items.add(item);
			addTagCounts(tagCounts, stack.getCount(), tags);
			food.add(stack);
		}
		Inventory playerInventory = agent.getInventory();
		int selectedMainHandSlot = playerInventory.getSelectedSlot();
		for (int slot = 0; slot < playerInventory.getContainerSize() && items.size() < 64; slot++) {
			if (!InventoryObservationSlots.shouldEmitNumeric(
					slot,
					selectedMainHandSlot,
					Inventory.EQUIPMENT_SLOT_MAPPING.containsKey(slot)
			)) continue;
			ItemStack stack = playerInventory.getItem(slot);
			if (stack.isEmpty()) continue;
			List<String> tags = tagValues(stack.typeHolder());
			JsonObject item = item(stack, tags);
			ObservationDetails.item(agent, stack, false).entrySet().forEach(entry -> item.add(entry.getKey(), entry.getValue()));
			item.addProperty("slot", slot);
			item.addProperty("hotbar", slot < 9);
			items.add(item);
			addTagCounts(tagCounts, stack.getCount(), tags);
			food.add(stack);
		}
		inventory.add("items", items);
		JsonObject counts = new JsonObject();
		tagCounts.entrySet().stream().sorted(Map.Entry.comparingByKey()).limit(MAX_TAG_COUNT_ENTRIES)
				.forEach(entry -> counts.addProperty(entry.getKey(), entry.getValue()));
		inventory.add("tagCounts", counts);
		inventory.add("food", food.toJson());
		inventory.addProperty("selectedItem", BuiltInRegistries.ITEM.getKey(agent.getMainHandItem().getItem()).toString());
		inventory.addProperty("selectedSlot", selectedMainHandSlot);
		return inventory;
	}

	private static JsonObject item(ItemStack stack, List<String> tags) {
		JsonObject item = new JsonObject();
		item.addProperty("itemId", BuiltInRegistries.ITEM.getKey(stack.getItem()).toString());
		item.addProperty("count", stack.getCount());
		item.addProperty("damage", stack.getDamageValue());
		item.addProperty("maxDamage", stack.getMaxDamage());
		item.add("tags", tags(tags));
		return item;
	}

	private static void addTagCounts(Map<String, Integer> counts, int stackCount, List<String> tags) {
		tags.forEach(tag -> counts.merge(tag, stackCount, Integer::sum));
	}

	/** Vanilla 26.1 BlockState.blocksMotion (removed in 26.3), kept in code so the check needs no loaded tags. */
	static boolean blocksMotion(BlockState state) {
		return !state.is(net.minecraft.world.level.block.Blocks.COBWEB) && !state.is(net.minecraft.world.level.block.Blocks.BAMBOO_SAPLING) && state.isSolid();
	}

	/** {@link #skyOpen(int, int, IntFunction)} for the head cell {@code head}: the observation's player.skyOpen there. */
	public static boolean skyOpenAt(net.minecraft.world.level.Level level, BlockPos head) {
		if (!level.dimensionType().hasSkyLight()) return false;
		int coverTop = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, head.getX(), head.getZ());
		BlockPos.MutableBlockPos cursor = head.mutable();
		return skyOpen(head.getY(), coverTop, y -> level.getBlockState(cursor.setY(y)));
	}

	/** Nothing roofs the column above the head: leaves and water are looked through, everything else blocking motion is a roof. */
	static boolean skyOpen(int headY, int coverTop, IntFunction<BlockState> column) {
		for (int y = coverTop - 1; y >= headY; y--) {
			BlockState state = column.apply(y);
			if (blocksMotion(state) && !(state.getBlock() instanceof LeavesBlock)) return false;
		}
		return true;
	}

	static JsonArray tags(Holder<?> holder) {
		return tags(tagValues(holder));
	}

	private static JsonArray tags(List<String> tags) {
		JsonArray values = new JsonArray();
		tags.forEach(values::add);
		return values;
	}

	private static List<String> tagValues(Holder<?> holder) {
		List<String> cached;
		synchronized (TAG_VALUES) {
			cached = TAG_VALUES.get(holder);
			if (cached == null) {
				cached = holder.tags().map(tag -> "#" + tag.location().toString())
						.sorted().limit(MAX_OBSERVATION_TAGS).toList();
				TAG_VALUES.put(holder, cached);
			}
		}
		return cached;
	}

	/** Clears holder-derived tag values after datapack tags are reloaded. */
	public static void clearTagCache() {
		synchronized (TAG_VALUES) {
			TAG_VALUES.clear();
		}
		FarSight.clearKinds();
		SightedFeatures.clearCaches();
	}

	private record EntityRows(JsonArray rows, boolean visibilityChecksLimited) {
	}

	private static EntityRows entities(
			ServerLevel level,
			ServerPlayer agent,
			ObservationVisibility.Frame visibility
	) {
		JsonArray values = new JsonArray();
		// Destroyed End crystals keep their rows ahead of the farthest live entities: a crystal believed standing sends the bot up a pillar.
		JsonArray goneCrystals = EndCrystalWatch.rows(EndCrystalWatch.witnessed(level, agent, visibility), agent, EndCrystalWatch.MAX_ROWS);
		ArrayList<Entity> candidates = new ArrayList<>();
		for (Entity entity : level.getEntities(agent, agent.getBoundingBox().inflate(ENTITY_SIGHT_DISTANCE), Entity::isAlive)) {
			if (agent.distanceToSqr(entity) <= (double) ENTITY_SIGHT_DISTANCE * ENTITY_SIGHT_DISTANCE && visibility.isEntityWithinView(entity)) {
				candidates.add(entity);
			}
		}
		ObservedEntities<Entity> observed = selectObservedEntities(huntingThreats(level, agent), candidates,
				Comparator.comparingDouble(agent::distanceToSqr), visibility::isEntityWithinView, visibility::hasLineOfSight,
				MAX_ENTITIES - goneCrystals.size(), MAX_ENTITY_VISIBILITY_CHECKS);
		List<Entity> heard = observed.heard();
		List<Entity> selected = new ArrayList<>(heard);
		selected.addAll(observed.seen());
		selected.sort(Comparator.comparingDouble(agent::distanceToSqr));
		for (Entity entity : selected) {
					JsonObject json = new JsonObject();
					json.addProperty("uuid", entity.getUUID().toString());
					json.addProperty("type", BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString());
					json.addProperty("name", boundedEntityName(entity.getName().getString()));
					json.addProperty("distance", finite(agent.distanceTo(entity)));
					json.add("position", vector(entity.position()));
					ObservationDetails.entity(json, agent, entity);
					json.addProperty("perceivedBy", heard.contains(entity) ? "sound" : "sight");
					if (entity instanceof ServerPlayer player) {
						json.addProperty("isPlayer", true);
					}
					if (entity instanceof ItemEntity itemEntity) {
						json.addProperty("itemId", BuiltInRegistries.ITEM.getKey(itemEntity.getItem().getItem()).toString());
						json.addProperty("count", itemEntity.getItem().getCount());
						json.add("tags", tags(itemEntity.getItem().typeHolder()));
					}
					values.add(json);
		}
		java.util.Set<String> liveIds = new java.util.HashSet<>();
		for (Entity entity : selected) liveIds.add(entity.getUUID().toString());
		for (var row : goneCrystals) {
			if (!liveIds.contains(row.getAsJsonObject().get("uuid").getAsString())) values.add(row);
		}
		return new EntityRows(values, observed.visibilityChecksLimited());
	}

	/** Non-silent hunters can be heard. Silent entities still participate in ordinary sight,
	 * and the separate threat tracker retains attack and damage warnings. */
	private static List<Entity> huntingThreats(ServerLevel level, ServerPlayer agent) {
		List<Entity> hunting = new ArrayList<>();
		for (net.minecraft.world.entity.Mob mob : level.getEntitiesOfClass(net.minecraft.world.entity.Mob.class,
				agent.getBoundingBox().inflate(ThreatPerception.RANGE), mob -> ThreatPerception.isHostileTo(mob, agent) && mob.isAlive())) {
			if (agent.distanceTo(mob) > ThreatPerception.RANGE) continue;
			boolean hurtRecently = agent.getLastHurtByMob() == mob && agent.tickCount - agent.getLastHurtByMobTimestamp() <= 100;
			if (hearsThreat(mob.getTarget() == agent, hurtRecently, mob.isSilent())) hunting.add(mob);
		}
		return hunting;
	}

	/** Heard hunting hostiles (at most 8), seen entities, whether visibility tests ran out, and how many ran. */
	record ObservedEntities<T>(List<T> heard, List<T> seen, boolean visibilityChecksLimited, int checks) {
	}

	/**
	 * Chooses entity rows under one visibility budget. Hunting hostiles come first, nearest first: seen if in view with a
	 * clear line, else heard, so none is dropped for budget. The rest of the budget picks the nearest visible others.
	 */
	static <T> ObservedEntities<T> selectObservedEntities(
			List<T> hunting,
			List<T> inView,
			Comparator<? super T> nearestFirst,
			Predicate<? super T> withinView,
			Predicate<? super T> lineOfSight,
			int maximumEntries,
			int maximumChecks
	) {
		ArrayList<T> orderedHunting = new ArrayList<>(hunting);
		orderedHunting.sort(nearestFirst);
		Set<T> seenThreats = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
		Set<T> notSeen = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
		List<T> heard = new ArrayList<>();
		int checks = 0;
		boolean limited = false;
		for (T mob : orderedHunting) {
			boolean seen = false;
			if (withinView.test(mob)) {
				if (checks < maximumChecks) {
					checks++;
					seen = lineOfSight.test(mob);
				} else {
					limited = true;
				}
			}
			if (seen) {
				seenThreats.add(mob);
			} else {
				notSeen.add(mob);
				if (heard.size() < 8) heard.add(mob);
			}
		}
		List<T> others = inView.stream().filter(entity -> !notSeen.contains(entity)).toList();
		VisibleSelection<T> seen = selectNearestVisible(others, nearestFirst, maximumEntries - heard.size(), maximumChecks - checks,
				seenThreats::contains, lineOfSight);
		return new ObservedEntities<>(List.copyOf(heard), seen.selected(), limited || seen.visibilityChecksLimited(), checks + seen.checks());
	}

	/**
	 * One page of visible entries from candidates nearest first. The offset counts candidates, and a page tests at most
	 * {@code maximumChecks} of them, so a hidden crowd costs a bounded amount and nextOffset always moves forward.
	 */
	static <T> JsonObject candidatePage(List<T> ordered, int offset, int limit, int maximumChecks, Predicate<? super T> visible,
			Function<? super T, JsonObject> details, String source) {
		int index = Math.min(offset, ordered.size()), checks = 0;
		List<T> entries = new ArrayList<>();
		List<Integer> positions = new ArrayList<>();
		while (index < ordered.size() && entries.size() < limit && checks < maximumChecks) {
			T candidate = ordered.get(index);
			checks++;
			if (visible.test(candidate)) {
				entries.add(candidate);
				positions.add(index);
			}
			index++;
		}
		JsonObject result = ObservationPage.collect(entries.size(), 0, limit, entry -> details.apply(entries.get(entry)), source,
				ObservationPage.MAX_BYTES - 256);
		JsonObject coverage = result.getAsJsonObject("coverage");
		int returnedThrough = coverage.get("nextOffset").getAsInt();
		int next = returnedThrough < entries.size() ? positions.get(returnedThrough) : index;
		if (coverage.has("omittedEntry")) {
			JsonObject omitted = coverage.getAsJsonObject("omittedEntry");
			omitted.addProperty("offset", positions.get(omitted.get("offset").getAsInt()));
		}
		coverage.addProperty("offset", offset);
		coverage.addProperty("offsetCounts", "candidates_in_view_nearest_first");
		coverage.addProperty("total", ordered.size());
		coverage.addProperty("hasMore", next < ordered.size());
		coverage.addProperty("nextOffset", next);
		coverage.addProperty("complete", offset == 0 && next >= ordered.size() && !coverage.has("omittedEntry"));
		coverage.addProperty("visibilityChecks", checks);
		if (checks >= maximumChecks && index < ordered.size() && entries.size() < limit) coverage.addProperty("visibilityChecksLimited", true);
		return result;
	}

	/** Whether the agent perceives this entity as its observation does: seen, or heard hunting it within 16 blocks. */
	public static boolean perceives(ServerPlayer agent, ObservationVisibility.Frame visibility, Entity entity) {
		if (visibility.isEntityWithinView(entity) && visibility.hasLineOfSight(entity)) return true;
		if (!(entity instanceof net.minecraft.world.entity.Mob mob) || !ThreatPerception.isHostileTo(mob, agent)
				|| agent.distanceTo(mob) > ThreatPerception.RANGE) return false;
		boolean hurtRecently = agent.getLastHurtByMob() == mob && agent.tickCount - agent.getLastHurtByMobTimestamp() <= 100;
		return hearsThreat(mob.getTarget() == agent, hurtRecently, mob.isSilent());
	}

	/** Threat warnings use a proximity approximation, distinct from the individual sound packets. */
	static boolean hearsThreat(boolean targetingAgent, boolean hurtAgentRecently, boolean silent) {
		return !silent && (targetingAgent || hurtAgentRecently);
	}

	static <T> List<T> selectNearestVisible(
			List<T> candidates,
			Comparator<? super T> nearestFirst,
			int maximumEntries,
			Predicate<? super T> visible
	) {
		return selectNearestVisible(candidates, nearestFirst, maximumEntries, Integer.MAX_VALUE, candidate -> false, visible).selected();
	}

	record VisibleSelection<T>(List<T> selected, boolean visibilityChecksLimited, int untested, int checks) {
	}

	/** Up to {@code maximumEntries} visible candidates nearest first with at most {@code maximumChecks} tests; {@code knownVisible} ones need no test. */
	static <T> VisibleSelection<T> selectNearestVisible(
			List<T> candidates,
			Comparator<? super T> nearestFirst,
			int maximumEntries,
			int maximumChecks,
			Predicate<? super T> knownVisible,
			Predicate<? super T> visible
	) {
		Objects.requireNonNull(candidates, "candidates must not be null");
		Objects.requireNonNull(nearestFirst, "nearestFirst must not be null");
		Objects.requireNonNull(knownVisible, "knownVisible must not be null");
		Objects.requireNonNull(visible, "visible must not be null");
		if (maximumEntries <= 0 || maximumChecks < 0) throw new IllegalArgumentException("selection limits must be positive");
		ArrayList<T> ordered = new ArrayList<>(candidates);
		ordered.sort(nearestFirst);
		ArrayList<T> selected = new ArrayList<>(Math.min(maximumEntries, ordered.size()));
		int checks = 0, untested = 0;
		for (T candidate : ordered) {
			if (!knownVisible.test(candidate)) {
				if (checks >= maximumChecks) {
					untested++;
					continue;
				}
				checks++;
				if (!visible.test(candidate)) continue;
			}
			selected.add(candidate);
			if (selected.size() == maximumEntries) break;
		}
		return new VisibleSelection<>(List.copyOf(selected), untested > 0, untested, checks);
	}

	private static RawSpatialObservation rawSpatialObservation(ServerLevel level, ServerPlayer agent, BlockPos center) {
		ArrayList<BlockObservationOrdering.Candidate> candidates = new ArrayList<>();
		ArrayList<RawSpatialObservation.ContainerCandidate> containers = new ArrayList<>();
		BlockPos.MutableBlockPos position = new BlockPos.MutableBlockPos();
		boolean pending = false;
		for (int y = -BLOCK_VERTICAL_RADIUS; y <= BLOCK_VERTICAL_RADIUS; y++) {
			for (int x = -BLOCK_RADIUS; x <= BLOCK_RADIUS; x++) {
				for (int z = -BLOCK_RADIUS; z <= BLOCK_RADIUS; z++) {
					position.set(center.getX() + x, center.getY() + y, center.getZ() + z);
					if (!ReadyChunks.ready(level, position)) {
						pending |= ReadyChunks.pending(level, position);
						continue;
					}
					BlockState state = level.getBlockState(position);
					if (state.isAir()) continue;
					String blockId = blockId(state.getBlock());
					candidates.add(new BlockObservationOrdering.Candidate(
							x, y, z, blockId
					));
					List<String> capabilities = transactionCapabilities(blockId);
					if (!capabilities.isEmpty()) {
						containers.add(new RawSpatialObservation.ContainerCandidate(
								position.getX(), position.getY(), position.getZ(), blockId, capabilities,
								agent.distanceToSqr(position.getX() + 0.5D, position.getY() + 0.5D,
										position.getZ() + 0.5D)));
					}
				}
			}
		}
		// The loop visits each cell once, so the candidates sit at distinct cells of the scan box.
		List<BlockObservationOrdering.Candidate> blocks = BlockObservationOrdering.orderedByRank(
				candidates, BLOCK_SCAN_RANKS, BLOCK_RADIUS, BLOCK_VERTICAL_RADIUS);
		containers.sort(Comparator.comparingDouble(RawSpatialObservation.ContainerCandidate::distanceSquared)
				.thenComparingInt(RawSpatialObservation.ContainerCandidate::y)
				.thenComparingInt(RawSpatialObservation.ContainerCandidate::x)
				.thenComparingInt(RawSpatialObservation.ContainerCandidate::z));
		return new RawSpatialObservation(blocks, List.copyOf(containers), pending);
	}

	private static JsonArray blocks(
			ServerLevel level,
			ServerPlayer agent,
			List<BlockObservationOrdering.Candidate> candidates,
			ObservationVisibility.Frame visibility,
			LongArrayList lavaRows
	) {
		BlockPos center = agent.blockPosition();
		JsonArray values = new JsonArray();
		ItemStack basis = placementBasis(agent);
		SeenTerrain.Reader<BlockState> terrain = SeenTerrain.of(agent);
		Map<BlockObservationOrdering.Candidate, BlockObservationOrdering.Candidate> currentCandidates = new HashMap<>();
		for (BlockObservationOrdering.Candidate candidate : BlockObservationOrdering.selectOrderedWithVisibilityBudget(
				candidates,
				MAX_BLOCKS,
				MAX_BLOCKS_PER_TYPE,
				MAX_BLOCK_VISIBILITY_CHECKS,
				MAX_BLOCK_VISIBILITY_CHECKS_PER_TYPE,
				selectable -> {
					BlockPos target = center.offset(selectable.x(), selectable.y(), selectable.z());
					if (!ReadyChunks.ready(level, target)) return false;
					BlockObservationOrdering.Candidate current = refreshCurrentBlockCandidate(
							selectable, center, level::getBlockState);
					if (current == null) return false;
					currentCandidates.put(selectable, current);
					return visibility.isBlockWithinView(target);
				},
				selectable -> visibility.hasLineOfSight(
						center.offset(selectable.x(), selectable.y(), selectable.z()))
		)) {
			BlockObservationOrdering.Candidate current = currentCandidates.get(candidate);
			if (current == null) continue;
			BlockPos position = center.offset(candidate.x(), candidate.y(), candidate.z());
			BlockState state = level.getBlockState(position);
			JsonObject json = new JsonObject();
			json.addProperty("x", position.getX());
			json.addProperty("y", position.getY());
			json.addProperty("z", position.getZ());
			json.addProperty("blockId", current.blockId());
			if (HazardFacts.LAVA_ID.equals(current.blockId())) {
				lavaRows.add(position.asLong());
				// CastLava, the rule find and build share: a pocket too small for a portal cast is no lava to fetch.
				if (state.getFluidState().isSource() && !CastLava.usable(agent, position)) json.addProperty("small", true);
			}
			var geometry = ObservationDetails.geometry(agent, terrain, position, state);
			var outline = ObservationDetails.block(json, agent, position, state, geometry);
			json.add("tags", tags(state.typeHolder()));
			JsonArray placeableFaces = new JsonArray();
			placeableFaces(agent, position, outline, terrain, basis)
					.forEach(face -> placeableFaces.add(face.getSerializedName()));
			json.add("placeableFaces", placeableFaces);
			values.add(json);
		}
		return values;
	}

	/** The item placeable faces are judged for: the held block item, or cobblestone standing in for a full block. */
	static ItemStack placementBasis(ServerPlayer agent) {
		ItemStack held = agent.getMainHandItem();
		return held.getItem() instanceof net.minecraft.world.item.BlockItem ? held : new ItemStack(net.minecraft.world.item.Items.COBBLESTONE);
	}

	/**
	 * Faces of the block the agent can click now to place {@code item} into the seen replaceable cell beside it, by the
	 * placement rule ({@link dev.agaminggod.mineagen.server.runtime.ServerActionExecutor#placesAgainst}). An outline that
	 * depends on unseen blocks is not offered.
	 */
	static List<net.minecraft.core.Direction> placeableFaces(ServerPlayer agent, BlockPos position, BlockState state,
			SeenTerrain.Reader<BlockState> terrain, dev.agaminggod.mineagen.server.runtime.controller.AcquiredGeometry geometry, ItemStack item) {
		if (!agent.isWithinBlockInteractionRange(position, 0.0D)) return List.of();
		return placeableFaces(agent, position, geometry.outlineShape(state, position), terrain, item);
	}

	private static List<net.minecraft.core.Direction> placeableFaces(ServerPlayer agent, BlockPos position,
			net.minecraft.world.phys.shapes.VoxelShape outline, SeenTerrain.Reader<BlockState> terrain, ItemStack item) {
		if (!agent.isWithinBlockInteractionRange(position, 0.0D)) return List.of();
		if (outline == null || outline.isEmpty()) return List.of();
		return BlockPlacementAttemptPolicy.supportedFaces(face -> {
			BlockPos destination = position.relative(face);
			if (!terrain.seesNow(destination.getX(), destination.getY(), destination.getZ())) return false;
			BlockState acquired = terrain.known(destination.getX(), destination.getY(), destination.getZ());
			return acquired != null && acquired.canBeReplaced()
					&& dev.agaminggod.mineagen.server.runtime.ServerActionExecutor.placesAgainst(agent, destination, face, item);
		});
	}

	private static JsonArray landmarks(
			ServerLevel level,
			ServerPlayer agent,
			ObservationVisibility.Frame visibility,
			List<VisibleSurfaceCandidate> candidates
	) {
		return landmarks(level, agent, visibility, candidates, MAX_LANDMARKS);
	}

	private static JsonArray landmarks(
			ServerLevel level,
			ServerPlayer agent,
			ObservationVisibility.Frame visibility,
			List<VisibleSurfaceCandidate> candidates,
			int maximumEntries
	) {
		JsonArray values = new JsonArray();
		int visibilityChecks = 0;
		BlockPos center = agent.blockPosition();
		for (VisibleSurfaceCandidate candidate : candidates) {
			if (values.size() == maximumEntries || visibilityChecks >= MAX_LANDMARK_VISIBILITY_CHECKS) break;
			BlockPos position = center.offset(candidate.x(), candidate.y(), candidate.z());
			if (!visibility.isBlockWithinView(position)) continue;
			visibilityChecks++;
			if (!visibility.hasLineOfSight(position)) continue;
			Vec3 delta = Vec3.atCenterOf(position).subtract(agent.getEyePosition());
			double horizontal = Math.sqrt(delta.x * delta.x + delta.z * delta.z);
			double targetYaw = Math.toDegrees(Math.atan2(-delta.x, delta.z));
			double bearing = net.minecraft.util.Mth.wrapDegrees((float) (targetYaw - agent.getYRot()));
			double elevation = Math.toDegrees(Math.atan2(delta.y, horizontal));
			JsonObject json = new JsonObject();
			json.addProperty("x", position.getX());
			json.addProperty("y", position.getY());
			json.addProperty("z", position.getZ());
			json.addProperty("blockId", candidate.blockId());
			json.addProperty("distance", finite(Math.sqrt(candidate.distanceSquared())));
			json.addProperty("bearing", finite(bearing));
			json.addProperty("elevation", finite(elevation));
			json.add("tags", tags(agent.level().getBlockState(position).typeHolder()));
			values.add(json);
		}
		return values;
	}

	/** The first visible surface along a sparse camera fan: cost scales with rays, not the cube of the sight distance. */
	private static List<VisibleSurfaceCandidate> visibleSurfaceCandidates(
			ServerLevel level,
			ServerPlayer agent,
			BlockPos center
	) {
		return sightRays(level, agent, center).surfaces();
	}

	/** Sight-ray surfaces (landmarks) plus each hit block and the open cell in front, cached per quantized view. */
	/** {@code pending}: a line stopped at ground still being made, so this sample is only good for one look. */
	record SightSample(List<VisibleSurfaceCandidate> surfaces, List<BlockPos> hits, List<BlockPos> openings, boolean pending) {
		SightSample(List<VisibleSurfaceCandidate> surfaces) {
			this(surfaces, List.of(), List.of(), false);
		}
	}

	/** An agent's last sighted rows and when (and in which dimension) they were computed. */
	record SightedMemo(String dimension, long gameTime, SightedFeatures.Sample sample, StillPose pose, boolean settled) {
		SightedMemo(String dimension, long gameTime, SightedFeatures.Sample sample) {
			this(dimension, gameTime, sample, null, false);
		}
	}

	record StillPose(RawSpatialObservation.Key spatial, LandmarkSampleKey sight, double eyeX, double eyeY, double eyeZ,
			float yaw, float pitch) {
	}

	static double quantize(double value, double quantum) {
		return Math.round(value / quantum) * quantum;
	}

	static boolean sightedDue(SightedMemo memo, String dimension, long gameTime) {
		return memo == null || !memo.dimension().equals(dimension) || gameTime - memo.gameTime() >= SIGHTED_RECOMPUTE_TICKS
				|| gameTime < memo.gameTime();
	}

	/** As above, but a still agent whose last scan completed keeps its rows up to {@link #SIGHTED_STILL_TICKS}. */
	static boolean sightedDue(SightedMemo memo, String dimension, long gameTime, StillPose pose) {
		if (!sightedDue(memo, dimension, gameTime)) return false;
		return memo == null || !memo.dimension().equals(dimension) || gameTime < memo.gameTime()
				|| gameTime - memo.gameTime() >= SIGHTED_STILL_TICKS || !memo.settled() || !memo.pose().equals(pose);
	}

	private SightedFeatures.Sample sightedSample(
			AgentId agentId,
			ServerLevel level,
			ServerPlayer agent,
			BlockPos center,
			ObservationVisibility.Frame visibility,
			RawSpatialObservation raw,
			SightSample rays,
			StillPose pose
	) {
		String dimension = level.dimension().identifier().toString();
		long gameTime = level.getGameTime();
		SightedMemo memo;
		synchronized (sightedSamples) {
			memo = sightedSamples.get(agentId);
			if (!sightedDue(memo, dimension, gameTime, pose)) return memo.sample();
		}
		// Over the level's passes for this tick the previous rows stand (still due, so recomputed next tick).
		if (!levelIndex(level).tryPass(gameTime, false)) {
			return memo != null && memo.dimension().equals(dimension) ? memo.sample() : SightedFeatures.Sample.EMPTY;
		}
		long started = PerceptionTiming.start();
		Sighted computed = sightedNow(agentId, level, agent, center, visibility, raw, rays, FarSight.Request.passive());
		PerceptionTiming.record("sighted", started);
		synchronized (sightedSamples) {
			sightedSamples.put(agentId, new SightedMemo(dimension, gameTime, computed.sample(), pose, computed.far().complete() && !rays.pending() && !raw.pending()));
		}
		return computed.sample();
	}

	private Sighted sightedNow(
			AgentId agentId,
			ServerLevel level,
			ServerPlayer agent,
			BlockPos center,
			ObservationVisibility.Frame visibility,
			RawSpatialObservation raw,
			SightSample rays,
			FarSight.Request request
	) {
		List<BlockPos> seenLocalOre = new ArrayList<>();
		int visibilityChecks = 0;
		for (BlockObservationOrdering.Candidate candidate : raw.blocks()) {
			if (SightedFeatures.oreFamily(candidate.blockId()) == null) continue;
			if (visibilityChecks++ == SightedFeatures.MAX_VEIN_SEEDS * 2) break;
			BlockPos position = center.offset(candidate.x(), candidate.y(), candidate.z());
			if (ReadyChunks.ready(level, position) && visibility.canSeeBlock(position)) seenLocalOre.add(position);
		}
		FarSight.Result far = farSight(agentId, level, agent, request);
		seenLocalOre.addAll(far.seenOre());
		return new Sighted(SightedFeatures.sample(level, agent.getEyePosition(), rays.hits(), rays.openings(),
				seenLocalOre, visibility::canSeeBlock, far.rows()), far);
	}

	private record Sighted(SightedFeatures.Sample sample, FarSight.Result far) {
	}

	private SightedFeatures.Announcements announcements(AgentId agentId) {
		synchronized (seenStructures) {
			return seenStructures.computeIfAbsent(agentId, ignored -> new SightedFeatures.Announcements());
		}
	}

	private FarSight.LevelIndex levelIndex(ServerLevel level) {
		synchronized (farSightIndexes) {
			return farSightIndexes.computeIfAbsent(level, ignored -> new FarSight.LevelIndex());
		}
	}

	private FarSight.Result farSight(AgentId agentId, ServerLevel level, ServerPlayer agent, FarSight.Request request) {
		FarSight.LevelIndex index = levelIndex(level);
		boolean survey = request.clips() != FarSight.PASSIVE_CLIPS;
		// A survey past this tick's survey budget answers from cached candidates and sight lines only.
		if (survey && !index.tryPass(level.getGameTime(), true)) request = request.cachedOnly();
		FarSight.SightCache cache;
		synchronized (sightCaches) {
			cache = agentId == null ? new FarSight.SightCache()
					: sightCaches.computeIfAbsent(agentId, ignored -> new FarSight.SightCache());
		}
		long started = PerceptionTiming.start();
		FarSight.Result result;
		synchronized (cache) {
			result = FarSight.look(level, agent, index, cache,
					worldMutationRevision(level, agent.blockPosition(), LANDMARK_SIGHT_DISTANCE + 1), request);
		}
		PerceptionTiming.recordTick(survey ? "survey" : "far_sight", level.getGameTime(), started);
		return result;
	}

	private static SightSample sightRays(
			ServerLevel level,
			ServerPlayer agent,
			BlockPos center
	) {
		// Primitive-keyed maps: boxed Long chunk keys pile into a few HashMap bins.
		Long2ObjectOpenHashMap<VisibleSurfaceCandidate> candidates = new Long2ObjectOpenHashMap<>();
		java.util.LinkedHashSet<BlockPos> hits = new java.util.LinkedHashSet<>();
		java.util.LinkedHashSet<BlockPos> openings = new java.util.LinkedHashSet<>();
		Long2ObjectOpenHashMap<Boolean> loadedChunks = new Long2ObjectOpenHashMap<>();
		Long2ObjectOpenHashMap<LevelChunk> sightChunks = new Long2ObjectOpenHashMap<>();
		Long2ObjectOpenHashMap<Boolean> nonAirSightSections = new Long2ObjectOpenHashMap<>();
		SightSectionMemo lastSection = new SightSectionMemo();
		Vec3 eye = agent.getEyePosition();
		for (int pitchOffset : SIGHT_PITCH_OFFSETS) {
			float pitch = net.minecraft.util.Mth.clamp(agent.getXRot() + pitchOffset, -90.0F, 90.0F);
			for (int yawOffset : SIGHT_YAW_OFFSETS) {
				float yaw = agent.getYRot() + yawOffset;
				Vec3 direction = Vec3.directionFromRotation(pitch, yaw);
				Vec3 endpoint = loadedSightEndpoint(eye, direction,
						position -> hasLoadedChunk(level, position, loadedChunks));
				if (endpoint == null) continue;
				ClipContext clip = new ClipContext(
					eye,
					endpoint,
					ClipContext.Block.VISUAL,
					ClipContext.Fluid.ANY,
					agent
				);
				if (!rayContainsNonAir(eye, endpoint, clip,
						position -> hasNonAirSightState(level, position, loadedChunks, sightChunks, nonAirSightSections, lastSection))) continue;
				BlockHitResult hit = level.clip(clip);
				if (hit.getType() != HitResult.Type.BLOCK) continue;
				BlockPos position = hit.getBlockPos();
				if (!hasLoadedChunk(level, position, loadedChunks)) continue;
				hits.add(position.immutable());
				openings.add(position.relative(hit.getDirection()).immutable());
				double distanceSquared = agent.distanceToSqr(
						position.getX() + 0.5D,
						position.getY() + 0.5D,
						position.getZ() + 0.5D
				);
				// Suppress nearby duplicates only where the local scan reaches; keep farther and corner samples.
				if (distanceSquared <= (double) BLOCK_RADIUS * BLOCK_RADIUS
						&& withinLocalBlockScan(center, position)) continue;
				String blockId = BuiltInRegistries.BLOCK.getKey(level.getBlockState(position).getBlock()).toString();
				if (!candidates.containsKey(position.asLong())) candidates.put(position.asLong(), new VisibleSurfaceCandidate(
						position.getX() - center.getX(),
						position.getY() - center.getY(),
						position.getZ() - center.getZ(),
						blockId,
						distanceSquared
				));
			}
		}
		ArrayList<VisibleSurfaceCandidate> ordered = new ArrayList<>(candidates.values());
		ordered.sort(Comparator
				.comparingDouble(VisibleSurfaceCandidate::distanceSquared)
				.thenComparingInt(VisibleSurfaceCandidate::y)
				.thenComparingInt(VisibleSurfaceCandidate::x)
				.thenComparingInt(VisibleSurfaceCandidate::z));
		boolean pending = false;
		for (Long2ObjectOpenHashMap.Entry<Boolean> chunk : loadedChunks.long2ObjectEntrySet()) {
			// The key holds chunk x above chunk z, as hasLoadedChunk packs it.
			int chunkX = (int) (chunk.getLongKey() >> 32), chunkZ = (int) chunk.getLongKey();
			if (!chunk.getValue() && ReadyChunks.pending(level, new BlockPos(chunkX << 4, center.getY(), chunkZ << 4))) pending = true;
		}
		return new SightSample(List.copyOf(ordered), List.copyOf(hits), List.copyOf(openings), pending);
	}

	static boolean rayContainsNonAir(
			Vec3 start,
			Vec3 end,
			ClipContext clip,
			Predicate<BlockPos> nonAirAt
	) {
		return BlockGetter.traverseBlocks(start, end, clip,
				(context, position) -> nonAirAt.test(position) ? Boolean.TRUE : null,
				context -> false);
	}

	/** The section the previous sight cell resolved to; its maps are write-once within one sightRays call, so a repeat lookup is the same. */
	private static final class SightSectionMemo {
		private boolean valid;
		private int chunkX;
		private int sectionY;
		private int chunkZ;
		private LevelChunk chunk;
		private int sectionIndex;
		private boolean nonAir;
	}

	private static boolean hasNonAirSightState(
			ServerLevel level,
			BlockPos position,
			Long2ObjectOpenHashMap<Boolean> loadedChunks,
			Long2ObjectOpenHashMap<LevelChunk> sightChunks,
			Long2ObjectOpenHashMap<Boolean> nonAirSightSections,
			SightSectionMemo last
	) {
		if (level.getChunkSource() == null) return !level.getBlockState(position).isAir();
		int chunkX = position.getX() >> 4;
		int chunkZ = position.getZ() >> 4;
		int sectionY = position.getY() >> 4;
		if (!last.valid || last.chunkX != chunkX || last.sectionY != sectionY || last.chunkZ != chunkZ) {
			if (!hasLoadedChunk(level, position, loadedChunks)) return true;
			long chunkKey = ChunkPos.pack(chunkX, chunkZ);
			LevelChunk chunk = sightChunks.get(chunkKey);
			if (chunk == null) {
				// A chunk not yet present is asked again on the next cell.
				chunk = level.getChunkSource().getChunkNow(chunkX, chunkZ);
				if (chunk == null) return true;
				sightChunks.put(chunkKey, chunk);
			}
			int sectionIndex = level.getSectionIndexFromSectionY(sectionY);
			LevelChunkSection[] sections = chunk.getSections();
			boolean nonAir = false;
			if (sectionIndex >= 0 && sectionIndex < sections.length) {
				long sectionKey = BlockPos.asLong(chunkX, sectionY, chunkZ);
				Boolean cachedNonAir = nonAirSightSections.get(sectionKey);
				if (cachedNonAir == null) {
					cachedNonAir = !sections[sectionIndex].hasOnlyAir();
					nonAirSightSections.put(sectionKey, cachedNonAir);
				}
				nonAir = cachedNonAir;
			}
			last.valid = true;
			last.chunkX = chunkX;
			last.sectionY = sectionY;
			last.chunkZ = chunkZ;
			last.chunk = chunk;
			last.sectionIndex = sectionIndex;
			last.nonAir = nonAir;
		}
		if (!last.nonAir) return false;
		return !last.chunk.getSections()[last.sectionIndex].getBlockState(
				position.getX() & 15, position.getY() & 15, position.getZ() & 15).isAir();
	}

	static boolean withinLocalBlockScan(BlockPos center, BlockPos position) {
		return Math.abs((long) position.getX() - center.getX()) <= BLOCK_RADIUS
				&& Math.abs((long) position.getY() - center.getY()) <= BLOCK_VERTICAL_RADIUS
				&& Math.abs((long) position.getZ() - center.getZ()) <= BLOCK_RADIUS;
	}

	/** Keep clipping inside the contiguous loaded view instead of making long rays load chunks. */
	static Vec3 loadedSightEndpoint(
			Vec3 origin,
			Vec3 direction,
			Predicate<BlockPos> loaded
	) {
		return loadedSightEndpoint(origin, direction, LANDMARK_SIGHT_DISTANCE, loaded);
	}

	static Vec3 loadedSightEndpoint(Vec3 origin, Vec3 direction, double maximumDistance, Predicate<BlockPos> loaded) {
		BlockPos start = BlockPos.containing(origin);
		if (!loaded.test(start)) return null;
		int chunkX = start.getX() >> 4;
		int chunkZ = start.getZ() >> 4;
		// Vanilla clipping extends its start backwards by 1e-7 of the ray length; check that segment too.
		BlockPos clipStart = BlockPos.containing(origin.subtract(direction.scale(maximumDistance * 1.0E-7D)));
		BlockPos clipAhead = BlockPos.containing(origin.add(direction.scale(maximumDistance * 1.0E-7D)));
		for (int x = Math.min(clipAhead.getX() >> 4, clipStart.getX() >> 4); x <= Math.max(clipAhead.getX() >> 4, clipStart.getX() >> 4); x++) {
			for (int z = Math.min(clipAhead.getZ() >> 4, clipStart.getZ() >> 4); z <= Math.max(clipAhead.getZ() >> 4, clipStart.getZ() >> 4); z++) {
				if ((x != chunkX || z != chunkZ) && !loaded.test(new BlockPos(x << 4, start.getY(), z << 4))) return null;
			}
		}
		int stepX = (int) Math.signum(direction.x);
		int stepZ = (int) Math.signum(direction.z);
		double deltaX = stepX == 0 ? Double.POSITIVE_INFINITY : 16.0D / Math.abs(direction.x);
		double deltaZ = stepZ == 0 ? Double.POSITIVE_INFINITY : 16.0D / Math.abs(direction.z);
		double nextX = stepX == 0 ? Double.POSITIVE_INFINITY
				: ((chunkX + (stepX > 0 ? 1 : 0)) * 16.0D - origin.x) / direction.x;
		double nextZ = stepZ == 0 ? Double.POSITIVE_INFINITY
				: ((chunkZ + (stepZ > 0 ? 1 : 0)) * 16.0D - origin.z) / direction.z;
		while (true) {
			double boundary = Math.min(nextX, nextZ);
			// The far endpoint is expanded by vanilla clipping as well.
			if (boundary > maximumDistance * (1.0D + 1.0E-7D)) {
				return origin.add(direction.scale(maximumDistance));
			}
			// Rounded endpoints can reverse nearly tied crossings, especially near the world border.
			if (Math.abs(nextX - nextZ) <= 1.0E-4D && (!loaded.test(new BlockPos((chunkX + stepX) << 4, start.getY(), chunkZ << 4))
					|| !loaded.test(new BlockPos(chunkX << 4, start.getY(), (chunkZ + stepZ) << 4)))) {
				return boundary <= 0.0D ? null : origin.add(direction.scale(Math.max(0.0D, boundary - 1.0E-4D)));
			}
			if (nextX <= boundary) {
				chunkX += stepX;
				nextX += deltaX;
			}
			if (nextZ <= boundary) {
				chunkZ += stepZ;
				nextZ += deltaZ;
			}
			if (!loaded.test(new BlockPos(chunkX << 4, start.getY(), chunkZ << 4))) {
				return boundary <= 0.0D ? null : origin.add(direction.scale(Math.max(0.0D, boundary - 1.0E-4D)));
			}
		}
	}

	private static boolean hasLoadedChunk(ServerLevel level, BlockPos position, Long2ObjectOpenHashMap<Boolean> loadedChunks) {
		long chunkKey = (((long) (position.getX() >> 4)) << 32)
				^ ((long) (position.getZ() >> 4) & 0xffffffffL);
		Boolean loaded = loadedChunks.get(chunkKey);
		if (loaded == null) {
			loaded = ReadyChunks.ready(level, position);
			loadedChunks.put(chunkKey, loaded);
		}
		return loaded;
	}

	private static long worldMutationRevision(ServerLevel level, BlockPos center, int radius) {
		if (level instanceof WorldMutationRevisionAccess revision) {
			return revision.mineagen$worldMutationRevision(center, radius);
		}
		// Verification doubles may not load the Fabric mixin; changing game time disables cross-tick reuse instead of risking stale facts.
		return level.getGameTime();
	}

	static BlockObservationOrdering.Candidate refreshCurrentBlockCandidate(
			BlockObservationOrdering.Candidate candidate,
			BlockPos center,
			Function<BlockPos, BlockState> stateAt
	) {
		BlockPos position = center.offset(candidate.x(), candidate.y(), candidate.z());
		BlockState state = Objects.requireNonNull(stateAt.apply(position), "stateAt must not return null");
		if (state.isAir()) return null;
		String blockId = blockId(state.getBlock());
		return new BlockObservationOrdering.Candidate(candidate.x(), candidate.y(), candidate.z(), blockId);
	}

	private static final java.util.concurrent.ConcurrentHashMap<net.minecraft.world.level.block.Block, String> BLOCK_IDS =
			new java.util.concurrent.ConcurrentHashMap<>();

	/** The block's registry id as one shared String per block, so per-type counters match keys by identity. */
	static String blockId(net.minecraft.world.level.block.Block block) {
		String id = BLOCK_IDS.get(block);
		if (id != null) return id;
		id = BuiltInRegistries.BLOCK.getKey(block).toString();
		String prior = BLOCK_IDS.putIfAbsent(block, id);
		return prior != null ? prior : id;
	}

	static JsonArray nearbyTransactionTargets(
			List<RawSpatialObservation.ContainerCandidate> candidates,
			Function<BlockPos, BlockState> stateAt,
			Predicate<BlockPos> visible,
			Vec3 observerPosition,
			Predicate<BlockPos> withinInteractionRange
	) {
		return nearbyTransactionTargets(candidates, stateAt, visible, observerPosition, withinInteractionRange, MAX_NEARBY_TRANSACTION_TARGETS);
	}

	private static JsonArray nearbyTransactionTargets(
			List<RawSpatialObservation.ContainerCandidate> candidates,
			Function<BlockPos, BlockState> stateAt,
			Predicate<BlockPos> visible,
			Vec3 observerPosition,
			Predicate<BlockPos> withinInteractionRange,
			int maximumEntries
	) {
		JsonArray values = new JsonArray();
		for (RawSpatialObservation.ContainerCandidate candidate : candidates) {
			if (values.size() == maximumEntries) break;
			BlockPos position = new BlockPos(candidate.x(), candidate.y(), candidate.z());
			if (!visible.test(position)) continue;
			BlockState state = Objects.requireNonNull(stateAt.apply(position), "stateAt must not return null");
			String blockId = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
			List<String> currentCapabilities = transactionCapabilities(blockId);
			if (currentCapabilities.isEmpty()) continue;
			double distanceSquared = observerPosition.distanceToSqr(
					candidate.x() + 0.5D, candidate.y() + 0.5D, candidate.z() + 0.5D);
			JsonObject json = new JsonObject();
			json.addProperty("x", candidate.x());
			json.addProperty("y", candidate.y());
			json.addProperty("z", candidate.z());
			json.addProperty("blockId", blockId);
			json.addProperty("distance", finite(Math.sqrt(distanceSquared)));
			json.addProperty("withinInteractionRange", withinInteractionRange.test(position));
			JsonArray capabilities = new JsonArray();
			currentCapabilities.forEach(capabilities::add);
			json.add("capabilities", capabilities);
			values.add(json);
		}
		return values;
	}

	public static List<String> transactionCapabilities(String blockId) {
		if (blockId != null && blockId.startsWith("minecraft:") && blockId.endsWith("shulker_box")) {
			return List.of("menu_click", "menu_close");
		}
		return switch (Objects.requireNonNull(blockId, "blockId must not be null")) {
			case "minecraft:chest", "minecraft:trapped_chest" -> List.of("transfer_container");
			case "minecraft:crafting_table" -> List.of("craft_table");
			case "minecraft:furnace", "minecraft:smoker", "minecraft:blast_furnace" ->
					List.of("furnace_transaction");
			case "minecraft:brewing_stand" -> List.of("menu_transfer", "brewing");
			case "minecraft:anvil", "minecraft:chipped_anvil", "minecraft:damaged_anvil" -> List.of("menu_transfer", "anvil");
			case "minecraft:smithing_table" -> List.of("menu_transfer", "smithing");
			case "minecraft:loom" -> List.of("menu_transfer", "loom");
			case "minecraft:stonecutter" -> List.of("menu_transfer", "stonecutter");
			case "minecraft:enchanting_table" -> List.of("menu_transfer", "enchanting");
			case "minecraft:barrel", "minecraft:ender_chest", "minecraft:hopper", "minecraft:dispenser",
					"minecraft:dropper", "minecraft:crafter", "minecraft:beacon", "minecraft:lectern",
					"minecraft:grindstone", "minecraft:cartography_table" -> List.of("menu_click", "menu_close");
			default -> List.of();
		};
	}

	private static JsonObject vector(Vec3 vector) {
		JsonObject json = new JsonObject();
		json.addProperty("x", finite(vector.x));
		json.addProperty("y", finite(vector.y));
		json.addProperty("z", finite(vector.z));
		return json;
	}

	private static double finite(double value) {
		return Double.isFinite(value) ? value : 0.0D;
	}

	static String boundedEntityName(String value) {
		Objects.requireNonNull(value, "value must not be null");
		int codePointCount = value.codePointCount(0, value.length());
		if (codePointCount <= MAX_ENTITY_NAME_CODE_POINTS) return value;
		return value.substring(0, value.offsetByCodePoints(0, MAX_ENTITY_NAME_CODE_POINTS));
	}

	/**
	 * The geometry of the known drop the body is moving toward outside a planned path, or null. Runs every tick but skips
	 * the scan unless the body moves on the ground.
	 */
	private String dropAheadKey(AgentId agentId, ServerPlayer agent, boolean dropAheadFacts) {
		// A coordinator that never announced dropAheadFacts never receives the fact, so there is nothing to sample.
		if (!dropAheadFacts) return null;
		ServerActionRequest request = actionExecutor.activeRequest(agentId);
		if (request != null && (request.type() == dev.agaminggod.mineagen.protocol.ActionType.MOVE_TO
				|| request.type() == dev.agaminggod.mineagen.protocol.ActionType.NAVIGATE_TO
				|| request.type() == dev.agaminggod.mineagen.protocol.ActionType.TRAVEL_TO)) return null;
		long started = PerceptionTiming.start();
		String key = DropAhead.geometryKey(DropAhead.approachFacts(agent));
		PerceptionTiming.recordTick("drop_ahead_raw", agent.level().getGameTime(), started);
		return key;
	}

	private static RawPlayerState rawPlayerState(ServerPlayer agent, Set<String> threatSignals, String dropAhead) {
		LivingEntity attacker = agent.getLastHurtByMob();
		return new RawPlayerState(
				finite(agent.getHealth()),
				agent.getFoodData().getFoodLevel(),
				finite(agent.getFoodData().getSaturationLevel()),
				agent.isOnFire(),
				agent.isInWater(),
				Math.max(0, agent.getAirSupply()),
				agent.isInWall(),
				agent.onGround(),
				finite(agent.fallDistance),
				attacker != null && attacker.isAlive() ? attacker.getUUID() : null,
				PlayerObservationEvents.attentionSequence(agent),
				threatSignals, FallDanger.damage(agent), dropAhead
			);
	}

	private boolean updateInventory(AgentId agentId, ServerPlayer agent) {
		InventorySnapshot previous = lastInventories.get(agentId);
		if (previous == null || !previous.hasSameShape(agent)) {
			lastInventories.put(agentId, InventorySnapshot.capture(agent));
			return previous != null;
		}
		return previous.matchesAndUpdate(agent);
	}

	record RawPlayerState(
		double health,
		int foodLevel,
		double saturation,
		boolean onFire,
		boolean inWater,
		int air,
		boolean suffocating,
		boolean onGround,
		double fallDistance,
		java.util.UUID lastAttacker,
		long perceptionSequence,
		Set<String> threatSignals,
		int fallDamage,
		String dropAhead
	) {
		RawPlayerState(double health, int foodLevel, double saturation, boolean onFire, boolean inWater, int air,
				boolean suffocating, boolean onGround, double fallDistance, java.util.UUID lastAttacker, long perceptionSequence,
				Set<String> threatSignals) {
			this(health, foodLevel, saturation, onFire, inWater, air, suffocating, onGround, fallDistance, lastAttacker,
					perceptionSequence, threatSignals, FallDanger.damage(fallDistance, 3, 1), null);
		}
		RawPlayerState(double health, int foodLevel, double saturation, boolean onFire, boolean inWater, int air,
				boolean suffocating, boolean onGround, double fallDistance, java.util.UUID lastAttacker, long perceptionSequence) {
			this(health, foodLevel, saturation, onFire, inWater, air, suffocating, onGround, fallDistance, lastAttacker,
					perceptionSequence, Set.of());
		}

		/** Whether this sample is an edge {@link AttentionSignalPolicy} raises as a fact; routine churn rides the idle heartbeat. */
		boolean requiresForcedAttention(RawPlayerState previous, boolean inventoryChanged) {
			// Critical air goes out once per air second, not every tick; the urgent drowning edges come from the band crossings.
			return inventoryChanged || (!AttentionSignalPolicy.safeAir(air) || !AttentionSignalPolicy.safeAir(previous.air)) && air / 20 != previous.air / 20
					// Crossing the half-air warning must reach the model while there is still time to surface.
					|| AttentionSignalPolicy.airBand(air) != AttentionSignalPolicy.airBand(previous.air)
					|| health < previous.health
					|| AttentionSignalPolicy.foodBecameCritical(previous.foodLevel, foodLevel)
					|| (onFire && !previous.onFire) || (suffocating && !previous.suffocating)
					|| (previous.fallDamage <= 0 && fallDamage > 0)
					|| !Objects.equals(lastAttacker, previous.lastAttacker)
					// Chat, titles, boss bars and lava sounds; other sounds are not part of this sequence.
					|| perceptionSequence != previous.perceptionSequence
					// A newly latched threat signal must reach the model now; a signal expiring is only a quiet refresh.
					|| !previous.threatSignals.containsAll(threatSignals);
		}

		boolean airSampleChanged(RawPlayerState previous) {
			return inWater && air / 20 != previous.air / 20;
		}

		/** The drop ahead appeared, cleared or changed distance, depth or landing: sampled now, never forced as attention. */
		boolean dropAheadChanged(RawPlayerState previous) {
			return !Objects.equals(dropAhead, previous.dropAhead);
		}
	}

	record LandmarkSampleKey(
			AgentId agentId,
			String dimension,
			int centerX,
			int centerY,
			int centerZ,
			double eyeX,
			double eyeY,
			double eyeZ,
			float yaw,
			float pitch,
			double feetY,
			boolean descending,
			net.minecraft.world.item.Item heldItem,
			long mutationRevision
	) {
		LandmarkSampleKey {
			Objects.requireNonNull(agentId, "agentId must not be null");
			Objects.requireNonNull(heldItem, "heldItem must not be null");
			if (Objects.requireNonNull(dimension, "dimension must not be null").isBlank()) {
				throw new IllegalArgumentException("dimension must not be blank");
			}
			if (!Double.isFinite(eyeX) || !Double.isFinite(eyeY) || !Double.isFinite(eyeZ)
					|| !Double.isFinite(feetY) || !Float.isFinite(yaw) || !Float.isFinite(pitch) || mutationRevision < 0L) {
				throw new IllegalArgumentException("landmark sample key contains invalid geometry");
			}
		}
	}

	/** Retains immutable component maps so item variants and every menu slot invalidate observations. */
	static final class InventorySnapshot {
		private final DataComponentMap[] inventoryComponents;
		private final DataComponentMap[] equipmentComponents;
		private final DataComponentMap[] menuComponents;
		private DataComponentMap carriedComponents;
		private final int[] inventoryItemIds;
		private final int[] inventoryCounts;
		private final int[] inventoryDamages;
		private final int[] equipmentItemIds;
		private final int[] equipmentCounts;
		private final int[] equipmentDamages;
		private final boolean hasMenu;
		private final int menuSize;
		private final int[] menuItemIds;
		private final int[] menuCounts;
		private final int[] menuDamages;
		private int selectedSlot;
		private int carriedItemId;
		private int carriedCount;
		private int carriedDamage;
		private int menuContainerId;
		private int menuStateId;

		private InventorySnapshot(ServerPlayer agent) {
			Inventory inventory = agent.getInventory();
			this.inventoryItemIds = new int[inventory.getContainerSize()];
			this.inventoryCounts = new int[inventoryItemIds.length];
			this.inventoryDamages = new int[inventoryItemIds.length];
			this.inventoryComponents = new DataComponentMap[inventoryItemIds.length];
			this.equipmentItemIds = new int[EQUIPMENT_SLOTS.length];
			this.equipmentCounts = new int[equipmentItemIds.length];
			this.equipmentDamages = new int[equipmentItemIds.length];
			this.equipmentComponents = new DataComponentMap[equipmentItemIds.length];
			this.hasMenu = agent.containerMenu != null;
			this.menuSize = hasMenu ? agent.containerMenu.slots.size() : 0;
			this.menuItemIds = new int[menuSize];
			this.menuCounts = new int[menuSize];
			this.menuDamages = new int[menuSize];
			this.menuComponents = new DataComponentMap[menuSize];
			captureValues(agent);
			matchesAndUpdate(agent);
		}

		static InventorySnapshot capture(ServerPlayer agent) {
			return new InventorySnapshot(agent);
		}

		boolean hasSameShape(ServerPlayer agent) {
			Inventory inventory = agent.getInventory();
			boolean currentHasMenu = agent.containerMenu != null;
			int currentMenuSize = currentHasMenu
					? agent.containerMenu.slots.size() : 0;
			return inventoryItemIds.length == inventory.getContainerSize()
					&& hasMenu == currentHasMenu
					&& menuSize == currentMenuSize;
		}

		boolean matchesAndUpdate(ServerPlayer agent) {
			boolean changed = false;
			Inventory inventory = agent.getInventory();
			changed |= selectedSlot != inventory.getSelectedSlot();
			selectedSlot = inventory.getSelectedSlot();
			for (int slot = 0; slot < inventoryItemIds.length; slot++) {
				changed |= update(inventoryItemIds, inventoryCounts, inventoryDamages, slot, inventory.getItem(slot));
				changed |= updateComponents(inventoryComponents, slot, inventory.getItem(slot));
			}
			for (int slot = 0; slot < EQUIPMENT_SLOTS.length; slot++) {
				changed |= update(equipmentItemIds, equipmentCounts, equipmentDamages, slot,
						agent.getItemBySlot(EQUIPMENT_SLOTS[slot]));
				changed |= updateComponents(equipmentComponents, slot, agent.getItemBySlot(EQUIPMENT_SLOTS[slot]));
			}
			if (hasMenu) {
				changed |= menuContainerId != agent.containerMenu.containerId || menuStateId != agent.containerMenu.getStateId();
				menuContainerId = agent.containerMenu.containerId;
				menuStateId = agent.containerMenu.getStateId();
				changed |= updateCarried(agent.containerMenu.getCarried());
				for (int slot = 0; slot < menuSize; slot++) {
					changed |= update(menuItemIds, menuCounts, menuDamages, slot,
							agent.containerMenu.getSlot(slot).getItem());
					changed |= updateComponents(menuComponents, slot, agent.containerMenu.getSlot(slot).getItem());
				}
			}
			return changed;
		}

		private void captureValues(ServerPlayer agent) {
			Inventory inventory = agent.getInventory();
			selectedSlot = inventory.getSelectedSlot();
			for (int slot = 0; slot < inventoryItemIds.length; slot++) {
				update(inventoryItemIds, inventoryCounts, inventoryDamages, slot, inventory.getItem(slot));
			}
			for (int slot = 0; slot < EQUIPMENT_SLOTS.length; slot++) {
				update(equipmentItemIds, equipmentCounts, equipmentDamages, slot,
						agent.getItemBySlot(EQUIPMENT_SLOTS[slot]));
			}
			if (hasMenu) {
				updateCarried(agent.containerMenu.getCarried());
				for (int slot = 0; slot < menuSize; slot++) {
					update(menuItemIds, menuCounts, menuDamages, slot, agent.containerMenu.getSlot(slot).getItem());
				}
			}
		}

		private boolean updateCarried(ItemStack stack) {
			int itemId = normalizedItemId(stack);
			int count = stack.isEmpty() ? 0 : stack.getCount();
			int damage = stack.isEmpty() ? 0 : stack.getDamageValue();
			DataComponentMap components = stack.immutableComponents();
			boolean changed = carriedItemId != itemId || carriedCount != count || carriedDamage != damage
					|| !Objects.equals(carriedComponents, components);
			carriedComponents = components;
			carriedItemId = itemId;
			carriedCount = count;
			carriedDamage = damage;
			return changed;
		}

		private static boolean updateComponents(DataComponentMap[] previous, int slot, ItemStack stack) {
			DataComponentMap current = stack.immutableComponents();
			boolean changed = !Objects.equals(previous[slot], current);
			previous[slot] = current;
			return changed;
		}

		private static boolean update(int[] itemIds, int[] counts, int[] damages, int slot, ItemStack stack) {
			int itemId = normalizedItemId(stack);
			int count = stack.isEmpty() ? 0 : stack.getCount();
			int damage = stack.isEmpty() ? 0 : stack.getDamageValue();
			boolean changed = itemIds[slot] != itemId || counts[slot] != count || damages[slot] != damage;
			itemIds[slot] = itemId;
			counts[slot] = count;
			damages[slot] = damage;
			return changed;
		}

		private static int normalizedItemId(ItemStack stack) {
			return stack.isEmpty() ? -1 : BuiltInRegistries.ITEM.getId(stack.getItem());
		}
	}

	/** {"from":"x,y,z","at":"x,y,z","inS":1.5}: the lava cell a flow spreads from, the body cell it reaches and about when. */
	static JsonObject lavaFlowFact(LavaSpread.Arrival arrival) {
		JsonObject fact = new JsonObject();
		fact.addProperty("from", arrival.from().getX() + "," + arrival.from().getY() + "," + arrival.from().getZ());
		fact.addProperty("at", arrival.cell().getX() + "," + arrival.cell().getY() + "," + arrival.cell().getZ());
		fact.addProperty("inS", Math.round(arrival.seconds() * 10.0D) / 10.0D);
		return fact;
	}
}
