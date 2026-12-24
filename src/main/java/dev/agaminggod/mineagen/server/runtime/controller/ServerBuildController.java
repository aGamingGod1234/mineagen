package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.agent.AgentDomainException;
import dev.agaminggod.mineagen.client.navigation.GridPosition;
import dev.agaminggod.mineagen.server.Switches;
import dev.agaminggod.mineagen.server.WorldMemory;
import dev.agaminggod.mineagen.server.perception.BucketReach;
import dev.agaminggod.mineagen.server.perception.CastLava;
import dev.agaminggod.mineagen.server.perception.FarSight;
import dev.agaminggod.mineagen.server.perception.PoolMemory;
import dev.agaminggod.mineagen.server.perception.SeenTerrain;
import dev.agaminggod.mineagen.server.perception.ThreatPerception;
import dev.agaminggod.mineagen.server.runtime.ServerCastObsidianController;
import dev.agaminggod.mineagen.server.runtime.TargetSightline;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputRuntime;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputState;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputStates;
import dev.agaminggod.mineagen.server.runtime.input.InputLease;
import dev.agaminggod.mineagen.server.runtime.input.InputOwner;
import dev.agaminggod.mineagen.server.runtime.input.LeasedServerInputController;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;

/**
 * build: one named structure made with what the body carries, as a player makes it. The body picks seen ground, clears
 * it, places so every block touches one already there, and hands back when built, short of a material, or on danger.
 * <ul>
 * <li>nether_portal: places ten obsidian on flat dry ground and lights it. Without the obsidian, a water bucket and an
 * empty bucket cast the frame beside a seen lava pool behind a small mould of plain blocks: lava into each frame cell,
 * then water against it (vanilla turns a lava source to obsidian the moment water touches it), and the water scooped back.</li>
 * <li>pillar: jump and place under the feet, size times, with headroom seen first.</li>
 * <li>bridge: a 1-wide line toward x,z, judged cell by cell as travel_to does ({@link TravelBuilder#decide}).</li>
 * <li>shelter: build_shelter around the body's cell, opening the way it faces.</li>
 * </ul>
 * Terrain is judged only from what the body has seen ({@link SeenTerrain}).
 */
public final class ServerBuildController implements ServerController {
	private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger(ServerBuildController.class);
	public enum Structure {
		NETHER_PORTAL, PILLAR, BRIDGE, SHELTER;

		public static Structure parse(String name) {
			return switch (name == null ? "" : name) {
				case "nether_portal" -> NETHER_PORTAL;
				case "pillar" -> PILLAR;
				case "bridge" -> BRIDGE;
				case "shelter" -> SHELTER;
				default -> throw new AgentDomainException("INVALID_BUILD_STRUCTURE", "structure must be nether_portal, pillar, bridge or shelter");
			};
		}

		String wire() { return name().toLowerCase(Locale.ROOT); }
	}

	/** Refusals are thrown as {@link AgentDomainException}. */
	public interface Environment {
		Vec3 aim(ServerPlayer body, BlockPos at, Direction face, String item);
		/** One placement; null when the block was placed, else why not. */
		String place(ServerPlayer body, BlockPos at, Direction face, String item);
		ServerController clear(ServerPlayer body, BlockPos at, long timeoutMs);
		/** {@link #clear}, except that lava under the block is no bar (lava never flows up); lava beside or above it still refuses. */
		ServerController uncover(ServerPlayer body, BlockPos at, long timeoutMs);
		ServerController shelter(ServerPlayer body, BlockPos center, Direction opening, String item, long timeoutMs);
		/** What the held bucket's ray meets aimed at {@code aim}: an empty one stops at fluid sources, a filled one passes fluids. */
		BlockHitResult bucketRay(ServerPlayer body, Vec3 aim, boolean empty);
		Vec3 scoopAim(ServerPlayer body, BlockPos source);
		/** One use of the held bucket when its ray meets {@code clicked}, through use_item's lava pour guard; null when it acted. */
		String useBucket(ServerPlayer body, BlockPos clicked, Direction face);

		/** As {@link #useBucket(ServerPlayer, BlockPos, Direction)}, but lava is refused only if its flow reaches the body within {@code lavaGraceSeconds}. */
		default String useBucket(ServerPlayer body, BlockPos clicked, Direction face, double lavaGraceSeconds) {
			return useBucket(body, clicked, face);
		}

		/** cast_obsidian's own way of casting a frame near {@code at}; null when there is none. */
		default ServerCastObsidianController castFrame(BlockPos at, Direction.Axis axis, boolean resume, long timeoutMs) {
			return null;
		}

		/** Whether {@link #clear} would refuse the block for lava heard just behind it (seen fluid is ruled out by the site rules). */
		default boolean lavaHeardBehind(ServerPlayer body, BlockPos at) {
			return false;
		}
	}

	/** Ticks a block may take to mine with the best carried tool for a site to count it as clearable. */
	static final int MAX_CLEAR_TICKS = 40;
	static final int SITE_RADIUS = 7;
	static final int SURVEY_LOOKS = 12;
	static final int MAX_WALKS = 16;
	static final int CELL_TICKS = 80;
	static final double HOSTILE_RANGE = ThreatPerception.BUILD_MOB_RANGE;
	static final int DEFAULT_PILLAR = 4;
	static final int DEFAULT_BRIDGE = 32;
	static final int MAX_RELOCATIONS = 3;
	static final String CAST_HINT = " (or carry a water bucket, an empty bucket and about 13 plain blocks to cast the frame beside a seen lava pool)";
	/** How far from the body a seen lava pool may be for a cast frame; find's sightings reach this far. */
	static final int CAST_LAVA_RANGE = PoolMemory.BUILD_RANGE;
	/** How far the frame may stand from the pool's nearest source: each of the ten casts walks there and back. */
	static final double CAST_POOL_REACH = 16.0D;
	/** How far the frame's ground row may stand above or below the pool's sources: from 3 above, the sources are past a bucket's reach. */
	static final double CAST_RISE = 2.0D;
	static final int CAST_CLICK_TICKS = 60;
	/**
	 * Cells the poured water's run is followed for. Scooping the source does not stop flow already out: the front runs its
	 * whole vanilla course (7 cells on the flat, afresh below each drop). The bound only ends the search.
	 */
	static final int SPILL_CELLS = 32;
	/**
	 * Cells the water runs in the lava-first order, scooped the next tick: a poured source first spreads at its 5-tick
	 * fluid tick, so water scooped before then never leaves its cell.
	 */
	static final int QUICK_SPILL_CELLS = 1;
	/**
	 * The water's run a site is first chosen by: an 8-cell run that meets no lava stays safe when a scoop comes late. Sites
	 * only the quick bound admits sit tight by the pool, where frame cells often have no spot to pour from.
	 */
	static final int SURE_SPILL_CELLS = 8;
	/** Added to a site's cost when only {@link #QUICK_SPILL_CELLS} admits it: any site {@link #SURE_SPILL_CELLS} admits comes first. */
	static final double LOOSE_SITE_COST = 1000.0D;
	/** Ticks lava poured first may wait for the water before it is taken back: it first flows at its 30-tick fluid tick. */
	static final int LAVA_HOLD_TICKS = 12;
	/** Long enough for a 7-block lava flow with no source to drain (30 ticks a level in the Overworld). */
	static final int DRAIN_TICKS = 300;
	/** Water left standing longer than this (its lava click not landing) is scooped back to pour the pair from another spot. */
	static final int WATER_STAND_TICKS = 25;
	static final int WIDE_RADIUS = 14;
	/** Cast sites one build may carve into the rock when nothing seen by the lava is flat open floor (find's own 1-wide tunnel). */
	static final int MAX_CARVES = 2;
	static final int CARVE_RADIUS = 10;
	static final double CARVE_POOL_MARGIN = 6.0D;
	/** Open pool sources a cast wants in view before it starts: one per frame cell and two spare (sight stops at the first lava). */
	static final int UNCOVER_TARGET = 12;
	static final int MAX_UNCOVERS = 24;
	/** Blocks the build's lava fetches may open, in all, to scoop a source hidden behind one block. */
	static final int MAX_FETCH_WINDOWS = 6;
	/** Blocks the lava fetches may mine in all to dig through to a known source, and how far across that source may lie. */
	static final int MAX_FETCH_DIGS = 24;
	static final int FETCH_DIG_REACH = 10;


	/** A 4x5 portal frame: origin is its bottom-left corner, set in the ground row; the frame spans along {@code axis}. */
	public record Portal(BlockPos origin, Direction.Axis axis) {
		public BlockPos at(int i, int y) {
			return axis == Direction.Axis.Z ? origin.offset(0, y, i) : origin.offset(i, y, 0);
		}

		public List<BlockPos> frame() {
			List<BlockPos> cells = new ArrayList<>();
			cells.add(at(1, 0)); cells.add(at(2, 0));
			for (int y = 1; y <= 3; y++) { cells.add(at(0, y)); cells.add(at(3, y)); }
			cells.add(at(1, 4)); cells.add(at(2, 4));
			return cells;
		}

		public List<BlockPos> interior() {
			List<BlockPos> cells = new ArrayList<>();
			for (int y = 1; y <= 3; y++) for (int i = 1; i <= 2; i++) cells.add(at(i, y));
			return cells;
		}

		public List<BlockPos> corners() {
			return List.of(at(0, 0), at(3, 0), at(0, 4), at(3, 4));
		}

		public Direction normal() {
			return axis == Direction.Axis.Z ? Direction.EAST : Direction.SOUTH;
		}

		boolean reserved(BlockPos cell) {
			for (int i = 0; i <= 3; i++) for (int y = 0; y <= 4; y++) if (at(i, y).equals(cell)) return true;
			return false;
		}
	}

	public record Placement(BlockPos at, boolean scaffold) { }

	/**
	 * An order in which every cell touches a solid block or an earlier placement, lowest first, with scaffolds where no
	 * cell has support. Null when even scaffolds leave a cell with nothing to click against.
	 */
	public static List<Placement> order(List<BlockPos> cells, List<BlockPos> scaffoldSpots, Predicate<BlockPos> solid) {
		List<BlockPos> left = new ArrayList<>(cells);
		left.sort(Comparator.comparingInt(BlockPos::getY));
		Set<BlockPos> placed = new HashSet<>();
		List<Placement> order = new ArrayList<>();
		while (!left.isEmpty()) {
			BlockPos next = null;
			for (BlockPos cell : left) if (supported(cell, solid, placed)) { next = cell; break; }
			if (next != null) {
				order.add(new Placement(next, false));
				placed.add(next);
				left.remove(next);
				continue;
			}
			BlockPos scaffold = null;
			for (BlockPos spot : scaffoldSpots) {
				if (placed.contains(spot) || solid.test(spot) || !supported(spot, solid, placed)) continue;
				boolean helps = false;
				for (BlockPos cell : left) if (cell.distManhattan(spot) == 1) helps = true;
				if (helps) { scaffold = spot; break; }
			}
			if (scaffold == null) return null;
			order.add(new Placement(scaffold, true));
			placed.add(scaffold);
		}
		return order;
	}

	private static boolean supported(BlockPos cell, Predicate<BlockPos> solid, Set<BlockPos> placed) {
		for (Direction side : Direction.values()) {
			BlockPos next = cell.relative(side);
			if (placed.contains(next) || solid.test(next)) return true;
		}
		return false;
	}


	private enum Phase { START, APPROACH, UNCOVER, SURVEY, CLEAR, PLUG, COLLECT, PLACE, CAST, LIGHT, PILLAR, BRIDGE }
	private enum Pour { WATER, LAVA, SCOOP, FILL, TAKE }

	/** The next bucket click for a frame cell not yet cast, in the lava-first order. */
	enum CastStep { LAVA, WATER, SCOOP, TAKE_BACK }

	/**
	 * Lava first, water against it, the water scooped at once. Lava the water cannot follow at once, or that has stood
	 * {@link #LAVA_HOLD_TICKS}, is taken back before it flows.
	 */
	static CastStep castStep(boolean waterStanding, boolean lavaInCell, boolean ourLava, long lavaAge, boolean waterLands) {
		if (waterStanding) return CastStep.SCOOP;
		if (!lavaInCell) return CastStep.LAVA;
		if (ourLava && (lavaAge > LAVA_HOLD_TICKS || !waterLands)) return CastStep.TAKE_BACK;
		return CastStep.WATER;
	}
	private enum Child { NONE, CLEAR, OPEN_HEAD, SHELTER, UNCOVER, REVISIT, CAST_INSTEAD }

	private final Structure structure;
	private final BlockPos requested;
	private final String material;
	private final int size;
	private final long deadline;
	private final Environment environment;
	private Phase phase = Phase.START;
	private ResourceKey<Level> dimension;
	private float lastHealth = Float.NaN;
	private LeasedServerInputController input;
	private InputLease lease;
	private AgentInputStates.MotorState motor;
	private ServerController child;
	private Child childKind = Child.NONE;
	private ServerNavigationController walk;
	private int walks, pause;
	private final Set<BlockPos> triedSpots = new HashSet<>();
	private String lastWalkFailure, refusal, siteNote;

	private BlockPos center;
	private Portal portal;
	private int looks, wideLooks, relocations;
	private Vec3 lookAim;
	private final List<BlockPos> clears = new ArrayList<>();
	private List<Placement> order;
	private int index, cellTicks, lookTicks, placed, cleared, scaffolds, lightTries, lightWait, collectTries, collectSteps;
	private int spares;
	private BlockPos lookCell, stepAt;
	private boolean jumping;
	private final Set<java.util.UUID> skippedDrops = new HashSet<>();

	// Portal cast from buckets: the mould wall behind the frame (on side back), then {frame cell, water cell} pairs.
	private boolean casting;
	private Direction back;
	private BlockPos poolAt;
	/** The frame spots build.castInstead still tries, where it has tried, and the refusal that began it. */
	private List<BlockPos> castSpots;
	private ServerCastObsidianController castInstead;
	private String castInsteadNote = "", castInsteadCode, castInsteadWhy;
	private boolean frameWhole;
	private long tickedAt;
	/** Looks again at remembered lava this build took, what came of them, and lava seen here too little for the frame. */
	private static final int MAX_REVISITS = 3;
	private int revisits;
	private final Set<BlockPos> pockets = new HashSet<>();
	private String revisitNote = "";
	/** Why the last survey found no site, kept for the hand-back after a walk to level ground. */
	private String siteRejects = "";
	private final Set<BlockPos> mould = new HashSet<>();
	/** Mould blocks this build placed or saw standing, and frame cells it saw cast: solid until it sees otherwise. */
	private final Set<BlockPos> madeSolid = new HashSet<>();
	private final List<BlockPos[]> castOrder = new ArrayList<>();
	private int castIndex, approaches, clickTicks, castWait, drainTicks, waterPours, lavaPours, scoops, fills, obsidianPlaced, mouldBlocks;
	private BlockPos pouredWater, lastFill, walkTarget;
	private int seekLooks, seekWalks, cellPours;
	private final Set<BlockPos> deadSupports = new HashSet<>();
	/** Every lava source this build has seen (sight memory fades): where to walk back to when none is in view. */
	private final Set<BlockPos> poolMemory = new HashSet<>();
	/** Frame cells this build poured lava into and has not taken back: lava there until the eye sees the cell again. */
	private final Set<BlockPos> ownLava = new HashSet<>();
	/** How far from the frame the body looks for the next lava: a big pool's open surface often lies past its rim. */
	static final int CAST_FETCH_RANGE = 32;
	private final Set<BlockPos> triedSources = new HashSet<>();
	/** Cast sites given up before anything was built there (the break gates refused a clearing). */
	private final Set<BlockPos> rejectedSites = new HashSet<>();
	private String rejectNote;
	private int standRetries;
	/** Walks observe() sent to spots stood on for the current cell; after 3 it tries seen spots, then hands back. */
	private int stoodWalks;
	/** Spots observe() looked at the current cell from, and blocks it dug out of the way of it (switch frame.clearLine). */
	private final Set<BlockPos> lookedFrom = new HashSet<>();
	private int lineDigs;
	private boolean clearThenCast;
	/** A carved site is being dug; once it is open the body looks round and chooses a site again. */
	private boolean carving;
	private int carves;
	private final Set<BlockPos> uncovered = new HashSet<>();
	private final Set<BlockPos> uncoverDead = new HashSet<>();
	private int uncovers, uncoverWalks, walksBeforeUncover = -1;
	private BlockPos uncoverCell;
	private BlockPos carveStand;
	/** The site just carved and its mould side: chosen first when it passes the usual rules. */
	private Portal carved;
	private Direction carvedBack;
	private final List<BlockPos> carveLooks = new ArrayList<>();
	private int uncoverLooks;
	private boolean carveLooked;
	private String carveNote, uncoverNote;
	/** Cells of this carve open to the air: what water or lava met through the rock pours in by. */
	private final Set<BlockPos> carveOpened = new HashSet<>();
	/** Opened carve cells a seen fluid outside the dig touches, filled with a carried block before it pours in. */
	private final List<BlockPos> plugs = new ArrayList<>();
	/** Water and lava a carve met behind the rock: out of sight behind the plugs, still there for the next site's rules. */
	private final java.util.Map<BlockPos, BlockState> metFluid = new java.util.HashMap<>();
	/** Why the carve stopped to plug, and why the body stepped back when a plug could not go in. */
	private String plugWhy, stepBackWhy;
	private int plugged;
	/** Steps the body took during the cast (a drop of 2+ one way only): the way back it knows it can walk. */
	private final java.util.Map<BlockPos, Set<BlockPos>> stepsWalked = new java.util.HashMap<>();
	private final Map<BlockPos, BlockState> walkedGround = new HashMap<>();
	private boolean followingWalkedWay;
	private BlockPos lastStood;
	/** Where scoops landed, latest last: dry spots in reach of the pool that the body has stood on. */
	private final List<BlockPos> scoopSpots = new ArrayList<>();
	/** Flowing lava a walk was refused at, with no source feeding it: it drains away in a few seconds. */
	private BlockPos drainAt;
	private int flowTicks, flowWaits;
	/** Bucket clicks that would not land, since the last that did; after one the body pours from another spot. */
	private int clickStalls;
	private boolean moveForClick;
	private long waterTick;
	private boolean waterAlone, staleWater;
	private BlockPos pouredLava;
	/** The poured lava water has landed beside: vanilla casts it at once, whatever is remembered of the cell. */
	private BlockPos cooledLava;
	private long lavaTick;
	private boolean quickScoop, lavaWatered;
	/**
	 * The cell's pair goes water first (no spot reaches both cells), allowed only where the water's whole run
	 * ({@link #SPILL_CELLS}) meets no lava: water standing for the lava's turn runs its full course.
	 */
	private boolean waterFirst, runOffMeetsLava;
	/** This cell has no spot whose water line misses the lava's cell: pour it from a spot where it crosses. */
	private boolean crossAllowed;
	private int lavaTakes, fetchRetries, fetchWindows, fetchDigs;
	/** Walks of this cell's fetch that stopped where the seen way ends: the spot they were for lies past rock. */
	private int frontierFetches;
	/** Unknown cells the dig toward lava has looked at; one look each, so two unknown cells never take turns. */
	private final Set<BlockPos> fetchDigLooked = new HashSet<>();
	/** The running UNCOVER child opens a way for a lava fetch, not the pool's surface: kept out of the pool's counts. */
	private boolean uncoverForFetch;
	private int staleScoops;
	private final java.util.ArrayDeque<BlockPos> wayBack = new java.util.ArrayDeque<>();

	private Direction line;
	private int startY = Integer.MIN_VALUE, pillarGoal = Integer.MIN_VALUE, moveStage, moveTicks, glances, cells, steps;
	private Phase pillarReturn;
	/** Opens what is over the head of an ordered pillar (build.pillarThrough); null for every other build. */
	private PillarThrough through;
	private GridPosition moveFeet, lineStart;
	private ServerNavigationController stepWalk;
	private boolean stepSneak;
	private long stepStartedAt;
	private TravelBuilder.Plan move;
	private boolean centred;
	private BlockHitResult bridgeAttachment;
	private float bridgeViewYaw, bridgeViewPitch;

	public ServerBuildController(Structure structure, BlockPos requested, String material, Integer size,
			long timeoutMs, long now, Environment environment) {
		this.structure = structure;
		this.requested = requested == null ? null : requested.immutable();
		this.material = structure == Structure.NETHER_PORTAL ? "minecraft:obsidian" : material;
		this.size = size == null ? structure == Structure.PILLAR ? DEFAULT_PILLAR : DEFAULT_BRIDGE : size;
		this.deadline = now + timeoutMs;
		this.environment = environment;
	}

	/** The AI's own pillar goes on through what is over the head (switch build.pillarThrough). */
	public ServerBuildController pillarsThrough() {
		if (structure == Structure.PILLAR) through = PillarThrough.of();
		return this;
	}

	/** Only the last part of the order: lights a whole frame that stands at {@code origin}. */
	public static ServerBuildController lighting(BlockPos origin, Direction.Axis axis, long timeoutMs, long now, Environment environment) {
		ServerBuildController build = new ServerBuildController(Structure.NETHER_PORTAL, origin, null, null, timeoutMs, now, environment);
		build.portal = new Portal(origin, axis);
		build.phase = Phase.LIGHT;
		build.frameWhole = true;
		return build;
	}

	@Override
	public TickResult tick(ServerPlayer player, long now) {
		tickedAt = now;
		// Lava this cast poured first stands until the water lands beside it: stopping now would leave it to flow onto the
		// working spot, so the cell is finished first unless the body is in lava or on fire.
		boolean finishing = lavaStanding(player) && !player.isInLava() && !player.isOnFire();
		if (childKind == Child.CAST_INSTEAD) CASTS_INSTEAD.add(player.getUUID());
		else CASTS_INSTEAD.remove(player.getUUID());
		if (finishing) OPEN_CELLS.add(player.getUUID());
		else OPEN_CELLS.remove(player.getUUID());
		if (now >= deadline && !finishing) return end(player, TickResult.timedOut("BUILD_TIMEOUT", facts(player) + "; the time limit ran out", progress()));
		if (!player.isAlive()) return fail(player, "AGENT_DEAD", "The body died while building");
		if (dimension == null) { dimension = player.level().dimension(); lastHealth = player.getHealth(); }
		if (!player.level().dimension().equals(dimension)) return fail(player, "ACTION_DIMENSION_CHANGED", "The body changed dimension");
		TickResult danger = finishing ? null : danger(player);
		if (danger != null) return danger;
		if (child != null) return childTick(player, now);
		// From the first step of a cast build: the walks to open the pool cross the shore the fetches need later.
		if (casting && player.onGround()) recordStep(player);
		if (walk != null) {
			if (casting) walk.keepLavaFlowRoutes();
			TickResult moved = walk.tick(player, now);
			if (moved.state() == State.RUNNING) return running();
			walk.cancel(player);
			walk = null;
			if (moved.state() == State.SUCCEEDED && !wayBack.isEmpty()) { nextHop(now); return running(); }
			wayBack.clear();
			boolean wasFollowingWalkedWay = followingWalkedWay;
			followingWalkedWay = false;
			if (moved.state() != State.SUCCEEDED) {
				lastWalkFailure = moved.reasonCode() + " " + moved.message();
				if (casting && phase == Phase.CAST && ("REACHED_FRONTIER".equals(moved.reasonCode()) || "NO_SEEN_ROUTE".equals(moved.reasonCode()))) frontierFetches++;
				LOGGER.info("[build] {} walk {} failed at {}: {}", player.getGameProfile().name(), walks, xyz(player.blockPosition()), lastWalkFailure);
				if (wasFollowingWalkedWay && phase == Phase.CAST && inFrontOfMould(player.blockPosition())
						&& inFrontOfMould(walkTarget) && switch (moved.reasonCode()) {
					case "NO_STANDABLE_PATH", "PATH_BLOCKED", "REACHED_FRONTIER", "NO_PATH" -> true;
					default -> false;
				}) {
					// The frame or pool can cut an old hop: try the same target on the working side before refusing the shore.
					walk = new ServerNavigationController(Vec3.atBottomCenterOf(walkTarget), 0.35D, false, now, 20_000L)
							.withWalkedGround(walkedGround).seenRouteOnly();
					LOGGER.info("[build] {} replan walk {} to {} after a remembered hop failed", player.getGameProfile().name(), walks, xyz(walkTarget));
					return running();
				}
				BlockPos flow = casting && "LAVA_FLOW".equals(moved.reasonCode()) ? lavaNamed(moved.message()) : null;
				if (flow != null && flowWaits < 3 && !fed(player, flow)) {
					// Lava running from a source the cast took (or one gone) is draining: wait for it, then walk there again.
					drainAt = flow;
					flowTicks = 0;
					flowWaits++;
					walks--;
					triedSpots.remove(walkTarget);
				} else if (casting && walkTarget != null) {
					// The next spot is usually beside the one it could not reach (the same flow or ledge): rule out its neighbours too.
					for (BlockPos near : BlockPos.betweenClosed(walkTarget.offset(-1, -1, -1), walkTarget.offset(1, 1, 1))) triedSpots.add(near.immutable());
				}
			}
			cellTicks = 0; jumping = false;
		}
		if (drainAt != null) {
			BlockState flowing = known(player, drainAt);
			if (flowing != null && !TravelBuilder.lava(flowing) || ++flowTicks > DRAIN_TICKS) drainAt = null;
			else { releaseInput(); ServerLookController.turnToward(player, Vec3.atCenterOf(drainAt)); return running(); }
		}
		if (pause > 0) { pause--; return running(); }
		return switch (phase) {
			case START -> start(player, now);
			case APPROACH -> approach(player, now);
			case UNCOVER -> uncoverTick(player, now);
			case SURVEY -> survey(player, now);
			case CLEAR -> clearTick(player, now);
			case PLUG -> plugTick(player, now);
			case COLLECT -> collectTick(player, now);
			case PLACE -> placeTick(player, now);
			case CAST -> castTick(player, now);
			case LIGHT -> lightTick(player, now);
			case PILLAR -> pillarTick(player, now);
			case BRIDGE -> bridgeTick(player, now);
		};
	}

	@Override
	public void cancel(ServerPlayer player) {
		if (player != null) { OPEN_CELLS.remove(player.getUUID()); CASTS_INSTEAD.remove(player.getUUID()); }
		if (child != null) child.cancel(player);
		child = null;
		if (walk != null) walk.cancel(player);
		walk = null;
		if (stepWalk != null) stepWalk.cancel(player);
		stepWalk = null;
		releaseInput();
	}


