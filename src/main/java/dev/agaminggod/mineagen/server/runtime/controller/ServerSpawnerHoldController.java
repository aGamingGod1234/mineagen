package dev.agaminggod.mineagen.server.runtime.controller;

import com.google.gson.JsonObject;
import dev.agaminggod.mineagen.agent.AgentDomainException;
import dev.agaminggod.mineagen.client.navigation.LocalPathfinder;
import dev.agaminggod.mineagen.compat.McEntityTypes;
import dev.agaminggod.mineagen.server.WorldMemory;
import dev.agaminggod.mineagen.server.perception.ObservationVisibility;
import dev.agaminggod.mineagen.server.perception.SeenTerrain;
import dev.agaminggod.mineagen.server.runtime.ElapsedTimeAccumulator;
import dev.agaminggod.mineagen.server.runtime.ServerProtectionPolicy;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputState;
import dev.agaminggod.mineagen.server.runtime.reflex.ReflexSensors;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.food.FoodProperties;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/**
 * Holds a seen fortress spawner from a roofed cell: fights from the two-high doorway, seals it to heal, and leaves with
 * the rods.
 */
public final class ServerSpawnerHoldController implements ServerController {
	private enum Phase { SCAN, APPROACH, UNBOX, SITE, CARVE, WALK, BUILD, LINTEL, ENTRY, HOLD }

	/**
	 * Where this body last held a spawner, so a fight_until reissued there (after running out of food or time) resumes in
	 * the same cell.
	 */
	private record Held(BlockPos spawner, BlockPos cell, Direction opening, Direction mouth, boolean shielded) {
	}
	private static final Map<UUID, Held> LAST_HOLD = WorldMemory.perWorld(new java.util.concurrent.ConcurrentHashMap<>());
	/**
	 * The last finished shelter with a way out round a corner, to walk back to. A wall-in in an emergency has no such way
	 * out and does not replace it. {@code usedUp}: why its last fight there rules it out, or null.
	 */
	private record Own(Held at, String usedUp) {
	}
	private static final Map<UUID, Own> OWN_SHELTER = WorldMemory.perWorld(new java.util.concurrent.ConcurrentHashMap<>());
	/** No spawner in view when the fight starts: look round for one this long before the ordinary fight takes over. */
	private static final int SCAN_TICKS = 80;

	private static final Set<String> POOR_FOODS = Set.of("minecraft:rotten_flesh", "minecraft:spider_eye", "minecraft:poisonous_potato",
			"minecraft:pufferfish", "minecraft:suspicious_stew", "minecraft:chorus_fruit", "minecraft:chicken");
	/** Bodies in their hold cell now: the default back-off reflexes stand aside for them (ReflexEngine). */
	private static final Set<UUID> HOLDING = WorldMemory.perWorld(java.util.concurrent.ConcurrentHashMap.newKeySet());
	private static final Set<UUID> BOX_FIRE = WorldMemory.perWorld(java.util.concurrent.ConcurrentHashMap.newKeySet());
	private static final long WALK_MS = 30_000L;
	private static final long BUILD_MS = 60_000L;
	private static final long COLLECT_MS = 20_000L;
	private static final int EAT_TICKS = 50;
	private static final int OUT_OF_CELL_TICKS = 20;

	private final ServerProtectionPolicy protection;
	private final JsonObject model;
	private final ServerFightUntilController.Roofing roofing;
	private BlockPos spawner;
	private int scanTicks;
	private ServerController fallback;
	/** The fight_target form's ordinary fight, run when no hold applies here (no spawner or no cell site). */
	private java.util.function.Supplier<ServerController> openFight;
	/** fight_target form: the model's open fight_target, its fleeAtHealth capped (or null for the model's own). */
	private java.util.function.Function<Float, ServerController> openTarget;
	private boolean resumeChecked;
	/** Ticks spent looking round for a cell site before the ordinary fight takes over. */
	private int siteLooks;
	private int approachTries;
	private Vec3 approachGoal;
	private double approachTolerance;
	private int approachTicks;
	private int clearFootingTicks;
	private String fallbackWhy = "";
	/** fight_target on this blaze, held from the cell: the hold ends when it dies (or is gone), not at a rod count. */
	private LivingEntity target;
	private ServerController openPart;
	/** fight_target form: the call's end held back until the walled-up doorway is open again (the next call must see out). */
	private TickResult pendingEnd;
	private ServerFightUntilController.BlazeWithdrawal rodWithdrawal;
	private Vec3 spawnerApproach;
	private boolean startedShielded;
	/** fight_target form: the tick the named blaze died with the hold fighting (not the open fight), for the rod's pickup. */
	private long killTick = -1L, openKillTick = -1L;
	private static final long KILL_COLLECT_TICKS = 60L, KILL_COLLECT_MAX_TICKS = 200L;
	private static final long ROD_EXIT_MS = 60_000L;
	private static final long BOX_EXIT_MS = ROD_EXIT_MS + SpawnerHold.SEALED_MS;
	private static final float BOX_EXIT_HEALTH = 16.0F;
	private long rodExitStarted = -1L;
	private boolean rodExitPrepared;
	private boolean rodExitAbandoned;
	private int emergencyFails;
	private static final int EMERGENCY_TRIES = 3;
	private final Item untilItem;
	private final String untilItemId;
	private final int untilCount;
	private final float fleeAtHealth;
	private final long timeoutMs;
	private final ElapsedTimeAccumulator elapsedTime;
	private final CombatInputLease eatInput = new CombatInputLease();
	private final List<BlockPos> triedSites = new ArrayList<>();
	private final Set<BlockPos> triedApproaches = new java.util.HashSet<>();
	private final Map<String, Integer> engineEnds = new LinkedHashMap<>();
	private final Map<String, Integer> hurts = new LinkedHashMap<>();
	private final Map<String, Float> lost = new LinkedHashMap<>();
	private float lastHealth = -1.0F;
	/** Health lost to hits (not burning) by game tick, for the rate the walk back is expected to cost: {tick, loss}. */
	private final java.util.ArrayDeque<float[]> recentHits = new java.util.ArrayDeque<>();
	/** Game tick the body last lost health (any source), for the open fight's lull bite. */
	private long lastLossTick = Long.MIN_VALUE / 2;
	/** A bite the open fight's lull started (fight_target form), and how many such meals were eaten. */
	private boolean lullBite;
	private long lullStartTick;
	private int lullMeals;
	/** Ticks with nothing taking health before the open fight stops for a bite. */
	private static final long LULL_TICKS = 40L;
	/** Health missing (2 hearts) before the open fight stops for a bite. */
	private static final float LULL_MISSING_HEALTH = 4.0F;
	/** The margin ran out outside the cell: the heal starts on arrival whatever the health (up to TURTLE_DONE). */
	private boolean coverWanted;
	private int marginTurns;
	private final List<String> healStarts = new ArrayList<>();
	private int turtleTicks, blockingTicks;
	private final CombatInputLease fireInput = new CombatInputLease();
	private int fireTicks, firesPunched;
	private static final int FIRE_TICKS = 60;
	private final List<String> log = new ArrayList<>();
	private final long[] witherHits = new long[SpawnerHold.BREACH_HITS];
	private Phase phase;
	private BlockPos cell;
	private final java.util.ArrayDeque<BlockPos> recess = new java.util.ArrayDeque<>();
	private final java.util.ArrayDeque<BlockPos> pocketClear = new java.util.ArrayDeque<>();
	private BlockPos pocketStep;
	/** More spots than this to go to is no pocket. */
	private static final int SHUT_IN_SPOTS = 8;
	/** The last own wall it could have dug through and did not. */
	private BlockPos keptWall;
	/** A shelter this near is gone back to. A hit can knock the body off while it clears a block, so each block gets four goes. */
	private static final double OWN_SHELTER_WALK = 8.0D;
	private static final int OWN_TRIES = 4;
	private static final int OWN_AIR_TICKS = 20;
	/** How a break ends when a hit, or the shield turned to meet a shot, takes the crosshair off the block: nothing is wrong with the block. */
	private static final Set<String> OWN_INTERRUPTED = Set.of("TARGET_NOT_VISIBLE", "AIM_NOT_REACHED", "TARGET_NOT_STARTED", "TARGET_CHANGED", "TARGET_TOO_FAR");
	/** The shots of a volley come 6 ticks apart: the next go waits for the one that broke this one off to pass. */
	private static final int OWN_RETRY_TICKS = 10;
	/** Long enough to crawl off the block; then it is mined from where the body stands, as anywhere else. */
	private static final int DROP_IN_TICKS = 40;
	private final Map<BlockPos, Integer> ownTries = new java.util.HashMap<>();
	private int ownAirTicks;
	private long ownRetryTick;
	private int dropInTicks;
	private boolean droppingIn;
	/** The own shelter this order is walking back into, until it holds there. */
	private Held home;
	/** What became of the own shelter this order, for the end message: the log there holds only the last six lines. */
	private final Set<String> ownFacts = new java.util.LinkedHashSet<>();
	private static final int MOUTH_TRIES = 3;
	private static final int MOUTH_RETRY_TICKS = 40;
	private boolean mouthTried;
	private int mouthFails;
	private int mouthFireTicks;
	private long mouthRetryTick;
	/** What became of a blocked way out, for the end message: the log there holds only the last six lines. */
	private final List<String> mouthFacts = new ArrayList<>();
	private ServerController mouthWork;
	private ServerNavigationController mouthWalk;
	/** The way out was worked on this tick. On any other tick its break and walk are dropped, or the break holds the attack key on. */
	private boolean mouthWorked, mouthPunch;
	private boolean emergencyHold;
	private int cellHealsWithoutSwing;
	private Direction opening;
	private Direction mouth;
	private String blockItem;
	private ServerController work;
	private ServerNavigationController walk;
	private ServerFightUntilController engine;
	private SpawnerKillBox killBox;
	/** Outside the finished cell (site walk, build, lintel, rod trips): an attacker in reach is fought before the work goes on. */
	private ServerFightController defend;
	private LivingEntity defendTarget;
	private boolean defendHealing;
	private long defendCooldownTick;
	private static final long HEAL_DEFEND_MS = 3_500L;
	private static final long HEAL_DEFEND_COOLDOWN_TICKS = 40L;
	private int defends;
	private int meleeHeldTicks;
	/** The running open part had a wall-in held back for a blaze in melee: its own retreat at the flee line finishes, not cut short by a wall-in once the blaze is out of reach. */
	private boolean meleeHeldPart;
	private long meleeHeldTick = Long.MIN_VALUE / 2;
	private KillDropCollector collector;
	/**
	 * A rod on a ledge above the cell's floor is fetched by the count fight's ledge trip; the plain pickup never leaves
	 * the floor.
	 */
	private LedgeFetch ledge;
	private final Set<UUID> ledgeTried = new java.util.HashSet<>();
	/** Floor rods a trip already went for: one the pickup could not reach (a gap, full bags) is not offered again each tick. */
	private final Set<UUID> floorTried = new java.util.HashSet<>();
	/** The rods of the floor trip under way: marked tried only once the trip ends by itself (an interrupted trip marks none). */
	private List<UUID> tripRods = List.of();
	private int ledgeTrips, ledgeRods, heldBeforeLedge;
	private boolean returning;
	private int eatTicks = -1, eatSlot = -1, eatCount;
	private final CombatInputLease shieldInput = new CombatInputLease();
	private long turtleSinceMs = -1L;
	private int turtles;
	private String eatItem;
	private int sitesFailed, builds, engineRuns, trips, meals, lintelTicks, outOfCellTicks;
	private boolean noSiteLeft;
	private int startHeld = -1;
	private long lastBlazeMs, lastBoxContactMs, lastElapsed;
	private int lastBoxSwings, lastBoxHeld, lastBoxDefends;
	private int lastHurtTime;
	private TickResult finished;
	private final Map<UUID, Long> chargedSince = new java.util.HashMap<>();
	private int bitesStopped;
	/** Heal ticks the shield was asked up, and ticks the body was using an item then (by hand and item): a heal that never blocked needs both. */
	private int shieldAsks, usingTicks;
	private final Map<String, Integer> usedInHeal = new LinkedHashMap<>();
	private final Map<String, Integer> healWinners = new LinkedHashMap<>();
	/** The heal walls the doorway up, as a player blocks themself in: a shield heal wears the shield out on fireballs. */
	private ServerController sealWork, reopenWork;
	private boolean sealed, sealTried, reopening, skipLintel;
	/** Hurt before the cell stands: wall in where the body stands and heal; that spot becomes the cell. */
	private ServerController emergency;
	private Direction emergencyOpening;
	private BlockPos emergencyCell;
	/** The finished shelter whose cell the wall-in stands in; null anywhere else. */
	private Held emergencyHome;
	private long emergencyRetryTick;
	private int emergencies;
	/** Only the sill placed: the heal stays the shield heal and the wall-in is retried. */
	private boolean partlySealed;
	private long sealRetryTick;
	private int seals, reopens, reopenFails;
	private long reopenRetryTick;
	private static final int REOPEN_TRIES = 3;
	private static final long SEAL_MS = 8_000L, REOPEN_MS = 20_000L;
	private String cancelFacts;

	public ServerSpawnerHoldController(ServerPlayer player, JsonObject arguments, ServerProtectionPolicy protection, BlockPos spawner,
			ServerFightUntilController.Roofing roofing, long now) {
		this.protection = protection;
		this.model = arguments.deepCopy();
		this.roofing = roofing;
		this.spawner = spawner;
		this.phase = spawner == null ? Phase.SCAN : Phase.SITE;
		String item = arguments.get("untilItem").getAsString();
		this.untilItem = BuiltInRegistries.ITEM.getOptional(Identifier.parse(item))
				.orElseThrow(() -> new AgentDomainException("INVALID_FIELD", "untilItem: no item " + item));
		this.untilItemId = BuiltInRegistries.ITEM.getKey(untilItem).toString();
		this.untilCount = arguments.get("untilCount").getAsInt();
		this.fleeAtHealth = arguments.has("fleeAtHealth") ? arguments.get("fleeAtHealth").getAsFloat() : ServerFightUntilController.DEFAULT_FLEE_AT_HEALTH;
		this.timeoutMs = Math.min(ServerFightUntilController.MAX_TIMEOUT_MS,
				arguments.has("timeoutMs") ? arguments.get("timeoutMs").getAsLong() : ServerFightUntilController.DEFAULT_TIMEOUT_MS);
		this.elapsedTime = new ElapsedTimeAccumulator(now);
		Arrays.fill(witherHits, Long.MIN_VALUE);
		// Reflexes run before the first tick, and a retreat started then would walk the hurt body away instead of walling in.
		HOLDING.add(player.getUUID());
	}

	/** The nearest fortress spawner within {@link SpawnerHold#SCAN} that the body's own terrain view knows, or null. */
	public static BlockPos seenFortressSpawner(ServerPlayer player) {
		return seenFortressSpawner(player, null);
	}

	/** A supplied fighting spot can identify a seen spawner just beyond the usual scan from the body. */
	public static BlockPos seenFortressSpawner(ServerPlayer player, BlockPos spot) {
		BlockPos now = inViewFortressSpawner(player);
		if (now == null && spot != null && player.level().hasChunkAt(spot))
			now = inViewFortressSpawner(player, spot);
		if (now != null) {
			NOTICED.put(player.getUUID(), new Noticed(now, player.level().getGameTime()));
			return now;
		}
		if (player.level().dimension() != Level.NETHER) return null;
		BlockPos feet = player.blockPosition();
		Held held = LAST_HOLD.get(player.getUUID());
		if (held != null && held.spawner().distSqr(feet) <= SpawnerHold.SCAN * SpawnerHold.SCAN
				&& player.level().getBlockState(held.spawner()).is(Blocks.SPAWNER)) return held.spawner();
		Noticed noticed = NOTICED.get(player.getUUID());
		if (noticed != null && player.level().getGameTime() - noticed.tick() <= NOTICE_TICKS
				&& noticed.spawner().distSqr(feet) <= SpawnerHold.SCAN * SpawnerHold.SCAN
				&& player.level().getBlockState(noticed.spawner()).is(Blocks.SPAWNER)) return noticed.spawner();
		return null;
	}

	/** A fortress spawner seen in the last NOTICE_TICKS: a player who built cover still knows where it is. */
	private record Noticed(BlockPos spawner, long tick) {
	}
	private static final Map<UUID, Noticed> NOTICED = WorldMemory.perWorld(new java.util.concurrent.ConcurrentHashMap<>());
	private static final long NOTICE_TICKS = 6_000L;

	public static void notice(ServerPlayer player) {
		if (player.level().dimension() != Level.NETHER) return;
		BlockPos now = inViewFortressSpawner(player);
		if (now != null) NOTICED.put(player.getUUID(), new Noticed(now, player.level().getGameTime()));
	}

	private static BlockPos inViewFortressSpawner(ServerPlayer player) {
		return inViewFortressSpawner(player, player.blockPosition());
	}

	private static BlockPos inViewFortressSpawner(ServerPlayer player, BlockPos center) {
		if (player.level().dimension() != Level.NETHER) return null;
		var seen = SeenTerrain.of(player);
		int r = (int) SpawnerHold.SCAN;
		BlockPos best = null;
		double bestDistance = Double.MAX_VALUE;
		BlockPos.MutableBlockPos at = new BlockPos.MutableBlockPos();
		for (int dx = -r; dx <= r; dx++) for (int dy = -12; dy <= 12; dy++) for (int dz = -r; dz <= r; dz++) {
			at.set(center.getX() + dx, center.getY() + dy, center.getZ() + dz);
			double distance = at.distSqr(center);
			if (distance > SpawnerHold.SCAN * SpawnerHold.SCAN || distance >= bestDistance) continue;
			if (!player.level().hasChunkAt(at) || !player.level().getBlockState(at).is(Blocks.SPAWNER)) continue;
			BlockState known = seen.known(at.getX(), at.getY(), at.getZ());
			if (known == null || !known.is(Blocks.SPAWNER) || !fortress(player.level(), at)) continue;
			bestDistance = distance;
			best = at.immutable();
		}
		return best;
	}

	private long farmTimeoutMs() {
		return SpawnerHold.KILL_BOX && spawner != null && target == null && untilCount >= 2
				? ServerFightUntilController.MAX_TIMEOUT_MS : timeoutMs;
	}

	/** The fight_target form: held from the cell until {@code target} dies; {@code openFight} runs when no hold applies. */
	public ServerSpawnerHoldController untilDead(LivingEntity target, java.util.function.Function<Float, ServerController> openFight) {
		this.target = target;
		this.openTarget = openFight;
		this.openFight = () -> openFight.apply(null);
		return this;
	}

	private ServerController ordinaryFight(ServerPlayer player, long now, long elapsed) {
		if (openFight != null) return openFight.get();
		JsonObject left = model.deepCopy();
		// roof is the hold's own option; the ordinary blaze fight refuses it.
		left.remove("roof");
		left.addProperty("timeoutMs", Math.max(1_000L, timeoutMs - elapsed));
		return new ServerFightUntilController(player, left, protection, now, "fight_until", null, roofing);
	}

	/** True while a spawner hold owns this body (its whole run, not only in the cell): back-off reflexes stand aside. */
	public static boolean holding(ServerPlayer player) {
		return HOLDING.contains(player.getUUID());
	}

	/** Fire at this doorway is cleared by the hold. Away from the cell, the normal hazard reflex still owns it. */
	public static boolean clearsDoorwayFire(ServerPlayer player) {
		Held held = LAST_HOLD.get(player.getUUID());
		return BOX_FIRE.contains(player.getUUID()) && held != null && nearDoorway(player, held.cell(), held.opening(), held.mouth());
	}

	private static boolean nearDoorway(ServerPlayer player, BlockPos cell, Direction opening, Direction mouth) {
		BlockPos feet = player.blockPosition();
		BlockPos doorway = cell.relative(opening);
		return feet.equals(cell) || feet.equals(doorway) || feet.equals(doorway.relative(mouth == null ? opening : mouth));
	}

	private static boolean fortress(Level level, BlockPos spawner) {
		for (BlockPos near : BlockPos.betweenClosed(spawner.offset(-2, -2, -2), spawner.offset(2, 1, 2)))
			if (level.getBlockState(near).is(Blocks.NETHER_BRICKS)) return true;
		return false;
	}

	@Override
	public TickResult tick(ServerPlayer player, long now) {
		mouthWorked = false;
		TickResult result = tickHold(player, now);
		if (!mouthWorked) dropMouthWork(player);
		return result;
	}

