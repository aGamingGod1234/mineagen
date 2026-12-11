package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.compat.McCompat;

import com.google.gson.JsonObject;
import dev.agaminggod.mineagen.agent.AgentDomainException;
import dev.agaminggod.mineagen.server.perception.ObservationVisibility;
import dev.agaminggod.mineagen.server.runtime.ElapsedTimeAccumulator;
import dev.agaminggod.mineagen.server.runtime.ServerProtectionPolicy;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputState;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputStates;
import dev.agaminggod.mineagen.server.runtime.reflex.ReflexSensors;
import dev.agaminggod.mineagen.server.runtime.transaction.ServerTransactionAdapter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EntityType;
import dev.agaminggod.mineagen.compat.McEntityTypes;
import net.minecraft.world.entity.LivingEntity;
import dev.agaminggod.mineagen.server.perception.RiskAssessment;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Monster;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.item.ArrowItem;
import net.minecraft.world.item.BowItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ShieldItem;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/**
 * Model-chosen fight_until: fights one mob type until the inventory holds untilCount of untilItem. Each engagement is
 * an ordinary fight_target (melee) or use_ranged untilDead (bow) at the nearest seen target of that type inside the
 * area, with the same aim, reach, timing and pickup those actions have. Between engagements the body walks back to the
 * model's spot (when one was given). It stops at the count, at timeoutMs, at fleeAtHealth, on new lava contact, when a
 * bow-only skill runs out of arrows or bow, when no target was seen for 30 s (after a kill, outside blazes, roof:true and roaming enderman hunts,
 * once a look around of 3 to 5 s finds none left; {@link AreaCleared}), when two engagements in a row fail with the same reason, or when the model
 * cancels. Fire alone does not hand back: as a player plays blazes, the body steps off a
 * fire block and fights on while it burns; with a shield in the offhand it lowers the weapon and raises the shield
 * toward a shot it sees flying at it (vanilla blocking: activation delay, front arc), then fights on.
 *
 * <p>fight_target and use_ranged with untilItem+untilCount run this engine too: the model's named target is fought
 * first and its type is the mob. roof:true (endermen only) first builds a one-cell shelter with carried blocks: two-high
 * walls on three sides, a roof, and a two-high doorway toward the enderman with a lintel block over it (placed from
 * outside, where its face can be seen). A 2.9-block-tall enderman fits neither the cell nor the doorway, so from the
 * cell's middle it stays out of its melee reach while the body's longer reach hits it in the doorway (vanilla). Vanilla
 * counts a stare only when the enderman's eyes see the body's column at their own height, which a roof hides, so the
 * body steps two cells out under open sky to stare a calm enderman hostile, walks back in and swings in place. After a
 * kill it walks out to the drop and back, as a player does.
 */
public final class ServerFightUntilController implements ServerController {
	public static final long DEFAULT_TIMEOUT_MS = 180_000L;
	public static final long MAX_TIMEOUT_MS = 600_000L;
	public static final double DEFAULT_RADIUS = 24.0D;
	public static final float DEFAULT_FLEE_AT_HEALTH = 6.0F;
	static final long NO_TARGET_MS = 30_000L;
	/**
	 * The shield turns to a seen shot that lands within this (a blaze fireball crosses 10 blocks in about a second). 1.5 s,
	 * not 1.0: a vanilla shield blocks only 5 ticks after it is raised, and d41 platform fixture bodies burned 10-20 s a
	 * trial from unblocked fireballs with no fire block touched.
	 */
	static final double GUARD_SHOT_S = 1.5D;
	/** It stays toward that line this many ticks after the last inbound shot (a blaze volley is three shots in 0.6 s). */
	static final long GUARD_HOLD_TICKS = 12L;
	/** How long the body looks toward a kill for a drop it did not see fall (a turn and a glance). */
	static final long DROP_LOOK_MS = 1_500L;
	/** One engagement's own limit; it is then re-chosen (weapon and target) like a player re-reads the fight. */
	static final long MELEE_SEGMENT_MS = 30_000L;
	static final long VOLLEY_SEGMENT_MS = 15_000L;
	/** A target an engagement failed on is passed over for this long. */
	static final long EXCLUDE_MS = 15_000L;
	static final double SPOT_SLACK = 2.0D;
	/** Engagement endings that are not failures: the target moved out of sight or out of the world, or a segment ended. */
	private static final Set<String> SOFT_ENDS = Set.of("TARGET_GONE", "TARGET_NOT_VISIBLE", "TARGET_KILLED",
			"RANGED_VOLLEY_TIMED_OUT", "FIGHT_TIMED_OUT", "ACTION_TIMED_OUT", "ACTION_CANCELLED", "ON_FIRE");

	public enum Weapon { AUTO, BOW, SWORD }

	/** The body's own construction for roof:true, with the build_shelter placement and clearing gates. */
	public interface Roofing {
		/** The carried full solid block (not falling, no block entity, not obsidian) held the most of, or null. */
		String blockItem(ServerPlayer body);
		/** build_shelter's roofed cell without the sill: the opening is a two-high doorway. */
		ServerController shelter(BlockPos center, Direction opening, String itemId, boolean sneak, long timeoutMs, long now);
		default ServerController shelterTurn(BlockPos doorway, Direction opening, Direction mouth, String itemId, long timeoutMs, long now) { return null; }
		/** build_shelter's roofed cell with the sill and the window closed too: the body walled in where it stands. */
		ServerController seal(BlockPos center, Direction opening, String itemId, long timeoutMs, long now);
		Vec3 aim(ServerPlayer body, BlockPos at, Direction face, String itemId);
		/** Null when placed, else why not. */
		String place(ServerPlayer body, BlockPos at, Direction face, String itemId);
		/** Breaks the block at {@code at} with the best carried tool (build_shelter's clearing), or null when this body has no such hands. */
		default ServerController clear(ServerPlayer body, BlockPos at, long timeoutMs) {
			return null;
		}
	}

	/** A calm enderman not provoked by a stare within this time is passed over. */
	static final long PROVOKE_MS = 6_000L;
	/** After a roofed kill, the drops have this long to fall and be picked up from inside. */
	static final long SETTLE_MS = 1_500L;
	/**
	 * An angry enderman farther than this is awaited where the body stands rather than chased: it walks or teleports to
	 * its target itself (vanilla), and a chase across a warped forest runs past lava lips.
	 */
	static final double ENDER_HOLD_RANGE = 5.0D;
	/** The perch: blocks up (feet above a 2.9-block enderman's reach), and how long the climb may take (ticks). */
	static final int PERCH_HEIGHT = 3;
	static final int PERCH_TICKS = 140;
	/** How long the body waits for an angry enderman that does not come before walking in to it. */
	static final long ENDER_HOLD_MS = 8_000L;
	/** An attacker that hit the body this recently is turned to even when out of view (the hurt tilt and its scream). */
	static final int HURT_TURN_TICKS = 60;
	/**
	 * Hunt (endermen, open ground, no spot): with none sensed in the area, the body walks to where it last saw one. A
	 * sighting counts out to this range (the body's own view: cone and a clear line), lasts this long, and is reached
	 * within HUNT_ARRIVE blocks; one reached with no enderman seen there is forgotten.
	 */
	static final double SIGHT_RANGE = 96.0D;
	static final long SIGHTING_MS = 120_000L;
	static final double HUNT_ARRIVE = 3.0D;
	/**
	 * Calm endermen this far off are stared at from where the body stands when none is in the area (vanilla's enderman
	 * looks for staring players out to its 64-block follow range): a player provokes the one on a shelf or across lava
	 * and lets it come. Real games ended such hunts NO_TARGET_SEEN with the enderman in view outside the area.
	 */
	static final double STARE_RANGE = 64.0D;
	/** Below this health the body provokes no enderman from afar. */
	static final float STARE_MIN_HEALTH = 14.0F;
	/** An angry enderman teleports toward its target only from farther than this (vanilla: 16 blocks). */
	static final double TELEPORT_RANGE = 16.0D;
	/** How far from an angry enderman the sword cannot reach the body backs off, so it teleports across to the body. */
	static final double DRAW_DISTANCE = 19.0D;
	static final int MAX_DRAW_OVERS = 4;
	/** After backing off, the body holds this long for the angry one to teleport across (vanilla tries every 1.5 s). */
	static final long DRAW_HOLD_MS = 10_000L;

	/** Test seam: the back-off walk for an angry enderman out of reach (navigation to the goal by default). */
	interface DrawWalks { ServerController walk(Vec3 goal, long now); }

	static DrawWalks drawWalks = (goal, now) -> new ServerNavigationController(goal, HUNT_ARRIVE, false, now, ServerFightUntilController.HUNT_WALK_MS, true);
	static final long HUNT_WALK_MS = 25_000L;

	private final ServerProtectionPolicy protection;
	private final EntityType<?> mob;
	private final String mobId;
	private final Item untilItem;
	private final String untilItemId;

	/** A remembered drop of the item this call counts: the ledge fetch, the collect-when-clear list and the lying count. */
	boolean wantsDrop(String dropItem) {
		return untilItemId.equals(dropItem);
	}

	/** The fight.fullIds switch, read per call (on unless -Dmineagen.fight.fullIds=false). */
	static boolean fullIds() {
		return dev.agaminggod.mineagen.server.Switches.get("fight.fullIds");
	}
	private final int untilCount;
	private final Weapon weapon;
	private final boolean collect;
	/**
	 * collect:false (ExamplePlayer, Oct 29): drops wait while a hostile is within {@link KillDropCollector#CLEAR_RANGE} blocks; once
	 * none is, the body walks out to the seen counted drops (ledges too) and back to where it stood.
	 */
	/** Not final: a roof that falls back to the open-ground fight (K11) collects when clear as that fight does. */
	private boolean collectWhenClear;
	private KillDropCollector clearCollector;
	private ServerNavigationController clearWalk;
	private Vec3 clearReturn;
	/** Walks back that a hostile or a shot interrupted the trip before; the last walk-back failure, if any. */
	private int clearBackUnderFire;
	private String clearBackFailed;
	private final java.util.Set<UUID> clearTried = new java.util.HashSet<>();
	private int clearTrips;
	private int clearPicked;
	private int heldBeforeClear;
	private long clearWaitTicks;
	private String clearBlocker;
	private long clearCheckedTick = -1L;
	private String clearBlockerNow;
	private final float fleeAtHealth;
	/** The model's spot; cleared when a roof falls back (K11), since with roof:true it was the shelter site. */
	private Vec3 spot;
	/** In forest mode with roof:true, the model's spot: the area's centre while the shelter waits for contact. */
	private Vec3 forestCenter;
	private final double radius;
	private final long timeoutMs;
	/** Count mode: the model's own fight_target / use_ranged options, kept for every engagement. */
	private final CountFightChoices choices;
	private final ElapsedTimeAccumulator elapsedTime;
	private final HazardEntry hazard = new HazardEntry();
	private final Map<UUID, Long> excluded = new HashMap<>();
	/** Mobs a sword approach found out of reach, passed over until they or the body move (on by default; {@link UnreachableTargets}). */
	private final UnreachableTargets unreachable = UnreachableTargets.fromProperty();
	private final Map<String, Integer> endings = new LinkedHashMap<>();
	/** Hurts the body took, by damage kind and what the body was doing (shield, sword, bow, move, idle). */
	private final Map<String, Integer> hurts = new LinkedHashMap<>();
	private int lastHurtTime;
	private final List<String> log = new ArrayList<>();
	private Vec3 center;
	private Vec3 fightApproach;
	private boolean spawnerHandlesRecovery;
	private int startCount = -1;
	private int startArrows;
	private int kills;
	private int bowEngagements;
	private int meleeEngagements;
	/** Bow shots passed over because the kill's drop would fall where the body cannot walk; kills whose drop did. */
	private int bowSkipsOverDrop;
	private int killsOverDrop;
	/** Bow engagements put down for a mob hitting from sword reach. */
	private int reachTurns;
	/** Sword engagements on a blaze out of reach turned to an attacker inside it (the engine's own switch). */
	private int swordTurns;
	/** The engagement is a short melee hold chosen because the bow's kill would drop out of reach. */
	private boolean heldForFloor;
	private boolean bowSpent;
	private long lastTargetMs;
	/** The cleared-area look after a kill: how long the body has looked around without a target. */
	private final AreaCleared areaCleared = new AreaCleared();
	/** collect:false drops seen in the area that wait for a hostile to leave; the area is not cleared while they do. */
	private boolean clearDropsWaiting;
	/** The shield arm and fire footwork share one combat input lease, held only while they act. */
	private final CombatInputLease guardInput = new CombatInputLease();
	/**
	 * The crouch the model's sneak:true holds for the whole call (holdCrouch). It sits under navigation (100) and combat
	 * (200), so a sword engagement, walk, guard or ledge step that drives the keys wins (each crouches itself), and the
	 * stance fills every tick nobody drives: a bow draw (the volley has no key lease), waits, looks, a pickup at the drop.
	 */
	static final int STANCE_PRIORITY = 50;
	private final CombatInputLease stanceInput = new CombatInputLease(STANCE_PRIORITY);
	private boolean guardHeld;
	private Vec3 shotFrom;
	private long shotTick = Long.MIN_VALUE;
	private int guards;
	private int shieldBlocks;
	private int shieldWear = -1;
	private int burnTicks;
	private int fireSteps;
	/** Ticks spent clicking on a fire block the body stood in with no way off it. */
	private int firePunches;
	private int fireContactTicks;
	/** Seen blazes glowing charged, since which game tick; shield raises at a charged blaze's due volley. */
	private final Map<UUID, Long> chargedSince = new HashMap<>();
	private int chargeGuards;
	static final boolean CHARGE_GUARD = dev.agaminggod.mineagen.server.Switches.get("fight.chargeGuard");
	static final double CHARGE_RANGE = 16.0D;
	/** A blaze charges 60 ticks before its first fireball; the shield goes up 10 ticks before (turn and 5-tick raise). */
	static final long CHARGE_DUE_TICKS = 50L;
	/** Three fireballs over about 12 ticks after the charge. */
	static final long CHARGE_HOLD_TICKS = 25L;
	/** Backing off to heal: since when (elapsed ms, -1 when not), where to, and totals for the result. */
	private long recoverSinceMs = -1L;
	private long recoverEndedMs = Long.MIN_VALUE / 2;
	private Vec3 recoverGoal;
	private int recovers;
	private int recoverMoves;
	private int recoverNotes;
	private int recoverLooks;
	private long recoverLookUntilMs = -1L;
	private float recoverLookYaw;
	private long recoverMs;
	/** Fixture A/B switch (-Dmineagen.fight.recover=false); on by default. */
	static final boolean RECOVER = dev.agaminggod.mineagen.server.Switches.get("fight.recover");
	static final boolean BLAZE_SURVIVAL = dev.agaminggod.mineagen.server.Switches.get("fight.blazeSurvival");
	/**
	 * fight.shelterStare (default off): a roofed enderman hunt with no enderman in its area provokes a calm one the body
	 * sees up to STARE_RANGE off, one at a time, from the open cell outside the doorway, then waits in the cell for it to
	 * come to the doorway, where a 2.9-tall enderman can neither see nor reach the body. With none in view it looks
	 * around from that open cell. Main waited in the cell for one to wander within the area and handed back
	 * NO_TARGET_SEEN after 30 s: 0 kills on all five warped-forest save points (9 Dec smoke), with endermen seen 51 blocks off.
	 */
	static boolean SHELTER_STARE = dev.agaminggod.mineagen.server.Switches.get("fight.shelterStare");
	/** Calm endermen stared at from the shelter, and the times the body stepped out to look for one. */
	private int shelterStares;
	private int shelterLooks;
	private UUID shelterStared;
	private boolean shelterLooking;
	/**
	 * fight.huntHop (default off): a roof-asked enderman hunt outside forest mode that would hand back NO_TARGET_SEEN
	 * hops instead, up to HuntHop.MAX_HOPS times, to known ground toward the last enderman seen, the last one heard, or
	 * walked ground not hunted from yet, and hunts from there (a new shelter when blocks allow). On the warped save points
	 * 55% of hunting time was standing with no enderman seen or heard (10 Dec cause look).
	 */
	static boolean HUNT_HOP = dev.agaminggod.mineagen.server.Switches.get("fight.huntHop");
	/**
	 * fight.huntHopWide (default off, with fight.huntHop): a hop that moved under 2 blocks does not count against the 6-hop
	 * cap (12 tries in all), and with no new ground left the spots already hunted from are fair again (endermen wander
	 * back). Round 1 (10 Dec): 91 of 157 hop calls ended "no known ground to hop to", 41 at the cap.
	 */
	static boolean HUNT_HOP_WIDE = dev.agaminggod.mineagen.server.Switches.get("fight.huntHopWide");
	/**
	 * fight.huntHopSound (default off, with fight.huntHop): sound hops read enderman sounds by their sound id; mob sounds
	 * mostly come with no entity attached, so round 1 made 0 sound hops of 405.
	 */
	static boolean HUNT_HOP_SOUND = dev.agaminggod.mineagen.server.Switches.get("fight.huntHopSound");
	/**
	 * fight.hopShelterReturn (default off, with fight.huntHop): a hop-hunt never fights on open ground with a standing
	 * shelter near. A hop cut short by an enderman goes back into the shelter it left (within 16 blocks), else builds one
	 * where it stands; a shelter that fails to build hops on instead of the open-ground fight while hops are left. Round 1:
	 * 3 of 5 enderman deaths on the hop arm fought on open ground after a roof failed or a hop was cut short.
	 */
	static boolean HOP_SHELTER_RETURN = dev.agaminggod.mineagen.server.Switches.get("fight.hopShelterReturn");
	/**
	 * fight.hopFirmSite (default off, with fight.huntHop): a hop-hunt builds its shelter only where the whole of it fits on
	 * firm, seen ground (chooseSite); with no such site within 2 blocks it hops to new ground first. Building at the start
	 * cell anyway walled the way in: in the fifth hop rooms (11 Dec) 85 of 92 hops that never left their cell started
	 * inside a half-built shelter at a bridge or tunnel end whose only opening faced a drop.
	 */
	static boolean HOP_FIRM_SITE = dev.agaminggod.mineagen.server.Switches.get("fight.hopFirmSite");
	private int hopNoSite;
	private final java.util.Map<String, Integer> hopFailReasons = new java.util.TreeMap<>();
	private int hopsStill;
	private int hopReturns;
	private int hopShelterHere;
	private int hopOnRoofFail;
	private boolean hopRetriedOld;
	/** roof:true as the model asked it (the roof fields change as shelters fall back or move). */
	private boolean roofAsked;
	private ServerNavigationController hopWalk;
	private HuntHop.Goal hopGoal;
	private Vec3 hopFrom;
	private long lastHopTick;
	private int hopsTried;
	private int hopsArrived;
	private int hopsCut;
	private final int[] hopKinds = new int[HuntHop.Kind.values().length];
	private final List<Vec3> huntedFrom = new ArrayList<>();
	private final List<Vec3> hopFailed = new ArrayList<>();
	private Vec3 heardAt;
	private long heardMs;
	/** A shelter after a hop found too few blocks: later hops hunt on open ground. */
	private boolean hopNoBlocks;
	private BlazeWithdrawal withdrawal;
	static final float RECOVER_MARGIN = 8.0F;
	static final float RECOVER_DONE = 18.0F;
	static final long RECOVER_MS = 30_000L;
	static final long RECOVER_GAP_MS = 5_000L;
	static final int RECOVER_RADIUS = 8;
	/** Ticks of stepping toward a way off fire before the body punches the flame out instead. */
	static final int FIRE_STEP_TICKS = 15;
	private boolean inFire;
	private Vec3 fireExit;
	/** After a kill that gained nothing, the body looks where the target died (until this elapsed ms) for its drop. */
	private long dropLookUntilMs = -1L;
	private int heldAtEngage;
	private int dropLooks;
	private int dropsFound;
	private String lastFailure;
	private int failuresInRow;
	private CombatBailout bailout;
	private LivingEntity current;
	/** A sword engagement: a {@link ServerFightController}, or a fixture's scripted one ({@link #scriptedMelee}). */
	private ServerController melee;
	private ServerTransactionAdapter.ActiveTransaction volley;
	private ServerNavigationController walk;
	/** The look-around turn while no target is seen: a player turns to find the next mob, it is never seen through the back of the head. */
	private ServerLookController look;
	private int lookStep;
	private int walkFailures;
	private TickResult finished;
	/** Which call runs the engine: fight_until, or fight_target / use_ranged in count mode. */
	private final String via;
	private LivingEntity firstTarget;
	/** roof:true until the shelter fails with ROOF_NOT_BUILT or its site walks fail (K11); then the open-ground fight, for good. */
	private boolean roof;
	/** Why the roof fell back to the open-ground fight, or null. */
	private String roofFellBack;
	private final Roofing roofing;
	private boolean roofed;
	private int roofBuilds;
	private BlockPos roofCenter;
	private Direction roofOpening;
	private String roofItem;
	private ServerController building;
	private LivingEntity provoking;
	private long provokeSinceMs;
	/** Calm endermen a stare from the open did not provoke; they are walked in to and hit instead. */
	private final Set<UUID> staredOut = new java.util.HashSet<>();
	private LivingEntity holding;
	private long holdSinceMs;
	private int stares;
	private int staresProvoked;
	/** Stares at calm endermen beyond the area or out of the sword's reach, and back-offs that drew an angry one across. */
	private int farStares;
	private int drawOvers;
	private ServerController drawWalk;
	private Vec3 drawGoal;
	private long lastDrawTick = Long.MIN_VALUE;
	private LivingEntity drawn;
	private Vec3 drawnAt;
	private Vec3 holdAt;
	private long drawHoldUntilMs = -1L;
	private int holds;
	private int attackerSoftEnds;
	/** The low-health perch (endermen): the column's base cell, blocks placed, ticks spent; done once per call. */
	private BlockPos perchBase;
	private int perchPlaced;
	private int perchTicks;
	private int perchSlot = -1;
	private boolean perchTried;
	private AgentInputStates.MotorState perchMotor;
	private Vec3 lastKillAt;
	private long settleUntilMs = -1L;
	private int heldBeforeSettle;
	private boolean lintelPlaced;
	private int lintelTicks;
	private ServerNavigationController step;
	/** The game tick the short walk (recover, roof) was last ticked on. */
	private long stepTick;
	private Vec3 stepGoal;
	/** Hunt: endermen seen (by id) where and when the body last saw them, the walk to one, and its counts. */
	private EndermanHuntLeads leads;
	private ServerNavigationController hunt;
	private UUID huntId;
	private Vec3 huntAt;
	private long lastHuntTick;
	private int huntFinds;
	private KillDropCollector collector;
	/** pursue:false: since when (elapsed ms, -1 none) the sword engagement's target has stayed out of sword reach. */
	private long outOfReachSinceMs = -1L;
	private UUID outOfReachTarget;
	static final long STILL_REACH_MS = 20_000L;
	/** Count mode: the trip up to a drop seen landing on a ledge above the feet, and the drops already tried. */
	private LedgeFetch ledge;
	private final java.util.Set<UUID> ledgeTried = new java.util.HashSet<>();
	private final java.util.Set<UUID> ledgeRefused = new java.util.HashSet<>();
	private final Map<String, Integer> ledgeRefusals = new LinkedHashMap<>();
	private final Map<String, Integer> ledgeOutcomes = new LinkedHashMap<>();
	private int ledgeLowHealth;
	private int heldBeforeLedge;
	/** Where kills died whose drop the body has not seen (no rod seen falling, none found by the look). */
	private final List<Vec3> unseenKills = new ArrayList<>();
	/** Kills over a ledge whose drop was not seen before the body goes up to look for them. */
	static final int LEDGE_UNSEEN_KILLS = 2;
	private int ledgeTrips;
	private int ledgeRods;
	/** Game tick of the ledge trip's last tick: a trip nobody ticks puts its walk down before the walk's lease expires. */
	private long ledgeTick;
	/** The model's targetPolicy, applied by the engine (each engagement stays on the one target the engine named). */
	private int policySwitches;
	private int policyCountdown;
	private UUID dwellTarget;
	private long dwellSinceTick;
	private int breakOuts;
	/** Forest mode (WarpedForestHunt): an enderman count fight started in a warped forest; null otherwise. */
	private WarpedForestHunt forest;
	/** Forest mode with roof:true: a shelter is built at the next contact with a calm enderman, while blocks last. */
	private boolean roofWanted;
	/** Forest mode: the calm enderman in range the body has kept in view (ForestRoof), and the last shelter it left. */
	private final ForestRoof contact = new ForestRoof();
	private BlockPos shelterCenter;
	private Direction shelterOpening;
	private String shelterItem;
	/** The perch: whether the body has stood centred on its column yet (only then can it be knocked off it). */
	private boolean perchCentred;
	private long perchNow;

