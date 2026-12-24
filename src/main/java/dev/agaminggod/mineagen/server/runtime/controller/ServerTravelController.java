package dev.agaminggod.mineagen.server.runtime.controller;

import carpet.script.utils.Tracer;
import dev.agaminggod.mineagen.client.navigation.GridPosition;
import dev.agaminggod.mineagen.client.navigation.LocalPathfinder;
import dev.agaminggod.mineagen.client.navigation.WalkabilityView;
import dev.agaminggod.mineagen.server.perception.CastLava;
import dev.agaminggod.mineagen.server.perception.ObservationVisibility;
import dev.agaminggod.mineagen.server.perception.ThreatPerception;
import dev.agaminggod.mineagen.server.runtime.ArmSwing;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputRuntime;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputState;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputStates;
import dev.agaminggod.mineagen.server.runtime.input.InputLease;
import dev.agaminggod.mineagen.server.runtime.input.InputOwner;
import dev.agaminggod.mineagen.server.runtime.input.LeasedServerInputController;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiPredicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.util.Mth;
import net.minecraft.resources.ResourceKey;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/**
 * travel_to: one model call for a whole trip toward a known place or heading. The body sprints from one seen standing
 * spot to the next ({@link TravelCheckpoints}) under every navigate_to safety rule, and where no seen leg gets closer it
 * builds its way on ({@link TravelBuilder}). It hands back on arrival or any stop; it never picks a goal.
 */
public final class ServerTravelController implements ServerController {
	private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger(ServerTravelController.class);
	static final boolean DEBUG = Boolean.getBoolean("mineagen.travel.debug");
	/** Longest checkpoint leg, verified as connected by the bounded walking search. */
	static final double LEG_REACH = 48.0D;
	static final double LEG_TOLERANCE = 1.0D;
	/** How close to an intermediate checkpoint the next leg is picked, without stopping (blocks). */
	static final double LEG_HANDOFF = 3.0D;
	/** A leg ending this much farther from the target than it started is backtracking (blocks). */
	static final double BACKTRACK = 3.0D;
	static final long LEG_TIMEOUT_MS = 20_000L;
	/**
	 * A trip to a seen portal ends by crossing it: after arrival it steps into the nearest standing cell and stands there
	 * until vanilla moves the body (80 ticks for a Nether portal), ending with DIMENSION_TRANSITION.
	 */
	static final double PORTAL_STEP_TOLERANCE = 0.3D;
	static final int PORTAL_WAIT_TICKS = 120;
	static final int PORTAL_NUDGE_TICKS = 30;
	/** Legs in a row that end no closer before the body builds its way on, and before it gives up. */
	static final int FAILED_LEGS_BEFORE_BUILD = 3;
	static final int MAX_FAILED_LEGS = 6;
	static final double PROGRESS_STEP = 2.0D;
	/** An arrived leg that gains less than this toward the target counts as a failed one. */
	static final double NO_GAIN = 0.5D;
	/** No new closest approach for this long ends the trip as having no way on. */
	static final long STALL_MS = 60_000L;
	/** Cells marched in one straight build run before seen legs are tried again. */
	static final int BUILD_RUN = 10;
	static final double DEFAULT_TOLERANCE = 3.0D;
	public static final long DEFAULT_TIMEOUT_MS = 600_000L;
	static final float DEFAULT_MIN_HEALTH = ThreatPerception.TRAVEL_LOW_HEALTH;
	static final int SPRINT_FOOD = ThreatPerception.TRAVEL_LOW_FOOD;
	static final double HOSTILE_RANGE = ThreatPerception.TRAVEL_MOB_RANGE;
	static final double HOSTILE_CLOSE = ThreatPerception.TRAVEL_MOB_CLOSE;
	/** A mob targeting the body stops the trip from this far (a ghast aims from up to 64). */
	static final double TARGETING_RANGE = 48.0D;
	static final double SIGHT_RANGE = 96.0D;
	private static final int SIGHT_YAWS = 13, SIGHT_PITCHES = 7;
	private static final float SIGHT_YAW_SPAN = 120.0F, SIGHT_PITCH_SPAN = 60.0F;

	private enum Phase { PLAN, LOOK, LEG, BUILD, WATCH, FIGHT, DIG, SWIM, CUT, WAY, HOP }

	/** A dig_to staircase toward a target below, run by the executor's own dig controller. */
	public interface Descent {
		ServerController dig(int y, int x, int z, long timeoutMs);
	}

	static final int MAX_DIGS = 3;
	/** Staircase-up stops that mean the rock ahead cannot be mined with what is carried; the trip builds on instead. */
	static final java.util.Set<String> UNMINEABLE_STOPS = java.util.Set.of("NO_TOOL", "UNBREAKABLE");
	private static final java.util.Set<String> ROUND_THE_DIG = java.util.Set.of("WATER_AHEAD", "CAVE_OPENING", "DIG_STUCK");
	private String stairsRefused;
	private Descent descent;
	/** dig.throughWater: the last crossing of water this trip met; it holds what the trip's crossings have learnt and used up. */
	private ServerDigController lastCrossing;
	/** The last dig that may have met water, a crossing or a staircase. */
	private ServerDigController waterMet;
	private ServerController dig;
	private int digs;
	/** Where a staircase up ended under open sky: no staircase up starts again within a block and a half of it. */
	private Vec3 surfacedAt;

	private boolean surfacedHere(ServerPlayer player) {
		return surfacedAt != null && Math.hypot(player.getX() - surfacedAt.x, player.getZ() - surfacedAt.z) < 1.5D && Math.abs(player.getY() - surfacedAt.y) < 1.0D;
	}

	/** One fight's limit on a fightThrough trip (the trip's own deadline still rules). */
	static final long FIGHT_TIMEOUT_MS = 30_000L;
	/** Fight results a trip may pass (the mob got away or out of reach); any other failure hands the trip back. */
	static final Set<String> FIGHT_PASSABLE = Set.of("TARGET_ESCAPED", "TARGET_UNREACHABLE", "APPROACH_BLOCKED", "NO_SEEN_ROUTE", "FIGHT_TIMED_OUT");
	/** Failed fights a trip passes before it hands back on the next one. */
	static final int MAX_FIGHT_FAILURES = 2;

	/** fightThrough:true: a hostile that closes in or hits on the route is fought, then the trip goes on. */
	private boolean fightThrough;
	private ServerFightController fight;
	private UUID fightTarget;
	private String fightLabel;
	private int fightFailures;
	private final java.util.List<String> fightLog = new java.util.ArrayList<>();
	private int reflexResumes;

	private final double targetX, targetZ, targetY;
	private boolean routeLeg;
	private java.util.Map<BlockPos, BlockState> ownTrail = java.util.Map.of();
	/** travel_to's own trip keeps the knockback margin on its forward legs; null on every other trip. */
	private KnockbackHolds knockbackHolds;
	private final double tolerance;
	private final long timeoutMs;
	private final boolean build;
	private final String stopWhenSeen;
	private final float minHealth;
	private final BiPredicate<ServerPlayer, BlockPos> mayModify;
	private final long startedAt;

	private Phase phase = Phase.PLAN;
	private ResourceKey<Level> dimension;
	private Vec3 start, lastPosition;
	private double startLeft, bestLeft = Double.POSITIVE_INFINITY, travelled;
	private long bestAt;
	private float lastHealth, startHealth;
	private int startFood;
	private final Set<UUID> knownHostiles = new HashSet<>();
	/** Each hostile's distance at its last sample, to tell one closing in from one falling behind. */
	private final java.util.Map<UUID, Double> hostileDistances = new java.util.HashMap<>();
	private final Set<UUID> passedHostiles = new HashSet<>();
	/** Terrain damage shrugged off on this trip (a berry bush, a cactus, a short drop). */
	private float shrugged;
	private final java.util.List<String> shrugNotes = new java.util.ArrayList<>();
	private final Set<GridPosition> refused = new HashSet<>();
	private ServerNavigationController leg;
	/** Null until arrival first checks; empty when the target is no portal. */
	private Set<GridPosition> portalCells;
	private GridPosition portalCell;
	private boolean portalLeg;
	/** The stall watchdog; {@code work} is blocks placed and ticks spent mining. */
	private final TravelStallWatch stallWatch = new TravelStallWatch();
	private long work;
	/** Where the first stall turned the trip to building (one turn per spot). */
	private Vec3 stallBuildAt;
	private int portalTicks;
	/** Ticks spent walking straight into the opening after the step in ended short of it. */
	private int portalNudge;
	private boolean portalStepped;
	private TravelCheckpoints.WalkingSearch checkpointSearch;
	private GridPosition legTarget;
	private double legStartLeft;
	private boolean legFinal;
	private int legTicks;
	private int failedLegs, legs, looks, bridged, pillared, tunnelled, ticks, dugDown;
	/** travel.cutBamboo: the stalks on the path still to break. */
	private final java.util.ArrayDeque<BlockPos> bambooPath = new java.util.ArrayDeque<>();
	private int cutTicks, bambooTried;
	private double legAllowedBacktrack = BACKTRACK;
	private String lastLegFailure, buildRefusal, buildRefusalCode;
	private float lookYaw, lookPitch;
	private boolean glanced;
	/** Ticks spent watching a mined shaft's headroom cell before pillaring into it, or -1. */
	private int shaftSettle = -1;
	private int lookTicks;
	private TravelBuilder.Plan move;
	private Direction buildDirection;
	private int buildRun, moveTicks, moveStage, pillarDone;
	private BlockHitResult bridgeAttachment;
	private float bridgeViewYaw, bridgeViewPitch;
	private boolean centred, stepSneak;
	private int stepSpan = 1;
	private int tunnelWatch, tunnelReach;
	private final TunnelPace pace = new TunnelPace();
	private BlockPos handPassageBase;
	// A basalt block takes 125 ticks by hand; slower conditions (mining in midair) are refused.
	private static final int HAND_PASSAGE_TICKS = 130;
	private final Set<GridPosition> tunnelDug = new HashSet<>();
	private GridPosition retreatFrom;
	/** The standing cells walked, oldest first, for backing out the way the body came. */
	private final java.util.ArrayDeque<GridPosition> trail = new java.util.ArrayDeque<>();
	static final int TRAIL_CELLS = 48;
	private String retreatCode, retreatWhy;
	private int retreats, watchTicks;
	static final int MAX_RETREATS = 4, RETREAT_WATCH_TICKS = 60, RETREAT_CELLS = 8;
	static final double RETREAT_TOLERANCE = 0.5D;
	/** Ticks spent looking into a freshly opened tunnel cell before judging it (a Nether lava spread step is 10). */
	static final int TUNNEL_WATCH_TICKS = 12;
	private TravelBuilder.Kind lastKind;
	static final double CENTRED = 0.12D;
	/** A level step starting within this of its line's centre walks without sneaking (blocks). */
	static final double STEP_LINE = 0.15D;
	private GridPosition moveFeet;
	private InputLease lease;
	private LeasedServerInputController input;
	/** The whole swim, afloat time included; time under water is bounded by the air left. */
	static final long SWIM_TIMEOUT_MS = 30_000L;
	static final int SHORE_RADIUS = 10;
	private long swimStartedAt;
	private GridPosition shore;
	private float swimTurned;
	/** Ticks spent ducking out from under a ceiling this swim, capped at PEEK_TICKS. */
	private int peekTicks;
	private static final int PEEK_TICKS = dev.agaminggod.mineagen.server.perception.WaterAirFacts.PEEK_TICKS;
	/** Banks reached but not climbed onto in 4 s, never chosen again this trip. */
	private final Set<GridPosition> refusedShores = new HashSet<>();
	private long nearShoreSince;
	static final int MAX_CROSSINGS = 2;
	/** On by default: a walk stalled by bamboo breaks the stalks in the way one swing at a time and walks on. */
	static boolean cutBambooEnabled() {
		return dev.agaminggod.mineagen.server.Switches.get("travel.cutBamboo");
	}
	/** Over the chosen bank (within 0.6 blocks of its middle), eyes in air, its floor at or under the feet: let go of jump. */
	static boolean settleOnBank(boolean eyesUnder, double offBank, int bankFeetY, double bodyY) {
		return !eyesUnder && offBank < 0.6D && bankFeetY <= bodyY + 0.01D;
	}

	/** A swimmer over a shallow bank stops treading water and stands on the bed. */
	static boolean shallowShoreEnabled() {
		return dev.agaminggod.mineagen.server.Switches.get("travel.shallowShore");
	}
	static final long WADE_MS = 3_000L;
	static final long CROSS_TIMEOUT_MS = 60_000L;
	/** A far bank counts only when it leaves at least this much less of the trip than the bank swum from. */
	static final double CROSS_GAIN = 2.0D;
	static final int CROSS_REACH = 48;
	private int crossings;
	private boolean wading;
	private float wadeYaw;
	private double crossFromLeft = Double.NaN;
	private AgentInputStates.MotorState motor;
	/** travel.hopDown: drops of four or five blocks this trip takes when nothing else gets closer. */
	private final HopDown hop = new HopDown();
	/** travel.wayOn: the way round being taken, and the ground this trip has seen. */
	private WayOn way;
	private java.util.Map<BlockPos, BlockState> tripGround;
	/** No way was found with this much left; asked again only on footing after a swim, or once the trip is {@link WayOn#GAIN} closer. */
	private double noWayLeft = Double.NaN;
	private boolean noWayAfloat;
	private TravelOvertime overtime;
	private boolean inOvertime;
	private boolean takesLonger;
	private double wayGone, wayBudget = Double.NaN;
	private static final int MAX_SURFACINGS = 3;
	private int surfacings;
	private long wayStartedAt;
	private String wayWhy;
	/** Off: a trip out of time and nearly there goes on to its end ({@link TravelOvertime}). */
	static boolean overtimeEnabled() {
		return Boolean.TRUE.equals(dev.agaminggod.mineagen.server.Switches.get("travel.overtime"));
	}

	/** Off: a trip with no seen spot closer looks for a way round, on foot or swimming, before it stops. */
	static boolean wayOnEnabled() {
		return Boolean.TRUE.equals(dev.agaminggod.mineagen.server.Switches.get("travel.wayOn"));
	}

	/** travel.boat, off: a trip with a boat in the bag, or seated in one, rows over wide water ({@link BoatTrip}). */
	private BoatTrip boat;
	private boolean noBoat;
	private int boatLaunches;
	private static final int MAX_BOAT_LAUNCHES = 3;
	private final List<String> boatNotes = new ArrayList<>();

	static boolean boatEnabled() {
		return Boolean.TRUE.equals(dev.agaminggod.mineagen.server.Switches.get("travel.boat"));
	}

	public ServerTravelController(double targetX, double targetY, double targetZ, double tolerance, long timeoutMs,
			boolean build, String stopWhenSeen, Float minHealth, BiPredicate<ServerPlayer, BlockPos> mayModify, long startedAt) {
		if (!Double.isFinite(targetX) || !Double.isFinite(targetZ) || Double.isInfinite(targetY)) throw new IllegalArgumentException("travel target must be finite");
		if (!(tolerance >= 1.0D) || timeoutMs <= 0L) throw new IllegalArgumentException("invalid travel tolerance or timeout");
		this.targetX = targetX;
		this.targetY = targetY;
		this.targetZ = targetZ;
		this.tolerance = tolerance;
		this.timeoutMs = timeoutMs;
		this.build = build;
		this.stopWhenSeen = stopWhenSeen;
		this.minHealth = minHealth == null ? DEFAULT_MIN_HEALTH : minHealth;
		this.mayModify = Objects.requireNonNull(mayModify, "mayModify must not be null");
		this.startedAt = startedAt;
	}

	/** A walk that is its own order may take travel.overtime's extra time; one inside a rest, an escape, a cast or a hunt keeps to the limit it was given. */
	public ServerTravelController mayTakeLonger() {
		takesLonger = overtimeEnabled();
		return this;
	}

	boolean takesLonger() { return takesLonger; }

 /** A trip the player asked for, which may take a boat; walks inside other orders stay on foot. */
	public ServerTravelController mayRow() { mayRow = boatEnabled(); return this; }
	private boolean mayRow;
	/** A remembered route leg needs its actual height, including a shaft's next standing level. */
 ServerTravelController routeLeg() { this.routeLeg=true; return this; }

	/** The staircase this trip last dug that did not get through; the next trip of the same order goes on from it. */
	private ServerController stoppedDig;
	private ServerController digBefore;
	/** The trip stopped on a way round: the same way is looked for first, before legs that lead back to the dead end. */
	private boolean stoppedOnWay;
	private boolean goesOnWay;
	private long extraLeftMs = -1L;

	/**
	 * What the trip learnt holds for the whole order: its staircase's plugs and wet sides, the ground seen, what its ways
	 * round have used up and the one it was on, and how long the order may go on past its limit.
	 */
	@Override
	public void goesOnFrom(ServerController before) {
		if (!(before instanceof ServerTravelController trip)) return;
		extraLeftMs = Math.max(0L, trip.startedAt + trip.timeoutMs + trip.extraMs() - startedAt - timeoutMs);
		digBefore = trip.stoppedDig != null ? trip.stoppedDig : trip.digBefore;
		if (boatEnabled() && trip.boat != null) {
			boat = trip.boat;
			noBoat = trip.noBoat;
			boatLaunches = trip.boatLaunches;
		}
		waterMet = trip.waterMet;
		if (!wayOnEnabled()) return;
		tripGround = trip.tripGround;
		wayGone = trip.wayGone + (trip.way == null ? 0.0D : trip.way.gone());
		wayBudget = trip.wayBudget;
		noWayLeft = trip.noWayLeft;
		surfacings = trip.surfacings;
		if (trip.phase != Phase.WAY && !trip.stoppedOnWay && !trip.goesOnWay) return;
		goesOnWay = true;
		bestLeft = trip.bestLeft;
	}

	/** The trip's staircase went under water and is on its way out. */
	private boolean gettingOut() {
		return dig instanceof ServerDigController stairs && stairs.gettingOut();
	}

	private long extraMs() {
		return extraLeftMs >= 0L ? extraLeftMs : TravelOvertime.extraMs(timeoutMs);
	}

	/** Backing away from lava, watching after that, or fighting: a caller must let this finish rather than cut the leg. */
	boolean inSafetyRecovery() { return retreatCode != null || phase == Phase.FIGHT || phase == Phase.WATCH; }

	/** One set of knockback holds for the whole trip, spent only by its forward legs. */
	public ServerTravelController keepsKnockbackMargin() {
		this.knockbackHolds = new KnockbackHolds();
		return this;
	}

	/** Lets the trip dig a staircase when the target is below or above and no seen way there gets closer. */
	public ServerTravelController descend(Descent descent) {
		this.descent = descent;
		return this;
	}

	/** Carries the trip's own continuation choices (throughCaves, discard, sealFluids), so an explicit opt-out holds. */
	public static com.google.gson.JsonObject staircase(com.google.gson.JsonObject trip, int y, int x, int z, long timeoutMs, int feetY) {
		com.google.gson.JsonObject stairs = new com.google.gson.JsonObject();
		stairs.addProperty("pattern", y > feetY ? "stairs_up" : "stairs_down");
		stairs.addProperty("y", y);
		stairs.addProperty("x", x);
		stairs.addProperty("z", z);
		stairs.addProperty("timeoutMs", timeoutMs);
		for (String option : java.util.List.of("throughCaves", "discard", "keep", "sealFluids")) if (trip.has(option)) stairs.add(option, trip.get(option).deepCopy());
		return stairs;
	}

	/**
	 * Past the arrival band, plus a block for the loose band (3 or more) and a route leg (0.6), where a step down is walked.
	 * A trip aimed at a cell (band 1-2) digs once past its own band, or it could neither arrive nor dig.
	 */
	static boolean digsDown(double feetY, double targetY, double heightTolerance) {
		return Double.isFinite(targetY) && feetY - targetY > heightTolerance + (heightTolerance >= 1.0D && heightTolerance < 3.0D ? 0.0D : 1.0D);
	}

	/** Per call: a trip aimed at a point digs down as soon as it is past its own arrival band, whatever the band. */
	static boolean digNearBelow() {
		return Boolean.TRUE.equals(dev.agaminggod.mineagen.server.Switches.get("travel.digNearBelow"));
	}

	/** A 3-block band left a gap: 3 to 4 above the target it had not arrived and did not dig either. A route leg keeps its extra block. */
	static boolean digsDown(double feetY, double targetY, double heightTolerance, boolean nearBelow) {
		return digsDown(feetY, targetY, heightTolerance)
				|| nearBelow && heightTolerance >= 3.0D && Double.isFinite(targetY) && feetY - targetY > heightTolerance;
	}

	/** Per call: the ore stop looks at the pickaxe the trip is about to use, not at what is in the hand. */
	static boolean toolBeforeOre() {
		return Boolean.TRUE.equals(dev.agaminggod.mineagen.server.Switches.get("travel.toolBeforeOre"));
	}

	static boolean digsUp(double feetY, double targetY, double heightTolerance) {
		return Double.isFinite(targetY) && targetY - feetY > heightTolerance;
	}

	public ServerTravelController fightThrough(boolean enabled) {
		this.fightThrough = enabled;
		return this;
	}

	/** fightThrough:false: every stop is kept, an angry enderman too. */
	private boolean fightThroughOff;

	public ServerTravelController fightThroughOff(boolean off) {
		this.fightThroughOff = off;
		return this;
	}

	/** Instincts arm with fightThrough unset: a lone beatable melee mob is fought, not a stop. */
	private boolean fightsBeatable;

	public ServerTravelController fightsBeatable(boolean enabled) {
		this.fightsBeatable = enabled;
		return this;
	}

	private boolean beatableNow(ServerPlayer player, Mob mob, List<Mob> seen) {
		int others = (int) seen.stream().filter(other -> other != mob && other.distanceTo(player) <= TravelStops.LONE_RANGE).count();
		double hit = dev.agaminggod.mineagen.server.perception.ThreatDamage.expectedHit(mob, player).damage();
		return TravelStops.beatable(BuiltInRegistries.ENTITY_TYPE.getKey(mob.getType()).toString(), others, armed(player),
				player.getHealth() + player.getAbsorptionAmount(), minHealth, hit);
	}

	/** An angry enderman that hits or closes on the body is fought, not a stop to stand through. */
	static final boolean ENDERMAN_FIGHT = dev.agaminggod.mineagen.server.Switches.get("travel.endermanFight");