	private TickResult tickHold(ServerPlayer player, long now) {
		if (finished != null) return finished;
		if (fallback != null) return fallback.tick(player, now);
		long elapsed = elapsedTime.advance(now);
		lastElapsed = elapsed;
		if (startHeld < 0) {
			startHeld = ServerFightUntilController.count(player, untilItem);
			lastBlazeMs = elapsed;
			lastBoxContactMs = elapsed;
			lastBoxHeld = startHeld;
			lastHurtTime = player.hurtTime;
			spawnerApproach = player.position();
			startedShielded = player.getOffhandItem().is(net.minecraft.world.item.Items.SHIELD);
		}
		if (!player.isAlive()) return stop(player, TickResult.failed("AGENT_DEAD", "Agent player died during the spawner hold", progress(player)));
		if (!HazardExits.fireResistant(player) && HazardExits.contact(player) == HazardExits.Contact.LAVA)
			return stop(player, TickResult.failed("IN_LAVA", "Lava contact during the spawner hold", progress(player)));
		if (pendingEnd != null) return closeOut(player, now);
		boolean inCell = cell != null && phase == Phase.HOLD && player.blockPosition().equals(cell);
		// The hold owns the body until it hands back, so a take-cover reflex cannot pause it outside the cell and walk off.
		HOLDING.add(player.getUUID());
		senseHits(player, inCell);
		senseCharges(player);
		if (phase == Phase.HOLD) senseSeenRods(player);
		if (SpawnerHold.KILL_BOX && phase == Phase.HOLD && rodWithdrawal == null && nearDoorway(player, cell, opening, mouth)) {
			if (fireTicks <= FIRE_TICKS) BOX_FIRE.add(player.getUUID());
			TickResult fire = punchOutFire(player);
			if (fire != null) return fire;
			if (HazardExits.contact(player) == HazardExits.Contact.FIRE) BOX_FIRE.remove(player.getUUID());
		}
		// No spawner yet (looking round for one): nothing to centre the blaze sense on.
		if (spawner != null && blazeSeen(player)) lastBlazeMs = elapsed;
		var seenSpawner = spawner == null ? null : SeenTerrain.of(player).known(spawner.getX(), spawner.getY(), spawner.getZ());
		boolean spawnerGone = seenSpawner != null && !seenSpawner.is(Blocks.SPAWNER);
		// The fight_target form ends at its own timeout with fight_target's code; a kill's drop look and pickup under way
		// finish first, up to 10 s past it.
		if (target != null && openPart != null && target.isDeadOrDying() && openKillTick < 0L) openKillTick = player.level().getGameTime();
		boolean afterOpenKill = openKillTick >= 0L && player.level().getGameTime() - openKillTick < KILL_COLLECT_MAX_TICKS;
		boolean pickingUp = target != null && target.isDeadOrDying() && (openPart != null && afterOpenKill || collecting());
		if (target != null && elapsed >= timeoutMs && !(pickingUp && elapsed < timeoutMs + KILL_COLLECT_MAX_TICKS * 50L))
			return endTarget(player, now, TickResult.timedOut("FIGHT_TIMED_OUT", String.format(Locale.ROOT, "%.0f s timeout reached; %s", timeoutMs / 1000.0D,
					summary(player, elapsed)), progress(player)));
		// fight_target form: below TURTLE_HEALTH the wall-in answers low health while one is left, so the body is not handed
		// back hurt in the open; with none left the open fight below owns the floor and retreats before it hands back.
		boolean openFightNext = openHold() && phase != Phase.HOLD && emergency == null;
		float floor = SpawnerHold.KILL_BOX && spawner != null || target != null && (wallInLeft(player) || openFightNext) ? -1.0F : fleeAtHealth;
		int held = ServerFightUntilController.count(player, untilItem);
		int boxSwings = killBox == null ? 0 : killBox.swings();
		if (boxSwings > lastBoxSwings || held > lastBoxHeld || defends > lastBoxDefends) {
			lastBoxSwings = boxSwings;
			lastBoxHeld = held;
			lastBoxDefends = defends;
			lastBoxContactMs = elapsed;
			cellHealsWithoutSwing = 0;
		}
		String code = SpawnerHold.handBack(new SpawnerHold.Sense(held, untilCount, player.getHealth(),
				floor, player.getFoodData().getFoodLevel(), foodSlot(player) >= 0, elapsed, target != null ? Long.MAX_VALUE : farmTimeoutMs(), spawnerGone,
				phase == Phase.HOLD ? elapsed - (SpawnerHold.KILL_BOX ? lastBoxContactMs : lastBlazeMs) : 0L, phase == Phase.HOLD || emergency != null, sitesFailed, noSiteLeft,
				phase == Phase.HOLD && SpawnerHold.breached(witherHits, player.level().getGameTime())));
		if ((ServerFightUntilController.BLAZE_SURVIVAL || SpawnerHold.KILL_BOX) && target == null) {
			if ("UNTIL_COUNT_REACHED".equals(code) && SpawnerHold.KILL_BOX && spawner != null) {
				return withdrawFromBox(player, now, elapsed, inCell, code);
			}
			if ("UNTIL_COUNT_REACHED".equals(code) && held > startHeld && spawner != null) {
				if (rodExitStarted < 0L) rodExitStarted = elapsed;
				if (elapsed - rodExitStarted >= ROD_EXIT_MS) {
					note("held the rods; retreat ran out of time while getting to safety");
					return stop(player, handBackResult(player, code, elapsed));
				}
				if (rodWithdrawal == null && phase == Phase.HOLD && !inCell)
					return backToCell(player, now, "rod count reached; returning to the covered cell before leaving");
				boolean needsCover = inCell && (player.isOnFire() || player.getHealth() < SpawnerHold.TURTLE_HEALTH);
				if (needsCover) coverWanted = true;
				if (needsCover || sealed || partlySealed || reopening || sealWork != null)
					return hold(player, now, elapsed, inCell, true);
				if (rodWithdrawal == null) {
					cancelParts(player);
					BlockPos exit = mouth != null ? cell.relative(opening).relative(mouth) : cell.relative(opening, 2);
					Vec3 doorwayExit = inCell ? Vec3.atBottomCenterOf(exit) : null;
					rodWithdrawal = new ServerFightUntilController.BlazeWithdrawal(Vec3.atCenterOf(spawner), spawnerApproach, doorwayExit);
				}
				TickResult walked = rodWithdrawal.tick(player, now);
				if (walked.state() == State.RUNNING) return walked;
				note(walked.message());
			}
			if (!SpawnerHold.KILL_BOX && phase == Phase.HOLD && !inCell && shieldLost(player))
				return backToCell(player, now, "shield broke during the fight; back to cover to replace it");
			if ("LOW_HEALTH_BAILOUT".equals(code) && phase == Phase.SCAN) {
				HOLDING.remove(player.getUUID());
				shieldInput.release();
				fallback = ordinaryFight(player, now, elapsed);
				return fallback.tick(player, now);
			}
			if ("LOW_HEALTH_BAILOUT".equals(code) && !BrinkGuard.needsFooting(player) && !blazeInMelee(player)) {
				TickResult walling = emergency(player, now, elapsed);
				if (walling != null) return walling;
			}
		}
		// The open fight_target reports its own kill (and collects the drop first).
		if (target != null && code == null && openPart == null) {
			long tick = player.level().getGameTime();
			if (target.isDeadOrDying() || killTick >= 0L) {
				// Killed by the hold's own fight (after a wall-in): a few seconds for the rod's pickup before the call ends.
				if (killTick < 0L) killTick = tick;
				if (tick - killTick >= KILL_COLLECT_MAX_TICKS || tick - killTick >= KILL_COLLECT_TICKS && !collecting()) code = "TARGET_KILLED";
			}
			else if (!target.isAlive() || target.isRemoved() || target.level() != player.level()) code = "TARGET_GONE";
		}
		if (code != null) return target != null ? endTarget(player, now, handBackResult(player, code, elapsed)) : stop(player, handBackResult(player, code, elapsed));
		// The look round for a spawner comes after the action-wide checks, so a hurt or finished body never spins for 4 s.
		// Open fight on: once the margin is gone, wall in where the body stands; walking to a site under fire is where it
		// dies.
		if (target != null && openHold() && !resumeChecked && phase != Phase.HOLD && openPart == null && emergency == null) {
			resumeChecked = true;
			if (resumeCell(player)) return TickResult.running(progress(player));
		}
		if (target != null && openHold() && phase != Phase.HOLD && emergency == null
				&& (!marginGone(player, 0.0D) || !canWallIn(player) || openPart != null && target.isDeadOrDying() && afterOpenKill
						|| blazeInMelee(player) || openPart != null && meleeHeldPart && atFleeLine(player))) {
			// A lull bite: health regrows slowly and the default eat waits for no hostile within 8 blocks, which a spawner room
			// never has. A player eats with no blaze in reach, no hit for 2 s, no volley charging and the blaze in sight; a hit
			// or a hostile closing to melee reach ends the bite.
			if (lullBite) {
				if (eatTicks >= 0 && lastLossTick <= lullStartTick && !hostileNear(player)) return eat(player);
				if (eatTicks >= 0) { eatTicks = -1; eatInput.release(); bitesStopped++; }
				lullBite = false;
			}
			int lullFood = foodSlot(player);
			// Hunger in these fights stays at 18-20, so the bite waits only for missing health: a meal that fills hunger to 20
			// starts vanilla's fast saturation heal.
			if (!(openPart != null && target.isDeadOrDying()) && lullFood >= 0 && player.getHealth() <= player.getMaxHealth() - LULL_MISSING_HEALTH
					&& player.getFoodData().getFoodLevel() < 20 && player.level().getGameTime() - lastLossTick > LULL_TICKS
					&& !atFleeLine(player) && biteSafe(player) && !hostileNear(player) && ObservationVisibility.canSeeEntity(player, target)) {
				if (openPart != null) { openPart.cancel(player); openPart = null; }
				lullBite = true;
				lullStartTick = player.level().getGameTime();
				startEat(player, lullFood);
				return eat(player);
			}
			if (openPart == null) {
				try {
					// While a wall-in is left the open fight's floor stays under TURTLE_HEALTH: the wall-in answers low health.
					openPart = openTarget.apply(wallInLeft(player) ? SpawnerHold.TURTLE_HEALTH - 1.0F : null);
					// A hold-back this tick (the fight starting with a blaze already in reach) carries into the new part.
					meleeHeldPart = meleeHeldTick == player.level().getGameTime();
				} catch (dev.agaminggod.mineagen.agent.AgentDomainException lost) {
					// The named blaze went out of sight while the body healed walled in: the call ends as fight_target does for
					// a target it cannot see (the model picks the next blaze), not with an exception.
					HOLDING.remove(player.getUUID());
					return stop(player, TickResult.failed(lost.code(), lost.getMessage() + "; " + summary(player, elapsed), progress(player)));
				}
			}
			// The hold keeps the body while it can still wall in, so a back-off reflex does not walk it away under fire first;
			// with no blocks left the back-off and cover reflexes are free for the open fight.
			if (wallInLeft(player)) HOLDING.add(player.getUUID());
			else HOLDING.remove(player.getUUID());
			TickResult fought = openPart.tick(player, now);
			if (fought.state() == State.RUNNING) return fought;
			openPart.cancel(player);
			openPart = null;
			HOLDING.remove(player.getUUID());
			finished = fought;
			return fought;
		}
		if (target != null && openHold() && openPart != null) { openPart.cancel(player); openPart = null; }
		if (lullBite) { lullBite = false; eatTicks = -1; eatInput.release(); }
		if (dropsIntoOwnCell(player)) return TickResult.running(progress(player));
		if (SpawnerHold.KILL_BOX && spawner != null && phase != Phase.HOLD && emergency == null) {
			TickResult defending = defend(player, now, true);
			if (defending != null) return defending;
		}
		TickResult walling = emergency(player, now, elapsed);
		if (walling != null) return walling;
		// fight_target form: no cell site walk (the open fight or the wall-in where the body stands only).
		if (target != null && openHold() && phase != Phase.HOLD) return TickResult.running(progress(player));
		// A melee attacker in reach is fought first, also while looking round for a spawner.
		if (!inCell || defend != null) {
			TickResult defending = defend(player, now, false);
			if (defending != null) return defending;
		}
		if (phase == Phase.SCAN) {
			TickResult scanning = scan(player, now, elapsed);
			if (scanning != null) return scanning;
		}
		return switch (phase) {
			case SCAN, SITE -> chooseSite(player, now);
			case APPROACH -> approach(player, now);
			case UNBOX -> unboxPocket(player, now);
			case CARVE -> carveSite(player, now);
			case WALK -> walkToSite(player, now);
			case BUILD -> build(player, now);
			case LINTEL -> lintel(player, now);
			case ENTRY -> buildTurn(player, now);
			case HOLD -> hold(player, now, elapsed, inCell, false);
		};
	}

	private static boolean openHold() {
		return !SpawnerHold.KILL_BOX && SpawnerHold.OPEN_FIGHT;
	}

	private boolean boxRecovery(ServerPlayer player) {
		return SpawnerHold.needsBoxRecovery(player.getHealth(), player.isOnFire() && !HazardExits.fireResistant(player),
				shieldLost(player) && spareShieldSlot(player) >= 0);
	}

	private TickResult withdrawFromBox(ServerPlayer player, long now, long elapsed, boolean inCell, String code) {
		if (phase != Phase.HOLD) {
			if (rodExitStarted < 0L) return stop(player, handBackResult(player, code, elapsed));
			return stop(player, TickResult.failed("NO_ROUTE", "could not get back to the cell with the rods; " + summary(player, elapsed), 1.0D));
		}
		if (rodExitStarted < 0L) rodExitStarted = elapsed;
		if (elapsed - rodExitStarted >= BOX_EXIT_MS)
			return stop(player, TickResult.timedOut("TRAVEL_TIMEOUT", "could not reach safety with the rods; " + summary(player, elapsed), 1.0D));
		if (rodWithdrawal != null) {
			boolean shield = player.getOffhandItem().is(net.minecraft.world.item.Items.SHIELD);
			if (!shield || player.getHealth() < BOX_EXIT_HEALTH
					|| player.isOnFire() && !HazardExits.fireResistant(player)) {
				note("retreat came under fire or lost its shield");
			} else {
				TickResult walked = rodWithdrawal.tick(player, now);
				if (walked.state() == State.RUNNING) return walked;
				note(walked.message());
				if (walked.state() == State.SUCCEEDED) return stop(player, handBackResult(player, code, elapsed));
			}
			cancelParts(player);
			rodExitAbandoned = true;
		}
		if (!inCell) return backToCell(player, now, "rod count reached; returning to the covered cell");
		if (!rodExitPrepared || rodExitAbandoned || sealed || partlySealed || reopening) {
			return hold(player, now, elapsed, true, true);
		}
		if (player.getHealth() < BOX_EXIT_HEALTH || player.isOnFire() && !HazardExits.fireResistant(player)) {
			rodExitPrepared = false;
			return hold(player, now, elapsed, true, true);
		}
		cancelParts(player);
		BlockPos exit = mouth != null ? cell.relative(opening).relative(mouth) : cell.relative(opening);
		rodWithdrawal = new ServerFightUntilController.BlazeWithdrawal(Vec3.atCenterOf(spawner), spawnerApproach,
				Vec3.atBottomCenterOf(exit), true);
		return rodWithdrawal.tick(player, now);
	}

	private boolean collecting() {
		return collector != null || ledge != null || returning || killBox != null && killBox.pickingUp();
	}

	/** No spawner in view at the start: look round (level, then down at the deck) before the ordinary fight_until runs. */
	private TickResult scan(ServerPlayer player, long now, long elapsed) {
		if (scanTicks % 5 == 0) {
			BlockPos found = seenFortressSpawner(player);
			if (found != null) {
				spawner = found;
				phase = Phase.SITE;
				shieldInput.release();
				note(String.format(Locale.ROOT, "looked round %d ticks: spawner at %s", scanTicks, found.toShortString()));
				return null;
			}
		}
		if (++scanTicks > SCAN_TICKS || player.level().dimension() != Level.NETHER) {
			HOLDING.remove(player.getUUID());
			shieldInput.release();
			fallbackWhy = "no fortress spawner seen after looking round";
			fallback = ordinaryFight(player, now, elapsed);
			return fallback.tick(player, now);
		}
		float yaw = player.getYRot() + 360.0F / (SCAN_TICKS / 2.0F);
		float pitch = scanTicks <= SCAN_TICKS / 2 ? 0.0F : 35.0F;
		shieldInput.apply(player, new AgentInputState(0.0F, 0.0F, false, false, false, false, false, yaw, pitch,
				player.getInventory().getSelectedSlot(), InteractionHand.MAIN_HAND));
		return TickResult.running(0.0D);
	}

	/**
	 * The defend reflex stands aside for fight_until, so outside the cell the hold fights a mob within
	 * {@link SpawnerHold#DEFEND_RANGE} itself.
	 */
	private TickResult defend(ServerPlayer player, long now, boolean healing) {
		long tick = player.level().getGameTime();
		if (defend == null) {
			if (healing && tick < defendCooldownTick) return null;
			LivingEntity attacker = null;
			double reach = healing ? SpawnerHold.MELEE_BLAZE : SpawnerHold.DEFEND_RANGE;
			double best = reach * reach;
			var attackRange = player.getAttackRangeWith(player.getMainHandItem());
			for (LivingEntity mob : player.level().getEntitiesOfClass(LivingEntity.class, player.getBoundingBox().inflate(reach),
					e -> e instanceof net.minecraft.world.entity.Mob m && m.getTarget() == player && e.isAlive() && !e.isDeadOrDying()
							&& (healing ? e.getType() == McEntityTypes.BLAZE : SpawnerHold.defendAgainst(e.getType() == McEntityTypes.BLAZE)))) {
				double distance = mob.distanceToSqr(player);
				if (distance > best || !protection.mayInteractWithEntity(player, mob)) continue;
				if (healing && !attackRange.isInRange(player, mob.getBoundingBox(), 0.0D)) continue;
				if (ObservationVisibility.canSeeEntity(player, mob) || healing && mob == player.getLastHurtByMob() && mob.hasLineOfSight(player)) {
					best = distance;
					attacker = mob;
				}
			}
			if (attacker == null) return null;
			cancelWalk(player);
			if (killBox != null) {
				if (killBox.pickingUp()) returning = true;
				killBox.pause();
			}
			// The open-fight engine and the look round's keys are put down too: left unticked through the defend their input
			// leases would lapse.
			stopEngine(player);
			shieldInput.release();
			if (work != null) { work.cancel(player); work = null; }
			if (collector != null) { collector.cancel(player); collector = null; returning = true; }
			if (ledge != null) { ledge.cancel(player); ledge = null; returning = true; }
			if (healing) {
				if (reopenWork != null) {
					reopenWork.cancel(player);
					reopenWork = null;
				}
				if (sealWork != null) {
					sealWork.cancel(player);
					sealWork = null;
					sealTried = false;
					partlySealed = doorwayClosed(player, cell, opening, false);
				}
				if (eatTicks >= 0) { eatTicks = -1; eatInput.release(); bitesStopped++; }
				note(phase == Phase.HOLD ? player.blockPosition().equals(cell)
						? "blaze reached the healing cell; clearing it before trying to heal again"
						: "blaze blocked the return to cover; fighting it in reach"
						: "blaze reached the build site; standing ground before continuing construction");
			}
			defendTarget = attacker;
			defendHealing = healing;
			defend = new ServerFightController(attacker, null, healing ? 0.0F : fleeAtHealth, true, CombatPlanning.TargetPolicy.NAMED, false, !healing, false,
					player.getOffhandItem().getItem() instanceof net.minecraft.world.item.ShieldItem,
					healing ? HEAL_DEFEND_MS : SpawnerHold.DEFEND_MS, now).keepFleeLine().holdDeck();
			defends++;
			note("defend against " + BuiltInRegistries.ENTITY_TYPE.getKey(attacker.getType()));
		}
		if (defendHealing && (defendTarget == null || !defendTarget.isAlive() || defendTarget.isDeadOrDying()
				|| !player.getAttackRangeWith(player.getMainHandItem()).isInRange(player, defendTarget.getBoundingBox(), 0.25D)
				|| !defendTarget.hasLineOfSight(player))) {
			defend.cancel(player);
			defend = null;
			defendTarget = null;
			defendHealing = false;
			defendCooldownTick = tick + HEAL_DEFEND_COOLDOWN_TICKS;
			note("defend cleared (target out of melee reach)");
			return TickResult.running(progress(player));
		}
		TickResult result = defend.tick(player, now);
		if (result.state() == State.RUNNING) return TickResult.running(progress(player));
		defend.cancel(player);
		defend = null;
		defendTarget = null;
		if (defendHealing) defendCooldownTick = tick + HEAL_DEFEND_COOLDOWN_TICKS;
		defendHealing = false;
		note("defend " + result.reasonCode());
		return TickResult.running(progress(player));
	}