	public ServerFightUntilController(ServerPlayer player, JsonObject arguments, ServerProtectionPolicy protection, long now) {
		this(player, arguments, protection, now, "fight_until", null, null);
	}

	public ServerFightUntilController(ServerPlayer player, JsonObject arguments, ServerProtectionPolicy protection, long now,
			String via, LivingEntity firstTarget, Roofing roofing) {
		this.via = via;
		this.firstTarget = firstTarget;
		this.roofing = roofing;
		this.protection = Objects.requireNonNull(protection, "protection must not be null");
		String mobArg = arguments.get("mob").getAsString();
		this.mob = BuiltInRegistries.ENTITY_TYPE.getOptional(Identifier.parse(mobArg))
				.orElseThrow(() -> new AgentDomainException("INVALID_FIELD", "mob: no entity type " + mobArg));
		// Ids are kept in their full namespaced form: the model often writes "ender_pearl", and forest mode, drop
		// matching and the receipts compare against "minecraft:ender_pearl". -Dmineagen.fight.fullIds=false keeps them as written.
		boolean fullIds = fullIds();
		this.mobId = fullIds ? BuiltInRegistries.ENTITY_TYPE.getKey(mob).toString() : mobArg;
		String itemArg = arguments.get("untilItem").getAsString();
		this.untilItem = BuiltInRegistries.ITEM.getOptional(Identifier.parse(itemArg))
				.orElseThrow(() -> new AgentDomainException("INVALID_FIELD", "untilItem: no item " + itemArg));
		this.untilItemId = fullIds ? BuiltInRegistries.ITEM.getKey(untilItem).toString() : itemArg;
		this.untilCount = arguments.get("untilCount").getAsInt();
		this.weapon = arguments.has("weapon") ? Weapon.valueOf(dev.agaminggod.mineagen.protocol.ProtocolCodec.fightUntilWeapon(
				arguments.get("weapon").getAsString()).toUpperCase(Locale.ROOT)) : Weapon.AUTO;
		this.fleeAtHealth = arguments.has("fleeAtHealth") ? arguments.get("fleeAtHealth").getAsFloat() : DEFAULT_FLEE_AT_HEALTH;
		this.spot = arguments.has("x") ? new Vec3(arguments.get("x").getAsDouble(), arguments.get("y").getAsDouble(), arguments.get("z").getAsDouble()) : null;
		this.radius = arguments.has("radius") ? arguments.get("radius").getAsDouble() : DEFAULT_RADIUS;
		this.timeoutMs = Math.min(MAX_TIMEOUT_MS, arguments.has("timeoutMs") ? arguments.get("timeoutMs").getAsLong() : DEFAULT_TIMEOUT_MS);
		this.choices = CountFightChoices.from(arguments);
		// Count mode collects by default; the model's pursue:false (fight in place) keeps the body off drop walks unless it said collect:true.
		this.collect = arguments.has("collect") ? arguments.get("collect").getAsBoolean() : choices.collectByDefault();
		this.collectWhenClear = !collect && choices.mayMove() && !(arguments.has("roof") && arguments.get("roof").getAsBoolean());
		if (weapon == Weapon.BOW && mob == McEntityTypes.ENDERMAN)
			throw new AgentDomainException("INVALID_FIELD", "weapon bow: an enderman teleports away from arrows (vanilla)");
		boolean anyBow = player.getOffhandItem().getItem() instanceof BowItem || hasBow(player);
		if (weapon == Weapon.BOW && !anyBow) throw new AgentDomainException("BOW_NOT_EQUIPPED", "No bow in either hand or the hotbar");
		if (weapon == Weapon.BOW && !bowReady(player)) throw new AgentDomainException("OUT_OF_ARROWS", "No arrow to loose");
		this.roof = arguments.has("roof") && arguments.get("roof").getAsBoolean();
		if (roof && mob != McEntityTypes.ENDERMAN)
			throw new AgentDomainException("INVALID_FIELD", "roof: only against endermen (a 2-high space keeps out a 3-tall enderman; " + mobId + " fits)");
		if (roof && roofing == null) throw new AgentDomainException("INVALID_FIELD", "roof: no construction available here");
		roofAsked = roof;
		if (WarpedForestHunt.applies(mob == McEntityTypes.ENDERMAN, "minecraft:ender_pearl".equals(untilItemId), choices.mayMove(), choices.sneak(),
				WarpedForestHunt.biomeAt(player))) {
			// Open ground first; a requested roof waits for the first calm enderman (its spot named the shelter site, as in K11).
			forest = new WarpedForestHunt(player.position());
			forest.mayModify(this::mayModify);
			roofWanted = roof;
			// The model's spot still centres the hunt area; only the shelter waits for contact.
			if (roof) { forestCenter = spot; spot = null; }
			roof = false;
			collectWhenClear = !collect && choices.mayMove();
		}
		this.elapsedTime = new ElapsedTimeAccumulator(now);
	}

	@Override
	public TickResult tick(ServerPlayer player, long nowEpochMs) {
		TickResult result = tickBody(player, nowEpochMs);
		holdCrouch(player, result);
		return result;
	}

	/**
	 * sneak:true holds the crouch for the whole call: every part that drives the keys crouches itself (sword, guard,
	 * navigation walks, drop pickups), and this low-priority lease keeps the crouch on every other tick (a bow draw,
	 * between engagements, looking around, waiting on a target). Its view and slot are refreshed each tick so it never
	 * turns the body back when it becomes the winning lease.
	 */
	private void holdCrouch(ServerPlayer player, TickResult result) {
		if (finished != null || result.state() != State.RUNNING || !choices.sneak()) { stanceInput.release(); return; }
		stanceInput.apply(player, new AgentInputState(0.0F, 0.0F, false, true, false, false, false, player.getYRot(), player.getXRot(),
				player.getInventory().getSelectedSlot(), InteractionHand.MAIN_HAND));
	}

	private void applyGuard(ServerPlayer player, AgentInputState state) {
		guardInput.apply(player, state);
	}

	private TickResult tickBody(ServerPlayer player, long nowEpochMs) {
		if (finished != null) return finished;
		long elapsed = elapsedTime.advance(nowEpochMs);
		if (startCount < 0) {
			startCount = count(player, untilItem);
			startArrows = arrows(player);
			center = spot != null ? spot : forestCenter != null ? forestCenter : player.position();
			fightApproach = player.position();
			hazard.observe(player);
		}
		if (!player.isAlive()) return stop(player, TickResult.failed("AGENT_DEAD", "Agent player died during fight_until", progress(player)));
		if (withdrawal != null) {
			TickResult walked = withdrawal.tick(player, nowEpochMs);
			if (walked.state() == State.RUNNING) return walked;
			return stop(player, rodsHeld(player, lastKillAt, count(player, untilItem), untilItemId, untilCount, walked.message()));
		}
		if (bailout != null) {
			TickResult result = bailout.tick(player, nowEpochMs);
			return result.state() == State.RUNNING ? result : stop(player, result);
		}
		int held = count(player, untilItem);
		if (held >= untilCount && melee == null && volley == null) {
			if (blazeSurvival() && choices.mayReposition() && lastKillAt != null) {
				cancelParts(player);
				withdrawal = new BlazeWithdrawal(lastKillAt, fightApproach, null);
				return TickResult.running(1.0D);
			}
			return stop(player, rodCountReached(held, ""));
		}
		if (elapsed >= timeoutMs)
			return stop(player, TickResult.timedOut("FIGHT_UNTIL_TIMED_OUT", String.format(Locale.ROOT, "%.0f s timeout reached", timeoutMs / 1000.0D), progress(player)));
		if (step != null && stepIdle(player.level().getGameTime(), stepTick)) {
			step.cancel(player);
			step = null;
		}
		if (ledge != null && stepIdle(player.level().getGameTime(), ledgeTick)) ledge.suspend(player);
		// New lava contact hands back before anything else this tick (low health, the perch, a roof or a forest walk).
		String entered = hazard.observe(player);
		if (HazardEntry.IN_LAVA.equals(entered))
			return stop(player, TickResult.failed(entered, CombatMoveText.hazardStop(entered, player, "fight_until"), progress(player)));
		if (perchBase != null) return perchTick(player, elapsed, nowEpochMs);
		if (!blazeSurvival() && CombatPlanning.shouldBailOut(player.getHealth(), fleeAtHealth)) {
			if (startPerch(player)) return perchTick(player, elapsed, nowEpochMs);
			return startBailout(player, elapsed, nowEpochMs);
		}
		boolean immune = HazardExits.fireResistant(player);
		if (player.isOnFire() && !immune) burnTicks++;
		if (player.hurtTime > lastHurtTime) {
			var source = player.getLastDamageSource();
			String phase = guardHeld ? "shield" : melee != null ? "sword" : volley != null ? "bow" : ledge != null ? "ledge" : step != null || walk != null || collector != null ? "move" : "idle";
			hurts.merge((source == null ? "unknown" : source.getMsgId()) + " " + phase, 1, Integer::sum);
		}
		lastHurtTime = player.hurtTime;
		long gameTick = player.level().getGameTime();
		if (gameTick % 5L == 0L) {
			rememberSeenDrops(player);
			if (roams() || forest != null || hopApplies()) rememberSightings(player, elapsed);
			if (hopApplies()) rememberHeard(player, elapsed);
		}
		boolean fireContact = !immune && HazardExits.contact(player) == HazardExits.Contact.FIRE;
		InteractionHand shieldHand = !immune && !roofed && choices.guardShield(player.getOffhandItem().getItem() instanceof ShieldItem) ? InteractionHand.OFF_HAND : null;
		if (shieldHand != null) {
			Projectile shot = ReflexSensors.blockableShot(player, GUARD_SHOT_S);
			if (shot != null) { shotFrom = ReflexSensors.shieldFacing(shot); shotTick = gameTick; }
			else if (mob == McEntityTypes.BLAZE && CHARGE_GUARD) {
				LivingEntity due = chargedBlazeDue(player, gameTick);
				if (due != null) { shotFrom = due.getEyePosition(); shotTick = gameTick; chargeGuards++; }
			}
		}
		boolean shielding = shieldHand != null && shotFrom != null && gameTick - shotTick <= GUARD_HOLD_TICKS;
		// A kill's drop pickup runs inside the engagement; the shield waits for it.
		boolean collecting = (melee != null || volley != null) && current != null && current.isDeadOrDying();
		// Guard the incoming shot before resuming the recovery walk. A ledge trip in mid-pillar finishes its climb unless on fire.
		if ((shielding && (ledge == null || !ledge.climbing()) || fireContact) && (!collecting || blazeSurvival() && fireContact))
			return guard(player, shieldHand, shielding, fireContact, elapsed);
		if (blazeSurvival() && !spawnerHandlesRecovery && RECOVER && choices.guardShield(true)) {
			TickResult recovering = tickRecover(player, nowEpochMs, elapsed);
			if (recovering != null) return recovering;
		}
		if (blazeSurvival() && CombatPlanning.shouldBailOut(player.getHealth(), fleeAtHealth))
			return startBailout(player, elapsed, nowEpochMs);
		releaseGuard();

		if (!blazeSurvival() && !spawnerHandlesRecovery && !roof && mob == McEntityTypes.BLAZE && RECOVER && choices.guardShield(true)) {
			TickResult recovering = tickRecover(player, nowEpochMs, elapsed);
			if (recovering != null) return recovering;
		}

		if (roof) {
			TickResult roofStep = tickRoof(player, nowEpochMs, elapsed);
			if (roofStep != null) return roofStep;
		}

		if (volley != null && current != null && !current.isDeadOrDying()) {
			// A bow drawn at a hovering blaze while another hits from sword reach (live d41 platform: four punches at 3.1
			// a hit while the body aimed past them): as a player, put the bow down and swing at the one in reach.
			LivingEntity close = attackerInReach(player);
			if (close != null && close != current && mayEngage(player, close)) {
				volley.cancel("attacker in sword reach");
				volley.cleanup();
				volley = null;
				firstTarget = current;
				reachTurns++;
				note("bow put down for " + BuiltInRegistries.ENTITY_TYPE.getKey(close.getType()) + " in sword reach");
				current = null;
				engageMelee(player, close, elapsed, nowEpochMs);
				return TickResult.running(progress(player));
			}
		}
		if (melee != null && current != null && !current.isDeadOrDying()) {
			LivingEntity close = swordTurn(player);
			if (close != null) {
				// The engine's own in-reach switch (the sword engagement never switches by itself): the same gates as the bow's.
				melee.cancel(player);
				melee = null;
				firstTarget = current;
				swordTurns++;
				note("sword turned from " + BuiltInRegistries.ENTITY_TYPE.getKey(current.getType()) + " to "
						+ BuiltInRegistries.ENTITY_TYPE.getKey(close.getType()) + " hitting from sword reach");
				current = null;
				engageMelee(player, close, elapsed, nowEpochMs);
				return TickResult.running(progress(player));
			}
		}
		if (volley != null) { outOfReachSinceMs = -1L; outOfReachTarget = null; }
		else if (melee != null && current != null && !current.isDeadOrDying() && !roof && !choices.mayMove()) {
			// pursue:false swings only at what comes into reach: a target that stays out of it hands back early, not at the timeout.
			if (!current.getUUID().equals(outOfReachTarget)) {
				outOfReachTarget = current.getUUID();
				outOfReachSinceMs = -1L;
			}
			if (player.getAttackRangeWith(player.getMainHandItem()).isInRange(player, current.getBoundingBox(), 0.0D)) outOfReachSinceMs = -1L;
			else if (outOfReachSinceMs < 0L) outOfReachSinceMs = elapsed;
			else if (elapsed - outOfReachSinceMs >= STILL_REACH_MS)
				return stop(player, TickResult.failed("TARGET_OUT_OF_REACH", String.format(Locale.ROOT,
						"pursue:false: %s %s stayed out of sword reach for %.0f s (%.1f blocks away) and no bow shot was taken; the body stays in place, so the fight handed back",
						BuiltInRegistries.ENTITY_TYPE.getKey(current.getType()), current.getUUID(), STILL_REACH_MS / 1000.0D, player.distanceTo(current)), progress(player)));
		}
		if (melee != null || volley != null) {
			LivingEntity better = current != null && !current.isDeadOrDying() ? policySwitch(player, gameTick) : null;
			if (better != null) {
				// The model's targetPolicy: a clearly better attacker (CombatPlanning.policyRetarget's dwell and margins) replaces the target.
				if (melee != null) melee.cancel(player);
				if (volley != null) { volley.cancel(choices.targetPolicy().wireName() + " switched target"); volley.cleanup(); }
				melee = null;
				volley = null;
				if (firstTarget == current) firstTarget = null;
				policySwitches++;
				note(choices.targetPolicy().wireName() + ": switched to " + BuiltInRegistries.ENTITY_TYPE.getKey(better.getType()) + " " + better.getUUID());
				current = null;
				lastTargetMs = elapsed;
				engage(player, better, elapsed, nowEpochMs);
				return finished != null ? finished : TickResult.running(progress(player));
			}
			String end = tickEngagement(player, nowEpochMs);
			if (end == null) {
				lastTargetMs = elapsed;
				return TickResult.running(progress(player));
			}
			if (finished != null) return finished;
			hazard.observe(player);
			if (count(player, untilItem) >= untilCount)
				return stop(player, TickResult.succeeded("UNTIL_COUNT_REACHED", "Holds " + count(player, untilItem) + " " + untilItemId + " (asked " + untilCount + ")"));
			return TickResult.running(progress(player));
		}

		String hazardCode = hazard.observe(player);
		// New fire contact is handled above (step off, fight on); new lava hands back.
		if (HazardEntry.IN_LAVA.equals(hazardCode))
			return stop(player, TickResult.failed(hazardCode, CombatMoveText.hazardStop(hazardCode, player, "fight_until"), progress(player)));

		if (!roof) {
			TickResult looking = tickDropLook(player, nowEpochMs, elapsed);
			if (looking != null) return looking;
			if (choices.mayMove() && collectWhenClear) {
				TickResult clearing = tickClear(player, nowEpochMs, elapsed);
				if (clearing != null) return clearing;
			}
			// A trip already under way finishes (a player does not stop mid-climb); collect:false only holds back new ones.
			if (choices.mayMove() && (ledge != null || collectingNow(player))) {
				TickResult fetching = tickLedge(player, nowEpochMs, elapsed);
				if (fetching != null) return fetching;
			}
		}
		LivingEntity target = nextTarget(player, elapsed);
		if (mob == McEntityTypes.ENDERMAN && forest == null) {
			// Started only outside a warped forest: there, staring from afar provoked several at once (deaths 9 to 24 of 40
			// runs). A back-off already under way, and the hold after it, run to their end even if they cross into one, and
			// are not cut short by re-engaging the enderman.
			boolean outside = !WarpedForestHunt.inForest(player);
			if (outside || drawWalk != null || drawn != null) {
				TickResult drawing = tickDrawOver(player, elapsed, nowEpochMs, target == null && outside);
				if (drawing != null) return drawing;
			}
			if (target == null && outside) target = stareTarget(player);
		}
		if (SHELTER_STARE && target == null && roofed && forest == null && mob == McEntityTypes.ENDERMAN) {
			TickResult sheltered = tickShelterStare(player, elapsed, nowEpochMs);
			if (sheltered != null) return sheltered;
			target = shelterStareTarget(player);
			if (target != null) shelterLooking = false;
			if (target != null && !target.getUUID().equals(shelterStared)) { shelterStared = target.getUUID(); shelterStares++; }
		}
		if (hopWalk != null) {
			if (target != null || endermanComing(player)) {
				hopWalk.cancel(player);
				hopWalk = null;
				hopsCut++;
				note("hop to " + cell(hopGoal.at()) + " cut short: an enderman in view");
				moveArea(player.position(), elapsed);
				huntedFrom.add(player.position());
				// A shelter to build here comes before any engagement: an engagement made now would be a pursuing one that
				// outlives the build and chases the enderman out of the cell.
				if (HOP_SHELTER_RETURN && !hopNoBlocks && shelterForFight(player, true) && !roofed) return TickResult.running(progress(player));
			} else return tickHopWalk(player, elapsed, nowEpochMs);
		}
		if (target != null && hunt != null) {
			hunt.cancel(player);
			hunt = null;
			huntFinds++;
		}
		if (target != null && forest != null && forest.walking()) {
			// An enderman met on the way: the hunt goes on from here, as on arrival (outside the forest the walk back is next).
			Vec3 here = forest.interrupted(player);
			if (here != null) moveArea(here, elapsed);
		}
		if (forest != null) {
			boolean calm = target != null && !attacking(player, target) && player.distanceTo(target) <= ForestRoof.CONTACT_RANGE;
			long inView = contact.observe(target == null ? null : target.getUUID(), calm, elapsed);
			if (target != null && ForestRoof.build(roofWanted && !roof, roofed, building != null, roofBuilds, player.distanceTo(target), inView, attacking(player, target))) {
				roof = true;
				resetRoof();
				// The contact is the fight's first target through the build.
				firstTarget = target;
				if (shelterCenter != null && ForestRoof.reuse(shelterStands(player), Math.sqrt(player.blockPosition().distSqr(shelterCenter)))) {
					roofCenter = shelterCenter;
					roofOpening = shelterOpening;
					roofItem = shelterItem;
					roofed = true;
					lintelPlaced = true;
					center = Vec3.atBottomCenterOf(roofCenter);
					note("back into the shelter at " + roofCenter.toShortString() + " on contact with " + mobId + " " + target.getUUID());
				} else note("roof on contact with " + mobId + " " + target.getUUID() + " at " + cell(target.position()));
				return TickResult.running(progress(player));
			}
		}
		if (target == null && roams() && (forest == null || !forest.walking())) {
			TickResult hunting = tickHunt(player, elapsed, nowEpochMs);
			if (hunting != null) return hunting;
		}
		if (target != null && roofed && !provoked(player, target)) {
			// A calm enderman is stared hostile from the open cell outside the doorway (a roof hides the body from it).
			if (look != null) { look.cancel(player); look = null; }
			lastTargetMs = elapsed;
			if (provoking != target) { provoking = target; provokeSinceMs = elapsed; }
			TickResult walking = walkTo(player, Vec3.atBottomCenterOf(outside()), nowEpochMs);
			if (walking != null) return walking;
			if (elapsed - provokeSinceMs >= PROVOKE_MS + 4_000L) {
				// Vanilla counts a stare only if the enderman's eyes see the body's column at their own height.
				Vec3 column = new Vec3(player.getX(), target.getEyeY(), player.getZ());
				boolean hidden = player.level().clip(new net.minecraft.world.level.ClipContext(target.getEyePosition(), column,
						net.minecraft.world.level.ClipContext.Block.VISUAL, net.minecraft.world.level.ClipContext.Fluid.NONE, target)).getType()
						!= net.minecraft.world.phys.HitResult.Type.MISS;
				note(String.format(Locale.ROOT, "stare did not provoke %s %s in %d s (%.1f blocks away, its eyes %.1f above your feet%s)", mobId,
						target.getUUID(), (PROVOKE_MS + 4_000L) / 1000, player.distanceTo(target), target.getEyeY() - player.getY(),
						hidden ? "; blocks hide your column at its eye height, so vanilla ignores the stare" : ""));
				excluded.put(target.getUUID(), elapsed + EXCLUDE_MS);
				// No longer the first target either: the quiet spell (and leaving the shelter) may start.
				if (firstTarget == target) firstTarget = null;
				provoking = null;
				return TickResult.running(progress(player));
			}
			ServerLookController.turnToward(player, target.getEyePosition());
			return TickResult.running(progress(player));
		}
		if (target != null && roofed) {
			// Fights happen from the cell's middle, out of the enderman's melee reach.
			TickResult walking = walkTo(player, Vec3.atBottomCenterOf(roofCenter), nowEpochMs);
			if (walking != null) return walking;
		}
		if (target != null && !roofed && mob == McEntityTypes.ENDERMAN) {
			TickResult open = tickOpenEnderman(player, target, elapsed);
			if (open != null) return open;
		}
		if (target != null) {
			provoking = null;
			if (walk != null) { walk.cancel(player); walk = null; }
			if (look != null) { look.cancel(player); look = null; }
			lastTargetMs = elapsed;
			String refused = engage(player, target, elapsed, nowEpochMs);
			if (refused != null) return finished != null ? finished : TickResult.running(progress(player));
			return TickResult.running(progress(player));
		}
		if (forest != null) {
			TickResult moving = tickForest(player, elapsed, nowEpochMs, false);
			if (moving != null) return moving;
		}
		if (forest == null && elapsed - lastTargetMs >= NO_TARGET_MS) {
			if (hopApplies() && startHop(player, elapsed, nowEpochMs)) return TickResult.running(progress(player));
			return noTargetSeen(player, elapsed);
		}
		if (roofed) {
			TickResult walking = walkTo(player, Vec3.atBottomCenterOf(roofCenter), nowEpochMs);
			if (walking != null) { areaCleared.busy(elapsed); return walking; }
		} else if (spot != null && (walk != null || player.position().distanceTo(spot) > SPOT_SLACK)) {
			areaCleared.busy(elapsed);
			return walkBack(player, nowEpochMs);
		}
		// Forest mode waits its quiet spell like a roaming hunt, with or without a model spot.
		boolean waitsForMore = forest != null || waitsForMore(mob, roof, spot);
		long quietMs = areaCleared.observe(kills, waitsForMore, elapsed, lastTargetMs,
				AreaCleared.applies(kills, waitsForMore) && (clearDropsWaiting || passedOverInView(player)), lookStep);
		if (quietMs >= 0L)
			return stop(player, TickResult.failed("AREA_CLEARED", String.format(Locale.ROOT,
					"No %s left in view within %.0f blocks of %s after %d kill%s (looked around %.1f s)%s", mobId, radius, cell(center),
					kills, kills == 1 ? "" : "s", quietMs / 1000.0D, seenOutside(player, elapsed)), progress(player)));
		lookAround(player, nowEpochMs);
		return TickResult.running(progress(player));
	}