	private boolean fightsEndermanNow(ServerPlayer player, Mob mob) {
		if (!ENDERMAN_FIGHT || fightThroughOff || mob.getTarget() != player || !mob.isAlive()) return false;
		double hit = dev.agaminggod.mineagen.server.perception.ThreatDamage.expectedHit(mob, player).damage();
		return TravelStops.fightsAngryEnderman(BuiltInRegistries.ENTITY_TYPE.getKey(mob.getType()).toString(), true, armed(player),
				player.getHealth() + player.getAbsorptionAmount(), minHealth, hit);
	}

	private static boolean armed(ServerPlayer player) {
		for (int slot = 0; slot < 9; slot++) {
			String id = BuiltInRegistries.ITEM.getKey(player.getInventory().getItem(slot).getItem()).getPath();
			if (id.endsWith("_sword") || id.endsWith("_axe")) return true;
		}
		return false;
	}
 private double heightTolerance() {return heightTolerance(routeLeg, tolerance);}

	/**
	 * How far off the target y a trip may end: a route leg 0.6; a trip aimed at a cell (tolerance 2 or less) its own, at
	 * least a block; a looser trip 3 or its tolerance. A 3-block band for cell trips "arrived" beside the wrong level.
	 */
	static double heightTolerance(boolean routeLeg, double tolerance) {
		if (routeLeg) return 0.6D;
		return tolerance <= 2.0D ? Math.max(1.0D, tolerance) : Math.max(3.0D, tolerance);
	}

 /** The target for a heading: {@code distance} blocks along {@code yaw} (Minecraft degrees) from the body. */
	public static double[] headingTarget(Vec3 from, double yaw, double distance) {
		double radians = Math.toRadians(yaw);
		return new double[] {from.x - Math.sin(radians) * distance, from.z + Math.cos(radians) * distance};
	}

	@Override
	public TickResult tick(ServerPlayer player, long nowEpochMs) {
		if (start == null) begin(player, nowEpochMs);
		ticks++;
		if (!player.isAlive()) return fail(player, "AGENT_DEAD", "Agent player died");
		if (!ServerNavigationController.remainsInDimension(dimension, player.level().dimension())) return fail(player, "ACTION_DIMENSION_CHANGED", "Agent player changed dimension during travel");
		if (player.isPassenger() && !(mayRow && BoatTrip.rows(player)) || player.isFallFlying()) return fail(player, "UNSUPPORTED_NAVIGATION_MODE", "Mounted travel and gliding require player control inputs");
		Vec3 position = player.position();
		travelled += Math.hypot(position.x - lastPosition.x, position.z - lastPosition.z);
		lastPosition = position;
		if (player.onGround() && retreatCode == null) {
			GridPosition at = feet(player);
			if (!at.equals(trail.peekLast())) {
				trail.addLast(at);
				if (trail.size() > TRAIL_CELLS) trail.removeFirst();
			}
		}
		// A fight, the retreat watch and the portal wait stand still on purpose, and a dig_to staircase has its own
		// DIG_STUCK stops; each has its own limit. A retreat (its leg or step has its own limit, then the watch) is never
		// read as stalled forward travel: building on toward the target would send the body back at the hazard.
		boolean standsOnPurpose = retreatCode != null || phase == Phase.FIGHT || phase == Phase.WATCH || phase == Phase.DIG || portalLeg;
		if (standsOnPurpose) stallWatch.reset();
		else if (leg != null && leg.heldForKnockback() || phase == Phase.WAY && way != null && (way.heldForKnockback() || way.thinking())) stallWatch.excuse(1);
		TravelStallWatch.Verdict still = standsOnPurpose ? null : stallWatch.observe(ticks, position.x, position.y, position.z, work);
		if (phase == Phase.FIGHT) return fightTick(player, nowEpochMs);
		double left = left(position);
		if (left < bestLeft - PROGRESS_STEP || bestLeft == Double.POSITIVE_INFINITY) { bestLeft = left; bestAt = nowEpochMs; }
		// At the boat the trip arrives when the boat says so: landed, and the boat back in the bag.
		if (portalLeg || !(boat != null && boat.started()) && arrived(player)) {
			TickResult entering = enterPortal(player, nowEpochMs);
			if (entering != null) return entering;
			if (!portalLeg) return finish(player, ServerController.State.SUCCEEDED, "ARRIVED", "Arrived within " + format(tolerance) + " blocks of the target");
		}
		TickResult stop = stopOrTimeout(player, nowEpochMs);
		if (stop != null) return stop;
		if (hop.fell() && phase == Phase.LEG) {
			// Down a hurting drop: the way on is planned afresh from here, so another such drop asks for health and mobs again.
			if (leg != null) leg.cancel(player);
			leg = null;
			releaseInput(player);
			legs++;
			failedLegs = 0;
			looks = 0;
			buildRefusal = null;
			phase = Phase.PLAN;
		}
		if (startsBoat(player)) return boatTick(player, nowEpochMs);
		// The staircase's way out of water has its own limit: its time is not time without getting closer.
		if (phase == Phase.DIG && (gettingOut() || dig instanceof ServerDigController water && water.crosses())) bestAt = Math.min(nowEpochMs, bestAt + 50L);
		if (goesOnWay && (player.onGround() || player.isInWater())) {
			goesOnWay = false;
			if (startsWay(player)) return wayTick(player, nowEpochMs);
		}
		if (nowEpochMs - bestAt >= STALL_MS && phase != Phase.WAY && phase != Phase.SWIM && startsWay(player)) return wayTick(player, nowEpochMs);
		// A way round leads away from the target first; it has its own limits.
		if (nowEpochMs - bestAt >= STALL_MS && phase != Phase.WAY) return fail(player, buildRefusal == null ? "NO_ROUTE" : buildRefusalCode, "No closer to the target for " + STALL_MS / 1000 + " s"
				+ (buildRefusal == null ? "" : "; building cannot continue: " + buildRefusal) + lastFailureText());
		if (still == TravelStallWatch.Verdict.STALLED && cutBambooEnabled() && bambooTried < MAX_BAMBOO_CUTS) {
			List<BlockPos> stalks = bambooInWay(player);
			if (!stalks.isEmpty()) {
				if (DEBUG) LOGGER.info("TRAVEL_CUT_BAMBOO at={} phase={} stalks={}", cell(feet(player)), phase, stalks.stream().map(ServerTravelController::cell).toList());
				if (leg != null) leg.cancel(player);
				leg = null;
				releaseInput(player);
				checkpointSearch = null;
				bambooPath.clear();
				bambooPath.addAll(stalks);
				cutTicks = 0;
				phase = Phase.CUT;
				stallWatch.reset();
				return TickResult.running(progress(player));
			}
		}
		if (still == TravelStallWatch.Verdict.STALLED) {
			if (TravelStallWatch.buildFirst(build, buildRefusal != null, failedLegs >= FAILED_LEGS_BEFORE_BUILD,
					phase == Phase.PLAN || phase == Phase.LEG || phase == Phase.LOOK, stallBuildAt == null ? Double.POSITIVE_INFINITY : stallBuildAt.distanceTo(position))) {
				// Legs and looks going nowhere before the failed legs that start building ran out: build on from here now.
				stallBuildAt = position;
				if (leg != null) leg.cancel(player);
				leg = null;
				releaseInput(player);
				failedLegs = FAILED_LEGS_BEFORE_BUILD;
				phase = Phase.PLAN;
				stallWatch.reset();
			} else if (phase != Phase.WAY && phase != Phase.SWIM && startsWay(player)) {
				stallWatch.reset();
				return wayTick(player, nowEpochMs);
			} else return fail(player, "STALLED_IN_PLACE", String.format(Locale.ROOT,
					"Feet moved %.1f blocks in %.0f s with no block placed or mined", stallWatch.moved(position.x, position.y, position.z),
					TravelStallWatch.WINDOW_TICKS / 20.0D) + (buildRefusal == null ? "" : "; building cannot continue: " + buildRefusal) + lastFailureText());
		}
		// The staircase has its own lava, water and cave rules; the walking lava guard would fight its keys.
		if (phase == Phase.DIG) return digTick(player, nowEpochMs);
		TickResult lava = lavaGuard(player, nowEpochMs);
		if (lava != null) return lava;
		return switch (phase) {
			case PLAN -> plan(player, nowEpochMs);
			case LOOK -> look(player, nowEpochMs);
			case HOP -> hopTick(player, nowEpochMs);
			case LEG -> leg(player, nowEpochMs);
			case BUILD -> buildTick(player, nowEpochMs);
			case WATCH -> watchTick(player, nowEpochMs);
			case FIGHT -> fightTick(player, nowEpochMs);
			case DIG -> digTick(player, nowEpochMs);
			case SWIM -> swimTick(player, nowEpochMs);
			case CUT -> cutTick(player, nowEpochMs);
			case WAY -> wayTick(player, nowEpochMs);
		};
	}

	private void begin(ServerPlayer player, long nowEpochMs) {
		start = player.position();
		lastPosition = start;
		dimension = player.level().dimension();
		startLeft = Math.max(1.0E-3D, left(start));
		bestAt = nowEpochMs;
		lastHealth = startHealth = player.getHealth();
		startFood = player.getFoodData().getFoodLevel();
		for (Mob mob : hostiles(player)) knownHostiles.add(mob.getUUID());
	}

	/** Horizontal distance, plus the height past the arrival band, so descending toward a target below counts as progress. */
	private double left(Vec3 position) {
		return TravelCheckpoints.left(position.x, position.y, position.z, targetX, targetY, targetZ, heightTolerance());
	}

	/** Within 2 blocks across and from 1 below the portal floor to 2 above it, the body walks the last step in itself. */
	static boolean nudgesIntoPortal(double horizontalSquared, double aboveFloor) {
		return horizontalSquared <= 4.0D && aboveFloor >= -1.0D && aboveFloor <= 2.0D;
	}

	/** Whether a body this far below a lit portal's floor, beside it, pillars one block before the step in. */
	static boolean stepsUpToPortal(double horizontalSquared, double aboveFloor) {
		return horizontalSquared <= 6.25D && aboveFloor < -1.0D && aboveFloor >= -2.6D;
	}

	/** At a seen portal: step into its nearest standing cell and stand there until the crossing; null when no portal. */
	private TickResult enterPortal(ServerPlayer player, long nowEpochMs) {
		if (portalCells == null) {
			portalCells = Double.isFinite(targetY) ? new MinecraftNavigationWorld(player.level(), player).targetedPortal(new Vec3(targetX, targetY, targetZ)) : Set.of();
			portalCell = portalCells.stream().min(java.util.Comparator.comparingDouble(cell -> Math.hypot(cell.x() + 0.5D - targetX, cell.z() + 0.5D - targetZ)
					+ Math.abs(cell.y() - targetY))).orElse(null);
		}
		if (portalCell == null) return null;
		if (insidePortal(player)) {
			if (leg != null) { leg.cancel(player); leg = null; }
			dropWay(player);
			releaseInput(player);
			// Standing in the portal is still the trip: a hit, low health or a closing hostile hands it back as on any tick.
			TickResult stop = stopOrTimeout(player, nowEpochMs);
			if (stop != null) return stop;
			if (++portalTicks > PORTAL_WAIT_TICKS) return fail(player, "PORTAL_NOT_CROSSED", "Stood in the portal at " + cell(portalCell) + " for " + PORTAL_WAIT_TICKS / 20 + " s and it did not take the body");
			return TickResult.running(progress(player));
		}
		if (portalLeg && !(phase == Phase.LEG && leg != null)) {
			if (phase == Phase.BUILD && move != null) return null;
			double dx = portalCell.x() + 0.5D - player.getX(), dz = portalCell.z() + 0.5D - player.getZ();
			double above = player.getY() - portalCell.y();
			if (portalNudge++ < PORTAL_NUDGE_TICKS && nudgesIntoPortal(dx * dx + dz * dz, above)) {
				TickResult stop = stopOrTimeout(player, nowEpochMs);
				if (stop != null) return stop;
				// A hop where the frame's bottom row stands a block over the feet.
				apply(player, new AgentInputStates.MotorTarget(Mth.wrapDegrees((float) Math.toDegrees(Math.atan2(-dx, dz))), 0.0F, true, player.horizontalCollision, false), false, false, false, nowEpochMs);
				return TickResult.running(progress(player));
			}
			// A frame on a ledge 2 over the ground in front: one carried block under the feet, then the step in. Never on a
			// build:false walk, which promises to place and mine nothing.
			if (build && !portalStepped && stepsUpToPortal(dx * dx + dz * dz, above) && player.onGround() && TravelBuilder.blockSlot(player) >= 0) {
				portalStepped = true;
				portalNudge = 0;
				releaseInput(player);
				move = new TravelBuilder.Plan(TravelBuilder.Kind.PILLAR, Direction.NORTH, 1, null, null);
				buildDirection = Direction.NORTH;
				buildRun = BUILD_RUN;
				moveFeet = feet(player);
				moveTicks = 0;
				moveStage = 0;
				pillarDone = 0;
				centred = false;
				phase = Phase.BUILD;
				return null;
			}
		}
		if (portalLeg) return phase == Phase.LEG && leg != null ? null : fail(player, "PORTAL_NOT_REACHED", "Could not step into the portal at " + cell(portalCell) + lastFailureText());
		portalLeg = true;
		dropWay(player);
		releaseInput(player);
		legTarget = portalCell;
		legTicks = 0;
		legStartLeft = left(player.position());
		legFinal = true;
		leg = new ServerNavigationController(new Vec3(portalCell.x() + 0.5D, portalCell.y(), portalCell.z() + 0.5D), PORTAL_STEP_TOLERANCE, false, nowEpochMs, LEG_TIMEOUT_MS, true);
		phase = Phase.LEG;
		return TickResult.running(progress(player));
	}

	private static boolean insidePortal(ServerPlayer player) {
		var box = player.getBoundingBox().deflate(1.0E-5D);
		for (BlockPos at : BlockPos.betweenClosed(BlockPos.containing(box.minX, box.minY, box.minZ), BlockPos.containing(box.maxX, box.maxY, box.maxZ))) {
			BlockState state = player.level().getBlockState(at);
			if (state.is(Blocks.NETHER_PORTAL) || state.is(Blocks.END_PORTAL)) return true;
		}
		return false;
	}

	private boolean arrived(ServerPlayer player) {
		if (left(player.position()) > tolerance) return false;
		if (Double.isFinite(targetY) && Math.abs(player.getY() - targetY) > heightTolerance()) return false;
		return player.onGround() || player.isInWater();
	}

	private boolean timeIsUp(ServerPlayer player, long nowEpochMs) {
		boolean over = nowEpochMs - startedAt >= timeoutMs;
		if (!takesLonger) return over;
		if (overtime == null) overtime = new TravelOvertime(startedAt, timeoutMs, extraMs());
		double left = left(player.position());
		overtime.observe(nowEpochMs, left);
		if (!over || !overtime.goesOn(nowEpochMs, left, Math.max(0.0D, left - tolerance))) return over;
		if (DEBUG && !inOvertime) LOGGER.info("TRAVEL_OVERTIME at={} left={}", cell(feet(player)), format(left));
		inOvertime = true;
		return false;
	}

	private TickResult stopOrTimeout(ServerPlayer player, long nowEpochMs) {
		TickResult stop = stopCheck(player, nowEpochMs);
		if (stop != null) return stop;
		if (timeIsUp(player, nowEpochMs)) return finish(player, ServerController.State.TIMED_OUT, "TRAVEL_TIMEOUT", withLavaStep("The trip's timeoutMs ran out before arrival", lavaStepDetail));
		return null;
	}

	/** A trip told to fight its way through rows on from a hit out of arm's length: out of the boat it would swim at a shooter on the bank. */
	private boolean rowsOnFrom(ServerPlayer player, float health) {
		return boat != null && fightThrough && health > minHealth && BoatTrip.rows(player) && player.getLastDamageSource() != null
				&& player.getLastDamageSource().getEntity() instanceof Mob attacker && attacker.distanceTo(player) > HOSTILE_CLOSE;
	}

	private TickResult stopCheck(ServerPlayer player, long nowEpochMs) {
		float health = player.getHealth();
		// Short of breath, the staircase is already on its way out: stopping the trip would leave the body under water.
		if (phase == Phase.DIG && dig instanceof ServerDigController wet && wet.staysAfloat(player) && (health >= lastHealth - 1.0E-3F
				|| player.getLastDamageSource() != null && "drown".equals(player.getLastDamageSource().getMsgId()))) {
			lastHealth = health;
			return null;
		}
		// reflex.airFirst: the defence left the swim running, so the hit is taken as a firing of it would take it. Low health still stops the walk.
		if (health < lastHealth - 1.0E-3F && health > minHealth && player.getLastDamageSource() != null && player.getLastDamageSource().getEntity() instanceof Mob
				&& dev.agaminggod.mineagen.server.runtime.reflex.AirFirst.swimsOn(player)) lastHealth = health;
		if (health < lastHealth - 1.0E-3F && player.getLastDamageSource() != null
				&& hop.takes(player.getLastDamageSource().getMsgId(), player.getLastDamageSource().getEntity() != null, lastHealth - health)) lastHealth = health;
		if (health < lastHealth - 1.0E-3F && !rowsOnFrom(player, health)) {
			var source = player.getLastDamageSource();
			String cause = source == null ? "unknown" : source.getMsgId()
					+ (source.getEntity() == null ? "" : " from " + BuiltInRegistries.ENTITY_TYPE.getKey(source.getEntity().getType()));
			if (fightThrough && health > minHealth && source != null && source.getEntity() instanceof Mob attacker && attacker.isAlive()
					&& attacker.distanceTo(player) <= HOSTILE_RANGE) {
				return engage(player, attacker, String.format(Locale.ROOT, "hit you for %.1f (%s)", lastHealth - health, cause), nowEpochMs);
			}
			if (source != null && source.getEntity() instanceof Mob attacker && attacker.distanceTo(player) <= HOSTILE_RANGE && fightsEndermanNow(player, attacker))
				return engage(player, attacker, String.format(Locale.ROOT, "an angry enderman hit you for %.1f; it teleports, so it is fought, not outrun", lastHealth - health), nowEpochMs);
			float lost = lastHealth - health;
			if (!TravelStops.shrugsOff(source == null ? null : source.getMsgId(), source != null && source.getEntity() != null, lost, shrugged, health, minHealth))
				return fail(player, "TRAVEL_DAMAGED", String.format(Locale.ROOT, "Took %.1f damage (%s); health %.1f", lost, cause, health));
			shrugged += lost;
			shrugNotes.add(String.format(Locale.ROOT, "%.1f (%s)", lost, cause));
		}
		lastHealth = health;
		if (health <= minHealth && startHealth > minHealth) return fail(player, "LOW_HEALTH", "Health fell to " + format(health) + " (minHealth " + format(minHealth) + ")");
		int food = player.getFoodData().getFoodLevel();
		if (food <= SPRINT_FOOD && startFood > SPRINT_FOOD) return fail(player, "LOW_FOOD", "Food fell to " + food + "; sprinting needs more than " + SPRINT_FOOD);
		// While the trip digs its own staircase, the staircase's mob rule decides: a climb goes on past a mob out of reach.
		if (ticks % 5 == 0 && phase != Phase.DIG) {
			List<Mob> seen = hostiles(player);
			for (Mob mob : seen) {
				double distance = mob.distanceTo(player);
				boolean targeting = mob.getTarget() == player;
				boolean known = knownHostiles.contains(mob.getUUID());
				Double previous = hostileDistances.put(mob.getUUID(), distance);
				// A boat outruns whatever has to come close; what shoots still stops the trip.
				if (boat != null && boat.rowing() && BoatTrip.rows(player) && TravelStops.outrunByBoat(mob)) { passedHostiles.add(mob.getUUID()); continue; }
				// One already in view when the trip began stops it only up close (or by a hit).
				if (known && distance > HOSTILE_CLOSE) continue;
				// One that cannot get to the body (a zombie under the ledge) is passed.
				if (!fightThrough && TravelStops.cannotReach(player, mob)) { passedHostiles.add(mob.getUUID()); continue; }
				// A new one stops it only when coming for the body: close, targeting and closing in, or a targeting ranged mob.
				if (!fightThrough && !TravelStops.stopsFor(false, distance, previous, targeting,
						BuiltInRegistries.ENTITY_TYPE.getKey(mob.getType()).toString())) {
					passedHostiles.add(mob.getUUID());
					continue;
				}
				// With body.passMob, one that would stop it but has no way here. Asked last: it costs a path search.
				if (!fightThrough && TravelStops.passes(player, mob, true, false)) { passedHostiles.add(mob.getUUID()); continue; }
				if (fightThrough || fightsBeatable && beatableNow(player, mob, seen) || fightsEndermanNow(player, mob)) {
					// Fought on land: in the seat the keys of a fight are the paddles.
					if (boat != null && BoatTrip.rows(player)) continue;
					// Fought once it closes in or hits. One only beatable is judged again each sample, so a pack still stops the trip.
					if (distance > HOSTILE_CLOSE) { if (fightThrough) knownHostiles.add(mob.getUUID()); continue; }
					return engage(player, mob, String.format(Locale.ROOT, "%.1f blocks away%s", distance, targeting ? ", targeting you" : ""), nowEpochMs);
				}
				return fail(player, "HOSTILE_NEAR", String.format(Locale.ROOT, "%s %s %.1f blocks away at %.1f,%.1f,%.1f%s",
						BuiltInRegistries.ENTITY_TYPE.getKey(mob.getType()), mob.getUUID(), distance, mob.getX(), mob.getY(), mob.getZ(),
						targeting ? ", targeting you" : ""));
			}
		}
		if (stopWhenSeen != null && ticks % 20 == 0) {
			BlockPos seen = sees(player, stopWhenSeen, bucketFluid(stopWhenSeen));
			if (seen != null) return finish(player, ServerController.State.SUCCEEDED, "TARGET_SEEN", String.format(Locale.ROOT,
					"%s seen at %d,%d,%d, %.0f blocks away", stopWhenSeen, seen.getX(), seen.getY(), seen.getZ(), Math.sqrt(seen.distToCenterSqr(player.getEyePosition()))));
		}
		return null;
	}