	private TickResult chooseSite(ServerPlayer player, long now) {
		Held held = LAST_HOLD.get(player.getUUID());
		if (held != null && held.spawner().equals(spawner) && triedSites.isEmpty()
				&& (player.blockPosition().equals(held.cell()) || SpawnerHold.KILL_BOX && nearDoorway(player, held.cell(), held.opening(), held.mouth())
						&& !doorwayClosed(player, held.cell(), held.opening(), false) && !(ownShelterOn() && blocked(player, held.cell()) != null))) {
			// Resumed where the last hold stood: the same cell, opened again first if it was walled up.
			resume(player, held);
			return enterHold(player);
		}
		TickResult back = backToOwnShelter(player, now);
		if (back != null) return back;
		var seen = SeenTerrain.of(player);
		BlockPos feet = player.blockPosition();
		if (SpawnerHold.KILL_BOX && clearFootingTicks < 16 && solid(player, seen, feet) && standable(player, seen, feet.above())) {
			// A knockback or a spawn into the bottom half of a step can leave the feet inside it. Get onto its known
			// upper surface before asking navigation for a route, so the first step has a real starting cell.
			clearFootingTicks++;
			shieldInput.apply(player, new AgentInputState(0, 0, true, false, false, false,
					player.getOffhandItem().is(net.minecraft.world.item.Items.SHIELD), player.getYRot(), player.getXRot(),
					player.getInventory().getSelectedSlot(), InteractionHand.OFF_HAND));
			return TickResult.running(progress(player));
		}
		if (clearFootingTicks > 0) shieldInput.release();
		BlockPos bestCell = null;
		Direction bestOpening = null;
		Direction bestMouth = null;
		double best = Double.MAX_VALUE;
		BlockPos highCell = null;
		Direction highOpening = null;
		Direction highMouth = null;
		double bestHigh = Double.MAX_VALUE;
		Set<BlockPos> deck = SpawnerHold.KILL_BOX ? connectedDeck(player, seen) : Set.of();
		int r = SpawnerHold.KILL_BOX ? SpawnerHold.BOX_MAX : (int) SpawnerHold.SITE_MAX;
		int maxDy = SpawnerHold.KILL_BOX ? SpawnerHold.BOX_ABOVE : SpawnerHold.SITE_ABOVE;
		for (int dx = -r; dx <= r; dx++) for (int dz = -r; dz <= r; dz++) for (int dy = -SpawnerHold.SITE_BELOW; dy <= maxDy; dy++) {
			double horizontal = Math.hypot(dx, dz);
			if (!(SpawnerHold.KILL_BOX ? SpawnerHold.boxInRange(horizontal, dy) : SpawnerHold.siteInRange(horizontal, dy))) continue;
			BlockPos center = spawner.offset(dx, dy, dz);
			if (triedSites.contains(center) || !SpawnerHold.KILL_BOX && !standable(player, seen, center)) continue;
			Direction toward = SpawnerHold.facing(-dx, -dz);
			if (SpawnerHold.KILL_BOX) {
				boolean elevated = SpawnerHold.boxElevated(dy);
				for (Direction direction : Direction.Plane.HORIZONTAL) {
					if (!deck.contains(center) && !deck.contains(center.relative(direction))) continue;
					double score = boxSiteScore(player, seen, center, direction, horizontal);
					if (!Double.isFinite(score)) continue;
					if (!elevated) {
						if (score + 4.0D < best) { best = score + 4.0D; bestCell = center; bestOpening = direction; bestMouth = null; }
						for (Direction side : List.of(direction.getClockWise(), direction.getCounterClockWise())) {
							double turnScore = score + turnCost(player, seen, center.relative(direction), direction, side);
							if (turnScore < best) { best = turnScore; bestCell = center; bestOpening = direction; bestMouth = side; }
						}
					} else {
						if (score + 4.0D < bestHigh) { bestHigh = score + 4.0D; highCell = center; highOpening = direction; highMouth = null; }
						for (Direction side : List.of(direction.getClockWise(), direction.getCounterClockWise())) {
							double turnScore = score + turnCost(player, seen, center.relative(direction), direction, side);
							if (turnScore < bestHigh) { bestHigh = turnScore; highCell = center; highOpening = direction; highMouth = side; }
						}
					}
				}
				continue;
			}
			int blocks = 0;
			boolean firm = true;
			for (BlockPos at : shelterCells(center, toward)) {
				if (solid(player, seen, at)) continue;
				blocks++;
				if (at.getY() == center.getY() && !solid(player, seen, at.below())) { firm = false; break; }
			}
			if (!firm || !standable(player, seen, center.relative(toward)) || !standable(player, seen, center.relative(toward, 2))) continue;
			if (!eyeLine(player, center)) continue;
			double score = SpawnerHold.siteScore(horizontal, Math.sqrt(center.distSqr(player.blockPosition())), blocks);
			if (score < best) { best = score; bestCell = center; bestOpening = toward; }
		}
		boolean aboveRim = SpawnerHold.KILL_BOX && target == null && feet.getY() - spawner.getY() > SpawnerHold.BOX_ABOVE;
		if (bestCell == null && aboveRim) {
			TickResult breach = breachSpawnerBarrier(player, seen, keptWalls(player), now);
			if (breach != null) return breach;
		}
		if (bestCell == null && (SpawnerHold.KILL_BOX || sitesFailed == 0 && builds == 0) && siteLooks < SCAN_TICKS) {
			// Nothing seen to build on yet: look round (level, then down at the deck) and weigh the seen cells again.
			siteLooks++;
			float yaw = player.getYRot() + 360.0F / (SpawnerHold.KILL_BOX ? 20.0F : SCAN_TICKS / 2.0F);
			float pitch = SpawnerHold.KILL_BOX ? switch ((siteLooks - 1) / 20) {
				case 0 -> 12.0F;
				case 1 -> 48.0F;
				case 2 -> -32.0F;
				default -> 70.0F;
			} : siteLooks <= SCAN_TICKS / 2 ? 20.0F : 45.0F;
			if (aboveRim && siteLooks <= 4) {
				Direction toward = SpawnerHold.facing(spawner.getX() - feet.getX(), spawner.getZ() - feet.getZ());
				var rimLook = TravelBuilder.lookAt(player.getEyePosition(), Vec3.atCenterOf(feet.relative(toward).below(LocalPathfinder.MAX_DROP_BLOCKS)));
				yaw = rimLook[0];
				pitch = rimLook[1];
			}
			boolean shield = SpawnerHold.KILL_BOX && player.getOffhandItem().is(net.minecraft.world.item.Items.SHIELD);
			shieldInput.apply(player, new AgentInputState(0.0F, 0.0F, false, false, false, false, shield, yaw, pitch,
					player.getInventory().getSelectedSlot(), shield ? InteractionHand.OFF_HAND : InteractionHand.MAIN_HAND));
			return TickResult.running(progress(player));
		}
		if (siteLooks > 0) shieldInput.release();
		if (bestCell == null && highCell != null && SpawnerHold.KILL_BOX) {
			// Prefer walking down onto the spawner deck once before accepting an overlooking walkway above it.
			BlockPos closerDeck = closerDeckCell(player, deck);
			double dist = Math.sqrt(player.blockPosition().distSqr(spawner));
			int dy = player.blockPosition().getY() - spawner.getY();
			if (approachTries == 0 && target == null && SpawnerHold.canApproachSpawner(sitesFailed, approachTries, dist, dy, closerDeck != null)) {
				approachTries++;
				if (closerDeck != null) triedApproaches.add(closerDeck);
				approachGoal = closerDeck != null ? Vec3.atBottomCenterOf(closerDeck) : Vec3.atCenterOf(spawner);
				approachTolerance = closerDeck != null ? 1.0D : 3.0D;
				approachTicks = 0;
				siteLooks = 0;
				phase = Phase.APPROACH;
				note(String.format(Locale.ROOT, "only elevated walkway sites seen (%.1f blocks from spawner); checking route to %d,%d,%d first",
						dist, (int) Math.floor(approachGoal.x), (int) Math.floor(approachGoal.y), (int) Math.floor(approachGoal.z)));
				return approach(player, now);
			}
			bestCell = highCell;
			bestOpening = highOpening;
			bestMouth = highMouth;
		}
		if (bestCell == null) {
			if (SpawnerHold.KILL_BOX && target == null) {
				Set<BlockPos> kept = keptWalls(player);
				TickResult boxed = adoptBoxedCell(player, seen, deck, kept, now);
				if (boxed != null) return boxed;
				TickResult out = digOut(player, seen, deck, kept, aboveRim, now);
				if (out != null) return out;
				BlockPos closerDeck = closerDeckCell(player, deck);
				double dist = Math.sqrt(player.blockPosition().distSqr(spawner));
				int dy = player.blockPosition().getY() - spawner.getY();
				if (SpawnerHold.canApproachSpawner(sitesFailed, approachTries, dist, dy, closerDeck != null)) {
					approachTries++;
					if (closerDeck != null) triedApproaches.add(closerDeck);
					approachGoal = closerDeck != null ? Vec3.atBottomCenterOf(closerDeck) : Vec3.atCenterOf(spawner);
					approachTolerance = closerDeck != null ? 1.0D : 3.0D;
					approachTicks = 0;
					siteLooks = 0;
					phase = Phase.APPROACH;
					note(String.format(Locale.ROOT, "no seen cell site yet (%.1f blocks from spawner); approaching %d,%d,%d",
							dist, (int) Math.floor(approachGoal.x), (int) Math.floor(approachGoal.y), (int) Math.floor(approachGoal.z)));
					return approach(player, now);
				}
			}
			if (target != null || !SpawnerHold.KILL_BOX && sitesFailed == 0 && builds == 0) {
				// A named fight can still use its own pursuit and shield settings when the terrain offers no cell.
				note("no seen site for a cell: the ordinary fight runs");
				HOLDING.remove(player.getUUID());
				cancelParts(player);
				fallbackWhy = "no seen site for a cell by the spawner";
				fallback = ordinaryFight(player, now, lastElapsed);
				return fallback.tick(player, now);
			}
			noSiteLeft = true;
			return TickResult.running(progress(player));
		}
		cell = bestCell;
		opening = bestOpening;
		mouth = bestMouth;
		triedSites.add(cell);
		recess.clear();
		if (SpawnerHold.KILL_BOX) {
			for (BlockPos at : List.of(cell.above(), cell)) if (!siteOpen(player, seen, at)) recess.add(at);
		}
		blockItem = roofing.blockItem(player);
		int needed = 0;
		for (BlockPos at : shelterCells(cell, opening)) if (!solid(player, seen, at)) needed++;
		if (mouth != null) for (ServerShelterController.Cell wall : ServerShelterController.turnWalls(cell.relative(opening), opening, mouth))
			if (!solid(player, seen, wall.at())) needed++;
		int carried = blockItem == null ? 0 : ServerFightUntilController.count(player, BuiltInRegistries.ITEM.getValue(Identifier.parse(blockItem)));
		// A shelter that already stands needs no blocks: the body walks in and holds without any placing.
		if (needed > 0 && (blockItem == null || carried < needed))
			return stop(player, TickResult.failed("ROOF_BLOCKS_MISSING", String.format(Locale.ROOT,
					"spawner hold: the shelter at %s needs %d full solid blocks of one kind; carries %s. Fetch blocks, or roof:false fights in the open",
					cell.toShortString(), needed, blockItem == null ? "none" : carried + " " + blockItem), progress(player)));
		note(String.format(Locale.ROOT, "site %s, %.1f blocks from the spawner, doorway %s, %d blocks to place", cell.toShortString(),
				Math.sqrt(cell.distSqr(spawner)), opening.getSerializedName(), needed));
		if (mouth != null) note("doorway turns " + mouth.getSerializedName() + " behind a wall");
		if (!recess.isEmpty()) {
			phase = Phase.CARVE;
			note("using the deck wall for a two-high recess");
			return carveSite(player, now);
		}
		phase = Phase.WALK;
		return walkToSite(player, now);
	}

	private Set<BlockPos> connectedDeck(ServerPlayer player, SeenTerrain.Reader<BlockState> seen) {
		Set<BlockPos> deck = new java.util.HashSet<>();
		var queue = new java.util.ArrayDeque<BlockPos>();
		BlockPos start = player.blockPosition();
		deck.add(start);
		queue.add(start);
		if (siteStandable(player, seen, start.above())) {
			deck.add(start.above());
			queue.add(start.above());
		}
		while (!queue.isEmpty()) {
			BlockPos from = queue.remove();
			for (Direction side : Direction.Plane.HORIZONTAL) for (int dy = -1; dy <= 1; dy++) {
				BlockPos next = from.relative(side).offset(0, dy, 0);
				if (next.distSqr(start) > SpawnerHold.SCAN * SpawnerHold.SCAN || deck.contains(next) || !siteStandable(player, seen, next)) continue;
				if (dy > 0 && !siteOpen(player, seen, from.above(2)) || dy < 0 && !siteOpen(player, seen, next.above(2))) continue;
				deck.add(next);
				queue.add(next);
			}
		}
		return deck;
	}

	private static boolean ownShelterOn() {
		return Boolean.TRUE.equals(dev.agaminggod.mineagen.server.Switches.get("fight.ownShelter"));
	}

	/**
	 * The bot stepped out of its shelter at this spawner (for a rod, or another order) and is asked to hold again: go back
	 * in. What is known to block the way in or the cell is mined first, whatever it is made of: the bot's own sill, or a
	 * table it put there. Null leaves the ordinary search; the reason goes into the end message.
	 */
	private TickResult backToOwnShelter(ServerPlayer player, long now) {
		if (!SpawnerHold.KILL_BOX || target != null || !ownShelterOn()) return null;
		Own own = OWN_SHELTER.get(player.getUUID());
		if (own == null || !own.at().spawner().equals(spawner) || triedSites.contains(own.at().cell())) return null;
		// Knocked up by a hit: the next tick or two decides, not another site.
		if (!player.onGround() && ownAirTicks++ < OWN_AIR_TICKS) return TickResult.running(progress(player));
		if (player.level().getGameTime() < ownRetryTick) return TickResult.running(progress(player));
		Held held = own.at();
		String unfit = ownUnfit(player, own);
		BlockPos at = unfit == null ? inTheWay(player, held, true) : null;
		boolean inside = at != null && (at.equals(held.cell()) || at.equals(held.cell().above()));
		BlockPos doorway = held.cell().relative(held.opening()), turn = doorway.relative(held.mouth());
		// From here, or from the next spot out along the way in.
		BlockPos stand = null;
		if (at != null) {
			// A chest or furnace holds things: leave it standing.
			if (SeenTerrain.of(player).known(at.getX(), at.getY(), at.getZ()).hasBlockEntity()) unfit = "a block that holds things at " + at.toShortString();
			else if (!protection.mayModifyBlock(player, player.level(), at)) unfit = "protected block at " + at.toShortString();
			else if (ownTries.merge(at, 1, Integer::sum) > OWN_TRIES) unfit = "the block at " + at.toShortString() + " did not clear";
			else if (!inside && dev.agaminggod.mineagen.server.runtime.TargetSightline.block(player.level(), net.minecraft.world.phys.shapes.CollisionContext.of(player),
					player.getEyePosition(), at, player.blockInteractionRange(), null) == null) {
				stand = at.getX() == turn.getX() && at.getZ() == turn.getZ() ? turn.relative(held.mouth()) : turn;
				if (player.blockPosition().equals(stand)) unfit = "the block at " + at.toShortString() + " is out of reach";
			}
		}
		if (unfit != null) {
			if (ownFacts.add(unfit)) note("not back to its own shelter at " + held.cell().toShortString() + ": " + unfit);
			return null;
		}
		// A look round may have left the shield up: nobody walks or digs behind it.
		shieldInput.release();
		if (at != null) ownFacts.add("clearing " + at.toShortString());
		if (at != null && !inside) {
			pocketClear.clear();
			if (stand == null) pocketClear.add(at);
			pocketStep = stand;
			phase = Phase.UNBOX;
			note((stand == null ? "clearing the way into its own shelter at " : "walking up to the block in its own shelter's way in at ") + at.toShortString());
			return unboxPocket(player, now);
		}
		home = held;
		cell = held.cell();
		opening = held.opening();
		mouth = held.mouth();
		startedShielded |= held.shielded();
		triedSites.add(cell);
		blockItem = roofing.blockItem(player);
		recess.clear();
		note("going back to its own shelter at " + cell.toShortString());
		if (inside) {
			for (BlockPos block : List.of(cell.above(), cell)) if (known(player, block, state -> !state.getCollisionShape(player.level(), block).isEmpty())) recess.add(block);
			phase = Phase.CARVE;
			return carveSite(player, now);
		}
		phase = Phase.WALK;
		return walkToSite(player, now);
	}

	/** Why the own shelter is no shelter to walk back to, by what the body knows of it; a cell it has forgotten counts as it was left. */
	private String ownUnfit(ServerPlayer player, Own own) {
		if (own.usedUp() != null) return "used up: " + own.usedUp();
		Held held = own.at();
		if (Math.sqrt(player.blockPosition().distSqr(held.cell())) > OWN_SHELTER_WALK) return String.format(Locale.ROOT, "more than %.0f blocks away", OWN_SHELTER_WALK);
		BlockPos doorway = held.cell().relative(held.opening()), turn = doorway.relative(held.mouth());
		for (BlockPos at : List.of(held.cell(), doorway, turn)) {
			if (known(player, at.below(), state -> !state.isCollisionShapeFullBlock(player.level(), at.below()))) return "no floor at " + at.below().toShortString();
			for (BlockPos space : List.of(at, at.above()))
				if (known(player, space, state -> !state.getFluidState().isEmpty())) return "lava or water at " + space.toShortString();
		}
		int missing = 0;
		for (BlockPos at : ownWalls(held)) if (known(player, at, state -> !state.isCollisionShapeFullBlock(player.level(), at))) missing++;
		if (missing == 0) return null;
		String item = roofing.blockItem(player);
		int carried = item == null ? 0 : ServerFightUntilController.count(player, BuiltInRegistries.ITEM.getValue(Identifier.parse(item)));
		return carried >= missing ? null : missing + " wall blocks missing, carries " + carried;
	}

	/** The walls and roof of a finished shelter, those of its turn included. */
	private static List<BlockPos> ownWalls(Held held) {
		List<BlockPos> walls = new ArrayList<>(shelterCells(held.cell(), held.opening()));
		for (ServerShelterController.Cell wall : ServerShelterController.turnWalls(held.cell().relative(held.opening()), held.opening(), held.mouth())) walls.add(wall.at());
		return walls;
	}

	/** What opening a doorway in cover, digging out of a pocket or through a barrier leaves standing: its own finished shelter here, while that is still good. */
	private Set<BlockPos> keptWalls(ServerPlayer player) {
		Own own = OWN_SHELTER.get(player.getUUID());
		return own == null || !own.at().spawner().equals(spawner) || ownUnfit(player, own) != null ? Set.of() : Set.copyOf(ownWalls(own.at()));
	}

	private boolean keeps(Set<BlockPos> kept, BlockPos at) {
		if (!kept.contains(at)) return false;
		keptWall = at;
		return true;
	}

	/**
	 * On top of the block in its own doorway (a workbench) the body is in the line of fire, and its cell is one step down:
	 * it drops in first and mines the block from there, instead of mining under itself or walling in up here.
	 */
	private boolean dropsIntoOwnCell(ServerPlayer player) {
		if (droppingIn) { droppingIn = false; shieldInput.release(); }
		if (phase != Phase.SITE && phase != Phase.UNBOX || emergency != null || !player.onGround() || dropInTicks >= DROP_IN_TICKS || !triedSites.isEmpty()) return false;
		Own own = SpawnerHold.KILL_BOX && ownShelterOn() ? OWN_SHELTER.get(player.getUUID()) : null;
		if (own == null) return false;
		BlockPos home = own.at().cell(), doorway = home.relative(own.at().opening()), feet = player.blockPosition();
		if (!feet.equals(doorway.above()) && !feet.equals(home.above()) || blocked(player, doorway) == null || blocked(player, home) != null
				|| ownShelterAt(player, home) == null) return false;
		if (dropInTicks++ == 0) {
			if (work != null) { work.cancel(player); work = null; }
			cancelWalk(player);
			pocketClear.clear();
			pocketStep = null;
			phase = Phase.SITE;
			siteLooks = 0;
			ownFacts.add("dropped in over " + doorway.toShortString());
			note("dropping into its own shelter over the block in the doorway");
		}
		droppingIn = true;
		double dx = home.getX() + 0.5D - player.getX(), dz = home.getZ() + 0.5D - player.getZ();
		shieldInput.apply(player, new AgentInputState(1.0F, 0.0F, false, false, false, false, false, (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0D), 30.0F,
				player.getInventory().getSelectedSlot(), InteractionHand.MAIN_HAND));
		return true;
	}

	/** The finished shelter whose cell this is, when it is still good and its doorway can be opened again; null otherwise. */
	private Held ownShelterAt(ServerPlayer player, BlockPos at) {
		if (!SpawnerHold.KILL_BOX || target != null || !ownShelterOn()) return null;
		Own own = OWN_SHELTER.get(player.getUUID());
		if (own == null || !own.at().spawner().equals(spawner) || !own.at().cell().equals(at) || ownUnfit(player, own) != null) return null;
		BlockPos doorway = at.relative(own.at().opening());
		for (BlockPos block : List.of(doorway, doorway.above()))
			if (known(player, block, BlockState::hasBlockEntity) || !protection.mayModifyBlock(player, player.level(), block)) return null;
		return own.at();
	}

	private static boolean known(ServerPlayer player, BlockPos at, java.util.function.Predicate<BlockState> is) {
		BlockState state = SeenTerrain.of(player).known(at.getX(), at.getY(), at.getZ());
		return state != null && is.test(state);
	}

	/** The block known to stand at this spot's head or feet, the upper one first; null when none is known. */
	private static BlockPos blocked(ServerPlayer player, BlockPos spot) {
		for (BlockPos at : List.of(spot.above(), spot))
			if (known(player, at, state -> !state.getCollisionShape(player.level(), at).isEmpty())) return at;
		return null;
	}

	/** The first block known to stand between the body and its shelter's cell, from outside in; null when none is known. */
	private static BlockPos inTheWay(ServerPlayer player, Held held, boolean cellToo) {
		BlockPos doorway = held.cell().relative(held.opening()), turn = doorway.relative(held.mouth()), feet = player.blockPosition();
		if (feet.equals(held.cell())) return null;
		BlockPos at = feet.equals(turn) || feet.equals(doorway) ? null : blocked(player, turn);
		if (at == null && !feet.equals(doorway)) at = blocked(player, doorway);
		return at == null && cellToo ? blocked(player, held.cell()) : at;
	}

	/** On the way home a block turned up that was not known when the walk began: choose again, which clears it first. */
	private boolean homeBlocked(ServerPlayer player) {
		if (home == null || !player.onGround() || inTheWay(player, home, phase == Phase.WALK) == null) return false;
		leaveSite(player);
		return true;
	}