	/**
	 * roof:true phases, in order: build the shelter (no sill); place the lintel from outside; after a kill, let the drop
	 * fall, then walk out to it and back. Null once the body is under its roof and free to fight.
	 */
	private TickResult tickRoof(ServerPlayer player, long now, long elapsed) {
		if (collector != null) {
			String done = collector.tick(player, now);
			if (done == null) return TickResult.running(progress(player));
			collector = null;
			note("collect: " + done);
			lastTargetMs = elapsed;
		}
		if (settleUntilMs >= 0L && melee == null && volley == null) {
			if (count(player, untilItem) > heldBeforeSettle) settleUntilMs = -1L;
			else if (elapsed < settleUntilMs) return TickResult.running(progress(player));
			else {
				settleUntilMs = -1L;
				List<UUID> drops = dropsNear(player, lastKillAt);
				if (!drops.isEmpty()) {
					breakOuts++;
					collector = countCollector(drops, now);
					return TickResult.running(progress(player));
				}
				note("no " + untilItemId + " dropped at the kill");
			}
		}
		if (roofed && lintelPlaced) return null;
		if (!roofed) {
			if (building == null) {
				if (roofCenter == null) {
					roofCenter = spot != null ? BlockPos.containing(spot) : player.blockPosition();
					roofOpening = openingToward(player);
					boolean firm = spot != null || chooseSite(player);
					if (!firm && HOP_FIRM_SITE && hopApplies() && !hopNoBlocks && !endermanComing(player)
							&& startHop(player, elapsed, now)) {
						hopNoSite++;
						note("no firm shelter site here; hopping to new ground before building");
						return TickResult.running(progress(player));
					}
					roofItem = roofing.blockItem(player);
				}
				int needed = ForestRoof.blocksNeeded(cellsToPlace(player), forest != null, PERCH_HEIGHT);
				int carried = roofItem == null ? 0 : count(player, BuiltInRegistries.ITEM.getValue(Identifier.parse(roofItem)));
				if ((roofItem == null || carried < needed) && hopsArrived > 0 && hopApplies()) {
					note(String.format(Locale.ROOT, "no shelter after the hop: %d blocks needed, carries %s; hunting on open ground", needed, roofItem == null ? "none" : carried + " " + roofItem));
					hopNoBlocks = true;
					roof = false;
					resetRoof();
					collectWhenClear = !collect && choices.mayMove();
					lastTargetMs = elapsed;
					return TickResult.running(progress(player));
				}
				if ((roofItem == null || carried < needed) && WarpedForestHunt.dropsRoof(forest != null, "ROOF_BLOCKS_MISSING")) {
					note(String.format(Locale.ROOT, "roof dropped: %d blocks needed, carries %s; hunting on open ground", needed, roofItem == null ? "none" : carried + " " + roofItem));
					roofWanted = false;
					leaveRoof(player, false);
					return TickResult.running(progress(player));
				}
				if (roofItem == null || carried < needed)
					return stop(player, TickResult.failed("ROOF_BLOCKS_MISSING", String.format(Locale.ROOT,
							"roof:true needs %d more full solid blocks of one kind for the shelter at %s (two-high walls, roof, lintel); carries %s; nothing was built",
							needed, roofCenter.toShortString(), roofItem == null ? "none" : carried + " " + roofItem), progress(player)));
				building = roofing.shelter(roofCenter, roofOpening, roofItem, choices.sneak(), Math.max(1L, Math.min(60_000L, timeoutMs - elapsed)), now);
			}
			TickResult built = building.tick(player, now);
			if (built.state() == State.RUNNING) return TickResult.running(progress(player));
			building.cancel(player);
			building = null;
			if (built.state() != State.SUCCEEDED) {
				String code = built.reasonCode().startsWith("SNEAK_") ? built.reasonCode() : "ROOF_NOT_BUILT";
				if (roofFallback(code, true)) return fallBackToOpenGround(player, code + ": " + built.reasonCode() + ": " + built.message(), now);
				return stop(player, TickResult.failed(code, "Roof not built: " + built.reasonCode() + ": " + built.message(), progress(player)));
			}
			roofed = true;
			roofBuilds++;
			center = Vec3.atBottomCenterOf(roofCenter);
			lastTargetMs = elapsed;
		}
		// The lintel: from the open cell outside the doorway the roof block's outer face is in view.
		BlockPos lintel = roofCenter.relative(roofOpening).above(2);
		var seen = dev.agaminggod.mineagen.server.perception.SeenTerrain.of(player).known(lintel.getX(), lintel.getY(), lintel.getZ());
		if (seen != null && seen.isCollisionShapeFullBlock(player.level(), lintel)) {
			lintelPlaced = true;
			lastTargetMs = elapsed;
			note("roof " + roofBuilds + " built at " + roofCenter.toShortString() + ", doorway " + roofOpening.getSerializedName());
			return TickResult.running(progress(player));
		}
		TickResult walking = walkTo(player, Vec3.atBottomCenterOf(outside()), now);
		if (walking != null) return walking;
		if (++lintelTicks > 60 && roofFallback("ROOF_NOT_BUILT", true))
			return fallBackToOpenGround(player, "ROOF_NOT_BUILT: the lintel over the doorway at " + lintel.toShortString() + " was not placed", now);
		Vec3 aim;
		try { aim = roofing.aim(player, lintel, roofOpening, roofItem); }
		catch (AgentDomainException refused) { aim = Vec3.atCenterOf(lintel); note("lintel aim " + refused.code()); }
		if (!ServerLookController.turnToward(player, aim)) return TickResult.running(progress(player));
		try {
			String why = roofing.place(player, lintel, roofOpening, roofItem);
			if (why != null) note("lintel: " + why);
		} catch (AgentDomainException refused) {
			if (lintelTicks % 20 == 0) note("lintel refused " + refused.code() + ": " + refused.getMessage());
		}
		return TickResult.running(progress(player));
	}

	/**
	 * K11: whether a roof stop falls back to the open-ground fight instead of ending the hunt. A failed build or lintel
	 * (ROOF_NOT_BUILT) and failed walks inside the roof site do; missing blocks (the model can fetch them), a sneak
	 * failure and the walk back to a model spot still stop.
	 */
	static boolean roofFallback(String code, boolean roofSite) {
		return "ROOF_NOT_BUILT".equals(code) || "SPOT_UNREACHABLE".equals(code) && roofSite;
	}

	/** Leaves the roof for the rest of the call and goes on as the hunt roof unset runs; the receipt names why. */
	private TickResult fallBackToOpenGround(ServerPlayer player, String why, long now) {
		if (HOP_SHELTER_RETURN && hopApplies() && !hopNoBlocks) {
			if (building != null) { building.cancel(player); building = null; }
			if (step != null) { step.cancel(player); step = null; }
			spot = null;
			long elapsed = elapsedTime.advance(now);
			// The shelter it went back into is the one failing (its walks): not again.
			if (roofCenter != null && roofCenter.equals(shelterCenter)) shelterCenter = null;
			// No open-ground fight in a hop-hunt: back into the standing shelter it left, else hop on while hops are left.
			if (shelterForFight(player, false)) {
				note("shelter here failed (" + why + "); back into the one left standing");
				return TickResult.running(progress(player));
			}
			if (!endermanComing(player)) {
				roof = false;
				resetRoof();
				if (startHop(player, elapsed, now)) {
					hopOnRoofFail++;
					note("shelter failed (" + why + "); hopping on instead of fighting on open ground");
					return TickResult.running(progress(player));
				}
			}
		}
		if (building != null) { building.cancel(player); building = null; }
		if (step != null) { step.cancel(player); step = null; }
		roof = false;
		roofed = false;
		roofWanted = false;
		provoking = null;
		walkFailures = 0;
		collectWhenClear = !collect && choices.mayMove();
		roofFellBack = why;
		// The build or the site walks can take most of a minute with no target looked for; the open-ground hunt gets a
		// fresh no-target wait instead of ending NO_TARGET_SEEN on its first tick.
		lastTargetMs = elapsedTime.advance(now);
		// With roof:true a spot names the shelter site, which just failed: the open-ground hunt roams instead of walking
		// back into the shelter (its roof hides the body from a stare) or to the cell it could not reach.
		spot = null;
		note("roof fell back to the open-ground fight: " + why);
		return TickResult.running(progress(player));
	}

	/** Clears every roof field so a later contact builds a new shelter from scratch (forest mode). */
	private void resetRoof() {
		roofed = false;
		roofCenter = null;
		roofOpening = null;
		roofItem = null;
		lintelPlaced = false;
		lintelTicks = 0;
		walkFailures = 0;
		provoking = null;
		settleUntilMs = -1L;
	}

	/** Forest mode: off the roof (and out of its shelter) until the next contact; open ground meanwhile. */
	private void leaveRoof(ServerPlayer player, boolean built) {
		if (building != null) { building.cancel(player); building = null; }
		if (step != null) { step.cancel(player); step = null; }
		if (built) {
			forest.leftRoof();
			shelterCenter = roofCenter;
			shelterOpening = roofOpening;
			shelterItem = roofItem;
		}
		roof = false;
		resetRoof();
	}

	/**
	 * Forest mode in place of NO_TARGET_SEEN and AREA_CLEARED: a quiet spell walks on to new ground (WarpedForestHunt);
	 * arriving moves the area there. Null while the spell is not quiet yet. Hands back FOREST_UNREACHABLE when walks keep
	 * failing or no destination is left.
	 */
	private TickResult tickForest(ServerPlayer player, long elapsed, long now, boolean areaClear) {
		if (forest.walking()) {
			WarpedForestHunt.Walk walked = forest.tick(player, now);
			switch (walked) {
				case RUNNING -> {
					lastTargetMs = elapsed;
					return TickResult.running(progress(player));
				}
				case ARRIVED -> {
					moveArea(forest.arrivedAt(), elapsed);
					note("relocated to " + cell(center));
					return TickResult.running(progress(player));
				}
				case STOPPED -> {
					// A safety stop of the walk (damage, lava, a hostile): the engine and the hazard checks answer it; a fresh spell.
					note("relocation walk to " + cell(forest.goal()) + " stopped for " + forest.lastFailure());
					lastTargetMs = elapsed;
					return TickResult.running(progress(player));
				}
				default -> {
					note("relocation walk to " + cell(forest.goal()) + " did not arrive (" + forest.lastFailure() + ")");
					if (WarpedForestHunt.unreachable(forest.headingsFailed(), forest.failedInRow()))
						return stop(player, TickResult.failed("FOREST_UNREACHABLE", "Forest hunt cannot get on: " + forest.unreachableText(), progress(player)));
					// The next destination at once for the first few; then a look around through a quiet spell first.
					lastTargetMs = WarpedForestHunt.retryNow(forest.failedInRow()) ? elapsed - WarpedForestHunt.QUIET_MS : elapsed;
					return TickResult.running(progress(player));
				}
			}
		}
		forest.standing(player);
		if (WarpedForestHunt.quiet(elapsed, lastTargetMs, areaClear, roofed) == WarpedForestHunt.Quiet.WAIT) return null;
		if (roof || roofed) leaveRoof(player, roofed);
		if (look != null) { look.cancel(player); look = null; }
		if (walk != null) { walk.cancel(player); walk = null; }
		Vec3 outside = leads == null ? null : leads.nearestOutside(player.position(), elapsed);
		if (!forest.startWalk(player, outside, now)) {
			if (WarpedForestHunt.searchedOut(forest.emptyScans()))
				return stop(player, TickResult.failed("FOREST_SEARCHED_OUT", "Forest hunt searched out: " + forest.searchedOutText(), progress(player)));
			lastTargetMs = elapsed;
			note("quiet: nothing new to walk to yet (" + forest.emptyScans() + " of " + WarpedForestHunt.MAX_EMPTY_SCANS + ")");
			return TickResult.running(progress(player));
		}
		lastTargetMs = elapsed;
		note("quiet: walking to " + cell(forest.goal()) + " (" + forest.walkVia() + ")");
		return TickResult.running(progress(player));
	}

	private TickResult noTargetSeen(ServerPlayer player, long elapsed) {
		return stop(player, TickResult.failed("NO_TARGET_SEEN", String.format(Locale.ROOT,
				"No %s seen within %.0f blocks of %s for %.0f s%s", mobId, radius, cell(center), NO_TARGET_MS / 1000.0D, seenOutside(player, elapsed)), progress(player)));
	}

	/** fight.huntHop applies: a roof-asked enderman hunt outside forest mode, free to move and not sneaking. */
	private boolean hopApplies() {
		return HUNT_HOP && roofAsked && forest == null && mob == McEntityTypes.ENDERMAN && choices.mayMove() && !choices.sneak();
	}

	/** fight.huntHopSound: an enderman sound nearer than this is the fight's own, not a lead. */
	static final double HEARD_NEAR = 6.0D;

	/** The latest enderman sound the body heard, kept HuntHop.HEARD_MS. */
	private void rememberHeard(ServerPlayer player, long elapsed) {
		Vec3 at = HUNT_HOP_SOUND ? dev.agaminggod.mineagen.server.perception.HearingPerception.lastHeardFrom(player, "minecraft:enderman", HEARD_NEAR)
				: dev.agaminggod.mineagen.server.perception.HearingPerception.lastHeardFrom(player, "minecraft:enderman");
		if (at != null) { heardAt = at; heardMs = elapsed; }
	}

	/** An enderman angry at the body within STARE_RANGE: a hop under way stops for it. */
	private boolean endermanComing(ServerPlayer player) {
		return !player.level().getEntitiesOfClass(McCompat.ENDERMAN, player.getBoundingBox().inflate(STARE_RANGE),
				e -> e.isAlive() && !e.isDeadOrDying() && attacking(player, e) && player.distanceTo(e) <= STARE_RANGE).isEmpty();
	}

	/**
	 * fight.hopShelterReturn: the hunt goes back under the standing shelter it left when it is within ForestRoof.REUSE_RANGE
	 * (16 blocks). Else, with buildHere, a new shelter is built where the body stands. False when neither.
	 */
	private boolean shelterForFight(ServerPlayer player, boolean buildHere) {
		if (shelterCenter != null && shelterOpening != null && ForestRoof.reuse(shelterStands(player), Math.sqrt(player.blockPosition().distSqr(shelterCenter)))) {
			if (step != null) { step.cancel(player); step = null; }
			roof = true;
			resetRoof();
			roofCenter = shelterCenter;
			roofOpening = shelterOpening;
			roofItem = shelterItem;
			roofed = true;
			lintelPlaced = true;
			roofFellBack = null;
			center = Vec3.atBottomCenterOf(roofCenter);
			spot = null;
			hopReturns++;
			note("back into the shelter at " + roofCenter.toShortString());
			return true;
		}
		if (!buildHere) return false;
		roof = true;
		resetRoof();
		roofFellBack = null;
		collectWhenClear = false;
		hopShelterHere++;
		note("shelter here before the fight");
		return true;
	}

	/**
	 * fight.huntHop: the next hop toward known ground, leaving the shelter (its blocks stay). False at the cap or with no
	 * goal: the usual NO_TARGET_SEEN hand-back.
	 */
	private boolean startHop(ServerPlayer player, long elapsed, long now) {
		if (hopsTried - hopsStill >= HuntHop.MAX_HOPS || HUNT_HOP_WIDE && hopsTried >= HuntHop.MAX_TRIES) return false;
		Vec3 here = player.position();
		if (huntedFrom.isEmpty()) huntedFrom.add(center != null ? center : here);
		EndermanHuntLeads.Lead lead = leads == null ? null : leads.latest(elapsed, id -> false);
		Vec3 heard = heardAt != null && elapsed - heardMs <= HuntHop.HEARD_MS ? heardAt : null;
		List<Vec3> floors = HuntHop.floors(player), walkedCells = HuntHop.walked(player);
		double baseY = huntedFrom.get(0).y;
		HuntHop.Goal goal = HuntHop.pick(here, lead == null ? null : lead.at(), heard, floors, walkedCells, huntedFrom, hopFailed, baseY);
		if (goal == null && HUNT_HOP_WIDE) {
			// Old ground is fair again (only the spot it stands on is not), at the same height as the first spot.
			goal = HuntHop.pick(here, null, null, floors, walkedCells, List.of(here), hopFailed, baseY);
			if (goal != null && !hopRetriedOld) { hopRetriedOld = true; note("no new ground left; hunting old ground again"); }
		}
		if (goal == null) {
			note("no known ground to hop to" + (HUNT_HOP_WIDE ? " (" + HuntHop.emptyPool(here, floors, walkedCells, List.of(here), hopFailed, baseY) + ")" : ""));
			return false;
		}
		if (goal.kind() == HuntHop.Kind.SIGHTING && lead != null) leads.forget(lead.id());
		if (goal.kind() == HuntHop.Kind.SOUND) heardAt = null;
		if (roof || roofed) {
			if (building != null) { building.cancel(player); building = null; }
			if (HOP_SHELTER_RETURN && roofed && lintelPlaced && roofCenter != null) {
				// The shelter it leaves stays up: a hop cut short by an enderman comes back into it.
				shelterCenter = roofCenter;
				shelterOpening = roofOpening;
				shelterItem = roofItem;
			}
			roof = false;
			resetRoof();
		}
		if (look != null) { look.cancel(player); look = null; }
		if (walk != null) { walk.cancel(player); walk = null; }
		if (step != null) { step.cancel(player); step = null; }
		if (hunt != null) { hunt.cancel(player); hunt = null; }
		shelterLooking = false;
		hopsTried++;
		hopGoal = goal;
		hopFrom = here;
		hopWalk = hopWalk(player, goal.at(), now);
		lastHopTick = Long.MIN_VALUE;
		lastTargetMs = elapsed;
		note(String.format(Locale.ROOT, "hop %d to %s (%s, %.0f blocks)", hopsTried, cell(goal.at()), goal.kind().name().toLowerCase(Locale.ROOT), HuntHop.flat(here, goal.at())));
		return true;
	}