	/** Visible hostiles in range and mobs targeting the body from further. */
	private static java.util.List<Mob> hostiles(ServerPlayer player) {
		AABB box = player.getBoundingBox().inflate(TARGETING_RANGE);
		return player.level().getEntitiesOfClass(Mob.class, box, mob -> mob.isAlive()
				&& ThreatPerception.isHostileTo(mob, player)
				&& (mob.distanceTo(player) <= HOSTILE_RANGE || mob.getTarget() == player)
				&& ObservationVisibility.canSeeEntity(player, mob));
	}

	/** Open cells over the block tops the eye's sight lines land on toward the target; each must still be a standing cell. */
	List<GridPosition> sightedSpots(ServerPlayer player) {
		Vec3 eye = player.getEyePosition();
		float bearing = (float) Math.toDegrees(Math.atan2(-(targetX - player.getX()), targetZ - player.getZ()));
		java.util.LinkedHashSet<GridPosition> spots = new java.util.LinkedHashSet<>();
		for (float yaw = -SPOT_YAW_SPAN; yaw <= SPOT_YAW_SPAN; yaw += SPOT_YAW_STEP) {
			for (float pitch = -10.0F; pitch <= 60.0F; pitch += SPOT_PITCH_STEP) {
				Vec3 direction = Vec3.directionFromRotation(pitch, bearing + yaw);
				BlockHitResult hit = player.level().clip(new ClipContext(eye, eye.add(direction.scale(LEG_REACH + 4.0D)),
						ClipContext.Block.VISUAL, ClipContext.Fluid.ANY, player));
				if (hit.getType() != HitResult.Type.BLOCK || hit.getDirection() != Direction.UP) continue;
				BlockPos top = hit.getBlockPos().above();
				spots.add(new GridPosition(top.getX(), top.getY(), top.getZ()));
			}
		}
		return List.copyOf(spots);
	}

	static final float SPOT_YAW_SPAN = 66.0F, SPOT_YAW_STEP = 6.0F, SPOT_PITCH_STEP = 5.0F;

	/** A block of the named kind the eye sees now, by a fan of sight lines across the view (lava stops them). */
	static BlockPos sees(ServerPlayer player, String blockId) {
		return sees(player, blockId, false);
	}

	static boolean bucketFluid(String blockId) {
		return "minecraft:lava".equals(blockId) || "minecraft:water".equals(blockId);
	}

	/** The first lava source the eye meets, however small its pool. */
	static BlockPos seesLavaSource(ServerPlayer player) {
		return sees(player, "minecraft:lava", true, true);
	}

	static BlockPos sees(ServerPlayer player, String blockId, boolean sourceOnly) {
		return sees(player, blockId, sourceOnly, false);
	}

	private static BlockPos sees(ServerPlayer player, String blockId, boolean sourceOnly, boolean anySize) {
		Vec3 eye = player.getEyePosition();
		net.minecraft.world.level.material.Fluid spill = null;
		for (int yawStep = 0; yawStep < SIGHT_YAWS; yawStep++) {
			float yaw = player.getYRot() - SIGHT_YAW_SPAN / 2.0F + SIGHT_YAW_SPAN * yawStep / (SIGHT_YAWS - 1);
			for (int pitchStep = 0; pitchStep < SIGHT_PITCHES; pitchStep++) {
				float pitch = net.minecraft.util.Mth.clamp(player.getXRot() - SIGHT_PITCH_SPAN / 2.0F + SIGHT_PITCH_SPAN * pitchStep / (SIGHT_PITCHES - 1), -90.0F, 90.0F);
				Vec3 direction = Vec3.directionFromRotation(pitch, yaw);
				BlockHitResult hit = player.level().clip(new ClipContext(eye, eye.add(direction.scale(SIGHT_RANGE)),
						ClipContext.Block.VISUAL, ClipContext.Fluid.ANY, player));
				if (hit.getType() != HitResult.Type.BLOCK) continue;
				BlockState state = player.level().getBlockState(hit.getBlockPos());
				if (!BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString().equals(blockId)) continue;
				// A lava search stops only at a pool that feeds a cast: a pocket too small for the frame is passed.
				if (!sourceOnly || state.getFluidState().isSource()) { if (!sourceOnly || anySize || CastLava.usable(player, hit.getBlockPos())) return hit.getBlockPos(); continue; }
				if (!state.getFluidState().isEmpty()) spill = state.getFluidState().getType();
			}
		}
		if (anySize) return null;
		// Only its flow in sight: a source an empty bucket reaches through that flow counts.
		BlockPos reached = spill == null ? null : dev.agaminggod.mineagen.server.perception.BucketReach.nearest(player.level(),
				net.minecraft.world.phys.shapes.CollisionContext.of(player), eye, player.blockInteractionRange(), spill);
		return reached != null && CastLava.usable(player, reached) ? reached : null;
	}

	/** Afloat or under water, with no footing: no leg can start from here. */
	private static boolean inDeepWater(ServerPlayer player) {
		if (!player.isInWater()) return false;
		if (player.isUnderWater()) return true;
		return !new MinecraftNavigationWorld(player.level(), player).isStandable(feet(player));
	}

	/**
	 * Out of the water as a player gets out: rise to air along the seen route while the eyes are under, then swim to the
	 * nearest seen dry standing spot and climb out, and plan from there. With no shore seen, look round once, then swim on.
	 */
	private TickResult swimTick(ServerPlayer player, long nowEpochMs) {
		boolean inWater = player.isInWater(), eyesUnder = player.isUnderWater();
		MinecraftNavigationWorld world = new MinecraftNavigationWorld(player.level(), player);
		if (wading) {
			if (inWater) wading = false;
			else if (nowEpochMs - swimStartedAt >= WADE_MS || dropAhead(world, player.getX(), Mth.floor(player.getY()), player.getZ(), wadeYaw)) {
				wading = false;
				crossFromLeft = Double.NaN;
				return fail(player, "NO_ROUTE", "No seen standing spot ahead gets closer, and the water toward the target could not be waded into" + lastFailureText());
			} else {
				apply(player, new AgentInputStates.MotorTarget(Mth.wrapDegrees(wadeYaw), 0.0F, true, player.horizontalCollision, false), false, false, false, nowEpochMs);
				return TickResult.running(progress(player));
			}
		}
		if (!inWater && player.onGround() || player.onGround() && !eyesUnder && (world.isStandable(feet(player)) || feet(player).equals(shore))) {
			releaseInput(player);
			phase = Phase.PLAN;
			crossFromLeft = Double.NaN;
			if (noWayAfloat) noWayAfloat = ++surfacings > MAX_SURFACINGS;
			return TickResult.running(progress(player));
		}
		// Head out of the water: swim the way a swimmer would choose, not only to a bank beside the body.
		if (!eyesUnder && inDeepWater(player) && startsWay(player)) return wayTick(player, nowEpochMs);
		if (nowEpochMs - swimStartedAt >= (Double.isFinite(crossFromLeft) ? CROSS_TIMEOUT_MS : SWIM_TIMEOUT_MS)) {
			return fail(player, "NO_ROUTE", "Could not get out of the water in " + SWIM_TIMEOUT_MS / 1000 + " s"
					+ (shore == null ? "; no dry footing seen within " + SHORE_RADIUS + " blocks" : "; shore at " + cell(shore) + " not reached"));
		}
		if (shore == null || ticks % 10 == 0) shore = nearestShore(player, world);
		float yaw = player.getYRot(), pitch = 0.0F;
		boolean forward = false, settle = false;
		var lookup = eyesUnder ? dev.agaminggod.mineagen.server.perception.WaterAirFacts.surface(player) : null;
		var surface = lookup == null ? null : lookup.surface();
		int air = player.getAirSupply();
		double shoreDistance = shore == null ? Double.NaN
				: Math.sqrt(player.distanceToSqr(shore.x() + 0.5D, shore.y(), shore.z() + 0.5D));
		// Open water straight up the body's own column to the true surface.
		boolean straightUp = surface != null && !surface.breathOnly() && openColumnUp(surface.path(), Mth.floor(player.getX()), Mth.floor(player.getZ()),
				cell -> openWaterOrAir(player.level(), cell));
		BlockPos peek = eyesUnder && surface == null && peekTicks < PEEK_TICKS ? dev.agaminggod.mineagen.server.perception.WaterAirFacts.peekCell(player) : null;
		SwimStep under = eyesUnder ? underWater(air, lookup != null && lookup.searching(),
				surface == null ? Double.NaN : surface.distance(), straightUp, shoreDistance, swimTurned >= 360.0F, peek != null) : null;
		if (under == SwimStep.STOP) {
			return fail(player, air <= SwimPlanning.AIR_RESERVE_TICKS ? "AIR_RESERVE_REACHED" : "BREATH_NOT_COVERED", String.format(Locale.ROOT,
					"Under water with %.1f s of air: %s, %s; stopped before swimming farther than the air left",
					SwimPlanning.airSecondsLeft(air), surface == null ? "no seen way up to air" : String.format(Locale.ROOT, "air %.0f blocks away", surface.distance()),
					shore == null ? "no bank seen" : String.format(Locale.ROOT, "bank at %s %.0f blocks away", cell(shore), shoreDistance)));
		}
		if (under == SwimStep.AIR || under == SwimStep.WAIT) {
			// Up to air first along the acquired route; while it is still being found, rise where it is.
			var path = surface == null ? null : surface.path();
			if (path != null && path.size() > 1) {
				BlockPos next = path.get(1);
				double dx = next.getX() + 0.5D - player.getX(), dz = next.getZ() + 0.5D - player.getZ();
				forward = dx * dx + dz * dz > 0.04D;
				if (forward) yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
			}
			pitch = SwimPlanning.SURFACING_PITCH;
		} else if (under == SwimStep.PEEK) {
			// Under a seen ceiling with no way up known: swim out into the open cell beside it looking up, so the route up shows.
			// Not sprinting: a sprint-swim follows the view, which points into the ceiling.
			peekTicks++;
			yaw = dev.agaminggod.mineagen.server.perception.WaterAirFacts.peekYaw(player, peek);
			forward = true;
			pitch = PEEK_PITCH;
			boolean jump = SwimPlanning.floatJump(inWater, player.onGround(), eyesUnder);
			apply(player, new AgentInputStates.MotorTarget(net.minecraft.util.Mth.wrapDegrees(yaw), pitch, forward, jump, false), false, false, false, nowEpochMs);
			return TickResult.running(progress(player));
		} else if (under == SwimStep.LOOK) {
			// No way up and no bank seen yet: look round once while rising.
			yaw = player.getYRot() + 9.0F;
			swimTurned += 9.0F;
			pitch = SwimPlanning.SURFACING_PITCH;
		} else if (shore != null) {
			double dx = shore.x() + 0.5D - player.getX(), dz = shore.z() + 0.5D - player.getZ();
			double off = Math.hypot(dx, dz);
			// Over the bank and still not out for 4 s: it cannot be climbed from here; choose another.
			if (off < 1.5D) {
				if (nearShoreSince == 0L) nearShoreSince = nowEpochMs;
				else if (nowEpochMs - nearShoreSince > 4_000L) { refusedShores.add(shore); shore = null; nearShoreSince = 0L; }
			} else nearShoreSince = 0L;
			if (off > 0.05D) yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
			forward = off > 0.35D;
			// Over a shallow bank whose floor is at or under the feet: let go of jump and sink onto the bed. Held jump bobs at the
			// surface and never counts as out.
			settle = shore != null && shallowShoreEnabled() && settleOnBank(eyesUnder, off, shore.y(), player.getY());
			if (settle) forward = false;
			pitch = eyesUnder ? SwimPlanning.SURFACING_PITCH : 0.0F;
			// A bank whose way out of the water goes over a drop the walking code would not take is not swum to.
			if (forward && dropAhead(world, player.getX(), Mth.floor(player.getY()), player.getZ(), yaw)) {
				refusedShores.add(shore); shore = null; nearShoreSince = 0L; forward = false;
			}
		} else if (swimTurned < 360.0F) {
			// Nothing dry seen yet: look round once, afloat.
			yaw = player.getYRot() + 9.0F;
			swimTurned += 9.0F;
			pitch = eyesUnder ? SwimPlanning.SURFACING_PITCH : 10.0F;
		} else {
			yaw = (float) Math.toDegrees(Math.atan2(-(targetX - player.getX()), targetZ - player.getZ()));
			// No bank seen: on toward the target, unless that leaves the water over a drop (a waterfall's edge, a gap).
			if (dropAhead(world, player.getX(), Mth.floor(player.getY()), player.getZ(), yaw)) {
				return fail(player, "NO_ROUTE", "In water with no bank seen within " + SHORE_RADIUS
						+ " blocks, and the way toward the target leaves the water over a drop of more than " + LocalPathfinder.MAX_DROP_BLOCKS + " blocks; stopped short of it");
			}
			forward = true;
			pitch = eyesUnder ? SwimPlanning.SURFACING_PITCH : 0.0F;
		}
		boolean jump = !settle && (SwimPlanning.floatJump(inWater, player.onGround(), eyesUnder) || forward && player.horizontalCollision);
		boolean sprint = SwimPlanning.swimSprint(inWater, eyesUnder, forward ? 1.0F : 0.0F, player.getFoodData().getFoodLevel());
		apply(player, new AgentInputStates.MotorTarget(net.minecraft.util.Mth.wrapDegrees(yaw), pitch, forward, jump, sprint), false, false, false, nowEpochMs);
		return TickResult.running(progress(player));
	}

	/** Every cell of the route to air is in the body's own column and open; anything else goes through the breath reserve. */
	static boolean openColumnUp(List<BlockPos> path, int x, int z, java.util.function.Predicate<BlockPos> open) {
		if (path == null || path.isEmpty()) return false;
		for (BlockPos step : path) if (step.getX() != x || step.getZ() != z || !open.test(step)) return false;
		return true;
	}

	private static boolean openWaterOrAir(Level level, BlockPos cell) {
		BlockState state = level.getBlockState(cell);
		if (state.isAir()) return true;
		return state.getFluidState().getType().isSame(net.minecraft.world.level.material.Fluids.WATER) && state.getCollisionShape(level, cell).isEmpty();
	}

	enum SwimStep { AIR, SHORE, PEEK, WAIT, LOOK, STOP }

	/** The view while ducking out from under a ceiling, shared with the swim-up reflex. */
	static final float PEEK_PITCH = dev.agaminggod.mineagen.server.perception.WaterAirFacts.PEEK_PITCH;

	/**
	 * Air first: rise along the seen route whenever breath covers it, and always when it goes straight up through open
	 * water. A bank is swum to under water only within the breath left above the reserve. Else rise in place while the
	 * route is found, look round once, then stop with its air: never swim under a ceiling farther than the air allows.
	 */
	static SwimStep underWater(int air, boolean searching, double airRoute, boolean straightUp, double shoreDistance, boolean lookedRound) {
		return underWater(air, searching, airRoute, straightUp, shoreDistance, lookedRound, false);
	}

	/**
	 * {@code peek}: the eye's column is capped and an open cell beside it may lead up. With no route known, that comes
	 * before the reserve stop: a stop under a ceiling only drowns the body, and one block across costs little air.
	 */
	static SwimStep underWater(int air, boolean searching, double airRoute, boolean straightUp, double shoreDistance, boolean lookedRound,
			boolean peek) {
		if (Double.isFinite(airRoute) && (straightUp || airRoute <= SwimPlanning.navigationBreathNodes(air, true))) return SwimStep.AIR;
		if (Double.isFinite(shoreDistance) && shoreDistance <= SwimPlanning.breathNodes(air)) return SwimStep.SHORE;
		if (peek && !Double.isFinite(airRoute)) return SwimStep.PEEK;
		if (air <= SwimPlanning.AIR_RESERVE_TICKS) return SwimStep.STOP;
		if (searching) return SwimStep.WAIT;
		return lookedRound ? SwimStep.STOP : SwimStep.LOOK;
	}

	/**
	 * Within two blocks along yaw, an open cell with no floor or water within {@link LocalPathfinder#MAX_DROP_BLOCKS} below,
	 * or an unseen or hazard cell, is a drop a swimmer does not swim off. Water below breaks a fall, as for walking.
	 */
	static boolean dropAhead(WalkabilityView world, double x, int feetY, double z, float yaw) {
		double dx = -Math.sin(Math.toRadians(yaw)), dz = Math.cos(Math.toRadians(yaw));
		for (double reach = 1.0D; reach <= 2.0D; reach += 1.0D) {
			GridPosition ahead = new GridPosition(Mth.floor(x + dx * reach), feetY, Mth.floor(z + dz * reach));
			WalkabilityView.Cell cell = world.cellAt(ahead);
			if (cell == WalkabilityView.Cell.HAZARD || cell == WalkabilityView.Cell.UNLOADED) return true;
			if (cell == WalkabilityView.Cell.BLOCKED || cell == WalkabilityView.Cell.SAFE_SUPPORT) return false;
			boolean spills = cell == WalkabilityView.Cell.WATER && world.isBodyClear(ahead.below());
			if (cell == WalkabilityView.Cell.WATER && !spills) continue;
			return world.gapExposureCost(ahead) > 0;
		}
		return false;
	}

	/**
	 * The seen dry standing cell a swimmer can climb out onto that leaves the least trip, the swim counting half; a bank
	 * across the water toward the target beats one behind the body.
	 */
	private GridPosition nearestShore(ServerPlayer player, MinecraftNavigationWorld world) {
		GridPosition at = feet(player);
		GridPosition best = null;
		double bestScore = Double.POSITIVE_INFINITY;
		for (int dx = -SHORE_RADIUS; dx <= SHORE_RADIUS; dx++) for (int dz = -SHORE_RADIUS; dz <= SHORE_RADIUS; dz++) {
			double flat = Math.hypot(dx, dz);
			if (flat > SHORE_RADIUS) continue;
			for (int dy = -3; dy <= 5; dy++) {
				GridPosition cell = new GridPosition(at.x() + dx, at.y() + dy, at.z() + dz);
				if (refusedShores.contains(cell) || !world.isStandable(cell) || world.cellAt(cell) == WalkabilityView.Cell.WATER) continue;
				if (!bordersWater(world, cell)) continue;
				// Crossing: never back to the bank it swam from, nor one no nearer the target.
				if (!crossingGains(crossFromLeft, left(new Vec3(cell.x() + 0.5D, cell.y(), cell.z() + 0.5D)))) continue;
				double score = left(new Vec3(cell.x() + 0.5D, cell.y(), cell.z() + 0.5D)) + 0.5D * flat + 0.7D * Math.abs(dy);
				if (score < bestScore) { bestScore = score; best = cell; }
			}
		}
		return best;
	}

	static boolean crossingGains(double fromLeft, double leftThere) {
		return !Double.isFinite(fromLeft) || leftThere <= fromLeft - CROSS_GAIN;
	}

	/** Open water at the feet' level or one below within two blocks along {@code yaw}, with no refused drop or solid between. */
	static boolean waterAhead(WalkabilityView world, double x, int feetY, double z, float yaw) {
		if (dropAhead(world, x, feetY, z, yaw)) return false;
		double dx = -Math.sin(Math.toRadians(yaw)), dz = Math.cos(Math.toRadians(yaw));
		for (double reach = 1.0D; reach <= 2.0D; reach += 1.0D) {
			GridPosition feet = new GridPosition(Mth.floor(x + dx * reach), feetY, Mth.floor(z + dz * reach));
			WalkabilityView.Cell here = world.cellAt(feet), below = world.cellAt(feet.below());
			if (here == WalkabilityView.Cell.WATER || here == WalkabilityView.Cell.CLEAR && below == WalkabilityView.Cell.WATER) return true;
			if (here != WalkabilityView.Cell.CLEAR) return false;
		}
		return false;
	}

	/** Past at least one water column, a standable dry cell within three blocks of the feet' level; unloaded cells end it. */
	static boolean bankAcross(WalkabilityView world, double x, int feetY, double z, float yaw, int reach) {
		double dx = -Math.sin(Math.toRadians(yaw)), dz = Math.cos(Math.toRadians(yaw));
		boolean water = false;
		for (int distance = 1; distance <= reach; distance++) {
			int cx = Mth.floor(x + dx * distance), cz = Mth.floor(z + dz * distance);
			boolean wet = false, unloaded = true;
			for (int dy = -3; dy <= 3; dy++) {
				GridPosition cell = new GridPosition(cx, feetY + dy, cz);
				WalkabilityView.Cell kind = world.cellAt(cell);
				if (kind != WalkabilityView.Cell.UNLOADED) unloaded = false;
				if (kind == WalkabilityView.Cell.WATER) wet = true;
			}
			if (unloaded) return false;
			if (wet) { water = true; continue; }
			if (!water) continue;
			for (int dy = -2; dy <= 3; dy++) {
				GridPosition cell = new GridPosition(cx, feetY + dy, cz);
				if (world.cellAt(cell) != WalkabilityView.Cell.WATER && world.isStandable(cell)) return true;
			}
		}
		return false;
	}

	/** Water beside the bank whose top is within the water-exit climb of its floor (shared with escape). */
	private static boolean bordersWater(MinecraftNavigationWorld world, GridPosition cell) {
		int[][] sides = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
		for (int[] side : sides) for (int down = 0; down <= 2; down++) {
			if (world.cellAt(new GridPosition(cell.x() + side[0], cell.y() - down, cell.z() + side[1])) == WalkabilityView.Cell.WATER
					&& SwimPlanning.climbsOut(cell.y(), cell.y() - down + 1)) return true;
		}
		return false;
	}

	/** How far round the body a route leg takes its own trail as known ground. */
	static final double TRAIL_REACH = 24.0D;

	/**
	 * The ground the body's own trail proves, as a player walking back knows its steps: stale memory over a dug staircase's
	 * headroom made the way back up look shut. A cell counts only while the world still matches what the step proved.
	 */
	static java.util.Map<BlockPos, BlockState> trailGround(ServerPlayer player, double radius) {
		dev.agaminggod.mineagen.server.perception.WalkedRoute.Proven proven = dev.agaminggod.mineagen.server.perception.RouteMemory.of(player)
				.provenAround(dev.agaminggod.mineagen.server.perception.RouteMemory.point(player), radius);
		Level level = player.level();
		java.util.Map<BlockPos, BlockState> ground = new java.util.HashMap<>();
		for (dev.agaminggod.mineagen.server.perception.WalkedRoute.Point at : proven.floors()) {
			BlockPos position = new BlockPos(at.x(), at.y(), at.z());
			if (!level.hasChunkAt(position)) continue;
			BlockState state = level.getBlockState(position);
			if (state.getFluidState().isEmpty() && !state.getCollisionShape(level, position).isEmpty()) ground.put(position, state);
		}
		for (dev.agaminggod.mineagen.server.perception.WalkedRoute.Point at : proven.open()) {
			BlockPos position = new BlockPos(at.x(), at.y(), at.z());
			if (ground.containsKey(position) || !level.hasChunkAt(position)) continue;
			BlockState state = level.getBlockState(position);
			if (state.getFluidState().isEmpty() && state.getCollisionShape(level, position).isEmpty()) ground.put(position, state);
		}
		return ground;
	}