	private TickResult start(ServerPlayer player, long now) {
		switch (structure) {
			case SHELTER -> {
				String item = material != null ? material : plainBlock(player, false);
				if (item == null) return short_(player, "a shelter needs 9 plain full blocks (dirt, cobblestone...) and none is carried");
				int carried = carried(player, item);
				if (carried < 7) return short_(player, "a shelter needs about 9 " + item + " (7 at least), " + carried + " carried; " + (9 - carried) + " more");
				BlockPos at = requested != null ? requested : player.blockPosition();
				Direction opening = player.getDirection().getAxis().isHorizontal() ? player.getDirection() : Direction.NORTH;
				return startChild(player, Child.SHELTER, environment.shelter(player, at, opening, item, Math.max(1L, deadline - now)));
			}
			case PILLAR -> {
				if (material != null && materialRefusal(material) != null) return badMaterial(player);
				// A player towers on whatever plain blocks the pack holds, the asked one first.
				String item = material != null ? material : plainBlock(player, false);
				int carried = pillarBlocks(player, item);
				if (carried < size) return short_(player, "a " + size + "-block pillar needs " + size + " plain full blocks, " + carried
						+ " carried" + (item == null ? "" : " (" + carried(player, item) + " " + item + ")") + "; " + (size - carried) + " more");
				startY = ServerTravelController.feet(player).y();
				pillarGoal = startY + size;
				phase = Phase.PILLAR;
				return running();
			}
			case BRIDGE -> {
				if (requested == null) return fail(player, "BUILD_NO_SITE", "A bridge needs at: the far side to bridge toward");
				double dx = requested.getX() + 0.5D - player.getX(), dz = requested.getZ() + 0.5D - player.getZ();
				if (material != null && materialRefusal(material) != null) return badMaterial(player);
				line = Math.abs(dx) >= Math.abs(dz) ? (dx >= 0 ? Direction.EAST : Direction.WEST) : (dz >= 0 ? Direction.SOUTH : Direction.NORTH);
				String item = material != null ? material : plainBlock(player, false);
				if (item == null || carried(player, item) == 0) return short_(player, "a bridge needs plain full blocks (1 per gap cell) and none is carried");
				phase = Phase.BRIDGE;
				return running();
			}
			case NETHER_PORTAL -> {
				if (lighter(player) == null) return short_(player, "lighting the portal needs 1 flint_and_steel (or a fire_charge), none carried");
				int obsidian = carried(player, "minecraft:obsidian");
				casting = obsidian < 10 && carried(player, "minecraft:water_bucket") > 0
						&& carried(player, "minecraft:bucket") + carried(player, "minecraft:lava_bucket") > 0;
				if (obsidian == 0 && !casting) return short_(player, "the frame needs 10 obsidian, none carried" + CAST_HINT
						+ "; carried water_bucket " + carried(player, "minecraft:water_bucket") + ", bucket " + carried(player, "minecraft:bucket"));
				center = requested != null ? requested : player.blockPosition();
				if (casting && clearTicks(player, (ServerLevel) player.level(), BlockPos.ZERO, Blocks.STONE.defaultBlockState()) > MAX_CLEAR_TICKS)
					return fail(player, "NO_TOOL", "Casting the frame digs (opening the pool, carving a site, clearing the frame) and no carried pickaxe mines stone in time; make one, then build again");
				if (casting) {
					List<BlockPos> pool = lavaSources(player, center, CAST_LAVA_RANGE);
					if (pool.isEmpty() && looks < 16) {
						if (lookAim == null) {
							double yaw = Math.toRadians(looks * 45.0D + (looks >= 8 ? 22.5D : 0.0D));
							double out = looks < 8 ? 8.0D : 5.0D;
							lookAim = player.getEyePosition().add(-Math.sin(yaw) * out, looks >= 8 ? -5.0D : looks % 2 == 0 ? -3.0D : -1.0D, Math.cos(yaw) * out);
						}
						releaseInput();
						if (ServerLookController.turnToward(player, lookAim)) { lookAim = null; looks++; pause = 4; }
						return running();
					}
					looks = 0;
					lookAim = null;
					// The pool an earlier build here saw, now out of sight: a player remembers where it was.
					if (pool.isEmpty() && !PoolMemory.enabled()) pool = rememberedPool(player, center);
					// The nearest pool that feeds the whole cast, by the rule find stops on (CastLava): a pocket is no cast site.
					int need = CastLava.needed(player);
					poolAt = pool.stream().filter(at -> CastLava.sources(player.level()::getBlockState, at, need) >= need).findFirst().orElse(null);
					if (poolAt == null && revisits < MAX_REVISITS) {
						pockets.addAll(pool);
						List<BlockPos> remembered = PoolMemory.near(player, center, CAST_LAVA_RANGE, 16, 8);
						remembered.removeIf(at -> pockets.stream().anyMatch(pocket -> pocket.closerThan(at, 3.0D)));
						if (!remembered.isEmpty()) {
							revisits++;
							revisitNote = "; lava remembered at " + xyz(remembered.get(0)) + " (seen " + PoolMemory.secondsSince(player, remembered.get(0)) + " s ago)";
							return startChild(player, Child.REVISIT, new PoolRevisit(remembered, cell -> false, environment::uncover, now, deadline - now));
						}
					}
					if (pool.isEmpty()) return fail(player, "BUILD_NO_SITE", "Casting the frame needs a lava pool seen within " + CAST_LAVA_RANGE + " blocks of "
							+ xyz(center) + " and none is after a look around" + revisitNote + "; find lava first (find block minecraft:lava), then build here again");
					if (poolAt == null) return fail(player, "BUILD_NO_SITE", "The lava seen near " + xyz(center) + " is a pocket of "
							+ CastLava.sources(player.level()::getBlockState, pool.get(0), need) + " source(s) a bucket takes, and the cast needs " + need
							+ " (one per frame cell not carried as obsidian)" + revisitNote + "; find lava (find block minecraft:lava) for a bigger pool, then build there");
					if (requested == null) center = castCenter(player, poolAt);
					phase = Phase.APPROACH;
					return running();
				}
				phase = Phase.APPROACH;
				return running();
			}
		}
		return running();
	}


	private TickResult startChild(ServerPlayer player, Child kind, ServerController next) {
		releaseInput();
		child = next;
		childKind = kind;
		return running();
	}

	private TickResult childTick(ServerPlayer player, long now) {
		TickResult result = child.tick(player, now);
		if (result.state() == State.RUNNING) {
			// Lava poured on this tick: open at once, as for the build's own pour, so no reflex pauses it before the water.
			if (childKind == Child.CAST_INSTEAD && lavaStanding(player)) OPEN_CELLS.add(player.getUUID());
			return running();
		}
		child.cancel(player);
		Child kind = childKind;
		child = null;
		childKind = Child.NONE;
		switch (kind) {
			case SHELTER -> { return end(player, result); }
			case CAST_INSTEAD -> { return castInsteadEnded(player, result); }
			// Seen again or not, START looks once more: it goes on only with lava in view.
			case REVISIT -> {
				if (result.state() != State.SUCCEEDED) { revisitNote += " could not be seen again: " + result.message(); looks = 16; revisits = MAX_REVISITS; }
				return running();
			}
			case UNCOVER -> {
				if (result.state() == State.SUCCEEDED) { if (!uncoverForFetch) { uncovers++; uncovered.add(uncoverCell); } }
				else {
					uncoverDead.add(uncoverCell);
					LOGGER.info("[build] {} could not open {}: {} {}", player.getGameProfile().name(), xyz(uncoverCell), result.reasonCode(), result.message());
				}
				pause = 4;
				return running();
			}
			case OPEN_HEAD -> {
				if (result.state() == State.SUCCEEDED) { cleared++; return running(); }
				return fail(player, "BUILD_BLOCKED", "The block over the head at " + xyz(through.opened) + " did not come out (" + result.reasonCode() + " " + result.message()
						+ "); the pillar stopped at " + (ServerTravelController.feet(player).y() - startY) + " of " + size + " blocks");
			}
			case CLEAR -> {
				if (result.state() == State.SUCCEEDED) {
					cleared++;
					if (!clears.isEmpty()) { BlockPos opened = clears.remove(0); if (carving) carveOpened.add(opened); }
					cellTicks = 0;
					// The break may have opened onto water or lava hidden in the rock: plugged before it pours in.
					TickResult plug = carving ? plugInlets(player, "the dig opened onto it") : null;
					return plug != null ? plug : running();
				}
				if (carving) { TickResult plug = plugInlets(player, result.reasonCode() + " " + result.message()); if (plug != null) return plug; }
				if (casting && !frameWhole && index == 0 && castIndex == 0 && rejectedSites.size() < 3) return chooseAgain(player, now, result.reasonCode() + " " + result.message());
				return fail(player, result.reasonCode(), "Clearing the site: " + result.message());
			}
			default -> { return running(); }
		}
	}


	private TickResult survey(ServerPlayer player, long now) {
		if (looks == 0 && lookAim == null && relocations > 0) center = player.blockPosition();
		if (lookAim == null) {
			double yaw = Math.toRadians((looks % 6) * 60.0D + (looks >= 12 ? 30.0D : 0.0D));
			// A cast site is often a cave floor: a third ring looks farther out and lower, between the first two.
			double reach = looks >= 12 ? 9.0D : 6.0D;
			lookAim = player.getEyePosition().add(-Math.sin(yaw) * reach, looks < 6 ? -3.0D : looks < 12 ? 1.0D : -4.0D, Math.cos(yaw) * reach);
		}
		releaseInput();
		if (!ServerLookController.turnToward(player, lookAim)) return running();
		var seen = SeenTerrain.of(player);
		for (BlockPos at : BlockPos.betweenClosed(center.offset(-SITE_RADIUS, -4, -SITE_RADIUS), center.offset(SITE_RADIUS, 5, SITE_RADIUS)))
			seen.known(at.getX(), at.getY(), at.getZ());
		lookAim = null;
		if (++looks < (casting ? SURVEY_LOOKS + 6 : SURVEY_LOOKS)) return running();
		return chooseSite(player, now);
	}

	private TickResult chooseSite(ServerPlayer player, long now) {
		ServerLevel level = (ServerLevel) player.level();
		int[] rejects = new int[11];
		rejects[10] = Integer.MAX_VALUE;
		Portal best = null;
		Direction bestBack = null;
		double bestCost = Double.MAX_VALUE;
		boolean bestSure = true;
		List<BlockPos> pool = casting ? castPool(player, center, SITE_RADIUS + (int) CAST_POOL_REACH) : List.of();
		int plain = casting ? plainCount(player) : 0;
		int lavaRefused = 0;
		for (Direction.Axis axis : new Direction.Axis[] { Direction.Axis.X, Direction.Axis.Z })
			for (BlockPos origin : BlockPos.betweenClosed(center.offset(-SITE_RADIUS, -3, -SITE_RADIUS), center.offset(SITE_RADIUS - 3, 2, SITE_RADIUS - 3))) {
				Portal candidate = new Portal(origin.immutable(), axis);
				if (rejectedSites.contains(origin)) continue;
				double cost = siteCost(player, level, candidate, rejects);
				if (cost == Double.MAX_VALUE) continue;
				Direction side = null;
				boolean sure = true;
				if (casting) {
					double castCost = Double.MAX_VALUE;
					for (Direction wall : new Direction[] { candidate.normal(), candidate.normal().getOpposite() }) {
						double c = castCost(player, level, candidate, wall, pool, plain, rejects);
						boolean wallSure = c != Double.MAX_VALUE && !spillMeetsLava(cell -> known(player, cell), candidate, wall, SURE_SPILL_CELLS);
						if (c != Double.MAX_VALUE && !wallSure) c += LOOSE_SITE_COST;
						if (c < castCost) { castCost = c; side = wall; sure = wallSure; }
					}
					if (side == null) continue;
					cost += castCost;
				}
				cost += 0.3D * Math.sqrt(origin.distSqr(center));
				// The site carved for this cast comes first: another plane by it leaves dug air for the mould and a low roof.
				if (candidate.equals(carved) && side == carvedBack) cost -= 100.0D;
				// A site whose clearing clear's lava gate would refuse (lava heard just behind a block) is no site.
				if (cost < bestCost && digRefusedByLava(player, siteClears(player, candidate, side)) != null) { lavaRefused++; continue; }
				if (cost < bestCost) { bestCost = cost; best = candidate; bestBack = side; bestSure = sure; }
			}
		// A site fit for the cast but for the blocks carried: more blocks, not another spot, is what it takes.
		if (best == null && rejects[9] > 0) return short_(player, String.format(Locale.ROOT, "casting the frame needs %d plain blocks for the mould behind it at the best site by the lava near %s, "
				+ "%d carried; %d more (cobblestone or dirt), then build here again", rejects[10], xyz(center), plain, rejects[10] - plain));
		if (best == null) siteRejects = String.format(Locale.ROOT, "%d had no flat solid ground row, "
				+ "%d had water or lava in or beside the footprint, %d had a block too slow to clear or unseen cells, %d had no standing spot in front, "
				+ "%d had unseen ground, %d had lava heard right behind a block to clear, %d were checked%s", rejects[0], rejects[1], rejects[2], rejects[3],
				rejects[5], lavaRefused, rejects[0] + rejects[1] + rejects[2] + rejects[3] + rejects[4] + rejects[5] + lavaRefused,
				casting ? String.format(Locale.ROOT, "; for casting, %d had no seen open or solid cells behind for the mould or before the frame, %d stood over %.0f blocks from, or %.0f above or below, the %d lava sources seen, %d would let the poured water run into the lava",
						rejects[6], rejects[7], CAST_POOL_REACH, CAST_RISE, pool.size(), rejects[8]) : "");
		// After a carve, an open site only the quick bound admits is the dug rock beside it, which loses the way to its
		// spots mid-cast: carve again first.
		boolean loose = best != null && !bestSure && !(best.equals(carved) && bestBack == carvedBack);
		if (loose && casting && carves > 0 && carves < MAX_CARVES && !pool.isEmpty()) {
			Portal kept = best;
			best = null;
			if (carved != null) {
				carveNote += "; the carved site was refused after the dig (" + refusal(player, level, carved, carvedBack, pool, plain) + ")";
				rejectedSites.add(carved.origin());
				carved = null;
			}
			if (carve(player, pool, plain)) return running();
			best = kept;
		}
		if (best == null && carved != null) {
			carveNote += "; the carved site was refused after the dig (" + refusal(player, level, carved, carvedBack, pool, plain) + ")";
			rejectedSites.add(carved.origin());
			carved = null;
		}
		// Nothing seen by the lava is open floor: dig a site into the rock, as a player does, before walking off.
		if (best == null && casting && carves < MAX_CARVES && !pool.isEmpty() && carve(player, pool, plain)) return running();
		if (best == null && relocations < MAX_RELOCATIONS && requested == null) return relocate(player, now);
		if (best == null)
			return fail(player, "BUILD_NO_SITE", "No flat, dry 4-wide site within " + SITE_RADIUS + " blocks of " + xyz(center) + ": " + siteRejects + nextSite());
		if (carved != null && !(best.equals(carved) && bestBack == carvedBack)) carveNote += "; the carved site was refused after the dig (" + refusal(player, level, carved, carvedBack, pool, plain) + ")";
		carved = null;
		portal = best;
		back = bestBack;
		for (int y = 4; y >= 0; y--) for (int i = 0; i <= 3; i++) {
			BlockPos cell = portal.at(i, y);
			BlockState state = known(player, cell);
			if (y == 0 && (i == 0 || i == 3)) continue;
			if (state == null || state.isAir()) continue;
			if (portal.frame().contains(cell) && state.is(Blocks.OBSIDIAN)) continue;
			clears.add(cell);
		}
		int need = 0;
		for (BlockPos cell : portal.frame()) { BlockState state = known(player, cell); if (state == null || !state.is(Blocks.OBSIDIAN)) need++; }
		int obsidian = carried(player, "minecraft:obsidian");
		LOGGER.info("[build] {} site {} axis {} mould {} (cost {}, {} pool sources known)", player.getGameProfile().name(), xyz(portal.origin()), axisName(), back, String.format(Locale.ROOT, "%.1f", bestCost), pool.size());
		if (casting) return planCast(player);
		if (obsidian < need) return short_(player, "the frame needs " + need + " obsidian, " + obsidian + " carried; " + (need - obsidian) + " more" + CAST_HINT);
		Set<BlockPos> clearing = new HashSet<>(clears);
		List<BlockPos> todo = new ArrayList<>();
		for (BlockPos cell : portal.frame()) { BlockState state = known(player, cell); if (state == null || !state.is(Blocks.OBSIDIAN)) todo.add(cell); }
		order = order(todo, portal.corners(), cell -> !clearing.contains(cell) && full(player, cell));
		if (order == null) return fail(player, "BUILD_NO_SITE", "No placement order reaches every frame cell at " + xyz(portal.origin()));
		for (Placement p : order) if (p.scaffold()) scaffolds++;
		// Spares: each corner scaffold, and one block to step up on: from the ground the eye never sees the top faces the
		// top row is placed against.
		spares = scaffolds + 1;
		siteNote = (relocations > 0 ? "walked to level ground; " : "") + "site " + xyz(portal.origin()) + " axis " + axisName() + (portal.origin().equals(center) ? "" : " (asked near " + xyz(center) + ")")
				+ ", " + clears.size() + " cells to clear, " + scaffolds + " corner scaffold" + (scaffolds == 1 ? "" : "s");
		phase = Phase.CLEAR;
		return running();
	}

	/** What to do after BUILD_NO_SITE: a cast is tied to its pool, so the answer names the pool and how near the site must be. */
	private String nextSite() {
		if (!casting || poolAt == null) return "; try another spot (at) on open ground";
		return String.format(Locale.ROOT, "; the cast needs flat open floor 4 wide within %.0f blocks of the lava at %s and at most %.0f blocks above or below it, "
				+ "and a tunnel or closed cave has none: travel_to open floor near that lava (a wider part of the cave) and build nether_portal there (at), "
				+ "or find block minecraft:lava from somewhere else for a pool in an open cave", CAST_POOL_REACH, xyz(poolAt), CAST_RISE);
	}

	/** No site here: look out wider, then walk to the flattest seen ground 6-16 blocks away and survey again. */
	private TickResult relocate(ServerPlayer player, long now) {
		ServerLevel level = (ServerLevel) player.level();
		if (wideLooks < 6) {
			if (lookAim == null) {
				double yaw = Math.toRadians(wideLooks * 60.0D + 30.0D);
				lookAim = player.getEyePosition().add(-Math.sin(yaw) * 10.0D, wideLooks % 2 == 0 ? -4.0D : 2.0D, Math.cos(yaw) * 10.0D);
			}
			releaseInput();
			if (!ServerLookController.turnToward(player, lookAim)) return running();
			var seen = SeenTerrain.of(player);
			for (BlockPos at : BlockPos.betweenClosed(center.offset(-WIDE_RADIUS, -10, -WIDE_RADIUS), center.offset(WIDE_RADIUS, 8, WIDE_RADIUS)))
				seen.known(at.getX(), at.getY(), at.getZ());
			lookAim = null;
			wideLooks++;
			return running();
		}
		BlockPos best = null;
		double bestScore = 0.0D;
		for (BlockPos at : BlockPos.betweenClosed(center.offset(-WIDE_RADIUS, -10, -WIDE_RADIUS), center.offset(WIDE_RADIUS, 8, WIDE_RADIUS))) {
			double distance = Math.sqrt(at.distSqr(center));
			if (distance < 6.0D || distance > WIDE_RADIUS + 2 || !standable(player, level, at)) continue;
			int level0 = 0;
			for (int dx = -2; dx <= 2; dx++) for (int dz = -2; dz <= 2; dz++)
				for (int dy = -1; dy <= 1; dy++) if (standable(player, level, at.offset(dx, dy, dz))) { level0++; break; }
			double score = level0 - 0.2D * distance - 0.1D * Math.abs(at.getY() - center.getY());
			if (level0 >= 12 && score > bestScore) { bestScore = score; best = at.immutable(); }
		}
		relocations++;
		wideLooks = 0;
		if (best == null) return fail(player, "BUILD_NO_SITE", "No flat, dry 4-wide site within " + SITE_RADIUS + " blocks of " + xyz(center)
				+ " (" + siteRejects + "), and no level seen ground within " + WIDE_RADIUS + " to walk to" + nextSite());
		siteNote = "no site at " + xyz(center) + ", walked toward level ground at " + xyz(best);
		center = best;
		looks = 0;
		phase = Phase.SURVEY;
		releaseInput();
		walks++;
		walk = new ServerNavigationController(Vec3.atBottomCenterOf(best), 1.0D, false, now, 30_000L);
		return running();
	}

	/** The cell behind the last "too slow to clear or unseen" reject, named in a refusal; slowState null when unseen. */
	private BlockPos slowCell;
	private BlockState slowState;

	/** Why one cast site fails the usual rules, in words: the first reject count it raises. */
	private String refusal(ServerPlayer player, ServerLevel level, Portal p, Direction wall, List<BlockPos> pool, int plain) {
		int[] rejects = new int[11];
		rejects[10] = Integer.MAX_VALUE;
		slowCell = null;
		if (siteCost(player, level, p, rejects) != Double.MAX_VALUE) castCost(player, level, p, wall, pool, plain, rejects);
		String[] why = { "no flat solid ground row", "water or lava in or beside the footprint", "a block too slow to clear or unseen cells",
				"no standing spot in front", "other", "unseen ground", "unseen or open cells behind for the mould or before the frame",
				"too far from, or above or below, the lava", "poured water would run into the lava", "short of plain blocks", "" };
		for (int k = 0; k < 10; k++) if (rejects[k] > 0) {
			if (k != 2 || slowCell == null) return why[k];
			return why[k] + ": " + (slowState == null ? "unseen " : BuiltInRegistries.BLOCK.getKey(slowState.getBlock()).getPath() + " ") + xyz(slowCell)
					+ " (frame cell " + (slowCell.getY() - p.origin().getY()) + " up)";
		}
		if (digRefusedByLava(player, siteClears(player, p, wall)) != null) return "lava heard right behind a block to clear";
		return "passed, but another site cost less";
	}

	/** The site's cost, or MAX_VALUE with the reason counted: 0 ground, 1 fluid, 2 clearing, 3 standing, 5 unseen ground. */
	private double siteCost(ServerPlayer player, ServerLevel level, Portal p, int[] rejects) {
		double cost = 0.0D;
		Direction n = p.normal();
		for (int i = 0; i <= 3; i++) {
			BlockPos ground = p.at(i, 0);
			BlockState state = known(player, ground);
			if (state == null) { rejects[5]++; return Double.MAX_VALUE; }
			if (!state.isCollisionShapeFullBlock(level, ground) || !state.getFluidState().isEmpty() || state.getBlock() instanceof EntityBlock) { rejects[0]++; return Double.MAX_VALUE; }
			if (i == 1 || i == 2) {
				// Buried under the ground row, so usually unseen: only a seen hole, water or lava rules it out.
				BlockState below = known(player, ground.below());
				if (below != null && (!below.isCollisionShapeFullBlock(level, ground.below()) || !below.getFluidState().isEmpty())) { rejects[0]++; return Double.MAX_VALUE; }
				if (!state.is(Blocks.OBSIDIAN)) {
					double ticks = clearTicks(player, level, ground, state);
					if (ticks > MAX_CLEAR_TICKS) { rejects[2]++; slowCell = ground; slowState = state; return Double.MAX_VALUE; }
					cost += 0.5D + ticks / 20.0D;
				}
			}
		}
		for (int i = 0; i <= 3; i++) for (int y = 1; y <= 4; y++) {
			BlockPos cell = p.at(i, y);
			BlockState state = known(player, cell);
			if (state == null) { rejects[2]++; slowCell = cell; slowState = null; return Double.MAX_VALUE; }
			if (!state.getFluidState().isEmpty()) { rejects[1]++; return Double.MAX_VALUE; }
			if (state.isAir()) continue;
			if (state.is(Blocks.OBSIDIAN) && p.frame().contains(cell)) { cost -= 0.5D; continue; }
			double ticks = clearTicks(player, level, cell, state);
			if (ticks > MAX_CLEAR_TICKS) { rejects[2]++; slowCell = cell; slowState = state; return Double.MAX_VALUE; }
			cost += (state.canBeReplaced() ? 0.2D : 1.0D) + ticks / 20.0D;
		}
		// Water or lava in or beside the footprint, or lava a little further out: never build there.
		for (int i = -2; i <= 5; i++) for (int y = -1; y <= 5; y++) for (int k = -2; k <= 2; k++) {
			BlockState state = known(player, p.at(i, y).relative(n, k));
			if (state == null || state.getFluidState().isEmpty()) continue;
			boolean lava = TravelBuilder.lava(state);
			if (lava || (i >= -1 && i <= 4 && k >= -1 && k <= 1)) { rejects[1]++; return Double.MAX_VALUE; }
		}
		boolean stand = false;
		for (int dy : new int[] { 0, 1, -1 }) for (int k : new int[] { 2, -2, 3, -3 }) for (int i = 1; i <= 2 && !stand; i++)
			if (standable(player, level, p.at(i, 1 + dy).relative(n, k))) { stand = true; cost += (Math.abs(k) == 2 ? 0.0D : 1.0D) + Math.abs(dy); }
		if (!stand) { rejects[3]++; return Double.MAX_VALUE; }
		return cost;
	}