	/** A hop walk to the goal. */
	private static ServerNavigationController hopWalk(ServerPlayer player, Vec3 goal, long now) {
		return new ServerNavigationController(goal, HuntHop.ARRIVE, false, now, HuntHop.WALK_MS, true);
	}

	/** One tick of a hop walk: arrival moves the hunt there (a new shelter when asked); a failed hop tries the next goal. */
	private TickResult tickHopWalk(ServerPlayer player, long elapsed, long now) {
		long gameTick = player.level().getGameTime();
		if (lastHopTick != Long.MIN_VALUE && EndermanHuntLeads.walkLeftUnticked(lastHopTick, gameTick)) {
			// Something else held the body and the walk's input lease may have lapsed: plan the same walk afresh.
			hopWalk.cancel(player);
			hopWalk = hopWalk(player, hopGoal.at(), now);
		}
		lastHopTick = gameTick;
		TickResult result = hopWalk.tick(player, now);
		if (result.state() == State.RUNNING) {
			lastTargetMs = elapsed;
			return TickResult.running(progress(player));
		}
		hopWalk.cancel(player);
		hopWalk = null;
		Vec3 here = player.position();
		if (result.state() == State.SUCCEEDED || HuntHop.flat(here, hopGoal.at()) <= HuntHop.ARRIVE) {
			hopsArrived++;
			hopKinds[hopGoal.kind().ordinal()]++;
			moveArea(here, elapsed);
			huntedFrom.add(here);
			if (!hopNoBlocks) {
				resetRoof();
				roof = true;
				roofFellBack = null;
				collectWhenClear = false;
			}
			note("hop arrived at " + cell(here) + (roof ? "; shelter here" : "; open ground"));
			return TickResult.running(progress(player));
		}
		hopFailed.add(hopGoal.at());
		hopFailReasons.merge(result.reasonCode(), 1, Integer::sum);
		if (HUNT_HOP_WIDE && HuntHop.flat(hopFrom, here) < HuntHop.STILL_MOVED) hopsStill++;
		note("hop to " + cell(hopGoal.at()) + " did not arrive (" + result.reasonCode() + ", " + String.format(Locale.ROOT, "%.0f", HuntHop.flat(hopFrom, here)) + " blocks moved"
				+ ")");
		// Hunting from wherever it stopped: the next goal at once, else the usual hand-back.
		moveArea(here, elapsed);
		if (startHop(player, elapsed, now)) return TickResult.running(progress(player));
		return noTargetSeen(player, elapsed);
	}

	/** Forest mode: the hunt's area moves to where the body now stands in the forest (arrival or a walk cut short by a contact). */
	private void moveArea(Vec3 at, long elapsed) {
		center = at;
		spot = null;
		leads = null;
		lastTargetMs = elapsed;
		areaCleared.busy(elapsed);
	}

	/** Whether the shelter the body left still stands: its roof block and its lintel. */
	private boolean shelterStands(ServerPlayer player) {
		BlockPos roofBlock = shelterCenter.above(2), lintel = shelterCenter.relative(shelterOpening).above(2);
		return player.level().getBlockState(roofBlock).isCollisionShapeFullBlock(player.level(), roofBlock)
				&& player.level().getBlockState(lintel).isCollisionShapeFullBlock(player.level(), lintel);
	}

	/** The open cell two steps out of the doorway. */
	private BlockPos outside() {
		return roofCenter.relative(roofOpening, 2);
	}

	/** Null on arrival (within 0.35 blocks); otherwise one navigation tick toward the point. */
	private TickResult walkTo(ServerPlayer player, Vec3 goal, long now) {
		if (player.position().distanceTo(goal) <= 0.35D && player.onGround()) {
			if (step != null) { step.cancel(player); step = null; }
			return null;
		}
		if (step == null || !goal.equals(stepGoal)) {
			if (step != null) step.cancel(player);
			step = new ServerNavigationController(goal, 0.3D, false, now, 10_000L, false).crouched(choices.sneak());
			stepGoal = goal;
		}
		TickResult result = tickStep(player, now);
		if (result.state() == State.RUNNING) return TickResult.running(progress(player));
		step.cancel(player);
		step = null;
		if (result.state() != State.SUCCEEDED) {
			note("walk to " + cell(goal) + " " + result.reasonCode());
			// walkTo runs only at the roof site (outside the doorway, the cell's middle), so this is the roof's own stop.
			if (++walkFailures >= 3 && roofFallback("SPOT_UNREACHABLE", true))
				return fallBackToOpenGround(player, "SPOT_UNREACHABLE: three walks inside the roof site failed: " + result.reasonCode(), now);
		}
		return TickResult.running(progress(player));
	}

	/** The window faces the nearest seen enderman in the area, else the way the body faces. */
	private Direction openingToward(ServerPlayer player) {
		Vec3 from = Vec3.atBottomCenterOf(roofCenter);
		LivingEntity nearest = firstTarget;
		if (nearest == null) {
			double best = Double.MAX_VALUE;
			for (LivingEntity entity : player.level().getEntitiesOfClass(LivingEntity.class, new AABB(from, from).inflate(radius),
					e -> e.getType() == mob && e.isAlive())) {
				if (!ObservationVisibility.canSeeEntity(player, entity)) continue;
				double d = entity.distanceToSqr(from);
				if (d < best) { best = d; nearest = entity; }
			}
		}
		if (nearest == null) return player.getDirection();
		Vec3 delta = nearest.position().subtract(from);
		if (delta.horizontalDistanceSqr() < 1.0E-4D) return player.getDirection();
		return Direction.getApproximateNearest(delta.x, 0.0D, delta.z);
	}

	/**
	 * A player builds on firm ground: the start cell or a seen neighbour within 2 blocks (same floor height), and a
	 * window side, where the interior has seen floor and headroom and every ground-level wall or sill cell has seen
	 * solid ground below it (or is already solid). Closest first; the window toward the enderman breaks ties. When none
	 * qualifies the start cell and the window toward the enderman stay (build_shelter then adds supports or names why).
	 */
	private boolean chooseSite(ServerPlayer player) {
		var seen = dev.agaminggod.mineagen.server.perception.SeenTerrain.of(player);
		java.util.function.Predicate<BlockPos> solid = at -> {
			var state = seen.known(at.getX(), at.getY(), at.getZ());
			return state != null && state.isCollisionShapeFullBlock(player.level(), at);
		};
		java.util.function.Predicate<BlockPos> open = at -> {
			var state = seen.known(at.getX(), at.getY(), at.getZ());
			return state != null && state.getCollisionShape(player.level(), at).isEmpty() && state.getFluidState().isEmpty();
		};
		BlockPos start = roofCenter;
		Direction toward = roofOpening;
		BlockPos bestCenter = null;
		Direction bestOpening = null;
		double best = Double.MAX_VALUE;
		for (int dx = -2; dx <= 2; dx++) for (int dz = -2; dz <= 2; dz++) {
			BlockPos center = start.offset(dx, 0, dz);
			if (!solid.test(center.below()) || !open.test(center) || !open.test(center.above())) continue;
			for (Direction opening : Direction.Plane.HORIZONTAL) {
				boolean firm = true;
				int built = 0;
				for (ServerShelterController.Cell cell : ServerShelterController.plan(center, opening, true, false)) {
					BlockPos at = cell.at();
					if (solid.test(at)) built++;
					if (at.getY() != center.getY() || solid.test(at)) continue;
					if (!solid.test(at.below())) { firm = false; break; }
				}
				// The doorway and the open cell beyond it must be walkable (the body stares and collects from there).
				for (BlockPos walkable : new BlockPos[] {center.relative(opening), center.relative(opening, 2)})
					if (!solid.test(walkable.below()) || !open.test(walkable) || !open.test(walkable.above())) firm = false;
				if (!firm) continue;
				// Cells already standing (an earlier shelter) save blocks and keep its window.
				double score = Math.abs(dx) + Math.abs(dz) + (opening == toward ? 0.0D : 0.5D) - 0.2D * built;
				if (score < best) { best = score; bestCenter = center; bestOpening = opening; }
			}
		}
		if (bestCenter == null) {
			note(HOP_FIRM_SITE && hopApplies() ? "no firm shelter site within 2 blocks" : "no firm shelter site within 2 blocks; building at the start cell");
			return false;
		}
		roofCenter = bestCenter;
		roofOpening = bestOpening;
		return true;
	}

	/** Shelter cells the body has not seen solid yet (each takes one carried block). */
	private int cellsToPlace(ServerPlayer player) {
		var seen = dev.agaminggod.mineagen.server.perception.SeenTerrain.of(player);
		int needed = 0;
		List<BlockPos> cells = new ArrayList<>();
		for (ServerShelterController.Cell cell : ServerShelterController.plan(roofCenter, roofOpening, true, false)) cells.add(cell.at());
		cells.add(roofCenter.relative(roofOpening).above(2));
		for (BlockPos at : cells) {
			var state = seen.known(at.getX(), at.getY(), at.getZ());
			if (state == null || !state.isCollisionShapeFullBlock(player.level(), at)) needed++;
		}
		return needed;
	}

	/** untilItem drops lying within 4 blocks of where the body saw its last kill die. */
	private List<UUID> dropsNear(ServerPlayer player, Vec3 at) {
		if (at == null) return List.of();
		List<UUID> ids = new ArrayList<>();
		for (ItemEntity item : player.level().getEntitiesOfClass(ItemEntity.class, new AABB(at, at).inflate(4.0D),
				e -> e.isAlive() && e.getItem().is(untilItem))) ids.add(item.getUUID());
		return ids;
	}

	/** True when the enderman already targets the body or is inside melee reach (the first hit provokes it). */
	private static boolean provoked(ServerPlayer player, LivingEntity target) {
		if (target instanceof Mob hostile && hostile.getTarget() == player) return true;
		double reach = player.entityInteractionRange();
		return target.getBoundingBox().distanceToSqr(player.getEyePosition()) <= reach * reach;
	}

	/** The mob is hostile to this body (vanilla target). */
	private static boolean attacking(ServerPlayer player, LivingEntity entity) {
		return entity instanceof Mob hostile && hostile.getTarget() == player;
	}

	/** Seen, or the attacker that just hurt the body (a player feels the hit's direction and hears an enderman scream). */
	private static boolean sensed(ServerPlayer player, LivingEntity entity) {
		if (ObservationVisibility.canSeeEntity(player, entity)) return true;
		return player.getLastHurtByMob() == entity && player.tickCount - player.getLastHurtByMobTimestamp() <= HURT_TURN_TICKS
				&& entity.distanceTo(player) <= 8.0D;
	}

	/**
	 * Open-ground endermen, as a player hunts them. A calm one out of reach is stared at the head from where the body
	 * stands (vanilla: the view within 0.025/distance of its eyes and a clear line between the eyes; it then comes to
	 * the body) instead of being walked to; one the stare does not provoke in PROVOKE_MS is walked in to and hit. An angry
	 * one beyond ENDER_HOLD_RANGE is awaited, the view on its legs (a stare inside 4 blocks makes it teleport away), up
	 * to ENDER_HOLD_MS. One out of view that just hit the body is turned to. Null when the engagement may start.
	 */
	private TickResult tickOpenEnderman(ServerPlayer player, LivingEntity target, long elapsed) {
		boolean seen = ObservationVisibility.canSeeEntity(player, target);
		if (!seen) {
			if (look != null) { look.cancel(player); look = null; }
			lastTargetMs = elapsed;
			ServerLookController.turnToward(player, legs(target));
			return TickResult.running(progress(player));
		}
		if (!provoked(player, target)) {
			holding = null;
			if (staredOut.contains(target.getUUID()) || !eyesClear(player, target)) return null;
			if (provoking != target) { provoking = target; provokeSinceMs = elapsed; stares++; if (beyondReach(player, target)) farStares++; }
			if (elapsed - provokeSinceMs >= PROVOKE_MS) {
				staredOut.add(target.getUUID());
				provoking = null;
				if (beyondReach(player, target)) {
					// Beyond the area, on a shelf or across lava: a player does not walk there; it leaves this one.
					excluded.put(target.getUUID(), elapsed + EXCLUDE_MS);
					if (firstTarget == target) firstTarget = null;
					note(String.format(Locale.ROOT, "stare did not provoke %s %s in %d s (%.1f blocks away, out of reach); left alone", mobId,
							target.getUUID(), PROVOKE_MS / 1000, player.distanceTo(target)));
					return TickResult.running(progress(player));
				}
				note(String.format(Locale.ROOT, "stare did not provoke %s %s in %d s (%.1f blocks away); walking in to hit it", mobId,
						target.getUUID(), PROVOKE_MS / 1000, player.distanceTo(target)));
				return null;
			}
			if (look != null) { look.cancel(player); look = null; }
			if (walk != null) { walk.cancel(player); walk = null; }
			lastTargetMs = elapsed;
			ServerLookController.turnToward(player, target.getEyePosition());
			return TickResult.running(progress(player));
		}
		if (provoking == target) { staresProvoked++; provoking = null; }
		if (!attacking(player, target) || player.distanceTo(target) <= ENDER_HOLD_RANGE) { holding = null; return null; }
		if (holding != target) { holding = target; holdSinceMs = elapsed; holds++; }
		if (elapsed - holdSinceMs >= ENDER_HOLD_MS) return null;
		if (look != null) { look.cancel(player); look = null; }
		if (walk != null) { walk.cancel(player); walk = null; }
		lastTargetMs = elapsed;
		ServerLookController.turnToward(player, legs(target));
		return TickResult.running(progress(player));
	}

	/**
	 * At fleeAtHealth with an angry enderman within 8 blocks, the body pillars PERCH_HEIGHT blocks up with a carried
	 * plain block before it hands back, as players escape one: a mob's melee box reaches out sideways but not above its
	 * own 2.9-block height (vanilla Mob.getAttackBoundingBox), and an enderman cannot stand on the column. Needs the
	 * blocks on the hotbar, solid footing and open cells above the head. False when it does not apply.
	 */
	private boolean startPerch(ServerPlayer player) {
		if (perchTried || mob != McEntityTypes.ENDERMAN || roofed || !player.onGround() || player.isInWater() || player.isInLava()) return false;
		boolean hunted = !player.level().getEntitiesOfClass(McCompat.ENDERMAN, player.getBoundingBox().inflate(8.0D),
				e -> e.isAlive() && e.getTarget() == player && e.getBoundingBox().maxY > player.getY()).isEmpty();
		if (!hunted) return false;
		if (!choices.mayMove()) {
			// The model chose to fight in place: the bailout hands back without the pillar.
			note("pursue:false: no pillar out of reach");
			return false;
		}
		int slot = TravelBuilder.blockSlot(player);
		if (slot < 0 || slot > 8 || player.getInventory().getItem(slot).getCount() < PERCH_HEIGHT) return false;
		BlockPos feet = player.blockPosition();
		for (int up = 2; up <= PERCH_HEIGHT + 1; up++)
			if (!player.level().getBlockState(feet.above(up)).getCollisionShape(player.level(), feet.above(up)).isEmpty()) return false;
		for (int up = 0; up < PERCH_HEIGHT; up++) if (!protection.mayModifyBlock(player, player.level(), feet.above(up))) return false;
		perchTried = true;
		perchCentred = false;
		if (forest != null) forest.cancel(player);
		if (melee != null) { melee.cancel(player); melee = null; }
		if (walk != null) { walk.cancel(player); walk = null; }
		if (look != null) { look.cancel(player); look = null; }
		current = null;
		perchBase = feet;
		perchSlot = slot;
		perchPlaced = 0;
		perchTicks = 0;
		perchMotor = AgentInputStates.MotorState.initial(player.getYRot(), player.getXRot());
		note(String.format(Locale.ROOT, "health %.1f at fleeAtHealth %.1f with an angry enderman near: pillaring %d up at %s", player.getHealth(),
				fleeAtHealth, PERCH_HEIGHT, feet.toShortString()));
		return true;
	}

	/** One tick of the perch: centre over the column, look straight down, jump, place under the feet at the top. */
	private TickResult perchTick(ServerPlayer player, long elapsed, long now) {
		lastTargetMs = elapsed;
		perchNow = now;
		BlockPos next = perchBase.above(perchPlaced);
		double off = Math.hypot(perchBase.getX() + 0.5D - player.getX(), perchBase.getZ() + 0.5D - player.getZ());
		boolean standingTop = player.onGround() && player.getY() >= next.getY() - 1.0E-3D && player.getY() < next.getY() + 0.5D;
		if (perchPlaced >= PERCH_HEIGHT && standingTop) return endPerch(player, true, null);
		if (++perchTicks > PERCH_TICKS) return endPerch(player, false, "the column did not rise in " + PERCH_TICKS / 20 + " s");
		if (off <= 0.3D) perchCentred = true;
		// Knocked off only once it stood centred on the column: a start beside the column is the walk onto it.
		if (perchCentred && off > 0.8D && player.onGround()) return endPerch(player, false, "knocked off the column");
		if (!player.isAlive()) return stop(player, TickResult.failed("AGENT_DEAD", "Agent player died during fight_until", progress(player)));
		if (player.getInventory().getItem(perchSlot).isEmpty() || !TravelBuilder.buildingBlock(player.getInventory().getItem(perchSlot)))
			return endPerch(player, false, "no block left in the hotbar slot");
		boolean selected = player.getInventory().getSelectedSlot() == perchSlot;
		boolean high = player.getY() >= next.getY() + 1.0D + 1.0E-3D;
		if (selected && high && player.getXRot() > 80.0F && player.level().getBlockState(next).canBeReplaced()) {
			BlockHitResult hit = TravelBuilder.crosshair(player);
			if (hit != null && hit.getDirection() == Direction.UP && hit.getBlockPos().equals(next.below()) && TravelBuilder.click(player, hit))
				perchPlaced++;
		}
		boolean jump = selected && standingTop && off <= 0.3D && perchPlaced < PERCH_HEIGHT && player.getXRot() > 80.0F;
		float moveYaw = (float) Math.toDegrees(Math.atan2(-(perchBase.getX() + 0.5D - player.getX()), perchBase.getZ() + 0.5D - player.getZ()));
		AgentInputStates.MotorStep motorStep = AgentInputStates.stepMotor(perchMotor, new AgentInputStates.MotorTarget(player.getYRot(), 90.0F,
				off > 0.15D && player.onGround(), jump, false, off > 0.15D ? moveYaw : Float.NaN), now);
		perchMotor = motorStep.state();
		applyGuard(player, new AgentInputState(motorStep.forward(), motorStep.strafe(), motorStep.jump(), choices.sneak(), false, false, false,
				motorStep.state().yaw(), motorStep.state().pitch(), perchSlot, InteractionHand.MAIN_HAND));
		return TickResult.running(progress(player));
	}

	private TickResult endPerch(ServerPlayer player, boolean done, String why) {
		// A perch starts only once shouldBailOut(player.getHealth(), fleeAtHealth) held (tick) or the engagement bailed on it.
		BlockPos base = perchBase;
		perchBase = null;
		releaseGuard();
		if (!done) {
			// A failed pillar does not leave the body idle beside an angry enderman: it backs off as when no pillar is possible.
			note(String.format(Locale.ROOT, "pillar out of reach stopped after %d block%s: %s; backing off", perchPlaced, perchPlaced == 1 ? "" : "s", why));
			return startBailout(player, elapsedTime.advance(perchNow), perchNow);
		}
		String text = String.format(Locale.ROOT, "Health %.1f reached fleeAtHealth %.1f; perched %d blocks up at %s, out of reach of the endermen below (a mob's melee does not reach above its own height); eat here before fighting on",
				player.getHealth(), fleeAtHealth, perchPlaced, base.above(perchPlaced).toShortString());
		return stop(player, TickResult.failed("LOW_HEALTH_BAILOUT", text, progress(player)));
	}

	/** The low-health bailout (CombatBailout): backs off from the fight when the model may move, and hands back with its code. */
	private TickResult startBailout(ServerPlayer player, long elapsed, long nowEpochMs) {
		cancelParts(player);
		bailout = CombatBailout.start(player, current, fleeAtHealth, choices.mayMove() && !roof, Math.max(1L, timeoutMs - elapsed), nowEpochMs);
		TickResult result = bailout.tick(player, nowEpochMs);
		return result.state() == State.RUNNING ? result : stop(player, result);
	}

	private static Vec3 legs(LivingEntity target) {
		return new Vec3(target.getX(), target.getY() + 0.6D, target.getZ());
	}

	/** Vanilla's stare line: the enderman's eyes to the body's eyes, through collision shapes. */
	private static boolean eyesClear(ServerPlayer player, LivingEntity target) {
		return player.level().clip(new ClipContext(target.getEyePosition(), player.getEyePosition(), ClipContext.Block.COLLIDER,
				ClipContext.Fluid.NONE, target)).getType() == HitResult.Type.MISS;
	}

	private String seenOutside(ServerPlayer player, long elapsed) {
		Vec3 outside = leads == null ? null : leads.nearestOutside(player.position(), elapsed);
		return outside == null ? "" : String.format(Locale.ROOT, "; you last saw one outside that area at %s, %.0f blocks from you",
				cell(outside), player.position().distanceTo(outside));
	}