	/** Back to choosing with this site still open to choose. */
	private void leaveSite(ServerPlayer player) {
		triedSites.remove(cell);
		BOX_FIRE.remove(player.getUUID());
		cancelParts(player);
		recess.clear();
		home = null;
		cell = null;
		mouth = null;
		sealed = false;
		partlySealed = false;
		reopening = false;
		phase = Phase.SITE;
		siteLooks = 0;
	}

	/** Its last fight there ended badly: not a shelter to walk back to. With no cell yet, the order was on its way to one here. */
	private void useUpOwnShelter(ServerPlayer player, String why) {
		OWN_SHELTER.computeIfPresent(player.getUUID(), (id, own) -> own.at().spawner().equals(spawner) && own.usedUp() == null
				&& (cell == null || own.at().cell().equals(cell)) ? new Own(own.at(), why) : own);
	}

	/** The way out round the corner is blocked, though the doorway itself is open: no blaze can be seen or hit from inside. */
	private boolean mouthShut(ServerPlayer player) {
		return SpawnerHold.KILL_BOX && target == null && mouth != null && !mouthTried && player.level().getGameTime() >= mouthRetryTick && rodExitStarted < 0L
				&& ownShelterOn() && (killBox == null || !killBox.pickingUp()) && !doorwayClosed(player, cell, opening, false)
				&& blocked(player, cell.relative(opening).relative(mouth)) != null;
	}

	/**
	 * Steps into the doorway and mines the way out open. A break that fails is tried again, {@link #MOUTH_TRIES} times an
	 * order; what will not open leaves the hold as it was.
	 */
	private TickResult openMouth(ServerPlayer player, long now, long elapsed) {
		mouthWorked = true;
		mouthPunch = false;
		cancelWalk(player);
		BlockPos doorway = cell.relative(opening), turn = doorway.relative(mouth);
		if (mouthWork == null && !player.blockPosition().equals(doorway)) {
			if (mouthWalk == null) mouthWalk = new ServerNavigationController(Vec3.atBottomCenterOf(doorway), 0.3D, false, now, 6_000L, false);
			TickResult walked = mouthWalk.tick(player, now);
			if (walked.state() == State.RUNNING) return TickResult.running(progress(player));
			cancelMouthWalk(player);
			return walked.state() == State.SUCCEEDED && player.blockPosition().equals(doorway) ? TickResult.running(progress(player))
					: mouthFailed(player, "walk " + walked.reasonCode());
		}
		cancelMouthWalk(player);
		if (mouthWork == null) {
			// Fire on the lower block hides it. The cell cannot reach round the corner to put that out; the doorway can.
			boolean burning = TravelBuilder.fire(player.level().getBlockState(turn.above()));
			if (!burning) mouthFireTicks = 0;
			else if (mouthFireTicks++ < FIRE_TICKS && protection.mayModifyBlock(player, player.level(), turn.above())) {
				punch(player, turn.above(), mouthFireTicks);
				mouthPunch = true;
				return TickResult.running(progress(player));
			}
			fireInput.release();
			BlockPos at = player.level().getBlockState(turn.above()).getCollisionShape(player.level(), turn.above()).isEmpty() ? turn : turn.above();
			if (player.level().getBlockState(at).hasBlockEntity()) return mouthStaysShut(player, "a block that holds things");
			if (!protection.mayModifyBlock(player, player.level(), at)) return mouthStaysShut(player, "protected");
			if (!ServerLookController.turnToward(player, Vec3.atCenterOf(at))) return TickResult.running(progress(player));
			try { mouthWork = roofing.clear(player, at, REOPEN_MS); }
			catch (AgentDomainException refused) { return mouthFailed(player, refused.code()); }
			if (mouthWork == null) return mouthStaysShut(player, "no way to mine it");
		}
		TickResult mined = mouthWork.tick(player, now);
		if (mined.state() == State.RUNNING) return TickResult.running(progress(player));
		mouthWork.cancel(player);
		mouthWork = null;
		if (mined.state() != State.SUCCEEDED) return mouthFailed(player, mined.reasonCode());
		if (!doorwayClosed(player, doorway, mouth, false)) {
			// Shut in, there was nothing to see: the quiet count starts now.
			lastBoxContactMs = elapsed;
			lastBlazeMs = elapsed;
			mouthFacts.add("opened");
			note("opened its blocked way out at " + turn.toShortString());
		}
		return TickResult.running(progress(player));
	}

	private TickResult mouthFailed(ServerPlayer player, String why) {
		if (++mouthFails >= MOUTH_TRIES) return mouthStaysShut(player, why);
		mouthRetryTick = player.level().getGameTime() + MOUTH_RETRY_TICKS;
		mouthFireTicks = 0;
		mouthFacts.add(why + ", again");
		return TickResult.running(progress(player));
	}

	private TickResult mouthStaysShut(ServerPlayer player, String why) {
		mouthTried = true;
		mouthFacts.add(why);
		note("its way out stays blocked: " + why);
		return TickResult.running(progress(player));
	}

	private void cancelMouthWalk(ServerPlayer player) {
		if (mouthWalk != null) { mouthWalk.cancel(player); mouthWalk = null; }
	}

	private void dropMouthWork(ServerPlayer player) {
		if (mouthWork != null) { mouthWork.cancel(player); mouthWork = null; }
		cancelMouthWalk(player);
		if (mouthPunch && fireTicks == 0) fireInput.release();
		mouthPunch = false;
	}

	private double boxSiteScore(ServerPlayer player, SeenTerrain.Reader<BlockState> seen, BlockPos center, Direction door, double horizontal) {
		BlockPos doorway = center.relative(door);
		if (!siteStandable(player, seen, doorway) || !broadFooting(player, seen, doorway, door)) return Double.POSITIVE_INFINITY;
		if (!spawnerLine(player, doorway)) return Double.POSITIVE_INFINITY;
		Vec3 back = SpawnerKillBox.hidePosition(center, door);
		if (back.subtract(Vec3.atCenterOf(spawner)).horizontalDistance() < SpawnerHold.BOX_MIN) return Double.POSITIVE_INFINITY;
		if (!solid(player, seen, center.below()) && !(player.onGround() && center.equals(player.blockPosition())
				&& player.level().getBlockState(center.below()).isCollisionShapeFullBlock(player.level(), center.below()))) return Double.POSITIVE_INFINITY;
		int digging = 0;
		double firePenalty = (!open(player, seen, doorway) || !open(player, seen, doorway.above())) ? 2.0D : 0.0D;
		for (BlockPos at : List.of(center, center.above())) {
			if (siteOpen(player, seen, at)) {
				if (!open(player, seen, at)) firePenalty += 2.0D;
				continue;
			}
			BlockState block = seen.known(at.getX(), at.getY(), at.getZ());
			if (block == null || !carveable(block) || !protection.mayModifyBlock(player, player.level(), at)) return Double.POSITIVE_INFINITY;
			digging++;
		}
		int needed = 0;
		for (BlockPos at : shelterCells(center, door)) {
			if (solid(player, seen, at)) continue;
			BlockState block = seen.known(at.getX(), at.getY(), at.getZ());
			if (block != null && !block.getFluidState().isEmpty() || !protection.mayModifyBlock(player, player.level(), at)) return Double.POSITIVE_INFINITY;
			if (at.getY() == center.getY() && !solid(player, seen, at.below())) {
				var support = ServerShelterController.support(center, at, p -> solid(player, seen, p) ? ServerShelterController.Seen.SOLID
						: siteOpen(player, seen, p) ? ServerShelterController.Seen.OPEN : ServerShelterController.Seen.UNKNOWN);
				if (support.isEmpty()) return Double.POSITIVE_INFINITY;
				needed += support.size();
			}
			needed++;
		}
		int forward = (spawner.getX() - center.getX()) * door.getStepX() + (spawner.getZ() - center.getZ()) * door.getStepZ();
		Direction side = door.getClockWise();
		int sideways = Math.abs((spawner.getX() - center.getX()) * side.getStepX() + (spawner.getZ() - center.getZ()) * side.getStepZ());
		if (forward < 0) return Double.POSITIVE_INFINITY;
		// With an angled approach the doorway gives the blaze a view at the threshold and the side wall breaks it on retreat.
		int dy = center.getY() - spawner.getY();
		return 2.0D * Math.abs(horizontal - 3.5D) + 0.25D * Math.sqrt(center.distSqr(player.blockPosition()))
				+ 4.0D * Math.abs(dy) + 0.45D * needed + 0.9D * digging + firePenalty + Math.abs(Math.atan2(sideways, forward) - Math.PI / 4.0D);
	}

	private boolean spawnerLine(ServerPlayer player, BlockPos at) {
		Vec3 eye = Vec3.atBottomCenterOf(at).add(0.0D, 1.62D, 0.0D);
		for (BlockPos aim : new BlockPos[] {spawner, spawner.above()}) {
			var hit = player.level().clip(new ClipContext(eye, Vec3.atCenterOf(aim), ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, player));
			if (hit.getType() == HitResult.Type.MISS || hit instanceof net.minecraft.world.phys.BlockHitResult block && block.getBlockPos().equals(spawner))
				return true;
		}
		return false;
	}

	private static boolean carveable(BlockState block) {
		return block.is(Blocks.NETHERRACK) || block.is(Blocks.NETHER_BRICKS) || block.is(Blocks.NETHER_BRICK_FENCE)
				|| block.is(Blocks.BASALT) || block.is(Blocks.BLACKSTONE)
				|| block.is(Blocks.COBBLESTONE) || block.is(Blocks.COBBLED_DEEPSLATE) || block.is(Blocks.DIRT);
	}

	/** Emergency cover boxed the body in beside the spawner: adopt this cell and mine a doorway toward the spawner. */
	private TickResult adoptBoxedCell(ServerPlayer player, SeenTerrain.Reader<BlockState> seen, Set<BlockPos> deck, Set<BlockPos> kept, long now) {
		BlockPos feet = player.blockPosition();
		if (deck.size() > 2 || triedSites.contains(feet) || !player.onGround()) return null;
		int dx = feet.getX() - spawner.getX(), dy = feet.getY() - spawner.getY(), dz = feet.getZ() - spawner.getZ();
		if (!SpawnerHold.boxInRange(Math.hypot(dx, dz), dy) || Math.abs(dy) > 1 || Math.hypot(dx, dz) > 6.0D) return null;
		if (!solid(player, seen, feet.below()) && !player.level().getBlockState(feet.below()).isCollisionShapeFullBlock(player.level(), feet.below())) return null;
		Direction bestDir = null;
		int bestScore = Integer.MIN_VALUE;
		for (Direction dir : Direction.Plane.HORIZONTAL) {
			BlockPos doorway = feet.relative(dir);
			if (doorway.equals(spawner) || doorway.above().equals(spawner)) continue;
			boolean blocked = false;
			boolean ok = true;
			for (BlockPos at : List.of(doorway, doorway.above())) {
				if (open(player, seen, at)) continue;
				BlockState state = seen.known(at.getX(), at.getY(), at.getZ());
				if (state == null || !carveable(state) || !protection.mayModifyBlock(player, player.level(), at) || keeps(kept, at)) { ok = false; break; }
				blocked = true;
			}
			if (!ok || !blocked) continue;
			int toward = (spawner.getX() - feet.getX()) * dir.getStepX() + (spawner.getZ() - feet.getZ()) * dir.getStepZ();
			int score = (solid(player, seen, doorway.below()) ? 100 : 0) + (toward > 0 ? 20 : toward == 0 ? 5 : -10);
			if (score > bestScore) { bestScore = score; bestDir = dir; }
		}
		if (bestDir == null) return null;
		cell = feet;
		opening = bestDir;
		mouth = null;
		triedSites.add(cell);
		blockItem = roofing.blockItem(player);
		note("boxed in by cover at " + cell.toShortString() + "; adopting cell and opening " + opening.getSerializedName() + " doorway");
		boolean hasRoof = solid(player, seen, cell.above(2));
		if (!hasRoof && blockItem != null) {
			phase = Phase.BUILD;
			return build(player, now);
		}
		sealed = true;
		reopening = true;
		return enterHold(player);
	}

	/**
	 * Out of a pocket, or through a barrier. With its surroundings forgotten, its own shelter looks like a pocket: its walls
	 * and roof are left alone, unless the body is shut in and nothing else can be dug.
	 */
	private TickResult digOut(ServerPlayer player, SeenTerrain.Reader<BlockState> seen, Set<BlockPos> deck, Set<BlockPos> kept, boolean aboveRim, long now) {
		TickResult out = breakOutOfPocket(player, seen, deck, kept, now);
		if (out == null && !aboveRim) out = breachSpawnerBarrier(player, seen, kept, now);
		if (keptWall == null) return out;
		if (out != null || !shutIn(player, seen, kept)) {
			String left = "not dug through at " + keptWall.toShortString();
			if (ownFacts.add(left)) note("its own shelter is " + left);
			return out;
		}
		out = adoptBoxedCell(player, seen, deck, Set.of(), now);
		if (out == null) out = breakOutOfPocket(player, seen, deck, Set.of(), now);
		return out != null ? out : breachSpawnerBarrier(player, seen, Set.of(), now);
	}

	/**
	 * Without digging the body can only get to a few spots, all of them known. A spot it has not seen may be the way out; a
	 * wall of its own that it has forgotten counts as it was left.
	 */
	private static boolean shutIn(ServerPlayer player, SeenTerrain.Reader<BlockState> seen, Set<BlockPos> kept) {
		Set<BlockPos> spots = new java.util.HashSet<>(Set.of(player.blockPosition()));
		var queue = new java.util.ArrayDeque<>(spots);
		java.util.function.Predicate<BlockPos> shut = at -> seen.known(at.getX(), at.getY(), at.getZ()) == null ? kept.contains(at) : !siteOpen(player, seen, at);
		while (!queue.isEmpty()) {
			BlockPos from = queue.remove();
			// Under a ceiling one block up the body lies down, and can crawl on through gaps as low.
			boolean low = shut.test(from.above());
			for (Direction side : Direction.Plane.HORIZONTAL) {
				BlockPos next = from.relative(side);
				BlockState there = seen.known(next.getX(), next.getY(), next.getZ());
				if (there == null && !kept.contains(next)) return false;
				if (shut.test(next) || !low && shut.test(next.above())) {
					// Up a step, over nothing taller than a block.
					if (low || there != null && there.getCollisionShape(player.level(), next).max(Direction.Axis.Y) > 1.0D
							|| shut.test(from.above(2)) || shut.test(next.above()) || shut.test(next.above(2))) continue;
					next = next.above();
				}
				for (int drop = 0; drop < LocalPathfinder.MAX_DROP_BLOCKS && siteOpen(player, seen, next.below()); drop++) next = next.below();
				if (siteOpen(player, seen, next.below()) || known(player, next.below(), state -> !state.getFluidState().isEmpty())) continue;
				if (!spots.add(next)) continue;
				if (spots.size() > SHUT_IN_SPOTS) return false;
				queue.add(next);
			}
		}
		return true;
	}

	/** Trapped in a tiny pocket beside the spawner: carve a two-high exit onto solid footing and step out. */
	private TickResult breakOutOfPocket(ServerPlayer player, SeenTerrain.Reader<BlockState> seen, Set<BlockPos> deck, Set<BlockPos> kept, long now) {
		BlockPos feet = player.blockPosition();
		if (approachTries >= SpawnerHold.MAX_APPROACH_TRIES || !player.onGround()) return null;
		double horiz = Math.hypot(feet.getX() - spawner.getX(), feet.getZ() - spawner.getZ());
		int dy = feet.getY() - spawner.getY();
		boolean beneathDeck = dy < -SpawnerHold.BOX_BELOW;
		if (horiz > SpawnerHold.BOX_MAX || dy < -SpawnerHold.BOX_BELOW - 1 || dy > SpawnerHold.BOX_ABOVE
				|| (beneathDeck ? horiz > 2.0D : deck.size() > 4)) return null;
		boolean canStepUp = beneathDeck && siteOpen(player, seen, feet.above(2));
		BlockPos bestAdj = null;
		double bestScore = Double.MAX_VALUE;
		for (Direction dir : Direction.Plane.HORIZONTAL) {
			BlockPos side = feet.relative(dir);
			for (int rise = canStepUp ? 1 : 0; rise >= 0; rise--) {
				BlockPos adj = side.above(rise);
				if (adj.equals(spawner) || adj.above().equals(spawner) || triedApproaches.contains(adj)) continue;
				boolean levelFloor = solid(player, seen, adj.below());
				if (!levelFloor && (beneathDeck || !solid(player, seen, adj.below(2)))) continue;
				// A sideways opening below the deck must give the body headroom to make the next step up.
				if (beneathDeck && !siteOpen(player, seen, side.above(2))) continue;
				boolean blocked = false;
				boolean ok = true;
				for (BlockPos at : List.of(adj, adj.above())) {
					if (siteOpen(player, seen, at)) continue;
					BlockState state = seen.known(at.getX(), at.getY(), at.getZ());
					if (state == null || !carveable(state) || !protection.mayModifyBlock(player, player.level(), at) || keeps(kept, at)) {
						ok = false;
						break;
					}
					blocked = true;
				}
				if (!ok || !blocked && (!beneathDeck || canStepUp && rise == 0)) continue;
				double adjHoriz = Math.hypot(adj.getX() - spawner.getX(), adj.getZ() - spawner.getZ());
				double score = Math.abs(adjHoriz - 3.5D) + (levelFloor ? 0.0D : 2.0D);
				if (beneathDeck && rise == 0) score += 4.0D;
				if (score < bestScore) { bestScore = score; bestAdj = adj; }
			}
		}
		if (bestAdj == null) return null;
		approachTries++;
		triedApproaches.add(bestAdj);
		pocketClear.clear();
		for (BlockPos at : List.of(bestAdj.above(), bestAdj)) if (!siteOpen(player, seen, at)) pocketClear.add(at);
		pocketStep = bestAdj;
		siteLooks = 0;
		phase = Phase.UNBOX;
		note((pocketClear.isEmpty() ? "moving into headroom below the spawner at "
				: "opening a passage beside the spawner at ") + bestAdj.toShortString());
		return unboxPocket(player, now);
	}

	/** A walkway stops behind a spawner balcony's 1.5-tall fence rim or a thin barrier: mine it open onto the deck. */
	private TickResult breachSpawnerBarrier(ServerPlayer player, SeenTerrain.Reader<BlockState> seen, Set<BlockPos> kept, long now) {
		BlockPos feet = player.blockPosition();
		if (approachTries >= SpawnerHold.MAX_APPROACH_TRIES || !player.onGround()) return null;
		double horiz = Math.hypot(feet.getX() - spawner.getX(), feet.getZ() - spawner.getZ());
		int dy = feet.getY() - spawner.getY();
		if (horiz > 8.0D || dy < -SpawnerHold.BOX_BELOW
				|| dy > SpawnerHold.SITE_ABOVE + LocalPathfinder.MAX_DROP_BLOCKS) return null;
		for (Direction dir : Direction.Plane.HORIZONTAL) {
			int toward = (spawner.getX() - feet.getX()) * dir.getStepX() + (spawner.getZ() - feet.getZ()) * dir.getStepZ();
			if (toward <= 0) continue;
			for (int dist = 1; dist <= 2; dist++) {
				if (dist == 2 && !siteStandable(player, seen, feet.relative(dir))) break;
				BlockPos targetPos = feet.relative(dir, dist);
				BlockPos fence = spawnerRim(player, seen, targetPos, dir);
				if (fence != null) {
					approachTries++;
					triedApproaches.add(fence);
					pocketClear.clear();
					pocketClear.add(fence);
					pocketStep = fence;
					siteLooks = 0;
					phase = Phase.UNBOX;
					shieldInput.release();
					note("breaching spawner balcony fence at " + fence.toShortString() + " to step onto the deck");
					return unboxPocket(player, now);
				}
				if (dy > SpawnerHold.BOX_ABOVE) continue;
				if (targetPos.equals(spawner) || targetPos.above().equals(spawner) || triedApproaches.contains(targetPos)) continue;
				if (!solid(player, seen, targetPos.below()) && !solid(player, seen, targetPos.below(2))) continue;
				boolean blocked = false;
				boolean ok = true;
				for (BlockPos at : List.of(targetPos, targetPos.above())) {
					if (siteOpen(player, seen, at)) continue;
					BlockState state = seen.known(at.getX(), at.getY(), at.getZ());
					boolean arch = dy > SpawnerHold.SITE_ABOVE && dist == 1
							&& solid(player, seen, targetPos.below()) && state != null && state.is(Blocks.NETHER_BRICKS);
					if (state == null || !(state.is(Blocks.NETHER_BRICK_FENCE) || state.is(Blocks.NETHERRACK)
							|| state.is(Blocks.COBBLESTONE) || state.is(Blocks.COBBLED_DEEPSLATE) || state.is(Blocks.DIRT) || arch)
							|| !protection.mayModifyBlock(player, player.level(), at)
							|| player.getEyePosition().distanceToSqr(Vec3.atCenterOf(at)) > player.blockInteractionRange() * player.blockInteractionRange()
							|| keeps(kept, at)) {
						ok = false; break;
					}
					blocked = true;
				}
				if (ok && blocked) {
					approachTries++;
					triedApproaches.add(targetPos);
					pocketClear.clear();
					for (BlockPos at : List.of(targetPos.above(), targetPos)) if (!siteOpen(player, seen, at)) pocketClear.add(at);
					pocketStep = targetPos;
					siteLooks = 0;
					phase = Phase.UNBOX;
					note("breaching spawner barrier at " + targetPos.toShortString());
					return unboxPocket(player, now);
				}
			}
		}
		return null;
	}

