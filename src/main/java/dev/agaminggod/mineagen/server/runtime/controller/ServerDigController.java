package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.server.runtime.ArmSwing;
import carpet.script.utils.Tracer;
import dev.agaminggod.mineagen.server.perception.PoolMemory;
import dev.agaminggod.mineagen.server.perception.SeenTerrain;
import dev.agaminggod.mineagen.server.perception.ThreatPerception;
import dev.agaminggod.mineagen.server.runtime.InventoryRoom;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputRuntime;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputState;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputStates;
import dev.agaminggod.mineagen.server.runtime.input.InputLease;
import dev.agaminggod.mineagen.server.runtime.input.InputOwner;
import dev.agaminggod.mineagen.server.runtime.input.LeasedServerInputController;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.item.FallingBlockEntity;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/**
 * Mines the model's requested staircase or tunnel at vanilla speed. Continuation follows the call's cave,
 * discard and sealFluids options. Damage, hostiles, lava contact and unsafe landings still hand control back.
 */
public final class ServerDigController implements ServerController {
	public enum Pattern {
		STAIRS_DOWN("stairs_down"), STEEP_DOWN("steep_down"), STAIRS_UP("stairs_up"), TUNNEL("tunnel"), SHAFT("shaft");

		private final String wireName;

		Pattern(String wireName) { this.wireName = wireName; }

		public String wireName() { return wireName; }

		public static Pattern parse(String value) {
			if (value == null) return STAIRS_DOWN;
			for (Pattern pattern : values()) if (pattern.wireName.equals(value)) return pattern;
			throw new IllegalArgumentException("pattern must be stairs_down, steep_down, stairs_up, tunnel or shaft");
		}

		/** The named pattern, or with none named stairs toward the target y: up when it is above the feet, else down. */
		public static Pattern parse(String value, Integer targetY, int feetY) {
			if (value == null && targetY != null && targetY > feetY) return STAIRS_UP;
			return parse(value);
		}

		boolean down() {
			return this == STAIRS_DOWN || this == STEEP_DOWN || this == SHAFT;
		}
	}

	public interface Environment {
		/** Lava seen or heard beside the cell (break_block's LAVA_BEHIND rule), or null. */
		String lavaBehind(ServerPlayer player, BlockPos cell);

		/** One vanilla placement click on the support face: null when it placed, else why not. */
		String place(ServerPlayer player, BlockPos cell, Direction face, String itemId);

		/** Protected vanilla Q-drop; null on success. */
		default String discard(ServerPlayer player, int slot, int count) { return "Item dropping is unavailable"; }
	}

	static final float LOW_HEALTH = ThreatPerception.DIG_LOW_HEALTH;
	static final int LOW_FOOD = ThreatPerception.DIG_LOW_FOOD;
	static final double HOSTILE_RANGE = ThreatPerception.DIG_MOB_RANGE;
	/** Any hostile this close stops the dig; farther off, only one after the body that sees it (see {@link #stopsDig}). */
	static final double DIG_CLOSE = ThreatPerception.DIG_MOB_CLOSE;
	/** Blocks this soft (snow 0.1-0.2) are broken by hand when no hotbar tool harvests them. */
	static final float HAND_BREAKS = 0.5F;
	static final int MAX_REFILLS_PER_STEP = 12;
	/** The deepest drop onto seen ground a descent takes when no wall is left to follow: 4 fall damage at most. */
	static final int MAX_DROP = 7;
	/** The default (small) mode's longest chosen drop: 4 blocks costs one point (half a heart), as a player takes it. */
	static final int SMALL_MAX_DROP = 4;
	/** Health a planned drop must leave, well clear of LOW_HEALTH. */
	static final float DROP_HEALTH_LEFT = 14.0F;
	/** Blocks placed into water at one step, and in one call, before the water counts as a lake or aquifer. */
	static final int MAX_SEALS_PER_STEP = 6;
	static final int MAX_SEALS = 40;
	/** Steps a sideways turn holds before an x/z goal pulls the heading back. */
	static final int DETOUR_STEPS = 4;
	static final int MAX_TURNS = 24;
	/** Level steps across the top of a cave (a placed floor where needed) before the descent is handed back. */
	static final int MAX_CROSS = 12;
	/** Most ticks a crouch to the edge lasts, and how far past the edge the body leans: the eye must be past the face it places on. */
	static final int LEAN_TICKS = 40;
	static final double LEAN_EDGE = -0.1D;
	/** Landing blocks that hurt or give way: a drop never chooses them. */
	private static final Set<String> BAD_LANDINGS = Set.of("minecraft:magma_block", "minecraft:campfire", "minecraft:soul_campfire",
			"minecraft:pointed_dripstone", "minecraft:powder_snow", "minecraft:cactus", "minecraft:sweet_berry_bush", "minecraft:scaffolding");
	private static final int MOVE_TICKS = 50;
	/** Crouched ticks per block for a shaft's walk to a solid column (sneaking covers about 1.3 blocks a second). */
	private static final int MOVE_TICKS_PER_BLOCK = 30;
	/** How far along its level a shaft over open air looks for a column known solid underneath (the pillar it climbed). */
	static final int SHAFT_MOVE_REACH = 16;
	private static final int AIM_TICKS = 20;
	private static final int PEER_TICKS = 40;
	private static final int SETTLE_FALL_TICKS = 60;
	/** Ticks a cut beside loose blocks waits before its floor is judged: vanilla's 2-tick fall delay and a margin. */
	private static final int LOOSE_SETTLE_TICKS = 4;
	private static final int PLACE_ATTEMPTS = 3;
	private static final int SWIMMER_TICKS = 60;
	/** A crouched lean to a block's edge: the eye is past its side face within about a second. */
	private static final int EYE_LEAN_TICKS = 30;
	private static final int STEP_OUT_TICKS = 20;
	/** Blocks a player carries to fill a hole or plug lava, cheapest first. */
	static final List<String> FILLERS = List.of("minecraft:cobblestone", "minecraft:cobbled_deepslate", "minecraft:netherrack",
			"minecraft:dirt", "minecraft:andesite", "minecraft:diorite", "minecraft:granite", "minecraft:tuff", "minecraft:stone",
			"minecraft:deepslate", "minecraft:blackstone", "minecraft:basalt", "minecraft:sandstone", "minecraft:end_stone");

	/** The shaft's own fall past this many blocks is no longer its one-block step: the water bucket comes out. */
	static final double SHAFT_CLUTCH_FALL = 1.2D;
	/** A landing fall past this many blocks hurts (vanilla: one point per block past the third). */
	static final double SAFE_FALL = 3.0D;
	public static final int DEFAULT_MAX_SHAFT_Y = -20;
	private static final int CAVE_LOOK_TICKS = 40;
	/** Lava glows: across a dark cave it shows from far off, as far as the view reaches into it. */
	private static final double CAVE_SIGHT = 64.0D;
	static final double LAVA_NEAR = 16.0D;
	private static final String WATER_BUCKET = "minecraft:water_bucket";
	private static final int OFFHAND = 40;

	/**
	 * A cave a block search digs through gets one turn of the head: the forward sight fan points down the stairs and
	 * never sees an ore on the cave's far wall.
	 */
	private static final int PASS_LOOK_TICKS = 30;
	/** How far into a passed cave its ores are noted during that look. */
	private static final double PASS_LOOK_ORE_SIGHT = 32.0D;
	private static final int PASS_LOOKS = 4;

	private enum Phase { START, MINE, SETTLE_FALL, FLOOR, PLACE, MOVE, RETREAT, RECENTER, SHAFT_FALL, CAVE_LOOK, PASS_LOOK }

	private Pattern pattern;
	private boolean inferDirection;
	/** The shape being dug now: the requested pattern, or steep_down once a shaft passes maxShaftY. */
	private Pattern active;
	/** A shaft goes on as steep_down at or below this y, where lava lakes and aquifer lava are common. */
	private final int maxShaftY;
	private Integer shaftEndY;
	/** A shaft with two columns side by side, each floor seen before the body drops onto it. */
	private boolean twoColumn;
	private final String stopWhenSeen;
	/** The first lava seen within {@link #LAVA_NEAR} blocks, how far and when (ms into the call). */
	private BlockPos lavaFirst;
	/** The last lava source a stop named, and the last one this dig put a block into: that one is a pool no more. */
	private BlockPos lavaAtStop, lavaPlugged;
	private double lavaFirstDistance;
	private long lavaFirstMs;
	// The shaft's fall after the floor breaks: from where, a water clutch placed, and the landing.
	private BlockPos shaftFrom;
	private BlockPos clutchWater;
	private InteractionHand clutchHand;
	private int clutchSlot;
	private int landedTicks;
	private int deepestDrop;
	private boolean doused;
	private int douseTicks;
	// The look round a cave before a CAVE_OPENING stop is handed back: what the eye saw of the way down.
	private boolean caveLooked;
	private String lookCode;
	private String lookWhy;
	private float lookTurned;
	private boolean passLookPending;
	private int passLooks;
	private float lookLastYaw;
	private BlockPos caveFloor;
	private BlockPos caveLava;
	private final Integer targetY;
	private final Integer targetX;
	private final Integer targetZ;
	private final int maxBlocks;
	private final long timeoutMs;
	private final long startedAt;
	private final Environment environment;
	/** Dig on past caves: follow an open floor sideways along the wall and drop onto seen ground; false stops at the first. */
	private boolean throughCaves;
	private boolean smallCaves;
	private boolean sealFluids;
	private Set<String> discard = Set.of();
	/** No discard list came with the call: body.junkRoom's own rule, which keeps what the body or its order needs. */
	private boolean ownRoomRule;
	/** dig.fullBag: what the order collects, also when it brought its own discard list. */
	private Set<String> collects = Set.of();
	/** dig.roundLava: the turn under way is from lava, not water. */
	private boolean fromLava;
	/** dig.soundFloor: the cell of a floor dug away under this step; a plug put there is the floor, not dug again. */
	private BlockPos dugFloor;
	/** dig.soundFloor: ticks this step has waited for a loose spike under it. */
	private int spikeTicks;
	private Set<String> keep = Set.of();
	/** Discard-listed drops left on the ground because the inventory was full, by kind. */
	private final Map<String, Integer> leftOnGround = new LinkedHashMap<>();
	private int roomStacks;
	/** With body.junkRoom: kinds a stack is promised to until one lies in reach and it is thrown, and the drops it was thrown for. */
	private final Set<String> roomOwed = new java.util.LinkedHashSet<>();
	private final Set<java.util.UUID> roomMadeFor = new java.util.HashSet<>();
	private int roomAgain;
	/** The dig's own end, held back while a drop it promised a slot lies beside the body. */
	private TickResult heldEnd;
	private int heldTicks;
	private float heldHealth;
	private final List<String> heldThrows = new ArrayList<>();
	static final int SMALL_CAVE_CELLS = 24;
	private String sealingCode = "WATER_AHEAD";

	public ServerDigController continuationOptions(String caves, boolean fluids, List<String> junk) {
		if (!List.of("true", "false", "small").contains(caves)) throw new IllegalArgumentException("throughCaves must be false, true or small");
		throughCaves = !"false".equals(caves);
		smallCaves = "small".equals(caves);
		sealFluids = fluids;
		discard = junk.stream().map(id -> id.contains(":") ? id : "minecraft:" + id).collect(java.util.stream.Collectors.toUnmodifiableSet());
		return this;
	}

	/** body.junkRoom without a discard list: plain stone stays on the ground or makes room, but never {@code keep}. */
	public ServerDigController collects(Set<String> keep) {
		this.collects = keep;
		return this;
	}

	public ServerDigController ownRoomRule(Set<String> keep) {
		this.ownRoomRule = true;
		this.keep = keep;
		discard = KillDropCollector.JUNK;
		return this;
	}

	public static boolean sealFluidsOption(com.google.gson.JsonObject arguments) {
		return !arguments.has("sealFluids") || arguments.get("sealFluids").getAsBoolean();
	}

	/** throughCaves:true sent by the model: the explicit override for an unseen floor underside. */
	private boolean acceptUnseenBelow;

	public ServerDigController acceptUnseenBelow(boolean accept) {
		this.acceptUnseenBelow = accept;
		return this;
	}
	private final List<String> caves = new ArrayList<>();
	private Direction heading;
	/** Headings already blocked at {@link #triedAt}; the stairs turn to another before dropping or stopping. */
	private final Set<Direction> triedHere = EnumSet.noneOf(Direction.class);
	private BlockPos triedAt;
	/** Up the stairs just dug from {@link #triedAt}: never a heading to turn to there. */
	private Direction backAt;
	/** The heading the cave was first met in at {@link #triedAt}: a crossing goes on that way. */
	private Direction blockedAt;
	private Direction lastStepHeading;
	/** The next step is a level one across a cave top, on a placed floor where it is open. */
	private boolean crossNext;
	private Direction crossHeading;
	private int crossSteps;
	private int crossed;
	private int detourSteps;
	private int turns;
	/** Fall damage a chosen drop expects; that damage alone does not stop the dig. */
	private float plannedFall;
	private int dropStep = -1;
	private final List<String> drops = new ArrayList<>();
	private int seals;
	private int sealsThisStep;
	private boolean sealing;
	/** The seal walled off the opened cell rather than the water: the dig turns once it is placed. */
	private boolean turnAfterSeal;
	/** The block placed is the support under a stairs_up step: back to the floor check, which places the step. */
	private boolean floorAfterPlace;
	/** The block placed is the step ahead, set before opening a roof cell under loose blocks: back to mining. */
	private boolean mineAfterPlace;
	/** A body leaning over an edge (peering, aiming) steps back onto this column before the next cut. */
	private BlockPos recenterTo;
	private Phase afterRecenter;
	private int recenterTicks = MOVE_TICKS;
	/** The shaft already moved once to a solid column: a second open drop is handed back. */
	private boolean shaftMoved;
	/** A stop met while crouched at an edge: handed back once the body stands back on its block, never sliding off it. */
	private String pendingCode;
	private String pendingWhy;

	private Phase phase = Phase.START;
	private InputLease lease;
	private LeasedServerInputController input;
	private BlockPos feet;
	private BlockPos next;
	private List<BlockPos> cells = List.of();
	private int cellIndex;
	private BlockState mining;
	private int miningTicks;
	private int aimTicks;
	private int phaseTicks;
	private int refills;
	/** Times this call stepped back from falling gravel or sand and dug on once it landed. */
	private int looseRetreats;
	private int landingTicks;
	/** Ticks spent knocking a snow layer or plant out of this step's cell. */
	private int clearTicks;
	static final int CLEAR_TICKS = 40;
	static final int MAX_LOOSE_RETREATS = 6;
	/** How long the body waits, stepped back, for a falling block to land. */
	static final int LANDING_TICKS = 40;
	private final Set<BlockPos> cut = new HashSet<>();
	private final Set<BlockPos> openBefore = new HashSet<>();
	private BlockPos placeAt;
	private Direction placeFace;
	private String placeItem;
	private int placeAttempts;
	private int leanTicks;
	private int stepOutTicks;
	private String placeRefusal;
	private int replans;
	private int swims;
	private final Set<BlockPos> leftOres = new HashSet<>();
	private String afterPlace;
	private String afterPlaceCode;
	private int startY;
	private float lastHealth = Float.NaN;
	/** Each sensed hostile's distance when first sensed and at the last check, for {@link #stopsDig}. */
	private final java.util.Map<java.util.UUID, double[]> hostileDistances = new java.util.HashMap<>();
	private float startHealth = Float.NaN;
	private int blocksMined;
	private int steps;
	private final Map<String, Integer> minedCounts = new LinkedHashMap<>();
	private final Map<String, BlockPos> oresSeen = new LinkedHashMap<>();
	private final Map<String, Integer> oreCounts = new LinkedHashMap<>();
	private final Set<BlockPos> minedOreCells = new HashSet<>();
	private final List<String> notes = new ArrayList<>();
	/** search.heardLava: the heard lava this leg turns toward, its progress, and sources given up. */
	private BlockPos heardSteer;
	private int heardBest;
	private int heardStale;
	private int heardSteers;
	private final List<BlockPos> heardDropped = new ArrayList<>();
	/** This step's shape when it turns toward heard lava, else null. */
	private Pattern heardStep;
	/** dig.roundWater: this step of a climb is a level one, out from under water. */
	private boolean levelStep;
	/** The direction of a tunnel ordered without a place to reach, and whether water turned the dig off it. */
	private Direction ordered;
	private boolean offCourse;
	/** The cell water or an ore stopped the dig at, which a level way on may not reopen. */
	private BlockPos blockedCell;
	/** The height of the cut the water came into. */
	private int floodedAt;
	/** Breath (300 is full) above which a block on its way into a leak still goes in before the body gets out. */
	private static final int SEAL_AIR = 200;
	private String lastTool;
	private boolean started;
	/** dig.leaveWater: gets the body out when its eyes go under; null when off or when escape itself digs. */
	private DigWaterExit waterExit;
	/** dig.roundWater: the steps dug, to go back along when every side here is wet; null when off. */
	private DigRoundWater round = DigRoundWater.enabled() ? new DigRoundWater() : null;
	/** The stairs' shape to go back to at the foot of a pillar being dug down (dig.overCave). */
	private Pattern offPillar;
	/** Damage one block falling on the head does before it is dug away, and how often one dig takes it. */
	private static final float FALLEN_DAMAGE = 3.0F;
	private static final int MAX_FALLEN_ON = 3;
	private int fallenOn;
	private DigOverCave over = DigOverCave.enabled() ? new DigOverCave() : null;
	/** Null when dig.closeBehind is off. */
	private DigCloseBehind behind = DigCloseBehind.enabled() ? new DigCloseBehind() : null;
	/** The lava a search found, while what it opened is closed again (dig.exposeLava). */
	private BlockPos lavaFound;
	/** The block being placed closes the way behind the dig (dig.closeBehind). */
	private boolean closing;
	private ServerNavigationController backWalk;

	/** A dig begun again: where the one before it stopped and at which of the body's ticks, and the height of its tunnel. */
	private BlockPos wentOnFrom;
	private int stoppedTick;
	private Integer tunnelY;
	private int lastTick;

	/**
	 * What the order learnt of water and ores still holds: its plugs, the cells it opened, the sides found wet, its limits,
	 * the height of its tunnel, and the direction it was given, which the heading of a detour would take the place of.
	 */
	@Override
	public void goesOnFrom(ServerController before) {
		if (!(before instanceof ServerDigController dig)) return;
		if (DigRoundOre.enabled()) leftOres.addAll(dig.leftOres);
		if (dig.round != null && round != null) {
			round = dig.round;
			cut.addAll(dig.cut);
			lastStepHeading = dig.lastStepHeading;
		}
		if (dig.over != null && over != null) {
			over = dig.over;
			over.drop();
		}
		if (dig.behind != null && behind != null) {
			behind = dig.behind;
			behind.brokenOff();
			cut.addAll(dig.cut);
		}
		if (dig.waterExit != null && waterExit != null) {
			waterExit = dig.waterExit;
			if (pattern == Pattern.TUNNEL) tunnelY = dig.feet != null ? dig.feet.getY() : dig.tunnelY != null ? dig.tunnelY : dig.startY;
			// A shaft that flooded became stairs, and stays them.
			if (pattern == Pattern.SHAFT && dig.active == Pattern.STAIRS_DOWN) { twoColumn = true; active = Pattern.STAIRS_DOWN; }
		}
		wentOnFrom = dig.feet;
		stoppedTick = dig.lastTick;
		if (dig.offCourse) detour(dig.ordered, dig.heading, dig.detourSteps);
	}

	/** The first tick of a dig begun again: the time between was not spent digging, and elsewhere the steps before lead nowhere. */
	private void picksUp(ServerPlayer player) {
		if (round != null && stoppedTick > 0) round.waited(player.tickCount - stoppedTick);
		if (wentOnFrom == null || wentOnFrom.distManhattan(player.blockPosition()) <= 2) return;
		detourSteps = 0;
		lastStepHeading = null;
		if (round != null) round.elsewhere();
	}

	/** The body is on its way out of the water it went under in. */
	boolean gettingOut() {
		return waterExit != null && waterExit.running();
	}

	/** Off its ordered direction, round water or an ore, for {@code steps} more. */
	void detour(Direction order, Direction way, int steps) {
		ordered = order;
		offCourse = true;
		heading = way;
		detourSteps = steps;
	}

	String course() {
		return "ordered " + ordered + ", heading " + heading + " for " + detourSteps + " steps";
	}

	ServerDigController leavesWater(DigWaterExit exit) {
		this.waterExit = exit;
		return this;
	}

	public ServerDigController leavesWater(java.util.function.BiFunction<Long, Long, ServerController> escape) {
		return leavesWater(DigWaterExit.enabled() ? new DigWaterExit(escape::apply) : null);
	}

	/** escape's own stairs: a dig that escape started never starts another escape. */
	public ServerDigController staysInEscape() {
		return leavesWater((DigWaterExit) null);
	}

	public ServerDigController(Pattern pattern, Integer targetY, Integer targetX, Integer targetZ, Direction heading,
			int maxBlocks, long timeoutMs, long startedAt, Environment environment) {
		this(pattern, targetY, targetX, targetZ, heading, maxBlocks, timeoutMs, startedAt, environment, false);
	}

	public ServerDigController(Pattern pattern, Integer targetY, Integer targetX, Integer targetZ, Direction heading,
			int maxBlocks, long timeoutMs, long startedAt, Environment environment, boolean throughCaves) {
		this(pattern, targetY, targetX, targetZ, heading, maxBlocks, timeoutMs, startedAt, environment, throughCaves, DEFAULT_MAX_SHAFT_Y, null);
	}

	public ServerDigController(Pattern pattern, Integer targetY, Integer targetX, Integer targetZ, Direction heading,
			int maxBlocks, long timeoutMs, long startedAt, Environment environment, boolean throughCaves, int maxShaftY, String stopWhenSeen) {
		this.throughCaves = throughCaves;
		this.pattern = pattern;
		this.active = pattern;
		this.maxShaftY = maxShaftY;
		this.stopWhenSeen = stopWhenSeen;
		this.targetY = targetY;
		this.targetX = targetX;
		this.targetZ = targetZ;
		this.heading = heading;
		this.maxBlocks = maxBlocks;
		this.timeoutMs = timeoutMs;
		this.startedAt = startedAt;
		this.environment = environment;
		if (pattern != Pattern.TUNNEL && targetY == null) throw new IllegalArgumentException("stairs patterns need a target y");
		if (pattern == Pattern.TUNNEL && targetX == null && targetZ == null && heading == null)
			throw new IllegalArgumentException("tunnel needs x, z or a heading");
	}

	/** With no pattern named, the stairs go toward the target y from where the feet are on the first tick. */
	public ServerDigController inferDirection(boolean infer) {
		this.inferDirection = infer && pattern == Pattern.STAIRS_DOWN;
		return this;
	}

	@Override
	public TickResult tick(ServerPlayer player, long nowEpochMs) {
		if (heldEnd != null) {
			TickResult danger = heldDanger(player);
			if (danger == null) return takePromised(player);
			TickResult end = heldEnd;
			heldEnd = null;
			roomOwed.clear();
			return cutShort(danger, end, heldThrows);
		}
		TickResult result = digTick(player, nowEpochMs);
		if (result.state() != State.RUNNING) cancelWalks(player);
		if (result.state() == State.RUNNING || roomOwed.isEmpty() || !KillDropCollector.junkRoom() || !calmEnd(result) || !promisedNear(player)
				|| player.isInLava() || player.isUnderWater() || threat(player, false) != null) return result;
		heldEnd = result;
		heldHealth = player.getHealth() + player.getAbsorptionAmount();
		return TickResult.running(progress(player));
	}

	/** What ends the wait for a drop: the dig's own dangers, with the mob rule of a body that stands still, not one that climbs on. */
	private TickResult heldDanger(ServerPlayer player) {
		TickResult lava = douse(player);
		if (lava != null) return lava;
		if (player.isInLava()) return stop(player, "IN_LAVA", "Lava reached the body at " + cell(player.blockPosition()));
		TickResult danger = danger(player);
		if (danger != null) return danger;
		float health = player.getHealth() + player.getAbsorptionAmount();
		if (health < heldHealth - 0.01F) return stop(player, "DAMAGE_TAKEN", "Took " + fmt(heldHealth - health) + " damage; health " + fmt(player.getHealth()));
		heldHealth = health;
		return null;
	}