	/** Ticks to clear this block with the best carried tool: 0 for air and plants, MAX_VALUE for what is never mined. */
	static double clearTicks(ServerPlayer player, ServerLevel level, BlockPos at, BlockState state) {
		if (state.isAir()) return 0.0D;
		if (state.canBeReplaced() && state.getFluidState().isEmpty()) return 1.0D;
		if (TravelBuilder.unmineable(state) != null || state.is(Blocks.OBSIDIAN)) return Double.MAX_VALUE;
		float hardness = state.getDestroySpeed(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
		double best = Double.POSITIVE_INFINITY;
		for (int slot = 0; slot < 36; slot++) best = Math.min(best, TravelBuilder.mineTicks(player.getInventory().getItem(slot), state, hardness));
		return Double.isFinite(best) ? best : Double.MAX_VALUE;
	}


	private TickResult clearTick(ServerPlayer player, long now) {
		// Water or lava a carve broke into (seen only once the cell beside it opened): the openings are plugged first.
		if (carving) { TickResult plug = plugInlets(player, "the dig opened onto it"); if (plug != null) return plug; }
		// Off the footprint first: never mine the ground the body stands on or the cells it stands in.
		if (inFootprint(player.blockPosition()) || inFootprint(player.blockPosition().below())) {
			BlockPos spot = standFor(player, eye -> true);
			if (spot == null) return fail(player, "NO_STAND_SPOT", "No seen standing spot beside the site " + xyz(portal.origin()));
			return walkTo(player, spot, now);
		}
		if (clears.isEmpty()) {
			// A whole frame needs no more placements: with the opening clear again, light it.
			if (frameWhole || frameStands(castIndex, castOrder.size())) { phase = Phase.LIGHT; return running(); }
			if (carving) {
				// The rock left behind the dig and under it is judged from sight: look at each first.
				if (!carveLooked) {
					carveLooked = true;
					carveLooks.addAll(wallCells(portal, back));
					for (int i = 0; i <= 3; i++) carveLooks.add(portal.at(i, 0));
				}
				while (!carveLooks.isEmpty() && known(player, carveLooks.get(0)) != null) carveLooks.remove(0);
				if (!carveLooks.isEmpty()) {
					BlockPos cell = carveLooks.get(0);
					if (!cell.equals(lookCell)) { lookCell = cell.immutable(); cellTicks = 0; }
					if (cellTicks++ < 10) { releaseInput(); ServerLookController.turnToward(player, Vec3.atCenterOf(cell)); return running(); }
					carveLooks.remove(0);
					return running();
				}
				// Chosen at once: sight memory lasts 10 s, and a full look round outlasts it, forgetting the rock just looked at.
				carveLooked = false;
				carving = false; center = carveStand; portal = null; lookAim = null; phase = Phase.SURVEY;
				return chooseSite(player, now);
			}
			if (clearThenCast) { clearThenCast = false; phase = Phase.CAST; return running(); }
			if (spareCount(player) < spares) { phase = Phase.COLLECT; return running(); }
			phase = Phase.PLACE;
			return running();
		}
		// A carve digs into rock no eye has seen: the next cell the dig has opened to view goes first.
		if (carving && known(player, clears.get(0)) == null) for (int k = 1; k < clears.size(); k++) if (known(player, clears.get(k)) != null) {
			clears.add(0, clears.remove(k));
			break;
		}
		BlockPos cell = clears.get(0);
		BlockState state = known(player, cell);
		if (state == null) return observe(player, cell, now);
		if (state.isAir()) { BlockPos open = clears.remove(0); if (carving) carveOpened.add(open); return running(); }
		if (!state.getFluidState().isEmpty() && carving && !frameWhole && rejectedSites.size() < 3) return chooseAgain(player, now, "water or lava at " + xyz(cell));
		if (!state.getFluidState().isEmpty()) return fail(player, "BUILD_BLOCKED", "Water or lava flowed into the site at " + xyz(cell));
		Vec3 eye = player.getEyePosition();
		if (TargetSightline.block(player.level(), CollisionContext.of(player), eye, cell, player.blockInteractionRange(), null) == null) {
			BlockPos spot = standFor(player, e -> TargetSightline.block(player.level(), CollisionContext.of(player), e, cell, player.blockInteractionRange() - 0.3D, null) != null);
			if (spot == null) return fail(player, "NO_STAND_SPOT", "No seen standing spot reaches " + describe(state) + " at " + xyz(cell) + lastWalk());
			return walkTo(player, spot, now);
		}
		releaseInput();
		try {
			return startChild(player, Child.CLEAR, environment.clear(player, cell, Math.min(20_000L, Math.max(1L, deadline - now))));
		} catch (AgentDomainException refused) {
			if ("TARGET_NOT_VISIBLE".equals(refused.code()) && cellTicks++ < 20) return running();
			if (carving) { TickResult plug = plugInlets(player, refused.code() + " at " + xyz(cell)); if (plug != null) return plug; }
			if (casting && !frameWhole && index == 0 && castIndex == 0 && rejectedSites.size() < 3) return chooseAgain(player, now, refused.code() + " at " + xyz(cell));
			return fail(player, refused.code(), "Clearing " + describe(state) + " at " + xyz(cell) + ": " + refused.getMessage());
		}
	}

	/** Blocks dropped by the clearing (the dirt of the bottom row) become the spares when too few are carried. */
	private TickResult collectTick(ServerPlayer player, long now) {
		if (spareCount(player) >= spares) { phase = Phase.PLACE; return running(); }
		if (collectTries++ < 8) {
			AABB around = new AABB(Vec3.atCenterOf(portal.at(1, 0)), Vec3.atCenterOf(portal.at(2, 0))).inflate(5.0D);
			ItemEntity drop = player.level().getEntitiesOfClass(ItemEntity.class, around, item -> item.isAlive() && scaffoldBlock(item.getItem()) && !skippedDrops.contains(item.getUUID()))
					.stream().min(Comparator.comparingDouble(player::distanceToSqr)).orElse(null);
			if (drop != null) {
				// Vanilla picks a drop up on contact: the body walks into its cell (the dug ground row lies a step down).
				if (player.getBoundingBox().inflate(1.0D, 0.5D, 1.0D).intersects(drop.getBoundingBox())) { releaseInput(); pause = 10; return running(); }
				BlockPos hole = drop.blockPosition();
				BlockPos lip = holeLip(player, hole);
				if (lip != null) {
					GridPosition feet = ServerTravelController.feet(player);
					if (feet.x() != lip.getX() || feet.y() != lip.getY() || feet.z() != lip.getZ()) {
						if (walks >= MAX_WALKS) return short_(player, "the dug blocks lie in a hole the body could not reach the rim of" + lastWalk());
						releaseInput();
						walks++;
						walk = new ServerNavigationController(Vec3.atBottomCenterOf(lip), 0.3D, false, now, 8_000L);
						return running();
					}
					if (known(player, hole.below()) == null && lookTicks++ < 15) {
						releaseInput();
						ServerLookController.turnToward(player, Vec3.atCenterOf(hole.below()).add(0.0D, 0.5D, 0.0D));
						collectTries--;
						return running();
					}
					lookTicks = 0;
					if (!safeHoleLanding(cell -> known(player, cell), player.level(), feet, hole)) { skippedDrops.add(drop.getUUID()); return running(); }
					double dx = hole.getX() + 0.5D - player.getX(), dz = hole.getZ() + 0.5D - player.getZ();
					if (collectSteps++ < 40) {
						// Toward the middle of the hole: pathfinding will not enter a one-wide hole, and pickup reaches only
						// half a block below the feet.
						collectTries--;
						apply(player, new AgentInputStates.MotorTarget(player.getYRot(), 30.0F, true, false, false, (float) Math.toDegrees(Math.atan2(-dx, dz))), false, now);
						return running();
					}
					skippedDrops.add(drop.getUUID());
					return running();
				}
				releaseInput();
				walks++;
				walk = new ServerNavigationController(drop.position(), 0.3D, false, now, 8_000L);
				return running();
			}
		}
		int have = spareCount(player);
		// One spare short still builds when the ground offers a higher spot; none at all cannot reach the top row.
		if (have >= (casting ? mouldBlocks : Math.max(1, scaffolds))) { phase = Phase.PLACE; return running(); }
		if (casting) return short_(player, "the cast's mould needs " + mouldBlocks + " plain blocks (dirt, cobblestone...) and 1 to step up on; "
				+ have + " carried and no dropped block nearby; " + (spares - have) + " more" + lastWalk());
		return short_(player, "the top row needs " + spares + " plain blocks (dirt, cobblestone...): " + scaffolds + " as a corner scaffold and 1 to step up on; "
				+ have + " carried and no dropped block nearby; " + (spares - have) + " more" + lastWalk());
	}

	/** Whether the body may step down one block into {@code hole} for a drop: seen open and dry, over a seen sturdy floor. */
	public static boolean safeHoleLanding(java.util.function.Function<BlockPos, BlockState> known, net.minecraft.world.level.BlockGetter shapes,
			GridPosition feet, BlockPos hole) {
		if (hole.getY() != feet.y() - 1) return false;
		for (BlockPos open : new BlockPos[] { hole, hole.above() }) {
			BlockState state = known.apply(open);
			if (state == null || !state.getCollisionShape(shapes, open).isEmpty() || !state.getFluidState().isEmpty() || TravelBuilder.fire(state)) return false;
		}
		BlockState floor = known.apply(hole.below());
		return floor != null && floor.isFaceSturdy(shapes, hole.below(), Direction.UP) && floor.getFluidState().isEmpty()
				&& !floor.is(Blocks.MAGMA_BLOCK) && !TravelBuilder.lava(floor);
	}

	/** The seen standing cell beside a hole holding a drop, one block above it and nearest the body, or null. */
	private BlockPos holeLip(ServerPlayer player, BlockPos hole) {
		BlockState over = known(player, hole.above());
		if (over == null || !over.getCollisionShape(player.level(), hole.above()).isEmpty()) return null;
		BlockState inside = known(player, hole);
		if (inside != null && !inside.getCollisionShape(player.level(), hole).isEmpty()) return null;
		BlockPos best = null;
		for (Direction side : Direction.Plane.HORIZONTAL) {
			BlockPos rim = hole.relative(side).above();
			if (!standable(player, (ServerLevel) player.level(), rim)) continue;
			if (best == null || rim.distSqr(player.blockPosition()) < best.distSqr(player.blockPosition())) best = rim.immutable();
		}
		return best;
	}

	/** Spare blocks for scaffolds and steps: plain blocks, then obsidian beyond what the frame still needs. */
	private int spareCount(ServerPlayer player) {
		int plain = 0;
		Set<String> seen = new HashSet<>();
		for (int slot = 0; slot < 36; slot++) {
			ItemStack stack = player.getInventory().getItem(slot);
			if (!scaffoldBlock(stack)) continue;
			String id = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
			if (seen.add(id)) plain += carried(player, id);
		}
		return plain + Math.max(0, carried(player, "minecraft:obsidian") - frameLeft(player));
	}

	private String spareItem(ServerPlayer player) {
		String plain = plainBlock(player, true);
		if (plain != null) return plain;
		return carried(player, "minecraft:obsidian") > frameLeft(player) ? "minecraft:obsidian" : null;
	}

	private int frameLeft(ServerPlayer player) {
		if (portal == null) return 0;
		int left = 0;
		for (BlockPos cell : portal.frame()) { BlockState state = known(player, cell); if (state == null || !state.is(Blocks.OBSIDIAN)) left++; }
		return left;
	}

	private TickResult placeTick(ServerPlayer player, long now) {
		if (index >= order.size()) {
			releaseInput();
			if (casting) for (BlockPos cell : mould) if (full(player, cell)) madeSolid.add(cell);
			phase = casting ? Phase.CAST : Phase.LIGHT;
			return running();
		}
		Placement p = order.get(index);
		BlockState state = known(player, p.at());
		if (state != null && (p.scaffold() || casting ? full(player, p.at()) : state.is(Blocks.OBSIDIAN))) { index++; cellTicks = 0; jumping = false; return running(); }
		if (state != null && !state.canBeReplaced()) { clears.add(0, p.at()); phase = Phase.CLEAR; return running(); }
		String item = casting ? mouldItem(player) : p.scaffold() ? spareItem(player) : material;
		if (item == null || carried(player, item) == 0)
			return short_(player, casting ? "the mould at " + xyz(p.at()) + " needs 1 plain block (dirt, cobblestone...), none left"
					: p.scaffold() ? "the corner scaffold at " + xyz(p.at()) + " needs 1 plain block (dirt, cobblestone...), none left"
					: "ran out of obsidian at " + xyz(p.at()) + " (" + frameLeft(player) + " frame cells left)");
		if (stepAt != null) {
			BlockPos at = stepAt;
			stepAt = null;
			if (player.blockPosition().equals(at) && player.onGround()) {
				String spare = spareItem(player);
				if (spare == null) return short_(player, "reaching " + xyz(p.at()) + " needs 1 plain block to step up on, none left");
				steps++;
				startY = at.getY();
				pillarGoal = at.getY() + 1;
				pillarReturn = Phase.PLACE;
				moveStage = 0;
				phase = Phase.PILLAR;
				return running();
			}
		}
		if (player.getBoundingBox().intersects(new AABB(p.at()))) {
			BlockPos spot = standFor(player, eye -> sees(player, eye, p.at()) || sees(player, eye.add(0.0D, 1.0D, 0.0D), p.at()));
			if (spot == null) return fail(player, "NO_STAND_SPOT", "The body stands in frame cell " + xyz(p.at()) + " and no spot reaches it");
			return walkTo(player, spot, now);
		}
		Vec3 aim = null;
		try { aim = environment.aim(player, p.at(), Direction.UP, item); }
		catch (AgentDomainException blocked) { refusal = blocked.code() + ": " + blocked.getMessage(); }
		if (aim == null && !jumping) {
			if (!player.onGround()) return running();
			if (cellTicks < CELL_TICKS && sees(player, player.getEyePosition().add(0.0D, 1.0D, 0.0D), p.at())) jumping = true;
			else return reposition(player, p, now);
		}
		if (++cellTicks > CELL_TICKS * 2) {
			jumping = false;
			cellTicks = 0;
			triedSpots.add(player.blockPosition().immutable());
			return reposition(player, p, now);
		}
		Vec3 target = aim != null ? aim : supportPoint(player, p.at());
		if (!turn(player, target, jumping && player.onGround()) || aim == null) return running();
		if (!jumping && !player.onGround()) return running();
		String why = place(player, p.at(), item);
		if (why == null) {
			placed++;
			index++;
			cellTicks = 0;
			jumping = false;
			pause = 2;
		} else refusal = why;
		return running();
	}

	private TickResult reposition(ServerPlayer player, Placement p, long now) {
		BlockPos spot = standFor(player, eye -> sees(player, eye, p.at()) || sees(player, eye.add(0.0D, 1.0D, 0.0D), p.at()));
		if (spot != null) return walkTo(player, spot, now);
		if (steps >= 3) return fail(player, "NO_STAND_SPOT", "No spot reaches a face to place " + xyz(p.at()) + " against after " + steps + " steps up; " + refusal + lastWalk());
		BlockPos raised = raisedSpot(player);
		if (raised == null) return fail(player, "NO_STAND_SPOT", "No seen spot, even one block up, reaches a face to place " + xyz(p.at()) + " against; " + refusal + lastWalk());
		if (spareItem(player) == null) return short_(player, "reaching " + xyz(p.at()) + " needs 1 plain block to step up on (dirt, cobblestone...), none carried");
		stepAt = raised;
		if (raised.equals(player.blockPosition())) return running();
		return walkTo(player, raised, now);
	}

	/** A seen spot one block higher, chosen by how many placements left an eye there could make, standing or jumping. */
	private BlockPos raisedSpot(ServerPlayer player) {
		ServerLevel level = (ServerLevel) player.level();
		BlockPos around = portal.at(1, 1);
		BlockPos best = null;
		double bestScore = 0.0D;
		Set<BlockPos> solidLater = new HashSet<>();
		for (int i = 0; i < index; i++) solidLater.add(order.get(i).at());
		for (BlockPos at : BlockPos.betweenClosed(around.offset(-4, -2, -4), around.offset(4, 2, 4))) {
			if (blocked(at) || blocked(at.above()) || blocked(at.above(2)) || !standable(player, level, at)) continue;
			BlockState head = known(player, at.above(2));
			if (head == null || !head.getCollisionShape(level, at.above(2)).isEmpty() || !head.getFluidState().isEmpty()) continue;
			Vec3 eye = Vec3.atBottomCenterOf(at).add(0.0D, player.getEyeHeight() + 1.0D, 0.0D);
			Set<BlockPos> solid = new HashSet<>(solidLater);
			int reached = 0;
			for (int i = index; i < order.size(); i++) {
				BlockPos cell = order.get(i).at();
				if (outsideFace(player, eye, cell, solid) || outsideFace(player, eye.add(0.0D, 1.0D, 0.0D), cell, solid)) reached++;
				else break;
				solid.add(cell);
			}
			double score = reached - 0.05D * Vec3.atBottomCenterOf(at).distanceTo(player.position());
			if (reached > 0 && score > bestScore) { bestScore = score; best = at.immutable(); }
		}
		return best;
	}

	/** Geometry only: the eye sits outside a support face toward the cell, within reach. */
	private boolean outsideFace(ServerPlayer player, Vec3 eye, BlockPos cell, Set<BlockPos> planned) {
		for (Direction side : Direction.values()) {
			BlockPos support = cell.relative(side);
			if (!planned.contains(support) && !full(player, support)) continue;
			Direction face = side.getOpposite();
			Vec3 center = Vec3.atCenterOf(support).add(face.getStepX() * 0.5D, face.getStepY() * 0.5D, face.getStepZ() * 0.5D);
			double outside = (eye.x - center.x) * face.getStepX() + (eye.y - center.y) * face.getStepY() + (eye.z - center.z) * face.getStepZ();
			if (outside > 0.05D && eye.distanceTo(center) <= player.blockInteractionRange() - 0.3D) return true;
		}
		return false;
	}

	private boolean sees(ServerPlayer player, Vec3 eye, BlockPos cell) {
		double reach = player.blockInteractionRange() - 0.3D;
		for (Direction side : Direction.values()) {
			BlockPos support = cell.relative(side);
			if (!full(player, support)) continue;
			if (TargetSightline.block(player.level(), CollisionContext.of(player), eye, support, reach, side.getOpposite()) != null) return true;
		}
		return false;
	}

	/** The centre of a solid neighbour's face toward the cell, for a turn before a jump brings it into sight. */
	private Vec3 supportPoint(ServerPlayer player, BlockPos cell) {
		for (Direction side : new Direction[] { Direction.DOWN, Direction.WEST, Direction.EAST, Direction.NORTH, Direction.SOUTH, Direction.UP }) {
			BlockPos support = cell.relative(side);
			if (full(player, support)) return Vec3.atCenterOf(cell).add(side.getStepX() * 0.499D, side.getStepY() * 0.499D, side.getStepZ() * 0.499D);
		}
		return Vec3.atCenterOf(cell);
	}


	private TickResult lightTick(ServerPlayer player, long now) {
		for (BlockPos cell : portal.interior()) {
			BlockState state = known(player, cell);
			if (state != null && state.is(Blocks.NETHER_PORTAL)) {
				releaseInput();
				Vec3 step = Vec3.atBottomCenterOf(portal.at(1, 1));
				return end(player, TickResult.succeeded("PORTAL_LIT", facts(player) + "; the portal at " + xyz(portal.origin()) + " axis " + axisName()
						+ " is lit; step into the opening at " + xyz(portal.at(1, 1)) + String.format(Locale.ROOT, " (%.1f, %.1f, %.1f)", step.x, step.y, step.z) + " and wait 4 s to cross"));
			}
		}
		for (BlockPos cell : portal.frame()) {
			BlockState state = known(player, cell);
			// The cast that made this frame counted all ten cells: only one seen now as something else says it is not whole.
			if (frameWhole && (state == null || !state.is(Blocks.OBSIDIAN) && !SeenTerrain.of(player).seesNow(cell.getX(), cell.getY(), cell.getZ()))) continue;
			if (state == null) return observe(player, cell, now);
			if (!state.is(Blocks.OBSIDIAN)) return fail(player, "BUILD_BLOCKED", "Frame cell " + xyz(cell) + " holds " + describe(state) + ", not obsidian");
		}
		if (lightWait > 0) {
			if (++lightWait > 20) {
				lightWait = 0;
				for (BlockPos cell : portal.interior()) {
					BlockState state = known(player, cell);
					if (state != null && TravelBuilder.fire(state)) { clears.add(cell); }
				}
				if (!clears.isEmpty()) { phase = Phase.CLEAR; return running(); }
			}
			return running();
		}
		for (BlockPos cell : portal.interior()) {
			BlockState state = known(player, cell);
			if (state == null) return observe(player, cell, now);
			// Cast water still draining down the opening: it goes on its own within a few seconds.
			if (!state.getFluidState().isEmpty() && !TravelBuilder.lava(state)) {
				if (drainTicks++ < 200) { releaseInput(); ServerLookController.turnToward(player, Vec3.atCenterOf(cell)); return running(); }
				return fail(player, "BUILD_BLOCKED", "Water stays in the opening at " + xyz(cell) + (pouredWater == null ? "" : "; a poured source is at " + xyz(pouredWater)));
			}
			if (!state.isAir() && !TravelBuilder.fire(state)) { clears.add(cell); phase = Phase.CLEAR; return running(); }
		}
		if (lightTries >= 3) return fail(player, "PORTAL_NOT_LIT", "Three lights left the frame unlit");
		String lighter = lighter(player);
		if (lighter == null) return short_(player, "lighting the portal needs 1 flint_and_steel (or a fire_charge), none left");
		BlockHitResult face = lightFace(player, player.getEyePosition());
		if (face == null || inFootprint(player.blockPosition())) {
			BlockPos spot = standFor(player, eye -> lightFace(player, eye) != null);
			if (spot == null) return fail(player, "NO_STAND_SPOT", "No seen standing spot sees an inner face of the frame" + lastWalk());
			return walkTo(player, spot, now);
		}
		int slot = slot(player, lighter);
		if (slot >= 9) {
			releaseInput();
			var swap = dev.agaminggod.mineagen.server.runtime.AdvancedInteractionService.swapIntoHotbar(player, slot, player.getInventory().getSelectedSlot());
			if (swap != null) return fail(player, swap.reasonCode(), swap.message());
			pause = 1;
			return running();
		}
		if (player.getInventory().getSelectedSlot() != slot) { player.getInventory().setSelectedSlot(slot); pause = 1; return running(); }
		if (!turn(player, face.getLocation(), false)) return running();
		BlockHitResult hit = TravelBuilder.crosshair(player);
		if (hit == null || !hit.getBlockPos().equals(face.getBlockPos()) || hit.getDirection() != face.getDirection()) {
			if (++cellTicks > CELL_TICKS) { cellTicks = 0; triedSpots.add(player.blockPosition()); BlockPos spot = standFor(player, eye -> lightFace(player, eye) != null); if (spot != null) return walkTo(player, spot, now); }
			return running();
		}
		TravelBuilder.click(player, hit);
		lightTries++;
		lightWait = 1;
		cellTicks = 0;
		return running();
	}

	private BlockHitResult lightFace(ServerPlayer player, Vec3 eye) {
		Direction forward = portal.axis() == Direction.Axis.Z ? Direction.SOUTH : Direction.EAST;
		List<BlockHitResult> faces = new ArrayList<>();
		for (int i = 1; i <= 2; i++) faces.add(new BlockHitResult(Vec3.ZERO, Direction.UP, portal.at(i, 0), false));
		for (int y = 1; y <= 3; y++) {
			faces.add(new BlockHitResult(Vec3.ZERO, forward, portal.at(0, y), false));
			faces.add(new BlockHitResult(Vec3.ZERO, forward.getOpposite(), portal.at(3, y), false));
		}
		for (int i = 1; i <= 2; i++) faces.add(new BlockHitResult(Vec3.ZERO, Direction.DOWN, portal.at(i, 4), false));
		for (BlockHitResult f : faces) {
			Vec3 aim = TargetSightline.block(player.level(), CollisionContext.of(player), eye, f.getBlockPos(), player.blockInteractionRange() - 0.2D, f.getDirection());
			if (aim != null) return new BlockHitResult(aim, f.getDirection(), f.getBlockPos(), false);
		}
		return null;
	}


	/**
	 * Opens the pool's surface as a player does before a cast: while fewer than {@link #UNCOVER_TARGET} open sources are in
	 * view, mine the next block lying on the pool (lava under a block never flows up). Then the site survey.
	 */
	private TickResult uncoverTick(ServerPlayer player, long now) {
		if (walksBeforeUncover < 0) walksBeforeUncover = walks;
		// Eyes on the pool first: a walk here turned them away, and sight of it fades in 10 s.
		if (uncoverLooks < 12 && poolAt != null) { uncoverLooks++; releaseInput(); ServerLookController.turnToward(player, Vec3.atCenterOf(poolAt)); return running(); }
		int open = openSources(player);
		BlockPos cell = open >= UNCOVER_TARGET || uncovers >= MAX_UNCOVERS ? null : nextUncover(player);
		if (cell == null) {
			walks = walksBeforeUncover + Math.min(uncoverWalks, 2);
			uncoverNote = String.format(Locale.ROOT, "%d open lava source(s) in view after opening %d block(s) over the pool", open, uncovers);
			phase = Phase.SURVEY;
			return running();
		}
		ServerLevel level = (ServerLevel) player.level();
		if (known(player, cell) == null) {
			if (!cell.equals(lookCell)) { lookCell = cell.immutable(); lookTicks = 0; }
			if (lookTicks++ < 15) { releaseInput(); ServerLookController.turnToward(player, Vec3.atCenterOf(cell)); return running(); }
			uncoverDead.add(cell);
			return running();
		}
		BlockState state = known(player, cell);
		if (state.isAir() || !state.getFluidState().isEmpty()) { uncoverDead.add(cell); return running(); }
		if (TargetSightline.block(level, CollisionContext.of(player), player.getEyePosition(), cell, player.blockInteractionRange() - 0.3D, null) == null) {
			BlockPos spot = uncoverWalks < 6 ? standFor(player, eye -> TargetSightline.block(level, CollisionContext.of(player), eye, cell, player.blockInteractionRange() - 0.3D, null) != null) : null;
			if (spot == null) { uncoverDead.add(cell); return running(); }
			uncoverWalks++;
			return walkTo(player, spot, now);
		}
		uncoverCell = cell;
		uncoverForFetch = false;
		releaseInput();
		try {
			return startChild(player, Child.UNCOVER, environment.uncover(player, cell, Math.min(15_000L, Math.max(1L, deadline - now))));
		} catch (AgentDomainException refused) {
			uncoverDead.add(cell);
			return running();
		}
	}

	private int openSources(ServerPlayer player) {
		int open = 0;
		for (BlockPos source : lavaSources(player, player.blockPosition(), (int) CAST_POOL_REACH)) {
			BlockState over = known(player, source.above());
			if (over != null && (over.isAir() || TravelBuilder.lava(over) && !over.getFluidState().isSource())) open++;
		}
		return open;
	}

	/**
	 * The next block to open over the pool, nearest the eye first: one on a seen source or beside an opened one; never the
	 * body's own cells or the ground under it, nor one with fluid seen beside or above it.
	 */
	private BlockPos nextUncover(ServerPlayer player) {
		ServerLevel level = (ServerLevel) player.level();
		Set<BlockPos> candidates = new HashSet<>();
		// Open over lava: what this build opened, and any seen source with air on it (the block find opened, a cave's pool).
		Set<BlockPos> openOver = new HashSet<>();
		for (BlockPos opened : uncovered) if (lavaSource(known(player, opened.below()))) openOver.add(opened);
		for (BlockPos source : castPool(player, player.blockPosition(), 8)) {
			BlockState over = known(player, source.above());
			if (over != null && over.isAir()) openOver.add(source.above()); else candidates.add(source.above());
		}
		for (BlockPos opened : openOver) for (Direction side : Direction.Plane.HORIZONTAL) candidates.add(opened.relative(side));
		BlockPos feet = player.blockPosition();
		Vec3 eye = player.getEyePosition();
		BlockPos best = null;
		double bestCost = Double.MAX_VALUE;
		for (BlockPos cell : candidates) {
			if (uncovered.contains(cell) || uncoverDead.contains(cell) || cell.equals(feet) || cell.equals(feet.above()) || cell.equals(feet.below())) continue;
			BlockState state = known(player, cell);
			// Unseen is looked at when its turn comes.
			if (state != null && (state.isAir() || !state.getFluidState().isEmpty() || clearTicks(player, level, cell, state) > MAX_CLEAR_TICKS)) continue;
			if (Vec3.atCenterOf(cell).distanceTo(eye) > player.blockInteractionRange() + 3.0D) continue;
			boolean wet = false;
			for (Direction side : Direction.values()) {
				if (side == Direction.DOWN) continue;
				BlockState next = known(player, cell.relative(side));
				if (next != null && !next.getFluidState().isEmpty()) wet = true;
			}
			if (wet) continue;
			// Next to blocks already opened first: one window, not holes all round the body.
			double cost = Vec3.atCenterOf(cell).distanceTo(eye) - (lavaSource(known(player, cell.below())) ? 2.0D : 0.0D);
			if (cost < bestCost) { bestCost = cost; best = cell.immutable(); }
		}
		return best;
	}

	/** Walks to the cast center first when the pool was seen from afar (find stops at the first sighting). */
	private TickResult approach(ServerPlayer player, long now) {
		if (lavaWithin(player, player.blockPosition(), 2) && approaches < 3) {
			approaches++;
			BlockPos away = null;
			double best = Double.MAX_VALUE;
			ServerLevel level = (ServerLevel) player.level();
			for (BlockPos at : BlockPos.betweenClosed(player.blockPosition().offset(-6, -2, -6), player.blockPosition().offset(6, 2, 6))) {
				if (!standable(player, level, at) || lavaWithin(player, at, 3)) continue;
				double cost = Math.sqrt(at.distSqr(player.blockPosition()));
				if (cost < best) { best = cost; away = at.immutable(); }
			}
			if (away != null) { releaseInput(); walks++; walk = new ServerNavigationController(Vec3.atBottomCenterOf(away), 0.5D, false, now, 15_000L); return running(); }
		}
		double dx = center.getX() + 0.5D - player.getX(), dz = center.getZ() + 0.5D - player.getZ();
		boolean level = Math.abs(center.getY() - player.blockPosition().getY()) <= 3;
		if (!casting || Math.sqrt(dx * dx + dz * dz) <= 6.0D && level || approaches >= 3) { phase = casting ? Phase.UNCOVER : Phase.SURVEY; return running(); }
		approaches++;
		releaseInput();
		walks++;
		walk = new ServerNavigationController(Vec3.atBottomCenterOf(center), 3.0D, false, now, 45_000L);
		return running();
	}

	private boolean lavaWithin(ServerPlayer player, BlockPos feet, int r) {
		for (BlockPos at : BlockPos.betweenClosed(feet.offset(-r, -1, -r), feet.offset(r, 2, r)))
			if (TravelBuilder.lava(known(player, at))) return true;
		return false;
	}

	/** Where to look for a site: about 5 blocks from the pool toward the body, on seen standing ground when there is some. */
	private BlockPos castCenter(ServerPlayer player, BlockPos pool) {
		double dx = player.getX() - (pool.getX() + 0.5D), dz = player.getZ() - (pool.getZ() + 0.5D);
		double length = Math.sqrt(dx * dx + dz * dz);
		if (length < 6.0D && Math.abs(player.blockPosition().getY() - pool.getY() - 1) <= 3) return player.blockPosition();
		if (length < 1.0D) { dx = 1.0D; length = 1.0D; }
		BlockPos guess = BlockPos.containing(pool.getX() + 0.5D + dx / length * 5.0D, pool.getY() + 1, pool.getZ() + 0.5D + dz / length * 5.0D);
		ServerLevel level = (ServerLevel) player.level();
		BlockPos best = null;
		double bestCost = Double.MAX_VALUE;
		// Seen ground near the pool's own level: the ten trips are walked between the frame and the shore.
		for (BlockPos at : BlockPos.betweenClosed(guess.offset(-6, -6, -6), guess.offset(6, 6, 6))) {
			if (!standable(player, level, at)) continue;
			double cost = Math.sqrt(at.distSqr(guess)) + 2.0D * Math.max(0, Math.abs(at.getY() - pool.getY() - 1) - 1);
			if (cost < bestCost) { bestCost = cost; best = at.immutable(); }
		}
		return best != null ? best : guess;
	}

	private List<BlockPos> lavaSources(ServerPlayer player, BlockPos around, int radius) {
		SeenTerrain.Reader<BlockState> seen = SeenTerrain.of(player);
		Level level = player.level();
		List<BlockPos> out = new ArrayList<>();
		Vec3 eye = player.getEyePosition();
		for (BlockPos at : BlockPos.betweenClosed(around.offset(-radius, -16, -radius), around.offset(radius, 8, radius))) {
			if (!lavaSource(level.getBlockState(at)) && !lavaSource(seen.recalled(at.getX(), at.getY(), at.getZ()))) continue;
			if (lavaSource(seen.known(at.getX(), at.getY(), at.getZ()))) out.add(at.immutable());
			// Seen only as its spill: the empty bucket reaches it through the flow, so it is kept as the pool a bucket can take.
			else if (BucketReach.throughFlow(level, CollisionContext.of(player), eye, player.blockInteractionRange(), at)) {
				out.add(at.immutable());
				if (poolMemory.size() < 4096) poolMemory.add(at.immutable());
			}
		}
		out.sort(Comparator.comparingDouble(at -> Vec3.atCenterOf(at).distanceToSqr(eye)));
		PoolMemory.saw(player, out);
		// Remember the pool's surface (open-topped, or under flowing lava), the sources a bucket can reach.
		for (BlockPos at : out) {
			if (poolMemory.size() >= 4096) break;
			BlockState over = seen.known(at.getX(), at.getY() + 1, at.getZ());
			if (over != null && (over.isAir() || TravelBuilder.lava(over) && !over.getFluidState().isSource())) poolMemory.add(at);
		}
		return out;
	}

	/** The pool a site is judged against: sources seen now, and those this build saw that are not seen gone (sight memory fades in 10 s). */
	private List<BlockPos> castPool(ServerPlayer player, BlockPos around, int radius) {
		List<BlockPos> pool = new ArrayList<>(lavaSources(player, around, radius));
		Set<BlockPos> listed = new HashSet<>(pool);
		for (BlockPos at : poolMemory) {
			if (listed.contains(at) || Math.abs(at.getX() - around.getX()) > radius || Math.abs(at.getZ() - around.getZ()) > radius) continue;
			BlockState state = known(player, at);
			if (state == null || lavaSource(state)) pool.add(at);
		}
		return pool;
	}

	private static boolean lavaSource(BlockState state) {
		return state != null && state.getFluidState().isSource() && state.getFluidState().getType().isSame(Fluids.LAVA);
	}

	/**
	 * The mould behind a cast frame on side {@code wall}: behind the opening's columns, rows 1-4, and behind the side
	 * columns' top two rows. The bottom row and lower side cells take their lava on the block below.
	 */
	static List<BlockPos> wallCells(Portal p, Direction wall) {
		List<BlockPos> cells = new ArrayList<>();
		for (int y = 1; y <= 4; y++) for (int i = 1; i <= 2; i++) cells.add(p.at(i, y).relative(wall));
		for (int y = 3; y <= 4; y++) for (int i : new int[] { 0, 3 }) cells.add(p.at(i, y).relative(wall));
		return cells;
	}

	/** The frame cells in casting order, each with the open cell its water goes into (water below a lava source does not cast it). */
	static List<BlockPos[]> castPairs(Portal p) {
		List<BlockPos[]> pairs = new ArrayList<>();
		pairs.add(new BlockPos[] { p.at(1, 0), p.at(1, 1) });
		pairs.add(new BlockPos[] { p.at(2, 0), p.at(2, 1) });
		for (int y = 1; y <= 3; y++) {
			pairs.add(new BlockPos[] { p.at(0, y), p.at(1, y) });
			pairs.add(new BlockPos[] { p.at(3, y), p.at(2, y) });
		}
		pairs.add(new BlockPos[] { p.at(1, 4), p.at(0, 4) });
		pairs.add(new BlockPos[] { p.at(2, 4), p.at(3, 4) });
		return pairs;
	}

	static int castBlocks(int mouldCells) {
		return Math.max(0, mouldCells + 1 - 2);
	}

	/**
	 * A cast site's added cost with the mould on side {@code wall}, or MAX_VALUE: 6 the mould cells, 7 too far from the lava,
	 * 8 the water's run, 9 a site fit in every way but the plain blocks carried, with 10 the fewest such a site needs.
	 */
	private double castCost(ServerPlayer player, ServerLevel level, Portal p, Direction wall, List<BlockPos> pool, int plain, int[] rejects) {
		int blocks = 0;
		for (BlockPos cell : wallCells(p, wall)) {
			BlockState state = known(player, cell);
			if (state == null || !state.getFluidState().isEmpty()) { rejects[6]++; return Double.MAX_VALUE; }
			if (state.isCollisionShapeFullBlock(level, cell)) continue;
			if (!state.isAir() && !state.canBeReplaced()) { rejects[6]++; return Double.MAX_VALUE; }
			blocks++;
		}
		// The mould's first row stands on the ground behind the frame; where it is rock already (a carved wall) nothing is placed.
		for (int i = 1; i <= 2; i++)
			if (!full(player, p.at(i, 1).relative(wall)) && !full(player, p.at(i, 0).relative(wall))) { rejects[6]++; return Double.MAX_VALUE; }
		Direction front = wall.getOpposite();
		// The cells just in front of the frame carry every pour's sight line to the mould: open, or mined first.
		double clearing = 0.0D;
		for (int i = 0; i <= 3; i++) for (int y = 1; y <= 4; y++) {
			BlockPos cell = p.at(i, y).relative(front);
			BlockState state = known(player, cell);
			if (state == null || !state.getFluidState().isEmpty()) { rejects[6]++; return Double.MAX_VALUE; }
			if (state.isAir()) continue;
			double ticks = clearTicks(player, level, cell, state);
			if (ticks > MAX_CLEAR_TICKS) { rejects[6]++; return Double.MAX_VALUE; }
			clearing += 0.5D + ticks / 20.0D;
		}
		boolean stand = false;
		for (int dy : new int[] { 0, 1, -1 }) for (int k : new int[] { 2, 3 }) for (int i = 0; i <= 3 && !stand; i++)
			if (standable(player, level, p.at(i, 1 + dy).relative(front, k))) stand = true;
		if (!stand) { rejects[3]++; return Double.MAX_VALUE; }
		Vec3 mid = Vec3.atCenterOf(p.at(1, 1));
		double near = Double.MAX_VALUE, rise = 0.0D;
		BlockPos nearest = null;
		for (BlockPos source : pool) {
			double d = Vec3.atCenterOf(source).distanceTo(mid);
			if (d < near) { near = d; rise = Math.abs(p.at(1, 1).getY() - 1 - source.getY()); nearest = source; }
		}
		// Ten trips there and back: a pool far below or above the frame's ground is a climb travel may not make each time.
		if (near > CAST_POOL_REACH || rise > CAST_RISE) { rejects[7]++; return Double.MAX_VALUE; }
		// The poured water must not run into the pool: lava it meets is cast to obsidian, out of a bucket's use.
		if (spillMeetsLava(cell -> known(player, cell), p, wall, QUICK_SPILL_CELLS)) { rejects[8]++; return Double.MAX_VALUE; }
		// Last, so a site refused here lacks only blocks.
		int need = castBlocks(blocks);
		if (need > plain) { rejects[9]++; rejects[10] = Math.min(rejects[10], need); return Double.MAX_VALUE; }
		// Pours are made from in front: with the mould facing the pool, each trip goes round the frame.
		double round = nearest != null && Vec3.atCenterOf(nearest).distanceTo(Vec3.atCenterOf(p.at(1, 1).relative(wall, 2)))
				< Vec3.atCenterOf(nearest).distanceTo(Vec3.atCenterOf(p.at(1, 1).relative(front, 2))) ? 3.0D : 0.0D;
		return 0.6D * blocks + 0.4D * near + 0.8D * rise + clearing + round;
	}

	/**
	 * Whether water poured for the cast could run into a lava source, by vanilla flow over its whole course
	 * ({@link #SPILL_CELLS}). The frame and the cells in front count as open, the mould and cast cells as solid, unseen as rock.
	 */
	static boolean spillMeetsLava(java.util.function.Function<BlockPos, BlockState> world, Portal p, Direction wall) {
		return spillMeetsLava(world, p, wall, SPILL_CELLS);
	}

	/** {@link #spillMeetsLava(java.util.function.Function, Portal, Direction)} with the water's run cut at {@code cells}. */
	static boolean spillMeetsLava(java.util.function.Function<BlockPos, BlockState> world, Portal p, Direction wall, int cells) {
		java.util.Map<BlockPos, java.util.Optional<BlockState>> read = new java.util.HashMap<>();
		java.util.function.Function<BlockPos, BlockState> known = cell -> read.computeIfAbsent(cell, at -> java.util.Optional.ofNullable(world.apply(at))).orElse(null);
		Set<BlockPos> mould = new HashSet<>(wallCells(p, wall)), cleared = new HashSet<>(p.frame());
		// Everything in the frame's plane above the ground corners is dug or cleared, and the cells in front of it.
		for (int i = 0; i <= 3; i++) for (int y = 1; y <= 4; y++) { cleared.add(p.at(i, y)); cleared.add(p.at(i, y).relative(wall.getOpposite())); }
		Predicate<BlockPos> open = cell -> {
			if (mould.contains(cell)) return false;
			if (cleared.contains(cell)) return true;
			BlockState state = known.apply(cell);
			return state != null && (state.getFluidState().isEmpty() ? state.isAir() || state.canBeReplaced() : state.getFluidState().getType().isSame(Fluids.WATER));
		};
		Set<BlockPos> cast = new HashSet<>();
		for (BlockPos[] pair : castPairs(p)) {
			Predicate<BlockPos> flows = cell -> !cell.equals(pair[0]) && !cast.contains(cell) && open.test(cell);
			// cell -> {strength, cells run}; breadth first, so each cell is reached by its shortest run.
			java.util.Map<BlockPos, int[]> reach = new java.util.HashMap<>();
			java.util.ArrayDeque<BlockPos> queue = new java.util.ArrayDeque<>(List.of(pair[1]));
			reach.put(pair[1], new int[] { 8, 0 });
			while (!queue.isEmpty()) {
				BlockPos at = queue.poll();
				int[] here = reach.get(at);
				for (Direction side : Direction.values()) if (!at.relative(side).equals(pair[0]) && lavaSource(known.apply(at.relative(side)))) return true;
				if (here[1] >= cells) continue;
				if (flows.test(at.below())) { if (reach.putIfAbsent(at.below(), new int[] { 8, here[1] + 1 }) == null) queue.add(at.below()); continue; }
				if (here[0] <= 1) continue;
				for (Direction side : Direction.Plane.HORIZONTAL) {
					BlockPos cell = at.relative(side);
					if (flows.test(cell) && reach.putIfAbsent(cell, new int[] { here[0] - 1, here[1] + 1 }) == null) queue.add(cell);
				}
			}
			cast.add(pair[0]);
		}
		return false;
	}

	/** Water left behind the new obsidian runs until the body walks round to scoop it: trace this pour with the mould and frame done. */
	static boolean crossPourMeetsLava(Function<BlockPos, BlockState> world, BlockPos water, BlockPos lava, Set<BlockPos> solid) {
		Map<BlockPos, BlockState> read = new HashMap<>();
		Function<BlockPos, BlockState> terrain = at -> {
			if (!read.containsKey(at)) read.put(at, world.apply(at));
			return read.get(at);
		};
		Predicate<BlockPos> open = at -> {
			if (at.equals(lava) || at.equals(water) || solid.contains(at)) return false;
			BlockState state = terrain.apply(at);
			return state != null && state.getFluidState().isEmpty() && (state.isAir() || state.canBeReplaced());
		};
		Predicate<BlockPos> pool = at -> !at.equals(lava) && !solid.contains(at) && lavaSource(terrain.apply(at));
		Map<BlockPos, Integer> strength = new HashMap<>();
		ArrayDeque<BlockPos> queue = new ArrayDeque<>();
		strength.put(water, 8);
		queue.add(water);
		while (!queue.isEmpty()) {
			BlockPos at = queue.remove();
			BlockPos below = at.below();
			if (pool.test(below)) return true;
			for (Direction side : Direction.Plane.HORIZONTAL) if (pool.test(at.relative(side))) return true;
			if (open.test(below)) {
				if (strength.getOrDefault(below, 0) < 8) {
					strength.put(below, 8);
					queue.add(below);
				}
				continue;
			}
			int next = strength.get(at) - 1;
			if (next <= 0) continue;
			int nearestDrop = Integer.MAX_VALUE;
			List<BlockPos> best = new ArrayList<>(4);
			for (Direction side : Direction.Plane.HORIZONTAL) {
				BlockPos neighbour = at.relative(side);
				if (!open.test(neighbour)) continue;
				int distance = waterDropDistance(neighbour, side.getOpposite(), open, 4);
				if (distance < nearestDrop) {
					best.clear();
					nearestDrop = distance;
				}
				if (distance == nearestDrop) best.add(neighbour);
			}
			for (BlockPos neighbour : best) if (strength.getOrDefault(neighbour, 0) < next) {
				strength.put(neighbour, next);
				queue.add(neighbour);
			}
		}
		return false;
	}

	/** Vanilla water prefers the nearest downward opening within four more side steps, including ties. */
	private static int waterDropDistance(BlockPos at, Direction back, Predicate<BlockPos> open, int remaining) {
		if (open.test(at.below())) return 0;
		if (remaining == 0) return Integer.MAX_VALUE;
		int best = Integer.MAX_VALUE;
		for (Direction side : Direction.Plane.HORIZONTAL) {
			BlockPos next = at.relative(side);
			if (side == back || !open.test(next)) continue;
			int distance = waterDropDistance(next, side.getOpposite(), open, remaining - 1);
			if (distance != Integer.MAX_VALUE) best = Math.min(best, distance + 1);
		}
		return best;
	}

	/** Plugs a carve may place before it gives the fluid up as more than a few openings and steps back from it. */
	static final int MAX_PLUGS = 8;

	private List<BlockPos> inlets(ServerPlayer player) {
		SeenTerrain.Reader<BlockState> seen = SeenTerrain.of(player);
		List<BlockPos> out = new ArrayList<>();
		Set<BlockPos> sourced = new HashSet<>();
		for (BlockPos cell : carveOpened) {
			if (full(player, cell)) continue;
			for (Direction side : Direction.values()) {
				BlockPos beside = cell.relative(side);
				// The world read only skips the sight ray where no fluid is; what counts is what the eye sees.
				if (carveOpened.contains(beside) || player.level().getFluidState(beside).isEmpty() || !seen.seesNow(beside.getX(), beside.getY(), beside.getZ())) continue;
				BlockState state = seen.known(beside.getX(), beside.getY(), beside.getZ());
				if (state == null || state.getFluidState().isEmpty()) continue;
				if (metFluid.size() < 4096) metFluid.put(beside.immutable(), state);
				if (!out.contains(cell)) out.add(cell);
				if (state.getFluidState().isSource()) sourced.add(cell);
			}
		}
		out.sort(Comparator.comparing(cell -> !sourced.contains(cell)));
		return out;
	}

	/** Water or lava against the carve's openings: plug them (phase PLUG), then give the site up; null when there is none. */
	private TickResult plugInlets(ServerPlayer player, String why) {
		List<BlockPos> found = inlets(player);
		if (found.isEmpty()) return null;
		BlockPos cell = found.get(0);
		BlockPos fluid = null;
		for (Direction side : Direction.values()) if (metFluid.containsKey(cell.relative(side)) && !carveOpened.contains(cell.relative(side))) { fluid = cell.relative(side); break; }
		BlockState state = fluid == null ? null : metFluid.get(fluid);
		plugWhy = (state != null && TravelBuilder.lava(state) ? "lava" : "water") + " met through the rock at " + (fluid == null ? "?" : xyz(fluid))
				+ " beside the dug cell " + xyz(cell) + " (" + why + ")";
		plugs.clear();
		plugs.addAll(found);
		cellTicks = 0;
		releaseInput();
		phase = Phase.PLUG;
		return running();
	}

	/** Plugs each opening a fluid can pour in by, then gives the carved site up; if it cannot, steps back and hands back. */
	private TickResult plugTick(ServerPlayer player, long now) {
		if (stepBackWhy != null) return fail(player, "BUILD_BLOCKED", stepBackWhy);
		while (!plugs.isEmpty() && full(player, plugs.get(0))) { plugs.remove(0); cellTicks = 0; }
		if (plugs.isEmpty()) {
			// Fluid shown only once the first plugs went in (the eye on another face) is plugged too.
			List<BlockPos> more = inlets(player);
			if (!more.isEmpty() && plugged < MAX_PLUGS) { plugs.addAll(more); return running(); }
			if (!more.isEmpty()) return stepBack(player, now, more.get(0), MAX_PLUGS + " plugs placed and more openings show fluid");
			String why = plugWhy + "; plugged " + plugged + " opened cell" + (plugged == 1 ? "" : "s");
			carveNote = (carveNote == null ? "" : carveNote + "; ") + why;
			if (rejectedSites.size() < 3) return chooseAgain(player, now, why);
			return fail(player, "BUILD_BLOCKED", why);
		}
		BlockPos cell = plugs.get(0);
		if (plugged >= MAX_PLUGS) return stepBack(player, now, cell, MAX_PLUGS + " plugs placed and more openings show fluid");
		String item = spareItem(player);
		if (item == null) return stepBack(player, now, cell, "no plain block carried to plug it");
		if (player.getBoundingBox().intersects(new AABB(cell))) return stepBack(player, now, cell, "the body stands in the opening");
		Vec3 aim = null;
		try { aim = environment.aim(player, cell, Direction.UP, item); }
		catch (AgentDomainException blocked) { refusal = blocked.code() + ": " + blocked.getMessage(); }
		if (aim == null) return stepBack(player, now, cell, "no face in reach to place against" + (refusal == null ? "" : ": " + refusal));
		if (++cellTicks > CELL_TICKS) return stepBack(player, now, cell, "the plug did not go in" + (refusal == null ? "" : ": " + refusal));
		if (!turn(player, aim, false)) return running();
		String why = place(player, cell, item);
		if (why == null) { plugged++; placed++; plugs.remove(0); cellTicks = 0; pause = 2; }
		else refusal = why;
		return running();
	}

	/** An opening the body cannot plug: walk to a seen spot 4 blocks or more from it, then hand back (plugTick). */
	private TickResult stepBack(ServerPlayer player, long now, BlockPos opening, String why) {
		stepBackWhy = plugWhy + "; could not plug " + xyz(opening) + " (" + why + ")";
		Vec3 at = Vec3.atCenterOf(opening);
		BlockPos spot = standFor(player, eye -> eye.distanceTo(at) >= 4.0D);
		if (spot == null) return fail(player, "BUILD_BLOCKED", stepBackWhy + "; no seen spot 4 blocks from it to step back to");
		stepBackWhy += "; stepped back to " + xyz(spot);
		return walkTo(player, spot, now);
	}

	/** Whether lava a carve met behind the rock lies within the pool margin of {@code mid}: the pool goes on there. */
	private boolean nearMetLava(Vec3 mid) {
		for (var met : metFluid.entrySet())
			if (TravelBuilder.lava(met.getValue()) && Vec3.atCenterOf(met.getKey()).distanceTo(mid) < CARVE_POOL_MARGIN) return true;
		return false;
	}

	/** A cast site whose clearing was refused before anything was built: forget it and choose again from what was seen. */
	private TickResult chooseAgain(ServerPlayer player, long now, String why) {
		rejectedSites.add(portal.origin().immutable());
		rejectNote = "gave up the " + (carving ? "carved " : "") + "site at " + xyz(portal.origin()) + " (" + why + ")";
		// Given up here, so the next choice does not also report it as refused after a dig it never finished.
		if (carving) carved = null;
		carving = false;
		portal = null;
		clears.clear();
		mould.clear();
		order = null;
		castOrder.clear();
		releaseInput();
		// A walk to level ground (relocate) runs over the next ticks through the survey phase, never the clearing one.
		phase = Phase.SURVEY;
		return chooseSite(player, now);
	}

	/**
	 * The cells a carved cast site digs out: the row in front of the frame, then the frame's plane, bottom row first, so
	 * each cell is open to the one before it and seen when its turn comes.
	 */
	static List<BlockPos> carveCells(Portal p, Direction wall) {
		Direction front = wall.getOpposite();
		List<BlockPos> cells = new ArrayList<>();
		for (int k = 1; k >= 0; k--) for (int y = 1; y <= 4; y++) for (int i = 0; i <= 3; i++) cells.add(p.at(i, y).relative(front, k));
		return cells;
	}

	/** Every block a carved site breaks: the dig, then the ground row's two middle cells for the frame's foot. */
	static List<BlockPos> carveBreaks(Portal p, Direction wall) {
		List<BlockPos> cells = carveCells(p, wall);
		cells.add(p.at(1, 0));
		cells.add(p.at(2, 0));
		return cells;
	}

	/** The blocks an open site's clearing breaks: the frame's plane and, for a cast, the row in front. */
	private List<BlockPos> siteClears(ServerPlayer player, Portal p, Direction wall) {
		List<BlockPos> cells = new ArrayList<>();
		for (int y = 4; y >= 0; y--) for (int i = 0; i <= 3; i++) {
			if (y == 0 && (i == 0 || i == 3)) continue;
			BlockState state = known(player, p.at(i, y));
			if (state != null && !state.isAir() && !(p.frame().contains(p.at(i, y)) && state.is(Blocks.OBSIDIAN))) cells.add(p.at(i, y));
		}
		if (wall != null) for (int y = 1; y <= 4; y++) for (int i = 0; i <= 3; i++) {
			BlockPos cell = p.at(i, y).relative(wall.getOpposite());
			BlockState state = known(player, cell);
			if (state != null && !state.isAir() && state.getFluidState().isEmpty()) cells.add(cell);
		}
		return cells;
	}

	/** The first of {@code cells} clear's lava gate would refuse for lava heard behind it, or null; fire is cleared without that gate. */
	private BlockPos digRefusedByLava(ServerPlayer player, List<BlockPos> cells) {
		for (BlockPos cell : cells) {
			BlockState state = known(player, cell);
			if (state != null && (state.isAir() || state.is(Blocks.FIRE) || state.is(Blocks.SOUL_FIRE))) continue;
			if (environment.lavaHeardBehind(player, cell)) return cell;
		}
		return null;
	}

	/**
	 * Cells to dig for a cast site carved at {@code p}, unseen cells taken as rock; -1 when seen terrain rules it out (a
	 * floor that is not rock, fluid in or against the dig, a slow block, lava near, or water that could run into lava).
	 */
	static int carveDig(java.util.function.Function<BlockPos, BlockState> known, java.util.function.BiPredicate<BlockPos, BlockState> rock,
			java.util.function.BiPredicate<BlockPos, BlockState> clearable, Portal p, Direction wall) {
		Set<BlockPos> dig = new HashSet<>(carveCells(p, wall));
		List<BlockPos> ground = List.of(p.at(0, 0), p.at(1, 0), p.at(2, 0), p.at(3, 0), p.at(1, 0).relative(wall), p.at(2, 0).relative(wall));
		for (BlockPos cell : ground) {
			BlockState state = known.apply(cell);
			if (state != null && !rock.test(cell, state)) return -1;
		}
		List<BlockPos> kept = new ArrayList<>(ground);
		for (BlockPos cell : wallCells(p, wall)) {
			BlockState state = known.apply(cell);
			if (state != null && !state.getFluidState().isEmpty()) return -1;
			kept.add(cell);
		}
		int cells = 0;
		for (BlockPos cell : dig) {
			BlockState state = known.apply(cell);
			if (state == null) { cells++; continue; }
			if (!state.getFluidState().isEmpty()) return -1;
			if (state.isAir()) continue;
			if (!clearable.test(cell, state)) return -1;
			cells++;
		}
		// Opening the rock lets in any fluid against the dig, and the ground row and mould must hold the cast's water.
		kept.addAll(dig);
		for (BlockPos cell : kept) for (Direction side : Direction.values()) {
			BlockState state = known.apply(cell.relative(side));
			if (state != null && !state.getFluidState().isEmpty()) return -1;
		}
		Direction n = p.normal();
		for (int i = -2; i <= 5; i++) for (int y = -1; y <= 5; y++) for (int k = -2; k <= 2; k++) {
			BlockState state = known.apply(p.at(i, y).relative(n, k));
			if (state == null || state.getFluidState().isEmpty()) continue;
			if (TravelBuilder.lava(state) || (i >= -1 && i <= 4 && k >= -1 && k <= 1)) return -1;
		}
		if (spillMeetsLava(known, p, wall, QUICK_SPILL_CELLS)) return -1;
		return cells;
	}

	/**
	 * No open site by the lava: carve one beside a seen standing spot within {@link #CARVE_RADIUS} of the cast center,
	 * fewest cells to dig and nearest first. False, with the reasons added to the site rejects, when none fits.
	 */
	private boolean carve(ServerPlayer player, List<BlockPos> pool, int plain) {
		ServerLevel level = (ServerLevel) player.level();
		java.util.function.BiPredicate<BlockPos, BlockState> rock = (cell, state) -> state.isCollisionShapeFullBlock(level, cell)
				&& state.getFluidState().isEmpty() && !(state.getBlock() instanceof EntityBlock);
		java.util.function.BiPredicate<BlockPos, BlockState> clearable = (cell, state) -> clearTicks(player, level, cell, state) <= MAX_CLEAR_TICKS;
		BlockPos from = player.blockPosition();
		Portal best = null;
		Direction bestWall = null;
		BlockPos bestStand = null;
		double bestCost = Double.MAX_VALUE;
		int stands = 0, far = 0, ruled = 0, blocks = 0, heard = 0, bestDig = 0;
		for (BlockPos at : BlockPos.betweenClosed(center.offset(-CARVE_RADIUS, -3, -CARVE_RADIUS), center.offset(CARVE_RADIUS, 3, CARVE_RADIUS))) {
			if (!standable(player, level, at)) continue;
			BlockPos stand = at.immutable();
			stands++;
			for (Direction wall : Direction.Plane.HORIZONTAL) {
				Direction.Axis axis = wall.getAxis() == Direction.Axis.X ? Direction.Axis.Z : Direction.Axis.X;
				BlockPos frameGround = stand.relative(wall, 2).below();
				for (int i = 1; i <= 2; i++) {
					Portal p = new Portal(axis == Direction.Axis.Z ? frameGround.offset(0, 0, -i) : frameGround.offset(-i, 0, 0), axis);
					if (rejectedSites.contains(p.origin())) continue;
					Vec3 mid = Vec3.atCenterOf(p.at(1, 1));
					double near = Double.MAX_VALUE, rise = 0.0D;
					for (BlockPos source : pool) {
						double d = Vec3.atCenterOf(source).distanceTo(mid);
						if (d < near) { near = d; rise = Math.abs(p.at(1, 1).getY() - 1 - source.getY()); }
					}
					if (near > CAST_POOL_REACH || rise > CAST_RISE || near < CARVE_POOL_MARGIN || nearMetLava(mid)) { far++; continue; }
					int dig = carveDig(cell -> known(player, cell), rock, clearable, p, wall);
					if (dig < 0) { ruled++; continue; }
					int open = 0;
					for (BlockPos cell : wallCells(p, wall)) { BlockState state = known(player, cell); if (state != null && !rock.test(cell, state)) open++; }
					if (castBlocks(open) > plain) { blocks++; continue; }
					double cost = 0.5D * dig + 0.6D * open + 0.4D * near + 0.8D * rise + 0.3D * Math.sqrt(stand.distSqr(from));
					if (spillMeetsLava(cell -> known(player, cell), p, wall, SURE_SPILL_CELLS)) cost += LOOSE_SITE_COST;
					// The dig breaks each cell through clear's lava gate, which also refuses lava heard just behind the rock.
					if (cost < bestCost && digRefusedByLava(player, carveBreaks(p, wall)) != null) { heard++; continue; }
					if (cost < bestCost) { bestCost = cost; best = p; bestWall = wall; bestStand = stand; bestDig = dig; }
				}
			}
		}
		if (best == null) {
			siteRejects += String.format(Locale.ROOT, "; no site to carve either (%d seen standing spots within %d blocks: %d sites over %.0f blocks from, "
					+ "or %.0f above or below, or within %.0f of, the lava, %d with water or lava seen in or beside the dig or the ground not rock, %d short of plain blocks for the mould, "
					+ "%d with lava heard right behind a cell the dig would break)",
					stands, CARVE_RADIUS, far, CAST_POOL_REACH, CAST_RISE, CARVE_POOL_MARGIN, ruled, blocks, heard);
			return false;
		}
		carves++;
		carving = true;
		portal = best;
		back = bestWall;
		carved = best;
		carvedBack = bestWall;
		carveStand = bestStand;
		clears.clear();
		carveOpened.clear();
		for (BlockPos cell : carveCells(best, bestWall)) { BlockState state = known(player, cell); if (state == null || !state.isAir()) clears.add(cell); else carveOpened.add(cell); }
		carveNote = (carveNote == null ? "" : carveNote + "; then ") + String.format(Locale.ROOT, "%s a cast site at %s axis %s from the spot %s (%d cells dug)",
				carves == 1 ? "no open floor by the lava, so carved" : "carved", xyz(best.origin()), axisName(), xyz(bestStand), bestDig);
		releaseInput();
		phase = Phase.CLEAR;
		return true;
	}

	private TickResult planCast(ServerPlayer player) {
		Direction front = back.getOpposite();
		for (int y = 4; y >= 1; y--) for (int i = 0; i <= 3; i++) {
			BlockPos cell = portal.at(i, y).relative(front);
			BlockState state = known(player, cell);
			if (state != null && !state.isAir() && state.getFluidState().isEmpty()) clears.add(cell);
		}
		mould.clear();
		List<BlockPos> todo = new ArrayList<>();
		for (BlockPos cell : wallCells(portal, back)) { mould.add(cell); if (!full(player, cell)) todo.add(cell); }
		Set<BlockPos> clearing = new HashSet<>(clears);
		order = order(todo, List.of(), cell -> !clearing.contains(cell) && full(player, cell));
		if (order == null) return fail(player, "BUILD_NO_SITE", "No placement order reaches every mould cell behind the frame at " + xyz(portal.origin()));
		mouldBlocks = todo.size();
		castOrder.clear();
		castOrder.addAll(castPairs(portal));
		spares = mouldBlocks + 1;
		runOffMeetsLava = spillMeetsLava(cell -> known(player, cell), portal, back, SPILL_CELLS);
		pouredLava = null;
		quickScoop = waterFirst = crossAllowed = false;
		BlockPos source = lavaSources(player, portal.at(1, 1), (int) CAST_POOL_REACH + 4).stream().findFirst().orElse(poolAt);
		siteNote = (relocations > 0 ? "walked to level ground; " : "") + (uncoverNote == null ? "" : uncoverNote + "; ") + (carveNote == null ? "" : carveNote + "; ") + (rejectNote == null ? "" : rejectNote + "; ") + "cast site " + xyz(portal.origin()) + " axis " + axisName() + ", mould " + mouldBlocks
				+ " blocks on its " + back.getSerializedName() + " side, " + clears.size() + " cells to clear, lava source " + xyz(source)
				+ String.format(Locale.ROOT, " %.0f blocks away", Math.sqrt(source.distSqr(portal.at(1, 1))));
		phase = Phase.CLEAR;
		return running();
	}

	private TickResult castTick(ServerPlayer player, long now) {
		if (castIndex >= castOrder.size()) {
			if (pouredWater != null) return pour(player, now, Pour.SCOOP, pouredWater, null);
			releaseInput();
			phase = Phase.LIGHT;
			return running();
		}
		BlockPos cell = castOrder.get(castIndex)[0], water = castOrder.get(castIndex)[1];
		// The water poured against the lava cast it as it landed: take it up before its first spread.
		if (castStep(quickScoop && pouredWater != null, false, false, 0, false) == CastStep.SCOOP) return pour(player, now, Pour.SCOOP, pouredWater, null);
		BlockState state = known(player, cell);
		// Water standing while the lava does not follow runs out into the pool: take it back before anything else.
		if (pouredWater != null && player.level().getGameTime() - waterTick > WATER_STAND_TICKS && (known(player, pouredWater) == null || waterSource(player, pouredWater)) && (state == null || !state.is(Blocks.OBSIDIAN) && !TravelBuilder.lava(state))) {
			// A spot counts once its stale water is taken back, not on each tick of the turn and clicks that scoop it.
			if (!staleWater && staleScoops >= 4) return fail(player, "BUILD_BLOCKED", "Lava would not follow the water into frame cell " + xyz(cell) + " from " + (staleScoops + 1) + " spots" + (refusal == null ? "" : ": " + refusal));
			staleWater = true;
			return pour(player, now, Pour.SCOOP, pouredWater, null);
		}
		if (state == null) return observe(player, cell, now);
		if (state.is(Blocks.OBSIDIAN)) {
			madeSolid.add(cell);
			cellPours = 0;
			if (pouredWater != null) return pour(player, now, Pour.SCOOP, pouredWater, null);
			castIndex++;
			pouredLava = null;
			lavaWatered = waterFirst = crossAllowed = false;
			castWait = 0;
			clickTicks = 0;
			staleScoops = 0;
			return running();
		}
		boolean lava = TravelBuilder.lava(state);
		if (!state.isAir() && state.getFluidState().isEmpty() && !state.canBeReplaced()) {
			clears.add(0, cell);
			clearThenCast = true;
			phase = Phase.CLEAR;
			return running();
		}
		if (pouredWater == null) {
			if (!lava && carried(player, "minecraft:obsidian") > 0) return placeObsidian(player, cell, now);
			if (!lava && carried(player, "minecraft:lava_bucket") == 0) return fetchLava(player, now);
			if (carried(player, "minecraft:water_bucket") == 0) {
				if (waterSource(player, water)) { pouredWater = water; return running(); }
				BlockPos stray = null;
				for (BlockPos at : BlockPos.betweenClosed(portal.at(1, 1).offset(-5, -3, -5), portal.at(1, 1).offset(5, 5, 5)))
					if (waterSource(player, at) && (stray == null || at.distSqr(water) < stray.distSqr(water))) stray = at.immutable();
				if (stray != null && carried(player, "minecraft:bucket") > 0) { pouredWater = stray; return pour(player, now, Pour.SCOOP, stray, null); }
				return short_(player, "casting needs a water bucket and none is carried (" + castIndex + " of 10 cells done)");
			}
			// No spot reaches both cells and the water's whole run meets no lava: water first, the lava poured beside it after.
			if (waterFirst && !lava) return pour(player, now, Pour.WATER, water, cell);
			// Lava first, then water against it from the same spot, scooped the next tick before it spreads.
			boolean ours = cell.equals(pouredLava);
			long age = ours ? player.level().getGameTime() - lavaTick : 0L;
			if (ours && lavaWatered && player.level().getGameTime() - waterTick <= 20) {
				// Water landed beside it, which vanilla casts at once; the eye has not caught up yet: wait to see the obsidian.
				releaseInput();
				ServerLookController.turnToward(player, Vec3.atCenterOf(cell));
				return running();
			}
			lavaWatered = false;
			boolean lands = ours && !moveForClick && pourClick(player, player.getEyePosition(), water, true, crossAllowed ? null : cell) != null;
			return switch (castStep(false, lava, ours, age, lands)) {
				case LAVA -> pour(player, now, Pour.LAVA, cell, water);
				case TAKE_BACK -> pour(player, now, Pour.TAKE, cell, null);
				default -> pour(player, now, Pour.WATER, water, null);
			};
		}
		if (!waterSource(player, pouredWater)) {
			if (castWait++ < 20) { releaseInput(); ServerLookController.turnToward(player, Vec3.atCenterOf(pouredWater)); return running(); }
			castWait = 0;
			// Its own pour out of sight: go back and take it up again, then cast the cell afresh.
			if (!SeenTerrain.of(player).seesNow(pouredWater.getX(), pouredWater.getY(), pouredWater.getZ())) return pour(player, now, Pour.SCOOP, pouredWater, null);
			pouredWater = null;
			return running();
		}
		castWait = 0;
		if (lava) {
			// Lava beside the water casts at vanilla's next neighbour update: wait to see it.
			if (clickTicks++ < 40) return running();
			return fail(player, "BUILD_BLOCKED", "Lava in frame cell " + xyz(cell) + " did not cast beside the water at " + xyz(pouredWater));
		}
		if (carried(player, "minecraft:lava_bucket") == 0) return pour(player, now, Pour.SCOOP, pouredWater, null);
		return pour(player, now, Pour.LAVA, cell, pouredWater);
	}

	private boolean waterSource(ServerPlayer player, BlockPos at) {
		BlockState state = known(player, at);
		return state != null && state.getFluidState().isSource() && state.getFluidState().getType().isSame(Fluids.WATER);
	}

	/** One bucket click into {@code target}, or a scoop; from a spot that cannot reach it (and {@code partner}) the body walks first. */
	private TickResult pour(ServerPlayer player, long now, Pour kind, BlockPos target, BlockPos partner) {
		String item = switch (kind) { case WATER -> "minecraft:water_bucket"; case LAVA -> "minecraft:lava_bucket"; default -> "minecraft:bucket"; };
		boolean scoop = kind == Pour.SCOOP || kind == Pour.FILL || kind == Pour.TAKE;
		// Water against lava poured first comes in by a line clear of the lava's cell (see crosses).
		BlockPos avoid = kind == Pour.WATER && partner == null && pouredLava != null && !waterFirst && !crossAllowed ? pouredLava : null;
		BlockHitResult click = moveForClick ? null : scoop ? scoopClick(player, target) : pourClick(player, player.getEyePosition(), target, true, avoid);
		// The water just poured is on the look's own line: scoop it with no turn, before its first spread.
		BlockHitResult onLook = kind == Pour.SCOOP && quickScoop ? lookScoop(player, target) : null;
		if (onLook != null) click = onLook;
		// Water goes in only where the lava can follow from the same spot at once, and lava only where the water can.
		if (click != null && kind == Pour.WATER && partner != null && !waterAlone && pourClick(player, player.getEyePosition(), partner, false) == null) click = null;
		// Lava poured first (no water standing yet) never stands without the water following: a lava-only spot is no spot for it.
		boolean paired = kind == Pour.LAVA && partner != null && pouredWater == null && !waterFirst;
		if (click != null && paired && pourClick(player, player.getEyePosition(), partner, false, crossAllowed ? null : target) == null) click = null;
		if (click == null) {
			if (kind == Pour.FILL) { triedSources.add(target); return running(); }
			releaseInput();
			if (stepAt != null && player.blockPosition().equals(stepAt) && player.onGround()) {
				stepAt = null;
				moveForClick = false;
				if (spareItem(player) == null) return short_(player, "reaching " + xyz(target) + " needs 1 plain block to step up on, none left");
				steps++;
				startY = player.blockPosition().getY();
				pillarGoal = startY + 1;
				pillarReturn = Phase.CAST;
				moveStage = 0;
				phase = Phase.PILLAR;
				return running();
			}
			Predicate<Vec3> reaches = kind == Pour.SCOOP || kind == Pour.TAKE ? eye -> scoopReaches(player, eye, target) : eye -> pourClick(player, eye, target, false, avoid) != null;
			BlockPos partnerAvoid = paired && !crossAllowed ? target : null;
			BlockPos spot = partner == null ? null : standFor(player, eye -> reaches.test(eye) && pourClick(player, eye, partner, false, partnerAvoid) != null);
			// Water poured across the lava's cell stands behind the obsidian it casts until the body walks round: only where
			// its whole run-off meets no lava.
			if (spot == null && paired && !crossAllowed
					&& standFor(player, eye -> pourClick(player, eye, target, false) != null && pourClick(player, eye, partner, false) != null) != null
					&& !crossPourMeetsLava(cell -> known(player, cell), partner, target, madeSolid)) {
				// No spot's water line misses the lava's cell (a top cell under a low roof): pour from a spot whose line crosses it.
				crossAllowed = true;
				return running();
			}
			if (spot == null && kind == Pour.WATER) waterAlone = true;
			if (spot == null && paired && !runOffMeetsLava) {
				// No spot pours both: water first, allowed since its whole run meets no lava here.
				waterFirst = true;
				return running();
			}
			if (spot == null && !paired) spot = standFor(player, reaches);
			if (spot == null && steps < 3) {
				// From the ground no eye sees a face for it: a spot whose eye, one block up, does.
				BlockPos raised = standFor(player, eye -> reaches.test(eye.add(0.0D, 1.0D, 0.0D))
						&& (partner == null || pourClick(player, eye.add(0.0D, 1.0D, 0.0D), partner, false, partnerAvoid) != null));
				if (raised == null && !paired) raised = standFor(player, eye -> reaches.test(eye.add(0.0D, 1.0D, 0.0D)));
				if (raised != null) {
					BlockState head = known(player, raised.above(2));
					if (head != null && head.getCollisionShape(player.level(), raised.above(2)).isEmpty() && head.getFluidState().isEmpty()) {
						stepAt = raised;
						if (raised.equals(player.blockPosition())) return running();
						return walkTo(player, raised, now);
					}
				}
			}
			if (spot == null && standRetries < 4) {
				// Back from the pool by another way: walk to the ground in front of the frame and plan the spot from there.
				standRetries++;
				triedSpots.clear();
				BlockPos before = nearestStand(player, portal.at(1, 1).relative(back.getOpposite(), 2).below(), 4);
				if (before != null && before.distSqr(player.blockPosition()) > 2) return walkTo(player, before, now);
				return running();
			}
			if (spot == null) {
				int supports = 0;
				for (Direction side : Direction.values()) if (full(player, target.relative(side)) || madeSolid.contains(target.relative(side))) supports++;
				// Nothing known to pour against from here (the frame out of sight since the pool): go and look at it first.
				if (supports == 0 && standRetries++ < 6) return observe(player, target, now);
				return fail(player, "NO_STAND_SPOT", "No seen spot reaches " + (scoop ? "the water source at " : "a face to pour " + kind.name().toLowerCase(Locale.ROOT) + " into ")
						+ xyz(target) + " (" + supports + " solid sides known, " + steps + " steps up)" + lastWalk());
			}
			return walkTo(player, spot, now);
		}
		// The held bucket first: the water bucket just poured is the empty one that scoops it back.
		int slot = carriedHere(player, item) ? player.getInventory().getSelectedSlot() : slot(player, item);
		if (slot < 0) return short_(player, "the cast needs a " + item.substring(10) + " and none is carried");
		if (slot >= 9) {
			releaseInput();
			var swap = dev.agaminggod.mineagen.server.runtime.AdvancedInteractionService.swapIntoHotbar(player, slot, player.getInventory().getSelectedSlot());
			if (swap != null) return fail(player, swap.reasonCode(), swap.message());
			pause = 1;
			return running();
		}
		if (player.getInventory().getSelectedSlot() != slot) { player.getInventory().setSelectedSlot(slot); pause = 1; return running(); }
		if (onLook == null && !turn(player, click.getLocation(), false)) return clickStall(player, now);
		// Checked before the click: a fourth pour checked after it would leave its lava standing in the frame.
		if (kind == Pour.LAVA && cellPours >= 3)
			return fail(player, "BUILD_BLOCKED", "Lava poured into frame cell " + xyz(target) + " " + cellPours + " times without casting it" + (refusal == null ? "" : "; " + refusal));
		int held = carried(player, item);
		// Lava poured first stands only until the water lands: refused only where its flow would meet the body before then.
		String why = paired
				? environment.useBucket(player, click.getBlockPos(), click.getDirection(), Fluids.LAVA.getTickDelay(player.level()) / 20.0D)
				: environment.useBucket(player, click.getBlockPos(), click.getDirection());
		// A click counts only when the bucket changed; one that reports success and leaves it as it was is refused.
		if (why == null && carried(player, item) == held) {
			// A block that answers the click itself (redstone ore lights up) takes it before the bucket: pour against another face.
			why = "the click on " + describe(known(player, click.getBlockPos())) + " at " + xyz(click.getBlockPos()) + " left the " + item.substring(10) + " as it was";
			if (!scoop) deadSupports.add(click.getBlockPos().immutable());
		}
		if (why != null) { refusal = why; return clickStall(player, now); }
		if (kind == Pour.LAVA) cellPours++;
		clickTicks = 0;
		clickStalls = 0;
		waterAlone = false;
		pause = 2;
		long tick = player.level().getGameTime();
		standRetries = 0;
		LOGGER.info("[build] {} {} at {} from {} (cell {} of 10)", player.getGameProfile().name(), kind, xyz(target), xyz(player.blockPosition()), castIndex + 1);
		walks = 0;
		frontierFetches = 0;
		triedSpots.clear();
		fetchDigLooked.clear();
		switch (kind) {
			case WATER -> {
				pouredWater = target.immutable();
				waterTick = tick;
				waterPours++;
				// Against lava poured first: the lava cast as the water landed; scoop the water the very next tick.
				if (pouredLava != null && !waterFirst) { quickScoop = true; lavaWatered = true; cooledLava = pouredLava; pause = 0; OPEN_CELLS.add(player.getUUID()); ownLava.remove(pouredLava); }
			}
			case LAVA -> {
				lavaPours++;
				// Open from this tick: the reflexes run before the build's next tick and must not pause it with lava standing.
				if (paired) { pouredLava = target.immutable(); cooledLava = null; lavaTick = tick; lavaWatered = false; OPEN_CELLS.add(player.getUUID()); ownLava.add(pouredLava); }
			}
			case TAKE -> {
				// Taken back before it flowed: pour the pair again from a spot whose water click lands.
				LOGGER.info("[build] {} took the lava back from {} after {} ticks", player.getGameProfile().name(), xyz(target), tick - lavaTick);
				ownLava.remove(target);
				pouredLava = null;
				lavaTakes++;
				moveForClick = true;
				triedSpots.add(player.blockPosition().immutable());
			}
			case SCOOP -> {
				if (quickScoop) LOGGER.info("[build] {} water at {} stood {} ticks", player.getGameProfile().name(), xyz(target), tick - waterTick);
				quickScoop = false;
				pouredWater = null;
				scoops++;
				// Taken back because the lava did not follow from here: pour the pair from another spot.
				if (staleWater) { staleWater = false; staleScoops++; moveForClick = true; triedSpots.add(player.blockPosition().immutable()); }
			}
			case FILL -> { scoopSpots.remove(player.blockPosition()); scoopSpots.add(player.blockPosition().immutable()); fills++; triedSources.clear(); lastFill = target.immutable(); poolMemory.remove(lastFill); PoolMemory.forget(player, lastFill); seekWalks = 0; }
		}
		return running();
	}

	private TickResult clickStall(ServerPlayer player, long now) {
		if (++clickTicks <= CAST_CLICK_TICKS) return running();
		clickTicks = 0;
		// From here the click does not land (the lava pour guard, a face the ray misses): pour from another spot.
		moveForClick = true;
		triedSpots.add(player.blockPosition().immutable());
		if (++clickStalls > 4) return fail(player, "BUILD_BLOCKED", "A bucket click would not land after 4 spots" + (refusal == null ? "" : ": " + refusal));
		return running();
	}

	/** Whether an empty bucket aimed from {@code eye} meets the fluid source at {@code source} within reach (vanilla's SOURCE_ONLY line). */
	private boolean scoopReaches(ServerPlayer player, Vec3 eye, BlockPos source) {
		double reach = player.blockInteractionRange() - 0.2D;
		Vec3 center = Vec3.atCenterOf(source);
		if (center.distanceTo(eye) > reach + 0.9D) return false;
		List<Vec3> aims = new ArrayList<>(List.of(center));
		for (Direction face : Direction.values()) {
			Vec3 point = center.add(face.getStepX() * 0.45D, face.getStepY() * 0.3D, face.getStepZ() * 0.45D);
			if (point.subtract(center).dot(eye.subtract(center)) > 0.0D) aims.add(point);
		}
		for (Vec3 aim : aims) {
			Vec3 end = eye.add(aim.subtract(eye).normalize().scale(reach));
			BlockHitResult hit = player.level().clip(new net.minecraft.world.level.ClipContext(eye, end, net.minecraft.world.level.ClipContext.Block.OUTLINE,
					net.minecraft.world.level.ClipContext.Fluid.SOURCE_ONLY, CollisionContext.of(player)));
			if (hit.getType() == net.minecraft.world.phys.HitResult.Type.BLOCK && hit.getBlockPos().equals(source)) return true;
		}
		return false;
	}

	/** Bodies whose cast has a cell half done: the defend reflex stands aside, since a pause would leave the lava to flow. */
	private static final Set<java.util.UUID> OPEN_CELLS = WorldMemory.perWorld(java.util.concurrent.ConcurrentHashMap.newKeySet());

	public static boolean castCellOpen(ServerPlayer player) {
		return player != null && OPEN_CELLS.contains(player.getUUID());
	}

	/** Bodies whose build casts as cast_obsidian does: the flow reflex stands aside for it as it does for that order. */
	private static final Set<java.util.UUID> CASTS_INSTEAD = WorldMemory.perWorld(java.util.concurrent.ConcurrentHashMap.newKeySet());

	public static boolean castingInstead(ServerPlayer player) {
		return player != null && CASTS_INSTEAD.contains(player.getUUID());
	}

	/** Ticks past {@link #LAVA_HOLD_TICKS} a cell's standing lava may hold off a stop while its take-back walks into reach. */
	static final int LAVA_FINISH_TICKS = 40;

	/** A cast cell half done: lava this cast poured not yet cooled or taken back, or its water not yet scooped back. */
	private boolean lavaStanding(ServerPlayer player) {
		if (childKind == Child.CAST_INSTEAD) return castInstead != null && castInstead.lavaPending(player);
		if (!casting || phase != Phase.CAST) return false;
		long time = player.level().getGameTime();
		if (quickScoop && pouredWater != null) return time - waterTick <= LAVA_FINISH_TICKS;
		if (pouredLava == null || lavaWatered) return false;
		if (time - lavaTick > LAVA_HOLD_TICKS + LAVA_FINISH_TICKS) return false;
		return TravelBuilder.lava(known(player, pouredLava));
	}

	/** The empty bucket's own ray along the current look, when it meets the water source at {@code source}; else null. */
	private BlockHitResult lookScoop(ServerPlayer player, BlockPos source) {
		Vec3 eye = player.getEyePosition();
		BlockHitResult hit = environment.bucketRay(player, eye.add(player.getLookAngle().scale(player.blockInteractionRange())), true);
		if (hit == null || hit.getType() != HitResult.Type.BLOCK || !hit.getBlockPos().equals(source)) return null;
		return new BlockHitResult(hit.getLocation(), hit.getDirection(), source.immutable(), false);
	}

	private static boolean carriedHere(ServerPlayer player, String itemId) {
		Item item = BuiltInRegistries.ITEM.getValue(net.minecraft.resources.Identifier.parse(itemId));
		return item != Items.AIR && player.getMainHandItem().is(item);
	}

	private BlockHitResult scoopClick(ServerPlayer player, BlockPos source) {
		Vec3 aim = environment.scoopAim(player, source);
		if (aim == null) return null;
		BlockHitResult hit = environment.bucketRay(player, aim, true);
		return new BlockHitResult(aim, hit.getDirection(), source.immutable(), false);
	}

	/** A filled bucket's click into {@code target} on a seen face beside it; {@code verify} checks it with the bucket's own ray. */
	private BlockHitResult pourClick(ServerPlayer player, Vec3 eye, BlockPos target, boolean verify) {
		return pourClick(player, eye, target, verify, null);
	}

	/**
	 * Whether the line from {@code eye} to {@code point} passes through {@code cell}. Water poured through the lava's cell
	 * ends behind the obsidian it casts, where it cannot be scooped before it spreads.
	 */
	static boolean crosses(Vec3 eye, Vec3 point, BlockPos cell) {
		return cell != null && new AABB(cell).deflate(0.01D).clip(eye, point).isPresent();
	}

	/** {@link #pourClick(ServerPlayer, Vec3, BlockPos, boolean)} whose line does not pass through {@code avoid}. */
	private BlockHitResult pourClick(ServerPlayer player, Vec3 eye, BlockPos target, boolean verify, BlockPos avoid) {
		List<Direction> sides = new ArrayList<>(List.of(Direction.values()));
		sides.sort(Comparator.comparingDouble(d -> Vec3.atCenterOf(target.relative(d)).distanceToSqr(eye)));
		for (Direction side : sides) {
			BlockPos support = target.relative(side);
			if (!full(player, support) && !madeSolid.contains(support) || deadSupports.contains(support)) continue;
			Direction face = side.getOpposite();
			Vec3 point = TargetSightline.block(player.level(), CollisionContext.of(player), eye, support, player.blockInteractionRange() - 0.2D, face);
			if (point == null || crosses(eye, point, avoid)) continue;
			if (verify) {
				BlockHitResult hit = environment.bucketRay(player, point, false);
				if (hit == null || hit.getType() != HitResult.Type.BLOCK || !hit.getBlockPos().equals(support) || hit.getDirection() != face) continue;
			}
			return new BlockHitResult(point, face, support, false);
		}
		return null;
	}

	/**
	 * Lava for the next cell from the nearest seen pool source in reach. Much of a cave pool lies out of sight behind its
	 * rim, so with none in reach the body looks round, then walks along the shore and looks again before handing back.
	 */
	private TickResult fetchLava(ServerPlayer player, long now) {
		List<BlockPos> sources = new ArrayList<>(lavaSources(player, portal.at(1, 1), CAST_FETCH_RANGE));
		// Sight memory fades in 10 s: lava this build saw and has not seen gone or taken is still where it was.
		Set<BlockPos> listed = new HashSet<>(sources);
		Vec3 here = player.getEyePosition();
		List<BlockPos> recalled = new ArrayList<>();
		for (BlockPos at : poolMemory) {
			if (listed.contains(at) || Math.sqrt(at.distSqr(portal.at(1, 1))) > CAST_FETCH_RANGE) continue;
			BlockState state = known(player, at);
			if (state == null || lavaSource(state)) recalled.add(at);
		}
		recalled.sort(Comparator.comparingDouble(at -> Vec3.atCenterOf(at).distanceToSqr(here)));
		sources.addAll(recalled);
		sources.removeAll(triedSources);
		if (!sources.isEmpty()) {
			for (BlockPos source : sources.subList(0, Math.min(12, sources.size())))
				if (scoopClick(player, source) != null) { seekLooks = 0; return pour(player, now, Pour.FILL, source, null); }
			// One block between the eye and a source in reach: mine it and scoop from here, as a player does.
			BlockPos window = fetchWindows < MAX_FETCH_WINDOWS ? scoopWindow(player, sources) : null;
			if (window != null) {
				fetchWindows++;
				uncoverCell = window;
				uncoverForFetch = true;
				releaseInput();
				try {
					LOGGER.info("[build] {} opens {} to scoop the lava behind it", player.getGameProfile().name(), xyz(window));
					return startChild(player, Child.UNCOVER, environment.uncover(player, window, Math.min(15_000L, Math.max(1L, deadline - now))));
				} catch (AgentDomainException refused) {
					uncoverDead.add(window);
				}
			}
			// Two walks stopped where the seen way ends, so the spots lie past rock: tunnel toward the lava.
			if (frontierFetches >= 2) { TickResult dug = digTowardLava(player, sources, now); if (dug != null) return dug; }
			// Back to where a scoop last landed while lava it reaches is left: a dry spot it has stood on.
			for (int k = scoopSpots.size() - 1; k >= 0 && walks < MAX_WALKS - 1; k--) {
				BlockPos spot = scoopSpots.get(k);
				if (spot.equals(player.blockPosition()) || triedSpots.contains(spot)) continue;
				Vec3 eye = Vec3.atBottomCenterOf(spot).add(0.0D, player.getEyeHeight(), 0.0D);
				for (BlockPos source : sources)
					if (surface(player, source) && eye.distanceTo(Vec3.atCenterOf(source).add(0.0D, 0.4D, 0.0D)) <= player.blockInteractionRange() - 0.3D) {
						seekLooks = 0;
						return walkTo(player, spot, now);
					}
			}
			BlockPos spot = poolSpot(player, sources);
			if (spot != null && walks < MAX_WALKS - 1) { seekLooks = 0; return walkTo(player, spot, now); }
		}
		if (seekLooks < 8) {
			if (lookAim == null) {
				double yaw = Math.toRadians(seekLooks * 45.0D);
				lookAim = player.getEyePosition().add(-Math.sin(yaw) * 7.0D, seekLooks % 2 == 0 ? -3.0D : -1.5D, Math.cos(yaw) * 7.0D);
			}
			releaseInput();
			if (ServerLookController.turnToward(player, lookAim)) { lookAim = null; seekLooks++; pause = 3; }
			return running();
		}
		BlockPos around = lastFill != null ? lastFill : poolAt;
		// Remembered sources not taken and not seen gone, nearest the frame first: walk back where the pool was seen.
		List<BlockPos> remembered = new ArrayList<>();
		Vec3 frame = Vec3.atCenterOf(portal.at(1, 1));
		for (BlockPos at : poolMemory) {
			BlockState state = known(player, at);
			if (state == null || lavaSource(state)) remembered.add(at);
		}
		remembered.removeAll(triedSources);
		remembered.sort(Comparator.comparingDouble(at -> Vec3.atCenterOf(at).distanceToSqr(frame)));
		while (seekWalks < 8) {
			int k = seekWalks++;
			BlockPos toward = k < remembered.size() && k % 2 == 1 ? remembered.get(k) : k == 0 ? around : around.relative(Direction.from2DDataValue(k), 7);
			BlockPos spot = nearestStand(player, toward, 5);
			if (spot != null) { seekLooks = 0; triedSources.clear(); return walkTo(player, spot, now); }
		}
		// A failed walk rules out the spots round its target, on a narrow shore every dry spot: with lava still seen,
		// forget them once and try the shore again.
		if (!sources.isEmpty() && !triedSpots.isEmpty() && fetchRetries < 2 && walks < MAX_WALKS - 1) {
			fetchRetries++;
			triedSpots.clear();
			triedSources.clear();
			seekLooks = 0;
			seekWalks = 0;
			return running();
		}
		// Lava known close across with no dry spot by it in sight: a player tunnels to it.
		TickResult dug = digTowardLava(player, sources.isEmpty() ? remembered : sources, now);
		if (dug != null) return dug;
		return fail(player, "BUILD_SHORT", "Short of material: no lava source in reach after " + castIndex + " of 10 cells (" + sources.size() + " seen within "
				+ CAST_FETCH_RANGE + " blocks of the frame, none with a dry spot beside it) after looking round and walking the shore near " + xyz(around)
				+ "; find more lava and build again" + lastWalk());
	}

	/** A seen dry standing spot within bucket reach of an open-topped source, nearest the body and the frame. */
	private BlockPos poolSpot(ServerPlayer player, List<BlockPos> sources) {
		ServerLevel level = (ServerLevel) player.level();
		triedSpots.add(player.blockPosition().immutable());
		BlockPos framePos = portal.at(1, 1);
		Vec3 frame = Vec3.atCenterOf(framePos);
		List<BlockPos> surface = new ArrayList<>();
		for (BlockPos source : sources) if (surface(player, source)) surface.add(source);
		surface.sort(Comparator.comparingDouble(at -> Vec3.atCenterOf(at).distanceToSqr(frame)));
		BlockPos best = null;
		double bestCost = Double.MAX_VALUE;
		double reach = player.blockInteractionRange() - 0.3D;
		if (reach < 0.0D) return null;
		double reachSqr = reach * reach;
		double eyeHeight = player.getEyeHeight();
		Vec3 playerPos = player.position();
		LongOpenHashSet checkedSpots = new LongOpenHashSet(256);
		// Scoops take the shore's sources first (the hole fills with flowing lava): the reachable ones move along the shore.
		for (BlockPos source : surface.subList(0, Math.min(96, surface.size()))) {
			double topX = source.getX() + 0.5D;
			double topY = source.getY() + 0.9D;
			double topZ = source.getZ() + 0.5D;
			for (BlockPos at : BlockPos.betweenClosed(source.offset(-4, -1, -4), source.offset(4, 3, 4))) {
				double dx = (at.getX() + 0.5D) - topX;
				double dy = (at.getY() + eyeHeight) - topY;
				double dz = (at.getZ() + 0.5D) - topZ;
				if (dx * dx + dy * dy + dz * dz > reachSqr) continue;
				if (!checkedSpots.add(at.asLong())) continue;
				double pdx = (at.getX() + 0.5D) - playerPos.x;
				double pdy = at.getY() - playerPos.y;
				double pdz = (at.getZ() + 0.5D) - playerPos.z;
				double cost = Math.sqrt(pdx * pdx + pdy * pdy + pdz * pdz) + 0.5D * Math.sqrt(at.distSqr(framePos));
				if (cost >= bestCost) continue;
				if (triedSpots.contains(at) || blocked(at) || blocked(at.above()) || !standable(player, level, at) && !stoodOn(player, at)) continue;
				// Flowing lava from earlier scoops beside the spot: travel refuses routes into its way, so prefer drier shore.
				for (BlockPos near : BlockPos.betweenClosed(at.offset(-2, -1, -2), at.offset(2, 0, 2))) {
					BlockState state = known(player, near);
					if (TravelBuilder.lava(state) && !state.getFluidState().isSource()) {
						cost += 3.0D;
						if (cost >= bestCost) break;
					}
				}
				if (cost < bestCost) { bestCost = cost; best = at.immutable(); }
			}
		}
		return best;
	}

	/** A source a bucket can take from above: open-topped, or under flowing lava (a bucket's ray passes it). */
	private boolean surface(ServerPlayer player, BlockPos source) {
		BlockState over = known(player, source.above());
		return over == null ? poolMemory.contains(source) : over.isAir() || TravelBuilder.lava(over) && !over.getFluidState().isSource();
	}

	/** The seen standing spot nearest {@code target} within {@code radius}, off the frame and mould, not yet tried. */
	private BlockPos nearestStand(ServerPlayer player, BlockPos target, int radius) {
		ServerLevel level = (ServerLevel) player.level();
		BlockPos best = null;
		double bestCost = Double.MAX_VALUE;
		for (BlockPos at : BlockPos.betweenClosed(target.offset(-radius, -3, -radius), target.offset(radius, 4, radius))) {
			if (triedSpots.contains(at) || blocked(at) || blocked(at.above()) || !standable(player, level, at) && !stoodOn(player, at)) continue;
			double cost = Math.sqrt(at.distSqr(target));
			if (cost < bestCost) { bestCost = cost; best = at.immutable(); }
		}
		return best;
	}

	/** One placement through use_item's gates; a refusal they throw (a cell not in sight yet) is a reason, as a returned one is. */
	private String place(ServerPlayer player, BlockPos at, String item) {
		try {
			return environment.place(player, at, Direction.UP, item);
		} catch (AgentDomainException refused) {
			return refused.code() + ": " + refused.getMessage();
		}
	}

	private TickResult placeObsidian(ServerPlayer player, BlockPos cell, long now) {
		Vec3 aim = null;
		try { aim = environment.aim(player, cell, Direction.UP, "minecraft:obsidian"); }
		catch (AgentDomainException blocked) { refusal = blocked.code() + ": " + blocked.getMessage(); }
		if (aim == null) {
			BlockPos spot = standFor(player, eye -> sees(player, eye, cell));
			if (spot == null) return fail(player, "NO_STAND_SPOT", "No seen spot reaches a face to place obsidian at " + xyz(cell) + lastWalk());
			return walkTo(player, spot, now);
		}
		if (!turn(player, aim, false)) return clickStall(player, now);
		String why = place(player, cell, "minecraft:obsidian");
		if (why != null) { refusal = why; return clickStall(player, now); }
		obsidianPlaced++;
		placed++;
		clickTicks = 0;
		pause = 2;
		return running();
	}

	/** A cell the body must not stand in: the frame's plane or the mould behind it. */
	private boolean blocked(BlockPos at) {
		return portal != null && (portal.reserved(at) || mould.contains(at));
	}

	/** Blocks a pillar can use from the hotbar and pack (not the offhand): {@code item} plus every other {@link #pillarFiller}. */
	private static int pillarBlocks(ServerPlayer player, String item) {
		int count = 0;
		for (int slot = 0; slot < 36; slot++) {
			ItemStack stack = player.getInventory().getItem(slot);
			String id = stack.isEmpty() ? null : BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
			if (id != null && (id.equals(item) || pillarFiller(stack))) count += stack.getCount();
		}
		return count;
	}

	/** The filler most carried in the selectable slots, for when the asked block has run out. */
	private static String pillarFill(ServerPlayer player) {
		Map<String, Integer> counts = new HashMap<>();
		for (int slot = 0; slot < 36; slot++) {
			ItemStack stack = player.getInventory().getItem(slot);
			if (pillarFiller(stack)) counts.merge(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString(), stack.getCount(), Integer::sum);
		}
		return counts.entrySet().stream().max(Map.Entry.comparingByValue()).map(Map.Entry::getKey).orElse(null);
	}

	/** A plain building block a player spends on a tower without a second thought: not ore or raw metal kept for smelting. */
	static boolean pillarFiller(ItemStack stack) {
		if (!TravelBuilder.buildingBlock(stack)) return false;
		String path = BuiltInRegistries.ITEM.getKey(stack.getItem()).getPath();
		return !path.endsWith("_ore") && !path.startsWith("raw_") && !path.equals("ancient_debris");
	}

	private static int plainCount(ServerPlayer player) {
		int plain = 0;
		Set<String> seen = new HashSet<>();
		for (int slot = 0; slot < 36; slot++) {
			ItemStack stack = player.getInventory().getItem(slot);
			if (!scaffoldBlock(stack)) continue;
			String id = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
			if (seen.add(id)) plain += carried(player, id);
		}
		return plain;
	}

	/** The mould's block: a plain full block that does not fall, else any scaffold block. */
	private static String mouldItem(ServerPlayer player) {
		String plain = plainBlock(player, false);
		return plain != null ? plain : plainBlock(player, true);
	}


	private TickResult pillarTick(ServerPlayer player, long now) {
		GridPosition current = ServerTravelController.feet(player);
		if (player.onGround() && current.y() >= pillarGoal) {
			if (moveStage == 1) placed++;
			releaseInput();
			if (pillarReturn != null) { phase = pillarReturn; pillarReturn = null; moveStage = 0; cellTicks = 0; return running(); }
			return end(player, TickResult.succeeded("PILLAR_BUILT", facts(player) + "; stood up " + (current.y() - startY) + " blocks on a pillar at "
					+ current.x() + "," + current.y() + "," + current.z()));
		}
		if (through != null) {
			TickResult first = openHead(player, current, now);
			if (first != null) return first;
		}
		BlockPos head = new BlockPos(current.x(), current.y() + 2, current.z());
		BlockState above = known(player, head);
		boolean opens = through != null && PillarThrough.midStep(moveStage, player.onGround());
		if (above == null && !opens) {
			if (lookTicks++ < 15) { apply(player, new AgentInputStates.MotorTarget(player.getYRot(), -90.0F, false, false, false), false, now); return running(); }
			return fail(player, "BUILD_BLOCKED", "The cell over the head at " + xyz(head) + " is unseen; the pillar stopped at " + (current.y() - startY) + " blocks");
		}
		lookTicks = 0;
		if (!opens && (!above.getCollisionShape(player.level(), head).isEmpty() || !above.getFluidState().isEmpty()))
			return fail(player, "BUILD_BLOCKED", describe(above) + " over the head at " + xyz(head) + " stops the pillar at " + (current.y() - startY) + " of " + size + " blocks");
		if (moveStage == 0) {
			// No block asked: plain fillers first, so the tower never spends ore while cobblestone or dirt is left.
			String item = pillarReturn != null ? spareItem(player) : material != null && slot(player, material) >= 0 ? material
					: pillarFill(player) != null || material != null ? pillarFill(player) : plainBlock(player, false);
			if (item == null || carried(player, item) == 0) return short_(player, pillarReturn != null ? "stepping up needs 1 plain block, none left"
					: "the pillar ran out of plain blocks at " + (current.y() - startY) + " of " + size + "; " + (size - (current.y() - startY)) + " more");
			int slot = select(player, slot(player, item), now);
			if (slot >= 0 && player.getInventory().getSelectedSlot() == slot && player.onGround()) { moveStage = 1; moveFeet = current; moveTicks = 0; }
			return running();
		}
		if (++moveTicks > 60) {
			BlockHitResult seen = TravelBuilder.crosshair(player);
			return fail(player, "BUILD_BLOCKED", "Could not pillar up at " + current.x() + "," + current.y() + "," + current.z() + String.format(Locale.ROOT,
					" (feet y %.2f, pitch %.0f, %s, holding %s, crosshair %s)", player.getY(), player.getXRot(), player.onGround() ? "on the ground" : "in the air",
					BuiltInRegistries.ITEM.getKey(player.getMainHandItem().getItem()), seen == null ? "none" : xyz(seen.getBlockPos()) + " " + seen.getDirection().getSerializedName()));
		}
		BlockPos cellBelow = new BlockPos(moveFeet.x(), moveFeet.y(), moveFeet.z());
		if (solid(player, cellBelow) && player.onGround() && current.y() > moveFeet.y()) { placed++; moveStage = 0; return running(); }
		if (player.onGround() && current.y() == moveFeet.y()) {
			BlockPos under = BlockPos.containing(player.getX(), moveFeet.y() - 1, player.getZ());
			if (player.level().getBlockState(under).getCollisionShape(player.level(), under).isEmpty()) {
				double dx = moveFeet.x() + 0.5D - player.getX(), dz = moveFeet.z() + 0.5D - player.getZ();
				apply(player, new AgentInputStates.MotorTarget(player.getYRot(), 90.0F, true, false, false, (float) Math.toDegrees(Math.atan2(-dx, dz))), true, now);
				return running();
			}
		}
		boolean high = player.getY() >= moveFeet.y() + 1.0D + 1.0E-3D;
		BlockHitResult hit = TravelBuilder.crosshair(player);
		// A snow layer or plant in the feet cell takes the click itself: vanilla replaces it with the placed block.
		boolean replaceable = hit != null && hit.getBlockPos().equals(cellBelow) && player.level().getBlockState(cellBelow).canBeReplaced();
		if (high && hit != null && hit.getDirection() == Direction.UP && (hit.getBlockPos().equals(cellBelow.below()) || replaceable)) TravelBuilder.click(player, hit);
		apply(player, new AgentInputStates.MotorTarget(player.getYRot(), 90.0F, false, player.onGround() && player.getXRot() > 85.0F, false), true, now);
		return running();
	}


	/** {@link PillarThrough}: to the middle of the block, then the block over the head out. Null when the step up may begin. */
	private TickResult openHead(ServerPlayer player, GridPosition current, long now) {
		if (PillarThrough.midStep(moveStage, player.onGround())) return null;
		through.at(current.y());
		double dx = current.x() + 0.5D - player.getX(), dz = current.z() + 0.5D - player.getZ();
		if (PillarThrough.offMiddle(dx, dz) && through.steps++ < PillarThrough.STEP_TICKS) {
			apply(player, new AgentInputStates.MotorTarget(player.getYRot(), player.getXRot(), true, false, false, (float) Math.toDegrees(Math.atan2(-dx, dz))), true, now);
			return running();
		}
		BlockPos head = new BlockPos(current.x(), current.y() + 2, current.z());
		if (through.fluid != null) return closeHead(player, head, current);
		AgentInputStates.MotorTarget up = new AgentInputStates.MotorTarget(player.getYRot(), -90.0F, false, false, false);
		BlockState over = known(player, head), above = known(player, head.above());
		if (over == null) {
			if (through.looks++ >= PillarThrough.LOOK_TICKS) return null;
			apply(player, up, true, now);
			return running();
		}
		List<BlockState> beside = new ArrayList<>();
		for (Direction side : Direction.Plane.HORIZONTAL) beside.add(known(player, head.relative(side)));
		boolean dug = head.equals(through.opened);
		if (!over.getCollisionShape(player.level(), head).isEmpty()) {
			String why = dug ? "it came down into the opening"
					: PillarThrough.keeps(over, above, beside, FarSight.looksBuilt((ServerLevel) player.level(), over),
							TravelBuilder.mineTicks(player, over, over.getDestroySpeed(player.level(), head))[1]);
			if (why == null) {
				through.opened = head;
				try { return startChild(player, Child.OPEN_HEAD, environment.clear(player, head, Math.min(20_000L, Math.max(1L, deadline - now)))); }
				catch (AgentDomainException refused) { why = refused.code() + " " + refused.getMessage(); }
			}
			return fail(player, "BUILD_BLOCKED", describe(over) + " over the head at " + xyz(head) + " stops the pillar at " + (current.y() - startY) + " of " + size + " blocks: " + why);
		}
		if (!dug) return null;
		if (PillarThrough.flows(over, above, beside)) {
			through.fluid = "a fluid showed in the opening over the head at " + xyz(head);
			return running();
		}
		// It sees every side of the opening as a rule at once; one it cannot see is watched for what may flow out of it.
		if (PillarThrough.seenAll(above, beside) || through.watched++ >= PillarThrough.WATCH_TICKS) return null;
		apply(player, up, true, now);
		return running();
	}

	/** Puts a block back into the opening a fluid shows in, then ends the pillar. */
	private TickResult closeHead(ServerPlayer player, BlockPos head, GridPosition current) {
		String item = spareItem(player), left = "; no block went back in";
		if (full(player, head)) left = "; closed it again";
		else if (item != null && through.plugs++ < PillarThrough.PLUG_TICKS) {
			Vec3 aim = null;
			try { aim = environment.aim(player, head, Direction.UP, item); }
			catch (AgentDomainException blocked) { left += " (" + blocked.code() + ")"; }
			if (aim != null) {
				if (turn(player, aim, false) && place(player, head, item) == null) placed++;
				return running();
			}
		}
		return fail(player, "BUILD_BLOCKED", through.fluid + left + "; the pillar stopped at " + (current.y() - startY) + " of " + size + " blocks");
	}

	/** A 1-wide line toward x,z: travel_to's judgement of the cell ahead, its sneak-bridge for a gap, a plain step otherwise. */
	private TickResult bridgeTick(ServerPlayer player, long now) {
		if (move != null) return moveTick(player, now);
		GridPosition feet = ServerTravelController.feet(player);
		if (lineStart == null) lineStart = feet;
		if (player.onGround()) cells = Math.max(cells, lineCells(lineStart, feet, line));
		// Between moves the body stands still and crouched: on magma one upright tick burns.
		if (lease != null || BrinkGuard.onMagma(player)) apply(player, new AgentInputStates.MotorTarget(player.getYRot(), player.getXRot(), false, false, false), true, now);
		double dx = requested.getX() + 0.5D - player.getX(), dz = requested.getZ() + 0.5D - player.getZ();
		double along = dx * line.getStepX() + dz * line.getStepZ();
		if (along <= 0.7D && player.onGround()) {
			releaseInput();
			return end(player, TickResult.succeeded("BRIDGE_BUILT", facts(player) + "; reached " + feet.x() + "," + feet.y() + "," + feet.z()
					+ " along " + line.getSerializedName() + " toward " + xyz(requested)));
		}
		if (cells >= size) {
			releaseInput();
			return end(player, TickResult.succeeded("BRIDGE_BUILT", facts(player) + "; covered " + cells + " cells along " + line.getSerializedName()
					+ " (size limit), " + String.format(Locale.ROOT, "%.0f", along) + " blocks short of " + xyz(requested)));
		}
		MinecraftNavigationWorld world = new MinecraftNavigationWorld((ServerLevel) player.level(), player);
		String item = material != null ? material : plainBlock(player, false);
		TravelBuilder.Plan plan = TravelBuilder.decide(world, cell -> world.stateAt(new BlockPos(cell.x(), cell.y(), cell.z())), feet, line,
				item != null && carried(player, item) > 0, 0);
		if (!plan.possible() && "unseen".equals(plan.refusalCode()) && glances++ < 3) {
			lookAim = player.getEyePosition().add(line.getStepX() * 2.0D, -2.0D, line.getStepZ() * 2.0D);
			lookTicks = 0;
		}
		if (lookAim != null) {
			releaseInput();
			if (!ServerLookController.turnToward(player, lookAim) && lookTicks++ < 20) return running();
			lookAim = null;
			return running();
		}
		if (!plan.possible()) {
			if ("out-of-blocks".equals(plan.refusalCode())) return short_(player, "the bridge ran out of plain blocks after " + placed + "; " + plan.refusal());
			return fail(player, "BUILD_BLOCKED", "The bridge line " + line.getSerializedName() + " stops at " + feet.x() + "," + feet.y() + "," + feet.z() + ": " + plan.refusal());
		}
		glances = 0;
		switch (plan.kind()) {
			case STEP, CROSS, BRIDGE, FILL -> {
				if ((plan.kind() == TravelBuilder.Kind.BRIDGE || plan.kind() == TravelBuilder.Kind.FILL) && item == null)
					return short_(player, "the bridge needs plain full blocks, none carried");
				move = plan;
				moveFeet = feet;
				moveStage = 0;
				moveTicks = 0;
				centred = false;
				return running();
			}
			default -> {
				return fail(player, "BUILD_BLOCKED", "The bridge line " + line.getSerializedName() + " at " + feet.x() + "," + feet.y() + "," + feet.z()
						+ " needs a " + plan.kind().name().toLowerCase(Locale.ROOT).replace('_', ' ') + ", not a bridge; travel_to with build:true goes over or through it");
			}
		}
	}

	private TickResult moveTick(ServerPlayer player, long now) {
		moveTicks++;
		boolean placing = move.kind() == TravelBuilder.Kind.BRIDGE || move.kind() == TravelBuilder.Kind.FILL;
		if (placing && moveStage == 0 && !centred) {
			double dx = moveFeet.x() + 0.5D - player.getX(), dz = moveFeet.z() + 0.5D - player.getZ();
			if (dx * dx + dz * dz <= ServerTravelController.CENTRED * ServerTravelController.CENTRED && player.onGround() || moveTicks > 40) { centred = true; moveTicks = 0; }
			else {
				apply(player, new AgentInputStates.MotorTarget(player.getYRot(), player.getXRot(), true, false, false, (float) Math.toDegrees(Math.atan2(-dx, dz))), true, now);
				return running();
			}
		}
		return switch (move.kind()) {
			case FILL -> fillTick(player, now);
			case STEP, CROSS -> stepMove(player, now);
			default -> bridgeMove(player, now);
		};
	}

	/**
	 * Whether a bridge step is walked crouched (travel_to's rule): over magma, on a level step, and when the cell past the
	 * goal is no ground or a hazard, so a jump up a ledge with a drop behind lands crouched and vanilla holds it at the lip.
	 */
	static boolean stepCrouch(TravelBuilder.Kind kind, int rise, boolean pastStandable, boolean wallRunout, boolean pastExposed) {
		return kind == TravelBuilder.Kind.CROSS || rise == 0 || !pastStandable && !wallRunout || pastExposed;
	}

	static int lineCells(GridPosition start, GridPosition feet, Direction line) {
		return Math.max(0, (feet.x() - start.x()) * line.getStepX() + (feet.z() - start.z()) * line.getStepZ());
	}

	private void moveDone() {
		move = null;
		moveStage = 0;
		stepWalk = null;
	}

	/**
	 * travel_to's step: one cell along the line, crouched by {@link #stepCrouch}; a step down goes through navigation. The
	 * goal is stamped as the commanded destination every tick, so the brink guard judges a jump's landing before take-off.
	 * A step that does not arrive hands back with why.
	 */
	private TickResult stepMove(ServerPlayer player, long now) {
		Direction direction = move.direction();
		GridPosition goal = moveFeet.offset(direction.getStepX(), move.count(), direction.getStepZ());
		String cell = goal.x() + "," + goal.y() + "," + goal.z();
		if (move.count() < 0) {
			if (stepWalk == null) { releaseInput(); stepWalk = new ServerNavigationController(new Vec3(goal.x() + 0.5D, goal.y(), goal.z() + 0.5D), 0.3D, false, now, 8_000L); }
			TickResult walked = stepWalk.tick(player, now);
			if (walked.state() == State.RUNNING) return running();
			stepWalk.cancel(player);
			if (walked.state() != State.SUCCEEDED) return fail(player, "BUILD_BLOCKED", "The step down to " + cell + " failed: " + walked.reasonCode() + " " + walked.message());
			moveDone();
			return running();
		}
		if (ServerTravelController.stepArrived(player.position(), ServerTravelController.feet(player), goal, player.onGround())) { moveDone(); return running(); }
		if (moveTicks > 80) return fail(player, "BUILD_BLOCKED", "Could not step onto " + cell + (move.kind() == TravelBuilder.Kind.CROSS ? " (magma, crouched)" : "")
				+ (BrinkGuard.savedSince(player, stepStartedAt) == null ? "" : "; " + BrinkGuard.savedSince(player, stepStartedAt)));
		if (moveTicks == 1) {
			stepStartedAt = player.level().getGameTime();
			MinecraftNavigationWorld world = new MinecraftNavigationWorld((ServerLevel) player.level(), player);
			GridPosition past = goal.offset(direction.getStepX(), 0, direction.getStepZ());
			boolean wallRunout = world.cellAt(past) == dev.agaminggod.mineagen.client.navigation.WalkabilityView.Cell.SAFE_SUPPORT
					|| world.cellAt(past.offset(0, 1, 0)) == dev.agaminggod.mineagen.client.navigation.WalkabilityView.Cell.SAFE_SUPPORT;
			stepSneak = stepCrouch(move.kind(), move.count(), world.isStandable(past), wallRunout, world.exposureCost(past) > 0);
		}
		boolean sneak = stepSneak;
		BrinkGuard.commandedDestination(player, new Vec3(goal.x() + 0.5D, goal.y(), goal.z() + 0.5D));
		double dx = goal.x() + 0.5D - player.getX(), dz = goal.z() + 0.5D - player.getZ();
		boolean jump = goal.y() > moveFeet.y() && player.onGround() && dx * dx + dz * dz < 1.44D && ServerTravelController.feet(player).y() < goal.y();
		apply(player, new AgentInputStates.MotorTarget((float) Math.toDegrees(Math.atan2(-dx, dz)), 30.0F, true, jump, false), sneak, now);
		return running();
	}

	private TickResult bridgeMove(ServerPlayer player, long now) {
		Direction direction = move.direction();
		BlockPos support = new BlockPos(moveFeet.x(), moveFeet.y() - 1, moveFeet.z());
		BlockPos target = support.relative(direction);
		if (moveStage == 0) {
			int slot = select(player, slot(player, material != null ? material : plainBlock(player, false)), now);
			if (slot >= 0 && player.getInventory().getSelectedSlot() == slot) {
				moveStage = 1;
				bridgeAttachment = bridgeAttachment(player, target);
				float[] view = bridgeAttachment == null ? new float[] { TravelBuilder.yaw(direction.getOpposite()), 81.0F }
						: TravelBuilder.lookAt(player.getEyePosition(), bridgeAttachment.getLocation());
				bridgeViewYaw = view[0];
				bridgeViewPitch = view[1];
			}
			return running();
		}
		float back = TravelBuilder.yaw(direction.getOpposite());
		if (moveStage == 1) {
			if (solid(player, target)) { moveStage = 2; return running(); }
			if (moveTicks > 120) return fail(player, "BUILD_BLOCKED", "Could not reach a view of the side of " + xyz(support) + " to bridge " + xyz(target));
			BlockHitResult hit = TravelBuilder.crosshair(player);
			if (bridgeAttachment != null) {
				boolean onFace = hit != null && hit.getBlockPos().equals(bridgeAttachment.getBlockPos()) && hit.getDirection() == bridgeAttachment.getDirection();
				if (onFace && player.onGround() && !player.getBoundingBox().intersects(new AABB(target))) {
					TravelBuilder.click(player, hit);
					if (solid(player, target)) { placed++; moveStage = 2; }
				}
				apply(player, new AgentInputStates.MotorTarget(bridgeViewYaw, bridgeViewPitch, false, false, false), true, now);
				return running();
			}
			boolean onFace = hit != null && hit.getBlockPos().equals(support) && hit.getDirection() == direction;
			if (onFace && player.onGround() && !player.getBoundingBox().intersects(new AABB(target))) {
				TravelBuilder.click(player, hit);
				if (solid(player, target)) { placed++; moveStage = 2; }
				apply(player, new AgentInputStates.MotorTarget(back, 81.0F, false, false, false), true, now);
				return running();
			}
			double gx = moveFeet.x() + 0.5D + direction.getStepX() - player.getX(), gz = moveFeet.z() + 0.5D + direction.getStepZ() - player.getZ();
			double alongSupport = (player.getX() - moveFeet.x() - 0.5D) * direction.getStepX() + (player.getZ() - moveFeet.z() - 0.5D) * direction.getStepZ();
			apply(player, new AgentInputStates.MotorTarget(back, 81.0F, true, false, false, (float) Math.toDegrees(Math.atan2(-gx, gz))), alongSupport >= 0.25D, now);
			return running();
		}
		GridPosition onto = moveFeet.offset(direction.getStepX(), 0, direction.getStepZ());
		double dx = onto.x() + 0.5D - player.getX(), dz = onto.z() + 0.5D - player.getZ();
		double along = -(dx * direction.getStepX() + dz * direction.getStepZ());
		if (along > -0.15D && player.onGround() && ServerTravelController.feet(player).equals(onto)) { moveDone(); return running(); }
		if (moveTicks > 200) return fail(player, "BUILD_BLOCKED", "Could not step onto the bridge block at " + xyz(target));
		apply(player, new AgentInputStates.MotorTarget(bridgeViewYaw, bridgeViewPitch, true, false, false, (float) Math.toDegrees(Math.atan2(-dx, dz))), along > 0.0D, now);
		return running();
	}

	private BlockHitResult bridgeAttachment(ServerPlayer player, BlockPos target) {
		MinecraftNavigationWorld seen = new MinecraftNavigationWorld((ServerLevel) player.level(), player);
		Vec3 eye = player.getEyePosition();
		BlockHitResult best = null;
		double bestTurn = Double.POSITIVE_INFINITY;
		for (Direction side : Direction.Plane.HORIZONTAL) {
			BlockPos anchor = target.relative(side);
			BlockState state = seen.stateAt(anchor);
			if (state == null || !state.isCollisionShapeFullBlock(player.level(), anchor)) continue;
			Direction face = side.getOpposite();
			Vec3 normal = new Vec3(face.getStepX(), face.getStepY(), face.getStepZ());
			Vec3 point = Vec3.atCenterOf(anchor).add(normal.scale(0.5D));
			if (eye.distanceTo(point) > player.blockInteractionRange()) continue;
			BlockHitResult hit = player.level().clip(new net.minecraft.world.level.ClipContext(eye, point.subtract(normal.scale(0.01D)),
					net.minecraft.world.level.ClipContext.Block.OUTLINE, net.minecraft.world.level.ClipContext.Fluid.NONE, player));
			if (hit.getType() != net.minecraft.world.phys.HitResult.Type.BLOCK || !hit.getBlockPos().equals(anchor) || hit.getDirection() != face) continue;
			float[] look = TravelBuilder.lookAt(eye, point);
			double turn = Math.abs(AgentInputStates.shortestAngleDelta(player.getYRot(), look[0])) + Math.abs(player.getXRot() - look[1]);
			if (turn < bestTurn) { best = hit; bestTurn = turn; }
		}
		return best;
	}

	private TickResult fillTick(ServerPlayer player, long now) {
		Direction direction = move.direction();
		BlockPos hole = new BlockPos(moveFeet.x() + direction.getStepX(), moveFeet.y() - 1, moveFeet.z() + direction.getStepZ());
		if (moveStage == 0) {
			int slot = select(player, slot(player, material != null ? material : plainBlock(player, false)), now);
			if (slot >= 0 && player.getInventory().getSelectedSlot() == slot) moveStage = 1;
			return running();
		}
		if (moveStage == 1) {
			if (solid(player, hole)) { moveStage = 2; return running(); }
			if (moveTicks > 100) return fail(player, "BUILD_BLOCKED", "Could not place a block into the hole at " + xyz(hole));
			float[] look = TravelBuilder.lookAt(player.getEyePosition(), new Vec3(hole.getX() + 0.5D, hole.getY() + 0.02D, hole.getZ() + 0.5D));
			boolean overlaps = player.getBoundingBox().intersects(new AABB(hole));
			BlockHitResult hit = TravelBuilder.crosshair(player);
			if (!overlaps && hit != null && hit.getBlockPos().equals(hole.below()) && hit.getDirection() == Direction.UP && player.onGround()) {
				TravelBuilder.click(player, hit);
				if (solid(player, hole)) { placed++; moveStage = 2; }
			}
			apply(player, new AgentInputStates.MotorTarget(look[0], look[1], overlaps, false, false, overlaps ? TravelBuilder.yaw(direction.getOpposite()) : Float.NaN), true, now);
			return running();
		}
		releaseInput();
		moveDone();
		return running();
	}


	/**
	 * The one seen, dry, quickly broken block hiding a known lava source in reach, with the source below both it and the
	 * feet so the opening cannot let it flow toward the body; null when there is none.
	 */
	private BlockPos scoopWindow(ServerPlayer player, List<BlockPos> sources) {
		ServerLevel level = (ServerLevel) player.level();
		Vec3 eye = player.getEyePosition();
		BlockPos feet = player.blockPosition();
		double reach = player.blockInteractionRange() - 0.3D;
		BlockPos best = null;
		double bestDistance = Double.MAX_VALUE;
		for (BlockPos source : sources) {
			if (source.getY() >= feet.getY()) continue;
			Vec3 surface = new Vec3(source.getX() + 0.5D, source.getY() + 0.85D, source.getZ() + 0.5D);
			double distance = surface.distanceTo(eye);
			if (distance > reach || distance >= bestDistance) continue;
			BlockPos block = onlyBlockBetween(player, eye, surface, source);
			if (block == null || block.getY() <= source.getY() || uncoverDead.contains(block) || inFootprint(block) || mould.contains(block)
					|| block.equals(feet) || block.equals(feet.above()) || block.equals(feet.below())) continue;
			BlockState state = known(player, block);
			if (state == null || state.isAir() || !state.getFluidState().isEmpty() || clearTicks(player, level, block, state) > MAX_CLEAR_TICKS) continue;
			boolean wet = false;
			for (Direction side : Direction.values()) {
				if (side == Direction.DOWN) continue;
				BlockState next = known(player, block.relative(side));
				if (next != null && !next.getFluidState().isEmpty()) wet = true;
			}
			if (wet) continue;
			best = block.immutable();
			bestDistance = distance;
		}
		return best;
	}

	/**
	 * One step of a 1x2 way dug toward the nearest known source a little below the feet, then step in. With lava heard at
	 * that level the step goes one block up, as a player digs over a pool to scoop it from above. Never through the frame
	 * or mould, onto an open drop or a lava floor. Null when no step is left.
	 */
	private TickResult digTowardLava(ServerPlayer player, List<BlockPos> sources, long now) {
		// A cell is only mined to be stepped into: with no walk left to step, nothing is dug.
		if (fetchDigs >= MAX_FETCH_DIGS || sources.isEmpty() || walks >= MAX_WALKS - 1) return null;
		ServerLevel level = (ServerLevel) player.level();
		BlockPos feet = player.blockPosition();
		BlockPos target = null;
		double best = Double.MAX_VALUE;
		for (BlockPos source : sources) {
			if (source.getY() >= feet.getY() || feet.getY() - source.getY() > 4) continue;
			double across = Math.hypot(source.getX() - feet.getX(), source.getZ() - feet.getZ());
			if (across <= FETCH_DIG_REACH && across < best) { best = across; target = source; }
		}
		if (target == null) return null;
		int dx = target.getX() - feet.getX(), dz = target.getZ() - feet.getZ();
		Direction alongX = dx > 0 ? Direction.EAST : dx < 0 ? Direction.WEST : null;
		Direction alongZ = dz > 0 ? Direction.SOUTH : dz < 0 ? Direction.NORTH : null;
		Direction[] order = Math.abs(dx) >= Math.abs(dz) ? new Direction[] { alongX, alongZ } : new Direction[] { alongZ, alongX };
		for (Direction step : order) {
			if (step == null) continue;
			BlockPos next = feet.relative(step);
			rises:
			for (int rise = 0; rise <= 1; rise++) {
				BlockPos stand = next.above(rise);
				// Up a block: the cell over the head opens too, for the jump onto the step.
				BlockPos[] cells = rise == 0 ? new BlockPos[] { stand, stand.above() } : new BlockPos[] { feet.above(2), stand, stand.above() };
				for (BlockPos cell : cells) if (inFootprint(cell) || mould.contains(cell)) continue rises;
				// Up a block stands on the cell ahead at the feet: only while it is still known solid rock.
				if (rise == 1) {
					BlockState ahead = known(player, next);
					if (ahead == null || ahead.isAir() || !ahead.getFluidState().isEmpty()) continue;
				}
				// Up a block opens the cell over the head: sand or gravel resting on it would drop onto the body.
				if (rise == 1 && (fallingBlock(known(player, feet.above(3))) || fallingBlock(known(player, stand.above(2))))) continue;
				for (BlockPos cell : cells) {
					BlockState state = known(player, cell);
					if (state == null) {
						TickResult look = lookOnce(player, cell);
						if (look != null) return look;
						continue rises;
					}
					if (!state.getFluidState().isEmpty()) continue rises;
					if (state.isAir()) continue;
					// Water or lava known beside or over the cell would flow into the way once it is open, as for the window.
					if (fluidBeside(player, cell)) continue rises;
					if (uncoverDead.contains(cell) || clearTicks(player, level, cell, state) > MAX_CLEAR_TICKS) continue rises;
					fetchDigs++;
					uncoverCell = cell.immutable();
					uncoverForFetch = true;
					releaseInput();
					try {
						LOGGER.info("[build] {} digs {} toward the lava at {}", player.getGameProfile().name(), xyz(cell), xyz(target));
						return startChild(player, Child.UNCOVER, environment.uncover(player, cell, Math.min(15_000L, Math.max(1L, deadline - now))));
					} catch (AgentDomainException refused) {
						uncoverDead.add(cell);
						LOGGER.info("[build] {} could not open {}: {} {}", player.getGameProfile().name(), xyz(cell), refused.code(), refused.getMessage());
						continue rises;
					}
				}
				// The floor under a mined cell lay inside rock, never seen: look at it before stepping in.
				BlockState floor = known(player, stand.below());
				if (floor == null) {
					TickResult look = lookOnce(player, stand.below());
					if (look != null) return look;
					continue;
				}
				if (floor.isAir() || !floor.getFluidState().isEmpty()) continue;
				// The opened way showed water or lava beside it (unseen in the rock until now): never step in beside it.
				if (fluidBeside(player, stand) || fluidBeside(player, stand.above())) {
					LOGGER.info("[build] {} leaves the way at {}: water or lava beside it", player.getGameProfile().name(), xyz(stand));
					continue;
				}
				if (standable(player, level, stand) && walks < MAX_WALKS - 1) return walkTo(player, stand, now);
			}
		}
		return null;
	}

	/** Turn to look at a cell not in sight memory, once; null once it was looked at. */
	private TickResult lookOnce(ServerPlayer player, BlockPos cell) {
		if (fetchDigLooked.contains(cell)) return null;
		releaseInput();
		if (ServerLookController.turnToward(player, Vec3.atCenterOf(cell))) { fetchDigLooked.add(cell.immutable()); pause = 3; }
		return running();
	}

	/** The single known solid cell on the line from {@code from} to {@code to} (the source's own cell aside), else null. */
	private BlockPos onlyBlockBetween(ServerPlayer player, Vec3 from, Vec3 to, BlockPos source) {
		BlockPos[] found = new BlockPos[1];
		Boolean clear = net.minecraft.world.level.BlockGetter.traverseBlocks(from, to, player.level(), (getter, cell) -> {
			if (cell.equals(source)) return null;
			BlockState state = known(player, cell);
			if (state == null || !state.getFluidState().isEmpty()) return Boolean.FALSE;
			if (state.isAir()) return null;
			if (found[0] != null) return Boolean.FALSE;
			found[0] = cell.immutable();
			return null;
		}, getter -> Boolean.TRUE);
		return Boolean.TRUE.equals(clear) ? found[0] : null;
	}

	private TickResult walkTo(ServerPlayer player, BlockPos spot, long now) {
		if (walks >= MAX_WALKS) return fail(player, "NO_STAND_SPOT", MAX_WALKS + " walks did not bring the work into reach" + lastWalk());
		releaseInput();
		walks++;
		triedSpots.add(spot);
		walkTarget = spot;
		moveForClick = false;
		// During a cast the frame and mould hide the way round from travel's planner; a step back or an uncover walk goes
		// the short way travel finds.
		List<BlockPos> way = casting && phase != Phase.PLUG && phase != Phase.UNCOVER ? wayWalked(player, spot) : null;
		LOGGER.info("[build] {} walk {} to {} in {} ({})", player.getGameProfile().name(), walks, xyz(spot), phase, way != null && way.size() > 3 ? way.size() + " steps walked before" : "travel");
		if (way != null && way.size() > 3) {
			// Cell by cell along steps it took: travel plans only through what is in sight, and a way round the frame is not.
			followingWalkedWay = true;
			wayBack.addAll(way.subList(1, way.size()));
			nextHop(now);
			return running();
		}
		walk = new ServerNavigationController(Vec3.atBottomCenterOf(spot), 0.35D, false, now, 20_000L);
		return running();
	}

	static BlockPos lavaNamed(String message) {
		java.util.regex.Matcher m = java.util.regex.Pattern.compile("lava at (-?\\d+),\\s*(-?\\d+),\\s*(-?\\d+)").matcher(String.valueOf(message));
		return m.find() ? new BlockPos(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3))) : null;
	}

	/** Whether the seen lava joined to {@code at} holds a source (a flow that stays), else it drains. */
	private boolean fed(ServerPlayer player, BlockPos at) {
		Set<BlockPos> seen = new HashSet<>(List.of(at));
		java.util.ArrayDeque<BlockPos> queue = new java.util.ArrayDeque<>(List.of(at));
		while (!queue.isEmpty() && seen.size() < 256) {
			BlockPos cell = queue.poll();
			BlockState state = known(player, cell);
			if (lavaSource(state)) return true;
			if (!TravelBuilder.lava(state)) continue;
			for (Direction side : Direction.values()) if (seen.add(cell.relative(side).immutable())) queue.add(cell.relative(side).immutable());
		}
		return false;
	}

	private void recordStep(ServerPlayer player) {
		BlockPos at = player.blockPosition().immutable();
		if (at.equals(lastStood)) return;
		if (stepsWalked.size() < 4096) {
			var seen = SeenTerrain.of(player);
			for (BlockPos touched : List.of(at.below(), at, at.above())) {
				BlockState state = seen.known(touched.getX(), touched.getY(), touched.getZ());
				if (state != null) walkedGround.put(touched, state);
			}
		}
		if (lastStood != null && stepsWalked.size() < 4096 && Math.abs(at.getX() - lastStood.getX()) <= 1 && Math.abs(at.getZ() - lastStood.getZ()) <= 1
				&& at.getY() - lastStood.getY() <= 1 && lastStood.getY() - at.getY() <= 3) {
			stepsWalked.computeIfAbsent(lastStood.immutable(), k -> new HashSet<>()).add(at.immutable());
			if (lastStood.getY() - at.getY() <= 1) stepsWalked.computeIfAbsent(at.immutable(), k -> new HashSet<>()).add(lastStood.immutable());
		}
		lastStood = at.immutable();
	}

	private List<BlockPos> wayWalked(ServerPlayer player, BlockPos target) {
		BlockPos from = player.blockPosition();
		if (!stepsWalked.containsKey(from) || !stepsWalked.containsKey(target)) return null;
		java.util.Map<BlockPos, BlockPos> parent = new java.util.HashMap<>();
		java.util.ArrayDeque<BlockPos> queue = new java.util.ArrayDeque<>(List.of(from));
		parent.put(from, from);
		while (!queue.isEmpty()) {
			BlockPos at = queue.poll();
			if (at.equals(target)) break;
			for (BlockPos next : stepsWalked.getOrDefault(at, Set.of())) {
				if (parent.containsKey(next) || blocked(next) || blocked(next.above())) continue;
				// A cell since filled (a cast block, a placed one) is no longer a step.
				BlockState feet = known(player, next), head = known(player, next.above());
				if (feet != null && !feet.getCollisionShape(player.level(), next).isEmpty() || head != null && !head.getCollisionShape(player.level(), next.above()).isEmpty()) continue;
				parent.put(next, at);
				queue.add(next);
			}
		}
		if (!parent.containsKey(target)) return null;
		List<BlockPos> way = new ArrayList<>();
		for (BlockPos at = target; !at.equals(from); at = parent.get(at)) way.add(at);
		way.add(from);
		java.util.Collections.reverse(way);
		return way;
	}

	private void nextHop(long now) {
		BlockPos hop = wayBack.poll();
		if (!wayBack.isEmpty()) hop = wayBack.poll();
		walk = new ServerNavigationController(Vec3.atBottomCenterOf(hop), wayBack.isEmpty() ? 0.35D : 0.6D, false, now, 10_000L);
	}

	/** The nearest seen standing spot near the site, not yet tried and off the blueprint, from which {@code sees} holds. */
	private BlockPos standFor(ServerPlayer player, Predicate<Vec3> sees) {
		ServerLevel level = (ServerLevel) player.level();
		BlockPos around = portal != null ? portal.at(1, 1) : player.blockPosition();
		triedSpots.add(player.blockPosition().immutable());
		BlockPos best = null;
		double bestCost = Double.MAX_VALUE;
		for (BlockPos at : BlockPos.betweenClosed(around.offset(-5, -2, -5), around.offset(5, 3, 5))) {
			if (triedSpots.contains(at)) continue;
			if (blocked(at) || blocked(at.above())) continue;
			if (!standable(player, level, at) && !stoodOn(player, at)) continue;
			Vec3 eye = Vec3.atBottomCenterOf(at).add(0.0D, player.getEyeHeight(), 0.0D);
			if (!sees.test(eye)) continue;
			double cost = Vec3.atBottomCenterOf(at).distanceTo(player.position());
			if (portal != null && Math.abs(portal.axis() == Direction.Axis.Z ? at.getX() - portal.origin().getX() : at.getZ() - portal.origin().getZ()) <= 1) cost += 2.0D;
			if (cost < bestCost) { bestCost = cost; best = at.immutable(); }
		}
		return best;
	}

	private boolean inFootprint(BlockPos at) {
		return portal != null && portal.reserved(at);
	}

	private boolean inFrontOfMould(BlockPos at) {
		BlockPos origin = portal.origin();
		return (at.getX() - origin.getX()) * back.getStepX() + (at.getZ() - origin.getZ()) * back.getStepZ() < 0;
	}

	private boolean standable(ServerPlayer player, ServerLevel level, BlockPos at) {
		BlockState below = known(player, at.below());
		if (below == null || !below.isFaceSturdy(level, at.below(), Direction.UP) || !below.getFluidState().isEmpty()) return false;
		for (BlockPos body : new BlockPos[] { at, at.above() }) {
			BlockState state = known(player, body);
			if (state == null || !state.getCollisionShape(level, body).isEmpty() || TravelBuilder.fire(state)) return false;
			// A cast's own poured water runs out over the working ground for a moment: flowing water there is no bar.
			if (!state.getFluidState().isEmpty() && !(casting && !state.getFluidState().isSource() && state.getFluidState().getType().isSame(Fluids.WATER))) return false;
		}
		for (Direction side : Direction.Plane.HORIZONTAL) if (TravelBuilder.lava(known(player, at.relative(side)))) return false;
		return true;
	}

	/** A cell not seen yet: look at it, then walk somewhere it can be seen from; with no spot left, hand back. */
	private TickResult observe(ServerPlayer player, BlockPos cell, long now) {
		if (!cell.equals(lookCell)) { lookCell = cell.immutable(); lookTicks = 0; stoodWalks = 0; lookedFrom.clear(); lineDigs = 0; }
		if (lookTicks++ < 20) { releaseInput(); ServerLookController.turnToward(player, Vec3.atCenterOf(cell)); return running(); }
		lookTicks = 0;
		if (portal != null && ClearLine.enabled()) return observeAlongLine(player, cell, now);
		BlockPos stood = stoodWalks < 3 ? stoodSpotFor(player, cell) : null;
		if (stood != null) stoodWalks++;
		BlockPos spot = stood != null ? stood : standFor(player, eye -> eye.distanceTo(Vec3.atCenterOf(cell)) < player.blockInteractionRange() - 0.5D);
		LOGGER.info("[build] {} unseen cell {}: walk to {} ({})", player.getGameProfile().name(), xyz(cell), spot == null ? "none" : xyz(spot), stood != null ? "a spot stood on" : "a seen spot");
		if (spot == null) return fail(player, "BUILD_BLOCKED", "Cell " + xyz(cell) + " stays unseen" + lastWalk());
		return walkTo(player, spot, now);
	}

	/** From a spot with a clear line to the cell; with none left, one block in the way is dug out and it looks again. */
	private TickResult observeAlongLine(ServerPlayer player, BlockPos cell, long now) {
		lookedFrom.add(player.blockPosition().immutable());
		BlockPos spot = lookedFrom.size() <= ClearLine.MAX_LOOKS ? lineSpot(player, cell) : null;
		if (spot != null) {
			LOGGER.info("[build] {} unseen cell {}: walk to {} (clear line)", player.getGameProfile().name(), xyz(cell), xyz(spot));
			lookedFrom.add(spot);
			return walkTo(player, spot, now);
		}
		BlockPos way = lineDigs < ClearLine.MAX_DIGS ? ClearLine.inTheWay(player.level(), at -> lineKnown(player, at), player.getEyePosition(), cell, at -> opensLine(player, at)) : null;
		LOGGER.info("[build] {} unseen cell {}: {}", player.getGameProfile().name(), xyz(cell), way == null ? "no clear line" : "digs " + xyz(way) + " out of the way");
		if (way == null) return fail(player, "BUILD_BLOCKED", "Cell " + xyz(cell) + " stays unseen: no spot with a clear line to it" + lastWalk());
		lineDigs++;
		uncoverCell = way;
		uncoverForFetch = true;
		releaseInput();
		try {
			return startChild(player, Child.UNCOVER, environment.uncover(player, way, Math.min(15_000L, Math.max(1L, deadline - now))));
		} catch (AgentDomainException refused) {
			uncoverDead.add(way);
			return running();
		}
	}

	/** The best spot, seen or stood on, with a clear line to the cell: many open lines, near, and on the frame's open side. */
	private BlockPos lineSpot(ServerPlayer player, BlockPos cell) {
		ServerLevel level = (ServerLevel) player.level();
		BlockPos around = portal.at(1, 1);
		BlockPos best = null;
		double bestCost = Double.MAX_VALUE;
		for (BlockPos at : BlockPos.betweenClosed(around.offset(-6, -3, -6), around.offset(6, 3, 6))) {
			if (lookedFrom.contains(at) || blocked(at) || blocked(at.above()) || !standable(player, level, at) && !stoodOn(player, at)) continue;
			Vec3 eye = Vec3.atBottomCenterOf(at).add(0.0D, player.getEyeHeight(), 0.0D);
			if (eye.distanceTo(Vec3.atCenterOf(cell)) > ClearLine.SEE_FROM) continue;
			double cost = Vec3.atBottomCenterOf(at).distanceTo(player.position()) + (sideOfFrame(at) > 0 ? 4.0D : 0.0D) + (triedSpots.contains(at) ? 3.0D : 0.0D);
			if (cost >= bestCost) continue;
			double open = ClearLine.open(level, c -> lineKnown(player, c), eye, cell);
			if (open <= 0.0D) continue;
			cost += 6.0D * (1.0D - open);
			if (cost < bestCost) { bestCost = cost; best = at.immutable(); }
		}
		return best;
	}

	/** Known, or a wall or frame block of this build that sight has forgotten: it still stands there. */
	private BlockState lineKnown(ServerPlayer player, BlockPos at) {
		BlockState state = known(player, at);
		return state == null && (mould.contains(at) || madeSolid.contains(at)) ? Blocks.OBSIDIAN.defaultBlockState() : state;
	}

	/** Never a block of the frame, its opening or its mould, nor one that holds back water, lava or gravel. */
	private boolean opensLine(ServerPlayer player, BlockPos at) {
		BlockState state = known(player, at);
		Set<BlockPos> lava = new HashSet<>(poolMemory);
		lava.addAll(PoolMemory.near(player, at, 1, 1, 1));
		return state != null && !blocked(at) && !madeSolid.contains(at) && !uncoverDead.contains(at)
				&& PoolRevisit.refusal(at, player.blockPosition(), c -> known(player, c), lava, c -> false) == null
				&& clearTicks(player, player.level(), at, state) <= MAX_CLEAR_TICKS
				&& TargetSightline.block(player.level(), CollisionContext.of(player), player.getEyePosition(), at, player.blockInteractionRange(), null) != null;
	}

	/** The nearest cell this build stood on, by steps it took, within reach of {@code cell} and off the mould's side; null when none. */
	private BlockPos stoodSpotFor(ServerPlayer player, BlockPos cell) {
		BlockPos from = player.blockPosition();
		if (!stepsWalked.containsKey(from)) return null;
		Set<BlockPos> reached = new HashSet<>(List.of(from));
		java.util.ArrayDeque<BlockPos> queue = new java.util.ArrayDeque<>(List.of(from));
		BlockPos best = null;
		double bestCost = Double.MAX_VALUE;
		Vec3 target = Vec3.atCenterOf(cell);
		while (!queue.isEmpty()) {
			BlockPos at = queue.poll();
			int side = sideOfFrame(at);
			// A step it took (wayWalked routes only between those), still dry and on ground that holds.
			if (!at.equals(from) && side <= 0 && stepsWalked.containsKey(at) && !triedSpots.contains(at) && !TravelBuilder.lava(known(player, at))
					&& !TravelBuilder.lava(known(player, at.above())) && !hollow(player, at.below())) {
				double reach = Vec3.atBottomCenterOf(at).add(0.0D, player.getEyeHeight(), 0.0D).distanceTo(target);
				if (reach < player.blockInteractionRange() - 0.5D) {
					// In the frame's own plane beside it, the side columns hide the cells: the front first, as standFor does.
					double cost = reach + 0.25D * Math.sqrt(at.distSqr(from)) + (side == 0 ? 2.0D : 0.0D);
					if (cost < bestCost) { bestCost = cost; best = at; }
				}
			}
			for (BlockPos next : stepsWalked.getOrDefault(at, Set.of())) {
				if (reached.contains(next) || blocked(next) || blocked(next.above()) || solidNow(player, next) || solidNow(player, next.above())
						|| TravelBuilder.lava(known(player, next))) continue;
				reached.add(next);
				queue.add(next);
			}
		}
		return best;
	}

	private boolean stoodOn(ServerPlayer player, BlockPos at) {
		return stepsWalked.containsKey(at) && !solidNow(player, at) && !solidNow(player, at.above()) && !TravelBuilder.lava(known(player, at))
				&& !TravelBuilder.lava(known(player, at.above())) && !hollow(player, at.below());
	}

	private boolean solidNow(ServerPlayer player, BlockPos at) {
		BlockState state = known(player, at);
		return state != null && !state.getCollisionShape(player.level(), at).isEmpty();
	}

	/** Known open with nothing to stand on (a cell a carve dug out under a spot stood on before). */
	private boolean hollow(ServerPlayer player, BlockPos at) {
		BlockState state = known(player, at);
		return state != null && state.getCollisionShape(player.level(), at).isEmpty();
	}

	/** Blocks from the frame plane toward the mould (positive: behind it, where the mould hides the frame), 0 in the plane. */
	private int sideOfFrame(BlockPos at) {
		if (portal == null || back == null) return -1;
		BlockPos d = at.subtract(portal.origin());
		return d.getX() * back.getStepX() + d.getZ() * back.getStepZ();
	}

	/** One eased view step toward {@code point} (jumping when asked); true once the view is on it. */
	private boolean turn(ServerPlayer player, Vec3 point, boolean jump) {
		boolean on = ServerLookController.turnToward(player, point);
		// The jump key rides on the view the turn just set, so the input never pulls the view back.
		if (jump || lease != null) applyRaw(player, new AgentInputState(0, 0, jump, false, false, false, false, player.getYRot(), player.getXRot(),
				player.getInventory().getSelectedSlot(), InteractionHand.MAIN_HAND));
		return on;
	}


	private int selectedSlot = -1;

	private int select(ServerPlayer player, int slot, long now) {
		if (slot < 0) return -1;
		if (slot >= 9) {
			int hotbar = dev.agaminggod.mineagen.server.runtime.HotbarSwapTarget.slot(player.getInventory());
			if (dev.agaminggod.mineagen.server.runtime.AdvancedInteractionService.swapIntoHotbar(player, slot, hotbar) != null) return -1;
			slot = hotbar;
		}
		selectedSlot = slot;
		apply(player, new AgentInputStates.MotorTarget(player.getYRot(), player.getXRot(), false, false, false), true, now);
		return slot;
	}

	private void apply(ServerPlayer player, AgentInputStates.MotorTarget target, boolean sneak, long now) {
		if (motor == null) motor = AgentInputStates.MotorState.initial(player.getYRot(), player.getXRot());
		AgentInputStates.MotorStep step = AgentInputStates.stepMotor(motor, target, now);
		motor = step.state();
		int slot = selectedSlot >= 0 ? selectedSlot : player.getInventory().getSelectedSlot();
		applyRaw(player, new AgentInputState(step.forward(), step.strafe(), step.jump(), sneak, false, false, false,
				step.state().yaw(), step.state().pitch(), slot, InteractionHand.MAIN_HAND));
	}

	private void applyRaw(ServerPlayer player, AgentInputState state) {
		if (lease == null) {
			input = AgentInputRuntime.controller(player);
			lease = input.acquire(AgentInputRuntime.requireAgentId(player), InputOwner.NAVIGATION, 100);
		}
		input.apply(lease, state);
	}

	private void releaseInput() {
		motor = null;
		selectedSlot = -1;
		if (lease == null) return;
		try {
			input.release(lease);
		} catch (LeasedServerInputController.StaleInputLeaseException ignored) {
			// A lifecycle clear may already have invalidated every lease.
		}
		lease = null;
		input = null;
	}


	private TickResult danger(ServerPlayer player) {
		float health = player.getHealth();
		if (health < lastHealth - 0.01F) {
			String source = player.getLastDamageSource() == null ? "unknown" : player.getLastDamageSource().getMsgId();
			return fail(player, "DAMAGE_TAKEN", String.format(Locale.ROOT, "Took %.1f damage (%s); health %.1f", lastHealth - health, source, health));
		}
		lastHealth = health;
		if (player.isInLava()) return fail(player, "IN_LAVA", "The body is in lava");
		if (player.isOnFire()) return fail(player, "ON_FIRE", "The body is burning");
		if (player.tickCount % 5 == 0) {
			List<Mob> threats = player.level().getEntitiesOfClass(Mob.class, player.getBoundingBox().inflate(HOSTILE_RANGE),
					mob -> player.distanceTo(mob) <= HOSTILE_RANGE && ThreatPerception.isSensedThreat(player, mob));
			if (!threats.isEmpty()) {
				Mob nearest = threats.stream().min(Comparator.comparingDouble(player::distanceTo)).orElseThrow();
				return fail(player, "HOSTILE_NEAR", String.format(Locale.ROOT, "%s %s %.1f blocks away", BuiltInRegistries.ENTITY_TYPE.getKey(nearest.getType()),
						nearest.getUUID(), player.distanceTo(nearest)));
			}
		}
		return null;
	}

	/**
	 * Why a named material may not build a pillar or bridge, or null, by travel_to's rule ({@link TravelBuilder#buildingBlock}):
	 * sand under a bridge falls away, planks over lava catch fire.
	 */
	public static String materialRefusal(String itemId) {
		Item item = BuiltInRegistries.ITEM.getValue(net.minecraft.resources.Identifier.parse(itemId));
		if (item == Items.AIR || !(item instanceof BlockItem blockItem)) return itemId + " is not a block";
		net.minecraft.world.level.block.Block block = blockItem.getBlock();
		if (block instanceof net.minecraft.world.level.block.FallingBlock) return itemId + " falls when nothing holds it up";
		if (block.defaultBlockState().ignitedByLava()) return itemId + " catches fire beside lava or fire";
		if (!TravelBuilder.buildingBlock(block)) return itemId + " is not a plain full block to spend (valuable, harmful, holding contents or not solid)";
		return null;
	}

	private TickResult badMaterial(ServerPlayer player) {
		return fail(player, "INVALID_BUILD_MATERIAL", "materials " + material + " cannot build a " + structure.wire() + ": " + materialRefusal(material)
				+ "; name a plain full block such as cobblestone or dirt, or leave materials out to use the plain block carried most. Nothing was placed");
	}

	private TickResult short_(ServerPlayer player, String what) {
		return fail(player, "BUILD_SHORT", "Short of material: " + what);
	}

	private TickResult fail(ServerPlayer player, String code, String why) {
		if (casting && List.of("BUILD_NO_SITE", "BUILD_BLOCKED", "NO_STAND_SPOT").contains(code) && clearTicks(player, (ServerLevel) player.level(), BlockPos.ZERO, Blocks.STONE.defaultBlockState()) > MAX_CLEAR_TICKS) {
			why = "No pickaxe left that mines stone in time (the build's digging and clearing stall); make one, then build again. The build had stopped with "
					+ code + ": " + why;
			code = "NO_TOOL";
		}
		boolean casts = castsInstead(player, code);
		// Lava this build poured itself and left running: no cast knows of it, so none is begun.
		if (casts && leftLava.ends(cooled(player, pouredLava) ? null : pouredLava, false, at -> known(player, at))) {
			casts = false;
			why += "; lava poured at " + xyz(leftLava.at) + " may still run";
		}
		if (casts) {
			castInsteadCode = code;
			castInsteadWhy = why;
			castSpots = castSpots(player);
			TickResult next = nextCast(player, null);
			if (next != null) return next;
		}
		LOGGER.info("[build] {} {} in {}: {}", player.getGameProfile().name(), code, phase, why);
		return end(player, TickResult.failed(code, facts(player) + "; " + why, progress()));
	}

	/** No site, or nowhere to work from, beside a pool that feeds the frame: cast_obsidian casts from places this order's site rules refuse. */
	private boolean castsInstead(ServerPlayer player, String code) {
		// The last cell counts once it is obsidian, also while its water still stands.
		BlockPos last = castIndex < castOrder.size() ? castOrder.get(castIndex)[0] : null;
		BlockState at = last == null ? null : known(player, last);
		int cast = castIndex + (at != null && at.is(Blocks.OBSIDIAN) || cooled(player, last) ? 1 : 0);
		return castSpots == null && casting && poolAt != null && phase != Phase.LIGHT && unfinishedRefusal(code, cast, castOrder.size()) && Switches.get("build.castInstead");
	}

	/** Lava of its own that water landed beside, unless the body sees now that it still is lava. */
	private boolean cooled(ServerPlayer player, BlockPos at) {
		return at != null && castAtOnce(at, cooledLava, SeenTerrain.of(player).seesNow(at.getX(), at.getY(), at.getZ()), known(player, at));
	}

	static boolean castAtOnce(BlockPos at, BlockPos watered, boolean seenNow, BlockState known) {
		return at.equals(watered) && !(seenNow && known != null && TravelBuilder.lava(known));
	}

	/** All of its cells are cast: only the opening and the light are left. */
	static boolean frameStands(int cast, int cells) {
		return cells > 0 && cast >= cells;
	}

	/** A refusal that says this site cannot be worked. With all of its {@code cells} cast the frame stands: only its light is left, never another frame. */
	static boolean unfinishedRefusal(String code, int cast, int cells) {
		return !frameStands(cast, cells) && List.of("BUILD_NO_SITE", "BUILD_BLOCKED", "NO_STAND_SPOT", "TARGET_NOT_VISIBLE").contains(code);
	}

	/** Where to ask for the frame: by the body, then on the pool's near side, then to either side of it; at most one per 4 blocks. */
	private List<BlockPos> castSpots(ServerPlayer player) {
		BlockPos body = player.blockPosition();
		double dx = body.getX() - poolAt.getX(), dz = body.getZ() - poolAt.getZ(), length = Math.max(1.0D, Math.sqrt(dx * dx + dz * dz));
		dx = dx == 0.0D && dz == 0.0D ? 1.0D : dx / length;
		dz /= length;
		List<BlockPos> out = new ArrayList<>();
		for (BlockPos at : new BlockPos[] { body, spotFrom(dx, dz), spotFrom(-dz, dx), spotFrom(dz, -dx) })
			if (out.stream().noneMatch(other -> other.closerThan(at, 4.0D))) out.add(at);
		return out;
	}

	private BlockPos spotFrom(double x, double z) {
		return poolAt.offset((int) Math.round(x * 5.0D), 1, (int) Math.round(z * 5.0D));
	}

	/** The next cast, at {@code begun}'s own frame or the next spot; null when none is left or too little time is. */
	private TickResult nextCast(ServerPlayer player, ServerCastObsidianController begun) {
		if (begun == null && castSpots.isEmpty() || deadline - tickedAt < 15_000L) return null;
		BlockPos at = begun != null ? begun.frameSite() : castSpots.remove(0);
		castInstead = environment.castFrame(at, begun != null ? begun.frameAxis() : null, begun != null, deadline - tickedAt);
		if (castInstead == null) return null;
		LOGGER.info("[build] {} {}: casts near {} as cast_obsidian does{}", player.getGameProfile().name(), castInsteadCode, xyz(at), begun != null ? " (same frame)" : "");
		castFrameAt = begun != null ? castFrameAt : 0;
		CASTS_INSTEAD.add(player.getUUID());
		return startChild(player, Child.CAST_INSTEAD, castInstead);
	}

	/** Cells the frame held when it was last taken up: it is taken up again only while that grows. */
	private int castFrameAt;
	private boolean castWhole;
	private final LeftLava leftLava = new LeftLava();

	/** Lava a cast poured and left uncooled: the cast that takes the frame up again does not know of it. */
	static final class LeftLava {
		private BlockPos at;

		/** After a cast that left {@code poured} (or null): true when no other frame may be begun, as lava still runs or was not seen cooled. */
		boolean ends(BlockPos poured, boolean grew, java.util.function.Function<BlockPos, BlockState> known) {
			if (poured != null) at = poured.immutable();
			if (at == null) return false;
			BlockState state = known.apply(at);
			if (state != null && !TravelBuilder.lava(state)) at = null;
			return at != null && !grew;
		}
	}

	private TickResult castInsteadEnded(ServerPlayer player, TickResult result) {
		ServerCastObsidianController cast = castInstead;
		castInstead = null;
		if (result.state() == State.SUCCEEDED) {
			portal = new Portal(cast.frameSite(), cast.frameAxis());
			siteNote = "no site of its own (" + castInsteadWhy.split("[:;(]", 2)[0].strip() + "), so cast the frame at " + xyz(portal.origin()) + " axis " + axisName() + " as cast_obsidian does";
			clears.clear();
			mould.clear();
			triedSpots.clear();
			walks = lightWait = standRetries = 0;
			frameWhole = true;
			carving = clearThenCast = false;
			phase = Phase.LIGHT;
			return running();
		}
		castInsteadNote += "; cast_obsidian's way: " + result.reasonCode() + ", " + cast.standing(player);
		boolean goesOn = List.of("NO_STAND_SPOT", "FRAME_CELL_UNSEEN", "FRAME_CELL_BLOCKED", "FRAME_SITE_INVALID", "NO_LAVA_IN_REACH", "DIG_STUCK", "TARGET_OBSTRUCTED").contains(result.reasonCode());
		boolean grew = cast.frameCellsDone() > castFrameAt;
		castFrameAt = cast.frameCellsDone();
		// All ten cells stand: whatever keeps this frame from being lit, no other one is begun.
		if (castFrameAt >= 10) castWhole = true;
		if (castWhole && !grew) goesOn = false;
		// Lava it poured still runs: no cast elsewhere knows of it, so the order ends here and says where it is.
		if (leftLava.ends(cast.leavesLava(player) ? cast.pendingLava() : null, grew, at -> cast.cell(player, at))) {
			goesOn = false;
			if (!cast.leavesLava(player)) castInsteadNote += "; lava poured at " + xyz(leftLava.at) + " may still run";
		}
		TickResult next = !goesOn ? null : nextCast(player, grew ? cast : null);
		if (next != null) return next;
		return goesOn ? fail(player, castInsteadCode, castInsteadWhy + castInsteadNote) : fail(player, result.reasonCode(), result.message() + castInsteadNote);
	}

	private TickResult end(ServerPlayer player, TickResult result) {
		OPEN_CELLS.remove(player.getUUID());
		if (casting && !PoolMemory.enabled() && !poolMemory.isEmpty()) LAST_POOL.put(player.getUUID(), new PoolNote(player.level().dimension(), player.level().getGameTime(), Set.copyOf(poolMemory)));
		cancel(player);
		return result;
	}

	/** The lava sources a body's last cast build saw, for the next build call (one per body; 10 min). */
	private record PoolNote(ResourceKey<Level> dimension, long tick, Set<BlockPos> sources) { }
	private static final java.util.Map<java.util.UUID, PoolNote> LAST_POOL = WorldMemory.perWorld(new java.util.concurrent.ConcurrentHashMap<>());
	static final long POOL_NOTE_TICKS = 12_000L;

	/** Sources the last build saw within range of {@code around}, not since seen as anything but a lava source, nearest first. */
	private List<BlockPos> rememberedPool(ServerPlayer player, BlockPos around) {
		PoolNote note = LAST_POOL.get(player.getUUID());
		if (note == null || !note.dimension().equals(player.level().dimension()) || player.level().getGameTime() - note.tick() > POOL_NOTE_TICKS) return List.of();
		var seen = SeenTerrain.of(player);
		List<BlockPos> out = new ArrayList<>();
		for (BlockPos at : note.sources()) {
			if (Math.abs(at.getX() - around.getX()) > CAST_LAVA_RANGE || Math.abs(at.getZ() - around.getZ()) > CAST_LAVA_RANGE) continue;
			BlockState now = seen.known(at.getX(), at.getY(), at.getZ());
			if (now != null && !lavaSource(now)) continue;
			out.add(at);
			if (poolMemory.size() < 4096) poolMemory.add(at);
		}
		Vec3 eye = player.getEyePosition();
		out.sort(Comparator.comparingDouble(at -> Vec3.atCenterOf(at).distanceToSqr(eye)));
		return out;
	}

	private TickResult running() {
		return TickResult.running(progress());
	}

	private double progress() {
		if (structure == Structure.PILLAR) return Math.min(0.99D, placed / (double) Math.max(1, size));
		if (casting && order != null) return Math.min(0.99D, (index + 2.0D * castIndex) / (order.size() + 2.0D * castOrder.size() + 1.0D));
		if (order == null || order.isEmpty()) return 0.0D;
		return Math.min(0.99D, index / (double) order.size());
	}

	private String facts(ServerPlayer player) {
		StringBuilder text = new StringBuilder("build ").append(structure.wire());
		if (siteNote != null) text.append("; ").append(siteNote);
		// What was opened over the lava, carved and given up, so a hand-back says how far it got.
		for (String note : new String[] { uncoverNote, carveNote, rejectNote })
			if (note != null && (siteNote == null || !siteNote.contains(note))) text.append("; ").append(note);
		text.append("; placed ").append(placed).append(", cleared ").append(cleared);
		if (walks > 0) text.append(", walks ").append(walks);
		if (structure == Structure.NETHER_PORTAL) text.append("; carried obsidian ").append(carried(player, "minecraft:obsidian"));
		if (casting && castSpots == null) text.append(String.format(Locale.ROOT, "; cast %d of 10 frame cells: water poured %d, lava poured %d, water scooped %d, lava taken %d, obsidian placed %d",
				Math.min(castIndex, 10), waterPours, lavaPours, scoops, fills, obsidianPlaced)).append(pouredWater == null ? "" : "; water source left at " + xyz(pouredWater));
		if (childKind == Child.CAST_INSTEAD && castInstead != null) text.append("; casting as cast_obsidian does, ").append(castInstead.standing(player));
		return text.toString();
	}


	private boolean fluidBeside(ServerPlayer player, BlockPos cell) {
		for (Direction side : Direction.values()) {
			if (side == Direction.DOWN) continue;
			BlockState beside = known(player, cell.relative(side));
			if (beside != null && !beside.getFluidState().isEmpty()) return true;
		}
		return false;
	}

	private static boolean fallingBlock(BlockState state) {
		return state != null && state.getBlock() instanceof net.minecraft.world.level.block.FallingBlock;
	}

	private BlockState known(ServerPlayer player, BlockPos at) {
		SeenTerrain.Reader<BlockState> seen = SeenTerrain.of(player);
		// Lava the body poured is there though the frame hides its cell: sight remembers the air it saw before.
		if (ownLava.contains(at)) {
			if (!seen.seesNow(at.getX(), at.getY(), at.getZ())) return Blocks.LAVA.defaultBlockState();
			ownLava.remove(at);
		}
		BlockState state = seen.known(at.getX(), at.getY(), at.getZ());
		if (state != null) return state;
		// Pool lava this build saw stays lava out of sight, never unseen rock.
		if (poolMemory.contains(at)) return Blocks.LAVA.defaultBlockState();
		// So does water or lava a carve met behind the rock and plugged.
		if (metFluid.containsKey(at)) return metFluid.get(at);
		return carveOpened.contains(at) && mould.isEmpty() ? Blocks.AIR.defaultBlockState() : null;
	}

	private boolean full(ServerPlayer player, BlockPos at) {
		BlockState state = known(player, at);
		return state != null && state.isCollisionShapeFullBlock(player.level(), at) && state.getFluidState().isEmpty();
	}

	private static boolean solid(ServerPlayer player, BlockPos cell) {
		return !player.level().getBlockState(cell).getCollisionShape(player.level(), cell).isEmpty();
	}

	public static boolean carriesLighter(ServerPlayer player) {
		return lighter(player) != null;
	}

	private static String lighter(ServerPlayer player) {
		if (carried(player, "minecraft:flint_and_steel") > 0) return "minecraft:flint_and_steel";
		if (carried(player, "minecraft:fire_charge") > 0) return "minecraft:fire_charge";
		return null;
	}

	/** The most plentiful carried plain block (travel_to's bridge blocks); {@code scaffold} also takes a full falling block. */
	private static String plainBlock(ServerPlayer player, boolean scaffold) {
		String best = null;
		int bestCount = 0;
		for (int slot = 0; slot < 36; slot++) {
			ItemStack stack = player.getInventory().getItem(slot);
			if (!(scaffold ? scaffoldBlock(stack) : TravelBuilder.buildingBlock(stack))) continue;
			String id = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
			int count = carried(player, id);
			if (count > bestCount) { best = id; bestCount = count; }
		}
		return best;
	}

	/** A corner scaffold rests on the column below it: any plain full block, a falling one too. */
	static boolean scaffoldBlock(ItemStack stack) {
		if (TravelBuilder.buildingBlock(stack)) return true;
		return !stack.isEmpty() && stack.getItem() instanceof BlockItem item && item.getBlock() instanceof net.minecraft.world.level.block.FallingBlock
				&& item.getBlock().defaultBlockState().isCollisionShapeFullBlock(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
	}

	static int carried(ServerPlayer player, String itemId) {
		if (itemId == null) return 0;
		Item item = BuiltInRegistries.ITEM.getValue(net.minecraft.resources.Identifier.parse(itemId));
		if (item == Items.AIR) return 0;
		int count = 0;
		for (int slot = 0; slot < player.getInventory().getContainerSize(); slot++) {
			ItemStack stack = player.getInventory().getItem(slot);
			if (stack.is(item)) count += stack.getCount();
		}
		return count;
	}

	private static int slot(ServerPlayer player, String itemId) {
		if (itemId == null) return -1;
		Item item = BuiltInRegistries.ITEM.getValue(net.minecraft.resources.Identifier.parse(itemId));
		int selected = player.getInventory().getSelectedSlot();
		if (player.getInventory().getItem(selected).is(item)) return selected;
		for (int slot = 0; slot < 36; slot++) if (player.getInventory().getItem(slot).is(item)) return slot;
		return -1;
	}

	private String lastWalk() {
		return lastWalkFailure == null ? "" : "; last walk: " + lastWalkFailure;
	}

	private String axisName() {
		return portal == null ? "?" : portal.axis() == Direction.Axis.Z ? "z" : "x";
	}

	private static String describe(BlockState state) {
		return state == null ? "an unseen cell" : BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
	}

	private static String xyz(BlockPos at) {
		return at.getX() + "," + at.getY() + "," + at.getZ();
	}
}