	/** A pillar centres the body on its support. Only use it where that centre already meets the horizontal goal. */
	static boolean directlyAbove(GridPosition feet, double y, double targetX, double targetY, double targetZ, double heightTolerance) {
		return digsUp(y, targetY, heightTolerance) && Math.hypot(targetX - feet.x() - 0.5D, targetZ - feet.z() - 0.5D) <= 1.0D;
	}

	/** A roof, a torch or soul sand at the feet, lava beside the column, or an empty bag: none of them stops a staircase. */
	static boolean stairsInstead(TravelBuilder.Plan pillar, boolean haveBlocks, boolean mayPlace) {
		return !pillar.possible() || !haveBlocks || !mayPlace;
	}

	/** travel.directPillar: off sends a goal overhead through the ordinary horizontal build directions. */
	static boolean DIRECT_PILLAR = dev.agaminggod.mineagen.server.Switches.get("travel.directPillar");

	private boolean directAscent(ServerPlayer player) {
		return DIRECT_PILLAR && !routeLeg && directlyAbove(feet(player), player.getY(), targetX, targetY, targetZ, heightTolerance());
	}

	private TickResult plan(ServerPlayer player, long nowEpochMs) {
		if (onMagma(player)) apply(player, new AgentInputStates.MotorTarget(player.getYRot(), player.getXRot(), false, false, false), true, false, false, nowEpochMs);
		else releaseInput(player);
		if (!player.onGround() && !player.isInWater()) return TickResult.running(progress(player));
		if (way != null) {
			phase = Phase.WAY;
			return wayTick(player, nowEpochMs);
		}
		// A body afloat or under water swims out first: legs, building and digging all start from footing.
		if (inDeepWater(player)) {
			if (!player.isUnderWater() && startsWay(player)) return wayTick(player, nowEpochMs);
			phase = Phase.SWIM;
			swimStartedAt = nowEpochMs;
			shore = null;
			swimTurned = 0.0F;
			peekTicks = 0;
			nearShoreSince = 0L;
			return swimTick(player, nowEpochMs);
		}
		MinecraftNavigationWorld world = new MinecraftNavigationWorld(player.level(), player);
		// Navigation opens wooden doors and gates: seen ground behind one is in a leg's reach.
		MinecraftNavigationWorld legs = new MinecraftNavigationWorld(player.level(), player).opensDoors();
		if (routeLeg) legs.withWalkedGround(ownTrail = trailGround(player, TRAIL_REACH));
  // The ordinary checkpoint picker accepts a height band; it would keep choosing this shaft's own floor forever.
  if(routeLeg && Double.isFinite(targetY) && targetY>player.getY()+0.6D && Math.hypot(targetX-player.getX(),targetZ-player.getZ())<0.8D) {
   if(!build) return fail(player,"NO_ROUTE","This remembered shaft needs blocks to pillar up; build is false");
   return startBuild(player,world,nowEpochMs);
  }
  if (failedLegs >= MAX_FAILED_LEGS && startsWay(player)) return wayTick(player, nowEpochMs);
  if (failedLegs >= MAX_FAILED_LEGS && startsHop(player)) return hopTick(player, nowEpochMs);
  if (failedLegs >= MAX_FAILED_LEGS) return fail(player, buildRefusal == null ? "NO_ROUTE" : buildRefusalCode, "No seen leg gets closer"
				+ (buildRefusal == null ? "" : ", and building cannot continue: " + buildRefusal) + lastFailureText());
		boolean ascent = directAscent(player);
		boolean buildNow = build && failedLegs >= FAILED_LEGS_BEFORE_BUILD && buildRefusal == null;
		long pickStarted = System.nanoTime();
		TravelCheckpoints.Checkpoint next = null;
		if (buildNow || onMagma(player)) checkpointSearch = null;
		else {
			if (checkpointSearch != null && !checkpointSearch.origin.equals(feet(player))) checkpointSearch = null;
			if (checkpointSearch == null) checkpointSearch = TravelCheckpoints.beginWalkingPick(legs, player.getX(), player.getY(), player.getZ(),
					targetX, targetY, targetZ, LEG_REACH, this::isRefused, sightedSpots(player), ascent ? tolerance : 0);
			if (checkpointSearch != null) {
				next = checkpointSearch.advance(legs);
				if (!checkpointSearch.finished()) return TickResult.running(progress(player));
				checkpointSearch = null;
			}
		}
		if (DEBUG) LOGGER.info("TRAVEL_PICK at={} left={} next={} failedLegs={} refused={} looks={} pickMs={}", cell(feet(player)),
				format(left(player.position())), next == null ? "-" : cell(next.feet()) + " left " + format(next.left()), failedLegs, refused.size(), looks,
				format((System.nanoTime() - pickStarted) / 1.0E6D) + " columns=" + java.util.Arrays.toString(TravelCheckpoints.LAST_PICK.get())
				+ (routeLeg ? " trail=" + ownTrail.size() : ""));
		if (next != null) {
			legFinal = next.finalApproach();
			startForwardLeg(player, next.feet(), nowEpochMs);
			// Sprint momentum carries the body over a tight switchback's landing. Sneak up the connected steps.
			if (ascent && next.finalApproach() && next.stairsOnly()) leg.crouched(true);
			legAllowedBacktrack += next.backtrack();
			return leg(player, nowEpochMs);
		}
		// Nothing seen gets closer: look along the bearing and either side before building.
		float bearing = (float) Math.toDegrees(Math.atan2(-(targetX - player.getX()), targetZ - player.getZ()));
		if (looks < 3 && !buildNow) {
			lookYaw = bearing + (looks == 0 ? 0.0F : looks == 1 ? 50.0F : -50.0F);
			looks++;
			lookTicks = 0;
			phase = Phase.LOOK;
			return look(player, nowEpochMs);
		}
		// There is no horizontal bearing left. A detour or a level build step would only walk away and back.
		if (ascent) {
			if (!build) return fail(player, "NO_ROUTE", "No walkable way up and building is disabled");
			return startBuild(player, world, nowEpochMs);
		}
		if (!onMagma(player) && (buildRefusal != null || !build) && startsWay(player)) return wayTick(player, nowEpochMs);
		if (!onMagma(player) && failedLegs < MAX_FAILED_LEGS && (buildRefusal != null || !build)) {
			GridPosition detour = TravelCheckpoints.detour(legs, player.getX(), player.getY(), player.getZ(), targetX, targetZ, this::isRefused);
			if (detour != null) {
				refused.add(detour);
				legFinal = false;
				startForwardLeg(player, detour, nowEpochMs);
				return leg(player, nowEpochMs);
			}
		}
		if ((!build || buildRefusal != null) && crossings < MAX_CROSSINGS && !onMagma(player)
				&& waterAhead(world, player.getX(), Mth.floor(player.getY()), player.getZ(), bearing)
				&& bankAcross(world, player.getX(), Mth.floor(player.getY()), player.getZ(), bearing, CROSS_REACH)) {
			crossings++;
			crossFromLeft = left(player.position());
			wading = true;
			wadeYaw = bearing;
			phase = Phase.SWIM;
			swimStartedAt = nowEpochMs;
			shore = null;
			swimTurned = 0.0F;
			peekTicks = 0;
			nearShoreSince = 0L;
			return swimTick(player, nowEpochMs);
		}
		if ((!build || buildRefusal != null) && startsHop(player)) return hopTick(player, nowEpochMs);
		if (!build) return fail(player, "NO_ROUTE", "No seen standing spot ahead gets closer, and build is false" + wayFailureText() + lastFailureText());
		if (descent != null && digs < MAX_DIGS && (digsDown(player.getY(), targetY, heightTolerance(), digNearBelow()) || !surfacedHere(player) && digsUp(player.getY(), targetY, heightTolerance())))
			return startDig(player, nowEpochMs);
		if (buildRefusal != null) return fail(player, buildRefusalCode, "No seen way on toward the target, and building cannot continue: " + buildRefusal + lastFailureText());
		return startBuild(player, world, nowEpochMs);
	}

	private BoatTrip newBoat() {
		return new BoatTrip(targetX, targetZ, tolerance, mayModify);
	}

	/** Whether the boat has the body from here on: it is seated, or a boat put down here saves time. The trip walks on while it looks. */
	private boolean startsBoat(ServerPlayer player) {
		if (boat != null && boat.started()) return true;
		if (!mayRow || portalLeg || inSafetyRecovery() || phase != Phase.PLAN && phase != Phase.LOOK && phase != Phase.LEG && phase != Phase.SWIM && phase != Phase.WAY) return false;
		if (!BoatTrip.rows(player) && (noBoat || boatLaunches >= MAX_BOAT_LAUNCHES)) return false;
		if (boat == null) boat = newBoat();
		if (!boat.scouts(player)) return false;
		if (!BoatTrip.rows(player)) boatLaunches++;
		if (leg != null) leg.cancel(player);
		leg = null;
		dropWay(player);
		checkpointSearch = null;
		wading = false;
		crossFromLeft = Double.NaN;
		releaseInput(player);
		bestAt = dev.agaminggod.mineagen.server.runtime.GameClock.nowMs();
		return true;
	}

	private TickResult boatTick(ServerPlayer player, long nowEpochMs) {
		BoatTrip.Body body = new BoatTrip.Body() {
			@Override public void look(float yaw, float pitch) {
				apply(player, new AgentInputStates.MotorTarget(yaw, pitch, false, player.isInWater(), false), false, false, false, nowEpochMs);
			}
			@Override public void row(float yaw, float pitch, boolean forward, int turn) { paddle(player, yaw, pitch, forward, turn, nowEpochMs); }
			@Override public boolean hold(int slot) {
				digSlot.switching(player.getInventory());
				return select(player, slot, nowEpochMs) >= 0;
			}
			@Override public void stop() { releaseInput(player); }
			@Override public boolean levelWithTarget() { return !Double.isFinite(targetY) || Math.abs(player.getY() - targetY) <= heightTolerance(); }
		};
		boolean stalled = nowEpochMs - bestAt >= STALL_MS;
		if (stalled) bestAt = nowEpochMs;
		BoatTrip.Result result = stalled ? boat.quit(player, body) : boat.tick(player, body, nowEpochMs);
		if (result == BoatTrip.Result.RUNNING) return TickResult.running(progress(player));
		if (result == BoatTrip.Result.ARRIVED)
			return finish(player, ServerController.State.SUCCEEDED, "ARRIVED", "Arrived within " + format(tolerance) + " blocks of the target");
		if (!boat.why().isEmpty()) boatNotes.add(boat.why());
		if (DEBUG) LOGGER.info("TRAVEL_BOAT {} at={} left={} {}", result, cell(feet(player)), format(left(player.position())), boat.why());
		noBoat = boat.quits() || result != BoatTrip.Result.DONE;
		boat.ends(player);
		releaseInput(player);
		phase = Phase.PLAN;
		failedLegs = 0;
		looks = 0;
		refused.clear();
		buildRefusal = null;
		stallWatch.reset();
		bestAt = nowEpochMs;
		return TickResult.running(progress(player));
	}

	/** Turns the head as {@link #apply} does and presses the paddles: they steer the boat, not the view. */
	private void paddle(ServerPlayer player, float yaw, float pitch, boolean forward, int turn, long nowEpochMs) {
		if (lease == null) {
			input = AgentInputRuntime.controller(player);
			lease = input.acquire(AgentInputRuntime.requireAgentId(player), InputOwner.NAVIGATION, 100);
		}
		motor = AgentInputStates.stepMotor(AgentInputStates.MotorState.initial(player.getYRot(), player.getXRot()),
				new AgentInputStates.MotorTarget(yaw, pitch, false, false, false), nowEpochMs).state();
		input.apply(lease, new AgentInputState(forward ? 1.0F : 0.0F, -turn, false, false, false, false, false, motor.yaw(), motor.pitch(),
				digSlot.inputSlot(player.getInventory()), InteractionHand.MAIN_HAND));
	}

	/** Turns the trip to {@link WayOn}. Every way it takes ends closer than the trip has been, inside one budget of blocks; after it found none it is not asked again. */
	private boolean startsWay(ServerPlayer player) {
		if (!wayOnEnabled() || routeLeg || noWayAfloat || portalLeg || inSafetyRecovery() || onMagma(player) || !player.onGround() && !player.isInWater()) return false;
		if (!Double.isNaN(noWayLeft) && left(player.position()) > noWayLeft - WayOn.GAIN) return false;
		hop.cancel(player);
		if (leg != null) leg.cancel(player);
		leg = null;
		if (dig != null) dig.cancel(player);
		dig = null;
		move = null;
		checkpointSearch = null;
		wading = false;
		crossFromLeft = Double.NaN;
		releaseInput(player);
		if (tripGround == null) tripGround = new java.util.HashMap<>();
		double best = Math.min(bestLeft, left(player.position()));
		if (Double.isNaN(wayBudget)) wayBudget = WayOn.budget(best);
		way = new WayOn(targetX, targetY, targetZ, tolerance, heightTolerance(), best, wayBudget - wayGone, tripGround, knockbackHolds);
		wayStartedAt = dev.agaminggod.mineagen.server.runtime.GameClock.nowMs();
		phase = Phase.WAY;
		return true;
	}

	private TickResult wayTick(ServerPlayer player, long nowEpochMs) {
		WayOn.Result result = way.tick(player, new WayOn.Body() {
			@Override public void look(float yaw, float pitch) {
				apply(player, new AgentInputStates.MotorTarget(yaw, pitch, false, player.isInWater(), false), player.onGround(), false, false, nowEpochMs);
			}
			@Override public void stop() { releaseInput(player); }
			@Override public void idle() {
				if (player.isInWater() || onMagma(player)) look(player.getYRot(), player.getXRot());
				else releaseInput(player);
			}
			@Override public void lean(float yaw) {
				apply(player, new AgentInputStates.MotorTarget(yaw, 75.0F, true, false, false), true, false, false, nowEpochMs);
			}
		}, nowEpochMs);
		if (result == WayOn.Result.RUNNING) return TickResult.running(progress(player));
		String code = way.stopCode();
		wayWhy = way.why();
		wayGone += way.gone();
		releaseInput(player);
		way.cancel(player);
		way = null;
		if (DEBUG) LOGGER.info("TRAVEL_WAY_ON {} at={} left={} {}", result, cell(feet(player)), format(left(player.position())), result == WayOn.Result.CLOSER ? "" : wayWhy);
		if (result == WayOn.Result.STOPPED) {
			stoppedOnWay = true;
			return fail(player, code, wayWhy);
		}
		phase = Phase.PLAN;
		checkpointSearch = null;
		if (result == WayOn.Result.CLOSER) {
			failedLegs = 0;
			looks = 0;
			refused.clear();
			buildRefusal = null;
			bestAt = nowEpochMs;
			wayWhy = null;
			return TickResult.running(progress(player));
		}
		// The time on the way does not count as standing still; everything else goes on from where it was, as without a way.
		bestAt = Math.min(nowEpochMs, bestAt + nowEpochMs - wayStartedAt);
		boolean over = result == WayOn.Result.NO_WAY || ++surfacings > MAX_SURFACINGS;
		if (inDeepWater(player)) {
			// What was missing afloat may be there from the bank: the swim goes first, then the trip looks again.
			looks = 0;
			noWayAfloat = over;
		} else {
			looks = 3;
			if (over) noWayLeft = Math.min(bestLeft, left(player.position()));
		}
		return TickResult.running(progress(player));
	}

	/** The step into a portal or away from lava takes over from a way round; what it walked stays spent. */
	private void dropWay(ServerPlayer player) {
		if (way == null) return;
		wayGone += way.gone();
		way.cancel(player);
		way = null;
		if (phase == Phase.WAY) phase = Phase.PLAN;
	}

	private String wayFailureText() { return wayWhy == null ? "" : "; " + wayWhy; }

	/** A stairs dig_to toward the target's x/z and y, then walking legs again from there. */
	private TickResult startDig(ServerPlayer player, long nowEpochMs) {
		releaseInput(player);
		try {
			dig = descent.dig((int) Math.floor(targetY), (int) Math.floor(targetX), (int) Math.floor(targetZ), Math.max(1L, timeoutMs + (takesLonger ? extraMs() : 0L) - (nowEpochMs - startedAt)));
		} catch (dev.agaminggod.mineagen.agent.AgentDomainException refused) {
			return fail(player, refused.code(), "No seen way " + (targetY > player.getY() ? "up" : "down") + " gets closer; digging there was refused: " + refused.getMessage());
		}
		if (digBefore != null) dig.goesOnFrom(digBefore);
		digBefore = null;
		if (dig instanceof ServerDigController stairs) {
			stairs.sharesWater(waterMet);
			stairs.crossesUntil(startedAt + timeoutMs);
			waterMet = stairs;
		}
		digs++;
		phase = Phase.DIG;
		return digTick(player, nowEpochMs);
	}

	/** Hundredths of a second a block across and a block of height are worth to a walk past water. */
	private static final int WATER_ACROSS = 240, WATER_HEIGHT = 350;

	/** dig.throughWater: goes on past the water that ends the walk here; null when it doesn't. */
	private TickResult throughWater(ServerPlayer player, long nowEpochMs) {
		if (!WaterCrossing.enabled() || !build || routeLeg || descent == null || retreatCode != null) return null;
		int feetY = player.blockPosition().getY();
		ServerController made;
		try {
			made = descent.dig(feetY, (int) Math.floor(targetX), (int) Math.floor(targetZ), Math.max(1L, timeoutMs + (takesLonger ? extraMs() : 0L) - (nowEpochMs - startedAt)));
		} catch (dev.agaminggod.mineagen.agent.AgentDomainException refusedDig) {
			return null;
		}
		if (!(made instanceof ServerDigController water)) return null;
		// Extra time goes only to a trip that keeps closing, which a way round through water may not.
		water.crossesUntil(startedAt + timeoutMs);
		BlockPos from = player.blockPosition();
		int worth = waterRest(from.getX(), from.getY(), from.getZ());
		if (!water.crossesFor(player, new WaterPlan.Goal() {
			@Override public int rest(int x, int y, int z) { return waterRest(x, y, z); }
			@Override public boolean mayEnd(int x, int y, int z) { return waterRest(x, y, z) < worth; }
		}, waterMet)) return null;
		if (leg != null) leg.cancel(player);
		leg = null;
		move = null;
		releaseInput(player);
		lastCrossing = water;
		waterMet = water;
		dig = water;
		phase = Phase.DIG;
		return TickResult.running(progress(player));
	}

	private int waterRest(int x, int y, int z) {
		double across = Math.max(0.0D, Math.hypot(targetX - x - 0.5D, targetZ - z - 0.5D) - tolerance);
		double height = Double.isFinite(targetY) ? Math.max(0.0D, Math.abs(targetY - y) - heightTolerance()) : 0.0D;
		return (int) (across * WATER_ACROSS + height * WATER_HEIGHT);
	}

	private TickResult digTick(ServerPlayer player, long nowEpochMs) {
		TickResult result = dig.tick(player, nowEpochMs);
		if (result.state() == State.RUNNING) return TickResult.running(progress(player));
		boolean crossed = dig == lastCrossing;
		stoppedDig = result.state() == State.SUCCEEDED || crossed ? null : dig;
		dig = null;
		if (crossed && result.state() != State.SUCCEEDED) {
			String why = "Water in the way: " + result.message();
			if (!"TUNNEL_FLOODED".equals(result.reasonCode()) && !"LAVA_AHEAD".equals(result.reasonCode()) || !player.onGround() || player.isInWater()) return fail(player, result.reasonCode(), why);
			// Null: it has a step to the next cell to take, from the next tick on.
			TickResult back = retreat(player, nowEpochMs, result.reasonCode(), why);
			return back != null ? back : TickResult.running(progress(player));
		}
		if (!crossed) dugDown++;
		// Out under open sky: no staircase up starts again on this spot (it would end at once).
		if (ServerDigController.OPEN_SKY_REACHED.equals(result.reasonCode())) surfacedAt = player.position();
		// A staircase up refused by rock the carried pickaxes cannot mine: no more staircases this trip, and a pillar takes over.
		if (result.state() != State.SUCCEEDED && targetY > player.getY() && UNMINEABLE_STOPS.contains(result.reasonCode())) {
			digs = MAX_DIGS;
			stairsRefused = result.reasonCode();
			phase = Phase.PLAN;
			return TickResult.running(progress(player));
		}
		// Water or a cave where the staircase wanted to go: a player walks round it and tries from the other side.
		if (result.state() != State.SUCCEEDED && ROUND_THE_DIG.contains(result.reasonCode()) && startsWay(player)) return TickResult.running(progress(player));
		if (result.state() != State.SUCCEEDED) return fail(player, result.reasonCode(), "Digging down toward y " + (int) Math.floor(targetY) + ": " + result.message());
		failedLegs = 0;
		looks = 0;
		refused.clear();
		bestAt = nowEpochMs;
		phase = Phase.PLAN;
		return TickResult.running(progress(player));
	}

	private TickResult look(ServerPlayer player, long nowEpochMs) {
		lookTicks++;
		// Check nearby uphill footing before committing to a tunnel through the slope.
		float pitch = glanced ? lookPitch : looks == 1 ? -20.0F : ServerNavigationController.WALKING_GAZE_PITCH + 5.0F;
		apply(player, new AgentInputStates.MotorTarget(lookYaw, pitch, false, false, false), true, false, false, nowEpochMs);
		boolean settled = Math.abs(AgentInputStates.shortestAngleDelta(player.getYRot(), lookYaw)) < 3.0F
				&& Math.abs(player.getXRot() - pitch) < 3.0F;
		if (settled || lookTicks > 20) {
			if (glanced) return startBuild(player, new MinecraftNavigationWorld(player.level(), player), nowEpochMs);
			phase = Phase.PLAN;
		}
		return TickResult.running(progress(player));
	}