	/** The danger's own end, naming the end the dig had before it waited. */
	static TickResult cutShort(TickResult danger, TickResult end, List<String> thrown) {
		return danger.state() == State.RUNNING ? danger : new TickResult(danger.state(), danger.reasonCode(), danger.message()
				+ "; the dig had ended with " + end.reasonCode() + " and waited for its last drop"
				+ (thrown.isEmpty() ? "" : "; then Q-dropped " + String.join(", ", thrown)), danger.progress(), danger.nextWaypoint());
	}

	/** An end that leaves the body safe where it stands for the {@link #HOLD_TICKS} a drop needs. */
	static boolean calmEnd(TickResult result) {
		return result.state() == State.SUCCEEDED || CALM_STOPS.contains(result.reasonCode());
	}

	private static final Set<String> CALM_STOPS = Set.of("INVENTORY_FULL", "NO_TOOL", "TOOL_WORN", "ORE_TOOL_REQUIRED", "UNBREAKABLE");
	/** A mined drop can be taken after 10 ticks; the rest is for it to fall and roll. */
	private static final int HOLD_TICKS = 40;

	/** Stands still until the promised drop is in the bag, then hands back the dig's own end. */
	private TickResult takePromised(ServerPlayer player) {
		throwForDropInReach(player);
		if (++heldTicks < HOLD_TICKS && promisedNear(player)) {
			leanToPromised(player);
			return TickResult.running(progress(player));
		}
		releaseInput();
		TickResult end = heldEnd;
		heldEnd = null;
		roomOwed.clear();
		return heldThrows.isEmpty() ? end
				: new TickResult(end.state(), end.reasonCode(), end.message() + "; then Q-dropped " + String.join(", ", heldThrows), end.progress(), end.nextWaypoint());
	}

	private boolean promisedNear(ServerPlayer player) {
		return !promised(player, 1.5D, 1.0D).isEmpty();
	}

	private List<net.minecraft.world.entity.item.ItemEntity> promised(ServerPlayer player, double wide, double high) {
		return player.level().getEntitiesOfClass(net.minecraft.world.entity.item.ItemEntity.class, player.getBoundingBox().inflate(wide, high, wide),
				item -> item.isAlive() && (roomOwed.contains(itemId(item.getItem())) || roomMadeFor.contains(item.getUUID())));
	}

	/** How far from the middle of its block the body steps for a drop just out of reach: its whole width stays on that block. */
	static final double LEAN = 0.2D;

	/** A drop can roll just past the body's reach: step toward it, crouched and only within the block the body stands on. */
	private void leanToPromised(ServerPlayer player) {
		if (!promised(player, 1.0D, 0.5D).isEmpty() || !player.onGround()) {
			if (lease != null) hold(player, 0.0F, false, false, player.getYRot(), player.getXRot());
			return;
		}
		var drop = promised(player, 1.5D, 1.0D).getFirst();
		BlockPos at = player.blockPosition();
		double dx = leanTarget(drop.getX(), at.getX()) - player.getX(), dz = leanTarget(drop.getZ(), at.getZ()) - player.getZ();
		boolean there = Math.hypot(dx, dz) < 0.05D;
		float yaw = there ? player.getYRot() : (float) Math.toDegrees(Math.atan2(-dx, dz));
		float turned = AgentInputStates.turnYaw(player.getYRot(), yaw);
		boolean facing = Math.abs(AgentInputStates.shortestAngleDelta(turned, yaw)) < 20.0F;
		applyInput(player, facing && !there ? 1.0F : 0.0F, false, true, false, turned, AgentInputStates.turnPitch(player.getXRot(), 30.0F),
				player.getInventory().getSelectedSlot());
	}

	/** On one axis, the nearest place to the drop the body may step to inside {@code block}. */
	static double leanTarget(double drop, int block) {
		return Math.clamp(drop, block + 0.5D - LEAN, block + 0.5D + LEAN);
	}

	private TickResult digTick(ServerPlayer player, long nowEpochMs) {
		if (!started) {
			started = true;
			startY = player.blockPosition().getY();
			if (inferDirection) { pattern = Pattern.parse(null, targetY, startY); active = pattern; }
			// A pattern going the wrong way would count as there at once with nothing mined: refuse it.
			if (targetY != null && pattern != Pattern.TUNNEL && (pattern.down() ? targetY > startY : targetY < startY))
				return TickResult.failed("INVALID_DIG_GOAL", summary(player, "Stopped: " + pattern.wireName() + " goes " + (pattern.down() ? "down" : "up")
						+ ", but y" + targetY + " is " + (pattern.down() ? "above" : "below") + " the feet at y" + startY + "; use "
						+ (pattern.down() ? "stairs_up" : "stairs_down") + " or leave pattern out"), progress(player));
			lastHealth = player.getHealth();
			startHealth = lastHealth;
			// A same-column x/z goal has no bearing; plan() still steers toward any horizontal displacement.
			if (heading == null) heading = player.getDirection();
			if (ordered == null && pattern == Pattern.TUNNEL && targetX == null && targetZ == null) ordered = heading;
			// Already falling when the call starts: the landing is not this call's surprise.
			if (!player.onGround() && player.fallDistance > 0.0F) plannedFall = player.getHealth();
			picksUp(player);
			// A 1x1 shaft drops through unseen floors, so a player digs one only with water in hand. Without a bucket it goes
			// down two columns wide: stairs_down turning back every step, so each floor is seen first.
			if (pattern == Pattern.SHAFT && bucketSlot(player) < 0) {
				twoColumn = true;
				active = Pattern.STAIRS_DOWN;
			}
		}
		lastTick = player.tickCount;
		TickResult lava = douse(player);
		if (lava != null) return lava;
		if (phase == Phase.CAVE_LOOK) return caveLook(player);
		if (pendingCode != null) {
			TickResult back = recenter(player);
			return phase == Phase.RECENTER ? back : finishStop(player);
		}
		long elapsed = nowEpochMs - startedAt;
		if (elapsed >= timeoutMs) return TickResult.timedOut("ACTION_TIMED_OUT", summary(player, "Dig timed out"), progress(player));
		TickResult danger = danger(player);
		if (danger != null) return danger;
		if (waterExit != null && waterExit.handles(player) && !finishesSeal(player)) return leaveWater(player, nowEpochMs);
		if (tunnelY != null && feet == null && feetCell(player).getY() != tunnelY) return stop(player, "WATER_AHEAD",
				"The tunnel ran at y" + tunnelY + " and the body is at y" + player.blockPosition().getY() + " after getting out of its way");
		if (backWalk != null) return walkBack(player, nowEpochMs);
		TickResult sight = sight(player, nowEpochMs);
		if (sight != null) return sight;
		// Blocks only: a fluid target keeps its own source-only sighting (sight()), which this look does not apply.
		if (passLookPending && phase == Phase.START && stopWhenSeen != null && !ServerTravelController.bucketFluid(stopWhenSeen)
				&& passLooks < PASS_LOOKS && standsOnOwnBlock(player)) {
			passLookPending = false;
			passLooks++;
			if (notes.size() < 6) notes.add("looked round the cave at y" + player.blockPosition().getY());
			lookTurned = 0.0F;
			lookLastYaw = player.getYRot();
			phaseTicks = 0;
			phase = Phase.PASS_LOOK;
		}
		throwForDropInReach(player);
		return switch (phase) {
			case START -> plan(player);
			case MINE -> mine(player);
			case SETTLE_FALL -> settleFall(player);
			case FLOOR -> floor(player);
			case PLACE -> place(player);
			case MOVE -> move(player);
			case RETREAT -> retreat(player);
			case RECENTER -> recenter(player);
			case SHAFT_FALL -> shaftFall(player);
			case CAVE_LOOK -> caveLook(player);
			case PASS_LOOK -> passLook(player);
		};
	}

	/** Once a second: lava and the stopWhenSeen block in the view, nothing behind rock. */
	private TickResult sight(ServerPlayer player, long nowEpochMs) {
		if (player.tickCount % 20 != 0) return null;
		if ("minecraft:lava".equals(stopWhenSeen) && heardLavaEnabled()) steerTowardHeard(player);
		if (lavaFirst == null || PoolMemory.enabled() || "minecraft:lava".equals(stopWhenSeen)) {
			BlockPos lava = ServerTravelController.sees(player, "minecraft:lava");
			if (lava != null) {
				// Flow in front of a pool does not hide it from the memory.
				if (PoolMemory.enabled()) PoolMemory.saw(player, player.level().getFluidState(lava).isSource() ? lava : ServerTravelController.seesLavaSource(player));
				noteLava(player, lava, nowEpochMs - startedAt);
			}
			if (lava != null && "minecraft:lava".equals(stopWhenSeen)) {
				// A lava search stops at a source a bucket can take, not at flowing lava.
				BlockPos source = ServerTravelController.sees(player, "minecraft:lava", true);
				if (source != null) { PoolMemory.saw(player, source); return seen(player, source); }
			}
		}
		if (stopWhenSeen != null && !"minecraft:lava".equals(stopWhenSeen)) {
			BlockPos seen = ServerTravelController.sees(player, stopWhenSeen, ServerTravelController.bucketFluid(stopWhenSeen));
			if (seen != null) return seen(player, seen);
		}
		return null;
	}

	/** On unless -Dmineagen.search.heardLava=false: a player looking for lava who hears it pop digs toward the sound. */
	static boolean heardLavaEnabled() {
		return dev.agaminggod.mineagen.server.Switches.get("search.heardLava");
	}

	/** On unless -Dmineagen.dig.heardLavaOpen=false: a player tunnelling past lava they only hear opens on and plugs what shows. */
	static boolean heardLavaOpenEnabled() {
		return dev.agaminggod.mineagen.server.Switches.get("dig.heardLavaOpen");
	}

	/**
	 * dig.heardLavaOpen: whether a dig that plugged lava goes on. Only a level tunnel step that is not a lava search; steps
	 * down keep plug-and-stop, since the next one can open onto more of the same pool.
	 */
	static boolean digsOnAfterPlug(boolean enabled, String stopWhenSeen, Pattern shape) {
		return enabled && shape == Pattern.TUNNEL && !"minecraft:lava".equals(stopWhenSeen) && !"minecraft:obsidian".equals(stopWhenSeen);
	}

	private boolean plugsAndGoesOn() {
		return !levelStep && digsOnAfterPlug(heardLavaOpenEnabled(), stopWhenSeen, stepShape());
	}

	/**
	 * dig.heardLavaOpen: whether {@code cell} may be opened with lava heard near it: a tunnel step with a plug block, no lava
	 * seen beside it, and the heard lava neither over the head (it would pour in) nor below the feet.
	 */
	private boolean opensPastHeard(ServerPlayer player, BlockPos cell) {
		if (roundsLava() || exposesLava()) return sealFluids && feet != null && !player.isInLava() && filler(player) != null
				&& sealsThisStep < MAX_SEALS_PER_STEP && seals < MAX_SEALS && seenFluidBeside(player, cell, true) == null
				&& DigRoundLava.mayOpen(feet, dev.agaminggod.mineagen.server.perception.HearingPerception.lavaHeardPoints(player, cell,
						dev.agaminggod.mineagen.server.runtime.ServerActionExecutor.LAVA_HEARD_REACH), player.getHealth(), evaporates(player, cell));
		if (!plugsAndGoesOn() || !sealFluids || feet == null || player.isInLava() || filler(player) == null) return false;
		if (sealsThisStep >= MAX_SEALS_PER_STEP || seals >= MAX_SEALS) return false;
		if (seenFluidBeside(player, cell, true) != null) return false;
		// Every source heard, not only the nearest: one above or below still refuses.
		java.util.List<Vec3> heard = dev.agaminggod.mineagen.server.perception.HearingPerception.lavaHeardPoints(player, cell,
				dev.agaminggod.mineagen.server.runtime.ServerActionExecutor.LAVA_HEARD_REACH);
		if (heard.isEmpty()) return false;
		// A pop sounds at the top of its lava block: lava level with the 2-tall cut pops at most 2 over the feet.
		for (Vec3 point : heard) if (point.y > feet.getY() + 2.25D || point.y < feet.getY()) return false;
		return true;
	}
	/** How far a heard lava source may be to turn toward, how close counts as there, and checks (one a second) without closing in. */
	static final double HEARD_STEER_RADIUS = 24.0D;
	static final int HEARD_STEER_THERE = 2;
	static final int HEARD_STEER_STALE = 20;
	static final int HEARD_STEER_MAX = 4;

	/** Picks or drops the heard lava this leg turns toward; a source reached with no lava seen, or not closed on, is given up. */
	private void steerTowardHeard(ServerPlayer player) {
		BlockPos at = player.blockPosition();
		if (heardSteer != null) {
			int left = heardLeft(heardSteer, at);
			if (left <= HEARD_STEER_THERE) dropHeard("reached");
			else if (left < heardBest) {
				heardBest = left;
				heardStale = 0;
			} else if (++heardStale > HEARD_STEER_STALE) dropHeard("came no closer");
		}
		if (heardSteer != null || heardSteers >= HEARD_STEER_MAX) return;
		BlockPos cell = pickHeard(dev.agaminggod.mineagen.server.perception.HearingPerception.lavaHeardPoints(player, at, HEARD_STEER_RADIUS), at, heardDropped);
		if (cell == null) return;
		heardSteer = cell;
		heardBest = heardLeft(cell, at);
		heardStale = 0;
		heardSteers++;
		if (notes.size() < 8) notes.add("turned toward lava heard at " + cell(cell) + ", " + heardBest + " blocks off");
	}

	/** The nearest heard lava worth turning toward: at or below the feet, 3+ blocks off, not near a source given up. */
	static BlockPos pickHeard(List<net.minecraft.world.phys.Vec3> nearestFirst, BlockPos at, List<BlockPos> dropped) {
		for (net.minecraft.world.phys.Vec3 point : nearestFirst) {
			BlockPos cell = BlockPos.containing(point);
			if (cell.getY() > at.getY() || horizontal(cell, at) < 3) continue;
			if (dropped.stream().anyMatch(gone -> gone.distManhattan(cell) <= 6)) continue;
			return cell;
		}
		return null;
	}

	private void dropHeard(String why) {
		if (notes.size() < 8) notes.add("left the lava heard at " + cell(heardSteer) + " (" + why + ")");
		heardDropped.add(heardSteer);
		heardSteer = null;
	}

	/** Blocks still to go to heard lava: across, plus the height above its surface, so standing over a deep pool is not there. */
	static int heardLeft(BlockPos heard, BlockPos at) {
		return horizontal(heard, at) + Math.max(0, at.getY() - heard.getY() - 1);
	}

	private static int horizontal(BlockPos a, BlockPos b) {
		return Math.max(Math.abs(a.getX() - b.getX()), Math.abs(a.getZ() - b.getZ()));
	}

	/** The step shape while turning toward heard lava: level lava is tunnelled to, lava 2+ below is reached by stairs. */
	private Pattern heardShape(BlockPos at) {
		if (heardSteer == null || twoColumn) return null;
		return heardShape(heardSteer, at, active);
	}

	private Pattern stepShape() {
		return heardStep != null ? heardStep : levelStep ? Pattern.TUNNEL : active;
	}

	static Pattern heardShape(BlockPos heard, BlockPos at, Pattern active) {
		if (active == Pattern.SHAFT || active == Pattern.STAIRS_UP) return null;
		return heard.getY() - at.getY() <= -2 ? Pattern.STAIRS_DOWN : Pattern.TUNNEL;
	}

	private TickResult seen(ServerPlayer player, BlockPos at) {
		// Never handed back mid-fall or leaning over an edge.
		if (!player.onGround() || phase == Phase.SHAFT_FALL || phase == Phase.PLACE) return null;
		return exposesLava() ? foundLava(player, at) : targetSeen(player, at);
	}

	private TickResult targetSeen(ServerPlayer player, BlockPos at) {
		releaseInput();
		return TickResult.succeeded("TARGET_SEEN", summary(player, stopWhenSeen + " seen at " + cell(at) + ", "
				+ fmt(Math.sqrt(at.distToCenterSqr(player.getEyePosition()))) + " blocks away (dy" + signed(at.getY() - player.blockPosition().getY()) + ")"
				+ ("minecraft:lava".equals(stopWhenSeen) ? lavaOptions(player, at) : "")));
	}

	@Override
	public void cancel(ServerPlayer player) {
		cancelWalks(player);
		releaseInput();
	}

	private void cancelWalks(ServerPlayer player) {
		if (waterExit != null) waterExit.cancel(player);
		if (backWalk != null) backWalk.cancel(player);
		backWalk = null;
	}

	@Override
	public void resumed(ServerPlayer player) {
		if (waterExit != null) waterExit.resumed(player);
		if (backWalk != null) backWalk.resumed(player);
	}

	/** Eyes just under with a block on its way into the leak: with breath to spare it goes in first, or the leak stays open. */
	private boolean finishesSeal(ServerPlayer player) {
		return !waterExit.running() && sealing && phase == Phase.PLACE && player.getAirSupply() > SEAL_AIR;
	}

	/** dig.leaveWater: out onto dry footing first, then on to the same goal from there. */
	private TickResult leaveWater(ServerPlayer player, long nowEpochMs) {
		if (!waterExit.running()) {
			floodedAt = feet != null ? feet.getY() : tunnelY != null ? tunnelY : startY;
			if (backWalk != null) backWalk.cancel(player);
			backWalk = null;
			releaseInput();
		}
		DigWaterExit.State state = waterExit.tick(player, nowEpochMs, timeoutMs - (nowEpochMs - startedAt));
		if (state == DigWaterExit.State.RUNNING) return TickResult.running(progress(player));
		if (state == DigWaterExit.State.FAILED) return stop(player, "WATER_AHEAD", "The body went under water at " + cell(waterExit.wentUnder())
				+ " and found no way out (" + waterExit.how() + ")");
		BlockPos dry = feetCell(player);
		// A tunnel has one height, and its goal does not look at it: from another height it would be another tunnel.
		if (pattern == Pattern.TUNNEL && dry.getY() != floodedAt) return stop(player, "WATER_AHEAD", "The tunnel flooded at " + cell(waterExit.wentUnder())
				+ "; the body got out at y" + dry.getY() + ", not the tunnel's y" + floodedAt);
		if (notes.size() < 8) notes.add("got out of water at " + cell(waterExit.wentUnder()) + " and dug on from " + cell(dry));
		if (offPillar != null) { active = offPillar; offPillar = null; }
		else if (active == Pattern.SHAFT) { twoColumn = true; active = Pattern.STAIRS_DOWN; }
		List<Direction> ways = DigWaterExit.ways(waterExit.wentUnder(), dry, heading, towardTarget(targetX, targetZ, dry));
		heading = ways.stream().filter(way -> !wetStep(player, dry, way)).findFirst().orElse(ways.getFirst());
		offCourse = true;
		detourSteps = DETOUR_STEPS;
		feet = dry;
		restartHere();
		return TickResult.running(progress(player));
	}

	/** Whether the first step that way opens onto water the eye has seen. */
	private boolean wetStep(ServerPlayer player, BlockPos from, Direction way) {
		SeenTerrain.Reader<BlockState> seen = SeenTerrain.of(player);
		for (BlockPos cell : stepCells(active, from, way)) for (Direction side : Direction.values()) {
			BlockPos beside = cell.relative(side);
			BlockState known = seen.known(beside.getX(), beside.getY(), beside.getZ());
			if (known != null && known.getFluidState().is(FluidTags.WATER)) return true;
		}
		return false;
	}

	/** Forgets the step in progress: the next plan starts from where the body stands. */
	private void restartHere() {
		sealing = turnAfterSeal = floorAfterPlace = mineAfterPlace = crossNext = closing = false;
		if (behind != null) behind.brokenOff();
		if (over != null) over.drop();
		crossSteps = 0;
		mining = null;
		triedAt = null;
		lastStepHeading = null;
		if (round != null) round.forget();
		phase = Phase.START;
		phaseTicks = 0;
	}


	private TickResult danger(ServerPlayer player) {
		float health = player.getHealth();
		boolean gettingOut = gettingOut();
		if (health < lastHealth - 0.01F) {
			String source = player.getLastDamageSource() == null ? "unknown" : player.getLastDamageSource().getMsgId();
			// The fall the dig chose to take (a drop into a cave onto seen ground) is the expected damage, not a surprise.
			if (plannedFall > 0.0F && "fall".equals(source) && lastHealth - health <= plannedFall + 1.0F) {
				plannedFall = 0.0F;
			} else if (over != null && "inWall".equals(source) && !player.isInWall() && health > LOW_HEALTH
					&& lastHealth - health <= FALLEN_DAMAGE && fallenOn++ < MAX_FALLEN_ON) {
				// Gravel fell on the head and is dug away again: the dig goes on, a few times and never on low health.
				if (notes.size() < 8) notes.add("dug free of a fallen block at " + cell(player.blockPosition()));
			} else if (!gettingOut || !"drown".equals(source)) {
				return stop(player, "DAMAGE_TAKEN", "Took " + fmt(lastHealth - health) + " damage (" + source + "); health " + fmt(health));
			}
		}
		lastHealth = health;
		// Stopping now would leave the body under water: mobs are the way out's own to judge, the rest waits for dry ground.
		if (gettingOut) return null;
		// Eyes under water: the breath is running out, so the model decides.
		if (player.isUnderWater() && (heldEnd != null || waterExit == null || !waterExit.handles(player))) return stop(player, "WATER_AHEAD", "The body is under water at " + cell(player.blockPosition())
				+ " (air " + player.getAirSupply() + "/" + player.getMaxAirSupply() + "); not digging on");
		if (health <= LOW_HEALTH && !(startHealth <= LOW_HEALTH)) return stop(player, "LOW_HEALTH", "Health " + fmt(health) + " is at or below " + fmt(LOW_HEALTH));
		if (player.getFoodData().getFoodLevel() <= LOW_FOOD)
			return stop(player, "LOW_FOOD", "Food " + player.getFoodData().getFoodLevel() + " is at or below " + LOW_FOOD + " (no sprinting or healing soon)");
		// Breath first: the way out of the water begins this tick, and what is near is judged from dry ground.
		if (waterExit != null && waterExit.handles(player)) return null;
		// Mid-drop nothing can be done about a mob; the stop waits for the landing.
		if (player.tickCount % 5 == 0 && (plannedFall <= 0.0F || player.onGround()) && phase != Phase.SHAFT_FALL) {
			Mob nearest = threat(player, climbsPast(active, heldEnd != null));
			if (nearest != null) return stop(player, "HOSTILE_NEAR", BuiltInRegistries.ENTITY_TYPE.getKey(nearest.getType()) + " " + nearest.getUUID()
					+ " at " + cell(nearest.blockPosition()) + ", " + fmt(player.distanceTo(nearest)) + " blocks away");
		}
		return null;
	}

	/** A climb goes on past a mob behind it ({@link #stopsClimb}); one that stands waiting for a drop does not. */
	static boolean climbsPast(Pattern active, boolean waiting) {
		return active == Pattern.STAIRS_UP && !waiting;
	}

	/** The nearest mob that stops the dig, or null. */
	private Mob threat(ServerPlayer player, boolean climbing) {
		return player.level().getEntitiesOfClass(Mob.class, player.getBoundingBox().inflate(HOSTILE_RANGE),
				mob -> player.distanceTo(mob) <= HOSTILE_RANGE && ThreatPerception.isSensedThreat(player, mob)
						&& stopsDig(player, mob, hostileDistances, false, climbing))
				.stream().min((a, b) -> Double.compare(player.distanceTo(a), player.distanceTo(b))).orElse(null);
	}

	/** How much nearer than when first sensed a hunting mob must be to count as closing in, however slowly. */
	static final double CLOSED_TOTAL = 1.0D;

	static boolean stopsDig(double distance, Double previous, Double first, boolean hunting, boolean sight, boolean ranged) {
		return stops(distance, previous, first, hunting, sight, ranged, true);
	}

	static boolean stopsVein(double distance, Double previous, Double first, boolean hunting, boolean sight, boolean ranged) {
		return stops(distance, previous, first, hunting, sight, ranged, false);
	}

	private static boolean stops(double distance, Double previous, Double first, boolean hunting, boolean sight, boolean ranged, boolean needSight) {
		if (distance <= DIG_CLOSE) return true;
		if (needSight ? !hunting || !sight : !hunting && !sight) return false;
		// A ranged mob hits from where it stands, once it sees the body.
		if (ranged && sight) return true;
		return previous != null && previous - distance >= TravelStops.CLOSING_STEP || first != null && first - distance >= CLOSED_TOTAL;
	}