	/** A roof can end above the spawner's fenced rim. Only clear a lower rim with a seen, walkable landing. */
	private BlockPos spawnerRim(ServerPlayer player, SeenTerrain.Reader<BlockState> seen, BlockPos top, Direction dir) {
		for (int drop = 1; drop <= LocalPathfinder.MAX_DROP_BLOCKS; drop++) {
			if (!siteOpen(player, seen, top.below(drop - 1))) return null;
			BlockPos fence = top.below(drop);
			BlockState state = seen.known(fence.getX(), fence.getY(), fence.getZ());
			if (state == null || !state.is(Blocks.NETHER_BRICK_FENCE)) continue;
			boolean supported = drop == 1 ? hasRimSupport(player, seen, fence.below(), dir)
					: Math.abs(fence.getY() - spawner.getY()) <= 1 && solid(player, seen, fence.below());
			if (supported && !triedApproaches.contains(fence) && protection.mayModifyBlock(player, player.level(), fence)
					&& player.getEyePosition().distanceToSqr(Vec3.atCenterOf(fence)) <= player.blockInteractionRange() * player.blockInteractionRange())
				return fence;
			return null;
		}
		return null;
	}

	private static boolean hasRimSupport(ServerPlayer player, SeenTerrain.Reader<BlockState> seen, BlockPos underFence, Direction dir) {
		return solid(player, seen, underFence)
				|| solid(player, seen, underFence.relative(dir.getClockWise()))
				|| solid(player, seen, underFence.relative(dir.getCounterClockWise()));
	}

	private TickResult unboxPocket(ServerPlayer player, long now) {
		var seen = SeenTerrain.of(player);
		while (!pocketClear.isEmpty() && siteOpen(player, seen, pocketClear.peek())) {
			pocketClear.remove();
			// The block is gone before its break reported it. End that break, or it holds the attack key on for up to two
			// seconds at whatever the body looks at next, and its late success crosses off the block under it unmined.
			if (work != null) { work.cancel(player); work = null; }
		}
		BlockPos at = pocketClear.peek();
		if (at != null) {
			if (work == null) {
				if (!ServerLookController.turnToward(player, Vec3.atCenterOf(at))) return TickResult.running(progress(player));
				try { work = roofing.clear(player, at, 6_000L); }
				catch (AgentDomainException refused) {
					pocketClear.clear(); pocketStep = null; phase = Phase.SITE; siteLooks = 0;
					note("pocket carve refused: " + refused.code());
					return TickResult.running(progress(player));
				}
				if (work == null) {
					pocketClear.clear(); pocketStep = null; phase = Phase.SITE; siteLooks = 0;
					return TickResult.running(progress(player));
				}
			}
			TickResult mined = work.tick(player, now);
			if (mined.state() == State.RUNNING) return TickResult.running(progress(player));
			work.cancel(player);
			work = null;
			if (mined.state() != State.SUCCEEDED) {
				pocketClear.clear(); pocketStep = null; phase = Phase.SITE; siteLooks = 0;
				note("pocket carve " + mined.reasonCode());
				return TickResult.running(progress(player));
			}
			pocketClear.remove();
			return TickResult.running(progress(player));
		}
		if (pocketStep == null || player.blockPosition().equals(pocketStep) && player.onGround()) {
			cancelWalk(player);
			pocketStep = null;
			phase = Phase.SITE;
			siteLooks = 0;
			return chooseSite(player, now);
		}
		if (walk == null) {
			walk = new ServerNavigationController(Vec3.atBottomCenterOf(pocketStep), 0.35D, false, now, 6_000L, false);
			walk.keepsKnockbackMargin(new KnockbackHolds());
		}
		TickResult walked = walk.tick(player, now);
		if (walked.state() == State.RUNNING) return TickResult.running(progress(player));
		cancelWalk(player);
		note("pocket step " + walked.reasonCode());
		pocketStep = null;
		phase = Phase.SITE;
		siteLooks = 0;
		return TickResult.running(progress(player));
	}

	private double turnCost(ServerPlayer player, SeenTerrain.Reader<BlockState> seen, BlockPos doorway, Direction fromCell, Direction out) {
		BlockPos entrance = doorway.relative(out);
		int toward = (spawner.getX() - doorway.getX()) * out.getStepX() + (spawner.getZ() - doorway.getZ()) * out.getStepZ();
		if (toward < 0 || toward == 0 && !spawnerLine(player, entrance)
				|| !siteStandable(player, seen, entrance) || !broadFooting(player, seen, entrance, out)) return Double.POSITIVE_INFINITY;
		int blocks = 0;
		for (ServerShelterController.Cell wall : ServerShelterController.turnWalls(doorway, fromCell, out)) {
			BlockPos at = wall.at();
			if (solid(player, seen, at)) continue;
			BlockState block = seen.known(at.getX(), at.getY(), at.getZ());
			if (at.equals(spawner) || block != null && !block.getFluidState().isEmpty()
					|| at.getY() == doorway.getY() && !solid(player, seen, at.below())
					|| !protection.mayModifyBlock(player, player.level(), at)) return Double.POSITIVE_INFINITY;
			blocks++;
		}
		return blocks * 0.45D + (toward == 0 ? 0.75D : 0.0D);
	}

	static boolean broadFooting(ServerPlayer player, SeenTerrain.Reader<BlockState> seen, BlockPos at, Direction door) {
		BlockPos left = at.relative(door.getClockWise()), right = at.relative(door.getCounterClockWise());
		return (solid(player, seen, left.below()) || barrier(player, seen, left))
				&& (solid(player, seen, right.below()) || barrier(player, seen, right));
	}

	/** A seen non-fluid block with collision (walls, nether brick fences, railings) that stops knockback off a side edge. */
	static boolean barrier(ServerPlayer player, SeenTerrain.Reader<BlockState> seen, BlockPos at) {
		BlockState state = seen.known(at.getX(), at.getY(), at.getZ());
		return state != null && !state.getCollisionShape(player.level(), at).isEmpty() && state.getFluidState().isEmpty();
	}

	private TickResult carveSite(ServerPlayer player, long now) {
		if (homeBlocked(player)) return chooseSite(player, now);
		BlockPos doorway = cell.relative(opening);
		if (!player.blockPosition().equals(doorway) || !player.onGround()) return walkStep(player, Vec3.atBottomCenterOf(doorway), now, "to the recess");
		cancelWalk(player);
		BlockPos at = recess.peek();
		if (at == null) {
			phase = Phase.WALK;
			return walkToSite(player, now);
		}
		if (work == null) {
			if (!ServerLookController.turnToward(player, Vec3.atCenterOf(at))) return TickResult.running(progress(player));
			try { work = roofing.clear(player, at, 6_000L); }
			catch (AgentDomainException refused) { return carveFailed(player, at, refused.code(), refused.getMessage()); }
			if (work == null) return siteFailed(player, "no tool to carve a recess");
		}
		TickResult mined = work.tick(player, now);
		if (mined.state() == State.RUNNING) return TickResult.running(progress(player));
		work.cancel(player);
		work = null;
		if (mined.state() != State.SUCCEEDED) return carveFailed(player, at, mined.reasonCode(), mined.message());
		recess.remove();
		if (home != null && !recess.isEmpty()) ownTries.merge(recess.peek(), 1, Integer::sum);
		return TickResult.running(progress(player));
	}

	/**
	 * Its own shelter is not given up because a hit broke off clearing its cell: everything is let go, and after a short wait
	 * {@link #backToOwnShelter} looks at the shelter, the block and the way in again as if it had just come. Each block gets
	 * {@link #OWN_TRIES} goes. A new site, or a break that failed for any other reason, gets one.
	 */
	private TickResult carveFailed(ServerPlayer player, BlockPos at, String code, String message) {
		int tries = ownTries.getOrDefault(at, 0);
		if (home == null || !OWN_INTERRUPTED.contains(code) || tries >= OWN_TRIES) return siteFailed(player, "carve " + code);
		ownFacts.add("clearing " + at.toShortString() + " broken off by " + code + " (" + tries + ")");
		note("clearing " + at.toShortString() + " broken off, going again: " + message);
		leaveSite(player);
		ownRetryTick = player.level().getGameTime() + OWN_RETRY_TICKS;
		return TickResult.running(progress(player));
	}

	private BlockPos closerDeckCell(ServerPlayer player, Set<BlockPos> deck) {
		BlockPos feet = player.blockPosition();
		double currentHoriz = Math.hypot(feet.getX() - spawner.getX(), feet.getZ() - spawner.getZ());
		boolean tooClose = currentHoriz < 3.0D;
		double current = (tooClose ? Math.abs(currentHoriz - 3.5D) : Math.sqrt(feet.distSqr(spawner))) + 1.5D * Math.abs(feet.getY() - spawner.getY());
		BlockPos best = null;
		double bestScore = current - (tooClose ? 0.75D : 1.5D);
		double maxHoriz = Math.max(currentHoriz + 1.5D, 5.0D);
		for (BlockPos at : deck) {
			if (triedApproaches.stream().anyMatch(prev -> prev.distSqr(at) <= 4)) continue;
			double horizontal = Math.hypot(at.getX() - spawner.getX(), at.getZ() - spawner.getZ());
			if (horizontal < 2.0D || horizontal > maxHoriz) continue;
			double score = (tooClose ? Math.abs(horizontal - 3.5D) : Math.sqrt(at.distSqr(spawner))) + 1.5D * Math.abs(at.getY() - spawner.getY());
			if (score < bestScore) {
				bestScore = score;
				best = at;
			}
		}
		return best;
	}

	private boolean hasBoxSite(ServerPlayer player) {
		var seen = SeenTerrain.of(player);
		Set<BlockPos> deck = connectedDeck(player, seen);
		int r = SpawnerHold.BOX_MAX;
		for (int dx = -r; dx <= r; dx++) for (int dz = -r; dz <= r; dz++) for (int dy = -SpawnerHold.SITE_BELOW; dy <= SpawnerHold.SITE_ABOVE; dy++) {
			double horizontal = Math.hypot(dx, dz);
			if (!SpawnerHold.boxInRange(horizontal, dy)) continue;
			BlockPos center = spawner.offset(dx, dy, dz);
			if (triedSites.contains(center)) continue;
			for (Direction direction : Direction.Plane.HORIZONTAL) {
				if (!deck.contains(center) && !deck.contains(center.relative(direction))) continue;
				if (Double.isFinite(boxSiteScore(player, seen, center, direction, horizontal))) return true;
			}
		}
		return false;
	}

	private TickResult approach(ServerPlayer player, long now) {
		if (++approachTicks % 20 == 0 && hasBoxSite(player)) {
			cancelWalk(player);
			phase = Phase.SITE;
			siteLooks = 0;
			return chooseSite(player, now);
		}
		if (walk == null) {
			walk = new ServerNavigationController(approachGoal, approachTolerance, false, now, WALK_MS, false);
			walk.keepsKnockbackMargin(new KnockbackHolds());
			if (SpawnerHold.boxElevated(player.blockPosition().getY() - spawner.getY())
					&& player.getOffhandItem().is(net.minecraft.world.item.Items.SHIELD))
				walk.guardsWithShield(Vec3.atCenterOf(spawner.above()));
		}
		TickResult result = walk.tick(player, now);
		if (result.state() == State.RUNNING) return TickResult.running(progress(player));
		cancelWalk(player);
		note("approach " + result.reasonCode());
		phase = Phase.SITE;
		siteLooks = 0;
		return TickResult.running(progress(player));
	}

	private TickResult walkToSite(ServerPlayer player, long now) {
		if (homeBlocked(player)) return chooseSite(player, now);
		Vec3 goal = Vec3.atBottomCenterOf(cell);
		if (player.blockPosition().equals(cell) && player.onGround()) {
			cancelWalk(player);
			phase = Phase.BUILD;
			return TickResult.running(progress(player));
		}
		if (walk == null) {
			walk = new ServerNavigationController(goal, 0.3D, false, now, WALK_MS, false);
			// Keep knockback margin without forced crouch: crouched navigation refuses 1-block fortress stair drops (SNEAK_HOLDS_EDGE).
			if (SpawnerHold.KILL_BOX) walk.keepsKnockbackMargin(new KnockbackHolds());
		}
		TickResult result = walk.tick(player, now);
		if (result.state() == State.RUNNING) return TickResult.running(progress(player));
		cancelWalk(player);
		if (result.state() == State.SUCCEEDED) { phase = Phase.BUILD; return TickResult.running(progress(player)); }
		return siteFailed(player, "walk " + result.reasonCode());
	}

	private TickResult build(ServerPlayer player, long now) {
		if (work == null && blockItem == null) {
			// No blocks carried and nothing to place (chooseSite): the shelter stands; no lintel without blocks either.
			lintelTicks = 0;
			skipLintel = true;
			phase = Phase.LINTEL;
			note("the shelter already stands: no blocks placed");
			return TickResult.running(progress(player));
		}
		if (work == null) work = roofing.shelter(cell, opening, blockItem, SpawnerHold.KILL_BOX, BUILD_MS, now);
		TickResult built = work.tick(player, now);
		if (built.state() == State.RUNNING) return TickResult.running(progress(player));
		work.cancel(player);
		work = null;
		if (built.state() != State.SUCCEEDED) return siteFailed(player, "build " + built.reasonCode() + ": " + built.message());
		builds++;
		lintelTicks = 0;
		phase = Phase.LINTEL;
		// The lintel only keeps wither skeletons (2.4 tall) out and costs a walk out under fire: none in view, no lintel.
		skipLintel = !SpawnerHold.KILL_BOX && player.level().getEntitiesOfClass(LivingEntity.class, player.getBoundingBox().inflate(SpawnerHold.SCAN),
				e -> e.getType() == McEntityTypes.WITHER_SKELETON && e.isAlive() && ObservationVisibility.canSeeEntity(player, e)).isEmpty();
		if (skipLintel) note("no wither skeleton in view: no lintel");
		return TickResult.running(progress(player));
	}

	private TickResult lintel(ServerPlayer player, long now) {
		BlockPos lintel = cell.relative(opening).above(2);
		var seen = SeenTerrain.of(player);
		if (SpawnerHold.KILL_BOX && doorwayClosed(player, cell, opening, false) && player.blockPosition().equals(cell)) {
			// A boxed-in cover cell must mine its doorway open before walking outside to place a lintel.
			cancelWalk(player);
			sealed = true;
			reopening = true;
			return enterHold(player);
		}
		if (skipLintel || solid(player, seen, lintel)) {
			if (mouth != null) { cancelWalk(player); phase = Phase.ENTRY; return buildTurn(player, now); }
			Vec3 middle = Vec3.atBottomCenterOf(cell);
			if (player.blockPosition().equals(cell) && player.onGround()) { cancelWalk(player); return enterHold(player); }
			return walkStep(player, middle, now, "into the cell");
		}
		Vec3 outside = Vec3.atBottomCenterOf(cell.relative(opening, SpawnerHold.KILL_BOX ? 1 : 2));
		if (player.position().distanceTo(outside) > 0.6D) return walkStep(player, outside, now, "out to the lintel");
		cancelWalk(player);
		if (++lintelTicks > 80) return siteFailed(player, "lintel at " + lintel.toShortString() + " not placed");
		Vec3 aim;
		try { aim = roofing.aim(player, lintel, opening, blockItem); }
		catch (AgentDomainException refused) { aim = Vec3.atCenterOf(lintel); }
		if (!ServerLookController.turnToward(player, aim)) return TickResult.running(progress(player));
		try {
			String why = roofing.place(player, lintel, opening, blockItem);
			if (why != null && lintelTicks % 20 == 0) note("lintel: " + why);
		} catch (AgentDomainException refused) {
			if (lintelTicks % 20 == 0) note("lintel refused " + refused.code());
		}
		return TickResult.running(progress(player));
	}

	private TickResult buildTurn(ServerPlayer player, long now) {
		if (blockItem == null) return enterHold(player);
		if (work == null) work = roofing.shelterTurn(cell.relative(opening), opening, mouth, blockItem, BUILD_MS, now);
		if (work == null) return siteFailed(player, "the doorway turn cannot be built");
		TickResult built = work.tick(player, now);
		if (built.state() == State.RUNNING) return TickResult.running(progress(player));
		work.cancel(player);
		work = null;
		if (built.state() != State.SUCCEEDED) return siteFailed(player, "doorway turn " + built.reasonCode() + ": " + built.message());
		return enterHold(player);
	}

	private void resume(ServerPlayer player, Held held) {
		cell = held.cell();
		opening = held.opening();
		mouth = held.mouth();
		if (SpawnerHold.KILL_BOX) startedShielded |= held.shielded();
		triedSites.add(cell);
		blockItem = roofing.blockItem(player);
		if (doorwayClosed(player, cell, opening, false)) {
			// Both doorway blocks: the walled-in heal; only the sill: the shield heal, the wall-in retried, opened after.
			sealed = doorwayClosed(player, cell, opening, true);
			partlySealed = !sealed;
			// Walled in and still hurt: heal on before opening (the last call ended mid-heal).
			if (player.getHealth() < SpawnerHold.TURTLE_DONE) turtleSinceMs = Math.max(0L, lastElapsed);
			else reopening = true;
		}
		note("resumed the hold in its cell " + cell.toShortString() + (sealed || partlySealed ? ", doorway walled up" : ""));
	}

	/** fight_target form: the body stands walled up in the last hold's cell; it heals on there (true) or fights (false). */
	private boolean resumeCell(ServerPlayer player) {
		Held held = LAST_HOLD.get(player.getUUID());
		if (held == null || spawner == null || !held.spawner().equals(spawner) || !player.blockPosition().equals(held.cell())
				|| !doorwayClosed(player, held.cell(), held.opening(), false)) return false;
		resume(player, held);
		enterHold(player);
		return true;
	}

	private static boolean doorwayClosed(ServerPlayer player, BlockPos at, Direction door, boolean both) {
		BlockPos low = at.relative(door), high = low.above();
		boolean sill = !player.level().getBlockState(low).getCollisionShape(player.level(), low).isEmpty();
		boolean window = !player.level().getBlockState(high).getCollisionShape(player.level(), high).isEmpty();
		return both ? sill && window : sill || window;
	}

	private TickResult enterHold(ServerPlayer player) {
		phase = Phase.HOLD;
		if (SpawnerHold.KILL_BOX && killBox == null) killBox = new SpawnerKillBox();
		Held held = new Held(spawner, cell, opening, mouth, startedShielded);
		LAST_HOLD.put(player.getUUID(), held);
		if (SpawnerHold.KILL_BOX && mouth != null) OWN_SHELTER.put(player.getUUID(), new Own(held, null));
		if (home != null) ownFacts.add("back in it");
		home = null;
		if (SpawnerHold.KILL_BOX) BOX_FIRE.add(player.getUUID());
		lastBlazeMs = lastElapsed;
		lastBoxContactMs = lastElapsed;
		cellHealsWithoutSwing = 0;
		note("holding at " + cell.toShortString() + ", doorway " + opening.getSerializedName());
		return TickResult.running(progress(player));
	}