	/** travel.hopDown: with nothing else left, looks for a drop of four or five blocks that leads on; false when the trip ends as before. */
	private boolean startsHop(ServerPlayer player) {
		if (!HopDown.enabled() || routeLeg || portalLeg || inSafetyRecovery() || onMagma(player) || !player.onGround() || player.isInWater()
				|| !hop.mayStart(player.getHealth(), left(player.position())) || !hostiles(player).isEmpty()) return false;
		hop.start();
		phase = Phase.HOP;
		return true;
	}

	/** Searches the seen ground with the deeper drop allowed; if that finds nothing, sneaks to the nearest edge, looks down and searches again. */
	private TickResult hopTick(ServerPlayer player, long nowEpochMs) {
		if (hop.step == HopDown.Step.WALK) {
			TickResult walked = hop.walk.tick(player, nowEpochMs);
			if (walked.state() == ServerController.State.RUNNING) return TickResult.running(progress(player));
			hop.walk = null;
			hop.ticks = 0;
			hop.step = walked.state() == ServerController.State.SUCCEEDED ? HopDown.Step.PEEK : HopDown.Step.SEARCH;
			return TickResult.running(progress(player));
		}
		if (hop.step == HopDown.Step.PEEK) {
			// Crouched, vanilla holds the body on the edge with its eyes past it.
			if (hop.ticks++ < HopDown.PEEK_TICKS) {
				apply(player, new AgentInputStates.MotorTarget(hop.edge.yaw(), 75.0F, true, false, false), true, false, false, nowEpochMs);
				return TickResult.running(progress(player));
			}
			hop.step = HopDown.Step.SEARCH;
			hop.search = null;
		}
		// Still crouched while the ground is searched: the body may hang over the lip.
		apply(player, new AgentInputStates.MotorTarget(player.getYRot(), player.getXRot(), false, false, false), true, false, false, nowEpochMs);
		MinecraftNavigationWorld legs = new MinecraftNavigationWorld(player.level(), player).opensDoors().dropsTo(HopDown.MAX_DROP);
		// From the cell that holds the body: after a look over the edge its middle hangs past the lip, over air no way starts from.
		GridPosition held = feet(player);
		if (hop.search == null) hop.search = TravelCheckpoints.beginWalkingPick(legs, held.x() + 0.5D, player.getY(), held.z() + 0.5D,
				targetX, targetY, targetZ, LEG_REACH, this::isRefused, sightedSpots(player), 0);
		TravelCheckpoints.Checkpoint next = hop.search == null ? null : hop.search.advance(legs);
		if (hop.search != null && !hop.search.finished()) return TickResult.running(progress(player));
		hop.search = null;
		// A mob can have come while the body looked over the edge: then the trip ends as before.
		if (next != null && HopDown.leadsOn(legs, next) && hostiles(player).isEmpty()) {
			legFinal = next.finalApproach();
			startForwardLeg(player, next.feet(), nowEpochMs);
			leg.dropsTo(HopDown.MAX_DROP);
			legAllowedBacktrack += next.backtrack();
			hop.hops();
			return leg(player, nowEpochMs);
		}
		hop.edge = hostiles(player).isEmpty() ? hop.nextEdge(legs, feet(player), targetX, targetY, targetZ) : null;
		if (hop.edge != null) {
			GridPosition from = hop.edge.from();
			releaseInput(player);
			hop.walk = new ServerNavigationController(new Vec3(from.x() + 0.5D, from.y(), from.z() + 0.5D), 0.4D, false, nowEpochMs, 4_000L, true);
			hop.step = HopDown.Step.WALK;
			return TickResult.running(progress(player));
		}
		hop.spent(left(player.position()));
		phase = Phase.PLAN;
		return TickResult.running(progress(player));
	}

	/**
	 * The only legs that keep the trip's knockback margin: a lava retreat must not stand still with the flow coming, and a
	 * build step's drop leg is already at its lip.
	 */
	private void startForwardLeg(ServerPlayer player, GridPosition feet, long nowEpochMs) {
		startLeg(player, feet, nowEpochMs, LEG_TOLERANCE);
		if (knockbackHolds != null) leg.keepsKnockbackMargin(knockbackHolds);
	}

	private void startLeg(ServerPlayer player, GridPosition feet, long nowEpochMs) {
		startLeg(player, feet, nowEpochMs, LEG_TOLERANCE);
	}

	/** A leg may seal lava in its way only when this travel may build, and then only where it may modify blocks. */
	static BiPredicate<ServerPlayer, BlockPos> legSealPermission(boolean build, BiPredicate<ServerPlayer, BlockPos> mayModify) {
		return build ? mayModify : null;
	}

	private void startLeg(ServerPlayer player, GridPosition feet, long nowEpochMs, double tolerance) {
		releaseInput(player);
		hop.landed();
		legTarget = feet;
		legTicks = 0;
		legStartLeft = left(player.position());
		legAllowedBacktrack = BACKTRACK;
		leg = new ServerNavigationController(new Vec3(feet.x() + 0.5D, feet.y(), feet.z() + 0.5D), tolerance, true,
				nowEpochMs, LEG_TIMEOUT_MS, true);
		BiPredicate<ServerPlayer, BlockPos> seal = legSealPermission(build, mayModify);
		if (seal != null) leg.sealsLava(seal);
		if (!ownTrail.isEmpty()) leg.withWalkedGround(ownTrail);
		phase = Phase.LEG;
	}

	private TickResult leg(ServerPlayer player, long nowEpochMs) {
		TickResult result = leg.tick(player, nowEpochMs);
		legTicks++;
		if (result.state() == ServerController.State.RUNNING) {
			// Near a checkpoint, pick the next one while still running: a leg's own arrival stops the body and waits.
			double dx = legTarget.x() + 0.5D - player.getX(), dz = legTarget.z() + 0.5D - player.getZ();
			if (!legFinal && legTicks >= 10 && player.onGround() && leg.walking() && dx * dx + dz * dz <= LEG_HANDOFF * LEG_HANDOFF
					&& Math.abs(player.getY() - legTarget.y()) <= 1.0D
					&& legStartLeft - left(player.position()) >= PROGRESS_STEP) {
				leg.cancel(player);
				leg = null;
				legs++;
				failedLegs = 0;
				looks = 0;
				buildRefusal = null;
				phase = Phase.PLAN;
				if (DEBUG) LOGGER.info("TRAVEL_HANDOFF at={} near={}", cell(feet(player)), cell(legTarget));
				return plan(player, nowEpochMs);
			}
			if (retreatCode == null && legStartLeft - left(player.position()) < -legAllowedBacktrack && player.onGround()) {
				// A verified route may go round a cliff first: cancel only beyond its known maximum retreat plus the margin.
				leg.cancel(player);
				leg = null;
				legs++;
				failedLegs++;
				refused.add(legTarget);
				lastLegFailure = "backtracking toward " + cell(legTarget);
				if (DEBUG) LOGGER.info("TRAVEL_BACKTRACK at={} to={}", cell(feet(player)), cell(legTarget));
				phase = Phase.PLAN;
				return TickResult.running(progress(player));
			}
			return TickResult.running(progress(player));
		}
		leg = null;
		legs++;
		if (retreatCode != null) return startWatch(player);
		String code = result.reasonCode();
		// Standing in the portal waits for the crossing, which ends every action with DIMENSION_TRANSITION.
		if (portalLeg && !code.equals("AGENT_DEAD")) {
			lastLegFailure = "the step in: " + code + " " + firstClause(result.message());
			return TickResult.running(progress(player));
		}
		switch (code) {
			case "AGENT_DEAD", "ACTION_DIMENSION_CHANGED", "UNSUPPORTED_NAVIGATION_MODE" -> { return fail(player, code, result.message()); }
			case "DISPLACED", "NAVIGATION_DAMAGED", "BREATH_LOW", "SURFACE_NOT_FOUND" -> { return fail(player, code, "Leg to " + cell(legTarget) + " stopped: " + result.message()); }
			default -> { }
		}
		// Kept for the failure text until a later leg arrives, so a travel that ends after it still names the lava cell.
		if (code.equals("LAVA_STEP")) lavaStepDetail = firstClause(result.message());
		else if (result.state() == ServerController.State.SUCCEEDED) lavaStepDetail = null;
		double gained = legStartLeft - left(player.position());
		if (DEBUG) LOGGER.info("TRAVEL_LEG to={} result={} {} gained={} msg={}", cell(legTarget), result.state(), code, format(gained), firstClause(result.message()));
		boolean noGain = result.state() == ServerController.State.SUCCEEDED && gained < NO_GAIN;
		if (!noGain && (result.state() == ServerController.State.SUCCEEDED || gained >= PROGRESS_STEP)) {
			failedLegs = 0;
			looks = 0;
			buildRefusal = null;
			if (result.state() != ServerController.State.SUCCEEDED) refused.add(legTarget);
		} else {
			failedLegs++;
			refused.add(legTarget);
			lastLegFailure = noGain ? "reached " + cell(legTarget) + " but got no closer to the target"
					: code + " toward " + cell(legTarget) + ": " + firstClause(result.message());
		}
		phase = Phase.PLAN;
		return TickResult.running(progress(player));
	}

	private boolean isRefused(GridPosition cell) {
		for (GridPosition refusal : refused) {
			if (Math.abs(refusal.x() - cell.x()) <= 1 && Math.abs(refusal.z() - cell.z()) <= 1 && Math.abs(refusal.y() - cell.y()) <= 2) return true;
		}
		return false;
	}


	private TickResult startBuild(ServerPlayer player, MinecraftNavigationWorld world, long nowEpochMs) {
		GridPosition feet = feet(player);
		boolean haveBlocks = TravelBuilder.blockSlot(player) >= 0;
		int climb = Double.isFinite(targetY) ? (int) Math.floor(targetY) - feet.y() : 0;
		TravelBuilder.Plan best = null, firstRefusal = null;
		TunnelRefusal toolRefusal = null;
		boolean shaft = routeLeg && climb>0 && Math.hypot(targetX-player.getX(),targetZ-player.getZ())<0.8D;
		boolean ascent = directAscent(player);
		if ((shaft || ascent) && !glanced) {
			glanced = true;
			lookYaw = player.getYRot();
			lookPitch = -90.0F;
			lookTicks = 0;
			phase = Phase.LOOK;
			return look(player, nowEpochMs);
		}
		if (ascent) {
			glanced = false;
			best = TravelBuilder.directPillar(world, states(world), feet);
			boolean mayPlace = mayModify.test(player, new BlockPos(feet.x(), feet.y(), feet.z()));
			// Where no pillar can stand, the guarded staircase still digs up, as it does for every other trip. Never drill straight up.
			if (stairsInstead(best, haveBlocks, mayPlace) && descent != null && digs < MAX_DIGS && !surfacedHere(player))
				return startDig(player, nowEpochMs);
			if (!best.possible()) return fail(player, "NO_ROUTE", "Cannot pillar up: " + best.refusal());
			if (!haveBlocks) return fail(player, "OUT_OF_BLOCKS", "No plain block to pillar up at " + cell(feet));
			if (!mayPlace)
				return fail(player, "NO_ROUTE", "Cannot build a pillar in the protected cell at " + cell(feet));
		}
		if (shaft) {
   if(failedLegs>=MAX_FAILED_LEGS) return fail(player,"NO_ROUTE","Remembered shaft could not be climbed"+(buildRefusal==null?"":": "+buildRefusal));
   // Blocked headroom under the route's own way up is mined first when nothing seen can pour or fall in.
   TravelBuilder.Plan headroom=TravelBuilder.shaftHeadroom(world,states(world),feet);
   if(headroom!=null && !headroom.possible()) return fail(player,"NO_ROUTE","Remembered shaft has blocked or unseen headroom above: "+headroom.refusal()+"; no new tunnel chosen");
   if(!haveBlocks) return fail(player,"OUT_OF_BLOCKS","Remembered shaft needs a plain carried block per level to pillar up"+offHotbarText(player));
   if(headroom!=null) {
    BlockPos over=new BlockPos(feet.x(),feet.y()+2,feet.z());
    BlockState known=world.stateAt(over);
    if(!mayModify.test(player,over)) return fail(player,"NO_ROUTE","Remembered shaft has protected headroom at "+cell(over));
    TravelBuilder.ToolRefusal tool=TravelBuilder.toolRefusal(player,known);
    if(tool!=null) return fail(player,tool.code(),"Remembered shaft headroom "+BuiltInRegistries.BLOCK.getKey(known.getBlock())+" at "+cell(over)+"; "+tool.facts());
   }
   best=headroom!=null?headroom:new TravelBuilder.Plan(TravelBuilder.Kind.PILLAR,Direction.NORTH,1,null,null);
  }
		if (best == null) for (Direction direction : directionsToward(player)) {
			TravelBuilder.Plan plan = TravelBuilder.decide(world, states(world), feet, direction, haveBlocks, climb);
			if (plan.possible() && plan.kind() == TravelBuilder.Kind.TUNNEL) {
				TunnelRefusal why = tunnelRefusal(player, world, feet, direction);
				if (why != null) {
					plan = TravelBuilder.Plan.refuse(direction, why.code(), why.message());
					if (why.toolProblem()) toolRefusal = why;
				}
			}
			if (plan.possible()) { best = plan; break; }
			if (!plan.possible() && firstRefusal == null) firstRefusal = plan;
		}
		if (best == null && firstRefusal != null && "unseen".equals(firstRefusal.refusalCode()) && !glanced) {
			// Glance down at the cells ahead before judging them.
			glanced = true;
			lookYaw = TravelBuilder.yaw(firstRefusal.direction());
			lookPitch = 40.0F;
			lookTicks = 0;
			phase = Phase.LOOK;
			return look(player, nowEpochMs);
		}
		glanced = false;
		if (best == null) {
			// A local tool stop, not global unreachability: both candidate headings were considered.
			if (toolRefusal != null) return fail(player, toolRefusal.code(), "A tunnel heading needs a usable tool: " + toolRefusal.message());
			// Building is blocked here: other seen legs may still lead on, so try those before stopping.
			buildRefusalCode = firstRefusal != null && "out-of-blocks".equals(firstRefusal.refusalCode()) ? "OUT_OF_BLOCKS" : "NO_ROUTE";
			buildRefusal = (firstRefusal == null ? "no direction toward the target can be walked or built" : firstRefusal.refusal())
					+ ("OUT_OF_BLOCKS".equals(buildRefusalCode) ? offHotbarText(player) : "");
			if (DEBUG) LOGGER.info("TRAVEL_BUILD_REFUSED at={} {}", cell(feet), buildRefusal);
			phase = Phase.PLAN;
			return TickResult.running(progress(player));
		}
		if (DEBUG) LOGGER.info("TRAVEL_BUILD at={} plan={} {} count={}", cell(feet), best.kind(), best.direction(), best.count());
		move = best;
		buildDirection = ascent ? null : best.direction();
		moveFeet = feet;
		moveTicks = 0;
		shaftSettle = shaft && best.kind() == TravelBuilder.Kind.CLEAR_UP ? 0 : -1;
		moveStage = 0;
		pillarDone = 0;
		centred = false;
		phase = Phase.BUILD;
		return buildTick(player, nowEpochMs);
	}

	/** The two horizontal directions closest to the bearing, nearest first (the second within 90 degrees). */
	private Direction[] directionsToward(ServerPlayer player) {
		double dx = targetX - player.getX(), dz = targetZ - player.getZ();
		Direction first = Math.abs(dx) >= Math.abs(dz) ? (dx >= 0 ? Direction.EAST : Direction.WEST) : (dz >= 0 ? Direction.SOUTH : Direction.NORTH);
		Direction second = Math.abs(dx) >= Math.abs(dz) ? (dz >= 0 ? Direction.SOUTH : Direction.NORTH) : (dx >= 0 ? Direction.EAST : Direction.WEST);
		return new Direction[] {first, second};
	}

	private record TunnelRefusal(String code, String message) {
		boolean toolProblem() { return "NO_TOOL".equals(code) || "TOOL_WORN".equals(code); }
	}

	static boolean handPassageEnabled() {
		return dev.agaminggod.mineagen.server.Switches.get("travel.handPassage");
	}

	// Without a pick, netherrack or basalt still breaks by hand (no drop): at most one two-high column per action call,
	// across every travel controller it ticks.
	private int handPassageSlot(ServerPlayer player, BlockState state, BlockPos base) {
		Object call = HandPassageCall.current();
		BlockPos used = call == null ? handPassageBase : HandPassageCall.column(call);
		if (!handPassageEnabled() || player.level().dimension() != Level.NETHER
				|| !(state.is(Blocks.NETHERRACK) || state.is(Blocks.BASALT))
				|| used != null && !used.equals(base)
				|| TravelBuilder.toolRefusal(player, state) == null) return -1;
		// An empty hand or a plain item, the held one first; never spend sword or armour durability on the passage.
		int held = player.getInventory().getSelectedSlot();
		if (held >= 0 && held < 9 && !player.getInventory().getItem(held).isDamageableItem()) return held;
		for (int slot = 0; slot < 9; slot++) {
			if (!player.getInventory().getItem(slot).isDamageableItem()) return slot;
		}
		return -1;
	}

	private void claimHandPassage(BlockPos base) {
		handPassageBase = base;
		Object call = HandPassageCall.current();
		if (call != null) HandPassageCall.claim(call, base);
	}

	private TunnelRefusal tunnelRefusal(ServerPlayer player, MinecraftNavigationWorld world, GridPosition feet, Direction direction) {
		BlockPos body = new BlockPos(feet.x() + direction.getStepX(), feet.y(), feet.z() + direction.getStepZ());
		for (BlockPos cell : new BlockPos[] {body.above(), body}) {
			BlockState state = player.level().getBlockState(cell);
			if (state.isAir() || state.getCollisionShape(player.level(), cell).isEmpty()) continue;
			BlockState known = world.stateAt(cell);
			if (known == null) return new TunnelRefusal("NO_ROUTE", "the wall at " + cell(cell) + " is unseen");
			String why = TravelBuilder.unmineable(known);
			if (why != null) return new TunnelRefusal("NO_ROUTE", "the wall at " + cell(cell) + " cannot be mined: " + why);
			if (TravelBuilder.seenLavaBeside(world, cell)) return new TunnelRefusal("NO_ROUTE", "seen lava is beside " + cell(cell) + ", so opening it lets the lava in");
			if (!mayModify.test(player, cell)) return new TunnelRefusal("NO_ROUTE", "the block at " + cell(cell) + " is protected");
			TravelBuilder.ToolRefusal tool = TravelBuilder.toolRefusal(player, known);
			if (tool != null && handPassageSlot(player, known, body) >= 0) continue;
			if (tool != null) return new TunnelRefusal(tool.code(), BuiltInRegistries.BLOCK.getKey(known.getBlock())
					+ " at " + cell(cell) + "; " + tool.facts());
			double[] ticks = TravelBuilder.mineTicks(player, known, known.getDestroySpeed(player.level(), cell));
			if (ticks[1] > TravelBuilder.maximumTunnelMineTicks(known)) {
				return new TunnelRefusal("NO_ROUTE", String.format(Locale.ROOT, "%s at %s takes %.1f s per block with the inventory's best tool%s",
						BuiltInRegistries.BLOCK.getKey(known.getBlock()), cell(cell), ticks[1] / 20.0D,
						ticks[1] <= TravelBuilder.maximumTunnelMineTicks(known) ? "; a better tool is in the main inventory (select_tool moves it)" : ""));
			}
		}
		return null;
	}

	private TickResult buildTick(ServerPlayer player, long nowEpochMs) {
		moveTicks++;
		TravelBuilder.Plan plan = move;
		// Bridging, filling and pillaring stand in the middle first; mining and putting out fire aim from anywhere in reach.
		boolean needsCentre = plan.kind() == TravelBuilder.Kind.BRIDGE || plan.kind() == TravelBuilder.Kind.FILL || plan.kind() == TravelBuilder.Kind.PILLAR;
		if (needsCentre && moveStage == 0 && !centred) {
			double dx = moveFeet.x() + 0.5D - player.getX(), dz = moveFeet.z() + 0.5D - player.getZ();
			if (dx * dx + dz * dz <= CENTRED * CENTRED && player.onGround()) {
				centred = true;
				moveTicks = 0;
			} else if (moveTicks > 40) {
				if (plan.direction() == Direction.UP) return moveFailed(player, "Cannot centre on the pillar at " + cell(moveFeet));
				centred = true;
				moveTicks = 0;
			} else {
				apply(player, new AgentInputStates.MotorTarget(player.getYRot(), player.getXRot(), true, false, false,
						(float) Math.toDegrees(Math.atan2(-dx, dz))), true, false, false, nowEpochMs);
				return TickResult.running(progress(player));
			}
		}
		TickResult result = switch (plan.kind()) {
			case STEP, CROSS -> stepTick(player, plan.direction(), nowEpochMs);
			case BRIDGE -> bridgeTick(player, plan.direction(), nowEpochMs);
			case FILL -> fillTick(player, plan.direction(), nowEpochMs);
			case PILLAR -> pillarTick(player, nowEpochMs);
			case TUNNEL -> tunnelTick(player, plan.direction(), nowEpochMs);
			case CLEAR_UP -> clearUpTick(player, nowEpochMs);
			case EXTINGUISH -> extinguishTick(player, plan.direction(), nowEpochMs);
		};
		if (result != null) return result;
		return TickResult.running(progress(player));
	}