	/** A mob of the type passed over for a while ({@link #EXCLUDE_MS}) that the body still sees inside the area. */
	private boolean passedOverInView(ServerPlayer player) {
		if (excluded.isEmpty()) return false;
		for (LivingEntity entity : player.level().getEntitiesOfClass(LivingEntity.class, new AABB(center, center).inflate(radius),
				e -> e.getType() == mob && e.isAlive() && !e.isDeadOrDying() && excluded.containsKey(e.getUUID())))
			// One a sword approach found out of reach does not hold the quiet spell off: the body cannot get at it from here.
			if (entity.position().distanceTo(center) <= radius && sensed(player, entity) && !passedOver(player, entity)) return true;
		return false;
	}

	/** Eased 60-degree turns, alternating level and raised pitch (blazes hover), one after another. */
	private void lookAround(ServerPlayer player, long now) {
		if (look == null) {
			lookStep++;
			double yaw = Math.toRadians(player.getYRot() + 60.0D);
			double pitch = Math.toRadians(lookStep % 2 == 0 ? -25.0D : 0.0D);
			Vec3 eye = player.getEyePosition();
			look = new ServerLookController(eye.add(-Math.sin(yaw) * Math.cos(pitch) * 16.0D, -Math.sin(pitch) * 16.0D, Math.cos(yaw) * Math.cos(pitch) * 16.0D));
		}
		if (look.tick(player, now).state() != State.RUNNING) look = null;
	}

	/** Null while the engagement runs; its reason code once it ended (the skill may have finished too). */
	private String tickEngagement(ServerPlayer player, long now) {
		String code;
		String message;
		boolean ended;
		if (melee != null) {
			TickResult result = melee.tick(player, now);
			ended = result.state() != State.RUNNING;
			code = result.reasonCode();
			message = result.message();
		} else {
			ServerTransactionAdapter.TickResult result = volley.tick(now);
			ended = result.state() != ServerTransactionAdapter.TickState.RUNNING;
			code = result.reasonCode();
			message = result.message();
		}
		if (!ended) return null;
		boolean wasMelee = melee != null;
		if (volley != null) volley.cleanup();
		melee = null;
		volley = null;
		boolean killed = current != null && current.isDeadOrDying();
		if (killed) {
			kills++;
			if (leads != null) leads.forget(current.getUUID());
			lastKillAt = current.position();
			if (!dropReachable(player, lastKillAt)) killsOverDrop++;
			if (roofed && collect) { settleUntilMs = elapsedTime.advance(now) + SETTLE_MS; heldBeforeSettle = count(player, untilItem); }
			else if (collectingNow(player) && !roof && count(player, untilItem) <= heldAtEngage) { dropLookUntilMs = elapsedTime.advance(now) + DROP_LOOK_MS; dropLooks++; }
		}
		endings.merge(code, 1, Integer::sum);
		note((wasMelee ? "sword " : "bow ") + code + (killed ? " (kill)" : "") + ": " + message);
		UUID id = current == null ? null : current.getUUID();
		LivingEntity endedTarget = current;
		current = null;
		if ("LOW_HEALTH_BAILOUT".equals(code) && startPerch(player)) return code;
		if (stopsSkill(code)) {
			stop(player, TickResult.failed(code, "Engagement stopped: " + code, progress(player)));
			return code;
		}
		if ("OUT_OF_ARROWS".equals(code) || "BOW_NOT_EQUIPPED".equals(code)) {
			bowSpent = true;
			if (weapon == Weapon.BOW) {
				stop(player, TickResult.failed(code, "weapon bow: " + ("OUT_OF_ARROWS".equals(code) ? "no arrow left" : "no bow left"), progress(player)));
				return code;
			}
			return code;
		}
		if (killed || SOFT_ENDS.contains(code)) {
			if (killed) { failuresInRow = 0; lastFailure = null; }
			return code;
		}
		// A call that can still shoot keeps the mob for the bow: out of sword reach is no reason to pass it over there.
		boolean canShoot = weapon != Weapon.SWORD && mob != McEntityTypes.ENDERMAN && !bowSpent && bowReady(player);
		if (endedTarget != null && unreachable.failed(id, code, wasMelee && !canShoot, mob == McEntityTypes.BLAZE || endedTarget.getType() == McEntityTypes.BLAZE,
				endedTarget.position(), player.position(), player.tickCount)) {
			note("passed over " + BuiltInRegistries.ENTITY_TYPE.getKey(endedTarget.getType()) + " " + id + " out of reach until it or you move "
					+ (int) UnreachableTargets.MOVED + " blocks");
			// Out of reach and still hunting the body: not kept on, and not a failure in a row; the hunt looks for another.
			if (attacking(player, endedTarget)) return code;
		}
		if (endedTarget != null && endedTarget.isAlive() && !endedTarget.isDeadOrDying() && attacking(player, endedTarget)) {
			// It still hunts the body (an enderman that teleported off, out of reach or view): passing it over leaves the
			// body idle while it comes back and hits (live d41-m4/m5 warped deaths), so it stays the next target.
			attackerSoftEnds++;
			firstTarget = endedTarget;
			return code;
		}
		if (id != null) excluded.put(id, elapsedTime.advance(now) + EXCLUDE_MS);
		failuresInRow = code.equals(lastFailure) ? failuresInRow + 1 : 1;
		lastFailure = code;
		if (failuresInRow >= 2)
			stop(player, TickResult.failed(code, "Two engagements in a row ended " + code + " without a kill", progress(player)));
		return code;
	}

	/** Starts one engagement; returns a refusal code when neither weapon could start (the target is then passed over). */
	private String engage(ServerPlayer player, LivingEntity target, long elapsed, long now) {
		long left = Math.max(1L, timeoutMs - elapsed);
		boolean protectionAllows = protection.mayInteractWithEntity(player, target);
		if (!protectionAllows || !mayEngage(player, target)) {
			// fight_target's own gates (combatTarget) for every engagement, not only the named first target.
			excluded.put(target.getUUID(), elapsed + EXCLUDE_MS);
			if (target == firstTarget) firstTarget = null;
			note("passed over " + BuiltInRegistries.ENTITY_TYPE.getKey(target.getType()) + " " + target.getUUID() + ": PROTECTION_DENIED");
			return "PROTECTION_DENIED";
		}
		current = target;
		heldAtEngage = count(player, untilItem);
		if (useBow(player, target)) {
			JsonObject shot = new JsonObject();
			shot.addProperty("targetId", target.getUUID().toString());
			shot.addProperty("drawDurationMs", choices.draw());
			shot.addProperty("trackTarget", choices.track());
			shot.addProperty("untilDead", true);
			shot.addProperty("timeoutMs", Math.min(weapon == Weapon.BOW ? ServerRangedVolleyController.MAX_TIMEOUT_MS : VOLLEY_SEGMENT_MS, left));
			shot.addProperty("fleeAtHealth", fleeAtHealth);
			// The count fight collects a bow kill's drop itself (the drop look, then a ledge trip for one that landed above):
			// the volley's own pickup walked 15 s at a stair foot under fire, shield down, for a rod on the steps above.
			shot.addProperty("collect", false);
			try {
				volley = new ServerRangedVolleyController(player, shot, protection);
				bowEngagements++;
				return null;
			} catch (AgentDomainException refused) {
				note("bow refused " + refused.code() + ": " + refused.getMessage());
				if ("PROJECTILE_REQUIRED".equals(refused.code()) || "BOW_NOT_EQUIPPED".equals(refused.code())) bowSpent = true;
				if (weapon == Weapon.BOW) {
					current = null;
					if (bowSpent) {
						boolean noArrow = "PROJECTILE_REQUIRED".equals(refused.code());
						stop(player, TickResult.failed(noArrow ? "OUT_OF_ARROWS" : refused.code(), "weapon bow: " + refused.getMessage(), progress(player)));
						return refused.code();
					}
					excluded.put(target.getUUID(), elapsed + EXCLUDE_MS);
					return refused.code();
				}
			}
		}
		engageMelee(player, target, elapsed, now);
		return null;
	}

	/**
	 * The nearest seen mob attacking the body from inside sword reach, or null: the model's continueWithAttackers (reachTurn),
	 * fight_target's gates and protection apply, creepers only when the call fights creepers (a swing does not stop a fuse
	 * and follow-through never picks one), and another player only with includePlayers when it hurt the body.
	 */
	private LivingEntity attackerInReach(ServerPlayer player) {
		LivingEntity best = null;
		double bestDistance = Double.MAX_VALUE;
		for (LivingEntity hostile : player.level().getEntitiesOfClass(LivingEntity.class, player.getBoundingBox().inflate(4.0D),
				e -> e != player && e.isAlive() && !e.isDeadOrDying() && (e instanceof Mob m && m.getTarget() == player
						|| choices.includePlayers() && e instanceof ServerPlayer && player.getLastHurtByMob() == e))) {
			if (!turnable(player, hostile)) continue;
			double distance = player.distanceToSqr(hostile);
			if (distance < bestDistance) { bestDistance = distance; best = hostile; }
		}
		return best;
	}

	/** {@link #attackerInReach}'s gates for one mob: the model's choices, protection, in sword reach and in view. */
	private boolean turnable(ServerPlayer player, LivingEntity hostile) {
		var range = player.getAttackRangeWith(player.getMainHandItem());
		return choices.reachTurn(hostile.getType() == mob) && followable(hostile.getType() == mob, hostile instanceof net.minecraft.world.entity.monster.Creeper)
				&& range.isInRange(player, hostile.getBoundingBox(), 0.0D) && ObservationVisibility.canSeeEntity(player, hostile) && mayEngage(player, hostile);
	}

	/**
	 * A sword fight on a hovering blaze out of sword reach while another attacker hits from inside it (live d41 platform,
	 * batch 4): a player swings at the one in reach. Only an attacker {@link #attackerInReach} admits (the model's
	 * continueWithAttackers, protection, no creepers), else null.
	 */
	private LivingEntity swordTurn(ServerPlayer player) {
		boolean currentInReach = player.getAttackRangeWith(player.getMainHandItem()).isInRange(player, current.getBoundingBox(), 0.0D);
		if (current.getType() != McEntityTypes.BLAZE) return hitTurn(player, currentInReach);
		if (currentInReach) return null;
		LivingEntity close = attackerInReach(player);
		return close == current ? null : close;
	}

	/**
	 * Any other sword fight: the mob that hurt the body from sword reach within {@link CombatPlanning#HIT_ANSWER_TICKS}, while
	 * the current target is out of reach or no longer hitting ({@link CombatPlanning#answerHit}), under the same gates as
	 * {@link #attackerInReach}; else null.
	 */
	private LivingEntity hitTurn(ServerPlayer player, boolean currentInReach) {
		LivingEntity hurtBy = player.getLastHurtByMob();
		if (hurtBy == null || hurtBy == current || !hurtBy.isAlive()) return null;
		int since = player.tickCount - player.getLastHurtByMobTimestamp();
		boolean fresh = since >= 0 && since <= CombatPlanning.HIT_ANSWER_TICKS;
		if (!fresh || currentInReach && RiskAssessment.hitWithin(player, current, CombatPlanning.TARGET_HITTING_TICKS)) return null;
		if (!(hurtBy instanceof Mob) || hurtBy instanceof net.minecraft.world.entity.monster.Creeper) return null;
		return turnable(player, hurtBy) ? hurtBy : null;
	}

	private void engageMelee(ServerPlayer player, LivingEntity target, long elapsed, long now) {
		long left = Math.max(1L, timeoutMs - elapsed);
		if (!mayEngage(player, target)) {
			excluded.put(target.getUUID(), elapsed + EXCLUDE_MS);
			current = null;
			return;
		}
		current = target;
		heldAtEngage = count(player, untilItem);
		boolean shield = choices.meleeShield(player.getOffhandItem().getItem() instanceof ShieldItem, mob == McEntityTypes.BLAZE);
		// Roofed: swing in place from the cell (pursue:false); drops are collected by walking out after the kill.
		long segment = heldForFloor ? FLOOR_HOLD_MS : MELEE_SEGMENT_MS;
		heldForFloor = false;
		// The engine owns every retarget with the model's targetPolicy, continueWithAttackers, includePlayers and protection
		// (nextTarget, policySwitch, swordTurn), so each engagement stays on the one target whose kill and drop it counts and
		// never switches by itself (engineTargets: no in-reach, follow-through or policy switch inside the fight).
		melee = scriptedMelee != null ? scriptedMelee.apply(target)
				: new ServerFightController(target, choices.desiredRange(), fleeAtHealth, false, CombatPlanning.TargetPolicy.NAMED, choices.includePlayers(),
				choices.meleePursue(roofed), choices.sneak(), shield, Math.min(segment, left), now)
				.engineTargets()
				.collectDrops(collect && !roofed ? protection::mayTakeEntity : null)
				.makingRoom(protection::mayDropItem);
		meleeEngagements++;
	}

	/** Test seam: fixtures script each sword engagement's ending; null (always, outside fixtures) runs fight_target's engine. */
	static java.util.function.Function<LivingEntity, ServerController> scriptedMelee;

	/** A mob a sword approach found out of reach that has not moved, nor the body, nor hurt the body since ({@link UnreachableTargets}). */
	/** Outside the model's area, or one the sword's approach found out of reach. */
	private boolean beyondReach(ServerPlayer player, LivingEntity entity) {
		return entity.position().distanceTo(center) > radius || unreachable.marked(entity.getUUID()) || passedOver(player, entity);
	}

	/**
	 * With no enderman to fight in the area: the nearest calm one the body sees within STARE_RANGE, with a clear line
	 * between their eyes, not stared out or left yet. The open-ground stare (tickOpenEnderman) provokes it from here.
	 */
	private LivingEntity stareTarget(ServerPlayer player) {
		// One at a time and with health to spare, as a player provokes them: none while another is angry at the body.
		if (player.getHealth() < STARE_MIN_HEALTH) return null;
		if (!player.level().getEntitiesOfClass(McCompat.ENDERMAN, player.getBoundingBox().inflate(STARE_RANGE),
				e -> e.isAlive() && !e.isDeadOrDying() && attacking(player, e)).isEmpty()) return null;
		LivingEntity best = null;
		double bestDistance = Double.MAX_VALUE;
		for (Monster enderman : player.level().getEntitiesOfClass(McCompat.ENDERMAN, player.getBoundingBox().inflate(STARE_RANGE),
				e -> e.isAlive() && !e.isDeadOrDying() && !attacking(player, e))) {
			double distance = player.distanceTo(enderman);
			if (distance > STARE_RANGE || distance >= bestDistance || staredOut.contains(enderman.getUUID()) || excluded.containsKey(enderman.getUUID())) continue;
			if (!mayEngage(player, enderman) || !ObservationVisibility.canSeeEntity(player, enderman) || !eyesClear(player, enderman)) continue;
			// Not one standing in a warped forest: from its edge, staring 64 blocks in provokes the forest's endermen at once.
			if (WarpedForestHunt.BIOME.equals(WarpedForestHunt.probe.biome(player, enderman.blockPosition()))) continue;
			best = enderman;
			bestDistance = distance;
		}
		return best;
	}

	/**
	 * fight.shelterStare, with nothing of the type in the area: an angry enderman still on its way in is waited for from
	 * the cell's middle, looking at its legs; with none coming and no calm one in view, the body looks around from the
	 * open cell outside the doorway (under open sky it sees past the shelter's walls). Null when a calm one may be stared
	 * at, or when the quiet spell is up (the usual NO_TARGET_SEEN hand-back).
	 */
	private TickResult tickShelterStare(ServerPlayer player, long elapsed, long now) {
		LivingEntity coming = null;
		double nearest = Double.MAX_VALUE;
		for (Monster enderman : player.level().getEntitiesOfClass(McCompat.ENDERMAN, player.getBoundingBox().inflate(STARE_RANGE),
				e -> e.isAlive() && !e.isDeadOrDying() && attacking(player, e))) {
			double distance = player.distanceTo(enderman);
			if (distance <= STARE_RANGE && distance < nearest) { nearest = distance; coming = enderman; }
		}
		if (coming != null) {
			shelterLooking = false;
			if (look != null) { look.cancel(player); look = null; }
			lastTargetMs = elapsed;
			TickResult walking = walkTo(player, Vec3.atBottomCenterOf(roofCenter), now);
			if (walking != null) return walking;
			ServerLookController.turnToward(player, legs(coming));
			return TickResult.running(progress(player));
		}
		if (shelterStareTarget(player) != null) return null;
		if (elapsed - lastTargetMs >= NO_TARGET_MS) return null;
		TickResult walking = walkTo(player, Vec3.atBottomCenterOf(outside()), now);
		if (walking != null) return walking;
		if (!shelterLooking) { shelterLooking = true; shelterLooks++; }
		lookAround(player, now);
		return TickResult.running(progress(player));
	}

	/**
	 * fight.shelterStare: the nearest calm enderman the body sees within STARE_RANGE, with health to spare and none angry at
	 * the body. Endermen inside a warped forest count too: the shelter takes them one at a time. The stare itself is made
	 * from the open cell outside the doorway, and one it does not provoke is passed over (EXCLUDE_MS).
	 */
	private LivingEntity shelterStareTarget(ServerPlayer player) {
		if (player.getHealth() < STARE_MIN_HEALTH) return null;
		if (!player.level().getEntitiesOfClass(McCompat.ENDERMAN, player.getBoundingBox().inflate(STARE_RANGE),
				e -> e.isAlive() && !e.isDeadOrDying() && attacking(player, e)).isEmpty()) return null;
		LivingEntity best = null;
		double bestDistance = Double.MAX_VALUE;
		for (Monster enderman : player.level().getEntitiesOfClass(McCompat.ENDERMAN, player.getBoundingBox().inflate(STARE_RANGE),
				e -> e.isAlive() && !e.isDeadOrDying() && !attacking(player, e))) {
			double distance = player.distanceTo(enderman);
			if (distance > STARE_RANGE || distance >= bestDistance || staredOut.contains(enderman.getUUID()) || excluded.containsKey(enderman.getUUID())) continue;
			if (!mayEngage(player, enderman) || !ObservationVisibility.canSeeEntity(player, enderman)) continue;
			best = enderman;
			bestDistance = distance;
		}
		return best;
	}

	/**
	 * An angry enderman the sword's approach found out of reach (across lava, on a shelf) within TELEPORT_RANGE stays
	 * where it is: vanilla teleports one toward its target only from farther. The body backs off to DRAW_DISTANCE from it,
	 * as a player steps back from the lava, and waits there for it to come across. Null when nothing is to be drawn over.
	 */
	private TickResult tickDrawOver(ServerPlayer player, long elapsed, long now, boolean mayStart) {
		if (drawWalk != null && (drawn != null && drawn.isAlive() && drawnAt != null && drawn.position().distanceTo(drawnAt) >= UnreachableTargets.MOVED
				&& player.distanceTo(drawn) <= ENDER_HOLD_RANGE
				|| !player.level().getEntitiesOfClass(McCompat.ENDERMAN, player.getBoundingBox().inflate(ENDER_HOLD_RANGE),
						e -> e.isAlive() && !e.isDeadOrDying() && attacking(player, e) && !unreachable.marked(e.getUUID())).isEmpty())) {
			// An angry one teleported into reach while the body backed off: the fight takes it now.
			drawWalk.cancel(player);
			drawWalk = null;
			drawn = null;
			drawHoldUntilMs = -1L;
			return null;
		}
		if (drawWalk != null) {
			lastTargetMs = elapsed;
			long gameTick = player.level().getGameTime();
			if (lastDrawTick != Long.MIN_VALUE && EndermanHuntLeads.walkLeftUnticked(lastDrawTick, gameTick)) {
				// A shield guard or fire step held the body and the walk's input lease lapsed: plan the same back-off afresh.
				drawWalk.cancel(player);
				drawWalk = drawWalks.walk(drawGoal, now);
			}
			lastDrawTick = gameTick;
			TickResult walked = drawWalk.tick(player, now);
			if (walked.state() == State.RUNNING) return TickResult.running(progress(player));
			drawWalk.cancel(player);
			drawWalk = null;
			drawHoldUntilMs = elapsed + DRAW_HOLD_MS;
			holdAt = player.position();
			note("backed off for the angry enderman to come across: " + walked.reasonCode());
			return TickResult.running(progress(player));
		}
		if (drawn != null && elapsed < drawHoldUntilMs) {
			// Hold where the back-off ended until it comes within reach or moves (then the fight takes it), or the hold runs out.
			boolean hurtByAnother = player.getLastHurtByMob() != null && player.getLastHurtByMob() != drawn
					&& player.tickCount - player.getLastHurtByMobTimestamp() <= HURT_TURN_TICKS;
			boolean anotherAtIt = !player.level().getEntitiesOfClass(McCompat.ENDERMAN, player.getBoundingBox().inflate(ENDER_HOLD_RANGE),
					e -> e != drawn && e.isAlive() && !e.isDeadOrDying() && attacking(player, e)).isEmpty();
			if (drawn.isAlive() && !drawn.isDeadOrDying() && player.distanceTo(drawn) > ENDER_HOLD_RANGE && !hurtByAnother && !anotherAtIt
					&& drawn.position().distanceTo(drawnAt) < UnreachableTargets.MOVED && (holdAt == null || player.position().distanceTo(holdAt) < UnreachableTargets.MOVED)) {
				lastTargetMs = elapsed;
				if (look != null) { look.cancel(player); look = null; }
				ServerLookController.turnToward(player, legs(drawn));
				return TickResult.running(progress(player));
			}
			drawHoldUntilMs = -1L;
		}
		drawn = null;
		if (!mayStart || !choices.mayReposition() || roofed || drawOvers >= MAX_DRAW_OVERS) return null;
		for (Monster enderman : player.level().getEntitiesOfClass(McCompat.ENDERMAN, player.getBoundingBox().inflate(TELEPORT_RANGE),
				e -> e.isAlive() && !e.isDeadOrDying() && attacking(player, e))) {
			if (player.distanceTo(enderman) > TELEPORT_RANGE || !unreachable.marked(enderman.getUUID()) || !sensed(player, enderman)) continue;
			Vec3 away = new Vec3(player.getX() - enderman.getX(), 0.0D, player.getZ() - enderman.getZ());
			if (away.lengthSqr() < 1.0E-6) continue;
			Vec3 goal = new Vec3(enderman.getX(), player.getY(), enderman.getZ()).add(away.normalize().scale(DRAW_DISTANCE));
			if (look != null) { look.cancel(player); look = null; }
			if (walk != null) { walk.cancel(player); walk = null; }
			drawWalk = drawWalks.walk(goal, now);
			drawGoal = goal;
			lastDrawTick = Long.MIN_VALUE;
			drawn = enderman;
			drawnAt = enderman.position();
			drawOvers++;
			lastTargetMs = elapsed;
			note(String.format(Locale.ROOT, "angry %s %s out of reach %.1f blocks away: backing off to %s for it to teleport across", mobId,
					enderman.getUUID(), player.distanceTo(enderman), cell(goal)));
			return TickResult.running(progress(player));
		}
		return null;
	}