	private TickResult hold(ServerPlayer player, long now, long elapsed, boolean inCell, boolean withdrawing) {
		// In the doorway with a block in its cell the body cannot hide or peek: it goes in as if it came from outside, mining first.
		if (SpawnerHold.KILL_BOX && target == null && !withdrawing && player.onGround() && player.blockPosition().equals(cell.relative(opening))
				&& ownShelterOn() && blocked(player, cell) != null) {
			note("its cell is blocked at " + blocked(player, cell).toShortString());
			turtleSinceMs = -1L;
			leaveSite(player);
			return chooseSite(player, now);
		}
		boolean boxCover = SpawnerHold.KILL_BOX && boxRecovery(player);
		if (boxCover) {
			coverWanted = true;
			if (!inCell) return backToCell(player, now, "back to cover to heal, put out fire, or replace the shield");
			if (killBox != null) killBox.pause();
		}
		// A blaze in the doorway can stop the blocks being placed and keep hitting throughout a meal.
		if ((ServerFightUntilController.BLAZE_SURVIVAL || SpawnerHold.KILL_BOX) && inCell
				&& (turtleSinceMs >= 0L || eatTicks >= 0 || marginGone(player, 0.0D) || boxCover)) {
			if (killBox != null) killBox.release();
			TickResult guardingCell = defend(player, now, true);
			if (guardingCell != null) return guardingCell;
		}
		if (collector != null && collectHeldBack(player)) {
			collector.cancel(player);
			collector = null;
			returning = true;
			note("collect:false and a hostile near: back to the cell");
		}
		if (collector != null && marginGone(player, toCell(player))) {
			collector.cancel(player);
			collector = null;
			returning = true;
			turnBack(player, "a rod trip");
		}
		if (SpawnerHold.KILL_BOX && (collector != null || ledge != null)
				&& (oldestCharge(player) >= SpawnerHold.CHARGE_TICKS - SpawnerHold.SHIELD_READY_TICKS
						|| ReflexSensors.blockableShot(player, 1.0D) != null))
			return backToCell(player, now, "a volley is coming; back to cover before fetching the rod");
		if (ledge != null && collectHeldBack(player)) {
			ledge.cancel(player);
			ledge = null;
			returning = true;
			note("collect:false and a hostile near: back from the ledge to the cell");
		}
		if (ledge != null && marginGone(player, toCell(player))) {
			ledge.cancel(player);
			ledge = null;
			returning = true;
			turnBack(player, "a ledge trip");
		}
		if (ledge != null) {
			String done = ledge.tick(player, now);
			if (done == null) return TickResult.running(progress(player));
			ledge = null;
			ledgeRods += Math.max(0, ServerFightUntilController.count(player, untilItem) - heldBeforeLedge);
			note("ledge: " + done);
			returning = true;
		}
		if (collector != null || returning) return collect(player, now);
		if (inCell && !SpawnerHold.KILL_BOX) {
			TickResult punching = punchOutFire(player);
			if (punching != null) return punching;
		}
		// A shield can break while the window is being opened. Close it again before eating or handing back.
		if (SpawnerHold.KILL_BOX && inCell && shieldLost(player) && replaceShield(player)) {
			note("equipped a spare shield on returning to cover");
		}
		boolean missingShield = !SpawnerHold.KILL_BOX && ServerFightUntilController.BLAZE_SURVIVAL && inCell && shieldLost(player);
		if (missingShield && sealed && doorwayClosed(player, cell, opening, true)) {
			if (replaceShield(player)) note("equipped a spare shield while in cover");
			else if (!player.isOnFire() && !SpawnerHold.sealedHeal(player.getHealth(), turtleSinceMs, elapsed)) {
				return stop(player, TickResult.failed("BLAZE_SHIELD_NEEDED",
						"The shield broke. Equip another behind the closed doorway before opening it; " + summary(player, elapsed), progress(player)));
			}
		} else if (missingShield && reopening) {
			if (reopenWork != null) { reopenWork.cancel(player); reopenWork = null; }
			reopening = false;
			sealed = false;
			partlySealed = doorwayClosed(player, cell, opening, false);
			coverWanted = true;
			sealTried = false;
		}
		if (eatTicks >= 0) return eat(player);
		if (reopening) {
			TickResult opening = reopen(player, now);
			if (opening != null) return opening;
			// fight_target form: the doorway is open and the open fight takes over next tick (it would drop a rod trip).
			if (target != null && phase != Phase.HOLD) return TickResult.running(progress(player));
			if (SpawnerHold.KILL_BOX && phase != Phase.HOLD) return TickResult.running(progress(player));
		}
		boolean shot = ReflexSensors.blockableShot(player, 1.5D) != null;
		boolean burningInCover = (ServerFightUntilController.BLAZE_SURVIVAL || SpawnerHold.KILL_BOX) && player.isOnFire() && !HazardExits.fireResistant(player);
		boolean boxExit = SpawnerHold.KILL_BOX && withdrawing;
		boolean exitCover = boxExit && (!rodExitPrepared || rodExitAbandoned);
		if (exitCover && !rodExitAbandoned && !sealed && !partlySealed && !burningInCover
				&& player.getHealth() >= BOX_EXIT_HEALTH && player.getOffhandItem().is(net.minecraft.world.item.Items.SHIELD)) {
			// Already healthy, unburned, and shielded with an open doorway: attempt withdrawal directly without sealing first.
			rodExitPrepared = true;
			exitCover = false;
		}
		if (exitCover && sealed && doorwayClosed(player, cell, opening, true) && !burningInCover && player.getHealth() >= BOX_EXIT_HEALTH) {
			if (rodExitAbandoned || !player.getOffhandItem().is(net.minecraft.world.item.Items.SHIELD)) {
				note("kept the rods alive inside the sealed cell; no safe withdrawal");
				return stop(player, handBackResult(player, "UNTIL_COUNT_REACHED", elapsed));
			}
			rodExitPrepared = true;
			exitCover = false;
		}
		boolean turtling = exitCover || (sealed ? burningInCover || SpawnerHold.sealedHeal(player.getHealth(), turtleSinceMs, elapsed)
				: boxCover || missingShield || SpawnerHold.turtle(inCell, player.getHealth(), coverWanted || inCell && marginGone(player, 0.0D), turtleSinceMs, elapsed));
		if (inCell && !turtling) coverWanted = false;
		if (turtling) {
			if (killBox != null) killBox.pause();
			turtleTicks++;
			if (player.isBlocking()) blockingTicks++;
			if (player.isUsingItem()) {
				usingTicks++;
				usedInHeal.merge(player.getUsedItemHand().name().toLowerCase(Locale.ROOT) + " "
						+ BuiltInRegistries.ITEM.getKey(player.getUseItem().getItem()).getPath(), 1, Integer::sum);
			}
			if (turtleSinceMs < 0L) {
				stopEngine(player);
				turtleSinceMs = elapsed;
				turtles++;
				cellHealsWithoutSwing++;
				coverWanted = false;
				healStarts.add(String.format(Locale.ROOT, "%.1f", player.getHealth()));
				note(String.format(Locale.ROOT, "health %.1f: heal in the cell (offhand %s, main %s)", player.getHealth(),
						BuiltInRegistries.ITEM.getKey(player.getOffhandItem().getItem()).getPath(), BuiltInRegistries.ITEM.getKey(player.getMainHandItem().getItem()).getPath()));
				sealTried = false;
			}
			// Walled in or behind the shield, the body is not watching for blazes: the spawner is not quiet for that.
			lastBlazeMs = elapsed;
			lastBoxContactMs = elapsed;
			if (!sealed && !sealTried && player.level().getGameTime() >= sealRetryTick) {
				sealTried = true;
				int carried = blockItem == null ? 0 : ServerFightUntilController.count(player, BuiltInRegistries.ITEM.getValue(Identifier.parse(blockItem)));
				if (carried >= 2) {
					shieldInput.release();
					sealWork = roofing.seal(cell, opening, blockItem, SEAL_MS, now);
					seals++;
				}
			}
			if (sealWork != null) {
				TickResult built = sealWork.tick(player, now);
				if (built.state() == State.RUNNING) return TickResult.running(progress(player));
				sealWork.cancel(player);
				sealWork = null;
				// Only the sill placed: mined open after the heal, which stays the shield heal while the wall-in is retried.
				BlockPos doorway = cell.relative(opening);
				boolean partly = !player.level().getBlockState(doorway).getCollisionShape(player.level(), doorway).isEmpty()
						|| !player.level().getBlockState(doorway.above()).getCollisionShape(player.level(), doorway.above()).isEmpty();
				sealed = built.state() == State.SUCCEEDED;
				partlySealed = !sealed && partly;
				note(built.state() == State.SUCCEEDED ? "walled the doorway up to heal" : "walling the doorway up failed: " + built.reasonCode() + (partly ? " (part placed)" : ""));
				// A blaze in the doorway blocks the wall: try again in a second (the shield heal holds meanwhile).
				if (!sealed) { sealTried = false; sealRetryTick = player.level().getGameTime() + 20L; }
			}
			int food = foodSlot(player);
			if (sealed ? food >= 0 && player.getFoodData().getFoodLevel() < 20
					: SpawnerHold.healBite(player.getFoodData().getFoodLevel(), biteSafe(player), food >= 0)) {
				shieldInput.release();
				startEat(player, food);
				return eat(player);
			}
			if (sealed) {
				shieldInput.release();
				return TickResult.running(progress(player));
			}
			shieldUp(player);
			var inputs = dev.agaminggod.mineagen.server.runtime.input.AgentInputRuntime.controller(player);
			var agentId = dev.agaminggod.mineagen.server.runtime.input.AgentInputRuntime.requireAgentId(player);
			String winner = inputs.currentWinner(agentId).map(l -> l.owner().name().toLowerCase(Locale.ROOT) + "/" + l.priority()).orElse("none");
			String keys = inputs.currentState(agentId).map(st -> st.use() ? "use " + st.hand().name().toLowerCase(Locale.ROOT) : "no use").orElse("no keys");
			healWinners.merge(winner + " " + keys, 1, Integer::sum);
			return TickResult.running(progress(player));
		}
		boolean finishedHealing = turtleSinceMs >= 0L;
		if (finishedHealing) {
			note(String.format(Locale.ROOT, "healed to %.1f in %.0f s", player.getHealth(), (elapsed - turtleSinceMs) / 1000.0D));
			turtleSinceMs = -1L;
			shieldInput.release();
			// Healed while the wall-in was still being placed: stop it and open whatever of the doorway it already closed.
			if (sealWork != null) { sealWork.cancel(player); sealWork = null; partlySealed = true; }
		}
		if ((finishedHealing || withdrawing) && (sealed || partlySealed)) {
			partlySealed = false;
			reopening = true;
			TickResult opening = reopen(player, now);
			if (opening != null) return opening;
			if (target != null && phase != Phase.HOLD) return TickResult.running(progress(player));
			if (SpawnerHold.KILL_BOX && phase != Phase.HOLD) return TickResult.running(progress(player));
		}
		// With the quota met, the next tick starts the exit instead of another fight from the open doorway.
		if (withdrawing) return TickResult.running(progress(player));
		boolean blazeInReach = blazeNear(player);
		int slot = foodSlot(player);
		if (inCell && SpawnerHold.shouldEat(player.getFoodData().getFoodLevel(), player.getHealth(), !shot && biteSafe(player), blazeInReach, slot >= 0)) {
			stopEngine(player);
			if (killBox != null) killBox.pause();
			startEat(player, slot);
			return eat(player);
		}
		if (inCell && !shot) {
			List<UUID> rods = collectibleRods(player);
			if (!rods.isEmpty()) {
				stopEngine(player);
				if (killBox != null) killBox.pause();
				tripRods = rods;
				collector = new KillDropCollector(rods, protection::mayTakeEntity, now, COLLECT_MS).makingRoom(protection::mayDropItem);
				trips++;
				return collect(player, now);
			}
			for (UUID id : ledgeRods(player)) {
				ledgeTried.add(id);
				LedgeFetch trip = LedgeFetch.plan(player, id, untilItem, Vec3.atBottomCenterOf(cell),
						(body, at) -> protection.mayModifyBlock(body, (net.minecraft.server.level.ServerLevel) body.level(), at),
						ServerFightUntilController.count(player, untilItem), now);
				if (trip == null) {
					if (LedgeFetch.waiting) ledgeTried.remove(id);
					else note("ledge: no trip for " + id + ": " + LedgeFetch.refusal);
					continue;
				}
				stopEngine(player);
				if (killBox != null) killBox.pause();
				ledge = trip;
				ledgeTrips++;
				heldBeforeLedge = ServerFightUntilController.count(player, untilItem);
				return TickResult.running(progress(player));
			}
		}
		// Also while its break still runs with the way already open: openMouth ends it and lets the attack key go.
		if (mouthWork != null || mouthShut(player)) {
			if (killBox != null) killBox.pause();
			return openMouth(player, now, elapsed);
		}
		if (SpawnerHold.KILL_BOX) {
			if (killBox == null) killBox = new SpawnerKillBox();
			shieldInput.release();
			if (!killBox.tick(player, cell, opening, mouth, spawner, target, untilItem, !collectHeldBack(player), protection, chargedSince)) {
				killBox.pause();
				return backToCell(player, now, "returning to the doorway along known footing");
			}
			return TickResult.running(progress(player));
		}
		outOfCellTicks = inCell ? 0 : outOfCellTicks + 1;
		boolean marginOut = !inCell && marginGone(player, toCell(player));
		if (!SpawnerHold.OPEN_FIGHT && outOfCellTicks > OUT_OF_CELL_TICKS || marginOut) {
			if (marginOut) turnBack(player, "the open fight");
			stopEngine(player);
			returning = true;
			return collect(player, now);
		}
		if (engine == null) {
			engine = new ServerFightUntilController(player, engineArguments(elapsed), protection, now, "fight_until", null, null)
					.spawnerHandlesRecovery();
			engineRuns++;
		}
		TickResult result = engine.tick(player, now);
		if (result.state() == State.RUNNING) return TickResult.running(progress(player));
		engine.cancel(player);
		engine = null;
		engineEnds.merge(result.reasonCode(), 1, Integer::sum);
		note("engine " + result.reasonCode() + ": " + result.message().substring(0, Math.min(240, result.message().length())));
		String stop = SpawnerHold.engineEnd(result.reasonCode());
		// The fight_target form's timeout is its own (the check at the top of tick), not the engine's code.
		if (target != null && "FIGHT_UNTIL_TIMED_OUT".equals(stop)) return TickResult.running(progress(player));
		if (stop != null) return stop(player, handBackResult(player, stop, elapsed));
		return TickResult.running(progress(player));
	}

	private JsonObject engineArguments(long elapsed) {
		JsonObject args = model.deepCopy();
		args.remove("roof");
		args.addProperty("x", cell.getX() + 0.5D);
		args.addProperty("y", cell.getY());
		args.addProperty("z", cell.getZ() + 0.5D);
		// Open fight (SpawnerHold.OPEN_FIGHT): the model's own fight while healthy; the cell is where the body heals.
		if (!SpawnerHold.OPEN_FIGHT) {
			args.addProperty("pursue", false);
			args.addProperty("collect", false);
		}
		// The hold answers low health itself (walled in below TURTLE_HEALTH): the engine's bailout stays under it, or the
		// engine would retreat out of the cell and repeat.
		float flee = model.has("fleeAtHealth") ? model.get("fleeAtHealth").getAsFloat() : ServerFightUntilController.DEFAULT_FLEE_AT_HEALTH;
		args.addProperty("fleeAtHealth", Math.min(flee, SpawnerHold.TURTLE_HEALTH - 1.0F));
		if (!args.has("continueWithAttackers")) args.addProperty("continueWithAttackers", true);
		if (!args.has("radius") || args.get("radius").getAsDouble() < SpawnerHold.SITE_MAX + 8.0D) args.addProperty("radius", SpawnerHold.SITE_MAX + 8.0D);
		args.addProperty("timeoutMs", Math.max(1_000L, timeoutMs - elapsed));
		return args;
	}

	private boolean shieldLost(ServerPlayer player) {
		return startedShielded && (SpawnerHold.KILL_BOX ? !player.getOffhandItem().is(net.minecraft.world.item.Items.SHIELD) : player.getOffhandItem().isEmpty());
	}

	private TickResult backToCell(ServerPlayer player, long now, String why) {
		if (!returning || collector != null || ledge != null) {
			cancelParts(player);
			returning = true;
			note(why);
		}
		return collect(player, now);
	}

	private TickResult collect(ServerPlayer player, long now) {
		if (collector != null) {
			String done = collector.tick(player, now);
			if (done == null) return TickResult.running(progress(player));
			collector = null;
			// The rods the finished trip went for: one it could not reach is not offered again (picked-up ones are gone).
			floorTried.addAll(tripRods);
			tripRods = List.of();
			note("collect: " + done);
			returning = true;
		}
		Vec3 middle = Vec3.atBottomCenterOf(cell);
		if (player.blockPosition().equals(cell) && player.onGround()) {
			cancelWalk(player);
			if (killBox != null) killBox.release();
			returning = false;
			outOfCellTicks = 0;
			return TickResult.running(progress(player));
		}
		if (SpawnerHold.KILL_BOX && returning && (defend != null || player.level().getGameTime() - lastLossTick <= 10L)) {
			TickResult defendingReturn = defend(player, now, true);
			if (defendingReturn != null) return defendingReturn;
		}
		if (killBox != null && killBox.retreat(player, cell, opening, mouth)) {
			cancelWalk(player);
			return TickResult.running(progress(player));
		}
		if (walk == null) {
			walk = new ServerNavigationController(middle, 0.3D, false, now, WALK_MS, false);
			if (rodExitAbandoned) walk.seenRouteOnly().guardsWithShield(Vec3.atCenterOf(spawner));
		}
		TickResult result = walk.tick(player, now);
		if (result.state() == State.RUNNING) return TickResult.running(progress(player));
		cancelWalk(player);
		if (result.state() != State.SUCCEEDED) note("walk back " + result.reasonCode());
		returning = false;
		if (!player.blockPosition().equals(cell)) {
			// The cell could not be walked back into: choose a new site (it counts toward SPAWNER_UNREACHABLE).
			return siteFailed(player, "walk back " + result.reasonCode());
		}
		return TickResult.running(progress(player));
	}

	/**
	 * Fire in the cell is punched out: the engine's fire step is off under pursue:false and the cell is where the body
	 * heals.
	 */
	private TickResult punchOutFire(ServerPlayer player) {
		BlockPos flame = null;
		BlockPos doorway = cell.relative(opening);
		BlockPos apron = doorway.relative(mouth == null ? opening : mouth);
		List<BlockPos> fireCells = SpawnerHold.KILL_BOX ? List.of(cell, cell.above(), doorway, doorway.above(), apron, apron.above())
				: List.of(cell, cell.above());
		for (BlockPos at : fireCells)
			if (TravelBuilder.fire(player.level().getBlockState(at)) && protection.mayModifyBlock(player, player.level(), at)
					&& (!SpawnerHold.KILL_BOX || at.equals(player.blockPosition()) || at.equals(player.blockPosition().above())
							|| dev.agaminggod.mineagen.server.runtime.TargetSightline.block(player.level(),
									net.minecraft.world.phys.shapes.CollisionContext.of(player), player.getEyePosition(), at,
									player.blockInteractionRange(), null) != null)) { flame = at; break; }
		if (flame == null) {
			fireTicks = 0;
			fireInput.release();
			return null;
		}
		if (fireTicks == 0) {
			stopEngine(player);
			if (killBox != null) {
				if (killBox.pickingUp()) returning = true;
				killBox.pause();
				cancelWalk(player);
				if (collector != null) { collector.cancel(player); collector = null; returning = true; }
				if (ledge != null) { ledge.cancel(player); ledge = null; returning = true; }
				if (sealWork != null) {
					sealWork.cancel(player);
					sealWork = null;
					sealTried = false;
					partlySealed = doorwayClosed(player, cell, opening, false);
				}
			}
			if (reopenWork != null) {
				reopenWork.cancel(player);
				reopenWork = null;
			}
			shieldInput.release();
			eatTicks = -1;
			eatInput.release();
			firesPunched++;
		}
		if (++fireTicks > FIRE_TICKS) {
			if (fireTicks == FIRE_TICKS + 1) note("fire at " + flame.toShortString() + " not put out");
			BOX_FIRE.remove(player.getUUID());
			fireInput.release();
			return null;
		}
		punch(player, flame, fireTicks);
		return TickResult.running(progress(player));
	}

	private void punch(ServerPlayer player, BlockPos flame, int ticks) {
		float[] look = TravelBuilder.lookAt(player.getEyePosition(), new Vec3(flame.getX() + 0.5D, flame.getY() + 0.03D, flame.getZ() + 0.5D));
		var hit = TravelBuilder.crosshair(player);
		boolean aimed = hit != null && hit.getBlockPos().equals(flame);
		fireInput.apply(player, new AgentInputState(0.0F, 0.0F, false, false, false, aimed && ticks % 2 == 0, false, look[0], look[1],
				player.getInventory().getSelectedSlot(), InteractionHand.MAIN_HAND));
	}

	private void shieldUp(ServerPlayer player) {
		shieldAsks++;
		Vec3 eye = player.getEyePosition();
		Vec3 toward = Vec3.atCenterOf(cell.relative(opening, 3)).add(0.0D, 0.6D, 0.0D);
		double best = Double.MAX_VALUE;
		boolean chargedFound = false;
		for (LivingEntity blaze : player.level().getEntitiesOfClass(LivingEntity.class, player.getBoundingBox().inflate(SpawnerHold.SCAN),
				e -> e.getType() == McEntityTypes.BLAZE && e.isAlive())) {
			// A charged blaze with a line to the body fires next: face it first, else the nearest one in view.
			boolean charged = chargedSince.containsKey(blaze.getUUID()) && blaze.hasLineOfSight(player);
			if (!charged && (chargedFound || !ObservationVisibility.canSeeEntity(player, blaze))) continue;
			double d = blaze.distanceToSqr(player);
			if (charged && !chargedFound) { chargedFound = true; best = Double.MAX_VALUE; }
			if (d < best) { best = d; toward = blaze.getEyePosition(); }
		}
		Vec3 delta = toward.subtract(eye);
		float yaw = (float) (Math.toDegrees(Math.atan2(delta.z, delta.x)) - 90.0D);
		float pitch = (float) -Math.toDegrees(Math.atan2(delta.y, Math.hypot(delta.x, delta.z)));
		shieldInput.apply(player, new AgentInputState(0.0F, 0.0F, false, false, false, false, true, yaw, pitch,
				player.getInventory().getSelectedSlot(), InteractionHand.OFF_HAND));
	}

	/** A blaze targeting the body can hit it in melee now ({@link SpawnerHold#MELEE_BLAZE}): no wall-in starts. */
	private boolean blazeInMelee(ServerPlayer player) {
		double reach = SpawnerHold.MELEE_BLAZE * SpawnerHold.MELEE_BLAZE;
		for (LivingEntity mob : player.level().getEntitiesOfClass(LivingEntity.class, player.getBoundingBox().inflate(SpawnerHold.MELEE_BLAZE),
				e -> e.getType() == McEntityTypes.BLAZE && e instanceof net.minecraft.world.entity.Mob m && m.getTarget() == player
						&& e.isAlive() && !e.isDeadOrDying())) {
			if (mob.distanceToSqr(player) > reach || !mob.hasLineOfSight(player)) continue;
			if (marginGone(player, 0.0D) && canWallIn(player)) { meleeHeldTicks++; meleeHeldPart = true; meleeHeldTick = player.level().getGameTime(); }
			return true;
		}
		return false;
	}

	/** A wall-in is still possible this call (blocks and tries left), whatever the footing this tick. */
	private boolean wallInLeft(ServerPlayer player) {
		if (spawner == null || emergencyFails >= EMERGENCY_TRIES) return false;
		String item = roofing.blockItem(player);
		return item != null && ServerFightUntilController.count(player, BuiltInRegistries.ITEM.getValue(Identifier.parse(item))) >= 10;
	}