	/** March on in the same line while the run lasts, then try seen legs again. */
	private TickResult moveDone(ServerPlayer player, long nowEpochMs) {
		if (retreatCode != null) return startWatch(player);
		// The keys stay held between chained moves: releasing them for a tick lifts the crouch at an edge.
		buildRun += marchedCells(moveFeet, feet(player));
		lastKind = move == null ? null : move.kind();
		move = null;
		// A run goes on only while its next cell is nearer the target; past the target's line it replans.
		if (!routeLeg && buildRun < BUILD_RUN && buildDirection != null && left(player.position().add(buildDirection.getStepX(), 0.0D, buildDirection.getStepZ())) < left(player.position())) {
			MinecraftNavigationWorld world = new MinecraftNavigationWorld(player.level(), player);
			TravelBuilder.Plan next = TravelBuilder.decide(world, states(world), feet(player), buildDirection, TravelBuilder.blockSlot(player) >= 0,
					Double.isFinite(targetY) ? (int) Math.floor(targetY) - feet(player).y() : 0);
			if (next.possible() && next.kind() == TravelBuilder.Kind.TUNNEL && tunnelRefusal(player, world, feet(player), buildDirection) != null) next = null;
			if (DEBUG) LOGGER.info("TRAVEL_BUILD_NEXT at={} plan={} {}", cell(feet(player)), next == null ? "-" : next.kind(), next == null ? "" : next.possible() ? next.direction() : next.refusal());
			if (next != null && !next.possible() && "unseen".equals(next.refusalCode()) && !glanced) {
				// Bridging faces backwards: look ahead along the line before judging the next cell.
				glanced = true;
				lookYaw = TravelBuilder.yaw(buildDirection);
				lookPitch = 40.0F;
				lookTicks = 0;
				phase = Phase.LOOK;
				return null;
			}
			if (next != null && next.possible()) {
				boolean chained = next.kind() == TravelBuilder.Kind.BRIDGE && move == null && lastKind == TravelBuilder.Kind.BRIDGE;
				move = next;
				moveFeet = feet(player);
				moveTicks = 0;
				moveStage = 0;
				pillarDone = 0;
				centred = chained;
				return null;
			}
		}
		// Keep crouch held while magma touches the feet: releasing it for one tick lets the magma burn.
		if (onMagma(player)) apply(player, new AgentInputStates.MotorTarget(player.getYRot(), player.getXRot(), false, false, false), true, false, false, nowEpochMs);
		else releaseInput(player);
		buildRun = 0;
		buildDirection = null;
		failedLegs = 0;
		// No looks after a build run (the march itself shows more), and refused legs stay refused.
		buildRefusal = null;
		phase = Phase.PLAN;
		return null;
	}

	private TickResult moveFailed(ServerPlayer player, String why) {
		releaseInput(player);
		if (DEBUG) LOGGER.info("TRAVEL_MOVE_FAILED {}", why);
		buildRefusalCode = "BUILD_FAILED";
		buildRefusal = why;
		failedLegs++;
		looks = 0;
		phase = Phase.PLAN;
		return TickResult.running(progress(player));
	}

	/**
	 * When seen lava will flow into the body's own cell next, step out of its way (back the way it came if clear) and hand
	 * the trip back: a body already standing where a flow arrives must leave it.
	 */
	private TickResult lavaGuard(ServerPlayer player, long nowEpochMs) {
		if (retreatCode != null && phase != Phase.WATCH || !player.onGround()) return null;
		MinecraftNavigationWorld world = new MinecraftNavigationWorld(player.level(), player);
		GridPosition here = feet(player);
		if (!world.lavaFillsNext(here)) return null;
		hop.cancel(player);
		if (leg != null) { leg.cancel(player); leg = null; }
		dropWay(player);
		if (retreatCode != null) {
			if (++retreats > MAX_RETREATS) return fail(player, retreatCode, retreatWhy + "; the lava kept coming after " + MAX_RETREATS + " retreats");
			return retreat(player, nowEpochMs, retreatCode, retreatWhy);
		}
		return retreat(player, nowEpochMs, "LAVA_INCOMING", "Seen lava was flowing into " + cell(here));
	}

	/** Stand crouched and watch for 3 s after backing away; the lava guard backs off again if the flow still comes. */
	private TickResult startWatch(ServerPlayer player) {
		releaseInput(player);
		watchTicks = 0;
		phase = Phase.WATCH;
		return TickResult.running(progress(player));
	}

	private TickResult watchTick(ServerPlayer player, long nowEpochMs) {
		if (++watchTicks >= RETREAT_WATCH_TICKS) return fail(player, retreatCode, retreatWhy + "; backed out to " + cell(feet(player)) + " and the flow stopped short of it");
		apply(player, new AgentInputStates.MotorTarget(player.getYRot(), player.getXRot(), false, false, false), true, false, false, nowEpochMs);
		return TickResult.running(progress(player));
	}

	/**
	 * Back up to eight cells the way the march came (Nether lava runs seven blocks, slower than a walk), else to a clear
	 * neighbouring cell; then the trip ends with {@code code}.
	 */
	private TickResult retreat(ServerPlayer player, long nowEpochMs, String code, String why) {
		MinecraftNavigationWorld world = new MinecraftNavigationWorld(player.level(), player);
		GridPosition here = feet(player);
		retreatCode = code;
		retreatWhy = why;
		GridPosition behind = trailBack(world, here);
		if (behind != null) {
			if (DEBUG) LOGGER.info("TRAVEL_LAVA_RETREAT from={} to={} (trail)", cell(here), cell(behind));
			releaseInput(player);
			startLeg(player, behind, nowEpochMs, RETREAT_TOLERANCE);
			legFinal = true;
			return leg(player, nowEpochMs);
		}
		Direction back = buildDirection != null ? buildDirection.getOpposite() : awayFromLava(world, here);
		if (back != null) {
			for (int distance = RETREAT_CELLS; distance >= 1; distance--) {
				GridPosition cell = here.offset(back.getStepX() * distance, 0, back.getStepZ() * distance);
				if (world.isStandable(cell) && !world.lavaFillsNext(cell) && world.exposureCost(cell) == 0) {
					if (DEBUG) LOGGER.info("TRAVEL_LAVA_RETREAT from={} to={}", cell(here), cell(cell));
					releaseInput(player);
					startLeg(player, cell, nowEpochMs, RETREAT_TOLERANCE);
					legFinal = true;
					return leg(player, nowEpochMs);
				}
			}
		}
		return retreatToNeighbour(player, world, here, nowEpochMs);
	}

	/** A dry standing cell up to {@link #RETREAT_CELLS} back, or older dry ground when those border lava; null if none. */
	private GridPosition trailBack(MinecraftNavigationWorld world, GridPosition here) {
		return retreatAlong(new java.util.ArrayList<>(trail), here,
				cell -> world.isStandable(cell) && !world.lavaFillsNext(cell) && world.exposureCost(cell) == 0);
	}

	static GridPosition retreatAlong(java.util.List<GridPosition> walked, GridPosition here,
			java.util.function.Predicate<GridPosition> safe) {
		int from = walked.lastIndexOf(here);
		if (from < 0) from = walked.size();
		int preferred = Math.max(0, from - RETREAT_CELLS);
		for (int index = preferred; index <= from - 2; index++) if (safe.test(walked.get(index))) return walked.get(index);
		for (int index = preferred - 1; index >= 0; index--) if (safe.test(walked.get(index))) return walked.get(index);
		return null;
	}

	/** The horizontal direction away from seen lava beside the feet or head (or one step down beside them), or null. */
	private static Direction awayFromLava(MinecraftNavigationWorld world, GridPosition here) {
		for (Direction side : Direction.Plane.HORIZONTAL) {
			for (int dy = -1; dy <= 1; dy++) {
				BlockState state = world.stateAt(new BlockPos(here.x() + side.getStepX(), here.y() + dy, here.z() + side.getStepZ()));
				if (TravelBuilder.lava(state)) return side.getOpposite();
			}
		}
		return null;
	}

	private TickResult retreatToNeighbour(ServerPlayer player, MinecraftNavigationWorld world, GridPosition here, long nowEpochMs) {
		GridPosition best = null;
		Direction bestDirection = null;
		int bestRise = 0;
		double bestScore = Double.POSITIVE_INFINITY;
		for (Direction side : Direction.Plane.HORIZONTAL) {
			for (int rise : new int[] {0, -1, 1}) {
				GridPosition next = here.offset(side.getStepX(), rise, side.getStepZ());
				if (!world.isStandable(next) || world.lavaFillsNext(next)) continue;
				if (rise == 1 && !world.isBodyClear(here.above(2))) continue;
				double score = (buildDirection != null && side == buildDirection.getOpposite() ? 0.0D : 1.0D) + world.exposureCost(next) / 100.0D + Math.abs(rise) * 0.5D;
				if (score < bestScore) { bestScore = score; best = next; bestDirection = side; bestRise = rise; }
				break;
			}
		}
		if (best == null) return fail(player, retreatCode, retreatWhy + "; no seen standing cell beside it is clear of the lava");
		if (DEBUG) LOGGER.info("TRAVEL_LAVA_RETREAT from={} to={}", cell(here), cell(best));
		retreatFrom = here;
		move = new TravelBuilder.Plan(TravelBuilder.Kind.STEP, bestDirection, bestRise, null, null);
		moveFeet = here;
		moveTicks = 0;
		moveStage = 0;
		phase = Phase.BUILD;
		return null;
	}

	/**
	 * Walk one cell along the line (a step up is jumped). A level step starting off-centre beside a drop sneaks; one on the
	 * centreline walks at full pace, since sneaking every step of a one-wide bridge is three times slower.
	 */
	private TickResult stepTick(ServerPlayer player, Direction direction, long nowEpochMs) {
		if (moveTicks == 1) {
			stepSpan = 1;
			if (move.kind() == TravelBuilder.Kind.STEP && move.count() == 0) {
				MinecraftNavigationWorld seen = new MinecraftNavigationWorld(player.level(), player);
				for (int span = 1; span <= 10; span++) {
					GridPosition at = moveFeet.offset(direction.getStepX() * span, 0, direction.getStepZ() * span);
					if (!seen.isStandable(at) || seen.exposureCost(at) > 0 || edgeBeside(seen, at)) break;
					stepSpan = span;
				}
				// Stop level with the target: past it the plan turns back and the body paces under a drop it should pillar up.
				int axisLeft = direction.getStepX() != 0
					? (Mth.floor(targetX) - moveFeet.x()) * direction.getStepX()
					: (Mth.floor(targetZ) - moveFeet.z()) * direction.getStepZ();
				if (axisLeft >= 1 && stepSpan > axisLeft) {
					if (DEBUG) LOGGER.info("TRAVEL_STEP_CAP {} span {} -> {} at the target's {}", direction, stepSpan, axisLeft, direction.getStepX() != 0 ? "x" : "z");
					stepSpan = axisLeft;
				}
			}
		}
		GridPosition goal = moveFeet.offset(direction.getStepX() * stepSpan, move.count(), direction.getStepZ() * stepSpan);
		if (move.count() < 0) {
			// Sneaking at a down-step lip never leaves the old support; ordinary navigation owns the guarded drop instead.
			legFinal = true;
			startLeg(player, goal, nowEpochMs);
			return leg(player, nowEpochMs);
		}
		double dx = goal.x() + 0.5D - player.getX(), dz = goal.z() + 0.5D - player.getZ();
		// Done on the goal's column within a block of its height: soul sand, slabs or a stale cell can put the feet a level off.
		if (stepArrived(player.position(), feet(player), goal, player.onGround())) {
			if (pace.letGo(player)) apply(player, new AgentInputStates.MotorTarget(player.getYRot(), player.getXRot(), false, false, false), stepSneak, false, false, nowEpochMs);
			return moveDone(player, nowEpochMs);
		}
		if (moveTicks > 80) return moveFailed(player, "Could not step onto " + cell(goal));
		if (moveTicks == 1) {
			MinecraftNavigationWorld world = new MinecraftNavigationWorld(player.level(), player);
			double lateral = direction.getStepX() != 0 ? player.getZ() - (moveFeet.z() + 0.5D) : player.getX() - (moveFeet.x() + 0.5D);
			GridPosition past = goal.offset(direction.getStepX(), 0, direction.getStepZ());
			boolean wallRunout = world.cellAt(past) == WalkabilityView.Cell.SAFE_SUPPORT
					|| world.cellAt(past.offset(0, 1, 0)) == WalkabilityView.Cell.SAFE_SUPPORT;
			stepSneak = move.kind() == TravelBuilder.Kind.CROSS
					|| move.count() == 0 && Math.abs(lateral) > STEP_LINE && (edgeBeside(world, moveFeet) || edgeBeside(world, goal))
					|| !world.isStandable(past) && !wallRunout || world.exposureCost(past) > 0;
			pace.walksTo(TunnelPace.enabled() && tunnelGoesOn(player, world, goal, direction) ? new BlockPos(past.x(), past.y() + 1, past.z()) : null);
		}
		BlockPos ahead = pace.mineAhead(player, mayModify), flooded = pace.flooded(player);
		if (flooded != null) {
			// As in a tunnel step: lava is plugged with a block first, else the body backs off.
			if (LavaStep.lava(player.level().getBlockState(flooded))) {
				Boolean plugged = plugLava(player, flooded, nowEpochMs);
				if (plugged == null) return null;
				if (plugged) return fail(player, "TUNNEL_LAVA_PLUGGED", "Lava flowed into the opened tunnel at " + cell(flooded)
						+ "; plugged it with a block and did not go on this way");
			} else {
				TickResult through = throughWater(player, nowEpochMs);
				if (through != null) return through;
			}
			releaseInput(player);
			return retreat(player, nowEpochMs, "TUNNEL_FLOODED", "Fluid flowed into the opened tunnel at " + cell(flooded) + "; not entered");
		}
		if (pace.lavaBehind(player)) {
			// The step ends in the cell the body is in; the move after it is judged from there with the lava in view.
			stepSpan = Math.clamp(marchedCells(moveFeet, feet(player)), 1, stepSpan);
			pace.walksTo(null);
			goal = moveFeet.offset(direction.getStepX() * stepSpan, 0, direction.getStepZ() * stepSpan);
			dx = goal.x() + 0.5D - player.getX();
			dz = goal.z() + 0.5D - player.getZ();
		}
		if (ahead != null) {
			float[] look = TravelBuilder.lookAt(player.getEyePosition(), TravelBuilder.miningAim(player.getEyePosition(), ahead));
			apply(player, new AgentInputStates.MotorTarget(look[0], look[1], true, false, stepSpan >= 4 && dx * dx + dz * dz > 4.0D && !stepSneak
					&& player.getFoodData().getFoodLevel() > SPRINT_FOOD, (float) Math.toDegrees(Math.atan2(-dx, dz))), stepSneak, pace.press(player, ahead), false, nowEpochMs);
			return null;
		}
		float yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
		boolean jump = goal.y() > moveFeet.y() && player.onGround() && dx * dx + dz * dz < 1.44D && feet(player).y() < goal.y();
		apply(player, new AgentInputStates.MotorTarget(yaw, 30.0F, true, jump, stepSpan >= 4 && dx * dx + dz * dz > 4.0D && !stepSneak && player.getFoodData().getFoodLevel() > SPRINT_FOOD), stepSneak, false, false, nowEpochMs);
		return null;
	}

	/** Whether this level run is still a tunnel past {@code goal}, by the same questions {@link #moveDone} asks on arrival there. */
	private boolean tunnelGoesOn(ServerPlayer player, MinecraftNavigationWorld world, GridPosition goal, Direction direction) {
		if (move.kind() != TravelBuilder.Kind.STEP || move.count() != 0 || routeLeg || retreatCode != null || direction != buildDirection
				|| buildRun + marchedCells(moveFeet, goal) >= BUILD_RUN) return false;
		Vec3 there = new Vec3(goal.x() + 0.5D, player.getY(), goal.z() + 0.5D);
		// The trip ends on the way there once it counts as arrived: nothing past that is touched.
		if (left(there) <= tolerance && (!Double.isFinite(targetY) || Math.abs(goal.y() - targetY) <= heightTolerance())) return false;
		if (left(there.add(direction.getStepX(), 0.0D, direction.getStepZ())) >= left(there)) return false;
		TravelBuilder.Plan next = TravelBuilder.decide(world, states(world), goal, direction, TravelBuilder.blockSlot(player) >= 0,
				Double.isFinite(targetY) ? (int) Math.floor(targetY) - goal.y() : 0);
		return next.possible() && next.kind() == TravelBuilder.Kind.TUNNEL && tunnelRefusal(player, world, goal, direction) == null;
	}

	/** A batched step spends its actual cells; a stationary mining or fire-clearing move spends none. */
	static int marchedCells(GridPosition from, GridPosition to) {
		return Math.max(Math.abs(to.x() - from.x()), Math.max(Math.abs(to.y() - from.y()), Math.abs(to.z() - from.z())));
	}

	static boolean stepArrived(Vec3 position, GridPosition support, GridPosition goal, boolean onGround) {
		double dx = goal.x() + 0.5D - position.x, dz = goal.z() + 0.5D - position.z;
		return onGround && support.x() == goal.x() && support.z() == goal.z()
				&& Math.abs(support.y() - goal.y()) <= 1 && dx * dx + dz * dz < 0.09D;
	}

	/** An open cell with no seen support (a drop, or unseen ground) beside this standing cell. */
	static boolean edgeBeside(WalkabilityView world, GridPosition cell) {
		for (Direction side : Direction.Plane.HORIZONTAL) {
			GridPosition next = cell.offset(side.getStepX(), 0, side.getStepZ());
			if (world.isBodyClear(next) && world.cellAt(next.below()) != WalkabilityView.Cell.SAFE_SUPPORT) return true;
			if (world.cellAt(next) == WalkabilityView.Cell.UNLOADED) return true;
		}
		return false;
	}

	/**
	 * Sneak-bridging: face back along the bridge, back to the lip (sneak holds the body), click the block onto the outer
	 * face, then step onto it. Stage 0 selects the block, 1 backs to the edge and places, 2 steps onto it.
	 */
	private TickResult bridgeTick(ServerPlayer player, Direction direction, long nowEpochMs) {
		BlockPos support = new BlockPos(moveFeet.x(), moveFeet.y() - 1, moveFeet.z());
		BlockPos placed = support.relative(direction);
		if (moveStage == 0) {
			int slot = TravelBuilder.blockSlot(player);
			if (slot < 0) return fail(player, "OUT_OF_BLOCKS", "No plain block left on the hotbar to bridge " + cell(placed) + offHotbarText(player));
			if (!mayModify.test(player, placed)) return moveFailed(player, "Placing at " + cell(placed) + " is protected");
			digSlot.switching(player.getInventory());
			slot = select(player, slot, nowEpochMs, true);
			if (player.getInventory().getSelectedSlot() == slot) {
				moveStage = 1;
				bridgeAttachment = bridgeAttachment(player, placed);
				float[] view = bridgeAttachment == null ? new float[] {TravelBuilder.yaw(direction.getOpposite()), bridgePitch()}
						: TravelBuilder.lookAt(player.getEyePosition(), bridgeAttachment.getLocation());
				bridgeViewYaw = view[0]; bridgeViewPitch = view[1];
			}
			return null;
		}
		float back = TravelBuilder.yaw(direction.getOpposite());
		if (moveStage == 1) {
			if (solid(player, placed)) { moveStage = 2; return null; }
			if (moveTicks > 120) return moveFailed(player, "Could not reach a view of the side of " + cell(support) + " to bridge " + cell(placed));
			BlockHitResult hit = TravelBuilder.crosshair(player);
			if (bridgeAttachment != null) {
				// A visible wall beside the gap takes the block without turning away from the tunnel just mined.
				boolean onFace = hit != null && hit.getBlockPos().equals(bridgeAttachment.getBlockPos())
						&& hit.getDirection() == bridgeAttachment.getDirection();
				if (onFace && player.onGround() && !player.getBoundingBox().intersects(new AABB(placed))) {
					click(player, hit);
					if (solid(player, placed)) { bridged++; moveStage = 2; }
				}
				apply(player, new AgentInputStates.MotorTarget(bridgeViewYaw, bridgeViewPitch, false, false, false), true, false, false, nowEpochMs);
				return null;
			}
			boolean onFace = hit != null && hit.getBlockPos().equals(support) && hit.getDirection() == direction;
			if (onFace && player.onGround() && !player.getBoundingBox().intersects(new AABB(placed))) {
				click(player, hit);
				if (solid(player, placed)) { bridged++; moveStage = 2; }
				apply(player, new AgentInputStates.MotorTarget(back, bridgePitch(), false, false, false), true, false, false, nowEpochMs);
				return null;
			}
			// Back toward the middle of the gap cell (which corrects sideways drift), view down onto the edge.
			double gx = moveFeet.x() + 0.5D + direction.getStepX() - player.getX(), gz = moveFeet.z() + 0.5D + direction.getStepZ() - player.getZ();
			double alongSupport = (player.getX() - moveFeet.x() - 0.5D) * direction.getStepX()
					+ (player.getZ() - moveFeet.z() - 0.5D) * direction.getStepZ();
			// Walk the supported centre, then sneak before the lip; the brink guard still owns lethal edges.
			apply(player, new AgentInputStates.MotorTarget(back, bridgePitch(), true, false, false, (float) Math.toDegrees(Math.atan2(-gx, gz))), alongSupport >= 0.25D, false, false, nowEpochMs);
			return null;
		}
		// Walk onto the placed block's centre; only an overshoot needs sneak (the next placement sneaks before its lip).
		GridPosition onto = moveFeet.offset(direction.getStepX(), 0, direction.getStepZ());
		double dx = onto.x() + 0.5D - player.getX(), dz = onto.z() + 0.5D - player.getZ();
		double along = -(dx * direction.getStepX() + dz * direction.getStepZ());
		if (along > -0.15D && player.onGround() && feet(player).equals(onto)) return moveDone(player, nowEpochMs);
		if (moveTicks > 200) return moveFailed(player, "Could not step onto the bridge block at " + cell(placed));
		apply(player, new AgentInputStates.MotorTarget(bridgeViewYaw, bridgeViewPitch, true, false, false, (float) Math.toDegrees(Math.atan2(-dx, dz))), along > 0.0D, false, false, nowEpochMs);
		return null;
	}

	/** A remembered full face beside the gap, still directly visible and within vanilla placement reach. */
	private BlockHitResult bridgeAttachment(ServerPlayer player, BlockPos placed) {
		MinecraftNavigationWorld seen = new MinecraftNavigationWorld(player.level(), player);
		Vec3 eye = player.getEyePosition();
		BlockHitResult best = null;
		double bestTurn = Double.POSITIVE_INFINITY;
		for (Direction side : Direction.Plane.HORIZONTAL) {
			BlockPos anchor = placed.relative(side);
			BlockState state = seen.stateAt(anchor);
			if (state == null || !state.isCollisionShapeFullBlock(player.level(), anchor)) continue;
			Direction face = side.getOpposite();
			Vec3 normal = new Vec3(face.getStepX(), face.getStepY(), face.getStepZ());
			Vec3 point = Vec3.atCenterOf(anchor).add(normal.scale(0.5D));
			if (eye.distanceTo(point) > player.blockInteractionRange()) continue;
			BlockHitResult hit = player.level().clip(new ClipContext(eye, point.subtract(normal.scale(0.01D)),
					ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player));
			if (hit.getType() != HitResult.Type.BLOCK || !hit.getBlockPos().equals(anchor) || hit.getDirection() != face) continue;
			float[] look = TravelBuilder.lookAt(eye, point);
			double turn = Math.abs(AgentInputStates.shortestAngleDelta(player.getYRot(), look[0])) + Math.abs(player.getXRot() - look[1]);
			if (turn < bestTurn) { best = hit; bestTurn = turn; }
		}
		return best;
	}