	private boolean passedOver(ServerPlayer player, LivingEntity entity) {
		return unreachable.passedOver(entity.getUUID(), entity.position(), player.position(),
				player.getLastHurtByMob() == entity ? player.getLastHurtByMobTimestamp() : Integer.MIN_VALUE);
	}

	/**
	 * fight_target's target gates (ServerActionExecutor.combatTarget) for every engagement and retarget: a living target,
	 * not a creative or spectator player, and the protection policy allows interacting with it.
	 */
	private boolean mayEngage(ServerPlayer player, LivingEntity target) {
		return engageable(target.isAlive() && !target.isDeadOrDying(),
				target instanceof ServerPlayer other && (other.isCreative() || other.isSpectator()),
				protection.mayInteractWithEntity(player, target));
	}

	static boolean engageable(boolean alive, boolean untouchablePlayer, boolean protectionAllows) {
		return alive && !untouchablePlayer && protectionAllows;
	}

	/** An engagement that ended for the body's own safety (death, health floor, new lava) ends the skill too; fire does not. */
	private static boolean stopsSkill(String code) {
		boolean stops = switch (code) {
			case "AGENT_DEAD", "LOW_HEALTH_BAILOUT", "IN_LAVA" -> true;
			default -> false;
		};
		return stops;
	}

	private boolean useBow(ServerPlayer player, LivingEntity target) {
		if (weapon == Weapon.SWORD || mob == McEntityTypes.ENDERMAN || bowSpent || !bowReady(player)) return false;
		if (weapon == Weapon.BOW) return true;
		// auto: a bow when the target is past melee reach and in clear sight, else the sword. Shield-first melee on
		// blazes was tried and dropped: fixture blaze3 reached 3 rods in 1/5 with 3 kills, against 2/5 and 19 kills here.
		double reach = player.entityInteractionRange();
		boolean inReach = target.getBoundingBox().distanceToSqr(player.getEyePosition()) <= reach * reach;
		if (inReach || !ObservationVisibility.frame(player.level(), player).hasLineOfSight(target)) return false;
		// Count mode wants the drop: a kill over a drop the body cannot walk to loses it (d41 blaze fixture r2: 13 kills,
		// 0 rods). As a player waits for the blaze to drift back over the floor, the sword holds the deck a moment instead.
		if (!dropReachable(player, target.position())) { bowSkipsOverDrop++; heldForFloor = true; return false; }
		return true;
	}

	/** How far below the feet a drop may land and still be walked to (a drop of three costs no health). */
	static final int DROP_REACH_BELOW = 3;
	/** The short sword hold while a target hovers over a drop, before the bow is weighed again. */
	static final long FLOOR_HOLD_MS = 4_000L;

	/**
	 * Whether an item dropped at {@code at} would land on ground and not be lost: straight down to the first block the body
	 * has seen with a top to stand on, no lower than {@link #DROP_REACH_BELOW} under the feet. Higher landings count (a
	 * ledge or stair the route may climb; the d41 floor fixture's rods land 2-3 blocks up). Lava or fluid first, or seen
	 * open air all the way past that depth, is no landing (the void and the lava sea under fortress bridges). A column the
	 * body has not seen all of is given the benefit of the doubt: holding the bow for unseen ground cut floor-fixture kills
	 * from 30 to 10 in five trials (91 shots held).
	 */
	static boolean dropReachable(ServerPlayer player, Vec3 at) {
		var seen = dev.agaminggod.mineagen.server.perception.SeenTerrain.of(player);
		int feet = Mth.floor(player.getY() + 1.0E-3D);
		int x = Mth.floor(at.x), z = Mth.floor(at.z);
		boolean unseen = false;
		for (int y = Mth.floor(at.y); y >= feet - DROP_REACH_BELOW - 1; y--) {
			var state = seen.known(x, y, z);
			if (state == null) { unseen = true; continue; }
			if (!state.getFluidState().isEmpty()) return false;
			BlockPos pos = new BlockPos(x, y, z);
			if (state.getCollisionShape(player.level(), pos).isEmpty()) continue;
			int landing = y + 1;
			return landing >= feet - DROP_REACH_BELOW;
		}
		return unseen;
	}

	/** The nearest seen living target of the mob type inside the area; one already fighting this body comes first. */
	private LivingEntity nextTarget(ServerPlayer player, long elapsed) {
		excluded.values().removeIf(until -> until <= elapsed);
		if (firstTarget != null) {
			LivingEntity first = firstTarget;
			if (!first.isAlive() || first.isDeadOrDying()) firstTarget = null;
			else if (!mayEngage(player, first)) firstTarget = null;
			else if ((!excluded.containsKey(first.getUUID()) || attacking(player, first)) && sensed(player, first) && !passedOver(player, first)) return first;
		}
		List<LivingEntity> candidates = candidates(player);
		if (choices.targetPolicy() != CombatPlanning.TargetPolicy.NAMED) {
			// The model's policy picks among the attackers first; with none attacking, the nearest of the mob type starts the next fight.
			int index = CombatPlanning.policyRetarget(choices.targetPolicy(), null, policyCandidates(player, candidates), 0);
			if (index >= 0) return candidates.get(index);
		}
		LivingEntity best = null;
		double bestScore = Double.MAX_VALUE;
		for (LivingEntity entity : candidates) {
			double score = entity.distanceToSqr(player);
			if (entity instanceof Mob hostile && hostile.getTarget() == player) score -= 10_000.0D;
			if (score < bestScore) { bestScore = score; best = entity; }
		}
		return best;
	}

	/**
	 * Who the engine may fight next: seen living mobs of the type inside the area (one attacking the body from past its
	 * edge too), and, on the model's follow-through opt-in (continueWithAttackers or a targetPolicy), other kinds attacking
	 * the body within fight_target's threat range. Players only with includePlayers. fight_target's gates apply to all.
	 */
	private List<LivingEntity> candidates(ServerPlayer player) {
		List<LivingEntity> out = new ArrayList<>();
		// The area, and the ground round the body: a walk can leave the area, and an attacker there is fought back too.
		AABB area = new AABB(center, center).inflate(radius).minmax(player.getBoundingBox().inflate(CombatPlanning.THREAT_RANGE));
		for (LivingEntity entity : player.level().getEntitiesOfClass(LivingEntity.class, area, e -> e.getType() == mob && e != player && e.isAlive() && !e.isDeadOrDying())) {
			boolean attacker = attacking(player, entity);
			if (!choices.candidate(true, attacker, entity instanceof net.minecraft.world.entity.player.Player)) continue;
			if (excluded.containsKey(entity.getUUID()) && !attacker) continue;
			if (entity.position().distanceTo(center) > radius && !attacker) continue;
			if (!sensed(player, entity) || !mayEngage(player, entity) || passedOver(player, entity)) continue;
			out.add(entity);
		}
		if (!choices.followThrough()) return out;
		for (LivingEntity entity : player.level().getEntitiesOfClass(LivingEntity.class, player.getBoundingBox().inflate(CombatPlanning.THREAT_RANGE),
				e -> e.getType() != mob && e != player && e.isAlive() && !e.isDeadOrDying())) {
			boolean attacker = attacking(player, entity) || entity instanceof ServerPlayer && player.getLastHurtByMob() == entity;
			if (!choices.candidate(false, attacker, entity instanceof net.minecraft.world.entity.player.Player)
					|| !followable(false, entity instanceof net.minecraft.world.entity.monster.Creeper)) continue;
			if (player.distanceTo(entity) > CombatPlanning.THREAT_RANGE || !sensed(player, entity) || !mayEngage(player, entity) || passedOver(player, entity)) continue;
			out.add(entity);
		}
		return out;
	}

	/**
	 * Creepers are fought only when the model named the creeper kind (the call's mob): follow-through, policy switches, the
	 * sword turn and every fallback pick among the other kinds pass them over, as fight_target's follow-through does.
	 */
	static boolean followable(boolean ofMobType, boolean creeper) {
		return ofMobType || !creeper;
	}

	private static List<CombatPlanning.PolicyCandidate> policyCandidates(ServerPlayer player, List<LivingEntity> entities) {
		List<CombatPlanning.PolicyCandidate> out = new ArrayList<>(entities.size());
		for (LivingEntity entity : entities)
			out.add(new CombatPlanning.PolicyCandidate(player.distanceTo(entity), dev.agaminggod.mineagen.server.perception.RiskAssessment.assess(player, entity).risk(),
					attacking(player, entity) || player.getLastHurtByMob() == entity, entity instanceof net.minecraft.world.entity.monster.Creeper));
		return out;
	}

	/**
	 * Twice a second during an engagement under the model's targetPolicy: the attacker CombatPlanning.policyRetarget
	 * switches to (dwell 1.5 s on a target, clear margins), or null to stay on the current target.
	 */
	private LivingEntity policySwitch(ServerPlayer player, long gameTick) {
		if (choices.targetPolicy() == CombatPlanning.TargetPolicy.NAMED) return null;
		if (!current.getUUID().equals(dwellTarget)) { dwellTarget = current.getUUID(); dwellSinceTick = gameTick; }
		if (--policyCountdown > 0) return null;
		policyCountdown = CombatPlanning.POLICY_INTERVAL_TICKS;
		List<LivingEntity> others = candidates(player);
		others.remove(current);
		if (others.isEmpty()) return null;
		CombatPlanning.PolicyCandidate now = new CombatPlanning.PolicyCandidate(player.distanceTo(current),
				dev.agaminggod.mineagen.server.perception.RiskAssessment.assess(player, current).risk(), true, current instanceof net.minecraft.world.entity.monster.Creeper);
		int index = CombatPlanning.policyRetarget(choices.targetPolicy(), now, policyCandidates(player, others), (int) Math.min(Integer.MAX_VALUE, gameTick - dwellSinceTick));
		return index < 0 ? null : others.get(index);
	}

	/**
	 * The shield arm and fire footwork, as a player plays blazes: the engagement is put down (its target fought first
	 * again after), the shield is raised toward the line the shot flies in on, and in a fire block the body walks to the
	 * nearest seen exit, shield still up. Vanilla decides what the shield blocks (activation delay, front arc).
	 */
	private TickResult guard(ServerPlayer player, InteractionHand hand, boolean shielding, boolean fireContact, long elapsed) {
		if (fireContact && !HazardExits.fireResistant(player) && !choices.mayMove())
			// Getting off fire takes movement the model ruled out (pursue:false): hand back rather than step or pillar.
			return stop(player, TickResult.failed("ON_FIRE", "In fire with pursue:false: the body stays in place, so the fight handed back instead of stepping off the fire",
					progress(player)));
		if (melee != null || volley != null) {
			if (current != null && current.isAlive()) firstTarget = current;
			if (melee != null) melee.cancel(player);
			if (volley != null) { volley.cancel("shield raised"); volley.cleanup(); }
			melee = null;
			volley = null;
			current = null;
		}
		if (step != null) { step.cancel(player); step = null; }
		if (walk != null) { walk.cancel(player); walk = null; }
		if (look != null) { look.cancel(player); look = null; }
		if (collector != null && !roof) { collector.cancel(player); collector = null; dropLookUntilMs = elapsed + DROP_LOOK_MS; }
		if (clearCollector != null) { clearCollector.cancel(player); clearCollector = null; clearPicked += Math.max(0, count(player, untilItem) - heldBeforeClear); clearBackUnderFire++; note("collect when clear stopped by a shot; walking back after the guard"); }
		// The walk back is planned again after the guard (two input leases at once revoke the walk's).
		if (clearWalk != null) { clearWalk.cancel(player); clearWalk = null; }
		// A shot pauses a ledge trip's walk (the shield turns to it); fire underfoot ends the trip.
		if (ledge != null && fireContact) { ledge.cancel(player); ledge = null; note("ledge trip stopped by fire underfoot"); }
		// Its walk is put down while the shield is up (an unticked walk's navigation lease expires in 40 ticks); the trip walks on afresh after.
		else if (ledge != null) ledge.suspend(player);
		if (shielding) {
			int wear = player.getItemInHand(hand).getDamageValue();
			if (!guardHeld) guards++;
			else if (shieldWear >= 0 && wear > shieldWear) shieldBlocks++;
			shieldWear = wear;
		}
		guardHeld = shielding;
		if (fireContact && !inFire) fireSteps++;
		inFire = fireContact;
		Vec3 exit = fireContact ? fireExit(player) : null;
		Vec3 face = shielding ? shotFrom : exit != null ? new Vec3(exit.x, player.getEyeY(), exit.z) : null;
		float yaw = player.getYRot();
		float pitch = player.getXRot();
		if (face != null) {
			Vec3 delta = face.subtract(player.getEyePosition());
			double flat = Math.sqrt(delta.x * delta.x + delta.z * delta.z);
			yaw = AgentInputStates.turnYaw(yaw, Mth.wrapDegrees((float) Math.toDegrees(Math.atan2(-delta.x, delta.z))));
			pitch = AgentInputStates.turnPitch(pitch, Mth.clamp((float) -Math.toDegrees(Math.atan2(delta.y, flat)), -90.0F, 90.0F));
		}
		float forward = 0.0F;
		float strafe = 0.0F;
		boolean punch = false;
		fireContactTicks = fireContact ? fireContactTicks + 1 : 0;
		BlockPos fire = fireContact && (exit == null || fireContactTicks > FIRE_STEP_TICKS) && !shielding ? HazardExits.fireTouched(player) : null;
		if (fire != null) {
			exit = null;
			// No seen way off the fire, or stepping off has not worked (a one-cell shelter lit through its window): punch
			// the flame out, as a player does.
			Vec3 delta = HazardExits.fireAim(fire).subtract(player.getEyePosition());
			double flat = Math.sqrt(delta.x * delta.x + delta.z * delta.z);
			yaw = AgentInputStates.turnYaw(yaw, Mth.wrapDegrees((float) Math.toDegrees(Math.atan2(-delta.x, delta.z))));
			pitch = AgentInputStates.turnPitch(pitch, Mth.clamp((float) -Math.toDegrees(Math.atan2(delta.y, flat)), -90.0F, 90.0F));
			punch = HazardExits.viewHits(player, fire) && !player.isUsingItem();
			if (punch) firePunches++;
		}
		if (exit != null) {
			float[] keys = BrinkGuard.keysToward(yaw, exit.x - player.getX(), exit.z - player.getZ());
			forward = keys[0];
			strafe = keys[1];
		}
		applyGuard(player, new AgentInputState(forward, strafe, false, choices.sneak(), false, punch, shielding, yaw, pitch,
				player.getInventory().getSelectedSlot(), shielding ? hand : InteractionHand.MAIN_HAND));
		lastTargetMs = elapsed;
		return TickResult.running(progress(player));
	}

	/**
	 * A kill whose drop was not seen to fall (a bow kill out at range): turn toward where the target died, as a player
	 * looks for the rod, and walk to any untilItem drop now seen within 4 blocks of it by pick_up_item's route. Null when
	 * nothing is left to do.
	 */
	private TickResult tickDropLook(ServerPlayer player, long now, long elapsed) {
		if (collector != null) {
			String done = collector.tick(player, now);
			if (done == null) { lastTargetMs = elapsed; return TickResult.running(progress(player)); }
			collector = null;
			note("collect after look: " + done);
			return null;
		}
		if (dropLookUntilMs < 0L || lastKillAt == null) return null;
		List<UUID> seen = new ArrayList<>();
		for (ItemEntity item : player.level().getEntitiesOfClass(ItemEntity.class, new AABB(lastKillAt, lastKillAt).inflate(4.0D),
				e -> e.isAlive() && e.getItem().is(untilItem)))
			if (ObservationVisibility.canSeeEntity(player, item)) seen.add(item.getUUID());
		if (!seen.isEmpty()) {
			dropLookUntilMs = -1L;
			dropsFound++;
			if (look != null) { look.cancel(player); look = null; }
			collector = countCollector(seen, now);
			lastTargetMs = elapsed;
			return TickResult.running(progress(player));
		}
		if (elapsed >= dropLookUntilMs) {
			dropLookUntilMs = -1L;
			if ((collect || collectWhenClear) && lastKillAt != null) unseenKills.add(lastKillAt);
			return null;
		}
		ServerLookController.turnToward(player, lastKillAt);
		lastTargetMs = elapsed;
		return TickResult.running(progress(player));
	}

	/**
	 * Low on health in a blaze fight (at most {@link #RECOVER_MARGIN} above the model's fleeAtHealth) with food for
	 * natural regeneration: as a player backs off to heal, the body stops shooting, walks to the seen cell within
	 * {@link #RECOVER_RADIUS} blocks that the fewest seen blazes have a line to, and holds the shield toward the nearest
	 * one, swinging only at a blaze that comes into sword reach, until health is back to {@link #RECOVER_DONE} (or
	 * {@link #RECOVER_MS} pass). d41 fixtures: every platform and floor death came after the fight ran on to the
	 * health floor and the body stood in the open. Null when not recovering.
	 */
	private TickResult tickRecover(ServerPlayer player, long now, long elapsed) {
		float health = player.getHealth();
		int food = blazeSurvival() ? ServerSpawnerHoldController.foodSlot(player) : -1;
		boolean hungry = player.getFoodData().getFoodLevel() < 18;
		if (recoverSinceMs < 0L) {
			boolean low = health <= fleeAtHealth + RECOVER_MARGIN && health < RECOVER_DONE;
			if (!low || hungry && food < 0 || !(player.getOffhandItem().getItem() instanceof ShieldItem)
					|| elapsed - recoverEndedMs < RECOVER_GAP_MS) return null;
			recoverSinceMs = elapsed;
			recovers++;
			recoverGoal = null;
			recoverLooks = 0;
			recoverLookUntilMs = -1L;
			if (melee != null) melee.cancel(player);
			if (volley != null) { volley.cancel("backing off to heal"); volley.cleanup(); }
			if (melee != null || volley != null) { if (current != null && current.isAlive()) firstTarget = current; current = null; }
			melee = null;
			volley = null;
			if (ledge != null) { ledge.cancel(player); ledge = null; }
			if (look != null) { look.cancel(player); look = null; }
			if (clearCollector != null) { clearCollector.cancel(player); clearCollector = null; }
			if (clearWalk != null) { clearWalk.cancel(player); clearWalk = null; }
			clearReturn = null;
			// Walks left unticked through the back-off would lose their input lease (2 s): end them here.
			if (collector != null) { collector.cancel(player); collector = null; }
			if (walk != null) { walk.cancel(player); walk = null; }
			note(String.format(Locale.ROOT, "health %.1f: backing off to heal", health));
		}
		if (health >= RECOVER_DONE || elapsed - recoverSinceMs >= RECOVER_MS || hungry && food < 0) {
			recoverMs += elapsed - recoverSinceMs;
			recoverSinceMs = -1L;
			recoverEndedMs = elapsed;
			if (step != null) { step.cancel(player); step = null; }
			guardInput.release();
			note(String.format(Locale.ROOT, "healed to %.1f", health));
			return null;
		}
		if (blazeSurvival() && guardHeld) releaseGuard();
		lastTargetMs = elapsed;
		if (melee != null) {
			// A blaze that came into sword reach is fought from where the body stands.
			String end = tickEngagement(player, now);
			if (end == null || finished == null) return finished != null ? finished : TickResult.running(progress(player));
			return finished;
		}
		LivingEntity close = attackerInReach(player);
		if (!blazeSurvival() && close != null) return recoverDefend(player, close, elapsed, now);
		List<LivingEntity> shooters = new ArrayList<>();
		for (LivingEntity entity : player.level().getEntitiesOfClass(LivingEntity.class, player.getBoundingBox().inflate(radius),
				e -> e.getType() == mob && e.isAlive() && !e.isDeadOrDying()))
			if (ObservationVisibility.canSeeEntity(player, entity)) shooters.add(entity);
		// pursue:false: the body heals where it stands, shield up.
		if (recoverGoal == null && choices.mayReposition() && !shooters.isEmpty() && exposure(player, shooters, player.position()) > 0) {
			var seen = dev.agaminggod.mineagen.server.perception.SeenTerrain.of(player);
			BlockPos here = player.blockPosition();
			double best = exposure(player, shooters, player.position()) * 10.0D;
			for (int dx = -RECOVER_RADIUS; dx <= RECOVER_RADIUS; dx++) for (int dz = -RECOVER_RADIUS; dz <= RECOVER_RADIUS; dz++) for (int dy = -1; dy <= 1; dy++) {
				BlockPos cell = here.offset(dx, dy, dz);
				if (cell.equals(here) || !standable(player, seen, cell)) continue;
				double score = exposure(player, shooters, Vec3.atBottomCenterOf(cell)) * 10.0D + Math.sqrt(dx * dx + dy * dy + dz * dz) * 0.5D;
				if (score < best) { best = score; recoverGoal = Vec3.atBottomCenterOf(cell); }
			}
			if (recoverGoal == null && recoverLooks < 2) {
				// Nothing better among the cells it has seen: look behind, as a player backing off does, then weigh again.
				recoverLooks++;
				recoverLookUntilMs = elapsed + 700L;
				recoverLookYaw = player.getYRot() + 180.0F;
			}
			if (recoverGoal == null) recoverGoal = player.position();
			if (recoverNotes++ < 3) note(String.format(Locale.ROOT, "cover: %d of %d seen blazes see %s; %s", exposure(player, shooters, player.position()), shooters.size(),
					here.toShortString(), recoverGoal.equals(player.position()) ? "no seen cell within " + RECOVER_RADIUS + " blocks is better" : "to " + cell(recoverGoal)));
		}
		if (recoverGoal != null && player.position().distanceTo(recoverGoal) > 0.4D) {
			if (step == null || !recoverGoal.equals(stepGoal)) {
				if (step != null) step.cancel(player);
				step = new ServerNavigationController(recoverGoal, 0.4D, !blazeSurvival(), now, 8_000L, false).crouched(blazeSurvival() || choices.sneak());
				stepGoal = recoverGoal;
			}
			guardInput.release();
			TickResult walked = tickStep(player, now);
			if (walked.state() == State.RUNNING) return TickResult.running(progress(player));
			step.cancel(player);
			step = null;
			if (walked.state() == State.SUCCEEDED) recoverMoves++;
			recoverGoal = player.position();
		}
		if (recoverLookUntilMs > elapsed) {
			applyGuard(player, new AgentInputState(0.0F, 0.0F, false, choices.sneak(), false, false, false,
					AgentInputStates.turnYaw(player.getYRot(), Mth.wrapDegrees(recoverLookYaw)), AgentInputStates.turnPitch(player.getXRot(), 15.0F),
					player.getInventory().getSelectedSlot(), InteractionHand.MAIN_HAND));
			return TickResult.running(progress(player));
		}
		if (recoverLookUntilMs >= 0L) {
			recoverLookUntilMs = -1L;
			recoverGoal = null;
			return TickResult.running(progress(player));
		}
		if (close != null) return recoverDefend(player, close, elapsed, now);
		if (blazeSurvival() && shooters.isEmpty() && food >= 0 && player.getFoodData().getFoodLevel() < 20
				&& ReflexSensors.blockableShot(player, 1.5D) == null) {
			applyGuard(player, new AgentInputState(0.0F, 0.0F, false, choices.sneak(), false, false, true,
					player.getYRot(), player.getXRot(), food, InteractionHand.MAIN_HAND));
			return TickResult.running(progress(player));
		}
		// Shield toward the nearest seen blaze; the shot guard above turns it to a fireball on its way.
		LivingEntity nearest = null;
		for (LivingEntity shooter : shooters) if (nearest == null || shooter.distanceToSqr(player) < nearest.distanceToSqr(player)) nearest = shooter;
		float yaw = player.getYRot(), pitch = player.getXRot();
		if (nearest != null) {
			Vec3 delta = nearest.getEyePosition().subtract(player.getEyePosition());
			double flat = Math.sqrt(delta.x * delta.x + delta.z * delta.z);
			yaw = AgentInputStates.turnYaw(yaw, Mth.wrapDegrees((float) Math.toDegrees(Math.atan2(-delta.x, delta.z))));
			pitch = AgentInputStates.turnPitch(pitch, Mth.clamp((float) -Math.toDegrees(Math.atan2(delta.y, flat)), -90.0F, 90.0F));
		}
		applyGuard(player, new AgentInputState(0.0F, 0.0F, false, choices.sneak(), false, false, nearest != null, yaw, pitch,
				player.getInventory().getSelectedSlot(), InteractionHand.OFF_HAND));
		return TickResult.running(progress(player));
	}