	private boolean canWallIn(ServerPlayer player) {
		if (spawner == null || emergencyFails >= EMERGENCY_TRIES || !player.onGround() || player.level().getGameTime() < emergencyRetryTick) return false;
		String item = roofing.blockItem(player);
		return item != null && ServerFightUntilController.count(player, BuiltInRegistries.ITEM.getValue(Identifier.parse(item))) >= 10;
	}

	private TickResult emergency(ServerPlayer player, long now, long elapsed) {
		if (emergency == null) {
			// fight_until walking to or building its cell walls in only below TURTLE_HEALTH: the margin fires at high health on
			// the deck, where a wall-in at a brink is deadly.
			boolean wallInNow = SpawnerHold.KILL_BOX ? player.getHealth() < SpawnerHold.BOX_RETREAT_HEALTH : target != null ? marginGone(player, 0.0D)
					: player.getHealth() < SpawnerHold.TURTLE_HEALTH || ServerFightUntilController.BLAZE_SURVIVAL && player.getHealth() <= fleeAtHealth;
			if (phase == Phase.HOLD || phase == Phase.SCAN || !wallInNow || !canWallIn(player) || SpawnerHold.KILL_BOX && (BrinkGuard.needsFooting(player) || blazeInMelee(player))) return null;
			String item = roofing.blockItem(player);
			cancelParts(player);
			blockItem = item;
			emergencyCell = player.blockPosition();
			emergencyHome = ownShelterAt(player, emergencyCell);
			emergencyOpening = emergencyHome != null ? emergencyHome.opening() : doorwayAt(player, emergencyCell);
			emergency = roofing.seal(emergencyCell, emergencyOpening, blockItem, SEAL_MS + 4_000L, now);
			emergencies++;
			if (player.getHealth() >= SpawnerHold.TURTLE_HEALTH) marginTurns++;
			healStarts.add(String.format(Locale.ROOT, "%.1f", player.getHealth()));
			int fire = HazardExits.fireResistant(player) ? 0 : player.getRemainingFireTicks();
			note(String.format(Locale.ROOT, "health %.1f (%.1f expected once walled in) before the cell stood: walling in at %s", player.getHealth(),
					SpawnerHold.healthAtCover(player.getHealth(), 0.0D, hitLossRecent(player), fire), emergencyCell.toShortString()));
		}
		TickResult built = emergency.tick(player, now);
		if (built.state() == State.RUNNING) return TickResult.running(progress(player));
		emergency.cancel(player);
		emergency = null;
		if (built.state() != State.SUCCEEDED) {
			emergencyFails++;
			note("walling in where it stood failed (" + emergencyFails + "): " + built.reasonCode());
			emergencyRetryTick = player.level().getGameTime() + 20L;
			if ((emergencyFails >= EMERGENCY_TRIES || !wallInLeft(player)) && doorwayClosed(player, emergencyCell, emergencyOpening, false)) {
				// Out of tries with only the sill placed: this becomes the cell and is mined open first.
				if (home != null) triedSites.remove(home.cell());
				home = null;
				cell = emergencyCell;
				opening = emergencyOpening;
				mouth = emergencyHome == null ? null : emergencyHome.mouth();
				triedSites.add(cell);
				sealed = true;
				reopening = true;
				LAST_HOLD.put(player.getUUID(), new Held(spawner, cell, opening, mouth, startedShielded));
				phase = Phase.HOLD;
				note("walling in gave up with part of the doorway placed: mining it open");
				return TickResult.running(progress(player));
			}
			return null;
		}
		// Hurt on the way home: it heals here, then goes on home.
		if (home != null) triedSites.remove(home.cell());
		home = null;
		cell = emergencyCell;
		opening = emergencyOpening;
		mouth = null;
		triedSites.add(cell);
		phase = Phase.HOLD;
		sealed = true;
		turtleSinceMs = elapsed;
		turtles++;
		if (emergencyHome != null) {
			// Hurt inside its own finished shelter: it heals there and opens that doorway again, not a second one through a wall.
			home = emergencyHome;
			mouth = home.mouth();
			note("walled in in its own shelter at " + cell.toShortString() + " to heal");
			return enterHold(player);
		}
		emergencyHold = true;
		LAST_HOLD.put(player.getUUID(), new Held(spawner, cell, opening, null, startedShielded));
		note("walled in at " + cell.toShortString() + " to heal; it is the cell now, doorway " + opening.getSerializedName());
		return TickResult.running(progress(player));
	}

	/** fight_target form: end now, or first open a walled-up doorway so the next call can see out (death and lava end at once). */
	private TickResult endTarget(ServerPlayer player, long now, TickResult end) {
		if (!(sealed || partlySealed || sealWork != null || emergency != null) || cell == null && emergencyCell == null) return stop(player, end);
		// Still hurt: the call ends walled in and heals on, since opening first would expose a hurt body at every call's end.
		if (player.getHealth() < SpawnerHold.TURTLE_DONE) {
			BlockPos at = emergency != null || cell == null ? emergencyCell : cell;
			Direction door = emergency != null || cell == null ? emergencyOpening : opening;
			if (sealWork != null) { sealWork.cancel(player); sealWork = null; }
			if (emergency != null) { emergency.cancel(player); emergency = null; }
			if (at != null && door != null && doorwayClosed(player, at, door, false)) {
			LAST_HOLD.put(player.getUUID(), new Held(spawner, at, door, at.equals(cell) ? mouth : null, startedShielded));
				return stop(player, new TickResult(end.state(), end.reasonCode(), end.message() + String.format(Locale.ROOT,
						"; still walled in at %s to heal (health %.1f), doorway %s: the next blaze fight from here heals on and opens it",
						at.toShortString(), player.getHealth(), at.relative(door).toShortString()), end.progress()));
			}
			// Nothing of the doorway placed: the body can walk out, so the call ends as it stands.
			if (cell == null || !doorwayClosed(player, cell, opening, false)) return stop(player, end);
		}
		if (sealWork != null) { sealWork.cancel(player); sealWork = null; }
		if (emergency != null) {
			emergency.cancel(player);
			emergency = null;
			cell = emergencyCell;
			opening = emergencyOpening;
			mouth = null;
		}
		sealed = true;
		reopening = true;
		pendingEnd = end;
		note("ending the call: opening the doorway first");
		return closeOut(player, now);
	}

	private TickResult closeOut(ServerPlayer player, long now) {
		TickResult opening = reopen(player, now);
		if (finished != null) return finished;
		if (opening != null && sealed) return opening;
		return stop(player, pendingEnd);
	}

	/**
	 * Toward the spawner, or beside it the side with a seen way out: solid ground under the doorway and two air blocks
	 * past it.
	 */
	private Direction doorwayAt(ServerPlayer player, BlockPos at) {
		var seen = dev.agaminggod.mineagen.server.perception.SeenTerrain.of(player);
		return SpawnerHold.doorway(at.getX(), at.getZ(), spawner.getX(), spawner.getZ(), SpawnerHold.spawnerInDoorway(at.getY(), spawner.getY()), side -> {
			// The floor under the doorway too: the step out is over it.
			BlockPos sill = at.relative(side).below();
			var under = seen.known(sill.getX(), sill.getY(), sill.getZ());
			if (under == null || !under.getFluidState().isEmpty() || under.getCollisionShape(player.level(), sill).isEmpty()) return false;
			BlockPos past = at.relative(side, 2);
			var feet = seen.known(past.getX(), past.getY(), past.getZ());
			var head = seen.known(past.getX(), past.getY() + 1, past.getZ());
			var floor = seen.known(past.getX(), past.getY() - 1, past.getZ());
			return feet != null && head != null && floor != null && feet.getFluidState().isEmpty() && floor.getFluidState().isEmpty()
					&& feet.getCollisionShape(player.level(), past).isEmpty() && head.getCollisionShape(player.level(), past.above()).isEmpty()
					&& !floor.getCollisionShape(player.level(), past.below()).isEmpty();
		});
	}

	/** Window first, then sill. Null once open or not openable. */
	private TickResult reopen(ServerPlayer player, long now) {
		if (reopenWork == null) {
			if (spawner != null && (cell.relative(opening).equals(spawner) || cell.relative(opening).above().equals(spawner))) {
				// A cell walled up with the spawner in its doorway (before the doorway turned aside): open another side.
				opening = doorwayAt(player, cell);
				mouth = null;
				LAST_HOLD.put(player.getUUID(), new Held(spawner, cell, opening, null, startedShielded));
				note("the doorway was the spawner: opening the " + opening.getName() + " side instead");
			}
			BlockPos doorway = cell.relative(opening);
			BlockPos next = null;
			// A workbench in the doorway takes seconds: mined behind the closed window. With the window open first, every volley
			// makes the body look away and lose the break. Its own wall block is quick, and goes last as before.
			boolean slowSill = SpawnerHold.KILL_BOX && target == null && ownShelterOn()
					&& known(player, doorway, state -> !BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString().equals(blockItem));
			for (BlockPos at : slowSill ? new BlockPos[] {doorway, doorway.above()} : new BlockPos[] {doorway.above(), doorway})
				if (!player.level().getBlockState(at).getCollisionShape(player.level(), at).isEmpty()) { next = at; break; }
			if (next == null) {
				sealed = false;
				partlySealed = false;
				reopening = false;
				reopens++;
				note("doorway open again");
				// fight_target form: back to the open fight from here.
				if (target != null && openHold()) phase = Phase.SITE;
				if (SpawnerHold.KILL_BOX && emergencyHold && rodExitStarted < 0L) {
					emergencyHold = false;
					var seen = SeenTerrain.of(player);
					double horiz = Math.hypot(cell.getX() - spawner.getX(), cell.getZ() - spawner.getZ());
					int dy = cell.getY() - spawner.getY();
					Direction bestTurn = null;
					double bestTurnCost = Double.POSITIVE_INFINITY;
					Own own = ownShelterOn() ? OWN_SHELTER.get(player.getUUID()) : null;
					// A finished shelter near is better than turning this spot into a second one.
					boolean goHome = own != null && own.at().spawner().equals(spawner) && !triedSites.contains(own.at().cell()) && ownUnfit(player, own) == null;
					if (!goHome && SpawnerHold.boxInRange(horiz, dy) && spawnerLine(player, doorway)) {
						for (Direction side : List.of(opening.getClockWise(), opening.getCounterClockWise())) {
							double cost = turnCost(player, seen, doorway, opening, side);
							if (cost < bestTurnCost) { bestTurnCost = cost; bestTurn = side; }
						}
					}
					if (bestTurn != null) {
						mouth = bestTurn;
						LAST_HOLD.put(player.getUUID(), new Held(spawner, cell, opening, mouth, startedShielded));
						phase = Phase.LINTEL;
						lintelTicks = 0;
						note("upgrading healed emergency cell with L-turn " + mouth.getSerializedName());
						return null;
					}
					Held prev = LAST_HOLD.get(player.getUUID());
					if (prev != null && prev.cell().equals(cell)) LAST_HOLD.remove(player.getUUID());
					triedSites.remove(cell);
					BOX_FIRE.remove(player.getUUID());
					cancelParts(player);
					phase = Phase.SITE;
					siteLooks = 0;
					cell = null;
					opening = null;
					mouth = null;
					cellHealsWithoutSwing = 0;
					note("healed in emergency refuge; picking a kill-box site");
					return null;
				}
				if (SpawnerHold.KILL_BOX && mouth == null && cellHealsWithoutSwing >= 4 && rodExitStarted < 0L) {
					return siteFailed(player, "straight-doorway cell took repeated fire without combat");
				}
				if (SpawnerHold.KILL_BOX && rodExitStarted < 0L && !solid(player, SeenTerrain.of(player), cell.relative(opening).above(2))) {
					phase = Phase.LINTEL;
					lintelTicks = 0;
				}
				return null;
			}
			if (player.level().getGameTime() < reopenRetryTick) return TickResult.running(progress(player));
			try {
				reopenWork = roofing.clear(player, next, REOPEN_MS);
			} catch (dev.agaminggod.mineagen.agent.AgentDomainException refused) {
				// The break gate refuses (lava behind the doorway, protection): the same as a failed mine.
				return reopenFailed(player, refused.code(), refused.getMessage());
			}
			if (reopenWork == null) return reopenFailed(player, "SHELTER_BLOCKED", "no way to mine the doorway open");
		}
		TickResult result = reopenWork.tick(player, now);
		if (result.state() == State.RUNNING) return TickResult.running(progress(player));
		reopenWork.cancel(player);
		reopenWork = null;
		if (result.state() != State.SUCCEEDED) return reopenFailed(player, result.reasonCode(), result.message());
		return TickResult.running(progress(player));
	}

	/** Retried every 2 s, three times; then hand back walled in with the refusal rather than sit sealed. */
	private TickResult reopenFailed(ServerPlayer player, String code, String why) {
		reopenFails++;
		note("mining the doorway open failed (" + reopenFails + "): " + code);
		if (reopenFails < REOPEN_TRIES) {
			reopenRetryTick = player.level().getGameTime() + 40L;
			return TickResult.running(progress(player));
		}
		if (rodExitStarted >= 0L && SpawnerHold.KILL_BOX && player.getHealth() >= BOX_EXIT_HEALTH && !player.isOnFire()
				&& doorwayClosed(player, cell, opening, true)) {
			note("kept the rods alive inside the sealed cell; the doorway stayed closed");
			return stop(player, handBackResult(player, "UNTIL_COUNT_REACHED", lastElapsed));
		}
		return stop(player, TickResult.failed(code, "walled in at " + cell.toShortString() + ", the doorway " + cell.relative(opening).toShortString()
				+ " could not be mined open: " + why + "; mine it, or another wall, open; " + summary(player, lastElapsed), progress(player)));
	}

	private void startEat(ServerPlayer player, int slot) {
		eatSlot = slot;
		ItemStack stack = player.getInventory().getItem(slot);
		eatItem = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
		eatCount = stack.getCount();
		eatTicks = 0;
	}

	private TickResult eat(ServerPlayer player) {
		ItemStack now = player.getInventory().getItem(eatSlot);
		boolean ate = now.isEmpty() || !eatItem.equals(BuiltInRegistries.ITEM.getKey(now.getItem()).toString()) || now.getCount() < eatCount;
		boolean covered = (ServerFightUntilController.BLAZE_SURVIVAL || SpawnerHold.KILL_BOX) && sealed && doorwayClosed(player, cell, opening, true);
		boolean stop = !ate && !covered && SpawnerHold.stopBite(oldestCharge(player), ReflexSensors.blockableShot(player, 1.0D) != null);
		if (ate || ++eatTicks > EAT_TICKS || stop) {
			if (ate) { meals++; if (lullBite) lullMeals++; }
			if (stop) bitesStopped++;
			eatTicks = -1;
			eatInput.release();
			return TickResult.running(progress(player));
		}
		float yaw = player.getYRot(), pitch = player.getXRot();
		if (lullBite && target != null && target.isAlive()) {
			// A lull bite keeps the head on the blaze: the open fight rebuilt after it looks the target up by sight.
			float[] look = TravelBuilder.lookAt(player.getEyePosition(), target.getEyePosition());
			yaw = look[0];
			pitch = look[1];
		}
		eatInput.apply(player, new AgentInputState(0.0F, 0.0F, false, false, false, false, true, yaw, pitch, eatSlot, InteractionHand.MAIN_HAND));
		return TickResult.running(progress(player));
	}

	static int foodSlot(ServerPlayer player) {
		int best = -1;
		int bestNutrition = 0;
		for (int slot = 0; slot < 9; slot++) {
			ItemStack stack = player.getInventory().getItem(slot);
			FoodProperties food = stack.isEmpty() ? null : stack.get(DataComponents.FOOD);
			if (food == null || POOR_FOODS.contains(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString())) continue;
			if (food.nutrition() > bestNutrition) { bestNutrition = food.nutrition(); best = slot; }
		}
		return best;
	}

	private static boolean replaceShield(ServerPlayer player) {
		int slot = spareShieldSlot(player);
		if (slot < 0) return false;
		// Vanilla SWAP button 40 exchanges the observed inventory slot with the off hand.
		int menuSlot = slot < 9 ? slot + 36 : slot;
		dev.agaminggod.mineagen.server.runtime.AdvancedInteractionService.swapIntoHotbar(player, menuSlot, 40);
		return player.getOffhandItem().is(net.minecraft.world.item.Items.SHIELD);
	}

	private static int spareShieldSlot(ServerPlayer player) {
		if (player.containerMenu != player.inventoryMenu) return -1;
		for (int slot = 0; slot < 36; slot++) {
			if (player.getInventory().getItem(slot).is(net.minecraft.world.item.Items.SHIELD)) return slot;
		}
		return -1;
	}

	/** collect:false (the model's choice): no rod trip while a hostile is within 16 blocks, as the ordinary count fight. */
	private boolean collectHeldBack(ServerPlayer player) {
		return model.has("collect") && !model.get("collect").getAsBoolean() && KillDropCollector.hostileNear(player) != null;
	}

	/** Rods on walkable ground near the cell that {@link SpawnerHold#mayCollect} allows a trip to. */
	private List<UUID> collectibleRods(ServerPlayer player) {
		Vec3 middle = Vec3.atBottomCenterOf(cell);
		List<UUID> ids = new ArrayList<>();
		if (collectHeldBack(player)) return ids;
		List<LivingEntity> withers = player.level().getEntitiesOfClass(LivingEntity.class, new AABB(middle, middle).inflate(SpawnerHold.COLLECT_RANGE + 12.0D),
				e -> e.getType() == McEntityTypes.WITHER_SKELETON && e.isAlive());
		List<LivingEntity> blazes = player.level().getEntitiesOfClass(LivingEntity.class, new AABB(middle, middle).inflate(SpawnerHold.COLLECT_RANGE + 8.0D),
				e -> e.getType() == McEntityTypes.BLAZE && e.isAlive());
		double witherToBody = nearest(withers, player.position());
		boolean hasShield = player.getOffhandItem().is(net.minecraft.world.item.Items.SHIELD);
		double boxPickupRange = hasShield ? SpawnerKillBox.SHIELDED_PICKUP_RANGE : SpawnerHold.STEP_OUT;
		for (ItemEntity item : player.level().getEntitiesOfClass(ItemEntity.class, new AABB(middle, middle).inflate(SpawnerHold.COLLECT_RANGE),
				e -> e.isAlive() && e.getItem().is(untilItem))) {
			if (floorTried.contains(item.getUUID())) continue;
			Vec3 seenAt = dev.agaminggod.mineagen.server.perception.ObservedDrops.position(player, item);
			if (seenAt == null || !ServerFightUntilController.dropReachable(player, seenAt)) continue;
			// On a ledge above the feet the pickup leaves it (KillDropCollector): that is a ledge trip's (ledgeRods).
			if (aboveFeet(player, item)) continue;
			double blazeNear = Math.min(nearest(blazes, seenAt), nearest(blazes, player.position()));
			int blazesNearRod = (int) blazes.stream().filter(b -> b.position().distanceTo(seenAt) <= SpawnerHold.LEDGE_BLAZE_RANGE).count();
			boolean outOfBoxPickup = Math.abs(seenAt.y - middle.y) >= 0.6D || middle.distanceTo(seenAt) > boxPickupRange;
			if (SpawnerHold.KILL_BOX && !SpawnerHold.boxFloorCollectAllowed(hasShield, outOfBoxPickup, item.getAge(), oldestCharge(player), player.getHealth(), blazeNear)) continue;
			if (marginGone(player, seenAt.distanceTo(middle))) continue;
			if (!SpawnerHold.mayCollect(player.getHealth(), witherToBody, nearest(withers, seenAt), blazeNear, item.getAge())
					&& !SpawnerHold.mayStepOut(player.getHealth(), witherToBody, nearest(withers, seenAt), seenAt.distanceTo(middle), blazesNearRod)
					&& !SpawnerHold.mayFetchBold(player.getHealth(), witherToBody, nearest(withers, seenAt), nearest(blazes, seenAt), seenAt.distanceTo(middle))) continue;
			ids.add(item.getUUID());
		}
		return ids;
	}

	private static boolean aboveFeet(ServerPlayer player, ItemEntity item) {
		return item.onGround() && item.getY() > player.getY() + 0.6D;
	}

	/** Rods on a ledge above the feet near the cell, not yet tried, that {@link SpawnerHold#mayCollect} allows. */
	private List<UUID> ledgeRods(ServerPlayer player) {
		Vec3 middle = Vec3.atBottomCenterOf(cell);
		List<UUID> ids = new ArrayList<>();
		if (collectHeldBack(player)) return ids;
		List<LivingEntity> withers = player.level().getEntitiesOfClass(LivingEntity.class, new AABB(middle, middle).inflate(SpawnerHold.COLLECT_RANGE + 12.0D),
				e -> e.getType() == McEntityTypes.WITHER_SKELETON && e.isAlive());
		List<LivingEntity> blazes = player.level().getEntitiesOfClass(LivingEntity.class, new AABB(middle, middle).inflate(SpawnerHold.COLLECT_RANGE + 8.0D),
				e -> e.getType() == McEntityTypes.BLAZE && e.isAlive());
		double witherToBody = nearest(withers, player.position());
		boolean hasShield = player.getOffhandItem().is(net.minecraft.world.item.Items.SHIELD);
		for (ItemEntity item : player.level().getEntitiesOfClass(ItemEntity.class, new AABB(middle, middle).inflate(SpawnerHold.COLLECT_RANGE),
				e -> e.isAlive() && e.getItem().is(untilItem))) {
			if (ledgeTried.contains(item.getUUID()) || !aboveFeet(player, item)) continue;
			Vec3 seenAt = dev.agaminggod.mineagen.server.perception.ObservedDrops.position(player, item);
			if (seenAt == null) continue;
			int blazesNear = (int) blazes.stream().filter(b -> b.position().distanceTo(seenAt) <= SpawnerHold.LEDGE_BLAZE_RANGE).count();
			if (SpawnerHold.KILL_BOX && !SpawnerHold.boxLedgeCollectAllowed(hasShield, item.getAge(), oldestCharge(player), blazesNear)) continue;
			if (marginGone(player, seenAt.distanceTo(middle))) continue;
			if (!SpawnerHold.mayFetchLedge(player.getHealth(), witherToBody, nearest(withers, seenAt), blazesNear)) continue;
			ids.add(item.getUUID());
		}
		return ids;
	}