	/** Fill a one-deep hole ahead from its edge, crouched, then step on. Stage 0 selects the block, 1 places, 2 steps on. */
	private TickResult fillTick(ServerPlayer player, Direction direction, long nowEpochMs) {
		BlockPos hole = new BlockPos(moveFeet.x() + direction.getStepX(), moveFeet.y() - 1, moveFeet.z() + direction.getStepZ());
		if (moveStage == 0) {
			int slot = TravelBuilder.blockSlot(player);
			if (slot < 0) return fail(player, "OUT_OF_BLOCKS", "No plain block left on the hotbar to fill " + cell(hole) + offHotbarText(player));
			if (!mayModify.test(player, hole)) return moveFailed(player, "Placing at " + cell(hole) + " is protected");
			digSlot.switching(player.getInventory());
			slot = select(player, slot, nowEpochMs, true);
			if (player.getInventory().getSelectedSlot() == slot) moveStage = 1;
			return null;
		}
		if (moveStage == 1) {
			if (solid(player, hole)) { moveStage = 2; return null; }
			if (moveTicks > 100) return moveFailed(player, "Could not place a block into the hole at " + cell(hole));
			float[] look = TravelBuilder.lookAt(player.getEyePosition(), new Vec3(hole.getX() + 0.5D, hole.getY() + 0.02D, hole.getZ() + 0.5D));
			boolean overlaps = player.getBoundingBox().intersects(new AABB(hole));
			BlockHitResult hit = TravelBuilder.crosshair(player);
			if (!overlaps && hit != null && hit.getBlockPos().equals(hole.below()) && hit.getDirection() == Direction.UP && player.onGround()) {
				click(player, hit);
				if (solid(player, hole)) { bridged++; moveStage = 2; }
			}
			// Back off the hole's edge while the body still dips into it; otherwise hold still and aim.
			apply(player, new AgentInputStates.MotorTarget(look[0], look[1], overlaps, false, false,
					overlaps ? TravelBuilder.yaw(direction.getOpposite()) : Float.NaN), true, false, false, nowEpochMs);
			return null;
		}
		move = new TravelBuilder.Plan(TravelBuilder.Kind.STEP, direction, 0, null, null);
		moveTicks = 0;
		return null;
	}

	/** Steep enough that the view from past the edge meets the side face below the feet. */
	private static float bridgePitch() {
		return 81.0F;
	}

	/** Look straight down, jump, and place under the feet at the top of the jump. */
	private TickResult pillarTick(ServerPlayer player, long nowEpochMs) {
		if (move.direction() == Direction.UP && moveTicks > 60)
			return moveFailed(player, "Could not pillar up at " + cell(moveFeet));
		GridPosition current = feet(player);
		if (moveStage == 0) {
			int slot = TravelBuilder.blockSlot(player);
			if (slot < 0) return fail(player, "OUT_OF_BLOCKS", "No plain block left on the hotbar to pillar at " + cell(current) + offHotbarText(player));
			digSlot.switching(player.getInventory());
			slot = select(player, slot, nowEpochMs, true);
			if (player.getInventory().getSelectedSlot() == slot && player.onGround()) {
				moveStage = 1;
				moveFeet = current;
				moveTicks = 0;
			}
			return null;
		}
		if (moveTicks > 60) return moveFailed(player, "Could not pillar up at " + cell(moveFeet));
		BlockPos cellBelow = new BlockPos(moveFeet.x(), moveFeet.y(), moveFeet.z());
		if (solid(player, cellBelow) && player.onGround() && current.y() > moveFeet.y()) {
			if (++pillarDone >= move.count()) return moveDone(player, nowEpochMs);
			moveStage = 0;
			return null;
		}
		if (player.onGround() && current.y() == moveFeet.y()) {
			// Jump only with the centre over the block underfoot: a jump from a lip lands on nothing.
			BlockPos under = BlockPos.containing(player.getX(), moveFeet.y() - 1, player.getZ());
			if (player.level().getBlockState(under).getCollisionShape(player.level(), under).isEmpty()) {
				double dx = moveFeet.x() + 0.5D - player.getX(), dz = moveFeet.z() + 0.5D - player.getZ();
				apply(player, new AgentInputStates.MotorTarget(player.getYRot(), 90.0F, true, false, false,
						(float) Math.toDegrees(Math.atan2(-dx, dz))), true, false, false, nowEpochMs);
				return null;
			}
		}
		boolean high = player.getY() >= moveFeet.y() + 1.0D + 1.0E-3D;
		BlockHitResult hit = TravelBuilder.crosshair(player);
		if (high && move.direction() == Direction.UP && player.level().getBlockState(cellBelow).is(Blocks.TALL_GRASS)) {
			// The top half intercepts placement one block too high. A single vanilla punch cannot carry on into the floor.
			var level = player.level();
			var seen = new MinecraftNavigationWorld(level, player);
			if (current.x() == moveFeet.x() && current.z() == moveFeet.z() && TravelBuilder.buildingBlock(player.getMainHandItem())
					&& TravelBuilder.canClearPillarGrass(seen, states(seen), moveFeet, hit, at -> mayModify.test(player, at)
							&& level.mayInteract(player, at) && !level.getServer().isUnderSpawnProtection(level, at, player)
							&& !player.blockActionRestricted(level, at, player.gameMode.getGameModeForPlayer())
							&& level.getBlockState(at) == seen.stateAt(at))
					&& Tracer.rayTrace(player, 1.0F, player.blockInteractionRange(), false) instanceof BlockHitResult aim
					&& aim.getType() == HitResult.Type.BLOCK && aim.getBlockPos().equals(hit.getBlockPos())) {
				player.gameMode.handleBlockBreakAction(hit.getBlockPos(), ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK,
						hit.getDirection(), level.getMaxY(), 0);
				ArmSwing.attack(player, InteractionHand.MAIN_HAND);
				if (!level.getBlockState(cellBelow).isAir() || !level.getBlockState(cellBelow.above()).isAir())
					return fail(player, "BUILD_FAILED", "Could not clear tall grass at " + cell(moveFeet));
			}
			// Reacquire the crosshair on a later tick. Short replaceable cover can take the placement itself.
		} else if (high && hit != null && hit.getDirection() == Direction.UP
				&& new BlockPlaceContext(player, InteractionHand.MAIN_HAND, player.getMainHandItem(), hit).getClickedPos().equals(cellBelow)
				&& mayModify.test(player, cellBelow) && TravelBuilder.click(player, hit, cellBelow) && solid(player, cellBelow)) {
			// Arrival is checked before the next grounded tick. Count the verified placement, including the last one.
			work++;
			pillared++;
		}
		apply(player, new AgentInputStates.MotorTarget(player.getYRot(), 90.0F, false, player.onGround() && player.getXRot() > 85.0F, false), true, false, false, nowEpochMs);
		return null;
	}

	/** Mine a short visible run within vanilla reach, then watch every opening before walking into the batch. */
	private TickResult tunnelTick(ServerPlayer player, Direction direction, long nowEpochMs) {
		if (moveTicks == 1) { tunnelWatch = 0; tunnelReach = 1; tunnelDug.clear(); besideTicks = 0; }
		BlockPos body = new BlockPos(moveFeet.x() + direction.getStepX(), moveFeet.y(), moveFeet.z() + direction.getStepZ());
		BlockPos target = null;
		GridPosition diggingCell = moveFeet.offset(direction.getStepX(), 0, direction.getStepZ());
		MinecraftNavigationWorld world = new MinecraftNavigationWorld(player.level(), player);
		// Head row first, then the feet row near to far, so the crosshair stays near one height.
		int headReach = 0, handSlot = -1;
		tunnelReach = 0;
		choose: for (int row : new int[] {1, 0}) {
			for (int distance = 1; distance <= (row == 1 ? 4 : headReach); distance++) {
				BlockPos nextBody = body.relative(direction, distance - 1), cell = nextBody.above(row);
				BlockState known = world.stateAt(cell);
				if (known == null) break;
				if (!player.level().getBlockState(cell).getFluidState().isEmpty()) {
					// Lava pouring into the cut is plugged with a block, as a player does, before backing off.
					if (LavaStep.lava(player.level().getBlockState(cell))) {
						// The nearest lava cell is plugged first; the travel ends plugged only when every one of those cells is dry.
						java.util.function.Predicate<BlockPos> isLava = at -> LavaStep.lava(player.level().getBlockState(at));
						BlockPos cutFeet = new BlockPos(moveFeet.x(), moveFeet.y(), moveFeet.z());
						BlockPos nearest = lavaToPlug(isLava, player.getBoundingBox(), cutFeet, direction);
						Boolean plugged = plugLava(player, nearest == null ? cell : nearest, nowEpochMs);
						if (plugged == null) return null;
						if (plugged && lavaToPlug(isLava, player.getBoundingBox(), cutFeet, direction) == null)
							return fail(player, "TUNNEL_LAVA_PLUGGED", "Lava flowed into the opened tunnel at " + cell(cell)
									+ "; plugged it with a block and did not go on this way");
					}
					TickResult through = LavaStep.lava(player.level().getBlockState(cell)) ? null : throughWater(player, nowEpochMs);
					if (through != null) return through;
					return retreat(player, nowEpochMs, "TUNNEL_FLOODED", "Fluid flowed into the opened tunnel at " + cell(cell) + "; not entered");
				}
				if (!known.getCollisionShape(player.level(), cell).isEmpty()) {
					if (TravelBuilder.unmineable(known) != null || TravelBuilder.seenLavaBeside(world, cell)
							|| !mayModify.test(player, cell) || player.getEyePosition().distanceTo(Vec3.atCenterOf(cell)) > 4.5D) break;
					if (TravelBuilder.mineTicks(player, known, known.getDestroySpeed(player.level(), cell))[1] > TravelBuilder.maximumTunnelMineTicks(known)) {
						if (distance != 1 || (handSlot = handPassageSlot(player, known, body)) < 0) break;
					}
					target = cell;
					diggingCell = moveFeet.offset(direction.getStepX() * distance, 0, direction.getStepZ() * distance);
					break choose;
				}
				if (row == 1) headReach = distance;
				else tunnelReach = distance;
			}
		}
		if (target == null) {
			// The watch window follows the last mining input in the batch; no freshly mined cell is entered while it runs.
			// A closed-in cut still gets one tick: the attack key comes up before anything stands in the crosshair behind it.
			int watch = TunnelPace.enabled() && TunnelPace.closedIn(player, body.relative(direction.getOpposite()), direction, tunnelReach) ? 1 : TUNNEL_WATCH_TICKS;
			if (tunnelWatch++ < watch) {
				BlockPos end = body.relative(direction, Math.max(0, tunnelReach - 1));
				float[] into = TravelBuilder.lookAt(player.getEyePosition(), Vec3.atCenterOf(end).add(direction.getStepX() * 0.5D, 0, direction.getStepZ() * 0.5D));
				apply(player, new AgentInputStates.MotorTarget(into[0], into[1], false, false, false), true, false, false, nowEpochMs);
				return null;
			}
			tunnelWatch = 0;
			for (GridPosition dug : tunnelDug) {
				BlockState foot = world.stateAt(new BlockPos(dug.x(), dug.y(), dug.z()));
				if (foot != null && foot.isAir()) tunnelled++;
			}
			dev.agaminggod.mineagen.server.perception.RouteMemory.of(player).mark(player, "mined tunnel: pickaxe if obstructed on return");
			return moveDone(player, nowEpochMs);
		}
		tunnelWatch = 0;
		tunnelDug.add(diggingCell);
		BlockState state = player.level().getBlockState(target);
		int slot = handSlot >= 0 ? handSlot : TravelBuilder.toolSlot(player, state);
		if ((!toolBeforeOre() || player.getInventory().getSelectedSlot() == slot) && dev.agaminggod.mineagen.server.runtime.TargetSightline.block(player.level(), net.minecraft.world.phys.shapes.CollisionContext.of(player),
				player.getEyePosition(), target, player.blockInteractionRange(), null) != null) {
			String harvestStop = dev.agaminggod.mineagen.server.runtime.OreHarvestFacts.stopReason(player, state, target);
			if (harvestStop != null) return fail(player, "ORE_TOOL_REQUIRED", harvestStop);
		}
		if (player.getInventory().getSelectedSlot() != slot) {
			digSlot.switching(player.getInventory());
			select(player, slot, nowEpochMs);
			return null;
		}
		int limit = handSlot >= 0 ? HAND_PASSAGE_TICKS : TravelBuilder.MAX_MINE_TICKS;
		float perTick = state.getDestroyProgress(player, player.level(), target);
		if (perTick <= 0.0F || 1.0F / perTick > limit) {
			return moveFailed(player, "Mining " + BuiltInRegistries.BLOCK.getKey(state.getBlock()) + " at " + cell(target) + " would take over " + limit / 20 + " s with the inventory's best tool");
		}
		if (moveTicks > 400) return moveFailed(player, "Could not mine through " + cell(target));
		// Aim near eye height on the visible block face, rather than swinging to each block's centre.
		float[] look = TravelBuilder.lookAt(player.getEyePosition(), TravelBuilder.miningAim(player.getEyePosition(), target));
		BlockHitResult hit = TravelBuilder.crosshair(player);
		boolean aimed = hit != null && hit.getBlockPos().equals(target);
		if (aimed && handSlot >= 0) claimHandPassage(body);
		if (aimed) work++;
		apply(player, new AgentInputStates.MotorTarget(look[0], look[1], false, false, false), true, aimed, false, nowEpochMs);
		return null;
	}

	/** travel.cutBamboo after a stall: stalks broken per trip, ticks per stalk, reach ahead. */
	static final int MAX_BAMBOO_CUTS = 24;
	static final int CUT_TICKS_PER_STALK = 60;
	static final double BAMBOO_REACH = 3.0D;

	/**
	 * Bamboo stalks the body would walk into next, up to {@link #BAMBOO_REACH} ahead and a body's width either side: each
	 * stalk's lowest piece in reach, so the whole stalk drops and no stub is left for the planner.
	 */
	private List<BlockPos> bambooInWay(ServerPlayer player) {
		Vec3 at = player.position();
		double toX = leg != null && legTarget != null ? legTarget.x() + 0.5D : targetX, toZ = leg != null && legTarget != null ? legTarget.z() + 0.5D : targetZ;
		double dx = toX - at.x, dz = toZ - at.z, length = Math.hypot(dx, dz);
		if (length < 1.0E-3D) return List.of();
		double ux = dx / length, uz = dz / length;
		int feetY = feet(player).y();
		java.util.LinkedHashMap<Long, BlockPos> stalks = new java.util.LinkedHashMap<>();
		for (double ahead = 0.4D; ahead <= BAMBOO_REACH + 1.0E-6D; ahead += 0.3D) {
			for (double side : new double[] {0.0D, -0.35D, 0.35D}) {
				int x = Mth.floor(at.x + ux * ahead - uz * side), z = Mth.floor(at.z + uz * ahead + ux * side);
				for (int row = 0; row <= 1; row++) {
					BlockPos cell = new BlockPos(x, feetY + row, z);
					if (!player.level().getBlockState(cell).is(Blocks.BAMBOO)) continue;
					while (player.level().getBlockState(cell.below()).is(Blocks.BAMBOO) && cell.getY() > feetY - 3
							&& player.getEyePosition().distanceTo(Vec3.atCenterOf(cell.below())) <= 4.5D) cell = cell.below();
					long column = BlockPos.asLong(x, 0, z);
					if (!stalks.containsKey(column) && mayModify.test(player, cell)
							&& player.getEyePosition().distanceTo(Vec3.atCenterOf(cell)) <= 4.5D) stalks.put(column, cell);
					break;
				}
			}
		}
		return new java.util.ArrayList<>(stalks.values());
	}

	/** Aims at the stalk itself, which stands off its block's middle (a tunnel's aim passes beside it); then plans again. */
	private TickResult cutTick(ServerPlayer player, long nowEpochMs) {
		while (!bambooPath.isEmpty() && (!player.level().getBlockState(bambooPath.peekFirst()).is(Blocks.BAMBOO) || cutTicks > CUT_TICKS_PER_STALK)) {
			bambooPath.removeFirst();
			bambooTried++;
			cutTicks = 0;
		}
		if (bambooPath.isEmpty() || bambooTried >= MAX_BAMBOO_CUTS) {
			bambooPath.clear();
			releaseInput(player);
			looks = 0;
			stallWatch.reset();
			phase = Phase.PLAN;
			return TickResult.running(progress(player));
		}
		BlockPos target = bambooPath.peekFirst();
		BlockState state = player.level().getBlockState(target);
		int slot = TravelBuilder.toolSlot(player, state);
		if (player.getInventory().getSelectedSlot() != slot) {
			digSlot.switching(player.getInventory());
			select(player, slot, nowEpochMs);
			return TickResult.running(progress(player));
		}
		cutTicks++;
		AABB stalk = state.getShape(player.level(), target).bounds().move(target);
		Vec3 eye = player.getEyePosition();
		float[] look = TravelBuilder.lookAt(eye, new Vec3(stalk.getCenter().x, Mth.clamp(eye.y, stalk.minY + 0.05D, stalk.maxY - 0.05D), stalk.getCenter().z));
		BlockHitResult hit = TravelBuilder.crosshair(player);
		boolean aimed = hit != null && hit.getBlockPos().getX() == target.getX() && hit.getBlockPos().getZ() == target.getZ()
				&& hit.getBlockPos().getY() <= target.getY() + 4 && player.level().getBlockState(hit.getBlockPos()).is(Blocks.BAMBOO);
		if (aimed) work++;
		apply(player, new AgentInputStates.MotorTarget(look[0], look[1], false, false, false), true, aimed, false, nowEpochMs);
		return TickResult.running(progress(player));
	}

	private static final int SHAFT_SETTLE_TICKS = 40;

	/** Mine the block over the head (a low ceiling over feet-level lava ahead), then judge the line again. */
	private TickResult clearUpTick(ServerPlayer player, long nowEpochMs) {
		BlockPos over = new BlockPos(moveFeet.x(), moveFeet.y() + 2, moveFeet.z());
		BlockState state = player.level().getBlockState(over);
		// Only once the headroom is open: before that the solid block shields the body and hides the column above it.
		if (shaftSettle >= 0 && state.getCollisionShape(player.level(), over).isEmpty() && !player.level().getEntitiesOfClass(net.minecraft.world.entity.item.FallingBlockEntity.class,
				new AABB(over.below(2)).expandTowards(0.0D, 6.0D, 0.0D).inflate(0.2D, 0.0D, 0.2D)).isEmpty()) {
			// Sand or gravel the mined headroom held up is coming down: step out from under it before it fills the feet and head.
			return retreat(player, nowEpochMs, "NO_ROUTE", "Falling blocks came down the shaft above the mined headroom at " + cell(over) + "; backed out from under them");
		}
		if (shaftSettle >= 0 && (LavaStep.lava(state) || state.getCollisionShape(player.level(), over).isEmpty() && LavaStep.lava(player.level().getBlockState(over.above())))) {
			// Lava the mined headroom let in or showed above: plug it (the opening first), or back out from under it.
			BlockPos lava = LavaStep.lava(state) ? over : over.above();
			Boolean plugged = plugLava(player, lava, nowEpochMs);
			if (plugged == null) return null;
			if (plugged && !LavaStep.lava(player.level().getBlockState(over))
					&& (!player.level().getBlockState(over).getCollisionShape(player.level(), over).isEmpty() || !LavaStep.lava(player.level().getBlockState(over.above()))))
				return fail(player, "TUNNEL_LAVA_PLUGGED", "Lava above the mined headroom at " + cell(lava) + "; plugged it with a block and did not climb this way");
			if (!plugged) return retreat(player, nowEpochMs, "TUNNEL_FLOODED", "Lava above the mined headroom at " + cell(lava) + "; backed out from under it");
			return null;
		}
		if (state.getCollisionShape(player.level(), over).isEmpty()) {
			TickResult through = null;
			if (!state.getFluidState().isEmpty()) return !LavaStep.lava(state) && (through = throughWater(player, nowEpochMs)) != null ? through
					: fail(player, "TUNNEL_FLOODED", "Fluid flowed in above the head at " + cell(over));
			if (shaftSettle >= 0) {
				// Looking up through the opening, the body now sees the next cell: fluid or a falling block refuses the climb, and it
				// watches long enough for lava to spread (every 30 ticks in the Overworld, 10 in the Nether) before pillaring in.
				BlockPos next = over.above();
				BlockState above = player.level().getBlockState(next);
				// Lava there is plugged above; water only wets the climb, which ends here.
				if (!above.getFluidState().isEmpty()) return !LavaStep.lava(above) && (through = throughWater(player, nowEpochMs)) != null ? through
						: fail(player, "TUNNEL_FLOODED", "Fluid above the mined headroom at " + cell(next));
				if (above.getBlock() instanceof net.minecraft.world.level.block.Fallable)
					return retreat(player, nowEpochMs, "NO_ROUTE", "Remembered shaft has " + BuiltInRegistries.BLOCK.getKey(above.getBlock()).getPath() + " above the mined headroom at " + cell(next) + "; backed out from under it");
				if (++shaftSettle < SHAFT_SETTLE_TICKS) {
					apply(player, new AgentInputStates.MotorTarget(player.getYRot(), -90.0F, false, false, false), true, false, false, nowEpochMs);
					return null;
				}
				shaftSettle = -1;
			}
			return moveDone(player, nowEpochMs);
		}
		String why = TravelBuilder.unmineable(state);
		if (why != null || !mayModify.test(player, over)) return moveFailed(player, "Cannot mine the block over the head at " + cell(over) + (why == null ? ": protected" : ": " + why));
		int slot = TravelBuilder.toolSlot(player, state);
		if ((!toolBeforeOre() || player.getInventory().getSelectedSlot() == slot) && dev.agaminggod.mineagen.server.runtime.TargetSightline.block(player.level(), net.minecraft.world.phys.shapes.CollisionContext.of(player),
				player.getEyePosition(), over, player.blockInteractionRange(), null) != null) {
			String harvestStop = dev.agaminggod.mineagen.server.runtime.OreHarvestFacts.stopReason(player, state, over);
			if (harvestStop != null) return fail(player, "ORE_TOOL_REQUIRED", harvestStop);
		}
		if (player.getInventory().getSelectedSlot() != slot) { digSlot.switching(player.getInventory()); select(player, slot, nowEpochMs); return null; }
		float perTick = state.getDestroyProgress(player, player.level(), over);
		if (perTick <= 0.0F || 1.0F / perTick > TravelBuilder.MAX_MINE_TICKS || moveTicks > 200) return moveFailed(player, "Could not mine the block over the head at " + cell(over));
		BlockHitResult hit = TravelBuilder.crosshair(player);
		boolean aimed = hit != null && hit.getBlockPos().equals(over);
		if (aimed) work++;
		apply(player, new AgentInputStates.MotorTarget(player.getYRot(), -90.0F, false, false, false), true, aimed, false, nowEpochMs);
		return null;
	}