	private TickResult recoverDefend(ServerPlayer player, LivingEntity close, long elapsed, long now) {
		if (step != null) { step.cancel(player); step = null; }
		guardInput.release();
		engageMelee(player, close, elapsed, now);
		return TickResult.running(progress(player));
	}

	/**
	 * A seen blaze in line of sight that has glowed charged long enough that its volley is due (vanilla BlazeAttackGoal:
	 * 3 s charging, then three fireballs 0.3 s apart). A player sees the glow and raises the shield toward it before the
	 * shots: at 2-5 blocks a fireball lands faster than a shield raised on sight of it blocks (5 ticks). Null when none.
	 */
	private LivingEntity chargedBlazeDue(ServerPlayer player, long gameTick) {
		LivingEntity due = null;
		java.util.Set<UUID> charged = new java.util.HashSet<>();
		for (LivingEntity blaze : player.level().getEntitiesOfClass(LivingEntity.class, player.getBoundingBox().inflate(CHARGE_RANGE),
				e -> e.getType() == McEntityTypes.BLAZE && e.isAlive() && !e.isDeadOrDying() && e.isOnFire())) {
			if (!ObservationVisibility.canSeeEntity(player, blaze)) continue;
			charged.add(blaze.getUUID());
			long since = chargedSince.computeIfAbsent(blaze.getUUID(), id -> gameTick);
			long age = gameTick - since;
			if (age >= CHARGE_DUE_TICKS && age <= CHARGE_DUE_TICKS + CHARGE_HOLD_TICKS
					&& (due == null || blaze.distanceToSqr(player) < due.distanceToSqr(player))) due = blaze;
		}
		chargedSince.keySet().retainAll(charged);
		return due;
	}

	/** Enderman hunts roam: open ground (no roof), no model spot to hold. */
	private boolean roams() {
		return roams(mob, roof, spot);
	}

	/** An enderman hunt on open ground with no spot roams: it walks on to remembered sightings between kills. */
	static boolean roams(EntityType<?> mob, boolean roof, Vec3 spot) {
		return mob == McEntityTypes.ENDERMAN && !roof && spot == null;
	}

	/**
	 * Whether a hunt keeps the 30 s no-target wait after a kill instead of ending once a look around finds the area clear
	 * ({@link AreaCleared}): blazes (spawners keep making more), roof:true (the doorway is the only view) and a roaming
	 * enderman hunt (it finds them one at a time).
	 */
	static boolean waitsForMore(EntityType<?> mob, boolean roof, Vec3 spot) {
		return mob == McEntityTypes.BLAZE || roof || roams(mob, roof, spot);
	}

	/** Endermen the body sees now (its view cone and a clear line, out to SIGHT_RANGE) are remembered where they stand. */
	private void rememberSightings(ServerPlayer player, long elapsed) {
		if (leads == null) leads = new EndermanHuntLeads(center, radius, SIGHTING_MS);
		for (Monster seen : player.level().getEntitiesOfClass(McCompat.ENDERMAN, player.getBoundingBox().inflate(SIGHT_RANGE),
				e -> e.isAlive() && !e.isDeadOrDying()))
			if (player.distanceTo(seen) <= SIGHT_RANGE && ObservationVisibility.canSeeEntity(player, seen))
				leads.saw(seen.getUUID(), seen.position(), elapsed);
	}

	/**
	 * No enderman sensed in the area: walk to the nearest remembered sighting inside the area, as a player heads for the
	 * last enderman they saw. The walk is lava-aware navigation; the next tick that senses an enderman ends it. Only a
	 * walk in progress counts as activity for NO_TARGET_SEEN; a failed one does not, and an enderman with no seen route
	 * (or two spent walks) is left for the rest of the skill (EndermanHuntLeads). Null when there is no sighting to walk to.
	 */
	private TickResult tickHunt(ServerPlayer player, long elapsed, long now) {
		if (leads == null) return null;
		if (hunt == null) {
			EndermanHuntLeads.Lead lead = leads.next(player.position(), elapsed, HUNT_ARRIVE,
					id -> excluded.containsKey(id) || staredOut.contains(id) || unreachable.skipsSighting(id, player.position()));
			if (lead == null) return null;
			if (look != null) { look.cancel(player); look = null; }
			huntId = lead.id();
			huntAt = lead.at();
			hunt = new ServerNavigationController(lead.at(), HUNT_ARRIVE, false, now, HUNT_WALK_MS, true);
		} else if (EndermanHuntLeads.walkLeftUnticked(lastHuntTick, player.level().getGameTime())) {
			// A collect trip, ledge trip or shield guard held the body and the walk's input lease lapsed after 2 s: plan the
			// same walk afresh, as LedgeFetch does (a stale lease throws on its next key press and ends the skill).
			hunt.cancel(player);
			hunt = new ServerNavigationController(huntAt, HUNT_ARRIVE, false, now, HUNT_WALK_MS, true);
		}
		lastHuntTick = player.level().getGameTime();
		TickResult result = hunt.tick(player, now);
		if (result.state() == State.RUNNING) {
			lastTargetMs = elapsed;
			return TickResult.running(progress(player));
		}
		hunt.cancel(player);
		hunt = null;
		boolean arrived = result.state() == State.SUCCEEDED;
		leads.walkEnded(huntId, arrived, result.reasonCode());
		if (!arrived) note("walk to an enderman last seen in the area " + result.reasonCode());
		return TickResult.running(progress(player));
	}

	private KillDropCollector countCollector(List<UUID> drops, long now) {
		KillDropCollector pickup = new KillDropCollector(drops, protection::mayTakeEntity, now).crouched(choices.sneak()).makingRoom(protection::mayDropItem);
		return choices.mayMove() && !choices.sneak() ? pickup.buildingRoutes(this::mayModify, fleeAtHealth) : pickup;
	}

	/** Counted-item drops the body sees now are remembered where they lie (a landed rod it walks past or looks at). */
	private void rememberSeenDrops(ServerPlayer player) {
		for (ItemEntity item : player.level().getEntitiesOfClass(ItemEntity.class, player.getBoundingBox().inflate(radius),
				e -> e.isAlive() && e.getItem().is(untilItem)))
			if (ObservationVisibility.canSeeEntity(player, item)) dev.agaminggod.mineagen.server.perception.ObservedDrops.remember(player, item);
	}

	/**
	 * Between engagements, with health to spare: a counted-item drop the body saw fall since the fight began and that
	 * landed on a ledge 1-3 blocks above its feet is fetched ({@link LedgeFetch}), once per drop, then the body walks
	 * back to the fighting spot. Null when there is no such trip to run.
	 */
	private TickResult tickLedge(ServerPlayer player, long now, long elapsed) {
		if (ledge != null) {
			ledgeTick = player.level().getGameTime();
			String done = ledge.tick(player, now);
			lastTargetMs = elapsed;
			if (done == null) return TickResult.running(progress(player));
			String failure = ledge.failureCode();
			ledge = null;
			if (failure != null) return stop(player, TickResult.failed(failure, done + "; the fight handed back instead of releasing sneak", progress(player)));
			ledgeRods += Math.max(0, count(player, untilItem) - heldBeforeLedge);
			note("ledge: " + done);
			String outcome = done.substring(done.indexOf(": ") + 2).replaceAll("\\d+(\\.\\d+)?,\\s?-?\\d+(,\\s?-?\\d+)?", "#").replaceAll("\\d+", "#");
			ledgeOutcomes.merge(outcome.length() > 90 ? outcome.substring(0, 90) : outcome, 1, Integer::sum);
			return TickResult.running(progress(player));
		}
		if (player.getHealth() < Math.max(10.0F, fleeAtHealth + 4.0F) || player.isOnFire()) {
			ledgeLowHealth++;
			return null;
		}
		Vec3 back = spot != null ? spot : center;
		for (UUID id : dev.agaminggod.mineagen.server.perception.ObservedDrops.remembered(player)) {
			if (ledgeTried.contains(id)) continue;
			var drop = dev.agaminggod.mineagen.server.perception.ObservedDrops.recall(player, id);
			if (drop == null || !wantsDrop(drop.item())) continue;
			if (!(((net.minecraft.server.level.ServerLevel) player.level()).getEntity(id) instanceof ItemEntity item) || !item.isAlive()) continue;
			LedgeFetch trip = LedgeFetch.plan(player, id, untilItem, back, this::mayModify, count(player, untilItem), now);
			if (trip == null) {
				if (LedgeFetch.waiting) continue;
				ledgeTried.add(id);
				if (ledgeRefused.add(id)) {
					note("ledge: no trip for drop " + id + ": " + LedgeFetch.refusal);
					ledgeRefusals.merge(LedgeFetch.refusal.replaceAll(" (under|at|\\().*", ""), 1, Integer::sum);
				}
				continue;
			}
			ledgeTried.add(id);
			return startLedge(player, trip, elapsed);
		}
		if (unseenKills.size() >= LEDGE_UNSEEN_KILLS) {
			Vec3 at = unseenKills.get(unseenKills.size() - 1);
			LedgeFetch trip = LedgeFetch.plan(player, null, at, untilItem, back, this::mayModify, count(player, untilItem), now);
			if (trip == null && LedgeFetch.waiting) return null;
			if (trip == null) {
				// Not over a ledge (the floor's own drops are looked for after each kill): forget the oldest.
				unseenKills.remove(unseenKills.size() - 1);
				return null;
			}
			unseenKills.clear();
			return startLedge(player, trip, elapsed);
		}
		return null;
	}

	/** The nearest hostile that keeps a collect:false body from walking out for drops (checked once a tick), or null. */
	private String blockerNow(ServerPlayer player) {
		long tick = player.level().getGameTime();
		if (tick != clearCheckedTick) {
			clearCheckedTick = tick;
			clearBlockerNow = KillDropCollector.hostileNear(player);
		}
		return clearBlockerNow;
	}

	/** Whether drops may be walked to now: always with collect (default true); with collect:false, once the area is clear. */
	private boolean collectingNow(ServerPlayer player) {
		return choices.mayMove() && (collect || collectWhenClear && blockerNow(player) == null);
	}

	/**
	 * collect:false between engagements: once no hostile is within {@link KillDropCollector#CLEAR_RANGE} blocks, walk to
	 * the counted drops seen lying on the body's floor inside the area (by pick_up_item's route; ones on a ledge above are
	 * the ledge trip's), then back to where the body stood. A hostile coming near, or a shot, stops the trip and the fight
	 * goes on from there. Null when there is nothing to do.
	 */
	private TickResult tickClear(ServerPlayer player, long now, long elapsed) {
		clearDropsWaiting = false;
		if (clearCollector != null) {
			String blocker = blockerNow(player);
			if (blocker != null) {
				// The body goes back to where the model put it (often a shelter) rather than fighting from the drop spot.
				clearCollector.cancel(player);
				clearCollector = null;
				clearPicked += Math.max(0, count(player, untilItem) - heldBeforeClear);
				clearBackUnderFire++;
				note("collect when clear stopped: " + blocker + "; walking back");
			}
		}
		if (clearCollector != null) {
			String done = clearCollector.tick(player, now);
			lastTargetMs = elapsed;
			if (done == null) return TickResult.running(progress(player));
			clearCollector = null;
			clearPicked += Math.max(0, count(player, untilItem) - heldBeforeClear);
			note("collect when clear: " + done);
		}
		if (clearReturn != null) {
			if (player.position().distanceTo(clearReturn) <= 0.6D) {
				if (clearWalk != null) { clearWalk.cancel(player); clearWalk = null; }
				clearReturn = null;
				return null;
			}
			if (clearWalk == null) clearWalk = new ServerNavigationController(clearReturn, 0.4D, false, now, 10_000L, false);
			TickResult walked = clearWalk.tick(player, now);
			lastTargetMs = elapsed;
			if (walked.state() == State.RUNNING) return TickResult.running(progress(player));
			clearWalk.cancel(player);
			clearWalk = null;
			if (walked.state() != State.SUCCEEDED) {
				clearBackFailed = walked.reasonCode();
				note("walk back after collecting " + walked.reasonCode());
			}
			clearReturn = null;
			return TickResult.running(progress(player));
		}
		List<UUID> drops = new ArrayList<>();
		var level = (net.minecraft.server.level.ServerLevel) player.level();
		for (UUID id : dev.agaminggod.mineagen.server.perception.ObservedDrops.remembered(player)) {
			if (clearTried.contains(id)) continue;
			var drop = dev.agaminggod.mineagen.server.perception.ObservedDrops.recall(player, id);
			if (drop == null || !wantsDrop(drop.item())) continue;
			if (!(level.getEntity(id) instanceof ItemEntity item) || !item.isAlive() || item.position().distanceTo(center) > radius) continue;
			if (item.onGround() && item.getY() > player.getY() + 0.6D) continue;
			drops.add(id);
		}
		if (drops.isEmpty()) return null;
		String blocker = blockerNow(player);
		if (blocker != null) {
			clearWaitTicks++;
			clearBlocker = blocker;
			clearDropsWaiting = true;
			return null;
		}
		clearTried.addAll(drops);
		clearReturn = player.position();
		heldBeforeClear = count(player, untilItem);
		clearCollector = countCollector(drops, now);
		clearTrips++;
		if (look != null) { look.cancel(player); look = null; }
		note("collect when clear: " + drops.size() + " " + untilItemId + " drop(s) seen, no hostile within " + (int) KillDropCollector.CLEAR_RANGE + " blocks");
		lastTargetMs = elapsed;
		return TickResult.running(progress(player));
	}

	/** The collect:false line of the result: what waited, what was walked out for, and seen drops still lying in the area. */
	private String clearReport(ServerPlayer player) {
		int lying = 0;
		var level = (net.minecraft.server.level.ServerLevel) player.level();
		for (UUID id : dev.agaminggod.mineagen.server.perception.ObservedDrops.remembered(player)) {
			var drop = dev.agaminggod.mineagen.server.perception.ObservedDrops.recall(player, id);
			if (drop != null && wantsDrop(drop.item()) && level.getEntity(id) instanceof ItemEntity item && item.isAlive()
					&& item.position().distanceTo(center) <= radius) lying++;
		}
		return String.format(Locale.ROOT, "; collect:false: drops waited %.1f s while a hostile was within %d blocks%s, %d trip%s out once clear%s%s, %d picked up, %d seen %s still lying in the area",
				clearWaitTicks / 20.0D, (int) KillDropCollector.CLEAR_RANGE, clearBlocker == null ? "" : " (last " + clearBlocker + ")", clearTrips, clearTrips == 1 ? "" : "s",
				clearBackUnderFire == 0 ? "" : " (" + clearBackUnderFire + " walked back under fire)",
				clearBackFailed == null ? "" : " (last walk back failed: " + clearBackFailed + ")",
				clearPicked, lying, untilItemId);
	}

	private TickResult startLedge(ServerPlayer player, LedgeFetch trip, long elapsed) {
		ledge = trip.crouched(choices.sneak());
		ledgeTick = player.level().getGameTime();
		ledgeTrips++;
		heldBeforeLedge = count(player, untilItem);
		if (look != null) { look.cancel(player); look = null; }
		note("ledge trip: " + trip.describe());
		lastTargetMs = elapsed;
		return TickResult.running(progress(player));
	}

	private boolean mayModify(ServerPlayer body, BlockPos pos) {
		return protection.mayModifyBlock(body, (net.minecraft.server.level.ServerLevel) body.level(), pos);
	}

	private void releaseGuard() {
		releaseGuard(false);
	}

	private void releaseGuard(boolean terminal) {
		// Backing off to heal holds the same lease for its raised shield: releasing it each tick would restart the raise
		// (a vanilla shield blocks only 5 ticks after it goes up). The call's end releases it always.
		if (!holdsGuardLease(terminal, recoverSinceMs >= 0L, guardHeld, inFire)) guardInput.release();
		guardHeld = false;
		inFire = false;
		fireExit = null;
		fireContactTicks = 0;
	}

	private TickResult tickStep(ServerPlayer player, long now) {
		stepTick = player.level().getGameTime();
		return step.tick(player, now);
	}

	/**
	 * A short walk no branch ticked for a second is put down before its navigation lease expires (40 idle ticks,
	 * LeasedServerInputController.LEASE_TIMEOUT_TICKS); a later tick on an expired lease threw "input lease is no
	 * longer active" once cover selection ran (review-3 floor fixture).
	 */
	static boolean stepIdle(long gameTick, long stepTick) {
		return gameTick - stepTick > 20L;
	}

	/** Whether the combat input lease stays held: only between ticks of backing off to heal, never at the call's end. */
	static boolean holdsGuardLease(boolean terminal, boolean recovering, boolean guardHeld, boolean inFire) {
		return !terminal && recovering && !guardHeld && !inFire;
	}

	/** The nearest seen exit from a fire cell: level, no gap, no lava first; kept until reached. */
	private Vec3 fireExit(ServerPlayer player) {
		if (fireExit != null && player.position().distanceToSqr(fireExit) > 0.04D) return fireExit;
		fireExit = null;
		Vec3 fallback = null;
		for (HazardExits.Exit exit : HazardExits.scan(player)) {
			Vec3 at = new Vec3(exit.x() + 0.5D, exit.y(), exit.z() + 0.5D);
			if (exit.lavaCells() > 0) continue;
			if (fallback == null) fallback = at;
			if (exit.up() == 0 && exit.gaps() == 0 && !exit.unseen()) { fireExit = at; break; }
		}
		if (fireExit == null) fireExit = fallback;
		return fireExit;
	}

	/** Seen blazes with a clear block line from their eyes to the body's eyes standing at {@code feet}. */
	private static int exposure(ServerPlayer player, List<LivingEntity> shooters, Vec3 feet) {
		Vec3 eye = feet.add(0.0D, player.getEyeHeight(), 0.0D);
		int exposed = 0;
		for (LivingEntity shooter : shooters)
			if (player.level().clip(new ClipContext(shooter.getEyePosition(), eye, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, shooter)).getType() == HitResult.Type.MISS)
				exposed++;
		return exposed;
	}