	/** Remember rods directly in line of sight while peeking at the doorway so corner cover does not blind pickup trips. */
	private void senseSeenRods(ServerPlayer player) {
		if (cell == null) return;
		Vec3 middle = Vec3.atBottomCenterOf(cell);
		for (ItemEntity item : player.level().getEntitiesOfClass(ItemEntity.class, new AABB(middle, middle).inflate(SpawnerHold.COLLECT_RANGE),
				e -> e.isAlive() && e.getItem().is(untilItem))) {
			if (ObservationVisibility.canSeeEntity(player, item))
				dev.agaminggod.mineagen.server.perception.ObservedDrops.remember(player, item, dev.agaminggod.mineagen.server.perception.ObservedDrops.Source.KILL);
		}
	}

	private static double nearest(List<LivingEntity> entities, Vec3 at) {
		double best = Double.POSITIVE_INFINITY;
		for (LivingEntity entity : entities) best = Math.min(best, entity.position().distanceTo(at));
		return best;
	}

	private void senseCharges(ServerPlayer player) {
		long tick = player.level().getGameTime();
		Set<UUID> charged = new java.util.HashSet<>();
		Vec3 at = player.position();
		for (LivingEntity blaze : player.level().getEntitiesOfClass(LivingEntity.class, new AABB(at, at).inflate(SpawnerHold.SCAN),
				e -> e.getType() == McEntityTypes.BLAZE && e.isAlive() && !e.isDeadOrDying() && e.isOnFire())) {
			charged.add(blaze.getUUID());
			chargedSince.putIfAbsent(blaze.getUUID(), tick);
		}
		chargedSince.keySet().retainAll(charged);
	}

	private int oldestCharge(ServerPlayer player) {
		long tick = player.level().getGameTime();
		int oldest = -1;
		Vec3 at = player.position();
		for (LivingEntity blaze : player.level().getEntitiesOfClass(LivingEntity.class, new AABB(at, at).inflate(SpawnerHold.SCAN),
				e -> e.getType() == McEntityTypes.BLAZE && e.isAlive() && chargedSince.containsKey(e.getUUID()))) {
			if (!blaze.hasLineOfSight(player)) continue;
			oldest = (int) Math.max(oldest, Math.min(Integer.MAX_VALUE, tick - chargedSince.get(blaze.getUUID())));
		}
		return oldest;
	}

	private static boolean blazeNear(ServerPlayer player) {
		return !player.level().getEntitiesOfClass(LivingEntity.class, player.getBoundingBox().inflate(SpawnerHold.EAT_BLAZE_CLEAR),
				e -> e.getType() == McEntityTypes.BLAZE && e.isAlive()).isEmpty();
	}

	/**
	 * The open fight's flee line (half health against a blaze with a rod in hand): a lull bite neither starts nor cuts a
	 * back-out short.
	 */
	private long floorTick = Long.MIN_VALUE / 2;

	/** At or under the flee line now, or within a back-out's 5 s of touching it (CombatBailout runs on as health regrows). */
	private boolean atFleeLine(ServerPlayer player) {
		long tick = player.level().getGameTime();
		if (player.getHealth() <= lullFloor(player)) floorTick = tick;
		return tick - floorTick <= 100L;
	}

	private float lullFloor(ServerPlayer player) {
		float flee = model.has("fleeAtHealth") ? model.get("fleeAtHealth").getAsFloat() : 0.0F;
		// The open fight's line is capped under TURTLE_HEALTH while a wall-in is left (openTarget.apply).
		if (wallInLeft(player)) flee = Math.min(flee, SpawnerHold.TURTLE_HEALTH - 1.0F);
		if (flee <= 0.0F || flee >= ServerFightController.ROD_FLEE_HEALTH || !(target instanceof net.minecraft.world.entity.monster.Blaze)) return flee;
		for (int slot = 0; slot < player.getInventory().getContainerSize(); slot++)
			if (player.getInventory().getItem(slot).is(net.minecraft.world.item.Items.BLAZE_ROD)) return ServerFightController.ROD_FLEE_HEALTH;
		return flee;
	}

	/** Any hostile in melee reach (a blaze, or a wither skeleton walking up): a lull bite neither starts nor goes on. */
	private static boolean hostileNear(ServerPlayer player) {
		return !player.level().getEntitiesOfClass(LivingEntity.class, player.getBoundingBox().inflate(SpawnerHold.EAT_BLAZE_CLEAR),
				e -> e instanceof net.minecraft.world.entity.monster.Enemy && e.isAlive()).isEmpty();
	}

	private boolean biteSafe(ServerPlayer player) {
		return SpawnerHold.biteSafe(oldestCharge(player), ReflexSensors.blockableShot(player, 1.0D) != null);
	}

	private boolean blazeSeen(ServerPlayer player) {
		Vec3 at = Vec3.atCenterOf(spawner);
		for (LivingEntity blaze : player.level().getEntitiesOfClass(LivingEntity.class, new AABB(at, at).inflate(SpawnerHold.SCAN),
				e -> e.getType() == McEntityTypes.BLAZE && e.isAlive()))
			if (ObservationVisibility.canSeeEntity(player, blaze)) return true;
		return false;
	}

	private void senseHits(ServerPlayer player, boolean inCell) {
		String where = inCell ? " cell" : " " + phase.name().toLowerCase(Locale.ROOT) + (collector != null || returning ? " trip" : "");
		if (player.hurtTime > lastHurtTime) {
			var source = player.getLastDamageSource();
			hurts.merge((source == null ? "unknown" : source.getMsgId()) + where, 1, Integer::sum);
		}
		float health = player.getHealth();
		if (lastHealth >= 0.0F && health < lastHealth) {
			lastLossTick = player.level().getGameTime();
			var source = player.getLastDamageSource();
			lost.merge((source == null ? "unknown" : source.getMsgId()) + where, lastHealth - health, Float::sum);
			String kind = source == null ? "" : source.getMsgId();
			if (!kind.equals("onFire") && !kind.equals("inFire") && !kind.equals("lava"))
				recentHits.addLast(new float[] {player.level().getGameTime(), lastHealth - health});
		}
		lastHealth = health;
		// A breach is a wither skeleton's own strike in the cell, not later damage (the wither effect) still blamed on it.
		var hitBy = player.getLastDamageSource();
		if (player.hurtTime > lastHurtTime && inCell && hitBy != null && hitBy.getEntity() != null && hitBy.getDirectEntity() == hitBy.getEntity()
				&& hitBy.getEntity().getType() == McEntityTypes.WITHER_SKELETON) {
			System.arraycopy(witherHits, 0, witherHits, 1, witherHits.length - 1);
			witherHits[0] = player.level().getGameTime();
		}
		lastHurtTime = player.hurtTime;
	}

	private TickResult siteFailed(ServerPlayer player, String why) {
		note("site " + (cell == null ? "-" : cell.toShortString()) + " failed: " + why);
		// Its own shelter is not a site this order picked: the search still starts from nothing, with its walk closer.
		if (home != null) ownFacts.add("could not get back in: " + why);
		else sitesFailed++;
		home = null;
		if (phase == Phase.HOLD && cell != null) useUpOwnShelter(player, why);
		BOX_FIRE.remove(player.getUUID());
		cancelParts(player);
		phase = Phase.SITE;
		siteLooks = 0;
		cell = null;
		mouth = null;
		emergencyHold = false;
		cellHealsWithoutSwing = 0;
		sealed = false;
		partlySealed = false;
		reopening = false;
		sealTried = false;
		return TickResult.running(progress(player));
	}

	private TickResult walkStep(ServerPlayer player, Vec3 goal, long now, String what) {
		if (walk == null) {
			walk = new ServerNavigationController(goal, 0.3D, false, now, 10_000L, false);
			if (SpawnerHold.KILL_BOX) walk.keepsKnockbackMargin(new KnockbackHolds());
		}
		TickResult result = walk.tick(player, now);
		if (result.state() == State.RUNNING) return TickResult.running(progress(player));
		cancelWalk(player);
		if (result.state() != State.SUCCEEDED) {
			note("walk " + what + " " + result.reasonCode());
			if (++lintelTicks > 80) return siteFailed(player, "walk " + what + " " + result.reasonCode());
		}
		return TickResult.running(progress(player));
	}

	private boolean eyeLine(ServerPlayer player, BlockPos center) {
		Vec3 eye = Vec3.atBottomCenterOf(center).add(0.0D, 1.62D, 0.0D);
		Vec3 target = Vec3.atCenterOf(spawner);
		var hit = player.level().clip(new ClipContext(eye, target, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, player));
		return hit.getType() == HitResult.Type.MISS || hit instanceof net.minecraft.world.phys.BlockHitResult block && block.getBlockPos().equals(spawner);
	}

	static List<BlockPos> shelterCells(BlockPos center, Direction opening) {
		List<BlockPos> cells = new ArrayList<>();
		for (ServerShelterController.Cell cell : ServerShelterController.plan(center, opening, true, false)) cells.add(cell.at());
		cells.add(center.relative(opening).above(2));
		return cells;
	}

	static boolean solid(ServerPlayer player, SeenTerrain.Reader<BlockState> seen, BlockPos at) {
		BlockState state = seen.known(at.getX(), at.getY(), at.getZ());
		return state != null && state.isCollisionShapeFullBlock(player.level(), at);
	}

	private static boolean open(ServerPlayer player, SeenTerrain.Reader<BlockState> seen, BlockPos at) {
		BlockState state = seen.known(at.getX(), at.getY(), at.getZ());
		return state != null && state.getCollisionShape(player.level(), at).isEmpty() && state.getFluidState().isEmpty()
				&& !state.is(Blocks.FIRE) && !state.is(Blocks.SOUL_FIRE);
	}

	/** Site-search passability: transient fireball flames do not disqualify a spawner deck or cell (cleared on occupation). */
	private static boolean siteOpen(ServerPlayer player, SeenTerrain.Reader<BlockState> seen, BlockPos at) {
		BlockState state = seen.known(at.getX(), at.getY(), at.getZ());
		return state != null && state.getCollisionShape(player.level(), at).isEmpty() && state.getFluidState().isEmpty();
	}

	static boolean standable(ServerPlayer player, SeenTerrain.Reader<BlockState> seen, BlockPos at) {
		return solid(player, seen, at.below()) && open(player, seen, at) && open(player, seen, at.above());
	}

	private static boolean siteStandable(ServerPlayer player, SeenTerrain.Reader<BlockState> seen, BlockPos at) {
		return solid(player, seen, at.below()) && siteOpen(player, seen, at) && siteOpen(player, seen, at.above());
	}

	private TickResult handBackResult(ServerPlayer player, String code, long elapsed) {
		String text = summary(player, elapsed);
		return switch (code) {
			// Done only outside the spawner range; anything else says RODS_HELD_UNSAFE with the way home. Other items keep the
			// plain count.
			case "UNTIL_COUNT_REACHED" -> "minecraft:blaze_rod".equals(untilItemId)
					? ServerFightUntilController.rodsHeld(player, spawner == null ? null : Vec3.atCenterOf(spawner),
							ServerFightUntilController.count(player, untilItem), untilItemId, untilCount, text)
					: TickResult.succeeded(code, "Holds " + ServerFightUntilController.count(player, untilItem) + " " + untilItemId
							+ " (asked " + untilCount + "); " + text);
			case "FIGHT_UNTIL_TIMED_OUT" -> TickResult.timedOut(code, String.format(Locale.ROOT, "%.0f s timeout reached; %s", farmTimeoutMs() / 1000.0D, text), progress(player));
			case "TARGET_KILLED" -> TickResult.succeeded(code, "Killed " + BuiltInRegistries.ENTITY_TYPE.getKey(target.getType()) + " " + target.getUUID()
					+ " from the spawner hold's cell; " + text);
			case "TARGET_GONE" -> TickResult.succeeded(code, BuiltInRegistries.ENTITY_TYPE.getKey(target.getType()) + " " + target.getUUID() + " is gone; " + text);
			default -> TickResult.failed(code, why(code) + "; " + text, progress(player));
		};
	}

	private String why(String code) {
		return switch (code) {
			case "LOW_HEALTH_BAILOUT" -> String.format(Locale.ROOT, "health at or below fleeAtHealth %.1f", fleeAtHealth);
			case "OUT_OF_FOOD" -> "hurt and hungry with no food in the hotbar: health cannot regrow";
			case "SPAWNER_GONE" -> "the spawner at " + (spawner == null ? "?" : spawner.toShortString()) + " is gone";
			case "SPAWNER_UNREACHABLE" -> noSiteLeft ? "no seen safe site for a shelter next to the spawner" : sitesFailed + " hold sites failed";
			case "SPAWNER_QUIET" -> String.format(Locale.ROOT, "no blaze seen for %.0f s from the cell", SpawnerHold.QUIET_MS / 1000.0D);
			case "HOLD_BREACHED" -> "wither skeletons hit the body inside the cell";
			case "AGENT_DEAD" -> "the body died";
			case "IN_LAVA" -> "lava contact";
			default -> "the fight engine stopped on " + code;
		};
	}

	private String summary(ServerPlayer player, long elapsed) {
		int held = ServerFightUntilController.count(player, untilItem);
		return String.format(Locale.ROOT, "spawner hold at %s: cell %s, %d site%s failed, %d build%s; %+d %s in %.0f s; %d engine run%s %s; %d rod trip%s (%d up a ledge, %d rods from them); %d meal%s (%d in open-fight lulls); %d defend%s; wall-in held back %d ticks for a blaze in melee reach; %d heal%s (%d walled in, %d reopened; shield up %d of %d ticks, asked %d, using %d %s, keys %s, %d bite%s stopped for a volley); %d fire%s punched out; hurts %s; health lost %s; %d margin turn-back%s; heals began at %s%s",
				spawner == null ? "none seen" : spawner.toShortString(), cell == null ? "none" : cell.toShortString(), sitesFailed, sitesFailed == 1 ? "" : "s", builds, builds == 1 ? "" : "s",
				held - Math.max(0, startHeld), untilItemId, elapsed / 1000.0D, engineRuns, engineRuns == 1 ? "" : "s", engineEnds, trips, trips == 1 ? "" : "s", ledgeTrips, ledgeRods,
				meals, meals == 1 ? "" : "s", lullMeals, defends, defends == 1 ? "" : "s", meleeHeldTicks, turtles, turtles == 1 ? "" : "s", seals, reopens, blockingTicks, turtleTicks, shieldAsks, usingTicks, usedInHeal, healWinners, bitesStopped, bitesStopped == 1 ? "" : "s", firesPunched, firesPunched == 1 ? "" : "s", hurts, lostText(), marginTurns, marginTurns == 1 ? "" : "s", healStarts.isEmpty() ? "none" : String.join(", ", healStarts),
				(killBox == null ? "" : "; " + killBox.facts()) + (mouthFacts.isEmpty() ? "" : "; blocked way out: " + String.join(", ", mouthFacts)) + (ownFacts.isEmpty() ? "" : "; own shelter: " + String.join(", ", ownFacts)) + (log.isEmpty() ? "" : "; log: " + String.join(" | ", log.subList(Math.max(0, log.size() - 6), log.size()))));
	}

	private String lostText() {
		StringBuilder text = new StringBuilder("{");
		lost.forEach((key, value) -> text.append(text.length() > 1 ? ", " : "").append(key).append('=').append(String.format(Locale.ROOT, "%.1f", value)));
		return text.append('}').toString();
	}

	private float hitLossRecent(ServerPlayer player) {
		long now = player.level().getGameTime();
		while (!recentHits.isEmpty() && now - (long) recentHits.peekFirst()[0] > SpawnerHold.HIT_RATE_TICKS) recentHits.pollFirst();
		float sum = 0.0F;
		for (float[] hit : recentHits) sum += hit[1];
		return sum;
	}

	/** See {@link SpawnerHold#backToCell(float, double, float, int)}; {@code toCell} is 0 in the cell. */
	private boolean marginGone(ServerPlayer player, double toCell) {
		int fire = HazardExits.fireResistant(player) ? 0 : player.getRemainingFireTicks();
		return SpawnerHold.backToCell(player.getHealth(), toCell, hitLossRecent(player), fire);
	}

	private double toCell(ServerPlayer player) {
		return player.position().distanceTo(Vec3.atBottomCenterOf(cell));
	}

	private void turnBack(ServerPlayer player, String from) {
		coverWanted = true;
		marginTurns++;
		int fire = HazardExits.fireResistant(player) ? 0 : player.getRemainingFireTicks();
		note(String.format(Locale.ROOT, "health %.1f on %s, %.1f expected at the cell (%.0f blocks): back to the cell", player.getHealth(), from,
				SpawnerHold.healthAtCover(player.getHealth(), toCell(player), hitLossRecent(player), fire), toCell(player)));
	}

	private void note(String line) {
		log.add(line);
		if (log.size() > 40) log.remove(0);
	}

	private double progress(ServerPlayer player) {
		int held = ServerFightUntilController.count(player, untilItem);
		int base = Math.max(0, startHeld);
		int need = Math.max(1, untilCount - base);
		return Math.max(0.0D, Math.min(1.0D, (held - base) / (double) need));
	}

	private void stopEngine(ServerPlayer player) {
		if (engine != null) { engine.cancel(player); engine = null; }
	}

	private void cancelWalk(ServerPlayer player) {
		if (walk != null) { walk.cancel(player); walk = null; }
	}

	private void cancelParts(ServerPlayer player) {
		if (killBox != null) killBox.pause();
		if (rodWithdrawal != null) { rodWithdrawal.cancel(player); rodWithdrawal = null; }
		if (defend != null) { defend.cancel(player); defend = null; }
		defendTarget = null;
		defendHealing = false;
		stopEngine(player);
		cancelWalk(player);
		if (work != null) { work.cancel(player); work = null; }
		if (collector != null) { collector.cancel(player); collector = null; }
		if (ledge != null) { ledge.cancel(player); ledge = null; }
		if (sealWork != null) { sealWork.cancel(player); sealWork = null; }
		if (reopenWork != null) { reopenWork.cancel(player); reopenWork = null; }
		dropMouthWork(player);
		if (emergency != null) { emergency.cancel(player); emergency = null; }
		if (openPart != null) { openPart.cancel(player); openPart = null; }
		pocketClear.clear();
		pocketStep = null;
		returning = false;
		eatTicks = -1;
		eatInput.release();
		shieldInput.release();
		fireInput.release();
	}

	private TickResult stop(ServerPlayer player, TickResult result) {
		HOLDING.remove(player.getUUID());
		BOX_FIRE.remove(player.getUUID());
		if (List.of("AGENT_DEAD", "IN_LAVA").contains(result.reasonCode()) || phase == Phase.HOLD && cell != null
				&& List.of("SPAWNER_QUIET", "HOLD_BREACHED").contains(result.reasonCode())) useUpOwnShelter(player, result.reasonCode());
		cancelParts(player);
		finished = result;
		return result;
	}

	/** A death cancels before the hold ticks again, so the phase, spot and health lost at death are reported here. */
	public String stoppedBodyFacts(ServerPlayer player) {
		if (fallback != null) return "; the spawner hold handed over to the ordinary fight: " + fallbackWhy;
		return cancelFacts != null ? cancelFacts : facts(player);
	}

	/** Read before cancelParts, which clears the trip, defend and shield-heal state the receipt names. */
	private String facts(ServerPlayer player) {
		BlockPos at = player.blockPosition();
		return String.format(Locale.ROOT, "; spawner hold stopped in phase %s%s at %d,%d,%d (%s), health %.1f; %s", phase.name().toLowerCase(Locale.ROOT),
				collector != null || returning ? " trip" : defend != null ? " defend" : turtleSinceMs >= 0L ? " shield heal" : "",
				at.getX(), at.getY(), at.getZ(), cell == null ? "no cell" : at.equals(cell) ? "in the cell" : "cell " + cell.toShortString(),
				player.getHealth(), summary(player, lastElapsed));
	}

	@Override
	public void resumed(ServerPlayer player) {
		if (fallback != null) { fallback.resumed(player); return; }
		if (!SpawnerHold.KILL_BOX) return;
		// A reflex can hold the body past the input leases: restart from the blocks already placed and recheck the way back.
		if (sealWork != null) {
			partlySealed = doorwayClosed(player, cell, opening, false);
			sealTried = false;
		}
		boolean returnToCell = phase == Phase.HOLD && (collecting() || !nearDoorway(player, cell, opening, mouth));
		cancelParts(player);
		returning = returnToCell;
	}

	@Override
	public void cancel(ServerPlayer player) {
		if (fallback != null) { fallback.cancel(player); return; }
		HOLDING.remove(player.getUUID());
		BOX_FIRE.remove(player.getUUID());
		if (cancelFacts == null) cancelFacts = facts(player);
		// A death ends the order here, not in tick.
		if (!player.isAlive()) useUpOwnShelter(player, "AGENT_DEAD");
		cancelParts(player);
	}
}