	/** Punch out fire in the cell ahead (fire breaks at once to a hit on its flame), then step on. */
	private TickResult extinguishTick(ServerPlayer player, Direction direction, long nowEpochMs) {
		BlockPos flame = new BlockPos(moveFeet.x() + direction.getStepX(), moveFeet.y(), moveFeet.z() + direction.getStepZ());
		if (!TravelBuilder.fire(player.level().getBlockState(flame))) {
			return moveDone(player, nowEpochMs);
		}
		if (moveTicks > 60) return moveFailed(player, "Could not put out the fire at " + cell(flame));
		if (!mayModify.test(player, flame)) return moveFailed(player, "The fire at " + cell(flame) + " is protected");
		float[] look = TravelBuilder.lookAt(player.getEyePosition(), new Vec3(flame.getX() + 0.5D, flame.getY() + 0.03D, flame.getZ() + 0.5D));
		BlockHitResult hit = TravelBuilder.crosshair(player);
		boolean aimed = hit != null && hit.getBlockPos().equals(flame);
		if (aimed) work++;
		apply(player, new AgentInputStates.MotorTarget(look[0], look[1], false, false, false), true, aimed, false, nowEpochMs);
		return null;
	}

	private static java.util.function.Function<GridPosition, BlockState> states(MinecraftNavigationWorld world) {
		return cell -> world.stateAt(new BlockPos(cell.x(), cell.y(), cell.z()));
	}

	/** A block that appears counts as work for the stall watchdog. */
	private boolean click(ServerPlayer player, BlockHitResult hit) {
		boolean placed = TravelBuilder.click(player, hit);
		if (placed) work++;
		return placed;
	}

	/** Null while turning, selecting and clicking; true once the cell holds a block; false when it cannot (or 2 s pass). */
	private Boolean plugLava(ServerPlayer player, BlockPos cell, long nowEpochMs) {
		if (!cell.equals(plugCell)) { plugCell = cell.immutable(); plugTicks = 0; plugClicked = false; }
		if (!LavaStep.lava(player.level().getBlockState(cell))) return true;
		if (++plugTicks > 40) return false;
		// Standing still to aim is only worth it while a block lands soon; the beside clock runs across plug targets.
		boolean beside = lavaBeside(at -> LavaStep.lava(player.level().getBlockState(at)), player.getBoundingBox());
		besideTicks = besideTicks(besideTicks, beside);
		if (plugGivesUp(beside, besideTicks, plugClicked)) return false;
		int slot = -1;
		for (int hotbar = 0; hotbar < 9 && slot < 0; hotbar++) if (TravelBuilder.buildingBlock(player.getInventory().getItem(hotbar))) slot = hotbar;
		if (slot < 0 || !mayModify.test(player, cell)) return false;
		var level = player.level();
		Direction face = null;
		Vec3 aim = null;
		for (Direction option : LavaStep.sealFaces(cell, at -> level.getBlockState(at).isCollisionShapeFullBlock(level, at))) {
			BlockPos at = cell.relative(option.getOpposite());
			Vec3 point = Vec3.atCenterOf(at).add(option.getStepX() * 0.499D, option.getStepY() * 0.499D, option.getStepZ() * 0.499D);
			if (point.distanceToSqr(player.getEyePosition()) <= LavaStep.SEAL_REACH_SQUARED) { face = option; aim = point; break; }
		}
		if (face == null) return false;
		BlockPos support = cell.relative(face.getOpposite());
		if (player.getInventory().getSelectedSlot() != slot) { digSlot.switching(player.getInventory()); select(player, slot, nowEpochMs); return null; }
		float[] look = TravelBuilder.lookAt(player.getEyePosition(), aim);
		apply(player, new AgentInputStates.MotorTarget(look[0], look[1], false, false, false), true, false, false, nowEpochMs);
		BlockHitResult hit = TravelBuilder.crosshair(player);
		if (hit != null && hit.getBlockPos().equals(support) && hit.getDirection() == face) {
			// The same gates as a normal placement, right before the click.
			if (LavaStep.placementDenied(player, cell, support, mayModify) != null) return false;
			if (click(player, hit)) plugClicked = true;
		}
		return LavaStep.lava(player.level().getBlockState(cell)) ? null : true;
	}

	/** Every cell one block out from the hitbox at each height it spans (three rows on a slab), minus its own cells. */
	private static java.util.List<BlockPos> besideCells(AABB body) {
		AABB box = body.deflate(1.0E-3D);
		java.util.List<BlockPos> cells = new java.util.ArrayList<>();
		for (int y = net.minecraft.util.Mth.floor(box.minY); y <= net.minecraft.util.Mth.floor(box.maxY); y++)
			for (int x = net.minecraft.util.Mth.floor(box.minX) - 1; x <= net.minecraft.util.Mth.floor(box.maxX) + 1; x++)
				for (int z = net.minecraft.util.Mth.floor(box.minZ) - 1; z <= net.minecraft.util.Mth.floor(box.maxZ) + 1; z++) {
					boolean inside = x >= net.minecraft.util.Mth.floor(box.minX) && x <= net.minecraft.util.Mth.floor(box.maxX)
							&& z >= net.minecraft.util.Mth.floor(box.minZ) && z <= net.minecraft.util.Mth.floor(box.maxZ);
					if (!inside) cells.add(new BlockPos(x, y, z));
				}
		return cells;
	}

	/** The lava cell nearest the body among the cells beside its hitbox and the cut ahead of {@code cutFeet}, or null. */
	static BlockPos lavaToPlug(java.util.function.Predicate<BlockPos> lava, AABB body, BlockPos cutFeet, Direction direction) {
		java.util.List<BlockPos> cells = besideCells(body);
		for (int row = 0; row <= 1; row++) for (int distance = 1; distance <= 4; distance++) cells.add(cutFeet.relative(direction, distance).above(row));
		BlockPos nearest = null;
		double best = Double.MAX_VALUE;
		Vec3 middle = body.getCenter();
		for (BlockPos cell : cells) {
			if (!lava.test(cell)) continue;
			double distance = Vec3.atCenterOf(cell).distanceToSqr(middle) + cell.getY() * 1.0E-6D;
			if (distance < best) { best = distance; nearest = cell; }
		}
		return nearest;
	}

	static boolean lavaBeside(java.util.function.Predicate<BlockPos> lava, AABB body) {
		for (BlockPos cell : besideCells(body)) if (lava.test(cell)) return true;
		return false;
	}

	/** Ticks in a row with lava beside the body, across plug targets; 0 once none is beside. */
	static int besideTicks(int previous, boolean beside) {
		return beside ? previous + 1 : 0;
	}

	private int besideTicks;

	/** Ticks a plug of lava beside the body may take before a click lands; past them the travel backs off instead. */
	static final int PLUG_BESIDE_TICKS = 8;

	static boolean plugGivesUp(boolean beside, int ticks, boolean clicked) {
		return beside && !clicked && ticks > PLUG_BESIDE_TICKS;
	}

	private boolean plugClicked;

	private BlockPos plugCell;
	private int plugTicks;

	private static boolean solid(ServerPlayer player, BlockPos cell) {
		return !player.level().getBlockState(cell).getCollisionShape(player.level(), cell).isEmpty();
	}

	private String offHotbarText(ServerPlayer player) {
		int off = TravelBuilder.blocksOffHotbar(player);
		return off > 0 ? "; " + off + " plain blocks are in the main inventory (select_tool moves them to the hotbar)" : "";
	}


	private final DigSlot digSlot = new DigSlot();

	/** Crouched and still: every build move holds sneak so its pauses never slide off an edge. */
	private int select(ServerPlayer player, int slot, long nowEpochMs) {
		return select(player, slot, nowEpochMs, false);
	}

	/**
	 * A build move's blocks from the main inventory go to a spare hotbar slot rather than over the held item, so the lava
	 * plug and seal (hotbar only) find them and the sword stays put; what they push out is given back afterwards.
	 */
	private int select(ServerPlayer player, int slot, long nowEpochMs, boolean blocks) {
		if (slot >= 9) {
			// Same vanilla number-key swap as select_tool; no empty hotbar slot is required.
			int hotbar = blocks ? dev.agaminggod.mineagen.server.runtime.HotbarSwapTarget.blocks(player.getInventory(), digSlot.held())
					: dev.agaminggod.mineagen.server.runtime.HotbarSwapTarget.slot(player.getInventory());
			boolean giveBack = dev.agaminggod.mineagen.server.runtime.HotbarSwapTarget.givesBack(
					dev.agaminggod.mineagen.server.runtime.HotbarSwapTarget.buildKind(player.getInventory().getItem(hotbar)), hotbar, digSlot.held());
			var refused = dev.agaminggod.mineagen.server.runtime.AdvancedInteractionService.swapIntoHotbar(player, slot, hotbar);
			if (refused != null) return -1;
			if (blocks) digSlot.placing(player.getInventory(), slot, hotbar, giveBack);
			else digSlot.swapped(player.getInventory(), slot, hotbar);
			slot = hotbar;
		}
		digSlot.chose(slot);
		apply(player, new AgentInputStates.MotorTarget(player.getYRot(), player.getXRot(), false, false, false), true, false, false, nowEpochMs);
		return slot;
	}

	/** travel's own looks (scans, peeks, bridging) keep the view off calm endermen's eyes, as its walking legs do. */
	static final boolean GAZE_GUARD = dev.agaminggod.mineagen.server.Switches.get("travel.gazeGuard");

	private void apply(ServerPlayer player, AgentInputStates.MotorTarget target, boolean sneak, boolean attack, boolean use, long nowEpochMs) {
		if (lease == null) {
			input = AgentInputRuntime.controller(player);
			lease = input.acquire(AgentInputRuntime.requireAgentId(player), InputOwner.NAVIGATION, 100);
		}
		if (motor == null) motor = AgentInputStates.MotorState.initial(player.getYRot(), player.getXRot());
		AgentInputStates.MotorStep step = AgentInputStates.stepMotor(motor, target, nowEpochMs);
		motor = step.state();
		int slot = digSlot.inputSlot(player.getInventory());
		// Crouched on magma: vanilla magma does not burn a sneaking body.
		boolean onMagma = onMagma(player);
		MinecraftNavigationWorld seen = new MinecraftNavigationWorld(player.level(), player);
		boolean brake = ServerNavigationController.fireAhead(seen, player.getBoundingBox(), player.getDeltaMovement())
				|| ServerNavigationController.fireAhead(seen, player.getBoundingBox(), ServerNavigationController.inputMotion(
						player.getDeltaMovement(), step.forward(), step.strafe(), step.state().yaw(), player.onGround()));
		float[] braking = brake ? ServerNavigationController.brakeInput(player.getDeltaMovement(), step.state().yaw()) : null;
		input.apply(lease, new AgentInputState(brake ? braking[0] : step.forward(), brake ? braking[1] : step.strafe(),
				step.jump(), sneak || onMagma, step.sprint() && !sneak && !onMagma && !brake, attack, use, step.state().yaw(),
				GAZE_GUARD ? EndermanGaze.clearPitch(player, step.state().yaw(), step.state().pitch()) : step.state().pitch(), slot, InteractionHand.MAIN_HAND));
	}

	private static boolean onMagma(ServerPlayer player) {
		return BrinkGuard.onMagma(player);
	}

	/** Travel forgets its slot choice and gives back what a dig took where nothing else changed it. */
	private void releaseInput(ServerPlayer player) {
		digSlot.restore(player.getInventory(), (source, hotbar) ->
				dev.agaminggod.mineagen.server.runtime.AdvancedInteractionService.swapIntoHotbar(player, source, hotbar) == null);
		motor = null;
		if (lease == null) return;
		try {
			input.release(lease);
		} catch (LeasedServerInputController.StaleInputLeaseException ignored) {
			// A lifecycle clear may already have invalidated every lease.
		}
		lease = null;
		input = null;
	}

	@Override
	public void cancel(ServerPlayer player) {
		if (boat != null) boat.cancel(player);
		hop.cancel(player);
		if (way != null) way.cancel(player);
		if (leg != null) leg.cancel(player);
		leg = null;
		if (dig != null) {
			dig.cancel(player);
			stoppedDig = dig;
		}
		dig = null;
		if (fight != null) fight.cancel(player);
		fight = null;
		releaseInput(player);
	}

	/**
	 * A model-armed reflex held the body: health lost and ground pushed over belong to that firing, so the trip takes the
	 * new health as its baseline and plans from where the body stands. A hostile still close stops it as before.
	 */
	@Override
	public void resumed(ServerPlayer player) {
		reflexResumes++;
		stallWatch.reset();
		lastHealth = player.getHealth();
		bestAt = dev.agaminggod.mineagen.server.runtime.GameClock.nowMs();
		if (boat != null) {
			boat.cancel(player);
			releaseInput(player);
		}
		if (phase == Phase.LEG || phase == Phase.BUILD || phase == Phase.LOOK || phase == Phase.WAY || phase == Phase.HOP) {
			hop.cancel(player);
			if (way != null) way.cancel(player);
			if (leg != null) leg.cancel(player);
			leg = null;
			move = null;
			releaseInput(player);
			phase = Phase.PLAN;
		}
		if (fight != null) fight.resumed(player);
		if (gettingOut()) dig.resumed(player);
	}


	private TickResult engage(ServerPlayer player, Mob mob, String why, long nowEpochMs) {
		hop.cancel(player);
		if (way != null) way.cancel(player);
		if (leg != null) leg.cancel(player);
		leg = null;
		move = null;
		releaseInput(player);
		if (boat != null) {
			boat.cancel(player);
			if (BoatTrip.rows(player)) player.stopRiding();
		}
		long remaining = timeoutMs + (inOvertime ? extraMs() : 0L) - (nowEpochMs - startedAt);
		fight = new ServerFightController(mob, null, minHealth,
				CombatPlanning.followThrough(null, CombatPlanning.TargetPolicy.NAMED), CombatPlanning.TargetPolicy.NAMED,
				false, true, false, false, Math.max(1_000L, Math.min(FIGHT_TIMEOUT_MS, remaining)), nowEpochMs);
		fightTarget = mob.getUUID();
		fightLabel = BuiltInRegistries.ENTITY_TYPE.getKey(mob.getType()).getPath() + " (" + why + ")";
		phase = Phase.FIGHT;
		if (DEBUG) LOGGER.info("TRAVEL_FIGHT {} {}", mob.getUUID(), fightLabel);
		return TickResult.running(progress(player));
	}

	private TickResult fightTick(ServerPlayer player, long nowEpochMs) {
		if (timeIsUp(player, nowEpochMs)) {
			return finish(player, ServerController.State.TIMED_OUT, "TRAVEL_TIMEOUT", withLavaStep("The trip's timeoutMs ran out while fighting " + fightLabel, lavaStepDetail));
		}
		TickResult result = fight.tick(player, nowEpochMs);
		if (result.state() == ServerController.State.RUNNING) return TickResult.running(progress(player));
		fight = null;
		String code = result.reasonCode();
		fightLog.add(fightLabel + ": " + code);
		if (result.state() != ServerController.State.SUCCEEDED) {
			fightFailures++;
			boolean passable = FIGHT_PASSABLE.contains(code);
			if (!passable || fightFailures >= MAX_FIGHT_FAILURES) {
				return fail(player, code, "Fighting through " + fightLabel + " stopped the trip"
						+ (passable ? " (failed fight " + fightFailures + ")" : "") + ": " + result.message());
			}
			// A first failed fight lets the trip go on; that mob stops or is fought again only up close.
			knownHostiles.add(fightTarget);
		}
		lastHealth = player.getHealth();
		bestAt = nowEpochMs;
		phase = Phase.PLAN;
		return TickResult.running(progress(player));
	}


	private double progress(ServerPlayer player) {
		return Math.max(0.0D, Math.min(1.0D, 1.0D - left(player.position()) / startLeft));
	}

	private TickResult fail(ServerPlayer player, String code, String message) {
		return finish(player, ServerController.State.FAILED, code, message);
	}

	private TickResult finish(ServerPlayer player, ServerController.State state, String code, String message) {
		cancel(player);
		String text = message + facts(player);
		return switch (state) {
			case SUCCEEDED -> TickResult.succeeded(code, text);
			case TIMED_OUT -> TickResult.timedOut(code, text, progress(player));
			default -> TickResult.failed(code, text, progress(player));
		};
	}

	private String facts(ServerPlayer player) {
		Vec3 at = player.position();
		double seconds = Math.max(0.05D, (dev.agaminggod.mineagen.server.runtime.GameClock.nowMs() - startedAt) / 1000.0D);
		double gained = startLeft - left(at);
		double bearing = Math.toDegrees(Math.atan2(-(targetX - at.x), targetZ - at.z));
		return String.format(Locale.ROOT, "; at %.1f,%.1f,%.1f; %.0f blocks left to the target (yaw %.0f)%s; covered %.0f blocks toward it in %.0f s (%.0f blocks/min, %.0f walked); %d legs, bridged %d, pillared %d, tunnelled %d; %d plain blocks carried",
				at.x, at.y, at.z, left(at), bearing, Double.isFinite(targetY) ? String.format(Locale.ROOT, ", %.0f above", targetY - at.y) : "",
				gained, seconds, gained / seconds * 60.0D, travelled, legs, bridged, pillared, tunnelled, TravelBuilder.blocksOnHotbar(player) + TravelBuilder.blocksOffHotbar(player))
				+ (boat == null || boat.report(player).isEmpty() ? "" : "; " + boat.report(player))
				+ (fightLog.isEmpty() ? "" : "; fought through " + String.join(", ", fightLog))
				+ (reflexResumes == 0 ? "" : "; replanned after " + reflexResumes + " reflex firing(s)")
				+ (passedHostiles.isEmpty() ? "" : "; passed " + passedHostiles.size() + " hostile(s) not coming for you")
				+ hop.report()
				+ (shrugNotes.isEmpty() ? "" : "; shrugged off " + String.join(", ", shrugNotes) + " damage")
				+ (boat != null && player.getVehicle() instanceof net.minecraft.world.entity.vehicle.boat.AbstractBoat ? "; seated in a boat: travel_to rows on from here, dismount gets out" : "")
				+ (boatNotes.isEmpty() ? "" : "; boat: " + String.join(", ", boatNotes))
				+ (dugDown == 0 ? "" : "; dug " + dugDown + " dig_to staircase(s) toward the target's level")
				+ (stairsRefused == null ? "" : "; a staircase up met rock it could not mine (" + stairsRefused + "), so it built up instead")
				+ underTarget(at);
	}

	/** Beside or under the target but below its height band: how far below, said plainly. */
	private String underTarget(Vec3 at) {
		if (!Double.isFinite(targetY) || Math.hypot(targetX - at.x, targetZ - at.z) > Math.max(4.0D, tolerance + 1.0D)) return "";
		double below = targetY - at.y;
		if (below <= heightTolerance()) return "";
		return String.format(Locale.ROOT, "; stopped %.0f blocks below the target's height at %d,%d", below, (int) Math.floor(targetX), (int) Math.floor(targetZ));
	}

	private String lastFailureText() {
		return (lastLegFailure == null ? "" : "; last leg: " + lastLegFailure)
				+ (lavaStepDetail == null || lastLegFailure != null && lastLegFailure.startsWith("LAVA_STEP") ? "" : "; LAVA_STEP earlier: " + lavaStepDetail);
	}

	private String lavaStepDetail;

	/** A timeout's text with the pending LAVA_STEP stop, so the model still sees which lava cell held the trip up. */
	static String withLavaStep(String message, String lavaStepDetail) {
		return lavaStepDetail == null ? message : message + "; LAVA_STEP earlier: " + lavaStepDetail;
	}

	private static String firstClause(String message) {
		if (message == null) return "";
		int cut = message.indexOf("; replans");
		return cut > 0 ? message.substring(0, cut) : message.length() > 200 ? message.substring(0, 200) : message;
	}

	/** On soul sand or a bottom slab the feet are inside the support's cell, so the height is rounded, not floored. */
	static GridPosition feet(ServerPlayer player) {
		GridPosition centre = new GridPosition((int) Math.floor(player.getX()), standingCellY(player.getY()), (int) Math.floor(player.getZ()));
		if (!player.onGround()) return centre;
		BlockPos under = new BlockPos(centre.x(), centre.y() - 1, centre.z());
		if (!player.level().getBlockState(under).getCollisionShape(player.level(), under).isEmpty()) return centre;
		BlockPos support = player.getOnPos();
		if (player.level().getBlockState(support).getCollisionShape(player.level(), support).isEmpty()) return centre;
		return new GridPosition(support.getX(), centre.y(), support.getZ());
	}

	static int standingCellY(double feetY) {
		return (int) Math.floor(feetY + 0.5D);
	}

	private static String cell(GridPosition position) {
		return position == null ? "?" : position.x() + "," + position.y() + "," + position.z();
	}

	private static String cell(BlockPos position) {
		return position.getX() + "," + position.getY() + "," + position.getZ();
	}

	private static String format(double value) {
		return String.format(Locale.ROOT, "%.1f", value);
	}
}