	/**
	 * Climbing out, only a mob within {@link #DIG_CLOSE} stops the dig: standing still hands a chaser the stair, where a
	 * player climbs on and fights if it catches up.
	 */
	static boolean stopsClimb(double distance, Double previous, Double first, boolean hunting, boolean sight, boolean ranged) {
		return distance <= DIG_CLOSE;
	}

	static boolean stopsDig(ServerPlayer player, Mob mob, java.util.Map<java.util.UUID, double[]> seen, boolean vein) {
		return stopsDig(player, mob, seen, vein, false);
	}

	static boolean stopsDig(ServerPlayer player, Mob mob, java.util.Map<java.util.UUID, double[]> seen, boolean vein, boolean climbing) {
		double distance = player.distanceTo(mob);
		double[] row = seen.get(mob.getUUID());
		Double first = row == null ? null : row[0], previous = row == null ? null : row[1];
		seen.put(mob.getUUID(), new double[] {row == null ? distance : row[0], distance});
		boolean hunting = mob.getTarget() == player || player.getLastHurtByMob() == mob;
		boolean sight = mob.getSensing().hasLineOfSight(player);
		String type = BuiltInRegistries.ENTITY_TYPE.getKey(mob.getType()).toString();
		boolean ranged = TravelStops.RANGED.contains(type) || type.endsWith("guardian") || ThreatPerception.isRanged(mob);
		boolean stops = vein ? stopsVein(distance, previous, first, hunting, sight, ranged)
				: climbing ? stopsClimb(distance, previous, first, hunting, sight, ranged) : stopsDig(distance, previous, first, hunting, sight, ranged);
		// One that cannot get to the body digs on past it, as for a walk (TravelStops.cannotReach).
		return stops && !TravelStops.cannotReach(player, mob);
	}


	/** The cell the feet stand in; on mud or another floor a little lower than its block (dig.soundFloor) that is the one over it. */
	private static BlockPos feetCell(ServerPlayer player) {
		BlockPos at = player.blockPosition();
		boolean sunk = DigSoundFloor.enabled() && DigSoundFloor.sunken(player.getY()) && !passable(player.level(), at, player.level().getBlockState(at));
		return sunk ? at.above() : at;
	}