	/** A seen cell with a seen full floor and two seen open cells, no fluid and no fire. */
	private static boolean standable(ServerPlayer player, dev.agaminggod.mineagen.server.perception.SeenTerrain.Reader<net.minecraft.world.level.block.state.BlockState> seen, BlockPos cell) {
		var floor = seen.known(cell.getX(), cell.getY() - 1, cell.getZ());
		if (floor == null || !floor.isCollisionShapeFullBlock(player.level(), cell.below()) || HazardExits.hotFloor(floor)) return false;
		for (BlockPos at : new BlockPos[] {cell, cell.above()}) {
			var state = seen.known(at.getX(), at.getY(), at.getZ());
			if (state == null || !state.getCollisionShape(player.level(), at).isEmpty() || !state.getFluidState().isEmpty() || state.is(BlockTags.FIRE)) return false;
		}
		return true;
	}

	private TickResult walkBack(ServerPlayer player, long now) {
		if (walk == null) {
			if (player.position().distanceTo(spot) <= SPOT_SLACK) return TickResult.running(progress(player));
			walk = new ServerNavigationController(spot, 1.0D, false, now, 20_000L, true).crouched(choices.sneak());
		}
		TickResult result = walk.tick(player, now);
		if (result.state() == State.RUNNING) return TickResult.running(progress(player));
		walk = null;
		if (result.state() == State.SUCCEEDED) { walkFailures = 0; return TickResult.running(progress(player)); }
		note("walk back to " + cell(spot) + " " + result.reasonCode() + ": " + result.message());
		// The walk back to a model spot is not the roof's: it still stops (roofFallback with roofSite false).
		if (++walkFailures >= 2 && !roofFallback("SPOT_UNREACHABLE", false))
			return stop(player, TickResult.failed("SPOT_UNREACHABLE", "Two walks back to " + cell(spot) + " failed: " + result.reasonCode(), progress(player)));
		return TickResult.running(progress(player));
	}

	private void note(String line) {
		log.add(line.length() > 360 ? line.substring(0, 360) + "..." : line);
	}

	private double progress(ServerPlayer player) {
		if (startCount < 0) return 0.0D;
		int gained = count(player, untilItem) - startCount;
		int needed = Math.max(1, untilCount - startCount);
		return Math.max(0.0D, Math.min(0.99D, gained / (double) needed));
	}

	private TickResult stop(ServerPlayer player, TickResult result) {
		if (finished != null) return finished;
		cancelParts(player);
		int held = count(player, untilItem);
		StringBuilder text = new StringBuilder(result.message());
		if (roofFellBack != null) text.append("; roof: ").append(roofBuilds > 0 && roofCenter != null ? roofBuilds + " build" + (roofBuilds == 1 ? "" : "s") + " at " + roofCenter.toShortString() : "not built")
				.append(" (").append(roofFellBack.length() > 160 ? roofFellBack.substring(0, 160) + "..." : roofFellBack).append("), fell back to the open-ground fight");
		else if (roof) text.append(String.format(Locale.ROOT, "; roof: %s", (roofed || roofBuilds > 0) && roofCenter != null && roofOpening != null ? roofBuilds + " build" + (roofBuilds == 1 ? "" : "s")
				+ " at " + roofCenter.toShortString() + " doorway " + roofOpening.getSerializedName() + " (" + roofItem + ")" + (lintelPlaced ? "" : ", lintel missing") + (breakOuts > 0 ? ", " + breakOuts + " walk" + (breakOuts == 1 ? "" : "s") + " out to collect" : "") : "not built"));
		text.append(String.format(Locale.ROOT, "; %s %s: %d kill%s, %s %d -> %d (gained %d, asked %d), %d arrow%s used, %d bow and %d sword engagement%s",
				via.equals("fight_until") ? "fight_until" : via + " count", mobId, kills, kills == 1 ? "" : "s", untilItemId, Math.max(0, startCount), held, held - Math.max(0, startCount), untilCount,
				Math.max(0, startArrows - arrows(player)), startArrows - arrows(player) == 1 ? "" : "s", bowEngagements, meleeEngagements,
				bowEngagements + meleeEngagements == 1 ? "" : "s"));
		text.append(String.format(Locale.ROOT, "; fire: %.1f s burning, %d step%s off fire; shield: raised %d time%s at shots, %d blocked; looked for %d unseen drop%s, found %d",
				burnTicks / 20.0D, fireSteps, fireSteps == 1 ? "" : "s", guards, guards == 1 ? "" : "s", shieldBlocks,
				dropLooks, dropLooks == 1 ? "" : "s", dropsFound));
		if (ledgeTrips > 0 || !ledgeRefusals.isEmpty()) text.append(String.format(Locale.ROOT, "; ledge: %d trip%s up for drops seen landing above, %d picked up%s",
				ledgeTrips, ledgeTrips == 1 ? "" : "s", ledgeRods, ledgeRefusals.isEmpty() ? "" : ", not tried " + ledgeRefusals));
		if (!ledgeOutcomes.isEmpty()) text.append("; ledge trips ended: ").append(ledgeOutcomes);
		if (collectWhenClear) text.append(clearReport(player));
		if (firePunches > 0) text.append("; punched out fire underfoot with no way off it");
		if (chargeGuards > 0) text.append(String.format(Locale.ROOT, "; shield up %.1f s toward charged blazes before their volleys", chargeGuards / 20.0D));
		if (recovers > 0) text.append(String.format(Locale.ROOT, "; backed off to heal %d time%s (%.0f s, %d move%s to cover)", recovers, recovers == 1 ? "" : "s",
				recoverMs / 1000.0D, recoverMoves, recoverMoves == 1 ? "" : "s"));
		if (ledgeLowHealth > 0) text.append(String.format(Locale.ROOT, "; ledge trips waited %.1f s on health or burning", ledgeLowHealth / 20.0D));
		if (policySwitches > 0) text.append(String.format(Locale.ROOT, "; targetPolicy %s switched target %d time%s", choices.targetPolicy().wireName(),
				policySwitches, policySwitches == 1 ? "" : "s"));
		if (reachTurns > 0) text.append(String.format(Locale.ROOT, "; bow put down %d time%s for an attacker in sword reach", reachTurns, reachTurns == 1 ? "" : "s"));
		if (swordTurns > 0) text.append(String.format(Locale.ROOT, "; sword turned %d time%s from a blaze out of reach to an attacker in sword reach", swordTurns, swordTurns == 1 ? "" : "s"));
		if (bowSkipsOverDrop > 0 || killsOverDrop > 0) text.append(String.format(Locale.ROOT,
				"; drops: %d bow shot%s held for a target over unwalkable ground, %d kill%s over unwalkable ground (drop lost)",
				bowSkipsOverDrop, bowSkipsOverDrop == 1 ? "" : "s", killsOverDrop, killsOverDrop == 1 ? "" : "s"));
		if (!hurts.isEmpty()) text.append("; hurt by (kind while doing): ").append(hurts);
		if (unreachable.failures() > 0) text.append(String.format(Locale.ROOT,
				"; out of reach: passed over %d time%s until the mob or you moved %d blocks (%d let back in)", unreachable.failures(),
				unreachable.failures() == 1 ? "" : "s", (int) UnreachableTargets.MOVED, unreachable.readmitted()));
		if (mob == McEntityTypes.ENDERMAN && !roofed && stares + holds + attackerSoftEnds > 0)
			text.append(String.format(Locale.ROOT, "; endermen: stared at %d calm (%d provoked), waited %d time%s for an angry one to come, kept on %d that left reach still hunting you",
					stares, staresProvoked, holds, holds == 1 ? "" : "s", attackerSoftEnds));
		if (shelterStares + shelterLooks > 0) text.append(String.format(Locale.ROOT, "; from the shelter: stared at %d from afar, stepped out to look around %d time%s",
				shelterStares, shelterLooks, shelterLooks == 1 ? "" : "s"));
		if (farStares + drawOvers > 0) text.append(String.format(Locale.ROOT, "; from afar: stared at %d beyond reach, backed off %d time%s for an angry one to come across",
				farStares, drawOvers, drawOvers == 1 ? "" : "s"));
		if (leads != null && leads.tried() > 0) text.append(String.format(Locale.ROOT,
				"; hunt: walked toward %d enderm%s you saw in the area (%d walks reached the spot, %d found an enderman on the way, %d had no route)",
				leads.tried(), leads.tried() == 1 ? "an" : "en", leads.reached(), huntFinds, leads.noRoute()));
		if (forest != null) text.append("; ").append(forest.summary()).append("; shelters built: ").append(roofBuilds);
		if (hopsTried > 0) text.append(String.format(Locale.ROOT, "; hops: %d tried, %d arrived (sighting %d, sound %d, walked %d, seen floor %d), %d cut short by an enderman",
				hopsTried, hopsArrived, hopKinds[HuntHop.Kind.SIGHTING.ordinal()], hopKinds[HuntHop.Kind.SOUND.ordinal()], hopKinds[HuntHop.Kind.WALKED.ordinal()], hopKinds[HuntHop.Kind.SEEN.ordinal()], hopsCut));
		if (hopsStill > 0) text.append(String.format(Locale.ROOT, "; %d hops moved under 2 blocks (not counted)", hopsStill));
		if (!hopFailReasons.isEmpty()) text.append("; hops not arrived: ").append(hopFailReasons.toString().replaceAll("[{}]", "").replace('=', ' '));
		if (hopNoSite > 0) text.append(String.format(Locale.ROOT, "; %d hop%s first where no shelter fitted", hopNoSite, hopNoSite == 1 ? "" : "s"));
		if (hopReturns + hopShelterHere + hopOnRoofFail > 0) text.append(String.format(Locale.ROOT,
				"; shelter for the fight: %d back into the one left, %d built where a hop stopped, %d hops on after a failed shelter", hopReturns, hopShelterHere, hopOnRoofFail));
		if (!endings.isEmpty()) text.append("; endings: ").append(endings);
		int from = Math.max(0, log.size() - 4);
		if (!log.isEmpty()) text.append("; last: ").append(String.join(" | ", log.subList(from, log.size())));
		finished = new TickResult(result.state(), result.reasonCode(), text.toString(), result.state() == State.SUCCEEDED ? 1.0D : result.progress());
		return finished;
	}

	private void cancelParts(ServerPlayer player) {
		if (withdrawal != null) { withdrawal.cancel(player); withdrawal = null; }
		if (bailout != null) bailout.cancel(player);
		releaseGuard(true);
		stanceInput.release();
		if (melee != null) melee.cancel(player);
		if (volley != null) { volley.cancel("fight_until stopped"); volley.cleanup(); }
		if (walk != null) walk.cancel(player);
		if (drawWalk != null) { drawWalk.cancel(player); drawWalk = null; }
		if (look != null) look.cancel(player);
		if (building != null) building.cancel(player);
		if (step != null) step.cancel(player);
		if (collector != null) collector.cancel(player);
		if (ledge != null) ledge.cancel(player);
		if (clearCollector != null) clearCollector.cancel(player);
		if (clearWalk != null) clearWalk.cancel(player);
		clearCollector = null;
		clearWalk = null;
		if (hunt != null) hunt.cancel(player);
		hunt = null;
		if (hopWalk != null) hopWalk.cancel(player);
		hopWalk = null;
		if (forest != null) forest.cancel(player);
		ledge = null;
		building = null;
		step = null;
		collector = null;
		look = null;
		melee = null;
		volley = null;
		walk = null;
	}

	ServerFightUntilController spawnerHandlesRecovery() {
		spawnerHandlesRecovery = BLAZE_SURVIVAL;
		return this;
	}

	private boolean blazeSurvival() {
		return BLAZE_SURVIVAL && !roof && !roofed && choices.mayReposition() && mob == McEntityTypes.BLAZE && untilItem == net.minecraft.world.item.Items.BLAZE_ROD;
	}

	private TickResult rodCountReached(int held, String note) {
		return TickResult.succeeded("UNTIL_COUNT_REACHED", "Holds " + held + " " + untilItemId + " (asked " + untilCount + ")"
				+ (note.isEmpty() ? "" : "; " + note));
	}

	/** Blocks a blaze is counted within for the hand-back's facts: its fireballs reach well past the spawner range. */
	static final double BLAZE_SHOT_RANGE = 48.0D;

	/**
	 * The hand-back once the blaze rods are counted. It says done (UNTIL_COUNT_REACHED) only once the body is out of
	 * the spawner range ({@link BlazeWithdrawal#SPAWNER_RANGE}); in the cell or partway out it is RODS_HELD_UNSAFE, so
	 * a model reading "done" never plans the walk home from a cell beside a working spawner. Both name the blazes in
	 * sight and the remembered portal with the call that walks the remembered route to it. danger: the spawner (or the
	 * last kill) the range counts from; null counts as clear.
	 */
	static TickResult rodsHeld(ServerPlayer player, Vec3 danger, int held, String itemId, int asked, String note) {
		double from = danger == null ? Double.POSITIVE_INFINITY : player.position().distanceTo(danger);
		String facts = rodFacts(player, danger, from);
		String tail = (note == null || note.isEmpty() ? "" : "; " + note);
		if (clearOfSpawner(from))
			return TickResult.succeeded("UNTIL_COUNT_REACHED", "Holds " + held + " " + itemId + " (asked " + asked + "); " + facts + tail);
		return TickResult.failed("RODS_HELD_UNSAFE", "Holds " + held + " " + itemId + " (asked " + asked + ") but is not clear of the spawner: "
				+ facts + "; leave cover only shielded and healthy" + tail, 1.0D);
	}

	/** Whether a body this far from the spawner (or the last kill) is out of its range: the withdrawal's own ARRIVED bar. */
	static boolean clearOfSpawner(double from) {
		return from >= BlazeWithdrawal.SPAWNER_RANGE;
	}

	/** The plain facts after a rod count: spawner distance, blazes in sight, and the remembered way home. */
	static String rodFacts(ServerPlayer player, Vec3 danger, double from) {
		StringBuilder out = new StringBuilder();
		if (danger != null) out.append(String.format(Locale.ROOT, "%.0f blocks from the spawner at %s (clear at %.0f)", from, cell(danger), BlazeWithdrawal.SPAWNER_RANGE));
		AABB around = player.getBoundingBox().inflate(BLAZE_SHOT_RANGE);
		int near = 0, seen = 0;
		for (var blaze : player.level().getEntitiesOfClass(net.minecraft.world.entity.monster.Blaze.class, around,
				b -> b.isAlive() && b.distanceTo(player) <= BLAZE_SHOT_RANGE)) {
			near++;
			if (player.hasLineOfSight(blaze)) seen++;
		}
		out.append(out.length() == 0 ? "" : "; ").append(String.format(Locale.ROOT, "%d blaze%s within %.0f blocks, %d with a clear shot", near, near == 1 ? "" : "s", BLAZE_SHOT_RANGE, seen));
		var memory = dev.agaminggod.mineagen.server.perception.RouteMemory.of(player);
		var portal = memory.portal(player);
		if (portal == null) return out.append("; no portal remembered in this dimension").toString();
		double away = Math.sqrt(Math.pow(portal.x() + 0.5D - player.getX(), 2) + Math.pow(portal.y() - player.getY(), 2) + Math.pow(portal.z() + 0.5D - player.getZ(), 2));
		boolean walked = memory.path(player, portal.dimension(), portal.x(), portal.y(), portal.z()) != null;
		out.append(String.format(Locale.ROOT, "; remembered portal at %d,%d,%d, %.0f blocks", portal.x(), portal.y(), portal.z(), away));
		out.append(walked ? String.format(Locale.ROOT, "; travel_to {x:%d,y:%d,z:%d,retrace:true} walks the remembered route there", portal.x(), portal.y(), portal.z())
				: "; no walked route to it is remembered");
		return out.toString();
	}

	/** Retreat over seen connected footing. A blocked retreat is reported separately from attaining the rod count. */
	static final class BlazeWithdrawal implements ServerController {
		static final double SPAWNER_RANGE = 16.0D;
		private static final long WALK_MS = 30_000L;
		private final Vec3 danger;
		private final Vec3 approach;
		private final boolean guarded;
		private Vec3 doorwayExit;
		private ServerController walk;
		private boolean triedRetrace;
		private boolean triedApproach;
		private String approachStop;
		private double legStart = -1.0D;
		private long startedAt = -1L;

		BlazeWithdrawal(Vec3 danger, Vec3 approach, Vec3 doorwayExit) {
			this(danger, approach, doorwayExit, false);
		}

		BlazeWithdrawal(Vec3 danger, Vec3 approach, Vec3 doorwayExit, boolean guarded) {
			this.danger = danger;
			this.approach = approach;
			this.doorwayExit = doorwayExit;
			this.guarded = guarded;
		}

		@Override
		public TickResult tick(ServerPlayer player, long now) {
			if (startedAt < 0L) startedAt = now;
			if (player.position().distanceTo(danger) >= SPAWNER_RANGE)
				return TickResult.succeeded("ARRIVED", "withdrew with the rods outside the spawner range");
			long left = (guarded ? 2 * WALK_MS : WALK_MS) - (now - startedAt);
			if (left <= 0L) return TickResult.timedOut("TRAVEL_TIMEOUT", "held the rods; retreat ran out of time", 1.0D);
			if (walk == null) {
				if (doorwayExit != null) {
					if (!guarded && !ServerLookController.turnToward(player, doorwayExit.add(0.0D, 0.6D, 0.0D))) return TickResult.running(1.0D);
					walk = retreatWalk(doorwayExit, now, Math.min(left, guarded ? 10_000L : 6_000L));
					doorwayExit = null;
				} else if (!triedApproach && approach != null && approach.distanceTo(danger) > player.position().distanceTo(danger) + 1.0D) {
					if (!guarded && !triedRetrace) {
						triedRetrace = true;
						String dimension = dev.agaminggod.mineagen.server.perception.RouteMemory.point(player).dimension();
						walk = new ServerRetraceController(dimension, approach.x, approach.y, approach.z, 1.0D, Math.min(left, 12_000L),
								false, null, null, (actor, at) -> false, null, now);
					} else {
						if (!guarded && !ServerLookController.turnToward(player, approach.add(0.0D, 0.6D, 0.0D))) return TickResult.running(1.0D);
						triedApproach = true;
						// The shelter can cover the remembered footstep. Walk around it to the known approach.
						walk = retreatWalk(approach, now, Math.min(left, guarded ? WALK_MS : 12_000L));
					}
				} else {
					Vec3 away = new Vec3(player.getX() - danger.x, 0.0D, player.getZ() - danger.z).normalize();
					Vec3 gaze = away.lengthSqr() > 0.0D ? player.getEyePosition().add(away.scale(6.0D)).subtract(0.0D, 1.0D, 0.0D) : null;
					if (!guarded && gaze != null && !ServerLookController.turnToward(player, gaze)) return TickResult.running(1.0D);
					double gain = guarded ? Math.max(1.0D, SPAWNER_RANGE - player.position().distanceTo(danger)) : 1.0D;
					var path = SafeStep.awayPath(player, danger.x, danger.z, 18, 256, gain, cell -> false, 1);
					if (path == null || path.isEmpty()) return TickResult.failed("NO_ROUTE", "held the rods; no seen retreat route"
							+ (approachStop == null ? "" : " after " + approachStop), 1.0D);
					var end = path.getLast();
					legStart = player.position().distanceTo(danger);
					walk = retreatWalk(new Vec3(end.x() + 0.5D, end.y(), end.z() + 0.5D), now, left);
				}
			}
			TickResult moved = walk.tick(player, now);
			if (moved.state() == State.RUNNING) return TickResult.running(1.0D);
			walk.cancel(player);
			walk = null;
			// A path that reached the edge of sight can see more of the exit from that footing.
			if (legStart < 0.0D) {
				approachStop = moved.reasonCode();
				return TickResult.running(1.0D);
			}
			if (player.position().distanceTo(danger) >= legStart + 0.5D) return TickResult.running(1.0D);
			return TickResult.failed("NO_ROUTE", "held the rods; retreat ended inside the spawner range (" + moved.reasonCode() + ")", 1.0D);
		}

		private ServerNavigationController retreatWalk(Vec3 to, long now, long timeout) {
			var route = new ServerNavigationController(to, 0.4D, false, now, timeout, false)
					.keepsKnockbackMargin(new KnockbackHolds());
			return guarded ? route.seenRouteOnly().guardsWithShield(danger) : route.crouched(true);
		}

		@Override
		public void cancel(ServerPlayer player) { if (walk != null) walk.cancel(player); }
	}

	@Override
	public void cancel(ServerPlayer player) {
		cancelParts(player);
	}

	private static String cell(Vec3 at) {
		return String.format(Locale.ROOT, "%d,%d,%d", (int) Math.floor(at.x), (int) Math.floor(at.y), (int) Math.floor(at.z));
	}

	static int count(ServerPlayer player, Item item) {
		int total = 0;
		for (int slot = 0; slot < player.getInventory().getContainerSize(); slot++) {
			ItemStack stack = player.getInventory().getItem(slot);
			if (stack.is(item)) total += stack.getCount();
		}
		return total;
	}

	private static int arrows(ServerPlayer player) {
		int total = 0;
		for (int slot = 0; slot < player.getInventory().getContainerSize(); slot++) {
			ItemStack stack = player.getInventory().getItem(slot);
			if (stack.getItem() instanceof ArrowItem) total += stack.getCount();
		}
		return total;
	}

	private static boolean hasBow(ServerPlayer player) {
		if (player.getOffhandItem().getItem() instanceof BowItem || player.getMainHandItem().getItem() instanceof BowItem) return true;
		for (int slot = 0; slot < 9; slot++) if (player.getInventory().getItem(slot).getItem() instanceof BowItem) return true;
		return false;
	}

	private static boolean bowReady(ServerPlayer player) {
		return hasBow(player) && (player.hasInfiniteMaterials() || arrows(player) > 0);
	}

	/** The covered spawner fight can only swing in melee. */
	public static boolean needsRangedFight(ServerPlayer player, String weapon) {
		return "bow".equals(weapon)
				|| "auto".equals(weapon) && bowReady(player) && HotbarWeapons.bestSlotOrNone(player) < 0;
	}
}