	private TickResult plan(ServerPlayer player) {
		if (!player.onGround()) {
			if (++phaseTicks > 40) return stop(player, "DIG_STUCK", "The body is not standing on a block");
			hold(player, 0.0F, false, false, player.getYRot(), player.getXRot());
			return TickResult.running(progress(player));
		}
		feet = feetCell(player);
		// Leaning over an edge, the body may rest on a neighbouring block: step back onto it so no cut takes it away.
		if (!standable(player.level(), feet.below(), player.level().getBlockState(feet.below()))) {
			BlockPos support = supportColumn(player);
			if (support != null) return startRecenter(player, support, Phase.START);
		}
		TickResult closes = behind == null ? null : closeBehind(player);
		if (closes != null) return closes;
		if (goalReached(feet)) return done(player);
		if (blocksMined >= maxBlocks) {
			releaseInput();
			return TickResult.succeeded("DIG_LIMIT_REACHED", summary(player, "Mined the maxBlocks limit of " + maxBlocks + " before the goal; call dig_to again to go on"));
		}
		Direction toward = towardTarget(targetX, targetZ, feet);
		if ((targetX != null || targetZ != null) && detourSteps <= 0 && turnsAtColumn(active)) heading = stairHeading(toward, heading, lastStepHeading);
		else if (toward != null && detourSteps <= 0) heading = toward;
		// A tunnel ordered by direction alone goes back to it once round the water, never over its own cut.
		if (offCourse && ordered != null && detourSteps <= 0) {
			boolean behind = heading == ordered.getOpposite();
			heading = behind ? ordered.getClockWise() : ordered;
			if (behind) detourSteps = DETOUR_STEPS;
			offCourse = behind;
		}
		if (twoColumn && lastStepHeading != null && detourSteps <= 0 && !crossNext) heading = lastStepHeading.getOpposite();
		if (offPillar != null) leavePillar(player);
		if (over != null && over.running()) {
			over.count(blocksMined, dev.agaminggod.mineagen.server.runtime.GameClock.nowMs());
			Direction level = over.next(feet);
			if (level != null) {
				heading = level;
				crossNext = true;
			} else if (over.running()) {
				heading = over.arrives();
				crossNext = false;
				crossSteps = 0;
			} else {
				// Off the way: its level steps are no crossing to go on with.
				crossSteps = 0;
			}
		}
		// A body off the middle of its block stands against the wall beside the opening and cannot lean out to lay a floor.
		if ((over != null || roundsLava()) && (crossNext || round != null && round.level() && active == Pattern.STAIRS_UP)) {
			Vec3 center = Vec3.atBottomCenterOf(feet);
			double aside = heading.getAxis() == Direction.Axis.X ? player.getZ() - center.z : player.getX() - center.x;
			if (Math.abs(aside) >= 0.2D) {
				return startRecenter(player, feet, Phase.START);
			}
		}
		// A detour along a cave keeps the stairs' shape (and their turn-or-drop at the next opening); only the aim waits.
		Pattern heardShape = heardShape(feet);
		heardStep = crossNext ? null : heardShape;
		if (heardShape != null && detourSteps <= 0) {
			Direction toHeard = towardTarget(heardSteer.getX(), heardSteer.getZ(), feet);
			heading = heardShape == Pattern.STAIRS_DOWN ? stairHeading(toHeard, heading, lastStepHeading) : toHeard != null ? toHeard : heading;
		}
		if (plannedFall > 0.0F && steps > dropStep + 1) plannedFall = 0.0F;
		sealsThisStep = 0;
		if (active == Pattern.SHAFT && offPillar == null && feet.getY() <= maxShaftY) {
			// Lava lakes are common down here: steep_down sees each floor before standing on it.
			active = Pattern.STEEP_DOWN;
			shaftEndY = feet.getY();
		}
		if (active == Pattern.SHAFT) {
			TickResult shaft = planShaft(player);
			if (shaft != null) return shaft;
		}
		levelStep = round != null && round.level() && active == Pattern.STAIRS_UP;
		Pattern shape = crossNext || levelStep ? Pattern.TUNNEL : heardShape != null ? heardShape : active;
		cells = stepCells(shape, feet, heading);
		BlockState atFeet = player.level().getBlockState(feet);
		if (shape == Pattern.SHAFT && !open(player.level(), feet, atFeet) && atFeet.getFluidState().isEmpty()) cells = List.of(feet, feet.below());
		next = stepTarget(shape, feet, heading);
		// Out of the ground (judged before this step cuts, which could open its own sky): nothing to dig, a floor in dry
		// air and open sky here and over the step. A player stops digging and walks on; under an overhang the climb goes on.
		if (shape == Pattern.STAIRS_UP && !climbsInTheOpen) {
			ServerLevel level = player.level();
			BlockPos step = next.below();
			BlockState floorState = level.getBlockState(step);
			boolean cellsOpen = cells.stream().allMatch(cell -> { BlockState in = level.getBlockState(cell); return passable(level, cell, in) && in.getFluidState().isEmpty(); });
			if (outInTheOpen(standable(level, step, floorState), floorState.getFluidState().isEmpty(), cellsOpen,
					() -> dev.agaminggod.mineagen.server.perception.ServerObservationCollector.skyOpenAt(level, feet.above())
							&& dev.agaminggod.mineagen.server.perception.ServerObservationCollector.skyOpenAt(level, next.above())
							&& !groundRisesAhead(next, heading, column -> level.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, column.getX(), column.getZ()))))
				return outInTheOpen(player);
		}
		openBefore.clear();
		SeenTerrain.Reader<BlockState> seen = SeenTerrain.of(player);
		for (BlockPos cell : cells) for (Direction side : Direction.values()) {
			BlockPos neighbour = cell.relative(side);
			BlockState known = seen.known(neighbour.getX(), neighbour.getY(), neighbour.getZ());
			if (known != null && passable(player.level(), neighbour, known)) openBefore.add(neighbour);
		}
		refills = 0;
		clearTicks = 0;
		spikeTicks = 0;
		dugFloor = null;
		fromLava = false;
		cellIndex = 0;
		mining = null;
		phaseTicks = 0;
		phase = Phase.MINE;
		return mine(player);
	}

	/** Pickaxe uses a lava search keeps for the work at depth after the way down; the coordinator's stair budget keeps the same. */
	static final int LAVA_SEARCH_RESERVE = 160;
	/** Blocks two-column stairs cut per level: each turns back, so the top cell is the column just left, already open. */
	static final int STAIR_USES_PER_DEPTH = 2;

	/** Whether the pickaxes can pay for stairs the rest of the way down and keep {@link #LAVA_SEARCH_RESERVE}; else the shaft goes on. */
	static boolean stairsAffordable(long uses, int depthLeft) {
		return uses >= (long) STAIR_USES_PER_DEPTH * Math.max(0, depthLeft) + LAVA_SEARCH_RESERVE;
	}

	/** Uses left on every carried tool that harvests {@code state}; an unbreakable one counts as plenty. */
	private static long pickaxeUses(ServerPlayer player, BlockState state) {
		long uses = 0;
		for (int slot = 0; slot < 36; slot++) {
			ItemStack stack = player.getInventory().getItem(slot);
			if (stack.isEmpty() || !stack.isCorrectToolForDrops(state) || stack.getDestroySpeed(state) <= 1.0F) continue;
			if (!stack.isDamageableItem()) return Long.MAX_VALUE / 2;
			uses += (long) Math.max(0, stack.getMaxDamage() - stack.getDamageValue()) * stack.getCount();
		}
		return uses;
	}

	/**
	 * Before the shaft breaks the block underfoot: centre on it, and refuse when the seen column under it holds lava, water
	 * or a drop past a safe fall. A lava search that can afford it ({@link #stairsAffordable}) goes on as two-column stairs
	 * when the next floor is open or hidden. Null goes on to mine the block underfoot.
	 */
	private TickResult planShaft(ServerPlayer player) {
		Vec3 center = Vec3.atBottomCenterOf(feet);
		if (Math.hypot(center.x - player.getX(), center.z - player.getZ()) > 0.2D) return startRecenter(player, feet, Phase.START);
		SeenTerrain.Reader<BlockState> seen = SeenTerrain.of(player);
		BlockPos floor = feet.below();
		boolean noClutch = !acceptUnseenBelow && evaporates(player, floor);
		boolean checkingLavaFloor = offPillar == null && !acceptUnseenBelow && "minecraft:lava".equals(stopWhenSeen)
				&& stairsAffordable(pickaxeUses(player, player.level().getBlockState(floor)), feet.getY() - (targetY != null ? targetY : maxShaftY));
		for (int depth = 1; depth <= 24; depth++) {
			BlockPos at = floor.below(depth);
			BlockState state = seen.known(at.getX(), at.getY(), at.getZ());
			if (checkingLavaFloor && depth == 1 && (state == null || !seen.seesNow(at.getX(), at.getY(), at.getZ())
					|| passable(player.level(), at, state) && state.getFluidState().isEmpty())) {
				// Open the next floor beside the body and check it from the block still supporting the body.
				twoColumn = true;
				active = Pattern.STAIRS_DOWN;
				return TickResult.running(progress(player));
			}
			if (state == null) {
				if (noClutch) return stop(player, "UNSEEN_BELOW", "Nothing under the floor at " + cell(floor) + " is seen " + (depth == 1 ? "" : "past "
						+ (depth - 1) + " open block(s) ") + "and water evaporates here, so breaking it may drop the body into a cave or lava;"
						+ " not breaking it (steep_down or stairs_down see each step first; an explicit throughCaves:true breaks it anyway)");
				break;
			}
			if (state.getFluidState().is(FluidTags.LAVA))
				return stop(player, "LAVA_AHEAD", "Lava seen at " + cell(at) + " under the floor at " + cell(floor) + "; not breaking it");
			if (state.getFluidState().is(FluidTags.WATER))
				return stop(player, "WATER_AHEAD", "Water seen at " + cell(at) + " under the floor at " + cell(floor) + "; not breaking it");
			if (!passable(player.level(), at, state)) {
				if (depth > SAFE_FALL) {
					TickResult moved = moveToSolidColumn(player, seen, depth);
					if (moved != null) return moved;
					return stop(player, "CAVE_OPENING", "Breaking the floor at " + cell(floor) + " drops " + depth
							+ " blocks into a cave onto " + shortId(state) + " at " + cell(at) + "; not breaking it");
				}
				break;
			}
			if (depth == 24) {
				TickResult moved = moveToSolidColumn(player, seen, depth);
				if (moved != null) return moved;
				return stop(player, "CAVE_OPENING", "Breaking the floor at " + cell(floor) + " drops through more than 24 blocks of open air"
						+ " (a cave, or the open sky under a bridge or ledge); not breaking it, and no column known to be solid underneath is within "
						+ SHAFT_MOVE_REACH + " blocks straight along this level");
			}
		}
		return null;
	}

	/** What the body knows of one cell for {@link #solidColumnAlong}: seen open, seen solid, or not known. */
	enum Ground { OPEN, SOLID, UNKNOWN }

	/**
	 * Open air under the shaft's floor: a player on a bridge from a pillar top digs down the pillar. Walks crouched to the
	 * nearest column known solid three blocks down, once per dig_to; null when there is none.
	 */
	private TickResult moveToSolidColumn(ServerPlayer player, SeenTerrain.Reader<BlockState> seen, int depth) {
		if (shaftMoved || targetX != null || targetZ != null) return null;
		ServerLevel level = player.level();
		dev.agaminggod.mineagen.server.perception.RouteMemory route = dev.agaminggod.mineagen.server.perception.RouteMemory.of(player);
		String dimension = dev.agaminggod.mineagen.server.perception.RouteMemory.point(player).dimension();
		BlockPos column = solidColumnAlong(feet, SHAFT_MOVE_REACH, at -> {
			BlockState state = seen.known(at.getX(), at.getY(), at.getZ());
			if (state == null) return Ground.UNKNOWN;
			if (passable(level, at, state)) return Ground.OPEN;
			return standable(level, at, state) && state.getFluidState().isEmpty() ? Ground.SOLID : Ground.UNKNOWN;
		}, at -> route.stood(new dev.agaminggod.mineagen.server.perception.WalkedRoute.Point(dimension, at.getX(), at.getY(), at.getZ())));
		if (column == null) return null;
		shaftMoved = true;
		int distance = feet.distManhattan(column);
		if (notes.size() < 8) notes.add("open air " + (depth >= 24 ? "more than 24" : Integer.toString(depth)) + " blocks deep under " + cell(feet.below())
				+ ", so walked " + distance + " blocks to dig down the solid column at " + cell(column.below()) + " instead");
		recenterTicks = MOVE_TICKS + MOVE_TICKS_PER_BLOCK * distance;
		return startRecenter(player, column, Phase.START);
	}

	/**
	 * The nearest standing cell straight along a side of {@code feet} whose column holds three blocks down, or null. An
	 * unseen block counts as solid when the body once stood above it (a pillar's own blocks); one seen open never does.
	 */
	static BlockPos solidColumnAlong(BlockPos feet, int reach, java.util.function.Function<BlockPos, Ground> ground,
			java.util.function.Predicate<BlockPos> stood) {
		BlockPos best = null;
		int bestDistance = Integer.MAX_VALUE;
		for (Direction side : Direction.Plane.HORIZONTAL) {
			for (int distance = 1; distance <= reach && distance < bestDistance; distance++) {
				BlockPos at = feet.relative(side, distance);
				if (!standingCell(at, ground, stood)) break;
				if (heldBelow(at.below(2), ground, stood) && heldBelow(at.below(3), ground, stood)) {
					best = at;
					bestDistance = distance;
					break;
				}
			}
		}
		return best;
	}

	private static boolean standingCell(BlockPos at, java.util.function.Function<BlockPos, Ground> ground, java.util.function.Predicate<BlockPos> stood) {
		Ground feetCell = ground.apply(at), head = ground.apply(at.above()), floor = ground.apply(at.below());
		if (feetCell == Ground.SOLID || head == Ground.SOLID || floor == Ground.OPEN) return false;
		return feetCell == Ground.OPEN && head == Ground.OPEN && floor == Ground.SOLID || stood.test(at);
	}

	private static boolean heldBelow(BlockPos block, java.util.function.Function<BlockPos, Ground> ground, java.util.function.Predicate<BlockPos> stood) {
		Ground known = ground.apply(block);
		return known == Ground.SOLID || known == Ground.UNKNOWN && stood.test(block.above());
	}

	/** Whether water placed at {@code at} evaporates (vanilla's ultrawarm rule, the Nether). */
	static boolean evaporates(ServerPlayer player, BlockPos at) {
		return player.level().environmentAttributes().getValue(net.minecraft.world.attribute.EnvironmentAttributes.WATER_EVAPORATES, at);
	}

	/**
	 * The cells one step opens, top first so a loose block above lands in a cell still to be cleared. Only the shaft
	 * breaks the block the body stands on: the stairs never dig straight down.
	 */
	static List<BlockPos> stepCells(Pattern pattern, BlockPos feet, Direction heading) {
		BlockPos ahead = feet.relative(heading);
		return switch (pattern) {
			case STAIRS_DOWN -> List.of(ahead.above(), ahead, ahead.below());
			// Two blocks down per step: 2 blocks mined per level instead of 3, not walkable back up.
			case STEEP_DOWN -> List.of(ahead.above(), ahead, ahead.below(), ahead.below(2));
			// Ahead first; the jump headroom over the body last. From a two-high pocket the head cell is hidden until then.
			case STAIRS_UP -> List.of(ahead.above(), ahead.above(2), feet.above(2));
			case TUNNEL -> List.of(ahead.above(), ahead);
			// Straight down: the block the body stands on, broken only with the body centred over it.
			case SHAFT -> List.of(feet.below());
		};
	}

	static BlockPos stepTarget(Pattern pattern, BlockPos feet, Direction heading) {
		BlockPos ahead = feet.relative(heading);
		return switch (pattern) {
			case STAIRS_DOWN -> ahead.below();
			case STEEP_DOWN -> ahead.below(2);
			case STAIRS_UP -> ahead.above();
			case TUNNEL -> ahead;
			case SHAFT -> feet.below();
		};
	}

	private boolean goalReached(BlockPos at) {
		return switch (pattern) {
			case STAIRS_DOWN, STEEP_DOWN, SHAFT -> at.getY() <= targetY;
			case STAIRS_UP -> at.getY() >= targetY;
			case TUNNEL -> (targetX != null || targetZ != null)
					&& (targetX == null || at.getX() == targetX) && (targetZ == null || at.getZ() == targetZ);
		};
	}

	private static boolean turnsAtColumn(Pattern pattern) {
		return pattern == Pattern.STAIRS_DOWN || pattern == Pattern.STEEP_DOWN || pattern == Pattern.STAIRS_UP;
	}

	/**
	 * The heading of the next stair step toward an x/z goal. At or past the goal's column the stairs turn a corner instead
	 * of going back over the flight just dug, which would cut out the steps above: a 2x2 spiral, as a player digs one.
	 */
	static Direction stairHeading(Direction toward, Direction heading, Direction lastStep) {
		if (lastStep != null && (toward == null || toward == lastStep.getOpposite())) return lastStep.getClockWise();
		return toward != null ? toward : heading;
	}

	static Direction towardTarget(Integer targetX, Integer targetZ, BlockPos at) {
		int dx = targetX == null ? 0 : targetX - at.getX();
		int dz = targetZ == null ? 0 : targetZ - at.getZ();
		if (dx == 0 && dz == 0) return null;
		if (Math.abs(dx) >= Math.abs(dz)) return dx > 0 ? Direction.EAST : Direction.WEST;
		return dz > 0 ? Direction.SOUTH : Direction.NORTH;
	}


	/** A step can flood several ticks after it opened, while the pick is already swinging at the roof. */
	static BlockPos stairPlug(Pattern pattern, List<BlockPos> step, BlockPos refilled) {
		if (pattern != Pattern.STAIRS_UP) return null;
		BlockPos opening = step.getFirst();
		return refilled.equals(opening) || refilled.equals(opening.above()) ? opening : null;
	}

	/** Keep the ceiling intact and close the opening at eye level, then stop. A new climb may choose this heading again. */
	private TickResult closeFloodedStep(ServerPlayer player, BlockPos opening) {
		String why = "Water flowed into the step at " + cell(opening) + "; stopped before opening the roof";
		if (sealFluids && sealsThisStep < MAX_SEALS_PER_STEP && seals < MAX_SEALS
				&& !isBody(player, opening) && player.level().getBlockState(opening).canBeReplaced()) {
			String block = filler(player);
			Direction face = block == null ? null : supportFace(player, opening);
			if (face != null && round != null) {
				blockedCell = opening;
				return sealAndTurn(player, opening, face, block, why);
			}
			if (face != null) return startPlace(player, opening, face, block, "WATER_AHEAD", why);
		}
		return stop(player, "WATER_AHEAD", why);
	}

	private TickResult mine(ServerPlayer player) {
		ServerLevel level = player.level();
		for (int index = 0; index < cellIndex; index++) {
			BlockState above = level.getBlockState(cells.get(index));
			if (above.getFluidState().is(FluidTags.WATER)) {
				BlockPos plug = stairPlug(active, cells, cells.get(index));
				if (plug != null && !level.getBlockState(cells.getLast()).canBeReplaced()) return closeFloodedStep(player, plug);
			}
			if (!open(level, cells.get(index), above) && above.getFluidState().isEmpty()) {
				if (above.getBlock() instanceof FallingBlock) refills++;
				cellIndex = index;
				mining = null;
				break;
			}
		}
		while (cellIndex < cells.size()) {
			BlockPos cell = cells.get(cellIndex);
			BlockState state = level.getBlockState(cell);
			if (state.getFluidState().is(FluidTags.LAVA)) return fluidStop(player, cell, cell, true);
			if (state.getFluidState().is(FluidTags.WATER)) return fluidStop(player, cell, cell, false);
			if (!open(level, cell, state)) break;
			cut.add(cell);
			cellIndex++;
			if (mining != null) {
				// Carpet's held attack broke it since the last tick.
				blocksMined++;
				minedCounts.merge(shortId(mining), 1, Integer::sum);
				if (isOre(mining)) { noteOre(blockId(mining), cell); minedOreCells.add(cell.immutable()); }
				if (player.gameMode instanceof dev.agaminggod.mineagen.server.runtime.ServerActionExecutor.BlockBreakReceiptAccess access) {
					var receipt = access.mineagen$getBlockBreakReceipt();
					if (isOre(mining) && receipt != null && receipt.position().equals(cell) && receipt.outcome() != null && receipt.outcome().tool().missingCorrectTool())
						notes.add(blockId(mining) + " at " + cell(cell) + " yielded no block drops (wrong tool)");
				}
				mining = null;
				// A shaft's broken floor drops the body at once: what it opened onto is judged on landing.
				TickResult shown = active == Pattern.SHAFT ? null : fluidShown(player, cell);
				if (shown != null) return shown;
			}
		}
		if (cellIndex >= cells.size()) {
			if (active == Pattern.SHAFT) {
				shaftFrom = feet;
				landedTicks = 0;
				phase = Phase.SHAFT_FALL;
				phaseTicks = 0;
				return shaftFall(player);
			}
			phase = Phase.SETTLE_FALL;
			phaseTicks = 0;
			return settleFall(player);
		}
		BlockPos cell = cells.get(cellIndex);
		BlockState state = level.getBlockState(cell);
		if (mining == null) {
			if (round != null && round.holdsWater(cell)) {
				fromLava = round.holdsLava(cell);
				afterPlace = "The block at " + cell(cell) + (fromLava ? " holds lava back" : " holds water back");
				blockedCell = cell;
				return turnFromWater(player);
			}
			if (round == null && behind != null && behind.walls().contains(cell))
				return stop(player, "LAVA_AHEAD", "The block at " + cell(cell) + " was put there against lava; not breaking it");
			// What a player checks before swinging at the next cell: lava seen or heard beside it, water seen beside it.
			String lava = environment.lavaBehind(player, cell);
			if (lava != null && sealFluids) {
				BlockPos visible = seenFluidBeside(player, cell, true);
				if (visible != null) return fluidStop(player, cell, visible, true);
			}
			if (lava != null && lava.startsWith("heard") && opensPastHeard(player, cell)) {
				if (notes.size() < 8 && (!roundsLava() && !exposesLava() || notes.stream().noneMatch(note -> note.startsWith("opened ")))) notes.add("opened " + blockId(state) + " at " + cell(cell) + " with lava " + lava + ", block in hand to plug it");
				lava = null;
			}
			if (lava != null && (roundsLava() || round != null && exposesLava())) {
				blockedCell = cell;
				return turnFromLava(player, "Lava is " + lava + "; left " + blockId(state) + " at " + cell(cell) + " in place");
			}
			if (lava != null) return stop(player, "LAVA_AHEAD", "Lava is " + lava + "; not breaking " + blockId(state) + " at " + cell(cell));
			BlockPos water = seenFluidBeside(player, cell, false);
			if (water != null) return fluidStop(player, cell, water, false);
			if (active != Pattern.SHAFT && restsOnlyOn(player, cell)) return startRecenter(player, feet, Phase.MINE);
			TickResult roof = looseRoofOverBody(player, cell, state);
			if (roof != null) return roof;
			if (state.getDestroySpeed(level, cell) < 0.0F) return stop(player, "UNBREAKABLE", blockId(state) + " at " + cell(cell) + " cannot be broken");
			if (refills > MAX_REFILLS_PER_STEP)
				return stop(player, "FALLING_BLOCKS", "Loose blocks keep falling into " + cell(cell) + " (" + refills + " refills this step); "
						+ blockId(state) + " above");
			TickResult room = inventoryRoom(player, cell, state);
			if (room != null) return room;
			mining = state;
			miningTicks = 0;
			aimTicks = 0;
		} else if (!state.equals(mining)) {
			if (state.getBlock() instanceof FallingBlock) refills++;
			mining = null;
			return TickResult.running(progress(player));
		}
		int selected = player.getInventory().getSelectedSlot();
		Vec3 aim = dev.agaminggod.mineagen.server.runtime.TargetSightline.block(level, net.minecraft.world.phys.shapes.CollisionContext.of(player),
				player.getEyePosition(), cell, player.blockInteractionRange(), null);
		if (aim == null) {
			// Hidden behind the lip of the cut: crouch forward to the edge and look down, as a player leans over.
			if (++aimTicks > AIM_TICKS * 2) return stop(player, "DIG_STUCK", "No part of " + blockId(state) + " at " + cell(cell) + " is in reach and view");
			AgentInputState look = AgentInputStates.lookingAt(player, Vec3.atCenterOf(cell), 0.0F, 0.0F, false, false, false, false, false, InteractionHand.MAIN_HAND);
			applyInput(player, aimTicks > 4 ? 1.0F : 0.0F, false, true, false, AgentInputStates.turnYaw(player.getYRot(), look.yaw()),
					AgentInputStates.turnPitch(player.getXRot(), look.pitch()), selected);
			return TickResult.running(progress(player));
		}
		// The best hotbar tool first: a stone pickaxe in hand must not stop the dig at diamond ore with an iron one carried.
		int slot = toolSlot(player, state);
		String harvestStop = slot >= 0 ? null : dev.agaminggod.mineagen.server.runtime.OreHarvestFacts.stopReason(player, state, cell);
		if (harvestStop != null) {
			TickResult past = DigRoundOre.enabled() && !DigRoundOre.sameOre(blockId(state), stopWhenSeen) ? roundOre(player, cell, state, harvestStop) : null;
			return past != null ? past : stop(player, "ORE_TOOL_REQUIRED", harvestStop);
		}
		if (slot == -2) return stop(player, "NO_TOOL", "No hotbar tool can harvest " + blockId(state) + " at " + cell(cell) + toolHint(player, state));
		if (slot == -3) return stop(player, "TOOL_WORN", "Every hotbar tool for " + blockId(state) + " has " + MiningTools.WORN_USES + " or fewer uses left" + toolHint(player, state));
		if (slot >= 0) lastTool = itemId(player.getInventory().getItem(slot));
		selected = slot >= 0 ? slot : slot == MiningTools.KEEP ? MiningTools.sparingSlot(player.getInventory(), state, selected) : selected;
		AgentInputState look = AgentInputStates.lookingAt(player, aim, 0.0F, 0.0F, false, false, false, false, false, InteractionHand.MAIN_HAND);
		float yaw = AgentInputStates.turnYaw(player.getYRot(), look.yaw());
		float pitch = AgentInputStates.turnPitch(player.getXRot(), look.pitch());
		boolean onTarget = Tracer.rayTrace(player, 1.0F, player.blockInteractionRange(), false) instanceof BlockHitResult hit
				&& hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(cell);
		if (!onTarget && ++aimTicks > AIM_TICKS * 3) return stop(player, "DIG_STUCK", "The view did not settle on " + cell(cell));
		applyInput(player, 0.0F, false, false, onTarget, yaw, pitch, selected);
		// Lava running close by takes the hands off the dig again and again: go another way.
		if (onTarget && miningTicks == LAVA_WORRIED_TICKS && roundsLava() && lavaNear(player)) {
			miningTicks++;
			blockedCell = cell;
			TickResult away = turnFromLava(player, "Lava runs close to " + blockId(state) + " at " + cell(cell) + " and it does not break");
			if (away.state() == State.RUNNING) return away;
		}
		if (onTarget && ++miningTicks > 600) return stop(player, "DIG_STUCK", blockId(state) + " at " + cell(cell) + " did not break in 30 s");
		return TickResult.running(progress(player));
	}

	private TickResult fluidShown(ServerPlayer player, BlockPos cell) {
		BlockState inCell = player.level().getBlockState(cell);
		if (inCell.getFluidState().is(FluidTags.LAVA)) return fluidStop(player, cell, cell, true);
		if (inCell.getFluidState().is(FluidTags.WATER)) return fluidStop(player, cell, cell, false);
		SeenTerrain.Reader<BlockState> seen = SeenTerrain.of(player);
		for (Direction side : Direction.values()) {
			BlockPos neighbour = cell.relative(side);
			if (cut.contains(neighbour) || !seen.seesNow(neighbour.getX(), neighbour.getY(), neighbour.getZ())) continue;
			BlockState known = seen.known(neighbour.getX(), neighbour.getY(), neighbour.getZ());
			if (known == null || trickleAtBody(player, neighbour, known)) continue;
			if (known.getFluidState().is(FluidTags.LAVA)) return fluidStop(player, cell, neighbour, true);
			if (known.getFluidState().is(FluidTags.WATER)) return fluidStop(player, cell, neighbour, false);
		}
		return null;
	}

	/** Loose blocks the cut may have set falling (vanilla drops them two ticks later) over the step's floor or opened cells. */
	private boolean looseAhead(ServerLevel level) {
		if (level.getBlockState(next.below()).getBlock() instanceof FallingBlock) return true;
		for (BlockPos cell : cells) if (!inBodyColumn(cell) && looseRoof(level, cell)) return true;
		return false;
	}

	private TickResult looseRoofOverBody(ServerPlayer player, BlockPos cell, BlockState state) {
		ServerLevel level = player.level();
		if (active != Pattern.STAIRS_UP || !inBodyColumn(cell) || cell.getY() <= feet.getY() || !looseRoof(level, cell)) return null;
		BlockPos step = next.below();
		BlockState stepState = level.getBlockState(step);
		if (standable(level, step, stepState)) return null;
		String filler = filler(player);
		Direction face = filler == null || !stepState.canBeReplaced() || !stepState.getFluidState().isEmpty() ? null : supportFace(player, step);
		if (face != null) {
			mineAfterPlace = true;
			return startPlace(player, step, face, filler, null, null);
		}
		if (over != null && filler != null) {
			blockedCell = cell;
			TickResult turned = turnFrom(player, shortId(blockId(level.getBlockState(cell.above()))));
			if (turned != null) return turned;
		}
		return stop(player, "FALLING_BLOCKS", blockId(level.getBlockState(cell.above())) + " sits on " + blockId(state) + " at " + cell(cell)
				+ " over the body and the next step at " + cell(step) + " is " + blockId(stepState)
				+ (filler == null ? " with no plain block carried to place there" : " with no visible face to place a block against")
				+ "; not opening it, since the body could not step out from under the fall");
	}

	private boolean looseOverBody(ServerLevel level) {
		for (BlockPos cell : cells) if (inBodyColumn(cell) && looseRoof(level, cell)) return true;
		return false;
	}

	private boolean inBodyColumn(BlockPos cell) {
		return cell.getX() == feet.getX() && cell.getZ() == feet.getZ();
	}

	private boolean looseRoof(ServerLevel level, BlockPos cell) {
		BlockPos roof = cell.above();
		return !cells.contains(roof) && level.getBlockState(roof).getBlock() instanceof FallingBlock;
	}


	private TickResult settleFall(ServerPlayer player) {
		cut.addAll(cells);
		AABB column = new AABB(cells.getFirst()).minmax(new AABB(cells.getLast())).inflate(0.5D, 3.0D, 0.5D);
		boolean falling = !player.level().getEntitiesOfClass(FallingBlockEntity.class, column).isEmpty();
		if (falling && active == Pattern.STAIRS_UP && player.level().getEntitiesOfClass(FallingBlockEntity.class,
				player.getBoundingBox().inflate(0.2D, 4.0D, 0.2D)).stream().anyMatch(e -> e.getY() > player.getEyeY())) {
			phase = Phase.RETREAT;
			phaseTicks = 0;
			return retreat(player);
		}
		if (!falling && phaseTicks < LOOSE_SETTLE_TICKS && next != null) {
			if (looseAhead(player.level()) && !looseOverBody(player.level())) {
				phaseTicks++;
				hold(player, 0.0F, false, false, player.getYRot(), player.getXRot());
				return TickResult.running(progress(player));
			}
		}
		if (falling && ++phaseTicks < SETTLE_FALL_TICKS) {
			hold(player, 0.0F, false, false, player.getYRot(), player.getXRot());
			return TickResult.running(progress(player));
		}
		ServerLevel level = player.level();
		for (int index = 0; index < cells.size(); index++) {
			BlockPos cell = cells.get(index);
			BlockState state = level.getBlockState(cell);
			if (!open(level, cell, state) && !state.getFluidState().is(FluidTags.LAVA) && !state.getFluidState().is(FluidTags.WATER)) {
				if (state.getBlock() instanceof FallingBlock) refills++;
				cellIndex = index;
				mining = null;
				phase = Phase.MINE;
				return TickResult.running(progress(player));
			}
		}
		TickResult revealed = revealed(player);
		if (revealed != null) return revealed;
		phase = Phase.FLOOR;
		phaseTicks = 0;
		return floor(player);
	}

	private TickResult revealed(ServerPlayer player) {
		ServerLevel level = player.level();
		SeenTerrain.Reader<BlockState> seen = SeenTerrain.of(player);
		int newlyOpen = 0;
		BlockPos firstOpen = null;
		for (BlockPos cell : cells) {
			BlockState inCell = level.getBlockState(cell);
			if (inCell.getFluidState().is(FluidTags.LAVA)) return fluidStop(player, cell, cell, true);
			if (inCell.getFluidState().is(FluidTags.WATER)) return fluidStop(player, cell, cell, false);
			for (Direction side : Direction.values()) {
				BlockPos neighbour = cell.relative(side);
				if (cut.contains(neighbour) || cells.contains(neighbour) || isBody(player, neighbour)) continue;
				if (!seen.seesNow(neighbour.getX(), neighbour.getY(), neighbour.getZ())) continue;
				BlockState known = seen.known(neighbour.getX(), neighbour.getY(), neighbour.getZ());
				if (known == null) continue;
				if (known.getFluidState().is(FluidTags.LAVA)) return fluidStop(player, cell, neighbour, true);
				if (known.getFluidState().is(FluidTags.WATER)) return fluidStop(player, cell, neighbour, false);
				if (isOre(known)) noteOre(blockId(known), neighbour);
				// Open sky beside a surface step is not a cave; the player sees the sky above the ground it stands on.
				if (passable(level, neighbour, known) && !openBefore.contains(neighbour) && !level.canSeeSky(neighbour)) {
					newlyOpen++;
					if (firstOpen == null) firstOpen = neighbour;
				}
			}
		}
		if (newlyOpen >= 2 && caves.size() < 4) { caves.add(cell(firstOpen) + " (y" + firstOpen.getY() + ")"); passLookPending = true; }
		return null;
	}


	private TickResult floor(ServerPlayer player) {
		if (active == Pattern.STAIRS_UP) {
			BlockPos step = next.below();
			BlockState state = player.level().getBlockState(step);
			TickResult unsound = unsoundFloor(player, step, state);
			if (unsound != null) return unsound;
			// A snow layer or grass in the step's cell hides the faces a step block goes against: knock it away first.
			if (!standable(player.level(), step, state) && !state.isAir() && state.canBeReplaced() && state.getFluidState().isEmpty()
					&& clearTicks < CLEAR_TICKS) {
				Vec3 aim = dev.agaminggod.mineagen.server.runtime.TargetSightline.block(player.level(), net.minecraft.world.phys.shapes.CollisionContext.of(player),
						player.getEyePosition(), step, player.blockInteractionRange(), null);
				if (aim != null) {
					clearTicks++;
					AgentInputState look = AgentInputStates.lookingAt(player, aim, 0.0F, 0.0F, false, false, false, false, false, InteractionHand.MAIN_HAND);
					boolean onTarget = Tracer.rayTrace(player, 1.0F, player.blockInteractionRange(), false) instanceof BlockHitResult hit
							&& hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(step);
					applyInput(player, 0.0F, false, false, onTarget, AgentInputStates.turnYaw(player.getYRot(), look.yaw()),
							AgentInputStates.turnPitch(player.getXRot(), look.pitch()), player.getInventory().getSelectedSlot());
					return TickResult.running(progress(player));
				}
			}
			if (!standable(player.level(), step, state)) {
				String filler = filler(player);
				Direction face = filler == null || !state.canBeReplaced() || !state.getFluidState().isEmpty() ? null : supportFace(player, step);
				// A level step's floor goes against the side of the block underfoot.
				if (levelStep && face == null && filler != null && state.canBeReplaced() && state.getFluidState().isEmpty()
						&& sturdy(player.level(), feet.below(), player.level().getBlockState(feet.below()))) face = heading;
				// Open under the step too: build that block first, then the step on top, as a player stacks two.
				BlockPos under = step.below();
				BlockState underState = player.level().getBlockState(under);
				Direction underFace = face != null || filler == null || !state.canBeReplaced() || !state.getFluidState().isEmpty()
						|| !underState.canBeReplaced() || !underState.getFluidState().isEmpty() || isBody(player, under) ? null : supportFace(player, under);
				// Else against the side of the block underfoot, crouched at its edge as a player bridges.
				if (underFace == null && face == null && filler != null && state.canBeReplaced() && state.getFluidState().isEmpty()
						&& underState.canBeReplaced() && underState.getFluidState().isEmpty() && sturdy(player.level(), feet.below(), player.level().getBlockState(feet.below())))
					underFace = heading;
				if (underFace != null) {
					floorAfterPlace = true;
					return startPlace(player, under, underFace, filler, null, null);
				}
				if (face == null && over != null && filler != null && active == Pattern.STAIRS_UP) {
					blockedCell = step;
					TickResult turned = turnFrom(player, "a cave with nothing to build a step on");
					if (turned != null) return turned;
				}
				if (face == null) return stop(player, "CAVE_OPENING", "No step block at " + cell(step) + "; " + blockId(state)
						+ (filler == null ? "; no plain block carried to place as the step" : "; no visible face to place a step block against"));
				if (notes.size() < 8) notes.add("placed a step over a cave at " + cell(step));
				return startPlace(player, step, face, filler, null, null);
			}
			phase = Phase.MOVE;
			phaseTicks = 0;
			return move(player);
		}
		if (crossNext) return crossFloor(player);
		BlockPos floor = next.below();
		SeenTerrain.Reader<BlockState> seen = SeenTerrain.of(player);
		// The column under the step down to the first block, as far as the eye has seen it.
		BlockPos landing = null, unseen = null, water = null;
		BlockState landed = null;
		for (int depth = 0; depth < 24; depth++) {
			BlockPos at = floor.below(depth);
			// The floor is judged as seen now: a remembered floor may have fallen (gravel) since the eye last saw it.
			BlockState state = depth == 0 && !seen.seesNow(at.getX(), at.getY(), at.getZ()) ? null : seen.known(at.getX(), at.getY(), at.getZ());
			if (state == null) {
				unseen = at;
				break;
			}
			if (state.getFluidState().is(FluidTags.LAVA)) return fluidStop(player, next, at, true);
			if (state.getFluidState().is(FluidTags.WATER)) {
				// Water standing in the floor cell is filled like a hole; water further down is a pool under a drop.
				if (depth == 0) return fluidStop(player, next, at, false);
				water = at;
				break;
			}
			if (!passable(player.level(), at, state)) {
				landing = at;
				landed = state;
				break;
			}
		}
		// Peer down at what decides the step: look first, then sneak to the edge of the cut, as a player looks down a hole.
		if (unseen != null && (unseen.equals(floor) || floor.getY() - unseen.getY() <= MAX_DROP)) {
			if (++phaseTicks > PEER_TICKS) {
				if (unseen.equals(floor)) return stop(player, "DIG_STUCK", "Could not see the floor at " + cell(floor));
			} else {
				Vec3 point = Vec3.atBottomCenterOf(unseen).add(0.0D, 1.0D, 0.0D);
				AgentInputState look = AgentInputStates.lookingAt(player, point, 0.0F, 0.0F, false, false, false, false, false, InteractionHand.MAIN_HAND);
				float yaw = AgentInputStates.turnYaw(player.getYRot(), look.yaw());
				float pitch = AgentInputStates.turnPitch(player.getXRot(), look.pitch());
				applyInput(player, phaseTicks > AIM_TICKS / 2 ? 1.0F : 0.0F, false, true, false, yaw, pitch, player.getInventory().getSelectedSlot());
				return TickResult.running(progress(player));
			}
		}
		TickResult unsound = unsoundFloor(player, floor, landing != null && landing.equals(floor) ? landed : null);
		if (unsound != null) return unsound;
		if (landing != null && landing.equals(floor) && standable(player.level(), floor, landed)) {
			// Loose floor (gravel, sand) holds only on something solid; a player checks under it before stepping on.
			if (landed.getBlock() instanceof FallingBlock) {
				BlockPos under = floor.below();
				BlockState support = seen.known(under.getX(), under.getY(), under.getZ());
				if (support != null && passable(player.level(), under, support))
					return blocked(player, "The floor under the next step is " + blockId(landed) + " at " + cell(floor) + " with open space under it", null, null);
			}
			TickResult beyond = openBeyond(player, seen);
			if (beyond != null) return beyond;
			return step(player);
		}
		BlockState known = seen.known(floor.getX(), floor.getY(), floor.getZ());
		if (landing != null && landing.equals(floor.below()) && sturdy(player.level(), landing, landed) && known != null && known.canBeReplaced()) {
			String filler = filler(player);
			if (filler == null) return stop(player, "NO_FLOOR", "A one-block hole at " + cell(floor) + " under the next step and no block to fill it");
			return startPlace(player, floor, Direction.UP, filler, null, null);
		}
		// A drop of 3 blocks or less onto seen ground does no fall damage: a player digging on through a cave takes it.
		if (throughCaves && landing != null && standable(player.level(), landing, landed) && feet.getY() - (landing.getY() + 1) <= 3
				&& safeLanding(player, seen, landing, landed)) {
			TickResult beyond = openBeyond(player, seen);
			if (beyond != null) return beyond;
			return step(player);
		}
		return blocked(player, "The floor under the next step at " + cell(floor) + " is open: a drop of "
				+ (landing != null ? (feet.getY() - landing.getY() - 1) + " blocks onto " + blockId(landed)
						: water != null ? (feet.getY() - water.getY()) + " blocks into water at " + cell(water)
						: "at least " + (feet.getY() - (unseen == null ? floor.below(23) : unseen).getY()) + " blocks (bottom not seen)"), landing, landed);
	}

	/** The floor of a level step across a cave top: stepped on when there, else a carried block placed against the body's own floor. */
	private TickResult crossFloor(ServerPlayer player) {
		BlockPos floor = next.below();
		SeenTerrain.Reader<BlockState> seen = SeenTerrain.of(player);
		BlockState state = seen.seesNow(floor.getX(), floor.getY(), floor.getZ()) ? seen.known(floor.getX(), floor.getY(), floor.getZ()) : null;
		if (state != null && state.getFluidState().is(FluidTags.LAVA)) return fluidStop(player, next, floor, true);
		TickResult unsound = unsoundFloor(player, floor, state);
		if (unsound != null) return unsound;
		if (state != null && holds(player, seen, floor, state)) return step(player);
		BlockPos support = feet.below();
		String filler = filler(player);
		if ((state == null || state.canBeReplaced()) && filler != null && sturdy(player.level(), support, player.level().getBlockState(support))) {
			if (notes.size() < 8 && crossSteps == 0) notes.add("crossed a cave top " + heading.getName() + " from y" + feet.getY());
			return startPlace(player, floor, heading, filler, null, null);
		}
		return stop(player, "CAVE_OPENING", "Cannot cross the cave at " + cell(floor) + ": " + (filler == null ? "no block to place" : "no floor to build from"));
	}

	/**
	 * dig.soundFloor: waits for a spike under the step that has lost its hold and for one that is falling, then digs away what
	 * still stands there and is no floor; null when the floor can be judged as it is.
	 */
	private TickResult unsoundFloor(ServerPlayer player, BlockPos floor, BlockState state) {
		if (!DigSoundFloor.enabled()) return null;
		ServerLevel level = player.level();
		// Level or up onto a spike that grows from the ground: it stays, and only a drop onto it hurts.
		if (state != null && next.getY() >= feet.getY() && DigSoundFloor.growsUp(level, floor, state)) return null;
		// Only a dig that can fill the hole takes away a floor that merely hurts; lava heard near it stays closed.
		boolean unsound = state != null && (DigSoundFloor.spike(state)
				|| DigSoundFloor.unsound(state) && filler(player) != null && environment.lavaBehind(player, floor) == null);
		boolean falls = unsound ? spikeTicks < DigSoundFloor.LET_GO_TICKS && DigSoundFloor.lettingGo(level, floor)
				: spikeTicks < DigSoundFloor.FALL_TICKS && (state == null || passable(level, floor, state)) && !level.getEntitiesOfClass(FallingBlockEntity.class, new AABB(floor).expandTowards(0.0D, -MAX_DROP, 0.0D),
						falling -> DigSoundFloor.unsound(falling.getBlockState())).isEmpty();
		if (falls) {
			spikeTicks++;
			applyInput(player, 0.0F, false, true, false, player.getYRot(), player.getXRot(), player.getInventory().getSelectedSlot());
			return TickResult.running(progress(player));
		}
		if (!unsound) return null;
		if (cells.contains(floor)) return blocked(player, "The floor under the next step is " + blockId(state) + " at " + cell(floor), null, null);
		// First in the list: the last cell of a climb's step is its roof.
		cells = new ArrayList<>(cells);
		cells.addFirst(floor);
		cellIndex = 0;
		dugFloor = floor.immutable();
		mining = null;
		if (notes.size() < 8) notes.add("dug away " + shortId(blockId(state)) + " under the next step at " + cell(floor));
		phase = Phase.MINE;
		phaseTicks = 0;
		return TickResult.running(progress(player));
	}

	/** The tunnel's x/z goal is over open space at its floor: the goal is down in the cave, so stop at the edge, not bridge. */
	private boolean goalOverOpen(ServerPlayer player) {
		if (targetX == null && targetZ == null) return false;
		SeenTerrain.Reader<BlockState> seen = SeenTerrain.of(player);
		// A goal on one axis only is reached anywhere on its line: the column in line with the feet.
		BlockPos floor = new BlockPos(targetX != null ? targetX : feet.getX(), feet.getY() - 1, targetZ != null ? targetZ : feet.getZ());
		BlockState state = seen.known(floor.getX(), floor.getY(), floor.getZ());
		return state != null && passable(player.level(), floor, state);
	}

	/** A floor block the body can step onto: loose gravel or sand only with solid ground seen under it. */
	private static boolean holds(ServerPlayer player, SeenTerrain.Reader<BlockState> seen, BlockPos at, BlockState state) {
		if (!standable(player.level(), at, state) || DigSoundFloor.enabled() && DigSoundFloor.spike(state) && !DigSoundFloor.growsUp(player.level(), at, state)) return false;
		if (!(state.getBlock() instanceof FallingBlock)) return true;
		BlockPos under = at.below();
		BlockState support = seen.known(under.getX(), under.getY(), under.getZ());
		// Gravel falls through water and lava as through air (FallingBlock.isFree): neither holds it.
		return support != null && !passable(player.level(), under, support) && !FallingBlock.isFree(support);
	}

	private TickResult step(ServerPlayer player) {
		phase = Phase.MOVE;
		phaseTicks = 0;
		return move(player);
	}

	/**
	 * The step ahead cannot be taken: turn to a heading not yet tried here (never back up the stairs), then drop onto seen
	 * ground within {@link #MAX_DROP} blocks when the fall leaves health well clear; else stop.
	 */
	private TickResult blocked(ServerPlayer player, String why, BlockPos landing, BlockState landed) {
		int maxDrop = !throughCaves ? -1 : smallCaves ? SMALL_MAX_DROP : MAX_DROP;
		Pattern shape = stepShape();
		boolean down = shape.down();
		if (down) {
			if (!feet.equals(triedAt)) {
				triedAt = feet;
				triedHere.clear();
				backAt = (lastStepHeading != null ? lastStepHeading : heading).getOpposite();
				blockedAt = heading;
			}
			triedHere.add(heading);
			Direction back = backAt;
			// Going down, a short drop onto seen ground is progress; turning along the wall is not. Taken before any turn.
			TickResult shortDrop = dropOnto(player, landing, landed, Math.min(SMALL_MAX_DROP, maxDrop));
			if (shortDrop != null) return shortDrop;
			// Out on a crossing the walls are behind: no turning there, the crossing goes on or ends.
			if (turns < MAX_TURNS && crossSteps == 0) for (Direction side : new Direction[] { heading.getClockWise(), heading.getCounterClockWise(), heading.getOpposite() }) {
				if (triedHere.contains(side) || side == back) continue;
				turns++;
				if (notes.size() < 6) notes.add("turned " + side.getName() + " along a cave at y" + feet.getY());
				heading = side;
				detourSteps = DETOUR_STEPS;
				phase = Phase.START;
				phaseTicks = 0;
				return TickResult.running(progress(player));
			}
			TickResult longDrop = dropOnto(player, landing, landed, maxDrop);
			if (longDrop != null) return longDrop;
			TickResult round = roundCave(player);
			if (round != null) return round;
			if (crossSteps < MAX_CROSS && filler(player) != null) {
				if (crossSteps == 0 || crossHeading == null) crossHeading = blockedAt;
				heading = crossHeading;
				crossNext = true;
				phase = Phase.START;
				phaseTicks = 0;
				return TickResult.running(progress(player));
			}
		}
		// A level tunnel toward a goal that meets a cave floor: a player bridges over it rather than turning back.
		boolean laysFloor = !down && shape == Pattern.TUNNEL && DigLayFloor.enabled()
				&& !DigLayFloor.lavaUnder(next.below(), at -> SeenTerrain.of(player).known(at.getX(), at.getY(), at.getZ()));
		if (!down && shape == Pattern.TUNNEL && crossSteps < MAX_CROSS && filler(player) != null
				&& (laysFloor || throughCaves && !poolUnder(player, next.below()) && !goalOverOpen(player))) {
			// An edge past a floor that holds (seen open beyond it): step onto that lip first; the crossing starts at the gap.
			BlockPos lip = next.below();
			if (holds(player, SeenTerrain.of(player), lip, player.level().getBlockState(lip))) return step(player);
			crossHeading = heading;
			crossNext = true;
			phase = Phase.START;
			phaseTicks = 0;
			return TickResult.running(progress(player));
		}
		return stop(player, "CAVE_OPENING", why + "; not stepping in" + (down ? "; no other heading here has a floor (tried "
				+ String.join(", ", triedHere.stream().map(Direction::getName).toList()) + "), " + (maxDrop < 0 ? "no drops (throughCaves:false)" : "no seen landing within " + maxDrop + " blocks")
				+ (crossSteps > 0 ? " and " + crossSteps + " level steps across the cave found no floor below" : filler(player) == null ? " and no block to cross it" : "") : ""));
	}

	/** dig.overCave: back into the rock on this level, to where the eye knows no open floor under the next stairs. Null when there is no such place. */
	private TickResult roundCave(ServerPlayer player) {
		if (over == null || targetY == null || !over.mayLook(feet.getY())) return null;
		Function<BlockPos, DigOverCave.Cell> known = caveCells(player);
		int drop = feet.getY() - stepTarget(stepShape(), feet, heading).getY();
		DigOverCave.Way way = over.foundNothingAt(feet) ? null : DigOverCave.find(feet, drop, feet.getY() - targetY, triedHere, lastStepHeading == null || crossSteps > 0 ? null : backAt, filler(player) != null, known);
		if (way == null && crossSteps == 0 && active != Pattern.SHAFT && DigOverCave.pillar(feet, gentleFall(player), known)) {
			over.tries(feet);
			plannedFall = dropDamage(gentleFall(player));
			dropStep = steps;
			offPillar = active;
			active = Pattern.SHAFT;
			crossNext = false;
			if (notes.size() < 8) notes.add("dug down the pillar underfoot from y" + feet.getY());
			phase = Phase.START;
			phaseTicks = 0;
			return TickResult.running(progress(player));
		}
		if (way == null) {
			over.foundNothing(feet);
			return null;
		}
		over.take(way, feet, blocksMined, dev.agaminggod.mineagen.server.runtime.GameClock.nowMs());
		if (notes.size() < 8) notes.add("went round a cave at y" + feet.getY() + ": " + way.level().size() + " level steps, then down " + way.down().getName());
		detourSteps = way.level().size() + DigOverCave.RUN;
		phase = Phase.START;
		phaseTicks = 0;
		return TickResult.running(progress(player));
	}

	private static Function<BlockPos, DigOverCave.Cell> caveCells(ServerPlayer player) {
		SeenTerrain.Reader<BlockState> seen = SeenTerrain.of(player);
		ServerLevel level = player.level();
		return at -> {
			BlockState state = seen.known(at.getX(), at.getY(), at.getZ());
			if (state == null) return DigOverCave.Cell.UNKNOWN;
			if (!state.getFluidState().isEmpty()) return DigOverCave.Cell.HARM;
			if (passable(level, at, state)) return DigOverCave.Cell.OPEN;
			// Gravel seen over air falls away under the step.
			if (state.getBlock() instanceof FallingBlock) {
				BlockState under = seen.known(at.getX(), at.getY() - 1, at.getZ());
				if (under != null && FallingBlock.isFree(under)) return DigOverCave.Cell.HARM;
			}
			return DigSoundFloor.unsound(state) || !standable(level, at, state) ? DigOverCave.Cell.HARM : DigOverCave.Cell.SOLID;
		};
	}

	/** The longest fall that leaves health well clear. */
	private static int gentleFall(ServerPlayer player) {
		// Where water boils away there is lava about: only a pillar seen to go on.
		if (evaporates(player, player.blockPosition())) return -1;
		return Math.max(3, Math.min(MAX_DROP, 3 + (int) (player.getHealth() - DROP_HEALTH_LEFT)));
	}

	/** At each level down a pillar: stairs again where they have a floor, or where the pillar ends. */
	private void leavePillar(ServerPlayer player) {
		Function<BlockPos, DigOverCave.Cell> known = caveCells(player);
		int drop = offPillar == Pattern.STEEP_DOWN ? 2 : 1;
		Direction down = DigOverCave.downFrom(feet, drop, targetY == null ? drop : feet.getY() - targetY, feet.equals(triedAt) ? triedHere : Set.of(), known);
		if (down == null && DigOverCave.pillar(feet, gentleFall(player), known)) {
			plannedFall = dropDamage(gentleFall(player));
			dropStep = steps;
			return;
		}
		active = offPillar;
		offPillar = null;
		if (down == null) return;
		heading = down;
		detourSteps = DigOverCave.RUN;
	}

	/** Whether the first seen block under this open floor, within 24 down, is water: a pool under the drop, left as a stop. */
	private static boolean poolUnder(ServerPlayer player, BlockPos floor) {
		SeenTerrain.Reader<BlockState> seen = SeenTerrain.of(player);
		for (int depth = 1; depth < 24; depth++) {
			BlockPos at = floor.below(depth);
			BlockState state = seen.known(at.getX(), at.getY(), at.getZ());
			if (state == null) return false;
			if (state.getFluidState().is(FluidTags.WATER)) return true;
			if (!passable(player.level(), at, state)) return false;
		}
		return false;
	}

	/** Steps off onto seen ground at most {@code limit} blocks down when the fall leaves health well clear, else null. */
	private TickResult dropOnto(ServerPlayer player, BlockPos landing, BlockState landed, int limit) {
		if (landing == null || limit < 0) return null;
		int drop = feet.getY() - landing.getY() - 1;
		float damage = dropDamage(drop);
		if (drop > limit || !standable(player.level(), landing, landed) || !safeLanding(player, SeenTerrain.of(player), landing, landed)
				|| player.getHealth() - damage < DROP_HEALTH_LEFT) return null;
		plannedFall = damage;
		dropStep = steps;
		if (drops.size() < 4) drops.add(drop + " blocks onto " + shortId(landed) + " at " + cell(landing));
		return step(player);
	}

	/** Vanilla fall damage for a drop of whole blocks: one point per block past the third. */
	static float dropDamage(int drop) {
		return Math.max(0, drop - 3);
	}

	/** Ground the body may land on: not a block that hurts or gives way, with two open cells above it and no lava beside them. */
	private boolean safeLanding(ServerPlayer player, SeenTerrain.Reader<BlockState> seen, BlockPos landing, BlockState landed) {
		if (BAD_LANDINGS.contains(blockId(landed))) return false;
		if (landed.getBlock() instanceof FallingBlock) {
			BlockPos under = landing.below();
			BlockState support = seen.known(under.getX(), under.getY(), under.getZ());
			if (support == null || passable(player.level(), under, support)) return false;
		}
		for (int up = 1; up <= 2; up++) {
			BlockPos at = landing.above(up);
			BlockState state = seen.known(at.getX(), at.getY(), at.getZ());
			if (state == null || !passable(player.level(), at, state)) return false;
			for (Direction side : Direction.values()) {
				BlockPos beside = at.relative(side);
				BlockState near = seen.known(beside.getX(), beside.getY(), beside.getZ());
				if (near != null && near.getFluidState().is(FluidTags.LAVA)) return false;
			}
		}
		return true;
	}

	/**
	 * The cell past the landing, where a body still moving after the drop goes next: open there over 4 or more blocks of
	 * seen open space is an edge over a cave, which the step does not go near.
	 */
	private TickResult openBeyond(ServerPlayer player, SeenTerrain.Reader<BlockState> seen) {
		BlockPos past = next.relative(heading);
		BlockState state = seen.known(past.getX(), past.getY(), past.getZ());
		if (state == null || !passable(player.level(), past, state)) return null;
		// Only a drop the eye has seen stops the step; the crouched landing holds an edge whose bottom is out of sight.
		for (int depth = 1; depth <= 4; depth++) {
			BlockPos at = past.below(depth);
			BlockState below = seen.known(at.getX(), at.getY(), at.getZ());
			if (below == null) return null;
			if (below.getFluidState().is(FluidTags.LAVA)) return fluidStop(player, past, at, true);
			if (!passable(player.level(), at, below)) return null;
		}
		return blocked(player, "The cell past the next step at " + cell(past) + " is open over a drop", null, null);
	}

	/** dig.closeBehind: lava in the way down behind is walled off before the next step, or before the dig ends. Null digs on. */
	private TickResult closeBehind(ServerPlayer player) {
		if (steps == 0 && !behind.running()) {
			behind.begins(player, feet, cut);
			if (round != null) behind.walls().forEach(round::pluggedLava);
		} else behind.at(player, feet, cut);
		Set<BlockPos> cut = behind.whole(this.cut);
		if (!behind.running()) {
			if (!active.down() || crossNext || player.isInLava() || seals >= MAX_SEALS) return null;
			SeenTerrain.Reader<BlockState> seen = SeenTerrain.of(player);
			BlockPos lava = behind.lavaBehind(feet, cut, dev.agaminggod.mineagen.server.perception.HearingPerception.lavaHeardPoints(player, feet, DigCloseBehind.HEARD),
					at -> { BlockState known = seen.known(at.getX(), at.getY(), at.getZ()); return known != null && known.getFluidState().is(FluidTags.LAVA); });
			if (lava == null || filler(player) == null) return null;
			List<BlockPos> turned = twoColumn && lastStepHeading != null ? stepCells(active, feet, lastStepHeading.getOpposite()) : List.of();
			behind.start(DigCloseBehind.wayBehind(feet, turned, cut, at -> player.level().getBlockState(at).canBeReplaced()));
		}
		for (BlockPos at = behind.next(); at != null; at = behind.next()) {
			String block = filler(player);
			Direction face = block == null || seals >= MAX_SEALS ? null : supportFace(player, at);
			if (face != null) {
				closing = true;
				return startPlace(player, at, face, block, null, null);
			}
			behind.filled(at, false);
		}
		List<BlockPos> closed = behind.done(feet, cut);
		if (closed != null) notes.add("lava ran down the cut behind the body; closed the way back at "
				+ String.join(" and ", closed.stream().map(ServerDigController::cell).toList()) + " and lava stands behind it");
		return null;
	}

	private TickResult startPlace(ServerPlayer player, BlockPos at, Direction face, String item, String code, String message) {
		placeAt = at;
		placeFace = face;
		placeItem = item;
		placeAttempts = 0;
		leanTicks = 0;
		stepOutTicks = 0;
		swims = 0;
		afterPlaceCode = code;
		afterPlace = message;
		phase = Phase.PLACE;
		phaseTicks = 0;
		return place(player);
	}

	/** The eye is on the outer side of {@code support}'s {@code face}, a little past its plane, so it can see that face. */
	static boolean eyePastFace(ServerPlayer player, BlockPos support, Direction face) {
		Vec3 eye = player.getEyePosition();
		double plane = Vec3.atCenterOf(support).get(face.getAxis()) + 0.5D * face.getAxisDirection().getStep();
		return (eye.get(face.getAxis()) - plane) * face.getAxisDirection().getStep() > 0.05D;
	}

	private TickResult place(ServerPlayer player) {
		BlockPos support = placeAt.relative(placeFace.getOpposite());
		Vec3 target = Vec3.atCenterOf(support).add(placeFace.getStepX() * 0.499D, placeFace.getStepY() * 0.499D, placeFace.getStepZ() * 0.499D);
		AgentInputState look = AgentInputStates.lookingAt(player, target, 0.0F, 0.0F, false, false, false, false, false, InteractionHand.MAIN_HAND);
		float yaw = AgentInputStates.turnYaw(player.getYRot(), look.yaw());
		float pitch = AgentInputStates.turnPitch(player.getXRot(), look.pitch());
		// A floor out over a cave goes on the side face of the block underfoot: crouch to its edge until the eye is past
		// that face. A top face is seen from above with no lean; leaning toward it pushes the body into the cell to fill.
		boolean longLean = crossNext && active == Pattern.TUNNEL;
		boolean sideFace = placeFace.getAxis().isHorizontal();
		// A climb's level step lays its floor the same way (dig.overCave).
		boolean levelFloor = (over != null || roundsLava()) && levelStep && sideFace && placeAt.equals(next.below());
		if ((crossNext || floorAfterPlace || levelFloor) && (longLean ? leanTicks < LEAN_TICKS
				: sideFace && leanTicks < EYE_LEAN_TICKS && !eyePastFace(player, support, placeFace))) {
			// Face the heading first: forward follows the view, and a lean sideways leaves the face out of sight.
			float toward = AgentInputStates.turnYaw(player.getYRot(), heading.toYRot());
			boolean facing = Math.abs(AgentInputStates.shortestAngleDelta(toward, heading.toYRot())) < 10.0F;
			if (facing || ++phaseTicks > AIM_TICKS) leanTicks++;
			// The lean ends at the support's edge, not after a set time: a body just onto the last block starts a block back.
			Vec3 body = player.position();
			double gap = (support.getX() + 0.5D + heading.getStepX() * 0.5D - body.x) * heading.getStepX()
					+ (support.getZ() + 0.5D + heading.getStepZ() * 0.5D - body.z) * heading.getStepZ();
			if (longLean && facing && leanTicks >= 12 && gap <= LEAN_EDGE) leanTicks = LEAN_TICKS;
			applyInput(player, facing ? 1.0F : 0.0F, false, true, false, toward, pitch, player.getInventory().getSelectedSlot());
			return TickResult.running(progress(player));
		}
		// The body hangs into the cell to fill: step out, crouched, from the cell's centre toward the body's (backing away
		// from the aim on the support's face can lead further in). The box is the one the placement check tests.
		AABB body = player.getBoundingBox();
		if (stepOutTicks < STEP_OUT_TICKS && body.deflate(1.0E-7D).intersects(new AABB(placeAt))) {
			stepOutTicks++;
			double dx = body.getCenter().x - (placeAt.getX() + 0.5D), dz = body.getCenter().z - (placeAt.getZ() + 0.5D);
			float out = Math.hypot(dx, dz) > 1.0E-3D ? (float) Math.toDegrees(Math.atan2(-dx, dz)) : heading.getOpposite().toYRot();
			float toward = AgentInputStates.turnYaw(player.getYRot(), out);
			boolean facing = Math.abs(AgentInputStates.shortestAngleDelta(toward, out)) < 30.0F;
			applyInput(player, facing ? 1.0F : 0.0F, false, true, false, toward, pitch, player.getInventory().getSelectedSlot());
			return TickResult.running(progress(player));
		}
		applyInput(player, 0.0F, false, crossNext || floorAfterPlace || levelFloor, false, yaw, pitch, player.getInventory().getSelectedSlot());
		boolean settled = Math.abs(AgentInputStates.shortestAngleDelta(yaw, look.yaw())) <= 1.0F && Math.abs(pitch - look.pitch()) <= 1.0F;
		if (!settled && ++phaseTicks < AIM_TICKS) return TickResult.running(progress(player));
		boolean placed = standable(player.level(), placeAt, player.level().getBlockState(placeAt));
		if (!placed) {
			placeRefusal = environment.place(player, placeAt, placeFace, placeItem);
			placed = placeRefusal == null;
			if (placed && over != null) over.laid();
		}
		// A fish or squid that came in with the water swims on: wait for it before giving the plug up.
		if (!placed && sealing && round != null && placeRefusal.contains("another entity") && swims++ < SWIMMER_TICKS) return TickResult.running(progress(player));
		if (!placed && ++placeAttempts < PLACE_ATTEMPTS) return TickResult.running(progress(player));
		// Knocked away from the edge it builds from: plan again from where the body stands, at the tunnel's own height.
		if (!placed && !sealing && !closing && afterPlaceCode == null && DigLayFloor.enabled() && feet != null
				&& (pattern != Pattern.TUNNEL || player.blockPosition().getY() == feet.getY())
				&& player.position().distanceTo(Vec3.atBottomCenterOf(feet)) > 1.5D && replans++ < 2) {
			restartHere();
			return TickResult.running(progress(player));
		}
		if (placed && placeAt.equals(lavaAtStop)) {
			lavaPlugged = lavaAtStop;
			lavaAtStop = null;
		}
		if (closing) {
			closing = false;
			if (placed) {
				seals++;
				if (round != null) round.pluggedLava(placeAt);
			}
			behind.filled(placeAt, placed);
			phase = Phase.START;
			phaseTicks = 0;
			return TickResult.running(progress(player));
		}
		String what = shortId(placeItem) + " at " + cell(placeAt) + (placed || placeRefusal == null ? "" : " (" + placeRefusal + ")");
		if (sealing) {
			sealing = false;
			boolean turn = turnAfterSeal;
			turnAfterSeal = false;
			if (!placed) {
				afterPlace = afterPlace.replace("; plugged it", "");
				TickResult nearer = closeNearer(player);
				if (nearer != null) return nearer;
				return stop(player, sealingCode, afterPlace + "; sealing it with " + what + " failed");
			}
			seals++;
			sealsThisStep++;
			if (placeAt.equals(dugFloor)) cells = cells.stream().filter(cell -> !cell.equals(dugFloor)).toList();
			if (placeAt.equals(dugFloor) && !turn) { /* the next step's own floor, not a wall to keep clear of */ }
			else if (round != null && "LAVA_AHEAD".equals(sealingCode)) { if (roundsLava() || exposesLava()) round.pluggedLava(placeAt); }
			else if (round != null) round.plugged(placeAt);
			if (turn) return turnFromWater(player);
			cellIndex = 0;
			mining = null;
			phase = Phase.MINE;
			phaseTicks = 0;
			return TickResult.running(progress(player));
		}
		if (FOUND.equals(afterPlaceCode)) {
			afterPlaceCode = null;
			phase = Phase.START;
			phaseTicks = 0;
			seals++;
			sealsThisStep = placed ? sealsThisStep + 1 : MAX_SEALS_PER_STEP;
			if (placed && notes.size() < 8) notes.add("closed the way to it again with " + what);
			return foundLava(player, lavaFound);
		}
		if (afterPlaceCode != null) return stop(player, afterPlaceCode, afterPlace + (placed ? "; plugged it with " + what : "; plugging it with " + what + " failed"));
		if (!placed) return stop(player, "NO_FLOOR", "Could not fill the hole under the next step with " + what);
		if (mineAfterPlace) {
			// The step is placed ahead of a roof cell under loose blocks: now open the cell and step on at once.
			mineAfterPlace = false;
			if (placeAt.equals(dugFloor)) cells = cells.stream().filter(cell -> !cell.equals(dugFloor)).toList();
			if (notes.size() < 8) notes.add("placed a step before opening a loose roof at " + cell(placeAt));
			mining = null;
			phase = Phase.MINE;
			phaseTicks = 0;
			return TickResult.running(progress(player));
		}
		if (floorAfterPlace) {
			// The block under a stairs_up step: back onto the body's own block, then judge and place the step itself.
			floorAfterPlace = false;
			if (notes.size() < 8) notes.add("built up under a step at " + cell(placeAt));
			return startRecenter(player, feet, Phase.FLOOR);
		}
		if (!crossNext) notes.add("filled a hole with " + what);
		phase = Phase.MOVE;
		phaseTicks = 0;
		return TickResult.running(progress(player));
	}


	private TickResult move(ServerPlayer player) {
		Vec3 center = Vec3.atBottomCenterOf(next);
		Vec3 body = player.position();
		double along = (center.x - body.x) * heading.getStepX() + (center.z - body.z) * heading.getStepZ();
		BlockPos at = player.blockPosition();
		// The step's column at or below its cell: a drop through an open floor lands lower.
		boolean inCell = at.getX() == next.getX() && at.getZ() == next.getZ() && at.getY() <= next.getY();
		if (inCell && player.onGround() && player.getDeltaMovement().horizontalDistance() < 0.1D) {
			steps++;
			if (round != null) round.stepped(feet, heading);
			lastStepHeading = heading;
			if (detourSteps > 0) detourSteps--;
			if (crossNext) {
				crossNext = false;
				crossSteps++;
				crossed++;
			} else {
				crossSteps = 0;
			}
			phase = Phase.START;
			phaseTicks = 0;
			hold(player, 0.0F, false, false, player.getYRot(), player.getXRot());
			return TickResult.running(progress(player));
		}
		if (++phaseTicks > MOVE_TICKS) return stop(player, "DIG_STUCK", "Could not step into " + cell(next) + " from " + cell(player.blockPosition()));
		float yaw = (float) Math.toDegrees(Math.atan2(-(center.x - body.x), center.z - body.z));
		if (Math.hypot(center.x - body.x, center.z - body.z) < 0.2D) yaw = heading.toYRot();
		boolean down = stepShape().down();
		float pitch = down ? 35.0F : active == Pattern.STAIRS_UP ? -10.0F : 15.0F;
		// Down a step the body lets go of forward before the edge and coasts over, so it never carries speed past the
		// landing; in the landing column it crouches, which vanilla keeps from any edge.
		double speed = player.getDeltaMovement().horizontalDistance();
		float forward = inCell ? 0.0F : down ? (along > 0.6D || player.onGround() && speed < 0.03D ? 1.0F : 0.0F) : along > 0.3D ? 1.0F : 0.0F;
		boolean jump = active == Pattern.STAIRS_UP && player.onGround() && player.blockPosition().getY() < next.getY() && along < 1.3D;
		applyInput(player, forward, jump, crossNext || inCell && player.onGround(), false, AgentInputStates.turnYaw(player.getYRot(), yaw),
				AgentInputStates.turnPitch(player.getXRot(), pitch), player.getInventory().getSelectedSlot());
		return TickResult.running(progress(player));
	}

	private TickResult startRecenter(ServerPlayer player, BlockPos to, Phase then) {
		recenterTo = to;
		afterRecenter = then;
		phase = Phase.RECENTER;
		phaseTicks = 0;
		return recenter(player);
	}

	/** Crouched steps back to the centre of a column with a floor (sneaking never walks off an edge). */
	private TickResult recenter(ServerPlayer player) {
		Vec3 center = Vec3.atBottomCenterOf(recenterTo);
		double dx = center.x - player.getX(), dz = center.z - player.getZ();
		if (Math.hypot(dx, dz) < 0.2D && player.onGround()) {
			phase = afterRecenter;
			phaseTicks = 0;
			recenterTicks = MOVE_TICKS;
			hold(player, 0.0F, false, false, player.getYRot(), player.getXRot());
			return TickResult.running(progress(player));
		}
		if (++phaseTicks > recenterTicks) {
			if (pendingCode != null) return finishStop(player);
			return stop(player, "DIG_STUCK", "Could not step back onto " + cell(recenterTo));
		}
		float yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
		float turned = AgentInputStates.turnYaw(player.getYRot(), yaw);
		boolean facing = Math.abs(AgentInputStates.shortestAngleDelta(turned, yaw)) < 20.0F;
		applyInput(player, facing ? 1.0F : 0.0F, false, true, false, turned, AgentInputStates.turnPitch(player.getXRot(), 30.0F),
				player.getInventory().getSelectedSlot());
		return TickResult.running(progress(player));
	}

	/** The column beside the body's own whose floor holds it, nearest the body's centre, or null. */
	private static BlockPos supportColumn(ServerPlayer player) {
		AABB box = player.getBoundingBox();
		int y = player.blockPosition().getY();
		BlockPos best = null;
		double bestDistance = Double.MAX_VALUE;
		// Even a sub-millimetre overlap can be the sole support; exact face contact is outside the footprint.
		for (BlockPos at : BlockPos.betweenClosed(Mth.floor(box.minX), y, Mth.floor(box.minZ),
				Mth.floor(Math.nextDown(box.maxX)), y, Mth.floor(Math.nextDown(box.maxZ)))) {
			BlockPos below = at.below();
			if (!supportsFootprint(player, below, box)) continue;
			double distance = Vec3.atBottomCenterOf(at).distanceToSqr(player.position());
			if (distance < bestDistance) {
				bestDistance = distance;
				best = at.immutable();
			}
		}
		return best;
	}

	/** Whether {@code cell} is the only block under the body's footprint holding it up: breaking it would drop the body. */
	static boolean restsOnlyOn(ServerPlayer player, BlockPos cell) {
		AABB box = player.getBoundingBox();
		if (!player.onGround() || Math.abs(cell.getY() + 1 - box.minY) > 0.05D) return false;
		int y = cell.getY();
		boolean under = false;
		for (BlockPos at : BlockPos.betweenClosed(Mth.floor(box.minX), y, Mth.floor(box.minZ),
				Mth.floor(Math.nextDown(box.maxX)), y, Mth.floor(Math.nextDown(box.maxZ)))) {
			if (!supportsFootprint(player, at, box)) continue;
			if (at.equals(cell)) under = true;
			else return false;
		}
		return under;
	}

	/** A dry collision surface must actually meet the feet; a lower slab or a post outside the body cannot hold it. */
	private static boolean supportsFootprint(ServerPlayer player, BlockPos at, AABB body) {
		BlockState state = player.level().getBlockState(at);
		if (!state.getFluidState().isEmpty()) return false;
		for (AABB shape : state.getCollisionShape(player.level(), at,
				net.minecraft.world.phys.shapes.CollisionContext.of(player)).toAabbs()) {
			if (Math.abs(at.getY() + shape.maxY - body.minY) > 0.05D) continue;
			if (body.maxX > at.getX() + shape.minX && body.minX < at.getX() + shape.maxX
					&& body.maxZ > at.getZ() + shape.minZ && body.minZ < at.getZ() + shape.maxZ) return true;
		}
		return false;
	}

	/**
	 * A loose block is falling at the head: step back down out of its way, let it land, then dig through what fell, as a
	 * player does with a gravel pocket. Hands back after {@link #MAX_LOOSE_RETREATS} falls in one call.
	 */
	private TickResult retreat(ServerPlayer player) {
		BlockPos back = feet.relative(heading.getOpposite()).below();
		if (player.blockPosition().equals(back) && player.onGround() || ++phaseTicks > 30) {
			if (looseRetreats < MAX_LOOSE_RETREATS && player.onGround()) {
				boolean falling = !player.level().getEntitiesOfClass(FallingBlockEntity.class, player.getBoundingBox().inflate(1.0D, 6.0D, 1.0D)).isEmpty();
				if (falling && ++landingTicks <= LANDING_TICKS) {
					hold(player, 0.0F, false, false, heading.toYRot(), 0.0F);
					return TickResult.running(progress(player));
				}
				looseRetreats++;
				landingTicks = 0;
				phaseTicks = 0;
				phase = Phase.START;
				releaseInput();
				return TickResult.running(progress(player));
			}
			return stop(player, "FALLING_BLOCKS", "A loose block fell from above " + cell(feet.above(2)) + "; stepped back to " + cell(player.blockPosition())
					+ (looseRetreats > 0 ? " after digging on through " + looseRetreats + " earlier falls" : ""));
		}
		hold(player, -1.0F, false, false, heading.toYRot(), 0.0F);
		return TickResult.running(progress(player));
	}


	/** The shaft's floor is broken and the body drops; a fall longer than its one-block step brings the water bucket out. */
	private TickResult shaftFall(ServerPlayer player) {
		phaseTicks++;
		if (clutchWater != null) return scoop(player);
		float down = AgentInputStates.turnPitch(player.getXRot(), 90.0F);
		boolean dropped = player.blockPosition().getY() < shaftFrom.getY();
		if (!player.onGround() && !player.isInWater()) {
			landedTicks = 0;
			if (phaseTicks > 200) return stop(player, "DIG_STUCK", "Still falling 10 s after breaking the floor at " + cell(shaftFrom.below()));
			if (shaftFrom.getY() - player.getY() > SHAFT_CLUTCH_FALL) return clutch(player, down);
			hold(player, 0.0F, false, false, player.getYRot(), down);
			return TickResult.running(progress(player));
		}
		hold(player, 0.0F, false, false, player.getYRot(), down);
		if (!dropped) {
			// The broken floor has not let the body go yet (the tick it broke): wait for the drop, then plan again.
			if (phaseTicks > 20) {
				phase = Phase.START;
				phaseTicks = 0;
			}
			return TickResult.running(progress(player));
		}
		if (++landedTicks < 2) return TickResult.running(progress(player));
		return shaftLanded(player);
	}

	/** On the ground after a shaft drop: the walls passed and stood in, as the eye sees them now. */
	private TickResult shaftLanded(ServerPlayer player) {
		BlockPos at = player.blockPosition();
		int drop = shaftFrom.getY() - at.getY();
		steps++;
		deepestDrop = Math.max(deepestDrop, drop);
		ServerLevel level = player.level();
		SeenTerrain.Reader<BlockState> seen = SeenTerrain.of(player);
		int newlyOpen = 0;
		BlockPos firstOpen = null;
		for (int y = at.getY(); y <= shaftFrom.getY(); y++) {
			BlockPos column = new BlockPos(at.getX(), y, at.getZ());
			cut.add(column);
			for (Direction side : Direction.Plane.HORIZONTAL) {
				BlockPos wall = column.relative(side);
				if (cut.contains(wall) || !seen.seesNow(wall.getX(), wall.getY(), wall.getZ())) continue;
				BlockState known = seen.known(wall.getX(), wall.getY(), wall.getZ());
				if (known == null) continue;
				if (known.getFluidState().is(FluidTags.LAVA)) return lavaInWall(player, wall, column);
				if (known.getFluidState().is(FluidTags.WATER) && !trickleAtBody(player, wall, known)) return fluidStop(player, column, wall, false);
				if (isOre(known)) noteOre(blockId(known), wall);
				// The cell the body stood in before the break was looked at then; only the newly opened ones count.
				if (y < shaftFrom.getY() && passable(level, wall, known) && !level.canSeeSky(wall)) {
					newlyOpen++;
					if (firstOpen == null) firstOpen = wall;
				}
			}
		}
		// A drop of 3 or less does no fall damage: like the stairs, the shaft digs on through a small cave and lists it.
		if (offPillar == null && drop > 1 && (drop > SAFE_FALL || !throughCaves)) return stop(player, "CAVE_OPENING", "The floor at " + cell(shaftFrom.below())
				+ " opened onto a cave: dropped " + drop + " blocks to " + cell(at) + (clutchUsed() ? " (caught with water)" : "")
				+ (throughCaves ? "" : " (throughCaves:false)"));
		if (drop > 1 && drops.size() < 4) drops.add(drop + " blocks into a cave at " + cell(at));
		if (offPillar == null && newlyOpen >= 2 && (!throughCaves || smallCaves && !smallOpening(player, firstOpen))) return stop(player, "CAVE_OPENING", "The shaft opened into a cave at " + cell(firstOpen)
				+ " (" + newlyOpen + " open cells beside it); not going on (throughCaves:" + caveMode() + ")");
		if (newlyOpen >= 2 && caves.size() < 4) { caves.add(cell(firstOpen) + " (y" + firstOpen.getY() + ")"); passLookPending = true; }
		phase = Phase.START;
		phaseTicks = 0;
		return TickResult.running(progress(player));
	}

	private boolean clutchUsed() {
		return notes.stream().anyMatch(note -> note.startsWith("caught a"));
	}

	/** Lava in the shaft's wall flows into it: plugged with a carried block as a player would, then handed back. */
	private TickResult lavaInWall(ServerPlayer player, BlockPos lava, BlockPos beside) {
		boolean source = player.level().getFluidState(lava).isSource();
		if (source) lavaAtStop = lava.immutable();
		String what = "Lava at " + cell(lava) + (source ? "" : " (flowing, not a pool)") + " in the wall of the shaft at " + cell(beside);
		TickResult sealed = sealLava(player, lava, what);
		if (sealed != null) return sealed;
		String filler = filler(player);
		Direction face = filler == null ? null : seenOrAnySupportFace(player, lava);
		if (face != null && lava.distToCenterSqr(player.getEyePosition()) <= 16.0D) return startPlace(player, lava, face, filler, "LAVA_AHEAD", what);
		return stop(player, "LAVA_AHEAD", what + "; not going further");
	}

	/** A water-bucket clutch: bucket selected, view down, one click on the ground once in reach and the landing would hurt. */
	private TickResult clutch(ServerPlayer player, float pitch) {
		int slot = bucketSlot(player);
		if (slot < 0) {
			hold(player, 0.0F, false, false, player.getYRot(), pitch);
			return TickResult.running(progress(player));
		}
		InteractionHand hand = slot == OFFHAND ? InteractionHand.OFF_HAND : InteractionHand.MAIN_HAND;
		int select = slot == OFFHAND ? player.getInventory().getSelectedSlot() : slot;
		applyInput(player, 0.0F, false, false, false, player.getYRot(), pitch, select);
		if (hand == InteractionHand.MAIN_HAND && player.getInventory().getSelectedSlot() != slot) return TickResult.running(progress(player));
		ServerLevel level = player.level();
		Vec3 eye = player.getEyePosition();
		BlockHitResult crosshair = level.clip(new ClipContext(eye, eye.add(player.getLookAngle().scale(player.blockInteractionRange())),
				ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player));
		if (crosshair.getType() != HitResult.Type.BLOCK || crosshair.getDirection() != Direction.UP) return TickResult.running(progress(player));
		BlockPos above = crosshair.getBlockPos().above();
		if (!level.getBlockState(above).canBeReplaced()) return TickResult.running(progress(player));
		double landing = player.fallDistance + (player.getY() - above.getY());
		if (landing <= SAFE_FALL) return TickResult.running(progress(player));
		ItemStack held = player.getItemInHand(hand);
		InteractionResult result = player.gameMode.useItemOn(player, level, held, hand, crosshair);
		if (!result.consumesAction() && !(result instanceof InteractionResult.Fail)) result = player.gameMode.useItem(player, level, held, hand);
		if (result.consumesAction() && level.getFluidState(above).isSourceOfType(Fluids.WATER)) {
			ArmSwing.use(player, hand);
			clutchWater = above;
			clutchHand = hand;
			clutchSlot = select;
			landedTicks = 0;
			if (notes.size() < 8) notes.add("caught a " + fmt(landing) + "-block fall with water at " + cell(above));
		}
		return TickResult.running(progress(player));
	}

	/** After the clutch: once landed, the emptied bucket scoops the source back (left, its flow would carry the body off). */
	private TickResult scoop(ServerPlayer player) {
		ServerLevel level = player.level();
		if (!level.getFluidState(clutchWater).isSourceOfType(Fluids.WATER) || ++landedTicks > 40) {
			if (landedTicks > 40 && notes.size() < 8) notes.add("left the water at " + cell(clutchWater));
			clutchWater = null;
			landedTicks = 0;
			return TickResult.running(progress(player));
		}
		Vec3 centre = Vec3.atCenterOf(clutchWater);
		AgentInputState look = AgentInputStates.lookingAt(player, centre, 0.0F, 0.0F, false, false, false, false, false, InteractionHand.MAIN_HAND);
		applyInput(player, 0.0F, false, false, false, AgentInputStates.turnYaw(player.getYRot(), look.yaw()),
				AgentInputStates.turnPitch(player.getXRot(), look.pitch()), clutchSlot);
		if (!player.onGround() && !player.isInWater()) return TickResult.running(progress(player));
		ItemStack held = player.getItemInHand(clutchHand);
		if (!held.is(Items.BUCKET)) return TickResult.running(progress(player));
		Vec3 eye = player.getEyePosition();
		BlockHitResult sight = level.clip(new ClipContext(eye, eye.add(player.getLookAngle().scale(player.blockInteractionRange())),
				ClipContext.Block.OUTLINE, ClipContext.Fluid.SOURCE_ONLY, player));
		if (sight.getType() != HitResult.Type.BLOCK || !sight.getBlockPos().equals(clutchWater)) return TickResult.running(progress(player));
		if (player.gameMode.useItem(player, level, held, clutchHand).consumesAction() && player.getItemInHand(clutchHand).is(Items.WATER_BUCKET)) {
			ArmSwing.use(player, clutchHand);
			clutchWater = null;
			landedTicks = 0;
		}
		return TickResult.running(progress(player));
	}

	/** The body dropped into lava: pour the water bucket down at once, then hand back. Null when not in lava or already poured. */
	private TickResult douse(ServerPlayer player) {
		if (pattern != Pattern.SHAFT || doused || !player.isInLava()) return null;
		int slot = bucketSlot(player);
		InteractionHand hand = slot == OFFHAND ? InteractionHand.OFF_HAND : InteractionHand.MAIN_HAND;
		if (slot >= 0) applyInput(player, 0.0F, false, false, false, player.getYRot(), AgentInputStates.turnPitch(player.getXRot(), 90.0F),
				slot == OFFHAND ? player.getInventory().getSelectedSlot() : slot);
		boolean ready = slot >= 0 && (hand == InteractionHand.OFF_HAND || player.getInventory().getSelectedSlot() == slot) && player.getXRot() >= 60.0F;
		boolean poured = ready && player.gameMode.useItem(player, player.level(), player.getItemInHand(hand), hand).consumesAction();
		if (poured) ArmSwing.use(player, hand);
		if (!poured && slot >= 0 && ++douseTicks <= 20) return TickResult.running(progress(player));
		doused = true;
		return stop(player, "IN_LAVA", "Dropped into lava at " + cell(player.blockPosition()) + (poured ? "; poured the water bucket down (water on lava"
				+ " sources makes obsidian, on flowing lava cobblestone)" : slot < 0 ? " with no water bucket left to pour" : "; the water bucket could not be poured")
				+ "; health " + fmt(player.getHealth()) + ". " + HazardExits.stopMessage(player, true));
	}

	/** The hotbar slot holding a water bucket (the selected one first), {@link #OFFHAND}, or -1. */
	static int bucketSlot(ServerPlayer player) {
		if (WATER_BUCKET.equals(itemId(player.getOffhandItem()))) return OFFHAND;
		int selected = player.getInventory().getSelectedSlot();
		if (WATER_BUCKET.equals(itemId(player.getInventory().getItem(selected)))) return selected;
		for (int slot = 0; slot < 9; slot++) if (WATER_BUCKET.equals(itemId(player.getInventory().getItem(slot)))) return slot;
		return -1;
	}


	private TickResult startCaveLook(ServerPlayer player, String code, String why) {
		caveLooked = true;
		lookCode = code;
		lookWhy = why;
		lookTurned = 0.0F;
		lookLastYaw = player.getYRot();
		phase = Phase.CAVE_LOOK;
		phaseTicks = 0;
		return TickResult.running(progress(player));
	}

	/** A cave met is a way down the model may take: one turn of the head, noting the lowest floor seen and any lava. */
	private TickResult caveLook(ServerPlayer player) {
		phaseTicks++;
		float yaw = player.getYRot();
		lookTurned += Math.abs(AgentInputStates.shortestAngleDelta(lookLastYaw, yaw));
		lookLastYaw = yaw;
		// Crouched while it looks: sneaking keeps a body near the cave's edge from sliding off it as the head turns.
		applyInput(player, 0.0F, false, true, false, AgentInputStates.turnYaw(yaw, yaw + 30.0F), AgentInputStates.turnPitch(player.getXRot(), 35.0F),
				player.getInventory().getSelectedSlot());
		scanCave(player);
		if (lookTurned < 360.0F && phaseTicks < CAVE_LOOK_TICKS) return TickResult.running(progress(player));
		releaseInput();
		return TickResult.failed(lookCode, summary(player, "Stopped: " + lookWhy + caveRoute(player)), progress(player));
	}

	/** One turn of the head round a cave the dig passes through: the target in sight ends the dig, and every ore seen is noted. */
	private TickResult passLook(ServerPlayer player) {
		phaseTicks++;
		float yaw = player.getYRot();
		lookTurned += Math.abs(AgentInputStates.shortestAngleDelta(lookLastYaw, yaw));
		lookLastYaw = yaw;
		applyInput(player, 0.0F, false, true, false, AgentInputStates.turnYaw(yaw, yaw + 30.0F), AgentInputStates.turnPitch(player.getXRot(), 15.0F),
				player.getInventory().getSelectedSlot());
		if (phaseTicks % 3 == 0) {
			BlockPos target = ServerTravelController.sees(player, stopWhenSeen, false);
			TickResult found = target == null ? null : seen(player, target);
			if (found != null) return found;
			noteOresInView(player);
		}
		if (lookTurned < 360.0F && phaseTicks < PASS_LOOK_TICKS) return TickResult.running(progress(player));
		releaseInput();
		// The sight fan's rays are 10 degrees apart and slip past a single ore 12 blocks off: after the turn, any target
		// block near eye level that a straight line reaches counts.
		BlockPos near = visibleNear(player, stopWhenSeen);
		if (near != null) {
			TickResult found = seen(player, near);
			if (found != null) return found;
		}
		phase = Phase.START;
		phaseTicks = 0;
		return TickResult.running(progress(player));
	}

	/** The nearest block of {@code blockId} within {@link #PASS_LOOK_ORE_SIGHT} / 2 of the eye, 4 up or down, in a clear line. */
	private static BlockPos visibleNear(ServerPlayer player, String blockId) {
		ServerLevel level = player.level();
		Vec3 eye = player.getEyePosition();
		BlockPos center = BlockPos.containing(eye);
		int r = (int) (PASS_LOOK_ORE_SIGHT / 2);
		BlockPos best = null;
		double bestDistance = Double.MAX_VALUE;
		BlockPos.MutableBlockPos at = new BlockPos.MutableBlockPos();
		for (int dx = -r; dx <= r; dx++) for (int dz = -r; dz <= r; dz++) for (int dy = -4; dy <= 4; dy++) {
			at.set(center.getX() + dx, center.getY() + dy, center.getZ() + dz);
			if (!blockId(level.getBlockState(at)).equals(blockId)) continue;
			double distance = at.distToCenterSqr(eye);
			if (distance >= bestDistance || distance > r * r) continue;
			BlockHitResult hit = level.clip(new ClipContext(eye, Vec3.atCenterOf(at), ClipContext.Block.VISUAL, ClipContext.Fluid.NONE, player));
			if (hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(at)) { best = at.immutable(); bestDistance = distance; }
		}
		return best;
	}

	/** Ores the eye lands on across the current view, within {@link #PASS_LOOK_ORE_SIGHT}. */
	private void noteOresInView(ServerPlayer player) {
		ServerLevel level = player.level();
		Vec3 eye = player.getEyePosition();
		for (int yawStep = -4; yawStep <= 4; yawStep++) {
			for (int pitchStep = -3; pitchStep <= 3; pitchStep++) {
				Vec3 direction = Vec3.directionFromRotation(Mth.clamp(player.getXRot() + pitchStep * 10.0F, -90.0F, 90.0F), player.getYRot() + yawStep * 12.0F);
				BlockHitResult hit = level.clip(new ClipContext(eye, eye.add(direction.scale(PASS_LOOK_ORE_SIGHT)), ClipContext.Block.VISUAL, ClipContext.Fluid.NONE, player));
				if (hit.getType() != HitResult.Type.BLOCK) continue;
				BlockState state = level.getBlockState(hit.getBlockPos());
				if (isOre(state)) noteOre(blockId(state), hit.getBlockPos().immutable());
			}
		}
	}

	/** On the ground with the block under its own column holding it: not leaning out over an edge. */
	private static boolean standsOnOwnBlock(ServerPlayer player) {
		BlockPos below = player.blockPosition().below();
		return player.onGround() && standable(player.level(), below, player.level().getBlockState(below));
	}

	/** Sight lines across the current view: lava hit, and the open standing cells on the block tops they land on. */
	private void scanCave(ServerPlayer player) {
		ServerLevel level = player.level();
		Vec3 eye = player.getEyePosition();
		for (int yawStep = -3; yawStep <= 3; yawStep++) {
			// From a little above level (lava across the cave) to steeply down (its floor below).
			for (int pitchStep = -4; pitchStep <= 3; pitchStep++) {
				Vec3 direction = Vec3.directionFromRotation(Mth.clamp(player.getXRot() + pitchStep * 10.0F, -90.0F, 90.0F), player.getYRot() + yawStep * 10.0F);
				BlockHitResult hit = level.clip(new ClipContext(eye, eye.add(direction.scale(CAVE_SIGHT)), ClipContext.Block.VISUAL, ClipContext.Fluid.ANY, player));
				if (hit.getType() != HitResult.Type.BLOCK) continue;
				BlockPos at = hit.getBlockPos();
				BlockState state = level.getBlockState(at);
				if (state.getFluidState().is(FluidTags.LAVA)) {
					if (caveLava == null || at.distToCenterSqr(eye) < caveLava.distToCenterSqr(eye)) caveLava = at.immutable();
					continue;
				}
				if (hit.getDirection() != Direction.UP || !state.getFluidState().isEmpty()) continue;
				BlockPos top = at.above();
				if (!passable(level, top, level.getBlockState(top)) || !passable(level, top.above(), level.getBlockState(top.above()))) continue;
				if (caveFloor == null || top.getY() < caveFloor.getY() || top.getY() == caveFloor.getY() && top.distToCenterSqr(eye) < caveFloor.distToCenterSqr(eye))
					caveFloor = top.immutable();
			}
		}
		if (caveLava != null) noteLava(player, caveLava, dev.agaminggod.mineagen.server.runtime.GameClock.nowMs() - startedAt);
	}

	private void noteLava(ServerPlayer player, BlockPos lava, long ms) {
		double distance = Math.sqrt(lava.distToCenterSqr(player.getEyePosition()));
		if (lavaFirst != null || distance > LAVA_NEAR) return;
		lavaFirst = lava.immutable();
		lavaFirstDistance = distance;
		lavaFirstMs = ms;
	}

	/** What the look round showed of the way down, and how to take it. */
	private String caveRoute(ServerPlayer player) {
		BlockPos at = player.blockPosition();
		StringBuilder text = new StringBuilder("; looked round the cave: ");
		if (caveLava != null) text.append("lava seen at ").append(cell(caveLava)).append(", ")
				.append(fmt(Math.sqrt(caveLava.distToCenterSqr(player.getEyePosition())))).append(" blocks away (dy").append(signed(caveLava.getY() - at.getY())).append(')');
		else text.append("no lava in sight");
		if (caveFloor != null && caveFloor.getY() < at.getY()) text.append("; lowest floor seen ").append(cell(caveFloor)).append(" (")
				.append(fmt(Math.hypot(caveFloor.getX() - at.getX(), caveFloor.getZ() - at.getZ()))).append(" blocks across, dy").append(signed(caveFloor.getY() - at.getY())).append(')');
		else text.append("; no floor in sight below this one");
		if (caveLava != null || caveFloor != null && caveFloor.getY() < at.getY())
			text.append("; travel_to with that x, y and z walks down the cave (drops of up to 3 blocks; stopWhenSeen minecraft:lava stops at the first lava in view)");
		return text.toString();
	}

	private static String signed(int value) {
		return value > 0 ? "+" + value : Integer.toString(value);
	}


	private TickResult fluidStop(ServerPlayer player, BlockPos opening, BlockPos fluid, boolean lava) {
		// Only a source is a pool to cast from: a lava fall or spill (flowing lava) is plugged like any other lava.
		boolean flowing = lava && !player.level().getFluidState(fluid).isSource();
		if (lava && !flowing) lavaAtStop = fluid.immutable();
		String what = (lava ? "Lava" : "Water") + " at " + cell(fluid) + (flowing ? " (flowing, not a pool)" : "") + (fluid.equals(opening) ? " fills the cut" : " beside the opened cell " + cell(opening));
		String code = lava ? "LAVA_AHEAD" : "WATER_AHEAD";
		// A pocket too small to feed the cast (CastLava) is plugged like a spill, not a pool to cast from.
		if (lava && !flowing && ("minecraft:lava".equals(stopWhenSeen) || "minecraft:obsidian".equals(stopWhenSeen))) {
			if (dev.agaminggod.mineagen.server.perception.CastLava.usable(player, fluid)) return exposesLava() ? foundLava(player, fluid.immutable())
					: stop(player, code, what + "; target pool found; left for casting");
			what += " (a pocket too small for a portal cast)";
		}
		// Lava down below does not come up: close the hole over it when a face shows, and dig on another way.
		if (lava && roundsLava() && phase != Phase.PLACE && !player.isInLava() && seals < MAX_SEALS && opening.distManhattan(fluid) > 1) {
			String plug = isBody(player, opening) || !player.level().getBlockState(opening).canBeReplaced()
					|| opening.distToCenterSqr(player.getEyePosition()) > 16.0D ? null : filler(player);
			Direction wall = plug == null || !sealFluids ? null : supportFace(player, opening);
			if (wall != null) return plugAndTurn(player, opening, opening, wall, plug, what);
			blockedCell = opening;
			return turnFromLava(player, what + "; not stepping over it");
		}
		if (phase != Phase.PLACE && sealFluids) {
			TickResult sealed = lava ? sealLava(player, fluid, what) : sealWater(player, opening, fluid, what);
			if (sealed != null) return sealed;
		}
		// An opening the body made beside lava is plugged as a player would, before it pours toward the body.
		String filler = lava && !isBody(player, opening) ? filler(player) : null;
		if (filler != null && phase != Phase.PLACE && opening.distToCenterSqr(player.getEyePosition()) <= 16.0D) {
			Direction face = seenOrAnySupportFace(player, opening);
			if (face != null && (roundsLava() || flowing && round != null && exposesLava()) && !player.isInLava()) return plugAndTurn(player, opening, opening, face, filler, what);
			if (face != null) return startPlace(player, opening, face, filler, code, what);
		}
		return stop(player, code, what + "; not going further");
	}

	private TickResult sealLava(ServerPlayer player, BlockPos fluid, String what) {
		if (!sealFluids || isBody(player, fluid) || player.isInLava()) return null;
		if (sealsThisStep >= MAX_SEALS_PER_STEP || seals >= MAX_SEALS)
			return stop(player, "LAVA_AHEAD", what + "; seal limit reached (6 per step, 40 per call)");
		if (fluid.distToCenterSqr(player.getEyePosition()) > 16.0D) return null;
		SeenTerrain.Reader<BlockState> seen = SeenTerrain.of(player);
		if (!seen.eyeSeesNow(fluid.getX(), fluid.getY(), fluid.getZ())) return null;
		String block = filler(player);
		Direction face = block == null ? null : seenOrAnySupportFace(player, fluid);
		if (face == null) return null;
		if (plugsAndGoesOn()) {
			// Lava on three or more sides of the plug is a lake, not a pocket in the way: the leg ends there.
			int hot = 0;
			for (Direction side : Direction.values()) {
				BlockPos beside = fluid.relative(side);
				if (cut.contains(beside) || cells.contains(beside)) continue;
				BlockState near = seen.known(beside.getX(), beside.getY(), beside.getZ());
				if (near != null && near.getFluidState().is(FluidTags.LAVA)) hot++;
			}
			if (hot < 3) {
				sealing = true;
				sealingCode = "LAVA_AHEAD";
				if (notes.size() < 8) notes.add("plugged lava at " + cell(fluid) + " and dug on");
				return startPlace(player, fluid, face, block, null, what);
			}
			what += "; lava on " + hot + " sides of it (a lake)";
		}
		// A search digs on past running lava: its pool is further in.
		if (roundsLava() || round != null && exposesLava() && !player.level().getFluidState(fluid).isSource()) return plugAndTurn(player, cells.contains(fluid) || cut.contains(fluid) ? fluid : openedBeside(fluid), fluid, face, block, what);
		return startPlace(player, fluid, face, block, "LAVA_AHEAD", what);
	}

	/** Mining this long with lava seen within three blocks is not getting through: the lava reflex keeps taking the body. */
	private static final int LAVA_WORRIED_TICKS = 200;

	private static boolean lavaNear(ServerPlayer player) {
		SeenTerrain.Reader<BlockState> seen = SeenTerrain.of(player);
		for (BlockPos at : BlockPos.betweenClosed(player.blockPosition().offset(-3, -3, -3), player.blockPosition().offset(3, 3, 3))) {
			BlockState state = seen.known(at.getX(), at.getY(), at.getZ());
			if (state != null && state.getFluidState().is(FluidTags.LAVA)) return true;
		}
		return false;
	}

	/** dig.roundLava works with the steps and headings dig.roundWater remembers; a shaft has no other heading, a lava search wants the lava. */
	private boolean roundsLava() {
		return round != null && active != Pattern.SHAFT && !"minecraft:lava".equals(stopWhenSeen) && !"minecraft:obsidian".equals(stopWhenSeen)
				&& DigRoundLava.enabled();
	}

	/** dig.exposeLava: this dig looks for lava, so it opens the block it hears lava behind. */
	private boolean exposesLava() {
		return sealFluids && active != Pattern.SHAFT && "minecraft:lava".equals(stopWhenSeen) && DigExposeLava.enabled();
	}

	/** The lava this dig looked for is in view: first close what it opened and lava runs into, then the order is done. */
	private TickResult foundLava(ServerPlayer player, BlockPos source) {
		if (player.level().getFluidState(source).isSource()) lavaAtStop = source;
		String filler = phase == Phase.PLACE || sealsThisStep >= MAX_SEALS_PER_STEP || seals >= MAX_SEALS || player.isInLava() ? null : filler(player);
		if (filler != null && feet != null) {
			SeenTerrain.Reader<BlockState> seen = SeenTerrain.of(player);
			Set<BlockPos> opened = new java.util.LinkedHashSet<>(cells);
			for (BlockPos at : cut) if (at.distManhattan(feet) <= 3) opened.add(at);
			for (BlockPos at : opened) {
				// The pool's own edge stays: it is what the order is after.
				if (isBody(player, at) || player.level().getFluidState(at).isSource() || !player.level().getBlockState(at).canBeReplaced() || !DigExposeLava.pours(at, near -> {
					BlockState known = seen.known(near.getX(), near.getY(), near.getZ());
					return known != null && known.getFluidState().is(FluidTags.LAVA);
				})) continue;
				Direction face = supportFace(player, at);
				if (face != null) { lavaFound = source; return startPlace(player, at, face, filler, FOUND, null); }
			}
		}
		return targetSeen(player, source);
	}

	/** What a block closing the way to lava just found is placed for ({@code afterPlaceCode}): the order is done with it. */
	private static final String FOUND = "TARGET_SEEN";

	/** The cell of this step that lies against {@code fluid}, or the fluid's own. */
	private BlockPos openedBeside(BlockPos fluid) {
		for (BlockPos cell : cells) if (cell.distManhattan(fluid) == 1) return cell;
		return fluid;
	}

	private TickResult plugAndTurn(ServerPlayer player, BlockPos opening, BlockPos at, Direction face, String filler, String what) {
		blockedCell = opening;
		fromLava = true;
		sealing = true;
		sealingCode = "LAVA_AHEAD";
		turnAfterSeal = true;
		return startPlace(player, at, face, filler, null, what + "; plugged it");
	}

	/**
	 * The lava to plug is out of reach or sight: close the cell this step opened toward it instead. With none open any more
	 * (the lava reflex closed it, or the rock there still stands) the dig just turns away. Null when a hole stays open.
	 */
	private TickResult closeNearer(ServerPlayer player) {
		if (!(roundsLava() || exposesLava()) || !"LAVA_AHEAD".equals(sealingCode) || player.isInLava() || cells.contains(placeAt)) return null;
		BlockPos lava = placeAt;
		List<BlockPos> open = cells.stream().filter(at -> !isBody(player, at) && player.level().getBlockState(at).canBeReplaced())
				.sorted(java.util.Comparator.comparingInt(at -> at.distManhattan(lava))).toList();
		blockedCell = openedBeside(lava);
		if (open.isEmpty()) return turnFromLava(player, afterPlace + "; the way to it is closed");
		String block = filler(player);
		// A cell with a face in sight first: a block put on one the eye cannot see is refused.
		if (block != null) for (boolean sight : new boolean[] { true, false }) for (BlockPos at : open) {
			Direction face = sight ? supportFace(player, at) : supportFace(player.level(), at);
			if (face != null) return plugAndTurn(player, at, at, face, block, afterPlace);
		}
		return null;
	}

	private TickResult turnFromLava(ServerPlayer player, String why) {
		fromLava = true;
		afterPlace = why;
		return turnFromWater(player);
	}

	/** Water trickling into the cut is sealed with a carried block, at its seen feeder when there is one; a lake is the model's call. */
	private TickResult sealWater(ServerPlayer player, BlockPos opening, BlockPos fluid, String what) {
		if (!sealFluids) return null;
		blockedCell = opening;
		if (round != null && sealsThisStep >= MAX_SEALS_PER_STEP && seals < MAX_SEALS) {
			TickResult past = roundWater(player, opening, fluid, what + "; water keeps coming after " + sealsThisStep + " blocks placed into it");
			if (past != null) return past;
		}
		if (sealsThisStep >= MAX_SEALS_PER_STEP || seals >= MAX_SEALS)
			return stop(player, "WATER_AHEAD", what + "; water keeps coming after " + seals + " blocks placed into it (a lake or aquifer); not going further");
		BlockPos target = fluid;
		// Water standing in the cut or around the body is fed from beside it: seal the feeder the eye sees.
		if (cells.contains(fluid) || cut.contains(fluid) || isBody(player, fluid)) {
			SeenTerrain.Reader<BlockState> seen = SeenTerrain.of(player);
			for (Direction side : Direction.values()) {
				BlockPos feeder = fluid.relative(side);
				if (cells.contains(feeder) || cut.contains(feeder) || isBody(player, feeder) || !seen.seesNow(feeder.getX(), feeder.getY(), feeder.getZ())) continue;
				BlockState known = seen.known(feeder.getX(), feeder.getY(), feeder.getZ());
				if (known != null && known.getFluidState().is(FluidTags.WATER) && feeder.distToCenterSqr(player.getEyePosition()) <= 20.0D) {
					target = feeder;
					break;
				}
			}
		}
		// The water is in the body's own cell, where no block goes: get out of it first.
		if (isBody(player, target) && player.isInWater() && waterExit != null && waterExit.more())
			return leaveWater(player, dev.agaminggod.mineagen.server.runtime.GameClock.nowMs());
		if (isBody(player, target) || target.distToCenterSqr(player.getEyePosition()) > 20.0D) return null;
		// Water on three or more sides of the cell is a body of water (an aquifer, a lake), not a trickle: the model's call.
		SeenTerrain.Reader<BlockState> around = SeenTerrain.of(player);
		int wet = 0;
		for (Direction side : Direction.values()) {
			BlockPos beside = target.relative(side);
			BlockState near = around.known(beside.getX(), beside.getY(), beside.getZ());
			if (near != null && near.getFluidState().is(FluidTags.WATER) && !cut.contains(beside) && !cells.contains(beside)) wet++;
		}
		TickResult past = round != null && wet >= 3 ? roundWater(player, opening, target, what + "; water on " + wet + " sides of it") : null;
		if (past != null) return past;
		if (wet >= 3) return stop(player, "WATER_AHEAD", what + "; water on " + wet + " sides of it: a body of water (an aquifer or lake), not a trickle; not going further");
		String filler = filler(player);
		if (filler == null) return null;
		Direction face = supportFace(player, target);
		if (face != null) {
			sealing = true;
			sealingCode = "WATER_AHEAD";
			return startPlace(player, target, face, filler, null, what);
		}
		// No face into the water shows from here: wall off the opened cell instead and dig on another way.
		if (opening == null || isBody(player, opening) || opening.equals(target) || opening.distToCenterSqr(player.getEyePosition()) > 20.0D) return null;
		BlockState inOpening = player.level().getBlockState(opening);
		if (!inOpening.canBeReplaced()) {
			// Not mined yet: the block itself keeps the water out; leave it and dig on another way.
			afterPlace = what + "; left the block at " + cell(opening) + " in place";
			return turnFromWater(player);
		}
		Direction wall = supportFace(player, opening);
		if (wall == null) return null;
		sealing = true;
		sealingCode = "WATER_AHEAD";
		turnAfterSeal = true;
		return startPlace(player, opening, wall, filler, null, what + "; walled off the opened cell");
	}

	/** dig.roundWater: closes the cell that opened onto a body of water and turns; null when no block goes in. */
	private TickResult roundWater(ServerPlayer player, BlockPos opening, BlockPos water, String what) {
		// A shaft has no other heading, and its landing looks at every wall before it goes on.
		if (active == Pattern.SHAFT) return null;
		BlockState inOpening = opening == null ? null : player.level().getBlockState(opening);
		// Not mined yet, or open, dry or wet, before the step: nothing was opened, so nothing needs a block. A cell that
		// flooded as it broke is still the one being mined.
		boolean opened = opening != null && (cut.contains(opening) || mining != null && cellIndex < cells.size() && opening.equals(cells.get(cellIndex)));
		if (opening != null && !isBody(player, opening) && (!inOpening.canBeReplaced() || !opened && inOpening.getFluidState().is(FluidTags.WATER)
				|| openBefore.contains(opening) && inOpening.getFluidState().isEmpty())) {
			afterPlace = what + "; left " + cell(opening) + " as it was";
			return turnFromWater(player);
		}
		String filler = filler(player);
		if (filler == null) return null;
		for (BlockPos at : opening == null || opening.equals(water) ? List.of(water) : List.of(opening, water)) {
			if (isBody(player, at) || at.distToCenterSqr(player.getEyePosition()) > 20.0D || !player.level().getBlockState(at).canBeReplaced()) continue;
			Direction face = supportFace(player, at);
			if (face != null) return sealAndTurn(player, at, face, filler, what + "; walled it off");
		}
		return null;
	}

	private TickResult sealAndTurn(ServerPlayer player, BlockPos at, Direction face, String filler, String what) {
		sealing = true;
		sealingCode = "WATER_AHEAD";
		turnAfterSeal = true;
		return startPlace(player, at, face, filler, null, what);
	}

	/** dig.roundWater: every side here is wet, so back along the last step and round from there; null when it cannot. */
	private TickResult stepBack(ServerPlayer player) {
		DigRoundWater.Step step = round == null || !player.onGround() ? null : round.back(player.blockPosition().getY());
		if (step == null) return null;
		releaseInput();
		heading = step.heading();
		feet = step.from();
		triedAt = feet;
		triedHere.clear();
		triedHere.addAll(round.tried(feet));
		lastStepHeading = round.arrivedBy();
		backAt = lastStepHeading == null ? null : lastStepHeading.getOpposite();
		blockedAt = heading;
		backWalk = new ServerNavigationController(Vec3.atBottomCenterOf(feet), 0.35D, false, dev.agaminggod.mineagen.server.runtime.GameClock.nowMs(), DigRoundWater.BACK_MS, false);
		return TickResult.running(progress(player));
	}

	private TickResult walkBack(ServerPlayer player, long nowEpochMs) {
		TickResult walked = backWalk.tick(player, nowEpochMs);
		if (walked.state() == State.RUNNING) return TickResult.running(progress(player));
		backWalk.cancel(player);
		backWalk = null;
		if (walked.state() != State.SUCCEEDED || !feetCell(player).equals(feet))
			return stop(player, fromLava ? "LAVA_AHEAD" : "WATER_AHEAD", afterPlace + "; no other heading there is " + (fromLava ? "safe" : "dry") + ", and the way back to " + cell(feet) + " is shut (" + walked.reasonCode() + ")");
		if (notes.size() < 8) notes.add("stepped back to " + cell(feet) + " to go round " + (fromLava ? "lava" : "water"));
		return turnFromWater(player);
	}

	/** dig.roundOre: leaves an ore no carried tool can harvest in the wall and digs on beside it; null when no way is left. */
	private TickResult roundOre(ServerPlayer player, BlockPos cell, BlockState ore, String why) {
		if (active == Pattern.SHAFT || twoColumn) return null;
		// Straight overhead it is in the way whatever the heading; in the goal's own column there is no way beside it; met
		// again, the way round led back to it.
		if (round == null && active == Pattern.STAIRS_UP && feet != null && cell.equals(feet.above(2))) return null;
		if ((targetX != null || targetZ != null) && (targetX == null || targetX == cell.getX()) && (targetZ == null || targetZ == cell.getZ())) return null;
		if (!leftOres.add(cell.immutable())) return null;
		noteOre(blockId(ore), cell);
		blockedCell = cell;
		return turnFrom(player, blockId(ore) + " it cannot harvest");
	}

	/** Blocks still to go: in height for a dig to a level, along the floor for one to a column, else along the ordered heading. */
	private int left(BlockPos at) {
		if (pattern != Pattern.TUNNEL && targetY != null) return Math.abs(targetY - at.getY());
		if (targetX != null || targetZ != null) return (targetX == null ? 0 : Math.abs(targetX - at.getX())) + (targetZ == null ? 0 : Math.abs(targetZ - at.getZ()));
		return ordered == null ? 0 : -(at.getX() * ordered.getStepX() + at.getZ() * ordered.getStepZ());
	}

	/** After walling off a cell that let water in: dig on along another heading (never back up the cut), else stop. */
	private TickResult turnFromWater(ServerPlayer player) {
		String code = fromLava ? "LAVA_AHEAD" : "WATER_AHEAD";
		if (round != null && !round.another(left(feet == null ? player.blockPosition() : feet), player.level().getGameTime()))
			return stop(player, code, afterPlace + (fromLava ? "; met lava or water " : "; met water ") + round.meets() + " times and found no way round it");
		TickResult turned = turnFrom(player, null);
		if (turned != null) return turned;
		TickResult back = turns < MAX_TURNS ? stepBack(player) : null;
		if (back != null) return back;
		return stop(player, code, afterPlace + (fromLava ? "; no other heading here is safe (tried " : "; no other heading here is dry (tried ")
				+ String.join(", ", triedHere.stream().map(Direction::getName).toList()) + ")");
	}

	/** Digs on along another heading, or level the same way for a climb with the trouble overhead; null when none is left. */
	private TickResult turnFrom(ServerPlayer player, String ore) {
		if (feet == null) feet = player.blockPosition();
		if (over != null && over.running()) {
			over.drop();
			crossNext = false;
			crossSteps = 0;
		}
		if (!feet.equals(triedAt)) {
			triedAt = feet;
			triedHere.clear();
			if (round != null) triedHere.addAll(round.tried(feet));
			backAt = (lastStepHeading != null ? lastStepHeading : heading).getOpposite();
			blockedAt = heading;
		}
		// Trouble overhead: a climb goes on level the same way, further each time, to come out from under a lake.
		if (round != null && active == Pattern.STAIRS_UP && !levelStep && turns < MAX_TURNS && blockedCell != null
				&& !stepCells(Pattern.TUNNEL, feet, heading).contains(blockedCell)) {
			turns++;
			// Held for the whole run: turning to the goal's column on every step would lead it round in a ring.
			detourSteps = round.levelOff(ore == null);
			if (notes.size() < 8) notes.add("went on level under " + (ore == null ? fromLava ? "lava" : "water" : ore) + " at y" + feet.getY());
			phase = Phase.START;
			phaseTicks = 0;
			mining = null;
			return TickResult.running(progress(player));
		}
		triedHere.add(heading);
		if (round != null) round.tried(feet).add(heading);
		// Nothing is dug behind the first step, so straight back is a way round too.
		if (round != null && lastStepHeading == null) backAt = null;
		List<Direction> sides = round != null ? DigWaterExit.sides(heading, backAt) : List.of(heading.getClockWise(), heading.getCounterClockWise());
		if (turns < MAX_TURNS) for (Direction side : sides) {
			if (triedHere.contains(side) || side == backAt) continue;
			turns++;
			int level = round != null && active == Pattern.STAIRS_UP ? round.levelOff(ore == null) : 0;
			if (notes.size() < 8) notes.add((ore == null ? fromLava ? "kept clear of lava" : "walled off water" : "left " + ore) + " and turned " + side.getName() + " at y" + feet.getY());
			heading = side;
			offCourse |= round != null || ore != null;
			mining = ore == null ? mining : null;
			detourSteps = Math.max(level, round != null && ore == null ? round.detour(DETOUR_STEPS) : DETOUR_STEPS);
			phase = Phase.START;
			phaseTicks = 0;
			return TickResult.running(progress(player));
		}
		return null;
	}

	/**
	 * Flowing water at the body's feet with the head in air: a player keeps digging in a trickle; its feeder is what gets
	 * sealed. Water at the head is not a trickle.
	 */
	private static boolean trickleAtBody(ServerPlayer player, BlockPos at, BlockState state) {
		return isBody(player, at) && at.getY() < Mth.floor(player.getEyeY()) && !player.isEyeInFluid(FluidTags.WATER)
				&& state.getFluidState().is(FluidTags.WATER) && !state.getFluidState().isSource();
	}

	private Direction supportFace(ServerPlayer player, BlockPos at) {
		ServerLevel level = player.level();
		Vec3 eye = player.getEyePosition();
		for (Direction face : new Direction[] { Direction.UP, Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST, Direction.DOWN }) {
			BlockPos support = at.relative(face.getOpposite());
			if (!sturdy(level, support, level.getBlockState(support))) continue;
			if (dev.agaminggod.mineagen.server.runtime.TargetSightline.block(level, net.minecraft.world.phys.shapes.CollisionContext.of(player),
					eye, support, player.blockInteractionRange(), face) != null) return face;
		}
		return null;
	}

	private Direction seenOrAnySupportFace(ServerPlayer player, BlockPos at) {
		Direction face = supportFace(player, at);
		return face != null ? face : supportFace(player.level(), at);
	}

	private Direction supportFace(ServerLevel level, BlockPos at) {
		for (Direction face : new Direction[] { Direction.UP, Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST, Direction.DOWN }) {
			BlockPos support = at.relative(face.getOpposite());
			if (sturdy(level, support, level.getBlockState(support))) return face;
		}
		return null;
	}

	private BlockPos seenFluidBeside(ServerPlayer player, BlockPos cell, boolean lava) {
		SeenTerrain.Reader<BlockState> seen = SeenTerrain.of(player);
		for (Direction side : Direction.values()) {
			BlockPos neighbour = cell.relative(side);
			if (!seen.eyeSeesNow(neighbour.getX(), neighbour.getY(), neighbour.getZ())) continue;
			BlockState known = seen.known(neighbour.getX(), neighbour.getY(), neighbour.getZ());
			if (known != null && !lava && trickleAtBody(player, neighbour, known)) continue;
			if (known != null && known.getFluidState().is(lava ? FluidTags.LAVA : FluidTags.WATER)) return neighbour;
		}
		return null;
	}

	/**
	 * A full inventory before a block breaks. A discard-listed drop stays on the ground (throwing a stack to take one item
	 * is no gain); any other may cost the smallest discard-listed stack, at most {@link KillDropCollector#ROOM_STACKS} a
	 * call while {@link KillDropCollector#KEEP_BLOCKS} stay for building; else INVENTORY_FULL.
	 */
	private TickResult inventoryRoom(ServerPlayer player, BlockPos cell, BlockState state) {
		if (player.isCreative()) return null;
		int free = player.getInventory().getFreeSlot();
		if (free >= 0) return null;
		String[] ids = inventoryIds(player);
		int[] counts = inventoryCounts(player);
		setAsidePromised(roomOwed, ids, counts, roomStacks, this::slotFor);
		ItemStack tool = player.getMainHandItem();
		for (ItemStack drop : Block.getDrops(state, player.level(), cell, null, player, tool)) {
			if (InventoryRoom.canTake(player, drop)) continue;
			String dropId = itemId(drop);
			// One slot takes the whole kind: a stack is already promised for it. Once thrown, a kind that fills up again is asked anew.
			if (roomOwed.contains(dropId)) continue;
			while (!InventoryRoom.canTake(player, drop)) {
				int slot = slotFor(dropId, ids, counts, roomStacks + roomOwed.size());
				if (slot == LEAVE_DROP) { leftOnGround.merge(dropId, drop.getCount(), Integer::sum); break; }
				if (slot == STOP_FULL) {
					return stop(player, "INVENTORY_FULL", "Inventory is full; " + dropId + " from " + blockId(state) + " at " + cell(cell) + " would stay on the ground"
							+ (discard.isEmpty() ? "" : roomStacks >= KillDropCollector.ROOM_STACKS ? " (" + roomStacks + " stacks already thrown this call)"
									: " (" + (DigFullBag.enabled() ? DigFullBag.KEEP + " plain" : KillDropCollector.KEEP_BLOCKS + " discard-listed") + " blocks are kept for building)") + junkOptions(player));
				}
				// Thrown now, the stack lies in the tunnel ahead and is back in the bag before the drop is mined.
				if (KillDropCollector.junkRoom()) { roomOwed.add(dropId); ids[slot] = null; counts[slot] = 0; break; }
				String refused = throwFor(player, slot, dropId);
				if (refused != null) return stop(player, "INVENTORY_FULL", "Discard refused: " + refused + junkOptions(player));
				roomStacks++;
			}
		}
		return null;
	}

	/** Q-drops the stack in {@code slot}; null when it went, else why not. */
	private String throwFor(ServerPlayer player, int slot, String dropId) {
		ItemStack junk = player.getInventory().getItem(slot);
		String label = shortId(itemId(junk)) + "*" + junk.getCount();
		String refused = environment.discard(player, slot, junk.getCount());
		if (refused == null && heldEnd != null) heldThrows.add(label + " for " + shortId(dropId));
		else if (refused == null && notes.size() < 8) notes.add("Q-dropped " + label + " for " + shortId(dropId));
		return refused;
	}

	/** Loose stone at the feet may take the slot first; it is thrown again at most this often a call. */
	private static final int ROOM_AGAIN = 6;

	/** As a player does: throws the junk when standing at the drop, which comes in at once while a thrown stack cannot for 2 s. */
	private void throwForDropInReach(ServerPlayer player) {
		if ((roomOwed.isEmpty() && roomMadeFor.isEmpty()) || player.getInventory().getFreeSlot() >= 0) return;
		for (var item : player.level().getEntitiesOfClass(net.minecraft.world.entity.item.ItemEntity.class, player.getBoundingBox().inflate(1.0D, 0.5D, 1.0D),
				item -> item.isAlive() && !item.hasPickUpDelay()
						&& (roomOwed.contains(itemId(item.getItem())) || roomMadeFor.contains(item.getUUID())))) {
			if (InventoryRoom.canTake(player, item.getItem())) continue;
			String dropId = itemId(item.getItem());
			boolean again = roomMadeFor.contains(item.getUUID());
			if (again && ++roomAgain > ROOM_AGAIN) return;
			int thrown = again ? 0 : roomStacks;
			int slot = slotFor(dropId, inventoryIds(player), inventoryCounts(player), thrown);
			if (slot < 0 || throwFor(player, slot, dropId) != null) continue;
			if (roomMadeFor.add(item.getUUID())) roomStacks++;
			roomOwed.remove(dropId);
			return;
		}
	}

	static final int LEAVE_DROP = -1;
	static final int STOP_FULL = -2;

	/** For a drop that does not fit: {@link #LEAVE_DROP}, a main-inventory slot to Q-drop, or {@link #STOP_FULL}. */
	static int roomFor(String dropId, Set<String> discard, String[] ids, int[] counts, int thrown) {
		if (discard.contains(dropId)) return LEAVE_DROP;
		if (thrown >= KillDropCollector.ROOM_STACKS) return STOP_FULL;
		int slot = KillDropCollector.junkSlot(ids, counts, dropId, discard);
		return slot < 0 ? STOP_FULL : slot;
	}

	/** Ground a tunnel cuts through that is worth no stack of stone. */
	private static final Set<String> PLAIN_GROUND = Set.of("minecraft:netherrack", "minecraft:basalt", "minecraft:calcite", "minecraft:end_stone",
			"minecraft:sandstone", "minecraft:red_sandstone");

	/**
	 * {@link #roomFor} for body.junkRoom: stone the order collects or the body still needs is taken when a stack may go for it.
	 * With none to throw, only the order's own stone stops the dig; other stone stays on the ground and the dig goes on.
	 */
	static int ownRoomFor(String dropId, Set<String> keep, String[] ids, int[] counts, int thrown) {
		boolean wanted = keep.contains(dropId) || KillDropCollector.needed(dropId, ids, counts);
		boolean plain = KillDropCollector.JUNK.contains(dropId) || PLAIN_GROUND.contains(dropId);
		if (!wanted && plain) return LEAVE_DROP;
		int noRoom = plain && !keep.contains(dropId) ? LEAVE_DROP : STOP_FULL;
		if (thrown >= KillDropCollector.ROOM_STACKS) return noRoom;
		int slot = KillDropCollector.junkSlot(ids, counts, dropId, KillDropCollector.junkBut(dropId, keep), KillDropCollector.JUNK, true);
		return slot < 0 ? noRoom : slot;
	}

	/**
	 * Takes the stacks already promised to drops still on the ground out of {@code ids} and {@code counts}, so no stack is
	 * promised twice; a promise the bag can no longer keep is dropped from {@code owed} and asked anew.
	 */
	static void setAsidePromised(Set<String> owed, String[] ids, int[] counts, int thrown, SlotPick pick) {
		int promised = 0;
		for (var kinds = owed.iterator(); kinds.hasNext();) {
			int slot = pick.slotFor(kinds.next(), ids, counts, thrown + promised);
			if (slot < 0) { kinds.remove(); continue; }
			ids[slot] = null;
			counts[slot] = 0;
			promised++;
		}
	}

	interface SlotPick { int slotFor(String dropId, String[] ids, int[] counts, int thrown); }

	private int slotFor(String dropId, String[] ids, int[] counts, int thrown) {
		int slot = ownRoomRule ? ownRoomFor(dropId, keep, ids, counts, thrown) : roomFor(dropId, discard, ids, counts, thrown);
		return slot == STOP_FULL && DigFullBag.enabled() ? DigFullBag.slot(dropId, collects, ids, counts) : slot;
	}

	private static String[] inventoryIds(ServerPlayer player) {
		String[] ids = new String[36];
		for (int slot = 0; slot < 36; slot++) {
			ItemStack stack = player.getInventory().getItem(slot);
			if (!stack.isEmpty()) ids[slot] = itemId(stack);
		}
		return ids;
	}

	private static int[] inventoryCounts(ServerPlayer player) {
		int[] counts = new int[36];
		for (int slot = 0; slot < 36; slot++) counts[slot] = player.getInventory().getItem(slot).getCount();
		return counts;
	}

	private String caveMode() { return smallCaves ? "small" : Boolean.toString(throughCaves); }

	/** Only currently seen air is counted, never blocks hidden behind the cave walls. */
	private boolean smallOpening(ServerPlayer player, BlockPos opening) {
		SeenTerrain.Reader<BlockState> seen = SeenTerrain.of(player);
		return smallOpening(opening, at -> {
			if (!seen.seesNow(at.getX(), at.getY(), at.getZ()) || cut.contains(at) || cells.contains(at) || isBody(player, at)) return false;
			BlockState known = seen.known(at.getX(), at.getY(), at.getZ());
			return known != null && passable(player.level(), at, known);
		});
	}

	static boolean smallOpening(BlockPos opening, java.util.function.Predicate<BlockPos> seenAir) {
		if (opening == null) return false;
		var queue = new java.util.ArrayDeque<BlockPos>();
		var visited = new HashSet<BlockPos>();
		queue.add(opening);
		while (!queue.isEmpty()) {
			BlockPos at = queue.removeFirst();
			if (!visited.add(at) || !seenAir.test(at)) continue;
			if (Math.abs(at.getX() - opening.getX()) > 3 || Math.abs(at.getY() - opening.getY()) > 3
					|| Math.abs(at.getZ() - opening.getZ()) > 3) return false;
			if (visited.stream().filter(seenAir).count() > SMALL_CAVE_CELLS) return false;
			for (Direction side : Direction.values()) queue.add(at.relative(side));
		}
		return true;
	}

	private static final Set<String> JUNK_HINTS = Set.of("minecraft:cobblestone", "minecraft:cobbled_deepslate", "minecraft:diorite",
			"minecraft:andesite", "minecraft:granite", "minecraft:tuff", "minecraft:dirt", "minecraft:gravel");

	private static String junkOptions(ServerPlayer player) {
		List<String> stacks = new ArrayList<>();
		for (int slot = 0; slot < 36; slot++) {
			ItemStack stack = player.getInventory().getItem(slot);
			if (!stack.isEmpty() && JUNK_HINTS.contains(itemId(stack))) stacks.add(shortId(itemId(stack)) + "*" + stack.getCount() + " slot " + slot);
		}
		return "; candidate junk stacks: " + (stacks.isEmpty() ? "none" : String.join(", ", stacks))
				+ "; choose discard:[item ids] in the next dig_to call to Q-drop only those stacks when full (default []), or drop_item {slot,count}";
	}

	/** {@code found}: the lava a search stopped for, named before any other when it is a source. */
	private String lavaOptions(ServerPlayer player, BlockPos found) {
		BlockPos lava = found != null && player.level().getFluidState(found).isSource() ? found : ServerTravelController.sees(player, "minecraft:lava");
		boolean source = lava != null && player.level().getFluidState(lava).isSource();
		if (lava != null && !source) {
			BlockPos beyond = ServerTravelController.seesLavaSource(player);
			if (beyond != null) { lava = beyond; source = true; }
		}
		PoolMemory.saw(player, lava);
		boolean held = player.getMainHandItem().is(Items.WATER_BUCKET) || player.getOffhandItem().is(Items.WATER_BUCKET);
		boolean carried = bucketSlot(player) >= 0;
		String bucket = held ? "water bucket held" : carried ? "water bucket carried in hotbar/offhand" : "no water bucket in hotbar/offhand";
		SeenTerrain.Reader<BlockState> seen = SeenTerrain.of(player);
		return lavaTip(lava, source, lavaAtStop != null ? lavaAtStop : besidePlug(lavaPlugged, at -> seen.known(at.getX(), at.getY(), at.getZ())), bucket);
	}

	/** A source known right beside the one this dig plugged: the rest of its pool; null when none was seen. */
	static BlockPos besidePlug(BlockPos plugged, Function<BlockPos, BlockState> known) {
		if (plugged != null) for (Direction side : Direction.values()) {
			BlockState state = known.apply(plugged.relative(side));
			if (state != null && state.getFluidState().isSource() && state.getFluidState().getType().isSame(Fluids.LAVA)) return plugged.relative(side);
		}
		return null;
	}

	/**
	 * What a lava stop tells the caller to do next. Only a source is a pool to cast at: {@code inView} is one when
	 * {@code source}, else running lava a bucket cannot take; {@code sourceBefore} is a source seen earlier in this call.
	 */
	static String lavaTip(BlockPos inView, boolean source, BlockPos sourceBefore, String bucket) {
		BlockPos pool = inView != null && source ? inView : sourceBefore;
		if (pool != null) return "; lava pool " + (pool == inView ? "seen at " : "last seen before plugging at ") + cell(pool) + "; " + bucket + "; cast_obsidian {x:" + pool.getX() + ",y:" + pool.getY()
				+ ",z:" + pool.getZ() + ",count:4,timeoutMs:300000} casts at this seen pool (needs water bucket and empty bucket; move into reach if needed)";
		if (inView != null) return "; running lava seen at " + cell(inView) + ", not a pool: a bucket cannot take it, and no source to cast from is in view; " + bucket;
		return "; " + bucket + "; pool coordinates not seen: the lava sound only gives direction/range; expose it safely before cast_obsidian";
	}

	/** Route digging's hotbar slot by {@link MiningTools#routeSlot}, swapped in from the main inventory when needed. */
	public static int toolSlot(ServerPlayer player, BlockState state) {
		int[] swap = MiningTools.routeSwap(player.getInventory(), state);
		if (swap != null) dev.agaminggod.mineagen.server.runtime.AdvancedInteractionService.swapIntoHotbar(player, swap[0], swap[1]);
		return MiningTools.routeSlot(player.getInventory(), state, 9);
	}

	private static String toolHint(ServerPlayer player, BlockState state) {
		for (int slot = 9; slot < 36; slot++) {
			ItemStack stack = player.getInventory().getItem(slot);
			if (!stack.isEmpty() && stack.isCorrectToolForDrops(state))
				return "; " + itemId(stack) + " is in inventory slot " + slot + " (move it to the hotbar)";
		}
		return "";
	}

	private static String filler(ServerPlayer player) {
		for (String id : FILLERS) {
			for (int slot = 0; slot < 36; slot++) {
				ItemStack stack = player.getInventory().getItem(slot);
				if (!stack.isEmpty() && stack.getItem() instanceof BlockItem && itemId(stack).equals(id)) return id;
			}
		}
		return null;
	}

	static boolean passable(ServerLevel level, BlockPos at, BlockState state) {
		return state.getCollisionShape(level, at).isEmpty() && state.getFluidState().isEmpty() && !state.isSolidRender();
	}

	/** Nothing to break: air, or a cell with no collision, outline or fluid. A plant has an outline the crosshair meets. */
	static boolean open(ServerLevel level, BlockPos at, BlockState state) {
		return state.isAir() || state.getCollisionShape(level, at).isEmpty() && state.getShape(level, at).isEmpty() && state.getFluidState().isEmpty();
	}

	static boolean standable(ServerLevel level, BlockPos at, BlockState state) {
		return !state.getCollisionShape(level, at).isEmpty() && state.getFluidState().isEmpty();
	}

	static boolean sturdy(ServerLevel level, BlockPos at, BlockState state) {
		return state.getFluidState().isEmpty() && state.isFaceSturdy(level, at, Direction.UP);
	}

	private static boolean isBody(ServerPlayer player, BlockPos at) {
		return player.getBoundingBox().intersects(new AABB(at));
	}

	static boolean isOre(BlockState state) {
		String id = blockId(state);
		return id.endsWith("_ore") || id.equals("minecraft:ancient_debris");
	}

	private void noteOre(String id, BlockPos at) {
		if (oresSeen.containsKey(id + "@" + at.asLong())) return;
		oresSeen.put(id + "@" + at.asLong(), at);
		oreCounts.merge(id, 1, Integer::sum);
	}


	private void hold(ServerPlayer player, float forward, boolean jump, boolean attack, float yaw, float pitch) {
		hold(player, forward, jump, attack, yaw, pitch, player.getInventory().getSelectedSlot());
	}

	private void hold(ServerPlayer player, float forward, boolean jump, boolean attack, float yaw, float pitch, int slot) {
		applyInput(player, forward, jump, false, attack, yaw, pitch, slot);
	}

	private void applyInput(ServerPlayer player, float forward, boolean jump, boolean sneak, boolean attack, float yaw, float pitch, int slot) {
		if (lease == null) {
			input = AgentInputRuntime.controller(player);
			lease = input.acquire(AgentInputRuntime.requireAgentId(player), InputOwner.NAVIGATION, 100);
		}
		input.apply(lease, new AgentInputState(forward, 0.0F, jump, sneak, false, attack, false, yaw, pitch, slot, InteractionHand.MAIN_HAND));
	}

	private void releaseInput() {
		if (lease == null) return;
		try {
			input.release(lease);
		} catch (LeasedServerInputController.StaleInputLeaseException ignored) {
			// A lifecycle clear may already have invalidated every lease.
		}
		lease = null;
		input = null;
	}


	private TickResult done(ServerPlayer player) {
		releaseInput();
		String goal = pattern == Pattern.TUNNEL ? "Reached the tunnel goal" : "Reached y" + player.blockPosition().getY();
		return TickResult.succeeded("DIG_GOAL_REACHED", summary(player, goal));
	}

	/** stairs_up out of the ground short of its y: a success, as the climb's point (getting out) is met. */
	private TickResult outInTheOpen(ServerPlayer player) {
		releaseInput();
		int y = player.blockPosition().getY();
		return TickResult.succeeded(OPEN_SKY_REACHED, summary(player, "Under open sky at y" + y + ", " + (targetY - y) + " below y" + targetY
				+ ": nothing left to dig, and the next step would be a block built in the air; walk on from here (travel_to), or to a wall or slope to dig up from"));
	}

	public static final String OPEN_SKY_REACHED = "OPEN_SKY_REACHED";

	/** A stairs_up step with nothing to dig that would be built into dry air, under open sky over the head here and over the step. */
	static boolean outInTheOpen(boolean stepStandable, boolean stepDry, boolean cellsOpen, java.util.function.BooleanSupplier skyOverBoth) {
		return !stepStandable && stepDry && cellsOpen && skyOverBoth.getAsBoolean();
	}

	/** Steps ahead within which rising ground (a pit or ravine wall, a slope) keeps an open-air step worth placing. */
	static final int GROUND_AHEAD_STEPS = 4;

	/**
	 * Whether ground ahead rises into the staircase's path within {@link #GROUND_AHEAD_STEPS} steps (leaves ignored): a pit
	 * wall does, so the stairs dig into it; out on the grass nothing does.
	 */
	static boolean groundRisesAhead(BlockPos next, Direction heading, java.util.function.ToIntFunction<BlockPos> top) {
		for (int i = 1; i <= GROUND_AHEAD_STEPS; i++) {
			BlockPos column = next.relative(heading, i);
			// Stairs from next rise one a step: their floor at step i is next.y - 1 + i; top is the first free y above.
			if (top.applyAsInt(column) > next.getY() - 1 + i) return true;
		}
		return false;
	}

	/** escape's pit and flooded-bank climbs: steps built in open air are the way out there, toward a rim it has seen. */
	private boolean climbsInTheOpen;

	public ServerDigController climbsInTheOpen(boolean enabled) {
		this.climbsInTheOpen = enabled;
		return this;
	}

	private TickResult stop(ServerPlayer player, String code, String why) {
		if ("LAVA_AHEAD".equals(code) && !why.contains("cast_obsidian")) why += lavaOptions(player, null);
		// Let go of a crouch at an edge (leaning out to look or to place) and the body slides off it: step back first.
		if (pendingCode == null && lease != null && player.onGround() && player.isShiftKeyDown()) {
			BlockPos at = player.blockPosition();
			BlockPos support = standable(player.level(), at.below(), player.level().getBlockState(at.below())) ? at : supportColumn(player);
			if (support != null) {
				pendingCode = code;
				pendingWhy = why;
				startRecenter(player, support, Phase.START);
				return TickResult.running(progress(player));
			}
		}
		if ("CAVE_OPENING".equals(code) && !caveLooked && standsOnOwnBlock(player)) return startCaveLook(player, code, why);
		releaseInput();
		return TickResult.failed(code, summary(player, "Stopped: " + why), progress(player));
	}

	private TickResult finishStop(ServerPlayer player) {
		String code = pendingCode, why = pendingWhy;
		pendingCode = null;
		if ("CAVE_OPENING".equals(code) && !caveLooked && standsOnOwnBlock(player)) return startCaveLook(player, code, why);
		hold(player, 0.0F, false, false, player.getYRot(), player.getXRot());
		releaseInput();
		return TickResult.failed(code, summary(player, "Stopped: " + why), progress(player));
	}

	private String summary(ServerPlayer player, String headline) {
		BlockPos at = player.blockPosition();
		long seconds = Math.max(1L, (dev.agaminggod.mineagen.server.runtime.GameClock.nowMs() - startedAt) / 1000L);
		StringBuilder text = new StringBuilder(headline).append(". At ").append(cell(at)).append(", ").append(pattern.wireName())
				.append(twoColumn ? " (two columns, checks each floor)" : "")
				.append(shaftEndY != null ? " to y" + shaftEndY + " then steep_down" : "")
				.append(" heading ").append(heading == null ? "none" : heading.getName()).append("; ").append(blocksMined).append(" blocks mined in ")
				.append(steps).append(" steps over ").append(seconds).append(" s (y").append(startY).append(" to y").append(at.getY()).append(')');
		if (!minedCounts.isEmpty()) text.append("; mined ").append(counts(minedCounts));
		if (!oreCounts.isEmpty()) text.append("; ores seen ").append(counts(oreCounts)).append(" (first at ").append(firstOres()).append(')');
		if (lastTool != null) {
			ItemStack held = player.getMainHandItem();
			text.append("; tool ").append(shortId(lastTool));
			if (itemId(held).equals(lastTool) && held.isDamageableItem()) text.append(' ').append(held.getMaxDamage() - held.getDamageValue()).append(" uses left");
		}
		if (!caves.isEmpty()) text.append("; dug past caves at ").append(String.join(", ", caves));
		if (!drops.isEmpty()) text.append("; dropped ").append(String.join(", ", drops));
		if (!leftOnGround.isEmpty()) text.append("; inventory full, left ").append(counts(leftOnGround)).append(" on the ground " + (DigFullBag.enabled() ? "(not what the order collects)" : "(discard list)"));
		if (crossed > 0) text.append("; ").append(crossed).append(" level steps across cave tops");
		if (seals > 0) text.append("; sealed fluids with ").append(seals).append(seals == 1 ? " block" : " blocks");
		if (!notes.isEmpty()) text.append("; ").append(String.join("; ", notes));
		if (over != null && !over.cost().isEmpty()) text.append("; ").append(over.cost());
		if (lavaFirst != null) text.append("; lava first seen at ").append(cell(lavaFirst)).append(", ").append(fmt(lavaFirstDistance))
				.append(" blocks away, ").append(Math.max(1L, lavaFirstMs / 1000L)).append(" s into the dig");
		String ores = dev.agaminggod.mineagen.server.runtime.OreHarvestFacts.seenLine(player, oresSeen, minedOreCells);
		if (!ores.isEmpty()) text.append("\n").append(ores);
		return text.toString();
	}

	private String firstOres() {
		List<String> out = new ArrayList<>();
		Set<String> named = new HashSet<>();
		for (Map.Entry<String, BlockPos> entry : oresSeen.entrySet()) {
			String id = entry.getKey().substring(0, entry.getKey().indexOf('@'));
			if (named.add(id) && out.size() < 4) out.add(shortId(id) + " " + cell(entry.getValue()));
		}
		return String.join(", ", out);
	}

	private static String counts(Map<String, Integer> counts) {
		List<String> parts = new ArrayList<>();
		counts.entrySet().stream().sorted((a, b) -> b.getValue() - a.getValue()).limit(6)
				.forEach(entry -> parts.add(shortId(entry.getKey()) + " " + entry.getValue()));
		return String.join(", ", parts);
	}

	private double progress(ServerPlayer player) {
		int y = player.blockPosition().getY();
		double value = switch (pattern) {
			case STAIRS_DOWN, STEEP_DOWN, STAIRS_UP, SHAFT -> startY == targetY ? 1.0D : (double) Math.abs(y - startY) / Math.abs(targetY - startY);
			case TUNNEL -> maxBlocks <= 0 ? 0.0D : (double) blocksMined / maxBlocks;
		};
		return Math.max(0.0D, Math.min(0.99D, value));
	}

	public Pattern pattern() {
		return pattern;
	}

	private static String blockId(BlockState state) {
		return BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
	}

	private static String itemId(ItemStack stack) {
		return BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
	}

	private static String shortId(BlockState state) {
		return shortId(blockId(state));
	}

	private static String shortId(String id) {
		return id.startsWith("minecraft:") ? id.substring("minecraft:".length()) : id;
	}

	private static String cell(BlockPos at) {
		return at.getX() + "," + at.getY() + "," + at.getZ();
	}

	private static String fmt(double value) {
		return String.format(Locale.ROOT, "%.1f", value);
	}
}
